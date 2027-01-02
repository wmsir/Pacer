use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::path::Path;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::Instant;

use chrono::{Local, NaiveDate};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sqlparser::ast::{
    AlterTableOperation, ColumnOption, CreateTable, DataType, Delete, Expr, FromTable, Insert,
    JoinOperator, ObjectName, Query, Select, SelectItem, SetExpr, Statement, TableConstraint,
    TableFactor, TableWithJoins,
};
use sqlparser::parser::Parser;
use tokio::sync::mpsc;
use uuid::Uuid;

use pacer_core::{
    write_atomic_restricted_file, ColumnMeta, ConnectionMode, DbBackend, DbEngineType,
    ExplainResult, QueryChunk, QueryReq,
};
use pacer_io::{
    stream_read_csv, stream_read_json, stream_read_parquet, stream_read_xlsx, IoFormat,
    StreamingExportWriter,
};
use pacer_security::{BoundedRegex, OutputRedactor};
use pacer_sql_ast::{
    dialect_for_engine, mask_sensitive_column_value, split_sql_statements_for_dialect,
};

use crate::audit_store::AuditFilter;
use crate::commands::{build_session_cache_key, normalize_display_path, AppState};
use crate::competitor_power::{
    quote_ident, quote_table, run_collect_rows_capped, sql_literal, validate_single_readonly_sql,
    value_to_display,
};
use crate::nextgen_parity::{KEEP_IN_TRAY, TRAY_INITIALIZED, TRAY_PLATFORM_SUPPORTED};

type CteDefRecord = (String, String, Vec<String>, Vec<String>, usize, usize);
type WranglerPipelineOutput = (
    Vec<Vec<Value>>,
    Vec<Vec<Value>>,
    Vec<Vec<Value>>,
    DirtyImportCleanStatsDto,
    Vec<String>,
);

const PLAN_BASELINES_FILE: &str = "plan_baselines.json";
const MAX_SAMPLE_LIMIT: usize = 20;
const MAX_TAIL_LIMIT: usize = 500;
const MAX_WRANGLER_PREVIEW_ROWS: usize = 500;
const MAX_WRANGLER_APPLY_ROWS: usize = 500_000;
const MAX_RLS_SAMPLE_ROWS: usize = 5;
const MAX_DIAG_AUDIT_ERRORS: usize = 30;

// ============================================================================
// v0.10.29 Zenith Competitor Excellence DTOs (100% verbatim with ui/src/api/ipc.ts)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObjectQuickDocRequestDto {
    pub profile_id: String,
    pub database: String,
    pub object_name: String,
    #[serde(default)]
    pub sample_limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObjectQuickDocColumnDto {
    pub name: String,
    pub data_type: String,
    pub nullable: bool,
    pub is_primary_key: bool,
    #[serde(default)]
    pub default_value: Option<String>,
    #[serde(default)]
    pub comment: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ObjectQuickDocResultDto {
    pub database: String,
    pub object_name: String,
    pub object_kind: String,
    pub dialect: String,
    pub estimated_rows: u64,
    #[serde(default)]
    pub comment: Option<String>,
    pub primary_keys: Vec<String>,
    pub indexes: Vec<String>,
    pub foreign_keys: Vec<String>,
    pub ddl_preview: String,
    pub columns: Vec<ObjectQuickDocColumnDto>,
    pub sample_columns: Vec<String>,
    pub sample_rows: Vec<Vec<Value>>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlStructureOutlineRequestDto {
    pub sql: String,
    #[serde(default)]
    pub dialect: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlStructureCteNodeDto {
    pub name: String,
    pub start_line: usize,
    pub end_line: usize,
    pub dependencies: Vec<String>,
    pub referenced_tables: Vec<String>,
    pub isolated_run_sql: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlStructureStatementNodeDto {
    pub index: usize,
    pub kind: String,
    pub label: String,
    pub start_line: usize,
    pub end_line: usize,
    pub referenced_tables: Vec<String>,
    pub subquery_depth: usize,
    pub sql_preview: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlStructureOutlineResultDto {
    pub statement_count: usize,
    pub statements: Vec<SqlStructureStatementNodeDto>,
    pub ctes: Vec<SqlStructureCteNodeDto>,
    pub all_tables: Vec<String>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SurgicalJsonPathUpdateRequestDto {
    pub dialect: String,
    #[serde(default)]
    pub database: Option<String>,
    pub table_name: String,
    pub json_column: String,
    pub json_path: String,
    pub operation: String,
    #[serde(default)]
    pub new_value_json: Option<String>,
    #[serde(default)]
    pub expected_old_value_json: Option<String>,
    pub pk_columns: Vec<String>,
    pub pk_values: Vec<Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SurgicalJsonPathUpdateResultDto {
    pub dialect: String,
    pub normalized_path: String,
    pub sql: String,
    pub optimistic_where_applied: bool,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveTableTailRequestDto {
    pub profile_id: String,
    pub database: String,
    pub table_name: String,
    #[serde(default)]
    pub cursor_column: Option<String>,
    #[serde(default)]
    pub last_cursor_value: Option<String>,
    #[serde(default)]
    pub filter_keyword: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LiveTableTailResultDto {
    pub table_name: String,
    pub cursor_column: String,
    #[serde(default)]
    pub next_cursor_value: Option<String>,
    pub columns: Vec<String>,
    pub rows: Vec<Vec<Value>>,
    pub new_row_count: usize,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirtyImportCleanRulesDto {
    #[serde(default)]
    pub trim_whitespace: Option<bool>,
    #[serde(default)]
    pub empty_to_null: Option<bool>,
    #[serde(default)]
    pub strip_currency_thousands: Option<bool>,
    #[serde(default)]
    pub normalize_iso_dates: Option<bool>,
    #[serde(default)]
    pub case_mode: Option<String>,
    #[serde(default)]
    pub regex_pattern: Option<String>,
    #[serde(default)]
    pub regex_replacement: Option<String>,
    #[serde(default)]
    pub regex_target_columns: Option<Vec<String>>,
    #[serde(default)]
    pub deduplicate_columns: Option<Vec<String>>,
    #[serde(default)]
    pub deduplicate_keep: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirtyImportCleanRequestDto {
    pub file_path: String,
    #[serde(default)]
    pub format: Option<IoFormat>,
    #[serde(default)]
    pub sheet_name: Option<String>,
    #[serde(default)]
    pub has_headers: Option<bool>,
    #[serde(default)]
    pub max_preview_rows: Option<usize>,
    pub rules: DirtyImportCleanRulesDto,
    #[serde(default)]
    pub apply_to_file_path: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirtyImportCleanStatsDto {
    pub input_rows: usize,
    pub output_rows: usize,
    pub trimmed_cells: usize,
    pub nullified_cells: usize,
    pub currency_normalized_cells: usize,
    pub date_normalized_cells: usize,
    pub case_changed_cells: usize,
    pub regex_replaced_cells: usize,
    pub deduplicated_rows: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirtyImportCleanResultDto {
    pub columns: Vec<String>,
    pub before_rows: Vec<Vec<Value>>,
    pub after_rows: Vec<Vec<Value>>,
    pub stats: DirtyImportCleanStatsDto,
    #[serde(default)]
    pub saved_cleaned_path: Option<String>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgRlsPersonaSpecDto {
    pub label: String,
    #[serde(default)]
    pub role_name: Option<String>,
    #[serde(default)]
    pub tenant_id: Option<String>,
    #[serde(default)]
    pub user_id: Option<String>,
    #[serde(default)]
    pub extra_claims_json: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgRlsPolicySimRequestDto {
    #[serde(default)]
    pub profile_id: Option<String>,
    #[serde(default)]
    pub database: Option<String>,
    #[serde(default)]
    pub schema_name: Option<String>,
    pub table_name: String,
    pub policy_name: String,
    pub command_scope: String,
    pub target_roles: Vec<String>,
    pub using_expr: String,
    #[serde(default)]
    pub with_check_expr: Option<String>,
    #[serde(default)]
    pub force_rls: Option<bool>,
    pub personas: Vec<PgRlsPersonaSpecDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgRlsPersonaOutcomeDto {
    pub label: String,
    pub role_name: String,
    #[serde(default)]
    pub tenant_id: Option<String>,
    pub visible_rows: usize,
    pub executed_in_sandbox: bool,
    pub sample_rows: Vec<Vec<Value>>,
    pub note: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PgRlsPolicySimResultDto {
    pub generated_ddl: String,
    pub rolled_back_cleanly: bool,
    pub outcomes: Vec<PgRlsPersonaOutcomeDto>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPlanRegressionRequestDto {
    pub profile_id: String,
    pub database: String,
    pub sql: String,
    pub action: String,
    #[serde(default)]
    pub preferred_index: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPlanBaselineEntryDto {
    pub fingerprint: String,
    pub database: String,
    pub sample_sql: String,
    pub baseline_access_type: String,
    pub baseline_cost: f64,
    pub latest_access_type: String,
    pub latest_cost: f64,
    pub regression_type: String,
    #[serde(default)]
    pub pinned_hint_sql: Option<String>,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPlanRegressionResultDto {
    pub action: String,
    pub current_fingerprint: String,
    pub regression_type: String,
    pub baseline_cost: f64,
    pub latest_cost: f64,
    pub pinned_hint_sql: String,
    pub baselines: Vec<StudioPlanBaselineEntryDto>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPolicyDslRuleSpecDto {
    pub rule_code: String,
    pub title: String,
    pub severity: String,
    pub dsl_kind: String,
    pub config_json: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPolicyDslEvalRequestDto {
    pub sql: String,
    #[serde(default)]
    pub dialect: Option<String>,
    pub rules: Vec<StudioPolicyDslRuleSpecDto>,
    #[serde(default)]
    pub positive_samples: Option<Vec<String>>,
    #[serde(default)]
    pub negative_samples: Option<Vec<String>>,
    #[serde(default)]
    pub include_sarif: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPolicyDslViolationDto {
    pub rule_code: String,
    pub title: String,
    pub severity: String,
    pub line: usize,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPolicyDslSandboxCaseDto {
    pub kind: String,
    pub sql: String,
    pub expected_pass: bool,
    pub actual_pass: bool,
    pub matched: bool,
    pub detail: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioPolicyDslEvalResultDto {
    pub passed: bool,
    pub violations: Vec<StudioPolicyDslViolationDto>,
    pub sandbox_results: Vec<StudioPolicyDslSandboxCaseDto>,
    #[serde(default)]
    pub sarif_json: Option<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticBundleExportRequestDto {
    #[serde(default)]
    pub output_path: Option<String>,
    #[serde(default)]
    pub include_recent_errors: Option<bool>,
    #[serde(default)]
    pub include_driver_status: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticBundleExportResultDto {
    #[serde(default)]
    pub saved_path: Option<String>,
    pub bundle_json: String,
    pub redacted_secret_hits: usize,
    pub connection_count: usize,
    pub recent_error_count: usize,
    pub summary: String,
}

// ============================================================================
// Shared Internal Helpers
// ============================================================================

fn validate_identifier_token(raw: &str, label: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err(format!("{label}不能为空或超过 128 字符"));
    }
    if trimmed
        .chars()
        .any(|c| c.is_control() || matches!(c, ';' | '\'' | '"' | '`' | '[' | ']' | '\\' | '\0'))
    {
        return Err(format!("安全拦截：{label} `{trimmed}` 包含非法字符"));
    }
    Ok(trimmed.to_string())
}

fn is_sensitive_col_name(col_name: &str) -> bool {
    let low = col_name.to_ascii_lowercase();
    low.contains("password")
        || low.contains("passwd")
        || low.contains("secret")
        || low.contains("token")
        || low.contains("private_key")
        || low.contains("api_key")
        || low.contains("access_key")
        || low.contains("credential")
}

fn sanitize_cell_primitive(state: &AppState, col_name: &str, val: &Value) -> Value {
    if is_sensitive_col_name(col_name) && !val.is_null() {
        return Value::String("********".to_string());
    }
    match val {
        Value::Null => Value::Null,
        Value::Bool(b) => Value::Bool(*b),
        Value::Number(n) => Value::Number(n.clone()),
        Value::String(s) => {
            let redacted = state.redactor.redact_text(s);
            let masked = mask_sensitive_column_value(col_name, &redacted).unwrap_or(redacted);
            Value::String(masked)
        }
        other => {
            let raw = serde_json::to_string(other).unwrap_or_default();
            Value::String(state.redactor.redact_text(&raw))
        }
    }
}

fn primitive_value(val: Value) -> Value {
    match val {
        Value::Null | Value::Bool(_) | Value::Number(_) | Value::String(_) => val,
        other => Value::String(serde_json::to_string(&other).unwrap_or_default()),
    }
}

fn escape_like_literal(raw: &str) -> String {
    raw.replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
}

async fn exec_sandbox_statement(
    backend: &Arc<dyn DbBackend>,
    db_name: Option<&str>,
    sql: &str,
) -> Result<(), String> {
    let (tx, mut rx) = mpsc::channel::<QueryChunk>(8);
    let drain = tokio::spawn(async move {
        while rx.recv().await.is_some() {}
    });
    let req = QueryReq {
        database: db_name.map(ToString::to_string),
        sql: sql.to_string(),
        limit: Some(100),
        query_id: None,
        timeout_sec: Some(15),
    };
    let res = backend.execute_query(req, tx).await;
    let _ = drain.await;
    match res {
        Ok(summary) if summary.success => Ok(()),
        Ok(summary) => Err(summary
            .error_message
            .unwrap_or_else(|| "沙盒语句执行失败".to_string())),
        Err(err) => Err(err.to_string()),
    }
}

fn line_number_at_byte(src: &str, byte_offset: usize) -> usize {
    let bounded = byte_offset.min(src.len());
    src.as_bytes()[..bounded]
        .iter()
        .filter(|&&b| b == b'\n')
        .count()
        + 1
}

fn span_lines_in_source(src: &str, needle: &str, search_from: &mut usize) -> (usize, usize) {
    let trimmed = needle.trim();
    if trimmed.is_empty() {
        let ln = line_number_at_byte(src, *search_from);
        return (ln, ln);
    }
    let start_pos = if *search_from <= src.len() {
        src[*search_from..]
            .find(trimmed)
            .map(|rel| *search_from + rel)
            .or_else(|| src.find(trimmed))
            .unwrap_or(*search_from)
    } else {
        0
    };
    let end_pos = (start_pos + trimmed.len()).min(src.len());
    if end_pos > *search_from {
        *search_from = end_pos;
    }
    let start_line = line_number_at_byte(src, start_pos);
    let end_line = line_number_at_byte(src, end_pos.saturating_sub(1).max(start_pos));
    (start_line, end_line.max(start_line))
}

fn strip_obj_name_quotes(name: &ObjectName) -> String {
    name.0
        .iter()
        .map(|i| i.value.clone())
        .collect::<Vec<_>>()
        .join(".")
}

fn last_ident_of_obj_name(name: &ObjectName) -> String {
    name.0
        .last()
        .map(|i| i.value.clone())
        .unwrap_or_default()
}

// ============================================================================
// 1. Quick Object Documentation Inspector (`inspect_object_quick_doc`)
// ============================================================================

pub async fn inspect_object_quick_doc(
    state: &AppState,
    request: ObjectQuickDocRequestDto,
) -> Result<ObjectQuickDocResultDto, String> {
    let obj_req = validate_identifier_token(&request.object_name, "对象名称")?;
    let db_name = request.database.trim().to_string();
    let sample_limit = request.sample_limit.unwrap_or(5).clamp(1, MAX_SAMPLE_LIMIT);

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = &profile.db_type;

    let tables_catalog = backend.list_tables(&db_name).await.unwrap_or_default();
    let matched_table = if !tables_catalog.is_empty() {
        let found = tables_catalog
            .iter()
            .find(|t| t.name == obj_req)
            .or_else(|| {
                tables_catalog
                    .iter()
                    .find(|t| t.name.eq_ignore_ascii_case(&obj_req))
            })
            .cloned()
            .ok_or_else(|| format!("安全拦截：对象 `{obj_req}` 不在目标库 `{db_name}` 元数据清单中"))?;
        Some(found)
    } else {
        None
    };

    let canonical_name = matched_table
        .as_ref()
        .map(|t| t.name.clone())
        .unwrap_or(obj_req);
    let object_kind = matched_table
        .as_ref()
        .and_then(|t| t.table_type.clone())
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| "TABLE".to_string());
    let comment = matched_table
        .as_ref()
        .and_then(|t| t.comment.clone())
        .filter(|s| !s.trim().is_empty())
        .map(|s| state.redactor.redact_text(&s));

    let raw_cols = backend
        .list_columns(&db_name, &canonical_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let raw_indexes = backend
        .list_indexes(&db_name, &canonical_name)
        .await
        .unwrap_or_default();
    let raw_fks = backend
        .list_foreign_keys(&db_name, &canonical_name)
        .await
        .unwrap_or_default();
    let raw_ddl = backend
        .get_table_ddl(&db_name, &canonical_name)
        .await
        .unwrap_or_default();
    let ddl_preview = {
        let redacted = state.redactor.redact_text(raw_ddl.trim());
        if redacted.chars().count() > 8_000 {
            format!(
                "{}\n-- ... DDL 已截断 ...",
                redacted.chars().take(8_000).collect::<String>()
            )
        } else {
            redacted
        }
    };

    let primary_keys: Vec<String> = raw_cols
        .iter()
        .filter(|c| c.is_primary_key)
        .map(|c| c.name.clone())
        .collect();
    let columns: Vec<ObjectQuickDocColumnDto> = raw_cols
        .iter()
        .map(|c| ObjectQuickDocColumnDto {
            name: c.name.clone(),
            data_type: c.data_type.clone(),
            nullable: c.nullable,
            is_primary_key: c.is_primary_key,
            default_value: c.default_value.clone(),
            comment: c.comment.as_deref().map(|s| state.redactor.redact_text(s)),
        })
        .collect();

    let indexes: Vec<String> = raw_indexes
        .iter()
        .map(|idx| {
            let uniq = if idx.unique { " [UNIQUE]" } else { "" };
            let kind = idx
                .index_type
                .as_deref()
                .filter(|s| !s.trim().is_empty())
                .map(|k| format!(" ({k})"))
                .unwrap_or_default();
            format!("{} ({}){}{}", idx.name, idx.columns.join(", "), uniq, kind)
        })
        .collect();

    let foreign_keys: Vec<String> = raw_fks
        .iter()
        .map(|fk| {
            format!(
                "{}: {} -> {}({})",
                fk.name, fk.column_name, fk.referenced_table, fk.referenced_column
            )
        })
        .collect();

    let q_tbl = quote_table(&db_name, &canonical_name, engine);
    let db_opt = if db_name.is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    let mut estimated_rows = matched_table
        .as_ref()
        .and_then(|t| t.estimated_rows)
        .unwrap_or(0);
    if matched_table.as_ref().and_then(|t| t.estimated_rows).is_none() {
        let count_sql = format!("SELECT COUNT(*) AS cnt FROM {q_tbl}");
        if let Ok((cnt_cols, cnt_rows)) =
            run_collect_rows_capped(&backend, db_opt, &count_sql, 1, 5).await
        {
            if let Some(first) = cnt_rows.first() {
                let v = cnt_cols
                    .first()
                    .and_then(|c| first.get(c))
                    .or_else(|| first.values().next());
                if let Some(val) = v {
                    estimated_rows = val
                        .as_u64()
                        .or_else(|| val.as_i64().and_then(|n| u64::try_from(n).ok()))
                        .or_else(|| val.as_str().and_then(|s| s.trim().parse::<u64>().ok()))
                        .unwrap_or(0);
                }
            }
        }
    }

    let sample_sql = match engine {
        DbEngineType::SqlServer => format!("SELECT TOP {sample_limit} * FROM {q_tbl}"),
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!("SELECT * FROM {q_tbl} FETCH FIRST {sample_limit} ROWS ONLY")
        }
        _ => format!("SELECT * FROM {q_tbl} LIMIT {sample_limit}"),
    };
    let (sample_columns, sample_rows) =
        match run_collect_rows_capped(&backend, db_opt, &sample_sql, sample_limit, 10).await {
            Ok((cols, rows)) => {
                let out_rows: Vec<Vec<Value>> = rows
                    .into_iter()
                    .take(sample_limit)
                    .map(|row_map| {
                        cols.iter()
                            .map(|c| {
                                let cell = row_map.get(c).unwrap_or(&Value::Null);
                                sanitize_cell_primitive(state, c, cell)
                            })
                            .collect()
                    })
                    .collect();
                (cols, out_rows)
            }
            Err(_) => (Vec::new(), Vec::new()),
        };

    let dialect = engine.as_pacer_db_type().to_string();
    let summary = format!(
        "对象 `{canonical_name}` ({object_kind} / {dialect})：{} 列，主键 {} 个，索引 {} 个，外键 {} 个，估算约 {estimated_rows} 行，已采样 {} 行（脱敏保护）",
        columns.len(),
        primary_keys.len(),
        indexes.len(),
        foreign_keys.len(),
        sample_rows.len()
    );

    Ok(ObjectQuickDocResultDto {
        database: db_name,
        object_name: canonical_name,
        object_kind,
        dialect,
        estimated_rows,
        comment,
        primary_keys,
        indexes,
        foreign_keys,
        ddl_preview,
        columns,
        sample_columns,
        sample_rows,
        summary,
    })
}

// ============================================================================
// 2. SQL AST Structure Outline & Isolated CTE Runner (`parse_sql_structure_outline`)
// ============================================================================

fn collect_tables_and_depth_in_expr(expr: &Expr, tables: &mut Vec<String>) -> usize {
    match expr {
        Expr::Subquery(q) => 1 + collect_tables_and_depth_in_query(q, tables, true),
        Expr::Exists { subquery, .. } => 1 + collect_tables_and_depth_in_query(subquery, tables, true),
        Expr::InSubquery {
            expr: lhs,
            subquery,
            ..
        } => {
            let d1 = collect_tables_and_depth_in_expr(lhs, tables);
            let d2 = 1 + collect_tables_and_depth_in_query(subquery, tables, true);
            d1.max(d2)
        }
        Expr::BinaryOp { left, right, .. } => collect_tables_and_depth_in_expr(left, tables)
            .max(collect_tables_and_depth_in_expr(right, tables)),
        Expr::UnaryOp { expr: inner, .. }
        | Expr::Nested(inner)
        | Expr::IsNull(inner)
        | Expr::IsNotNull(inner)
        | Expr::Cast { expr: inner, .. } => collect_tables_and_depth_in_expr(inner, tables),
        Expr::Between {
            expr: e, low, high, ..
        } => collect_tables_and_depth_in_expr(e, tables)
            .max(collect_tables_and_depth_in_expr(low, tables))
            .max(collect_tables_and_depth_in_expr(high, tables)),
        Expr::InList { expr: e, list, .. } => {
            let mut d = collect_tables_and_depth_in_expr(e, tables);
            for item in list {
                d = d.max(collect_tables_and_depth_in_expr(item, tables));
            }
            d
        }
        Expr::Case {
            operand,
            conditions,
            results,
            else_result,
        } => {
            let mut d = operand
                .as_ref()
                .map_or(0, |e| collect_tables_and_depth_in_expr(e, tables));
            for c in conditions {
                d = d.max(collect_tables_and_depth_in_expr(c, tables));
            }
            for r in results {
                d = d.max(collect_tables_and_depth_in_expr(r, tables));
            }
            if let Some(el) = else_result {
                d = d.max(collect_tables_and_depth_in_expr(el, tables));
            }
            d
        }
        Expr::Function(f) => {
            let mut d = 0;
            if let sqlparser::ast::FunctionArguments::List(ref arg_list) = f.args {
                for arg in &arg_list.args {
                    if let sqlparser::ast::FunctionArg::Unnamed(
                        sqlparser::ast::FunctionArgExpr::Expr(e),
                    )
                    | sqlparser::ast::FunctionArg::Named {
                        arg: sqlparser::ast::FunctionArgExpr::Expr(e),
                        ..
                    } = arg
                    {
                        d = d.max(collect_tables_and_depth_in_expr(e, tables));
                    }
                }
            }
            d
        }
        _ => 0,
    }
}

fn push_unique_table(tables: &mut Vec<String>, name: String) {
    let trimmed = name.trim();
    if trimmed.is_empty() {
        return;
    }
    if !tables.iter().any(|t| t.eq_ignore_ascii_case(trimmed)) {
        tables.push(trimmed.to_string());
    }
}

fn collect_tables_and_depth_in_factor(factor: &TableFactor, tables: &mut Vec<String>) -> usize {
    match factor {
        TableFactor::Table { name, .. } => {
            push_unique_table(tables, strip_obj_name_quotes(name));
            0
        }
        TableFactor::Derived { subquery, .. } => {
            1 + collect_tables_and_depth_in_query(subquery, tables, true)
        }
        TableFactor::NestedJoin {
            table_with_joins, ..
        } => collect_tables_and_depth_in_twj(table_with_joins, tables),
        _ => 0,
    }
}

fn collect_tables_and_depth_in_twj(twj: &TableWithJoins, tables: &mut Vec<String>) -> usize {
    let mut depth = collect_tables_and_depth_in_factor(&twj.relation, tables);
    for join in &twj.joins {
        depth = depth.max(collect_tables_and_depth_in_factor(&join.relation, tables));
        let constraint = match &join.join_operator {
            JoinOperator::Inner(c)
            | JoinOperator::LeftOuter(c)
            | JoinOperator::RightOuter(c)
            | JoinOperator::FullOuter(c)
            | JoinOperator::LeftSemi(c)
            | JoinOperator::RightSemi(c)
            | JoinOperator::LeftAnti(c)
            | JoinOperator::RightAnti(c) => Some(c),
            _ => None,
        };
        if let Some(sqlparser::ast::JoinConstraint::On(expr)) = constraint {
            depth = depth.max(collect_tables_and_depth_in_expr(expr, tables));
        }
    }
    depth
}

fn collect_tables_and_depth_in_select(select: &Select, tables: &mut Vec<String>) -> usize {
    let mut depth = 0usize;
    for item in &select.projection {
        match item {
            SelectItem::UnnamedExpr(e) | SelectItem::ExprWithAlias { expr: e, .. } => {
                depth = depth.max(collect_tables_and_depth_in_expr(e, tables));
            }
            _ => {}
        }
    }
    for twj in &select.from {
        depth = depth.max(collect_tables_and_depth_in_twj(twj, tables));
    }
    if let Some(ref sel) = select.selection {
        depth = depth.max(collect_tables_and_depth_in_expr(sel, tables));
    }
    if let Some(ref having) = select.having {
        depth = depth.max(collect_tables_and_depth_in_expr(having, tables));
    }
    depth
}

fn collect_tables_and_depth_in_set_expr(set_expr: &SetExpr, tables: &mut Vec<String>) -> usize {
    match set_expr {
        SetExpr::Select(sel) => collect_tables_and_depth_in_select(sel, tables),
        SetExpr::Query(q) => collect_tables_and_depth_in_query(q, tables, true),
        SetExpr::SetOperation { left, right, .. } => {
            collect_tables_and_depth_in_set_expr(left, tables)
                .max(collect_tables_and_depth_in_set_expr(right, tables))
        }
        _ => 0,
    }
}

fn collect_tables_and_depth_in_query(
    query: &Query,
    tables: &mut Vec<String>,
    include_with: bool,
) -> usize {
    let mut depth = 0usize;
    if include_with {
        if let Some(ref with_clause) = query.with {
            for cte in &with_clause.cte_tables {
                depth = depth.max(collect_tables_and_depth_in_query(&cte.query, tables, true));
            }
        }
    }
    depth = depth.max(collect_tables_and_depth_in_set_expr(&query.body, tables));
    depth
}

fn collapse_sql_preview(sql: &str, max_chars: usize) -> String {
    let collapsed = sql.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.chars().count() <= max_chars {
        collapsed
    } else {
        format!(
            "{}...",
            collapsed.chars().take(max_chars).collect::<String>()
        )
    }
}

fn extract_lexical_tables(sql: &str) -> Vec<String> {
    let tokens: Vec<&str> = sql.split_whitespace().collect();
    let mut tables = Vec::new();
    for (i, tok) in tokens.iter().enumerate() {
        let up = tok.to_ascii_uppercase();
        if matches!(
            up.as_str(),
            "FROM" | "JOIN" | "INTO" | "UPDATE" | "TABLE"
        ) {
            if let Some(next) = tokens.get(i + 1) {
                let clean = next
                    .trim_matches(|c: char| matches!(c, '`' | '"' | '[' | ']' | ';' | ',' | '(' | ')'));
                if !clean.is_empty()
                    && !matches!(
                        clean.to_ascii_uppercase().as_str(),
                        "SELECT" | "IF" | "EXISTS" | "NOT" | "ONLY" | "TEMP" | "TEMPORARY"
                    )
                {
                    push_unique_table(&mut tables, clean.to_string());
                }
            }
        }
    }
    tables
}

pub fn parse_sql_structure_outline(
    request: SqlStructureOutlineRequestDto,
) -> Result<SqlStructureOutlineResultDto, String> {
    let engine = request
        .dialect
        .as_deref()
        .map(DbEngineType::from_str_loose)
        .unwrap_or(DbEngineType::MySql);
    let dialect = dialect_for_engine(&engine);
    let raw_stmts = split_sql_statements_for_dialect(&request.sql, &engine);

    let mut statements = Vec::new();
    let mut ctes = Vec::new();
    let mut all_tables = Vec::new();
    let mut warnings = Vec::new();
    let mut search_cursor = 0usize;

    for raw_stmt in raw_stmts {
        let trimmed = raw_stmt.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (start_line, end_line) = span_lines_in_source(&request.sql, trimmed, &mut search_cursor);
        let stmt_idx = statements.len();
        let preview = collapse_sql_preview(trimmed, 120);

        match Parser::parse_sql(dialect.as_ref(), trimmed) {
            Ok(parsed_list) if !parsed_list.is_empty() => {
                let stmt = &parsed_list[0];
                let mut local_cte_names: HashSet<String> = HashSet::new();
                let mut stmt_tables = Vec::new();
                let mut subquery_depth = 0usize;

                let (kind, label) = match stmt {
                    Statement::Query(q) => {
                        if let Some(ref with_clause) = q.with {
                            let is_recursive = with_clause.recursive;
                            let mut cte_defs: Vec<CteDefRecord> = Vec::new();
                            let mut cte_cursor = request.sql[..search_cursor.min(request.sql.len())]
                                .rfind(trimmed)
                                .unwrap_or(0);

                            for cte in &with_clause.cte_tables {
                                let cte_name = cte.alias.name.value.clone();
                                let mut cte_raw_tables = Vec::new();
                                let cte_depth =
                                    collect_tables_and_depth_in_query(&cte.query, &mut cte_raw_tables, true);
                                subquery_depth = subquery_depth.max(cte_depth);

                                let mut deps = Vec::new();
                                let mut phys = Vec::new();
                                for rel in cte_raw_tables {
                                    let rel_low = rel.to_ascii_lowercase();
                                    if local_cte_names.contains(&rel_low) {
                                        if !deps.iter().any(|d: &String| d.eq_ignore_ascii_case(&rel))
                                        {
                                            deps.push(rel);
                                        }
                                    } else {
                                        push_unique_table(&mut phys, rel);
                                    }
                                }

                                let cte_def_sql = format!("{cte_name} AS ({})", cte.query);
                                let (c_start, c_end) =
                                    span_lines_in_source(&request.sql, &cte_name, &mut cte_cursor);
                                local_cte_names.insert(cte_name.to_ascii_lowercase());
                                cte_defs.push((
                                    cte_name,
                                    cte_def_sql,
                                    deps,
                                    phys,
                                    c_start,
                                    c_end.max(c_start),
                                ));
                            }

                            // Resolve transitive upstream CTE closure in original definition order
                            let name_to_idx: HashMap<String, usize> = cte_defs
                                .iter()
                                .enumerate()
                                .map(|(idx, (name, ..))| (name.to_ascii_lowercase(), idx))
                                .collect();

                            for (idx, (name, _def, deps, phys, c_start, c_end)) in
                                cte_defs.iter().enumerate()
                            {
                                let mut needed: BTreeSet<usize> = BTreeSet::new();
                                let mut stack = vec![idx];
                                while let Some(curr) = stack.pop() {
                                    if !needed.insert(curr) {
                                        continue;
                                    }
                                    for dep in &cte_defs[curr].2 {
                                        if let Some(&dep_idx) =
                                            name_to_idx.get(&dep.to_ascii_lowercase())
                                        {
                                            if !needed.contains(&dep_idx) {
                                                stack.push(dep_idx);
                                            }
                                        }
                                    }
                                }

                                let cte_list_sql = needed
                                    .iter()
                                    .map(|&i| cte_defs[i].1.as_str())
                                    .collect::<Vec<_>>()
                                    .join(",\n");
                                let with_kw = if is_recursive { "WITH RECURSIVE" } else { "WITH" };
                                let q_cte_name = quote_ident(name, &engine);
                                let isolated_run_sql = format!(
                                    "{with_kw} {cte_list_sql}\nSELECT * FROM {q_cte_name} LIMIT 100;"
                                );

                                for pt in phys {
                                    push_unique_table(&mut stmt_tables, pt.clone());
                                }

                                ctes.push(SqlStructureCteNodeDto {
                                    name: name.clone(),
                                    start_line: *c_start,
                                    end_line: *c_end,
                                    dependencies: deps.clone(),
                                    referenced_tables: phys.clone(),
                                    isolated_run_sql,
                                });
                            }
                        }

                        let mut body_tables = Vec::new();
                        let body_depth =
                            collect_tables_and_depth_in_set_expr(&q.body, &mut body_tables);
                        subquery_depth = subquery_depth.max(body_depth);
                        for t in body_tables {
                            if !local_cte_names.contains(&t.to_ascii_lowercase()) {
                                push_unique_table(&mut stmt_tables, t);
                            }
                        }

                        let k = if q.with.is_some() {
                            "WITH_SELECT"
                        } else {
                            "SELECT"
                        };
                        let lbl = if stmt_tables.is_empty() {
                            k.to_string()
                        } else {
                            format!("{k} {}", stmt_tables.join(", "))
                        };
                        (k.to_string(), lbl)
                    }
                    Statement::Insert(Insert {
                        table_name, source, ..
                    }) => {
                        let t = strip_obj_name_quotes(table_name);
                        push_unique_table(&mut stmt_tables, t.clone());
                        if let Some(ref src_q) = source {
                            subquery_depth =
                                collect_tables_and_depth_in_query(src_q, &mut stmt_tables, true);
                        }
                        ("INSERT".to_string(), format!("INSERT INTO {t}"))
                    }
                    Statement::Update {
                        table,
                        from,
                        selection,
                        ..
                    } => {
                        subquery_depth = collect_tables_and_depth_in_twj(table, &mut stmt_tables);
                        if let Some(ref f) = from {
                            subquery_depth = subquery_depth
                                .max(collect_tables_and_depth_in_twj(f, &mut stmt_tables));
                        }
                        if let Some(ref sel) = selection {
                            subquery_depth = subquery_depth
                                .max(collect_tables_and_depth_in_expr(sel, &mut stmt_tables));
                        }
                        let target = stmt_tables
                            .first()
                            .cloned()
                            .unwrap_or_else(|| "table".to_string());
                        ("UPDATE".to_string(), format!("UPDATE {target}"))
                    }
                    Statement::Delete(Delete {
                        from, selection, ..
                    }) => {
                        let from_vec = match from {
                            FromTable::WithFromKeyword(v) | FromTable::WithoutKeyword(v) => v,
                        };
                        for twj in from_vec {
                            subquery_depth = subquery_depth
                                .max(collect_tables_and_depth_in_twj(twj, &mut stmt_tables));
                        }
                        if let Some(ref sel) = selection {
                            subquery_depth = subquery_depth
                                .max(collect_tables_and_depth_in_expr(sel, &mut stmt_tables));
                        }
                        let target = stmt_tables
                            .first()
                            .cloned()
                            .unwrap_or_else(|| "table".to_string());
                        ("DELETE".to_string(), format!("DELETE FROM {target}"))
                    }
                    Statement::CreateTable(CreateTable { name, query, .. }) => {
                        let t = strip_obj_name_quotes(name);
                        push_unique_table(&mut stmt_tables, t.clone());
                        if let Some(ref q) = query {
                            subquery_depth =
                                collect_tables_and_depth_in_query(q, &mut stmt_tables, true);
                        }
                        ("CREATE_TABLE".to_string(), format!("CREATE TABLE {t}"))
                    }
                    Statement::AlterTable { name, .. } => {
                        let t = strip_obj_name_quotes(name);
                        push_unique_table(&mut stmt_tables, t.clone());
                        ("ALTER_TABLE".to_string(), format!("ALTER TABLE {t}"))
                    }
                    Statement::CreateView { name, query, .. } => {
                        let v = strip_obj_name_quotes(name);
                        push_unique_table(&mut stmt_tables, v.clone());
                        subquery_depth =
                            collect_tables_and_depth_in_query(query, &mut stmt_tables, true);
                        ("CREATE_VIEW".to_string(), format!("CREATE VIEW {v}"))
                    }
                    Statement::CreateIndex(ci) => {
                        let t = strip_obj_name_quotes(&ci.table_name);
                        push_unique_table(&mut stmt_tables, t.clone());
                        let idx_name = ci
                            .name
                            .as_ref()
                            .map(strip_obj_name_quotes)
                            .unwrap_or_else(|| "index".to_string());
                        (
                            "CREATE_INDEX".to_string(),
                            format!("CREATE INDEX {idx_name} ON {t}"),
                        )
                    }
                    Statement::Drop {
                        object_type, names, ..
                    } => {
                        for n in names {
                            push_unique_table(&mut stmt_tables, strip_obj_name_quotes(n));
                        }
                        (
                            "DROP".to_string(),
                            format!("DROP {object_type} {}", stmt_tables.join(", ")),
                        )
                    }
                    Statement::Truncate { table_names, .. } => {
                        for tn in table_names {
                            push_unique_table(&mut stmt_tables, strip_obj_name_quotes(&tn.name));
                        }
                        (
                            "TRUNCATE".to_string(),
                            format!("TRUNCATE {}", stmt_tables.join(", ")),
                        )
                    }
                    other => {
                        let head = trimmed
                            .split_whitespace()
                            .next()
                            .unwrap_or("SQL")
                            .to_ascii_uppercase();
                        let _ = other;
                        (head.clone(), collapse_sql_preview(trimmed, 48))
                    }
                };

                if subquery_depth >= 3 {
                    warnings.push(format!(
                        "第 {start_line} 行语句子查询嵌套层级达到 {subquery_depth} 层，建议拆分为 CTE 提升可读性与计划稳定性"
                    ));
                }

                for t in &stmt_tables {
                    push_unique_table(&mut all_tables, t.clone());
                }

                statements.push(SqlStructureStatementNodeDto {
                    index: stmt_idx,
                    kind,
                    label,
                    start_line,
                    end_line,
                    referenced_tables: stmt_tables,
                    subquery_depth,
                    sql_preview: preview,
                });
            }
            _ => {
                let lex_tables = extract_lexical_tables(trimmed);
                for t in &lex_tables {
                    push_unique_table(&mut all_tables, t.clone());
                }
                let head = trimmed
                    .split_whitespace()
                    .next()
                    .unwrap_or("STATEMENT")
                    .to_ascii_uppercase();
                warnings.push(format!(
                    "第 {start_line} 行语句包含特定方言扩展语法，已使用词法大纲模式解析"
                ));
                statements.push(SqlStructureStatementNodeDto {
                    index: stmt_idx,
                    kind: head.clone(),
                    label: if lex_tables.is_empty() {
                        head
                    } else {
                        format!("{head} {}", lex_tables.join(", "))
                    },
                    start_line,
                    end_line,
                    referenced_tables: lex_tables,
                    subquery_depth: 0,
                    sql_preview: preview,
                });
            }
        }
    }

    let statement_count = statements.len();
    let summary = format!(
        "脚本结构解析完成：共 {statement_count} 条语句，{} 个 CTE 节点，涉及 {} 张物理表",
        ctes.len(),
        all_tables.len()
    );

    Ok(SqlStructureOutlineResultDto {
        statement_count,
        statements,
        ctes,
        all_tables,
        warnings,
        summary,
    })
}

// ============================================================================
// 3. Surgical JSONPath Patch Builder (`build_surgical_json_path_update`)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq)]
enum JsonPathSegment {
    Key(String),
    Index(usize),
}

fn parse_and_validate_json_path(raw: &str) -> Result<(Vec<JsonPathSegment>, String), String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 512 {
        return Err("JSONPath 不能为空或超过 512 字符".to_string());
    }
    if trimmed.chars().any(|c| c.is_control() || c == '\0') {
        return Err("安全拦截：JSONPath 包含非法控制字符".to_string());
    }
    let chars: Vec<char> = trimmed.chars().collect();
    if chars[0] != '$' {
        return Err("JSONPath 必须以 `$` 根节点开头（例如 `$.profile.tags[0]`）".to_string());
    }
    let mut i = 1usize;
    let mut segs = Vec::new();

    while i < chars.len() {
        match chars[i] {
            '.' => {
                i += 1;
                if i >= chars.len() || chars[i] == '.' || chars[i] == '*' {
                    return Err("安全拦截：JSONPath 禁止空段、递归通配符 (`..`) 或 `*`".to_string());
                }
                if chars[i] == '"' {
                    i += 1;
                    let mut key = String::new();
                    let mut closed = false;
                    while i < chars.len() {
                        if chars[i] == '\\' && i + 1 < chars.len() {
                            key.push(chars[i + 1]);
                            i += 2;
                        } else if chars[i] == '"' {
                            i += 1;
                            closed = true;
                            break;
                        } else {
                            key.push(chars[i]);
                            i += 1;
                        }
                    }
                    if !closed || key.is_empty() {
                        return Err("JSONPath 引号键名未闭合或为空".to_string());
                    }
                    segs.push(JsonPathSegment::Key(key));
                } else {
                    let start = i;
                    while i < chars.len()
                        && (chars[i].is_ascii_alphanumeric() || matches!(chars[i], '_' | '-'))
                    {
                        i += 1;
                    }
                    if i == start {
                        return Err(format!(
                            "JSONPath 包含非法字段字符 `{}`",
                            chars[i]
                        ));
                    }
                    let key: String = chars[start..i].iter().collect();
                    segs.push(JsonPathSegment::Key(key));
                }
            }
            '[' => {
                i += 1;
                if i >= chars.len() {
                    return Err("JSONPath 方括号未闭合".to_string());
                }
                if chars[i] == '"' || chars[i] == '\'' {
                    let quote = chars[i];
                    i += 1;
                    let mut key = String::new();
                    let mut closed = false;
                    while i < chars.len() {
                        if chars[i] == '\\' && i + 1 < chars.len() {
                            key.push(chars[i + 1]);
                            i += 2;
                        } else if chars[i] == quote {
                            i += 1;
                            closed = true;
                            break;
                        } else {
                            key.push(chars[i]);
                            i += 1;
                        }
                    }
                    if !closed || i >= chars.len() || chars[i] != ']' || key.is_empty() {
                        return Err("JSONPath 括号键名格式非法或未闭合".to_string());
                    }
                    i += 1;
                    segs.push(JsonPathSegment::Key(key));
                } else {
                    let start = i;
                    while i < chars.len() && chars[i].is_ascii_digit() {
                        i += 1;
                    }
                    if i == start || i >= chars.len() || chars[i] != ']' {
                        return Err("JSONPath 数组下标必须为非负整数（如 `[0]`）".to_string());
                    }
                    let idx_str: String = chars[start..i].iter().collect();
                    let idx = idx_str
                        .parse::<usize>()
                        .map_err(|_| "JSONPath 数组下标越界".to_string())?;
                    i += 1;
                    segs.push(JsonPathSegment::Index(idx));
                }
            }
            other => {
                return Err(format!("JSONPath 存在非法语法字符 `{other}`"));
            }
        }
    }

    if segs.is_empty() {
        return Err("JSONPath 至少需指定一个目标字段或数组下标（不能仅更新根节点 `$`）".to_string());
    }

    let mut normalized = String::from("$");
    for seg in &segs {
        match seg {
            JsonPathSegment::Key(k) => {
                let simple = k
                    .chars()
                    .all(|c| c.is_ascii_alphanumeric() || c == '_');
                if simple {
                    normalized.push('.');
                    normalized.push_str(k);
                } else {
                    let esc = k.replace('\\', "\\\\").replace('"', "\\\"");
                    normalized.push_str(&format!(".\"{esc}\""));
                }
            }
            JsonPathSegment::Index(idx) => {
                normalized.push_str(&format!("[{idx}]"));
            }
        }
    }

    Ok((segs, normalized))
}

fn format_pg_text_array_literal(segs: &[JsonPathSegment]) -> String {
    let items: Vec<String> = segs
        .iter()
        .map(|s| match s {
            JsonPathSegment::Index(i) => i.to_string(),
            JsonPathSegment::Key(k) => {
                let safe_unquoted = !k.is_empty()
                    && !k.eq_ignore_ascii_case("null")
                    && k.chars().all(|c| c.is_ascii_alphanumeric() || c == '_');
                if safe_unquoted {
                    k.clone()
                } else {
                    let esc = k.replace('\\', "\\\\").replace('"', "\\\"");
                    format!("\"{esc}\"")
                }
            }
        })
        .collect();
    let arr_str = format!("{{{}}}", items.join(","));
    format!("{}::text[]", sql_literal(&Value::String(arr_str), &DbEngineType::PostgreSql))
}

pub fn build_surgical_json_path_update(
    request: SurgicalJsonPathUpdateRequestDto,
) -> Result<SurgicalJsonPathUpdateResultDto, String> {
    let engine = DbEngineType::from_str_loose(&request.dialect);
    let table_name = validate_identifier_token(&request.table_name, "表名")?;
    let json_column = validate_identifier_token(&request.json_column, "JSON 列名")?;
    if request.pk_columns.is_empty() {
        return Err("安全拦截：精细 JSON 更新必须提供至少一个主键列以防全表误改".to_string());
    }
    if request.pk_columns.len() != request.pk_values.len() {
        return Err("主键列数量与主键值数量不匹配".to_string());
    }
    let mut validated_pks = Vec::with_capacity(request.pk_columns.len());
    for pk in &request.pk_columns {
        validated_pks.push(validate_identifier_token(pk, "主键列")?);
    }

    let (segments, normalized_path) = parse_and_validate_json_path(&request.json_path)?;
    let op = request.operation.trim().to_ascii_lowercase();
    if op != "set" && op != "remove" {
        return Err("operation 仅支持 `set` 或 `remove`".to_string());
    }

    let new_val: Option<Value> = if op == "set" {
        let raw_new = request
            .new_value_json
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| "set 操作必须提供合法的 newValueJson".to_string())?;
        let parsed: Value = serde_json::from_str(raw_new)
            .map_err(|e| format!("newValueJson 不是合法的 JSON 字面量: {e}"))?;
        Some(parsed)
    } else {
        None
    };

    let expected_old: Option<Value> = match request
        .expected_old_value_json
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw_old) => {
            let parsed: Value = serde_json::from_str(raw_old)
                .map_err(|e| format!("expectedOldValueJson 不是合法的 JSON 字面量: {e}"))?;
            Some(parsed)
        }
        None => None,
    };

    let db_prefix = request.database.as_deref().unwrap_or("").trim();
    let q_tbl = quote_table(db_prefix, &table_name, &engine);
    let q_col = quote_ident(&json_column, &engine);
    let path_lit = sql_literal(&Value::String(normalized_path.clone()), &engine);
    let mut warnings = Vec::new();

    let mut where_parts: Vec<String> = validated_pks
        .iter()
        .zip(request.pk_values.iter())
        .map(|(pk, val)| {
            let q_pk = quote_ident(pk, &engine);
            if val.is_null() {
                format!("{q_pk} IS NULL")
            } else {
                format!("{q_pk} = {}", sql_literal(val, &engine))
            }
        })
        .collect();

    let set_expr: String;
    let mut optimistic_where_applied = false;

    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            set_expr = if op == "set" {
                let canon_json = serde_json::to_string(new_val.as_ref().unwrap()).unwrap_or_default();
                let jlit = sql_literal(&Value::String(canon_json), &engine);
                format!("{q_col} = JSON_SET(COALESCE({q_col}, JSON_OBJECT()), {path_lit}, CAST({jlit} AS JSON))")
            } else {
                format!("{q_col} = JSON_REMOVE({q_col}, {path_lit})")
            };
            if let Some(ref old_v) = expected_old {
                optimistic_where_applied = true;
                if old_v.is_null() {
                    where_parts.push(format!(
                        "(JSON_EXTRACT({q_col}, {path_lit}) IS NULL OR JSON_EXTRACT({q_col}, {path_lit}) = CAST('null' AS JSON))"
                    ));
                } else {
                    let old_json = serde_json::to_string(old_v).unwrap_or_default();
                    let old_lit = sql_literal(&Value::String(old_json), &engine);
                    where_parts.push(format!(
                        "JSON_EXTRACT({q_col}, {path_lit}) = CAST({old_lit} AS JSON)"
                    ));
                }
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let pg_path = format_pg_text_array_literal(&segments);
            set_expr = if op == "set" {
                let canon_json = serde_json::to_string(new_val.as_ref().unwrap()).unwrap_or_default();
                let jlit = sql_literal(&Value::String(canon_json), &engine);
                format!(
                    "{q_col} = jsonb_set(COALESCE({q_col}::jsonb, '{{}}'::jsonb), {pg_path}, {jlit}::jsonb, true)"
                )
            } else {
                format!("{q_col} = ({q_col}::jsonb #- {pg_path})")
            };
            if let Some(ref old_v) = expected_old {
                optimistic_where_applied = true;
                if old_v.is_null() {
                    where_parts.push(format!(
                        "({q_col}::jsonb #> {pg_path} IS NULL OR {q_col}::jsonb #> {pg_path} = 'null'::jsonb)"
                    ));
                } else {
                    let old_json = serde_json::to_string(old_v).unwrap_or_default();
                    let old_lit = sql_literal(&Value::String(old_json), &engine);
                    where_parts.push(format!("({q_col}::jsonb #> {pg_path}) = {old_lit}::jsonb"));
                }
            }
        }
        DbEngineType::Sqlite | DbEngineType::DuckDb => {
            set_expr = if op == "set" {
                let nv = new_val.as_ref().unwrap();
                let val_sql = match nv {
                    Value::String(_) | Value::Number(_) => sql_literal(nv, &engine),
                    Value::Bool(b) => format!("json('{}')", if *b { "true" } else { "false" }),
                    Value::Null => "json('null')".to_string(),
                    Value::Array(_) | Value::Object(_) => {
                        let canon = serde_json::to_string(nv).unwrap_or_default();
                        format!("json({})", sql_literal(&Value::String(canon), &engine))
                    }
                };
                format!("{q_col} = json_set(COALESCE({q_col}, '{{}}'), {path_lit}, {val_sql})")
            } else {
                format!("{q_col} = json_remove({q_col}, {path_lit})")
            };
            if let Some(ref old_v) = expected_old {
                optimistic_where_applied = true;
                match old_v {
                    Value::Null => {
                        where_parts.push(format!("json_extract({q_col}, {path_lit}) IS NULL"));
                    }
                    Value::String(_) | Value::Number(_) => {
                        where_parts.push(format!(
                            "json_extract({q_col}, {path_lit}) = {}",
                            sql_literal(old_v, &engine)
                        ));
                    }
                    Value::Bool(b) => {
                        where_parts.push(format!(
                            "json_extract({q_col}, {path_lit}) = {}",
                            if *b { 1 } else { 0 }
                        ));
                    }
                    Value::Array(_) | Value::Object(_) => {
                        let old_json = serde_json::to_string(old_v).unwrap_or_default();
                        where_parts.push(format!(
                            "json(json_extract({q_col}, {path_lit})) = json({})",
                            sql_literal(&Value::String(old_json), &engine)
                        ));
                    }
                }
            }
        }
        DbEngineType::SqlServer => {
            set_expr = if op == "set" {
                let nv = new_val.as_ref().unwrap();
                let val_sql = match nv {
                    Value::Array(_) | Value::Object(_) => {
                        let canon = serde_json::to_string(nv).unwrap_or_default();
                        format!("JSON_QUERY({})", sql_literal(&Value::String(canon), &engine))
                    }
                    Value::Bool(b) => format!("CAST({} AS BIT)", if *b { 1 } else { 0 }),
                    _ => sql_literal(nv, &engine),
                };
                format!("{q_col} = JSON_MODIFY(COALESCE({q_col}, N'{{}}'), {path_lit}, {val_sql})")
            } else {
                warnings.push(
                    "SQL Server 中 JSON_MODIFY(..., NULL) 在非 strict 模式下会移除该键".to_string(),
                );
                format!("{q_col} = JSON_MODIFY({q_col}, {path_lit}, NULL)")
            };
            if let Some(ref old_v) = expected_old {
                optimistic_where_applied = true;
                match old_v {
                    Value::Null => {
                        where_parts.push(format!(
                            "JSON_VALUE({q_col}, {path_lit}) IS NULL AND JSON_QUERY({q_col}, {path_lit}) IS NULL"
                        ));
                    }
                    Value::Array(_) | Value::Object(_) => {
                        let old_json = serde_json::to_string(old_v).unwrap_or_default();
                        where_parts.push(format!(
                            "JSON_QUERY({q_col}, {path_lit}) = {}",
                            sql_literal(&Value::String(old_json), &engine)
                        ));
                    }
                    _ => {
                        let scalar_str = value_to_display(old_v);
                        where_parts.push(format!(
                            "JSON_VALUE({q_col}, {path_lit}) = {}",
                            sql_literal(&Value::String(scalar_str), &engine)
                        ));
                    }
                }
            }
        }
        _ => {
            warnings.push(format!(
                "当前方言 `{}` 使用通用 json_set/json_remove 模板，执行前请核对函数兼容性",
                engine.as_pacer_db_type()
            ));
            set_expr = if op == "set" {
                let canon_json = serde_json::to_string(new_val.as_ref().unwrap()).unwrap_or_default();
                let jlit = sql_literal(&Value::String(canon_json), &engine);
                format!("{q_col} = json_set({q_col}, {path_lit}, {jlit})")
            } else {
                format!("{q_col} = json_remove({q_col}, {path_lit})")
            };
            if let Some(ref old_v) = expected_old {
                optimistic_where_applied = true;
                if old_v.is_null() {
                    where_parts.push(format!("json_extract({q_col}, {path_lit}) IS NULL"));
                } else {
                    where_parts.push(format!(
                        "json_extract({q_col}, {path_lit}) = {}",
                        sql_literal(old_v, &engine)
                    ));
                }
            }
        }
    }

    let sql = format!("UPDATE {q_tbl} SET {set_expr} WHERE {};", where_parts.join(" AND "));
    let summary = format!(
        "已生成 {} JSONPath 局部{}语句（路径 `{normalized_path}`，主键条件 {} 项，乐观锁：{}）",
        engine.as_pacer_db_type(),
        if op == "set" { "更新" } else { "删除" },
        validated_pks.len(),
        if optimistic_where_applied { "已启用" } else { "未启用" }
    );

    Ok(SurgicalJsonPathUpdateResultDto {
        dialect: engine.as_pacer_db_type().to_string(),
        normalized_path,
        sql,
        optimistic_where_applied,
        warnings,
        summary,
    })
}

// ============================================================================
// 4. Whitelist-Guarded Live Table Tail (`tail_table_live_changes`)
// ============================================================================

fn is_numeric_column_type(data_type: &str) -> bool {
    let dt = data_type.to_ascii_lowercase();
    dt.contains("int")
        || dt.contains("serial")
        || dt.contains("decimal")
        || dt.contains("numeric")
        || dt.contains("number")
        || dt.contains("float")
        || dt.contains("double")
        || dt.contains("real")
        || dt == "rowid"
}

fn pick_default_cursor_column(cols: &[ColumnMeta]) -> Option<&ColumnMeta> {
    if let Some(pk) = cols.iter().find(|c| c.is_primary_key) {
        return Some(pk);
    }
    let preferred = [
        "id",
        "updated_at",
        "created_at",
        "modified_at",
        "timestamp",
        "ts",
        "seq",
        "event_time",
    ];
    for p in preferred {
        if let Some(c) = cols.iter().find(|col| col.name.eq_ignore_ascii_case(p)) {
            return Some(c);
        }
    }
    cols.iter()
        .find(|c| {
            let dt = c.data_type.to_ascii_lowercase();
            is_numeric_column_type(&dt) || dt.contains("time") || dt.contains("date")
        })
        .or_else(|| cols.first())
}

pub async fn tail_table_live_changes(
    state: &AppState,
    request: LiveTableTailRequestDto,
) -> Result<LiveTableTailResultDto, String> {
    let started = Instant::now();
    let table_req = validate_identifier_token(&request.table_name, "表名")?;
    let db_name = request.database.trim().to_string();
    let limit = request.limit.unwrap_or(50).clamp(1, MAX_TAIL_LIMIT);

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = &profile.db_type;

    // 1. Validate tableName against live catalog whitelist
    let tables_catalog = backend.list_tables(&db_name).await.unwrap_or_default();
    let canonical_table = if !tables_catalog.is_empty() {
        tables_catalog
            .iter()
            .find(|t| t.name == table_req)
            .or_else(|| {
                tables_catalog
                    .iter()
                    .find(|t| t.name.eq_ignore_ascii_case(&table_req))
            })
            .map(|t| t.name.clone())
            .ok_or_else(|| format!("安全拦截：表 `{table_req}` 不在目标库 `{db_name}` 元数据白名单中"))?
    } else {
        table_req
    };

    // 2. Validate cursorColumn against live list_columns whitelist (zero SQLi!)
    let cols = backend
        .list_columns(&db_name, &canonical_table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    if cols.is_empty() {
        return Err(format!(
            "安全拦截：无法获取表 `{canonical_table}` 的字段白名单，已拒绝执行实时追踪"
        ));
    }

    let cursor_meta = if let Some(req_cur) = request
        .cursor_column
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        cols.iter()
            .find(|c| c.name == req_cur)
            .or_else(|| cols.iter().find(|c| c.name.eq_ignore_ascii_case(req_cur)))
            .ok_or_else(|| {
                format!(
                    "安全拦截：游标列 `{req_cur}` 不在表 `{canonical_table}` 字段白名单中"
                )
            })?
    } else {
        pick_default_cursor_column(&cols)
            .ok_or_else(|| format!("表 `{canonical_table}` 缺少可用游标列"))?
    };

    let cursor_col = cursor_meta.name.clone();
    let cursor_is_numeric = is_numeric_column_type(&cursor_meta.data_type);
    let q_tbl = quote_table(&db_name, &canonical_table, engine);
    let q_cur = quote_ident(&cursor_col, engine);

    let mut predicates: Vec<String> = Vec::new();
    let last_cursor = request
        .last_cursor_value
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    if let Some(ref cur_val) = last_cursor {
        let cur_lit = if cursor_is_numeric {
            if let Ok(iv) = cur_val.parse::<i64>() {
                iv.to_string()
            } else if let Ok(fv) = cur_val.parse::<f64>() {
                if fv.is_finite() {
                    fv.to_string()
                } else {
                    sql_literal(&Value::String(cur_val.clone()), engine)
                }
            } else {
                sql_literal(&Value::String(cur_val.clone()), engine)
            }
        } else {
            sql_literal(&Value::String(cur_val.clone()), engine)
        };
        predicates.push(format!("{q_cur} > {cur_lit}"));
    }

    if let Some(kw) = request
        .filter_keyword
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let searchable: Vec<&ColumnMeta> = cols
            .iter()
            .filter(|c| !is_sensitive_col_name(&c.name))
            .take(8)
            .collect();
        if !searchable.is_empty() {
            let pat_lit = sql_literal(
                &Value::String(format!("%{}%", escape_like_literal(kw))),
                engine,
            );
            let cast_ty = match engine {
                DbEngineType::MySql
                | DbEngineType::MariaDb
                | DbEngineType::TiDb
                | DbEngineType::OceanBase => "CHAR",
                DbEngineType::SqlServer => "NVARCHAR(400)",
                DbEngineType::Oracle | DbEngineType::Dameng => "VARCHAR2(400)",
                _ => "TEXT",
            };
            let or_exprs: Vec<String> = searchable
                .iter()
                .map(|c| format!("CAST({} AS {cast_ty}) LIKE {pat_lit}", quote_ident(&c.name, engine)))
                .collect();
            predicates.push(format!("({})", or_exprs.join(" OR ")));
        }
    }

    let where_clause = if predicates.is_empty() {
        String::new()
    } else {
        format!(" WHERE {}", predicates.join(" AND "))
    };
    let order_dir = if last_cursor.is_some() { "ASC" } else { "DESC" };
    let sql = match engine {
        DbEngineType::SqlServer => {
            format!("SELECT TOP {limit} * FROM {q_tbl}{where_clause} ORDER BY {q_cur} {order_dir}")
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!(
                "SELECT * FROM {q_tbl}{where_clause} ORDER BY {q_cur} {order_dir} FETCH FIRST {limit} ROWS ONLY"
            )
        }
        _ => format!("SELECT * FROM {q_tbl}{where_clause} ORDER BY {q_cur} {order_dir} LIMIT {limit}"),
    };

    let db_opt = if db_name.is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };
    let (fetched_cols, mut fetched_rows) =
        run_collect_rows_capped(&backend, db_opt, &sql, limit, 15)
            .await
            .map_err(|e| state.redactor.redact_text(&e))?;

    // Reverse initial DESC batch so returned rows are always ordered chronologically ASC
    if last_cursor.is_none() {
        fetched_rows.reverse();
    }

    let mut next_cursor_value = last_cursor.clone();
    if let Some(newest_row) = fetched_rows.last() {
        if let Some(v) = newest_row
            .get(&cursor_col)
            .or_else(|| {
                newest_row
                    .iter()
                    .find(|(k, _)| k.eq_ignore_ascii_case(&cursor_col))
                    .map(|(_, val)| val)
            })
            .filter(|v| !v.is_null())
        {
            next_cursor_value = Some(value_to_display(v));
        }
    }

    let out_cols = if fetched_cols.is_empty() {
        cols.iter().map(|c| c.name.clone()).collect()
    } else {
        fetched_cols
    };

    let rows: Vec<Vec<Value>> = fetched_rows
        .into_iter()
        .map(|rm| {
            out_cols
                .iter()
                .map(|c| sanitize_cell_primitive(state, c, rm.get(c).unwrap_or(&Value::Null)))
                .collect()
        })
        .collect();

    let new_row_count = rows.len();
    let duration_ms = started.elapsed().as_millis() as u64;
    let summary = format!(
        "实时追踪 `{canonical_table}` (游标 `{cursor_col}`): 本轮捕获 {new_row_count} 行变更，耗时 {duration_ms} ms"
    );

    Ok(LiveTableTailResultDto {
        table_name: canonical_table,
        cursor_column: cursor_col,
        next_cursor_value,
        columns: out_cols,
        rows,
        new_row_count,
        duration_ms,
        summary,
    })
}

// ============================================================================
// 5. Dirty-Data Wrangler Import Cleaner (`clean_and_preview_import_data`)
// ============================================================================

fn normalize_currency_thousands_str(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 48 {
        return None;
    }

    let mut work = trimmed;
    let mut is_neg = false;
    let mut had_currency_or_comma = false;

    // Accounting negative format: `(1,234.56)` or `($1,234.56)`
    if work.starts_with('(') && work.ends_with(')') && work.len() >= 3 {
        is_neg = true;
        work = work[1..work.len() - 1].trim();
        had_currency_or_comma = true;
    }

    if let Some(rest) = work.strip_prefix('-') {
        is_neg = !is_neg;
        work = rest.trim();
    } else if let Some(rest) = work.strip_prefix('+') {
        work = rest.trim();
    }

    for sym in ["USD", "CNY", "RMB", "EUR", "GBP", "HKD", "JPY", "US$", "HK$", "NT$", "$", "¥", "￥", "€", "£"] {
        if let Some(rest) = work.strip_prefix(sym) {
            work = rest.trim();
            had_currency_or_comma = true;
            break;
        }
        if let Some(rest) = work.strip_suffix(sym) {
            work = rest.trim();
            had_currency_or_comma = true;
            break;
        }
    }

    if let Some(rest) = work.strip_prefix('-') {
        is_neg = !is_neg;
        work = rest.trim();
    }

    if work.contains(',') {
        had_currency_or_comma = true;
    }
    if !had_currency_or_comma {
        return None;
    }

    // Validate strict numeric + thousands-comma structure (must not swallow dates/phone/text)
    let stripped = work.replace(',', "");
    if stripped.is_empty() || !stripped.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return None;
    }
    if stripped.matches('.').count() > 1 || stripped == "." {
        return None;
    }
    // Check comma grouping if commas were present (e.g., 1,234 or 12,345,678.90)
    if work.contains(',') {
        let int_part = work.split('.').next().unwrap_or("");
        let groups: Vec<&str> = int_part.split(',').collect();
        if groups.len() < 2
            || groups[0].is_empty()
            || groups[0].len() > 3
            || !groups[0].bytes().all(|b| b.is_ascii_digit())
            || groups[1..]
                .iter()
                .any(|g| g.len() != 3 || !g.bytes().all(|b| b.is_ascii_digit()))
        {
            return None;
        }
    }

    let num: f64 = stripped.parse().ok()?;
    if !num.is_finite() {
        return None;
    }
    let out = if is_neg && num != 0.0 {
        format!("-{stripped}")
    } else {
        stripped
    };
    if out == trimmed {
        None
    } else {
        Some(out)
    }
}

fn parse_hms_suffix(raw: &str) -> Option<String> {
    let t = raw.trim();
    if t.is_empty() {
        return None;
    }
    let parts: Vec<&str> = t.split(':').collect();
    if parts.len() != 2 && parts.len() != 3 {
        return None;
    }
    let h: u32 = parts[0].parse().ok()?;
    let m: u32 = parts[1].parse().ok()?;
    let s: u32 = if parts.len() == 3 {
        parts[2].split('.').next().unwrap_or("0").parse().ok()?
    } else {
        0
    };
    if h < 24 && m < 60 && s < 60 {
        Some(format!("{h:02}:{m:02}:{s:02}"))
    } else {
        None
    }
}

fn normalize_iso_date_str(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.len() < 6 || trimmed.len() > 32 {
        return None;
    }

    // Split optional time suffix (`YYYY/M/D H:M:S` or `YYYY-M-DTH:M:S`)
    let (date_part, time_part) = if let Some((d, t)) = trimmed.split_once(' ') {
        (d.trim(), Some(t.trim()))
    } else if let Some((d, t)) = trimmed.split_once('T') {
        (d.trim(), Some(t.trim()))
    } else {
        (trimmed, None)
    };

    let norm_time = match time_part {
        Some(tp) => Some(parse_hms_suffix(tp)?),
        None => None,
    };

    // Handle Chinese format: `2026年5月8日`
    let ymd: Option<(i32, u32, u32)> = if date_part.contains('年') && date_part.contains('月') {
        let cleaned = date_part
            .replace(['年', '月'], "-")
            .replace('日', "");
        let parts: Vec<&str> = cleaned.split('-').collect();
        if parts.len() == 3 {
            Some((
                parts[0].parse().ok()?,
                parts[1].parse().ok()?,
                parts[2].parse().ok()?,
            ))
        } else {
            None
        }
    } else {
        let sep = if date_part.contains('/') {
            '/'
        } else if date_part.contains('.') {
            '.'
        } else if date_part.contains('-') {
            '-'
        } else {
            return None;
        };
        let parts: Vec<&str> = date_part.split(sep).collect();
        if parts.len() != 3 || !parts.iter().all(|p| !p.is_empty() && p.bytes().all(|b| b.is_ascii_digit())) {
            return None;
        }
        if parts[0].len() == 4 {
            // YYYY-M-D / YYYY/M/D / YYYY.M.D
            Some((
                parts[0].parse().ok()?,
                parts[1].parse().ok()?,
                parts[2].parse().ok()?,
            ))
        } else if parts[2].len() == 4 {
            // MM/DD/YYYY (or DD/MM/YYYY if first > 12)
            let a: u32 = parts[0].parse().ok()?;
            let b: u32 = parts[1].parse().ok()?;
            let y: i32 = parts[2].parse().ok()?;
            if a > 12 && b <= 12 {
                Some((y, b, a))
            } else {
                Some((y, a, b))
            }
        } else {
            None
        }
    };

    let (y, m, d) = ymd?;
    if !(1900..=2199).contains(&y) {
        return None;
    }
    let valid = NaiveDate::from_ymd_opt(y, m, d)?;
    let normalized = match norm_time {
        Some(t) => format!("{} {t}", valid.format("%Y-%m-%d")),
        None => valid.format("%Y-%m-%d").to_string(),
    };
    if normalized == trimmed {
        None
    } else {
        Some(normalized)
    }
}

fn read_import_rows_bounded(
    path: &Path,
    format: IoFormat,
    sheet_name: Option<&str>,
    has_headers: bool,
    max_rows: Option<usize>,
) -> Result<(Vec<String>, Vec<Vec<Value>>), String> {
    let mut rows: Vec<Vec<Value>> = Vec::new();
    let cancel = AtomicBool::new(false);
    let cols = match format {
        IoFormat::Csv => {
            let (headers, _enc, _cnt, _bytes) =
                stream_read_csv(path, None, has_headers, max_rows, |_no, row| {
                    if cancel.load(std::sync::atomic::Ordering::Acquire) {
                        return Ok(false);
                    }
                    rows.push(row);
                    Ok(true)
                })
                .map_err(|e| format!("读取 CSV 文件失败: {e}"))?;
            headers
        }
        IoFormat::Xlsx => {
            let summary = stream_read_xlsx(path, sheet_name, has_headers, max_rows, |_no, row| {
                rows.push(row);
                Ok(true)
            })
            .map_err(|e| format!("读取 Excel 文件失败: {e}"))?;
            summary.headers
        }
        IoFormat::Json => {
            let (headers, _cnt, _bytes) = stream_read_json(path, max_rows, |_no, row| {
                rows.push(row);
                Ok(true)
            })
            .map_err(|e| format!("读取 JSON 文件失败: {e}"))?;
            headers
        }
        IoFormat::Parquet => {
            let (headers, _cnt, _bytes) = stream_read_parquet(path, max_rows, |_no, row| {
                rows.push(row);
                Ok(true)
            })
            .map_err(|e| format!("读取 Parquet 文件失败: {e}"))?;
            headers
        }
    };
    Ok((cols, rows))
}

fn is_empty_or_null_sentinel(s: &str) -> bool {
    let t = s.trim();
    t.is_empty()
        || t.eq_ignore_ascii_case("null")
        || t.eq_ignore_ascii_case("n/a")
        || t.eq_ignore_ascii_case("na")
        || t.eq_ignore_ascii_case("none")
        || t == "-"
        || t == "\\N"
}

pub fn apply_dirty_data_wrangler_pipeline(
    columns: &[String],
    raw_rows: Vec<Vec<Value>>,
    rules: &DirtyImportCleanRulesDto,
    max_preview_rows: usize,
) -> Result<WranglerPipelineOutput, String> {
    let trim_ws = rules.trim_whitespace.unwrap_or(false);
    let empty_to_null = rules.empty_to_null.unwrap_or(false);
    let strip_currency = rules.strip_currency_thousands.unwrap_or(false);
    let normalize_dates = rules.normalize_iso_dates.unwrap_or(false);
    let case_mode = rules
        .case_mode
        .as_deref()
        .map(str::trim)
        .unwrap_or("none")
        .to_ascii_lowercase();
    let regex_compiled = match rules
        .regex_pattern
        .as_deref()
        .filter(|s| !s.is_empty())
    {
        Some(pat) => Some(BoundedRegex::compile(pat)?),
        None => None,
    };
    let regex_replacement = rules.regex_replacement.as_deref().unwrap_or("");
    let regex_target_indices: Option<HashSet<usize>> = rules
        .regex_target_columns
        .as_ref()
        .filter(|v| !v.is_empty())
        .map(|targets| {
            columns
                .iter()
                .enumerate()
                .filter(|(_, col)| targets.iter().any(|t| t.eq_ignore_ascii_case(col)))
                .map(|(i, _)| i)
                .collect()
        });

    let mut warnings = Vec::new();
    let dedup_cols = rules.deduplicate_columns.as_deref().unwrap_or(&[]);
    let mut dedup_indices: Vec<usize> = Vec::new();
    for dc in dedup_cols {
        if let Some(pos) = columns.iter().position(|c| c.eq_ignore_ascii_case(dc.trim())) {
            dedup_indices.push(pos);
        } else if !dc.trim().is_empty() {
            warnings.push(format!("去重列 `{dc}` 不在文件表头中，已忽略"));
        }
    }
    let dedup_keep_last = rules
        .deduplicate_keep
        .as_deref()
        .is_some_and(|k| k.trim().eq_ignore_ascii_case("last"));

    let mut stats = DirtyImportCleanStatsDto {
        input_rows: raw_rows.len(),
        ..Default::default()
    };

    let before_preview: Vec<Vec<Value>> = raw_rows
        .iter()
        .take(max_preview_rows)
        .map(|r| r.iter().cloned().map(primitive_value).collect())
        .collect();

    let mut cleaned_rows: Vec<Vec<Value>> = Vec::with_capacity(raw_rows.len());
    for mut row in raw_rows {
        if row.len() < columns.len() {
            row.resize(columns.len(), Value::Null);
        }
        for (col_idx, cell) in row.iter_mut().enumerate() {
            if let Value::String(ref mut s) = cell {
                if trim_ws {
                    let trimmed = s.trim();
                    if trimmed.len() != s.len() {
                        *s = trimmed.to_string();
                        stats.trimmed_cells += 1;
                    }
                }
                if empty_to_null && is_empty_or_null_sentinel(s) {
                    *cell = Value::Null;
                    stats.nullified_cells += 1;
                    continue;
                }
                if strip_currency {
                    if let Some(norm) = normalize_currency_thousands_str(s) {
                        *s = norm;
                        stats.currency_normalized_cells += 1;
                    }
                }
                if normalize_dates {
                    if let Some(iso) = normalize_iso_date_str(s) {
                        *s = iso;
                        stats.date_normalized_cells += 1;
                    }
                }
                match case_mode.as_str() {
                    "upper" => {
                        let up = s.to_uppercase();
                        if up != *s {
                            *s = up;
                            stats.case_changed_cells += 1;
                        }
                    }
                    "lower" => {
                        let low = s.to_lowercase();
                        if low != *s {
                            *s = low;
                            stats.case_changed_cells += 1;
                        }
                    }
                    _ => {}
                }
                if let Some(ref rx) = regex_compiled {
                    let applies = regex_target_indices
                        .as_ref()
                        .is_none_or(|set| set.contains(&col_idx));
                    if applies {
                        let (replaced, hits) = rx.replace_all_counted(s, regex_replacement);
                        if hits > 0 && replaced != *s {
                            *s = replaced;
                            stats.regex_replaced_cells += 1;
                        }
                    }
                }
                if empty_to_null && s.trim().is_empty() {
                    *cell = Value::Null;
                    stats.nullified_cells += 1;
                }
            }
        }
        cleaned_rows.push(row);
    }

    // Deduplication stage (preserving relative order for both `first` and `last`)
    if !dedup_indices.is_empty() {
        let make_key = |row: &[Value]| -> Vec<String> {
            dedup_indices
                .iter()
                .map(|&idx| {
                    row.get(idx)
                        .map(|v| {
                            if v.is_null() {
                                "\0NULL".to_string()
                            } else {
                                value_to_display(v)
                            }
                        })
                        .unwrap_or_else(|| "\0NULL".to_string())
                })
                .collect()
        };

        if dedup_keep_last {
            let mut last_pos: HashMap<Vec<String>, usize> = HashMap::new();
            for (idx, row) in cleaned_rows.iter().enumerate() {
                last_pos.insert(make_key(row), idx);
            }
            let keep_indices: HashSet<usize> = last_pos.into_values().collect();
            let before_len = cleaned_rows.len();
            let mut kept = Vec::with_capacity(keep_indices.len());
            for (idx, row) in cleaned_rows.into_iter().enumerate() {
                if keep_indices.contains(&idx) {
                    kept.push(row);
                }
            }
            stats.deduplicated_rows = before_len.saturating_sub(kept.len());
            cleaned_rows = kept;
        } else {
            let mut seen: HashSet<Vec<String>> = HashSet::new();
            let before_len = cleaned_rows.len();
            cleaned_rows.retain(|row| seen.insert(make_key(row)));
            stats.deduplicated_rows = before_len.saturating_sub(cleaned_rows.len());
        }
    }

    stats.output_rows = cleaned_rows.len();
    let after_preview: Vec<Vec<Value>> = cleaned_rows
        .iter()
        .take(max_preview_rows)
        .map(|r| r.iter().cloned().map(primitive_value).collect())
        .collect();

    Ok((before_preview, after_preview, cleaned_rows, stats, warnings))
}

pub async fn clean_and_preview_import_data(
    state: &AppState,
    request: DirtyImportCleanRequestDto,
) -> Result<DirtyImportCleanResultDto, String> {
    let read_path = state.validate_read_path(&request.file_path)?;
    let write_path = match request
        .apply_to_file_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw) => Some(state.validate_write_path_pub(raw)?),
        None => None,
    };

    let in_format = request
        .format
        .or_else(|| IoFormat::from_extension(&read_path))
        .unwrap_or(IoFormat::Csv);
    let has_headers = request.has_headers.unwrap_or(true);
    let max_preview_rows = request
        .max_preview_rows
        .unwrap_or(50)
        .clamp(1, MAX_WRANGLER_PREVIEW_ROWS);
    let sheet_name = request.sheet_name.clone();
    let rules = request.rules.clone();
    let apply_mode = write_path.is_some();

    let (columns, before_rows, after_rows, stats, warnings, saved_cleaned_path) =
        tokio::task::spawn_blocking(move || -> Result<_, String> {
            let read_cap = if apply_mode {
                Some(MAX_WRANGLER_APPLY_ROWS)
            } else {
                Some(max_preview_rows.max(200))
            };
            let (cols, raw_rows) = read_import_rows_bounded(
                &read_path,
                in_format,
                sheet_name.as_deref(),
                has_headers,
                read_cap,
            )?;
            let (before_preview, after_preview, all_cleaned, stats, mut warns) =
                apply_dirty_data_wrangler_pipeline(&cols, raw_rows, &rules, max_preview_rows)?;

            let saved = if let Some(out_p) = write_path {
                if let Some(parent) = out_p.parent() {
                    if !parent.as_os_str().is_empty() {
                        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                    }
                }
                let out_fmt = IoFormat::from_extension(&out_p).unwrap_or(in_format);
                let mut writer = StreamingExportWriter::create(
                    &out_p,
                    out_fmt,
                    sheet_name.as_deref(),
                    false,
                )
                .map_err(|e| format!("创建清洗输出文件失败: {e}"))?;
                writer
                    .write_header(&cols)
                    .map_err(|e| format!("写入清洗文件表头失败: {e}"))?;
                for row in all_cleaned {
                    writer
                        .write_row(row)
                        .map_err(|e| format!("写入清洗数据行失败: {e}"))?;
                }
                writer
                    .finish()
                    .map_err(|e| format!("完成清洗输出文件失败: {e}"))?;
                Some(normalize_display_path(&out_p))
            } else {
                None
            };

            if apply_mode && stats.input_rows >= MAX_WRANGLER_APPLY_ROWS {
                warns.push(format!(
                    "源文件超过单批清洗上限 ({MAX_WRANGLER_APPLY_ROWS} 行)，已安全截断"
                ));
            }
            Ok((cols, before_preview, after_preview, stats, warns, saved))
        })
        .await
        .map_err(|e| format!("数据清洗任务异常终止: {e}"))??;

    let summary = format!(
        "脏数据清洗完成：输入 {} 行 -> 输出 {} 行（去空白 {} / 置空 {} / 金额规范 {} / 日期规范 {} / 大小写 {} / 正则替换 {} / 去重 {} 行）{}",
        stats.input_rows,
        stats.output_rows,
        stats.trimmed_cells,
        stats.nullified_cells,
        stats.currency_normalized_cells,
        stats.date_normalized_cells,
        stats.case_changed_cells,
        stats.regex_replaced_cells,
        stats.deduplicated_rows,
        saved_cleaned_path
            .as_deref()
            .map(|p| format!("，已写入 {p}"))
            .unwrap_or_default()
    );

    Ok(DirtyImportCleanResultDto {
        columns,
        before_rows,
        after_rows,
        stats,
        saved_cleaned_path,
        warnings,
        summary,
    })
}

// ============================================================================
// 6. PostgreSQL RLS Designer & Transactional Sandbox Simulator (`simulate_pg_rls_policy`)
// ============================================================================

fn validate_rls_expr(raw: &str, label: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(format!("{label} 不能为空"));
    }
    if trimmed.len() > 2_000 {
        return Err(format!("{label} 长度超过安全上限 (2000 字符)"));
    }
    if trimmed.contains(';') || trimmed.contains("--") || trimmed.contains("/*") {
        return Err(format!(
            "安全拦截：{label} 禁止包含语句分隔符 `;` 或 SQL 注释标记"
        ));
    }
    Ok(trimmed.to_string())
}

fn build_pg_rls_ddl(request: &PgRlsPolicySimRequestDto) -> Result<(String, String), String> {
    let table_name = validate_identifier_token(&request.table_name, "目标表名")?;
    let policy_name = validate_identifier_token(&request.policy_name, "策略名称")?;
    let schema_opt = request
        .schema_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| validate_identifier_token(s, "Schema 名称"))
        .transpose()?;
    let scope = request.command_scope.trim().to_ascii_uppercase();
    if !matches!(scope.as_str(), "ALL" | "SELECT" | "INSERT" | "UPDATE" | "DELETE") {
        return Err(format!(
            "不支持的 RLS 作用域 `{scope}`（仅支持 ALL / SELECT / INSERT / UPDATE / DELETE）"
        ));
    }
    let using_expr = validate_rls_expr(&request.using_expr, "USING 表达式")?;
    let with_check_opt = match request
        .with_check_expr
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(wc) => Some(validate_rls_expr(wc, "WITH CHECK 表达式")?),
        None => None,
    };

    let q_tbl = if let Some(ref sc) = schema_opt {
        format!(
            "{}.{}",
            quote_ident(sc, &DbEngineType::PostgreSql),
            quote_ident(&table_name, &DbEngineType::PostgreSql)
        )
    } else {
        quote_ident(&table_name, &DbEngineType::PostgreSql)
    };
    let q_policy = quote_ident(&policy_name, &DbEngineType::PostgreSql);

    let roles_clause = if request.target_roles.is_empty() {
        "PUBLIC".to_string()
    } else {
        let mut out = Vec::with_capacity(request.target_roles.len());
        for role in &request.target_roles {
            let clean = validate_identifier_token(role, "目标角色")?;
            if clean.eq_ignore_ascii_case("PUBLIC") {
                out.push("PUBLIC".to_string());
            } else {
                out.push(quote_ident(&clean, &DbEngineType::PostgreSql));
            }
        }
        out.join(", ")
    };

    let mut ddl_lines = vec![format!("ALTER TABLE {q_tbl} ENABLE ROW LEVEL SECURITY;")];
    if request.force_rls.unwrap_or(false) {
        ddl_lines.push(format!("ALTER TABLE {q_tbl} FORCE ROW LEVEL SECURITY;"));
    }
    ddl_lines.push(format!("DROP POLICY IF EXISTS {q_policy} ON {q_tbl};"));
    let mut create_stmt = format!(
        "CREATE POLICY {q_policy}\n  ON {q_tbl}\n  FOR {scope}\n  TO {roles_clause}\n  USING ({using_expr})"
    );
    if let Some(wc) = with_check_opt {
        create_stmt.push_str(&format!("\n  WITH CHECK ({wc})"));
    }
    create_stmt.push(';');
    ddl_lines.push(create_stmt);

    Ok((ddl_lines.join("\n"), q_tbl))
}

fn build_persona_claims_json(persona: &PgRlsPersonaSpecDto) -> String {
    let mut map = serde_json::Map::new();
    if let Some(tid) = persona.tenant_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        map.insert("tenant_id".to_string(), Value::String(tid.to_string()));
    }
    if let Some(uid) = persona.user_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        map.insert("sub".to_string(), Value::String(uid.to_string()));
        map.insert("user_id".to_string(), Value::String(uid.to_string()));
    }
    if let Some(role) = persona.role_name.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        map.insert("role".to_string(), Value::String(role.to_string()));
    }
    if let Some(extra) = persona
        .extra_claims_json
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if let Ok(Value::Object(extra_map)) = serde_json::from_str::<Value>(extra) {
            for (k, v) in extra_map {
                map.insert(k, v);
            }
        }
    }
    serde_json::to_string(&Value::Object(map)).unwrap_or_else(|_| "{}".to_string())
}

fn resolve_rls_token_value(
    token: &str,
    row: &BTreeMap<String, Value>,
    persona: &PgRlsPersonaSpecDto,
    claims: &serde_json::Map<String, Value>,
) -> Option<String> {
    let t = token.trim();
    if t.is_empty() {
        return None;
    }
    // Single-quoted literal
    if t.starts_with('\'') && t.ends_with('\'') && t.len() >= 2 {
        return Some(t[1..t.len() - 1].replace("''", "'"));
    }
    let low = t.to_ascii_lowercase();
    if low == "current_user" || low == "session_user" {
        return Some(
            persona
                .role_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("PUBLIC")
                .to_string(),
        );
    }
    if low.starts_with("current_setting(") {
        if low.contains("request.jwt.claims") {
            if let Some((_, key_part)) = t.split_once("->>") {
                let claim_key = key_part.trim().trim_matches('\'').trim_matches('"');
                return claims.get(claim_key).map(value_to_display);
            }
            return Some(serde_json::to_string(claims).unwrap_or_default());
        }
        if low.contains("tenant_id") {
            return persona.tenant_id.clone();
        }
        if low.contains("user_id") {
            return persona.user_id.clone();
        }
    }
    if low == "auth.uid()" {
        return persona.user_id.clone();
    }
    if low.starts_with("auth.jwt()") {
        if let Some((_, key_part)) = t.split_once("->>") {
            let claim_key = key_part.trim().trim_matches('\'').trim_matches('"');
            return claims.get(claim_key).map(value_to_display);
        }
    }
    // Strip optional ::type cast suffix
    let base = t.split("::").next().unwrap_or(t).trim().trim_matches('"').trim_matches('`');
    if let Some((_, val)) = row.iter().find(|(k, _)| k.eq_ignore_ascii_case(base)) {
        if val.is_null() {
            return None;
        }
        return Some(value_to_display(val));
    }
    if base.parse::<f64>().is_ok() {
        return Some(base.to_string());
    }
    None
}

fn eval_rls_atomic_clause(
    clause: &str,
    row: &BTreeMap<String, Value>,
    persona: &PgRlsPersonaSpecDto,
    claims: &serde_json::Map<String, Value>,
) -> bool {
    let mut c = clause.trim();
    while c.starts_with('(') && c.ends_with(')') && c.len() >= 2 {
        c = c[1..c.len() - 1].trim();
    }
    if c.eq_ignore_ascii_case("true") || c == "1=1" {
        return true;
    }
    if c.eq_ignore_ascii_case("false") || c == "1=0" {
        return false;
    }

    // Handle `col IN ('a', 'b')`
    let upper = c.to_ascii_uppercase();
    if let Some(in_idx) = upper.find(" IN (") {
        let lhs = &c[..in_idx];
        let rhs_raw = c[in_idx + 5..].trim().trim_end_matches(')');
        let Some(lhs_val) = resolve_rls_token_value(lhs, row, persona, claims) else {
            return false;
        };
        return rhs_raw.split(',').any(|item| {
            resolve_rls_token_value(item, row, persona, claims)
                .is_some_and(|rv| rv.eq_ignore_ascii_case(&lhs_val))
        });
    }

    for (op, is_ne) in [("<>", true), ("!=", true), ("=", false)] {
        if let Some((lhs, rhs)) = c.split_once(op) {
            let lval = resolve_rls_token_value(lhs, row, persona, claims);
            let rval = resolve_rls_token_value(rhs, row, persona, claims);
            return match (lval, rval) {
                (Some(l), Some(r)) => {
                    let eq = l == r;
                    if is_ne { !eq } else { eq }
                }
                _ => false,
            };
        }
    }
    false
}

fn eval_rls_using_fallback(
    using_expr: &str,
    row: &BTreeMap<String, Value>,
    persona: &PgRlsPersonaSpecDto,
) -> bool {
    let claims_str = build_persona_claims_json(persona);
    let claims_map = serde_json::from_str::<Value>(&claims_str)
        .ok()
        .and_then(|v| v.as_object().cloned())
        .unwrap_or_default();

    // Split top-level OR branches, then AND clauses
    let or_branches: Vec<&str> = split_case_insensitive_keyword(using_expr, "OR");
    or_branches.iter().any(|branch| {
        let and_clauses = split_case_insensitive_keyword(branch, "AND");
        and_clauses
            .iter()
            .all(|clause| eval_rls_atomic_clause(clause, row, persona, &claims_map))
    })
}

fn split_case_insensitive_keyword<'a>(input: &'a str, kw: &str) -> Vec<&'a str> {
    let bytes = input.as_bytes();
    let kw_len = kw.len();
    let mut parts = Vec::new();
    let mut last = 0usize;
    let mut in_single = false;
    let mut depth = 0usize;
    let mut i = 0usize;

    while i < bytes.len() {
        let b = bytes[i];
        if b == b'\'' {
            in_single = !in_single;
            i += 1;
            continue;
        }
        if !in_single {
            if b == b'(' {
                depth += 1;
            } else if b == b')' {
                depth = depth.saturating_sub(1);
            } else if depth == 0 && i + kw_len <= bytes.len() {
                let before_ok = i == 0 || bytes[i - 1].is_ascii_whitespace() || bytes[i - 1] == b')';
                let after_ok = i + kw_len == bytes.len()
                    || bytes[i + kw_len].is_ascii_whitespace()
                    || bytes[i + kw_len] == b'(';
                if before_ok
                    && after_ok
                    && input[i..i + kw_len].eq_ignore_ascii_case(kw)
                {
                    parts.push(input[last..i].trim());
                    i += kw_len;
                    last = i;
                    continue;
                }
            }
        }
        i += 1;
    }
    parts.push(input[last..].trim());
    parts.into_iter().filter(|p| !p.is_empty()).collect()
}

pub async fn simulate_pg_rls_policy(
    state: &AppState,
    request: PgRlsPolicySimRequestDto,
) -> Result<PgRlsPolicySimResultDto, String> {
    let (generated_ddl, pg_q_table) = build_pg_rls_ddl(&request)?;
    let mut warnings = Vec::new();
    let mut outcomes = Vec::new();

    let Some(profile_id) = request
        .profile_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        for p in &request.personas {
            outcomes.push(PgRlsPersonaOutcomeDto {
                label: p.label.clone(),
                role_name: p
                    .role_name
                    .clone()
                    .unwrap_or_else(|| "PUBLIC".to_string()),
                tenant_id: p.tenant_id.clone(),
                visible_rows: 0,
                executed_in_sandbox: false,
                sample_rows: Vec::new(),
                note: "仅生成 RLS DDL（未指定数据库连接，未执行实时沙盒模拟）".to_string(),
            });
        }
        return Ok(PgRlsPolicySimResultDto {
            generated_ddl,
            rolled_back_cleanly: true,
            outcomes,
            warnings,
            summary: format!(
                "已生成 `{}` 的 PostgreSQL 行级安全策略 DDL（仅预览模式）",
                request.table_name
            ),
        });
    };

    let sandbox_sid = format!("rls_sim_{}", Uuid::new_v4());
    let (profile, backend) = state
        .resolve_backend_for_session(profile_id, None, Some(sandbox_sid.clone()))
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let sandbox_cache_key = build_session_cache_key(&profile, Some(&sandbox_sid));
    let engine = profile.db_type.clone();
    let db_name = request
        .database
        .as_deref()
        .map(str::trim)
        .unwrap_or("")
        .to_string();
    let db_opt = if db_name.is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    let is_pg_family = matches!(
        engine,
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase
    );

    let mut rolled_back_cleanly = true;

    if is_pg_family {
        let tx_status = backend.transaction_status().await.unwrap_or_default();
        let prev_manual = tx_status.manual_mode;
        if backend.set_manual_transaction(true).await.is_err() {
            let _ = state
                .remove_exact_active_backend_key(&sandbox_cache_key)
                .await;
            return Err("无法开启 PostgreSQL 事务回滚沙盒，已中止 RLS 模拟".to_string());
        }

        let mut ddl_failed: Option<String> = None;
        for stmt in split_sql_statements_for_dialect(&generated_ddl, &engine) {
            let s = stmt.trim();
            if s.is_empty() {
                continue;
            }
            if let Err(e) = exec_sandbox_statement(&backend, db_opt, s).await {
                ddl_failed = Some(state.redactor.redact_text(&e));
                break;
            }
        }

        if let Some(err) = ddl_failed {
            if backend.rollback_transaction().await.is_err() {
                rolled_back_cleanly = false;
            }
            let _ = backend.set_manual_transaction(prev_manual).await;
            let _ = state
                .remove_exact_active_backend_key(&sandbox_cache_key)
                .await;
            warnings.push(format!("在事务沙盒中应用策略 DDL 失败（已回滚）: {err}"));
            for p in &request.personas {
                outcomes.push(PgRlsPersonaOutcomeDto {
                    label: p.label.clone(),
                    role_name: p
                        .role_name
                        .clone()
                        .unwrap_or_else(|| "PUBLIC".to_string()),
                    tenant_id: p.tenant_id.clone(),
                    visible_rows: 0,
                    executed_in_sandbox: false,
                    sample_rows: Vec::new(),
                    note: format!("沙盒应用策略失败: {err}"),
                });
            }
            return Ok(PgRlsPolicySimResultDto {
                generated_ddl,
                rolled_back_cleanly,
                outcomes,
                warnings,
                summary: format!("RLS 沙盒模拟已安全回滚（策略初始化失败: {err}）"),
            });
        }

        for (idx, persona) in request.personas.iter().enumerate() {
            let sp_name = format!("pacer_rls_p_{idx}");
            let role_label = persona
                .role_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("PUBLIC")
                .to_string();
            let _ = exec_sandbox_statement(&backend, db_opt, &format!("SAVEPOINT {sp_name}")).await;

            let mut step_note = String::from("PostgreSQL 事务回滚沙盒实测");
            let mut setup_ok = true;

            if let Some(tid) = persona.tenant_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                let sql = format!(
                    "SELECT set_config('app.tenant_id', {}, true)",
                    sql_literal(&Value::String(tid.to_string()), &DbEngineType::PostgreSql)
                );
                if let Err(e) = exec_sandbox_statement(&backend, db_opt, &sql).await {
                    setup_ok = false;
                    step_note = format!("设置 app.tenant_id 失败: {}", state.redactor.redact_text(&e));
                }
            }
            if setup_ok {
                if let Some(uid) = persona.user_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
                    let sql = format!(
                        "SELECT set_config('app.user_id', {}, true)",
                        sql_literal(&Value::String(uid.to_string()), &DbEngineType::PostgreSql)
                    );
                    let _ = exec_sandbox_statement(&backend, db_opt, &sql).await;
                }
                let claims_json = build_persona_claims_json(persona);
                let claims_sql = format!(
                    "SELECT set_config('request.jwt.claims', {}, true)",
                    sql_literal(&Value::String(claims_json), &DbEngineType::PostgreSql)
                );
                let _ = exec_sandbox_statement(&backend, db_opt, &claims_sql).await;

                if !role_label.eq_ignore_ascii_case("PUBLIC") {
                    if let Ok(clean_role) = validate_identifier_token(&role_label, "角色名") {
                        let role_sql = format!(
                            "SET LOCAL ROLE {}",
                            quote_ident(&clean_role, &DbEngineType::PostgreSql)
                        );
                        if let Err(e) = exec_sandbox_statement(&backend, db_opt, &role_sql).await {
                            warnings.push(format!(
                                "角色 `{clean_role}` 切换受限，已保留当前会话角色并继续会话变量测试: {}",
                                state.redactor.redact_text(&e)
                            ));
                            step_note = format!(
                                "SET LOCAL ROLE `{clean_role}` 不可用，已回退至当前角色 + set_config 变量评估"
                            );
                            let _ = exec_sandbox_statement(
                                &backend,
                                db_opt,
                                &format!("ROLLBACK TO SAVEPOINT {sp_name}"),
                            )
                            .await;
                            // Re-apply session config after savepoint rollback
                            if let Some(tid) =
                                persona.tenant_id.as_deref().map(str::trim).filter(|s| !s.is_empty())
                            {
                                let sql = format!(
                                    "SELECT set_config('app.tenant_id', {}, true)",
                                    sql_literal(
                                        &Value::String(tid.to_string()),
                                        &DbEngineType::PostgreSql
                                    )
                                );
                                let _ = exec_sandbox_statement(&backend, db_opt, &sql).await;
                            }
                            let _ = exec_sandbox_statement(&backend, db_opt, &claims_sql).await;
                        }
                    }
                }
            }

            let mut visible_rows = 0usize;
            let mut sample_rows = Vec::new();
            if setup_ok {
                let probe_sql = format!("SELECT * FROM {pg_q_table} LIMIT 200");
                match run_collect_rows_capped(&backend, db_opt, &probe_sql, 200, 10).await {
                    Ok((cols, rows)) => {
                        visible_rows = rows.len();
                        for r in rows.into_iter().take(MAX_RLS_SAMPLE_ROWS) {
                            sample_rows.push(
                                cols.iter()
                                    .map(|c| {
                                        sanitize_cell_primitive(
                                            state,
                                            c,
                                            r.get(c).unwrap_or(&Value::Null),
                                        )
                                    })
                                    .collect(),
                            );
                        }
                    }
                    Err(e) => {
                        step_note = format!("沙盒查询受限: {}", state.redactor.redact_text(&e));
                    }
                }
            }

            let _ = exec_sandbox_statement(
                &backend,
                db_opt,
                &format!("ROLLBACK TO SAVEPOINT {sp_name}"),
            )
            .await;
            let _ = exec_sandbox_statement(
                &backend,
                db_opt,
                &format!("RELEASE SAVEPOINT {sp_name}"),
            )
            .await;

            outcomes.push(PgRlsPersonaOutcomeDto {
                label: persona.label.clone(),
                role_name: role_label,
                tenant_id: persona.tenant_id.clone(),
                visible_rows,
                executed_in_sandbox: setup_ok,
                sample_rows,
                note: step_note,
            });
        }

        if backend.rollback_transaction().await.is_err() {
            rolled_back_cleanly = false;
        }
        let _ = backend.set_manual_transaction(prev_manual).await;
    } else {
        // Clean local transactional sandbox fallback for SQLite / MySQL / non-PG test DBs
        warnings.push(format!(
            "当前连接引擎为 `{}`（非 PostgreSQL），已自动切换至本地只读事务沙盒策略仿真引擎；生成的 DDL 仍为标准 PostgreSQL 语法",
            engine.as_pacer_db_type()
        ));

        let table_req = validate_identifier_token(&request.table_name, "目标表名")?;
        let tables_catalog = backend.list_tables(&db_name).await.unwrap_or_default();
        let canonical_table = if !tables_catalog.is_empty() {
            tables_catalog
                .iter()
                .find(|t| t.name == table_req)
                .or_else(|| {
                    tables_catalog
                        .iter()
                        .find(|t| t.name.eq_ignore_ascii_case(&table_req))
                })
                .map(|t| t.name.clone())
                .ok_or_else(|| format!("安全拦截：目标表 `{table_req}` 不在当前数据库表清单中"))?
        } else {
            table_req
        };

        let tx_status = backend.transaction_status().await.unwrap_or_default();
        let prev_manual = tx_status.manual_mode;
        if tx_status.supported {
            let _ = backend.set_manual_transaction(true).await;
        }

        let q_tbl = quote_table(&db_name, &canonical_table, &engine);
        let fetch_sql = match engine {
            DbEngineType::SqlServer => format!("SELECT TOP 500 * FROM {q_tbl}"),
            DbEngineType::Oracle | DbEngineType::Dameng => {
                format!("SELECT * FROM {q_tbl} FETCH FIRST 500 ROWS ONLY")
            }
            _ => format!("SELECT * FROM {q_tbl} LIMIT 500"),
        };

        let (cols, all_rows) = run_collect_rows_capped(&backend, db_opt, &fetch_sql, 500, 15)
            .await
            .map_err(|e| state.redactor.redact_text(&e))?;

        if tx_status.supported {
            if backend.rollback_transaction().await.is_err() {
                rolled_back_cleanly = false;
            }
            let _ = backend.set_manual_transaction(prev_manual).await;
        }

        for persona in &request.personas {
            let role_label = persona
                .role_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("PUBLIC")
                .to_string();
            let role_applies = request.target_roles.is_empty()
                || request.target_roles.iter().any(|r| {
                    r.eq_ignore_ascii_case("PUBLIC") || r.eq_ignore_ascii_case(&role_label)
                });

            let matched: Vec<&BTreeMap<String, Value>> = if !role_applies {
                Vec::new()
            } else {
                all_rows
                    .iter()
                    .filter(|row| eval_rls_using_fallback(&request.using_expr, row, persona))
                    .collect()
            };

            let sample_rows: Vec<Vec<Value>> = matched
                .iter()
                .take(MAX_RLS_SAMPLE_ROWS)
                .map(|r| {
                    cols.iter()
                        .map(|c| sanitize_cell_primitive(state, c, r.get(c).unwrap_or(&Value::Null)))
                        .collect()
                })
                .collect();

            outcomes.push(PgRlsPersonaOutcomeDto {
                label: persona.label.clone(),
                role_name: role_label.clone(),
                tenant_id: persona.tenant_id.clone(),
                visible_rows: matched.len(),
                executed_in_sandbox: true,
                sample_rows,
                note: if role_applies {
                    format!(
                        "沙盒仿真完成：从 {} 条样本行中匹配可见 {} 行（严格无写入回滚）",
                        all_rows.len(),
                        matched.len()
                    )
                } else {
                    format!("角色 `{role_label}` 不在策略目标角色范围内，默认隔离为 0 行可见")
                },
            });
        }
    }

    let _ = state
        .remove_exact_active_backend_key(&sandbox_cache_key)
        .await;

    let summary = format!(
        "RLS 策略 `{}` 沙盒模拟完成：评估 {} 个身份视角，事务回滚状态：{}",
        request.policy_name,
        outcomes.len(),
        if rolled_back_cleanly {
            "已干净回滚"
        } else {
            "存在回滚告警"
        }
    );

    Ok(PgRlsPolicySimResultDto {
        generated_ddl,
        rolled_back_cleanly,
        outcomes,
        warnings,
        summary,
    })
}

// ============================================================================
// 7. Execution Plan Regression Detector & Hint Pinner (`detect_plan_regression_studio`)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PersistedPlanBaseline {
    entry: StudioPlanBaselineEntryDto,
    #[serde(default)]
    baseline_join_order: Vec<String>,
}

fn load_plan_baselines(storage_dir: &Path) -> Vec<PersistedPlanBaseline> {
    let path = storage_dir.join(PLAN_BASELINES_FILE);
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<PersistedPlanBaseline>>(&raw).unwrap_or_default()
}

fn save_plan_baselines(storage_dir: &Path, items: &[PersistedPlanBaseline]) -> Result<(), String> {
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let payload = serde_json::to_string_pretty(items).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&storage_dir.join(PLAN_BASELINES_FILE), payload.as_bytes())
}

pub fn normalize_sql_fingerprint(sql: &str) -> String {
    let mut normalized = String::with_capacity(sql.len());
    let chars: Vec<char> = sql.chars().collect();
    let mut i = 0usize;
    let mut prev_space = true;

    while i < chars.len() {
        let ch = chars[i];
        // Skip single-quoted string literals -> `?`
        if ch == '\'' {
            i += 1;
            while i < chars.len() {
                if chars[i] == '\'' {
                    if i + 1 < chars.len() && chars[i + 1] == '\'' {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                i += 1;
            }
            if !prev_space {
                normalized.push(' ');
            }
            normalized.push('?');
            prev_space = false;
            continue;
        }
        // Skip `--` line comments
        if ch == '-' && i + 1 < chars.len() && chars[i + 1] == '-' {
            while i < chars.len() && chars[i] != '\n' {
                i += 1;
            }
            continue;
        }
        // Skip `/* ... */` block comments
        if ch == '/' && i + 1 < chars.len() && chars[i + 1] == '*' {
            i += 2;
            while i + 1 < chars.len() && !(chars[i] == '*' && chars[i + 1] == '/') {
                i += 1;
            }
            i = (i + 2).min(chars.len());
            continue;
        }
        // Collapse numeric literals
        if ch.is_ascii_digit() && (i == 0 || !chars[i - 1].is_ascii_alphanumeric() && chars[i - 1] != '_') {
            while i < chars.len() && (chars[i].is_ascii_digit() || chars[i] == '.') {
                i += 1;
            }
            normalized.push('?');
            prev_space = false;
            continue;
        }
        if ch.is_whitespace() {
            if !prev_space {
                normalized.push(' ');
                prev_space = true;
            }
            i += 1;
            continue;
        }
        normalized.push(ch.to_ascii_lowercase());
        prev_space = false;
        i += 1;
    }

    let trimmed = normalized.trim().trim_end_matches(';').trim();
    let mut hasher = Sha256::new();
    hasher.update(trimmed.as_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        use std::fmt::Write as _;
        let _ = write!(hex, "{b:02x}");
    }
    hex
}

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedExplainSummary {
    pub access_type: String,
    pub cost: f64,
    pub join_order: Vec<String>,
}

fn is_indexed_access(access_type: &str) -> bool {
    matches!(
        access_type,
        "INDEX_SCAN" | "INDEX_SEEK" | "PK_LOOKUP" | "COVERING_INDEX"
    )
}

pub fn classify_plan_regression(
    baseline_access: &str,
    baseline_cost: f64,
    baseline_join_order: &[String],
    latest_access: &str,
    latest_cost: f64,
    latest_join_order: &[String],
) -> String {
    if is_indexed_access(baseline_access) && latest_access == "FULL_SCAN" {
        return "INDEX_TO_FULL_SCAN".to_string();
    }
    if baseline_join_order.len() >= 2
        && latest_join_order.len() >= 2
        && baseline_join_order != latest_join_order
    {
        return "JOIN_ORDER_FLIP".to_string();
    }
    if baseline_cost > 0.0 && latest_cost >= baseline_cost * 3.0 {
        return "COST_SPIKE_3X".to_string();
    }
    "NONE".to_string()
}

pub fn summarize_explain_result(explain: &ExplainResult, engine: &DbEngineType) -> ParsedExplainSummary {
    let mut cost = 0.0f64;
    let mut join_order = Vec::new();

    let access_type = match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            let mut saw_full = false;
            let mut saw_idx = false;
            let mut saw_pk = false;
            for row in &explain.rows {
                if let Some(t) = row.get("table").map(value_to_display).filter(|s| !s.is_empty()) {
                    if !join_order.contains(&t) {
                        join_order.push(t);
                    }
                }
                let ty = row
                    .get("type")
                    .or_else(|| row.get("access_type"))
                    .map(value_to_display)
                    .unwrap_or_default()
                    .to_ascii_lowercase();
                if ty == "all" {
                    saw_full = true;
                } else if matches!(ty.as_str(), "const" | "system" | "eq_ref") {
                    saw_pk = true;
                } else if matches!(ty.as_str(), "ref" | "range" | "index" | "index_merge") {
                    saw_idx = true;
                }
                let rows_est = row
                    .get("rows")
                    .and_then(|v| v.as_f64().or_else(|| value_to_display(v).parse::<f64>().ok()))
                    .unwrap_or(1.0);
                cost += rows_est.max(1.0);
            }
            if saw_full {
                "FULL_SCAN"
            } else if saw_idx {
                "INDEX_SCAN"
            } else if saw_pk {
                "PK_LOOKUP"
            } else {
                "UNKNOWN"
            }
            .to_string()
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let mut saw_seq = false;
            let mut saw_idx_only = false;
            let mut saw_idx = false;
            for row in &explain.rows {
                for v in row.values() {
                    let line = value_to_display(v);
                    if line.contains("Seq Scan on ") {
                        saw_seq = true;
                        if let Some(tbl) = line
                            .split("Seq Scan on ")
                            .nth(1)
                            .and_then(|rest| rest.split_whitespace().next())
                        {
                            if !join_order.iter().any(|x| x == tbl) {
                                join_order.push(tbl.to_string());
                            }
                        }
                    } else if line.contains("Index Only Scan") {
                        saw_idx_only = true;
                    } else if line.contains("Index Scan") || line.contains("Bitmap Index Scan") {
                        saw_idx = true;
                    }
                    if let Some(rest) = line.split(" on ").nth(1) {
                        if let Some(tbl) = rest.split_whitespace().next() {
                            if !tbl.starts_with('(') && !join_order.iter().any(|x| x == tbl) {
                                join_order.push(tbl.to_string());
                            }
                        }
                    }
                    if let Some(cpos) = line.find("cost=") {
                        let tail = &line[cpos + 5..];
                        if let Some((_, hi_rest)) = tail.split_once("..") {
                            let num_str: String = hi_rest
                                .chars()
                                .take_while(|c| c.is_ascii_digit() || *c == '.')
                                .collect();
                            if let Ok(cval) = num_str.parse::<f64>() {
                                if cval > cost {
                                    cost = cval;
                                }
                            }
                        }
                    }
                }
            }
            if saw_seq {
                "FULL_SCAN"
            } else if saw_idx_only {
                "COVERING_INDEX"
            } else if saw_idx {
                "INDEX_SCAN"
            } else {
                "UNKNOWN"
            }
            .to_string()
        }
        _ => {
            // SQLite EXPLAIN QUERY PLAN / Generic text EXPLAIN
            let mut saw_scan = false;
            let mut saw_pk = false;
            let mut saw_cov = false;
            let mut saw_idx = false;
            for row in &explain.rows {
                let text = row
                    .get("detail")
                    .or_else(|| row.values().last())
                    .map(value_to_display)
                    .unwrap_or_default();
                let upper = text.to_ascii_uppercase();
                if upper.contains("SCAN ") && !upper.contains("SEARCH ") {
                    saw_scan = true;
                    cost += 1000.0;
                    if let Some(tbl) = text
                        .split_whitespace()
                        .skip_while(|w| !w.eq_ignore_ascii_case("SCAN"))
                        .nth(1)
                    {
                        let clean = tbl.trim_matches(|c| matches!(c, '"' | '`' | ','));
                        if !clean.eq_ignore_ascii_case("TABLE") && !join_order.contains(&clean.to_string()) {
                            join_order.push(clean.to_string());
                        } else if clean.eq_ignore_ascii_case("TABLE") {
                            if let Some(real_tbl) = text
                                .split_whitespace()
                                .skip_while(|w| !w.eq_ignore_ascii_case("TABLE"))
                                .nth(1)
                            {
                                let ct = real_tbl.trim_matches(|c| matches!(c, '"' | '`' | ','));
                                if !join_order.contains(&ct.to_string()) {
                                    join_order.push(ct.to_string());
                                }
                            }
                        }
                    }
                } else if upper.contains("SEARCH ") {
                    if upper.contains("INTEGER PRIMARY KEY") || upper.contains("PRIMARY KEY") {
                        saw_pk = true;
                        cost += 5.0;
                    } else if upper.contains("COVERING INDEX") {
                        saw_cov = true;
                        cost += 15.0;
                    } else if upper.contains("INDEX") {
                        saw_idx = true;
                        cost += 25.0;
                    } else {
                        cost += 50.0;
                    }
                    let mut iter = text.split_whitespace().skip_while(|w| !w.eq_ignore_ascii_case("SEARCH"));
                    let _ = iter.next();
                    if let Some(mut tbl) = iter.next() {
                        if tbl.eq_ignore_ascii_case("TABLE") {
                            tbl = iter.next().unwrap_or("");
                        }
                        let clean = tbl.trim_matches(|c| matches!(c, '"' | '`' | ','));
                        if !clean.is_empty() && !join_order.contains(&clean.to_string()) {
                            join_order.push(clean.to_string());
                        }
                    }
                }
            }
            if cost <= 0.0 {
                cost = (explain.rows.len().max(1) as f64) * 10.0;
            }
            if saw_scan {
                "FULL_SCAN"
            } else if saw_cov {
                "COVERING_INDEX"
            } else if saw_idx {
                "INDEX_SCAN"
            } else if saw_pk {
                "PK_LOOKUP"
            } else {
                "UNKNOWN"
            }
            .to_string()
        }
    };

    ParsedExplainSummary {
        access_type,
        cost: (cost * 100.0).round() / 100.0,
        join_order,
    }
}

pub fn build_optimizer_pin_hint_sql(
    sql: &str,
    engine: &DbEngineType,
    table_name: &str,
    index_name: &str,
) -> String {
    let trimmed = sql.trim();
    let tbl = table_name.trim();
    let idx = index_name.trim();
    if tbl.is_empty() || idx.is_empty() {
        return trimmed.to_string();
    }
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase
        | DbEngineType::Oracle
        | DbEngineType::Dameng => {
            if trimmed.len() >= 6 && trimmed[..6].eq_ignore_ascii_case("SELECT") {
                format!("SELECT /*+ INDEX({tbl} {idx}) */{}", &trimmed[6..])
            } else {
                format!("/*+ INDEX({tbl} {idx}) */\n{trimmed}")
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            format!("/*+ IndexScan({tbl} {idx}) */\n{trimmed}")
        }
        DbEngineType::SqlServer => {
            format!("{trimmed}\n-- Hint: FROM [{tbl}] WITH (INDEX([{idx}]))")
        }
        DbEngineType::Sqlite => {
            format!(
                "/*+ INDEX({tbl} {idx}) */\n{}",
                trimmed.replacen(
                    &format!("FROM {tbl}"),
                    &format!("FROM {tbl} INDEXED BY \"{idx}\""),
                    1
                )
            )
        }
        _ => format!("/*+ INDEX({tbl} {idx}) */\n{trimmed}"),
    }
}

pub async fn detect_plan_regression_studio(
    state: &AppState,
    request: StudioPlanRegressionRequestDto,
) -> Result<StudioPlanRegressionResultDto, String> {
    let action = request.action.trim().to_ascii_lowercase();
    let mut persisted = load_plan_baselines(&state.storage_dir);

    if action == "list" {
        let db_filter = request.database.trim();
        let baselines: Vec<StudioPlanBaselineEntryDto> = persisted
            .iter()
            .filter(|p| db_filter.is_empty() || p.entry.database.eq_ignore_ascii_case(db_filter))
            .map(|p| p.entry.clone())
            .collect();
        let summary = format!("已加载 {} 条执行计划基线记录", baselines.len());
        return Ok(StudioPlanRegressionResultDto {
            action,
            current_fingerprint: String::new(),
            regression_type: "NONE".to_string(),
            baseline_cost: 0.0,
            latest_cost: 0.0,
            pinned_hint_sql: String::new(),
            baselines,
            summary,
        });
    }

    if !matches!(action.as_str(), "check" | "save_baseline" | "pin_hint") {
        return Err(format!(
            "不支持的 action `{}`（仅支持 check / save_baseline / list / pin_hint）",
            request.action
        ));
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = &profile.db_type;
    let clean_sql = validate_single_readonly_sql(&request.sql, engine)?;
    let fingerprint = normalize_sql_fingerprint(&clean_sql);

    let explain_res = backend
        .explain(request.database.trim(), &clean_sql)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    if !explain_res.success {
        return Err(state.redactor.redact_text(
            explain_res
                .error_message
                .as_deref()
                .unwrap_or("执行计划获取失败"),
        ));
    }

    let parsed_plan = summarize_explain_result(&explain_res, engine);
    let primary_table = parsed_plan
        .join_order
        .first()
        .cloned()
        .or_else(|| extract_lexical_tables(&clean_sql).into_iter().next())
        .unwrap_or_else(|| "target_table".to_string());

    let preferred_index = match request
        .preferred_index
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(idx) => validate_identifier_token(idx, "索引名称")?,
        None => {
            let indexes = backend
                .list_indexes(request.database.trim(), &primary_table)
                .await
                .unwrap_or_default();
            indexes
                .first()
                .map(|i| i.name.clone())
                .unwrap_or_else(|| format!("idx_{primary_table}_primary"))
        }
    };

    let pinned_hint_sql =
        build_optimizer_pin_hint_sql(&clean_sql, engine, &primary_table, &preferred_index);
    let now_str = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();

    let (regression_type, baseline_cost, latest_cost, summary) = match action.as_str() {
        "save_baseline" => {
            let entry = StudioPlanBaselineEntryDto {
                fingerprint: fingerprint.clone(),
                database: request.database.trim().to_string(),
                sample_sql: collapse_sql_preview(&clean_sql, 240),
                baseline_access_type: parsed_plan.access_type.clone(),
                baseline_cost: parsed_plan.cost,
                latest_access_type: parsed_plan.access_type.clone(),
                latest_cost: parsed_plan.cost,
                regression_type: "NONE".to_string(),
                pinned_hint_sql: Some(pinned_hint_sql.clone()),
                updated_at: now_str,
            };
            if let Some(existing) = persisted
                .iter_mut()
                .find(|p| p.entry.fingerprint == fingerprint)
            {
                existing.entry = entry;
                existing.baseline_join_order = parsed_plan.join_order.clone();
            } else {
                persisted.insert(
                    0,
                    PersistedPlanBaseline {
                        entry,
                        baseline_join_order: parsed_plan.join_order.clone(),
                    },
                );
            }
            if persisted.len() > 200 {
                persisted.truncate(200);
            }
            save_plan_baselines(&state.storage_dir, &persisted)?;
            (
                "NONE".to_string(),
                parsed_plan.cost,
                parsed_plan.cost,
                format!(
                    "已保存指纹 `{fingerprint}` 的执行计划基线：访问方式 {}，预估代价 {}",
                    parsed_plan.access_type, parsed_plan.cost
                ),
            )
        }
        "pin_hint" => {
            let mut base_cost = parsed_plan.cost;
            let mut reg = "NONE".to_string();
            if let Some(existing) = persisted
                .iter_mut()
                .find(|p| p.entry.fingerprint == fingerprint)
            {
                base_cost = existing.entry.baseline_cost;
                reg = existing.entry.regression_type.clone();
                existing.entry.pinned_hint_sql = Some(pinned_hint_sql.clone());
                existing.entry.updated_at = now_str;
                save_plan_baselines(&state.storage_dir, &persisted)?;
            }
            (
                reg,
                base_cost,
                parsed_plan.cost,
                format!(
                    "已为表 `{primary_table}` 生成索引固定提示（索引 `{preferred_index}`）"
                ),
            )
        }
        _ => {
            // action == "check"
            if let Some(existing) = persisted
                .iter_mut()
                .find(|p| p.entry.fingerprint == fingerprint)
            {
                let reg = classify_plan_regression(
                    &existing.entry.baseline_access_type,
                    existing.entry.baseline_cost,
                    &existing.baseline_join_order,
                    &parsed_plan.access_type,
                    parsed_plan.cost,
                    &parsed_plan.join_order,
                );
                let base_cost = existing.entry.baseline_cost;
                existing.entry.latest_access_type = parsed_plan.access_type.clone();
                existing.entry.latest_cost = parsed_plan.cost;
                existing.entry.regression_type = reg.clone();
                existing.entry.updated_at = now_str;
                if reg != "NONE" {
                    existing.entry.pinned_hint_sql = Some(pinned_hint_sql.clone());
                }
                let base_acc = existing.entry.baseline_access_type.clone();
                save_plan_baselines(&state.storage_dir, &persisted)?;
                let msg = if reg == "NONE" {
                    format!(
                        "执行计划稳定（指纹 `{fingerprint}`）：基线 {base_acc} ({base_cost}) -> 当前 {} ({})",
                        parsed_plan.access_type, parsed_plan.cost
                    )
                } else {
                    format!(
                        "检测到执行计划退化 [{reg}]（指纹 `{fingerprint}`）：基线 {base_acc} ({base_cost}) -> 当前 {} ({})，已生成优化器固定提示",
                        parsed_plan.access_type, parsed_plan.cost
                    )
                };
                (reg, base_cost, parsed_plan.cost, msg)
            } else {
                (
                    "NONE".to_string(),
                    parsed_plan.cost,
                    parsed_plan.cost,
                    format!(
                        "尚未记录指纹 `{fingerprint}` 的历史基线；当前访问方式 {}，代价 {}，可点击保存基线",
                        parsed_plan.access_type, parsed_plan.cost
                    ),
                )
            }
        }
    };

    let baselines: Vec<StudioPlanBaselineEntryDto> =
        persisted.into_iter().map(|p| p.entry).collect();

    Ok(StudioPlanRegressionResultDto {
        action,
        current_fingerprint: fingerprint,
        regression_type,
        baseline_cost,
        latest_cost,
        pinned_hint_sql,
        baselines,
        summary,
    })
}

// ============================================================================
// 8. Policy-as-Code Custom SQL Audit DSL Engine (`evaluate_custom_policy_dsl_studio`)
// ============================================================================

fn extract_varchar_len(dt: &DataType) -> Option<u64> {
    match dt {
        DataType::Varchar(Some(len))
        | DataType::Nvarchar(Some(len))
        | DataType::CharacterVarying(Some(len))
        | DataType::CharVarying(Some(len)) => match len {
            sqlparser::ast::CharacterLength::IntegerLength { length, .. } => Some(*length),
            sqlparser::ast::CharacterLength::Max => Some(u64::MAX),
        },
        _ => {
            let s = dt.to_string().to_ascii_uppercase();
            for prefix in ["VARCHAR2(", "VARCHAR(", "NVARCHAR(", "CHARACTER VARYING("] {
                if let Some(rest) = s.strip_prefix(prefix) {
                    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
                    if let Ok(n) = digits.parse::<u64>() {
                        return Some(n);
                    }
                }
            }
            None
        }
    }
}

fn collect_in_list_sizes(expr: &Expr, out: &mut Vec<usize>) {
    match expr {
        Expr::InList { expr: lhs, list, .. } => {
            out.push(list.len());
            collect_in_list_sizes(lhs, out);
            for item in list {
                collect_in_list_sizes(item, out);
            }
        }
        Expr::BinaryOp { left, right, .. } => {
            collect_in_list_sizes(left, out);
            collect_in_list_sizes(right, out);
        }
        Expr::UnaryOp { expr: inner, .. }
        | Expr::Nested(inner)
        | Expr::IsNull(inner)
        | Expr::IsNotNull(inner) => collect_in_list_sizes(inner, out),
        Expr::Subquery(q) | Expr::Exists { subquery: q, .. } => {
            collect_in_list_sizes_in_query(q, out);
        }
        Expr::InSubquery {
            expr: lhs,
            subquery,
            ..
        } => {
            collect_in_list_sizes(lhs, out);
            collect_in_list_sizes_in_query(subquery, out);
        }
        _ => {}
    }
}

fn collect_in_list_sizes_in_query(query: &Query, out: &mut Vec<usize>) {
    if let Some(ref w) = query.with {
        for cte in &w.cte_tables {
            collect_in_list_sizes_in_query(&cte.query, out);
        }
    }
    match query.body.as_ref() {
        SetExpr::Select(sel) => {
            if let Some(ref s) = sel.selection {
                collect_in_list_sizes(s, out);
            }
            if let Some(ref h) = sel.having {
                collect_in_list_sizes(h, out);
            }
        }
        SetExpr::Query(inner) => collect_in_list_sizes_in_query(inner, out),
        SetExpr::SetOperation { left, right, .. } => {
            if let SetExpr::Select(s) = left.as_ref() {
                if let Some(ref sel) = s.selection {
                    collect_in_list_sizes(sel, out);
                }
            }
            if let SetExpr::Select(s) = right.as_ref() {
                if let Some(ref sel) = s.selection {
                    collect_in_list_sizes(sel, out);
                }
            }
        }
        _ => {}
    }
}

fn has_select_star(query: &Query) -> bool {
    match query.body.as_ref() {
        SetExpr::Select(sel) => sel.projection.iter().any(|p| {
            matches!(
                p,
                SelectItem::Wildcard(_) | SelectItem::QualifiedWildcard(_, _)
            )
        }),
        SetExpr::Query(inner) => has_select_star(inner),
        SetExpr::SetOperation { left, right, .. } => {
            matches!(left.as_ref(), SetExpr::Select(s) if s.projection.iter().any(|p| matches!(p, SelectItem::Wildcard(_) | SelectItem::QualifiedWildcard(_, _))))
                || matches!(right.as_ref(), SetExpr::Select(s) if s.projection.iter().any(|p| matches!(p, SelectItem::Wildcard(_) | SelectItem::QualifiedWildcard(_, _))))
        }
        _ => false,
    }
}

fn has_cross_join(query: &Query) -> bool {
    match query.body.as_ref() {
        SetExpr::Select(sel) => sel.from.iter().any(|twj| {
            twj.joins
                .iter()
                .any(|j| matches!(j.join_operator, JoinOperator::CrossJoin))
        }),
        SetExpr::Query(inner) => has_cross_join(inner),
        _ => false,
    }
}

fn evaluate_policy_rules_on_sql(
    sql: &str,
    engine: &DbEngineType,
    rules: &[StudioPolicyDslRuleSpecDto],
) -> Result<Vec<StudioPolicyDslViolationDto>, String> {
    let dialect = dialect_for_engine(engine);
    let raw_stmts = split_sql_statements_for_dialect(sql, engine);
    let mut parsed_stmts: Vec<(usize, String, Option<Statement>)> = Vec::new();
    let mut cursor = 0usize;

    for raw in raw_stmts {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (line, _) = span_lines_in_source(sql, trimmed, &mut cursor);
        let ast = Parser::parse_sql(dialect.as_ref(), trimmed)
            .ok()
            .and_then(|mut v| if v.is_empty() { None } else { Some(v.remove(0)) });
        parsed_stmts.push((line, trimmed.to_string(), ast));
    }

    // Pre-collect COMMENT ON TABLE / COMMENT ON COLUMN statements for PG/Oracle
    let mut commented_tables: HashSet<String> = HashSet::new();
    let mut commented_columns: HashSet<(String, String)> = HashSet::new();
    for (_, raw_stmt, ast_opt) in &parsed_stmts {
        if let Some(Statement::Comment {
            object_type,
            object_name,
            comment: Some(text),
            ..
        }) = ast_opt
        {
            if !text.trim().is_empty() {
                let kind_up = format!("{object_type:?}").to_ascii_uppercase();
                if kind_up.contains("TABLE") {
                    commented_tables.insert(last_ident_of_obj_name(object_name).to_ascii_lowercase());
                } else if kind_up.contains("COLUMN") && object_name.0.len() >= 2 {
                    let col = object_name.0[object_name.0.len() - 1]
                        .value
                        .to_ascii_lowercase();
                    let tbl = object_name.0[object_name.0.len() - 2]
                        .value
                        .to_ascii_lowercase();
                    commented_columns.insert((tbl, col));
                }
            }
        } else {
            let up = raw_stmt.to_ascii_uppercase();
            if up.starts_with("COMMENT ON TABLE ") {
                if let Some(tbl) = raw_stmt.split_whitespace().nth(3) {
                    commented_tables.insert(
                        tbl.split('.')
                            .next_back()
                            .unwrap_or(tbl)
                            .trim_matches(|c| matches!(c, '"' | '`'))
                            .to_ascii_lowercase(),
                    );
                }
            }
        }
    }

    let mut violations = Vec::new();

    for rule in rules {
        let cfg: Value = serde_json::from_str(rule.config_json.trim()).unwrap_or_else(|_| json!({}));
        let kind = rule.dsl_kind.trim().to_ascii_uppercase();
        let severity = match rule.severity.trim().to_ascii_uppercase().as_str() {
            "BLOCK" => "BLOCK",
            "INFO" => "INFO",
            _ => "WARN",
        }
        .to_string();

        match kind.as_str() {
            "TABLE_REQUIRED_COLUMNS" => {
                let required: Vec<String> = cfg
                    .get("columns")
                    .or_else(|| cfg.get("requiredColumns"))
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_str().map(str::trim))
                            .filter(|s| !s.is_empty())
                            .map(ToString::to_string)
                            .collect()
                    })
                    .unwrap_or_default();
                if required.is_empty() {
                    continue;
                }
                for (line, _raw, ast_opt) in &parsed_stmts {
                    if let Some(Statement::CreateTable(ct)) = ast_opt {
                        let tbl_name = last_ident_of_obj_name(&ct.name);
                        let defined: HashSet<String> = ct
                            .columns
                            .iter()
                            .map(|c| c.name.value.to_ascii_lowercase())
                            .collect();
                        let missing: Vec<String> = required
                            .iter()
                            .filter(|req| !defined.contains(&req.to_ascii_lowercase()))
                            .cloned()
                            .collect();
                        if !missing.is_empty() {
                            violations.push(StudioPolicyDslViolationDto {
                                rule_code: rule.rule_code.clone(),
                                title: rule.title.clone(),
                                severity: severity.clone(),
                                line: *line,
                                message: format!(
                                    "建表 `{tbl_name}` 缺少必需标准列: {}",
                                    missing.join(", ")
                                ),
                            });
                        }
                    }
                }
            }
            "MAX_INDEX_COUNT" => {
                let max_cnt = cfg
                    .get("max")
                    .or_else(|| cfg.get("maxCount"))
                    .or_else(|| cfg.get("limit"))
                    .and_then(Value::as_u64)
                    .unwrap_or(5) as usize;
                let mut counts_by_table: BTreeMap<String, (usize, usize)> = BTreeMap::new();
                for (line, _raw, ast_opt) in &parsed_stmts {
                    match ast_opt {
                        Some(Statement::CreateTable(ct)) => {
                            let tbl = last_ident_of_obj_name(&ct.name).to_ascii_lowercase();
                            let inline_idx = ct
                                .constraints
                                .iter()
                                .filter(|c| {
                                    matches!(
                                        c,
                                        TableConstraint::Index { .. }
                                            | TableConstraint::Unique { .. }
                                            | TableConstraint::FulltextOrSpatial { .. }
                                    )
                                })
                                .count();
                            let entry = counts_by_table.entry(tbl).or_insert((0, *line));
                            entry.0 += inline_idx;
                        }
                        Some(Statement::CreateIndex(ci)) => {
                            let tbl = last_ident_of_obj_name(&ci.table_name).to_ascii_lowercase();
                            let entry = counts_by_table.entry(tbl).or_insert((0, *line));
                            entry.0 += 1;
                            entry.1 = *line;
                        }
                        Some(Statement::AlterTable {
                            name, operations, ..
                        }) => {
                            let tbl = last_ident_of_obj_name(name).to_ascii_lowercase();
                            let added = operations
                                .iter()
                                .filter(|op| {
                                    matches!(
                                        op,
                                        AlterTableOperation::AddConstraint(
                                            TableConstraint::Index { .. }
                                                | TableConstraint::Unique { .. }
                                        )
                                    )
                                })
                                .count();
                            if added > 0 {
                                let entry = counts_by_table.entry(tbl).or_insert((0, *line));
                                entry.0 += added;
                                entry.1 = *line;
                            }
                        }
                        _ => {}
                    }
                }
                for (tbl, (cnt, line)) in counts_by_table {
                    if cnt > max_cnt {
                        violations.push(StudioPolicyDslViolationDto {
                            rule_code: rule.rule_code.clone(),
                            title: rule.title.clone(),
                            severity: severity.clone(),
                            line,
                            message: format!(
                                "表 `{tbl}` 索引总数 ({cnt}) 超过策略上限 ({max_cnt})"
                            ),
                        });
                    }
                }
            }
            "MAX_VARCHAR_LEN" => {
                let max_len = cfg
                    .get("max")
                    .or_else(|| cfg.get("maxLen"))
                    .or_else(|| cfg.get("limit"))
                    .and_then(Value::as_u64)
                    .unwrap_or(255);
                for (line, _raw, ast_opt) in &parsed_stmts {
                    match ast_opt {
                        Some(Statement::CreateTable(ct)) => {
                            let tbl = last_ident_of_obj_name(&ct.name);
                            for col in &ct.columns {
                                if let Some(len) = extract_varchar_len(&col.data_type) {
                                    if len > max_len {
                                        violations.push(StudioPolicyDslViolationDto {
                                            rule_code: rule.rule_code.clone(),
                                            title: rule.title.clone(),
                                            severity: severity.clone(),
                                            line: *line,
                                            message: format!(
                                                "表 `{tbl}` 列 `{}` 字符长度 ({len}) 超过上限 ({max_len})",
                                                col.name.value
                                            ),
                                        });
                                    }
                                }
                            }
                        }
                        Some(Statement::AlterTable {
                            name, operations, ..
                        }) => {
                            let tbl = last_ident_of_obj_name(name);
                            for op in operations {
                                if let AlterTableOperation::AddColumn { column_def, .. } = op {
                                    if let Some(len) = extract_varchar_len(&column_def.data_type) {
                                        if len > max_len {
                                            violations.push(StudioPolicyDslViolationDto {
                                                rule_code: rule.rule_code.clone(),
                                                title: rule.title.clone(),
                                                severity: severity.clone(),
                                                line: *line,
                                                message: format!(
                                                    "变更表 `{tbl}` 新增列 `{}` 字符长度 ({len}) 超过上限 ({max_len})",
                                                    column_def.name.value
                                                ),
                                            });
                                        }
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
            "MAX_IN_ITEMS" => {
                let max_items = cfg
                    .get("max")
                    .or_else(|| cfg.get("maxItems"))
                    .or_else(|| cfg.get("limit"))
                    .and_then(Value::as_u64)
                    .unwrap_or(100) as usize;
                for (line, _raw, ast_opt) in &parsed_stmts {
                    let mut sizes = Vec::new();
                    match ast_opt {
                        Some(Statement::Query(q)) => collect_in_list_sizes_in_query(q, &mut sizes),
                        Some(Statement::Update {
                            selection: Some(ref s),
                            ..
                        }) => {
                            collect_in_list_sizes(s, &mut sizes);
                        }
                        Some(Statement::Delete(Delete {
                            selection: Some(ref s),
                            ..
                        })) => {
                            collect_in_list_sizes(s, &mut sizes);
                        }
                        _ => {}
                    }
                    for sz in sizes {
                        if sz > max_items {
                            violations.push(StudioPolicyDslViolationDto {
                                rule_code: rule.rule_code.clone(),
                                title: rule.title.clone(),
                                severity: severity.clone(),
                                line: *line,
                                message: format!(
                                    "IN 列表元素数量 ({sz}) 超过策略上限 ({max_items})，建议改用临时表或分页批量查询"
                                ),
                            });
                        }
                    }
                }
            }
            "NAMING_REGEX" => {
                let pattern = cfg
                    .get("pattern")
                    .or_else(|| cfg.get("regex"))
                    .and_then(Value::as_str)
                    .unwrap_or("^[a-z][a-z0-9_]*$");
                let target = cfg
                    .get("target")
                    .and_then(Value::as_str)
                    .unwrap_or("all")
                    .to_ascii_lowercase();
                let rx = BoundedRegex::compile(pattern)?;

                for (line, _raw, ast_opt) in &parsed_stmts {
                    match ast_opt {
                        Some(Statement::CreateTable(ct)) => {
                            let tbl = last_ident_of_obj_name(&ct.name);
                            if (target == "all" || target == "table") && !rx.is_match(&tbl) {
                                violations.push(StudioPolicyDslViolationDto {
                                    rule_code: rule.rule_code.clone(),
                                    title: rule.title.clone(),
                                    severity: severity.clone(),
                                    line: *line,
                                    message: format!(
                                        "表名 `{tbl}` 不符合命名正则规范 `{pattern}`"
                                    ),
                                });
                            }
                            if target == "all" || target == "column" {
                                for col in &ct.columns {
                                    if !rx.is_match(&col.name.value) {
                                        violations.push(StudioPolicyDslViolationDto {
                                            rule_code: rule.rule_code.clone(),
                                            title: rule.title.clone(),
                                            severity: severity.clone(),
                                            line: *line,
                                            message: format!(
                                                "表 `{tbl}` 列名 `{}` 不符合命名正则规范 `{pattern}`",
                                                col.name.value
                                            ),
                                        });
                                    }
                                }
                            }
                        }
                        Some(Statement::CreateIndex(ci))
                            if target == "all" || target == "index" =>
                        {
                            if let Some(ref name) = ci.name {
                                let idx = last_ident_of_obj_name(name);
                                if !rx.is_match(&idx) {
                                    violations.push(StudioPolicyDslViolationDto {
                                        rule_code: rule.rule_code.clone(),
                                        title: rule.title.clone(),
                                        severity: severity.clone(),
                                        line: *line,
                                        message: format!(
                                            "索引名 `{idx}` 不符合命名正则规范 `{pattern}`"
                                        ),
                                    });
                                }
                            }
                        }
                        _ => {}
                    }
                }
            }
            "FORBIDDEN_AST_CLAUSE" => {
                let mut clauses: Vec<String> = cfg
                    .get("clauses")
                    .and_then(Value::as_array)
                    .map(|arr| {
                        arr.iter()
                            .filter_map(|v| v.as_str())
                            .map(|s| s.trim().to_ascii_uppercase())
                            .collect()
                    })
                    .unwrap_or_default();
                if let Some(single) = cfg.get("clause").and_then(Value::as_str) {
                    clauses.push(single.trim().to_ascii_uppercase());
                }
                for (line, raw_stmt, ast_opt) in &parsed_stmts {
                    let up = raw_stmt.to_ascii_uppercase();
                    for cl in &clauses {
                        let triggered = match cl.as_str() {
                            "SELECT_STAR" => match ast_opt {
                                Some(Statement::Query(q)) => has_select_star(q),
                                _ => up.contains("SELECT *"),
                            },
                            "DELETE_WITHOUT_WHERE" => match ast_opt {
                                Some(Statement::Delete(d)) => d.selection.is_none(),
                                _ => up.starts_with("DELETE ") && !up.contains(" WHERE "),
                            },
                            "UPDATE_WITHOUT_WHERE" => match ast_opt {
                                Some(Statement::Update { selection, .. }) => selection.is_none(),
                                _ => up.starts_with("UPDATE ") && !up.contains(" WHERE "),
                            },
                            "DROP_TABLE" => matches!(ast_opt, Some(Statement::Drop { .. })) || up.contains("DROP TABLE"),
                            "TRUNCATE" => matches!(ast_opt, Some(Statement::Truncate { .. })) || up.starts_with("TRUNCATE "),
                            "CROSS_JOIN" => match ast_opt {
                                Some(Statement::Query(q)) => has_cross_join(q),
                                _ => up.contains("CROSS JOIN"),
                            },
                            "LEADING_WILDCARD_LIKE" => up.contains("LIKE '%") || up.contains("LIKE \"%"),
                            "ORDER_BY_RAND" => up.contains("ORDER BY RAND(") || up.contains("ORDER BY RANDOM("),
                            "OR_TAUTOLOGY" => up.contains("OR 1=1") || up.contains("OR 1 = 1") || up.contains("OR TRUE"),
                            other => up.contains(other),
                        };
                        if triggered {
                            violations.push(StudioPolicyDslViolationDto {
                                rule_code: rule.rule_code.clone(),
                                title: rule.title.clone(),
                                severity: severity.clone(),
                                line: *line,
                                message: format!("命中禁用 SQL 语法/子句规则 `{cl}`"),
                            });
                        }
                    }
                }
            }
            "REQUIRE_COMMENT" => {
                let req_tbl = cfg
                    .get("requireTableComment")
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                let req_col = cfg
                    .get("requireColumnComment")
                    .and_then(Value::as_bool)
                    .unwrap_or(true);
                for (line, _raw, ast_opt) in &parsed_stmts {
                    if let Some(Statement::CreateTable(ct)) = ast_opt {
                        let tbl = last_ident_of_obj_name(&ct.name);
                        let tbl_low = tbl.to_ascii_lowercase();
                        let has_tbl_comment = ct.comment.is_some()
                            || commented_tables.contains(&tbl_low);
                        if req_tbl && !has_tbl_comment {
                            violations.push(StudioPolicyDslViolationDto {
                                rule_code: rule.rule_code.clone(),
                                title: rule.title.clone(),
                                severity: severity.clone(),
                                line: *line,
                                message: format!("建表 `{tbl}` 缺少表级 COMMENT 注释"),
                            });
                        }
                        if req_col {
                            for col in &ct.columns {
                                let has_col_comment = col
                                    .options
                                    .iter()
                                    .any(|o| matches!(o.option, ColumnOption::Comment(_)))
                                    || commented_columns
                                        .contains(&(tbl_low.clone(), col.name.value.to_ascii_lowercase()));
                                if !has_col_comment {
                                    violations.push(StudioPolicyDslViolationDto {
                                        rule_code: rule.rule_code.clone(),
                                        title: rule.title.clone(),
                                        severity: severity.clone(),
                                        line: *line,
                                        message: format!(
                                            "表 `{tbl}` 列 `{}` 缺少字段 COMMENT 注释",
                                            col.name.value
                                        ),
                                    });
                                }
                            }
                        }
                    }
                }
            }
            other => {
                return Err(format!("不支持的策略 DSL 类型: `{other}`"));
            }
        }
    }

    Ok(violations)
}

fn build_policy_dsl_sarif_json(
    rules: &[StudioPolicyDslRuleSpecDto],
    violations: &[StudioPolicyDslViolationDto],
) -> Result<String, String> {
    let sarif_rules: Vec<Value> = rules
        .iter()
        .map(|r| {
            let level = match r.severity.trim().to_ascii_uppercase().as_str() {
                "BLOCK" => "error",
                "INFO" => "note",
                _ => "warning",
            };
            json!({
                "id": r.rule_code,
                "name": r.dsl_kind,
                "shortDescription": { "text": r.title },
                "defaultConfiguration": { "level": level }
            })
        })
        .collect();

    let sarif_results: Vec<Value> = violations
        .iter()
        .map(|v| {
            let level = match v.severity.as_str() {
                "BLOCK" => "error",
                "INFO" => "note",
                _ => "warning",
            };
            json!({
                "ruleId": v.rule_code,
                "level": level,
                "message": { "text": v.message },
                "locations": [{
                    "physicalLocation": {
                        "artifactLocation": { "uri": "policy_target.sql" },
                        "region": {
                            "startLine": v.line.max(1),
                            "startColumn": 1
                        }
                    }
                }]
            })
        })
        .collect();

    let doc = json!({
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "version": "2.1.0",
        "runs": [{
            "tool": {
                "driver": {
                    "name": "Pacer Studio Policy-as-Code DSL",
                    "version": env!("CARGO_PKG_VERSION"),
                    "informationUri": "https://fwpt.cn/pacer.html",
                    "rules": sarif_rules
                }
            },
            "results": sarif_results
        }]
    });
    serde_json::to_string_pretty(&doc).map_err(|e| format!("序列化 SARIF 2.1.0 报告失败: {e}"))
}

pub fn evaluate_custom_policy_dsl_studio(
    request: StudioPolicyDslEvalRequestDto,
) -> Result<StudioPolicyDslEvalResultDto, String> {
    let engine = request
        .dialect
        .as_deref()
        .map(DbEngineType::from_str_loose)
        .unwrap_or(DbEngineType::MySql);

    let violations = evaluate_policy_rules_on_sql(&request.sql, &engine, &request.rules)?;
    let passed = !violations
        .iter()
        .any(|v| v.severity.eq_ignore_ascii_case("BLOCK"));

    let mut sandbox_results = Vec::new();
    for sample in request.positive_samples.as_deref().unwrap_or(&[]) {
        let s_viols = evaluate_policy_rules_on_sql(sample, &engine, &request.rules)?;
        let actual_pass = s_viols.is_empty();
        let detail = if actual_pass {
            "正向样本符合全部自定义策略规则".to_string()
        } else {
            format!(
                "正向样本意外触发 {} 项告警: {}",
                s_viols.len(),
                s_viols[0].message
            )
        };
        sandbox_results.push(StudioPolicyDslSandboxCaseDto {
            kind: "positive".to_string(),
            sql: sample.clone(),
            expected_pass: true,
            actual_pass,
            matched: actual_pass,
            detail,
        });
    }

    for sample in request.negative_samples.as_deref().unwrap_or(&[]) {
        let s_viols = evaluate_policy_rules_on_sql(sample, &engine, &request.rules)?;
        let actual_pass = s_viols.is_empty();
        let matched = !actual_pass;
        let detail = if matched {
            format!(
                "负向样本按预期拦截（命中 {} 项规则：{}）",
                s_viols.len(),
                s_viols[0].rule_code
            )
        } else {
            "负向样本未被任何策略规则拦截，请检查规则配置".to_string()
        };
        sandbox_results.push(StudioPolicyDslSandboxCaseDto {
            kind: "negative".to_string(),
            sql: sample.clone(),
            expected_pass: false,
            actual_pass,
            matched,
            detail,
        });
    }

    let sarif_json = if request.include_sarif.unwrap_or(false) {
        Some(build_policy_dsl_sarif_json(&request.rules, &violations)?)
    } else {
        None
    };

    let matched_cases = sandbox_results.iter().filter(|c| c.matched).count();
    let summary = format!(
        "策略 DSL 评估{}：共执行 {} 条规则，检出 {} 项违规；测试矩阵通过 {}/{}",
        if passed { "通过" } else { "阻断" },
        request.rules.len(),
        violations.len(),
        matched_cases,
        sandbox_results.len()
    );

    Ok(StudioPolicyDslEvalResultDto {
        passed,
        violations,
        sandbox_results,
        sarif_json,
        summary,
    })
}

// ============================================================================
// 9. Redacted Diagnostic Bundle Exporter (`export_redacted_diagnostic_bundle`)
// ============================================================================

pub async fn export_redacted_diagnostic_bundle(
    state: &AppState,
    request: DiagnosticBundleExportRequestDto,
) -> Result<DiagnosticBundleExportResultDto, String> {
    let valid_out = match request
        .output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => Some(state.validate_write_path_pub(p)?),
        None => None,
    };

    // 1. Sanitized connection statistics ONLY — NEVER export hosts, ports, users, passwords, or names!
    let (
        connection_count,
        dialect_breakdown,
        env_breakdown,
        mode_breakdown,
        private_hosts,
        private_users,
        private_names,
    ) = {
        let conns = state
            .connections
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        let mut dialects: BTreeMap<String, usize> = BTreeMap::new();
        let mut envs: BTreeMap<String, usize> = BTreeMap::new();
        let mut modes: BTreeMap<String, usize> = BTreeMap::new();
        let mut hosts: Vec<String> = Vec::new();
        let mut users: Vec<String> = Vec::new();
        let mut names: Vec<String> = Vec::new();
        for c in &conns {
            *dialects
                .entry(c.db_type.as_pacer_db_type().to_string())
                .or_insert(0) += 1;
            *envs.entry(c.env.as_str().to_string()).or_insert(0) += 1;
            let trimmed_name = c.name.trim();
            if trimmed_name.len() >= 3 {
                names.push(trimmed_name.to_string());
            }
            if let Some(h) = c.fingerprint.host.as_deref().map(str::trim).filter(|s| s.len() >= 4) {
                hosts.push(h.to_string());
            }
            let m = match &c.mode {
                ConnectionMode::Direct(d) => {
                    if let Some(h) = d.host.as_deref().map(str::trim).filter(|s| s.len() >= 4) {
                        hosts.push(h.to_string());
                    }
                    if let Some(u) = d.username.as_deref().map(str::trim).filter(|s| s.len() >= 3) {
                        users.push(u.to_string());
                    }
                    "direct"
                }
                ConnectionMode::PacerManaged { .. } => "managed",
                ConnectionMode::Hybrid { direct, .. } => {
                    if let Some(h) = direct.host.as_deref().map(str::trim).filter(|s| s.len() >= 4) {
                        hosts.push(h.to_string());
                    }
                    if let Some(u) = direct.username.as_deref().map(str::trim).filter(|s| s.len() >= 3) {
                        users.push(u.to_string());
                    }
                    "hybrid"
                }
            };
            *modes.entry(m.to_string()).or_insert(0) += 1;
        }
        hosts.sort_by_key(|s| std::cmp::Reverse(s.len()));
        hosts.dedup();
        users.sort_by_key(|s| std::cmp::Reverse(s.len()));
        users.dedup();
        names.sort_by_key(|s| std::cmp::Reverse(s.len()));
        names.dedup();
        (conns.len(), dialects, envs, modes, hosts, users, names)
    };

    // 2. Local driver health (boolean & counts only — zero file paths or usernames)
    let driver_health = if request.include_driver_status.unwrap_or(true) {
        let reg = Arc::clone(&state.local_drivers);
        match tokio::task::spawn_blocking(move || reg.overview()).await {
            Ok(ov) => {
                let bound_engines = ov
                    .engines
                    .iter()
                    .filter(|e| e.status.eq_ignore_ascii_case("ready") || e.jar_file_name.is_some())
                    .count();
                json!({
                    "javaAvailable": ov.env.java_available,
                    "javacAvailable": ov.env.javac_available,
                    "odbcBridgeAvailable": ov.env.odbc_bridge_available,
                    "odbcDriverCount": ov.env.odbc_drivers.len(),
                    "jarCount": ov.jars.len(),
                    "boundEngineCount": bound_engines,
                    "isCustomDir": ov.is_custom_dir,
                    "lastScannedAt": ov.last_scanned_at
                })
            }
            Err(_) => json!({ "status": "unavailable" }),
        }
    } else {
        json!({ "included": false })
    };

    // 3. MCP & System Tray status (strictly excluding authToken and client snippets!)
    let mcp_status = state.mcp_server.status().await;
    let mcp_summary = json!({
        "running": mcp_status.running,
        "toolCount": mcp_status.tool_count,
        "activeSseSessions": mcp_status.active_sse_sessions,
        "totalRequests": mcp_status.total_requests,
        "allowedRequests": mcp_status.allowed_requests,
        "blockedRequests": mcp_status.blocked_requests,
        "requireAuthToken": mcp_status.config.require_auth_token,
        "lastError": mcp_status.last_error.as_deref().map(|e| state.redactor.redact_text(e))
    });
    let tray_summary = json!({
        "initialized": TRAY_INITIALIZED.load(std::sync::atomic::Ordering::Acquire),
        "keepInTray": KEEP_IN_TRAY.load(std::sync::atomic::Ordering::Acquire),
        "platformSupported": TRAY_PLATFORM_SUPPORTED.load(std::sync::atomic::Ordering::Acquire)
    });

    // 4. Last 30 redacted audit errors
    let mut recent_errors: Vec<Value> = Vec::new();
    if request.include_recent_errors.unwrap_or(true) {
        if let Ok(entries) = state
            .audit_store
            .search(AuditFilter {
                status: Some("error".to_string()),
                limit: Some(MAX_DIAG_AUDIT_ERRORS as u32),
                ..Default::default()
            })
            .await
        {
            for entry in entries.into_iter().take(MAX_DIAG_AUDIT_ERRORS) {
                recent_errors.push(json!({
                    "tsMs": entry.ts_ms,
                    "env": entry.env,
                    "dialect": entry.dialect,
                    "callerType": entry.caller_type,
                    "actionCategory": entry.action_category,
                    "policyDecision": entry.policy_decision,
                    "durationMs": entry.duration_ms,
                    "status": entry.status,
                    "errorRedacted": entry
                        .error_redacted
                        .as_deref()
                        .map(|e| state.redactor.redact_text(e))
                        .unwrap_or_default()
                }));
            }
        }
        // Supplement with failed query history entries if fewer than 30 audit errors exist
        if recent_errors.len() < MAX_DIAG_AUDIT_ERRORS {
            let need = MAX_DIAG_AUDIT_ERRORS - recent_errors.len();
            let failed_hist: Vec<Value> = state
                .history
                .read()
                .map(|guard| {
                    guard
                        .iter()
                        .filter(|h| !h.success)
                        .take(need)
                        .map(|h| {
                            json!({
                                "timestamp": h.timestamp,
                                "durationMs": h.duration_ms,
                                "status": "history_error",
                                "errorRedacted": h
                                    .error_message
                                    .as_deref()
                                    .map(|e| state.redactor.redact_text(e))
                                    .unwrap_or_default()
                            })
                        })
                        .collect()
                })
                .unwrap_or_default();
            recent_errors.extend(failed_hist);
        }
    }
    let recent_error_count = recent_errors.len();

    let mdm = state.effective_mdm_policy();
    let raw_bundle = json!({
        "format": "pacer-diag",
        "schemaVersion": 1,
        "generatedAt": Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
        "environment": {
            "appVersion": env!("CARGO_PKG_VERSION"),
            "os": std::env::consts::OS,
            "arch": std::env::consts::ARCH,
            "isPortable": state.is_portable,
            "enterpriseManagedActive": mdm.enterprise_managed_active
        },
        "connections": {
            "totalCount": connection_count,
            "dialectBreakdown": dialect_breakdown,
            "envBreakdown": env_breakdown,
            "modeBreakdown": mode_breakdown
        },
        "driverHealth": driver_health,
        "mcpStatus": mcp_summary,
        "trayStatus": tray_summary,
        "recentErrors": recent_errors
    });

    let raw_json = serde_json::to_string_pretty(&raw_bundle)
        .map_err(|e| format!("序列化诊断包失败: {e}"))?;

    // Mandatory full-payload outbound redaction sweep (secrets + configured hosts/users/names)
    let (mut scrubbed, mut hits) = state.redactor.redact_text_counted(&raw_json);
    for host in &private_hosts {
        if !host.eq_ignore_ascii_case("localhost") && scrubbed.contains(host.as_str()) {
            hits += scrubbed.matches(host.as_str()).count();
            scrubbed = scrubbed.replace(host.as_str(), "[REDACTED_HOST]");
        }
    }
    for user in &private_users {
        if scrubbed.contains(user.as_str()) {
            hits += scrubbed.matches(user.as_str()).count();
            scrubbed = scrubbed.replace(user.as_str(), "[REDACTED_USER]");
        }
    }
    for name in &private_names {
        if scrubbed.contains(name.as_str()) {
            hits += scrubbed.matches(name.as_str()).count();
            scrubbed = scrubbed.replace(name.as_str(), "[REDACTED_CONNECTION]");
        }
    }
    let bundle_json = state.redactor.redact_text(&scrubbed);

    let saved_path = if let Some(ref out_p) = valid_out {
        if let Some(parent) = out_p.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
            }
        }
        std::fs::write(out_p, bundle_json.as_bytes())
            .map_err(|e| format!("写入脱敏诊断包文件失败: {e}"))?;
        Some(normalize_display_path(out_p))
    } else {
        None
    };

    let summary = format!(
        "脱敏诊断包已生成：统计 {} 个连接、{} 条近期脱敏错误，已拦截敏感命中 {} 次{}",
        connection_count,
        recent_error_count,
        hits,
        saved_path
            .as_deref()
            .map(|p| format!("，已保存至 {p}"))
            .unwrap_or_default()
    );

    Ok(DiagnosticBundleExportResultDto {
        saved_path,
        bundle_json,
        redacted_secret_hits: hits,
        connection_count,
        recent_error_count,
        summary,
    })
}

// ============================================================================
// Comprehensive Unit Tests (>= 28 Tests Covering All 9 Commands & Edge Cases)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::audit_store::AuditLogEntry;
    use crate::commands;
    use crate::studio_power::{automation_run_task, automation_save_task, AutomationTaskDto};
    use pacer_core::{ConnectionFingerprint, DirectConfig, EnvLevel};

    async fn make_demo_state() -> (std::path::PathBuf, AppState, String) {
        let dir = std::env::temp_dir().join(format!("pacer_zenith_test_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .expect("create demo sqlite");
        (dir, state, demo.id)
    }

    #[tokio::test]
    async fn test_01_inspect_object_quick_doc_returns_meta_ddl_and_redacted_samples() {
        let (dir, state, pid) = make_demo_state().await;
        state.redactor.register_secret("alice@example.com");

        let res = inspect_object_quick_doc(
            &state,
            ObjectQuickDocRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                object_name: "customers".to_string(),
                sample_limit: Some(3),
            },
        )
        .await
        .expect("quick doc");

        assert_eq!(res.object_name, "customers");
        assert_eq!(res.dialect, "sqlite");
        assert!(!res.columns.is_empty());
        assert!(!res.primary_keys.is_empty());
        assert!(res.estimated_rows > 0);
        assert!(res.ddl_preview.to_ascii_uppercase().contains("CREATE TABLE"));
        assert!(!res.sample_columns.is_empty());
        assert!(!res.sample_rows.is_empty() && res.sample_rows.len() <= 3);

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_02_inspect_object_quick_doc_rejects_sqli_object_name() {
        let (dir, state, pid) = make_demo_state().await;
        let err = inspect_object_quick_doc(
            &state,
            ObjectQuickDocRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                object_name: "customers; DROP TABLE orders".to_string(),
                sample_limit: Some(5),
            },
        )
        .await
        .unwrap_err();
        assert!(err.contains("安全拦截"));

        let missing_err = inspect_object_quick_doc(
            &state,
            ObjectQuickDocRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                object_name: "nonexistent_ghost_tbl".to_string(),
                sample_limit: Some(5),
            },
        )
        .await
        .unwrap_err();
        assert!(missing_err.contains("安全拦截"));

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_03_inspect_object_quick_doc_clamps_sample_limit_to_20() {
        let (dir, state, pid) = make_demo_state().await;
        let res = inspect_object_quick_doc(
            &state,
            ObjectQuickDocRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                object_name: "orders".to_string(),
                sample_limit: Some(999),
            },
        )
        .await
        .expect("quick doc orders");
        assert!(res.sample_rows.len() <= 20);
        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_04_parse_sql_structure_outline_multi_statement_and_line_numbers() {
        let sql = "SELECT id FROM users;\n\nUPDATE orders\nSET status = 'PAID'\nWHERE id = 1;\n\nDELETE FROM audit_logs WHERE created_at < '2025-01-01';";
        let res = parse_sql_structure_outline(SqlStructureOutlineRequestDto {
            sql: sql.to_string(),
            dialect: Some("mysql".to_string()),
        })
        .expect("parse outline");

        assert_eq!(res.statement_count, 3);
        assert_eq!(res.statements[0].kind, "SELECT");
        assert_eq!(res.statements[0].start_line, 1);
        assert_eq!(res.statements[1].kind, "UPDATE");
        assert_eq!(res.statements[1].start_line, 3);
        assert_eq!(res.statements[1].end_line, 5);
        assert_eq!(res.statements[2].kind, "DELETE");
        assert_eq!(res.statements[2].start_line, 7);
        assert!(res.all_tables.contains(&"users".to_string()));
        assert!(res.all_tables.contains(&"orders".to_string()));
        assert!(res.all_tables.contains(&"audit_logs".to_string()));
    }

    #[test]
    fn test_05_parse_sql_structure_outline_transitive_cte_isolated_run_sql() {
        let sql = r#"
WITH base_orders AS (
    SELECT id, customer_id, total_amount FROM orders WHERE status = 'PAID'
),
vip_orders AS (
    SELECT b.id, b.total_amount FROM base_orders b JOIN customers c ON b.customer_id = c.id
),
final_rollup AS (
    SELECT COUNT(*) AS cnt, SUM(total_amount) AS gmv FROM vip_orders
)
SELECT * FROM final_rollup;
"#;
        let res = parse_sql_structure_outline(SqlStructureOutlineRequestDto {
            sql: sql.to_string(),
            dialect: Some("postgresql".to_string()),
        })
        .expect("outline cte");

        assert_eq!(res.ctes.len(), 3);
        assert_eq!(res.ctes[0].name, "base_orders");
        assert!(res.ctes[0].dependencies.is_empty());

        assert_eq!(res.ctes[1].name, "vip_orders");
        assert_eq!(res.ctes[1].dependencies, vec!["base_orders"]);
        assert!(res.ctes[1].isolated_run_sql.contains("base_orders AS"));
        assert!(res.ctes[1].isolated_run_sql.contains("vip_orders AS"));
        assert!(!res.ctes[1].isolated_run_sql.contains("final_rollup"));

        // Transitive dependency: final_rollup -> vip_orders -> base_orders!
        assert_eq!(res.ctes[2].name, "final_rollup");
        assert_eq!(res.ctes[2].dependencies, vec!["vip_orders"]);
        assert!(res.ctes[2].isolated_run_sql.contains("base_orders AS"));
        assert!(res.ctes[2].isolated_run_sql.contains("vip_orders AS"));
        assert!(res.ctes[2].isolated_run_sql.contains("final_rollup AS"));
        assert!(res.ctes[2].isolated_run_sql.contains("SELECT * FROM \"final_rollup\" LIMIT 100;"));
        // Physical tables should NOT include CTE names
        assert!(res.all_tables.contains(&"orders".to_string()));
        assert!(res.all_tables.contains(&"customers".to_string()));
        assert!(!res.all_tables.contains(&"base_orders".to_string()));
    }

    #[test]
    fn test_06_parse_sql_structure_outline_subquery_depth_and_deep_warning() {
        let sql = "SELECT * FROM (SELECT * FROM (SELECT * FROM (SELECT id FROM t1) a) b) c;";
        let res = parse_sql_structure_outline(SqlStructureOutlineRequestDto {
            sql: sql.to_string(),
            dialect: Some("mysql".to_string()),
        })
        .expect("nested subquery");
        assert_eq!(res.statements[0].subquery_depth, 3);
        assert!(!res.warnings.is_empty());
    }

    #[test]
    fn test_07_surgical_json_path_update_mysql_set_and_remove_with_optimistic_where() {
        let set_res = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "mysql".to_string(),
            database: Some("shop".to_string()),
            table_name: "users".to_string(),
            json_column: "profile".to_string(),
            json_path: "$.address.tags[0]".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("\"VIP\"".to_string()),
            expected_old_value_json: Some("\"STANDARD\"".to_string()),
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(42)],
        })
        .expect("mysql set");
        assert_eq!(set_res.normalized_path, "$.address.tags[0]");
        assert!(set_res.optimistic_where_applied);
        assert!(set_res.sql.contains("JSON_SET("));
        assert!(set_res.sql.contains("JSON_EXTRACT(`profile`, '$.address.tags[0]')"));
        assert!(set_res.sql.contains("`id` = 42"));

        let rem_res = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "mysql".to_string(),
            database: None,
            table_name: "users".to_string(),
            json_column: "profile".to_string(),
            json_path: "$.legacy_flag".to_string(),
            operation: "remove".to_string(),
            new_value_json: None,
            expected_old_value_json: None,
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(7)],
        })
        .expect("mysql remove");
        assert!(rem_res.sql.contains("JSON_REMOVE(`profile`, '$.legacy_flag')"));
        assert!(!rem_res.optimistic_where_applied);
    }

    #[test]
    fn test_08_surgical_json_path_update_postgresql_set_and_remove() {
        let res = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "postgresql".to_string(),
            database: Some("public".to_string()),
            table_name: "accounts".to_string(),
            json_column: "meta".to_string(),
            json_path: "$.quota.max_rows".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("5000".to_string()),
            expected_old_value_json: Some("1000".to_string()),
            pk_columns: vec!["tenant_id".to_string(), "id".to_string()],
            pk_values: vec![json!("t-1"), json!(9)],
        })
        .expect("pg set");
        assert!(res.sql.contains("jsonb_set("));
        assert!(res.sql.contains("'{quota,max_rows}'::text[]"));
        assert!(res.sql.contains("'5000'::jsonb"));
        assert!(res.sql.contains("#> '{quota,max_rows}'::text[]) = '1000'::jsonb"));

        let rem = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "postgresql".to_string(),
            database: None,
            table_name: "accounts".to_string(),
            json_column: "meta".to_string(),
            json_path: "$.obsolete[1]".to_string(),
            operation: "remove".to_string(),
            new_value_json: None,
            expected_old_value_json: None,
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(9)],
        })
        .expect("pg remove");
        assert!(rem.sql.contains("#- '{obsolete,1}'::text[]"));
    }

    #[test]
    fn test_09_surgical_json_path_update_sqlite_and_sqlserver() {
        let sqlite_res = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "sqlite".to_string(),
            database: None,
            table_name: "docs".to_string(),
            json_column: "payload".to_string(),
            json_path: "$.flags.active".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("true".to_string()),
            expected_old_value_json: Some("false".to_string()),
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(1)],
        })
        .expect("sqlite set");
        assert!(sqlite_res.sql.contains("json_set("));
        assert!(sqlite_res.sql.contains("json_extract(\"payload\", '$.flags.active') = 0"));

        let mssql_res = build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "sqlserver".to_string(),
            database: Some("dbo".to_string()),
            table_name: "docs".to_string(),
            json_column: "payload".to_string(),
            json_path: "$.meta.owner".to_string(),
            operation: "remove".to_string(),
            new_value_json: None,
            expected_old_value_json: Some("\"alice\"".to_string()),
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(2)],
        })
        .expect("mssql remove");
        assert!(mssql_res.sql.contains("JSON_MODIFY([payload], '$.meta.owner', NULL)"));
        assert!(mssql_res.sql.contains("JSON_VALUE([payload], '$.meta.owner') = 'alice'"));
    }

    #[test]
    fn test_10_surgical_json_path_update_rejects_bad_paths_and_missing_pk() {
        assert!(build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "mysql".to_string(),
            database: None,
            table_name: "t".to_string(),
            json_column: "j".to_string(),
            json_path: "$.a; DROP TABLE t".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("1".to_string()),
            expected_old_value_json: None,
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(1)],
        })
        .is_err());

        assert!(build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "mysql".to_string(),
            database: None,
            table_name: "t".to_string(),
            json_column: "j".to_string(),
            json_path: "$.*".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("1".to_string()),
            expected_old_value_json: None,
            pk_columns: vec!["id".to_string()],
            pk_values: vec![json!(1)],
        })
        .is_err());

        assert!(build_surgical_json_path_update(SurgicalJsonPathUpdateRequestDto {
            dialect: "mysql".to_string(),
            database: None,
            table_name: "t".to_string(),
            json_column: "j".to_string(),
            json_path: "$.a".to_string(),
            operation: "set".to_string(),
            new_value_json: Some("1".to_string()),
            expected_old_value_json: None,
            pk_columns: vec![],
            pk_values: vec![],
        })
        .is_err());
    }

    #[tokio::test]
    async fn test_11_tail_table_live_changes_initial_and_incremental_cursor() {
        let (dir, state, pid) = make_demo_state().await;
        let first = tail_table_live_changes(
            &state,
            LiveTableTailRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                table_name: "customers".to_string(),
                cursor_column: Some("id".to_string()),
                last_cursor_value: None,
                filter_keyword: None,
                limit: Some(2),
            },
        )
        .await
        .expect("initial tail");
        assert_eq!(first.cursor_column, "id");
        assert!(!first.rows.is_empty() && first.rows.len() <= 2);
        let cur_val = first.next_cursor_value.clone().expect("cursor value");

        // Second poll from newest cursor -> 0 new rows
        let second = tail_table_live_changes(
            &state,
            LiveTableTailRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                table_name: "customers".to_string(),
                cursor_column: Some("id".to_string()),
                last_cursor_value: Some(cur_val.clone()),
                filter_keyword: None,
                limit: Some(10),
            },
        )
        .await
        .expect("incremental tail");
        assert_eq!(second.new_row_count, 0);
        assert_eq!(second.next_cursor_value.as_deref(), Some(cur_val.as_str()));

        // Poll from cursor "1" with filterKeyword
        let filtered = tail_table_live_changes(
            &state,
            LiveTableTailRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                table_name: "customers".to_string(),
                cursor_column: Some("id".to_string()),
                last_cursor_value: Some("0".to_string()),
                filter_keyword: Some("VIP".to_string()),
                limit: Some(10),
            },
        )
        .await
        .expect("filtered tail");
        assert!(filtered.new_row_count >= 1);

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_12_tail_table_live_changes_rejects_sqli_table_and_cursor_column() {
        let (dir, state, pid) = make_demo_state().await;

        let err_tbl = tail_table_live_changes(
            &state,
            LiveTableTailRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                table_name: "customers UNION SELECT 1".to_string(),
                cursor_column: None,
                last_cursor_value: None,
                filter_keyword: None,
                limit: Some(5),
            },
        )
        .await
        .unwrap_err();
        assert!(err_tbl.contains("安全拦截"));

        let err_col = tail_table_live_changes(
            &state,
            LiveTableTailRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                table_name: "customers".to_string(),
                cursor_column: Some("id; DROP TABLE customers".to_string()),
                last_cursor_value: None,
                filter_keyword: None,
                limit: Some(5),
            },
        )
        .await
        .unwrap_err();
        assert!(err_col.contains("安全拦截"));

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_13_clean_and_preview_import_data_full_wrangler_pipeline_and_save() {
        let dir = std::env::temp_dir().join(format!("pacer_wrangler_{}", Uuid::new_v4()));
        std::fs::create_dir_all(dir.join("exports")).unwrap();
        let state = AppState::new(dir.clone(), true);

        let src_csv = dir.join("exports").join("dirty.csv");
        let csv_body = "\
id,name,amount,created_at,note\n\
1,  alice  ,\"$1,234.50\",2026/3/5,hello-123\n\
2,  bob  ,\"(500.00)\",2026年11月9日,N/A\n\
1,  alice_latest  ,\"¥2,500.00\",04/09/2026,hello-999\n";
        std::fs::write(&src_csv, csv_body).unwrap();
        state.approve_dialog_path("openTextFile", &src_csv).unwrap();

        let out_csv = dir.join("exports").join("cleaned.csv");
        state.approve_dialog_path("saveFile", &out_csv).unwrap();

        let res = clean_and_preview_import_data(
            &state,
            DirtyImportCleanRequestDto {
                file_path: src_csv.to_string_lossy().into_owned(),
                format: Some(IoFormat::Csv),
                sheet_name: None,
                has_headers: Some(true),
                max_preview_rows: Some(20),
                rules: DirtyImportCleanRulesDto {
                    trim_whitespace: Some(true),
                    empty_to_null: Some(true),
                    strip_currency_thousands: Some(true),
                    normalize_iso_dates: Some(true),
                    case_mode: Some("upper".to_string()),
                    regex_pattern: Some(r"\d+".to_string()),
                    regex_replacement: Some("X".to_string()),
                    regex_target_columns: Some(vec!["note".to_string()]),
                    deduplicate_columns: Some(vec!["id".to_string()]),
                    deduplicate_keep: Some("last".to_string()),
                },
                apply_to_file_path: Some(out_csv.to_string_lossy().into_owned()),
            },
        )
        .await
        .expect("wrangler clean");

        assert_eq!(res.stats.input_rows, 3);
        assert_eq!(res.stats.output_rows, 2);
        assert_eq!(res.stats.deduplicated_rows, 1);
        assert!(res.stats.trimmed_cells >= 3);
        assert!(res.stats.nullified_cells >= 1);
        assert_eq!(res.stats.currency_normalized_cells, 3);
        assert_eq!(res.stats.date_normalized_cells, 3);
        assert!(res.stats.case_changed_cells >= 2);
        assert_eq!(res.stats.regex_replaced_cells, 2);
        assert!(res.saved_cleaned_path.is_some());
        assert!(out_csv.is_file());

        // Row 0 kept (bob), Row 1 kept (alice_latest because deduplicateKeep = "last")
        assert_eq!(res.after_rows[0][1], json!("BOB"));
        assert_eq!(res.after_rows[0][2], json!("-500.00"));
        assert_eq!(res.after_rows[0][3], json!("2026-11-09"));
        assert_eq!(res.after_rows[0][4], Value::Null);
        assert_eq!(res.after_rows[1][1], json!("ALICE_LATEST"));
        assert_eq!(res.after_rows[1][2], json!("2500.00"));
        assert_eq!(res.after_rows[1][3], json!("2026-04-09"));
        assert_eq!(res.after_rows[1][4], json!("HELLO-X"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_14_wrangler_deduplicate_keep_first_and_invalid_date_untouched() {
        let cols = vec!["id".to_string(), "dt".to_string(), "price".to_string()];
        let rows = vec![
            vec![json!("1"), json!("2026/02/31"), json!("Item $A")],
            vec![json!("1"), json!("2026/5/1"), json!("$1,000")],
        ];
        let (_, after, _, stats, _) = apply_dirty_data_wrangler_pipeline(
            &cols,
            rows,
            &DirtyImportCleanRulesDto {
                strip_currency_thousands: Some(true),
                normalize_iso_dates: Some(true),
                deduplicate_columns: Some(vec!["id".to_string()]),
                deduplicate_keep: Some("first".to_string()),
                ..Default::default()
            },
            10,
        )
        .expect("wrangler");
        assert_eq!(stats.output_rows, 1);
        assert_eq!(stats.deduplicated_rows, 1);
        assert_eq!(after[0][1], json!("2026/02/31")); // invalid date untouched
        assert_eq!(after[0][2], json!("Item $A")); // non-numeric text untouched
    }

    #[tokio::test]
    async fn test_15_clean_and_preview_import_data_rejects_unapproved_path() {
        let dir = std::env::temp_dir().join(format!("pacer_wrangler_sec_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let outside = std::env::temp_dir().join(format!("unapproved_{}.csv", Uuid::new_v4()));
        std::fs::write(&outside, "a,b\n1,2\n").unwrap();

        let err = clean_and_preview_import_data(
            &state,
            DirtyImportCleanRequestDto {
                file_path: outside.to_string_lossy().into_owned(),
                format: Some(IoFormat::Csv),
                sheet_name: None,
                has_headers: Some(true),
                max_preview_rows: Some(10),
                rules: DirtyImportCleanRulesDto::default(),
                apply_to_file_path: None,
            },
        )
        .await
        .unwrap_err();
        assert!(err.contains("安全限制"));

        let _ = std::fs::remove_file(&outside);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_16_simulate_pg_rls_policy_ddl_only_and_injection_guard() {
        let dir = std::env::temp_dir().join(format!("pacer_rls_ddl_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        let res = simulate_pg_rls_policy(
            &state,
            PgRlsPolicySimRequestDto {
                profile_id: None,
                database: None,
                schema_name: Some("public".to_string()),
                table_name: "orders".to_string(),
                policy_name: "tenant_isolation".to_string(),
                command_scope: "SELECT".to_string(),
                target_roles: vec!["app_user".to_string()],
                using_expr: "tenant_id = current_setting('app.tenant_id', true)".to_string(),
                with_check_expr: Some("tenant_id = current_setting('app.tenant_id', true)".to_string()),
                force_rls: Some(true),
                personas: vec![PgRlsPersonaSpecDto {
                    label: "Tenant A".to_string(),
                    role_name: Some("app_user".to_string()),
                    tenant_id: Some("t-a".to_string()),
                    user_id: None,
                    extra_claims_json: None,
                }],
            },
        )
        .await
        .expect("ddl only");

        assert!(res.rolled_back_cleanly);
        assert!(res.generated_ddl.contains("ENABLE ROW LEVEL SECURITY;"));
        assert!(res.generated_ddl.contains("FORCE ROW LEVEL SECURITY;"));
        assert!(res.generated_ddl.contains("CREATE POLICY \"tenant_isolation\""));
        assert!(res.generated_ddl.contains("FOR SELECT"));

        // Injection attempt in using_expr must fail closed
        assert!(simulate_pg_rls_policy(
            &state,
            PgRlsPolicySimRequestDto {
                profile_id: None,
                database: None,
                schema_name: None,
                table_name: "orders".to_string(),
                policy_name: "bad".to_string(),
                command_scope: "SELECT".to_string(),
                target_roles: vec!["PUBLIC".to_string()],
                using_expr: "true; DROP TABLE orders".to_string(),
                with_check_expr: None,
                force_rls: None,
                personas: vec![],
            },
        )
        .await
        .is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_17_simulate_pg_rls_policy_sqlite_sandbox_fallback_per_persona() {
        let (dir, state, pid) = make_demo_state().await;

        let res = simulate_pg_rls_policy(
            &state,
            PgRlsPolicySimRequestDto {
                profile_id: Some(pid.clone()),
                database: Some("main".to_string()),
                schema_name: None,
                table_name: "customers".to_string(),
                policy_name: "tier_rls".to_string(),
                command_scope: "SELECT".to_string(),
                target_roles: vec!["app_reader".to_string()],
                using_expr: "tier = current_setting('app.tenant_id', true)".to_string(),
                with_check_expr: None,
                force_rls: Some(false),
                personas: vec![
                    PgRlsPersonaSpecDto {
                        label: "VIP Tenant".to_string(),
                        role_name: Some("app_reader".to_string()),
                        tenant_id: Some("VIP".to_string()),
                        user_id: None,
                        extra_claims_json: None,
                    },
                    PgRlsPersonaSpecDto {
                        label: "Ghost Tenant".to_string(),
                        role_name: Some("app_reader".to_string()),
                        tenant_id: Some("NON_EXISTENT_TIER".to_string()),
                        user_id: None,
                        extra_claims_json: None,
                    },
                    PgRlsPersonaSpecDto {
                        label: "Unmatched Role".to_string(),
                        role_name: Some("other_role".to_string()),
                        tenant_id: Some("VIP".to_string()),
                        user_id: None,
                        extra_claims_json: None,
                    },
                ],
            },
        )
        .await
        .expect("sqlite rls sim");

        assert!(res.rolled_back_cleanly);
        assert_eq!(res.outcomes.len(), 3);
        assert!(res.outcomes[0].executed_in_sandbox);
        assert!(res.outcomes[0].visible_rows >= 1);
        assert_eq!(res.outcomes[1].visible_rows, 0);
        assert_eq!(res.outcomes[2].visible_rows, 0);

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_18_detect_plan_regression_save_baseline_check_list_and_pin_hint() {
        let (dir, state, pid) = make_demo_state().await;
        let sql = "SELECT id, full_name FROM customers WHERE id = 1";

        let saved = detect_plan_regression_studio(
            &state,
            StudioPlanRegressionRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                sql: sql.to_string(),
                action: "save_baseline".to_string(),
                preferred_index: Some("idx_customers_id".to_string()),
            },
        )
        .await
        .expect("save baseline");
        assert_eq!(saved.regression_type, "NONE");
        assert!(!saved.current_fingerprint.is_empty());
        assert_eq!(saved.baselines.len(), 1);
        assert!(dir.join(PLAN_BASELINES_FILE).is_file());

        // Parameterized variant should hit the exact same fingerprint!
        let checked = detect_plan_regression_studio(
            &state,
            StudioPlanRegressionRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                sql: "SELECT id, full_name FROM customers WHERE id = 999".to_string(),
                action: "check".to_string(),
                preferred_index: None,
            },
        )
        .await
        .expect("check baseline");
        assert_eq!(checked.current_fingerprint, saved.current_fingerprint);
        assert_eq!(checked.regression_type, "NONE");

        let pinned = detect_plan_regression_studio(
            &state,
            StudioPlanRegressionRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                sql: sql.to_string(),
                action: "pin_hint".to_string(),
                preferred_index: Some("idx_customers_email".to_string()),
            },
        )
        .await
        .expect("pin hint");
        assert!(pinned.pinned_hint_sql.contains("idx_customers_email"));

        let listed = detect_plan_regression_studio(
            &state,
            StudioPlanRegressionRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                sql: String::new(),
                action: "list".to_string(),
                preferred_index: None,
            },
        )
        .await
        .expect("list baselines");
        assert_eq!(listed.baselines.len(), 1);

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_19_plan_regression_classifier_covers_all_four_types() {
        assert_eq!(
            classify_plan_regression("INDEX_SCAN", 12.0, &["orders".into()], "FULL_SCAN", 900.0, &["orders".into()]),
            "INDEX_TO_FULL_SCAN"
        );
        assert_eq!(
            classify_plan_regression(
                "INDEX_SCAN",
                50.0,
                &["orders".into(), "customers".into()],
                "INDEX_SCAN",
                60.0,
                &["customers".into(), "orders".into()]
            ),
            "JOIN_ORDER_FLIP"
        );
        assert_eq!(
            classify_plan_regression("INDEX_SCAN", 10.0, &["orders".into()], "INDEX_SCAN", 35.0, &["orders".into()]),
            "COST_SPIKE_3X"
        );
        assert_eq!(
            classify_plan_regression("PK_LOOKUP", 5.0, &["orders".into()], "PK_LOOKUP", 8.0, &["orders".into()]),
            "NONE"
        );
    }

    #[test]
    fn test_20_optimizer_hint_generation_across_mysql_pg_and_sqlite() {
        let sql = "SELECT * FROM orders WHERE status = 'PAID'";
        let my = build_optimizer_pin_hint_sql(sql, &DbEngineType::MySql, "orders", "idx_status");
        assert!(my.starts_with("SELECT /*+ INDEX(orders idx_status) */"));
        let pg = build_optimizer_pin_hint_sql(sql, &DbEngineType::PostgreSql, "orders", "idx_status");
        assert!(pg.contains("/*+ IndexScan(orders idx_status) */"));
        let sq = build_optimizer_pin_hint_sql(sql, &DbEngineType::Sqlite, "orders", "idx_status");
        assert!(sq.contains("INDEXED BY \"idx_status\""));
    }

    #[test]
    fn test_21_policy_dsl_table_required_columns_and_max_varchar_len() {
        let rules = vec![
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_REQ_COLS".to_string(),
                title: "审计标准列".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "TABLE_REQUIRED_COLUMNS".to_string(),
                config_json: r#"{"columns":["id","created_at","updated_at"]}"#.to_string(),
            },
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_MAX_VC".to_string(),
                title: "VARCHAR 上限".to_string(),
                severity: "WARN".to_string(),
                dsl_kind: "MAX_VARCHAR_LEN".to_string(),
                config_json: r#"{"max":255}"#.to_string(),
            },
        ];
        let bad_sql = "CREATE TABLE orders (id BIGINT PRIMARY KEY, note VARCHAR(1024));";
        let res = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: bad_sql.to_string(),
            dialect: Some("mysql".to_string()),
            rules,
            positive_samples: Some(vec![
                "CREATE TABLE orders (id BIGINT, created_at DATETIME, updated_at DATETIME, note VARCHAR(128));".to_string(),
            ]),
            negative_samples: Some(vec![bad_sql.to_string()]),
            include_sarif: Some(true),
        })
        .expect("eval dsl");

        assert!(!res.passed);
        assert_eq!(res.violations.len(), 2);
        assert_eq!(res.sandbox_results.len(), 2);
        assert!(res.sandbox_results.iter().all(|c| c.matched));

        let sarif_str = res.sarif_json.expect("sarif output");
        let sarif: Value = serde_json::from_str(&sarif_str).expect("valid sarif json");
        assert_eq!(sarif["version"], json!("2.1.0"));
        assert_eq!(sarif["runs"][0]["results"].as_array().unwrap().len(), 2);
    }

    #[test]
    fn test_22_policy_dsl_max_index_count_and_max_in_items() {
        let rules = vec![
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_IDX".to_string(),
                title: "单表索引上限".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "MAX_INDEX_COUNT".to_string(),
                config_json: r#"{"max":2}"#.to_string(),
            },
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_IN".to_string(),
                title: "IN 列表上限".to_string(),
                severity: "WARN".to_string(),
                dsl_kind: "MAX_IN_ITEMS".to_string(),
                config_json: r#"{"max":3}"#.to_string(),
            },
        ];
        let sql = "\
CREATE INDEX idx_1 ON orders (a);\n\
CREATE INDEX idx_2 ON orders (b);\n\
CREATE INDEX idx_3 ON orders (c);\n\
SELECT id FROM orders WHERE status IN ('A', 'B', 'C', 'D');";
        let res = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: sql.to_string(),
            dialect: Some("mysql".to_string()),
            rules,
            positive_samples: None,
            negative_samples: None,
            include_sarif: Some(false),
        })
        .expect("eval idx & in");

        assert!(!res.passed);
        assert!(res.violations.iter().any(|v| v.rule_code == "R_IDX"));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_IN"));
        assert!(res.sarif_json.is_none());
    }

    #[test]
    fn test_23_policy_dsl_naming_regex_forbidden_clause_and_require_comment() {
        let rules = vec![
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_NAME".to_string(),
                title: "蛇形命名规范".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "NAMING_REGEX".to_string(),
                config_json: r#"{"pattern":"^[a-z][a-z0-9_]*$","target":"all"}"#.to_string(),
            },
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_FORBID".to_string(),
                title: "禁止危险语法".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "FORBIDDEN_AST_CLAUSE".to_string(),
                config_json: r#"{"clauses":["SELECT_STAR","DELETE_WITHOUT_WHERE","CROSS_JOIN"]}"#.to_string(),
            },
            StudioPolicyDslRuleSpecDto {
                rule_code: "R_COMMENT".to_string(),
                title: "表列必须含注释".to_string(),
                severity: "WARN".to_string(),
                dsl_kind: "REQUIRE_COMMENT".to_string(),
                config_json: r#"{"requireTableComment":true,"requireColumnComment":true}"#.to_string(),
            },
        ];

        let bad_sql = "\
CREATE TABLE BadCamelTable (userId BIGINT PRIMARY KEY);\n\
SELECT * FROM a CROSS JOIN b;\n\
DELETE FROM orders;";
        let res = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: bad_sql.to_string(),
            dialect: Some("mysql".to_string()),
            rules: rules.clone(),
            positive_samples: None,
            negative_samples: None,
            include_sarif: Some(false),
        })
        .expect("eval naming/forbid/comment");

        assert!(!res.passed);
        assert!(res.violations.iter().any(|v| v.rule_code == "R_NAME" && v.message.contains("BadCamelTable")));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_NAME" && v.message.contains("userId")));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_FORBID" && v.message.contains("SELECT_STAR")));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_FORBID" && v.message.contains("CROSS_JOIN")));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_FORBID" && v.message.contains("DELETE_WITHOUT_WHERE")));
        assert!(res.violations.iter().any(|v| v.rule_code == "R_COMMENT"));

        // Clean SQL passes all 3 rules
        let good_sql = "CREATE TABLE good_orders (order_id BIGINT COMMENT '订单主键') COMMENT='订单表';\nSELECT order_id FROM good_orders WHERE order_id = 1;";
        let good_res = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: good_sql.to_string(),
            dialect: Some("mysql".to_string()),
            rules,
            positive_samples: None,
            negative_samples: None,
            include_sarif: Some(false),
        })
        .expect("clean sql");
        assert!(good_res.passed);
        assert!(good_res.violations.is_empty());
    }

    #[tokio::test]
    async fn test_24_export_redacted_diagnostic_bundle_scrubs_all_secrets_and_hosts() {
        let dir = std::env::temp_dir().join(format!("pacer_diag_test_{}", Uuid::new_v4()));
        std::fs::create_dir_all(dir.join("exports")).unwrap();
        let state = AppState::new(dir.clone(), true);

        let secret_pwd = "UltraSecretProdPwd#2027!";
        let secret_host = "10.88.99.201";
        let secret_user = "dba_root_admin";
        state.redactor.register_secret(secret_pwd);

        // Save a direct connection with host/user/password
        if let Ok(mut guard) = state.connections.write() {
            guard.push(pacer_core::ConnectionProfile {
                id: "conn-prod-1".to_string(),
                name: "Prod Core DB".to_string(),
                project_id: None,
                source_uuid: None,
                db_type: DbEngineType::PostgreSql,
                env: EnvLevel::Prod,
                color: None,
                comment: None,
                tags: vec![],
                resource_groups: vec![],
                capabilities: pacer_core::CapabilityFlags::direct_full(false),
                mode: ConnectionMode::Direct(DirectConfig {
                    db_type: DbEngineType::PostgreSql,
                    jdbc_url: format!("jdbc:postgresql://{secret_host}:5432/core"),
                    host: Some(secret_host.to_string()),
                    port: Some(5432),
                    database: Some("core".to_string()),
                    username: Some(secret_user.to_string()),
                    has_saved_password: true,
                    password_save_mode: None,
                    read_only: false,
                    driver_ref: None,
                    driver_class: None,
                    driver_properties: BTreeMap::new(),
                    ssh: None,
                    ssl: None,
                    schema_pattern: None,
                    object_filter: None,
                    options: None,
                    connection_type: None,
                    auth_type: None,
                    socket_path: None,
                    driver_override_mode: None,
                    external_driver_jar: None,
                    external_driver_class: None,
                    odbc_driver_name: None,
                    odbc_connection_string: None,
                    ssh_jump_hosts: vec![],
                    use_ssh_agent: false,
                    proxy_url: None,
                    cloud_auth_type: None,
                    keepalive_secs: None,
                    color_tag: None,
                }),
                fingerprint: ConnectionFingerprint {
                    db_type: DbEngineType::PostgreSql,
                    host: Some(secret_host.to_string()),
                    port: Some(5432),
                    database: Some("core".to_string()),
                },
            });
        }

        // Insert an audit error containing URI password + Bearer token
        let _ = state
            .audit_store
            .insert(AuditLogEntry {
                id: String::new(),
                ts_ms: 0,
                connection_id: "conn-prod-1".to_string(),
                connection_name: "Prod Core DB".to_string(),
                env: "PROD".to_string(),
                dialect: "postgresql".to_string(),
                caller_type: "ui".to_string(),
                caller_id: None,
                sql_redacted: "SELECT 1".to_string(),
                action_category: "read".to_string(),
                policy_decision: "allow".to_string(),
                approval_result: None,
                duration_ms: 15,
                row_count: None,
                status: "error".to_string(),
                error_redacted: Some(format!(
                    "failed postgres://{secret_user}:{secret_pwd}@{secret_host}:5432/core Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret.sig"
                )),
            })
            .await;

        let out_file = dir.join("exports").join("support.pacer-diag.json");
        state.approve_dialog_path("saveFile", &out_file).unwrap();

        let res = export_redacted_diagnostic_bundle(
            &state,
            DiagnosticBundleExportRequestDto {
                output_path: Some(out_file.to_string_lossy().into_owned()),
                include_recent_errors: Some(true),
                include_driver_status: Some(true),
            },
        )
        .await
        .expect("diag export");

        assert_eq!(res.connection_count, 1);
        assert_eq!(res.recent_error_count, 1);
        assert!(res.saved_path.is_some());
        assert!(out_file.is_file());
        assert!(!res.bundle_json.contains(secret_pwd));
        assert!(!res.bundle_json.contains(secret_host));
        assert!(!res.bundle_json.contains(secret_user));
        assert!(!res.bundle_json.contains("Prod Core DB"));
        assert!(!res.bundle_json.contains("eyJhbGciOiJIUzI1NiJ9"));
        assert!(!res.bundle_json.contains("authToken"));

        let parsed: Value = serde_json::from_str(&res.bundle_json).expect("valid diag json");
        assert_eq!(parsed["format"], json!("pacer-diag"));
        assert_eq!(parsed["connections"]["dialectBreakdown"]["postgresql"], json!(1));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_25_automation_run_task_supports_data_sync_and_data_dictionary() {
        let (dir, state, pid) = make_demo_state().await;

        // 1. data_dictionary scheduled task
        automation_save_task(
            &state,
            AutomationTaskDto {
                id: "auto-dict-1".to_string(),
                name: "Nightly Data Dictionary".to_string(),
                kind: "data_dictionary".to_string(),
                profile_id: pid.clone(),
                db_name: Some("main".to_string()),
                enabled: true,
                schedule_cron: "0 3 * * *".to_string(),
                config_json: r#"{"format":"markdown","includeIndexes":true,"includeForeignKeys":true}"#.to_string(),
                last_run_at: None,
                last_status: None,
                last_message: None,
                webhook_url: None,
                webhook_kind: None,
                notify_on: Some("never".to_string()),
            },
        )
        .await
        .expect("save dict task");

        let dict_log = automation_run_task(&state, "auto-dict-1".to_string())
            .await
            .expect("run dict task");
        assert!(dict_log.success, "dict failed: {}", dict_log.summary);
        assert!(dict_log.output_path.is_some());

        // 2. data_sync scheduled task (self-table preview mode)
        automation_save_task(
            &state,
            AutomationTaskDto {
                id: "auto-sync-1".to_string(),
                name: "Cross-DB Sync Preview".to_string(),
                kind: "data_sync".to_string(),
                profile_id: pid.clone(),
                db_name: Some("main".to_string()),
                enabled: true,
                schedule_cron: "30 3 * * *".to_string(),
                config_json: r#"{"sourceTable":"customers","targetTable":"customers","mode":"preview"}"#.to_string(),
                last_run_at: None,
                last_status: None,
                last_message: None,
                webhook_url: None,
                webhook_kind: None,
                notify_on: Some("never".to_string()),
            },
        )
        .await
        .expect("save sync task");

        let sync_log = automation_run_task(&state, "auto-sync-1".to_string())
            .await
            .expect("run sync task");
        assert!(sync_log.success, "sync failed: {}", sync_log.summary);

        let _ = commands::disconnect_connection_cmd(&state, pid).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_26_sql_fingerprint_normalizes_literals_comments_and_whitespace() {
        let a = "SELECT * FROM orders -- comment\n WHERE id = 123 AND status = 'PAID'";
        let b = "  select * from orders /* block */ where id = 9999 and status = 'CANCELLED';";
        assert_eq!(normalize_sql_fingerprint(a), normalize_sql_fingerprint(b));
        let c = "SELECT * FROM customers WHERE id = 123";
        assert_ne!(normalize_sql_fingerprint(a), normalize_sql_fingerprint(c));
    }

    #[test]
    fn test_27_explain_summarizer_parses_mysql_and_postgresql_costs() {
        let mysql_explain = ExplainResult {
            success: true,
            columns: vec!["table".into(), "type".into(), "rows".into()],
            rows: vec![
                BTreeMap::from([
                    ("table".into(), json!("orders")),
                    ("type".into(), json!("ALL")),
                    ("rows".into(), json!(12000)),
                ]),
                BTreeMap::from([
                    ("table".into(), json!("customers")),
                    ("type".into(), json!("eq_ref")),
                    ("rows".into(), json!(1)),
                ]),
            ],
            duration_ms: 4,
            error_message: None,
        };
        let my_sum = summarize_explain_result(&mysql_explain, &DbEngineType::MySql);
        assert_eq!(my_sum.access_type, "FULL_SCAN");
        assert_eq!(my_sum.join_order, vec!["orders", "customers"]);
        assert!(my_sum.cost >= 12001.0);

        let pg_explain = ExplainResult {
            success: true,
            columns: vec!["QUERY PLAN".into()],
            rows: vec![BTreeMap::from([(
                "QUERY PLAN".into(),
                json!("Index Scan using idx_orders_uid on orders  (cost=0.43..48.25 rows=10 width=64)"),
            )])],
            duration_ms: 2,
            error_message: None,
        };
        let pg_sum = summarize_explain_result(&pg_explain, &DbEngineType::PostgreSql);
        assert_eq!(pg_sum.access_type, "INDEX_SCAN");
        assert!((pg_sum.cost - 48.25).abs() < 0.01);
        assert_eq!(pg_sum.join_order, vec!["orders"]);
    }

    #[test]
    fn test_28_policy_dsl_rejects_unknown_kind_and_handles_pg_comment_on() {
        let bad = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: "SELECT 1".to_string(),
            dialect: Some("postgresql".to_string()),
            rules: vec![StudioPolicyDslRuleSpecDto {
                rule_code: "X".to_string(),
                title: "Unknown".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "NON_EXISTENT_KIND".to_string(),
                config_json: "{}".to_string(),
            }],
            positive_samples: None,
            negative_samples: None,
            include_sarif: None,
        });
        assert!(bad.is_err());

        let pg_sql = "\
CREATE TABLE invoices (id BIGINT PRIMARY KEY, total NUMERIC);\n\
COMMENT ON TABLE invoices IS '发票主表';\n\
COMMENT ON COLUMN invoices.id IS '主键';\n\
COMMENT ON COLUMN invoices.total IS '金额';";
        let res = evaluate_custom_policy_dsl_studio(StudioPolicyDslEvalRequestDto {
            sql: pg_sql.to_string(),
            dialect: Some("postgresql".to_string()),
            rules: vec![StudioPolicyDslRuleSpecDto {
                rule_code: "R_PG_DOC".to_string(),
                title: "PG 表列注释".to_string(),
                severity: "BLOCK".to_string(),
                dsl_kind: "REQUIRE_COMMENT".to_string(),
                config_json: r#"{"requireTableComment":true,"requireColumnComment":true}"#.to_string(),
            }],
            positive_samples: None,
            negative_samples: None,
            include_sarif: Some(false),
        })
        .expect("pg comment on");
        assert!(res.passed, "violations: {:?}", res.violations);
    }

    #[test]
    fn test_29_dto_camel_case_serialization_matches_ipc_contract() {
        let doc = ObjectQuickDocResultDto {
            database: "main".into(),
            object_name: "orders".into(),
            object_kind: "TABLE".into(),
            dialect: "sqlite".into(),
            estimated_rows: 10,
            comment: None,
            primary_keys: vec!["id".into()],
            indexes: vec![],
            foreign_keys: vec![],
            ddl_preview: "CREATE TABLE orders (id INT)".into(),
            columns: vec![ObjectQuickDocColumnDto {
                name: "id".into(),
                data_type: "INT".into(),
                nullable: false,
                is_primary_key: true,
                default_value: None,
                comment: None,
            }],
            sample_columns: vec!["id".into()],
            sample_rows: vec![vec![json!(1)]],
            summary: "ok".into(),
        };
        let v = serde_json::to_value(&doc).unwrap();
        assert!(v.get("objectName").is_some());
        assert!(v.get("objectKind").is_some());
        assert!(v.get("estimatedRows").is_some());
        assert!(v.get("primaryKeys").is_some());
        assert!(v.get("foreignKeys").is_some());
        assert!(v.get("ddlPreview").is_some());
        assert!(v.get("sampleColumns").is_some());
        assert!(v.get("sampleRows").is_some());
        assert!(v["columns"][0].get("isPrimaryKey").is_some());
        assert!(v["columns"][0].get("dataType").is_some());
    }
}
