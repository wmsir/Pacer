use std::sync::Arc;
use std::time::Instant;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use pacer_io::IoFormat;
use pacer_security::{OutputRedactor, Redactor};
use pacer_sql_ast::{
    ActionCategory, CallerType, ConnectionPolicy, Decision, DefaultSqlPolicyEngine,
    PolicyEvaluation, SqlPolicyEngine,
};

use crate::sanitizer::McpColumnInfo;

pub const MCP_MAX_SELECT_ROWS: usize = 500;
pub const MCP_MAX_TIMEOUT_MS: u64 = 15_000;
pub const MCP_MAX_SAMPLE_ROWS: usize = 50;
pub const MCP_DEFAULT_SAMPLE_ROWS: usize = 10;

/// Safe connection summary exposed to MCP callers (NEVER contains passwords, keys, or raw URLs).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SafeConnectionInfo {
    pub connection_id: String,
    pub name: String,
    pub dialect: String,
    pub env: String,
    pub readonly_mode: bool,
    pub policy_summary: String,
}

/// Raw tabular result returned by the host database backend before MCP isolation wrapping.
#[derive(Debug, Clone)]
pub struct RawQueryOutput {
    pub columns: Vec<McpColumnInfo>,
    pub rows: Vec<Vec<Value>>,
    pub rows_truncated: bool,
    pub affected_rows: Option<u64>,
}

/// Metadata returned after launching a sandboxed export via MCP `trigger_export`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SandboxedExportOutcome {
    pub job_id: String,
    pub format: IoFormat,
    pub relative_file_name: String,
    pub rows_exported: usize,
    pub bytes_written: u64,
    pub status: String,
}

/// Payload delivered to the desktop approval modal when an MCP action triggers `Decision::Ask`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct McpApprovalRequest {
    pub approval_id: String,
    pub caller_type: CallerType,
    pub caller_id: String,
    pub connection_id: String,
    pub connection_name: String,
    pub env: String,
    pub dialect: String,
    pub action_category: ActionCategory,
    pub reason: String,
    pub sql_redacted: String,
    pub estimated_rows: Option<u64>,
    pub timeout_sec: u64,
}

/// Resolution returned by the approval coordinator.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpApprovalOutcome {
    ApprovedOnce,
    Rejected,
    Timeout,
}

impl McpApprovalOutcome {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::ApprovedOnce => "approved_once",
            Self::Rejected => "rejected",
            Self::Timeout => "timeout",
        }
    }
}

/// Audit entry emitted for every MCP query/export/policy evaluation.
#[derive(Debug, Clone)]
pub struct McpAuditRecord {
    pub connection_id: String,
    pub connection_name: String,
    pub env: String,
    pub dialect: String,
    pub caller_id: String,
    pub sql_redacted: String,
    pub action_category: ActionCategory,
    pub policy_decision: Decision,
    pub approval_result: Option<String>,
    pub duration_ms: u64,
    pub row_count: Option<i64>,
    pub status: String,
    pub error_redacted: Option<String>,
}

/// Host bridge implemented by `pacer-runtime::AppState` (and mock hosts in unit tests).
#[async_trait]
pub trait McpHost: Send + Sync {
    async fn list_safe_connections(&self, env_filter: Option<&str>) -> Vec<SafeConnectionInfo>;

    async fn get_connection_info(&self, connection_id: &str) -> Result<SafeConnectionInfo, String>;

    async fn get_connection_policy(&self, connection_id: &str) -> Result<ConnectionPolicy, String>;

    async fn inspect_schema(
        &self,
        connection_id: &str,
        database: Option<&str>,
        table: Option<&str>,
        include_indexes: bool,
    ) -> Result<Value, String>;

    async fn list_table_whitelist(
        &self,
        connection_id: &str,
        database: Option<&str>,
    ) -> Result<Vec<String>, String>;

    async fn execute_sql_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
        max_rows: usize,
        timeout_ms: u64,
    ) -> Result<RawQueryOutput, String>;

    async fn explain_sql_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
    ) -> Result<RawQueryOutput, String>;

    async fn trigger_sandboxed_export(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
        format: IoFormat,
    ) -> Result<SandboxedExportOutcome, String>;

    async fn request_approval(&self, req: McpApprovalRequest) -> McpApprovalOutcome;

    async fn record_audit(&self, record: McpAuditRecord);

    /// Best-effort database-level cancellation invoked when a client sends `notifications/cancelled`
    /// or terminates an active Streamable HTTP session via `DELETE /mcp`.
    async fn cancel_request(&self, _caller_id: &str, _request_id: &str) {}

    fn redactor(&self) -> Arc<Redactor>;
}

/// Outcome of policy evaluation + optional interactive human approval.
#[derive(Debug, Clone)]
pub struct PolicyGateOutcome {
    pub evaluation: PolicyEvaluation,
    pub approved: bool,
    pub approval_result: Option<String>,
    pub effective_sql: String,
    pub effective_max_rows: usize,
    pub effective_timeout_ms: u64,
    pub caller_policy_label: String,
}

/// Evaluates an MCP SQL statement against `pacer-sql-ast`, clamps limits/timeouts,
/// and suspends on the host approval channel whenever `Decision::Ask` is returned.
#[allow(clippy::too_many_arguments)]
pub async fn evaluate_and_gate_sql(
    host: &dyn McpHost,
    conn: &SafeConnectionInfo,
    policy: &ConnectionPolicy,
    caller_id: &str,
    sql: &str,
    requested_max_rows: Option<usize>,
    requested_timeout_ms: Option<u64>,
    force_ask_for_export: bool,
) -> PolicyGateOutcome {
    let started = Instant::now();
    let engine = DefaultSqlPolicyEngine;
    let redactor = host.redactor();

    let mut eff_policy = policy.clone();
    eff_policy.sanitize();
    let max_rows = requested_max_rows
        .unwrap_or(eff_policy.max_rows_agent)
        .clamp(1, MCP_MAX_SELECT_ROWS.min(eff_policy.max_rows_agent));
    let timeout_ms = requested_timeout_ms
        .unwrap_or(eff_policy.timeout_ms_agent)
        .clamp(1_000, MCP_MAX_TIMEOUT_MS.min(eff_policy.timeout_ms_agent));
    eff_policy.max_rows_agent = max_rows;
    eff_policy.timeout_ms_agent = timeout_ms;

    let mut eval = engine.evaluate(&conn.dialect, sql, CallerType::McpAgent, &eff_policy);
    if force_ask_for_export && eval.decision == Decision::Allow {
        eval.decision = Decision::Ask;
        eval.reason = format!("{}（数据导出触发人工审批确认）", eval.reason);
    }

    let sql_redacted = redactor.redact_text(sql);
    let effective_sql = eval
        .normalized_sql
        .clone()
        .unwrap_or_else(|| sql.to_string());

    let caller_policy_label = if eff_policy.readonly_default {
        "allow_read_only".to_string()
    } else {
        format!(
            "agent_{}_{}",
            conn.env.to_ascii_lowercase(),
            eval.category.as_str().to_ascii_lowercase()
        )
    };

    match eval.decision {
        Decision::Allow => PolicyGateOutcome {
            evaluation: eval,
            approved: true,
            approval_result: None,
            effective_sql,
            effective_max_rows: max_rows,
            effective_timeout_ms: timeout_ms,
            caller_policy_label,
        },
        Decision::Deny => {
            host.record_audit(McpAuditRecord {
                connection_id: conn.connection_id.clone(),
                connection_name: conn.name.clone(),
                env: conn.env.clone(),
                dialect: conn.dialect.clone(),
                caller_id: caller_id.to_string(),
                sql_redacted,
                action_category: eval.category,
                policy_decision: Decision::Deny,
                approval_result: None,
                duration_ms: started.elapsed().as_millis() as u64,
                row_count: None,
                status: "denied".to_string(),
                error_redacted: Some(eval.reason.clone()),
            })
            .await;
            PolicyGateOutcome {
                evaluation: eval,
                approved: false,
                approval_result: None,
                effective_sql,
                effective_max_rows: max_rows,
                effective_timeout_ms: timeout_ms,
                caller_policy_label,
            }
        }
        Decision::Ask => {
            let approval_req = McpApprovalRequest {
                approval_id: uuid::Uuid::new_v4().to_string(),
                caller_type: CallerType::McpAgent,
                caller_id: caller_id.to_string(),
                connection_id: conn.connection_id.clone(),
                connection_name: conn.name.clone(),
                env: conn.env.clone(),
                dialect: conn.dialect.clone(),
                action_category: eval.category,
                reason: eval.reason.clone(),
                sql_redacted: sql_redacted.clone(),
                estimated_rows: None,
                timeout_sec: 120,
            };
            let outcome = host.request_approval(approval_req).await;
            let approved = outcome == McpApprovalOutcome::ApprovedOnce;
            let approval_str = Some(outcome.as_str().to_string());
            if !approved {
                let deny_reason = match outcome {
                    McpApprovalOutcome::Timeout => {
                        format!("审批等待超时（120s），已自动拒绝执行: {}", eval.reason)
                    }
                    McpApprovalOutcome::Rejected => {
                        format!("用户已在审批弹窗中拒绝该操作: {}", eval.reason)
                    }
                    McpApprovalOutcome::ApprovedOnce => String::new(),
                };
                host.record_audit(McpAuditRecord {
                    connection_id: conn.connection_id.clone(),
                    connection_name: conn.name.clone(),
                    env: conn.env.clone(),
                    dialect: conn.dialect.clone(),
                    caller_id: caller_id.to_string(),
                    sql_redacted,
                    action_category: eval.category,
                    policy_decision: Decision::Ask,
                    approval_result: approval_str.clone(),
                    duration_ms: started.elapsed().as_millis() as u64,
                    row_count: None,
                    status: "denied".to_string(),
                    error_redacted: Some(deny_reason.clone()),
                })
                .await;
                eval.reason = deny_reason;
            }
            PolicyGateOutcome {
                evaluation: eval,
                approved,
                approval_result: approval_str,
                effective_sql,
                effective_max_rows: max_rows,
                effective_timeout_ms: timeout_ms,
                caller_policy_label,
            }
        }
    }
}
