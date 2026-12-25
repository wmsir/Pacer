use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::Path;
use std::sync::atomic::Ordering;
use std::sync::{Arc, RwLock};
use std::time::Duration;

use async_trait::async_trait;
use chrono::Local;
use reqwest::redirect::Policy;
use serde::{Deserialize, Serialize};

use pacer_client::{
    validate_base_url, ApprovalActionRequest, ClientChangeRecordRequest, DbSessionDto,
    DbaFeedbackRequest, DesktopAuditSyncEntry, DesktopAuditSyncResultDto, DesktopMdmPolicy,
    DryRunResultDto, ForwardProdTicketRequest, ForwardProdTicketResultDto, LoginRequest,
    ManagedQueryRequest, NonProdGovernancePolicyDto, PacerClient, PacerInstance,
    PacerProxyBackend, PendingApprovalDto, QrLoginDto, RescheduleTicketRequest,
    ResubmitTicketRequest, RoutingPreviewRequest, ServerDriverOverviewDto,
    ServerDriverReloadResultDto, ServerDriverTestResultDto, ServerDriverUploadResultDto,
    SqlAuditCheckRequest, SqlQueryResultDto, SqlTicketDto, SubmitTicketRequest,
    TicketWorkbenchResponseDto, UserInfoDto,
};
use pacer_core::{
    write_atomic_restricted_file, AuditEvent, ConnectionFingerprint, ConnectionMode,
    ConnectionProfile, CoreError, CoreResult, DbBackend, DbEngineType, EnvLevel, ExtensionKind,
    ExtensionMeta, GovernanceExtension, PreExecuteDecision, WorkspaceProject,
};
use pacer_dbeaver_io::{match_profiles_with_pacer, MatchKind, MatchResult};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::audit_store::AuditFilter;
use crate::commands::{AppState, GovernanceProviderConfig, GovernanceResponseMapping};

pub const PACER_ACCESS_TOKEN_KEY: &str = "__pacer_server_access_token__";
pub const PACER_REFRESH_TOKEN_KEY: &str = "__pacer_server_refresh_token__";
pub const PACER_PLUGIN_TOKEN_PREFIX: &str = "__pacer_plugin_token_";
pub const PACER_PLUGIN_REFRESH_PREFIX: &str = "__pacer_plugin_refresh_";
pub const PACER_PLUGIN_USER_PREFIX: &str = "__pacer_plugin_user_";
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
    #[serde(default)]
    pub auto_cloud_backup: bool,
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
            auto_cloud_backup: false,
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
    /// 服务端下发的受管连接本机 MCP 暴露允许开关（默认 false，防本机第三方 AI 代理拖库）
    #[serde(default)]
    pub allow_local_mcp_managed: bool,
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
            allow_local_mcp_managed: false,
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
    pub fn server_allows_local_mcp(&self) -> bool {
        self.config
            .read()
            .ok()
            .and_then(|g| g.as_ref().map(|c| c.allow_local_mcp_managed))
            .unwrap_or(false)
    }

    pub fn load(storage_dir: &Path, persisted_vault: &HashMap<String, String>) -> Arc<Self> {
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
            .and_then(|g| {
                g.as_ref()
                    .map(|c| c.token().is_some() || c.refresh_token().is_some())
            })
            .unwrap_or(false)
    }

    pub fn current_client(&self) -> Result<PacerClient, String> {
        self.client
            .read()
            .map_err(|e| e.to_string())?
            .clone()
            .filter(|c| c.token().is_some() || c.refresh_token().is_some())
            .ok_or_else(|| {
                "PACER_AUTH_REQUIRED: 尚未登录 Pacer 企业治理平台，请先点击顶部登录连接服务端"
                    .to_string()
            })
    }

    pub fn resolve_proxy_backend(&self, instance_id: i64) -> Result<Arc<dyn DbBackend>, String> {
        self.resolve_proxy_backend_with_hint(instance_id, None)
    }

    pub fn resolve_proxy_backend_with_hint(
        &self,
        instance_id: i64,
        db_type_hint: Option<&DbEngineType>,
    ) -> Result<Arc<dyn DbBackend>, String> {
        let client = self.current_client()?;
        let cached_instance = self
            .instances
            .read()
            .map_err(|e| e.to_string())?
            .get(&instance_id)
            .cloned();
        let fallback_db_type = db_type_hint
            .map(|e| e.as_pacer_db_type().to_string())
            .unwrap_or_else(|| "mysql".to_string());
        let instance = cached_instance.unwrap_or(PacerInstance {
            tenant_id: Some(client.tenant_id()),
            id: instance_id,
            name: format!("Pacer Instance #{instance_id}"),
            db_type: Some(fallback_db_type),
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

    pub fn find_matching_instance(&self, fp: &ConnectionFingerprint) -> Option<(i64, String)> {
        let map = self.instances.read().ok()?;
        let mut host_port_match: Option<(i64, String)> = None;
        for inst in map.values() {
            let engine = DbEngineType::from_str_loose(inst.db_type.as_deref().unwrap_or("mysql"));
            let cand_fp = ConnectionFingerprint {
                db_type: engine.clone(),
                host: inst.host.clone(),
                port: inst.port.or_else(|| engine.default_port()),
                database: inst.database_name.clone(),
            };
            if fp.matches_exact_host_port_db(&cand_fp) {
                return Some((inst.id, inst.name.clone()));
            }
            if host_port_match.is_none() && fp.matches_host_port(&cand_fp) {
                host_port_match = Some((inst.id, inst.name.clone()));
            }
        }
        host_port_match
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

        if matches!(
            profile.mode,
            ConnectionMode::PacerManaged { .. }
                | ConnectionMode::Hybrid {
                    prefer_server_proxy: true,
                    ..
                }
        ) {
            let analysis = analyze_sql(sql, &profile.db_type);
            if analysis.overall_kind == SqlAccessKind::ReadOnly {
                return Ok(PreExecuteDecision::Allow);
            }
            return Ok(PreExecuteDecision::RequireApproval {
                reason: "该数据源当前通过 Pacer 服务端纳管代理执行（禁止直连写入），请提交 SQL 变更工单经审核通过后自动执行。".to_string(),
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
    let cfg = state
        .pacer_server
        .config
        .read()
        .ok()
        .and_then(|g| g.clone());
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
        allow_insecure_lan_http: cfg
            .as_ref()
            .map(|c| c.allow_insecure_lan_http)
            .unwrap_or(false),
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
            if let Ok(policy) = client.fetch_desktop_mdm_policy().await {
                state.set_mdm_policy(policy);
            }
            Ok(build_session_dto(state, false))
        }
        Err(CoreError::AuthRequired(_)) => {
            clear_tokens_from_vault(state);
            state.reset_mdm_policy();
            if let Ok(mut g) = state.cloud_sync_passphrase.write() {
                *g = None;
            }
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
    client
        .send_sms_code(phone.trim())
        .await
        .map_err(format_pacer_err)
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
                .login(&LoginRequest::with_phone_code(
                    ph,
                    cd,
                    req.totp_code.clone(),
                ))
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
            message: login_resp.message.or_else(|| {
                Some("该账号已开启双因素认证 (2FA)，请输入 6 位动态验证码".to_string())
            }),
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
    let pub_cfg = client.public_config().await.ok();
    let product_name = pub_cfg
        .as_ref()
        .and_then(|c| c.product_name.clone())
        .filter(|s| !s.trim().is_empty());
    let fetched_mdm = client.fetch_desktop_mdm_policy().await.ok();
    let allow_local_mcp_managed = fetched_mdm
        .as_ref()
        .map(|m| m.allow_local_mcp_managed)
        .unwrap_or_else(|| pub_cfg.as_ref().is_some_and(|c| c.allow_local_mcp_managed));
    if let Some(mdm_policy) = fetched_mdm {
        state.set_mdm_policy(mdm_policy);
    } else {
        let fallback_mdm = DesktopMdmPolicy {
            allow_local_mcp_managed,
            ..Default::default()
        };
        state.set_mdm_policy(fallback_mdm);
    }
    state.touch_activity();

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
    let display_name = product_name.clone().unwrap_or_else(|| base_url_str.clone());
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
        allow_local_mcp_managed,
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
    state.reset_mdm_policy();
    state.last_synced_audit_ts_ms.store(0, Ordering::Relaxed);
    if let Ok(mut g) = state.cloud_sync_passphrase.write() {
        *g = None;
    }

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

    // Evict cached PacerManaged and Hybrid-proxy backends and remove server-managed profiles (never touch Direct/Hybrid profiles!)
    let proxy_evict_ids: Vec<String> = state
        .connections
        .read()
        .map(|list| {
            list.iter()
                .filter(|c| {
                    matches!(
                        c.mode,
                        ConnectionMode::PacerManaged { .. }
                            | ConnectionMode::Hybrid {
                                prefer_server_proxy: true,
                                ..
                            }
                    )
                })
                .map(|c| c.id.clone())
                .collect()
        })
        .unwrap_or_default();
    let has_managed = state
        .connections
        .read()
        .map(|list| list.iter().any(|c| matches!(c.mode, ConnectionMode::PacerManaged { .. })))
        .unwrap_or(false);
    if !proxy_evict_ids.is_empty() {
        state.remove_active_backends_pub(&proxy_evict_ids).await;
    }
    if has_managed {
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
    let instances = client
        .managed_list_instances()
        .await
        .map_err(format_pacer_err)?;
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
                    description: Some(format!(
                        "由 Pacer 企业治理平台 ({workspace_url}) 统一安全托管，零密码代理直连"
                    )),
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
            if matches!(c.mode, ConnectionMode::PacerManaged { .. })
                && !incoming_ids.contains(&c.id)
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
            let t = client
                .withdraw_ticket(tid)
                .await
                .map_err(format_pacer_err)?;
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
// Server Dynamic Driver Hot-Swap Commands
// ============================================================================

pub(crate) fn sync_local_instance_binding(
    state: &AppState,
    profile_id: &str,
    instance_id: Option<i64>,
) -> Result<(), String> {
    let mut guard = state
        .pacer_server
        .config
        .write()
        .map_err(|e| e.to_string())?;
    let mut cfg = guard.clone().unwrap_or_default();
    match instance_id.filter(|&id| id > 0) {
        Some(iid) => {
            cfg.prefs
                .local_instance_bindings
                .insert(profile_id.to_string(), iid);
        }
        None => {
            cfg.prefs.local_instance_bindings.remove(profile_id);
        }
    }
    persist_server_config(&state.storage_dir, Some(&cfg))?;
    *guard = Some(cfg);
    Ok(())
}

pub async fn pacer_list_server_drivers_cmd(
    state: &AppState,
) -> Result<ServerDriverOverviewDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .list_server_drivers()
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_reload_server_drivers_cmd(
    state: &AppState,
) -> Result<ServerDriverReloadResultDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .reload_server_drivers()
        .await
        .map_err(format_pacer_err)?;
    state.evict_pacer_proxy_backends(None).await;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_upload_server_driver_cmd(
    state: &AppState,
    file_path: String,
    db_type: Option<String>,
    driver_class_name: Option<String>,
) -> Result<ServerDriverUploadResultDto, String> {
    let canon = state.validate_read_path(&file_path)?;
    let client = state.pacer_server.current_client()?;
    let res = client
        .upload_server_driver(&canon, db_type.as_deref(), driver_class_name.as_deref())
        .await
        .map_err(format_pacer_err)?;

    let bound_types: Vec<String> = res
        .uploaded_jar
        .as_ref()
        .map(|j| j.bound_db_types.clone())
        .unwrap_or_default();
    if let Some(dt) = db_type.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        state.evict_pacer_proxy_backends(Some(dt)).await;
    } else if !bound_types.is_empty() {
        for dt in &bound_types {
            state.evict_pacer_proxy_backends(Some(dt)).await;
        }
    } else {
        state.evict_pacer_proxy_backends(None).await;
    }

    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_bind_server_driver_cmd(
    state: &AppState,
    db_type: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
) -> Result<ServerDriverOverviewDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .bind_server_driver(
            &db_type,
            jar_file_name.as_deref(),
            driver_class_name.as_deref(),
        )
        .await
        .map_err(format_pacer_err)?;
    state.evict_pacer_proxy_backends(Some(&db_type)).await;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_delete_server_driver_cmd(
    state: &AppState,
    file_name: String,
) -> Result<ServerDriverOverviewDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .delete_server_driver(&file_name)
        .await
        .map_err(format_pacer_err)?;
    state.evict_pacer_proxy_backends(None).await;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

pub async fn pacer_test_server_driver_cmd(
    state: &AppState,
    db_type: String,
    jdbc_url: Option<String>,
    username: Option<String>,
    password: Option<String>,
) -> Result<ServerDriverTestResultDto, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .test_server_driver(
            &db_type,
            jdbc_url.as_deref(),
            username.as_deref(),
            password.as_deref(),
        )
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

// ============================================================================
// Enterprise Desktop MDM Policy, Managed Gateway Proxy, Audit Sync & PROD Forward
// ============================================================================

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ForwardProdTicketInput {
    #[serde(default)]
    pub instance_id: Option<i64>,
    #[serde(default)]
    pub connection_id: Option<String>,
    #[serde(default)]
    pub db_name: Option<String>,
    pub sql_text: String,
    #[serde(default)]
    pub rollback_sql_text: Option<String>,
    #[serde(default)]
    pub action_category: Option<String>,
    #[serde(default)]
    pub reason: Option<String>,
}

/// Fetches or returns the active enterprise Desktop MDM policy (`GET /api/v1/desktop/mdm-policy`).
/// When not connected to an enterprise server, returns permissive standalone defaults (still
/// respecting compile-time `enterprise-managed` feature restrictions).
pub async fn pacer_get_mdm_policy_cmd(
    state: &AppState,
    refresh_remote: bool,
) -> Result<DesktopMdmPolicy, String> {
    if refresh_remote && state.pacer_server.is_connected() {
        if let Ok(client) = state.pacer_server.current_client() {
            match client.fetch_desktop_mdm_policy().await {
                Ok(policy) => {
                    state.set_mdm_policy(policy.clone());
                    if let Ok(mut cfg_guard) = state.pacer_server.config.write() {
                        if let Some(ref mut cfg) = *cfg_guard {
                            cfg.allow_local_mcp_managed = policy.allow_local_mcp_managed;
                            let _ = persist_server_config(&state.storage_dir, Some(cfg));
                        }
                    }
                    sync_tokens_to_vault(state, &client);
                }
                Err(CoreError::AuthRequired(msg)) => {
                    return Err(format_pacer_err(CoreError::AuthRequired(msg)));
                }
                Err(err) => {
                    log::warn!("Failed refreshing remote MDM policy, using cached policy: {err}");
                }
            }
        }
    }
    Ok(state.effective_mdm_policy())
}

/// Lists sanitized enterprise managed instances via `GET /api/v1/desktop/managed/instances`.
pub async fn pacer_managed_list_instances_cmd(
    state: &AppState,
) -> Result<Vec<PacerInstance>, String> {
    state.touch_activity();
    let client = state.pacer_server.current_client()?;
    let instances = client
        .managed_list_instances()
        .await
        .map_err(format_pacer_err)?;
    if let Ok(mut map) = state.pacer_server.instances.write() {
        for inst in &instances {
            map.insert(inst.id, inst.clone());
        }
    }
    sync_tokens_to_vault(state, &client);
    Ok(instances)
}

/// Lists databases for a managed instance via enterprise gateway (zero DB credentials on client).
pub async fn pacer_managed_list_databases_cmd(
    state: &AppState,
    instance_id: i64,
) -> Result<Vec<String>, String> {
    state.touch_activity();
    let client = state.pacer_server.current_client()?;
    let dbs = client
        .managed_list_databases(instance_id)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(dbs)
}

/// Lists tables for a managed instance database via enterprise gateway.
pub async fn pacer_managed_list_tables_cmd(
    state: &AppState,
    instance_id: i64,
    db_name: String,
) -> Result<Vec<BTreeMap<String, serde_json::Value>>, String> {
    state.touch_activity();
    let client = state.pacer_server.current_client()?;
    let tables = client
        .managed_list_tables(instance_id, &db_name)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(tables)
}

/// Lists columns for a managed instance table via enterprise gateway.
pub async fn pacer_managed_get_columns_cmd(
    state: &AppState,
    instance_id: i64,
    db_name: String,
    table_name: String,
) -> Result<Vec<BTreeMap<String, serde_json::Value>>, String> {
    state.touch_activity();
    let client = state.pacer_server.current_client()?;
    let cols = client
        .managed_get_columns(instance_id, &db_name, &table_name)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(cols)
}

/// Executes a read-only SQL query through Pacer Server enterprise managed gateway
/// (`POST /api/v1/desktop/managed/query`) with server-side AST masking and row budget.
pub async fn pacer_managed_execute_query_cmd(
    state: &AppState,
    req: ManagedQueryRequest,
) -> Result<SqlQueryResultDto, String> {
    state.touch_activity();
    let client = state.pacer_server.current_client()?;
    let res = client
        .managed_execute_query(&req)
        .await
        .map_err(format_pacer_err)?;
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

/// Reads recent redacted local audit records from `AuditStore` (`audit.db`) and appends them
/// to Pacer Server tamper-evident audit chain (`POST /api/v1/desktop/audit/sync`), honoring
/// `DesktopMdmPolicy.sync_desktop_audit_to_server`.
pub async fn pacer_sync_audit_to_server_cmd(
    state: &AppState,
    limit: Option<u32>,
) -> Result<DesktopAuditSyncResultDto, String> {
    let mdm = state.effective_mdm_policy();
    if mdm.enterprise_managed_active && !mdm.sync_desktop_audit_to_server {
        return Ok(DesktopAuditSyncResultDto {
            synced_count: 0,
            skipped_count: 0,
            failed_count: 0,
            latest_synced_ts_ms: None,
            message: Some("当前企业安全策略未开启桌面审计链同步".to_string()),
        });
    }

    let client = state.pacer_server.current_client()?;
    let last_ts = state.last_synced_audit_ts_ms.load(Ordering::Relaxed);
    let mut rows = state
        .audit_store
        .search(AuditFilter {
            from_ts_ms: if last_ts > 0 {
                Some(last_ts.saturating_add(1))
            } else {
                None
            },
            limit: Some(limit.unwrap_or(100).clamp(1, 200)),
            ..Default::default()
        })
        .await?;

    if rows.is_empty() {
        return Ok(DesktopAuditSyncResultDto {
            synced_count: 0,
            skipped_count: 0,
            failed_count: 0,
            latest_synced_ts_ms: (last_ts > 0).then_some(last_ts),
            message: Some("暂无新增本地审计记录需要同步".to_string()),
        });
    }

    // Send in ascending timestamp order so server tamper-evident hash chain preserves chronological order.
    rows.reverse();
    let max_ts = rows.iter().map(|r| r.ts_ms).max().unwrap_or(last_ts);
    let entries: Vec<DesktopAuditSyncEntry> = rows
        .into_iter()
        .map(|r| DesktopAuditSyncEntry {
            local_id: r.id,
            connection_name: r.connection_name,
            env: r.env,
            dialect: r.dialect,
            sql_redacted: r.sql_redacted,
            action_category: r.action_category,
            policy_decision: r.policy_decision,
            duration_ms: r.duration_ms,
            row_count: r.row_count,
            status: r.status,
            error_redacted: r.error_redacted,
            ts_ms: Some(r.ts_ms),
        })
        .collect();

    let mut res = client
        .sync_audit_entries(&entries)
        .await
        .map_err(format_pacer_err)?;
    state.last_synced_audit_ts_ms.store(max_ts, Ordering::Relaxed);
    res.latest_synced_ts_ms = Some(max_ts);
    sync_tokens_to_vault(state, &client);
    Ok(res)
}

fn resolve_instance_and_db_for_forward(
    state: &AppState,
    explicit_instance_id: Option<i64>,
    connection_id: Option<&str>,
    explicit_db: Option<&str>,
) -> Result<(i64, Option<String>), String> {
    let mut resolved_db = explicit_db
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    if let Some(id) = explicit_instance_id.filter(|&n| n > 0) {
        return Ok((id, resolved_db));
    }

    let Some(cid) = connection_id.map(str::trim).filter(|s| !s.is_empty()) else {
        return Err(
            "缺少目标实例标识，请选择已关联 Pacer 平台的受管实例后再转交审批工单".to_string(),
        );
    };

    if let Some(parsed) = cid
        .strip_prefix("pacer:")
        .and_then(|s| s.parse::<i64>().ok())
        .filter(|&n| n > 0)
    {
        if resolved_db.is_none() {
            if let Ok(prof) = state.get_profile_pub(cid) {
                resolved_db = prof.fingerprint.database.clone();
            }
        }
        return Ok((parsed, resolved_db));
    }

    let profile = state.get_profile_pub(cid)?;
    if resolved_db.is_none() {
        resolved_db = match &profile.mode {
            ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d
                .database
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string),
            ConnectionMode::PacerManaged { .. } => profile.fingerprint.database.clone(),
        };
    }

    let inst_id = match &profile.mode {
        ConnectionMode::PacerManaged { instance_id, .. } => Some(*instance_id),
        ConnectionMode::Hybrid {
            pacer_instance_id, ..
        } => Some(*pacer_instance_id),
        ConnectionMode::Direct(_) => state
            .pacer_server
            .config
            .read()
            .ok()
            .and_then(|g| {
                g.as_ref()
                    .and_then(|c| c.prefs.local_instance_bindings.get(cid).copied())
            })
            .or_else(|| {
                state
                    .pacer_server
                    .find_matching_instance(&profile.fingerprint)
                    .map(|(id, _)| id)
            }),
    };

    match inst_id.filter(|&id| id > 0) {
        Some(id) => Ok((id, resolved_db)),
        None => Err(format!(
            "连接「{}」尚未关联 Pacer 平台纳管实例，请先在平台纳管该实例或配置实例绑定后再转交 Web 审批工单",
            profile.name
        )),
    }
}

/// Forwards an intercepted PROD DML/DDL/Admin change script directly into Pacer Server Web
/// approval workflow (`POST /api/v1/desktop/managed/forward-ticket`).
pub async fn pacer_forward_prod_ticket_cmd(
    state: &AppState,
    input: ForwardProdTicketInput,
) -> Result<ForwardProdTicketResultDto, String> {
    state.touch_activity();
    let sql = input.sql_text.trim();
    if sql.is_empty() {
        return Err("待转交审批的 SQL 内容不能为空".to_string());
    }
    let client = state.pacer_server.current_client()?;
    let (instance_id, db_name) = resolve_instance_and_db_for_forward(
        state,
        input.instance_id,
        input.connection_id.as_deref(),
        input.db_name.as_deref(),
    )?;

    let req = ForwardProdTicketRequest {
        instance_id,
        db_name,
        sql_text: sql.to_string(),
        rollback_sql_text: input
            .rollback_sql_text
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        action_category: input
            .action_category
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        reason: input
            .reason
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| Some("桌面端生产高危变更转交企业审批工单".to_string())),
    };

    let mut res = client
        .forward_prod_ticket(&req)
        .await
        .map_err(format_pacer_err)?;

    // Normalize relative ticketUrl to an absolute clickable URL pointing at the active Pacer Server.
    match res
        .ticket_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
    {
        Some(url) if url.starts_with('/') => {
            res.ticket_url = Some(format!("{}{}", client.base_url(), url));
        }
        Some(url) => {
            res.ticket_url = Some(url);
        }
        None => {
            res.ticket_url = Some(format!("{}/tickets/{}", client.base_url(), res.ticket_id));
        }
    }

    sync_tokens_to_vault(state, &client);
    Ok(res)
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
    let mut guard = state
        .pacer_server
        .config
        .write()
        .map_err(|e| e.to_string())?;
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
    /// "session" | "login" | "save_credentials" | "logout" | "probe" | "list_instances" | "list_groups" | "audit" | "submit" | "record_change" | "list_tickets"
    pub action: String,
    #[serde(default)]
    pub payload: serde_json::Value,
}

fn plugin_token_vault_key(plugin_id: &str) -> String {
    format!("{PACER_PLUGIN_TOKEN_PREFIX}{plugin_id}__")
}

fn plugin_refresh_vault_key(plugin_id: &str) -> String {
    format!("{PACER_PLUGIN_REFRESH_PREFIX}{plugin_id}__")
}

fn plugin_user_vault_key(plugin_id: &str) -> String {
    format!("{PACER_PLUGIN_USER_PREFIX}{plugin_id}__")
}

fn extract_json_value<'a>(val: &'a serde_json::Value, path: &str) -> Option<&'a serde_json::Value> {
    let trimmed = path.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed == "$" || trimmed == "." {
        return Some(val);
    }
    let mut cur = val;
    for seg in trimmed.split('.').map(str::trim).filter(|s| !s.is_empty()) {
        if let Some(obj) = cur.as_object() {
            cur = obj.get(seg)?;
        } else {
            let arr = cur.as_array()?;
            let idx = seg.parse::<usize>().ok()?;
            cur = arr.get(idx)?;
        }
    }
    Some(cur)
}

fn json_value_to_string(val: &serde_json::Value) -> Option<String> {
    match val {
        serde_json::Value::Null => None,
        serde_json::Value::String(s) => {
            let t = s.trim();
            if t.is_empty() {
                None
            } else {
                Some(t.to_string())
            }
        }
        serde_json::Value::Number(n) => Some(n.to_string()),
        serde_json::Value::Bool(b) => Some(b.to_string()),
        _ => None,
    }
}

fn extract_json_path_string(val: &serde_json::Value, path: &str) -> Option<String> {
    extract_json_value(val, path).and_then(json_value_to_string)
}

fn extract_first_path_string(val: &serde_json::Value, paths: &[Option<&str>]) -> Option<String> {
    for p in paths.iter().flatten() {
        if let Some(found) = extract_json_path_string(val, p) {
            return Some(found);
        }
    }
    None
}

fn extract_json_array<'a>(
    val: &'a serde_json::Value,
    primary_path: Option<&str>,
    fallback_paths: &[&str],
) -> Vec<&'a serde_json::Value> {
    if let Some(p) = primary_path.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some(arr) = extract_json_value(val, p).and_then(|v| v.as_array()) {
            return arr.iter().collect();
        }
    }
    if let Some(arr) = val.as_array() {
        return arr.iter().collect();
    }
    for p in fallback_paths {
        if let Some(arr) = extract_json_value(val, p).and_then(|v| v.as_array()) {
            return arr.iter().collect();
        }
    }
    Vec::new()
}

fn parse_http_method(raw: Option<&str>, default: reqwest::Method) -> reqwest::Method {
    match raw.map(|s| s.trim().to_ascii_uppercase()).as_deref() {
        Some("GET") => reqwest::Method::GET,
        Some("POST") => reqwest::Method::POST,
        Some("PUT") => reqwest::Method::PUT,
        Some("PATCH") => reqwest::Method::PATCH,
        Some("DELETE") => reqwest::Method::DELETE,
        _ => default,
    }
}

fn context_value_is_empty(val: Option<&serde_json::Value>) -> bool {
    match val {
        None | Some(serde_json::Value::Null) => true,
        Some(serde_json::Value::String(s)) => s.trim().is_empty(),
        Some(serde_json::Value::Array(a)) => a.is_empty(),
        _ => false,
    }
}

fn copy_alias_if_missing(
    ctx: &mut serde_json::Map<String, serde_json::Value>,
    target: &str,
    sources: &[&str],
) {
    if !context_value_is_empty(ctx.get(target)) {
        return;
    }
    for src in sources {
        if let Some(val) = ctx.get(*src) {
            if !context_value_is_empty(Some(val)) {
                ctx.insert(target.to_string(), val.clone());
                return;
            }
        }
    }
}

fn build_plugin_template_context(
    provider: &GovernanceProviderConfig,
    base_url: &str,
    saved_username: Option<&str>,
    payload: &serde_json::Value,
) -> serde_json::Map<String, serde_json::Value> {
    let mut ctx = serde_json::Map::new();

    // 1. Plugin configured default fields (lowest precedence)
    for (k, v) in &provider.default_fields {
        ctx.insert(k.clone(), v.clone());
    }

    // 2. Provider metadata & saved login username
    ctx.insert("serverUrl".to_string(), serde_json::json!(base_url));
    let console_url = provider
        .web_console_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(base_url)
        .trim_end_matches('/');
    ctx.insert("webConsoleUrl".to_string(), serde_json::json!(console_url));
    ctx.insert(
        "displayName".to_string(),
        serde_json::json!(provider.display_name),
    );
    if let Some(tid) = provider
        .tenant_id
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        ctx.insert("tenantId".to_string(), serde_json::json!(tid));
    }
    ctx.insert(
        "timestamp".to_string(),
        serde_json::json!(Local::now().format("%Y-%m-%d %H:%M:%S").to_string()),
    );
    if let Some(user) = saved_username.map(str::trim).filter(|s| !s.is_empty()) {
        if context_value_is_empty(ctx.get("username")) {
            ctx.insert("username".to_string(), serde_json::json!(user));
        }
        if context_value_is_empty(ctx.get("engineer")) {
            ctx.insert("engineer".to_string(), serde_json::json!(user));
        }
    }

    // 3. Per-request runtime payload (highest precedence; skip null/empty over non-empty defaults!)
    if let Some(obj) = payload.as_object() {
        for (k, v) in obj {
            if !context_value_is_empty(Some(v)) || !ctx.contains_key(k) {
                ctx.insert(k.clone(), v.clone());
            }
        }
    }

    // 4. Smart cross-platform aliases (so {{sql}}/{{sqlText}}, {{reason}}/{{title}}, etc. all work seamlessly)
    copy_alias_if_missing(&mut ctx, "sql", &["sqlText", "sql_content", "full_sql"]);
    copy_alias_if_missing(&mut ctx, "sqlText", &["sql", "sql_content", "full_sql"]);
    copy_alias_if_missing(
        &mut ctx,
        "reason",
        &[
            "title",
            "workflowName",
            "workflow_name",
            "desc",
            "description",
        ],
    );
    copy_alias_if_missing(
        &mut ctx,
        "title",
        &["reason", "workflowName", "workflow_name"],
    );
    copy_alias_if_missing(
        &mut ctx,
        "rollbackSql",
        &["rollbackSqlText", "rollback_sql"],
    );
    copy_alias_if_missing(
        &mut ctx,
        "rollbackSqlText",
        &["rollbackSql", "rollback_sql"],
    );
    copy_alias_if_missing(&mut ctx, "dbName", &["db_name", "database", "schema"]);
    copy_alias_if_missing(&mut ctx, "instanceId", &["instance_id", "instance"]);
    copy_alias_if_missing(
        &mut ctx,
        "instanceName",
        &["instance_name", "source", "connectionName"],
    );
    copy_alias_if_missing(&mut ctx, "groupId", &["group_id"]);
    copy_alias_if_missing(&mut ctx, "groupName", &["group_name"]);
    copy_alias_if_missing(&mut ctx, "isBackup", &["backup", "is_backup"]);
    copy_alias_if_missing(&mut ctx, "backup", &["isBackup", "is_backup"]);
    copy_alias_if_missing(&mut ctx, "username", &["engineer", "account", "email"]);
    copy_alias_if_missing(&mut ctx, "engineer", &["username", "account"]);
    copy_alias_if_missing(&mut ctx, "demandUrl", &["demand_url"]);
    copy_alias_if_missing(&mut ctx, "projectName", &["project", "project_name"]);

    // Derive Archery syntaxType (1=DDL, 2=DML) automatically when omitted
    if context_value_is_empty(ctx.get("syntaxType")) {
        let derived = match ctx
            .get("ticketType")
            .and_then(|v| v.as_str())
            .map(|s| s.to_ascii_uppercase())
            .as_deref()
        {
            Some("DDL_CHANGE") | Some("DDL") => 1_i64,
            _ => 2_i64,
        };
        ctx.insert("syntaxType".to_string(), serde_json::json!(derived));
    }

    ctx
}

fn lookup_ctx_string(
    ctx: &serde_json::Map<String, serde_json::Value>,
    expr: &str,
) -> Option<String> {
    let (key, fallback) = match expr.split_once('|') {
        Some((k, fb)) => (k.trim(), Some(fb.trim())),
        None => (expr.trim(), None),
    };
    if let Some(val) = ctx.get(key).and_then(json_value_to_string) {
        return Some(val);
    }
    fallback
        .filter(|fb| !fb.is_empty())
        .map(std::string::ToString::to_string)
}

fn lookup_ctx_raw(
    ctx: &serde_json::Map<String, serde_json::Value>,
    expr: &str,
) -> Option<serde_json::Value> {
    let (key, fallback) = match expr.split_once('|') {
        Some((k, fb)) => (k.trim(), Some(fb.trim())),
        None => (expr.trim(), None),
    };
    if let Some(val) = ctx.get(key) {
        if !context_value_is_empty(Some(val)) {
            return Some(val.clone());
        }
    }
    fallback
        .filter(|fb| !fb.is_empty())
        .map(|fb| serde_json::from_str(fb).unwrap_or_else(|_| serde_json::json!(fb)))
}

fn parse_bool_loose(raw: &str) -> Option<bool> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "true" | "1" | "yes" | "y" | "on" => Some(true),
        "false" | "0" | "no" | "n" | "off" => Some(false),
        _ => None,
    }
}

fn interpolate_template_str(
    tpl: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
    encode_path_segment: bool,
) -> String {
    let mut out = String::with_capacity(tpl.len());
    let mut rest = tpl;
    while let Some(start) = rest.find("{{") {
        out.push_str(&rest[..start]);
        let after_open = &rest[start + 2..];
        let Some(end) = after_open.find("}}") else {
            out.push_str(&rest[start..]);
            return out;
        };
        let token = after_open[..end].trim();
        let val = lookup_ctx_string(ctx, token).unwrap_or_default();
        if encode_path_segment {
            let encoded: String = url::form_urlencoded::byte_serialize(val.as_bytes()).collect();
            out.push_str(&encoded);
        } else {
            out.push_str(&val);
        }
        rest = &after_open[end + 2..];
    }
    out.push_str(rest);
    out
}

/// Renders a declarative JSON template recursively.
/// Returns `None` only when an optional directive (`{{$opt:...}}` / `{{$opt_int:...}}`) resolves empty
/// so object keys can be cleanly omitted.
fn render_template_value(
    tpl: &serde_json::Value,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> Option<serde_json::Value> {
    match tpl {
        serde_json::Value::String(s) => {
            let trimmed = s.trim();
            if trimmed.starts_with("{{$")
                && trimmed.ends_with("}}")
                && !trimmed[3..trimmed.len() - 2].contains("}}")
            {
                let inner = &trimmed[3..trimmed.len() - 2];
                if let Some((directive, expr)) = inner.split_once(':') {
                    match directive.trim().to_ascii_lowercase().as_str() {
                        "int" => {
                            let parsed = lookup_ctx_string(ctx, expr)
                                .and_then(|v| v.trim().parse::<i64>().ok());
                            return Some(
                                parsed.map_or(serde_json::Value::Null, |n| serde_json::json!(n)),
                            );
                        }
                        "opt_int" => {
                            let parsed = lookup_ctx_string(ctx, expr)
                                .and_then(|v| v.trim().parse::<i64>().ok());
                            return parsed.map(|n| serde_json::json!(n));
                        }
                        "float" => {
                            let parsed = lookup_ctx_string(ctx, expr)
                                .and_then(|v| v.trim().parse::<f64>().ok());
                            return Some(
                                parsed.map_or(serde_json::Value::Null, |n| serde_json::json!(n)),
                            );
                        }
                        "bool" => {
                            let parsed =
                                lookup_ctx_string(ctx, expr).and_then(|v| parse_bool_loose(&v));
                            return Some(
                                parsed.map_or(serde_json::Value::Null, |b| serde_json::json!(b)),
                            );
                        }
                        "opt" => {
                            return lookup_ctx_string(ctx, expr).map(|v| serde_json::json!(v));
                        }
                        "raw" => {
                            return Some(
                                lookup_ctx_raw(ctx, expr).unwrap_or(serde_json::Value::Null),
                            );
                        }
                        "csv" => {
                            let items: Vec<serde_json::Value> = match lookup_ctx_raw(ctx, expr) {
                                Some(serde_json::Value::Array(arr)) => arr,
                                Some(other) => json_value_to_string(&other)
                                    .unwrap_or_default()
                                    .split([',', ';', '，'])
                                    .map(str::trim)
                                    .filter(|x| !x.is_empty())
                                    .map(|x| serde_json::json!(x))
                                    .collect(),
                                None => Vec::new(),
                            };
                            return Some(serde_json::Value::Array(items));
                        }
                        _ => {}
                    }
                }
            }
            Some(serde_json::Value::String(interpolate_template_str(
                s, ctx, false,
            )))
        }
        serde_json::Value::Array(arr) => {
            let mut out = Vec::with_capacity(arr.len());
            for item in arr {
                if let Some(rendered) = render_template_value(item, ctx) {
                    out.push(rendered);
                }
            }
            Some(serde_json::Value::Array(out))
        }
        serde_json::Value::Object(map) => {
            let mut out = serde_json::Map::with_capacity(map.len());
            for (k, v) in map {
                if let Some(rendered) = render_template_value(v, ctx) {
                    out.insert(k.clone(), rendered);
                }
            }
            Some(serde_json::Value::Object(out))
        }
        other => Some(other.clone()),
    }
}

fn render_endpoint_url(
    base_url: &str,
    rel_path: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> String {
    let interpolated = interpolate_template_str(rel_path.trim(), ctx, true);
    let clean = if interpolated.starts_with('/') {
        interpolated
    } else {
        format!("/{interpolated}")
    };
    format!("{base_url}{clean}")
}

fn encode_json_as_form(val: &serde_json::Value) -> String {
    let mut serializer = url::form_urlencoded::Serializer::new(String::new());
    if let Some(obj) = val.as_object() {
        for (k, v) in obj {
            match v {
                serde_json::Value::Null => {}
                serde_json::Value::String(s) => {
                    serializer.append_pair(k, s);
                }
                serde_json::Value::Number(n) => {
                    serializer.append_pair(k, &n.to_string());
                }
                serde_json::Value::Bool(b) => {
                    serializer.append_pair(k, if *b { "true" } else { "false" });
                }
                other => {
                    if let Ok(s) = serde_json::to_string(other) {
                        serializer.append_pair(k, &s);
                    }
                }
            }
        }
    }
    serializer.finish()
}

fn normalize_external_status(raw: &str) -> String {
    let lower = raw.trim().to_ascii_lowercase();
    match lower.as_str() {
        "workflow_manreviewing"
        | "wait_for_audit"
        | "waiting"
        | "pending"
        | "pending_approval"
        | "auditing"
        | "open"
        | "0" => "AUDITING".to_string(),
        "workflow_review_pass"
        | "workflow_timingtask"
        | "workflow_queuing"
        | "wait_for_execution"
        | "approved"
        | "pass"
        | "1" => "APPROVED".to_string(),
        "workflow_executing" | "executing" | "running" | "2" => "EXECUTING".to_string(),
        "workflow_finish" | "finished" | "executed" | "done" | "success" | "completed" | "3" => {
            "EXECUTED".to_string()
        }
        "workflow_exception" | "exec_failed" | "execution_failed" | "failed" | "error" => {
            "EXECUTION_FAILED".to_string()
        }
        "workflow_autoreviewwrong" | "rejected" | "reject" | "denied" => "REJECTED".to_string(),
        "workflow_abort" | "terminated" | "aborted" | "canceled" | "cancelled" | "closed" => {
            "TERMINATED".to_string()
        }
        _ => {
            let up = raw.trim().to_ascii_uppercase();
            if up.is_empty() {
                "AUDITING".to_string()
            } else {
                up
            }
        }
    }
}

fn normalize_audit_response(
    parsed: &serde_json::Value,
    mapping: Option<&GovernanceResponseMapping>,
) -> serde_json::Value {
    let raw_items = extract_json_array(
        parsed,
        mapping.and_then(|m| m.audit_violations_path.as_deref()),
        &[
            "violations",
            "rows",
            "results",
            "items",
            "data.violations",
            "data.rows",
            "data.results",
            "data.items",
            "data",
        ],
    );

    let mut violations = Vec::new();
    let mut error_count = 0usize;
    let mut warning_count = 0usize;

    for item in raw_items {
        // Archery Inception/goInception rows have numeric `errlevel`: 0=OK, 1=WARN, 2=ERROR
        if let Some(errlevel_val) = item.get("errlevel") {
            let lvl_num = errlevel_val
                .as_i64()
                .or_else(|| errlevel_val.as_str().and_then(|s| s.parse::<i64>().ok()))
                .unwrap_or(0);
            if lvl_num == 0 {
                continue;
            }
            let level = if lvl_num >= 2 { "ERROR" } else { "WARN" };
            if level == "ERROR" {
                error_count += 1;
            } else {
                warning_count += 1;
            }
            let msg = extract_first_path_string(
                item,
                &[
                    mapping.and_then(|m| m.violation_message_path.as_deref()),
                    Some("errormessage"),
                    Some("message"),
                    Some("description"),
                ],
            )
            .unwrap_or_else(|| "SQL 审核存在告警".to_string());
            let sql_snippet = extract_json_path_string(item, "sql").unwrap_or_default();
            let rule_name = extract_first_path_string(
                item,
                &[
                    mapping.and_then(|m| m.violation_rule_path.as_deref()),
                    Some("stage"),
                    Some("ruleName"),
                ],
            )
            .unwrap_or_else(|| {
                if sql_snippet.is_empty() {
                    "Archery 审核引擎".to_string()
                } else {
                    sql_snippet.chars().take(48).collect()
                }
            });
            violations.push(serde_json::json!({
                "level": level,
                "ruleName": rule_name,
                "message": msg,
                "sql": sql_snippet,
            }));
            continue;
        }

        let level_raw = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.violation_level_path.as_deref()),
                Some("level"),
                Some("severity"),
                Some("audit_level"),
            ],
        )
        .unwrap_or_else(|| "WARN".to_string());
        let level_up = level_raw.to_ascii_uppercase();
        if level_up == "NORMAL" || level_up == "PASS" || level_up == "OK" || level_up == "INFO" {
            continue;
        }
        let level = if matches!(level_up.as_str(), "ERROR" | "CRITICAL" | "BLOCK" | "HIGH") {
            error_count += 1;
            "ERROR"
        } else {
            warning_count += 1;
            "WARN"
        };
        let rule_name = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.violation_rule_path.as_deref()),
                Some("ruleName"),
                Some("rule_name"),
                Some("ruleCode"),
                Some("code"),
            ],
        )
        .unwrap_or_else(|| "平台规范".to_string());
        let message = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.violation_message_path.as_deref()),
                Some("message"),
                Some("description"),
                Some("errormessage"),
                Some("suggestion"),
                Some("detail"),
            ],
        )
        .unwrap_or_default();
        if !message.is_empty() {
            violations.push(serde_json::json!({
                "level": level,
                "ruleName": rule_name,
                "message": message,
            }));
        }
    }

    serde_json::json!({
        "passed": error_count == 0,
        "errorCount": error_count,
        "warningCount": warning_count,
        "violations": violations,
        "raw": parsed,
    })
}

fn render_ticket_url(
    mapping: Option<&GovernanceResponseMapping>,
    base_url: &str,
    provider: &GovernanceProviderConfig,
    ticket_id: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> Option<String> {
    let tpl = mapping
        .and_then(|m| m.ticket_url_template.as_deref())
        .map(str::trim)
        .filter(|s| !s.is_empty())?;
    if ticket_id.trim().is_empty() {
        return None;
    }
    let mut url_ctx = ctx.clone();
    url_ctx.insert("ticketId".to_string(), serde_json::json!(ticket_id));
    url_ctx.insert("id".to_string(), serde_json::json!(ticket_id));
    url_ctx.insert("workflowId".to_string(), serde_json::json!(ticket_id));
    let web_base = provider
        .web_console_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(base_url)
        .trim_end_matches('/');
    url_ctx.insert("serverUrl".to_string(), serde_json::json!(web_base));
    url_ctx.insert("webConsoleUrl".to_string(), serde_json::json!(web_base));
    let rendered = interpolate_template_str(tpl, &url_ctx, false);
    if rendered.starts_with("http://") || rendered.starts_with("https://") {
        Some(rendered)
    } else {
        None
    }
}

fn normalize_submit_response(
    parsed: &serde_json::Value,
    provider: &GovernanceProviderConfig,
    base_url: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> serde_json::Value {
    let mapping = provider.response_mapping.as_ref();
    let ticket_id = extract_first_path_string(
        parsed,
        &[
            mapping.and_then(|m| m.ticket_id_path.as_deref()),
            Some("workflow_id"),
            Some("id"),
            Some("workflow.id"),
            Some("data.workflow_id"),
            Some("data.id"),
            Some("data.ticketId"),
            Some("data.workflow_name"),
            Some("ticketId"),
            Some("order_id"),
            Some("data.order_id"),
            Some("name"),
        ],
    )
    .unwrap_or_default();
    let ticket_url = render_ticket_url(mapping, base_url, provider, &ticket_id, ctx);
    let message = extract_first_path_string(
        parsed,
        &[
            mapping.and_then(|m| m.message_path.as_deref()),
            Some("message"),
            Some("msg"),
            Some("detail"),
            Some("data.message"),
        ],
    );
    serde_json::json!({
        "ticketId": if ticket_id.is_empty() { serde_json::Value::Null } else { serde_json::json!(ticket_id) },
        "ticketUrl": ticket_url,
        "message": message,
        "raw": parsed,
    })
}

fn normalize_list_tickets_response(
    parsed: &serde_json::Value,
    provider: &GovernanceProviderConfig,
    base_url: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> serde_json::Value {
    let mapping = provider.response_mapping.as_ref();
    let raw_items = extract_json_array(
        parsed,
        mapping.and_then(|m| m.list_items_path.as_deref()),
        &[
            "results",
            "records",
            "items",
            "issues",
            "data.records",
            "data.results",
            "data.list",
            "data.items",
            "data",
        ],
    );

    let mut records = Vec::with_capacity(raw_items.len());
    for (idx, item) in raw_items.iter().enumerate() {
        let id = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_id_path.as_deref()),
                Some("id"),
                Some("workflow_id"),
                Some("ticketId"),
                Some("order_id"),
                Some("uid"),
                Some("name"),
            ],
        )
        .unwrap_or_else(|| format!("ext-{}", idx + 1));
        let title = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_title_path.as_deref()),
                Some("workflow_name"),
                Some("subject"),
                Some("reason"),
                Some("title"),
                Some("desc"),
                Some("text"),
            ],
        )
        .unwrap_or_else(|| format!("工单 #{id}"));
        let raw_status = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_status_path.as_deref()),
                Some("status"),
                Some("state"),
                Some("workflow_status"),
            ],
        )
        .unwrap_or_else(|| "AUDITING".to_string());
        let status = normalize_external_status(&raw_status);
        let instance_name = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_instance_path.as_deref()),
                Some("instance_name"),
                Some("instanceName"),
                Some("instance.instance_name"),
                Some("source"),
                Some("connectionName"),
                Some("instance"),
            ],
        )
        .unwrap_or_else(|| provider.display_name.clone());
        let db_name = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_db_path.as_deref()),
                Some("db_name"),
                Some("dbName"),
                Some("data_base"),
                Some("database"),
            ],
        )
        .unwrap_or_default();
        let env = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_env_path.as_deref()),
                Some("env"),
                Some("environment"),
                Some("group_name"),
            ],
        )
        .unwrap_or_else(|| "UNKNOWN".to_string());
        let sql_text = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_sql_path.as_deref()),
                Some("sql_content"),
                Some("sqlText"),
                Some("sql"),
                Some("description"),
            ],
        )
        .unwrap_or_default();
        let creator = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_creator_path.as_deref()),
                Some("engineer_display"),
                Some("engineer"),
                Some("create_user_name"),
                Some("applicantName"),
                Some("username"),
                Some("creator"),
            ],
        )
        .unwrap_or_else(|| "-".to_string());
        let create_time = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.item_time_path.as_deref()),
                Some("create_time"),
                Some("createTime"),
                Some("created_at"),
                Some("date"),
            ],
        );
        let ticket_url = render_ticket_url(mapping, base_url, provider, &id, ctx);

        records.push(serde_json::json!({
            "id": id,
            "businessKey": id,
            "reason": title,
            "status": status,
            "rawStatus": raw_status,
            "instanceName": instance_name,
            "dbName": db_name,
            "env": env,
            "sqlText": sql_text,
            "applicantName": creator,
            "createTime": create_time,
            "ticketUrl": ticket_url,
            "raw": item,
        }));
    }

    let total = parsed
        .get("count")
        .or_else(|| parsed.get("total"))
        .or_else(|| extract_json_value(parsed, "data.total"))
        .and_then(|v| v.as_u64())
        .unwrap_or(records.len() as u64);

    serde_json::json!({
        "records": records,
        "total": total,
        "raw": parsed,
    })
}

fn normalize_instances_response(
    parsed: &serde_json::Value,
    mapping: Option<&GovernanceResponseMapping>,
) -> serde_json::Value {
    let raw_items = extract_json_array(
        parsed,
        mapping.and_then(|m| m.instances_list_path.as_deref()),
        &[
            "results",
            "instances",
            "data.results",
            "data.instances",
            "data.list",
            "data",
        ],
    );
    let mut instances = Vec::with_capacity(raw_items.len());
    for item in raw_items {
        let id = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.instance_id_path.as_deref()),
                Some("id"),
                Some("instance_id"),
                Some("instance_name"),
                Some("name"),
            ],
        );
        let Some(id_val) = id else {
            continue;
        };
        let name = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.instance_name_path.as_deref()),
                Some("instance_name"),
                Some("name"),
                Some("title"),
            ],
        )
        .unwrap_or_else(|| id_val.clone());
        let db_type = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.instance_db_type_path.as_deref()),
                Some("db_type"),
                Some("dbType"),
                Some("engine"),
                Some("type"),
            ],
        )
        .unwrap_or_else(|| "mysql".to_string());
        let host = extract_json_path_string(item, "host");
        let port = extract_json_path_string(item, "port");
        instances.push(serde_json::json!({
            "id": id_val,
            "name": name,
            "dbType": db_type,
            "host": host,
            "port": port,
            "raw": item,
        }));
    }
    serde_json::json!({
        "instances": instances,
        "raw": parsed,
    })
}

fn normalize_groups_response(
    parsed: &serde_json::Value,
    mapping: Option<&GovernanceResponseMapping>,
) -> serde_json::Value {
    let raw_items = extract_json_array(
        parsed,
        mapping.and_then(|m| m.groups_list_path.as_deref()),
        &[
            "results",
            "groups",
            "data.results",
            "data.groups",
            "data.list",
            "data",
        ],
    );
    let mut groups = Vec::with_capacity(raw_items.len());
    for item in raw_items {
        let id = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.group_id_path.as_deref()),
                Some("group_id"),
                Some("id"),
                Some("name"),
            ],
        );
        let Some(id_val) = id else {
            continue;
        };
        let name = extract_first_path_string(
            item,
            &[
                mapping.and_then(|m| m.group_name_path.as_deref()),
                Some("group_name"),
                Some("name"),
            ],
        )
        .unwrap_or_else(|| id_val.clone());
        groups.push(serde_json::json!({
            "id": id_val,
            "name": name,
            "raw": item,
        }));
    }
    serde_json::json!({
        "groups": groups,
        "raw": parsed,
    })
}

fn resolve_custom_provider(
    state: &AppState,
    plugin_id: &str,
) -> Result<GovernanceProviderConfig, String> {
    let plugins_dir = state.storage_dir.join("plugins");
    let entries = std::fs::read_dir(&plugins_dir).map_err(|e| format!("无法读取插件目录: {e}"))?;
    for entry in entries.flatten() {
        let path = entry.path();
        let manifest_path = if path.is_dir() {
            path.join("pacer-plugin.json")
        } else if path
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|n| n.ends_with(".pacer-plugin.json"))
        {
            path
        } else {
            continue;
        };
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
                return Err(format!(
                    "治理插件「{}」当前已禁用，请先在插件中心启用",
                    parsed.name
                ));
            }
            return parsed.governance_provider.ok_or_else(|| {
                format!(
                    "插件「{}」未配置 governanceProvider 服务端接入参数",
                    parsed.name
                )
            });
        }
    }
    Err(format!("未找到治理平台插件: {plugin_id}"))
}

fn read_plugin_vault(state: &AppState, key: &str) -> Option<String> {
    state
        .passwords
        .read()
        .ok()
        .and_then(|m| m.get(key).cloned())
        .or_else(|| {
            state
                .persisted_passwords
                .read()
                .ok()
                .and_then(|m| m.get(key).cloned())
        })
        .filter(|s| !s.trim().is_empty())
}

fn write_plugin_vault(state: &AppState, key: String, value: Option<String>) {
    let mut changed = false;
    if let (Ok(mut mem), Ok(mut persisted)) =
        (state.passwords.write(), state.persisted_passwords.write())
    {
        match value.filter(|s| !s.trim().is_empty()) {
            Some(v) => {
                if persisted.get(&key) != Some(&v) {
                    persisted.insert(key.clone(), v.clone());
                    changed = true;
                }
                mem.insert(key, v);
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

fn read_plugin_token(state: &AppState, plugin_id: &str) -> Option<String> {
    read_plugin_vault(state, &plugin_token_vault_key(plugin_id))
}

fn write_plugin_token(state: &AppState, plugin_id: &str, token: Option<String>) {
    write_plugin_vault(state, plugin_token_vault_key(plugin_id), token);
}

fn read_plugin_refresh_token(state: &AppState, plugin_id: &str) -> Option<String> {
    read_plugin_vault(state, &plugin_refresh_vault_key(plugin_id))
}

fn write_plugin_refresh_token(state: &AppState, plugin_id: &str, token: Option<String>) {
    write_plugin_vault(state, plugin_refresh_vault_key(plugin_id), token);
}

fn read_plugin_username(state: &AppState, plugin_id: &str) -> Option<String> {
    read_plugin_vault(state, &plugin_user_vault_key(plugin_id))
}

fn write_plugin_username(state: &AppState, plugin_id: &str, user: Option<String>) {
    write_plugin_vault(state, plugin_user_vault_key(plugin_id), user);
}

fn check_business_success_code(
    parsed: &serde_json::Value,
    mapping: Option<&GovernanceResponseMapping>,
) -> Result<(), String> {
    let Some(m) = mapping else {
        return Ok(());
    };
    let Some(code_path) = m
        .success_code_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return Ok(());
    };
    if m.success_code_values.is_empty() {
        return Ok(());
    }
    let Some(actual) = extract_json_path_string(parsed, code_path) else {
        return Ok(());
    };
    let ok = m
        .success_code_values
        .iter()
        .any(|expected| expected.trim().eq_ignore_ascii_case(&actual));
    if ok {
        return Ok(());
    }
    let detail = extract_first_path_string(
        parsed,
        &[
            m.error_message_path.as_deref(),
            Some("message"),
            Some("msg"),
            Some("detail"),
            Some("text"),
            Some("error"),
        ],
    )
    .unwrap_or_else(|| "平台返回非成功业务状态码".to_string());
    Err(format!(
        "外部平台业务校验失败 ({code_path}={actual})：{detail}"
    ))
}

fn normalize_ticket_detail_response(
    parsed: &serde_json::Value,
    provider: &GovernanceProviderConfig,
    base_url: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> serde_json::Value {
    let mapping = provider.response_mapping.as_ref();
    let node = parsed
        .get("workflow")
        .or_else(|| parsed.get("data"))
        .unwrap_or(parsed);
    let id = extract_first_path_string(
        parsed,
        &[
            mapping.and_then(|m| m.item_id_path.as_deref()),
            Some("id"),
            Some("workflow_id"),
            Some("workflow.id"),
            Some("data.id"),
            Some("name"),
        ],
    )
    .or_else(|| lookup_ctx_string(ctx, "ticketId"))
    .unwrap_or_default();
    let title = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_title_path.as_deref()),
            Some("workflow_name"),
            Some("subject"),
            Some("reason"),
            Some("title"),
            Some("desc"),
        ],
    )
    .unwrap_or_default();
    let raw_status = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_status_path.as_deref()),
            Some("status"),
            Some("state"),
            Some("workflow_status"),
        ],
    )
    .unwrap_or_default();
    let status = if raw_status.is_empty() {
        String::new()
    } else {
        normalize_external_status(&raw_status)
    };
    let sql_text = extract_first_path_string(
        parsed,
        &[
            mapping.and_then(|m| m.item_sql_path.as_deref()),
            Some("sql_content"),
            Some("workflow_content.sql_content"),
            Some("data.sql_content"),
            Some("data.sql"),
            Some("sqlText"),
            Some("sql"),
            Some("description"),
        ],
    )
    .unwrap_or_default();
    let rollback_sql = extract_first_path_string(
        parsed,
        &[
            Some("rollback_sql"),
            Some("rollbackSqlText"),
            Some("data.rollbackSqlText"),
        ],
    )
    .unwrap_or_default();
    let instance_name = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_instance_path.as_deref()),
            Some("instance_name"),
            Some("instanceName"),
            Some("instance.instance_name"),
            Some("source"),
        ],
    );
    let db_name = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_db_path.as_deref()),
            Some("db_name"),
            Some("dbName"),
            Some("database"),
        ],
    );
    let creator = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_creator_path.as_deref()),
            Some("engineer_display"),
            Some("engineer"),
            Some("create_user_name"),
            Some("applicantName"),
            Some("creator"),
        ],
    );
    let create_time = extract_first_path_string(
        node,
        &[
            mapping.and_then(|m| m.item_time_path.as_deref()),
            Some("create_time"),
            Some("createTime"),
            Some("created_at"),
        ],
    );
    let ticket_url = render_ticket_url(mapping, base_url, provider, &id, ctx);

    serde_json::json!({
        "id": id,
        "businessKey": id,
        "reason": title,
        "status": status,
        "rawStatus": raw_status,
        "instanceName": instance_name,
        "dbName": db_name,
        "sqlText": sql_text,
        "rollbackSqlText": rollback_sql,
        "applicantName": creator,
        "createTime": create_time,
        "ticketUrl": ticket_url,
        "raw": parsed,
    })
}

async fn try_refresh_plugin_token(
    state: &AppState,
    http: &reqwest::Client,
    plugin_id: &str,
    provider: &GovernanceProviderConfig,
    base_url: &str,
    ctx: &serde_json::Map<String, serde_json::Value>,
) -> Option<String> {
    let refresh_rel = provider
        .refresh_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())?;
    let refresh_tok = read_plugin_refresh_token(state, plugin_id)?;
    let mut r_ctx = ctx.clone();
    r_ctx.insert("refreshToken".to_string(), serde_json::json!(refresh_tok));
    r_ctx.insert("refresh".to_string(), serde_json::json!(refresh_tok));
    let full_url = render_endpoint_url(base_url, refresh_rel, &r_ctx);
    let body = match provider.refresh_body_template.as_ref() {
        Some(tpl) => render_template_value(tpl, &r_ctx).unwrap_or_else(|| serde_json::json!({})),
        None => serde_json::json!({ "refresh": refresh_tok }),
    };
    let builder =
        attach_plugin_auth_and_headers(http.post(&full_url), provider, None, &r_ctx, false)
            .json(&body);
    let resp = builder.send().await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let text = resp.text().await.ok()?;
    let parsed: serde_json::Value = serde_json::from_str(&text).ok()?;
    let token_path = if provider.token_json_path.trim().is_empty() {
        "access"
    } else {
        provider.token_json_path.trim()
    };
    let new_access = extract_first_path_string(
        &parsed,
        &[
            Some(token_path),
            Some("access"),
            Some("token"),
            Some("data.token"),
            Some("accessToken"),
            Some("data.accessToken"),
        ],
    )?;
    write_plugin_token(state, plugin_id, Some(new_access.clone()));
    if let Some(ref_path) = provider
        .refresh_token_json_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if let Some(new_ref) = extract_json_path_string(&parsed, ref_path) {
            write_plugin_refresh_token(state, plugin_id, Some(new_ref));
        }
    }
    Some(new_access)
}

fn attach_plugin_auth_and_headers(
    mut builder: reqwest::RequestBuilder,
    provider: &GovernanceProviderConfig,
    token_opt: Option<&str>,
    ctx: &serde_json::Map<String, serde_json::Value>,
    include_auth: bool,
) -> reqwest::RequestBuilder {
    if let Some(tid) = provider
        .tenant_id
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        builder = builder.header("X-Tenant-Id", tid);
    }
    for (k, v) in &provider.extra_headers {
        let key = k.trim();
        if key.is_empty() || key.contains('\r') || key.contains('\n') {
            continue;
        }
        let val = interpolate_template_str(v, ctx, false);
        if !val.contains('\r') && !val.contains('\n') {
            builder = builder.header(key, val);
        }
    }
    if !include_auth {
        return builder;
    }
    let auth_type = provider.auth_type.trim().to_ascii_lowercase();
    if auth_type == "none" {
        return builder;
    }
    if let Some(tok) = token_opt {
        if auth_type == "basic" {
            if let Ok(creds) = serde_json::from_str::<serde_json::Value>(tok) {
                let user = creds
                    .get("username")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let pass = creds
                    .get("password")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                return builder.basic_auth(user, Some(pass));
            }
        }
        let hdr_name = if provider.auth_header_name.trim().is_empty() {
            "Authorization"
        } else {
            provider.auth_header_name.trim()
        };
        let hdr_val = if provider.auth_scheme.trim().is_empty() {
            tok.to_string()
        } else {
            format!("{} {}", provider.auth_scheme.trim(), tok)
        };
        builder = builder.header(hdr_name, hdr_val);
    }
    builder
}

fn extract_remote_error_text(text: &str, mapping: Option<&GovernanceResponseMapping>) -> String {
    if let Ok(parsed) = serde_json::from_str::<serde_json::Value>(text) {
        if let Some(msg) = extract_first_path_string(
            &parsed,
            &[
                mapping.and_then(|m| m.error_message_path.as_deref()),
                Some("detail"),
                Some("message"),
                Some("msg"),
                Some("error"),
                Some("errors"),
            ],
        ) {
            return msg.chars().take(400).collect();
        }
    }
    text.chars().take(400).collect()
}

pub async fn pacer_custom_plugin_invoke_cmd(
    state: &AppState,
    req: CustomPluginInvokeInput,
) -> Result<serde_json::Value, String> {
    let provider = resolve_custom_provider(state, &req.plugin_id)?;
    let action = req.action.trim().to_ascii_lowercase();
    let auth_type = if provider.auth_type.trim().is_empty() {
        "login-token".to_string()
    } else {
        provider.auth_type.trim().to_ascii_lowercase()
    };

    if action == "session" {
        let has_token = auth_type == "none" || read_plugin_token(state, &req.plugin_id).is_some();
        let has_refresh = read_plugin_refresh_token(state, &req.plugin_id).is_some();
        let username = read_plugin_username(state, &req.plugin_id);
        return Ok(serde_json::json!({
            "connected": has_token,
            "hasRefreshToken": has_refresh,
            "authType": auth_type,
            "username": username,
            "pluginId": req.plugin_id,
            "displayName": provider.display_name,
            "preset": provider.preset,
            "serverUrl": provider.server_url,
            "webConsoleUrl": provider.web_console_url,
            "kind": provider.kind,
            "hasInstancesEndpoint": provider.instances_path.as_deref().is_some_and(|s| !s.trim().is_empty()),
            "hasGroupsEndpoint": provider.groups_path.as_deref().is_some_and(|s| !s.trim().is_empty()),
            "hasAuditEndpoint": provider.audit_path.as_deref().is_some_and(|s| !s.trim().is_empty()),
            "hasListTicketsEndpoint": provider.list_tickets_path.as_deref().is_some_and(|s| !s.trim().is_empty()),
            "hasTicketDetailEndpoint": provider.ticket_detail_path.as_deref().is_some_and(|s| !s.trim().is_empty()),
        }));
    }

    if action == "logout" {
        write_plugin_token(state, &req.plugin_id, None);
        write_plugin_refresh_token(state, &req.plugin_id, None);
        write_plugin_username(state, &req.plugin_id, None);
        return Ok(serde_json::json!({ "connected": auth_type == "none" }));
    }

    // Direct credential save for static-token / api-key / basic / none (zero extra login roundtrip!)
    if (action == "login" || action == "save_credentials")
        && matches!(
            auth_type.as_str(),
            "static-token" | "api-key" | "basic" | "none"
        )
    {
        if auth_type == "none" {
            let user =
                extract_first_path_string(&req.payload, &[Some("username"), Some("engineer")]);
            if user.is_some() {
                write_plugin_username(state, &req.plugin_id, user);
            }
            return Ok(serde_json::json!({
                "connected": true,
                "authType": "none",
                "message": "该平台无需登录认证，已就绪可直接按配置提交",
            }));
        }
        if auth_type == "basic" {
            let user =
                extract_first_path_string(&req.payload, &[Some("username"), Some("account")])
                    .ok_or_else(|| "Basic 认证请输入账号".to_string())?;
            let pass = extract_first_path_string(&req.payload, &[Some("password")])
                .ok_or_else(|| "Basic 认证请输入密码".to_string())?;
            let blob = serde_json::json!({ "username": user, "password": pass }).to_string();
            write_plugin_token(state, &req.plugin_id, Some(blob));
            write_plugin_username(state, &req.plugin_id, Some(user.clone()));
            return Ok(serde_json::json!({
                "connected": true,
                "authType": "basic",
                "username": user,
                "message": "Basic 凭据已加密保存至本机保险箱",
            }));
        }
        let tok = extract_first_path_string(
            &req.payload,
            &[
                Some("token"),
                Some("apiKey"),
                Some("accessToken"),
                Some("password"),
            ],
        )
        .ok_or_else(|| "请填写有效的访问令牌 / API Key".to_string())?;
        write_plugin_token(state, &req.plugin_id, Some(tok));
        let user = extract_first_path_string(&req.payload, &[Some("username"), Some("engineer")]);
        if user.is_some() {
            write_plugin_username(state, &req.plugin_id, user.clone());
        }
        return Ok(serde_json::json!({
            "connected": true,
            "authType": auth_type,
            "username": user,
            "message": "访问令牌已加密保存至本机保险箱",
        }));
    }

    let base_url = validate_base_url(&provider.server_url, provider.allow_insecure_lan_http)
        .map_err(format_pacer_err)?;
    let saved_user = read_plugin_username(state, &req.plugin_id);
    let ctx =
        build_plugin_template_context(&provider, &base_url, saved_user.as_deref(), &req.payload);

    // Zero-network dry-run request preview (redacts secrets cleanly!)
    if action == "preview" {
        let preview_action = req
            .payload
            .get("previewAction")
            .and_then(|v| v.as_str())
            .unwrap_or("submit")
            .trim()
            .to_ascii_lowercase();
        let (method, path_opt, body_tpl_opt, use_form) = match preview_action.as_str() {
            "audit" => (
                parse_http_method(provider.audit_method.as_deref(), reqwest::Method::POST),
                provider.audit_path.clone(),
                provider.audit_body_template.as_ref(),
                false,
            ),
            "record_change" => (
                parse_http_method(provider.submit_method.as_deref(), reqwest::Method::POST),
                provider
                    .record_change_path
                    .clone()
                    .or_else(|| provider.submit_path.clone()),
                provider
                    .record_body_template
                    .as_ref()
                    .or(provider.submit_body_template.as_ref()),
                provider.submit_content_type.eq_ignore_ascii_case("form"),
            ),
            _ => (
                parse_http_method(provider.submit_method.as_deref(), reqwest::Method::POST),
                provider.submit_path.clone(),
                provider.submit_body_template.as_ref(),
                provider.submit_content_type.eq_ignore_ascii_case("form"),
            ),
        };
        let rel = path_opt
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                format!(
                    "插件「{}」未配置 {preview_action} 接口路径",
                    provider.display_name
                )
            })?;
        let full_url = render_endpoint_url(&base_url, &rel, &ctx);
        let mut headers = serde_json::Map::new();
        headers.insert(
            "Content-Type".to_string(),
            serde_json::json!(if use_form {
                "application/x-www-form-urlencoded"
            } else {
                "application/json"
            }),
        );
        if let Some(tid) = provider
            .tenant_id
            .as_deref()
            .filter(|s| !s.trim().is_empty())
        {
            headers.insert("X-Tenant-Id".to_string(), serde_json::json!(tid));
        }
        for (k, v) in &provider.extra_headers {
            if !k.trim().is_empty() {
                headers.insert(
                    k.trim().to_string(),
                    serde_json::json!(interpolate_template_str(v, &ctx, false)),
                );
            }
        }
        if auth_type != "none" {
            let has_tok = read_plugin_token(state, &req.plugin_id).is_some();
            if auth_type == "basic" {
                headers.insert(
                    "Authorization".to_string(),
                    serde_json::json!(if has_tok {
                        "Basic ***"
                    } else {
                        "<未配置 Basic 凭据>"
                    }),
                );
            } else {
                let hdr_name = if provider.auth_header_name.trim().is_empty() {
                    "Authorization"
                } else {
                    provider.auth_header_name.trim()
                };
                let redacted = if !has_tok {
                    "<未登录/未配置令牌>".to_string()
                } else if provider.auth_scheme.trim().is_empty() {
                    "***".to_string()
                } else {
                    format!("{} ***", provider.auth_scheme.trim())
                };
                headers.insert(hdr_name.to_string(), serde_json::json!(redacted));
            }
        }
        let rendered_body = match body_tpl_opt {
            Some(tpl) => render_template_value(tpl, &ctx).unwrap_or_else(|| serde_json::json!({})),
            None => serde_json::Value::Object(ctx.clone()),
        };
        let body_display: serde_json::Value = if use_form {
            serde_json::json!(encode_json_as_form(&rendered_body))
        } else {
            rendered_body
        };
        return Ok(serde_json::json!({
            "action": preview_action,
            "method": method.as_str(),
            "url": full_url,
            "contentType": if use_form { "application/x-www-form-urlencoded" } else { "application/json" },
            "headers": headers,
            "body": body_display,
        }));
    }

    let http = reqwest::Client::builder()
        .redirect(Policy::none())
        .timeout(Duration::from_secs(30))
        .build()
        .map_err(|e| format!("初始化 HTTP 客户端失败: {e}"))?;

    // Connectivity & credential probe
    if action == "probe" {
        let probe_path = provider
            .instances_path
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .or_else(|| {
                provider
                    .groups_path
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
            })
            .or_else(|| {
                provider
                    .list_tickets_path
                    .as_deref()
                    .filter(|s| !s.trim().is_empty())
            })
            .unwrap_or("/");
        let full_url = render_endpoint_url(&base_url, probe_path, &ctx);
        let tok = read_plugin_token(state, &req.plugin_id);
        let builder = attach_plugin_auth_and_headers(
            http.get(&full_url),
            &provider,
            tok.as_deref(),
            &ctx,
            true,
        );
        let resp = builder
            .send()
            .await
            .map_err(|e| format!("PACER_NETWORK_ERROR: 无法连通外部审核平台 ({full_url}): {e}"))?;
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err("PACER_AUTH_REQUIRED: 连通目标地址成功，但认证失败（HTTP 401），请检查账号/Token 配置".to_string());
        }
        if !status.is_success() {
            let err_snippet = extract_remote_error_text(&text, provider.response_mapping.as_ref());
            return Err(format!(
                "目标平台返回 HTTP {} ({full_url})：{}",
                status.as_u16(),
                err_snippet
            ));
        }
        let parsed: serde_json::Value =
            serde_json::from_str(&text).unwrap_or_else(|_| serde_json::json!({ "raw": text }));
        let inst_count = if provider.instances_path.as_deref() == Some(probe_path) {
            normalize_instances_response(&parsed, provider.response_mapping.as_ref())
                .get("instances")
                .and_then(|v| v.as_array())
                .map(Vec::len)
        } else {
            None
        };
        return Ok(serde_json::json!({
            "ok": true,
            "statusCode": status.as_u16(),
            "testedUrl": full_url,
            "instanceCount": inst_count,
            "message": match inst_count {
                Some(n) => format!("连通成功（HTTP {}），已发现 {} 个远端数据库实例", status.as_u16(), n),
                None => format!("连通与鉴权验证成功（HTTP {}）", status.as_u16()),
            },
        }));
    }

    let (method, path_opt, body_tpl_opt, use_form) = match action.as_str() {
        "login" => (
            parse_http_method(provider.login_method.as_deref(), reqwest::Method::POST),
            provider
                .login_path
                .clone()
                .or_else(|| Some("/api/login".to_string())),
            provider.login_body_template.as_ref(),
            false,
        ),
        "list_instances" => (
            reqwest::Method::GET,
            provider.instances_path.clone(),
            None,
            false,
        ),
        "list_groups" => (
            reqwest::Method::GET,
            provider.groups_path.clone(),
            None,
            false,
        ),
        "audit" => (
            parse_http_method(provider.audit_method.as_deref(), reqwest::Method::POST),
            provider
                .audit_path
                .clone()
                .or_else(|| Some("/api/sql/audit".to_string())),
            provider.audit_body_template.as_ref(),
            false,
        ),
        "submit" => (
            parse_http_method(provider.submit_method.as_deref(), reqwest::Method::POST),
            provider
                .submit_path
                .clone()
                .or_else(|| Some("/api/tickets/submit".to_string())),
            provider.submit_body_template.as_ref(),
            provider.submit_content_type.eq_ignore_ascii_case("form"),
        ),
        "record_change" => (
            parse_http_method(provider.submit_method.as_deref(), reqwest::Method::POST),
            provider
                .record_change_path
                .clone()
                .or_else(|| provider.submit_path.clone())
                .or_else(|| Some("/api/tickets/record-change".to_string())),
            provider
                .record_body_template
                .as_ref()
                .or(provider.submit_body_template.as_ref()),
            provider.submit_content_type.eq_ignore_ascii_case("form"),
        ),
        "list_tickets" => (
            parse_http_method(
                provider.list_tickets_method.as_deref(),
                reqwest::Method::GET,
            ),
            provider
                .list_tickets_path
                .clone()
                .or_else(|| Some("/api/tickets".to_string())),
            None,
            false,
        ),
        "ticket_detail" => (
            reqwest::Method::GET,
            provider.ticket_detail_path.clone(),
            None,
            false,
        ),
        other => return Err(format!("自定义治理插件不支持的操作类型: {other}")),
    };

    let rel = path_opt
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            format!(
                "插件「{}」未配置操作「{action}」对应的接口路径",
                provider.display_name
            )
        })?;
    let full_url = render_endpoint_url(&base_url, &rel, &ctx);

    let prepared_body: Option<serde_json::Value> = if method != reqwest::Method::GET {
        Some(match body_tpl_opt {
            Some(tpl) => render_template_value(tpl, &ctx).unwrap_or_else(|| serde_json::json!({})),
            None => {
                if req.payload.is_object() {
                    req.payload.clone()
                } else {
                    serde_json::Value::Object(ctx.clone())
                }
            }
        })
    } else {
        None
    };

    let mut current_tok = read_plugin_token(state, &req.plugin_id);
    let mut attempted_refresh = false;
    let (status, text) = loop {
        let mut builder = attach_plugin_auth_and_headers(
            http.request(method.clone(), &full_url),
            &provider,
            current_tok.as_deref(),
            &ctx,
            action != "login",
        );
        if let Some(body_val) = prepared_body.as_ref() {
            if use_form {
                let encoded = encode_json_as_form(body_val);
                builder = builder
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .body(encoded);
            } else {
                builder = builder.json(body_val);
            }
        }

        let resp = builder
            .send()
            .await
            .map_err(|e| format!("PACER_NETWORK_ERROR: 调用外部治理平台失败 ({full_url}): {e}"))?;
        let st = resp.status();
        let body_text = resp
            .text()
            .await
            .map_err(|e| format!("读取外部治理平台响应失败: {e}"))?;

        if st == reqwest::StatusCode::UNAUTHORIZED
            && action != "login"
            && auth_type == "login-token"
            && !attempted_refresh
        {
            attempted_refresh = true;
            if let Some(new_tok) =
                try_refresh_plugin_token(state, &http, &req.plugin_id, &provider, &base_url, &ctx)
                    .await
            {
                current_tok = Some(new_tok);
                continue;
            }
        }
        break (st, body_text);
    };

    if status == reqwest::StatusCode::UNAUTHORIZED {
        if action != "login" {
            write_plugin_token(state, &req.plugin_id, None);
            write_plugin_refresh_token(state, &req.plugin_id, None);
        }
        return Err(
            "PACER_AUTH_REQUIRED: 外部治理平台认证失效或账号密码错误（HTTP 401），请重新登录"
                .to_string(),
        );
    }
    if !status.is_success() {
        let err_detail = extract_remote_error_text(&text, provider.response_mapping.as_ref());
        return Err(format!(
            "外部治理平台返回 HTTP {}：{}",
            status.as_u16(),
            err_detail
        ));
    }

    let parsed_json: serde_json::Value =
        serde_json::from_str(&text).unwrap_or_else(|_| serde_json::json!({ "raw": text }));

    check_business_success_code(&parsed_json, provider.response_mapping.as_ref())?;

    match action.as_str() {
        "login" => {
            let token_path = if provider.token_json_path.trim().is_empty() {
                "data.token"
            } else {
                provider.token_json_path.trim()
            };
            let found_token = extract_first_path_string(
                &parsed_json,
                &[
                    Some(token_path),
                    Some("access"),
                    Some("token"),
                    Some("data.token"),
                    Some("payload.token"),
                    Some("accessToken"),
                    Some("data.accessToken"),
                    Some("data.access_token"),
                    Some("access_token"),
                ],
            );
            if let Some(tok_val) = found_token {
                write_plugin_token(state, &req.plugin_id, Some(tok_val));
                if let Some(ref_path) = provider
                    .refresh_token_json_path
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    if let Some(ref_val) = extract_json_path_string(&parsed_json, ref_path) {
                        write_plugin_refresh_token(state, &req.plugin_id, Some(ref_val));
                    }
                }
                let login_user = extract_first_path_string(
                    &req.payload,
                    &[Some("username"), Some("account"), Some("email")],
                );
                if login_user.is_some() {
                    write_plugin_username(state, &req.plugin_id, login_user);
                }
                Ok(serde_json::json!({
                    "connected": true,
                    "raw": parsed_json,
                }))
            } else {
                Err(format!(
                    "登录响应中未在字段「{token_path}」找到有效访问令牌，请检查插件的 tokenJsonPath 配置"
                ))
            }
        }
        "list_instances" => Ok(normalize_instances_response(
            &parsed_json,
            provider.response_mapping.as_ref(),
        )),
        "list_groups" => Ok(normalize_groups_response(
            &parsed_json,
            provider.response_mapping.as_ref(),
        )),
        "audit" => Ok(normalize_audit_response(
            &parsed_json,
            provider.response_mapping.as_ref(),
        )),
        "submit" | "record_change" => Ok(normalize_submit_response(
            &parsed_json,
            &provider,
            &base_url,
            &ctx,
        )),
        "list_tickets" => Ok(normalize_list_tickets_response(
            &parsed_json,
            &provider,
            &base_url,
            &ctx,
        )),
        "ticket_detail" => Ok(normalize_ticket_detail_response(
            &parsed_json,
            &provider,
            &base_url,
            &ctx,
        )),
        _ => Ok(parsed_json),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    fn sample_archery_provider(base_url: &str) -> GovernanceProviderConfig {
        let mut defaults = HashMap::new();
        defaults.insert("groupId".to_string(), serde_json::json!(7));
        defaults.insert("groupName".to_string(), serde_json::json!("订单研发组"));
        defaults.insert("instanceId".to_string(), serde_json::json!(12));
        defaults.insert("isBackup".to_string(), serde_json::json!(true));
        defaults.insert("demandUrl".to_string(), serde_json::json!(""));

        GovernanceProviderConfig {
            kind: "http-webhook".to_string(),
            preset: Some("archery".to_string()),
            display_name: "Archery SQL 审核平台".to_string(),
            server_url: base_url.to_string(),
            web_console_url: None,
            tenant_id: None,
            allow_insecure_lan_http: true,
            auth_type: "login-token".to_string(),
            login_path: Some("/api/auth/token/".to_string()),
            login_method: Some("POST".to_string()),
            refresh_path: Some("/api/auth/token/refresh/".to_string()),
            instances_path: Some("/api/v1/instance/?limit=200".to_string()),
            groups_path: Some("/api/v1/group/?limit=200".to_string()),
            audit_path: Some("/api/v1/workflow/sqlcheck/".to_string()),
            audit_method: Some("POST".to_string()),
            submit_path: Some("/api/v1/workflow/".to_string()),
            submit_method: Some("POST".to_string()),
            submit_content_type: "json".to_string(),
            list_tickets_path: Some("/api/v1/workflow/?limit=50".to_string()),
            list_tickets_method: Some("GET".to_string()),
            ticket_detail_path: Some("/api/v1/workflow/{{ticketId}}/".to_string()),
            record_change_path: None,
            auth_header_name: "Authorization".to_string(),
            auth_scheme: "Bearer".to_string(),
            token_json_path: "access".to_string(),
            refresh_token_json_path: Some("refresh".to_string()),
            extra_headers: HashMap::new(),
            login_body_template: Some(serde_json::json!({
                "username": "{{username}}",
                "password": "{{password}}"
            })),
            refresh_body_template: Some(serde_json::json!({
                "refresh": "{{refreshToken}}"
            })),
            audit_body_template: Some(serde_json::json!({
                "instance_id": "{{$int:instanceId}}",
                "db_name": "{{dbName}}",
                "full_sql": "{{sql}}"
            })),
            submit_body_template: Some(serde_json::json!({
                "workflow": {
                    "workflow_name": "{{reason}}",
                    "demand_url": "{{$opt:demandUrl}}",
                    "group_id": "{{$int:groupId}}",
                    "group_name": "{{groupName}}",
                    "instance": "{{$int:instanceId}}",
                    "db_name": "{{dbName}}",
                    "syntax_type": "{{$int:syntaxType|2}}",
                    "is_backup": "{{$bool:isBackup|true}}",
                    "engineer": "{{username}}"
                },
                "sql_content": "{{sql}}"
            })),
            record_body_template: None,
            default_fields: defaults,
            connection_bindings: HashMap::new(),
            response_mapping: Some(GovernanceResponseMapping {
                ticket_id_path: Some("workflow_id".to_string()),
                ticket_url_template: Some("{{serverUrl}}/detail/{{ticketId}}/".to_string()),
                list_items_path: Some("results".to_string()),
                item_id_path: Some("id".to_string()),
                item_title_path: Some("workflow_name".to_string()),
                item_status_path: Some("status".to_string()),
                item_instance_path: Some("instance_name".to_string()),
                item_db_path: Some("db_name".to_string()),
                item_creator_path: Some("engineer_display".to_string()),
                item_time_path: Some("create_time".to_string()),
                audit_violations_path: Some("rows".to_string()),
                instances_list_path: Some("results".to_string()),
                instance_id_path: Some("id".to_string()),
                instance_name_path: Some("instance_name".to_string()),
                instance_db_type_path: Some("db_type".to_string()),
                groups_list_path: Some("results".to_string()),
                group_id_path: Some("group_id".to_string()),
                group_name_path: Some("group_name".to_string()),
                ..Default::default()
            }),
            default_reason_template: None,
            default_ticket_type: None,
            auto_approve_envs: vec!["DEV".to_string(), "SIT".to_string()],
            auto_record_non_prod_direct: false,
        }
    }

    #[test]
    fn test_client_prefs_defaults_and_json_token_extractor() {
        let prefs = PacerClientPrefsDto::default();
        assert!(prefs.plugin_enabled);
        assert_eq!(prefs.direct_audit_mode, "audit_and_record_non_prod");
        assert!(prefs.one_click_skip_modal_non_prod);

        let payload = serde_json::json!({
            "code": "00000",
            "data": {
                "token": "abc-secret-token",
                "tasks": [{ "id": 99 }]
            }
        });
        assert_eq!(
            extract_json_path_string(&payload, "data.token").as_deref(),
            Some("abc-secret-token")
        );
        assert_eq!(
            extract_json_path_string(&payload, "data.tasks.0.id").as_deref(),
            Some("99")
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

    #[test]
    fn test_archery_template_rendering_and_normalization() {
        let provider = sample_archery_provider("http://127.0.0.1:9123");
        let ctx = build_plugin_template_context(
            &provider,
            "http://127.0.0.1:9123",
            Some("alice"),
            &serde_json::json!({
                "dbName": "order_db",
                "ticketType": "DDL_CHANGE",
                "reason": "[SIT][DDL] 新增订单索引",
                "sqlText": "ALTER TABLE orders ADD INDEX idx_uid (user_id);"
            }),
        );
        let rendered =
            render_template_value(provider.submit_body_template.as_ref().expect("tpl"), &ctx)
                .expect("rendered");

        assert_eq!(
            rendered["sql_content"],
            "ALTER TABLE orders ADD INDEX idx_uid (user_id);"
        );
        assert_eq!(
            rendered["workflow"]["workflow_name"],
            "[SIT][DDL] 新增订单索引"
        );
        assert_eq!(rendered["workflow"]["group_id"], serde_json::json!(7));
        assert_eq!(rendered["workflow"]["instance"], serde_json::json!(12));
        assert_eq!(rendered["workflow"]["syntax_type"], serde_json::json!(1));
        assert_eq!(rendered["workflow"]["is_backup"], serde_json::json!(true));
        assert_eq!(rendered["workflow"]["engineer"], "alice");
        // Empty optional demand_url is cleanly omitted
        assert!(rendered["workflow"].get("demand_url").is_none());

        // Safe URL path segment interpolation (SQLE/Bytebase projectName)
        let mut path_ctx = ctx.clone();
        path_ctx.insert("projectName".to_string(), serde_json::json!("team/a..b"));
        let url = render_endpoint_url(
            "https://sqle.example.com",
            "/v1/projects/{{projectName}}/workflows",
            &path_ctx,
        );
        assert_eq!(
            url,
            "https://sqle.example.com/v1/projects/team%2Fa..b/workflows"
        );

        // Archery sqlcheck errlevel 0/1/2 normalization
        let audit_raw = serde_json::json!({
            "rows": [
                { "errlevel": 0, "errormessage": "None", "sql": "USE order_db;" },
                { "errlevel": 1, "errormessage": "建议添加字段注释", "sql": "ALTER TABLE orders ADD COLUMN note VARCHAR(64);" },
                { "errlevel": 2, "errormessage": "禁止无 WHERE 条件的 DELETE", "sql": "DELETE FROM orders;" }
            ]
        });
        let norm_audit = normalize_audit_response(&audit_raw, provider.response_mapping.as_ref());
        assert_eq!(norm_audit["passed"], serde_json::json!(false));
        assert_eq!(norm_audit["errorCount"], serde_json::json!(1));
        assert_eq!(norm_audit["warningCount"], serde_json::json!(1));
        assert_eq!(norm_audit["violations"].as_array().map(Vec::len), Some(2));

        // Form encoding check (for legacy web/ITSM form endpoints)
        let encoded_form = encode_json_as_form(&serde_json::json!({
            "db_name": "order_db",
            "is_backup": true,
            "instance_id": 12
        }));
        assert!(encoded_form.contains("db_name=order_db"));
        assert!(encoded_form.contains("is_backup=true"));
        assert!(encoded_form.contains("instance_id=12"));

        // Archery workflow status translation & detail URL generation
        assert_eq!(
            normalize_external_status("workflow_manreviewing"),
            "AUDITING"
        );
        assert_eq!(normalize_external_status("workflow_finish"), "EXECUTED");
        assert_eq!(
            normalize_external_status("workflow_review_pass"),
            "APPROVED"
        );
        assert_eq!(
            normalize_external_status("workflow_exception"),
            "EXECUTION_FAILED"
        );
        assert_eq!(normalize_external_status("workflow_abort"), "TERMINATED");

        let sub_norm = normalize_submit_response(
            &serde_json::json!({ "workflow_id": 456 }),
            &provider,
            "http://127.0.0.1:9123",
            &ctx,
        );
        assert_eq!(sub_norm["ticketId"], "456");
        assert_eq!(sub_norm["ticketUrl"], "http://127.0.0.1:9123/detail/456/");

        // Business-level HTTP 200 error check (SQLE / Yearning style)
        let sqle_map = GovernanceResponseMapping {
            success_code_path: Some("code".to_string()),
            success_code_values: vec!["0".to_string()],
            error_message_path: Some("message".to_string()),
            ..Default::default()
        };
        assert!(check_business_success_code(
            &serde_json::json!({ "code": 0, "message": "ok" }),
            Some(&sqle_map)
        )
        .is_ok());
        let err = check_business_success_code(
            &serde_json::json!({ "code": 5001, "message": "project not found" }),
            Some(&sqle_map),
        )
        .expect_err("must reject business error");
        assert!(err.contains("5001") && err.contains("project not found"));
    }

    #[tokio::test]
    async fn test_mock_archery_end_to_end_plugin_flow() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let base_url = format!("http://127.0.0.1:{}", addr.port());

        let server_task = tokio::spawn(async move {
            for _ in 0..9 {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                let mut buf = Vec::with_capacity(4096);
                let mut chunk = [0u8; 4096];
                let mut header_end: Option<usize> = None;
                let mut expected_len: usize = 0;
                loop {
                    let n = sock.read(&mut chunk).await.unwrap_or(0);
                    if n == 0 {
                        break;
                    }
                    buf.extend_from_slice(&chunk[..n]);
                    if header_end.is_none() {
                        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            header_end = Some(pos + 4);
                            let hdr = String::from_utf8_lossy(&buf[..pos]);
                            for line in hdr.lines() {
                                if let Some((k, v)) = line.split_once(':') {
                                    if k.trim().eq_ignore_ascii_case("content-length") {
                                        expected_len = v.trim().parse::<usize>().unwrap_or(0);
                                    }
                                }
                            }
                        }
                    }
                    if let Some(hend) = header_end {
                        if buf.len() >= hend + expected_len {
                            break;
                        }
                    }
                }
                let req_text = String::from_utf8_lossy(&buf).to_string();
                let first_line = req_text.lines().next().unwrap_or("");
                let lower_req = req_text.to_ascii_lowercase();
                let has_initial_bearer =
                    lower_req.contains("authorization: bearer archery-jwt-xyz");
                let has_refreshed_bearer =
                    lower_req.contains("authorization: bearer archery-jwt-refreshed");
                let has_any_valid = has_initial_bearer || has_refreshed_bearer;
                let body_str = req_text
                    .split_once("\r\n\r\n")
                    .map(|(_, b)| b)
                    .unwrap_or("");

                let (status_line, resp_body) = if first_line
                    .starts_with("POST /api/auth/token/refresh/")
                {
                    let parsed: serde_json::Value =
                        serde_json::from_str(body_str).unwrap_or_default();
                    if parsed["refresh"] == "archery-ref-999" {
                        (
                            "HTTP/1.1 200 OK",
                            r#"{"access":"archery-jwt-refreshed"}"#.to_string(),
                        )
                    } else {
                        (
                            "HTTP/1.1 401 Unauthorized",
                            r#"{"detail":"invalid refresh"}"#.to_string(),
                        )
                    }
                } else if first_line.starts_with("POST /api/auth/token/") {
                    (
                        "HTTP/1.1 200 OK",
                        r#"{"access":"archery-jwt-xyz","refresh":"archery-ref-999"}"#.to_string(),
                    )
                } else if first_line.starts_with("GET /api/v1/workflow/888/") {
                    // Force a 401 on the initial token to test automatic JWT refresh + retry!
                    if has_refreshed_bearer {
                        (
                                "HTTP/1.1 200 OK",
                                r#"{"id":888,"workflow_name":"[SIT] 更新订单状态","status":"workflow_manreviewing","instance_name":"sit-mysql-01","db_name":"order_db","engineer_display":"alice","sql_content":"UPDATE orders SET status=1 WHERE id=1;"}"#.to_string(),
                            )
                    } else {
                        (
                            "HTTP/1.1 401 Unauthorized",
                            r#"{"detail":"Token is expired"}"#.to_string(),
                        )
                    }
                } else if !has_any_valid {
                    (
                        "HTTP/1.1 401 Unauthorized",
                        r#"{"detail":"Authentication credentials were not provided."}"#.to_string(),
                    )
                } else if first_line.starts_with("GET /api/v1/instance/") {
                    (
                            "HTTP/1.1 200 OK",
                            r#"{"count":1,"results":[{"id":12,"instance_name":"sit-mysql-01","db_type":"mysql","host":"10.0.0.5","port":3306}]}"#.to_string(),
                        )
                } else if first_line.starts_with("GET /api/v1/group/") {
                    (
                        "HTTP/1.1 200 OK",
                        r#"{"count":1,"results":[{"group_id":7,"group_name":"订单研发组"}]}"#
                            .to_string(),
                    )
                } else if first_line.starts_with("POST /api/v1/workflow/sqlcheck/") {
                    (
                            "HTTP/1.1 200 OK",
                            r#"{"rows":[{"errlevel":0,"errormessage":"None","sql":"UPDATE orders SET status=1 WHERE id=1;"}]}"#.to_string(),
                        )
                } else if first_line.starts_with("POST /api/v1/workflow/") {
                    let parsed: serde_json::Value =
                        serde_json::from_str(body_str).unwrap_or_default();
                    let ok_schema = parsed["workflow"]["instance"] == serde_json::json!(12)
                        && parsed["workflow"]["group_id"] == serde_json::json!(7)
                        && parsed["workflow"]["is_backup"] == serde_json::json!(true)
                        && parsed["sql_content"]
                            .as_str()
                            .is_some_and(|s| s.contains("UPDATE orders"));
                    if ok_schema {
                        (
                            "HTTP/1.1 201 Created",
                            r#"{"workflow_id":888,"workflow_name":"[SIT] 更新订单状态"}"#
                                .to_string(),
                        )
                    } else {
                        (
                            "HTTP/1.1 400 Bad Request",
                            format!(r#"{{"detail":"invalid payload: {body_str}"}}"#),
                        )
                    }
                } else if first_line.starts_with("GET /api/v1/workflow/") {
                    (
                            "HTTP/1.1 200 OK",
                            r#"{"count":1,"results":[{"id":888,"workflow_name":"[SIT] 更新订单状态","status":"workflow_manreviewing","instance_name":"sit-mysql-01","db_name":"order_db","engineer_display":"alice","create_time":"2026-12-19 10:00:00"}]}"#.to_string(),
                        )
                } else {
                    (
                        "HTTP/1.1 404 Not Found",
                        r#"{"detail":"not found"}"#.to_string(),
                    )
                };

                let response = format!(
                    "{status_line}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_body}",
                    resp_body.len()
                );
                let _ = sock.write_all(response.as_bytes()).await;
            }
        });

        let tmp_dir =
            std::env::temp_dir().join(format!("pacer-archery-test-{}", uuid::Uuid::new_v4()));
        let plugin_dir = tmp_dir.join("plugins").join("archery-sit");
        std::fs::create_dir_all(&plugin_dir).expect("mkdir");
        let manifest = crate::commands::LocalPluginManifest {
            id: "archery-sit".to_string(),
            name: "Archery SIT".to_string(),
            version: "1.0.0".to_string(),
            author: Some("test".to_string()),
            description: "Archery test".to_string(),
            enabled: true,
            snippets: vec![],
            sql_rules: vec![],
            governance_provider: Some(sample_archery_provider(&base_url)),
            manifest_path: String::new(),
        };
        std::fs::write(
            plugin_dir.join("pacer-plugin.json"),
            serde_json::to_string_pretty(&manifest).expect("ser"),
        )
        .expect("write");

        let state = AppState::new(tmp_dir.clone(), false);

        // 1. Login (stores both access + refresh tokens)
        let login_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "login".to_string(),
                payload: serde_json::json!({ "username": "alice", "password": "secret" }),
            },
        )
        .await
        .expect("login");
        assert_eq!(login_res["connected"], serde_json::json!(true));
        assert_eq!(
            read_plugin_refresh_token(&state, "archery-sit").as_deref(),
            Some("archery-ref-999")
        );

        // 1b. Zero-network preview action (verifies redaction + typed JSON rendering)
        let preview_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "preview".to_string(),
                payload: serde_json::json!({
                    "previewAction": "submit",
                    "dbName": "order_db",
                    "reason": "[SIT] 预览工单",
                    "sqlText": "UPDATE orders SET status=1 WHERE id=1;"
                }),
            },
        )
        .await
        .expect("preview");
        assert_eq!(preview_res["headers"]["Authorization"], "Bearer ***");
        assert_eq!(
            preview_res["body"]["workflow"]["instance"],
            serde_json::json!(12)
        );

        // 2. Discover remote instances & groups
        let inst_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "list_instances".to_string(),
                payload: serde_json::json!({}),
            },
        )
        .await
        .expect("list_instances");
        assert_eq!(inst_res["instances"][0]["id"], "12");
        assert_eq!(inst_res["instances"][0]["name"], "sit-mysql-01");

        let grp_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "list_groups".to_string(),
                payload: serde_json::json!({}),
            },
        )
        .await
        .expect("list_groups");
        assert_eq!(grp_res["groups"][0]["id"], "7");

        // 3. SQL pre-check
        let audit_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "audit".to_string(),
                payload: serde_json::json!({
                    "dbName": "order_db",
                    "sql": "UPDATE orders SET status=1 WHERE id=1;"
                }),
            },
        )
        .await
        .expect("audit");
        assert_eq!(audit_res["passed"], serde_json::json!(true));

        // 4. Submit Archery workflow using configured defaults + runtime SQL
        let submit_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "submit".to_string(),
                payload: serde_json::json!({
                    "dbName": "order_db",
                    "reason": "[SIT] 更新订单状态",
                    "sqlText": "UPDATE orders SET status=1 WHERE id=1;"
                }),
            },
        )
        .await
        .expect("submit");
        assert_eq!(submit_res["ticketId"], "888");
        assert_eq!(submit_res["ticketUrl"], format!("{base_url}/detail/888/"));

        // 5. List tickets & verify normalized Archery workflow status
        let list_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "list_tickets".to_string(),
                payload: serde_json::json!({}),
            },
        )
        .await
        .expect("list_tickets");
        assert_eq!(list_res["records"][0]["id"], "888");
        assert_eq!(list_res["records"][0]["status"], "AUDITING");
        assert_eq!(
            list_res["records"][0]["ticketUrl"],
            format!("{base_url}/detail/888/")
        );

        // 6. Ticket detail triggers simulated 401 -> automatic JWT refresh -> retry succeeds with full SQL!
        let detail_res = pacer_custom_plugin_invoke_cmd(
            &state,
            CustomPluginInvokeInput {
                plugin_id: "archery-sit".to_string(),
                action: "ticket_detail".to_string(),
                payload: serde_json::json!({ "ticketId": "888" }),
            },
        )
        .await
        .expect("ticket_detail after auto-refresh");
        assert_eq!(
            detail_res["sqlText"],
            "UPDATE orders SET status=1 WHERE id=1;"
        );
        assert_eq!(
            read_plugin_token(&state, "archery-sit").as_deref(),
            Some("archery-jwt-refreshed")
        );

        // 7. Delete plugin cleans up manifest AND scrubs all encrypted vault credentials
        let remaining = crate::commands::delete_local_plugin_cmd(&state, "archery-sit".to_string())
            .await
            .expect("delete plugin");
        assert!(remaining.is_empty());
        assert!(read_plugin_token(&state, "archery-sit").is_none());
        assert!(read_plugin_refresh_token(&state, "archery-sit").is_none());
        assert!(read_plugin_username(&state, "archery-sit").is_none());

        let _ = server_task.await;
        let _ = std::fs::remove_dir_all(&tmp_dir);
    }

    #[tokio::test]
    async fn test_desktop_mdm_audit_sync_and_prod_ticket_forward_runtime() {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let base_url = format!("http://127.0.0.1:{}", addr.port());

        let server = tokio::spawn(async move {
            loop {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let mut buf = vec![0u8; 32768];
                    let mut total = 0;
                    let mut expected_total = None;
                    loop {
                        let n = sock.read(&mut buf[total..]).await.unwrap_or(0);
                        if n == 0 {
                            break;
                        }
                        total += n;
                        let s = String::from_utf8_lossy(&buf[..total]);
                        if expected_total.is_none() {
                            if let Some(hdr_end) = s.find("\r\n\r\n") {
                                let headers = &s[..hdr_end];
                                let content_len = headers
                                    .lines()
                                    .find_map(|l| {
                                        let (k, v) = l.split_once(':')?;
                                        if k.eq_ignore_ascii_case("content-length") {
                                            v.trim().parse::<usize>().ok()
                                        } else {
                                            None
                                        }
                                    })
                                    .unwrap_or(0);
                                expected_total = Some(hdr_end + 4 + content_len);
                            }
                        }
                        if let Some(exp) = expected_total {
                            if total >= exp {
                                break;
                            }
                        }
                    }

                    let req_text = String::from_utf8_lossy(&buf[..total]).to_string();
                    let first_line = req_text.lines().next().unwrap_or("");
                    let body = if first_line.starts_with("GET /api/v1/desktop/mdm-policy ") {
                        r#"{"code":"00000","data":{"allowDirectConnections":false,"allowLocalUnwatermarkedExport":false,"allowDbeaverImport":false,"allowConnectionExport":false,"allowLocalMcpManaged":false,"enforceManagedGateway":true,"vaultLockTimeoutSec":300,"syncDesktopAuditToServer":true}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/desktop/audit/sync ") {
                        r#"{"code":"00000","data":{"syncedCount":1,"skippedCount":0,"message":"ok"}}"#.to_string()
                    } else if first_line.starts_with("POST /api/v1/desktop/managed/forward-ticket ") {
                        r#"{"code":"00000","data":{"ticketId":"778899","businessKey":"PROD-2026-007","status":"AUDITING","ticketUrl":"/tickets/778899"}}"#.to_string()
                    } else {
                        r#"{"code":"A0404","message":"not found"}"#.to_string()
                    };
                    let resp = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        body.len(),
                        body
                    );
                    let _ = sock.write_all(resp.as_bytes()).await;
                    let _ = sock.shutdown().await;
                });
            }
        });

        let tmp_dir =
            std::env::temp_dir().join(format!("pacer-mdm-rt-test-{}", uuid::Uuid::new_v4()));
        let state = AppState::new(tmp_dir.clone(), true);

        let client = PacerClient::new(&base_url).expect("client");
        client.set_token(Some("rt-jwt".to_string()));
        *state.pacer_server.client.write().unwrap() = Some(client);

        // 1. Refresh MDM policy from server
        let mdm = pacer_get_mdm_policy_cmd(&state, true).await.expect("mdm");
        assert!(!mdm.allow_direct_connections);
        assert!(mdm.enforce_managed_gateway);
        assert!(mdm.sync_desktop_audit_to_server);
        assert_eq!(mdm.vault_lock_timeout_sec, 300);

        // 2. Insert local redacted audit row & sync to server (advances watermark)
        state
            .audit_store
            .insert(crate::audit_store::AuditLogEntry {
                id: "loc-aud-1".to_string(),
                ts_ms: 1_750_000_000_000,
                connection_id: "pacer:42".to_string(),
                connection_name: "Prod DB".to_string(),
                env: "PROD".to_string(),
                dialect: "mysql".to_string(),
                caller_type: "user".to_string(),
                caller_id: Some("tab-1".to_string()),
                sql_redacted: "SELECT id FROM t_pay LIMIT 10".to_string(),
                action_category: "ReadSchema".to_string(),
                policy_decision: "Allow".to_string(),
                approval_result: None,
                duration_ms: 14,
                row_count: Some(10),
                status: "ok".to_string(),
                error_redacted: None,
            })
            .await
            .expect("insert audit");

        let sync1 = pacer_sync_audit_to_server_cmd(&state, Some(50))
            .await
            .expect("sync1");
        assert_eq!(sync1.synced_count, 1);
        assert_eq!(sync1.latest_synced_ts_ms, Some(1_750_000_000_000));

        // Second sync with no new rows reports 0 synced
        let sync2 = pacer_sync_audit_to_server_cmd(&state, Some(50))
            .await
            .expect("sync2");
        assert_eq!(sync2.synced_count, 0);

        // 3. Forward intercepted PROD DDL using `pacer:42` connection_id resolution
        let fwd = pacer_forward_prod_ticket_cmd(
            &state,
            ForwardProdTicketInput {
                instance_id: None,
                connection_id: Some("pacer:42".to_string()),
                db_name: Some("pay_db".to_string()),
                sql_text: "ALTER TABLE t_pay ADD COLUMN memo VARCHAR(64)".to_string(),
                rollback_sql_text: None,
                action_category: Some("DdlAlter".to_string()),
                reason: Some("生产表结构变更".to_string()),
            },
        )
        .await
        .expect("forward prod ticket");
        assert_eq!(fwd.ticket_id, "778899");
        assert_eq!(fwd.business_key.as_deref(), Some("PROD-2026-007"));
        assert_eq!(
            fwd.ticket_url.as_deref(),
            Some(format!("{base_url}/tickets/778899").as_str())
        );

        server.abort();
        let _ = std::fs::remove_dir_all(&tmp_dir);
    }
}
