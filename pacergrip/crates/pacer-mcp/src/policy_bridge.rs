use std::collections::{BTreeMap, BTreeSet};
use std::sync::Arc;
use std::time::Instant;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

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

    /// Runs structured visual execution plan analysis (bottleneck node, estimated/actual row skew,
    /// and plan warnings). Default implementation falls back safely to `explain_sql_for_mcp`.
    async fn explain_visual_plan_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
        analyze: bool,
    ) -> Result<Value, String> {
        let conn = self.get_connection_info(connection_id).await?;
        if analyze && conn.env.eq_ignore_ascii_case("PROD") {
            return Err(
                "安全保护：生产环境 (PROD) 禁止执行实际执行计划分析 (EXPLAIN ANALYZE)，请关闭 analyze 后重试。"
                    .to_string(),
            );
        }
        let raw = self.explain_sql_for_mcp(connection_id, database, sql).await?;
        let mut nodes = Vec::with_capacity(raw.rows.len());
        let mut summary_warnings = Vec::new();
        for (idx, row) in raw.rows.iter().enumerate() {
            let mut attrs = serde_json::Map::new();
            for (c_idx, col) in raw.columns.iter().enumerate() {
                if let Some(v) = row.get(c_idx) {
                    attrs.insert(col.name.clone(), v.clone());
                }
            }
            let detail = row
                .iter()
                .filter_map(|v| match v {
                    Value::Null => None,
                    Value::String(s) => Some(s.clone()),
                    other => Some(other.to_string()),
                })
                .collect::<Vec<_>>()
                .join(" | ");
            let upper = detail.to_ascii_uppercase();
            let mut warnings = Vec::new();
            if upper.contains("SEQ SCAN")
                || upper.contains("FULL TABLE SCAN")
                || upper.contains("SCAN TABLE")
                || upper.contains("ALL |")
            {
                let msg = "检测到全表扫描，建议结合过滤条件评估索引覆盖".to_string();
                warnings.push(msg.clone());
                summary_warnings.push(msg);
            }
            if upper.contains("FILESORT") || upper.contains("USING TEMPORARY") {
                let msg = "检测到临时排序或临时表开销".to_string();
                warnings.push(msg.clone());
                summary_warnings.push(msg);
            }
            let est_rows = attrs
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("rows") || k.eq_ignore_ascii_case("est_rows"))
                .and_then(|(_, v)| v.as_f64().or_else(|| v.as_str().and_then(|s| s.parse().ok())))
                .unwrap_or(0.0);
            nodes.push(json!({
                "id": format!("n{idx}"),
                "parentId": if idx == 0 { Value::Null } else { json!(format!("n{}", idx - 1)) },
                "operation": detail.chars().take(120).collect::<String>(),
                "objectName": Value::Null,
                "indexName": Value::Null,
                "totalCost": 0.0,
                "selfCost": 0.0,
                "costPct": if raw.rows.is_empty() { 0.0 } else { ((100.0 / raw.rows.len() as f64) * 100.0).round() / 100.0 },
                "actualTimeMs": Value::Null,
                "estRows": est_rows,
                "actualRows": Value::Null,
                "rowSkewRatio": Value::Null,
                "warnings": warnings,
                "filter": if detail.is_empty() { Value::Null } else { json!(detail) },
                "rawAttributes": attrs
            }));
        }
        let bottleneck_id = nodes.first().and_then(|n| n.get("id").cloned());
        Ok(json!({
            "dialect": conn.dialect,
            "totalCost": 0.0,
            "totalTimeMs": Value::Null,
            "nodes": nodes,
            "bottleneckNodeId": bottleneck_id,
            "summaryWarnings": summary_warnings,
            "rawFormat": "tabular"
        }))
    }

    /// Generates read-only index recommendations for a SQL query.
    /// Default implementation inspects referenced table schemas without executing writes.
    async fn advise_sql_indexes_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
    ) -> Result<Value, String> {
        let conn = self.get_connection_info(connection_id).await?;
        let tables = self
            .list_table_whitelist(connection_id, database)
            .await
            .unwrap_or_default();
        let sql_low = sql.to_ascii_lowercase();
        let analyzed_tables: Vec<String> = tables
            .into_iter()
            .filter(|t| contains_identifier_ci(&sql_low, &t.to_ascii_lowercase()))
            .take(8)
            .collect();

        let mut items = Vec::new();
        for tbl in &analyzed_tables {
            if let Ok(schema) = self
                .inspect_schema(connection_id, database, Some(tbl), true)
                .await
            {
                let cols = extract_schema_columns(&schema);
                let where_pos = sql_low.find("where");
                let after_where = where_pos.map(|p| &sql_low[p..]).unwrap_or("");
                let cand: Vec<String> = cols
                    .iter()
                    .filter(|c| !c.is_primary_key && contains_identifier_ci(after_where, &c.name.to_ascii_lowercase()))
                    .map(|c| c.name.clone())
                    .take(3)
                    .collect();
                if !cand.is_empty() {
                    let idx_name = format!("idx_{}_{}", tbl.to_ascii_lowercase(), cand.join("_"));
                    items.push(json!({
                        "tableName": tbl,
                        "columns": cand,
                        "stars": 4,
                        "ddl": format!("CREATE INDEX {idx_name} ON {tbl} ({});", cand.join(", ")),
                        "reason": format!("针对 WHERE 高频过滤列 [{}] 建立组合索引可显著减少扫描行数", cand.join(", ")),
                        "estimatedReductionPct": 60,
                        "kind": "create"
                    }));
                }
            }
        }
        let summary = if analyzed_tables.is_empty() {
            format!("未在 {} 查询中匹配到已知数据表，请确认数据库与表名", conn.name)
        } else if items.is_empty() {
            format!("已分析 {} 张表，暂未发现缺失的高频过滤索引", analyzed_tables.len())
        } else {
            format!("已分析 {} 张表，生成 {} 条索引优化建议", analyzed_tables.len(), items.len())
        };
        Ok(json!({
            "items": items,
            "analyzedTables": analyzed_tables,
            "summary": summary
        }))
    }

    /// Finds database-side usages (views, routines, triggers, foreign keys) for a table or column.
    /// Default implementation inspects table/column/foreign-key schema metadata safely.
    async fn find_object_usages_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        target_name: &str,
        parent_table: Option<&str>,
    ) -> Result<Value, String> {
        let _conn = self.get_connection_info(connection_id).await?;
        let target = target_name.trim();
        if target.is_empty() {
            return Err("target_name 不能为空".to_string());
        }
        let tables = self
            .list_table_whitelist(connection_id, database)
            .await
            .unwrap_or_default();
        let db_label = database.unwrap_or("default").to_string();
        let mut usages = Vec::new();
        for tbl in tables.into_iter().take(60) {
            if let Ok(schema) = self
                .inspect_schema(connection_id, database, Some(&tbl), false)
                .await
            {
                if let Some(fks) = schema
                    .get("foreign_keys")
                    .or_else(|| schema.get("foreignKeys"))
                    .and_then(Value::as_array)
                {
                    for fk in fks {
                        let ref_tbl = fk
                            .get("referencedTable")
                            .or_else(|| fk.get("referenced_table"))
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let ref_col = fk
                            .get("referencedColumn")
                            .or_else(|| fk.get("referenced_column"))
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let col = fk
                            .get("columnName")
                            .or_else(|| fk.get("column_name"))
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let fk_name = fk
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("fk");
                        let matched = match parent_table.map(str::trim).filter(|s| !s.is_empty()) {
                            None => ref_tbl.eq_ignore_ascii_case(target) || tbl.eq_ignore_ascii_case(target),
                            Some(pt) => {
                                (ref_tbl.eq_ignore_ascii_case(pt) && ref_col.eq_ignore_ascii_case(target))
                                    || (tbl.eq_ignore_ascii_case(pt) && col.eq_ignore_ascii_case(target))
                            }
                        };
                        if matched {
                            usages.push(json!({
                                "sourceKind": "foreign_key",
                                "objectName": format!("{tbl}.{fk_name}"),
                                "schemaName": db_label,
                                "filePath": Value::Null,
                                "line": 1,
                                "snippet": format!("FOREIGN KEY ({tbl}.{col}) REFERENCES {ref_tbl}.{ref_col}")
                            }));
                        }
                    }
                }
            }
        }
        Ok(json!({
            "connectionId": connection_id,
            "database": db_label,
            "targetName": target,
            "parentTable": parent_table,
            "totalUsages": usages.len(),
            "usages": usages
        }))
    }

    /// Compares column and index structures across two authorized connections/tables.
    async fn compare_table_schemas_for_mcp(
        &self,
        source_connection_id: &str,
        source_database: Option<&str>,
        source_table: &str,
        target_connection_id: &str,
        target_database: Option<&str>,
        target_table: &str,
    ) -> Result<Value, String> {
        let src_conn = self.get_connection_info(source_connection_id).await?;
        let tgt_conn = self.get_connection_info(target_connection_id).await?;
        let src_schema = self
            .inspect_schema(source_connection_id, source_database, Some(source_table), true)
            .await?;
        let tgt_schema = self
            .inspect_schema(target_connection_id, target_database, Some(target_table), true)
            .await?;
        Ok(diff_table_schema_values(
            &src_conn,
            source_database.unwrap_or(""),
            source_table,
            &src_schema,
            &tgt_conn,
            target_database.unwrap_or(""),
            target_table,
            &tgt_schema,
        ))
    }

    /// Reads a table's DDL text for MCP resource `pacer://connection/{id}/table/{db}/{table}/ddl`.
    async fn read_table_ddl_resource(
        &self,
        connection_id: &str,
        database: &str,
        table: &str,
    ) -> Result<String, String> {
        let _conn = self.get_connection_info(connection_id).await?;
        let schema = self
            .inspect_schema(connection_id, Some(database), Some(table), true)
            .await?;
        if let Some(ddl) = schema
            .get("ddl")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Ok(ddl.to_string());
        }
        let cols = extract_schema_columns(&schema);
        if cols.is_empty() {
            return Ok(format!("-- 未查询到表 {database}.{table} 的列定义"));
        }
        let mut lines = Vec::with_capacity(cols.len());
        for c in &cols {
            let null_sql = if c.nullable { "" } else { " NOT NULL" };
            let pk_sql = if c.is_primary_key { " PRIMARY KEY" } else { "" };
            let def_sql = c
                .default_value
                .as_deref()
                .filter(|d| !d.is_empty())
                .map(|d| format!(" DEFAULT {d}"))
                .unwrap_or_default();
            lines.push(format!("  {} {}{null_sql}{def_sql}{pk_sql}", c.name, c.data_type));
        }
        Ok(format!(
            "CREATE TABLE {}.{} (\n{}\n);",
            database,
            table,
            lines.join(",\n")
        ))
    }

    fn redactor(&self) -> Arc<Redactor>;
}

#[derive(Debug, Clone)]
struct NormalizedSchemaCol {
    name: String,
    data_type: String,
    nullable: bool,
    is_primary_key: bool,
    default_value: Option<String>,
}

fn contains_identifier_ci(haystack_low: &str, needle_low: &str) -> bool {
    if needle_low.is_empty() {
        return false;
    }
    let mut start = 0usize;
    while let Some(rel) = haystack_low[start..].find(needle_low) {
        let pos = start + rel;
        let end = pos + needle_low.len();
        let before_ok = haystack_low[..pos]
            .chars()
            .next_back()
            .is_none_or(|c| !(c.is_alphanumeric() || c == '_'));
        let after_ok = haystack_low[end..]
            .chars()
            .next()
            .is_none_or(|c| !(c.is_alphanumeric() || c == '_'));
        if before_ok && after_ok {
            return true;
        }
        start = end;
    }
    false
}

fn extract_schema_columns(schema: &Value) -> Vec<NormalizedSchemaCol> {
    let Some(arr) = schema.get("columns").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let Some(name) = item
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let data_type = item
            .get("dataType")
            .or_else(|| item.get("data_type"))
            .or_else(|| item.get("type"))
            .and_then(Value::as_str)
            .unwrap_or("UNKNOWN")
            .trim()
            .to_string();
        let nullable = item
            .get("nullable")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let is_primary_key = item
            .get("isPrimaryKey")
            .or_else(|| item.get("is_primary_key"))
            .or_else(|| item.get("pk"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let default_value = item
            .get("defaultValue")
            .or_else(|| item.get("default_value"))
            .and_then(Value::as_str)
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty());
        out.push(NormalizedSchemaCol {
            name: name.to_string(),
            data_type,
            nullable,
            is_primary_key,
            default_value,
        });
    }
    out
}

fn extract_schema_index_signatures(schema: &Value) -> BTreeMap<String, String> {
    let mut map = BTreeMap::new();
    let Some(arr) = schema.get("indexes").and_then(Value::as_array) else {
        return map;
    };
    for idx in arr {
        let Some(name) = idx
            .get("name")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        else {
            continue;
        };
        let unique = idx.get("unique").and_then(Value::as_bool).unwrap_or(false);
        let cols: Vec<String> = idx
            .get("columns")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(|v| v.as_str().map(|s| s.trim().to_ascii_lowercase()))
                    .collect()
            })
            .unwrap_or_default();
        map.insert(
            name.to_ascii_lowercase(),
            format!("{}({})", if unique { "UNIQUE" } else { "INDEX" }, cols.join(",")),
        );
    }
    map
}

/// Computes a structured column & index schema diff between two inspected table schema payloads.
#[allow(clippy::too_many_arguments)]
pub fn diff_table_schema_values(
    source_conn: &SafeConnectionInfo,
    source_db: &str,
    source_table: &str,
    source_schema: &Value,
    target_conn: &SafeConnectionInfo,
    target_db: &str,
    target_table: &str,
    target_schema: &Value,
) -> Value {
    let src_cols = extract_schema_columns(source_schema);
    let tgt_cols = extract_schema_columns(target_schema);

    let src_map: BTreeMap<String, &NormalizedSchemaCol> = src_cols
        .iter()
        .map(|c| (c.name.to_ascii_lowercase(), c))
        .collect();
    let tgt_map: BTreeMap<String, &NormalizedSchemaCol> = tgt_cols
        .iter()
        .map(|c| (c.name.to_ascii_lowercase(), c))
        .collect();

    let mut all_keys = BTreeSet::new();
    for k in src_map.keys() {
        all_keys.insert(k.clone());
    }
    for k in tgt_map.keys() {
        all_keys.insert(k.clone());
    }

    let mut added_columns = Vec::new();
    let mut removed_columns = Vec::new();
    let mut modified_columns = Vec::new();
    let mut identical_columns = Vec::new();

    for key in all_keys {
        match (src_map.get(&key), tgt_map.get(&key)) {
            (Some(sc), None) => {
                added_columns.push(json!({
                    "column": sc.name,
                    "dataType": sc.data_type,
                    "nullable": sc.nullable,
                    "isPrimaryKey": sc.is_primary_key,
                    "defaultValue": sc.default_value
                }));
            }
            (None, Some(tc)) => {
                removed_columns.push(json!({
                    "column": tc.name,
                    "dataType": tc.data_type,
                    "nullable": tc.nullable,
                    "isPrimaryKey": tc.is_primary_key,
                    "defaultValue": tc.default_value
                }));
            }
            (Some(sc), Some(tc)) => {
                let mut diffs = Vec::new();
                if !sc.data_type.eq_ignore_ascii_case(&tc.data_type) {
                    diffs.push(format!("type: {} -> {}", sc.data_type, tc.data_type));
                }
                if sc.nullable != tc.nullable {
                    diffs.push(format!("nullable: {} -> {}", sc.nullable, tc.nullable));
                }
                if sc.is_primary_key != tc.is_primary_key {
                    diffs.push(format!(
                        "primaryKey: {} -> {}",
                        sc.is_primary_key, tc.is_primary_key
                    ));
                }
                if sc.default_value != tc.default_value {
                    diffs.push(format!(
                        "default: {:?} -> {:?}",
                        sc.default_value, tc.default_value
                    ));
                }
                if diffs.is_empty() {
                    identical_columns.push(sc.name.clone());
                } else {
                    modified_columns.push(json!({
                        "column": sc.name,
                        "differences": diffs,
                        "source": {
                            "dataType": sc.data_type,
                            "nullable": sc.nullable,
                            "isPrimaryKey": sc.is_primary_key,
                            "defaultValue": sc.default_value
                        },
                        "target": {
                            "dataType": tc.data_type,
                            "nullable": tc.nullable,
                            "isPrimaryKey": tc.is_primary_key,
                            "defaultValue": tc.default_value
                        }
                    }));
                }
            }
            (None, None) => {}
        }
    }

    let src_idxs = extract_schema_index_signatures(source_schema);
    let tgt_idxs = extract_schema_index_signatures(target_schema);
    let mut index_diffs = Vec::new();
    for (name, sig) in &src_idxs {
        match tgt_idxs.get(name) {
            None => index_diffs.push(format!("仅源表存在索引 {name}: {sig}")),
            Some(tsig) if tsig != sig => {
                index_diffs.push(format!("索引 {name} 定义不同: 源={sig}, 目标={tsig}"))
            }
            _ => {}
        }
    }
    for (name, sig) in &tgt_idxs {
        if !src_idxs.contains_key(name) {
            index_diffs.push(format!("仅目标表存在索引 {name}: {sig}"));
        }
    }

    let is_identical = added_columns.is_empty()
        && removed_columns.is_empty()
        && modified_columns.is_empty()
        && index_diffs.is_empty();

    let summary = if is_identical {
        format!(
            "两张表结构完全一致（共 {} 列，{} 个索引）",
            identical_columns.len(),
            src_idxs.len()
        )
    } else {
        format!(
            "检测到结构差异：源表独有 {} 列、目标表独有 {} 列、属性变更 {} 列、索引差异 {} 项",
            added_columns.len(),
            removed_columns.len(),
            modified_columns.len(),
            index_diffs.len()
        )
    };

    json!({
        "source": {
            "connectionId": source_conn.connection_id,
            "connectionName": source_conn.name,
            "dialect": source_conn.dialect,
            "database": source_db,
            "table": source_table,
            "columnCount": src_cols.len()
        },
        "target": {
            "connectionId": target_conn.connection_id,
            "connectionName": target_conn.name,
            "dialect": target_conn.dialect,
            "database": target_db,
            "table": target_table,
            "columnCount": tgt_cols.len()
        },
        "isIdentical": is_identical,
        "addedColumns": added_columns,
        "removedColumns": removed_columns,
        "modifiedColumns": modified_columns,
        "identicalColumns": identical_columns,
        "indexDiffs": index_diffs,
        "summary": summary
    })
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
