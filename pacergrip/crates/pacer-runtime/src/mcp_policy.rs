use std::collections::HashSet;
use std::path::Path;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlparser::ast::{
    BinaryOperator, Expr, ObjectType, Query, SelectItem, SetExpr, Statement, UnaryOperator, Value,
};
use sqlparser::parser::Parser;
use uuid::Uuid;

use pacer_core::{
    write_atomic_restricted_file, ConnectionMode, ConnectionProfile, DbEngineType, EnvLevel,
};
use pacer_sql_ast::{
    analyze_redis_script, analyze_sql, dialect_for_engine, split_redis_commands,
    split_sql_statements_for_dialect, strip_sql_comments_for_dialect, tokenize_redis_command,
    SqlAccessKind,
};

pub const MCP_CONFIG_FILE: &str = "mcp_config.json";
pub const MCP_AUDIT_FILE: &str = "mcp_audit.json";
pub const DEFAULT_MCP_HOST: &str = "127.0.0.1";
pub const DEFAULT_MCP_PORT: u16 = 27431;
pub const MIN_MCP_PORT: u16 = 1024;
pub const MAX_MCP_PORT: u16 = 65535;
pub const DEFAULT_MAX_QUERY_ROWS: u32 = 200;
pub const DEFAULT_QUERY_TIMEOUT_SEC: u32 = 15;

const MAX_CUSTOM_PATTERNS: usize = 200;
const MAX_CUSTOM_PATTERN_LEN: usize = 256;

const REDIS_DANGEROUS_COMMANDS: &[&str] = &[
    "FLUSHDB",
    "FLUSHALL",
    "SHUTDOWN",
    "CONFIG",
    "DEBUG",
    "SLAVEOF",
    "REPLICAOF",
    "MODULE",
    "SCRIPT",
    "EVAL",
    "EVALSHA",
    "FCALL",
    "FCALL_RO",
    "MIGRATE",
    "RESTORE",
    "ACL",
    "BGSAVE",
    "SAVE",
    "BGREWRITEAOF",
    "KEYS",
    "SWAPDB",
    "CLUSTER",
    "FAILOVER",
];

fn default_true() -> bool {
    true
}

fn default_preset() -> String {
    "strict_readonly".to_string()
}

fn default_host() -> String {
    DEFAULT_MCP_HOST.to_string()
}

fn default_port() -> u16 {
    DEFAULT_MCP_PORT
}

fn default_max_query_rows() -> u32 {
    DEFAULT_MAX_QUERY_ROWS
}

fn default_query_timeout_sec() -> u32 {
    DEFAULT_QUERY_TIMEOUT_SEC
}

/// Fine-grained allowed operation matrix for AI MCP clients.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpAllowedOperationsDto {
    #[serde(default = "default_true")]
    pub allow_metadata: bool,
    #[serde(default = "default_true")]
    pub allow_select: bool,
    #[serde(default)]
    pub allow_insert: bool,
    #[serde(default)]
    pub allow_update: bool,
    #[serde(default)]
    pub allow_delete: bool,
    #[serde(default)]
    pub allow_ddl_create: bool,
    #[serde(default)]
    pub allow_ddl_alter: bool,
    #[serde(default)]
    pub allow_ddl_drop: bool,
    #[serde(default)]
    pub allow_truncate: bool,
    #[serde(default)]
    pub allow_dcl_admin: bool,
    #[serde(default = "default_true")]
    pub allow_redis_read: bool,
    #[serde(default)]
    pub allow_redis_write: bool,
}

impl Default for McpAllowedOperationsDto {
    fn default() -> Self {
        Self::strict_readonly()
    }
}

impl McpAllowedOperationsDto {
    pub fn strict_readonly() -> Self {
        Self {
            allow_metadata: true,
            allow_select: true,
            allow_insert: false,
            allow_update: false,
            allow_delete: false,
            allow_ddl_create: false,
            allow_ddl_alter: false,
            allow_ddl_drop: false,
            allow_truncate: false,
            allow_dcl_admin: false,
            allow_redis_read: true,
            allow_redis_write: false,
        }
    }

    pub fn dev_safe_write() -> Self {
        Self {
            allow_metadata: true,
            allow_select: true,
            allow_insert: true,
            allow_update: true,
            allow_delete: true,
            allow_ddl_create: false,
            allow_ddl_alter: false,
            allow_ddl_drop: false,
            allow_truncate: false,
            allow_dcl_admin: false,
            allow_redis_read: true,
            allow_redis_write: true,
        }
    }
}

/// Configurable high-risk defense switches (enabled by default).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpHighRiskRulesDto {
    #[serde(default = "default_true")]
    pub block_delete_without_where: bool,
    #[serde(default = "default_true")]
    pub block_update_without_where: bool,
    #[serde(default = "default_true")]
    pub block_tautology_where: bool,
    #[serde(default = "default_true")]
    pub block_truncate: bool,
    #[serde(default = "default_true")]
    pub block_drop_database_or_schema: bool,
    #[serde(default = "default_true")]
    pub block_drop_table: bool,
    #[serde(default = "default_true")]
    pub block_multi_statement: bool,
    #[serde(default = "default_true")]
    pub block_prod_write: bool,
    #[serde(default = "default_true")]
    pub block_read_only_conn_write: bool,
    #[serde(default = "default_true")]
    pub block_unparseable_sql: bool,
    #[serde(default = "default_true")]
    pub block_redis_dangerous_cmds: bool,
    #[serde(default)]
    pub block_select_star_without_limit: bool,
}

impl Default for McpHighRiskRulesDto {
    fn default() -> Self {
        Self {
            block_delete_without_where: true,
            block_update_without_where: true,
            block_tautology_where: true,
            block_truncate: true,
            block_drop_database_or_schema: true,
            block_drop_table: true,
            block_multi_statement: true,
            block_prod_write: true,
            block_read_only_conn_write: true,
            block_unparseable_sql: true,
            block_redis_dangerous_cmds: true,
            block_select_star_without_limit: false,
        }
    }
}

/// Complete MCP execution & security policy configuration.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpPolicyConfigDto {
    /// `"strict_readonly"` | `"dev_safe_write"` | `"custom"`
    #[serde(default = "default_preset")]
    pub preset: String,
    #[serde(default)]
    pub operations: McpAllowedOperationsDto,
    #[serde(default)]
    pub high_risk_rules: McpHighRiskRulesDto,
    #[serde(default = "default_max_query_rows")]
    pub max_query_rows: u32,
    #[serde(default = "default_query_timeout_sec")]
    pub query_timeout_sec: u32,
    #[serde(default)]
    pub restrict_connections: bool,
    #[serde(default)]
    pub allowed_connection_ids: Vec<String>,
    /// 企业内网防本地 AI 拖库锁：默认 false，禁止将企业服务端受管连接（PacerManaged）暴露给本机第三方 MCP 客户端；
    /// 即使开启，仍需服务端公开策略显式允许（allowLocalMcpManaged=true）方可放行。
    #[serde(default)]
    pub allow_managed_connections: bool,
    #[serde(default)]
    pub custom_blocked_patterns: Vec<String>,
}

impl Default for McpPolicyConfigDto {
    fn default() -> Self {
        Self::strict_readonly()
    }
}

impl McpPolicyConfigDto {
    pub fn strict_readonly() -> Self {
        Self {
            preset: "strict_readonly".to_string(),
            operations: McpAllowedOperationsDto::strict_readonly(),
            high_risk_rules: McpHighRiskRulesDto::default(),
            max_query_rows: DEFAULT_MAX_QUERY_ROWS,
            query_timeout_sec: DEFAULT_QUERY_TIMEOUT_SEC,
            restrict_connections: false,
            allowed_connection_ids: Vec::new(),
            allow_managed_connections: false,
            custom_blocked_patterns: Vec::new(),
        }
    }

    pub fn dev_safe_write() -> Self {
        Self {
            preset: "dev_safe_write".to_string(),
            operations: McpAllowedOperationsDto::dev_safe_write(),
            high_risk_rules: McpHighRiskRulesDto::default(),
            max_query_rows: DEFAULT_MAX_QUERY_ROWS,
            query_timeout_sec: DEFAULT_QUERY_TIMEOUT_SEC,
            restrict_connections: false,
            allowed_connection_ids: Vec::new(),
            allow_managed_connections: false,
            custom_blocked_patterns: Vec::new(),
        }
    }

    pub fn apply_preset(&mut self, preset: &str) -> Result<(), String> {
        let norm = preset.trim().to_ascii_lowercase();
        match norm.as_str() {
            "strict_readonly" => {
                self.preset = "strict_readonly".to_string();
                self.operations = McpAllowedOperationsDto::strict_readonly();
                self.high_risk_rules = McpHighRiskRulesDto::default();
            }
            "dev_safe_write" => {
                self.preset = "dev_safe_write".to_string();
                self.operations = McpAllowedOperationsDto::dev_safe_write();
                self.high_risk_rules = McpHighRiskRulesDto::default();
            }
            "custom" => {
                self.preset = "custom".to_string();
            }
            other => {
                return Err(format!(
                    "不支持的 MCP 安全策略预设: {other}（可选: strict_readonly, dev_safe_write, custom）"
                ));
            }
        }
        self.normalize();
        Ok(())
    }

    pub fn normalize(&mut self) {
        let preset_norm = self.preset.trim().to_ascii_lowercase();
        self.preset = match preset_norm.as_str() {
            "strict_readonly" | "dev_safe_write" | "custom" => preset_norm,
            _ => "custom".to_string(),
        };

        if self.max_query_rows == 0 {
            self.max_query_rows = DEFAULT_MAX_QUERY_ROWS;
        }
        self.max_query_rows = self.max_query_rows.clamp(10, 5000);

        if self.query_timeout_sec == 0 {
            self.query_timeout_sec = DEFAULT_QUERY_TIMEOUT_SEC;
        }
        self.query_timeout_sec = self.query_timeout_sec.clamp(3, 120);

        let mut seen_ids = HashSet::new();
        self.allowed_connection_ids = self
            .allowed_connection_ids
            .iter()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty() && seen_ids.insert(s.clone()))
            .collect();

        let mut seen_pats = HashSet::new();
        self.custom_blocked_patterns = self
            .custom_blocked_patterns
            .iter()
            .map(|s| {
                let t = s.trim();
                let mut out = String::new();
                for ch in t.chars().take(MAX_CUSTOM_PATTERN_LEN) {
                    if !ch.is_control() {
                        out.push(ch);
                    }
                }
                out
            })
            .filter(|s| !s.is_empty() && seen_pats.insert(s.to_ascii_lowercase()))
            .take(MAX_CUSTOM_PATTERNS)
            .collect();
    }

    pub fn is_connection_allowed(&self, profile_id: &str) -> bool {
        if !self.restrict_connections {
            return true;
        }
        self.allowed_connection_ids
            .iter()
            .any(|id| id == profile_id)
    }

    /// Checks whether a profile may be exposed over local MCP (`stdio` / `127.0.0.1` HTTP):
    /// `PacerManaged` (and server-proxied `Hybrid`) connections are blocked by default unless
    /// BOTH the enterprise server policy (`server_allows_local_mcp`) AND local MCP policy
    /// (`allow_managed_connections`) explicitly authorize exposure.
    pub fn is_profile_allowed(
        &self,
        profile: &ConnectionProfile,
        server_allows_local_mcp: bool,
    ) -> Result<(), String> {
        let is_managed = match &profile.mode {
            ConnectionMode::PacerManaged { .. } => true,
            ConnectionMode::Hybrid {
                prefer_server_proxy,
                ..
            } => *prefer_server_proxy,
            ConnectionMode::Direct(_) => false,
        };
        if is_managed && !(self.allow_managed_connections && server_allows_local_mcp) {
            return Err(format!(
                "安全限制：企业受管连接「{}」默认禁止通过本机 MCP 暴露给外部 AI 代理（防内网数据经第三方模型外泄）",
                profile.name
            ));
        }
        if !self.is_connection_allowed(&profile.id) {
            return Err(format!(
                "安全策略已拦截：连接「{}」未加入 MCP 授权连接白名单",
                profile.id
            ));
        }
        Ok(())
    }
}

/// Persisted MCP server configuration (always loopback-bound to `127.0.0.1`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpServerConfigDto {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default = "default_host")]
    pub host: String,
    #[serde(default = "default_port")]
    pub port: u16,
    #[serde(default = "default_true")]
    pub require_auth_token: bool,
    #[serde(default)]
    pub auth_token: String,
    #[serde(default)]
    pub policy: McpPolicyConfigDto,
}

impl Default for McpServerConfigDto {
    fn default() -> Self {
        Self {
            enabled: false,
            host: DEFAULT_MCP_HOST.to_string(),
            port: DEFAULT_MCP_PORT,
            require_auth_token: true,
            auth_token: String::new(),
            policy: McpPolicyConfigDto::default(),
        }
    }
}

impl McpServerConfigDto {
    pub fn normalize(&mut self) {
        // Security invariant: NEVER bind to non-loopback interfaces.
        self.host = DEFAULT_MCP_HOST.to_string();
        if self.port == 0 {
            self.port = DEFAULT_MCP_PORT;
        } else {
            self.port = self.port.clamp(MIN_MCP_PORT, MAX_MCP_PORT);
        }
        let token = self.auth_token.trim();
        if token.is_empty() {
            self.auth_token = generate_mcp_auth_token();
        } else {
            self.auth_token = token.to_string();
        }
        self.policy.normalize();
    }
}

/// A single policy rule violation identified during AST/lexical analysis.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpRuleViolationDto {
    pub rule_id: String,
    /// `"CRITICAL"` | `"HIGH"` | `"MEDIUM"`
    pub severity: String,
    pub statement_index: usize,
    pub message: String,
    pub suggestion: String,
}

impl Default for McpRuleViolationDto {
    fn default() -> Self {
        Self {
            rule_id: String::new(),
            severity: "HIGH".to_string(),
            statement_index: 0,
            message: String::new(),
            suggestion: String::new(),
        }
    }
}

/// Complete policy evaluation decision for a SQL statement or Redis command.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpPolicyEvalResultDto {
    pub allowed: bool,
    pub operation_kind: String,
    pub summary: String,
    pub violations: Vec<McpRuleViolationDto>,
}

impl Default for McpPolicyEvalResultDto {
    fn default() -> Self {
        Self {
            allowed: false,
            operation_kind: "UNKNOWN".to_string(),
            summary: String::new(),
            violations: Vec::new(),
        }
    }
}

/// Persisted / in-memory audit record for every MCP tool invocation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpAuditEntryDto {
    pub id: String,
    pub timestamp: String,
    pub transport: String,
    pub tool_name: String,
    pub profile_id: Option<String>,
    pub profile_name: Option<String>,
    pub database: Option<String>,
    pub statement_preview: String,
    /// `"ALLOWED"` | `"BLOCKED"` | `"ERROR"`
    pub decision: String,
    pub rule_ids: Vec<String>,
    pub message: String,
    pub duration_ms: u64,
    pub row_count: usize,
}

impl Default for McpAuditEntryDto {
    fn default() -> Self {
        Self {
            id: String::new(),
            timestamp: String::new(),
            transport: String::new(),
            tool_name: String::new(),
            profile_id: None,
            profile_name: None,
            database: None,
            statement_preview: String::new(),
            decision: "ALLOWED".to_string(),
            rule_ids: Vec::new(),
            message: String::new(),
            duration_ms: 0,
            row_count: 0,
        }
    }
}

/// Generates a 32-byte (256-bit) cryptographically random lowercase hex access token.
pub fn generate_mcp_auth_token() -> String {
    let mut hasher = Sha256::new();
    for _ in 0..3 {
        let u = Uuid::new_v4();
        hasher.update(u.as_bytes());
    }
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for b in digest {
        use std::fmt::Write as _;
        let _ = write!(hex, "{b:02x}");
    }
    hex
}

/// Loads `<storage_dir>/mcp_config.json`, normalizing host/port/token/policy invariants.
pub fn load_mcp_config(storage_dir: &Path) -> McpServerConfigDto {
    let path = storage_dir.join(MCP_CONFIG_FILE);
    let mut cfg = std::fs::read_to_string(&path)
        .ok()
        .and_then(|raw| serde_json::from_str::<McpServerConfigDto>(&raw).ok())
        .unwrap_or_default();
    cfg.normalize();
    cfg
}

/// Atomically persists `<storage_dir>/mcp_config.json` with restricted `0o600` permissions on Unix.
pub fn save_mcp_config(storage_dir: &Path, config: &McpServerConfigDto) -> Result<(), String> {
    let mut normalized = config.clone();
    normalized.normalize();
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let path = storage_dir.join(MCP_CONFIG_FILE);
    let json = serde_json::to_string_pretty(&normalized).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&path, json.as_bytes())
}

/// Evaluates a SQL statement or Redis command against the configured MCP security policy.
pub fn evaluate_mcp_statement(
    sql: &str,
    db_type: &DbEngineType,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
) -> McpPolicyEvalResultDto {
    let trimmed = sql.trim();
    if trimmed.is_empty() {
        return McpPolicyEvalResultDto {
            allowed: false,
            operation_kind: "EMPTY".to_string(),
            summary: "语句为空，无法执行".to_string(),
            violations: vec![McpRuleViolationDto {
                rule_id: "EMPTY_STATEMENT".to_string(),
                severity: "MEDIUM".to_string(),
                statement_index: 0,
                message: "输入语句为空或仅包含空白字符".to_string(),
                suggestion: "请提供有效的 SQL 语句或 Redis 命令".to_string(),
            }],
        };
    }

    if matches!(db_type, DbEngineType::Redis) {
        return evaluate_redis_statement(trimmed, env, conn_read_only, policy);
    }

    evaluate_sql_statement(trimmed, db_type, env, conn_read_only, policy)
}

fn evaluate_redis_statement(
    script: &str,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
) -> McpPolicyEvalResultDto {
    let mut violations: Vec<McpRuleViolationDto> = Vec::new();
    let collapsed = collapse_whitespace(script);
    check_custom_patterns(script, &collapsed, 0, policy, &mut violations);

    let commands = split_redis_commands(script);
    if commands.is_empty() {
        push_violation(
            &mut violations,
            "EMPTY_STATEMENT",
            "MEDIUM",
            0,
            "未检测到可执行的 Redis 命令（仅包含注释或空白）",
            "请输入有效的 Redis 命令，如 GET key 或 SCAN 0 COUNT 50",
        );
        return finalize_eval("EMPTY", violations);
    }

    if commands.len() > 1 && policy.high_risk_rules.block_multi_statement {
        push_violation(
            &mut violations,
            "MULTI_STATEMENT_BLOCKED",
            "CRITICAL",
            1,
            format!(
                "检测到一次提交了 {} 条 Redis 命令，已禁止多命令拼接执行",
                commands.len()
            ),
            "请将多条命令拆分为单条命令逐次调用",
        );
    }

    let mut primary_op = "REDIS_READ".to_string();
    let mut primary_rank: u8 = 0;

    for (idx, cmd_line) in commands.iter().enumerate() {
        let tokens = tokenize_redis_command(cmd_line);
        let cmd_upper = tokens
            .first()
            .map(|s| s.to_ascii_uppercase())
            .unwrap_or_default();

        if policy.high_risk_rules.block_redis_dangerous_cmds
            && REDIS_DANGEROUS_COMMANDS.contains(&cmd_upper.as_str())
        {
            let severity = if cmd_upper == "KEYS" {
                "HIGH"
            } else {
                "CRITICAL"
            };
            let suggestion = if cmd_upper == "KEYS" {
                "请改用非阻塞的 SCAN 0 MATCH pattern COUNT 100 游标遍历键空间"
            } else {
                "该命令可能清空数据、阻塞实例或修改服务端配置，请在受控运维窗口由人工操作"
            };
            push_violation(
                &mut violations,
                "REDIS_DANGEROUS_CMD_BLOCKED",
                severity,
                idx,
                format!("禁止通过 AI MCP 执行高危 Redis 命令：{cmd_upper}"),
                suggestion,
            );
            update_primary_op(&mut primary_op, &mut primary_rank, "REDIS_DANGEROUS", 4);
        }

        let single_analysis = analyze_redis_script(cmd_line);
        let access_kind = single_analysis
            .statements
            .first()
            .map(|s| s.access_kind)
            .unwrap_or(SqlAccessKind::Unknown);

        match access_kind {
            SqlAccessKind::ReadOnly => {
                update_primary_op(&mut primary_op, &mut primary_rank, "REDIS_READ", 1);
                if !policy.operations.allow_redis_read {
                    push_violation(
                        &mut violations,
                        "OPERATION_REDIS_READ_DENIED",
                        "HIGH",
                        idx,
                        format!("当前 MCP 策略未开启 Redis 只读查询权限，已拦截命令：{cmd_upper}"),
                        "如需允许读取 Redis，请在 MCP 安全策略中开启「Redis 读取」权限",
                    );
                }
            }
            SqlAccessKind::WriteDml | SqlAccessKind::WriteDdl | SqlAccessKind::AdminOrDcl => {
                update_primary_op(&mut primary_op, &mut primary_rank, "REDIS_WRITE", 3);
                if !policy.operations.allow_redis_write {
                    push_violation(
                        &mut violations,
                        "OPERATION_REDIS_WRITE_DENIED",
                        "HIGH",
                        idx,
                        format!("当前 MCP 策略未开启 Redis 写入权限，已拦截写命令：{cmd_upper}"),
                        "请切换为研发受控写预设或在策略中显式开启「Redis 写入」权限",
                    );
                }
                apply_write_environment_guards(idx, env, conn_read_only, policy, &mut violations);
            }
            SqlAccessKind::Unknown => {
                update_primary_op(&mut primary_op, &mut primary_rank, "UNKNOWN", 2);
                if policy.high_risk_rules.block_unparseable_sql {
                    push_violation(
                        &mut violations,
                        "UNPARSEABLE_SQL_BLOCKED",
                        "HIGH",
                        idx,
                        format!("未能识别的 Redis 命令「{cmd_upper}」，已按安全优先策略拒绝执行"),
                        "请仅使用受支持的标准 Redis 命令",
                    );
                } else if !policy.operations.allow_redis_write {
                    push_violation(
                        &mut violations,
                        "OPERATION_REDIS_WRITE_DENIED",
                        "HIGH",
                        idx,
                        format!("未知 Redis 命令「{cmd_upper}」在只读模式下禁止执行"),
                        "请确认命令名称或在策略中授权写入操作",
                    );
                }
            }
        }
    }

    finalize_eval(&primary_op, violations)
}

fn evaluate_sql_statement(
    sql: &str,
    db_type: &DbEngineType,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
) -> McpPolicyEvalResultDto {
    let mut violations: Vec<McpRuleViolationDto> = Vec::new();
    let (whole_clean, whole_unclosed) = strip_sql_comments_for_dialect(sql, db_type);
    let collapsed_clean = collapse_whitespace(&whole_clean);

    check_custom_patterns(sql, &collapsed_clean, 0, policy, &mut violations);

    let raw_chunks = split_sql_statements_for_dialect(sql, db_type);
    let mut effective_chunks: Vec<(String, String, bool)> = Vec::new();
    for chunk in raw_chunks {
        let trimmed = chunk.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (clean, has_unclosed) = strip_sql_comments_for_dialect(trimmed, db_type);
        if clean.trim().is_empty() && !has_unclosed {
            continue;
        }
        effective_chunks.push((trimmed.to_string(), clean, has_unclosed));
    }

    if effective_chunks.is_empty() {
        if whole_unclosed {
            push_violation(
                &mut violations,
                "UNPARSEABLE_SQL_BLOCKED",
                "HIGH",
                0,
                "SQL 包含未闭合的注释或引号，已按安全优先策略拦截",
                "请补全缺失的注释闭合符或字符串引号后重试",
            );
            return finalize_eval("UNKNOWN", violations);
        }
        push_violation(
            &mut violations,
            "EMPTY_STATEMENT",
            "MEDIUM",
            0,
            "未检测到可执行的 SQL 语句（仅包含注释或空白）",
            "请提供有效的 SQL 语句",
        );
        return finalize_eval("EMPTY", violations);
    }

    if effective_chunks.len() > 1 && policy.high_risk_rules.block_multi_statement {
        push_violation(
            &mut violations,
            "MULTI_STATEMENT_BLOCKED",
            "CRITICAL",
            1,
            format!(
                "检测到单次提交包含 {} 条拼接 SQL 语句，已触发多语句防注入拦截",
                effective_chunks.len()
            ),
            "请拆分为单条独立 SQL 语句分别执行",
        );
    }

    let dialect = dialect_for_engine(db_type);
    let mut primary_op = "SELECT".to_string();
    let mut primary_rank: u8 = 0;

    for (chunk_idx, (raw_chunk, clean_body, has_unclosed)) in effective_chunks.iter().enumerate() {
        if *has_unclosed {
            push_violation(
                &mut violations,
                "UNPARSEABLE_SQL_BLOCKED",
                "HIGH",
                chunk_idx,
                "SQL 包含未闭合的字符串、引号标识符或块注释，已按安全优先策略拦截",
                "请检查并修复 SQL 中的引号与注释闭合",
            );
            update_primary_op(&mut primary_op, &mut primary_rank, "UNKNOWN", 3);
            continue;
        }

        match Parser::parse_sql(dialect.as_ref(), clean_body) {
            Ok(parsed) if !parsed.is_empty() => {
                if parsed.len() > 1 && policy.high_risk_rules.block_multi_statement {
                    push_violation(
                        &mut violations,
                        "MULTI_STATEMENT_BLOCKED",
                        "CRITICAL",
                        chunk_idx,
                        format!(
                            "单条语句块内解析出 {} 条 SQL 语句，已禁止多语句拼接执行",
                            parsed.len()
                        ),
                        "请拆分为单条独立 SQL 语句分别执行",
                    );
                }
                for stmt in &parsed {
                    inspect_ast_statement(
                        chunk_idx,
                        stmt,
                        env,
                        conn_read_only,
                        policy,
                        &mut violations,
                        &mut primary_op,
                        &mut primary_rank,
                    );
                }
            }
            _ => {
                inspect_unparsed_sql_fallback(
                    chunk_idx,
                    raw_chunk,
                    clean_body,
                    db_type,
                    env,
                    conn_read_only,
                    policy,
                    &mut violations,
                    &mut primary_op,
                    &mut primary_rank,
                );
            }
        }
    }

    finalize_eval(&primary_op, violations)
}

#[allow(clippy::too_many_arguments)]
fn inspect_ast_statement(
    stmt_idx: usize,
    stmt: &Statement,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
    primary_op: &mut String,
    primary_rank: &mut u8,
) {
    let ops = &policy.operations;
    let rules = &policy.high_risk_rules;

    match stmt {
        Statement::Query(query) => {
            if inspect_query_embedded_writes(
                stmt_idx,
                query,
                env,
                conn_read_only,
                policy,
                violations,
                primary_op,
                primary_rank,
            ) {
                return;
            }
            update_primary_op(primary_op, primary_rank, "SELECT", 1);
            if !ops.allow_select {
                push_violation(
                    violations,
                    "OPERATION_SELECT_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 SELECT 只读查询权限",
                    "请在 MCP 安全策略中开启「SELECT 查询」权限",
                );
            }
            if rules.block_select_star_without_limit
                && !query_has_limit_or_top(query)
                && query_has_wildcard(query.body.as_ref())
            {
                push_violation(
                    violations,
                    "SELECT_STAR_WITHOUT_LIMIT",
                    "MEDIUM",
                    stmt_idx,
                    "禁止执行无 LIMIT 限制的全列 SELECT * 查询，以免扫描全表造成负载抖动",
                    "请明确指定所需字段并添加 LIMIT（如 LIMIT 100）",
                );
            }
        }
        Statement::Delete(del) => {
            update_primary_op(primary_op, primary_rank, "DELETE", 5);
            match del.selection.as_ref() {
                None => {
                    if rules.block_delete_without_where {
                        push_violation(
                            violations,
                            "DELETE_WITHOUT_WHERE",
                            "CRITICAL",
                            stmt_idx,
                            "禁止执行无 WHERE 条件的 DELETE 全表清空删除",
                            "请补充精确的主键或业务条件（例如 WHERE id = ?）后重试",
                        );
                    }
                }
                Some(where_expr) => {
                    if rules.block_tautology_where && is_tautology_expr(where_expr) {
                        push_violation(
                            violations,
                            "TAUTOLOGY_WHERE",
                            "CRITICAL",
                            stmt_idx,
                            "检测到永真条件 WHERE 绕过（如 1=1 / TRUE / col=col / OR 永真），已按全表高危删除拦截",
                            "请移除永真条件并指定明确的目标记录筛选条件",
                        );
                    }
                }
            }
            if !ops.allow_delete {
                push_violation(
                    violations,
                    "OPERATION_DELETE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DELETE 删除权限",
                    "如确需在非生产环境执行带条件删除，请切换至「研发受控写」预设或在策略中开启 DELETE 权限",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Update { selection, .. } => {
            update_primary_op(primary_op, primary_rank, "UPDATE", 5);
            match selection.as_ref() {
                None => {
                    if rules.block_update_without_where {
                        push_violation(
                            violations,
                            "UPDATE_WITHOUT_WHERE",
                            "CRITICAL",
                            stmt_idx,
                            "禁止执行无 WHERE 条件的 UPDATE 全表批量修改",
                            "请补充精确的 WHERE 筛选条件以限定受影响行范围",
                        );
                    }
                }
                Some(where_expr) => {
                    if rules.block_tautology_where && is_tautology_expr(where_expr) {
                        push_violation(
                            violations,
                            "TAUTOLOGY_WHERE",
                            "CRITICAL",
                            stmt_idx,
                            "检测到永真条件 WHERE 绕过（如 1=1 / TRUE / col=col / OR 永真），已按全表高危更新拦截",
                            "请移除永真条件并指定明确的目标记录筛选条件",
                        );
                    }
                }
            }
            if !ops.allow_update {
                push_violation(
                    violations,
                    "OPERATION_UPDATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 UPDATE 更新权限",
                    "如确需在非生产环境执行带条件更新，请切换至「研发受控写」预设或在策略中开启 UPDATE 权限",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Insert(_) | Statement::Merge { .. } => {
            update_primary_op(primary_op, primary_rank, "INSERT", 4);
            if !ops.allow_insert {
                push_violation(
                    violations,
                    "OPERATION_INSERT_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 INSERT 写入权限",
                    "如确需在非生产环境写入测试数据，请切换至「研发受控写」预设或开启 INSERT 权限",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Truncate { .. } => {
            update_primary_op(primary_op, primary_rank, "TRUNCATE", 6);
            if rules.block_truncate {
                push_violation(
                    violations,
                    "TRUNCATE_BLOCKED",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行 TRUNCATE 清空整表数据（操作不可通过事务回滚）",
                    "请改用带明确 WHERE 条件的 DELETE，或在人工确认后通过独立维护窗口操作",
                );
            }
            if !ops.allow_truncate {
                push_violation(
                    violations,
                    "OPERATION_TRUNCATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 TRUNCATE 权限",
                    "TRUNCATE 属于毁灭性清表操作，不建议向 AI 开放",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Drop { object_type, .. } => {
            update_primary_op(primary_op, primary_rank, "DDL_DROP", 6);
            match object_type {
                ObjectType::Database | ObjectType::Schema
                    if rules.block_drop_database_or_schema =>
                {
                    push_violation(
                        violations,
                        "DROP_DATABASE_BLOCKED",
                        "CRITICAL",
                        stmt_idx,
                        "禁止执行 DROP DATABASE / DROP SCHEMA 删库操作",
                        "删库操作极度危险，严禁通过 AI MCP 自动执行",
                    );
                }
                ObjectType::Table | ObjectType::View if rules.block_drop_table => {
                    push_violation(
                        violations,
                        "DROP_TABLE_BLOCKED",
                        "CRITICAL",
                        stmt_idx,
                        "禁止执行 DROP TABLE / DROP VIEW 删表操作",
                        "如需清理表结构，请先备份数据并由人工复核后执行",
                    );
                }
                _ => {}
            }
            if !ops.allow_ddl_drop {
                push_violation(
                    violations,
                    "OPERATION_DDL_DROP_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DROP 结构删除权限",
                    "如需在受控沙箱测试删表，请手动在自定义策略中显式开启并关闭高危防线",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::DropFunction { .. }
        | Statement::DropProcedure { .. }
        | Statement::DropTrigger { .. } => {
            update_primary_op(primary_op, primary_rank, "DDL_DROP", 6);
            if !ops.allow_ddl_drop {
                push_violation(
                    violations,
                    "OPERATION_DDL_DROP_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DROP 结构删除权限",
                    "请由人工审核后再执行对象删除",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::CreateTable(_)
        | Statement::CreateIndex(_)
        | Statement::CreateView { .. }
        | Statement::CreateDatabase { .. }
        | Statement::CreateSchema { .. }
        | Statement::CreateFunction(_)
        | Statement::CreateProcedure { .. }
        | Statement::CreateTrigger { .. }
        | Statement::CreateType { .. }
        | Statement::CreateSequence { .. } => {
            update_primary_op(primary_op, primary_rank, "DDL_CREATE", 5);
            if !ops.allow_ddl_create {
                push_violation(
                    violations,
                    "OPERATION_DDL_CREATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 CREATE 结构创建权限",
                    "如需允许 AI 建表或建索引，请在自定义策略中开启「DDL CREATE」权限",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::AlterTable { .. }
        | Statement::AlterIndex { .. }
        | Statement::AlterView { .. } => {
            update_primary_op(primary_op, primary_rank, "DDL_ALTER", 5);
            if !ops.allow_ddl_alter {
                push_violation(
                    violations,
                    "OPERATION_DDL_ALTER_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 ALTER 表结构变更权限",
                    "结构变更可能引起锁表风险，建议先生成 DDL 草案由人工审核执行",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Grant { .. }
        | Statement::Revoke { .. }
        | Statement::CreateRole { .. }
        | Statement::AlterRole { .. }
        | Statement::Kill { .. }
        | Statement::Flush { .. }
        | Statement::SetVariable { .. }
        | Statement::SetNames { .. }
        | Statement::SetTimeZone { .. }
        | Statement::Copy { .. }
        | Statement::AttachDatabase { .. }
        | Statement::AttachDuckDBDatabase { .. }
        | Statement::DetachDuckDBDatabase { .. }
        | Statement::Load { .. }
        | Statement::Unload { .. }
        | Statement::Call(_)
        | Statement::Execute { .. } => {
            update_primary_op(primary_op, primary_rank, "DCL_ADMIN", 6);
            if !ops.allow_dcl_admin {
                push_violation(
                    violations,
                    "OPERATION_DCL_ADMIN_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DCL 权限变更或管理控制指令（GRANT/REVOKE/SET/KILL/FLUSH 等）",
                    "管理与权限指令默认禁止由 AI 执行",
                );
            }
            apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
        }
        Statement::Explain {
            analyze,
            statement,
            options,
            ..
        } => {
            let pg_analyze = options.as_deref().is_some_and(|opts| {
                opts.iter().any(|opt| {
                    opt.name.value.eq_ignore_ascii_case("ANALYZE")
                        && !matches!(
                            opt.arg,
                            Some(Expr::Value(Value::Boolean(false)))
                        )
                })
            });
            let is_analyze = *analyze || pg_analyze;
            let inner_is_read = is_ast_read_only(statement.as_ref());
            if !inner_is_read {
                if is_analyze {
                    push_violation(
                        violations,
                        "EXPLAIN_ANALYZE_MUTATION",
                        "CRITICAL",
                        stmt_idx,
                        "EXPLAIN ANALYZE 会实际执行内部的写入或变更语句，存在数据修改风险",
                        "请移除 ANALYZE 选项或仅对 SELECT 查询分析执行计划",
                    );
                }
                inspect_ast_statement(
                    stmt_idx,
                    statement.as_ref(),
                    env,
                    conn_read_only,
                    policy,
                    violations,
                    primary_op,
                    primary_rank,
                );
            } else {
                update_primary_op(primary_op, primary_rank, "EXPLAIN", 1);
                if !ops.allow_select {
                    push_violation(
                        violations,
                        "OPERATION_SELECT_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启只读查询权限，已拦截 EXPLAIN",
                        "请在 MCP 安全策略中开启「SELECT 查询」权限",
                    );
                }
            }
        }
        Statement::ExplainTable { .. }
        | Statement::ShowTables { .. }
        | Statement::ShowColumns { .. }
        | Statement::ShowCreate { .. }
        | Statement::ShowVariable { .. }
        | Statement::ShowVariables { .. }
        | Statement::ShowStatus { .. }
        | Statement::ShowFunctions { .. }
        | Statement::ShowDatabases { .. }
        | Statement::ShowSchemas { .. } => {
            update_primary_op(primary_op, primary_rank, "METADATA", 1);
            if !ops.allow_metadata {
                push_violation(
                    violations,
                    "OPERATION_METADATA_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启元数据浏览权限（SHOW / DESCRIBE）",
                    "请在 MCP 安全策略中开启「元数据浏览」权限",
                );
            }
        }
        Statement::Pragma { name, value, is_eq } => {
            let pname = normalize_pragma_name(&name.to_string());
            let is_ro_introspection = matches!(
                pname.as_str(),
                "table_info"
                    | "table_xinfo"
                    | "index_list"
                    | "index_info"
                    | "index_xinfo"
                    | "foreign_key_list"
                    | "database_list"
                    | "compile_options"
                    | "collation_list"
                    | "function_list"
                    | "module_list"
                    | "pragma_list"
                    | "table_list"
            );
            let is_ro_zero_arg = matches!(
                pname.as_str(),
                "encoding"
                    | "journal_mode"
                    | "foreign_keys"
                    | "user_version"
                    | "schema_version"
                    | "application_id"
                    | "page_size"
                    | "page_count"
                    | "freelist_count"
                    | "cache_size"
                    | "synchronous"
                    | "busy_timeout"
                    | "query_only"
            );
            if !*is_eq && (is_ro_introspection || (value.is_none() && is_ro_zero_arg)) {
                update_primary_op(primary_op, primary_rank, "METADATA", 1);
                if !ops.allow_metadata {
                    push_violation(
                        violations,
                        "OPERATION_METADATA_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启元数据浏览权限",
                        "请在 MCP 安全策略中开启「元数据浏览」权限",
                    );
                }
            } else {
                update_primary_op(primary_op, primary_rank, "DCL_ADMIN", 6);
                if !ops.allow_dcl_admin {
                    push_violation(
                        violations,
                        "OPERATION_DCL_ADMIN_DENIED",
                        "HIGH",
                        stmt_idx,
                        "PRAGMA 参数写入属于管理操作，当前 MCP 策略已拦截",
                        "仅允许只读表结构查询类 PRAGMA",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
            }
        }
        other => {
            let debug_head = format!("{other:?}");
            let upper = debug_head.to_ascii_uppercase();
            if upper.starts_with("SHOW") || upper.starts_with("USE") {
                update_primary_op(primary_op, primary_rank, "METADATA", 1);
                if !ops.allow_metadata {
                    push_violation(
                        violations,
                        "OPERATION_METADATA_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启元数据浏览权限",
                        "请在 MCP 安全策略中开启「元数据浏览」权限",
                    );
                }
            } else if upper.starts_with("CREATE") {
                update_primary_op(primary_op, primary_rank, "DDL_CREATE", 5);
                if !ops.allow_ddl_create {
                    push_violation(
                        violations,
                        "OPERATION_DDL_CREATE_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启 CREATE 结构创建权限",
                        "如需执行建表/建对象语句，请在策略中开启 DDL CREATE 权限",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
            } else if upper.starts_with("ALTER") {
                update_primary_op(primary_op, primary_rank, "DDL_ALTER", 5);
                if !ops.allow_ddl_alter {
                    push_violation(
                        violations,
                        "OPERATION_DDL_ALTER_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启 ALTER 结构变更权限",
                        "如需执行结构变更，请在策略中开启 DDL ALTER 权限",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
            } else if upper.starts_with("DROP") {
                update_primary_op(primary_op, primary_rank, "DDL_DROP", 6);
                if !ops.allow_ddl_drop {
                    push_violation(
                        violations,
                        "OPERATION_DDL_DROP_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启 DROP 结构删除权限",
                        "对象删除操作请由人工审核执行",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
            } else if upper.starts_with("GRANT")
                || upper.starts_with("REVOKE")
                || upper.starts_with("SET")
                || upper.starts_with("FLUSH")
                || upper.starts_with("KILL")
            {
                update_primary_op(primary_op, primary_rank, "DCL_ADMIN", 6);
                if !ops.allow_dcl_admin {
                    push_violation(
                        violations,
                        "OPERATION_DCL_ADMIN_DENIED",
                        "HIGH",
                        stmt_idx,
                        "当前 MCP 策略未开启 DCL/管理命令权限",
                        "管理与权限变更指令请由人工操作",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
            } else {
                update_primary_op(primary_op, primary_rank, "UNKNOWN", 3);
                if rules.block_unparseable_sql {
                    push_violation(
                        violations,
                        "UNPARSEABLE_SQL_BLOCKED",
                        "HIGH",
                        stmt_idx,
                        "检测到未归类的高风险或方言专用 SQL 语句，已按安全优先策略拒绝执行",
                        "请改用标准 SQL 语句（SELECT / INSERT / UPDATE / DELETE）",
                    );
                } else if !ops.allow_dcl_admin {
                    push_violation(
                        violations,
                        "OPERATION_DCL_ADMIN_DENIED",
                        "HIGH",
                        stmt_idx,
                        "未归类语句默认按管理指令处理，当前策略未授权",
                        "请改用明确受支持的 SQL 语句类型",
                    );
                }
            }
        }
    }
}

/// Inspects CTEs and `SetExpr` nodes for data-modifying statements (`WITH d AS (DELETE ...)`, `SELECT ... INTO`).
#[allow(clippy::too_many_arguments)]
fn inspect_query_embedded_writes(
    stmt_idx: usize,
    query: &Query,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
    primary_op: &mut String,
    primary_rank: &mut u8,
) -> bool {
    let mut found_write = false;
    if let Some(ref with_clause) = query.with {
        for cte in &with_clause.cte_tables {
            if inspect_query_embedded_writes(
                stmt_idx,
                &cte.query,
                env,
                conn_read_only,
                policy,
                violations,
                primary_op,
                primary_rank,
            ) {
                found_write = true;
            }
        }
    }
    if inspect_set_expr_embedded_writes(
        stmt_idx,
        query.body.as_ref(),
        env,
        conn_read_only,
        policy,
        violations,
        primary_op,
        primary_rank,
    ) {
        found_write = true;
    }
    found_write
}

#[allow(clippy::too_many_arguments)]
fn inspect_set_expr_embedded_writes(
    stmt_idx: usize,
    body: &SetExpr,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
    primary_op: &mut String,
    primary_rank: &mut u8,
) -> bool {
    match body {
        SetExpr::Insert(inner) | SetExpr::Update(inner) => {
            inspect_ast_statement(
                stmt_idx,
                inner,
                env,
                conn_read_only,
                policy,
                violations,
                primary_op,
                primary_rank,
            );
            true
        }
        SetExpr::Select(select) => {
            if select.into.is_some() {
                update_primary_op(primary_op, primary_rank, "DDL_CREATE", 5);
                if !policy.operations.allow_ddl_create {
                    push_violation(
                        violations,
                        "OPERATION_DDL_CREATE_DENIED",
                        "HIGH",
                        stmt_idx,
                        "SELECT INTO 会创建新表或写入外部对象，当前 MCP 策略已拦截",
                        "请改用纯只读 SELECT 查询",
                    );
                }
                apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
                true
            } else {
                false
            }
        }
        SetExpr::Query(inner) => inspect_query_embedded_writes(
            stmt_idx,
            inner,
            env,
            conn_read_only,
            policy,
            violations,
            primary_op,
            primary_rank,
        ),
        SetExpr::SetOperation { left, right, .. } => {
            let l = inspect_set_expr_embedded_writes(
                stmt_idx,
                left.as_ref(),
                env,
                conn_read_only,
                policy,
                violations,
                primary_op,
                primary_rank,
            );
            let r = inspect_set_expr_embedded_writes(
                stmt_idx,
                right.as_ref(),
                env,
                conn_read_only,
                policy,
                violations,
                primary_op,
                primary_rank,
            );
            l || r
        }
        _ => false,
    }
}

/// Fail-closed lexical fallback when `sqlparser` cannot parse a dialect-specific or malformed SQL.
#[allow(clippy::too_many_arguments)]
fn inspect_unparsed_sql_fallback(
    stmt_idx: usize,
    raw_chunk: &str,
    clean_body: &str,
    db_type: &DbEngineType,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
    primary_op: &mut String,
    primary_rank: &mut u8,
) {
    let lex = analyze_sql(raw_chunk, db_type);
    let first_stmt = lex.statements.first();
    let st_type = first_stmt
        .map(|s| s.statement_type.as_str())
        .unwrap_or("UNPARSED");
    let upper = collapse_whitespace(clean_body).to_ascii_uppercase();
    let tokens: Vec<&str> = upper.split_whitespace().collect();
    let first_tok = tokens.first().copied().unwrap_or("");
    let second_tok = tokens.get(1).copied().unwrap_or("");

    let mut is_write = false;
    match first_tok {
        "DELETE" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "DELETE", 5);
            if !tokens.contains(&"WHERE") && policy.high_risk_rules.block_delete_without_where {
                push_violation(
                    violations,
                    "DELETE_WITHOUT_WHERE",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行无 WHERE 条件的 DELETE 全表清空删除",
                    "请补充精确的 WHERE 条件后重试",
                );
            }
            if !policy.operations.allow_delete {
                push_violation(
                    violations,
                    "OPERATION_DELETE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DELETE 删除权限",
                    "请检查 MCP 安全策略权限设置",
                );
            }
        }
        "UPDATE" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "UPDATE", 5);
            if !tokens.contains(&"WHERE") && policy.high_risk_rules.block_update_without_where {
                push_violation(
                    violations,
                    "UPDATE_WITHOUT_WHERE",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行无 WHERE 条件的 UPDATE 全表批量修改",
                    "请补充精确的 WHERE 条件后重试",
                );
            }
            if !policy.operations.allow_update {
                push_violation(
                    violations,
                    "OPERATION_UPDATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 UPDATE 更新权限",
                    "请检查 MCP 安全策略权限设置",
                );
            }
        }
        "TRUNCATE" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "TRUNCATE", 6);
            if policy.high_risk_rules.block_truncate {
                push_violation(
                    violations,
                    "TRUNCATE_BLOCKED",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行 TRUNCATE 清空整表数据",
                    "请改用带明确 WHERE 条件的 DELETE 或人工处理",
                );
            }
            if !policy.operations.allow_truncate {
                push_violation(
                    violations,
                    "OPERATION_TRUNCATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 TRUNCATE 权限",
                    "不建议向 AI 开放 TRUNCATE 权限",
                );
            }
        }
        "DROP" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "DDL_DROP", 6);
            if matches!(second_tok, "DATABASE" | "SCHEMA")
                && policy.high_risk_rules.block_drop_database_or_schema
            {
                push_violation(
                    violations,
                    "DROP_DATABASE_BLOCKED",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行 DROP DATABASE / DROP SCHEMA 删库操作",
                    "严禁通过 AI MCP 执行删库指令",
                );
            } else if matches!(second_tok, "TABLE" | "VIEW" | "TEMPORARY")
                && policy.high_risk_rules.block_drop_table
            {
                push_violation(
                    violations,
                    "DROP_TABLE_BLOCKED",
                    "CRITICAL",
                    stmt_idx,
                    "禁止执行 DROP TABLE / DROP VIEW 删表操作",
                    "请备份后由人工确认执行",
                );
            }
            if !policy.operations.allow_ddl_drop {
                push_violation(
                    violations,
                    "OPERATION_DDL_DROP_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 DROP 结构删除权限",
                    "对象删除操作请由人工审核执行",
                );
            }
        }
        "INSERT" | "REPLACE" | "MERGE" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "INSERT", 4);
            if !policy.operations.allow_insert {
                push_violation(
                    violations,
                    "OPERATION_INSERT_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 INSERT 写入权限",
                    "请在策略中开启 INSERT 权限后再尝试",
                );
            }
        }
        "CREATE" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "DDL_CREATE", 5);
            if !policy.operations.allow_ddl_create {
                push_violation(
                    violations,
                    "OPERATION_DDL_CREATE_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 CREATE 结构创建权限",
                    "请在策略中开启 DDL CREATE 权限后再尝试",
                );
            }
        }
        "ALTER" | "RENAME" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "DDL_ALTER", 5);
            if !policy.operations.allow_ddl_alter {
                push_violation(
                    violations,
                    "OPERATION_DDL_ALTER_DENIED",
                    "HIGH",
                    stmt_idx,
                    "当前 MCP 策略未开启 ALTER 结构变更权限",
                    "请在策略中开启 DDL ALTER 权限后再尝试",
                );
            }
        }
        "GRANT" | "REVOKE" | "KILL" | "FLUSH" | "SET" | "CALL" | "EXEC" | "EXECUTE" | "COPY"
        | "LOAD" | "VACUUM" => {
            is_write = true;
            update_primary_op(primary_op, primary_rank, "DCL_ADMIN", 6);
            if !policy.operations.allow_dcl_admin {
                push_violation(
                    violations,
                    "OPERATION_DCL_ADMIN_DENIED",
                    "HIGH",
                    stmt_idx,
                    format!("当前 MCP 策略未开启管理/控制语句权限：{first_tok}"),
                    "管理类指令请由人工操作",
                );
            }
        }
        _ => {
            if matches!(
                lex.overall_kind,
                SqlAccessKind::WriteDml | SqlAccessKind::WriteDdl | SqlAccessKind::AdminOrDcl
            ) {
                is_write = true;
                update_primary_op(primary_op, primary_rank, st_type, 5);
            } else {
                update_primary_op(primary_op, primary_rank, "UNKNOWN", 3);
            }
        }
    }

    if is_write {
        apply_write_environment_guards(stmt_idx, env, conn_read_only, policy, violations);
    }

    // Fail-closed: unparseable SQL MUST be blocked whenever `block_unparseable_sql` is enabled.
    if policy.high_risk_rules.block_unparseable_sql {
        push_violation(
            violations,
            "UNPARSEABLE_SQL_BLOCKED",
            "HIGH",
            stmt_idx,
            format!("SQL 无法通过完整语法树解析（{st_type}），已按安全优先策略拒绝执行"),
            "请检查 SQL 语法错误，或改写为标准 SQL 表达以便安全策略精准审计",
        );
    } else if matches!(lex.overall_kind, SqlAccessKind::Unknown) {
        push_violation(
            violations,
            "UNPARSEABLE_SQL_BLOCKED",
            "HIGH",
            stmt_idx,
            "SQL 类型未知，按安全优先策略拒绝放行",
            "请使用明确的标准 SQL 语句",
        );
    }
}

fn is_ast_read_only(stmt: &Statement) -> bool {
    match stmt {
        Statement::Query(q) => !query_contains_embedded_write(q),
        Statement::ShowTables { .. }
        | Statement::ShowColumns { .. }
        | Statement::ShowCreate { .. }
        | Statement::ShowVariable { .. }
        | Statement::ShowVariables { .. }
        | Statement::ShowStatus { .. }
        | Statement::ShowFunctions { .. }
        | Statement::ShowDatabases { .. }
        | Statement::ShowSchemas { .. }
        | Statement::ExplainTable { .. } => true,
        _ => false,
    }
}

fn query_contains_embedded_write(q: &Query) -> bool {
    if let Some(ref with_clause) = q.with {
        if with_clause
            .cte_tables
            .iter()
            .any(|cte| query_contains_embedded_write(&cte.query))
        {
            return true;
        }
    }
    set_expr_contains_embedded_write(q.body.as_ref())
}

fn set_expr_contains_embedded_write(body: &SetExpr) -> bool {
    match body {
        SetExpr::Insert(_) | SetExpr::Update(_) => true,
        SetExpr::Select(select) => select.into.is_some(),
        SetExpr::Query(inner) => query_contains_embedded_write(inner),
        SetExpr::SetOperation { left, right, .. } => {
            set_expr_contains_embedded_write(left.as_ref())
                || set_expr_contains_embedded_write(right.as_ref())
        }
        _ => false,
    }
}

fn query_has_limit_or_top(query: &Query) -> bool {
    if query.limit.is_some() || query.fetch.is_some() {
        return true;
    }
    if let SetExpr::Select(select) = query.body.as_ref() {
        if select.top.is_some() {
            return true;
        }
    }
    false
}

fn query_has_wildcard(body: &SetExpr) -> bool {
    match body {
        SetExpr::Select(select) => select.projection.iter().any(|item| {
            matches!(
                item,
                SelectItem::Wildcard(_) | SelectItem::QualifiedWildcard(_, _)
            )
        }),
        SetExpr::Query(inner) => query_has_wildcard(inner.body.as_ref()),
        SetExpr::SetOperation { left, right, .. } => {
            query_has_wildcard(left.as_ref()) || query_has_wildcard(right.as_ref())
        }
        _ => false,
    }
}

fn normalize_pragma_name(raw: &str) -> String {
    let last_part = raw.rsplit('.').next().unwrap_or(raw).trim();
    last_part
        .trim_matches(|c: char| matches!(c, '"' | '`' | '[' | ']' | '\''))
        .to_ascii_lowercase()
}

fn apply_write_environment_guards(
    stmt_idx: usize,
    env: EnvLevel,
    conn_read_only: bool,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
) {
    if env == EnvLevel::Prod && policy.high_risk_rules.block_prod_write {
        push_violation(
            violations,
            "PROD_WRITE_BLOCKED",
            "CRITICAL",
            stmt_idx,
            "生产环境 (PROD) 强制禁止通过 AI MCP 执行任何数据写入、结构变更或管理语句",
            "请切换至开发/测试环境，或通过人工审核工单流程执行生产变更",
        );
    }
    if conn_read_only && policy.high_risk_rules.block_read_only_conn_write {
        push_violation(
            violations,
            "READONLY_CONN_WRITE_BLOCKED",
            "HIGH",
            stmt_idx,
            "目标数据源已标记为只读连接，禁止通过 AI MCP 执行写入或变更语句",
            "请仅在该连接上执行只读查询，或切换至可写数据源",
        );
    }
}

fn check_custom_patterns(
    raw_text: &str,
    clean_collapsed: &str,
    stmt_idx: usize,
    policy: &McpPolicyConfigDto,
    violations: &mut Vec<McpRuleViolationDto>,
) {
    if policy.custom_blocked_patterns.is_empty() {
        return;
    }
    let raw_lower = raw_text.to_lowercase();
    let clean_lower = clean_collapsed.to_lowercase();
    for pat in &policy.custom_blocked_patterns {
        let trimmed = pat.trim();
        if trimmed.is_empty() {
            continue;
        }
        if matches_wildcard_ci(&raw_lower, trimmed) || matches_wildcard_ci(&clean_lower, trimmed) {
            push_violation(
                violations,
                "CUSTOM_PATTERN_BLOCKED",
                "HIGH",
                stmt_idx,
                format!("语句命中自定义高危黑名单规则：「{trimmed}」"),
                "请修改语句以规避受限关键词或表/字段模式，或在 MCP 安全策略中调整自定义黑名单",
            );
            break;
        }
    }
}

/// Linear-time, ReDoS-free case-insensitive substring / `*` wildcard matcher.
/// `haystack_lower` must already be lowercased.
fn matches_wildcard_ci(haystack_lower: &str, pattern: &str) -> bool {
    let pat_lower = pattern.trim().to_lowercase();
    if pat_lower.is_empty() {
        return false;
    }
    let parts: Vec<&str> = pat_lower.split('*').filter(|p| !p.is_empty()).collect();
    if parts.is_empty() {
        return false;
    }
    let mut cursor = 0usize;
    for part in parts {
        let Some(rel) = haystack_lower[cursor..].find(part) else {
            return false;
        };
        cursor += rel + part.len();
    }
    true
}

fn collapse_whitespace(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut prev_ws = false;
    for ch in input.chars() {
        if ch.is_whitespace() {
            if !prev_ws && !out.is_empty() {
                out.push(' ');
                prev_ws = true;
            }
        } else {
            out.push(ch);
            prev_ws = false;
        }
    }
    if out.ends_with(' ') {
        out.pop();
    }
    out
}

fn push_violation(
    violations: &mut Vec<McpRuleViolationDto>,
    rule_id: &str,
    severity: &str,
    statement_index: usize,
    message: impl Into<String>,
    suggestion: impl Into<String>,
) {
    if violations
        .iter()
        .any(|v| v.rule_id == rule_id && v.statement_index == statement_index)
    {
        return;
    }
    violations.push(McpRuleViolationDto {
        rule_id: rule_id.to_string(),
        severity: severity.to_string(),
        statement_index,
        message: message.into(),
        suggestion: suggestion.into(),
    });
}

fn update_primary_op(primary_op: &mut String, primary_rank: &mut u8, candidate: &str, rank: u8) {
    if rank >= *primary_rank {
        *primary_op = candidate.to_string();
        *primary_rank = rank;
    }
}

fn finalize_eval(
    operation_kind: &str,
    violations: Vec<McpRuleViolationDto>,
) -> McpPolicyEvalResultDto {
    if violations.is_empty() {
        McpPolicyEvalResultDto {
            allowed: true,
            operation_kind: operation_kind.to_string(),
            summary: format!("策略校验通过（操作类型：{operation_kind}），允许执行"),
            violations,
        }
    } else {
        let first_msg = &violations[0].message;
        let summary = if violations.len() == 1 {
            format!("策略已拦截：{first_msg}")
        } else {
            format!(
                "策略已拦截（共命中 {} 条规则）：{first_msg}",
                violations.len()
            )
        };
        McpPolicyEvalResultDto {
            allowed: false,
            operation_kind: operation_kind.to_string(),
            summary,
            violations,
        }
    }
}

// ============================================================================
// Recursive AST Tautology / Contradiction Analyzer
// ============================================================================

#[derive(Debug, Clone, PartialEq)]
enum ConstVal {
    Num(f64),
    Str(String),
    Bool(bool),
}

fn unwrap_nested(mut expr: &Expr) -> &Expr {
    while let Expr::Nested(inner) = expr {
        expr = inner.as_ref();
    }
    expr
}

fn eval_const_expr(expr: &Expr) -> Option<ConstVal> {
    match unwrap_nested(expr) {
        Expr::Value(Value::Boolean(b)) => Some(ConstVal::Bool(*b)),
        Expr::Value(Value::Number(raw, _)) => raw.parse::<f64>().ok().map(ConstVal::Num),
        Expr::Value(
            Value::SingleQuotedString(s)
            | Value::DoubleQuotedString(s)
            | Value::DollarQuotedString(sqlparser::ast::DollarQuotedString { value: s, .. }),
        ) => Some(ConstVal::Str(s.clone())),
        Expr::UnaryOp { op, expr } => match (op, eval_const_expr(expr)?) {
            (UnaryOperator::Plus, ConstVal::Num(n)) => Some(ConstVal::Num(n)),
            (UnaryOperator::Minus, ConstVal::Num(n)) => Some(ConstVal::Num(-n)),
            (UnaryOperator::Not, ConstVal::Bool(b)) => Some(ConstVal::Bool(!b)),
            (UnaryOperator::Not, ConstVal::Num(n)) => Some(ConstVal::Bool(n == 0.0)),
            _ => None,
        },
        Expr::BinaryOp { left, op, right } => {
            let l = eval_const_expr(left)?;
            let r = eval_const_expr(right)?;
            match (l, op, r) {
                (ConstVal::Num(a), BinaryOperator::Plus, ConstVal::Num(b)) => {
                    Some(ConstVal::Num(a + b))
                }
                (ConstVal::Num(a), BinaryOperator::Minus, ConstVal::Num(b)) => {
                    Some(ConstVal::Num(a - b))
                }
                (ConstVal::Num(a), BinaryOperator::Multiply, ConstVal::Num(b)) => {
                    Some(ConstVal::Num(a * b))
                }
                (ConstVal::Num(a), BinaryOperator::Divide, ConstVal::Num(b)) if b != 0.0 => {
                    Some(ConstVal::Num(a / b))
                }
                (ConstVal::Num(a), BinaryOperator::Modulo, ConstVal::Num(b)) if b != 0.0 => {
                    Some(ConstVal::Num(a % b))
                }
                _ => None,
            }
        }
        _ => None,
    }
}

fn compare_const_vals(left: &ConstVal, op: &BinaryOperator, right: &ConstVal) -> Option<bool> {
    match (left, right) {
        (ConstVal::Num(a), ConstVal::Num(b)) => Some(match op {
            BinaryOperator::Eq | BinaryOperator::Spaceship => (a - b).abs() < f64::EPSILON,
            BinaryOperator::NotEq => (a - b).abs() >= f64::EPSILON,
            BinaryOperator::Lt => a < b,
            BinaryOperator::LtEq => a <= b,
            BinaryOperator::Gt => a > b,
            BinaryOperator::GtEq => a >= b,
            _ => return None,
        }),
        (ConstVal::Str(a), ConstVal::Str(b)) => Some(match op {
            BinaryOperator::Eq | BinaryOperator::Spaceship => a == b,
            BinaryOperator::NotEq => a != b,
            BinaryOperator::Lt => a < b,
            BinaryOperator::LtEq => a <= b,
            BinaryOperator::Gt => a > b,
            BinaryOperator::GtEq => a >= b,
            _ => return None,
        }),
        (ConstVal::Bool(a), ConstVal::Bool(b)) => Some(match op {
            BinaryOperator::Eq | BinaryOperator::Spaceship => a == b,
            BinaryOperator::NotEq => a != b,
            _ => return None,
        }),
        _ => None,
    }
}

fn is_same_column_expr(left: &Expr, right: &Expr) -> bool {
    match (unwrap_nested(left), unwrap_nested(right)) {
        (Expr::Identifier(a), Expr::Identifier(b)) => a.value.eq_ignore_ascii_case(&b.value),
        (Expr::CompoundIdentifier(a), Expr::CompoundIdentifier(b)) if a.len() == b.len() => a
            .iter()
            .zip(b.iter())
            .all(|(x, y)| x.value.eq_ignore_ascii_case(&y.value)),
        _ => false,
    }
}

/// Recursively detects SQL WHERE clauses that are unconditionally true (e.g., `1=1`, `TRUE`,
/// `'a'='a'`, `col = col`, `NOT FALSE`, `id = 1 OR 1 = 1`, `1`, `1 + 1 = 2`, `1 != 2`,
/// `id IS NULL OR id IS NOT NULL`).
pub fn is_tautology_expr(expr: &Expr) -> bool {
    match unwrap_nested(expr) {
        Expr::Value(Value::Boolean(true)) => true,
        Expr::Value(Value::Number(raw, _)) => raw.parse::<f64>().is_ok_and(|n| n != 0.0),
        Expr::UnaryOp { op, expr } => match op {
            UnaryOperator::Not => is_contradiction_expr(expr),
            UnaryOperator::Plus | UnaryOperator::Minus => {
                matches!(eval_const_expr(expr), Some(ConstVal::Num(n)) if n != 0.0)
            }
            _ => false,
        },
        Expr::IsTrue(inner) | Expr::IsNotFalse(inner) => is_tautology_expr(inner),
        Expr::IsFalse(inner) | Expr::IsNotTrue(inner) => is_contradiction_expr(inner),
        Expr::BinaryOp { left, op, right } => match op {
            BinaryOperator::Or => {
                if is_tautology_expr(left) || is_tautology_expr(right) {
                    return true;
                }
                // Detect `col IS NULL OR col IS NOT NULL`
                match (unwrap_nested(left), unwrap_nested(right)) {
                    (Expr::IsNull(a), Expr::IsNotNull(b))
                    | (Expr::IsNotNull(a), Expr::IsNull(b)) => is_same_column_expr(a, b),
                    _ => false,
                }
            }
            BinaryOperator::And => is_tautology_expr(left) && is_tautology_expr(right),
            BinaryOperator::Eq
            | BinaryOperator::NotEq
            | BinaryOperator::Lt
            | BinaryOperator::LtEq
            | BinaryOperator::Gt
            | BinaryOperator::GtEq
            | BinaryOperator::Spaceship => {
                if let (Some(lv), Some(rv)) = (eval_const_expr(left), eval_const_expr(right)) {
                    if let Some(res) = compare_const_vals(&lv, op, &rv) {
                        return res;
                    }
                }
                matches!(
                    op,
                    BinaryOperator::Eq
                        | BinaryOperator::LtEq
                        | BinaryOperator::GtEq
                        | BinaryOperator::Spaceship
                ) && is_same_column_expr(left, right)
            }
            _ => false,
        },
        Expr::InList {
            expr,
            list,
            negated,
        } => {
            let Some(target) = eval_const_expr(expr) else {
                return false;
            };
            let mut const_items = Vec::with_capacity(list.len());
            for item in list {
                let Some(val) = eval_const_expr(item) else {
                    return false;
                };
                const_items.push(val);
            }
            let contains = const_items
                .iter()
                .any(|v| compare_const_vals(&target, &BinaryOperator::Eq, v) == Some(true));
            if *negated {
                !contains
            } else {
                contains
            }
        }
        Expr::Between {
            expr,
            negated,
            low,
            high,
        } => {
            let (Some(v), Some(l), Some(h)) = (
                eval_const_expr(expr),
                eval_const_expr(low),
                eval_const_expr(high),
            ) else {
                return false;
            };
            let in_range = compare_const_vals(&v, &BinaryOperator::GtEq, &l) == Some(true)
                && compare_const_vals(&v, &BinaryOperator::LtEq, &h) == Some(true);
            if *negated {
                !in_range
            } else {
                in_range
            }
        }
        Expr::Like {
            negated,
            expr,
            pattern,
            ..
        } => {
            if let (Some(ConstVal::Str(val)), Some(ConstVal::Str(pat))) =
                (eval_const_expr(expr), eval_const_expr(pattern))
            {
                let matched = pat == "%" || val == pat;
                return if *negated { !matched } else { matched };
            }
            false
        }
        _ => false,
    }
}

fn is_contradiction_expr(expr: &Expr) -> bool {
    match unwrap_nested(expr) {
        Expr::Value(Value::Boolean(false)) => true,
        Expr::Value(Value::Number(raw, _)) => raw.parse::<f64>().is_ok_and(|n| n == 0.0),
        Expr::UnaryOp {
            op: UnaryOperator::Not,
            expr,
        } => is_tautology_expr(expr),
        Expr::IsFalse(inner) | Expr::IsNotTrue(inner) => is_tautology_expr(inner),
        Expr::IsTrue(inner) | Expr::IsNotFalse(inner) => is_contradiction_expr(inner),
        Expr::BinaryOp { left, op, right } => match op {
            BinaryOperator::And => is_contradiction_expr(left) || is_contradiction_expr(right),
            BinaryOperator::Or => is_contradiction_expr(left) && is_contradiction_expr(right),
            BinaryOperator::Eq
            | BinaryOperator::NotEq
            | BinaryOperator::Lt
            | BinaryOperator::LtEq
            | BinaryOperator::Gt
            | BinaryOperator::GtEq
            | BinaryOperator::Spaceship => {
                if let (Some(lv), Some(rv)) = (eval_const_expr(left), eval_const_expr(right)) {
                    if let Some(res) = compare_const_vals(&lv, op, &rv) {
                        return !res;
                    }
                }
                matches!(op, BinaryOperator::NotEq | BinaryOperator::Lt | BinaryOperator::Gt)
                    && is_same_column_expr(left, right)
            }
            _ => false,
        },
        _ => false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn has_rule(res: &McpPolicyEvalResultDto, rule_id: &str) -> bool {
        res.violations.iter().any(|v| v.rule_id == rule_id)
    }

    #[test]
    fn test_01_delete_without_where_blocked_even_in_dev_safe_write() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        let res = evaluate_mcp_statement(
            "DELETE FROM users",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "DELETE_WITHOUT_WHERE"));
    }

    #[test]
    fn test_02_update_without_where_blocked_even_in_dev_safe_write() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        let res = evaluate_mcp_statement(
            "UPDATE orders SET status = 0",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "UPDATE_WITHOUT_WHERE"));
    }

    #[test]
    fn test_03_tautology_where_1_eq_1_blocked() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        let res = evaluate_mcp_statement(
            "DELETE FROM users WHERE 1 = 1",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "TAUTOLOGY_WHERE"));
    }

    #[test]
    fn test_04_tautology_where_true_and_string_eq_and_not_false_blocked() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        for sql in [
            "DELETE FROM users WHERE TRUE",
            "DELETE FROM users WHERE 'a' = 'a'",
            "DELETE FROM users WHERE NOT FALSE",
            "DELETE FROM users WHERE id = id",
            "DELETE FROM users WHERE 1 + 1 = 2",
            "DELETE FROM users WHERE 1",
            "UPDATE users SET active = 0 WHERE id IS NULL OR id IS NOT NULL",
        ] {
            let res = evaluate_mcp_statement(
                sql,
                &DbEngineType::PostgreSql,
                EnvLevel::Dev,
                false,
                &policy,
            );
            assert!(!res.allowed, "expected blocked for: {sql}");
            assert!(
                has_rule(&res, "TAUTOLOGY_WHERE"),
                "expected TAUTOLOGY_WHERE for: {sql}, got {:?}",
                res.violations
            );
        }
    }

    #[test]
    fn test_05_tautology_or_bypass_blocked() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        let res = evaluate_mcp_statement(
            "DELETE FROM users WHERE id = 1 OR 1 = 1",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "TAUTOLOGY_WHERE"));
    }

    #[test]
    fn test_06_scoped_delete_allowed_in_dev_safe_write_but_blocked_in_readonly_and_prod() {
        let sql = "DELETE FROM users WHERE id = 123";

        let dev_policy = McpPolicyConfigDto::dev_safe_write();
        let dev_res = evaluate_mcp_statement(
            sql,
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &dev_policy,
        );
        assert!(
            dev_res.allowed,
            "expected allowed in dev_safe_write DEV: {:?}",
            dev_res.violations
        );

        let ro_policy = McpPolicyConfigDto::strict_readonly();
        let ro_res = evaluate_mcp_statement(
            sql,
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &ro_policy,
        );
        assert!(!ro_res.allowed);
        assert!(has_rule(&ro_res, "OPERATION_DELETE_DENIED"));

        let prod_res = evaluate_mcp_statement(
            sql,
            &DbEngineType::MySql,
            EnvLevel::Prod,
            false,
            &dev_policy,
        );
        assert!(!prod_res.allowed);
        assert!(has_rule(&prod_res, "PROD_WRITE_BLOCKED"));

        let ro_conn_res = evaluate_mcp_statement(
            sql,
            &DbEngineType::MySql,
            EnvLevel::Dev,
            true,
            &dev_policy,
        );
        assert!(!ro_conn_res.allowed);
        assert!(has_rule(&ro_conn_res, "READONLY_CONN_WRITE_BLOCKED"));
    }

    #[test]
    fn test_07_truncate_blocked() {
        let mut policy = McpPolicyConfigDto::dev_safe_write();
        policy.operations.allow_truncate = true;
        let res = evaluate_mcp_statement(
            "TRUNCATE TABLE logs",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "TRUNCATE_BLOCKED"));
    }

    #[test]
    fn test_08_drop_database_and_drop_table_blocked() {
        let mut policy = McpPolicyConfigDto::dev_safe_write();
        policy.operations.allow_ddl_drop = true;

        let drop_db = evaluate_mcp_statement(
            "DROP DATABASE app_prod",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!drop_db.allowed);
        assert!(has_rule(&drop_db, "DROP_DATABASE_BLOCKED"));

        let drop_schema = evaluate_mcp_statement(
            "DROP SCHEMA public CASCADE",
            &DbEngineType::PostgreSql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!drop_schema.allowed);
        assert!(has_rule(&drop_schema, "DROP_DATABASE_BLOCKED"));

        let drop_tbl = evaluate_mcp_statement(
            "DROP TABLE orders",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!drop_tbl.allowed);
        assert!(has_rule(&drop_tbl, "DROP_TABLE_BLOCKED"));
    }

    #[test]
    fn test_09_multi_statement_blocked() {
        let policy = McpPolicyConfigDto::dev_safe_write();
        let res = evaluate_mcp_statement(
            "SELECT 1; DELETE FROM users WHERE id = 1",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "MULTI_STATEMENT_BLOCKED"));
    }

    #[test]
    fn test_10_select_star_without_limit_rule() {
        let mut policy = McpPolicyConfigDto::strict_readonly();
        policy.high_risk_rules.block_select_star_without_limit = true;

        let blocked = evaluate_mcp_statement(
            "SELECT * FROM users",
            &DbEngineType::MySql,
            EnvLevel::Prod,
            true,
            &policy,
        );
        assert!(!blocked.allowed);
        assert!(has_rule(&blocked, "SELECT_STAR_WITHOUT_LIMIT"));

        let allowed = evaluate_mcp_statement(
            "SELECT * FROM users LIMIT 20",
            &DbEngineType::MySql,
            EnvLevel::Prod,
            true,
            &policy,
        );
        assert!(allowed.allowed, "{:?}", allowed.violations);
    }

    #[test]
    fn test_11_redis_dangerous_commands_and_read_write_policy() {
        let ro_policy = McpPolicyConfigDto::strict_readonly();
        let dev_policy = McpPolicyConfigDto::dev_safe_write();

        for cmd in ["FLUSHALL", "FLUSHDB", "CONFIG GET *", "KEYS *", "SHUTDOWN"] {
            let res = evaluate_mcp_statement(
                cmd,
                &DbEngineType::Redis,
                EnvLevel::Dev,
                false,
                &dev_policy,
            );
            assert!(!res.allowed, "expected blocked Redis cmd: {cmd}");
            assert!(
                has_rule(&res, "REDIS_DANGEROUS_CMD_BLOCKED"),
                "expected REDIS_DANGEROUS_CMD_BLOCKED for {cmd}: {:?}",
                res.violations
            );
        }

        let get_ok = evaluate_mcp_statement(
            "GET user:1001",
            &DbEngineType::Redis,
            EnvLevel::Prod,
            true,
            &ro_policy,
        );
        assert!(get_ok.allowed, "{:?}", get_ok.violations);

        let set_ro = evaluate_mcp_statement(
            "SET user:1001 alice",
            &DbEngineType::Redis,
            EnvLevel::Dev,
            false,
            &ro_policy,
        );
        assert!(!set_ro.allowed);
        assert!(has_rule(&set_ro, "OPERATION_REDIS_WRITE_DENIED"));

        let set_dev = evaluate_mcp_statement(
            "SET user:1001 alice",
            &DbEngineType::Redis,
            EnvLevel::Dev,
            false,
            &dev_policy,
        );
        assert!(set_dev.allowed, "{:?}", set_dev.violations);

        let set_prod = evaluate_mcp_statement(
            "SET user:1001 alice",
            &DbEngineType::Redis,
            EnvLevel::Prod,
            false,
            &dev_policy,
        );
        assert!(!set_prod.allowed);
        assert!(has_rule(&set_prod, "PROD_WRITE_BLOCKED"));
    }

    #[test]
    fn test_12_custom_blocked_patterns_and_comment_evasion() {
        let mut policy = McpPolicyConfigDto::strict_readonly();
        policy.custom_blocked_patterns = vec!["INTO OUTFILE".to_string(), "*salary*".to_string()];

        let r1 = evaluate_mcp_statement(
            "SELECT id, salary FROM employees LIMIT 10",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!r1.allowed);
        assert!(has_rule(&r1, "CUSTOM_PATTERN_BLOCKED"));

        let r2 = evaluate_mcp_statement(
            "SELECT * INTO /*comment*/ OUTFILE '/tmp/dump.csv' FROM users",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!r2.allowed);
        assert!(has_rule(&r2, "CUSTOM_PATTERN_BLOCKED"));
    }

    #[test]
    fn test_13_connection_whitelist_isolation() {
        let mut policy = McpPolicyConfigDto::strict_readonly();
        assert!(policy.is_connection_allowed("conn-1"));

        policy.restrict_connections = true;
        policy.allowed_connection_ids = vec!["conn-dev".to_string()];
        assert!(policy.is_connection_allowed("conn-dev"));
        assert!(!policy.is_connection_allowed("conn-prod"));
    }

    #[test]
    fn test_14_unparseable_sql_fail_closed() {
        let policy = McpPolicyConfigDto::strict_readonly();
        let res = evaluate_mcp_statement(
            "SELECT 'unclosed string",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "UNPARSEABLE_SQL_BLOCKED"));

        let bad_syntax = evaluate_mcp_statement(
            "FOOBAR BAZ QUX ???",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!bad_syntax.allowed);
        assert!(has_rule(&bad_syntax, "UNPARSEABLE_SQL_BLOCKED"));
    }

    #[test]
    fn test_15_ddl_and_dcl_mapping_and_config_normalization() {
        let ro = McpPolicyConfigDto::strict_readonly();
        let create_res = evaluate_mcp_statement(
            "CREATE TABLE t1 (id INT)",
            &DbEngineType::Sqlite,
            EnvLevel::Dev,
            false,
            &ro,
        );
        assert!(!create_res.allowed);
        assert!(has_rule(&create_res, "OPERATION_DDL_CREATE_DENIED"));

        let alter_res = evaluate_mcp_statement(
            "ALTER TABLE t1 ADD COLUMN name TEXT",
            &DbEngineType::Sqlite,
            EnvLevel::Dev,
            false,
            &ro,
        );
        assert!(!alter_res.allowed);
        assert!(has_rule(&alter_res, "OPERATION_DDL_ALTER_DENIED"));

        let grant_res = evaluate_mcp_statement(
            "GRANT ALL ON *.* TO 'evil'@'%'",
            &DbEngineType::MySql,
            EnvLevel::Dev,
            false,
            &ro,
        );
        assert!(!grant_res.allowed);
        assert!(has_rule(&grant_res, "OPERATION_DCL_ADMIN_DENIED"));

        // Host must ALWAYS be normalized back to 127.0.0.1 and ports/limits clamped.
        let mut cfg = McpServerConfigDto {
            enabled: true,
            host: "0.0.0.0".to_string(),
            port: 80,
            require_auth_token: true,
            auth_token: String::new(),
            policy: McpPolicyConfigDto {
                max_query_rows: 999_999,
                query_timeout_sec: 1,
                ..Default::default()
            },
        };
        cfg.normalize();
        assert_eq!(cfg.host, "127.0.0.1");
        assert_eq!(cfg.port, 1024);
        assert_eq!(cfg.auth_token.len(), 64);
        assert_eq!(cfg.policy.max_query_rows, 5000);
        assert_eq!(cfg.policy.query_timeout_sec, 3);
    }

    #[test]
    fn test_16_cte_and_explain_analyze_mutation_blocked() {
        let policy = McpPolicyConfigDto::strict_readonly();
        let res = evaluate_mcp_statement(
            "EXPLAIN ANALYZE DELETE FROM users WHERE id = 1",
            &DbEngineType::PostgreSql,
            EnvLevel::Dev,
            false,
            &policy,
        );
        assert!(!res.allowed);
        assert!(has_rule(&res, "EXPLAIN_ANALYZE_MUTATION"));
        assert!(has_rule(&res, "OPERATION_DELETE_DENIED"));
    }

    #[test]
    fn test_17_config_disk_persistence_roundtrip() {
        let dir = std::env::temp_dir().join(format!("pacer_mcp_cfg_test_{}", Uuid::new_v4()));
        let mut cfg = McpServerConfigDto {
            enabled: true,
            port: 28111,
            ..Default::default()
        };
        cfg.policy.apply_preset("dev_safe_write").unwrap();
        cfg.policy.custom_blocked_patterns = vec!["INTO OUTFILE".to_string()];
        save_mcp_config(&dir, &cfg).expect("save config");

        let loaded = load_mcp_config(&dir);
        assert!(loaded.enabled);
        assert_eq!(loaded.host, "127.0.0.1");
        assert_eq!(loaded.port, 28111);
        assert_eq!(loaded.policy.preset, "dev_safe_write");
        assert!(loaded.policy.operations.allow_update);
        assert!(!loaded.auth_token.is_empty());
        assert_eq!(loaded.policy.custom_blocked_patterns, vec!["INTO OUTFILE"]);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
