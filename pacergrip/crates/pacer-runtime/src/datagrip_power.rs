use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::File;
use std::io::{BufReader, Read};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;
use uuid::Uuid;

use pacer_core::files::{canonicalize_existing_path, is_path_within_any_root};
use pacer_core::{
    write_atomic_restricted_file, DbBackend, DbEngineType, EnvLevel, PreExecuteDecision,
    QueryChunk, QueryReq,
};
use pacer_io::csv_io::{detect_csv_encoding, TranscodingReader};
use pacer_security::OutputRedactor;
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::commands::{
    build_session_cache_key, normalize_display_path, AppState, SESSION_KEY_SEPARATOR,
};

const SCHEMA_CACHE_DIR_NAME: &str = "schema_cache";
const MAX_SCHEMA_CACHE_BYTES: usize = 15 * 1024 * 1024;
const MAX_WORKSPACE_USAGE_FILES: usize = 300;
const MAX_WORKSPACE_USAGE_FILE_BYTES: u64 = 2 * 1024 * 1024;
const MAX_USAGE_HITS_PER_FILE: usize = 20;
const MAX_TOTAL_USAGE_HITS: usize = 500;
const MAX_SCRIPT_ERROR_SAMPLES: usize = 20;
pub const DEFAULT_MAX_STREAM_STATEMENT_BYTES: usize = 16 * 1024 * 1024;

// ============================================================================
// IPC DTOs (100% camelCase aligned with pacergrip/ui/src/api/ipc.ts v0.10.24)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConsoleSessionInfoDto {
    pub session_key: String,
    pub profile_id: String,
    pub profile_name: String,
    pub session_id: String,
    pub in_transaction: bool,
    pub manual_mode: bool,
    pub pending_statements: u32,
    pub search_path: Vec<String>,
    pub last_used_secs_ago: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualExplainNodeDto {
    pub id: String,
    pub parent_id: Option<String>,
    pub operation: String,
    pub object_name: Option<String>,
    pub index_name: Option<String>,
    pub total_cost: f64,
    pub self_cost: f64,
    pub cost_pct: f64,
    pub actual_time_ms: Option<f64>,
    pub est_rows: f64,
    pub actual_rows: Option<f64>,
    pub row_skew_ratio: Option<f64>,
    pub warnings: Vec<String>,
    pub filter: Option<String>,
    pub raw_attributes: Map<String, Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualExplainPlanDto {
    pub dialect: String,
    pub total_cost: f64,
    pub total_time_ms: Option<f64>,
    pub nodes: Vec<VisualExplainNodeDto>,
    pub bottleneck_node_id: Option<String>,
    pub summary_warnings: Vec<String>,
    pub raw_format: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbObjectUsageHitDto {
    pub source_kind: String,
    pub object_name: String,
    pub schema_name: String,
    pub file_path: Option<String>,
    pub line: usize,
    pub snippet: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SafeRenameRefactorPlanDto {
    pub target_kind: String,
    pub schema_name: String,
    pub table_name: String,
    pub old_name: String,
    pub new_name: String,
    pub ddl_statements: Vec<String>,
    pub dependent_usages: Vec<DbObjectUsageHitDto>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SchemaCacheSnapshotDto {
    pub profile_id: String,
    pub updated_at_epoch_ms: i64,
    #[serde(default)]
    pub signature: String,
    #[serde(default)]
    pub databases: Value,
    #[serde(default)]
    pub tables_by_db: Value,
    #[serde(default)]
    pub columns_by_table: Value,
    #[serde(default)]
    pub extra_objects_by_db: Option<Value>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingSqlScriptProgressDto {
    pub job_id: String,
    pub file_path: String,
    pub bytes_processed: u64,
    pub total_bytes: u64,
    pub statements_executed: usize,
    pub statements_failed: usize,
    pub duration_ms: u64,
    pub state: String,
    pub last_error: Option<String>,
    pub errors_sample: Vec<String>,
}

// ============================================================================
// Internal Helpers
// ============================================================================

fn split_session_key(session_key: &str) -> (String, String) {
    if let Some((pid, sid)) = session_key.split_once(SESSION_KEY_SEPARATOR) {
        (pid.to_string(), sid.to_string())
    } else {
        (session_key.to_string(), "default".to_string())
    }
}

fn quote_ident(name: &str, engine: &DbEngineType) -> String {
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase
        | DbEngineType::ClickHouse => format!("`{}`", name.replace('`', "``")),
        DbEngineType::SqlServer => format!("[{}]", name.replace(']', "]]")),
        _ => format!("\"{}\"", name.replace('"', "\"\"")),
    }
}

fn quote_qualified_table(db: &str, table: &str, engine: &DbEngineType) -> String {
    let db_t = db.trim();
    if db_t.is_empty()
        || (matches!(engine, DbEngineType::Sqlite) && db_t.eq_ignore_ascii_case("main"))
    {
        quote_ident(table, engine)
    } else {
        format!("{}.{}", quote_ident(db_t, engine), quote_ident(table, engine))
    }
}

async fn run_collect_rows(
    backend: &Arc<dyn DbBackend>,
    db_name: Option<&str>,
    sql: &str,
    limit: Option<u32>,
    timeout_sec: Option<u32>,
) -> Result<(Vec<String>, Vec<BTreeMap<String, Value>>), String> {
    let (tx, mut rx) = mpsc::channel::<QueryChunk>(32);
    let collector = tokio::spawn(async move {
        let mut columns = Vec::new();
        let mut rows = Vec::new();
        while let Some(chunk) = rx.recv().await {
            if columns.is_empty() && !chunk.columns.is_empty() {
                columns = chunk.columns;
            }
            rows.extend(chunk.rows);
        }
        (columns, rows)
    });

    let req = QueryReq {
        database: db_name.map(ToString::to_string),
        sql: sql.to_string(),
        limit,
        query_id: None,
        timeout_sec,
    };

    let exec_res = if let Some(secs) = timeout_sec.filter(|&s| s > 0) {
        match tokio::time::timeout(
            Duration::from_secs(u64::from(secs)),
            backend.execute_query(req, tx),
        )
        .await
        {
            Ok(res) => res,
            Err(_) => {
                return Err(format!("查询执行超时（超过 {secs} 秒）"));
            }
        }
    } else {
        backend.execute_query(req, tx).await
    };

    let (columns, rows) = collector.await.unwrap_or_default();
    match exec_res {
        Ok(summary) if summary.success => Ok((columns, rows)),
        Ok(summary) => Err(summary
            .error_message
            .unwrap_or_else(|| "SQL 执行失败".to_string())),
        Err(err) => Err(err.to_string()),
    }
}

fn get_ci(row: &BTreeMap<String, Value>, key: &str) -> String {
    row.iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(key))
        .map(|(_, v)| match v {
            Value::Null => String::new(),
            Value::String(s) => s.clone(),
            other => other.to_string(),
        })
        .unwrap_or_default()
}

fn get_ci_opt(row: &BTreeMap<String, Value>, key: &str) -> Option<String> {
    let val = get_ci(row, key);
    let trimmed = val.trim();
    if trimmed.is_empty() {
        None
    } else {
        Some(trimmed.to_string())
    }
}

fn json_as_f64(val: &Value) -> Option<f64> {
    match val {
        Value::Number(n) => n.as_f64(),
        Value::String(s) => s.trim().parse::<f64>().ok(),
        _ => None,
    }
}

fn round2(v: f64) -> f64 {
    if !v.is_finite() {
        0.0
    } else {
        (v * 100.0).round() / 100.0
    }
}

fn is_ident_char(ch: char) -> bool {
    ch.is_alphanumeric() || ch == '_'
}

pub fn validate_schema_identifier(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Schema 名称不能为空".to_string());
    }
    if trimmed.len() > 128 {
        return Err(format!("Schema 名称长度超过 128 字符限制: {trimmed}"));
    }
    if trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/") {
        return Err(format!("Schema 名称包含非法注释片段: {trimmed}"));
    }
    if !trimmed
        .chars()
        .all(|c| c.is_alphanumeric() || matches!(c, '_' | '$' | '-'))
    {
        return Err(format!(
            "非法 Schema 标识符「{trimmed}」：仅允许字母、数字、下划线、$ 或连字符"
        ));
    }
    Ok(trimmed.to_string())
}

fn validate_sql_object_identifier(raw: &str, label: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(format!("{label}不能为空"));
    }
    if trimmed.len() > 128 {
        return Err(format!("{label}长度超过 128 字符限制: {trimmed}"));
    }
    if trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/") {
        return Err(format!("{label}包含非法注释片段: {trimmed}"));
    }
    if !trimmed
        .chars()
        .all(|c| c.is_alphanumeric() || matches!(c, '_' | '$' | '-'))
    {
        return Err(format!(
            "{label}「{trimmed}」包含非法字符，仅允许字母、数字、下划线、$ 或连字符"
        ));
    }
    Ok(trimmed.to_string())
}

// ============================================================================
// 1. Console-level Isolated Sessions (Flagship #5)
// ============================================================================

pub async fn list_console_sessions(
    state: &AppState,
    profile_id: Option<String>,
) -> Result<Vec<ConsoleSessionInfoDto>, String> {
    let filter_pid = profile_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    let snapshot: Vec<(String, Arc<dyn DbBackend>, u64)> = {
        let guard = state.active_backends.read().await;
        guard
            .iter()
            .filter_map(|(key, entry)| {
                let (pid, _) = split_session_key(key);
                if let Some(ref f) = filter_pid {
                    if &pid != f {
                        return None;
                    }
                }
                Some((key.clone(), Arc::clone(&entry.backend), entry.idle_secs()))
            })
            .collect()
    };

    let profile_names: HashMap<String, String> = state
        .connections
        .read()
        .map(|list| {
            list.iter()
                .map(|p| (p.id.clone(), p.name.clone()))
                .collect()
        })
        .unwrap_or_default();

    let search_paths_map: HashMap<String, Vec<String>> = state
        .session_search_paths
        .read()
        .map(|g| g.clone())
        .unwrap_or_default();

    let mut out = Vec::with_capacity(snapshot.len());
    for (session_key, backend, last_used_secs_ago) in snapshot {
        let (pid, sid) = split_session_key(&session_key);
        let profile_name = profile_names
            .get(&pid)
            .cloned()
            .unwrap_or_else(|| pid.clone());
        let tx_status = backend.transaction_status().await.unwrap_or_default();
        let search_path = search_paths_map
            .get(&session_key)
            .cloned()
            .unwrap_or_default();

        out.push(ConsoleSessionInfoDto {
            session_key,
            profile_id: pid,
            profile_name,
            session_id: sid,
            in_transaction: tx_status.in_transaction,
            manual_mode: tx_status.manual_mode,
            pending_statements: tx_status.pending_statements,
            search_path,
            last_used_secs_ago,
        });
    }

    out.sort_by(|a, b| {
        a.profile_name
            .cmp(&b.profile_name)
            .then_with(|| {
                let a_def = a.session_id == "default";
                let b_def = b.session_id == "default";
                b_def.cmp(&a_def)
            })
            .then_with(|| a.session_id.cmp(&b.session_id))
    });

    Ok(out)
}

pub async fn close_console_session(
    state: &AppState,
    profile_id: String,
    session_id: String,
) -> Result<bool, String> {
    let pid = profile_id.trim();
    if pid.is_empty() {
        return Err("连接标识不能为空".to_string());
    }
    let sid = session_id.trim();
    let cache_key = if sid.is_empty() || sid.eq_ignore_ascii_case("default") {
        pid.to_string()
    } else {
        format!("{pid}{SESSION_KEY_SEPARATOR}{sid}")
    };

    let existing = {
        let guard = state.active_backends.read().await;
        guard.get(&cache_key).cloned()
    };

    let Some(cached) = existing else {
        if let Ok(mut sp) = state.session_search_paths.write() {
            sp.remove(&cache_key);
        }
        return Ok(false);
    };

    if let Ok(tx_status) = cached.backend.transaction_status().await {
        if tx_status.in_transaction {
            let _ = cached.backend.rollback_transaction().await;
        }
    }

    let removed = state.remove_exact_active_backend_key(&cache_key).await;
    Ok(removed)
}

// ============================================================================
// 2. Multi-Schema search_path Session Switching (Polish #12)
// ============================================================================

pub async fn set_session_search_path(
    state: &AppState,
    profile_id: String,
    db_name: String,
    schemas: Vec<String>,
    session_id: Option<String>,
) -> Result<Vec<String>, String> {
    let mut validated: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for raw in schemas {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        let clean = validate_schema_identifier(trimmed)?;
        let lower = clean.to_ascii_lowercase();
        if seen.insert(lower) {
            validated.push(clean);
        }
    }
    if validated.is_empty() {
        return Err("请至少提供一个有效的 Schema 名称".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let cache_key = build_session_cache_key(&profile, session_id.as_deref());
    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.trim())
    };

    let (sql_opt, effective_schemas) = match &profile.db_type {
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let quoted: Vec<String> = validated
                .iter()
                .map(|s| format!("\"{}\"", s.replace('"', "\"\"")))
                .collect();
            (
                Some(format!("SET search_path TO {}", quoted.join(", "))),
                validated,
            )
        }
        DbEngineType::Unknown(raw) if raw.to_ascii_lowercase().contains("greenplum") => {
            let quoted: Vec<String> = validated
                .iter()
                .map(|s| format!("\"{}\"", s.replace('"', "\"\"")))
                .collect();
            (
                Some(format!("SET search_path TO {}", quoted.join(", "))),
                validated,
            )
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            let primary = validated[0].clone();
            (
                Some(format!(
                    "ALTER SESSION SET CURRENT_SCHEMA = \"{}\"",
                    primary.replace('"', "\"\"")
                )),
                vec![primary],
            )
        }
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase
        | DbEngineType::ClickHouse => {
            let primary = validated[0].clone();
            (
                Some(format!("USE `{}`", primary.replace('`', "``"))),
                vec![primary],
            )
        }
        DbEngineType::Unknown(raw)
            if raw.to_ascii_lowercase().contains("doris")
                || raw.to_ascii_lowercase().contains("starrocks") =>
        {
            let primary = validated[0].clone();
            (
                Some(format!("USE `{}`", primary.replace('`', "``"))),
                vec![primary],
            )
        }
        DbEngineType::SqlServer => {
            let primary = validated[0].clone();
            (
                Some(format!("USE [{}]", primary.replace(']', "]]"))),
                vec![primary],
            )
        }
        DbEngineType::Sqlite | DbEngineType::DuckDb => (None, validated),
        _ => {
            let primary = validated[0].clone();
            (None, vec![primary])
        }
    };

    if let Some(sql) = sql_opt {
        run_collect_rows(&backend, db_opt, &sql, Some(1), Some(15))
            .await
            .map_err(|e| state.redactor.redact_text(&e))?;
    }

    if let Ok(mut guard) = state.session_search_paths.write() {
        guard.insert(cache_key, effective_schemas.clone());
    }

    Ok(effective_schemas)
}

// ============================================================================
// 3. Visual Execution Plan Parser & Executor (Flagship #2)
// ============================================================================

fn compute_row_skew(est_rows: f64, actual_rows: f64) -> f64 {
    if est_rows <= 0.0 && actual_rows <= 0.0 {
        return 1.0;
    }
    let est = est_rows.max(1.0);
    let act = actual_rows.max(1.0);
    round2((act / est).max(est / act))
}

fn finalize_explain_plan(
    dialect: String,
    mut nodes: Vec<VisualExplainNodeDto>,
    explicit_total_cost: Option<f64>,
    total_time_ms: Option<f64>,
    raw_format: &str,
) -> VisualExplainPlanDto {
    // Map parent_id -> sum of direct children total_cost
    let mut children_cost_sum: HashMap<String, f64> = HashMap::new();
    for node in &nodes {
        if let Some(ref pid) = node.parent_id {
            *children_cost_sum.entry(pid.clone()).or_insert(0.0) += node.total_cost.max(0.0);
        }
    }

    for node in &mut nodes {
        let child_sum = children_cost_sum.get(&node.id).copied().unwrap_or(0.0);
        if node.self_cost <= 0.0 {
            node.self_cost = round2((node.total_cost - child_sum).max(0.0));
        } else {
            node.self_cost = round2(node.self_cost);
        }
        node.total_cost = round2(node.total_cost.max(0.0));

        if let Some(act) = node.actual_rows {
            let ratio = compute_row_skew(node.est_rows, act);
            node.row_skew_ratio = Some(ratio);
            if ratio >= 10.0 {
                let msg = format!(
                    "预估与实际行数偏差 >= 10x（偏差 {ratio:.1}x，预估 {:.0} / 实际 {:.0}），建议更新表统计信息",
                    node.est_rows, act
                );
                if !node.warnings.iter().any(|w| w.contains("偏差 >= 10x")) {
                    node.warnings.push(msg);
                }
            }
        }
    }

    let max_node_cost = nodes
        .iter()
        .map(|n| n.total_cost)
        .fold(0.0_f64, f64::max);
    let sum_self_cost: f64 = nodes.iter().map(|n| n.self_cost).sum();
    let total_cost = round2(
        explicit_total_cost
            .filter(|c| *c > 0.0)
            .unwrap_or_else(|| max_node_cost.max(sum_self_cost)),
    );

    if total_cost > 0.0 {
        for node in &mut nodes {
            let pct = (node.self_cost / total_cost * 100.0).clamp(0.0, 100.0);
            node.cost_pct = round2(pct);
        }
    } else if !nodes.is_empty() {
        // Fallback: distribute cost_pct by actual_time_ms or est_rows when engine has no cost model (e.g., SQLite)
        let total_act_ms: f64 = nodes
            .iter()
            .filter_map(|n| n.actual_time_ms)
            .sum();
        if total_act_ms > 0.0 {
            for node in &mut nodes {
                let ms = node.actual_time_ms.unwrap_or(0.0).max(0.0);
                node.cost_pct = round2((ms / total_act_ms * 100.0).clamp(0.0, 100.0));
            }
        } else {
            let total_rows: f64 = nodes.iter().map(|n| n.est_rows.max(0.0)).sum();
            if total_rows > 0.0 {
                for node in &mut nodes {
                    node.cost_pct =
                        round2((node.est_rows.max(0.0) / total_rows * 100.0).clamp(0.0, 100.0));
                }
            } else {
                let even = round2(100.0 / nodes.len() as f64);
                for node in &mut nodes {
                    node.cost_pct = even;
                }
            }
        }
    }

    // Identify bottleneck node: prefer highest self_time if analyze times exist, else highest self_cost, else highest cost_pct
    let mut children_time_sum: HashMap<String, f64> = HashMap::new();
    for node in &nodes {
        if let (Some(ref pid), Some(t)) = (&node.parent_id, node.actual_time_ms) {
            *children_time_sum.entry(pid.clone()).or_insert(0.0) += t.max(0.0);
        }
    }
    let has_any_time = nodes.iter().any(|n| n.actual_time_ms.is_some());
    let bottleneck_node_id = nodes
        .iter()
        .max_by(|a, b| {
            let score = |n: &VisualExplainNodeDto| -> (f64, f64, f64) {
                let self_t = if has_any_time {
                    let child_t = children_time_sum.get(&n.id).copied().unwrap_or(0.0);
                    n.actual_time_ms
                        .map(|t| (t - child_t).max(0.0))
                        .unwrap_or(0.0)
                } else {
                    0.0
                };
                (self_t, n.self_cost, n.cost_pct)
            };
            score(a)
                .partial_cmp(&score(b))
                .unwrap_or(std::cmp::Ordering::Equal)
        })
        .map(|n| n.id.clone());

    let mut summary_warnings: Vec<String> = Vec::new();
    let mut seen_warn: HashSet<String> = HashSet::new();
    for node in &nodes {
        for w in &node.warnings {
            let tagged = match &node.object_name {
                Some(obj) => format!("[{} · {}] {}", node.operation, obj, w),
                None => format!("[{}] {}", node.operation, w),
            };
            if seen_warn.insert(tagged.clone()) {
                summary_warnings.push(tagged);
            }
        }
    }

    VisualExplainPlanDto {
        dialect,
        total_cost,
        total_time_ms: total_time_ms.map(round2),
        nodes,
        bottleneck_node_id,
        summary_warnings,
        raw_format: raw_format.to_string(),
    }
}

pub fn parse_postgres_explain_json(
    raw: &Value,
    dialect: &str,
) -> Result<VisualExplainPlanDto, String> {
    let owned_parsed;
    let effective = match raw {
        Value::String(s) => {
            owned_parsed = serde_json::from_str::<Value>(s)
                .map_err(|e| format!("解析执行计划 JSON 失败: {e}"))?;
            &owned_parsed
        }
        other => other,
    };

    let root_obj = match effective {
        Value::Array(arr) => arr
            .first()
            .and_then(Value::as_object)
            .ok_or_else(|| "执行计划 JSON 数组为空或结构无效".to_string())?,
        Value::Object(obj) => obj,
        _ => return Err("执行计划 JSON 根节点格式无效".to_string()),
    };

    let plan_root = root_obj
        .get("Plan")
        .ok_or_else(|| "执行计划 JSON 缺少 Plan 根节点".to_string())?;

    let planning_ms = root_obj.get("Planning Time").and_then(json_as_f64);
    let execution_ms = root_obj.get("Execution Time").and_then(json_as_f64);

    let mut nodes: Vec<VisualExplainNodeDto> = Vec::new();
    let mut next_id = 0usize;

    fn visit_pg_node(
        node_val: &Value,
        parent_id: Option<String>,
        nodes: &mut Vec<VisualExplainNodeDto>,
        next_id: &mut usize,
    ) {
        let Some(obj) = node_val.as_object() else {
            return;
        };
        let id = format!("n{}", *next_id);
        *next_id += 1;

        let base_op = obj
            .get("Node Type")
            .and_then(Value::as_str)
            .unwrap_or("Plan Node");
        let join_type = obj.get("Join Type").and_then(Value::as_str);
        let strategy = obj.get("Strategy").and_then(Value::as_str);
        let operation = if let Some(jt) = join_type {
            format!("{base_op} ({jt})")
        } else if let Some(st) = strategy {
            format!("{base_op} ({st})")
        } else {
            base_op.to_string()
        };

        let schema = obj.get("Schema").and_then(Value::as_str);
        let relation = obj
            .get("Relation Name")
            .and_then(Value::as_str)
            .or_else(|| obj.get("CTE Name").and_then(Value::as_str))
            .or_else(|| obj.get("Alias").and_then(Value::as_str));
        let object_name = match (schema, relation) {
            (Some(s), Some(r)) if !s.is_empty() => Some(format!("{s}.{r}")),
            (_, Some(r)) if !r.is_empty() => Some(r.to_string()),
            _ => None,
        };

        let index_name = obj
            .get("Index Name")
            .and_then(Value::as_str)
            .map(ToString::to_string);

        let total_cost = obj
            .get("Total Cost")
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        let est_rows = obj
            .get("Plan Rows")
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        let actual_rows = obj.get("Actual Rows").and_then(json_as_f64);
        let actual_loops = obj
            .get("Actual Loops")
            .and_then(json_as_f64)
            .unwrap_or(1.0)
            .max(1.0);
        let actual_time_ms = obj
            .get("Actual Total Time")
            .and_then(json_as_f64)
            .map(|t| round2(t * actual_loops));

        let mut filter_parts = Vec::new();
        for key in [
            "Index Cond",
            "Hash Cond",
            "Merge Cond",
            "Join Filter",
            "Filter",
            "One-Time Filter",
        ] {
            if let Some(s) = obj.get(key).and_then(Value::as_str) {
                if !s.trim().is_empty() {
                    filter_parts.push(format!("{key}: {s}"));
                }
            }
        }
        if let Some(sort_keys) = obj.get("Sort Key").and_then(Value::as_array) {
            let ks: Vec<&str> = sort_keys.iter().filter_map(Value::as_str).collect();
            if !ks.is_empty() {
                filter_parts.push(format!("Sort Key: {}", ks.join(", ")));
            }
        }
        let filter = if filter_parts.is_empty() {
            None
        } else {
            Some(filter_parts.join(" | "))
        };

        let mut warnings = Vec::new();
        if base_op.eq_ignore_ascii_case("Seq Scan") {
            warnings.push("全表扫描：未命中索引，建议检查过滤条件并创建合适索引".to_string());
        }
        let sort_space_type = obj
            .get("Sort Space Type")
            .and_then(Value::as_str)
            .unwrap_or("");
        let temp_written = obj
            .get("Temp Written Blocks")
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        if sort_space_type.eq_ignore_ascii_case("Disk") || temp_written > 0.0 {
            warnings.push(
                "文件排序/临时表落盘：排序或哈希溢出到磁盘，建议补充排序索引或增大工作内存"
                    .to_string(),
            );
        }
        if base_op.eq_ignore_ascii_case("Nested Loop") && est_rows >= 10_000.0 {
            warnings.push("高开销嵌套循环连接：预估行数较大，建议检查连接键索引".to_string());
        }
        if let (Some(removed), Some(act)) = (
            obj.get("Rows Removed by Filter").and_then(json_as_f64),
            actual_rows,
        ) {
            if removed >= 1_000.0 && removed > act * 5.0 {
                warnings.push(format!(
                    "过滤丢弃行数过高（丢弃 {removed:.0} 行 / 保留 {act:.0} 行），建议优化索引选择性"
                ));
            }
        }

        let mut raw_attributes = Map::new();
        for (k, v) in obj {
            if k == "Plans" {
                continue;
            }
            raw_attributes.insert(k.clone(), v.clone());
        }

        nodes.push(VisualExplainNodeDto {
            id: id.clone(),
            parent_id,
            operation,
            object_name,
            index_name,
            total_cost,
            self_cost: 0.0,
            cost_pct: 0.0,
            actual_time_ms,
            est_rows,
            actual_rows,
            row_skew_ratio: None,
            warnings,
            filter,
            raw_attributes,
        });

        if let Some(children) = obj.get("Plans").and_then(Value::as_array) {
            for child in children {
                visit_pg_node(child, Some(id.clone()), nodes, next_id);
            }
        }
    }

    visit_pg_node(plan_root, None, &mut nodes, &mut next_id);

    let root_cost = nodes.first().map(|n| n.total_cost);
    let total_time_ms = match (planning_ms, execution_ms) {
        (Some(p), Some(e)) => Some(p + e),
        (None, Some(e)) => Some(e),
        _ => nodes.first().and_then(|n| n.actual_time_ms),
    };

    Ok(finalize_explain_plan(
        dialect.to_string(),
        nodes,
        root_cost,
        total_time_ms,
        "json",
    ))
}

pub fn parse_mysql_explain_json(
    raw: &Value,
    dialect: &str,
) -> Result<VisualExplainPlanDto, String> {
    let owned_parsed;
    let effective = match raw {
        Value::String(s) => {
            owned_parsed = serde_json::from_str::<Value>(s)
                .map_err(|e| format!("解析执行计划 JSON 失败: {e}"))?;
            &owned_parsed
        }
        other => other,
    };

    let root_obj = effective
        .as_object()
        .ok_or_else(|| "执行计划 JSON 根节点格式无效".to_string())?;

    let mut nodes: Vec<VisualExplainNodeDto> = Vec::new();
    let mut next_id = 0usize;

    fn extract_mysql_cost(obj: &Map<String, Value>) -> f64 {
        if let Some(ci) = obj.get("cost_info").and_then(Value::as_object) {
            if let Some(c) = ci.get("query_cost").and_then(json_as_f64) {
                return c;
            }
            if let Some(c) = ci.get("prefix_cost").and_then(json_as_f64) {
                return c;
            }
            let read_c = ci.get("read_cost").and_then(json_as_f64).unwrap_or(0.0);
            let eval_c = ci.get("eval_cost").and_then(json_as_f64).unwrap_or(0.0);
            let sort_c = ci.get("sort_cost").and_then(json_as_f64).unwrap_or(0.0);
            if read_c + eval_c + sort_c > 0.0 {
                return read_c + eval_c + sort_c;
            }
        }
        0.0
    }

    fn copy_scalar_attrs(obj: &Map<String, Value>) -> Map<String, Value> {
        let mut attrs = Map::new();
        for (k, v) in obj {
            if matches!(
                k.as_str(),
                "nested_loop"
                    | "table"
                    | "ordering_operation"
                    | "grouping_operation"
                    | "duplicates_removal"
                    | "windowing"
                    | "union_result"
                    | "query_specifications"
                    | "attached_subqueries"
                    | "materialized_from_subquery"
                    | "query_block"
            ) {
                continue;
            }
            attrs.insert(k.clone(), v.clone());
        }
        attrs
    }

    fn visit_mysql_table(
        tbl: &Map<String, Value>,
        parent_id: Option<String>,
        nodes: &mut Vec<VisualExplainNodeDto>,
        next_id: &mut usize,
    ) {
        let id = format!("n{}", *next_id);
        *next_id += 1;

        let access_type = tbl
            .get("access_type")
            .and_then(Value::as_str)
            .unwrap_or("scan");
        let table_name = tbl
            .get("table_name")
            .and_then(Value::as_str)
            .map(ToString::to_string);
        let key = tbl
            .get("key")
            .and_then(Value::as_str)
            .map(ToString::to_string);

        let operation = match access_type.to_ascii_lowercase().as_str() {
            "all" => "Full Table Scan (ALL)".to_string(),
            "index" => "Full Index Scan (index)".to_string(),
            "range" => "Index Range Scan (range)".to_string(),
            "ref" | "eq_ref" | "const" | "system" | "ref_or_null" | "index_merge" => {
                format!("Index Lookup ({access_type})")
            }
            other => format!("Table Access ({other})"),
        };

        let cost_info = tbl.get("cost_info").and_then(Value::as_object);
        let read_cost = cost_info
            .and_then(|c| c.get("read_cost"))
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        let eval_cost = cost_info
            .and_then(|c| c.get("eval_cost"))
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        let prefix_cost = cost_info
            .and_then(|c| c.get("prefix_cost"))
            .and_then(json_as_f64)
            .unwrap_or(0.0);
        let self_cost = if read_cost + eval_cost > 0.0 {
            read_cost + eval_cost
        } else {
            prefix_cost
        };
        let total_cost = prefix_cost.max(self_cost);

        let est_rows = tbl
            .get("rows_examined_per_scan")
            .and_then(json_as_f64)
            .or_else(|| tbl.get("rows_produced_per_join").and_then(json_as_f64))
            .unwrap_or(0.0);
        let actual_rows = tbl.get("actual_rows").and_then(json_as_f64);
        let actual_time_ms = tbl
            .get("actual_last_row_ms")
            .and_then(json_as_f64)
            .or_else(|| tbl.get("actual_total_time_ms").and_then(json_as_f64));

        let filter = tbl
            .get("attached_condition")
            .and_then(Value::as_str)
            .map(ToString::to_string);

        let mut warnings = Vec::new();
        if access_type.eq_ignore_ascii_case("ALL") {
            warnings.push(
                "全表扫描 (access_type=ALL)：未命中索引，建议为过滤或连接列建立索引".to_string(),
            );
        } else if access_type.eq_ignore_ascii_case("index") {
            warnings.push("全索引扫描 (access_type=index)：扫描整棵索引树".to_string());
        }
        if tbl
            .get("using_filesort")
            .and_then(Value::as_bool)
            .unwrap_or(false)
            || tbl
                .get("using_temporary_table")
                .and_then(Value::as_bool)
                .unwrap_or(false)
        {
            warnings.push("文件排序/临时表落盘：存在额外排序或临时表开销".to_string());
        }

        nodes.push(VisualExplainNodeDto {
            id: id.clone(),
            parent_id,
            operation,
            object_name: table_name,
            index_name: key,
            total_cost,
            self_cost,
            cost_pct: 0.0,
            actual_time_ms,
            est_rows,
            actual_rows,
            row_skew_ratio: None,
            warnings,
            filter,
            raw_attributes: copy_scalar_attrs(tbl),
        });

        if let Some(mat) = tbl
            .get("materialized_from_subquery")
            .and_then(Value::as_object)
        {
            if let Some(qb) = mat.get("query_block").and_then(Value::as_object) {
                visit_mysql_block(qb, Some(id.clone()), "Materialized Subquery", nodes, next_id);
            }
        }
        if let Some(subs) = tbl.get("attached_subqueries").and_then(Value::as_array) {
            for sub in subs {
                if let Some(qb) = sub
                    .as_object()
                    .and_then(|o| o.get("query_block"))
                    .and_then(Value::as_object)
                {
                    visit_mysql_block(qb, Some(id.clone()), "Attached Subquery", nodes, next_id);
                }
            }
        }
    }

    fn visit_mysql_block(
        obj: &Map<String, Value>,
        parent_id: Option<String>,
        op_label: &str,
        nodes: &mut Vec<VisualExplainNodeDto>,
        next_id: &mut usize,
    ) {
        let id = format!("n{}", *next_id);
        *next_id += 1;

        let total_cost = extract_mysql_cost(obj);
        let using_filesort = obj
            .get("using_filesort")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let using_temp = obj
            .get("using_temporary_table")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let mut warnings = Vec::new();
        if using_filesort || using_temp {
            let mut tags = Vec::new();
            if using_filesort {
                tags.push("Using filesort");
            }
            if using_temp {
                tags.push("Using temporary");
            }
            warnings.push(format!(
                "文件排序/临时表落盘：触发 {}，建议增加匹配排序/分组列的联合索引",
                tags.join(" + ")
            ));
        }

        let sort_cost = obj
            .get("cost_info")
            .and_then(Value::as_object)
            .and_then(|c| c.get("sort_cost"))
            .and_then(json_as_f64)
            .unwrap_or(0.0);

        nodes.push(VisualExplainNodeDto {
            id: id.clone(),
            parent_id,
            operation: op_label.to_string(),
            object_name: obj
                .get("table_name")
                .and_then(Value::as_str)
                .map(ToString::to_string),
            index_name: None,
            total_cost,
            self_cost: sort_cost,
            cost_pct: 0.0,
            actual_time_ms: obj.get("actual_last_row_ms").and_then(json_as_f64),
            est_rows: obj
                .get("rows_examined_per_scan")
                .and_then(json_as_f64)
                .unwrap_or(0.0),
            actual_rows: obj.get("actual_rows").and_then(json_as_f64),
            row_skew_ratio: None,
            warnings,
            filter: None,
            raw_attributes: copy_scalar_attrs(obj),
        });

        for (child_key, label) in [
            ("ordering_operation", "Sort (ORDER BY)"),
            ("grouping_operation", "Aggregate (GROUP BY)"),
            ("duplicates_removal", "Distinct / Dedup"),
            ("windowing", "Window Function"),
            ("union_result", "Union Result"),
        ] {
            if let Some(child_obj) = obj.get(child_key).and_then(Value::as_object) {
                visit_mysql_block(child_obj, Some(id.clone()), label, nodes, next_id);
            }
        }

        if let Some(nl) = obj.get("nested_loop").and_then(Value::as_array) {
            for item in nl {
                if let Some(tbl) = item
                    .as_object()
                    .and_then(|o| o.get("table"))
                    .and_then(Value::as_object)
                {
                    visit_mysql_table(tbl, Some(id.clone()), nodes, next_id);
                }
            }
        }

        if let Some(tbl) = obj.get("table").and_then(Value::as_object) {
            visit_mysql_table(tbl, Some(id.clone()), nodes, next_id);
        }

        if let Some(specs) = obj.get("query_specifications").and_then(Value::as_array) {
            for spec in specs {
                if let Some(qb) = spec
                    .as_object()
                    .and_then(|o| o.get("query_block"))
                    .and_then(Value::as_object)
                {
                    visit_mysql_block(qb, Some(id.clone()), "Union Branch", nodes, next_id);
                }
            }
        }
    }

    if let Some(qb) = root_obj.get("query_block").and_then(Value::as_object) {
        let label = qb
            .get("select_id")
            .and_then(json_as_f64)
            .map(|id| format!("Query Block #{}", id as i64))
            .unwrap_or_else(|| "Query Block".to_string());
        visit_mysql_block(qb, None, &label, &mut nodes, &mut next_id);
    } else if let Some(tbl) = root_obj.get("table").and_then(Value::as_object) {
        visit_mysql_table(tbl, None, &mut nodes, &mut next_id);
    } else {
        return Err("执行计划 JSON 缺少 query_block 节点".to_string());
    }

    let root_cost = nodes.first().map(|n| n.total_cost);
    let total_time_ms = nodes.first().and_then(|n| n.actual_time_ms);

    Ok(finalize_explain_plan(
        dialect.to_string(),
        nodes,
        root_cost,
        total_time_ms,
        "json",
    ))
}

fn parse_sqlite_detail(detail: &str) -> (String, Option<String>, Option<String>, Vec<String>) {
    let upper = detail.to_ascii_uppercase();
    let mut warnings = Vec::new();
    let mut object_name = None;
    let mut index_name = None;

    if upper.contains("TEMP B-TREE") {
        warnings.push("文件排序/临时表落盘：使用临时 B-Tree 进行排序或分组".to_string());
        return (
            "Temp B-Tree Sort".to_string(),
            None,
            None,
            warnings,
        );
    }

    let tokens: Vec<&str> = detail.split_whitespace().collect();
    if let Some(pos) = tokens
        .iter()
        .position(|t| t.eq_ignore_ascii_case("SCAN") || t.eq_ignore_ascii_case("SEARCH"))
    {
        let verb = tokens[pos].to_ascii_uppercase();
        let mut tbl_idx = pos + 1;
        if tokens
            .get(tbl_idx)
            .is_some_and(|t| t.eq_ignore_ascii_case("TABLE"))
        {
            tbl_idx += 1;
        }
        if let Some(tname) = tokens.get(tbl_idx) {
            object_name = Some(tname.trim_matches(|c| c == '"' || c == '`' || c == ',').to_string());
        }
        if let Some(idx_pos) = tokens.iter().position(|t| t.eq_ignore_ascii_case("INDEX")) {
            if let Some(iname) = tokens.get(idx_pos + 1) {
                let clean_idx = iname
                    .trim_matches(|c| c == '"' || c == '`' || c == '(' || c == ')')
                    .to_string();
                if !clean_idx.is_empty() && !clean_idx.eq_ignore_ascii_case("INTEGER") {
                    index_name = Some(clean_idx);
                }
            }
        }
        let is_covering = upper.contains("COVERING INDEX");
        let has_index = upper.contains("USING INDEX")
            || is_covering
            || upper.contains("PRIMARY KEY")
            || upper.contains("ROWID");
        if verb == "SCAN" && !has_index {
            warnings.push("全表扫描：未命中索引，建议为查询条件列创建索引".to_string());
            return ("Full Table Scan".to_string(), object_name, index_name, warnings);
        }
        let op = if is_covering {
            "Covering Index Scan".to_string()
        } else if verb == "SEARCH" {
            "Index Search".to_string()
        } else {
            "Index Scan".to_string()
        };
        return (op, object_name, index_name, warnings);
    }

    (detail.to_string(), object_name, index_name, warnings)
}

pub fn parse_tabular_explain_rows(
    columns: &[String],
    rows: &[BTreeMap<String, Value>],
    dialect: &str,
) -> VisualExplainPlanDto {
    let lower_cols: Vec<String> = columns.iter().map(|c| c.to_ascii_lowercase()).collect();
    let is_sqlite_qp =
        lower_cols.iter().any(|c| c == "detail") && lower_cols.iter().any(|c| c == "parent");
    let is_tidb_plan = lower_cols.iter().any(|c| c == "estrows")
        || lower_cols.iter().any(|c| c == "operator info");
    let is_mysql_tab =
        lower_cols.iter().any(|c| c == "select_type") && lower_cols.iter().any(|c| c == "type");

    let mut nodes: Vec<VisualExplainNodeDto> = Vec::with_capacity(rows.len());

    if is_sqlite_qp {
        for (i, row) in rows.iter().enumerate() {
            let id_num = get_ci(row, "id");
            let parent_num = get_ci(row, "parent");
            let detail = get_ci(row, "detail");
            let id = if id_num.is_empty() {
                format!("n{i}")
            } else {
                format!("n{id_num}")
            };
            let parent_id = if parent_num.is_empty() || parent_num == "0" {
                None
            } else {
                Some(format!("n{parent_num}"))
            };
            let (operation, object_name, index_name, warnings) = parse_sqlite_detail(&detail);
            let mut raw_attributes = Map::new();
            for (k, v) in row {
                raw_attributes.insert(k.clone(), v.clone());
            }
            nodes.push(VisualExplainNodeDto {
                id,
                parent_id,
                operation,
                object_name,
                index_name,
                total_cost: 0.0,
                self_cost: 0.0,
                cost_pct: 0.0,
                actual_time_ms: None,
                est_rows: 0.0,
                actual_rows: None,
                row_skew_ratio: None,
                warnings,
                filter: if detail.is_empty() { None } else { Some(detail) },
                raw_attributes,
            });
        }
    } else if is_tidb_plan {
        let mut depth_stack: Vec<(usize, String)> = Vec::new();
        for (i, row) in rows.iter().enumerate() {
            let raw_id = get_ci(row, "id");
            let depth = raw_id
                .chars()
                .take_while(|c| matches!(c, ' ' | '│' | '├' | '└' | '─' | '\t'))
                .count();
            let clean_op = raw_id
                .trim_start_matches([' ', '│', '├', '└', '─', '\t'])
                .to_string();
            let node_id = format!("n{i}");
            while depth_stack.last().is_some_and(|(d, _)| *d >= depth) {
                depth_stack.pop();
            }
            let parent_id = depth_stack.last().map(|(_, pid)| pid.clone());
            depth_stack.push((depth, node_id.clone()));

            let est_rows = get_ci(row, "estRows").parse::<f64>().unwrap_or(0.0);
            let actual_rows = get_ci_opt(row, "actRows").and_then(|s| s.parse::<f64>().ok());
            let access_obj = get_ci_opt(row, "access object");
            let op_info = get_ci_opt(row, "operator info");

            let mut warnings = Vec::new();
            if clean_op.to_ascii_lowercase().contains("tablefullscan") {
                warnings.push("全表扫描 (TableFullScan)：建议检查索引条件".to_string());
            }
            if clean_op.to_ascii_lowercase().contains("sort") {
                let exec_info = get_ci(row, "execution info").to_ascii_lowercase();
                if exec_info.contains("disk") {
                    warnings.push("文件排序/临时表落盘：排序溢出到磁盘".to_string());
                }
            }

            let mut raw_attributes = Map::new();
            for (k, v) in row {
                raw_attributes.insert(k.clone(), v.clone());
            }
            nodes.push(VisualExplainNodeDto {
                id: node_id,
                parent_id,
                operation: if clean_op.is_empty() {
                    format!("Step {}", i + 1)
                } else {
                    clean_op
                },
                object_name: access_obj,
                index_name: None,
                total_cost: est_rows,
                self_cost: est_rows,
                cost_pct: 0.0,
                actual_time_ms: None,
                est_rows,
                actual_rows,
                row_skew_ratio: None,
                warnings,
                filter: op_info,
                raw_attributes,
            });
        }
    } else if is_mysql_tab {
        for (i, row) in rows.iter().enumerate() {
            let access_type = get_ci(row, "type");
            let table = get_ci_opt(row, "table");
            let key = get_ci_opt(row, "key");
            let extra = get_ci(row, "Extra");
            let est_rows = get_ci(row, "rows").parse::<f64>().unwrap_or(0.0);
            let select_type = get_ci(row, "select_type");

            let mut warnings = Vec::new();
            if access_type.eq_ignore_ascii_case("ALL") {
                warnings.push("全表扫描 (type=ALL)：未命中索引，建议添加合适索引".to_string());
            } else if access_type.eq_ignore_ascii_case("index") {
                warnings.push("全索引扫描 (type=index)：扫描整棵索引树".to_string());
            }
            let extra_low = extra.to_ascii_lowercase();
            if extra_low.contains("using filesort") || extra_low.contains("using temporary") {
                warnings.push("文件排序/临时表落盘：触发 Using filesort 或 Using temporary".to_string());
            }

            let mut raw_attributes = Map::new();
            for (k, v) in row {
                raw_attributes.insert(k.clone(), v.clone());
            }
            let op = if access_type.is_empty() {
                select_type
            } else if select_type.is_empty() {
                access_type
            } else {
                format!("{select_type} ({access_type})")
            };
            nodes.push(VisualExplainNodeDto {
                id: format!("n{i}"),
                parent_id: if i == 0 { None } else { Some("n0".to_string()) },
                operation: op,
                object_name: table,
                index_name: key,
                total_cost: est_rows,
                self_cost: est_rows,
                cost_pct: 0.0,
                actual_time_ms: None,
                est_rows,
                actual_rows: None,
                row_skew_ratio: None,
                warnings,
                filter: if extra.is_empty() { None } else { Some(extra) },
                raw_attributes,
            });
        }
    } else {
        for (i, row) in rows.iter().enumerate() {
            let line_text = row
                .values()
                .map(|v| match v {
                    Value::String(s) => s.clone(),
                    Value::Null => String::new(),
                    other => other.to_string(),
                })
                .filter(|s| !s.trim().is_empty())
                .collect::<Vec<_>>()
                .join(" | ");
            let upper = line_text.to_ascii_uppercase();
            let mut warnings = Vec::new();
            if upper.contains("SEQ SCAN")
                || upper.contains("TABLE ACCESS FULL")
                || upper.contains("FULL TABLE SCAN")
            {
                warnings.push("全表扫描：建议核查过滤条件与索引覆盖".to_string());
            }
            if upper.contains("FILESORT")
                || upper.contains("TEMPORARY")
                || upper.contains("EXTERNAL MERGE")
            {
                warnings.push("文件排序/临时表落盘：存在额外排序或临时表开销".to_string());
            }
            let mut raw_attributes = Map::new();
            for (k, v) in row {
                raw_attributes.insert(k.clone(), v.clone());
            }
            nodes.push(VisualExplainNodeDto {
                id: format!("n{i}"),
                parent_id: if i == 0 {
                    None
                } else {
                    Some(format!("n{}", i - 1))
                },
                operation: if line_text.is_empty() {
                    format!("Plan Step {}", i + 1)
                } else {
                    line_text.chars().take(120).collect()
                },
                object_name: get_ci_opt(row, "table")
                    .or_else(|| get_ci_opt(row, "object_name"))
                    .or_else(|| get_ci_opt(row, "relation")),
                index_name: get_ci_opt(row, "key").or_else(|| get_ci_opt(row, "index")),
                total_cost: get_ci(row, "cost").parse::<f64>().unwrap_or(0.0),
                self_cost: 0.0,
                cost_pct: 0.0,
                actual_time_ms: None,
                est_rows: get_ci(row, "rows")
                    .parse::<f64>()
                    .or_else(|_| get_ci(row, "cardinality").parse::<f64>())
                    .unwrap_or(0.0),
                actual_rows: None,
                row_skew_ratio: None,
                warnings,
                filter: if line_text.is_empty() {
                    None
                } else {
                    Some(line_text)
                },
                raw_attributes,
            });
        }
    }

    finalize_explain_plan(dialect.to_string(), nodes, None, None, "tabular")
}

pub async fn explain_visual_plan(
    state: &AppState,
    profile_id: String,
    db_name: String,
    sql: String,
    analyze: bool,
) -> Result<VisualExplainPlanDto, String> {
    let clean_sql = sql.trim().trim_end_matches(';').trim().to_string();
    if clean_sql.is_empty() {
        return Err("执行计划分析需要提供有效的 SQL 查询语句".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let analysis = analyze_sql(&clean_sql, &profile.db_type);
    if analysis.statements.is_empty() {
        return Err("执行计划分析需要提供有效的 SQL 查询语句".to_string());
    }
    if analysis.statements.len() > 1 {
        return Err("安全限制：执行计划分析仅允许单条只读查询语句，禁止拼接多条语句".to_string());
    }
    let is_read_only = matches!(analysis.overall_kind, SqlAccessKind::ReadOnly);
    if !is_read_only {
        return Err(format!(
            "安全限制：可视化执行计划仅允许只读查询语句，已拒绝执行 {} 类型语句",
            analysis.statements[0].statement_type
        ));
    }

    if analyze {
        if profile.env == EnvLevel::Prod {
            return Err(
                "安全保护：生产环境 (PROD) 禁止执行实际执行计划分析 (EXPLAIN ANALYZE)，避免实际运行查询影响线上性能；请关闭「实际执行统计」仅查看预估执行计划。"
                    .to_string(),
            );
        }
        let upper_head = clean_sql
            .split_whitespace()
            .next()
            .unwrap_or("")
            .to_ascii_uppercase();
        if upper_head == "EXPLAIN" {
            return Err("请直接输入待分析的 SELECT 查询语句，无需手工添加 EXPLAIN 前缀".to_string());
        }
    }

    match state
        .extensions
        .check_before_execute(&profile, Some(db_name.as_str()), &clean_sql)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?
    {
        PreExecuteDecision::Allow => {}
        PreExecuteDecision::RequireApproval { reason } => {
            return Err(format!("EXTENSION_APPROVAL_REQUIRED: {reason}"));
        }
        PreExecuteDecision::Block { reason } => {
            return Err(format!("EXTENSION_BLOCKED: {reason}"));
        }
    }

    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    match profile.db_type {
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let explain_sql = if analyze {
                format!("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) {clean_sql}")
            } else {
                format!("EXPLAIN (FORMAT JSON) {clean_sql}")
            };
            if let Ok((_, rows)) =
                run_collect_rows(&backend, db_opt, &explain_sql, Some(10), Some(30)).await
            {
                if let Some(first_val) = rows.first().and_then(|r| r.values().next()) {
                    if let Ok(plan) = parse_postgres_explain_json(first_val, &dialect) {
                        return Ok(plan);
                    }
                }
            }
            let exp = backend
                .explain(&db_name, &clean_sql)
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            Ok(parse_tabular_explain_rows(&exp.columns, &exp.rows, &dialect))
        }
        DbEngineType::TiDb => {
            if analyze {
                let explain_sql = format!("EXPLAIN ANALYZE {clean_sql}");
                if let Ok((cols, rows)) =
                    run_collect_rows(&backend, db_opt, &explain_sql, Some(500), Some(30)).await
                {
                    return Ok(parse_tabular_explain_rows(&cols, &rows, &dialect));
                }
            }
            let exp = backend
                .explain(&db_name, &clean_sql)
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            Ok(parse_tabular_explain_rows(&exp.columns, &exp.rows, &dialect))
        }
        DbEngineType::MySql | DbEngineType::MariaDb | DbEngineType::OceanBase => {
            if analyze {
                let analyze_json_sql = format!("EXPLAIN ANALYZE FORMAT=JSON {clean_sql}");
                if let Ok((_, rows)) =
                    run_collect_rows(&backend, db_opt, &analyze_json_sql, Some(10), Some(30)).await
                {
                    if let Some(first_val) = rows.first().and_then(|r| r.values().next()) {
                        if let Ok(plan) = parse_mysql_explain_json(first_val, &dialect) {
                            return Ok(plan);
                        }
                    }
                }
            }
            let json_sql = format!("EXPLAIN FORMAT=JSON {clean_sql}");
            if let Ok((_, rows)) =
                run_collect_rows(&backend, db_opt, &json_sql, Some(10), Some(30)).await
            {
                if let Some(first_val) = rows.first().and_then(|r| r.values().next()) {
                    if let Ok(plan) = parse_mysql_explain_json(first_val, &dialect) {
                        return Ok(plan);
                    }
                }
            }
            let exp = backend
                .explain(&db_name, &clean_sql)
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            Ok(parse_tabular_explain_rows(&exp.columns, &exp.rows, &dialect))
        }
        DbEngineType::Sqlite => {
            let qp_sql = format!("EXPLAIN QUERY PLAN {clean_sql}");
            match run_collect_rows(&backend, db_opt, &qp_sql, Some(500), Some(20)).await {
                Ok((cols, rows)) => Ok(parse_tabular_explain_rows(&cols, &rows, &dialect)),
                Err(_) => {
                    let exp = backend
                        .explain(&db_name, &clean_sql)
                        .await
                        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                    Ok(parse_tabular_explain_rows(&exp.columns, &exp.rows, &dialect))
                }
            }
        }
        _ => {
            let exp = backend
                .explain(&db_name, &clean_sql)
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            Ok(parse_tabular_explain_rows(&exp.columns, &exp.rows, &dialect))
        }
    }
}

// ============================================================================
// 4. Cross-Object Find Usages (Alt+F7) & Safe Rename Refactor (Shift+F6)
// ============================================================================

fn contains_whole_identifier_ci(haystack: &str, needle: &str) -> bool {
    let needle_low = needle.trim().to_ascii_lowercase();
    if needle_low.is_empty() {
        return false;
    }
    let hay_low = haystack.to_ascii_lowercase();
    let hay_bytes = hay_low.as_bytes();
    let needle_len = needle_low.len();
    let mut start = 0usize;

    while let Some(rel) = hay_low[start..].find(&needle_low) {
        let pos = start + rel;
        let end = pos + needle_len;

        let before_char = hay_low[..pos].chars().next_back();
        let after_char = hay_low[end..].chars().next();

        let before_ok = match before_char {
            None => true,
            Some(c) => !is_ident_char(c),
        };
        let after_ok = match after_char {
            None => true,
            Some(c) => !is_ident_char(c),
        };

        if before_ok && after_ok {
            return true;
        }
        if end >= hay_bytes.len() {
            break;
        }
        start = pos + hay_low[pos..].chars().next().map_or(1, char::len_utf8);
    }
    false
}

fn find_identifier_lines(
    text: &str,
    target_name: &str,
    parent_table: Option<&str>,
    assume_parent_context: bool,
    max_hits: usize,
) -> Vec<(usize, String)> {
    if let Some(pt) = parent_table {
        if !assume_parent_context && !contains_whole_identifier_ci(text, pt) {
            return Vec::new();
        }
    }
    let mut hits = Vec::new();
    for (idx, line) in text.lines().enumerate() {
        if contains_whole_identifier_ci(line, target_name) {
            let trimmed = line.trim();
            let snippet: String = if trimmed.chars().count() > 220 {
                format!("{}...", trimmed.chars().take(220).collect::<String>())
            } else {
                trimmed.to_string()
            };
            hits.push((idx + 1, snippet));
            if hits.len() >= max_hits {
                break;
            }
        }
    }
    hits
}

pub fn rewrite_sql_identifier(sql: &str, old_name: &str, new_name: &str) -> String {
    let old_low = old_name.trim().to_ascii_lowercase();
    if old_low.is_empty() || old_name.eq_ignore_ascii_case(new_name.trim()) {
        return sql.to_string();
    }
    let chars: Vec<char> = sql.chars().collect();
    let n = chars.len();
    let mut i = 0usize;
    let mut out = String::with_capacity(sql.len() + 32);

    while i < n {
        let ch = chars[i];
        // Skip single-quoted string literals untouched
        if ch == '\'' {
            out.push(ch);
            i += 1;
            while i < n {
                let c = chars[i];
                out.push(c);
                i += 1;
                if c == '\\' && i < n {
                    out.push(chars[i]);
                    i += 1;
                } else if c == '\'' {
                    if i < n && chars[i] == '\'' {
                        out.push(chars[i]);
                        i += 1;
                    } else {
                        break;
                    }
                }
            }
            continue;
        }
        // Skip -- line comments untouched
        if ch == '-' && i + 1 < n && chars[i + 1] == '-' {
            while i < n && chars[i] != '\n' {
                out.push(chars[i]);
                i += 1;
            }
            continue;
        }
        // Skip /* ... */ block comments untouched
        if ch == '/' && i + 1 < n && chars[i + 1] == '*' {
            out.push('/');
            out.push('*');
            i += 2;
            while i < n {
                if chars[i] == '*' && i + 1 < n && chars[i + 1] == '/' {
                    out.push('*');
                    out.push('/');
                    i += 2;
                    break;
                }
                out.push(chars[i]);
                i += 1;
            }
            continue;
        }
        // Quoted identifiers: `...`, "...", [...]
        if ch == '`' || ch == '"' || ch == '[' {
            let close = if ch == '[' { ']' } else { ch };
            let start = i + 1;
            let mut j = start;
            while j < n {
                if chars[j] == close {
                    if close != ']' && j + 1 < n && chars[j + 1] == close {
                        j += 2;
                        continue;
                    }
                    break;
                }
                j += 1;
            }
            if j < n {
                let inner: String = chars[start..j].iter().collect();
                if inner.to_ascii_lowercase() == old_low {
                    out.push(ch);
                    out.push_str(new_name);
                    out.push(close);
                } else {
                    out.push(ch);
                    out.push_str(&inner);
                    out.push(close);
                }
                i = j + 1;
                continue;
            }
        }
        // Unquoted identifier token
        if is_ident_char(ch) {
            let start = i;
            while i < n && is_ident_char(chars[i]) {
                i += 1;
            }
            let ident: String = chars[start..i].iter().collect();
            if ident.to_ascii_lowercase() == old_low {
                out.push_str(new_name);
            } else {
                out.push_str(&ident);
            }
            continue;
        }

        out.push(ch);
        i += 1;
    }

    out
}

fn collect_authorized_script_files(
    state: &AppState,
    canon_root: &Path,
    max_files: usize,
) -> Vec<PathBuf> {
    let mut stack = vec![canon_root.to_path_buf()];
    let mut out = Vec::new();
    let roots = [canon_root.to_path_buf()];

    while let Some(dir) = stack.pop() {
        if out.len() >= max_files {
            break;
        }
        let Ok(read_dir) = std::fs::read_dir(&dir) else {
            continue;
        };
        for entry_res in read_dir {
            if out.len() >= max_files {
                break;
            }
            let Ok(entry) = entry_res else {
                continue;
            };
            let name = entry.file_name().to_string_lossy().into_owned();
            if matches!(
                name.as_str(),
                ".git" | "node_modules" | "target" | ".idea" | "dist" | "dist-win" | "build"
            ) {
                continue;
            }
            let path = entry.path();
            let Ok(meta) = std::fs::symlink_metadata(&path) else {
                continue;
            };
            if meta.file_type().is_symlink() {
                // Only allow symlinks resolving safely inside the validated root
                let Ok(canon) = canonicalize_existing_path(&path) else {
                    continue;
                };
                if !is_path_within_any_root(&canon, &roots)
                    || state.is_protected_storage_target(&canon)
                {
                    continue;
                }
                if canon.is_dir() {
                    stack.push(canon);
                } else if canon.is_file() && is_searchable_script_ext(&canon) {
                    out.push(canon);
                }
                continue;
            }
            if meta.is_dir() {
                if let Ok(canon) = canonicalize_existing_path(&path) {
                    if is_path_within_any_root(&canon, &roots)
                        && !state.is_protected_storage_target(&canon)
                    {
                        stack.push(canon);
                    }
                }
            } else if meta.is_file()
                && meta.len() <= MAX_WORKSPACE_USAGE_FILE_BYTES
                && is_searchable_script_ext(&path)
            {
                if let Ok(canon) = canonicalize_existing_path(&path) {
                    if is_path_within_any_root(&canon, &roots)
                        && !state.is_protected_storage_target(&canon)
                    {
                        out.push(canon);
                    }
                }
            }
        }
    }

    out.sort();
    out
}

fn is_searchable_script_ext(path: &Path) -> bool {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    matches!(ext.as_str(), "sql" | "md" | "ddl" | "dml" | "psql")
}

struct ViewDefItem {
    schema_name: String,
    view_name: String,
    definition: String,
}

async fn fetch_view_definitions(
    backend: &Arc<dyn DbBackend>,
    engine: &DbEngineType,
    db_name: &str,
) -> Vec<ViewDefItem> {
    let esc_db = db_name.replace('\'', "''");
    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name)
    };
    let mut views = Vec::new();
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            if let Ok((_, rows)) = run_collect_rows(
                backend,
                db_opt,
                &format!(
                    "SELECT TABLE_SCHEMA, TABLE_NAME, VIEW_DEFINITION \
                     FROM information_schema.VIEWS WHERE TABLE_SCHEMA = '{esc_db}' LIMIT 300"
                ),
                Some(300),
                Some(12),
            )
            .await
            {
                for r in rows {
                    let def = get_ci(&r, "VIEW_DEFINITION");
                    if !def.is_empty() {
                        views.push(ViewDefItem {
                            schema_name: get_ci(&r, "TABLE_SCHEMA"),
                            view_name: get_ci(&r, "TABLE_NAME"),
                            definition: def,
                        });
                    }
                }
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            if let Ok((_, rows)) = run_collect_rows(
                backend,
                db_opt,
                "SELECT schemaname, viewname, definition \
                 FROM pg_views WHERE schemaname NOT IN ('pg_catalog','information_schema') LIMIT 300",
                Some(300),
                Some(12),
            )
            .await
            {
                for r in rows {
                    let def = get_ci(&r, "definition");
                    if !def.is_empty() {
                        views.push(ViewDefItem {
                            schema_name: get_ci(&r, "schemaname"),
                            view_name: get_ci(&r, "viewname"),
                            definition: def,
                        });
                    }
                }
            }
        }
        DbEngineType::Sqlite => {
            if let Ok((_, rows)) = run_collect_rows(
                backend,
                db_opt,
                "SELECT name, sql FROM sqlite_master WHERE type = 'view' AND sql IS NOT NULL",
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    let def = get_ci(&r, "sql");
                    if !def.is_empty() {
                        views.push(ViewDefItem {
                            schema_name: if db_name.trim().is_empty() {
                                "main".to_string()
                            } else {
                                db_name.to_string()
                            },
                            view_name: get_ci(&r, "name"),
                            definition: def,
                        });
                    }
                }
            }
        }
        DbEngineType::SqlServer => {
            if let Ok((_, rows)) = run_collect_rows(
                backend,
                db_opt,
                "SELECT TOP 300 s.name AS schema_name, v.name AS view_name, m.definition \
                 FROM sys.views v JOIN sys.schemas s ON v.schema_id = s.schema_id \
                 JOIN sys.sql_modules m ON v.object_id = m.object_id",
                Some(300),
                Some(12),
            )
            .await
            {
                for r in rows {
                    let def = get_ci(&r, "definition");
                    if !def.is_empty() {
                        views.push(ViewDefItem {
                            schema_name: get_ci(&r, "schema_name"),
                            view_name: get_ci(&r, "view_name"),
                            definition: def,
                        });
                    }
                }
            }
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            if let Ok((_, rows)) = run_collect_rows(
                backend,
                db_opt,
                &format!(
                    "SELECT OWNER, VIEW_NAME, TEXT FROM ALL_VIEWS \
                     WHERE OWNER = UPPER('{esc_db}') AND ROWNUM <= 300"
                ),
                Some(300),
                Some(12),
            )
            .await
            {
                for r in rows {
                    let def = get_ci(&r, "TEXT");
                    if !def.is_empty() {
                        views.push(ViewDefItem {
                            schema_name: get_ci(&r, "OWNER"),
                            view_name: get_ci(&r, "VIEW_NAME"),
                            definition: def,
                        });
                    }
                }
            }
        }
        _ => {}
    }
    views
}

pub async fn find_database_object_usages(
    state: &AppState,
    profile_id: String,
    db_name: String,
    target_name: String,
    parent_table: Option<String>,
    workspace_dir: Option<String>,
) -> Result<Vec<DbObjectUsageHitDto>, String> {
    let target = target_name.trim().to_string();
    if target.is_empty() {
        return Err("查找引用的目标对象名称不能为空".to_string());
    }
    let parent_opt = parent_table
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);

    // Validate workspace_dir upfront so unauthorized paths always fail fast
    let validated_workspace_dir = match workspace_dir
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw_dir) => Some(state.validate_dir_path(raw_dir, false)?),
        None => None,
    };

    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let mut hits: Vec<DbObjectUsageHitDto> = Vec::new();
    let esc_db = db_name.replace('\'', "''");
    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    // 1. Views
    let views = fetch_view_definitions(&backend, &profile.db_type, &db_name).await;
    for v in &views {
        for (line, snippet) in
            find_identifier_lines(&v.definition, &target, parent_opt.as_deref(), false, 10)
        {
            hits.push(DbObjectUsageHitDto {
                source_kind: "view".to_string(),
                object_name: v.view_name.clone(),
                schema_name: v.schema_name.clone(),
                file_path: None,
                line,
                snippet,
            });
            if hits.len() >= MAX_TOTAL_USAGE_HITS {
                return Ok(hits);
            }
        }
    }

    // 2. Routines (Stored Procedures / Functions)
    if let Ok(routines) = backend.list_routines(&db_name).await {
        for r in routines {
            if let Some(ref def) = r.definition {
                for (line, snippet) in
                    find_identifier_lines(def, &target, parent_opt.as_deref(), false, 10)
                {
                    hits.push(DbObjectUsageHitDto {
                        source_kind: "routine".to_string(),
                        object_name: r.name.clone(),
                        schema_name: db_name.clone(),
                        file_path: None,
                        line,
                        snippet,
                    });
                    if hits.len() >= MAX_TOTAL_USAGE_HITS {
                        return Ok(hits);
                    }
                }
            }
        }
    }

    // 3. Triggers
    let trigger_rows: Vec<(String, String, String, String)> = match profile.db_type {
        DbEngineType::Sqlite => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                db_opt,
                "SELECT name, tbl_name, sql FROM sqlite_master WHERE type = 'trigger' AND sql IS NOT NULL",
                Some(300),
                Some(10),
            )
            .await
            {
                rows.into_iter()
                    .map(|r| {
                        (
                            if db_name.trim().is_empty() {
                                "main".to_string()
                            } else {
                                db_name.clone()
                            },
                            get_ci(&r, "name"),
                            get_ci(&r, "tbl_name"),
                            get_ci(&r, "sql"),
                        )
                    })
                    .collect()
            } else {
                Vec::new()
            }
        }
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                db_opt,
                &format!(
                    "SELECT TRIGGER_SCHEMA, TRIGGER_NAME, EVENT_OBJECT_TABLE, ACTION_STATEMENT \
                     FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = '{esc_db}' LIMIT 300"
                ),
                Some(300),
                Some(12),
            )
            .await
            {
                rows.into_iter()
                    .map(|r| {
                        (
                            get_ci(&r, "TRIGGER_SCHEMA"),
                            get_ci(&r, "TRIGGER_NAME"),
                            get_ci(&r, "EVENT_OBJECT_TABLE"),
                            get_ci(&r, "ACTION_STATEMENT"),
                        )
                    })
                    .collect()
            } else {
                Vec::new()
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                db_opt,
                "SELECT trigger_schema, trigger_name, event_object_table, action_statement \
                 FROM information_schema.triggers WHERE trigger_schema NOT IN ('pg_catalog','information_schema') LIMIT 300",
                Some(300),
                Some(12),
            )
            .await
            {
                rows.into_iter()
                    .map(|r| {
                        (
                            get_ci(&r, "trigger_schema"),
                            get_ci(&r, "trigger_name"),
                            get_ci(&r, "event_object_table"),
                            get_ci(&r, "action_statement"),
                        )
                    })
                    .collect()
            } else {
                Vec::new()
            }
        }
        DbEngineType::SqlServer => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                db_opt,
                "SELECT TOP 300 s.name AS schema_name, tr.name AS trig_name, OBJECT_NAME(tr.parent_id) AS tbl_name, m.definition \
                 FROM sys.triggers tr JOIN sys.objects o ON tr.parent_id = o.object_id \
                 JOIN sys.schemas s ON o.schema_id = s.schema_id JOIN sys.sql_modules m ON tr.object_id = m.object_id",
                Some(300),
                Some(12),
            )
            .await
            {
                rows.into_iter()
                    .map(|r| {
                        (
                            get_ci(&r, "schema_name"),
                            get_ci(&r, "trig_name"),
                            get_ci(&r, "tbl_name"),
                            get_ci(&r, "definition"),
                        )
                    })
                    .collect()
            } else {
                Vec::new()
            }
        }
        _ => Vec::new(),
    };

    for (schema, trig_name, on_table, body) in trigger_rows {
        let on_parent = parent_opt
            .as_deref()
            .is_some_and(|pt| on_table.eq_ignore_ascii_case(pt));
        let mut matched_any = false;
        for (line, snippet) in
            find_identifier_lines(&body, &target, parent_opt.as_deref(), on_parent, 10)
        {
            matched_any = true;
            hits.push(DbObjectUsageHitDto {
                source_kind: "trigger".to_string(),
                object_name: trig_name.clone(),
                schema_name: schema.clone(),
                file_path: None,
                line,
                snippet,
            });
            if hits.len() >= MAX_TOTAL_USAGE_HITS {
                return Ok(hits);
            }
        }
        if !matched_any && parent_opt.is_none() && on_table.eq_ignore_ascii_case(&target) {
            hits.push(DbObjectUsageHitDto {
                source_kind: "trigger".to_string(),
                object_name: trig_name,
                schema_name: schema,
                file_path: None,
                line: 1,
                snippet: format!("TRIGGER ON {on_table}"),
            });
            if hits.len() >= MAX_TOTAL_USAGE_HITS {
                return Ok(hits);
            }
        }
    }

    // 4. Foreign Key references across tables
    if let Ok(tables) = backend.list_tables(&db_name).await {
        for tbl in tables.into_iter().take(200) {
            if let Ok(fks) = backend.list_foreign_keys(&db_name, &tbl.name).await {
                for fk in fks {
                    let is_match = match parent_opt.as_deref() {
                        None => {
                            fk.referenced_table.eq_ignore_ascii_case(&target)
                                || tbl.name.eq_ignore_ascii_case(&target)
                        }
                        Some(pt) => {
                            (fk.referenced_table.eq_ignore_ascii_case(pt)
                                && fk.referenced_column.eq_ignore_ascii_case(&target))
                                || (tbl.name.eq_ignore_ascii_case(pt)
                                    && fk.column_name.eq_ignore_ascii_case(&target))
                        }
                    };
                    if is_match {
                        hits.push(DbObjectUsageHitDto {
                            source_kind: "foreign_key".to_string(),
                            object_name: format!("{}.{}", tbl.name, fk.name),
                            schema_name: db_name.clone(),
                            file_path: None,
                            line: 1,
                            snippet: format!(
                                "FOREIGN KEY ({}.{}) REFERENCES {}.{}",
                                tbl.name, fk.column_name, fk.referenced_table, fk.referenced_column
                            ),
                        });
                        if hits.len() >= MAX_TOTAL_USAGE_HITS {
                            return Ok(hits);
                        }
                    }
                }
            }
        }
    }

    // 5. Authorized local workspace .sql / .md script files (bounded: <= 300 files, <= 2 MB each)
    if let Some(canon_dir) = validated_workspace_dir {
        let state_clone = state.clone();
        let target_clone = target.clone();
        let parent_clone = parent_opt.clone();
        let schema_clone = db_name.clone();
        let remaining = MAX_TOTAL_USAGE_HITS.saturating_sub(hits.len());

        let file_hits = tokio::task::spawn_blocking(move || {
            let files =
                collect_authorized_script_files(&state_clone, &canon_dir, MAX_WORKSPACE_USAGE_FILES);
            let mut found = Vec::new();
            for file in files {
                if found.len() >= remaining {
                    break;
                }
                let Ok(meta) = std::fs::metadata(&file) else {
                    continue;
                };
                if !meta.is_file() || meta.len() > MAX_WORKSPACE_USAGE_FILE_BYTES {
                    continue;
                }
                let Ok(raw_bytes) = std::fs::read(&file) else {
                    continue;
                };
                let content = String::from_utf8(raw_bytes)
                    .unwrap_or_else(|e| String::from_utf8_lossy(e.as_bytes()).into_owned());
                let display_path = normalize_display_path(&file);
                let file_name = file
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("script.sql")
                    .to_string();

                for (line, snippet) in find_identifier_lines(
                    &content,
                    &target_clone,
                    parent_clone.as_deref(),
                    false,
                    MAX_USAGE_HITS_PER_FILE,
                ) {
                    found.push(DbObjectUsageHitDto {
                        source_kind: "script_file".to_string(),
                        object_name: file_name.clone(),
                        schema_name: schema_clone.clone(),
                        file_path: Some(display_path.clone()),
                        line,
                        snippet,
                    });
                    if found.len() >= remaining {
                        break;
                    }
                }
            }
            found
        })
        .await
        .map_err(|e| format!("扫描工作区脚本失败: {e}"))?;

        hits.extend(file_hits);
    }

    Ok(hits)
}

pub fn build_safe_rename_ddl(
    engine: &DbEngineType,
    db_name: &str,
    target_kind: &str,
    table_name: &str,
    old_name: &str,
    new_name: &str,
) -> Result<String, String> {
    let kind = target_kind.trim().to_ascii_lowercase();
    let old_clean = validate_sql_object_identifier(old_name, "原对象名称")?;
    let new_clean = validate_sql_object_identifier(new_name, "新对象名称")?;
    if old_clean == new_clean {
        return Err("新名称与原名称相同，无需重命名".to_string());
    }

    match kind.as_str() {
        "table" => {
            let qualified_old = quote_qualified_table(db_name, &old_clean, engine);
            let qualified_new = quote_qualified_table(db_name, &new_clean, engine);
            let q_new = quote_ident(&new_clean, engine);
            let ddl = match engine {
                DbEngineType::MySql
                | DbEngineType::MariaDb
                | DbEngineType::TiDb
                | DbEngineType::OceanBase
                | DbEngineType::ClickHouse => {
                    format!("RENAME TABLE {qualified_old} TO {qualified_new};")
                }
                DbEngineType::SqlServer => {
                    let schema = if db_name.trim().is_empty() {
                        "dbo"
                    } else {
                        db_name.trim()
                    };
                    format!(
                        "EXEC sp_rename '{}.{}', '{}';",
                        schema.replace('\'', "''"),
                        old_clean.replace('\'', "''"),
                        new_clean.replace('\'', "''")
                    )
                }
                _ => format!("ALTER TABLE {qualified_old} RENAME TO {q_new};"),
            };
            Ok(ddl)
        }
        "column" => {
            let tbl_clean = validate_sql_object_identifier(table_name, "所属表名")?;
            let qualified_tbl = quote_qualified_table(db_name, &tbl_clean, engine);
            let q_old = quote_ident(&old_clean, engine);
            let q_new = quote_ident(&new_clean, engine);
            let ddl = match engine {
                DbEngineType::SqlServer => {
                    let schema = if db_name.trim().is_empty() {
                        "dbo"
                    } else {
                        db_name.trim()
                    };
                    format!(
                        "EXEC sp_rename '{}.{}.{}', '{}', 'COLUMN';",
                        schema.replace('\'', "''"),
                        tbl_clean.replace('\'', "''"),
                        old_clean.replace('\'', "''"),
                        new_clean.replace('\'', "''")
                    )
                }
                _ => format!("ALTER TABLE {qualified_tbl} RENAME COLUMN {q_old} TO {q_new};"),
            };
            Ok(ddl)
        }
        other => Err(format!(
            "不支持的重构目标类型「{other}」，仅支持 table 或 column"
        )),
    }
}

#[allow(clippy::too_many_arguments)]
pub async fn preview_safe_rename_refactor(
    state: &AppState,
    profile_id: String,
    db_name: String,
    target_kind: String,
    table_name: String,
    old_name: String,
    new_name: String,
    workspace_dir: Option<String>,
) -> Result<SafeRenameRefactorPlanDto, String> {
    let kind_norm = target_kind.trim().to_ascii_lowercase();
    if kind_norm != "table" && kind_norm != "column" {
        return Err(format!(
            "不支持的重构目标类型「{target_kind}」，仅支持 table 或 column"
        ));
    }
    let effective_table = if kind_norm == "table" {
        old_name.trim().to_string()
    } else {
        table_name.trim().to_string()
    };

    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let primary_ddl = build_safe_rename_ddl(
        &profile.db_type,
        &db_name,
        &kind_norm,
        &effective_table,
        &old_name,
        &new_name,
    )?;

    let parent_for_search = if kind_norm == "column" {
        Some(effective_table.clone())
    } else {
        None
    };
    let dependent_usages = find_database_object_usages(
        state,
        profile_id,
        db_name.clone(),
        old_name.trim().to_string(),
        parent_for_search,
        workspace_dir,
    )
    .await?;

    let mut ddl_statements = vec![primary_ddl];
    let mut warnings = Vec::new();

    if profile.env == EnvLevel::Prod {
        warnings.push(
            "当前连接为生产环境 (PROD)，执行重命名可能影响线上业务查询，建议在低峰期经由变更审批流程执行。"
                .to_string(),
        );
    }

    if kind_norm == "column"
        && matches!(
            profile.db_type,
            DbEngineType::MySql | DbEngineType::MariaDb | DbEngineType::OceanBase
        )
    {
        warnings.push(
            "若目标数据库版本低于 MySQL 8.0 / MariaDB 10.5，不支持 RENAME COLUMN 语法，需改用 CHANGE COLUMN 并显式保留完整列定义。"
                .to_string(),
        );
    }

    // Generate preview SQL for dependent views
    let affected_view_names: HashSet<String> = dependent_usages
        .iter()
        .filter(|u| u.source_kind == "view")
        .map(|u| u.object_name.to_ascii_lowercase())
        .collect();

    if !affected_view_names.is_empty() {
        let views = fetch_view_definitions(&backend, &profile.db_type, &db_name).await;
        let mut rewritten_count = 0usize;
        for v in views {
            if !affected_view_names.contains(&v.view_name.to_ascii_lowercase()) {
                continue;
            }
            let rewritten_body = rewrite_sql_identifier(&v.definition, old_name.trim(), new_name.trim());
            let q_view = quote_qualified_table(&v.schema_name, &v.view_name, &profile.db_type);
            let trimmed_body = rewritten_body.trim().trim_end_matches(';');
            let upper_body = trimmed_body.to_ascii_uppercase();

            if matches!(profile.db_type, DbEngineType::Sqlite) {
                ddl_statements.push(format!("DROP VIEW IF EXISTS {q_view};"));
                if upper_body.starts_with("CREATE ") {
                    ddl_statements.push(format!("{trimmed_body};"));
                } else {
                    ddl_statements.push(format!("CREATE VIEW {q_view} AS\n{trimmed_body};"));
                }
            } else if upper_body.starts_with("CREATE ") {
                ddl_statements.push(format!("{trimmed_body};"));
            } else {
                ddl_statements.push(format!(
                    "CREATE OR REPLACE VIEW {q_view} AS\n{trimmed_body};"
                ));
            }
            rewritten_count += 1;
        }
        if rewritten_count > 0 {
            warnings.push(format!(
                "已为 {rewritten_count} 个关联视图生成改写预览 DDL，执行前请逐条核对别名与列映射。"
            ));
        }
    }

    let fk_count = dependent_usages
        .iter()
        .filter(|u| u.source_kind == "foreign_key")
        .count();
    if fk_count > 0 {
        warnings.push(format!(
            "检测到 {fk_count} 处外键约束引用该对象，重命名后请确认引用完整性约束同步生效。"
        ));
    }

    let routine_trig_count = dependent_usages
        .iter()
        .filter(|u| u.source_kind == "routine" || u.source_kind == "trigger")
        .count();
    if routine_trig_count > 0 {
        warnings.push(format!(
            "检测到 {routine_trig_count} 处存储过程/函数/触发器引用该对象，数据库不会自动重写过程体，请同步人工调整。"
        ));
    }

    let script_count = dependent_usages
        .iter()
        .filter(|u| u.source_kind == "script_file")
        .count();
    if script_count > 0 {
        warnings.push(format!(
            "检测到 {script_count} 处本地工作区脚本引用该对象，请同步更新对应 SQL 脚本文件。"
        ));
    }

    Ok(SafeRenameRefactorPlanDto {
        target_kind: kind_norm,
        schema_name: db_name,
        table_name: effective_table,
        old_name: old_name.trim().to_string(),
        new_name: new_name.trim().to_string(),
        ddl_statements,
        dependent_usages,
        warnings,
    })
}

// ============================================================================
// 5. Persistent Disk Schema Metadata Cache (Flagship #8)
// ============================================================================

fn sanitize_cache_profile_id(profile_id: &str) -> Result<String, String> {
    let trimmed = profile_id.trim();
    if trimmed.is_empty() {
        return Err("连接标识不能为空".to_string());
    }
    let mut clean = String::with_capacity(trimmed.len().min(64));
    let mut changed = false;
    for ch in trimmed.chars() {
        if ch.is_ascii_alphanumeric() || matches!(ch, '-' | '_') {
            if clean.len() < 64 {
                clean.push(ch);
            } else {
                changed = true;
            }
        } else {
            changed = true;
            if clean.len() < 64 {
                clean.push('_');
            }
        }
    }
    if changed || clean.is_empty() || clean == "." || clean == ".." {
        let mut hasher = Sha256::new();
        hasher.update(trimmed.as_bytes());
        let digest = hasher.finalize();
        let short_hex: String = digest.iter().take(8).map(|b| format!("{b:02x}")).collect();
        let prefix = clean.trim_matches('_');
        if prefix.is_empty() {
            Ok(format!("profile_{short_hex}"))
        } else {
            Ok(format!("{prefix}_{short_hex}"))
        }
    } else {
        Ok(clean)
    }
}

fn schema_cache_file_path(storage_dir: &Path, profile_id: &str) -> Result<PathBuf, String> {
    let safe_id = sanitize_cache_profile_id(profile_id)?;
    let dir = storage_dir.join(SCHEMA_CACHE_DIR_NAME);
    Ok(dir.join(format!("{safe_id}.json")))
}

fn is_sensitive_cache_key(key: &str) -> bool {
    let low = key.to_ascii_lowercase();
    matches!(
        low.as_str(),
        "password"
            | "passwd"
            | "secret"
            | "passphrase"
            | "apikey"
            | "api_key"
            | "accesstoken"
            | "access_token"
            | "refreshtoken"
            | "refresh_token"
            | "privatekey"
            | "private_key"
    )
}

fn redact_json_value(val: &mut Value, redactor: &pacer_security::Redactor) {
    match val {
        Value::String(s) => {
            if !s.is_empty() {
                *s = redactor.redact_text(s);
            }
        }
        Value::Array(items) => {
            for item in items {
                redact_json_value(item, redactor);
            }
        }
        Value::Object(map) => {
            for (k, v) in map.iter_mut() {
                if is_sensitive_cache_key(k) {
                    *v = Value::String("[REDACTED]".to_string());
                } else {
                    redact_json_value(v, redactor);
                }
            }
        }
        _ => {}
    }
}

pub async fn load_schema_cache_snapshot(
    state: &AppState,
    profile_id: String,
) -> Result<Option<SchemaCacheSnapshotDto>, String> {
    let path = schema_cache_file_path(&state.storage_dir, &profile_id)?;
    let expected_pid = profile_id;
    tokio::task::spawn_blocking(move || {
        let Ok(meta) = std::fs::metadata(&path) else {
            return Ok(None);
        };
        if !meta.is_file() || meta.len() as usize > MAX_SCHEMA_CACHE_BYTES {
            return Ok(None);
        }
        let Ok(raw) = std::fs::read(&path) else {
            return Ok(None);
        };
        match serde_json::from_slice::<SchemaCacheSnapshotDto>(&raw) {
            Ok(snap) if snap.profile_id == expected_pid => Ok(Some(snap)),
            Ok(_) => Ok(None),
            Err(err) => {
                log::warn!("Ignoring malformed schema cache {}: {err}", path.display());
                Ok(None)
            }
        }
    })
    .await
    .map_err(|e| format!("读取元数据缓存失败: {e}"))?
}

pub async fn save_schema_cache_snapshot(
    state: &AppState,
    mut snapshot: SchemaCacheSnapshotDto,
) -> Result<bool, String> {
    let cache_dir = state.storage_dir.join(SCHEMA_CACHE_DIR_NAME);
    let path = schema_cache_file_path(&state.storage_dir, &snapshot.profile_id)?;

    snapshot.signature = state.redactor.redact_text(&snapshot.signature);
    redact_json_value(&mut snapshot.databases, &state.redactor);
    redact_json_value(&mut snapshot.tables_by_db, &state.redactor);
    redact_json_value(&mut snapshot.columns_by_table, &state.redactor);
    if let Some(ref mut extra) = snapshot.extra_objects_by_db {
        redact_json_value(extra, &state.redactor);
    }

    let bytes = serde_json::to_vec(&snapshot).map_err(|e| format!("序列化元数据缓存失败: {e}"))?;
    if bytes.len() > MAX_SCHEMA_CACHE_BYTES {
        return Err(format!(
            "元数据缓存体积超出上限（{:.2} MB / 最大 15 MB），已跳过落盘",
            bytes.len() as f64 / (1024.0 * 1024.0)
        ));
    }

    tokio::task::spawn_blocking(move || {
        std::fs::create_dir_all(&cache_dir).map_err(|e| format!("创建缓存目录失败: {e}"))?;
        write_atomic_restricted_file(&path, &bytes)?;
        Ok::<bool, String>(true)
    })
    .await
    .map_err(|e| format!("写入元数据缓存失败: {e}"))?
}

// ============================================================================
// 6. Unbuffered Streaming Large .sql Script Executor (Flagship #9)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq)]
enum SplitterState {
    Normal,
    SawDash,
    SawSlash,
    InLineComment,
    InBlockComment { saw_star: bool },
    InSingleQuote { escaped: bool },
    InDoubleQuote { escaped: bool },
    InBacktick,
    CollectingDollarOpen(String),
    InDollarQuote { tag: String, bytes_since_open: usize },
}

/// Bounded-memory streaming SQL lexical splitter supporting single/double/backtick quotes,
/// `--`/`#` line comments, `/* ... */` block comments, PostgreSQL `$$...$$` / `$tag$...$tag$`
/// dollar-quoted blocks, and MySQL `DELIMITER` directives across arbitrary chunk boundaries.
pub struct StreamingSqlSplitter {
    state: SplitterState,
    buf: String,
    delimiter: String,
    max_statement_bytes: usize,
    current_line: String,
    has_seen_sql_token: bool,
    stripped_bom: bool,
}

impl Default for StreamingSqlSplitter {
    fn default() -> Self {
        Self::new()
    }
}

impl StreamingSqlSplitter {
    pub fn new() -> Self {
        Self::with_max_statement_bytes(DEFAULT_MAX_STREAM_STATEMENT_BYTES)
    }

    pub fn with_max_statement_bytes(max_statement_bytes: usize) -> Self {
        Self {
            state: SplitterState::Normal,
            buf: String::new(),
            delimiter: ";".to_string(),
            max_statement_bytes: max_statement_bytes.max(1024),
            current_line: String::new(),
            has_seen_sql_token: false,
            stripped_bom: false,
        }
    }

    pub fn feed_str(&mut self, mut chunk: &str) -> Result<Vec<String>, String> {
        if !self.stripped_bom {
            self.stripped_bom = true;
            if let Some(rest) = chunk.strip_prefix('\u{FEFF}') {
                chunk = rest;
            }
        }
        let mut emitted = Vec::new();
        for ch in chunk.chars() {
            self.push_char(ch, &mut emitted)?;
        }
        Ok(emitted)
    }

    pub fn finish(&mut self) -> Result<Option<String>, String> {
        // Flush any pending 1-char lookahead tokens
        let pending = std::mem::replace(&mut self.state, SplitterState::Normal);
        match pending {
            SplitterState::SawDash => self.buf.push('-'),
            SplitterState::SawSlash => self.buf.push('/'),
            SplitterState::CollectingDollarOpen(s) => self.buf.push_str(&s),
            _ => {}
        }

        if !self.has_seen_sql_token && parse_delimiter_directive(&self.current_line).is_some() {
            self.reset_stmt();
            return Ok(None);
        }

        let trimmed = self.buf.trim();
        let res = if has_executable_sql(trimmed) {
            Some(trimmed.to_string())
        } else {
            None
        };
        self.reset_stmt();
        Ok(res)
    }

    fn reset_stmt(&mut self) {
        self.buf.clear();
        self.current_line.clear();
        self.has_seen_sql_token = false;
        self.state = SplitterState::Normal;
    }

    fn check_budget(&self) -> Result<(), String> {
        if self.buf.len() > self.max_statement_bytes {
            return Err(format!(
                "单条 SQL 语句超过安全内存上限（{} 字节），已中止流式解析",
                self.max_statement_bytes
            ));
        }
        Ok(())
    }

    fn try_emit_on_delimiter(&mut self, emitted: &mut Vec<String>) -> bool {
        if !self.delimiter.is_empty() && self.buf.ends_with(&self.delimiter) {
            let keep_len = self.buf.len() - self.delimiter.len();
            self.buf.truncate(keep_len);
            let trimmed = self.buf.trim();
            if has_executable_sql(trimmed) {
                emitted.push(trimmed.to_string());
            }
            self.reset_stmt();
            return true;
        }
        false
    }

    fn push_char(&mut self, ch: char, emitted: &mut Vec<String>) -> Result<(), String> {
        // Re-processing loop allows states like SawDash / CollectingDollarOpen to hand `ch` back to Normal
        let mut current = Some(ch);
        while let Some(c) = current.take() {
            match &mut self.state {
                SplitterState::InLineComment => {
                    self.buf.push(c);
                    if c == '\n' {
                        self.state = SplitterState::Normal;
                        self.current_line.clear();
                    }
                }
                SplitterState::InBlockComment { saw_star } => {
                    self.buf.push(c);
                    if *saw_star && c == '/' {
                        self.state = SplitterState::Normal;
                    } else {
                        *saw_star = c == '*';
                    }
                }
                SplitterState::InSingleQuote { escaped } => {
                    self.buf.push(c);
                    if *escaped {
                        *escaped = false;
                    } else if c == '\\' {
                        *escaped = true;
                    } else if c == '\'' {
                        self.state = SplitterState::Normal;
                    }
                }
                SplitterState::InDoubleQuote { escaped } => {
                    self.buf.push(c);
                    if *escaped {
                        *escaped = false;
                    } else if c == '\\' {
                        *escaped = true;
                    } else if c == '"' {
                        self.state = SplitterState::Normal;
                    }
                }
                SplitterState::InBacktick => {
                    self.buf.push(c);
                    if c == '`' {
                        self.state = SplitterState::Normal;
                    }
                }
                SplitterState::InDollarQuote {
                    tag,
                    bytes_since_open,
                } => {
                    self.buf.push(c);
                    *bytes_since_open += c.len_utf8();
                    if *bytes_since_open >= tag.len() && self.buf.ends_with(tag.as_str()) {
                        self.state = SplitterState::Normal;
                    }
                }
                SplitterState::SawDash => {
                    if c == '-' {
                        self.buf.push_str("--");
                        self.state = SplitterState::InLineComment;
                    } else {
                        self.buf.push('-');
                        self.state = SplitterState::Normal;
                        if !self.try_emit_on_delimiter(emitted) {
                            current = Some(c);
                        }
                    }
                }
                SplitterState::SawSlash => {
                    if c == '*' {
                        self.buf.push_str("/*");
                        self.state = SplitterState::InBlockComment { saw_star: false };
                    } else {
                        self.buf.push('/');
                        if self.delimiter.len() > 1
                            && format!("{}{}", self.buf, c).ends_with(&self.delimiter)
                        {
                            self.buf.push(c);
                            self.state = SplitterState::Normal;
                            self.try_emit_on_delimiter(emitted);
                        } else {
                            self.state = SplitterState::Normal;
                            if !self.try_emit_on_delimiter(emitted) {
                                current = Some(c);
                            }
                        }
                    }
                }
                SplitterState::CollectingDollarOpen(tag_buf) => {
                    if c == '$' {
                        tag_buf.push('$');
                        let tag = std::mem::take(tag_buf);
                        self.buf.push_str(&tag);
                        self.has_seen_sql_token = true;
                        self.state = SplitterState::InDollarQuote {
                            tag,
                            bytes_since_open: 0,
                        };
                    } else if tag_buf.len() < 64
                        && ((tag_buf.len() == 1 && (c.is_ascii_alphabetic() || c == '_'))
                            || (tag_buf.len() > 1 && (c.is_ascii_alphanumeric() || c == '_')))
                    {
                        tag_buf.push(c);
                    } else {
                        let flushed = std::mem::take(tag_buf);
                        self.buf.push_str(&flushed);
                        self.has_seen_sql_token = true;
                        self.state = SplitterState::Normal;
                        current = Some(c);
                    }
                }
                SplitterState::Normal => {
                    // Handle DELIMITER directive lines at top-level statement boundary
                    if !self.has_seen_sql_token {
                        if c == '\n' {
                            if let Some(new_delim) = parse_delimiter_directive(&self.current_line) {
                                self.delimiter = new_delim;
                                self.buf.clear();
                                self.current_line.clear();
                                continue;
                            }
                            if has_executable_sql(self.current_line.trim()) {
                                self.has_seen_sql_token = true;
                            }
                            self.current_line.clear();
                        } else if c != '\r' {
                            self.current_line.push(c);
                        }
                    }

                    if c == '\'' {
                        self.buf.push(c);
                        self.has_seen_sql_token = true;
                        self.state = SplitterState::InSingleQuote { escaped: false };
                    } else if c == '"' {
                        self.buf.push(c);
                        self.has_seen_sql_token = true;
                        self.state = SplitterState::InDoubleQuote { escaped: false };
                    } else if c == '`' {
                        self.buf.push(c);
                        self.has_seen_sql_token = true;
                        self.state = SplitterState::InBacktick;
                    } else if c == '-' && !self.delimiter.starts_with('-') {
                        self.state = SplitterState::SawDash;
                    } else if c == '/' {
                        self.state = SplitterState::SawSlash;
                    } else if c == '#' && !self.delimiter.starts_with('#') {
                        self.buf.push(c);
                        self.state = SplitterState::InLineComment;
                    } else if c == '$' && self.delimiter == ";" {
                        self.state = SplitterState::CollectingDollarOpen("$".to_string());
                    } else {
                        self.buf.push(c);
                        if !c.is_whitespace() && self.has_seen_sql_token {
                            // already flagged
                        }
                        self.try_emit_on_delimiter(emitted);
                    }
                }
            }
        }
        self.check_budget()
    }
}

fn parse_delimiter_directive(line: &str) -> Option<String> {
    let trimmed = line.trim();
    let mut parts = trimmed.split_whitespace();
    let kw = parts.next()?;
    if !kw.eq_ignore_ascii_case("DELIMITER") {
        return None;
    }
    let delim = parts.next()?;
    if delim.is_empty() || parts.next().is_some() {
        return None;
    }
    Some(delim.to_string())
}

fn has_executable_sql(sql: &str) -> bool {
    let mut chars = sql.chars().peekable();
    while let Some(c) = chars.next() {
        if c.is_whitespace() {
            continue;
        }
        if c == '-' && chars.peek() == Some(&'-') {
            chars.next();
            for nc in chars.by_ref() {
                if nc == '\n' {
                    break;
                }
            }
            continue;
        }
        if c == '#' {
            for nc in chars.by_ref() {
                if nc == '\n' {
                    break;
                }
            }
            continue;
        }
        if c == '/' && chars.peek() == Some(&'*') {
            chars.next();
            let mut prev = '\0';
            for nc in chars.by_ref() {
                if prev == '*' && nc == '/' {
                    break;
                }
                prev = nc;
            }
            continue;
        }
        return true;
    }
    false
}

struct CountingReader<R: Read> {
    inner: R,
    counter: Arc<AtomicU64>,
}

impl<R: Read> Read for CountingReader<R> {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        let n = self.inner.read(buf)?;
        self.counter.fetch_add(n as u64, Ordering::Relaxed);
        Ok(n)
    }
}

pub async fn run_large_sql_script_stream(
    state: &AppState,
    profile_id: String,
    db_name: String,
    file_path: String,
    continue_on_error: bool,
    session_id: Option<String>,
) -> Result<StreamingSqlScriptProgressDto, String> {
    let started = Instant::now();
    let job_id = format!("sqlstream_{}", Uuid::new_v4());
    let canon_path = state.validate_read_path(&file_path)?;
    let meta = std::fs::metadata(&canon_path)
        .map_err(|e| format!("无法读取 SQL 脚本文件元数据: {e}"))?;
    if !meta.is_file() {
        return Err(format!("目标路径不是常规文件: {file_path}"));
    }
    let total_bytes = meta.len();
    let display_path = normalize_display_path(&canon_path);

    let (profile, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    let bytes_counter = Arc::new(AtomicU64::new(0));
    let reader_counter = Arc::clone(&bytes_counter);
    let path_for_reader = canon_path.clone();

    let (stmt_tx, mut stmt_rx) = mpsc::channel::<Result<(String, u64), String>>(16);
    let reader_handle = tokio::task::spawn_blocking(move || {
        let (encoding, has_bom, label) = match detect_csv_encoding(&path_for_reader) {
            Ok(det) => det,
            Err(err) => {
                let _ = stmt_tx.blocking_send(Err(format!("检测 SQL 脚本编码失败: {err}")));
                return;
            }
        };
        let skip_bom = if has_bom {
            match label {
                "UTF-8-BOM" => 3,
                "UTF-16LE" | "UTF-16BE" => 2,
                _ => 0,
            }
        } else {
            0
        };
        let file = match File::open(&path_for_reader) {
            Ok(f) => f,
            Err(err) => {
                let _ = stmt_tx.blocking_send(Err(format!("打开 SQL 脚本文件失败: {err}")));
                return;
            }
        };
        let counting = CountingReader {
            inner: file,
            counter: Arc::clone(&reader_counter),
        };
        let transcoder = match TranscodingReader::new(counting, encoding, skip_bom) {
            Ok(t) => t,
            Err(err) => {
                let _ = stmt_tx.blocking_send(Err(format!("初始化流式解码器失败: {err}")));
                return;
            }
        };
        let mut reader = BufReader::with_capacity(64 * 1024, transcoder);
        let mut splitter = StreamingSqlSplitter::new();
        let mut raw_buf = vec![0u8; 64 * 1024];
        let mut utf8_carry: Vec<u8> = Vec::with_capacity(4);

        loop {
            let n = match reader.read(&mut raw_buf) {
                Ok(n) => n,
                Err(err) => {
                    let _ = stmt_tx.blocking_send(Err(format!("流式读取 SQL 脚本失败: {err}")));
                    return;
                }
            };
            if n == 0 {
                if !utf8_carry.is_empty() {
                    let tail = String::from_utf8_lossy(&utf8_carry).into_owned();
                    utf8_carry.clear();
                    match splitter.feed_str(&tail) {
                        Ok(stmts) => {
                            let processed = reader_counter.load(Ordering::Relaxed);
                            for s in stmts {
                                if stmt_tx.blocking_send(Ok((s, processed))).is_err() {
                                    return;
                                }
                            }
                        }
                        Err(err) => {
                            let _ = stmt_tx.blocking_send(Err(err));
                            return;
                        }
                    }
                }
                match splitter.finish() {
                    Ok(Some(last_stmt)) => {
                        let processed = reader_counter.load(Ordering::Relaxed);
                        let _ = stmt_tx.blocking_send(Ok((last_stmt, processed)));
                    }
                    Ok(None) => {}
                    Err(err) => {
                        let _ = stmt_tx.blocking_send(Err(err));
                    }
                }
                break;
            }

            let combined_owned;
            let slice: &[u8] = if utf8_carry.is_empty() {
                &raw_buf[..n]
            } else {
                combined_owned = {
                    let mut v = Vec::with_capacity(utf8_carry.len() + n);
                    v.extend_from_slice(&utf8_carry);
                    v.extend_from_slice(&raw_buf[..n]);
                    utf8_carry.clear();
                    v
                };
                &combined_owned
            };

            let valid_str = match std::str::from_utf8(slice) {
                Ok(s) => s,
                Err(err) => {
                    let valid_up_to = err.valid_up_to();
                    if err.error_len().is_none() {
                        // Incomplete multi-byte UTF-8 sequence at chunk tail -> carry to next read
                        utf8_carry.extend_from_slice(&slice[valid_up_to..]);
                        std::str::from_utf8(&slice[..valid_up_to]).unwrap_or("")
                    } else {
                        // Unexpected invalid byte -> feed lossy string
                        let lossy = String::from_utf8_lossy(slice).into_owned();
                        match splitter.feed_str(&lossy) {
                            Ok(stmts) => {
                                let processed = reader_counter.load(Ordering::Relaxed);
                                for s in stmts {
                                    if stmt_tx.blocking_send(Ok((s, processed))).is_err() {
                                        return;
                                    }
                                }
                            }
                            Err(e) => {
                                let _ = stmt_tx.blocking_send(Err(e));
                                return;
                            }
                        }
                        continue;
                    }
                }
            };

            match splitter.feed_str(valid_str) {
                Ok(stmts) => {
                    let processed = reader_counter.load(Ordering::Relaxed);
                    for s in stmts {
                        if stmt_tx.blocking_send(Ok((s, processed))).is_err() {
                            return;
                        }
                    }
                }
                Err(err) => {
                    let _ = stmt_tx.blocking_send(Err(err));
                    return;
                }
            }
        }
    });

    // If session is already inside a manual transaction, execute directly on session backend so
    // statements remain inside the user's open transaction; otherwise use fast dedicated script session.
    let in_manual_tx = backend
        .transaction_status()
        .await
        .is_ok_and(|st| st.in_transaction || st.manual_mode);

    let mut script_session = if in_manual_tx {
        None
    } else {
        match backend.open_script_session(db_opt, Some(&job_id)).await {
            Ok(s) => s,
            Err(err) => {
                drop(stmt_rx);
                let _ = reader_handle.await;
                return Err(state.redactor.redact_text(&err.to_string()));
            }
        }
    };

    let (fallback_tx, fallback_drain) = if script_session.is_none() {
        let (tx, mut rx) = mpsc::channel::<QueryChunk>(8);
        let drain = tokio::spawn(async move { while rx.recv().await.is_some() {} });
        (Some(tx), Some(drain))
    } else {
        (None, None)
    };

    let mut statements_executed = 0usize;
    let mut statements_failed = 0usize;
    let mut bytes_processed = 0u64;
    let mut last_error: Option<String> = None;
    let mut errors_sample: Vec<String> = Vec::new();
    let mut aborted_early = false;

    while let Some(item) = stmt_rx.recv().await {
        let (stmt, processed) = match item {
            Ok(pair) => pair,
            Err(read_err) => {
                let redacted = state.redactor.redact_text(&read_err);
                statements_failed += 1;
                last_error = Some(redacted.clone());
                if errors_sample.len() < MAX_SCRIPT_ERROR_SAMPLES {
                    errors_sample.push(redacted);
                }
                aborted_early = true;
                break;
            }
        };
        bytes_processed = processed.min(total_bytes);

        match state
            .extensions
            .check_before_execute(&profile, db_opt, &stmt)
            .await
        {
            Ok(PreExecuteDecision::Allow) => {}
            Ok(PreExecuteDecision::RequireApproval { reason }) => {
                let msg = format!("EXTENSION_APPROVAL_REQUIRED: {reason}");
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                drop(stmt_rx);
                let _ = reader_handle.await;
                return Err(msg);
            }
            Ok(PreExecuteDecision::Block { reason }) => {
                let msg = format!("EXTENSION_BLOCKED: {reason}");
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                drop(stmt_rx);
                let _ = reader_handle.await;
                return Err(msg);
            }
            Err(err) => {
                let msg = state.redactor.redact_text(&err.to_string());
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                drop(stmt_rx);
                let _ = reader_handle.await;
                return Err(msg);
            }
        }

        let exec_res: Result<(), String> = if let Some(ref mut sess) = script_session {
            sess.execute_statement(&stmt)
                .await
                .map_err(|e| e.to_string())
        } else {
            let tx = fallback_tx.as_ref().expect("fallback tx").clone();
            let req = QueryReq {
                database: db_opt.map(ToString::to_string),
                sql: stmt.clone(),
                limit: None,
                query_id: Some(job_id.clone()),
                timeout_sec: None,
            };
            match backend.execute_query(req, tx).await {
                Ok(summary) if summary.success => Ok(()),
                Ok(summary) => Err(summary
                    .error_message
                    .unwrap_or_else(|| "语句执行失败".to_string())),
                Err(e) => Err(e.to_string()),
            }
        };

        match exec_res {
            Ok(()) => {
                statements_executed += 1;
            }
            Err(err_msg) => {
                statements_failed += 1;
                let stmt_idx = statements_executed + statements_failed;
                let snippet: String = stmt
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ")
                    .chars()
                    .take(80)
                    .collect();
                let formatted = format!("#{stmt_idx} [{snippet}]: {err_msg}");
                let redacted = state.redactor.redact_text(&formatted);
                last_error = Some(redacted.clone());
                if errors_sample.len() < MAX_SCRIPT_ERROR_SAMPLES {
                    errors_sample.push(redacted);
                }
                if !continue_on_error {
                    aborted_early = true;
                    break;
                }
            }
        }
    }

    drop(script_session);
    drop(fallback_tx);
    if let Some(drain) = fallback_drain {
        let _ = drain.await;
    }
    drop(stmt_rx);
    let _ = reader_handle.await;

    if !aborted_early {
        bytes_processed = total_bytes;
    }

    let final_state = if aborted_early {
        "failed".to_string()
    } else {
        "completed".to_string()
    };

    Ok(StreamingSqlScriptProgressDto {
        job_id,
        file_path: display_path,
        bytes_processed,
        total_bytes,
        statements_executed,
        statements_failed,
        duration_ms: started.elapsed().as_millis() as u64,
        state: final_state,
        last_error,
        errors_sample,
    })
}

// ============================================================================
// Comprehensive Unit & Integration Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands;
    use serde_json::json;

    fn make_temp_state() -> (PathBuf, AppState) {
        let dir = std::env::temp_dir().join(format!("pacer_datagrip_power_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        (dir, state)
    }

    #[tokio::test]
    async fn test_console_session_isolation_and_close_rolls_back_tx() {
        let (dir, state) = make_temp_state();
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Start manual transaction in session-a and mutate data without committing
        let st_a = commands::set_transaction_mode_for_session_cmd(
            &state,
            demo.id.clone(),
            true,
            Some("console-a".to_string()),
        )
        .await
        .unwrap();
        assert!(st_a.manual_mode);

        let sink_a = commands::EventSink::new(|_| Ok(()));
        let exec_a = commands::execute_sql_for_session_cmd(
            &state,
            demo.id.clone(),
            Some("main".to_string()),
            "CREATE TABLE IF NOT EXISTS session_iso_probe (id INTEGER PRIMARY KEY, label TEXT)"
                .to_string(),
            None,
            None,
            None,
            Some(true),
            sink_a,
            Some("console-a".to_string()),
        )
        .await
        .unwrap();
        assert!(exec_a.success);

        let st_a_after = commands::get_transaction_status_for_session_cmd(
            &state,
            demo.id.clone(),
            Some("console-a".to_string()),
        )
        .await
        .unwrap();
        assert!(st_a_after.in_transaction);

        // Open independent session-b -> must NOT be in manual transaction mode
        let st_b = commands::get_transaction_status_for_session_cmd(
            &state,
            demo.id.clone(),
            Some("console-b".to_string()),
        )
        .await
        .unwrap();
        assert!(!st_b.in_transaction);
        assert!(!st_b.manual_mode);

        // List active sessions -> should show both console-a and console-b
        let sessions = list_console_sessions(&state, Some(demo.id.clone()))
            .await
            .unwrap();
        assert_eq!(sessions.len(), 2);
        let sa = sessions.iter().find(|s| s.session_id == "console-a").unwrap();
        let sb = sessions.iter().find(|s| s.session_id == "console-b").unwrap();
        assert!(sa.in_transaction);
        assert!(!sb.in_transaction);

        // Close console-a -> automatically rolls back uncommitted tx and removes only console-a
        let closed = close_console_session(&state, demo.id.clone(), "console-a".to_string())
            .await
            .unwrap();
        assert!(closed);

        let remaining = list_console_sessions(&state, Some(demo.id.clone()))
            .await
            .unwrap();
        assert_eq!(remaining.len(), 1);
        assert_eq!(remaining[0].session_id, "console-b");

        // Deleting/disconnecting the profile must evict both default & all @@session@@* entries + search paths
        let _ = set_session_search_path(
            &state,
            demo.id.clone(),
            "main".to_string(),
            vec!["main".to_string()],
            Some("console-b".to_string()),
        )
        .await
        .unwrap();
        state
            .remove_active_backends_pub(std::slice::from_ref(&demo.id))
            .await;
        let after_evict = list_console_sessions(&state, Some(demo.id.clone()))
            .await
            .unwrap();
        assert!(after_evict.is_empty());
        assert!(state.session_search_paths.read().unwrap().is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_session_cache_key_rules_for_sqlite_memory_vs_file_and_server() {
        use pacer_core::{CapabilityFlags, ConnectionFingerprint, ConnectionMode, ConnectionProfile, DirectConfig};

        let make_profile = |id: &str, db_type: DbEngineType, db: Option<&str>, url: &str| {
            ConnectionProfile {
                id: id.to_string(),
                name: id.to_string(),
                project_id: None,
                source_uuid: None,
                db_type: db_type.clone(),
                env: EnvLevel::Dev,
                color: None,
                comment: None,
                tags: Vec::new(),
                resource_groups: Vec::new(),
                capabilities: CapabilityFlags::default(),
                mode: ConnectionMode::Direct(DirectConfig {
                    db_type: db_type.clone(),
                    host: None,
                    port: None,
                    database: db.map(ToString::to_string),
                    jdbc_url: url.to_string(),
                    driver_ref: None,
                    driver_class: None,
                    username: None,
                    driver_properties: BTreeMap::new(),
                    ssh: None,
                    ssl: None,
                    read_only: false,
                    schema_pattern: None,
                    object_filter: None,
                    options: None,
                    connection_type: None,
                    auth_type: None,
                    password_save_mode: None,
                    socket_path: None,
                    has_saved_password: false,
                    driver_override_mode: None,
                    external_driver_jar: None,
                    external_driver_class: None,
                    odbc_driver_name: None,
                    odbc_connection_string: None,
                    ssh_jump_hosts: Vec::new(),
                    use_ssh_agent: false,
                    proxy_url: None,
                    cloud_auth_type: None,
                    keepalive_secs: None,
                    color_tag: None,
                }),
                fingerprint: ConnectionFingerprint {
                    db_type,
                    host: None,
                    port: None,
                    database: db.map(ToString::to_string),
                },
            }
        };

        let mem_sqlite = make_profile("p_mem", DbEngineType::Sqlite, Some(":memory:"), "jdbc:sqlite::memory:");
        assert_eq!(build_session_cache_key(&mem_sqlite, Some("tab-1")), "p_mem");

        let file_sqlite = make_profile("p_file", DbEngineType::Sqlite, Some("/tmp/a.db"), "jdbc:sqlite:/tmp/a.db");
        assert_eq!(build_session_cache_key(&file_sqlite, None), "p_file");
        assert_eq!(build_session_cache_key(&file_sqlite, Some("")), "p_file");
        assert_eq!(build_session_cache_key(&file_sqlite, Some("default")), "p_file");
        assert_eq!(build_session_cache_key(&file_sqlite, Some("tab-2")), "p_file@@session@@tab-2");

        let pg = make_profile("p_pg", DbEngineType::PostgreSql, Some("app"), "jdbc:postgresql://localhost:5432/app");
        assert_eq!(build_session_cache_key(&pg, Some("console-9")), "p_pg@@session@@console-9");
    }

    #[tokio::test]
    async fn test_session_search_path_validation_and_persistence() {
        let (dir, state) = make_temp_state();
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Reject SQL injection payloads strictly
        assert!(set_session_search_path(
            &state,
            demo.id.clone(),
            "main".to_string(),
            vec!["public; DROP TABLE users;--".to_string()],
            Some("console-sp".to_string()),
        )
        .await
        .is_err());

        assert!(set_session_search_path(
            &state,
            demo.id.clone(),
            "main".to_string(),
            vec!["bad\"quote".to_string()],
            None,
        )
        .await
        .is_err());

        // Valid schemas persist per session and appear in list_console_sessions
        let effective = set_session_search_path(
            &state,
            demo.id.clone(),
            "main".to_string(),
            vec![
                "$user".to_string(),
                "public".to_string(),
                "analytics_v2".to_string(),
                "PUBLIC".to_string(), // duplicate case-insensitively
            ],
            Some("console-sp".to_string()),
        )
        .await
        .unwrap();
        assert_eq!(effective, vec!["$user", "public", "analytics_v2"]);

        let sessions = list_console_sessions(&state, Some(demo.id.clone()))
            .await
            .unwrap();
        let sp_sess = sessions
            .iter()
            .find(|s| s.session_id == "console-sp")
            .unwrap();
        assert_eq!(sp_sess.search_path, vec!["$user", "public", "analytics_v2"]);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_parse_postgres_explain_json_costs_skew_and_warnings() {
        let sample = json!([{
            "Plan": {
                "Node Type": "Sort",
                "Startup Cost": 2200.50,
                "Total Cost": 2500.50,
                "Plan Rows": 1000,
                "Actual Rows": 1200,
                "Actual Total Time": 45.2,
                "Actual Loops": 1,
                "Sort Key": ["o.total_amount DESC"],
                "Sort Space Type": "Disk",
                "Temp Written Blocks": 42,
                "Plans": [
                    {
                        "Node Type": "Seq Scan",
                        "Relation Name": "orders",
                        "Schema": "public",
                        "Startup Cost": 0.00,
                        "Total Cost": 1800.00,
                        "Plan Rows": 10,
                        "Actual Rows": 1200,
                        "Actual Total Time": 30.0,
                        "Actual Loops": 1,
                        "Filter": "(status = 'PAID')"
                    }
                ]
            },
            "Planning Time": 1.2,
            "Execution Time": 46.8
        }]);

        let plan = parse_postgres_explain_json(&sample, "postgresql").unwrap();
        assert_eq!(plan.nodes.len(), 2);
        assert_eq!(plan.raw_format, "json");
        assert!((plan.total_cost - 2500.50).abs() < 0.01);
        assert!((plan.total_time_ms.unwrap() - 48.0).abs() < 0.01);

        let root = &plan.nodes[0];
        let scan = &plan.nodes[1];
        assert_eq!(root.parent_id, None);
        assert_eq!(scan.parent_id.as_deref(), Some("n0"));
        assert_eq!(scan.object_name.as_deref(), Some("public.orders"));
        // Root self_cost = 2500.50 - 1800.00 = 700.50; scan self_cost = 1800.00
        assert!((root.self_cost - 700.50).abs() < 0.01);
        assert!((scan.self_cost - 1800.00).abs() < 0.01);
        assert!(scan.cost_pct > 70.0);
        // Row skew = 1200 / 10 = 120x >= 10x
        assert!((scan.row_skew_ratio.unwrap() - 120.0).abs() < 0.01);
        assert!(scan.warnings.iter().any(|w| w.contains("全表扫描")));
        assert!(scan.warnings.iter().any(|w| w.contains("偏差 >= 10x")));
        assert!(root.warnings.iter().any(|w| w.contains("文件排序/临时表落盘")));
        assert_eq!(plan.bottleneck_node_id.as_deref(), Some("n1"));
    }

    #[test]
    fn test_parse_mysql_explain_json_filesort_and_full_scan() {
        let sample = json!({
            "query_block": {
                "select_id": 1,
                "cost_info": {
                    "query_cost": "1420.75"
                },
                "ordering_operation": {
                    "using_temporary_table": true,
                    "using_filesort": true,
                    "cost_info": {
                        "sort_cost": "220.25"
                    },
                    "nested_loop": [
                        {
                            "table": {
                                "table_name": "orders",
                                "access_type": "ALL",
                                "rows_examined_per_scan": 12000,
                                "attached_condition": "(`shop`.`orders`.`status` = 'PENDING')",
                                "cost_info": {
                                    "read_cost": "800.50",
                                    "eval_cost": "400.00",
                                    "prefix_cost": "1200.50"
                                }
                            }
                        }
                    ]
                }
            }
        });

        let plan = parse_mysql_explain_json(&sample, "mysql").unwrap();
        assert_eq!(plan.dialect, "mysql");
        assert_eq!(plan.nodes.len(), 3);
        assert!((plan.total_cost - 1420.75).abs() < 0.01);

        let sort_node = plan
            .nodes
            .iter()
            .find(|n| n.operation.contains("Sort"))
            .unwrap();
        assert!(sort_node.warnings.iter().any(|w| w.contains("Using filesort")));

        let scan_node = plan
            .nodes
            .iter()
            .find(|n| n.object_name.as_deref() == Some("orders"))
            .unwrap();
        assert!(scan_node.operation.contains("ALL"));
        assert!(scan_node.warnings.iter().any(|w| w.contains("全表扫描")));
        assert_eq!(plan.bottleneck_node_id.as_deref(), Some(scan_node.id.as_str()));
    }

    #[test]
    fn test_parse_tabular_explain_sqlite_and_tidb() {
        // SQLite EXPLAIN QUERY PLAN tree
        let sqlite_cols = vec![
            "id".to_string(),
            "parent".to_string(),
            "notused".to_string(),
            "detail".to_string(),
        ];
        let mut r1 = BTreeMap::new();
        r1.insert("id".into(), json!(2));
        r1.insert("parent".into(), json!(0));
        r1.insert("notused".into(), json!(0));
        r1.insert("detail".into(), json!("SCAN orders"));
        let mut r2 = BTreeMap::new();
        r2.insert("id".into(), json!(5));
        r2.insert("parent".into(), json!(2));
        r2.insert("notused".into(), json!(0));
        r2.insert("detail".into(), json!("USE TEMP B-TREE FOR ORDER BY"));

        let sqlite_plan = parse_tabular_explain_rows(&sqlite_cols, &[r1, r2], "sqlite");
        assert_eq!(sqlite_plan.nodes.len(), 2);
        assert_eq!(sqlite_plan.nodes[0].object_name.as_deref(), Some("orders"));
        assert!(sqlite_plan.nodes[0].warnings.iter().any(|w| w.contains("全表扫描")));
        assert_eq!(sqlite_plan.nodes[1].parent_id.as_deref(), Some("n2"));
        assert!(sqlite_plan.nodes[1].warnings.iter().any(|w| w.contains("文件排序/临时表落盘")));

        // TiDB tabular EXPLAIN ANALYZE with row skew
        let tidb_cols = vec![
            "id".to_string(),
            "estRows".to_string(),
            "actRows".to_string(),
            "access object".to_string(),
            "operator info".to_string(),
        ];
        let mut t1 = BTreeMap::new();
        t1.insert("id".into(), json!("TableReader_7"));
        t1.insert("estRows".into(), json!("10.00"));
        t1.insert("actRows".into(), json!("500"));
        t1.insert("access object".into(), json!("table:orders"));
        t1.insert("operator info".into(), json!("data:TableFullScan_6"));
        let mut t2 = BTreeMap::new();
        t2.insert("id".into(), json!("└─TableFullScan_6"));
        t2.insert("estRows".into(), json!("10.00"));
        t2.insert("actRows".into(), json!("500"));
        t2.insert("access object".into(), json!("table:orders"));
        t2.insert("operator info".into(), json!("keep order:false"));

        let tidb_plan = parse_tabular_explain_rows(&tidb_cols, &[t1, t2], "tidb");
        assert_eq!(tidb_plan.nodes.len(), 2);
        assert_eq!(tidb_plan.nodes[1].parent_id.as_deref(), Some("n0"));
        assert!(tidb_plan.nodes[1].row_skew_ratio.unwrap() >= 50.0);
        assert!(tidb_plan.nodes[1].warnings.iter().any(|w| w.contains("全表扫描")));
    }

    #[tokio::test]
    async fn test_explain_visual_plan_security_guards_and_sqlite_e2e() {
        let (dir, state) = make_temp_state();
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Reject write SQL
        let write_err = explain_visual_plan(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "DELETE FROM orders WHERE id = 1".to_string(),
            false,
        )
        .await
        .unwrap_err();
        assert!(write_err.contains("安全限制"));

        // Mark profile as PROD and verify analyze=true is rejected
        {
            let mut conns = state.connections.write().unwrap();
            conns[0].env = EnvLevel::Prod;
        }
        let prod_err = explain_visual_plan(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "SELECT * FROM orders".to_string(),
            true,
        )
        .await
        .unwrap_err();
        assert!(prod_err.contains("生产环境"));

        // Valid non-analyze EXPLAIN works on demo SQLite
        let plan = explain_visual_plan(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "SELECT * FROM orders ORDER BY total_amount DESC".to_string(),
            false,
        )
        .await
        .unwrap();
        assert_eq!(plan.dialect, "sqlite");
        assert!(!plan.nodes.is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_find_usages_and_safe_rename_refactor_e2e() {
        let (dir, state) = make_temp_state();
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Create a real view & trigger on demo SQLite referencing `orders` and `total_amount`
        let (_, backend) = state.resolve_backend_pub(&demo.id, None).await.unwrap();
        run_collect_rows(
            &backend,
            Some("main"),
            "CREATE VIEW v_vip_orders AS SELECT id, customer_id, total_amount FROM orders WHERE total_amount > 100",
            None,
            Some(10),
        )
        .await
        .unwrap();
        run_collect_rows(
            &backend,
            Some("main"),
            "CREATE TRIGGER trg_orders_touch AFTER UPDATE OF total_amount ON orders BEGIN SELECT 1; END",
            None,
            Some(10),
        )
        .await
        .unwrap();

        // Put a script inside the authorized `consoles` workspace directory
        let consoles_dir = dir.join("consoles");
        std::fs::write(
            consoles_dir.join("report.sql"),
            "-- report\nSELECT o.total_amount FROM orders o;\nSELECT other_total_amount FROM other;\n",
        )
        .unwrap();

        // Unauthorized directory outside workspace MUST be rejected
        let outside_dir = std::env::temp_dir().join(format!("pacer_unauth_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&outside_dir).unwrap();
        let unauth_res = find_database_object_usages(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "orders".to_string(),
            None,
            Some(outside_dir.to_string_lossy().into_owned()),
        )
        .await;
        assert!(unauth_res.is_err());
        let _ = std::fs::remove_dir_all(&outside_dir);

        // Authorized search for column `total_amount` of table `orders`
        let usages = find_database_object_usages(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "total_amount".to_string(),
            Some("orders".to_string()),
            Some(consoles_dir.to_string_lossy().into_owned()),
        )
        .await
        .unwrap();

        assert!(usages.iter().any(|u| u.source_kind == "view" && u.object_name == "v_vip_orders"));
        assert!(usages
            .iter()
            .any(|u| u.source_kind == "trigger" && u.object_name == "trg_orders_touch"));
        let script_hits: Vec<&DbObjectUsageHitDto> = usages
            .iter()
            .filter(|u| u.source_kind == "script_file")
            .collect();
        // Whole-identifier match hits line 2 (`total_amount`) and ignores line 3 (`other_total_amount`)
        assert_eq!(script_hits.len(), 1);
        assert_eq!(script_hits[0].line, 2);

        // Preview safe rename refactor -> generates ALTER TABLE + rewritten view preview + warnings
        let plan = preview_safe_rename_refactor(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "column".to_string(),
            "orders".to_string(),
            "total_amount".to_string(),
            "gross_amount".to_string(),
            Some(consoles_dir.to_string_lossy().into_owned()),
        )
        .await
        .unwrap();
        assert!(plan.ddl_statements[0].contains("RENAME COLUMN \"total_amount\" TO \"gross_amount\""));
        assert!(plan
            .ddl_statements
            .iter()
            .any(|s| s.contains("v_vip_orders") && s.contains("gross_amount")));
        assert!(!plan.warnings.is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_build_safe_rename_ddl_dialects_and_rewrite_identifier() {
        let mysql_tbl = build_safe_rename_ddl(
            &DbEngineType::MySql,
            "shop",
            "table",
            "orders",
            "orders",
            "orders_v2",
        )
        .unwrap();
        assert_eq!(mysql_tbl, "RENAME TABLE `shop`.`orders` TO `shop`.`orders_v2`;");

        let pg_col = build_safe_rename_ddl(
            &DbEngineType::PostgreSql,
            "public",
            "column",
            "orders",
            "amt",
            "total_amt",
        )
        .unwrap();
        assert_eq!(
            pg_col,
            "ALTER TABLE \"public\".\"orders\" RENAME COLUMN \"amt\" TO \"total_amt\";"
        );

        let mssql_col = build_safe_rename_ddl(
            &DbEngineType::SqlServer,
            "dbo",
            "column",
            "orders",
            "amt",
            "total_amt",
        )
        .unwrap();
        assert_eq!(mssql_col, "EXEC sp_rename 'dbo.orders.amt', 'total_amt', 'COLUMN';");

        // Identifier rewrite preserves string literals, comments, and unrelated longer identifiers
        let view_sql = "SELECT 'amt' AS tag, amt, other_amt, \"amt\" FROM orders -- amt comment";
        let rewritten = rewrite_sql_identifier(view_sql, "amt", "total_amt");
        assert_eq!(
            rewritten,
            "SELECT 'amt' AS tag, total_amt, other_amt, \"total_amt\" FROM orders -- amt comment"
        );
    }

    #[tokio::test]
    async fn test_schema_cache_snapshot_disk_roundtrip_redaction_and_limit() {
        let (dir, state) = make_temp_state();
        state.redactor.register_secret("SuperSecretDbPass99!");

        let snap = SchemaCacheSnapshotDto {
            profile_id: "../weird:profile/id".to_string(),
            updated_at_epoch_ms: 1_735_689_600_000,
            signature: "sig_SuperSecretDbPass99!".to_string(),
            databases: json!([{ "name": "shop", "isSystem": false }]),
            tables_by_db: json!({
                "shop": [{ "name": "orders", "comment": "pwd=SuperSecretDbPass99!", "password": "raw" }]
            }),
            columns_by_table: json!({
                "shop.orders": [{ "name": "id", "dataType": "BIGINT", "nullable": false, "isPrimaryKey": true }]
            }),
            extra_objects_by_db: Some(json!({ "shop": { "triggers": [] } })),
        };

        assert!(save_schema_cache_snapshot(&state, snap.clone()).await.unwrap());

        // Cache file must stay safely inside `<storage_dir>/schema_cache/`
        let cache_entries: Vec<_> = std::fs::read_dir(dir.join(SCHEMA_CACHE_DIR_NAME))
            .unwrap()
            .filter_map(Result::ok)
            .collect();
        assert_eq!(cache_entries.len(), 1);

        let loaded = load_schema_cache_snapshot(&state, "../weird:profile/id".to_string())
            .await
            .unwrap()
            .expect("cache snapshot should load");
        assert_eq!(loaded.profile_id, "../weird:profile/id");
        assert!(!loaded.signature.contains("SuperSecretDbPass99!"));
        let serialized = serde_json::to_string(&loaded).unwrap();
        assert!(!serialized.contains("SuperSecretDbPass99!"));
        assert!(serialized.contains("[REDACTED]"));

        // Oversized (> 15 MB) snapshot must be rejected
        let huge = SchemaCacheSnapshotDto {
            profile_id: "huge-prof".to_string(),
            updated_at_epoch_ms: 1,
            signature: "s".to_string(),
            databases: Value::String("x".repeat(MAX_SCHEMA_CACHE_BYTES + 1024)),
            tables_by_db: json!({}),
            columns_by_table: json!({}),
            extra_objects_by_db: None,
        };
        assert!(save_schema_cache_snapshot(&state, huge).await.is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_streaming_sql_splitter_quotes_dollar_comments_and_chunk_boundaries() {
        let script = "\u{FEFF}\
            -- leading comment with ; semicolon\n\
            SELECT 'it''s a ; test', 'escaped \\'; still string', \"col;name\", `tick;col` FROM t1;\n\
            /* multi-line\n; comment block */\n\
            CREATE FUNCTION demo_fn() RETURNS INT AS $body$\n\
            BEGIN\n\
                PERFORM 1; -- semicolon inside dollar quote\n\
                RETURN $1 + 2;\n\
            END;\n\
            $body$ LANGUAGE plpgsql;\n\
            CREATE FUNCTION anon_fn() RETURNS void AS $$ BEGIN PERFORM 'a;b'; END; $$ LANGUAGE plpgsql;\n\
            SELECT $1, $2 FROM params_tbl;\n\
            DELIMITER //\n\
            CREATE TRIGGER tr1 AFTER INSERT ON t1 BEGIN INSERT INTO log VALUES (1); END//\n\
            DELIMITER ;\n\
            SELECT 42;\n\
            -- trailing comment only\n";

        // Feed in adversarial tiny 7-byte chunks to verify zero chunk-boundary defects
        let mut splitter = StreamingSqlSplitter::new();
        let mut out = Vec::new();
        let chars: Vec<char> = script.chars().collect();
        for piece in chars.chunks(7) {
            let s: String = piece.iter().collect();
            out.extend(splitter.feed_str(&s).unwrap());
        }
        if let Some(last) = splitter.finish().unwrap() {
            out.push(last);
        }

        assert_eq!(out.len(), 6, "emitted statements: {out:#?}");
        assert!(out[0].contains("'it''s a ; test'"));
        assert!(out[0].contains("'escaped \\'; still string'"));
        assert!(out[1].contains("$body$") && out[1].contains("PERFORM 1;"));
        assert!(out[2].contains("$$ BEGIN PERFORM 'a;b'; END; $$"));
        assert_eq!(out[3], "SELECT $1, $2 FROM params_tbl");
        assert!(out[4].contains("CREATE TRIGGER tr1") && out[4].contains("INSERT INTO log VALUES (1); END"));
        assert_eq!(out[5], "SELECT 42");
    }

    #[test]
    fn test_streaming_sql_splitter_enforces_memory_budget() {
        let mut splitter = StreamingSqlSplitter::with_max_statement_bytes(1024);
        let huge_chunk = format!("SELECT '{}'", "a".repeat(2048));
        assert!(splitter.feed_str(&huge_chunk).is_err());
    }

    #[tokio::test]
    async fn test_run_large_sql_script_stream_e2e_and_error_handling() {
        let (dir, state) = make_temp_state();
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let script_path = dir.join("consoles").join("bulk_load.sql");
        let mut content = String::from(
            "\u{FEFF}CREATE TABLE stream_items (id INTEGER PRIMARY KEY, note TEXT);\n\
             INSERT INTO stream_items VALUES (1, 'hello;world');\n\
             INSERT INTO stream_items VALUES (2, '中文测试;不截断');\n\
             -- comment only\n\
             INSERT INTO nonexistent_table VALUES (99);\n\
             INSERT INTO stream_items VALUES (3, 'after_error');\n",
        );
        // Append extra statements so we verify streaming execution
        for i in 4..=10 {
            content.push_str(&format!("INSERT INTO stream_items VALUES ({i}, 'row_{i}');\n"));
        }
        std::fs::write(&script_path, content.as_bytes()).unwrap();

        // 1. continue_on_error = true -> completes all valid statements and records error sample
        let res_continue = run_large_sql_script_stream(
            &state,
            demo.id.clone(),
            "main".to_string(),
            script_path.to_string_lossy().into_owned(),
            true,
            Some("stream-sess-1".to_string()),
        )
        .await
        .unwrap();
        assert_eq!(res_continue.state, "completed");
        assert_eq!(res_continue.statements_executed, 11); // 1 CREATE + 10 INSERT
        assert_eq!(res_continue.statements_failed, 1);
        assert_eq!(res_continue.errors_sample.len(), 1);
        assert_eq!(res_continue.bytes_processed, res_continue.total_bytes);

        // 2. continue_on_error = false -> stops on first failing statement
        let fail_script = dir.join("consoles").join("fail_fast.sql");
        std::fs::write(
            &fail_script,
            "SELECT 1;\nINSERT INTO missing_tbl VALUES (1);\nSELECT 2;\n",
        )
        .unwrap();
        let res_abort = run_large_sql_script_stream(
            &state,
            demo.id.clone(),
            "main".to_string(),
            fail_script.to_string_lossy().into_owned(),
            false,
            Some("stream-sess-2".to_string()),
        )
        .await
        .unwrap();
        assert_eq!(res_abort.state, "failed");
        assert_eq!(res_abort.statements_executed, 1);
        assert_eq!(res_abort.statements_failed, 1);
        assert!(res_abort.last_error.is_some());

        // 3. Unauthorized path outside workspace MUST fail security validation
        let unauth = std::env::temp_dir().join(format!("pacer_unauth_sql_{}.sql", Uuid::new_v4()));
        std::fs::write(&unauth, b"SELECT 1;").unwrap();
        let err = run_large_sql_script_stream(
            &state,
            demo.id.clone(),
            "main".to_string(),
            unauth.to_string_lossy().into_owned(),
            false,
            None,
        )
        .await;
        assert!(err.is_err());
        let _ = std::fs::remove_file(&unauth);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
