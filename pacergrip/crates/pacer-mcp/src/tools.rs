use std::time::Instant;

use schemars::{schema_for, JsonSchema};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use pacer_core::DbEngineType;
use pacer_io::IoFormat;
use pacer_security::OutputRedactor;
use pacer_sql_ast::{
    classify_sql, quote_safe_table_ref, ActionCategory, Decision,
};

use crate::policy_bridge::{
    evaluate_and_gate_sql, McpAuditRecord, McpHost, MCP_DEFAULT_SAMPLE_ROWS, MCP_MAX_SAMPLE_ROWS,
};
use crate::sanitizer::{
    build_isolated_query_response, redact_error_message, wrap_isolated_payload,
};

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct ListConnectionsInput {
    /// 可选环境过滤：DEV / TEST / PROD
    #[serde(default, alias = "env")]
    pub env_filter: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct InspectSchemaInput {
    /// 目标数据源连接 ID（来自 list_connections）
    #[serde(alias = "connectionId")]
    pub connection_id: String,
    /// 可选数据库或 Schema 名称
    #[serde(default)]
    pub database: Option<String>,
    /// 可选表名（提供时返回列类型、可空性、主键、外键、索引及注释）
    #[serde(default)]
    pub table: Option<String>,
    /// 是否返回索引详情（默认 true）
    #[serde(default = "default_true", alias = "includeIndexes")]
    pub include_indexes: bool,
}

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct SampleRowsInput {
    /// 目标数据源连接 ID
    #[serde(alias = "connectionId")]
    pub connection_id: String,
    /// 目标表名（必须存在于当前库元数据白名单内）
    pub table: String,
    /// 可选数据库或 Schema 名称
    #[serde(default)]
    pub database: Option<String>,
    /// 采样行数上限（默认 10，严格钳制 <= 50）
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct ExplainQueryInput {
    /// 目标数据源连接 ID
    #[serde(alias = "connectionId")]
    pub connection_id: String,
    /// 单条只读 SQL 查询语句
    pub sql: String,
    /// 可选数据库或 Schema 名称
    #[serde(default)]
    pub database: Option<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct ExecuteQueryInput {
    /// 目标数据源连接 ID
    #[serde(alias = "connectionId")]
    pub connection_id: String,
    /// 待执行的单条 SQL 语句
    pub sql: String,
    /// 可选数据库或 Schema 名称
    #[serde(default)]
    pub database: Option<String>,
    /// 最大返回行数（SELECT 默认钳制 <= 500）
    #[serde(default, alias = "limit")]
    pub max_rows: Option<usize>,
    /// 超时毫秒数（默认钳制 <= 15000）
    #[serde(default)]
    pub timeout_ms: Option<u64>,
}

#[derive(Debug, Clone, Deserialize, Serialize, JsonSchema)]
#[schemars(deny_unknown_fields)]
pub struct TriggerExportInput {
    /// 目标数据源连接 ID
    #[serde(alias = "connectionId")]
    pub connection_id: String,
    /// 导出数据源 SQL（仅允许单条只读查询）
    pub sql: String,
    /// 导出格式：csv | xlsx | json | parquet（仅输出至用户预设沙箱目录）
    pub format: String,
    /// 可选数据库或 Schema 名称
    #[serde(default)]
    pub database: Option<String>,
}

fn default_true() -> bool {
    true
}

/// Returns all 6 MCP tool descriptors with strict `schemars`-generated JSON Schemas.
pub fn mcp_tool_definitions() -> Vec<Value> {
    vec![
        tool_spec(
            "list_connections",
            "列出当前授权访问的数据库连接清单（仅返回 connection_id、name、dialect、env、readonly_mode、policy_summary，绝不返回密码或私钥）。",
            serde_json::to_value(schema_for!(ListConnectionsInput)).unwrap_or_else(|_| json!({})),
        ),
        tool_spec(
            "inspect_schema",
            "检查目标连接的库、表、列类型、可空性、主键、外键、索引及表/列注释，供精确拼装 SQL。",
            serde_json::to_value(schema_for!(InspectSchemaInput)).unwrap_or_else(|_| json!({})),
        ),
        tool_spec(
            "sample_rows",
            "安全采样表前 N 行数据（标识符强制白名单校验与方言转义，limit 钳制 <= 50，默认 10）。",
            serde_json::to_value(schema_for!(SampleRowsInput)).unwrap_or_else(|_| json!({})),
        ),
        tool_spec(
            "explain_query",
            "经 AST 校验为单条只读查询后执行方言对应的 EXPLAIN 执行计划分析。",
            serde_json::to_value(schema_for!(ExplainQueryInput)).unwrap_or_else(|_| json!({})),
        ),
        tool_spec(
            "execute_query",
            "经四类 AST 权限引擎评估执行单条 SQL（SELECT 强制 max_rows <= 500、timeout_ms <= 15000；非 Allow 触发审批或拒绝）。",
            serde_json::to_value(schema_for!(ExecuteQueryInput)).unwrap_or_else(|_| json!({})),
        ),
        tool_spec(
            "trigger_export",
            "将只读查询结果流式导出至用户预设沙箱目录（csv / xlsx / json / parquet），禁止指定任意系统路径。",
            serde_json::to_value(schema_for!(TriggerExportInput)).unwrap_or_else(|_| json!({})),
        ),
    ]
}

fn tool_spec(name: &str, description: &str, input_schema: Value) -> Value {
    json!({
        "name": name,
        "description": description,
        "inputSchema": input_schema
    })
}

fn tool_ok(payload: Value) -> Value {
    let text = serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string());
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": false
    })
}

fn tool_err(payload: Value) -> Value {
    let text = serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string());
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": true
    })
}

/// Dispatches an MCP `tools/call` invocation with strict schema parsing, four-category policy checks,
/// outbound secret redaction, and anti-prompt-injection isolation wrapping.
pub async fn dispatch_tool_call(
    host: &dyn McpHost,
    caller_id: &str,
    tool_name: &str,
    arguments: Value,
) -> Value {
    let started = Instant::now();
    let redactor = host.redactor();

    match tool_name {
        "list_connections" => {
            let input: ListConnectionsInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            let list = host
                .list_safe_connections(input.env_filter.as_deref())
                .await;
            let payload = wrap_isolated_payload(
                "allow_read_only",
                json!({
                    "total": list.len(),
                    "connections": list
                }),
                started.elapsed().as_millis() as u64,
                &redactor,
            );
            tool_ok(payload)
        }
        "inspect_schema" => {
            let input: InspectSchemaInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            match host
                .inspect_schema(
                    &input.connection_id,
                    input.database.as_deref(),
                    input.table.as_deref(),
                    input.include_indexes,
                )
                .await
            {
                Ok(data) => tool_ok(wrap_isolated_payload(
                    "allow_read_only",
                    data,
                    started.elapsed().as_millis() as u64,
                    &redactor,
                )),
                Err(err) => tool_err(json!({
                    "error": redact_error_message(&err, &redactor)
                })),
            }
        }
        "sample_rows" => {
            let input: SampleRowsInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            let conn = match host.get_connection_info(&input.connection_id).await {
                Ok(c) => c,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };
            let whitelist = match host
                .list_table_whitelist(&input.connection_id, input.database.as_deref())
                .await
            {
                Ok(wl) => wl,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };
            let safe_table = match quote_safe_table_ref(
                &conn.dialect,
                input.database.as_deref(),
                &input.table,
                Some(&whitelist),
            ) {
                Ok(q) => q,
                Err(err) => {
                    let msg = err.to_string();
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id.clone(),
                        connection_name: conn.name.clone(),
                        env: conn.env.clone(),
                        dialect: conn.dialect.clone(),
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&format!("sample_rows({})", input.table)),
                        action_category: ActionCategory::DangerousAdminBulk,
                        policy_decision: Decision::Deny,
                        approval_result: None,
                        duration_ms: started.elapsed().as_millis() as u64,
                        row_count: None,
                        status: "denied".to_string(),
                        error_redacted: Some(msg.clone()),
                    })
                    .await;
                    return tool_err(json!({ "blocked": true, "error": msg }));
                }
            };
            let limit = input
                .limit
                .unwrap_or(MCP_DEFAULT_SAMPLE_ROWS)
                .clamp(1, MCP_MAX_SAMPLE_ROWS);
            let engine = DbEngineType::from_str_loose(&conn.dialect);
            let sql = match engine {
                DbEngineType::SqlServer => format!("SELECT TOP ({limit}) * FROM {safe_table}"),
                _ => format!("SELECT * FROM {safe_table} LIMIT {limit}"),
            };

            match host
                .execute_sql_for_mcp(
                    &input.connection_id,
                    input.database.as_deref(),
                    &sql,
                    limit,
                    15_000,
                )
                .await
            {
                Ok(raw) => {
                    let duration_ms = started.elapsed().as_millis() as u64;
                    let row_count = raw.rows.len() as i64;
                    let isolated = build_isolated_query_response(
                        "allow_read_only",
                        raw.columns,
                        raw.rows,
                        raw.rows_truncated,
                        duration_ms,
                        &redactor,
                    );
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&sql),
                        action_category: ActionCategory::ReadSchema,
                        policy_decision: Decision::Allow,
                        approval_result: None,
                        duration_ms,
                        row_count: Some(row_count),
                        status: "ok".to_string(),
                        error_redacted: None,
                    })
                    .await;
                    tool_ok(serde_json::to_value(isolated).unwrap_or_else(|_| json!({})))
                }
                Err(err) => {
                    let safe_err = redact_error_message(&err, &redactor);
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&sql),
                        action_category: ActionCategory::ReadSchema,
                        policy_decision: Decision::Allow,
                        approval_result: None,
                        duration_ms: started.elapsed().as_millis() as u64,
                        row_count: None,
                        status: "error".to_string(),
                        error_redacted: Some(safe_err.clone()),
                    })
                    .await;
                    tool_err(json!({ "error": safe_err }))
                }
            }
        }
        "explain_query" => {
            let input: ExplainQueryInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            let conn = match host.get_connection_info(&input.connection_id).await {
                Ok(c) => c,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };
            let cls = classify_sql(&conn.dialect, &input.sql);
            if cls.parse_failed || cls.category != ActionCategory::ReadSchema {
                let msg = format!(
                    "explain_query 仅允许单条只读查询（当前归类: {}）: {}",
                    cls.category.as_str(),
                    cls.reason
                );
                host.record_audit(McpAuditRecord {
                    connection_id: conn.connection_id,
                    connection_name: conn.name,
                    env: conn.env,
                    dialect: conn.dialect,
                    caller_id: caller_id.to_string(),
                    sql_redacted: redactor.redact_text(&input.sql),
                    action_category: cls.category,
                    policy_decision: Decision::Deny,
                    approval_result: None,
                    duration_ms: started.elapsed().as_millis() as u64,
                    row_count: None,
                    status: "denied".to_string(),
                    error_redacted: Some(msg.clone()),
                })
                .await;
                return tool_err(json!({ "blocked": true, "error": msg }));
            }
            match host
                .explain_sql_for_mcp(
                    &input.connection_id,
                    input.database.as_deref(),
                    &input.sql,
                )
                .await
            {
                Ok(raw) => {
                    let duration_ms = started.elapsed().as_millis() as u64;
                    let row_count = raw.rows.len() as i64;
                    let isolated = build_isolated_query_response(
                        "allow_read_only",
                        raw.columns,
                        raw.rows,
                        raw.rows_truncated,
                        duration_ms,
                        &redactor,
                    );
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&input.sql),
                        action_category: ActionCategory::ReadSchema,
                        policy_decision: Decision::Allow,
                        approval_result: None,
                        duration_ms,
                        row_count: Some(row_count),
                        status: "ok".to_string(),
                        error_redacted: None,
                    })
                    .await;
                    tool_ok(serde_json::to_value(isolated).unwrap_or_else(|_| json!({})))
                }
                Err(err) => {
                    let safe_err = redact_error_message(&err, &redactor);
                    tool_err(json!({ "error": safe_err }))
                }
            }
        }
        "execute_query" => {
            let input: ExecuteQueryInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            let conn = match host.get_connection_info(&input.connection_id).await {
                Ok(c) => c,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };
            let policy = match host.get_connection_policy(&input.connection_id).await {
                Ok(p) => p,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };

            let gate = evaluate_and_gate_sql(
                host,
                &conn,
                &policy,
                caller_id,
                &input.sql,
                input.max_rows,
                input.timeout_ms,
                false,
            )
            .await;

            if !gate.approved {
                return tool_err(json!({
                    "blocked": true,
                    "category": gate.evaluation.category.as_str(),
                    "decision": gate.evaluation.decision.as_str(),
                    "approval_result": gate.approval_result,
                    "reason": gate.evaluation.reason
                }));
            }

            match host
                .execute_sql_for_mcp(
                    &input.connection_id,
                    input.database.as_deref(),
                    &gate.effective_sql,
                    gate.effective_max_rows,
                    gate.effective_timeout_ms,
                )
                .await
            {
                Ok(raw) => {
                    let duration_ms = started.elapsed().as_millis() as u64;
                    let row_count = raw
                        .affected_rows
                        .map(|n| n as i64)
                        .unwrap_or(raw.rows.len() as i64);
                    let isolated = build_isolated_query_response(
                        gate.caller_policy_label,
                        raw.columns,
                        raw.rows,
                        raw.rows_truncated || gate.evaluation.rewritten_limit.is_some(),
                        duration_ms,
                        &redactor,
                    );
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&gate.effective_sql),
                        action_category: gate.evaluation.category,
                        policy_decision: gate.evaluation.decision,
                        approval_result: gate.approval_result,
                        duration_ms,
                        row_count: Some(row_count),
                        status: "ok".to_string(),
                        error_redacted: None,
                    })
                    .await;
                    tool_ok(serde_json::to_value(isolated).unwrap_or_else(|_| json!({})))
                }
                Err(err) => {
                    let safe_err = redact_error_message(&err, &redactor);
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&gate.effective_sql),
                        action_category: gate.evaluation.category,
                        policy_decision: gate.evaluation.decision,
                        approval_result: gate.approval_result,
                        duration_ms: started.elapsed().as_millis() as u64,
                        row_count: None,
                        status: "error".to_string(),
                        error_redacted: Some(safe_err.clone()),
                    })
                    .await;
                    tool_err(json!({ "error": safe_err }))
                }
            }
        }
        "trigger_export" => {
            let input: TriggerExportInput = match serde_json::from_value(arguments) {
                Ok(v) => v,
                Err(e) => {
                    return tool_err(json!({ "error": format!("参数校验失败: {e}") }));
                }
            };
            let format = match input.format.trim().to_ascii_lowercase().as_str() {
                "csv" => IoFormat::Csv,
                "xlsx" => IoFormat::Xlsx,
                "json" => IoFormat::Json,
                "parquet" => IoFormat::Parquet,
                other => {
                    return tool_err(json!({
                        "error": format!("不支持的导出格式: {other}（可选: csv / xlsx / json / parquet）")
                    }));
                }
            };
            let conn = match host.get_connection_info(&input.connection_id).await {
                Ok(c) => c,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };
            let policy = match host.get_connection_policy(&input.connection_id).await {
                Ok(p) => p,
                Err(err) => {
                    return tool_err(json!({ "error": redact_error_message(&err, &redactor) }));
                }
            };

            let cls = classify_sql(&conn.dialect, &input.sql);
            if cls.parse_failed || cls.category != ActionCategory::ReadSchema {
                return tool_err(json!({
                    "blocked": true,
                    "error": format!("trigger_export 仅支持单条只读查询: {}", cls.reason)
                }));
            }

            let gate = evaluate_and_gate_sql(
                host,
                &conn,
                &policy,
                caller_id,
                &input.sql,
                None,
                None,
                true,
            )
            .await;

            if !gate.approved {
                return tool_err(json!({
                    "blocked": true,
                    "decision": gate.evaluation.decision.as_str(),
                    "approval_result": gate.approval_result,
                    "reason": gate.evaluation.reason
                }));
            }

            match host
                .trigger_sandboxed_export(
                    &input.connection_id,
                    input.database.as_deref(),
                    &input.sql,
                    format,
                )
                .await
            {
                Ok(outcome) => {
                    let duration_ms = started.elapsed().as_millis() as u64;
                    host.record_audit(McpAuditRecord {
                        connection_id: conn.connection_id,
                        connection_name: conn.name,
                        env: conn.env,
                        dialect: conn.dialect,
                        caller_id: caller_id.to_string(),
                        sql_redacted: redactor.redact_text(&input.sql),
                        action_category: ActionCategory::ReadSchema,
                        policy_decision: gate.evaluation.decision,
                        approval_result: gate.approval_result,
                        duration_ms,
                        row_count: Some(outcome.rows_exported as i64),
                        status: "ok".to_string(),
                        error_redacted: None,
                    })
                    .await;
                    tool_ok(wrap_isolated_payload(
                        "sandboxed_export",
                        serde_json::to_value(outcome).unwrap_or_else(|_| json!({})),
                        duration_ms,
                        &redactor,
                    ))
                }
                Err(err) => tool_err(json!({
                    "error": redact_error_message(&err, &redactor)
                })),
            }
        }
        other => tool_err(json!({ "error": format!("未知 MCP 工具: {other}") })),
    }
}
