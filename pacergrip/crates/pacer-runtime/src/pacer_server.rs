use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use async_trait::async_trait;
use chrono::Local;
use reqwest::redirect::Policy;
use serde::{Deserialize, Serialize};

use pacer_client::{
    validate_base_url, ApprovalActionRequest, ClientChangeRecordRequest, DbSessionDto,
    DbaFeedbackRequest, DryRunResultDto, LoginRequest, NonProdGovernancePolicyDto, PacerClient,
    PacerInstance, PacerProxyBackend, PendingApprovalDto, QrLoginDto, RescheduleTicketRequest,
    ResubmitTicketRequest, RoutingPreviewRequest, SqlAuditCheckRequest, SqlTicketDto,
    SubmitTicketRequest, TicketWorkbenchResponseDto, UserInfoDto,
};
use pacer_core::{
    write_atomic_restricted_file, AuditEvent, ConnectionMode, ConnectionProfile, CoreError,
    CoreResult, DbBackend, EnvLevel, ExtensionKind, ExtensionMeta, GovernanceExtension,
    PreExecuteDecision, WorkspaceProject,
};
use pacer_dbeaver_io::{match_profiles_with_pacer, MatchKind, MatchResult};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::commands::{AppState, GovernanceProviderConfig};

pub const PACER_ACCESS_TOKEN_KEY: &str = "__pacer_server_access_token__";
pub const PACER_REFRESH_TOKEN_KEY: &str = "__pacer_server_refresh_token__";
pub const PACER_PLUGIN_TOKEN_PREFIX: &str = "__pacer_plugin_token_";
pub const PACER_MANAGED_PROJECT_ID: &str = "pacer-managed-project";
pub const PACER_SERVER_CONFIG_FILE: &str = "pacer_server.json";

fn default_true_val() -> bool {
    true
}

fn default_direct_audit_mode() -> String {
    "audit_and_record_non_prod".to_string()
}

fn default_reason_template() -> String {
    "[{env}][{op}] 变更 {tables}（{count} 条语句）".to_string()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SavedGovernanceServer {
    pub id: String,
    pub name: String,
    pub server_url: String,
    #[serde(default = "default_tenant_id")]
    pub tenant_id: String,
    #[serde(default)]
    pub allow_insecure_lan_http: bool,
    #[serde(default)]
    pub plugin_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerClientPrefsDto {
    #[serde(default = "default_true_val")]
    pub plugin_enabled: bool,
    #[serde(default)]
    pub active_plugin_id: Option<String>,
    /// "off" | "audit_and_record_non_prod" | "enforce_prod_ticket"
    #[serde(default = "default_direct_audit_mode")]
    pub direct_audit_mode: String,
    #[serde(default = "default_reason_template")]
    pub default_reason_template: String,
    #[serde(default = "default_true_val")]
    pub one_click_skip_modal_non_prod: bool,
    #[serde(default)]
    pub local_instance_bindings: HashMap<String, i64>,
    #[serde(default)]
    pub saved_servers: Vec<SavedGovernanceServer>,
}

impl Default for PacerClientPrefsDto {
    fn default() -> Self {
        Self {
            plugin_enabled: true,
            active_plugin_id: None,
            direct_audit_mode: default_direct_audit_mode(),
            default_reason_template: default_reason_template(),
            one_click_skip_modal_non_prod: true,
            local_instance_bindings: HashMap::new(),
            saved_servers: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PersistedPacerServerConfig {
    #[serde(default)]
    pub server_url: String,
    #[serde(default = "default_tenant_id")]
    pub tenant_id: String,
    #[serde(default)]
    pub allow_insecure_lan_http: bool,
    #[serde(default)]
    pub product_name: Option<String>,
    #[serde(default)]
    pub last_sync_at: Option<String>,
    #[serde(default)]
    pub user: Option<UserInfoDto>,
    #[serde(default)]
    pub prefs: PacerClientPrefsDto,
}

impl Default for PersistedPacerServerConfig {
    fn default() -> Self {
        Self {
            server_url: String::new(),
            tenant_id: default_tenant_id(),
            allow_insecure_lan_http: false,
            product_name: None,
            last_sync_at: None,
            user: None,
            prefs: PacerClientPrefsDto::default(),
        }
    }
}

fn default_tenant_id() -> String {
    "1".to_string()
}

/// Runtime state holding active Pacer server SDK client, cached instances, and user profile.
pub struct PacerServerState {
    pub config: RwLock<Option<PersistedPacerServerConfig>>,
    pub client: RwLock<Option<PacerClient>>,
    pub instances: RwLock<HashMap<i64, PacerInstance>>,
    pub user: RwLock<Option<UserInfoDto>>,
}

impl PacerServerState {
    pub fn load(
        storage_dir: &Path,
        persisted_vault: &HashMap<String, String>,
    ) -> Arc<Self> {
        let cfg = load_server_config_from_disk(storage_dir);
        let mut active_client = None;
        let mut active_user = None;

        if let Some(ref c) = cfg {
            if let Ok(client) =
                PacerClient::new_with_options(&c.server_url, c.allow_insecure_lan_http)
            {
                client.set_tenant_id(&c.tenant_id);
                if let Some(tok) = persisted_vault
                    .get(PACER_ACCESS_TOKEN_KEY)
                    .filter(|s| !s.trim().is_empty())
                {
                    client.set_token(Some(tok.clone()));
                }
                if let Some(rt) = persisted_vault
                    .get(PACER_REFRESH_TOKEN_KEY)
                    .filter(|s| !s.trim().is_empty())
                {
                    client.set_refresh_token(Some(rt.clone()));
                }
                if client.token().is_some() || client.refresh_token().is_some() {
                    active_client = Some(client);
                    active_user = c.user.clone();
                }
            }
        }

        Arc::new(Self {
            config: RwLock::new(cfg),
            client: RwLock::new(active_client),
            instances: RwLock::new(HashMap::new()),
            user: RwLock::new(active_user),
        })
    }

    pub fn is_connected(&self) -> bool {
        self.client
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|c| c.token().is_some() || c.refresh_token().is_some()))
            .unwrap_or(false)
    }

    pub fn current_client(&self) -> Result<PacerClient, String> {
        self.client
            .read()
            .map_err(|e| e.to_string())?
            .clone()
            .filter(|c| c.token().is_some() || c.refresh_token().is_some())
            .ok_or_else(|| "PACER_AUTH_REQUIRED: 尚未登录 Pacer 企业治理平台，请先点击顶部登录连接服务端".to_string())
    }

    pub fn resolve_proxy_backend(&self, instance_id: i64) -> Result<Arc<dyn DbBackend>, String> {
        let client = self.current_client()?;
        let cached_instance = self
            .instances
            .read()
            .map_err(|e| e.to_string())?
            .get(&instance_id)
            .cloned();
        let instance = cached_instance.unwrap_or(PacerInstance {
            tenant_id: Some(client.tenant_id()),
            id: instance_id,
            name: format!("Pacer Instance #{instance_id}"),
            db_type: Some("mysql".to_string()),
            host: None,
            port: None,
            database_name: None,
            jdbc_url: None,
            read_only_jdbc_url: None,
            username: None,
            env: Some("PROD".to_string()),
            status: Some("ONLINE".to_string()),
            resource_groups: None,
            tags: None,
            supported_ops: None,
            connection_tunnel: None,
            fixed_workflow_template_id: None,
            fixed_workflow_template_name: None,
            description: None,
            instance_config: None,
        });
        Ok(Arc::new(PacerProxyBackend::new(client, instance)))
    }
}

/// Built-in Pacer Governance Extension wired into `AppState.extensions`.
/// Intercepts write SQL (DML/DDL/DCL) on Pacer-managed datasources so desktop UI opens
/// the integrated SQL Review Ticket submission workflow cleanly.
pub struct PacerGovernanceExtension {
    server: Arc<PacerServerState>,
}

impl PacerGovernanceExtension {
    pub fn new(server: Arc<PacerServerState>) -> Self {
        Self { server }
    }
}

#[async_trait]
impl GovernanceExtension for PacerGovernanceExtension {
    fn meta(&self) -> ExtensionMeta {
        let connected = self.server.is_connected();
        let server_url = self
            .server
            .config
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|c| c.server_url.clone()));
        let desc = match (connected, server_url) {
            (true, Some(url)) => format!(
                "已连接 Pacer 治理平台（{url}）：托管数据源零密码代理查询、字段自动脱敏、写操作自动转审批工单与实时流程追踪。"
            ),
            _ => "内置 Pacer 企业治理一体化引擎：登录 Pacer 服务端后自动同步托管数据源、支持只读脱敏查询、SQL 预检提单与流程进度查看。".to_string(),
        };
        ExtensionMeta {
            id: "pacer-governance-integrated".to_string(),
            name: "Pacer 企业治理一体化引擎".to_string(),
            version: env!("CARGO_PKG_VERSION").to_string(),
            kind: ExtensionKind::Governance,
            description: desc,
            enabled: connected,
        }
    }

    async fn before_execute(
        &self,
        profile: &ConnectionProfile,
        _db: Option<&str>,
        sql: &str,
    ) -> CoreResult<PreExecuteDecision> {
        let prefs = self
            .server
            .config
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|c| c.prefs.clone()))
            .unwrap_or_default();
        if !prefs.plugin_enabled {
            return Ok(PreExecuteDecision::Allow);
        }

        if matches!(profile.mode, ConnectionMode::PacerManaged { .. }) {
            let analysis = analyze_sql(sql, &profile.db_type);
            if analysis.overall_kind == SqlAccessKind::ReadOnly {
                return Ok(PreExecuteDecision::Allow);
            }
            return Ok(PreExecuteDecision::RequireApproval {
                reason: "该数据源由 Pacer 平台安全托管（生产/受控环境禁止直连写入），请提交 SQL 变更工单经审核通过后自动执行。".to_string(),
            });
        }

        // Optional PROD write governance for local Direct connections explicitly bound to a server instance
        if prefs.direct_audit_mode == "enforce_prod_ticket"
            && profile.env == EnvLevel::Prod
            && prefs.local_instance_bindings.contains_key(&profile.id)
            && self.server.is_connected()
        {
            let analysis = analyze_sql(sql, &profile.db_type);
            if analysis.overall_kind != SqlAccessKind::ReadOnly {
                return Ok(PreExecuteDecision::RequireApproval {
                    reason: "该本地生产库连接已开启「生产写操作转交治理平台审批」，请通过一键工单提交审核后执行。".to_string(),
                });
            }
        }

        Ok(PreExecuteDecision::Allow)
    }

    async fn report_audit(&self, _event: &AuditEvent) -> CoreResult<()> {
        // Server-side `POST /api/v1/ticket/query` already records tamper-evident query audit logs.
        Ok(())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerServerProbeDto {
    pub reachable: bool,
    pub normalized_url: String,
    pub is_https: bool,
    pub allow_insecure_lan_http: bool,
    pub product_name: String,
    pub company_name: Option<String>,
    pub allow_self_register: bool,
    pub sms_enabled: bool,
    pub email_enabled: bool,
    pub sm2_enabled: bool,
    pub ldap_enabled: bool,
    pub oidc_enabled: bool,
    pub oidc_provider_name: Option<String>,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerSessionDto {
    pub connected: bool,
    pub expired: bool,
    pub server_url: Option<String>,
    pub tenant_id: String,
    pub allow_insecure_lan_http: bool,
    pub is_https: bool,
    pub product_name: Option<String>,
    pub last_sync_at: Option<String>,
    pub managed_count: usize,
    pub user: Option<UserInfoDto>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerLoginInput {
    pub server_url: String,
    #[serde(default)]
    pub tenant_id: Option<String>,
    #[serde(default)]
    pub allow_insecure_lan_http: bool,
    /// "password" | "phone" | "ldap"
    #[serde(default)]
    pub login_mode: Option<String>,
    #[serde(default)]
    pub account: Option<String>,
    #[serde(default)]
    pub password: Option<String>,
    #[serde(default)]
    pub phone: Option<String>,
    #[serde(default)]
    pub code: Option<String>,
    #[serde(default)]
    pub totp_code: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerLoginOutput {
    pub requires2fa: bool,
    pub message: Option<String>,
    pub session: Option<PacerSessionDto>,
    pub synced_count: usize,
    pub local_match_count: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerSyncResultDto {
    pub synced_count: usize,
    pub removed_count: usize,
    pub instances: Vec<PacerInstance>,
    pub local_matches: Vec<MatchResult>,
    pub synced_at: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PacerTicketActionInput {
    pub ticket_id: String,
    /// approve | reject | execute_now | withdraw | terminate | urge | resubmit | reschedule | cancel | resume | skip_and_resume | feedback
    pub action: String,
    #[serde(default)]
    pub comment: Option<String>,
    #[serde(default)]
    pub execution_mode: Option<String>,
    #[serde(default)]
    pub scheduled_time: Option<String>,
    #[serde(default)]
    pub batch_size: Option<u32>,
    #[serde(default)]
    pub interval_ms: Option<u32>,
    #[serde(default)]
    pub sql_text: Option<String>,
    #[serde(default)]
    pub rollback_sql_text: Option<String>,
    #[serde(default)]
    pub reason: Option<String>,
    #[serde(default)]
    pub expected_rows: Option<i64>,
    #[serde(default)]
    pub custom_field_values: Option<String>,
    #[serde(default)]
    pub feedback_status: Option<String>,
    #[serde(default)]
    pub affect_rows: Option<i64>,
    #[serde(default)]
    pub duration_ms: Option<u64>,
}

fn format_pacer_err(err: CoreError) -> String {
    match err {
        CoreError::AuthRequired(m) => format!("PACER_AUTH_REQUIRED: {m}"),
        CoreError::PermissionDenied(m) => format!("PACER_PERMISSION_DENIED: {m}"),
        CoreError::Transport(m) => format!("PACER_NETWORK_ERROR: {m}"),
        CoreError::ApiError { code, message } => format!("PACER_API_ERROR[{code}]: {message}"),
        other => other.to_string(),
    }
}

fn normalize_server_base_url(raw: &str) -> String {
    let mut s = raw.trim().trim_end_matches('/').to_string();
    // Friendly normalization: users often paste https://fwpt.cn/pacer/api or .../api/v1
    for suffix in ["/api/v1", "/api"] {
        if s.ends_with(suffix) && s.len() > suffix.len() + 8 {
            s.truncate(s.len() - suffix.len());
            s = s.trim_end_matches('/').to_string();
            break;
        }
    }
    s
}

fn load_server_config_from_disk(storage_dir: &Path) -> Option<PersistedPacerServerConfig> {
    let path = storage_dir.join(PACER_SERVER_CONFIG_FILE);
    let raw = std::fs::read_to_string(path).ok()?;
    serde_json::from_str::<PersistedPacerServerConfig>(&raw).ok()
}

fn persist_server_config(
    storage_dir: &Path,
    cfg: Option<&PersistedPacerServerConfig>,
) -> Result<(), String> {
    let path = storage_dir.join(PACER_SERVER_CONFIG_FILE);
    match cfg {
        Some(c) => {
            std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
            let json = serde_json::to_string_pretty(c).map_err(|e| e.to_string())?;
            write_atomic_restricted_file(&path, json.as_bytes())
        }
        None => {
            if path.exists() {
                let _ = std::fs::remove_file(path);
            }
            Ok(())
        }
    }
}

fn sync_tokens_to_vault(state: &AppState, client: &PacerClient) {
    let new_access = client.token();
    let new_refresh = client.refresh_token();
    let mut changed = false;

    if let (Ok(mut mem), Ok(mut persisted)) =
        (state.passwords.write(), state.persisted_passwords.write())
    {
        match new_access {
            Some(tok) if !tok.is_empty() => {
                if persisted.get(PACER_ACCESS_TOKEN_KEY) != Some(&tok) {
                    persisted.insert(PACER_ACCESS_TOKEN_KEY.to_string(), tok.clone());
                    changed = true;
                }
                mem.insert(PACER_ACCESS_TOKEN_KEY.to_string(), tok);
            }
            _ => {
                if persisted.remove(PACER_ACCESS_TOKEN_KEY).is_some() {
                    changed = true;
                }
                mem.remove(PACER_ACCESS_TOKEN_KEY);
            }
        }
        match new_refresh {
            Some(rt) if !rt.is_empty() => {
                if persisted.get(PACER_REFRESH_TOKEN_KEY) != Some(&rt) {
                    persisted.insert(PACER_REFRESH_TOKEN_KEY.to_string(), rt.clone());
                    changed = true;
                }
                mem.insert(PACER_REFRESH_TOKEN_KEY.to_string(), rt);
            }
            _ => {
                if persisted.remove(PACER_REFRESH_TOKEN_KEY).is_some() {
                    changed = true;
                }
                mem.remove(PACER_REFRESH_TOKEN_KEY);
            }
        }
    }

    if changed {
        let _ = state.persist_vault_pub();
    }
}

fn clear_tokens_from_vault(state: &AppState) {
    let mut changed = false;
    if let (Ok(mut mem), Ok(mut persisted)) =
        (state.passwords.write(), state.persisted_passwords.write())
    {
        if persisted.remove(PACER_ACCESS_TOKEN_KEY).is_some() {
            changed = true;
        }
        if persisted.remove(PACER_REFRESH_TOKEN_KEY).is_some() {
            changed = true;
        }
        mem.remove(PACER_ACCESS_TOKEN_KEY);
        mem.remove(PACER_REFRESH_TOKEN_KEY);
    }
    if changed {
        let _ = state.persist_vault_pub();
    }
}

fn build_session_dto(state: &AppState, expired: bool) -> PacerSessionDto {
    let cfg = state.pacer_server.config.read().ok().and_then(|g| g.clone());
    let user = state.pacer_server.user.read().ok().and_then(|g| g.clone());
    let connected = state.pacer_server.is_connected() && !expired;
    let managed_count = state
        .connections
        .read()
        .map(|list| {
            list.iter()
                .filter(|c| matches!(c.mode, ConnectionMode::PacerManaged { .. }))
                .count()
        })
        .unwrap_or(0);
    let server_url = cfg.as_ref().map(|c| c.server_url.clone());
    let is_https = server_url
        .as_deref()
        .map(|u| u.starts_with("https://"))
        .unwrap_or(false);

    PacerSessionDto {
        connected,
        expired,
        server_url,
        tenant_id: cfg
            .as_ref()
            .map(|c| c.tenant_id.clone())
            .unwrap_or_else(default_tenant_id),
        allow_insecure_lan_http: cfg.as_ref().map(|c| c.allow_insecure_lan_http).unwrap_or(false),
        is_https,
        product_name: cfg.as_ref().and_then(|c| c.product_name.clone()),
        last_sync_at: cfg.as_ref().and_then(|c| c.last_sync_at.clone()),
        managed_count,
        user: if connected { user } else { None },
    }
}

pub async fn pacer_probe_server_cmd(
    server_url: String,
    allow_insecure_lan_http: bool,
) -> Result<PacerServerProbeDto, String> {
    let normalized = normalize_server_base_url(&server_url);
    let client = PacerClient::new_with_options(&normalized, allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    let is_https = client.base_url().starts_with("https://");

    let health_ok = client.health().await.is_ok();
    let pub_cfg = client.public_config().await.ok();
    if !health_ok && pub_cfg.is_none() {
        return Err(format!(
            "PACER_NETWORK_ERROR: 无法连接到 Pacer 服务端（{}），请检查地址、端口或 TLS 证书",
            client.base_url()
        ));
    }
    let ent = client.enterprise_providers().await.unwrap_or_default();
    let cfg = pub_cfg.unwrap_or_default();
    let product_name = cfg
        .product_name
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "稳骥 Pacer".to_string());

    Ok(PacerServerProbeDto {
        reachable: true,
        normalized_url: client.base_url().to_string(),
        is_https,
        allow_insecure_lan_http,
        product_name: product_name.clone(),
        company_name: cfg.company_name,
        allow_self_register: cfg.allow_self_register,
        sms_enabled: cfg.sms_enabled,
        email_enabled: cfg.email_enabled,
        sm2_enabled: cfg.sm2_enabled,
        ldap_enabled: ent.ldap_enabled,
        oidc_enabled: ent.oidc_enabled,
        oidc_provider_name: ent.oidc_provider_name,
        message: if is_https {
            format!("已安全连接到 {product_name}（HTTPS 加密链路）")
        } else {
            format!("已连接到 {product_name}（本机/内网 HTTP 链路）")
        },
    })
}

pub async fn pacer_get_session_cmd(
    state: &AppState,
    verify_remote: bool,
) -> Result<PacerSessionDto, String> {
    if !verify_remote || !state.pacer_server.is_connected() {
        return Ok(build_session_dto(state, false));
    }
    let client = match state.pacer_server.current_client() {
        Ok(c) => c,
        Err(_) => return Ok(build_session_dto(state, false)),
    };
    match client.user_info().await {
        Ok(info) => {
            sync_tokens_to_vault(state, &client);
            if let Ok(mut u) = state.pacer_server.user.write() {
                *u = Some(info.clone());
            }
            if let Ok(mut cfg) = state.pacer_server.config.write() {
                if let Some(ref mut c) = *cfg {
                    c.user = Some(info);
                    let _ = persist_server_config(&state.storage_dir, Some(c));
                }
            }
            // Refresh instance cache silently if empty (e.g. fresh desktop launch)
            let cache_empty = state
                .pacer_server
                .instances
                .read()
                .map(|m| m.is_empty())
                .unwrap_or(true);
            if cache_empty {
                let _ = sync_instances_internal(state, &client).await;
            }
            Ok(build_session_dto(state, false))
        }
        Err(CoreError::AuthRequired(_)) => {
            clear_tokens_from_vault(state);
            if let Ok(mut c) = state.pacer_server.client.write() {
                *c = None;
            }
            if let Ok(mut u) = state.pacer_server.user.write() {
                *u = None;
            }
            Ok(build_session_dto(state, true))
        }
        Err(_) => {
            // Transient offline — keep cached session metadata so user isn't kicked out abruptly
            Ok(build_session_dto(state, false))
        }
    }
}

pub async fn pacer_send_sms_code_cmd(
    server_url: String,
    allow_insecure_lan_http: bool,
    tenant_id: Option<String>,
    phone: String,
) -> Result<serde_json::Value, String> {
    let normalized = normalize_server_base_url(&server_url);
    let client = PacerClient::new_with_options(&normalized, allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    if let Some(tid) = tenant_id.filter(|s| !s.trim().is_empty()) {
        client.set_tenant_id(tid);
    }
    client.send_sms_code(phone.trim()).await.map_err(format_pacer_err)
}

pub async fn pacer_login_cmd(
    state: &AppState,
    req: PacerLoginInput,
) -> Result<PacerLoginOutput, String> {
    let normalized = normalize_server_base_url(&req.server_url);
    let client = PacerClient::new_with_options(&normalized, req.allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    let tenant_id = req
        .tenant_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("1")
        .to_string();
    client.set_tenant_id(&tenant_id);

    let mode = req
        .login_mode
        .as_deref()
        .unwrap_or("password")
        .trim()
        .to_ascii_lowercase();

    let login_resp = match mode.as_str() {
        "ldap" => {
            let u = req
                .account
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入企业域账号".to_string())?;
            let p = req
                .password
                .as_deref()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入域密码".to_string())?;
            client.ldap_login(u, p).await.map_err(format_pacer_err)?
        }
        "phone" => {
            let ph = req
                .phone
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入手机号".to_string())?;
            let cd = req
                .code
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入短信验证码".to_string())?;
            client
                .login(&LoginRequest::with_phone_code(ph, cd, req.totp_code.clone()))
                .await
                .map_err(format_pacer_err)?
        }
        _ => {
            let acct = req
                .account
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入登录账号（用户名 / 手机号 / 邮箱）".to_string())?;
            let pwd = req
                .password
                .as_deref()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请输入登录密码".to_string())?;
            client
                .login(&LoginRequest::with_password_and_totp(
                    acct,
                    pwd,
                    req.totp_code.clone(),
                ))
                .await
                .map_err(format_pacer_err)?
        }
    };

    if login_resp.requires2fa {
        return Ok(PacerLoginOutput {
            requires2fa: true,
            message: login_resp
                .message
                .or_else(|| Some("该账号已开启双因素认证 (2FA)，请输入 6 位动态验证码".to_string())),
            session: None,
            synced_count: 0,
            local_match_count: 0,
        });
    }

    finalize_authenticated_session(
        state,
        client,
        tenant_id,
        req.allow_insecure_lan_http,
        login_resp.username,
        login_resp.real_name,
        login_resp.role,
    )
    .await
}

pub async fn pacer_qr_generate_cmd(
    server_url: String,
    allow_insecure_lan_http: bool,
    tenant_id: Option<String>,
    channel: String,
) -> Result<QrLoginDto, String> {
    let normalized = normalize_server_base_url(&server_url);
    let client = PacerClient::new_with_options(&normalized, allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    if let Some(tid) = tenant_id.filter(|s| !s.trim().is_empty()) {
        client.set_tenant_id(tid);
    }
    client.qr_generate(&channel).await.map_err(format_pacer_err)
}

pub async fn pacer_qr_poll_cmd(
    state: &AppState,
    server_url: String,
    allow_insecure_lan_http: bool,
    tenant_id: Option<String>,
    qr_key: String,
) -> Result<serde_json::Value, String> {
    let normalized = normalize_server_base_url(&server_url);
    let client = PacerClient::new_with_options(&normalized, allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    let tid = tenant_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("1")
        .to_string();
    client.set_tenant_id(&tid);

    let dto = client.qr_status(&qr_key).await.map_err(format_pacer_err)?;
    if dto.status.eq_ignore_ascii_case("CONFIRMED") && client.token().is_some() {
        let out = finalize_authenticated_session(
            state,
            client,
            tid,
            allow_insecure_lan_http,
            None,
            None,
            None,
        )
        .await?;
        return Ok(serde_json::json!({
            "status": "CONFIRMED",
            "statusMsg": dto.status_msg.unwrap_or_else(|| "扫码登录成功".to_string()),
            "login": out,
        }));
    }
    Ok(serde_json::json!({
        "status": dto.status,
        "statusMsg": dto.status_msg,
        "expireSeconds": dto.expire_seconds,
    }))
}

async fn finalize_authenticated_session(
    state: &AppState,
    client: PacerClient,
    tenant_id: String,
    allow_insecure_lan_http: bool,
    fallback_username: Option<String>,
    fallback_real_name: Option<String>,
    fallback_role: Option<String>,
) -> Result<PacerLoginOutput, String> {
    let product_name = client
        .public_config()
        .await
        .ok()
        .and_then(|c| c.product_name)
        .filter(|s| !s.trim().is_empty());

    let user_info = match client.user_info().await {
        Ok(u) => u,
        Err(_) => {
            let role_s = fallback_role.unwrap_or_else(|| "DEV".to_string());
            let upper = role_s.to_ascii_uppercase();
            UserInfoDto {
                id: None,
                username: fallback_username.unwrap_or_else(|| "user".to_string()),
                real_name: fallback_real_name,
                id_card: None,
                role: Some(role_s.clone()),
                roles: vec![role_s],
                resource_groups: Vec::new(),
                permissions: Vec::new(),
                is_admin: upper.contains("ADMIN"),
                is_dba: upper.contains("ADMIN") || upper.contains("DBA"),
                is_dev_lead: upper.contains("ADMIN") || upper.contains("LEAD"),
                is_auditor: upper.contains("ADMIN") || upper.contains("AUDITOR"),
            }
        }
    };

    sync_tokens_to_vault(state, &client);

    let mut existing_prefs = state
        .pacer_server
        .config
        .read()
        .ok()
        .and_then(|g| g.as_ref().map(|c| c.prefs.clone()))
        .unwrap_or_default();

    let base_url_str = client.base_url().to_string();
    let display_name = product_name
        .clone()
        .unwrap_or_else(|| base_url_str.clone());
    if let Some(srv) = existing_prefs
        .saved_servers
        .iter_mut()
        .find(|s| s.server_url.eq_ignore_ascii_case(&base_url_str))
    {
        srv.name = display_name;
        srv.tenant_id = tenant_id.clone();
        srv.allow_insecure_lan_http = allow_insecure_lan_http;
    } else {
        existing_prefs.saved_servers.push(SavedGovernanceServer {
            id: format!("srv-{}", chrono::Local::now().timestamp_millis()),
            name: display_name,
            server_url: base_url_str.clone(),
            tenant_id: tenant_id.clone(),
            allow_insecure_lan_http,
            plugin_id: existing_prefs.active_plugin_id.clone(),
        });
    }

    let cfg = PersistedPacerServerConfig {
        server_url: base_url_str,
        tenant_id,
        allow_insecure_lan_http,
        product_name,
        last_sync_at: None,
        user: Some(user_info.clone()),
        prefs: existing_prefs,
    };
    persist_server_config(&state.storage_dir, Some(&cfg))?;

    if let Ok(mut g) = state.pacer_server.config.write() {
        *g = Some(cfg);
    }
    if let Ok(mut g) = state.pacer_server.user.write() {
        *g = Some(user_info);
    }
    if let Ok(mut g) = state.pacer_server.client.write() {
        *g = Some(client.clone());
    }

    // Auto-sync authorized managed instances immediately on login!
    let (synced_count, local_match_count) = match sync_instances_internal(state, &client).await {
        Ok(r) => (r.synced_count, r.local_matches.len()),
        Err(e) => {
            log::warn!("Initial Pacer instance sync failed after login: {e}");
            (0, 0)
        }
    };

    Ok(PacerLoginOutput {
        requires2fa: false,
        message: Some("登录成功".to_string()),
        session: Some(build_session_dto(state, false)),
        synced_count,
        local_match_count,
    })
}

pub async fn pacer_logout_cmd(state: &AppState) -> Result<PacerSessionDto, String> {
    if let Ok(client) = state.pacer_server.current_client() {
        let _ = client.logout().await;
    }
    clear_tokens_from_vault(state);

    if let Ok(mut g) = state.pacer_server.client.write() {
        *g = None;
    }
    if let Ok(mut g) = state.pacer_server.user.write() {
        *g = None;
    }
    if let Ok(mut g) = state.pacer_server.instances.write() {
        g.clear();
    }

    // Keep serverUrl/tenantId preference remembered while clearing user identity
    if let Ok(mut g) = state.pacer_server.config.write() {
        if let Some(ref mut cfg) = *g {
            cfg.user = None;
            let _ = persist_server_config(&state.storage_dir, Some(cfg));
        }
    }

    // Evict cached PacerManaged proxy backends and remove server-managed profiles (never touch Direct!)
    let managed_ids: Vec<String> = state
        .connections
        .read()
        .map(|list| {
            list.iter()
                .filter(|c| matches!(c.mode, ConnectionMode::PacerManaged { .. }))
                .map(|c| c.id.clone())
                .collect()
        })
        .unwrap_or_default();
    if !managed_ids.is_empty() {
        state.remove_active_backends_pub(&managed_ids).await;
        if let Ok(mut list) = state.connections.write() {
            list.retain(|c| !matches!(c.mode, ConnectionMode::PacerManaged { .. }));
        }
        let _ = state.persist_connections_pub();
    }

    Ok(build_session_dto(state, false))
}

pub async fn pacer_sync_instances_cmd(state: &AppState) -> Result<PacerSyncResultDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = sync_instances_internal(state, &client).await?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

async fn sync_instances_internal(
    state: &AppState,
    client: &PacerClient,
) -> Result<PacerSyncResultDto, String> {
    let instances = client.list_instances().await.map_err(format_pacer_err)?;
    let synced_at = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();
    let workspace_url = client.base_url().to_string();

    // Ensure dedicated managed project exists when there is at least 1 instance
    if !instances.is_empty() {
        let mut projects_changed = false;
        if let Ok(mut projs) = state.projects.write() {
            if !projs.iter().any(|p| p.id == PACER_MANAGED_PROJECT_ID) {
                projs.push(WorkspaceProject {
                    id: PACER_MANAGED_PROJECT_ID.to_string(),
                    name: "Pacer 托管数据源".to_string(),
                    description: Some(format!("由 Pacer 企业治理平台 ({workspace_url}) 统一安全托管，零密码代理直连")),
                    color: Some("#2563eb".to_string()),
                    root_dir: None,
                    created_at: synced_at.clone(),
                });
                projects_changed = true;
            }
        }
        if projects_changed {
            let _ = state.persist_projects_pub();
        }
    }

    // Update raw instance map
    if let Ok(mut map) = state.pacer_server.instances.write() {
        map.clear();
        for inst in &instances {
            map.insert(inst.id, inst.clone());
        }
    }

    let incoming_profiles: Vec<ConnectionProfile> = instances
        .iter()
        .map(|inst| {
            let mut p = inst.to_connection_profile(&workspace_url);
            p.project_id = Some(PACER_MANAGED_PROJECT_ID.to_string());
            p
        })
        .collect();
    let incoming_ids: HashSet<String> = incoming_profiles.iter().map(|p| p.id.clone()).collect();

    let mut removed_ids = Vec::new();
    let mut local_profiles_snapshot = Vec::new();
    {
        let mut conns = state.connections.write().map_err(|e| e.to_string())?;
        for c in conns.iter() {
            if matches!(c.mode, ConnectionMode::PacerManaged { .. }) && !incoming_ids.contains(&c.id)
            {
                removed_ids.push(c.id.clone());
            } else if matches!(c.mode, ConnectionMode::Direct(_)) {
                local_profiles_snapshot.push(c.clone());
            }
        }
        conns.retain(|c| {
            !matches!(c.mode, ConnectionMode::PacerManaged { .. }) || incoming_ids.contains(&c.id)
        });
        for inc in &incoming_profiles {
            if let Some(existing) = conns.iter_mut().find(|c| c.id == inc.id) {
                let keep_proj = existing.project_id.clone();
                *existing = inc.clone();
                if keep_proj.is_some() {
                    existing.project_id = keep_proj;
                }
            } else {
                conns.push(inc.clone());
            }
        }
    }

    let mut evict_ids = removed_ids.clone();
    evict_ids.extend(incoming_profiles.iter().map(|p| p.id.clone()));
    state.remove_active_backends_pub(&evict_ids).await;
    state.persist_connections_pub()?;

    if let Ok(mut g) = state.pacer_server.config.write() {
        if let Some(ref mut cfg) = *g {
            cfg.last_sync_at = Some(synced_at.clone());
            let _ = persist_server_config(&state.storage_dir, Some(cfg));
        }
    }

    let local_matches: Vec<MatchResult> =
        match_profiles_with_pacer(&local_profiles_snapshot, &incoming_profiles)
            .into_iter()
            .filter(|m| m.match_kind != MatchKind::Unmatched)
            .collect();

    Ok(PacerSyncResultDto {
        synced_count: incoming_profiles.len(),
        removed_count: removed_ids.len(),
        instances,
        local_matches,
        synced_at,
    })
}

pub async fn pacer_audit_check_cmd(
    state: &AppState,
    sql: String,
    db_type: Option<String>,
    env: Option<String>,
) -> Result<serde_json::Value, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .audit_rules_check(&SqlAuditCheckRequest { sql, db_type, env })
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_dry_run_cmd(
    state: &AppState,
    instance_id: i64,
    db_name: Option<String>,
    sql_text: String,
) -> Result<DryRunResultDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .dry_run(instance_id, db_name.as_deref(), &sql_text)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_preview_workflow_cmd(
    state: &AppState,
    instance_id: i64,
    ticket_type: Option<String>,
    expected_rows: Option<i64>,
    sql_snippet: Option<String>,
) -> Result<serde_json::Value, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .preview_workflow_routing(&RoutingPreviewRequest {
            instance_id,
            ticket_type,
            expected_rows,
            sql_snippet,
        })
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_submit_ticket_cmd(
    state: &AppState,
    req: SubmitTicketRequest,
) -> Result<SqlTicketDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client.submit_ticket(&req).await.map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_ticket_workbench_cmd(
    state: &AppState,
    page: Option<u32>,
    size: Option<u32>,
    scope: Option<String>,
    status: Option<String>,
    instance_id: Option<i64>,
    keyword: Option<String>,
) -> Result<TicketWorkbenchResponseDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .ticket_workbench(
            page.unwrap_or(1),
            size.unwrap_or(20),
            scope.as_deref().unwrap_or("ALL"),
            status.as_deref(),
            instance_id,
            keyword.as_deref(),
        )
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_pending_approvals_cmd(
    state: &AppState,
) -> Result<Vec<PendingApprovalDto>, String> {
    let client = state.pacer_server.current_client()?;
    let res = client.pending_approvals().await.map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_ticket_detail_cmd(
    state: &AppState,
    ticket_id: String,
) -> Result<serde_json::Value, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .ticket_detail(&ticket_id)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_ticket_progress_cmd(
    state: &AppState,
    ticket_id: String,
) -> Result<serde_json::Value, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .execution_progress(&ticket_id)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_ticket_action_cmd(
    state: &AppState,
    req: PacerTicketActionInput,
) -> Result<serde_json::Value, String> {
    let client = state.pacer_server.current_client()?;
    let tid = req.ticket_id.trim();
    let res = match req.action.trim().to_ascii_lowercase().as_str() {
        "approve" => client
            .approve_ticket(
                tid,
                &ApprovalActionRequest {
                    execution_mode: req.execution_mode,
                    scheduled_time: req.scheduled_time,
                    batch_size: req.batch_size,
                    interval_ms: req.interval_ms,
                    comment: req.comment,
                },
            )
            .await
            .map_err(format_pacer_err)?,
        "reject" => {
            client
                .reject_ticket(tid, req.comment.as_deref())
                .await
                .map_err(format_pacer_err)?;
            serde_json::json!({ "ok": true, "action": "reject" })
        }
        "execute_now" => client.execute_now(tid).await.map_err(format_pacer_err)?,
        "withdraw" => {
            let t = client.withdraw_ticket(tid).await.map_err(format_pacer_err)?;
            serde_json::to_value(t).map_err(|e| e.to_string())?
        }
        "terminate" => {
            let t = client
                .terminate_ticket(tid, req.reason.as_deref().or(req.comment.as_deref()))
                .await
                .map_err(format_pacer_err)?;
            serde_json::to_value(t).map_err(|e| e.to_string())?
        }
        "urge" => client
            .urge_ticket(tid, req.reason.as_deref().or(req.comment.as_deref()))
            .await
            .map_err(format_pacer_err)?,
        "resubmit" => {
            let sql = req
                .sql_text
                .filter(|s| !s.trim().is_empty())
                .ok_or_else(|| "重新提交时 SQL 内容不能为空".to_string())?;
            let t = client
                .resubmit_ticket(
                    tid,
                    &ResubmitTicketRequest {
                        sql_text: sql,
                        rollback_sql_text: req.rollback_sql_text,
                        reason: req.reason.or(req.comment),
                        expected_rows: req.expected_rows,
                        custom_field_values: req.custom_field_values,
                    },
                )
                .await
                .map_err(format_pacer_err)?;
            serde_json::to_value(t).map_err(|e| e.to_string())?
        }
        "reschedule" => {
            let st = req
                .scheduled_time
                .filter(|s| !s.trim().is_empty())
                .ok_or_else(|| "请指定新的定时执行时间".to_string())?;
            client
                .reschedule_ticket(
                    tid,
                    &RescheduleTicketRequest {
                        scheduled_time: st,
                        comment: req.comment,
                    },
                )
                .await
                .map_err(format_pacer_err)?
        }
        "cancel" => client.cancel_ticket(tid).await.map_err(format_pacer_err)?,
        "resume" => client.resume_ticket(tid).await.map_err(format_pacer_err)?,
        "skip_and_resume" => client
            .skip_and_resume_ticket(tid)
            .await
            .map_err(format_pacer_err)?,
        "feedback" => {
            client
                .submit_dba_feedback(
                    tid,
                    &DbaFeedbackRequest {
                        status: req.feedback_status.unwrap_or_else(|| "SUCCESS".to_string()),
                        affect_rows: req.affect_rows,
                        duration_ms: req.duration_ms,
                        feedback_notes: req.comment,
                    },
                )
                .await
                .map_err(format_pacer_err)?;
            serde_json::json!({ "ok": true, "action": "feedback" })
        }
        other => return Err(format!("不支持的工单操作类型: {other}")),
    };
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_list_sessions_cmd(
    state: &AppState,
    instance_id: i64,
) -> Result<Vec<DbSessionDto>, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .list_sessions(instance_id)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_kill_session_cmd(
    state: &AppState,
    instance_id: i64,
    process_id: i64,
) -> Result<(), String> {
    let client = state.pacer_server.current_client()?;
    client
        .kill_session(instance_id, process_id)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(())
}

// ============================================================================
// Client Governance Plugin Preferences, Non-Prod Policy & Custom HTTP Adapter
// ============================================================================

pub fn pacer_get_client_prefs_cmd(state: &AppState) -> Result<PacerClientPrefsDto, String> {
    let prefs = state
        .pacer_server
        .config
        .read()
        .map_err(|e| e.to_string())?
        .as_ref()
        .map(|c| c.prefs.clone())
        .unwrap_or_default();
    Ok(prefs)
}

pub fn pacer_save_client_prefs_cmd(
    state: &AppState,
    prefs: PacerClientPrefsDto,
) -> Result<PacerClientPrefsDto, String> {
    let mut guard = state.pacer_server.config.write().map_err(|e| e.to_string())?;
    let mut cfg = guard.clone().unwrap_or_default();
    cfg.prefs = prefs.clone();
    persist_server_config(&state.storage_dir, Some(&cfg))?;
    *guard = Some(cfg);
    Ok(prefs)
}

pub async fn pacer_get_non_prod_policy_cmd(
    state: &AppState,
) -> Result<NonProdGovernancePolicyDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .get_non_prod_policy()
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_update_non_prod_policy_cmd(
    state: &AppState,
    policy: NonProdGovernancePolicyDto,
) -> Result<NonProdGovernancePolicyDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .update_non_prod_policy(&policy)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_record_change_cmd(
    state: &AppState,
    req: ClientChangeRecordRequest,
) -> Result<SqlTicketDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .record_client_change(&req)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CustomPluginInvokeInput {
    pub plugin_id: String,
    /// "session" | "login" | "logout" | "audit" | "submit" | "record_change" | "list_tickets"
    pub action: String,
    #[serde(default)]
    pub payload: serde_json::Value,
}

fn plugin_token_vault_key(plugin_id: &str) -> String {
    format!("{PACER_PLUGIN_TOKEN_PREFIX}{plugin_id}__")
}

fn extract_json_path_string(val: &serde_json::Value, path: &str) -> Option<String> {
    let mut cur = val;
    for seg in path.split('.').map(str::trim).filter(|s| !s.is_empty()) {
        cur = cur.get(seg)?;
    }
    cur.as_str()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn resolve_custom_provider(
    state: &AppState,
    plugin_id: &str,
) -> Result<GovernanceProviderConfig, String> {
    let plugins_dir = state.storage_dir.join("plugins");
    let entries = std::fs::read_dir(&plugins_dir)
        .map_err(|e| format!("无法读取插件目录: {e}"))?;
    for entry in entries.flatten() {
        let manifest_path = entry.path().join("pacer-plugin.json");
        if !manifest_path.is_file() {
            continue;
        }
        let Ok(raw) = std::fs::read_to_string(&manifest_path) else {
            continue;
        };
        let Ok(parsed) = serde_json::from_str::<crate::commands::LocalPluginManifest>(&raw) else {
            continue;
        };
        if parsed.id == plugin_id {
            if !parsed.enabled {
                return Err(format!("治理插件「{}」当前已禁用，请先在插件中心启用", parsed.name));
            }
            return parsed
                .governance_provider
                .ok_or_else(|| format!("插件「{}」未配置 governanceProvider 服务端接入参数", parsed.name));
        }
    }
    Err(format!("未找到治理平台插件: {plugin_id}"))
}

fn read_plugin_token(state: &AppState, plugin_id: &str) -> Option<String> {
    let key = plugin_token_vault_key(plugin_id);
    state
        .passwords
        .read()
        .ok()
        .and_then(|m| m.get(&key).cloned())
        .or_else(|| {
            state
                .persisted_passwords
                .read()
                .ok()
                .and_then(|m| m.get(&key).cloned())
        })
        .filter(|s| !s.trim().is_empty())
}

fn write_plugin_token(state: &AppState, plugin_id: &str, token: Option<String>) {
    let key = plugin_token_vault_key(plugin_id);
    let mut changed = false;
    if let (Ok(mut mem), Ok(mut persisted)) =
        (state.passwords.write(), state.persisted_passwords.write())
    {
        match token.filter(|s| !s.trim().is_empty()) {
            Some(tok) => {
                if persisted.get(&key) != Some(&tok) {
                    persisted.insert(key.clone(), tok.clone());
                    changed = true;
                }
                mem.insert(key, tok);
            }
            None => {
                if persisted.remove(&key).is_some() {
                    changed = true;
                }
                mem.remove(&key);
            }
        }
    }
    if changed {
        let _ = state.persist_vault_pub();
    }
}

pub async fn pacer_custom_plugin_invoke_cmd(
    state: &AppState,
    req: CustomPluginInvokeInput,
) -> Result<serde_json::Value, String> {
    let provider = resolve_custom_provider(state, &req.plugin_id)?;
    let action = req.action.trim().to_ascii_lowercase();

    if action == "session" {
        let has_token = read_plugin_token(state, &req.plugin_id).is_some();
        return Ok(serde_json::json!({
            "connected": has_token,
            "pluginId": req.plugin_id,
            "displayName": provider.display_name,
            "serverUrl": provider.server_url,
            "kind": provider.kind,
        }));
    }

    if action == "logout" {
        write_plugin_token(state, &req.plugin_id, None);
        return Ok(serde_json::json!({ "connected": false }));
    }

    let base_url = validate_base_url(&provider.server_url, provider.allow_insecure_lan_http)
        .map_err(format_pacer_err)?;

    let (method, path_opt) = match action.as_str() {
        "login" => (
            reqwest::Method::POST,
            provider
                .login_path
                .clone()
                .or_else(|| Some("/api/login".to_string())),
        ),
        "audit" => (
            reqwest::Method::POST,
            provider
                .audit_path
                .clone()
                .or_else(|| Some("/api/sql/audit".to_string())),
        ),
        "submit" => (
            reqwest::Method::POST,
            provider
                .submit_path
                .clone()
                .or_else(|| Some("/api/tickets/submit".to_string())),
        ),
        "record_change" => (
            reqwest::Method::POST,
            provider
                .record_change_path
                .clone()
                .or_else(|| provider.submit_path.clone())
                .or_else(|| Some("/api/tickets/record-change".to_string())),
        ),
        "list_tickets" => (
            reqwest::Method::GET,
            provider
                .list_tickets_path
                .clone()
                .or_else(|| Some("/api/tickets".to_string())),
        ),
        other => return Err(format!("自定义治理插件不支持的操作类型: {other}")),
    };

    let rel = path_opt.unwrap_or_default();
    let rel_clean = if rel.starts_with('/') {
        rel
    } else {
        format!("/{rel}")
    };
    let full_url = format!("{base_url}{rel_clean}");

    let http = reqwest::Client::builder()
        .redirect(Policy::none())
        .timeout(Duration::from_secs(30))
        .build()
        .map_err(|e| format!("初始化 HTTP 客户端失败: {e}"))?;

    let mut builder = http.request(method.clone(), &full_url);
    if let Some(ref tid) = provider.tenant_id.as_deref().filter(|s| !s.trim().is_empty()) {
        builder = builder.header("X-Tenant-Id", *tid);
    }
    if action != "login" {
        if let Some(tok) = read_plugin_token(state, &req.plugin_id) {
            let hdr_name = if provider.auth_header_name.trim().is_empty() {
                "Authorization"
            } else {
                provider.auth_header_name.trim()
            };
            let hdr_val = if provider.auth_scheme.trim().is_empty() {
                tok
            } else {
                format!("{} {}", provider.auth_scheme.trim(), tok)
            };
            builder = builder.header(hdr_name, hdr_val);
        }
    }
    if method != reqwest::Method::GET {
        builder = builder.json(&req.payload);
    }

    let resp = builder
        .send()
        .await
        .map_err(|e| format!("PACER_NETWORK_ERROR: 调用外部治理平台失败: {e}"))?;
    let status = resp.status();
    let text = resp
        .text()
        .await
        .map_err(|e| format!("读取外部治理平台响应失败: {e}"))?;

    if status == reqwest::StatusCode::UNAUTHORIZED {
        write_plugin_token(state, &req.plugin_id, None);
        return Err("PACER_AUTH_REQUIRED: 外部治理平台登录会话已失效，请重新登录".to_string());
    }
    if !status.is_success() {
        let snippet: String = text.chars().take(400).collect();
        return Err(format!(
            "外部治理平台返回 HTTP {}：{}",
            status.as_u16(),
            snippet
        ));
    }

    let parsed_json: serde_json::Value = serde_json::from_str(&text)
        .unwrap_or_else(|_| serde_json::json!({ "raw": text }));

    if action == "login" {
        let token_path = if provider.token_json_path.trim().is_empty() {
            "data.token"
        } else {
            provider.token_json_path.trim()
        };
        let found_token = extract_json_path_string(&parsed_json, token_path)
            .or_else(|| extract_json_path_string(&parsed_json, "token"))
            .or_else(|| extract_json_path_string(&parsed_json, "accessToken"))
            .or_else(|| extract_json_path_string(&parsed_json, "data.accessToken"));
        if let Some(tok) = found_token {
            write_plugin_token(state, &req.plugin_id, Some(tok));
        } else {
            return Err(format!(
                "登录响应中未在字段「{token_path}」找到有效访问令牌，请检查插件的 tokenJsonPath 配置"
            ));
        }
    }

    Ok(parsed_json)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_client_prefs_defaults_and_json_token_extractor() {
        let prefs = PacerClientPrefsDto::default();
        assert!(prefs.plugin_enabled);
        assert_eq!(prefs.direct_audit_mode, "audit_and_record_non_prod");
        assert!(prefs.one_click_skip_modal_non_prod);

        let payload = serde_json::json!({
            "code": "00000",
            "data": {
                "token": "abc-secret-token"
            }
        });
        assert_eq!(
            extract_json_path_string(&payload, "data.token").as_deref(),
            Some("abc-secret-token")
        );
        assert!(extract_json_path_string(&payload, "data.missing").is_none());

        assert!(EnvLevel::Sit.is_non_prod());
        assert!(EnvLevel::Uat.is_non_prod());
        assert!(EnvLevel::Dev.is_non_prod());
        assert!(EnvLevel::Test.is_non_prod());
        assert!(!EnvLevel::Prod.is_non_prod());
        assert_eq!(EnvLevel::from_str_loose("sit"), EnvLevel::Sit);
        assert_eq!(EnvLevel::from_str_loose("UAT"), EnvLevel::Uat);
    }
}
