use serde::{Deserialize, Serialize};

use pacer_core::{DbEngineType, EnvLevel};

use crate::classifier::classify_sql;
use crate::guard::enforce_select_limit;

/// Four-category SQL operation taxonomy for unified User & MCP Agent permission control.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Hash)]
pub enum ActionCategory {
    ReadSchema,
    WriteDml,
    DdlAlter,
    DangerousAdminBulk,
}

impl ActionCategory {
    pub fn as_index(self) -> usize {
        match self {
            Self::ReadSchema => 0,
            Self::WriteDml => 1,
            Self::DdlAlter => 2,
            Self::DangerousAdminBulk => 3,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::ReadSchema => "ReadSchema",
            Self::WriteDml => "WriteDml",
            Self::DdlAlter => "DdlAlter",
            Self::DangerousAdminBulk => "DangerousAdminBulk",
        }
    }
}

/// Action decision returned by the policy engine.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Hash)]
pub enum Decision {
    Allow,
    Ask,
    Deny,
}

impl Decision {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Allow => "Allow",
            Self::Ask => "Ask",
            Self::Deny => "Deny",
        }
    }
}

/// Originator of a database operation.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Hash)]
pub enum CallerType {
    User,
    McpAgent,
}

impl CallerType {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::User => "user",
            Self::McpAgent => "mcp_agent",
        }
    }
}

/// Per-connection security policy controlling User and MCP Agent rules across all four categories.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ConnectionPolicy {
    pub connection_id: String,
    pub env: String,
    pub readonly_default: bool,
    pub max_rows_agent: usize,
    pub timeout_ms_agent: u64,
    /// Ordered as `[ReadSchema, WriteDml, DdlAlter, DangerousAdminBulk]`.
    pub user_rules: [Decision; 4],
    /// Ordered as `[ReadSchema, WriteDml, DdlAlter, DangerousAdminBulk]`.
    pub agent_rules: [Decision; 4],
}

impl ConnectionPolicy {
    /// Builds the secure default policy matrix for the given connection & environment tier:
    /// - `ReadSchema`: DEV=Allow, TEST=Allow, PROD=Allow
    /// - `WriteDml`: DEV=Ask, TEST=Ask, PROD=Ask
    /// - `DdlAlter`: DEV=Ask, TEST=Ask, PROD=Deny
    /// - `DangerousAdminBulk`: DEV=Deny, TEST=Deny, PROD=Deny
    /// - `readonly_default = true`, `max_rows_agent = 500`, `timeout_ms_agent = 15_000`
    pub fn default_for_env(connection_id: impl Into<String>, env: impl Into<String>) -> Self {
        let env_str = env.into();
        let level = EnvLevel::from_str_loose(&env_str);
        let ddl_decision = match level {
            EnvLevel::Prod => Decision::Deny,
            _ => Decision::Ask,
        };
        let rules = [
            Decision::Allow,
            Decision::Ask,
            ddl_decision,
            Decision::Deny,
        ];
        Self {
            connection_id: connection_id.into(),
            env: level.as_str().to_string(),
            readonly_default: true,
            max_rows_agent: 500,
            timeout_ms_agent: 15_000,
            user_rules: rules,
            agent_rules: rules,
        }
    }

    /// Enforces hard security invariants (e.g., MCP Agent can NEVER silently `Allow`
    /// `DangerousAdminBulk` on `PROD`; agent limits clamped to safe bounds).
    pub fn sanitize(&mut self) {
        let level = EnvLevel::from_str_loose(&self.env);
        self.env = level.as_str().to_string();
        if self.max_rows_agent == 0 {
            self.max_rows_agent = 500;
        }
        self.max_rows_agent = self.max_rows_agent.clamp(1, 500);
        if self.timeout_ms_agent == 0 {
            self.timeout_ms_agent = 15_000;
        }
        self.timeout_ms_agent = self.timeout_ms_agent.clamp(1_000, 15_000);

        if level == EnvLevel::Prod && self.agent_rules[ActionCategory::DangerousAdminBulk.as_index()] == Decision::Allow {
            self.agent_rules[ActionCategory::DangerousAdminBulk.as_index()] = Decision::Deny;
        }
    }

    /// Returns a compact human-readable policy summary safe to expose to MCP `list_connections`.
    pub fn policy_summary(&self) -> String {
        format!(
            "env={}, readonly={}, agent=[R:{}, W:{}, DDL:{}, Admin:{}], max_rows={}, timeout_ms={}",
            self.env,
            self.readonly_default,
            self.agent_rules[0].as_str(),
            self.agent_rules[1].as_str(),
            self.agent_rules[2].as_str(),
            self.agent_rules[3].as_str(),
            self.max_rows_agent,
            self.timeout_ms_agent
        )
    }
}

/// Output of `SqlPolicyEngine::evaluate`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PolicyEvaluation {
    pub category: ActionCategory,
    pub decision: Decision,
    pub reason: String,
    pub normalized_sql: Option<String>,
    pub rewritten_limit: Option<usize>,
}

/// Core four-category SQL policy evaluation contract shared by UI execution and MCP Server.
pub trait SqlPolicyEngine: Send + Sync {
    fn evaluate(
        &self,
        dialect: &str,
        sql: &str,
        caller: CallerType,
        policy: &ConnectionPolicy,
    ) -> PolicyEvaluation;
}

/// Default AST-backed four-category SQL policy engine.
#[derive(Debug, Default, Clone, Copy)]
pub struct DefaultSqlPolicyEngine;

impl SqlPolicyEngine for DefaultSqlPolicyEngine {
    fn evaluate(
        &self,
        dialect: &str,
        sql: &str,
        caller: CallerType,
        policy: &ConnectionPolicy,
    ) -> PolicyEvaluation {
        let mut effective_policy = policy.clone();
        effective_policy.sanitize();
        let env_level = EnvLevel::from_str_loose(&effective_policy.env);

        let classification = classify_sql(dialect, sql);

        // Fail-Closed rule for unparseable / dialect-proprietary SQL:
        // McpAgent -> Deny unconditionally; User -> Ask with red warning.
        if classification.parse_failed {
            let decision = match caller {
                CallerType::McpAgent => Decision::Deny,
                CallerType::User => Decision::Ask,
            };
            return PolicyEvaluation {
                category: classification.category,
                decision,
                reason: classification.reason,
                normalized_sql: None,
                rewritten_limit: None,
            };
        }

        let idx = classification.category.as_index();
        let mut decision = match caller {
            CallerType::User => effective_policy.user_rules[idx],
            CallerType::McpAgent => effective_policy.agent_rules[idx],
        };
        let mut reason = classification.reason;

        // Hard invariant: McpAgent can NEVER silently Allow DangerousAdminBulk on PROD.
        if caller == CallerType::McpAgent
            && env_level == EnvLevel::Prod
            && classification.category == ActionCategory::DangerousAdminBulk
            && decision == Decision::Allow
        {
            decision = Decision::Deny;
            reason = format!("{reason}（安全硬约束：禁止 MCP Agent 在 PROD 环境静默放行高危管理/批量操作）");
        }

        // Default read-only connection protection: blocks non-ReadSchema mutations unless readonly_default is off.
        if effective_policy.readonly_default && classification.category != ActionCategory::ReadSchema
        {
            match caller {
                CallerType::McpAgent => {
                    decision = Decision::Deny;
                    reason = format!("{reason}（当前连接启用了默认只读保护 readonly_default=true）");
                }
                CallerType::User if decision == Decision::Allow => {
                    decision = Decision::Ask;
                    reason = format!("{reason}（当前连接处于只读保护模式，需二次确认）");
                }
                CallerType::User => {}
            }
        }

        // For PROD DDL/Alter with Deny, add governance workflow guidance.
        if env_level == EnvLevel::Prod
            && classification.category == ActionCategory::DdlAlter
            && decision == Decision::Deny
        {
            reason = format!("{reason}（PROD 环境默认拦截结构变更，请转入 Web 治理工单流程）");
        }

        let mut normalized_sql = classification.normalized_sql;
        let mut rewritten_limit = None;

        // Automatic LIMIT injection / clamping for ReadSchema queries issued by McpAgent.
        if caller == CallerType::McpAgent
            && classification.category == ActionCategory::ReadSchema
            && decision != Decision::Deny
        {
            if let Some(ref stmt) = classification.parsed_statement {
                if let Some((rewritten, lim)) =
                    enforce_select_limit(stmt, dialect, effective_policy.max_rows_agent)
                {
                    normalized_sql = Some(rewritten);
                    rewritten_limit = Some(lim);
                }
            }
        }

        PolicyEvaluation {
            category: classification.category,
            decision,
            reason,
            normalized_sql,
            rewritten_limit,
        }
    }
}

/// Returns the dialect-native read-only session initialization SQL statement
/// executed automatically when `readonly_default = true`.
pub fn readonly_session_init_sql(dialect: &str) -> Option<&'static str> {
    let engine = DbEngineType::from_str_loose(dialect);
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => Some("SET SESSION TRANSACTION READ ONLY"),
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            Some("SET default_transaction_read_only = on")
        }
        DbEngineType::Sqlite => Some("PRAGMA query_only = ON"),
        _ => None,
    }
}

/// Returns dialect-native statement timeout SQL for uniform execution timeout governance.
pub fn session_timeout_sql(dialect: &str, timeout_ms: u64) -> Option<String> {
    let clamped = timeout_ms.clamp(1_000, 600_000);
    let engine = DbEngineType::from_str_loose(dialect);
    match engine {
        DbEngineType::MySql | DbEngineType::TiDb => {
            Some(format!("SET SESSION MAX_EXECUTION_TIME = {clamped}"))
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            Some(format!("SET statement_timeout = '{clamped}ms'"))
        }
        DbEngineType::SqlServer => Some(format!("SET LOCK_TIMEOUT {clamped}")),
        _ => None,
    }
}

/// Local column-level dynamic masking aligned with backend governance masking semantics
/// (phone numbers, email addresses, ID card numbers, bank cards).
/// Returns `Some(masked)` when masking was applied, or `None` when value is untouched.
pub fn mask_sensitive_column_value(column_name: &str, raw: &str) -> Option<String> {
    let col = column_name.trim().to_ascii_lowercase();
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }

    let is_phone_col = col.contains("phone")
        || col.contains("mobile")
        || col.contains("tel")
        || col.contains("shouji");
    if is_phone_col {
        let chars: Vec<char> = trimmed.chars().collect();
        if chars.len() >= 7 {
            let head: String = chars[..3].iter().collect();
            let tail: String = chars[chars.len() - 4..].iter().collect();
            return Some(format!("{head}****{tail}"));
        }
    }

    let is_email_col = col.contains("email") || col.contains("mail");
    if is_email_col || (trimmed.contains('@') && trimmed.contains('.') && col.contains("contact")) {
        if let Some((local, domain)) = trimmed.split_once('@') {
            let local_chars: Vec<char> = local.chars().collect();
            let prefix: String = local_chars.iter().take(2).collect();
            return Some(format!("{prefix}***@{domain}"));
        }
    }

    let is_id_card_col = col.contains("id_card")
        || col.contains("idcard")
        || col.contains("identity")
        || col.contains("cert_no")
        || col.contains("ssn")
        || col.contains("passport");
    if is_id_card_col {
        let chars: Vec<char> = trimmed.chars().collect();
        if chars.len() >= 10 {
            let head: String = chars[..4].iter().collect();
            let tail: String = chars[chars.len() - 4..].iter().collect();
            return Some(format!("{head}**********{tail}"));
        }
    }

    let is_bank_col = col.contains("bank_card")
        || col.contains("card_no")
        || col.contains("credit_card")
        || col.contains("iban");
    if is_bank_col {
        let chars: Vec<char> = trimmed.chars().collect();
        if chars.len() >= 12 {
            let head: String = chars[..4].iter().collect();
            let tail: String = chars[chars.len() - 4..].iter().collect();
            return Some(format!("{head}********{tail}"));
        }
    }

    None
}
