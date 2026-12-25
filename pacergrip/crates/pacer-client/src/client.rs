use std::collections::BTreeMap;
use std::path::Path;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use reqwest::multipart::{Form, Part};
use reqwest::{redirect::Policy, Client, Method, RequestBuilder, Response};
use serde::de::DeserializeOwned;
use serde::Serialize;
use url::{Host, Url};

use pacer_core::{CoreError, CoreResult};

const MAX_PACER_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
pub const MAX_DRIVER_JAR_BYTES: u64 = 64 * 1024 * 1024;

use crate::types::{
    AiSqlRequest, AiText2SqlRequest, ApiResult, ApprovalActionRequest, ClientBackupDownloadDto,
    ClientBackupMetaDto, ClientBackupUploadRequest, ClientChangeRecordRequest, DbSchemaDetailDto,
    DbSessionDto, DbVariableDto, DbaFeedbackRequest, DesktopAuditSyncEntry,
    DesktopAuditSyncRequest, DesktopAuditSyncResultDto, DesktopMdmPolicy, DryRunResultDto,
    EnterpriseProvidersDto, ForwardProdTicketRequest, ForwardProdTicketResultDto, LoginRequest,
    LoginResponse, ManagedQueryRequest, MaskingRuleDto, NonProdGovernancePolicyDto, PacerInstance,
    PageResultDto, PendingApprovalDto, PublicConfigDto, QrLoginDto, RescheduleTicketRequest,
    ResubmitTicketRequest, RoutingPreviewRequest, SaveInstancePayload, ServerDriverBindRequest,
    ServerDriverOverviewDto, ServerDriverReloadResultDto, ServerDriverTestRequest,
    ServerDriverTestResultDto, ServerDriverUploadResultDto, SqlAuditCheckRequest, SqlQueryRequest,
    SqlQueryResultDto, SqlTicketDto, SubmitTicketRequest, TestConnectionParamsRequest,
    TestConnectionResultDto, TicketOperationLogDto, TicketStatusCountsDto, TicketWorkbenchItemDto,
    TicketWorkbenchResponseDto, UserInfoDto,
};

/// Async HTTP SDK for `wmsir/Pacer` (`wmDB`) governance platform.
#[derive(Clone)]
pub struct PacerClient {
    http: Client,
    base_url: String,
    allow_insecure_lan_http: bool,
    token: Arc<RwLock<Option<String>>>,
    refresh_token: Arc<RwLock<Option<String>>>,
    refresh_lock: Arc<tokio::sync::Mutex<()>>,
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
            refresh_token: Arc::new(RwLock::new(None)),
            refresh_lock: Arc::new(tokio::sync::Mutex::new(())),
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

    pub fn set_refresh_token(&self, refresh_token: Option<String>) {
        if let Ok(mut guard) = self.refresh_token.write() {
            *guard = refresh_token;
        }
    }

    pub fn refresh_token(&self) -> Option<String> {
        self.refresh_token.read().ok().and_then(|g| g.clone())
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
        req = req.header("X-Pacer-Client", "desktop");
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
            CoreError::ParseError(format!(
                "invalid Pacer JSON response: {err}; body={}",
                truncate_snippet(&body, 512)
            ))
        })?;
        envelope.into_result()
    }

    async fn send_json_with_refresh<T, F>(&self, build_req: F) -> CoreResult<T>
    where
        T: DeserializeOwned,
        F: Fn() -> RequestBuilder,
    {
        match self.send_json(build_req()).await {
            Err(CoreError::AuthRequired(msg)) if self.refresh_token().is_some() => {
                if self.try_refresh_tokens().await.is_ok() {
                    self.send_json(build_req()).await
                } else {
                    Err(CoreError::AuthRequired(msg))
                }
            }
            other => other,
        }
    }

    async fn send_empty_with_refresh<F>(&self, build_req: F) -> CoreResult<()>
    where
        F: Fn() -> RequestBuilder,
    {
        match self.send_empty(build_req()).await {
            Err(CoreError::AuthRequired(msg)) if self.refresh_token().is_some() => {
                if self.try_refresh_tokens().await.is_ok() {
                    self.send_empty(build_req()).await
                } else {
                    Err(CoreError::AuthRequired(msg))
                }
            }
            other => other,
        }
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
            CoreError::ParseError(format!(
                "invalid Pacer JSON response: {err}; body={}",
                truncate_snippet(&body, 512)
            ))
        })?;
        envelope.into_empty()
    }

    // =========================================================
    // Auth, Discovery, Refresh & QR Login
    // =========================================================

    pub async fn health(&self) -> CoreResult<serde_json::Value> {
        self.send_json(self.prepare(Method::GET, "/api/v1/auth/health"))
            .await
    }

    pub async fn public_config(&self) -> CoreResult<PublicConfigDto> {
        self.send_json(self.prepare(Method::GET, "/api/v1/auth/public-config"))
            .await
    }

    pub async fn enterprise_providers(&self) -> CoreResult<EnterpriseProvidersDto> {
        self.send_json(self.prepare(Method::GET, "/api/v1/auth/enterprise/providers"))
            .await
    }

    pub async fn send_sms_code(&self, phone: &str) -> CoreResult<serde_json::Value> {
        #[derive(Serialize)]
        struct Req<'a> {
            phone: &'a str,
        }
        self.send_json(
            self.prepare(Method::POST, "/api/v1/auth/send-code")
                .json(&Req { phone }),
        )
        .await
    }

    pub async fn login(&self, req: &LoginRequest) -> CoreResult<LoginResponse> {
        let resp: LoginResponse = self
            .send_json(self.prepare(Method::POST, "/api/v1/auth/login").json(req))
            .await?;
        if !resp.requires2fa && !resp.token.trim().is_empty() {
            self.set_token(Some(resp.token.clone()));
            if let Some(ref rt) = resp.refresh_token {
                if !rt.trim().is_empty() {
                    self.set_refresh_token(Some(rt.clone()));
                }
            }
        }
        Ok(resp)
    }

    pub async fn ldap_login(&self, username: &str, password: &str) -> CoreResult<LoginResponse> {
        #[derive(Serialize)]
        struct Req<'a> {
            username: &'a str,
            password: &'a str,
        }
        let resp: LoginResponse = self
            .send_json(
                self.prepare(Method::POST, "/api/v1/auth/ldap/login")
                    .json(&Req { username, password }),
            )
            .await?;
        if !resp.requires2fa && !resp.token.trim().is_empty() {
            self.set_token(Some(resp.token.clone()));
            if let Some(ref rt) = resp.refresh_token {
                if !rt.trim().is_empty() {
                    self.set_refresh_token(Some(rt.clone()));
                }
            }
        }
        Ok(resp)
    }

    pub async fn try_refresh_tokens(&self) -> CoreResult<LoginResponse> {
        let _guard = self.refresh_lock.lock().await;
        let Some(rt) = self.refresh_token() else {
            return Err(CoreError::AuthRequired("缺少刷新令牌，请重新登录".to_string()));
        };
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct RefreshReq<'a> {
            refresh_token: &'a str,
        }
        let mut req = self.http.request(Method::POST, self.endpoint("/api/v1/auth/refresh"));
        req = req.header("X-Tenant-Id", self.tenant_id());
        req = req.header("X-Pacer-Client", "desktop");
        let resp: LoginResponse = self.send_json(req.json(&RefreshReq { refresh_token: &rt })).await?;
        if resp.token.trim().is_empty() {
            return Err(CoreError::AuthRequired("刷新会话失败，请重新登录".to_string()));
        }
        self.set_token(Some(resp.token.clone()));
        self.set_refresh_token(resp.refresh_token.clone());
        Ok(resp)
    }

    pub async fn logout(&self) -> CoreResult<()> {
        #[derive(Serialize)]
        #[serde(rename_all = "camelCase")]
        struct LogoutBody {
            #[serde(skip_serializing_if = "Option::is_none")]
            refresh_token: Option<String>,
        }
        let body = LogoutBody {
            refresh_token: self.refresh_token(),
        };
        let res = self
            .send_empty(self.prepare(Method::POST, "/api/v1/auth/logout").json(&body))
            .await;
        self.set_token(None);
        self.set_refresh_token(None);
        res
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
        self.send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/auth/user-info"))
            .await
    }

    // =========================================================
    // Instances & Metadata
    // =========================================================

    pub async fn list_instances(&self) -> CoreResult<Vec<PacerInstance>> {
        self.send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/instance/list"))
            .await
    }

    pub async fn get_instance(&self, id: i64) -> CoreResult<PacerInstance> {
        self.send_json_with_refresh(|| self.prepare(Method::GET, &format!("/api/v1/instance/{id}")))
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
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/instance/{id}/test-connection"))
        })
        .await
    }

    pub async fn save_instance(&self, payload: &SaveInstancePayload) -> CoreResult<()> {
        self.send_empty_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/instance/save")
                .json(payload)
        })
        .await
    }

    pub async fn list_databases(&self, id: i64) -> CoreResult<Vec<String>> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, &format!("/api/v1/instance/{id}/databases"))
        })
        .await
    }

    pub async fn list_databases_detail(&self, id: i64) -> CoreResult<Vec<DbSchemaDetailDto>> {
        self.send_json_with_refresh(|| {
            self.prepare(
                Method::GET,
                &format!("/api/v1/instance/{id}/databases-detail"),
            )
        })
        .await
    }

    pub async fn list_tables(
        &self,
        id: i64,
        db_name: &str,
    ) -> CoreResult<Vec<BTreeMap<String, serde_json::Value>>> {
        let encoded_db = validate_path_segment(db_name, "database name")?;
        self.send_json_with_refresh(|| {
            self.prepare(
                Method::GET,
                &format!("/api/v1/instance/{id}/databases/{encoded_db}/tables"),
            )
        })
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
        self.send_json_with_refresh(|| {
            self.prepare(
                Method::GET,
                &format!("/api/v1/instance/{id}/databases/{encoded_db}/tables/{encoded_table}/columns"),
            )
        })
        .await
    }

    pub async fn get_table_ddl(
        &self,
        id: i64,
        db_name: &str,
        table_name: &str,
    ) -> CoreResult<String> {
        #[derive(serde::Deserialize)]
        struct DdlResp {
            #[serde(alias = "DDL", alias = "createSql", default)]
            ddl: String,
        }
        let encoded_db = validate_path_segment(db_name, "database name")?;
        let encoded_table = validate_path_segment(table_name, "table name")?;
        let res: DdlResp = self
            .send_json_with_refresh(|| {
                self.prepare(
                    Method::GET,
                    &format!("/api/v1/instance/{id}/databases/{encoded_db}/tables/{encoded_table}/ddl"),
                )
            })
            .await?;
        Ok(res.ddl)
    }

    pub async fn list_sessions(&self, id: i64) -> CoreResult<Vec<DbSessionDto>> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, &format!("/api/v1/instance/{id}/sessions"))
        })
        .await
    }

    pub async fn kill_session(&self, id: i64, process_id: i64) -> CoreResult<()> {
        self.send_empty_with_refresh(|| {
            self.prepare(
                Method::POST,
                &format!("/api/v1/instance/{id}/sessions/{process_id}/kill"),
            )
        })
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
        self.execute_query_with_timeout(req, None).await
    }

    pub async fn execute_query_with_timeout(
        &self,
        req: &SqlQueryRequest,
        timeout_sec: Option<u64>,
    ) -> CoreResult<SqlQueryResultDto> {
        let timeout = timeout_sec.map(|s| Duration::from_secs(s.clamp(5, 600)));
        self.send_json_with_refresh(|| {
            let mut b = self.prepare(Method::POST, "/api/v1/ticket/query").json(req);
            if let Some(t) = timeout {
                b = b.timeout(t);
            }
            b
        })
        .await
    }

    pub async fn execute_explain(&self, req: &SqlQueryRequest) -> CoreResult<SqlQueryResultDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/ticket/explain")
                .json(req)
        })
        .await
    }

    pub async fn audit_rules_check(
        &self,
        req: &SqlAuditCheckRequest,
    ) -> CoreResult<serde_json::Value> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/audit-rules/check")
                .json(req)
        })
        .await
    }

    pub async fn preview_workflow_routing(
        &self,
        req: &RoutingPreviewRequest,
    ) -> CoreResult<serde_json::Value> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/workflow/template/preview-routing")
                .json(req)
        })
        .await
    }

    /// Calls `POST /api/v1/ticket/dry-run` using `multipart/form-data` matching Spring `@RequestParam`.
    pub async fn dry_run(
        &self,
        instance_id: i64,
        db_name: Option<&str>,
        sql_text: &str,
    ) -> CoreResult<DryRunResultDto> {
        self.send_json_with_refresh(|| {
            let mut form = Form::new()
                .text("instanceId", instance_id.to_string())
                .text("sqlText", sql_text.to_string());
            if let Some(db) = db_name.filter(|s| !s.trim().is_empty()) {
                form = form.text("dbName", db.to_string());
            }
            self.prepare(Method::POST, "/api/v1/ticket/dry-run")
                .multipart(form)
        })
        .await
    }

    /// Calls `POST /api/v1/ticket/submit` using `multipart/form-data` matching Spring `@RequestParam`.
    pub async fn submit_ticket(&self, req: &SubmitTicketRequest) -> CoreResult<SqlTicketDto> {
        self.send_json_with_refresh(|| {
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
            if req.record_only == Some(true) {
                form = form.text("recordOnly", "true");
            }

            self.prepare(Method::POST, "/api/v1/ticket/submit")
                .multipart(form)
        })
        .await
    }

    /// Calls `GET /api/v1/config/non-prod-policy` (falls back cleanly to defaults on older servers).
    pub async fn get_non_prod_policy(&self) -> CoreResult<NonProdGovernancePolicyDto> {
        match self
            .send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/config/non-prod-policy"))
            .await
        {
            Ok(p) => Ok(p),
            Err(CoreError::Transport(m)) if m.contains("404") => {
                Ok(NonProdGovernancePolicyDto::default())
            }
            Err(CoreError::ApiError { code, .. }) if code == "404" => {
                Ok(NonProdGovernancePolicyDto::default())
            }
            Err(e) => Err(e),
        }
    }

    /// Calls `POST /api/v1/config/non-prod-policy` (Admin / DBA only).
    pub async fn update_non_prod_policy(
        &self,
        dto: &NonProdGovernancePolicyDto,
    ) -> CoreResult<NonProdGovernancePolicyDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/config/non-prod-policy")
                .json(dto)
        })
        .await
    }

    /// Calls `POST /api/v1/ticket/record-change` to record a non-production (DEV/SIT/UAT/TEST/LOCAL)
    /// client modification as auto-approved change history.
    pub async fn record_client_change(
        &self,
        req: &ClientChangeRecordRequest,
    ) -> CoreResult<SqlTicketDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/ticket/record-change")
                .json(req)
        })
        .await
    }

    pub async fn pending_approvals(&self) -> CoreResult<Vec<PendingApprovalDto>> {
        self.send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/ticket/pending-approvals"))
            .await
    }

    pub async fn list_tickets(&self) -> CoreResult<Vec<SqlTicketDto>> {
        self.send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/ticket/list"))
            .await
    }

    /// Calls `GET /api/v1/ticket/workbench` (with seamless fallback to `/list` on older servers).
    pub async fn ticket_workbench(
        &self,
        page: u32,
        size: u32,
        scope: &str,
        status: Option<&str>,
        instance_id: Option<i64>,
        keyword: Option<&str>,
    ) -> CoreResult<TicketWorkbenchResponseDto> {
        let mut params: Vec<(String, String)> = vec![
            ("page".to_string(), page.max(1).to_string()),
            ("size".to_string(), size.clamp(1, 100).to_string()),
            ("scope".to_string(), scope.to_string()),
        ];
        if let Some(st) = status.filter(|s| !s.trim().is_empty()) {
            params.push(("status".to_string(), st.trim().to_string()));
        }
        if let Some(iid) = instance_id {
            params.push(("instanceId".to_string(), iid.to_string()));
        }
        if let Some(kw) = keyword.filter(|s| !s.trim().is_empty()) {
            params.push(("keyword".to_string(), kw.trim().to_string()));
        }
        match self
            .send_json_with_refresh(|| {
                self.prepare(Method::GET, "/api/v1/ticket/workbench")
                    .query(&params)
            })
            .await
        {
            Ok(resp) => Ok(resp),
            Err(CoreError::Transport(msg)) if msg.contains("404") => {
                // Backward-compatible fallback for older Pacer servers without `/workbench`
                let list = self.list_tickets().await?;
                let total = list.len() as u64;
                let records = list
                    .into_iter()
                    .map(|t| TicketWorkbenchItemDto {
                        id: t.id,
                        business_key: t.business_key,
                        instance_id: t.instance_id,
                        instance_name: t.instance_id.map(|id| format!("实例 #{id}")),
                        env: None,
                        db_type: None,
                        db_name: t.db_name,
                        ticket_type: t.ticket_type,
                        status: t.status,
                        risk_level: t.risk_level,
                        reason: t.reason,
                        applicant_id_card: t.applicant_id_card,
                        applicant_name: t.applicant_name,
                        workflow_template_name: t.workflow_template_name,
                        execution_window: t.execution_window,
                        create_time: t.create_time,
                        affect_rows: None,
                        current_stage_index: 1,
                        approved_stages: 0,
                        total_stages: 1,
                        current_stage_name: None,
                        current_approver_role: None,
                        can_approve: false,
                        can_reject: false,
                        can_execute_now: false,
                        can_withdraw: false,
                        can_cancel: false,
                        can_resubmit: false,
                        can_urge: false,
                    })
                    .collect();
                Ok(TicketWorkbenchResponseDto {
                    records,
                    total,
                    current: 1,
                    size: total.max(1),
                    pages: 1,
                    status_counts: TicketStatusCountsDto {
                        all: total,
                        ..Default::default()
                    },
                    data_scope: None,
                })
            }
            Err(e) => Err(e),
        }
    }

    pub async fn ticket_detail(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, &format!("/api/v1/ticket/{safe_id}/detail"))
        })
        .await
    }

    pub async fn execution_progress(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(
                Method::GET,
                &format!("/api/v1/ticket/{safe_id}/execution-progress"),
            )
        })
        .await
    }

    pub async fn ticket_download_url(&self, id: &str) -> CoreResult<String> {
        #[derive(serde::Deserialize)]
        struct UrlWrap {
            url: String,
        }
        let safe_id = validate_resource_id(id)?;
        let res: UrlWrap = self
            .send_json_with_refresh(|| {
                self.prepare(
                    Method::GET,
                    &format!("/api/v1/ticket/{safe_id}/download-url"),
                )
            })
            .await?;
        Ok(res.url)
    }

    pub async fn ticket_logs(&self, id: &str) -> CoreResult<Vec<TicketOperationLogDto>> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, &format!("/api/v1/ticket/{safe_id}/logs"))
        })
        .await
    }

    pub async fn approve_ticket(
        &self,
        id: &str,
        req: &ApprovalActionRequest,
    ) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/approve"))
                .json(req)
        })
        .await
    }

    pub async fn reject_ticket(&self, id: &str, comment: Option<&str>) -> CoreResult<()> {
        let safe_id = validate_resource_id(id)?;
        let body = ApprovalActionRequest {
            execution_mode: None,
            scheduled_time: None,
            batch_size: None,
            interval_ms: None,
            comment: comment.map(str::to_string),
        };
        self.send_empty_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/reject"))
                .json(&body)
        })
        .await
    }

    pub async fn submit_dba_feedback(
        &self,
        id: &str,
        req: &DbaFeedbackRequest,
    ) -> CoreResult<()> {
        let safe_id = validate_resource_id(id)?;
        self.send_empty_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/feedback"))
                .json(req)
        })
        .await
    }

    pub async fn execute_now(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/execute-now"))
        })
        .await
    }

    pub async fn withdraw_ticket(&self, id: &str) -> CoreResult<SqlTicketDto> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/withdraw"))
        })
        .await
    }

    pub async fn terminate_ticket(
        &self,
        id: &str,
        reason: Option<&str>,
    ) -> CoreResult<SqlTicketDto> {
        #[derive(Serialize)]
        struct Body<'a> {
            reason: &'a str,
        }
        let safe_id = validate_resource_id(id)?;
        let msg = reason.unwrap_or("业务需要终止工单");
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/terminate"))
                .json(&Body { reason: msg })
        })
        .await
    }

    pub async fn urge_ticket(
        &self,
        id: &str,
        reason: Option<&str>,
    ) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        let mut body = BTreeMap::new();
        if let Some(r) = reason.filter(|s| !s.trim().is_empty()) {
            body.insert("reason", r);
        }
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/urge"))
                .json(&body)
        })
        .await
    }

    pub async fn resubmit_ticket(
        &self,
        id: &str,
        req: &ResubmitTicketRequest,
    ) -> CoreResult<SqlTicketDto> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/resubmit"))
                .json(req)
        })
        .await
    }

    pub async fn reschedule_ticket(
        &self,
        id: &str,
        req: &RescheduleTicketRequest,
    ) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/reschedule"))
                .json(req)
        })
        .await
    }

    pub async fn cancel_ticket(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/cancel"))
        })
        .await
    }

    pub async fn resume_ticket(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, &format!("/api/v1/ticket/{safe_id}/resume"))
        })
        .await
    }

    pub async fn skip_and_resume_ticket(&self, id: &str) -> CoreResult<serde_json::Value> {
        let safe_id = validate_resource_id(id)?;
        self.send_json_with_refresh(|| {
            self.prepare(
                Method::POST,
                &format!("/api/v1/ticket/{safe_id}/skip-and-resume"),
            )
        })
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

    // =========================================================
    // Server Dynamic Driver Hot-Swap Management
    // =========================================================

    pub async fn list_server_drivers(&self) -> CoreResult<ServerDriverOverviewDto> {
        self.send_json_with_refresh(|| self.prepare(Method::GET, "/api/v1/drivers"))
            .await
    }

    pub async fn reload_server_drivers(&self) -> CoreResult<ServerDriverReloadResultDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/drivers/reload")
                .timeout(Duration::from_secs(60))
        })
        .await
    }

    pub async fn upload_server_driver(
        &self,
        file_path: &Path,
        db_type: Option<&str>,
        driver_class_name: Option<&str>,
    ) -> CoreResult<ServerDriverUploadResultDto> {
        let raw_name = file_path
            .file_name()
            .and_then(|n| n.to_str())
            .ok_or_else(|| CoreError::InvalidConfig("无效的驱动文件路径".to_string()))?;
        let file_name = validate_driver_jar_filename(raw_name)?;

        let path_owned = file_path.to_path_buf();
        let bytes = tokio::task::spawn_blocking(move || -> CoreResult<Vec<u8>> {
            let meta = std::fs::metadata(&path_owned).map_err(|e| {
                CoreError::InvalidConfig(format!("无法读取驱动文件元数据: {e}"))
            })?;
            if !meta.is_file() {
                return Err(CoreError::InvalidConfig("所选路径不是普通文件".to_string()));
            }
            if meta.len() == 0 {
                return Err(CoreError::InvalidConfig("驱动包文件不能为空".to_string()));
            }
            if meta.len() > MAX_DRIVER_JAR_BYTES {
                return Err(CoreError::InvalidConfig(format!(
                    "驱动包大小超过 64MB 安全上限（当前 {:.1} MB）",
                    (meta.len() as f64) / (1024.0 * 1024.0)
                )));
            }
            let buf = std::fs::read(&path_owned)
                .map_err(|e| CoreError::Transport(format!("读取本地驱动文件失败: {e}")))?;
            if buf.len() < 4 || &buf[..4] != b"PK\x03\x04" {
                return Err(CoreError::InvalidConfig(
                    "文件内容不是有效的 .jar 压缩归档（缺少标准归档文件头）".to_string(),
                ));
            }
            Ok(buf)
        })
        .await
        .map_err(|e| CoreError::Transport(format!("读取本地驱动文件任务失败: {e}")))??;

        let db_type_owned = db_type
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let driver_class_owned = driver_class_name
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);

        self.send_json_with_refresh(|| {
            let part = Part::bytes(bytes.clone())
                .file_name(file_name.clone())
                .mime_str("application/java-archive")
                .unwrap_or_else(|_| Part::bytes(bytes.clone()).file_name(file_name.clone()));
            let mut form = Form::new().part("file", part);
            if let Some(ref dt) = db_type_owned {
                form = form.text("dbType", dt.clone());
            }
            if let Some(ref cls) = driver_class_owned {
                form = form.text("driverClassName", cls.clone());
            }
            self.prepare(Method::POST, "/api/v1/drivers/upload")
                .timeout(Duration::from_secs(120))
                .multipart(form)
        })
        .await
    }

    pub async fn bind_server_driver(
        &self,
        db_type: &str,
        jar_file_name: Option<&str>,
        driver_class_name: Option<&str>,
    ) -> CoreResult<ServerDriverOverviewDto> {
        let dt = db_type.trim();
        if dt.is_empty() {
            return Err(CoreError::InvalidConfig("目标数据库类型不能为空".to_string()));
        }
        let clean_jar = match jar_file_name.map(str::trim).filter(|s| !s.is_empty()) {
            Some(name) => validate_driver_jar_filename(name)?,
            None => String::new(),
        };
        let payload = ServerDriverBindRequest {
            db_type: dt.to_string(),
            jar_file_name: clean_jar,
            driver_class_name: driver_class_name
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string),
        };
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/drivers/bind")
                .json(&payload)
        })
        .await
    }

    pub async fn delete_server_driver(
        &self,
        file_name: &str,
    ) -> CoreResult<ServerDriverOverviewDto> {
        let safe_name = validate_driver_jar_filename(file_name)?;
        let encoded = encode_path_segment(&safe_name);
        self.send_json_with_refresh(|| {
            self.prepare(Method::DELETE, &format!("/api/v1/drivers/{encoded}"))
        })
        .await
    }

    pub async fn test_server_driver(
        &self,
        db_type: &str,
        jdbc_url: Option<&str>,
        username: Option<&str>,
        password: Option<&str>,
    ) -> CoreResult<ServerDriverTestResultDto> {
        let dt = db_type.trim();
        if dt.is_empty() {
            return Err(CoreError::InvalidConfig("目标数据库类型不能为空".to_string()));
        }
        let payload = ServerDriverTestRequest {
            db_type: dt.to_string(),
            jdbc_url: jdbc_url
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string),
            username: username
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(str::to_string),
            password: password.filter(|s| !s.is_empty()).map(str::to_string),
        };
        self.send_json_with_refresh(|| {
            self.prepare(Method::POST, "/api/v1/drivers/test")
                .timeout(Duration::from_secs(30))
                .json(&payload)
        })
        .await
    }

    pub async fn get_client_backup_meta(&self) -> CoreResult<ClientBackupMetaDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, "/api/v1/user/client-backup/meta")
                .timeout(Duration::from_secs(20))
        })
        .await
    }

    pub async fn upload_client_backup(
        &self,
        req: &ClientBackupUploadRequest,
    ) -> CoreResult<ClientBackupMetaDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::PUT, "/api/v1/user/client-backup")
                .timeout(Duration::from_secs(45))
                .json(req)
        })
        .await
    }

    pub async fn download_client_backup(&self) -> CoreResult<ClientBackupDownloadDto> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::GET, "/api/v1/user/client-backup")
                .timeout(Duration::from_secs(45))
        })
        .await
    }

    pub async fn delete_client_backup(&self) -> CoreResult<serde_json::Value> {
        self.send_json_with_refresh(|| {
            self.prepare(Method::DELETE, "/api/v1/user/client-backup")
                .timeout(Duration::from_secs(20))
        })
        .await
    }

    // =========================================================
    // Enterprise Desktop MDM Policy, Managed Gateway, Audit Sync & PROD Forward
    // =========================================================

    /// Fetches enterprise desktop MDM governance policy (`GET /api/v1/desktop/mdm-policy`).
    /// Falls back cleanly to permissive standalone defaults on older servers returning 404.
    pub async fn fetch_desktop_mdm_policy(&self) -> CoreResult<DesktopMdmPolicy> {
        match self
            .send_json_with_refresh::<DesktopMdmPolicy, _>(|| {
                self.prepare(Method::GET, "/api/v1/desktop/mdm-policy")
            })
            .await
        {
            Ok(mut policy) => {
                policy.enterprise_managed_active = true;
                Ok(policy)
            }
            Err(err) if is_not_found_error(&err) => Ok(DesktopMdmPolicy::default()),
            Err(err) => Err(err),
        }
    }

    /// Lists credential-stripped enterprise managed instances (`GET /api/v1/desktop/managed/instances`).
    pub async fn managed_list_instances(&self) -> CoreResult<Vec<PacerInstance>> {
        match self
            .send_json_with_refresh::<Vec<PacerInstance>, _>(|| {
                self.prepare(Method::GET, "/api/v1/desktop/managed/instances")
            })
            .await
        {
            Ok(list) => Ok(list),
            Err(err) if is_not_found_error(&err) => self.list_instances().await,
            Err(err) => Err(err),
        }
    }

    /// Lists databases for a managed instance via enterprise gateway (`GET /api/v1/desktop/managed/instances/{id}/databases`).
    pub async fn managed_list_databases(&self, id: i64) -> CoreResult<Vec<String>> {
        match self
            .send_json_with_refresh::<Vec<serde_json::Value>, _>(|| {
                self.prepare(
                    Method::GET,
                    &format!("/api/v1/desktop/managed/instances/{id}/databases"),
                )
            })
            .await
        {
            Ok(raw) => Ok(normalize_string_list_values(raw, &["dbName", "name", "database", "Database"])),
            Err(err) if is_not_found_error(&err) => self.list_databases(id).await,
            Err(err) => Err(err),
        }
    }

    /// Lists tables for a managed instance database (`GET /api/v1/desktop/managed/instances/{id}/databases/{db}/tables`).
    pub async fn managed_list_tables(
        &self,
        id: i64,
        db_name: &str,
    ) -> CoreResult<Vec<BTreeMap<String, serde_json::Value>>> {
        let encoded_db = validate_path_segment(db_name, "database name")?;
        match self
            .send_json_with_refresh::<Vec<serde_json::Value>, _>(|| {
                self.prepare(
                    Method::GET,
                    &format!("/api/v1/desktop/managed/instances/{id}/databases/{encoded_db}/tables"),
                )
            })
            .await
        {
            Ok(raw) => Ok(normalize_table_or_column_rows(raw, "tableName")),
            Err(err) if is_not_found_error(&err) => self.list_tables(id, db_name).await,
            Err(err) => Err(err),
        }
    }

    /// Lists columns for a managed instance table (`GET /api/v1/desktop/managed/instances/{id}/databases/{db}/tables/{table}/columns`).
    pub async fn managed_get_columns(
        &self,
        id: i64,
        db_name: &str,
        table_name: &str,
    ) -> CoreResult<Vec<BTreeMap<String, serde_json::Value>>> {
        let encoded_db = validate_path_segment(db_name, "database name")?;
        let encoded_table = validate_path_segment(table_name, "table name")?;
        match self
            .send_json_with_refresh::<Vec<serde_json::Value>, _>(|| {
                self.prepare(
                    Method::GET,
                    &format!(
                        "/api/v1/desktop/managed/instances/{id}/databases/{encoded_db}/tables/{encoded_table}/columns"
                    ),
                )
            })
            .await
        {
            Ok(raw) => Ok(normalize_table_or_column_rows(raw, "columnName")),
            Err(err) if is_not_found_error(&err) => self.list_columns(id, db_name, table_name).await,
            Err(err) => Err(err),
        }
    }

    /// Executes a read-only query through the enterprise managed gateway (`POST /api/v1/desktop/managed/query`)
    /// with server-side AST masking, side-channel protection, and sensitive row budget enforcement.
    pub async fn managed_execute_query(
        &self,
        req: &ManagedQueryRequest,
    ) -> CoreResult<SqlQueryResultDto> {
        self.managed_execute_query_with_timeout(req, None).await
    }

    pub async fn managed_execute_query_with_timeout(
        &self,
        req: &ManagedQueryRequest,
        timeout_sec: Option<u64>,
    ) -> CoreResult<SqlQueryResultDto> {
        let timeout = timeout_sec.map(|s| Duration::from_secs(s.clamp(5, 600)));
        match self
            .send_json_with_refresh::<SqlQueryResultDto, _>(|| {
                let mut b = self
                    .prepare(Method::POST, "/api/v1/desktop/managed/query")
                    .json(req);
                if let Some(t) = timeout {
                    b = b.timeout(t);
                }
                b
            })
            .await
        {
            Ok(res) => Ok(res),
            Err(err) if is_not_found_error(&err) => {
                let fallback = SqlQueryRequest {
                    instance_id: req.instance_id,
                    db_name: req.db_name.clone(),
                    sql: req.sql.clone(),
                    limit: req.limit.or(req.page_size),
                };
                self.execute_query_with_timeout(&fallback, timeout_sec).await
            }
            Err(err) => Err(err),
        }
    }

    /// Syncs redacted local desktop audit entries into Pacer Server tamper-evident audit chain
    /// (`POST /api/v1/desktop/audit/sync`).
    pub async fn sync_audit_entries(
        &self,
        entries: &[DesktopAuditSyncEntry],
    ) -> CoreResult<DesktopAuditSyncResultDto> {
        let payload = DesktopAuditSyncRequest {
            entries: entries.to_vec(),
        };
        let mut res: DesktopAuditSyncResultDto = self
            .send_json_with_refresh(|| {
                self.prepare(Method::POST, "/api/v1/desktop/audit/sync")
                    .timeout(Duration::from_secs(30))
                    .json(&payload)
            })
            .await?;
        if res.synced_count == 0 && !entries.is_empty() && res.skipped_count < entries.len() {
            res.synced_count = entries.len().saturating_sub(res.skipped_count);
        }
        Ok(res)
    }

    /// Forwards an intercepted PROD DML/DDL/Admin change script directly into Pacer Server Web
    /// approval workflow (`POST /api/v1/desktop/managed/forward-ticket`).
    pub async fn forward_prod_ticket(
        &self,
        req: &ForwardProdTicketRequest,
    ) -> CoreResult<ForwardProdTicketResultDto> {
        match self
            .send_json_with_refresh(|| {
                self.prepare(Method::POST, "/api/v1/desktop/managed/forward-ticket")
                    .timeout(Duration::from_secs(30))
                    .json(req)
            })
            .await
        {
            Ok(res) => Ok(res),
            Err(err) if is_not_found_error(&err) => {
                let ticket_type = match req.action_category.as_deref() {
                    Some("DdlAlter") => Some("DDL_CHANGE".to_string()),
                    Some("WriteDml") => Some("DML_CHANGE".to_string()),
                    _ => Some("SQL_AUDIT".to_string()),
                };
                let submit_req = SubmitTicketRequest {
                    instance_id: req.instance_id,
                    db_name: req.db_name.clone(),
                    ticket_type,
                    reason: req
                        .reason
                        .clone()
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or_else(|| "桌面端生产变更自动转交审批工单".to_string()),
                    sql_text: req.sql_text.clone(),
                    expected_rows: None,
                    rollback_sql_text: req.rollback_sql_text.clone(),
                    custom_field_values: None,
                    record_only: None,
                };
                let ticket = self.submit_ticket(&submit_req).await?;
                Ok(ForwardProdTicketResultDto {
                    ticket_url: Some(format!("{}/tickets/{}", self.base_url(), ticket.id)),
                    ticket_id: ticket.id,
                    business_key: ticket.business_key,
                    status: ticket.status,
                })
            }
            Err(err) => Err(err),
        }
    }
}

fn is_not_found_error(err: &CoreError) -> bool {
    match err {
        CoreError::Transport(m) => m.contains("HTTP 404"),
        CoreError::ApiError { code, .. } => code == "404" || code == "A0404",
        _ => false,
    }
}

fn normalize_string_list_values(raw: Vec<serde_json::Value>, fallback_keys: &[&str]) -> Vec<String> {
    raw.into_iter()
        .filter_map(|val| match val {
            serde_json::Value::String(s) => {
                let trimmed = s.trim().to_string();
                if trimmed.is_empty() {
                    None
                } else {
                    Some(trimmed)
                }
            }
            serde_json::Value::Object(map) => {
                for key in fallback_keys {
                    if let Some(s) = map.get(*key).and_then(|v| v.as_str()) {
                        let trimmed = s.trim().to_string();
                        if !trimmed.is_empty() {
                            return Some(trimmed);
                        }
                    }
                }
                None
            }
            _ => None,
        })
        .collect()
}

fn normalize_table_or_column_rows(
    raw: Vec<serde_json::Value>,
    string_key: &str,
) -> Vec<BTreeMap<String, serde_json::Value>> {
    raw.into_iter()
        .filter_map(|val| match val {
            serde_json::Value::Object(map) => {
                let btree: BTreeMap<String, serde_json::Value> = map.into_iter().collect();
                Some(btree)
            }
            serde_json::Value::String(s) => {
                let trimmed = s.trim().to_string();
                if trimmed.is_empty() {
                    None
                } else {
                    let mut map = BTreeMap::new();
                    map.insert(string_key.to_string(), serde_json::Value::String(trimmed));
                    Some(map)
                }
            }
            _ => None,
        })
        .collect()
}

pub fn validate_driver_jar_filename(raw: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.len() > 160
        || trimmed == "."
        || trimmed == ".."
        || trimmed.contains("..")
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains('\0')
    {
        return Err(CoreError::InvalidConfig(format!(
            "非法的驱动包文件名: '{raw}'"
        )));
    }
    if !trimmed.to_ascii_lowercase().ends_with(".jar") {
        return Err(CoreError::InvalidConfig(format!(
            "仅支持上传或操作 .jar 格式的数据库驱动包: '{trimmed}'"
        )));
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    {
        return Err(CoreError::InvalidConfig(format!(
            "安全限制：驱动包文件名仅允许英文字母、数字、连字符、下划线与点号: '{trimmed}'"
        )));
    }
    Ok(trimmed.to_string())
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

pub fn validate_base_url(raw: &str, allow_insecure_lan_http: bool) -> CoreResult<String> {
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
        .unwrap_or_else(|| truncate_snippet(body, 280))
}

fn truncate_snippet(raw: &str, max_chars: usize) -> String {
    let mut out = String::new();
    for (idx, ch) in raw.chars().enumerate() {
        if idx >= max_chars {
            out.push('…');
            break;
        }
        out.push(ch);
    }
    out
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
