use std::collections::BTreeMap;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use reqwest::multipart::Form;
use reqwest::{redirect::Policy, Client, Method, RequestBuilder, Response};
use serde::de::DeserializeOwned;
use serde::Serialize;
use url::{Host, Url};

use pacer_core::{CoreError, CoreResult};

const MAX_PACER_RESPONSE_BYTES: usize = 16 * 1024 * 1024;

use crate::types::{
    AiSqlRequest, AiText2SqlRequest, ApiResult, ApprovalActionRequest, DbSchemaDetailDto,
    DbSessionDto, DbVariableDto, DbaFeedbackRequest, DryRunResultDto, LoginRequest, LoginResponse,
    MaskingRuleDto, PacerInstance, PageResultDto, PendingApprovalDto, QrLoginDto,
    SaveInstancePayload, SqlQueryRequest, SqlQueryResultDto, SqlTicketDto, SubmitTicketRequest,
    TestConnectionParamsRequest, TestConnectionResultDto, TicketOperationLogDto, UserInfoDto,
};

/// Async HTTP SDK for `wmsir/Pacer` (`wmDB`) governance platform.
#[derive(Clone)]
pub struct PacerClient {
    http: Client,
    base_url: String,
    allow_insecure_lan_http: bool,
    token: Arc<RwLock<Option<String>>>,
    tenant_id: Arc<RwLock<String>>,
}

impl PacerClient {
    pub fn new(base_url: impl Into<String>) -> CoreResult<Self> {
        Self::new_with_options(base_url, false)
    }

    /// Creates a `PacerClient` with an explicit opt-in for plaintext HTTP strictly to RFC1918
    /// private IPv4 literals (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) for on-premise
    /// intranet Pacer deployments. Public IPs and non-loopback domains always require HTTPS.
    pub fn new_with_options(
        base_url: impl Into<String>,
        allow_insecure_lan_http: bool,
    ) -> CoreResult<Self> {
        let normalized_url = validate_base_url(&base_url.into(), allow_insecure_lan_http)?;
        let bypass_proxy = Url::parse(&normalized_url).ok().is_some_and(|u| {
            is_loopback_url(&u) || (allow_insecure_lan_http && is_rfc1918_ipv4_url(&u))
        });
        let mut builder = Client::builder()
            .redirect(Policy::none())
            .timeout(Duration::from_secs(30))
            .connect_timeout(Duration::from_secs(8));
        if bypass_proxy {
            // Never send loopback or opted-in LAN Pacer traffic (and Bearer tokens) through system HTTP_PROXY.
            builder = builder.no_proxy();
        }
        let http = builder
            .build()
            .map_err(|err| CoreError::Transport(format!("failed initializing HTTP client: {err}")))?;

        Ok(Self {
            http,
            base_url: normalized_url,
            allow_insecure_lan_http,
            token: Arc::new(RwLock::new(None)),
            tenant_id: Arc::new(RwLock::new("1".to_string())),
        })
    }

    pub fn allow_insecure_lan_http(&self) -> bool {
        self.allow_insecure_lan_http
    }

    pub fn base_url(&self) -> &str {
        &self.base_url
    }

    pub fn set_token(&self, token: Option<String>) {
        if let Ok(mut guard) = self.token.write() {
            *guard = token;
        }
    }

    pub fn token(&self) -> Option<String> {
        self.token.read().ok().and_then(|g| g.clone())
    }

    pub fn set_tenant_id(&self, tenant_id: impl Into<String>) {
        let val = tenant_id.into();
        let trimmed = val.trim();
        if trimmed.is_empty() || trimmed.chars().any(|c| c.is_control()) {
            return;
        }
        if let Ok(mut guard) = self.tenant_id.write() {
            *guard = trimmed.to_string();
        }
    }

    pub fn tenant_id(&self) -> String {
        self.tenant_id
            .read()
            .ok()
            .map(|g| g.clone())
            .unwrap_or_else(|| "1".to_string())
    }

    fn endpoint(&self, path: &str) -> String {
        if path.starts_with('/') {
            format!("{}{}", self.base_url, path)
        } else {
            format!("{}/{}", self.base_url, path)
        }
    }

    fn prepare(&self, method: Method, path: &str) -> RequestBuilder {
        let mut req = self.http.request(method, self.endpoint(path));
        req = req.header("X-Tenant-Id", self.tenant_id());
        if let Some(tok) = self.token() {
            if !tok.is_empty() {
                req = req.bearer_auth(tok);
            }
        }
        req
    }

    async fn send_json<T: DeserializeOwned>(&self, req: RequestBuilder) -> CoreResult<T> {
        let resp = req
            .send()
            .await
            .map_err(|err| CoreError::Transport(format!("HTTP request failed: {err}")))?;

        let status = resp.status();
        if status.is_redirection() {
            return Err(CoreError::Transport(format!(
                "安全限制：拒绝自动跟随 Pacer 服务端 HTTP 重定向 ({status})"
            )));
        }
        let body = read_body_bounded(resp).await?;

        if status.as_u16() == 401 {
            return Err(CoreError::AuthRequired(extract_error_msg(&body)));
        }
        if status.as_u16() == 403 {
            return Err(CoreError::PermissionDenied(extract_error_msg(&body)));
        }
        if !status.is_success() {
            if let Ok(api) = serde_json::from_str::<ApiResult<serde_json::Value>>(&body) {
                return Err(CoreError::ApiError {
                    code: api.code,
                    message: api.message.unwrap_or_else(|| format!("HTTP {status}")),
                });
            }
            return Err(CoreError::Transport(format!("HTTP {status}: {body}")));
        }

        let envelope: ApiResult<T> = serde_json::from_str(&body).map_err(|err| {
            CoreError::ParseError(format!("invalid Pacer JSON response: {err}; body={body}"))
        })?;
        envelope.into_result()
    }

    async fn send_empty(&self, req: RequestBuilder) -> CoreResult<()> {
        let resp = req
            .send()
            .await
            .map_err(|err| CoreError::Transport(format!("HTTP request failed: {err}")))?;

        let status = resp.status();
        if status.is_redirection() {
            return Err(CoreError::Transport(format!(
                "安全限制：拒绝自动跟随 Pacer 服务端 HTTP 重定向 ({status})"
            )));
        }
        let body = read_body_bounded(resp).await?;

        if status.as_u16() == 401 {
            return Err(CoreError::AuthRequired(extract_error_msg(&body)));
        }
        if status.as_u16() == 403 {
            return Err(CoreError::PermissionDenied(extract_error_msg(&body)));
        }

        let envelope: ApiResult<serde_json::Value> = serde_json::from_str(&body).map_err(|err| {
            CoreError::ParseError(format!("invalid Pacer JSON response: {err}; body={body}"))
        })?;
        envelope.into_empty()
    }

    // =========================================================
    // Auth & QR Login
    // =========================================================

    pub async fn login(&self, req: &LoginRequest) -> CoreResult<LoginResponse> {
        let resp: LoginResponse = self
            .send_json(self.prepare(Method::POST, "/api/v1/auth/login").json(req))
            .await?;
        self.set_token(Some(resp.token.clone()));
        Ok(resp)
    }

    pub async fn qr_generate(&self, channel: &str) -> CoreResult<QrLoginDto> {
        self.send_json(
            self.prepare(Method::POST, "/api/v1/auth/qr/generate")
                .query(&[("channel", channel)]),
        )
        .await
    }

    pub async fn qr_status(&self, qr_key: &str) -> CoreResult<QrLoginDto> {
        let dto: QrLoginDto = self
            .send_json(
                self.prepare(Method::GET, "/api/v1/auth/qr/status")
                    .query(&[("qrKey", qr_key)]),
            )
            .await?;
        if dto.status.eq_ignore_ascii_case("CONFIRMED") {
            if let Some(ref tok) = dto.token {
                self.set_token(Some(tok.clone()));
            }
        }
        Ok(dto)
    }

    pub async fn user_info(&self) -> CoreResult<UserInfoDto> {
        self.send_json(self.prepare(Method::GET, "/api/v1/auth/user-info"))
            .await
    }

    // =========================================================
    // Instances & Metadata
    // =========================================================

    pub async fn list_instances(&self) -> CoreResult<Vec<PacerInstance>> {
        self.send_json(self.prepare(Method::GET, "/api/v1/instance/list"))
            .await
    }

    pub async fn get_instance(&self, id: i64) -> CoreResult<PacerInstance> {
        self.send_json(self.prepare(Method::GET, &format!("/api/v1/instance/{id}")))
            .await
    }

    pub async fn test_connection_params(
        &self,
        req: &TestConnectionParamsRequest,
    ) -> CoreResult<TestConnectionResultDto> {
        self.send_json(
            self.prepare(Method::POST, "/api/v1/instance/test-connection-params")
                .json(req),
        )
        .await
    }

    pub async fn test_connection(&self, id: i64) -> CoreResult<TestConnectionResultDto> {
        self.send_json(self.prepare(
            Method::POST,
            &format!("/api/v1/instance/{id}/test-connection"),
        ))
        .await
    }

    pub async fn save_instance(&self, payload: &SaveInstancePayload) -> CoreResult<()> {
        self.send_empty(
            self.prepare(Method::POST, "/api/v1/instance/save")
                .json(payload),
        )
        .await
    }

    pub async fn list_databases(&self, id: i64) -> CoreResult<Vec<String>> {
        self.send_json(self.prepare(Method::GET, &format!("/api/v1/instance/{id}/databases")))
            .await
    }

    pub async fn list_databases_detail(&self, id: i64) -> CoreResult<Vec<DbSchemaDetailDto>> {
        self.send_json(self.prepare(
            Method::GET,
            &format!("/api/v1/instance/{id}/databases-detail"),
        ))
        .await
    }

    pub async fn list_tables(
        &self,
        id: i64,
        db_name: &str,
    ) -> CoreResult<Vec<BTreeMap<String, serde_json::Value>>> {
        let encoded_db = validate_path_segment(db_name, "database name")?;
        self.send_json(self.prepare(
            Method::GET,
            &format!("/api/v1/instance/{id}/databases/{encoded_db}/tables"),
        ))
        .await
    }

    pub async fn list_columns(
        &self,
        id: i64,
        db_name: &str,
        table_name: &str,
    ) -> CoreResult<Vec<BTreeMap<String, serde_json::Value>>> {
        let encoded_db = validate_path_segment(db_name, "database name")?;
        let encoded_table = validate_path_segment(table_name, "table name")?;
        self.send_json(self.prepare(
            Method::GET,
            &format!("/api/v1/instance/{id}/databases/{encoded_db}/tables/{encoded_table}/columns"),
        ))
        .await
    }

    pub async fn list_sessions(&self, id: i64) -> CoreResult<Vec<DbSessionDto>> {
        self.send_json(self.prepare(Method::GET, &format!("/api/v1/instance/{id}/sessions")))
            .await
    }

    pub async fn kill_session(&self, id: i64, process_id: i64) -> CoreResult<()> {
        self.send_empty(self.prepare(
            Method::POST,
            &format!("/api/v1/instance/{id}/sessions/{process_id}/kill"),
        ))
        .await
    }

    pub async fn list_variables_page(
        &self,
        id: i64,
        page: u32,
        size: u32,
        keyword: Option<&str>,
    ) -> CoreResult<PageResultDto<DbVariableDto>> {
        let mut req = self
            .prepare(Method::GET, &format!("/api/v1/instance/{id}/variables/page"))
            .query(&[("page", page.to_string()), ("size", size.to_string())]);
        if let Some(kw) = keyword.filter(|s| !s.is_empty()) {
            req = req.query(&[("keyword", kw)]);
        }
        self.send_json(req).await
    }

    // =========================================================
    // Query, Dry-Run, & Tickets
    // =========================================================

    pub async fn execute_query(&self, req: &SqlQueryRequest) -> CoreResult<SqlQueryResultDto> {
        self.send_json(self.prepare(Method::POST, "/api/v1/ticket/query").json(req))
            .await
    }

    pub async fn execute_explain(&self, req: &SqlQueryRequest) -> CoreResult<SqlQueryResultDto> {
        self.send_json(
            self.prepare(Method::POST, "/api/v1/ticket/explain")
                .json(req),
        )
        .await
    }

    /// Calls `POST /api/v1/ticket/dry-run` using `multipart/form-data` matching Spring `@RequestParam`.
    pub async fn dry_run(
        &self,
        instance_id: i64,
        db_name: Option<&str>,
        sql_text: &str,
    ) -> CoreResult<DryRunResultDto> {
        let mut form = Form::new()
            .text("instanceId", instance_id.to_string())
            .text("sqlText", sql_text.to_string());
        if let Some(db) = db_name.filter(|s| !s.trim().is_empty()) {
            form = form.text("dbName", db.to_string());
        }

        self.send_json(
            self.prepare(Method::POST, "/api/v1/ticket/dry-run")
                .multipart(form),
        )
        .await
    }

    /// Calls `POST /api/v1/ticket/submit` using `multipart/form-data` matching Spring `@RequestParam`.
    pub async fn submit_ticket(&self, req: &SubmitTicketRequest) -> CoreResult<SqlTicketDto> {
        let mut form = Form::new()
            .text("instanceId", req.instance_id.to_string())
            .text(
                "type",
                req.ticket_type
                    .clone()
                    .unwrap_or_else(|| "SQL_AUDIT".to_string()),
            )
            .text("reason", req.reason.clone())
            .text("sqlText", req.sql_text.clone());

        if let Some(db) = req.db_name.as_deref().filter(|s| !s.trim().is_empty()) {
            form = form.text("dbName", db.to_string());
        }
        if let Some(rows) = req.expected_rows {
            form = form.text("expectedRows", rows.to_string());
        }
        if let Some(rb) = req
            .rollback_sql_text
            .as_deref()
            .filter(|s| !s.trim().is_empty())
        {
            form = form.text("rollbackSqlText", rb.to_string());
        }
        if let Some(cf) = req
            .custom_field_values
            .as_deref()
            .filter(|s| !s.trim().is_empty())
        {
            form = form.text("customFieldValues", cf.to_string());
        }

        self.send_json(
            self.prepare(Method::POST, "/api/v1/ticket/submit")
                .multipart(form),
        )
        .await
    }

    pub async fn pending_approvals(&self) -> CoreResult<Vec<PendingApprovalDto>> {
        self.send_json(self.prepare(Method::GET, "/api/v1/ticket/pending-approvals"))
            .await
    }

    pub async fn list_tickets(&self) -> CoreResult<Vec<SqlTicketDto>> {
        self.send_json(self.prepare(Method::GET, "/api/v1/ticket/list"))
            .await
    }

    pub async fn ticket_detail(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json(self.prepare(Method::GET, &format!("/api/v1/ticket/{safe_id}/detail")))
            .await
    }

    pub async fn ticket_download_url(&self, id: &str) -> CoreResult<String> {
        #[derive(serde::Deserialize)]
        struct UrlWrap {
            url: String,
        }
        let safe_id = validate_resource_id(id)?;
        let res: UrlWrap = self
            .send_json(self.prepare(Method::GET, &format!("/api/v1/ticket/{safe_id}/download-url")))
            .await?;
        Ok(res.url)
    }

    pub async fn ticket_logs(&self, id: &str) -> CoreResult<Vec<TicketOperationLogDto>> {
        let safe_id = validate_resource_id(id)?;
        self.send_json(self.prepare(Method::GET, &format!("/api/v1/ticket/{safe_id}/logs")))
            .await
    }

    pub async fn approve_ticket(
        &self,
        id: &str,
        req: &ApprovalActionRequest,
    ) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json(
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/approve"))
                .json(req),
        )
        .await
    }

    pub async fn reject_ticket(
        &self,
        id: &str,
        comment: Option<&str>,
    ) -> CoreResult<()> {
        let safe_id = validate_resource_id(id)?;
        let body = ApprovalActionRequest {
            execution_mode: None,
            scheduled_time: None,
            batch_size: None,
            interval_ms: None,
            comment: comment.map(str::to_string),
        };
        self.send_empty(
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/reject"))
                .json(&body),
        )
        .await
    }

    pub async fn submit_dba_feedback(
        &self,
        id: &str,
        req: &DbaFeedbackRequest,
    ) -> CoreResult<()> {
        let safe_id = validate_resource_id(id)?;
        self.send_empty(
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/feedback"))
                .json(req),
        )
        .await
    }

    pub async fn execute_now(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json(self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/execute-now")))
            .await
    }

    // =========================================================
    // AI & Governance
    // =========================================================

    pub async fn ai_text2sql(
        &self,
        prompt: &str,
        db_type: &str,
    ) -> CoreResult<serde_json::Value> {
        self.send_json(
            self.prepare(Method::POST, "/api/v1/ai/text2sql")
                .json(&AiText2SqlRequest {
                    prompt: prompt.to_string(),
                    db_type: db_type.to_string(),
                }),
        )
        .await
    }

    pub async fn ai_optimize(&self, sql: &str) -> CoreResult<String> {
        self.ai_sql_endpoint("/api/v1/ai/optimize", sql).await
    }

    pub async fn ai_explain(&self, sql: &str) -> CoreResult<String> {
        self.ai_sql_endpoint("/api/v1/ai/explain", sql).await
    }

    pub async fn ai_rewrite(&self, sql: &str) -> CoreResult<String> {
        self.ai_sql_endpoint("/api/v1/ai/rewrite", sql).await
    }

    pub async fn ai_risk(&self, sql: &str) -> CoreResult<String> {
        self.ai_sql_endpoint("/api/v1/ai/risk", sql).await
    }

    pub async fn ai_explain_plan(&self, sql: &str) -> CoreResult<String> {
        self.ai_sql_endpoint("/api/v1/ai/explain-plan", sql).await
    }

    async fn ai_sql_endpoint(&self, path: &str, sql: &str) -> CoreResult<String> {
        self.send_json(self.prepare(Method::POST, path).json(&AiSqlRequest {
            sql: sql.to_string(),
        }))
        .await
    }

    pub async fn ai_dba_ask(&self, question: &str) -> CoreResult<String> {
        #[derive(Serialize)]
        struct AskReq<'a> {
            question: &'a str,
        }
        self.send_json(
            self.prepare(Method::POST, "/api/v1/ai-dba/ask")
                .json(&AskReq { question }),
        )
        .await
    }

    pub async fn masking_rules(
        &self,
        instance_id: Option<i64>,
        db_name: Option<&str>,
        table_name: Option<&str>,
    ) -> CoreResult<Vec<MaskingRuleDto>> {
        let mut req = self.prepare(Method::GET, "/api/v1/masking-rule/list");
        if let Some(id) = instance_id {
            req = req.query(&[("instanceId", id.to_string())]);
        }
        if let Some(db) = db_name.filter(|s| !s.is_empty()) {
            req = req.query(&[("dbName", db)]);
        }
        if let Some(tbl) = table_name.filter(|s| !s.is_empty()) {
            req = req.query(&[("tableName", tbl)]);
        }
        self.send_json(req).await
    }

    pub async fn generate_inspection(
        &self,
        instance_id: i64,
    ) -> CoreResult<serde_json::Value> {
        self.send_json(
            self.prepare(Method::POST, "/api/v1/inspection/generate")
                .query(&[("instanceId", instance_id.to_string())]),
        )
        .await
    }
}

fn is_loopback_url(parsed: &Url) -> bool {
    match parsed.host() {
        Some(Host::Domain(d)) => d.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(ip)) => ip.is_loopback(),
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

fn is_rfc1918_ipv4_url(parsed: &Url) -> bool {
    match parsed.host() {
        Some(Host::Ipv4(ip)) => {
            let [a, b, _, _] = ip.octets();
            a == 10 || (a == 172 && (16..=31).contains(&b)) || (a == 192 && b == 168)
        }
        _ => false,
    }
}

fn validate_base_url(raw: &str, allow_insecure_lan_http: bool) -> CoreResult<String> {
    let trimmed = raw.trim().trim_end_matches('/');
    let parsed = Url::parse(trimmed)
        .map_err(|e| CoreError::InvalidConfig(format!("无效的 Pacer 服务端 URL: {e}")))?;
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(CoreError::InvalidConfig(
            "安全限制：Pacer 服务端 URL 不允许嵌入账号密码".to_string(),
        ));
    }
    if parsed.host().is_none() {
        return Err(CoreError::InvalidConfig(
            "Pacer 服务端 URL 缺少主机名".to_string(),
        ));
    }
    match parsed.scheme() {
        "https" => {}
        "http" => {
            let allowed = is_loopback_url(&parsed)
                || (allow_insecure_lan_http && is_rfc1918_ipv4_url(&parsed));
            if !allowed {
                if allow_insecure_lan_http {
                    return Err(CoreError::InvalidConfig(
                        "安全限制：启用内网 HTTP 选项时仅允许本机回环或 RFC1918 私有 IPv4 地址 (10.x / 172.16-31.x / 192.168.x)，公网 IP 与域名必须使用 HTTPS"
                            .to_string(),
                    ));
                }
                return Err(CoreError::InvalidConfig(
                    "安全限制：非本机 Pacer 服务端必须使用 HTTPS 协议（仅 localhost/127.0.0.1/[::1] 默认允许 HTTP）"
                        .to_string(),
                ));
            }
        }
        other => {
            return Err(CoreError::InvalidConfig(format!(
                "不支持的 Pacer 服务端协议: {other}"
            )));
        }
    }
    Ok(trimmed.to_string())
}

async fn read_body_bounded(mut resp: Response) -> CoreResult<String> {
    if let Some(cl) = resp.content_length() {
        if cl > MAX_PACER_RESPONSE_BYTES as u64 {
            return Err(CoreError::Transport(format!(
                "Pacer 服务端响应体过大 ({cl} bytes，安全上限 {} MB)",
                MAX_PACER_RESPONSE_BYTES / (1024 * 1024)
            )));
        }
    }
    let mut raw = Vec::new();
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|err| CoreError::Transport(format!("failed reading response body: {err}")))?
    {
        if raw.len().saturating_add(chunk.len()) > MAX_PACER_RESPONSE_BYTES {
            return Err(CoreError::Transport(format!(
                "Pacer 服务端响应体超过 {} MB 安全上限",
                MAX_PACER_RESPONSE_BYTES / (1024 * 1024)
            )));
        }
        raw.extend_from_slice(&chunk);
    }
    String::from_utf8(raw)
        .map_err(|err| CoreError::ParseError(format!("Pacer 响应非有效 UTF-8: {err}")))
}

/// Strictly validates a ticket/resource identifier to prevent URL path traversal (`../`) or query injection.
fn validate_resource_id(id: &str) -> CoreResult<String> {
    let trimmed = id.trim();
    if trimmed.is_empty() || trimmed.len() > 128 || trimmed == "." || trimmed == ".." {
        return Err(CoreError::InvalidConfig(format!("非法的资源标识 ID: '{id}'")));
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    {
        return Err(CoreError::InvalidConfig(format!(
            "安全限制：资源标识 ID 包含非法字符: '{id}'"
        )));
    }
    Ok(encode_path_segment(trimmed))
}

fn validate_path_segment(raw: &str, label: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." || trimmed.contains('\0') {
        return Err(CoreError::InvalidConfig(format!("非法的 {label}: '{raw}'")));
    }
    Ok(encode_path_segment(trimmed))
}

/// Percent-encodes a URL path segment strictly per RFC 3986 unreserved characters.
fn encode_path_segment(raw: &str) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(raw.len());
    for &b in raw.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(b as char);
        } else {
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

fn extract_error_msg(body: &str) -> String {
    serde_json::from_str::<ApiResult<serde_json::Value>>(body)
        .ok()
        .and_then(|r| r.message)
        .unwrap_or_else(|| body.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    #[test]
    fn test_r8_base_url_https_and_loopback_policy() {
        assert!(PacerClient::new("https://pacer.internal.example.com").is_ok());
        assert!(PacerClient::new("http://localhost:8080").is_ok());
        assert!(PacerClient::new("http://127.0.0.1:8080").is_ok());
        assert!(PacerClient::new("http://[::1]:8080").is_ok());

        // Plaintext HTTP to remote hosts and embedded credentials must be rejected by default.
        assert!(PacerClient::new("http://pacer.internal.example.com").is_err());
        assert!(PacerClient::new("http://10.0.0.5:8080").is_err());
        assert!(PacerClient::new("https://user:pass@pacer.internal.example.com").is_err());
        assert!(PacerClient::new("ftp://pacer.internal.example.com").is_err());
    }

    #[test]
    fn test_rm9_explicit_lan_http_opt_in_restricted_to_rfc1918_ipv4() {
        // Explicit opt-in allows RFC1918 private IPv4 literals only.
        let c10 = PacerClient::new_with_options("http://10.0.0.5:8080", true).unwrap();
        assert!(c10.allow_insecure_lan_http());
        assert!(PacerClient::new_with_options("http://172.16.0.10:8080", true).is_ok());
        assert!(PacerClient::new_with_options("http://172.31.255.1:8080", true).is_ok());
        assert!(PacerClient::new_with_options("http://192.168.1.50:8080", true).is_ok());

        // Opt-in disabled still rejects RFC1918 plaintext HTTP.
        assert!(PacerClient::new_with_options("http://10.0.0.5:8080", false).is_err());
        assert!(PacerClient::new_with_options("http://192.168.1.50:8080", false).is_err());

        // Non-RFC1918 IPs (public, link-local IMDS, 172.15/172.32, IPv6-mapped) and domains
        // remain strictly rejected over plaintext HTTP even with opt-in enabled.
        assert!(PacerClient::new_with_options("http://172.15.0.1:8080", true).is_err());
        assert!(PacerClient::new_with_options("http://172.32.0.1:8080", true).is_err());
        assert!(PacerClient::new_with_options("http://169.254.169.254/latest", true).is_err());
        assert!(PacerClient::new_with_options("http://8.8.8.8:8080", true).is_err());
        assert!(PacerClient::new_with_options("http://pacer.internal.example.com", true).is_err());
        assert!(PacerClient::new_with_options("http://[::ffff:10.0.0.5]:8080", true).is_err());
    }

    #[test]
    fn test_r8_resource_id_validation_and_rfc3986_encoding() {
        assert_eq!(validate_resource_id("12345").unwrap(), "12345");
        assert_eq!(validate_resource_id("tkt_2026-01.a").unwrap(), "tkt_2026-01.a");
        assert!(validate_resource_id("../admin").is_err());
        assert!(validate_resource_id("1/../../users").is_err());
        assert!(validate_resource_id("1?approve=true").is_err());
        assert!(validate_resource_id("..").is_err());
        assert!(validate_resource_id("").is_err());

        assert_eq!(encode_path_segment("my db/a+b"), "my%20db%2Fa%2Bb");
        assert!(validate_path_segment("..", "table").is_err());
    }

    #[tokio::test]
    async fn test_r8_disables_redirects_and_caps_response_size() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            for _ in 0..2 {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                let mut buf = [0u8; 1024];
                let n = sock.read(&mut buf).await.unwrap_or(0);
                let req_text = String::from_utf8_lossy(&buf[..n]);
                if req_text.contains("/redirect") || req_text.contains("/api/v1/ticket/list") {
                    let resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:9999/evil\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    let _ = sock.write_all(resp.as_bytes()).await;
                    let _ = sock.shutdown().await;
                } else {
                    // Advertise >16 MB body to verify early rejection without OOM.
                    let resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 20000000\r\nConnection: close\r\n\r\n";
                    let _ = sock.write_all(resp.as_bytes()).await;
                    let _ = sock.shutdown().await;
                }
            }
        });

        let client = PacerClient::new(format!("http://127.0.0.1:{}", addr.port())).unwrap();
        let redir_err = client.list_tickets().await.unwrap_err();
        assert!(redir_err.to_string().contains("重定向"));

        let size_err = client.list_instances().await.unwrap_err();
        assert!(size_err.to_string().contains("上限"));

        server.abort();
    }
}
