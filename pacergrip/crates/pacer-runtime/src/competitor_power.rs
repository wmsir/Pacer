use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::{DateTime, NaiveDate};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sqlx::{Column as SqlxColumn, Executor as SqlxExecutor, Row as SqlxRow, TypeInfo as SqlxTypeInfo, ValueRef as SqlxValueRef};
use tokio::sync::mpsc;
use tokio::task::JoinSet;
use uuid::Uuid;

use pacer_core::{
    ColumnMeta, ConnectionMode, ConnectionProfile, DbBackend, DbEngineType, ForeignKeyMeta,
    QueryChunk, QueryReq,
};
use pacer_io::{read_all_rows_cancellable, IoFormat};
use pacer_security::OutputRedactor;
use pacer_sql_ast::{
    analyze_sql, quote_safe_identifier, quote_safe_table_ref, split_sql_statements_for_dialect,
    SqlAccessKind,
};

use crate::commands::AppState;

const MAX_PROFILE_SAMPLE_ROWS: usize = 50_000;
const MAX_FEDERATION_SOURCES: usize = 8;
const MIN_FEDERATION_SOURCES: usize = 2;
const MAX_FEDERATION_ROWS_PER_SOURCE: usize = 3_000;
const MAX_FEDERATION_OUTPUT_ROWS: usize = 10_000;
const MAX_REMOTE_LAKEHOUSE_BYTES: usize = 64 * 1024 * 1024;
const MAX_SEED_TABLES: usize = 50;
const MAX_SEED_ROWS_PER_TABLE: usize = 5_000;
const REDIS_CLUSTER_SLOT_TOTAL: usize = 16_384;

type RowMap = BTreeMap<String, Value>;
type TabularRows = (Vec<String>, Vec<RowMap>);
type InMemTableSpec = (String, Vec<String>, Vec<RowMap>);
type FetchedSourceEntry = (usize, String, Vec<String>, Vec<RowMap>);

// ============================================================================
// IPC DTOs (100% camelCase aligned with pacergrip/ui/src/api/ipc.ts v0.10.25)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ColumnProfileHistogramBinDto {
    pub label: String,
    pub count: usize,
    pub pct: f64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ColumnDataProfileDto {
    pub column_name: String,
    pub inferred_type: String,
    pub total_rows: usize,
    pub null_count: usize,
    pub null_pct: f64,
    pub distinct_count: usize,
    pub distinct_pct: f64,
    pub min_value: Option<String>,
    pub max_value: Option<String>,
    pub avg_value: Option<f64>,
    pub p50_value: Option<f64>,
    pub p95_value: Option<f64>,
    pub min_len: Option<usize>,
    pub max_len: Option<usize>,
    pub avg_len: Option<f64>,
    pub top_pattern: Option<String>,
    pub top_values: Vec<ColumnProfileHistogramBinDto>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TableDataProfileResultDto {
    pub target_label: String,
    pub sampled_rows: usize,
    pub duration_ms: u64,
    pub columns: Vec<ColumnDataProfileDto>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockingSessionNodeDto {
    pub session_id: String,
    pub blocking_session_id: Option<String>,
    pub depth: usize,
    pub is_root_blocker: bool,
    pub downstream_blocked_count: usize,
    pub user_name: Option<String>,
    pub host: Option<String>,
    pub db_name: Option<String>,
    pub state: Option<String>,
    pub wait_event: Option<String>,
    pub wait_seconds: f64,
    pub sql_preview: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeadlockTransactionDto {
    pub tx_id: String,
    pub thread_id: Option<String>,
    pub sql_text: String,
    pub lock_detail: String,
    pub is_victim: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeadlockCycleDto {
    pub detected_at: Option<String>,
    pub summary: String,
    pub transactions: Vec<DeadlockTransactionDto>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LockBlockingAnalysisDto {
    pub engine: String,
    pub root_blocker_count: usize,
    pub total_blocked_count: usize,
    pub nodes: Vec<BlockingSessionNodeDto>,
    pub deadlocks: Vec<DeadlockCycleDto>,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FederationSourceSpecDto {
    pub alias: String,
    pub profile_id: String,
    pub db_name: String,
    pub table_or_sql: String,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FederatedQueryOutputDto {
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub source_row_counts: BTreeMap<String, usize>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationIssueItemDto {
    pub severity: String,
    pub category: String,
    pub construct: String,
    pub line: usize,
    pub message: String,
    pub suggestion: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MigrationAssessmentReportDto {
    pub source_dialect: String,
    pub target_dialect: String,
    pub compatibility_score: u32,
    pub total_statements: usize,
    pub issues: Vec<MigrationIssueItemDto>,
    pub rewritten_sql: String,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MultiTableSeedTableSpecDto {
    pub table_name: String,
    #[serde(default)]
    pub row_count: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MultiTableSeedResultDto {
    pub ordered_tables: Vec<String>,
    pub inserted_counts: BTreeMap<String, usize>,
    pub preview_statements: Vec<String>,
    pub dry_run: bool,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerlessOrRemoteParquetRequest {
    pub provider: String,
    pub endpoint_url: String,
    #[serde(default)]
    pub auth_token: Option<String>,
    #[serde(default)]
    pub account_id: Option<String>,
    #[serde(default)]
    pub database_id: Option<String>,
    pub sql: String,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RemoteQueryOutputDto {
    pub provider: String,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RedisClusterNodeSlotDto {
    pub node_id: String,
    pub address: String,
    pub role: String,
    pub master_id: Option<String>,
    pub slots: String,
    pub slot_count: usize,
    pub status: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RedisPrefixMemoryEntryDto {
    pub prefix: String,
    pub key_count: usize,
    pub estimated_bytes: u64,
    pub pct: f64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RedisBigKeyEntryDto {
    pub key: String,
    pub key_type: String,
    pub estimated_bytes: u64,
    pub ttl_seconds: i64,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RedisClusterAndMemoryDto {
    pub is_cluster: bool,
    pub total_slots_covered: usize,
    pub cluster_nodes: Vec<RedisClusterNodeSlotDto>,
    pub sampled_key_count: usize,
    pub total_estimated_bytes: u64,
    pub prefix_stats: Vec<RedisPrefixMemoryEntryDto>,
    pub big_keys: Vec<RedisBigKeyEntryDto>,
    pub published_receivers: Option<i64>,
    pub summary: String,
}

// ============================================================================
// Shared Helpers
// ============================================================================

fn round2(v: f64) -> f64 {
    if !v.is_finite() {
        0.0
    } else {
        (v * 100.0).round() / 100.0
    }
}

fn round4(v: f64) -> f64 {
    if !v.is_finite() {
        0.0
    } else {
        (v * 10_000.0).round() / 10_000.0
    }
}

pub(crate) fn is_profile_read_only(profile: &ConnectionProfile) -> bool {
    matches!(
        &profile.mode,
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } if d.read_only
    ) || !profile.capabilities.can_dml
}

pub(crate) fn quote_ident(name: &str, engine: &DbEngineType) -> String {
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase
        | DbEngineType::ClickHouse => format!("`{}`", name.replace('`', "``")),
        other if other.is_mpp_olap_engine() => format!("`{}`", name.replace('`', "``")),
        DbEngineType::SqlServer => format!("[{}]", name.replace(']', "]]")),
        _ => format!("\"{}\"", name.replace('"', "\"\"")),
    }
}

pub(crate) fn quote_table(db: &str, table: &str, engine: &DbEngineType) -> String {
    let db_t = db.trim();
    if db_t.is_empty()
        || (matches!(engine, DbEngineType::Sqlite) && db_t.eq_ignore_ascii_case("main"))
    {
        quote_ident(table, engine)
    } else {
        format!("{}.{}", quote_ident(db_t, engine), quote_ident(table, engine))
    }
}

fn build_limited_table_select(
    engine: &DbEngineType,
    db_name: &str,
    table_name: &str,
    limit: usize,
    whitelist: Option<&[String]>,
) -> Result<String, String> {
    build_pushed_table_select(engine, db_name, table_name, limit, whitelist, None, None)
}

fn build_pushed_table_select(
    engine: &DbEngineType,
    db_name: &str,
    table_name: &str,
    limit: usize,
    whitelist: Option<&[String]>,
    projected_cols: Option<&[String]>,
    where_clause: Option<&str>,
) -> Result<String, String> {
    let dialect = engine.as_pacer_db_type();
    let db_opt = if db_name.trim().is_empty()
        || (matches!(engine, DbEngineType::Sqlite) && db_name.trim().eq_ignore_ascii_case("main"))
    {
        None
    } else {
        Some(db_name.trim())
    };
    let safe_tbl = quote_safe_table_ref(dialect, db_opt, table_name.trim(), whitelist)
        .map_err(|e| e.to_string())?;
    let select_list = match projected_cols {
        Some(cols) if !cols.is_empty() => cols
            .iter()
            .map(|c| quote_ident(c, engine))
            .collect::<Vec<_>>()
            .join(", "),
        _ => "*".to_string(),
    };
    let where_part = where_clause
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|w| format!(" WHERE {w}"))
        .unwrap_or_default();
    let sql = match engine {
        DbEngineType::SqlServer => {
            format!("SELECT TOP ({limit}) {select_list} FROM {safe_tbl}{where_part}")
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            if where_part.is_empty() {
                format!("SELECT {select_list} FROM {safe_tbl} WHERE ROWNUM <= {limit}")
            } else {
                format!(
                    "SELECT {select_list} FROM {safe_tbl}{where_part} AND ROWNUM <= {limit}"
                )
            }
        }
        _ => format!("SELECT {select_list} FROM {safe_tbl}{where_part} LIMIT {limit}"),
    };
    Ok(sql)
}

pub(crate) fn sql_literal(val: &Value, engine: &DbEngineType) -> String {
    match val {
        Value::Null => "NULL".to_string(),
        Value::Bool(b) => match engine {
            DbEngineType::Oracle | DbEngineType::Dameng | DbEngineType::SqlServer => {
                if *b { "1" } else { "0" }.to_string()
            }
            _ => if *b { "TRUE" } else { "FALSE" }.to_string(),
        },
        Value::Number(n) => n.to_string(),
        Value::String(s) => format!("'{}'", s.replace('\'', "''")),
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

pub(crate) fn value_to_display(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        other => other.to_string(),
    }
}

fn get_ci(row: &BTreeMap<String, Value>, key: &str) -> String {
    get_ci_opt(row, key).unwrap_or_default()
}

fn get_ci_opt(row: &BTreeMap<String, Value>, key: &str) -> Option<String> {
    if let Some(v) = row.get(key) {
        if !v.is_null() {
            let s = value_to_display(v);
            if !s.trim().is_empty() {
                return Some(s.trim().to_string());
            }
        }
    }
    for (k, v) in row {
        if k.eq_ignore_ascii_case(key) && !v.is_null() {
            let s = value_to_display(v);
            if !s.trim().is_empty() {
                return Some(s.trim().to_string());
            }
        }
    }
    None
}

pub(crate) async fn run_collect_rows_capped(
    backend: &Arc<dyn DbBackend>,
    db_name: Option<&str>,
    sql: &str,
    max_rows: usize,
    timeout_sec: u32,
) -> Result<(Vec<String>, Vec<BTreeMap<String, Value>>), String> {
    let cap = max_rows.max(1);
    let (tx, mut rx) = mpsc::channel::<QueryChunk>(32);
    let collector = tokio::spawn(async move {
        let mut columns = Vec::new();
        let mut rows = Vec::new();
        while let Some(chunk) = rx.recv().await {
            if columns.is_empty() && !chunk.columns.is_empty() {
                columns = chunk.columns;
            }
            for row in chunk.rows {
                if rows.len() < cap {
                    rows.push(row);
                }
            }
        }
        (columns, rows)
    });

    let req = QueryReq {
        database: db_name
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string),
        sql: sql.to_string(),
        limit: Some(cap as u32),
        query_id: None,
        timeout_sec: Some(timeout_sec),
    };

    let exec_res = tokio::time::timeout(
        Duration::from_secs(u64::from(timeout_sec.max(5))),
        backend.execute_query(req, tx),
    )
    .await
    .map_err(|_| format!("查询执行超时（超过 {timeout_sec} 秒）"))?;

    let (columns, rows) = collector.await.unwrap_or_default();
    match exec_res {
        Ok(summary) if summary.success => Ok((columns, rows)),
        Ok(summary) => Err(summary
            .error_message
            .unwrap_or_else(|| "查询执行失败".to_string())),
        Err(err) => Err(err.to_string()),
    }
}

pub(crate) fn validate_single_readonly_sql(sql: &str, engine: &DbEngineType) -> Result<String, String> {
    let clean = sql.trim().trim_end_matches(';').trim();
    if clean.is_empty() {
        return Err("SQL 查询语句不能为空".to_string());
    }
    let analysis = analyze_sql(clean, engine);
    if analysis.statements.is_empty() {
        return Err("未检测到有效的 SQL 语句".to_string());
    }
    if analysis.statements.len() > 1 {
        return Err("安全限制：仅允许执行单条只读 SQL 语句，禁止拼接多语句".to_string());
    }
    if !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
        return Err(format!(
            "安全限制：该功能仅允许执行只读查询，已拒绝 {} 类型语句",
            analysis.statements[0].statement_type
        ));
    }
    Ok(clean.to_string())
}

// ============================================================================
// Engine 1: Table & Query Data Profiler (`profile_table_data`)
// ============================================================================

fn parse_numeric_cell(val: &Value) -> Option<f64> {
    match val {
        Value::Number(n) => n.as_f64().filter(|x| x.is_finite()),
        Value::String(s) => {
            let t = s.trim();
            if t.is_empty() || t.len() > 40 {
                return None;
            }
            // Avoid treating leading-zero IDs like "00123" as pure numbers
            if t.len() > 1 && t.starts_with('0') && !t.starts_with("0.") {
                return None;
            }
            t.parse::<f64>().ok().filter(|x| x.is_finite())
        }
        _ => None,
    }
}

fn is_iso_date(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 10
        && b[4] == b'-'
        && b[7] == b'-'
        && b[0..4].iter().all(u8::is_ascii_digit)
        && b[5..7].iter().all(u8::is_ascii_digit)
        && b[8..10].iter().all(u8::is_ascii_digit)
}

fn is_iso_datetime(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() >= 19
        && is_iso_date(&s[..10])
        && matches!(b[10], b' ' | b'T')
        && b[13] == b':'
        && b[16] == b':'
        && b[11..13].iter().all(u8::is_ascii_digit)
        && b[14..16].iter().all(u8::is_ascii_digit)
        && b[17..19].iter().all(u8::is_ascii_digit)
}

fn is_uuid_like(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 36
        && b[8] == b'-'
        && b[13] == b'-'
        && b[18] == b'-'
        && b[23] == b'-'
        && b.iter()
            .enumerate()
            .all(|(i, c)| matches!(i, 8 | 13 | 18 | 23) || c.is_ascii_hexdigit())
}

fn is_email_like(s: &str) -> bool {
    if let Some((local, domain)) = s.split_once('@') {
        !local.is_empty()
            && !domain.is_empty()
            && !s.contains(char::is_whitespace)
            && domain.contains('.')
            && !domain.starts_with('.')
            && !domain.ends_with('.')
    } else {
        false
    }
}

fn is_cn_mobile(s: &str) -> bool {
    let b = s.as_bytes();
    b.len() == 11 && b[0] == b'1' && (b'3'..=b'9').contains(&b[1]) && b.iter().all(u8::is_ascii_digit)
}

fn is_ipv4_like(s: &str) -> bool {
    s.parse::<Ipv4Addr>().is_ok()
}

fn detect_string_pattern(raw: &str) -> String {
    let t = raw.trim();
    if t.is_empty() {
        return "EMPTY".to_string();
    }
    if is_email_like(t) {
        return "EMAIL".to_string();
    }
    if is_cn_mobile(t) {
        return "CN_MOBILE".to_string();
    }
    if is_uuid_like(t) {
        return "UUID".to_string();
    }
    if is_iso_datetime(t) {
        return "ISO_DATETIME".to_string();
    }
    if is_iso_date(t) {
        return "ISO_DATE".to_string();
    }
    if t.starts_with("http://") || t.starts_with("https://") {
        return "URL".to_string();
    }
    if is_ipv4_like(t) {
        return "IPV4".to_string();
    }
    // General structural mask (e.g., ORD-2026-0001 -> AAA-9999-9999)
    let mut mask = String::with_capacity(t.len().min(32));
    for ch in t.chars().take(24) {
        if ch.is_ascii_digit() {
            mask.push('9');
        } else if ch.is_ascii_uppercase() {
            mask.push('A');
        } else if ch.is_ascii_lowercase() {
            mask.push('a');
        } else if !ch.is_ascii() {
            if !mask.ends_with('汉') {
                mask.push('汉');
            }
        } else {
            mask.push(ch);
        }
    }
    if t.chars().count() > 24 {
        mask.push_str("...");
    }
    mask
}

fn format_compact_num(v: f64) -> String {
    if !v.is_finite() {
        return "0".to_string();
    }
    if (v - v.round()).abs() < 1e-9 && v.abs() < 1e15 {
        format!("{}", v.round() as i64)
    } else {
        let s = format!("{:.4}", v);
        s.trim_end_matches('0').trim_end_matches('.').to_string()
    }
}

fn percentile_sorted(sorted: &[f64], p: f64) -> Option<f64> {
    if sorted.is_empty() {
        return None;
    }
    if sorted.len() == 1 {
        return Some(round4(sorted[0]));
    }
    let pos = p.clamp(0.0, 1.0) * ((sorted.len() - 1) as f64);
    let lo = pos.floor() as usize;
    let hi = pos.ceil() as usize;
    let frac = pos - (lo as f64);
    let val = sorted[lo] + (sorted[hi] - sorted[lo]) * frac;
    Some(round4(val))
}

fn truncate_label(s: &str, max_chars: usize) -> String {
    if s.chars().count() <= max_chars {
        s.to_string()
    } else {
        format!("{}...", s.chars().take(max_chars).collect::<String>())
    }
}

/// Pure function computing per-column statistics (null rate, cardinality, numeric percentiles,
/// string lengths & format patterns, and Top-10 histogram bins) from sampled rows.
pub fn compute_data_profile_from_rows(
    target_label: String,
    columns: &[String],
    rows: &[BTreeMap<String, Value>],
    duration_ms: u64,
) -> TableDataProfileResultDto {
    let sampled_rows = rows.len();
    let effective_cols: Vec<String> = if !columns.is_empty() {
        columns.to_vec()
    } else if let Some(first) = rows.first() {
        first.keys().cloned().collect()
    } else {
        Vec::new()
    };

    let mut col_profiles = Vec::with_capacity(effective_cols.len());

    for col in &effective_cols {
        let mut null_count = 0usize;
        let mut freq: HashMap<String, usize> = HashMap::new();
        let mut nums: Vec<f64> = Vec::new();
        let mut all_int = true;
        let mut bool_cnt = 0usize;
        let mut date_cnt = 0usize;
        let mut datetime_cnt = 0usize;
        let mut json_cnt = 0usize;
        let mut non_null_cnt = 0usize;

        let mut min_str: Option<String> = None;
        let mut max_str: Option<String> = None;
        let mut min_len: Option<usize> = None;
        let mut max_len: Option<usize> = None;
        let mut total_len: usize = 0;
        let mut pattern_counts: HashMap<String, usize> = HashMap::new();

        for row in rows {
            let val = row.get(col).unwrap_or(&Value::Null);
            if val.is_null() {
                null_count += 1;
                continue;
            }
            non_null_cnt += 1;
            let disp = value_to_display(val);
            *freq.entry(disp.clone()).or_insert(0) += 1;

            let char_len = disp.chars().count();
            min_len = Some(min_len.map_or(char_len, |m| m.min(char_len)));
            max_len = Some(max_len.map_or(char_len, |m| m.max(char_len)));
            total_len += char_len;

            if min_str.as_ref().is_none_or(|m| disp < *m) {
                min_str = Some(disp.clone());
            }
            if max_str.as_ref().is_none_or(|m| disp > *m) {
                max_str = Some(disp.clone());
            }

            match val {
                Value::Bool(_) => bool_cnt += 1,
                Value::Object(_) | Value::Array(_) => json_cnt += 1,
                _ => {
                    if let Some(n) = parse_numeric_cell(val) {
                        nums.push(n);
                        if (n - n.round()).abs() > 1e-9 {
                            all_int = false;
                        }
                    } else if let Value::String(s) = val {
                        let t = s.trim();
                        if is_iso_datetime(t) {
                            datetime_cnt += 1;
                        } else if is_iso_date(t) {
                            date_cnt += 1;
                        } else if t.eq_ignore_ascii_case("true") || t.eq_ignore_ascii_case("false")
                        {
                            bool_cnt += 1;
                        } else if (t.starts_with('{') && t.ends_with('}'))
                            || (t.starts_with('[') && t.ends_with(']'))
                        {
                            json_cnt += 1;
                        }
                    }
                }
            }

            if !matches!(val, Value::Number(_) | Value::Bool(_)) {
                let pat = detect_string_pattern(&disp);
                *pattern_counts.entry(pat).or_insert(0) += 1;
            }
        }

        let is_numeric = non_null_cnt > 0 && nums.len() * 10 >= non_null_cnt * 9;
        let inferred_type = if non_null_cnt == 0 {
            "empty"
        } else if bool_cnt == non_null_cnt {
            "boolean"
        } else if is_numeric {
            if all_int {
                "integer"
            } else {
                "decimal"
            }
        } else if datetime_cnt * 10 >= non_null_cnt * 8 {
            "datetime"
        } else if date_cnt * 10 >= non_null_cnt * 8 {
            "date"
        } else if json_cnt * 10 >= non_null_cnt * 8 {
            "json"
        } else {
            "string"
        };

        let null_pct = if sampled_rows > 0 {
            round2((null_count as f64 / sampled_rows as f64) * 100.0)
        } else {
            0.0
        };
        let distinct_count = freq.len();
        let distinct_pct = if sampled_rows > 0 {
            round2((distinct_count as f64 / sampled_rows as f64) * 100.0)
        } else {
            0.0
        };

        let (min_value, max_value, avg_value, p50_value, p95_value, top_values) = if is_numeric {
            nums.sort_by(|a, b| a.total_cmp(b));
            let min_n = nums[0];
            let max_n = nums[nums.len() - 1];
            let sum: f64 = nums.iter().sum();
            let avg = round4(sum / nums.len() as f64);
            let p50 = percentile_sorted(&nums, 0.50);
            let p95 = percentile_sorted(&nums, 0.95);

            // Continuous numeric values with >12 distinct points -> 10 equal-width histogram buckets
            let bins = if distinct_count > 12 && (max_n - min_n).abs() > 1e-12 {
                let bucket_count = 10usize;
                let width = (max_n - min_n) / (bucket_count as f64);
                let mut counts = vec![0usize; bucket_count];
                for &v in &nums {
                    let mut idx = ((v - min_n) / width).floor() as usize;
                    if idx >= bucket_count {
                        idx = bucket_count - 1;
                    }
                    counts[idx] += 1;
                }
                let denom = nums.len().max(1) as f64;
                (0..bucket_count)
                    .map(|i| {
                        let lo = min_n + (i as f64) * width;
                        let hi = if i + 1 == bucket_count {
                            max_n
                        } else {
                            min_n + ((i + 1) as f64) * width
                        };
                        let close = if i + 1 == bucket_count { ']' } else { ')' };
                        ColumnProfileHistogramBinDto {
                            label: format!(
                                "[{}, {}{close}",
                                format_compact_num(lo),
                                format_compact_num(hi)
                            ),
                            count: counts[i],
                            pct: round2((counts[i] as f64 / denom) * 100.0),
                        }
                    })
                    .collect()
            } else {
                build_top_freq_bins(&freq, non_null_cnt)
            };

            (
                Some(format_compact_num(min_n)),
                Some(format_compact_num(max_n)),
                Some(avg),
                p50,
                p95,
                bins,
            )
        } else {
            let bins = build_top_freq_bins(&freq, non_null_cnt);
            (
                min_str.map(|s| truncate_label(&s, 80)),
                max_str.map(|s| truncate_label(&s, 80)),
                None,
                None,
                None,
                bins,
            )
        };

        let avg_len = if non_null_cnt > 0 && !is_numeric {
            Some(round2(total_len as f64 / non_null_cnt as f64))
        } else {
            None
        };
        let (eff_min_len, eff_max_len) = if is_numeric {
            (None, None)
        } else {
            (min_len, max_len)
        };

        let top_pattern = if is_numeric {
            None
        } else {
            pattern_counts
                .into_iter()
                .max_by(|a, b| a.1.cmp(&b.1).then_with(|| b.0.cmp(&a.0)))
                .map(|(p, _)| p)
        };

        col_profiles.push(ColumnDataProfileDto {
            column_name: col.clone(),
            inferred_type: inferred_type.to_string(),
            total_rows: sampled_rows,
            null_count,
            null_pct,
            distinct_count,
            distinct_pct,
            min_value,
            max_value,
            avg_value,
            p50_value,
            p95_value,
            min_len: eff_min_len,
            max_len: eff_max_len,
            avg_len,
            top_pattern,
            top_values,
        });
    }

    TableDataProfileResultDto {
        target_label,
        sampled_rows,
        duration_ms,
        columns: col_profiles,
    }
}

fn build_top_freq_bins(
    freq: &HashMap<String, usize>,
    non_null_cnt: usize,
) -> Vec<ColumnProfileHistogramBinDto> {
    let mut pairs: Vec<(&String, &usize)> = freq.iter().collect();
    pairs.sort_by(|a, b| b.1.cmp(a.1).then_with(|| a.0.cmp(b.0)));
    let denom = non_null_cnt.max(1) as f64;
    pairs
        .into_iter()
        .take(10)
        .map(|(val, &count)| ColumnProfileHistogramBinDto {
            label: if val.is_empty() {
                "(空字符串)".to_string()
            } else {
                truncate_label(val, 48)
            },
            count,
            pct: round2((count as f64 / denom) * 100.0),
        })
        .collect()
}

pub async fn profile_table_data(
    state: &AppState,
    profile_id: String,
    db_name: String,
    sql_or_table: String,
    is_table: bool,
    sample_limit: usize,
) -> Result<TableDataProfileResultDto, String> {
    let started = Instant::now();
    let target = sql_or_table.trim();
    if target.is_empty() {
        return Err("请提供要剖析的数据表名或只读查询语句".to_string());
    }
    let eff_limit = if sample_limit == 0 {
        5_000
    } else {
        sample_limit.clamp(1, MAX_PROFILE_SAMPLE_ROWS)
    };

    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let (query_sql, target_label) = if is_table {
        let whitelist: Option<Vec<String>> = backend
            .list_tables(&db_name)
            .await
            .ok()
            .filter(|v| !v.is_empty())
            .map(|v| v.into_iter().map(|t| t.name).collect());
        let sql = build_limited_table_select(
            &profile.db_type,
            &db_name,
            target,
            eff_limit,
            whitelist.as_deref(),
        )?;
        let label = if db_name.trim().is_empty() {
            target.to_string()
        } else {
            format!("{}.{}", db_name.trim(), target)
        };
        (sql, label)
    } else {
        let clean = validate_single_readonly_sql(target, &profile.db_type)?;
        (clean, "自定义查询剖析".to_string())
    };

    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };
    let (columns, rows) = run_collect_rows_capped(&backend, db_opt, &query_sql, eff_limit, 45)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let duration_ms = started.elapsed().as_millis() as u64;
    Ok(compute_data_profile_from_rows(
        target_label,
        &columns,
        &rows,
        duration_ms,
    ))
}

// ============================================================================
// Engine 2: Lock Blocking Tree & InnoDB Deadlock Parser
// ============================================================================

#[derive(Debug, Clone)]
pub struct RawBlockingSession {
    pub session_id: String,
    pub blocking_session_id: Option<String>,
    pub user_name: Option<String>,
    pub host: Option<String>,
    pub db_name: Option<String>,
    pub state: Option<String>,
    pub wait_event: Option<String>,
    pub wait_seconds: f64,
    pub sql_preview: String,
}

/// Builds a cycle-safe Root Blocker tree with depth and transitive `downstream_blocked_count`.
pub fn build_blocking_tree_nodes(
    raw_sessions: Vec<RawBlockingSession>,
) -> (Vec<BlockingSessionNodeDto>, usize, usize) {
    if raw_sessions.is_empty() {
        return (Vec::new(), 0, 0);
    }

    let mut sessions_by_id: BTreeMap<String, RawBlockingSession> = BTreeMap::new();
    for mut s in raw_sessions {
        let sid = s.session_id.trim().to_string();
        if sid.is_empty() {
            continue;
        }
        s.session_id = sid.clone();
        s.blocking_session_id = s
            .blocking_session_id
            .map(|b| b.trim().to_string())
            .filter(|b| !b.is_empty() && b != "0" && b != &sid);
        sessions_by_id
            .entry(sid)
            .and_modify(|existing| {
                if existing.blocking_session_id.is_none() && s.blocking_session_id.is_some() {
                    existing.blocking_session_id = s.blocking_session_id.clone();
                }
                if existing.sql_preview.is_empty() && !s.sql_preview.is_empty() {
                    existing.sql_preview = s.sql_preview.clone();
                }
                if existing.user_name.is_none() {
                    existing.user_name = s.user_name.clone();
                }
                if existing.wait_seconds < s.wait_seconds {
                    existing.wait_seconds = s.wait_seconds;
                }
            })
            .or_insert(s);
    }

    // Ensure every referenced blocker exists as a node even if the DB only returned blocked rows
    let referenced_blockers: Vec<String> = sessions_by_id
        .values()
        .filter_map(|s| s.blocking_session_id.clone())
        .collect();
    for bid in referenced_blockers {
        sessions_by_id
            .entry(bid.clone())
            .or_insert_with(|| RawBlockingSession {
                session_id: bid,
                blocking_session_id: None,
                user_name: None,
                host: None,
                db_name: None,
                state: Some("HOLDING LOCK".to_string()),
                wait_event: None,
                wait_seconds: 0.0,
                sql_preview: String::new(),
            });
    }

    let mut children_map: HashMap<String, Vec<String>> = HashMap::new();
    for s in sessions_by_id.values() {
        if let Some(ref parent) = s.blocking_session_id {
            children_map
                .entry(parent.clone())
                .or_default()
                .push(s.session_id.clone());
        }
    }

    // Compute transitive downstream blocked count via BFS with cycle protection
    let mut downstream_counts: HashMap<String, usize> = HashMap::new();
    for sid in sessions_by_id.keys() {
        let mut visited = HashSet::new();
        let mut queue = VecDeque::new();
        if let Some(kids) = children_map.get(sid) {
            for k in kids {
                if visited.insert(k.clone()) {
                    queue.push_back(k.clone());
                }
            }
        }
        while let Some(curr) = queue.pop_front() {
            if let Some(kids) = children_map.get(&curr) {
                for k in kids {
                    if k != sid && visited.insert(k.clone()) {
                        queue.push_back(k.clone());
                    }
                }
            }
        }
        downstream_counts.insert(sid.clone(), visited.len());
    }

    // Compute depth from root blocker with cycle protection
    let mut depths: HashMap<String, usize> = HashMap::new();
    for sid in sessions_by_id.keys() {
        let mut d = 0usize;
        let mut curr = sid.as_str();
        let mut seen = HashSet::new();
        seen.insert(curr);
        while let Some(parent) = sessions_by_id
            .get(curr)
            .and_then(|s| s.blocking_session_id.as_deref())
        {
            if !seen.insert(parent) {
                break;
            }
            d += 1;
            curr = parent;
        }
        depths.insert(sid.clone(), d);
    }

    let mut nodes = Vec::with_capacity(sessions_by_id.len());
    let mut root_blocker_count = 0usize;
    let mut total_blocked_count = 0usize;

    for (sid, s) in sessions_by_id {
        let downstream = downstream_counts.get(&sid).copied().unwrap_or(0);
        let depth = depths.get(&sid).copied().unwrap_or(0);
        let is_root = s.blocking_session_id.is_none() && downstream > 0;
        if is_root {
            root_blocker_count += 1;
        }
        if s.blocking_session_id.is_some() {
            total_blocked_count += 1;
        }
        nodes.push(BlockingSessionNodeDto {
            session_id: sid,
            blocking_session_id: s.blocking_session_id,
            depth,
            is_root_blocker: is_root,
            downstream_blocked_count: downstream,
            user_name: s.user_name,
            host: s.host,
            db_name: s.db_name,
            state: s.state,
            wait_event: s.wait_event,
            wait_seconds: round2(s.wait_seconds.max(0.0)),
            sql_preview: truncate_label(s.sql_preview.trim(), 240),
        });
    }

    nodes.sort_by(|a, b| {
        a.depth
            .cmp(&b.depth)
            .then_with(|| b.downstream_blocked_count.cmp(&a.downstream_blocked_count))
            .then_with(|| b.wait_seconds.total_cmp(&a.wait_seconds))
            .then_with(|| a.session_id.cmp(&b.session_id))
    });

    (nodes, root_blocker_count, total_blocked_count)
}

/// Pure parser extracting the `LATEST DETECTED DEADLOCK` cycle, transactions, held/waited locks,
/// and rollback victim from MySQL `SHOW ENGINE INNODB STATUS` output.
pub fn parse_innodb_deadlock_status(status_text: &str) -> Vec<DeadlockCycleDto> {
    let Some(sec_start) = status_text.find("LATEST DETECTED DEADLOCK") else {
        return Vec::new();
    };
    let after_hdr = &status_text[sec_start + "LATEST DETECTED DEADLOCK".len()..];
    let lines: Vec<&str> = after_hdr.lines().collect();

    // Slice until next major InnoDB status section (e.g., `TRANSACTIONS` preceded by `------------`)
    let mut section_lines: Vec<&str> = Vec::new();
    let mut dash_seen = 0usize;
    for (idx, &line) in lines.iter().enumerate() {
        let t = line.trim();
        if t.starts_with("--------") {
            dash_seen += 1;
            if dash_seen >= 2 {
                if let Some(next_line) = lines.get(idx + 1) {
                    let nt = next_line.trim();
                    if matches!(
                        nt,
                        "TRANSACTIONS"
                            | "FILE I/O"
                            | "INSERT BUFFER AND ADAPTIVE HASH INDEX"
                            | "LOG"
                            | "BUFFER POOL AND MEMORY"
                            | "ROW OPERATIONS"
                    ) {
                        break;
                    }
                }
            }
            continue;
        }
        section_lines.push(line);
    }

    let mut detected_at: Option<String> = None;
    let mut victim_num: Option<usize> = None;
    let mut txs: BTreeMap<usize, DeadlockTransactionDto> = BTreeMap::new();
    let mut current_tx: Option<usize> = None;
    // 0 = tx header/sql, 1 = holds lock, 2 = waiting lock
    let mut current_mode: u8 = 0;

    for raw_line in section_lines {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }

        // Timestamp line like `2026-04-01 10:23:45 0x7f1234`
        if detected_at.is_none() && line.len() >= 19 && is_iso_datetime(&line[..19]) {
            detected_at = Some(line[..19].to_string());
            continue;
        }

        if let Some(rest) = line.strip_prefix("*** WE ROLL BACK TRANSACTION (") {
            if let Some(num_str) = rest.split(')').next() {
                if let Ok(n) = num_str.trim().parse::<usize>() {
                    victim_num = Some(n);
                }
            }
            continue;
        }

        if let Some(rest) = line.strip_prefix("*** (") {
            if let Some((num_part, tail)) = rest.split_once(')') {
                if let Ok(n) = num_part.trim().parse::<usize>() {
                    current_tx = Some(n);
                    let tail_up = tail.trim().to_ascii_uppercase();
                    txs.entry(n).or_insert_with(|| DeadlockTransactionDto {
                        tx_id: format!("TX-{n}"),
                        thread_id: None,
                        sql_text: String::new(),
                        lock_detail: String::new(),
                        is_victim: false,
                    });
                    if tail_up.starts_with("TRANSACTION") {
                        current_mode = 0;
                    } else if tail_up.contains("HOLDS THE LOCK") {
                        current_mode = 1;
                    } else if tail_up.contains("WAITING FOR THIS LOCK") {
                        current_mode = 2;
                    }
                    continue;
                }
            }
        }

        if let Some(tx_num) = current_tx {
            if let Some(entry) = txs.get_mut(&tx_num) {
                match current_mode {
                    0 => {
                        if let Some(after_tx) = line.strip_prefix("TRANSACTION ") {
                            let id_tok = after_tx
                                .split(|c: char| c == ',' || c.is_whitespace())
                                .next()
                                .unwrap_or("")
                                .trim();
                            if !id_tok.is_empty() {
                                entry.tx_id = id_tok.to_string();
                            }
                            continue;
                        }
                        if line.contains("thread id ") {
                            if let Some(pos) = line.find("thread id ") {
                                let after = &line[pos + "thread id ".len()..];
                                let tid = after
                                    .split(|c: char| c == ',' || c.is_whitespace())
                                    .next()
                                    .unwrap_or("")
                                    .trim();
                                if !tid.is_empty() {
                                    entry.thread_id = Some(tid.to_string());
                                }
                            }
                            continue;
                        }
                        if line.starts_with("mysql tables in use")
                            || line.starts_with("LOCK WAIT")
                            || line.starts_with("MySQL thread id")
                            || line.starts_with("ACTIVE ")
                            || line.starts_with("Trx read view")
                        {
                            continue;
                        }
                        if !entry.sql_text.is_empty() {
                            entry.sql_text.push(' ');
                        }
                        entry.sql_text.push_str(line);
                    }
                    1 | 2 => {
                        let tag = if current_mode == 1 { "HOLD" } else { "WAIT" };
                        if !entry.lock_detail.is_empty() {
                            entry.lock_detail.push_str(" | ");
                        }
                        entry.lock_detail.push_str(&format!("[{tag}] {line}"));
                    }
                    _ => {}
                }
            }
        }
    }

    if txs.is_empty() {
        return Vec::new();
    }

    let mut transactions = Vec::with_capacity(txs.len());
    for (idx, mut tx) in txs {
        if victim_num == Some(idx) {
            tx.is_victim = true;
        }
        tx.sql_text = truncate_label(tx.sql_text.trim(), 400);
        tx.lock_detail = truncate_label(tx.lock_detail.trim(), 400);
        transactions.push(tx);
    }

    let victim_desc = victim_num
        .map(|n| format!("，事务 #{n} 被选为回滚牺牲者"))
        .unwrap_or_default();
    let summary = format!(
        "检测到最近一次 InnoDB 死锁循环（涉及 {} 个并发事务{victim_desc}）",
        transactions.len()
    );

    vec![DeadlockCycleDto {
        detected_at,
        summary,
        transactions,
    }]
}

pub async fn analyze_lock_blocking_tree(
    state: &AppState,
    profile_id: String,
) -> Result<LockBlockingAnalysisDto, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = profile.db_type.as_pacer_db_type().to_string();
    let mut raw_sessions: Vec<RawBlockingSession> = Vec::new();
    let mut deadlocks: Vec<DeadlockCycleDto> = Vec::new();

    match profile.db_type {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            // Try MySQL 8+ performance_schema.data_lock_waits first
            let pfs_sql = "SELECT \
                CAST(r.trx_mysql_thread_id AS CHAR) AS blocked_sid, \
                CAST(b.trx_mysql_thread_id AS CHAR) AS blocking_sid, \
                pr.USER AS blocked_user, pr.HOST AS blocked_host, pr.DB AS blocked_db, pr.STATE AS blocked_state, \
                pb.USER AS blocking_user, pb.HOST AS blocking_host, pb.DB AS blocking_db, pb.STATE AS blocking_state, \
                TIMESTAMPDIFF(SECOND, r.trx_wait_started, NOW()) AS wait_sec, \
                COALESCE(r.trx_query, pr.INFO, '') AS blocked_query, \
                COALESCE(b.trx_query, pb.INFO, '') AS blocking_query \
                FROM performance_schema.data_lock_waits w \
                JOIN information_schema.innodb_trx r ON r.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID \
                JOIN information_schema.innodb_trx b ON b.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID \
                LEFT JOIN information_schema.processlist pr ON pr.ID = r.trx_mysql_thread_id \
                LEFT JOIN information_schema.processlist pb ON pb.ID = b.trx_mysql_thread_id \
                LIMIT 200";
            let legacy_sql = "SELECT \
                CAST(r.trx_mysql_thread_id AS CHAR) AS blocked_sid, \
                CAST(b.trx_mysql_thread_id AS CHAR) AS blocking_sid, \
                TIMESTAMPDIFF(SECOND, r.trx_wait_started, NOW()) AS wait_sec, \
                COALESCE(r.trx_query, '') AS blocked_query, \
                COALESCE(b.trx_query, '') AS blocking_query \
                FROM information_schema.innodb_lock_waits w \
                JOIN information_schema.innodb_trx r ON r.trx_id = w.requesting_trx_id \
                JOIN information_schema.innodb_trx b ON b.trx_id = w.blocking_trx_id \
                LIMIT 200";
            let tidb_sql = "SELECT \
                CAST(TRX_ID AS CHAR) AS blocked_sid, \
                CAST(CURRENT_HOLDING_TRX_ID AS CHAR) AS blocking_sid, \
                CAST(SQL_DIGEST_TEXT AS CHAR) AS blocked_query \
                FROM INFORMATION_SCHEMA.DATA_LOCK_WAITS LIMIT 200";

            let rows = if let Ok((_, r)) =
                run_collect_rows_capped(&backend, None, pfs_sql, 200, 12).await
            {
                r
            } else if let Ok((_, r)) =
                run_collect_rows_capped(&backend, None, legacy_sql, 200, 12).await
            {
                r
            } else if let Ok((_, r)) =
                run_collect_rows_capped(&backend, None, tidb_sql, 200, 12).await
            {
                r
            } else {
                Vec::new()
            };

            for r in rows {
                let blocked_sid = get_ci(&r, "blocked_sid");
                let blocking_sid = get_ci_opt(&r, "blocking_sid");
                if blocked_sid.is_empty() {
                    continue;
                }
                raw_sessions.push(RawBlockingSession {
                    session_id: blocked_sid,
                    blocking_session_id: blocking_sid.clone(),
                    user_name: get_ci_opt(&r, "blocked_user"),
                    host: get_ci_opt(&r, "blocked_host"),
                    db_name: get_ci_opt(&r, "blocked_db"),
                    state: get_ci_opt(&r, "blocked_state")
                        .or_else(|| Some("LOCK WAIT".to_string())),
                    wait_event: Some("InnoDB Row Lock Wait".to_string()),
                    wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                    sql_preview: get_ci(&r, "blocked_query"),
                });
                if let Some(bsid) = blocking_sid {
                    raw_sessions.push(RawBlockingSession {
                        session_id: bsid,
                        blocking_session_id: None,
                        user_name: get_ci_opt(&r, "blocking_user"),
                        host: get_ci_opt(&r, "blocking_host"),
                        db_name: get_ci_opt(&r, "blocking_db"),
                        state: get_ci_opt(&r, "blocking_state")
                            .or_else(|| Some("ACTIVE".to_string())),
                        wait_event: None,
                        wait_seconds: 0.0,
                        sql_preview: get_ci(&r, "blocking_query"),
                    });
                }
            }

            // Best-effort InnoDB deadlock extraction
            if let Ok((_, st_rows)) =
                run_collect_rows_capped(&backend, None, "SHOW ENGINE INNODB STATUS", 5, 10).await
            {
                for r in st_rows {
                    let status_text = get_ci(&r, "Status");
                    if !status_text.is_empty() {
                        deadlocks.extend(parse_innodb_deadlock_status(&status_text));
                    }
                }
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let pg_sql = "SELECT \
                blocked.pid::text AS blocked_sid, \
                blocker.pid::text AS blocking_sid, \
                blocked.usename AS blocked_user, \
                COALESCE(blocked.client_addr::text, 'local') AS blocked_host, \
                blocked.datname AS blocked_db, \
                blocked.state AS blocked_state, \
                COALESCE(blocked.wait_event_type || ':' || blocked.wait_event, 'Lock') AS wait_event, \
                COALESCE(EXTRACT(EPOCH FROM (now() - blocked.query_start)), 0)::float8 AS wait_sec, \
                COALESCE(blocked.query, '') AS blocked_query, \
                blocker.usename AS blocking_user, \
                COALESCE(blocker.client_addr::text, 'local') AS blocking_host, \
                blocker.datname AS blocking_db, \
                blocker.state AS blocking_state, \
                COALESCE(blocker.query, '') AS blocking_query \
                FROM pg_stat_activity blocked \
                JOIN LATERAL unnest(pg_blocking_pids(blocked.pid)) AS b_pid ON true \
                JOIN pg_stat_activity blocker ON blocker.pid = b_pid \
                LIMIT 200";
            if let Ok((_, rows)) = run_collect_rows_capped(&backend, None, pg_sql, 200, 12).await {
                for r in rows {
                    let blocked_sid = get_ci(&r, "blocked_sid");
                    let blocking_sid = get_ci_opt(&r, "blocking_sid");
                    if blocked_sid.is_empty() {
                        continue;
                    }
                    raw_sessions.push(RawBlockingSession {
                        session_id: blocked_sid,
                        blocking_session_id: blocking_sid.clone(),
                        user_name: get_ci_opt(&r, "blocked_user"),
                        host: get_ci_opt(&r, "blocked_host"),
                        db_name: get_ci_opt(&r, "blocked_db"),
                        state: get_ci_opt(&r, "blocked_state"),
                        wait_event: get_ci_opt(&r, "wait_event"),
                        wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                        sql_preview: get_ci(&r, "blocked_query"),
                    });
                    if let Some(bsid) = blocking_sid {
                        raw_sessions.push(RawBlockingSession {
                            session_id: bsid,
                            blocking_session_id: None,
                            user_name: get_ci_opt(&r, "blocking_user"),
                            host: get_ci_opt(&r, "blocking_host"),
                            db_name: get_ci_opt(&r, "blocking_db"),
                            state: get_ci_opt(&r, "blocking_state"),
                            wait_event: None,
                            wait_seconds: 0.0,
                            sql_preview: get_ci(&r, "blocking_query"),
                        });
                    }
                }
            }
        }
        DbEngineType::SqlServer => {
            let mssql_sql = "SELECT TOP 200 \
                CAST(s.session_id AS NVARCHAR(32)) AS session_id, \
                CAST(NULLIF(r.blocking_session_id, 0) AS NVARCHAR(32)) AS blocking_session_id, \
                s.login_name AS user_name, \
                s.host_name AS host_name, \
                DB_NAME(COALESCE(r.database_id, s.database_id)) AS db_name, \
                COALESCE(r.status, s.status) AS state, \
                r.wait_type AS wait_event, \
                CAST(COALESCE(r.wait_time, 0) / 1000.0 AS FLOAT) AS wait_sec, \
                COALESCE(st.text, '') AS sql_text \
                FROM sys.dm_exec_sessions s \
                LEFT JOIN sys.dm_exec_requests r ON s.session_id = r.session_id \
                OUTER APPLY sys.dm_exec_sql_text(r.sql_handle) st \
                WHERE r.blocking_session_id > 0 \
                   OR s.session_id IN (SELECT blocking_session_id FROM sys.dm_exec_requests WHERE blocking_session_id > 0)";
            if let Ok((_, rows)) = run_collect_rows_capped(&backend, None, mssql_sql, 200, 12).await
            {
                for r in rows {
                    let sid = get_ci(&r, "session_id");
                    if sid.is_empty() {
                        continue;
                    }
                    raw_sessions.push(RawBlockingSession {
                        session_id: sid,
                        blocking_session_id: get_ci_opt(&r, "blocking_session_id"),
                        user_name: get_ci_opt(&r, "user_name"),
                        host: get_ci_opt(&r, "host_name"),
                        db_name: get_ci_opt(&r, "db_name"),
                        state: get_ci_opt(&r, "state"),
                        wait_event: get_ci_opt(&r, "wait_event"),
                        wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                        sql_preview: get_ci(&r, "sql_text"),
                    });
                }
            }
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            let ora_sql = "SELECT \
                TO_CHAR(s.SID) AS session_id, \
                TO_CHAR(s.BLOCKING_SESSION) AS blocking_session_id, \
                s.USERNAME AS user_name, \
                s.MACHINE AS host_name, \
                s.SCHEMANAME AS db_name, \
                s.STATUS AS state, \
                s.EVENT AS wait_event, \
                NVL(s.SECONDS_IN_WAIT, 0) AS wait_sec, \
                NVL(q.SQL_TEXT, '') AS sql_text \
                FROM V$SESSION s LEFT JOIN V$SQL q ON s.SQL_ID = q.SQL_ID \
                WHERE (s.BLOCKING_SESSION IS NOT NULL \
                   OR s.SID IN (SELECT BLOCKING_SESSION FROM V$SESSION WHERE BLOCKING_SESSION IS NOT NULL)) \
                  AND ROWNUM <= 200";
            let ora_fallback = "SELECT \
                TO_CHAR(SID) AS session_id, \
                TO_CHAR(BLOCKING_SESSION) AS blocking_session_id, \
                USERNAME AS user_name, MACHINE AS host_name, STATUS AS state, EVENT AS wait_event, \
                NVL(SECONDS_IN_WAIT, 0) AS wait_sec \
                FROM V$SESSION \
                WHERE (BLOCKING_SESSION IS NOT NULL \
                   OR SID IN (SELECT BLOCKING_SESSION FROM V$SESSION WHERE BLOCKING_SESSION IS NOT NULL)) \
                  AND ROWNUM <= 200";
            let rows = if let Ok((_, r)) =
                run_collect_rows_capped(&backend, None, ora_sql, 200, 12).await
            {
                r
            } else if let Ok((_, r)) =
                run_collect_rows_capped(&backend, None, ora_fallback, 200, 12).await
            {
                r
            } else {
                Vec::new()
            };
            for r in rows {
                let sid = get_ci(&r, "session_id");
                if sid.is_empty() {
                    continue;
                }
                raw_sessions.push(RawBlockingSession {
                    session_id: sid,
                    blocking_session_id: get_ci_opt(&r, "blocking_session_id"),
                    user_name: get_ci_opt(&r, "user_name"),
                    host: get_ci_opt(&r, "host_name"),
                    db_name: get_ci_opt(&r, "db_name"),
                    state: get_ci_opt(&r, "state"),
                    wait_event: get_ci_opt(&r, "wait_event"),
                    wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                    sql_preview: get_ci(&r, "sql_text"),
                });
            }
        }
        _ => {}
    }

    let (nodes, root_blocker_count, total_blocked_count) = build_blocking_tree_nodes(raw_sessions);
    let summary = if nodes.is_empty() && deadlocks.is_empty() {
        format!("当前 {engine} 实例未检测到活跃锁阻塞链路或近期死锁记录")
    } else {
        format!(
            "锁阻塞分析完成（{engine}）：识别 {root_blocker_count} 个根阻塞源头、{total_blocked_count} 个受阻塞会话、{} 条死锁记录",
            deadlocks.len()
        )
    };

    Ok(LockBlockingAnalysisDto {
        engine,
        root_blocker_count,
        total_blocked_count,
        nodes,
        deadlocks,
        summary,
    })
}

// ============================================================================
// Engine 3: Cross-Instance Federated SQL (`execute_cross_instance_federated_sql`)
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MemAffinity {
    Integer,
    Real,
    Text,
}

fn validate_federation_alias(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 64 {
        return Err("数据源别名长度必须在 1~64 字符之间".to_string());
    }
    let mut chars = trimmed.chars();
    let first = chars.next().unwrap_or(' ');
    if !(first.is_ascii_alphabetic() || first == '_') {
        return Err(format!(
            "数据源别名「{trimmed}」必须以英文字母或下划线开头"
        ));
    }
    if !chars.all(|c| c.is_ascii_alphanumeric() || c == '_') {
        return Err(format!(
            "数据源别名「{trimmed}」仅允许包含英文字母、数字与下划线"
        ));
    }
    Ok(trimmed.to_string())
}

fn infer_mem_affinities(columns: &[String], rows: &[BTreeMap<String, Value>]) -> Vec<MemAffinity> {
    columns
        .iter()
        .map(|col| {
            let mut saw_non_null = false;
            let mut all_int = true;
            let mut all_num = true;
            for row in rows.iter().take(500) {
                let val = row.get(col).unwrap_or(&Value::Null);
                if val.is_null() {
                    continue;
                }
                saw_non_null = true;
                match val {
                    Value::Number(n) => {
                        if n.as_i64().is_none() {
                            all_int = false;
                        }
                    }
                    Value::Bool(_) => {}
                    Value::String(s) => {
                        let t = s.trim();
                        if t.parse::<i64>().is_ok()
                            && !(t.len() > 1 && t.starts_with('0'))
                        {
                            // integer string
                        } else if t.parse::<f64>().is_ok_and(|x| x.is_finite())
                            && !(t.len() > 1 && t.starts_with('0') && !t.starts_with("0."))
                        {
                            all_int = false;
                        } else {
                            all_int = false;
                            all_num = false;
                            break;
                        }
                    }
                    _ => {
                        all_int = false;
                        all_num = false;
                        break;
                    }
                }
            }
            if !saw_non_null {
                MemAffinity::Text
            } else if all_int {
                MemAffinity::Integer
            } else if all_num {
                MemAffinity::Real
            } else {
                MemAffinity::Text
            }
        })
        .collect()
}

fn mem_sqlite_literal(val: &Value, aff: MemAffinity) -> String {
    match val {
        Value::Null => "NULL".to_string(),
        Value::Bool(b) => if *b { "1" } else { "0" }.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => {
            let t = s.trim();
            match aff {
                MemAffinity::Integer => {
                    if let Ok(i) = t.parse::<i64>() {
                        i.to_string()
                    } else {
                        format!("'{}'", s.replace('\'', "''"))
                    }
                }
                MemAffinity::Real => {
                    if let Ok(f) = t.parse::<f64>() {
                        if f.is_finite() {
                            f.to_string()
                        } else {
                            format!("'{}'", s.replace('\'', "''"))
                        }
                    } else {
                        format!("'{}'", s.replace('\'', "''"))
                    }
                }
                MemAffinity::Text => format!("'{}'", s.replace('\'', "''")),
            }
        }
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

fn extract_mem_sqlite_cell(row: &sqlx::sqlite::SqliteRow, idx: usize) -> Value {
    let Ok(raw_ref) = row.try_get_raw(idx) else {
        return Value::Null;
    };
    if raw_ref.is_null() {
        return Value::Null;
    }
    let type_name = raw_ref.type_info().name().to_ascii_uppercase();
    match type_name.as_str() {
        "INTEGER" | "INT" | "BIGINT" | "SMALLINT" | "TINYINT" | "BOOLEAN" => {
            if let Ok(i) = row.try_get::<i64, _>(idx) {
                return json!(i);
            }
        }
        "REAL" | "FLOAT" | "DOUBLE" | "NUMERIC" | "DECIMAL" => {
            if let Ok(f) = row.try_get::<f64, _>(idx) {
                return serde_json::Number::from_f64(f)
                    .map(Value::Number)
                    .unwrap_or_else(|| Value::String(f.to_string()));
            }
        }
        _ => {}
    }
    if let Ok(s) = row.try_get::<String, _>(idx) {
        return Value::String(s);
    }
    if let Ok(i) = row.try_get::<i64, _>(idx) {
        return json!(i);
    }
    if let Ok(f) = row.try_get::<f64, _>(idx) {
        return serde_json::Number::from_f64(f)
            .map(Value::Number)
            .unwrap_or_else(|| Value::String(f.to_string()));
    }
    if let Ok(bytes) = row.try_get::<Vec<u8>, _>(idx) {
        return Value::String(String::from_utf8_lossy(&bytes).into_owned());
    }
    Value::Null
}

pub(crate) async fn run_in_memory_sqlite_query(
    tables: &[InMemTableSpec],
    sql: &str,
    limit: usize,
) -> Result<TabularRows, String> {
    let clean_sql = validate_single_readonly_sql(sql, &DbEngineType::Sqlite)?;
    let eff_limit = limit.clamp(1, MAX_FEDERATION_OUTPUT_ROWS);

    let pool = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .acquire_timeout(Duration::from_secs(10))
        .connect("sqlite::memory:")
        .await
        .map_err(|e| format!("初始化隔离内存分析引擎失败: {e}"))?;

    for (alias, cols, rows) in tables {
        let q_tbl = format!("\"{}\"", alias.replace('"', "\"\""));
        let eff_cols: Vec<String> = if !cols.is_empty() {
            cols.clone()
        } else if let Some(first) = rows.first() {
            first.keys().cloned().collect()
        } else {
            vec!["_empty".to_string()]
        };

        let mut safe_cols = Vec::with_capacity(eff_cols.len());
        let mut used = BTreeSet::new();
        for (idx, c) in eff_cols.iter().enumerate() {
            let base = if c.trim().is_empty() {
                format!("col_{}", idx + 1)
            } else {
                c.trim().to_string()
            };
            let mut cand = base.clone();
            let mut seq = 2usize;
            while !used.insert(cand.to_ascii_lowercase()) {
                cand = format!("{base}_{seq}");
                seq += 1;
            }
            safe_cols.push(cand);
        }

        let affinities = infer_mem_affinities(&eff_cols, rows);
        let col_defs: Vec<String> = safe_cols
            .iter()
            .zip(affinities.iter())
            .map(|(c, aff)| {
                let ty = match aff {
                    MemAffinity::Integer => "INTEGER",
                    MemAffinity::Real => "REAL",
                    MemAffinity::Text => "TEXT",
                };
                format!("\"{}\" {ty}", c.replace('"', "\"\""))
            })
            .collect();
        let create_sql = format!("CREATE TABLE {q_tbl} ({});", col_defs.join(", "));
        pool.execute(create_sql.as_str())
            .await
            .map_err(|e| format!("创建内存联邦临时表 {alias} 失败: {e}"))?;

        if !rows.is_empty() {
            let col_list = safe_cols
                .iter()
                .map(|c| format!("\"{}\"", c.replace('"', "\"\"")))
                .collect::<Vec<_>>()
                .join(", ");
            let mut tx = pool
                .begin()
                .await
                .map_err(|e| format!("开启内存装载事务失败: {e}"))?;
            for chunk in rows.chunks(200) {
                let mut tuples = Vec::with_capacity(chunk.len());
                for row in chunk {
                    let vals: Vec<String> = eff_cols
                        .iter()
                        .zip(affinities.iter())
                        .map(|(orig_col, &aff)| {
                            let v = row.get(orig_col).unwrap_or(&Value::Null);
                            mem_sqlite_literal(v, aff)
                        })
                        .collect();
                    tuples.push(format!("({})", vals.join(", ")));
                }
                let ins = format!(
                    "INSERT INTO {q_tbl} ({col_list}) VALUES {};",
                    tuples.join(", ")
                );
                tx.execute(ins.as_str())
                    .await
                    .map_err(|e| format!("装载数据源 {alias} 样本数据失败: {e}"))?;
            }
            tx.commit()
                .await
                .map_err(|e| format!("提交内存装载事务失败: {e}"))?;
        }
    }

    pool.execute("PRAGMA query_only = ON;")
        .await
        .map_err(|e| format!("启用只读隔离模式失败: {e}"))?;

    let is_explain = clean_sql
        .split_whitespace()
        .next()
        .is_some_and(|w| w.eq_ignore_ascii_case("EXPLAIN"));
    let exec_sql = if is_explain {
        clean_sql
    } else {
        format!("SELECT * FROM ({clean_sql}) AS _fed_q LIMIT {eff_limit}")
    };

    let fetched = sqlx::query(&exec_sql)
        .fetch_all(&pool)
        .await
        .map_err(|e| format!("联邦查询执行失败: {e}"))?;

    let columns: Vec<String> = fetched
        .first()
        .map(|r| r.columns().iter().map(|c| c.name().to_string()).collect())
        .unwrap_or_default();

    let mut out_rows = Vec::with_capacity(fetched.len());
    for row in &fetched {
        let mut m = BTreeMap::new();
        for (i, col) in columns.iter().enumerate() {
            m.insert(col.clone(), extract_mem_sqlite_cell(row, i));
        }
        out_rows.push(m);
    }

    pool.close().await;
    Ok((columns, out_rows))
}

/// Per-source remote pushdown plan extracted from federated SQL (columns & single-source `WHERE` predicates).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FederationSourcePushdown {
    /// Specific columns needed from this source (`None` means `SELECT *` is required).
    pub columns: Option<Vec<String>>,
    /// Raw AST predicate expressions referencing ONLY this source (alias qualifiers stripped on render).
    pub predicates: Vec<String>,
}

/// Renders a single-source AST predicate expression for a remote SQL dialect after stripping
/// the local federated alias prefix (e.g. `c.country = 'CN'` -> `` `country` = 'CN' ``).
fn render_pushed_predicate_for_dialect(
    expr: &sqlparser::ast::Expr,
    source_qualifiers: &HashSet<String>,
    engine: &DbEngineType,
) -> Option<String> {
    use sqlparser::ast::{BinaryOperator, Expr, UnaryOperator, Value as SqlVal};
    match expr {
        Expr::Nested(inner) => {
            let rendered = render_pushed_predicate_for_dialect(inner, source_qualifiers, engine)?;
            Some(format!("({rendered})"))
        }
        Expr::Identifier(ident) => Some(quote_ident(&ident.value, engine)),
        Expr::CompoundIdentifier(parts) if parts.len() == 2 => {
            if source_qualifiers.contains(&parts[0].value.to_ascii_lowercase()) {
                Some(quote_ident(&parts[1].value, engine))
            } else {
                None
            }
        }
        Expr::Value(v) => match v {
            SqlVal::Number(n, _) => Some(n.clone()),
            SqlVal::SingleQuotedString(s) => Some(format!("'{}'", s.replace('\'', "''"))),
            SqlVal::Boolean(b) => Some(if *b { "TRUE" } else { "FALSE" }.to_string()),
            SqlVal::Null => Some("NULL".to_string()),
            _ => None,
        },
        Expr::UnaryOp { op, expr: inner } => {
            let r = render_pushed_predicate_for_dialect(inner, source_qualifiers, engine)?;
            match op {
                UnaryOperator::Not => Some(format!("NOT ({r})")),
                UnaryOperator::Minus => Some(format!("-{r}")),
                UnaryOperator::Plus => Some(format!("+{r}")),
                _ => None,
            }
        }
        Expr::BinaryOp { left, op, right } => {
            let op_sql = match op {
                BinaryOperator::Eq => "=",
                BinaryOperator::NotEq => "<>",
                BinaryOperator::Lt => "<",
                BinaryOperator::LtEq => "<=",
                BinaryOperator::Gt => ">",
                BinaryOperator::GtEq => ">=",
                BinaryOperator::And => "AND",
                BinaryOperator::Or => "OR",
                BinaryOperator::Plus => "+",
                BinaryOperator::Minus => "-",
                BinaryOperator::Multiply => "*",
                BinaryOperator::Divide => "/",
                _ => return None,
            };
            let l = render_pushed_predicate_for_dialect(left, source_qualifiers, engine)?;
            let r = render_pushed_predicate_for_dialect(right, source_qualifiers, engine)?;
            Some(format!("{l} {op_sql} {r}"))
        }
        Expr::IsNull(inner) => {
            let r = render_pushed_predicate_for_dialect(inner, source_qualifiers, engine)?;
            Some(format!("{r} IS NULL"))
        }
        Expr::IsNotNull(inner) => {
            let r = render_pushed_predicate_for_dialect(inner, source_qualifiers, engine)?;
            Some(format!("{r} IS NOT NULL"))
        }
        Expr::InList {
            expr: target,
            list,
            negated,
        } => {
            if list.is_empty() || list.len() > 100 {
                return None;
            }
            let t = render_pushed_predicate_for_dialect(target, source_qualifiers, engine)?;
            let mut items = Vec::with_capacity(list.len());
            for item in list {
                items.push(render_pushed_predicate_for_dialect(
                    item,
                    source_qualifiers,
                    engine,
                )?);
            }
            let kw = if *negated { "NOT IN" } else { "IN" };
            Some(format!("{t} {kw} ({})", items.join(", ")))
        }
        Expr::Between {
            expr: target,
            negated,
            low,
            high,
        } => {
            let t = render_pushed_predicate_for_dialect(target, source_qualifiers, engine)?;
            let lo = render_pushed_predicate_for_dialect(low, source_qualifiers, engine)?;
            let hi = render_pushed_predicate_for_dialect(high, source_qualifiers, engine)?;
            let kw = if *negated { "NOT BETWEEN" } else { "BETWEEN" };
            Some(format!("{t} {kw} {lo} AND {hi}"))
        }
        Expr::Like {
            negated,
            expr: target,
            pattern,
            escape_char: None,
            ..
        } => {
            let t = render_pushed_predicate_for_dialect(target, source_qualifiers, engine)?;
            let p = render_pushed_predicate_for_dialect(pattern, source_qualifiers, engine)?;
            let kw = if *negated { "NOT LIKE" } else { "LIKE" };
            Some(format!("{t} {kw} {p}"))
        }
        _ => None,
    }
}

fn collect_expr_column_refs(
    expr: &sqlparser::ast::Expr,
    alias_to_source: &HashMap<String, String>,
    sole_source: Option<&str>,
    referenced_cols: &mut HashMap<String, BTreeSet<String>>,
    ambiguous_unqualified: &mut bool,
    touched_sources: &mut HashSet<String>,
) {
    use sqlparser::ast::{Expr, FunctionArg, FunctionArgExpr, FunctionArguments, WindowType};
    match expr {
        Expr::Identifier(ident) => {
            if let Some(src) = sole_source {
                referenced_cols
                    .entry(src.to_string())
                    .or_default()
                    .insert(ident.value.clone());
                touched_sources.insert(src.to_string());
            } else {
                *ambiguous_unqualified = true;
            }
        }
        Expr::CompoundIdentifier(parts) if parts.len() == 2 => {
            let qual = parts[0].value.to_ascii_lowercase();
            if let Some(src) = alias_to_source.get(&qual) {
                referenced_cols
                    .entry(src.clone())
                    .or_default()
                    .insert(parts[1].value.clone());
                touched_sources.insert(src.clone());
            }
        }
        Expr::Nested(e)
        | Expr::UnaryOp { expr: e, .. }
        | Expr::IsNull(e)
        | Expr::IsNotNull(e)
        | Expr::IsTrue(e)
        | Expr::IsFalse(e)
        | Expr::Cast { expr: e, .. } => {
            collect_expr_column_refs(
                e,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
        }
        Expr::BinaryOp { left, right, .. } => {
            collect_expr_column_refs(
                left,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
            collect_expr_column_refs(
                right,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
        }
        Expr::Between {
            expr: e, low, high, ..
        } => {
            for sub in [e, low, high] {
                collect_expr_column_refs(
                    sub,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
        }
        Expr::InList { expr: e, list, .. } => {
            collect_expr_column_refs(
                e,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
            for item in list {
                collect_expr_column_refs(
                    item,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
        }
        Expr::Like {
            expr: e, pattern, ..
        }
        | Expr::ILike {
            expr: e, pattern, ..
        } => {
            collect_expr_column_refs(
                e,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
            collect_expr_column_refs(
                pattern,
                alias_to_source,
                sole_source,
                referenced_cols,
                ambiguous_unqualified,
                touched_sources,
            );
        }
        Expr::Case {
            operand,
            conditions,
            results,
            else_result,
        } => {
            if let Some(op) = operand {
                collect_expr_column_refs(
                    op,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
            for c in conditions.iter().chain(results.iter()) {
                collect_expr_column_refs(
                    c,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
            if let Some(el) = else_result {
                collect_expr_column_refs(
                    el,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
        }
        Expr::Function(func) => {
            if let FunctionArguments::List(ref list) = func.args {
                for arg in &list.args {
                    match arg {
                        FunctionArg::Unnamed(FunctionArgExpr::Expr(e))
                        | FunctionArg::Named {
                            arg: FunctionArgExpr::Expr(e),
                            ..
                        } => {
                            collect_expr_column_refs(
                                e,
                                alias_to_source,
                                sole_source,
                                referenced_cols,
                                ambiguous_unqualified,
                                touched_sources,
                            );
                        }
                        _ => {}
                    }
                }
            }
            if let Some(ref f) = func.filter {
                collect_expr_column_refs(
                    f,
                    alias_to_source,
                    sole_source,
                    referenced_cols,
                    ambiguous_unqualified,
                    touched_sources,
                );
            }
            if let Some(WindowType::WindowSpec(ref spec)) = func.over {
                for p in &spec.partition_by {
                    collect_expr_column_refs(
                        p,
                        alias_to_source,
                        sole_source,
                        referenced_cols,
                        ambiguous_unqualified,
                        touched_sources,
                    );
                }
                for ob in &spec.order_by {
                    collect_expr_column_refs(
                        &ob.expr,
                        alias_to_source,
                        sole_source,
                        referenced_cols,
                        ambiguous_unqualified,
                        touched_sources,
                    );
                }
            }
        }
        _ => {}
    }
}

fn split_and_conjuncts<'a>(expr: &'a sqlparser::ast::Expr, out: &mut Vec<&'a sqlparser::ast::Expr>) {
    use sqlparser::ast::{BinaryOperator, Expr};
    match expr {
        Expr::Nested(inner) => split_and_conjuncts(inner, out),
        Expr::BinaryOp {
            left,
            op: BinaryOperator::And,
            right,
        } => {
            split_and_conjuncts(left, out);
            split_and_conjuncts(right, out);
        }
        other => out.push(other),
    }
}

/// Analyzes federated SQL (including `WITH` CTEs, `UNION / UNION ALL`, and Window functions)
/// to derive safe per-source column projection & single-source `WHERE` predicate pushdown plans.
pub fn extract_federation_pushdown_plan(
    federated_sql: &str,
    source_aliases: &[String],
    source_engines: &HashMap<String, DbEngineType>,
) -> HashMap<String, FederationSourcePushdown> {
    use sqlparser::ast::{
        GroupByExpr, JoinConstraint, JoinOperator, Query, SelectItem, SetExpr, Statement,
        TableFactor,
    };
    use sqlparser::dialect::SQLiteDialect;
    use sqlparser::parser::Parser;

    let mut plan: HashMap<String, FederationSourcePushdown> = HashMap::new();
    let known_sources: HashMap<String, String> = source_aliases
        .iter()
        .map(|a| (a.to_ascii_lowercase(), a.clone()))
        .collect();
    if known_sources.is_empty() {
        return plan;
    }

    let Ok(stmts) = Parser::parse_sql(&SQLiteDialect {}, federated_sql) else {
        return plan;
    };
    let Some(Statement::Query(root_query)) = stmts.first() else {
        return plan;
    };

    let mut wildcard_sources: HashSet<String> = HashSet::new();
    let mut referenced_cols: HashMap<String, BTreeSet<String>> = HashMap::new();
    let mut predicates_by_source: HashMap<String, Vec<String>> = HashMap::new();
    let mut source_occurrence_count: HashMap<String, usize> = HashMap::new();

    #[allow(clippy::too_many_arguments)]
    fn visit_query(
        q: &Query,
        known_sources: &HashMap<String, String>,
        source_engines: &HashMap<String, DbEngineType>,
        wildcard_sources: &mut HashSet<String>,
        referenced_cols: &mut HashMap<String, BTreeSet<String>>,
        predicates_by_source: &mut HashMap<String, Vec<String>>,
        source_occurrence_count: &mut HashMap<String, usize>,
        inside_union_or_subquery: bool,
    ) {
        if let Some(ref with) = q.with {
            for cte in &with.cte_tables {
                visit_query(
                    &cte.query,
                    known_sources,
                    source_engines,
                    wildcard_sources,
                    referenced_cols,
                    predicates_by_source,
                    source_occurrence_count,
                    true,
                );
            }
        }
        visit_set_expr(
            &q.body,
            known_sources,
            source_engines,
            wildcard_sources,
            referenced_cols,
            predicates_by_source,
            source_occurrence_count,
            inside_union_or_subquery,
            q.order_by.as_ref().map(|o| o.exprs.as_slice()),
        );
    }

    #[allow(clippy::too_many_arguments)]
    fn visit_set_expr(
        body: &SetExpr,
        known_sources: &HashMap<String, String>,
        source_engines: &HashMap<String, DbEngineType>,
        wildcard_sources: &mut HashSet<String>,
        referenced_cols: &mut HashMap<String, BTreeSet<String>>,
        predicates_by_source: &mut HashMap<String, Vec<String>>,
        source_occurrence_count: &mut HashMap<String, usize>,
        inside_union_or_subquery: bool,
        outer_order_by: Option<&[sqlparser::ast::OrderByExpr]>,
    ) {
        match body {
            SetExpr::Query(inner) => {
                visit_query(
                    inner,
                    known_sources,
                    source_engines,
                    wildcard_sources,
                    referenced_cols,
                    predicates_by_source,
                    source_occurrence_count,
                    inside_union_or_subquery,
                );
            }
            SetExpr::SetOperation { left, right, .. } => {
                visit_set_expr(
                    left,
                    known_sources,
                    source_engines,
                    wildcard_sources,
                    referenced_cols,
                    predicates_by_source,
                    source_occurrence_count,
                    true,
                    None,
                );
                visit_set_expr(
                    right,
                    known_sources,
                    source_engines,
                    wildcard_sources,
                    referenced_cols,
                    predicates_by_source,
                    source_occurrence_count,
                    true,
                    None,
                );
            }
            SetExpr::Select(sel) => {
                let mut alias_to_source: HashMap<String, String> = HashMap::new();
                let mut source_to_quals: HashMap<String, HashSet<String>> = HashMap::new();
                let mut outer_nullable_sources: HashSet<String> = HashSet::new();
                let mut local_sources: Vec<String> = Vec::new();
                let register_factor = |factor: &TableFactor,
                                           a2s: &mut HashMap<String, String>,
                                           s2q: &mut HashMap<String, HashSet<String>>,
                                           ls: &mut Vec<String>,
                                           occ: &mut HashMap<String, usize>|
                 -> Option<String> {
                    match factor {
                        TableFactor::Table { name, alias, .. } => {
                            let tbl = name.0.last().map(|i| i.value.to_ascii_lowercase())?;
                            if let Some(canonical_src) = known_sources.get(&tbl) {
                                let src_low = canonical_src.to_ascii_lowercase();
                                *occ.entry(src_low.clone()).or_insert(0) += 1;
                                a2s.insert(src_low.clone(), src_low.clone());
                                s2q.entry(src_low.clone())
                                    .or_default()
                                    .insert(src_low.clone());
                                if let Some(al) = alias {
                                    let al_low = al.name.value.to_ascii_lowercase();
                                    a2s.insert(al_low.clone(), src_low.clone());
                                    s2q.entry(src_low.clone()).or_default().insert(al_low);
                                }
                                if !ls.contains(&src_low) {
                                    ls.push(src_low.clone());
                                }
                                Some(src_low)
                            } else {
                                None
                            }
                        }
                        _ => None,
                    }
                };

                for twj in &sel.from {
                    let left_src = register_factor(
                        &twj.relation,
                        &mut alias_to_source,
                        &mut source_to_quals,
                        &mut local_sources,
                        source_occurrence_count,
                    );
                    if let TableFactor::Derived { subquery, .. } = &twj.relation {
                        visit_query(
                            subquery,
                            known_sources,
                            source_engines,
                            wildcard_sources,
                            referenced_cols,
                            predicates_by_source,
                            source_occurrence_count,
                            true,
                        );
                    }
                    for j in &twj.joins {
                        let right_src = register_factor(
                            &j.relation,
                            &mut alias_to_source,
                            &mut source_to_quals,
                            &mut local_sources,
                            source_occurrence_count,
                        );
                        if let TableFactor::Derived { subquery, .. } = &j.relation {
                            visit_query(
                                subquery,
                                known_sources,
                                source_engines,
                                wildcard_sources,
                                referenced_cols,
                                predicates_by_source,
                                source_occurrence_count,
                                true,
                            );
                        }
                        match &j.join_operator {
                            JoinOperator::LeftOuter(_) => {
                                if let Some(rs) = right_src {
                                    outer_nullable_sources.insert(rs);
                                }
                            }
                            JoinOperator::RightOuter(_) => {
                                if let Some(ref ls) = left_src {
                                    outer_nullable_sources.insert(ls.clone());
                                }
                            }
                            JoinOperator::FullOuter(_) => {
                                if let Some(ref ls) = left_src {
                                    outer_nullable_sources.insert(ls.clone());
                                }
                                if let Some(rs) = right_src {
                                    outer_nullable_sources.insert(rs);
                                }
                            }
                            _ => {}
                        }
                    }
                }

                let sole_source = if local_sources.len() == 1 && sel.from.len() == 1 && sel.from[0].joins.is_empty() {
                    Some(local_sources[0].as_str())
                } else {
                    None
                };

                let mut ambiguous = false;
                let mut dummy_touched = HashSet::new();

                for item in &sel.projection {
                    match item {
                        SelectItem::Wildcard(_) => {
                            for s in &local_sources {
                                wildcard_sources.insert(s.clone());
                            }
                        }
                        SelectItem::QualifiedWildcard(obj, _) => {
                            if let Some(qname) = obj.0.last() {
                                if let Some(src) =
                                    alias_to_source.get(&qname.value.to_ascii_lowercase())
                                {
                                    wildcard_sources.insert(src.clone());
                                }
                            }
                        }
                        SelectItem::UnnamedExpr(e) | SelectItem::ExprWithAlias { expr: e, .. } => {
                            collect_expr_column_refs(
                                e,
                                &alias_to_source,
                                sole_source,
                                referenced_cols,
                                &mut ambiguous,
                                &mut dummy_touched,
                            );
                        }
                    }
                }

                for twj in &sel.from {
                    for j in &twj.joins {
                        let constraint = match &j.join_operator {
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
                        if let Some(JoinConstraint::On(on_expr)) = constraint {
                            collect_expr_column_refs(
                                on_expr,
                                &alias_to_source,
                                sole_source,
                                referenced_cols,
                                &mut ambiguous,
                                &mut dummy_touched,
                            );
                        }
                    }
                }

                if let Some(ref wh) = sel.selection {
                    collect_expr_column_refs(
                        wh,
                        &alias_to_source,
                        sole_source,
                        referenced_cols,
                        &mut ambiguous,
                        &mut dummy_touched,
                    );

                    // Push down safe single-source WHERE conjuncts only at non-UNION top-level SELECT
                    // (or when a source appears in a single CTE/branch, checked after full traversal).
                    if !inside_union_or_subquery {
                        let mut conjuncts = Vec::new();
                        split_and_conjuncts(wh, &mut conjuncts);
                        for conj in conjuncts {
                            let mut c_touched = HashSet::new();
                            let mut c_ambig = false;
                            let mut c_cols = HashMap::new();
                            collect_expr_column_refs(
                                conj,
                                &alias_to_source,
                                sole_source,
                                &mut c_cols,
                                &mut c_ambig,
                                &mut c_touched,
                            );
                            if !c_ambig && c_touched.len() == 1 {
                                let target_src = c_touched.into_iter().next().unwrap();
                                if !outer_nullable_sources.contains(&target_src) {
                                    let quals = source_to_quals
                                        .get(&target_src)
                                        .cloned()
                                        .unwrap_or_default();
                                    let eng = source_engines
                                        .get(&target_src)
                                        .cloned()
                                        .unwrap_or(DbEngineType::Sqlite);
                                    if let Some(sql_pred) =
                                        render_pushed_predicate_for_dialect(conj, &quals, &eng)
                                    {
                                        predicates_by_source
                                            .entry(target_src)
                                            .or_default()
                                            .push(sql_pred);
                                    }
                                }
                            }
                        }
                    }
                }

                if let GroupByExpr::Expressions(ref gexprs, _) = sel.group_by {
                    for ge in gexprs {
                        collect_expr_column_refs(
                            ge,
                            &alias_to_source,
                            sole_source,
                            referenced_cols,
                            &mut ambiguous,
                            &mut dummy_touched,
                        );
                    }
                }
                if let Some(ref hav) = sel.having {
                    collect_expr_column_refs(
                        hav,
                        &alias_to_source,
                        sole_source,
                        referenced_cols,
                        &mut ambiguous,
                        &mut dummy_touched,
                    );
                }
                if let Some(ob_list) = outer_order_by {
                    for ob in ob_list {
                        collect_expr_column_refs(
                            &ob.expr,
                            &alias_to_source,
                            sole_source,
                            referenced_cols,
                            &mut ambiguous,
                            &mut dummy_touched,
                        );
                    }
                }

                if ambiguous {
                    for s in &local_sources {
                        wildcard_sources.insert(s.clone());
                    }
                }
            }
            _ => {}
        }
    }

    visit_query(
        root_query,
        &known_sources,
        source_engines,
        &mut wildcard_sources,
        &mut referenced_cols,
        &mut predicates_by_source,
        &mut source_occurrence_count,
        false,
    );

    for src_low in known_sources.keys() {
        let cols = if wildcard_sources.contains(src_low) {
            None
        } else {
            referenced_cols
                .get(src_low)
                .filter(|s| !s.is_empty())
                .map(|s| s.iter().cloned().collect::<Vec<_>>())
        };
        // Only apply remote WHERE pushdown when this source is referenced once at the outer level
        // (avoids filtering out rows needed by a second UNION/CTE self-reference!).
        let preds = if source_occurrence_count.get(src_low).copied().unwrap_or(0) == 1 {
            predicates_by_source.remove(src_low).unwrap_or_default()
        } else {
            Vec::new()
        };
        if cols.is_some() || !preds.is_empty() {
            plan.insert(
                src_low.clone(),
                FederationSourcePushdown {
                    columns: cols,
                    predicates: preds,
                },
            );
        }
    }

    plan
}

pub async fn execute_cross_instance_federated_sql(
    state: &AppState,
    sources: Vec<FederationSourceSpecDto>,
    federated_sql: String,
    limit: usize,
) -> Result<FederatedQueryOutputDto, String> {
    let started = Instant::now();
    if sources.len() < MIN_FEDERATION_SOURCES || sources.len() > MAX_FEDERATION_SOURCES {
        return Err(format!(
            "跨实例联邦查询需要配置 {MIN_FEDERATION_SOURCES}~{MAX_FEDERATION_SOURCES} 个数据源（当前: {}）",
            sources.len()
        ));
    }

    // Validate federated SQL up front (strictly single read-only SQL: SELECT / WITH CTE / UNION / Window)
    let _ = validate_single_readonly_sql(&federated_sql, &DbEngineType::Sqlite)?;

    // Validate all aliases are unique valid SQL identifiers
    let mut validated_sources = Vec::with_capacity(sources.len());
    let mut seen_aliases = HashSet::new();
    let mut alias_list = Vec::with_capacity(sources.len());
    let mut engine_map: HashMap<String, DbEngineType> = HashMap::new();
    for src in sources {
        let alias = validate_federation_alias(&src.alias)?;
        let low = alias.to_ascii_lowercase();
        if !seen_aliases.insert(low.clone()) {
            return Err(format!("存在重复的数据源别名: {alias}"));
        }
        if src.table_or_sql.trim().is_empty() {
            return Err(format!("数据源 {alias} 未指定表名或子查询 SQL"));
        }
        if let Ok(prof) = state.get_profile_pub(&src.profile_id) {
            engine_map.insert(low, prof.db_type);
        }
        alias_list.push(alias.clone());
        validated_sources.push((alias, src));
    }

    // Extract single-source WHERE predicate & column pushdown plan before hitting remote DBs
    let pushdown_plan = extract_federation_pushdown_plan(&federated_sql, &alias_list, &engine_map);

    // Fetch all sources in parallel with strict per-source row ceiling (<= 3000)
    let mut join_set: JoinSet<Result<(FetchedSourceEntry, bool), String>> = JoinSet::new();

    for (idx, (alias, src)) in validated_sources.into_iter().enumerate() {
        let st = state.clone();
        let src_pushdown = pushdown_plan.get(&alias.to_ascii_lowercase()).cloned();
        join_set.spawn(async move {
            let (profile, backend) = st
                .resolve_backend_pub(&src.profile_id, None)
                .await
                .map_err(|e| format!("数据源 {alias} 连接失败: {}", st.redactor.redact_text(&e)))?;
            let per_limit = src
                .limit
                .unwrap_or(MAX_FEDERATION_ROWS_PER_SOURCE)
                .clamp(1, MAX_FEDERATION_ROWS_PER_SOURCE);

            let raw_target = src.table_or_sql.trim();
            let first_kw = raw_target
                .split_whitespace()
                .next()
                .unwrap_or("")
                .to_ascii_uppercase();
            let db_opt = if src.db_name.trim().is_empty() {
                None
            } else {
                Some(src.db_name.as_str())
            };

            if matches!(first_kw.as_str(), "SELECT" | "WITH") {
                let fetch_sql = validate_single_readonly_sql(raw_target, &profile.db_type)
                    .map_err(|e| format!("数据源 {alias} 子查询被拦截: {e}"))?;
                let (cols, rows) =
                    run_collect_rows_capped(&backend, db_opt, &fetch_sql, per_limit, 30)
                        .await
                        .map_err(|e| {
                            format!(
                                "拉取数据源 {alias} 失败: {}",
                                st.redactor.redact_text(&e)
                            )
                        })?;
                return Ok(((idx, alias, cols, rows), false));
            }

            let whitelist: Option<Vec<String>> = backend
                .list_tables(&src.db_name)
                .await
                .ok()
                .filter(|v| !v.is_empty())
                .map(|v| v.into_iter().map(|t| t.name).collect());

            let fallback_sql = build_limited_table_select(
                &profile.db_type,
                &src.db_name,
                raw_target,
                per_limit,
                whitelist.as_deref(),
            )
            .map_err(|e| format!("数据源 {alias} 表名校验失败: {e}"))?;

            // Try pushed-down remote column projection & WHERE filter first; gracefully fall back
            // to unpushed SELECT * if the remote engine rejects a pushed expression.
            if let Some(ref pd) = src_pushdown {
                let table_col_names: Option<Vec<String>> = backend
                    .list_columns(&src.db_name, raw_target)
                    .await
                    .ok()
                    .filter(|c| !c.is_empty())
                    .map(|c| c.into_iter().map(|m| m.name).collect());

                let validated_cols: Option<Vec<String>> = pd.columns.as_ref().and_then(|req_cols| {
                    let existing = table_col_names.as_ref()?;
                    let mut mapped = Vec::with_capacity(req_cols.len());
                    for rc in req_cols {
                        let real_name = existing.iter().find(|e| e.eq_ignore_ascii_case(rc))?;
                        mapped.push(real_name.clone());
                    }
                    if mapped.is_empty() { None } else { Some(mapped) }
                });
                let where_expr = if pd.predicates.is_empty() {
                    None
                } else {
                    Some(pd.predicates.join(" AND "))
                };

                if validated_cols.is_some() || where_expr.is_some() {
                    if let Ok(pushed_sql) = build_pushed_table_select(
                        &profile.db_type,
                        &src.db_name,
                        raw_target,
                        per_limit,
                        whitelist.as_deref(),
                        validated_cols.as_deref(),
                        where_expr.as_deref(),
                    ) {
                        if let Ok((cols, rows)) =
                            run_collect_rows_capped(&backend, db_opt, &pushed_sql, per_limit, 30)
                                .await
                        {
                            return Ok(((idx, alias, cols, rows), true));
                        }
                    }
                }
            }

            let (cols, rows) =
                run_collect_rows_capped(&backend, db_opt, &fallback_sql, per_limit, 30)
                    .await
                    .map_err(|e| {
                        format!(
                            "拉取数据源 {alias} 失败: {}",
                            st.redactor.redact_text(&e)
                        )
                    })?;
            Ok(((idx, alias, cols, rows), false))
        });
    }

    let mut collected = Vec::new();
    let mut pushed_source_count = 0usize;
    while let Some(res) = join_set.join_next().await {
        let (item, did_pushdown) = res.map_err(|e| format!("联邦并行拉取任务异常: {e}"))??;
        if did_pushdown {
            pushed_source_count += 1;
        }
        collected.push(item);
    }
    collected.sort_by_key(|(idx, _, _, _)| *idx);

    let mut source_row_counts = BTreeMap::new();
    let mut mem_tables = Vec::with_capacity(collected.len());
    for (_, alias, cols, rows) in collected {
        source_row_counts.insert(alias.clone(), rows.len());
        mem_tables.push((alias, cols, rows));
    }

    let eff_limit = if limit == 0 {
        1_000
    } else {
        limit.clamp(1, MAX_FEDERATION_OUTPUT_ROWS)
    };
    let (columns, rows) = run_in_memory_sqlite_query(&mem_tables, &federated_sql, eff_limit)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let duration_ms = started.elapsed().as_millis() as u64;
    let total_loaded: usize = source_row_counts.values().sum();
    let pushdown_note = if pushed_source_count > 0 {
        format!("（已对 {pushed_source_count} 个数据源执行远端谓词/列裁剪下推）")
    } else {
        String::new()
    };
    let summary = format!(
        "跨实例联邦查询完成：并行汇聚 {} 个数据源共 {} 行样本{}，隔离内存关联返回 {} 行（耗时 {}ms）",
        source_row_counts.len(),
        total_loaded,
        pushdown_note,
        rows.len(),
        duration_ms
    );

    Ok(FederatedQueryOutputDto {
        columns,
        rows,
        source_row_counts,
        duration_ms,
        summary,
    })
}

// ============================================================================
// Engine 4: Cross-Dialect SQL Migration Assessment & Rewriter
// ============================================================================

fn normalize_dialect_key(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "pg" | "pgsql" | "postgres" | "postgresql" | "opengauss" | "kingbase" => {
            "postgresql".to_string()
        }
        "mysql" | "mariadb" => "mysql".to_string(),
        "tidb" => "tidb".to_string(),
        "oceanbase" | "ob" => "oceanbase".to_string(),
        "oracle" | "ora" => "oracle".to_string(),
        "dm" | "dameng" => "dameng".to_string(),
        "mssql" | "sqlserver" | "sql_server" | "tsql" => "sqlserver".to_string(),
        "sqlite" => "sqlite".to_string(),
        other => other.to_string(),
    }
}

fn is_mysql_like(d: &str) -> bool {
    matches!(d, "mysql" | "tidb" | "oceanbase")
}

fn is_oracle_like(d: &str) -> bool {
    matches!(d, "oracle" | "dameng")
}

fn is_word_boundary(bytes: &[u8], start: usize, end: usize) -> bool {
    let before = if start == 0 {
        true
    } else {
        let b = bytes[start - 1];
        !(b.is_ascii_alphanumeric() || b == b'_')
    };
    let after = if end >= bytes.len() {
        true
    } else {
        let b = bytes[end];
        !(b.is_ascii_alphanumeric() || b == b'_')
    };
    before && after
}

/// Case-insensitive whole-word replacement outside single-quoted string literals.
fn replace_keyword_outside_strings(line: &str, needle: &str, replacement: &str) -> (String, bool) {
    let mut out = String::with_capacity(line.len() + 16);
    let bytes = line.as_bytes();
    let needle_len = needle.len();
    let mut i = 0usize;
    let mut in_single = false;
    let mut changed = false;

    while i < bytes.len() {
        let b = bytes[i];
        if b == b'\'' {
            in_single = !in_single;
            out.push('\'');
            i += 1;
            continue;
        }
        if !in_single
            && i + needle_len <= bytes.len()
            && line.is_char_boundary(i)
            && line.is_char_boundary(i + needle_len)
            && line[i..i + needle_len].eq_ignore_ascii_case(needle)
            && is_word_boundary(bytes, i, i + needle_len)
        {
            out.push_str(replacement);
            changed = true;
            i += needle_len;
            continue;
        }
        let ch = line[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    (out, changed)
}

/// Case-insensitive function-call prefix replacement (`NVL(` -> `COALESCE(`) outside strings.
fn replace_func_outside_strings(line: &str, func_name: &str, replacement: &str) -> (String, bool) {
    let mut out = String::with_capacity(line.len() + 16);
    let bytes = line.as_bytes();
    let flen = func_name.len();
    let mut i = 0usize;
    let mut in_single = false;
    let mut changed = false;

    while i < bytes.len() {
        let b = bytes[i];
        if b == b'\'' {
            in_single = !in_single;
            out.push('\'');
            i += 1;
            continue;
        }
        if !in_single
            && i + flen < bytes.len()
            && line.is_char_boundary(i)
            && line.is_char_boundary(i + flen)
            && line[i..i + flen].eq_ignore_ascii_case(func_name)
            && is_word_boundary(bytes, i, i + flen)
        {
            let mut j = i + flen;
            while j < bytes.len() && bytes[j].is_ascii_whitespace() {
                j += 1;
            }
            if j < bytes.len() && bytes[j] == b'(' {
                out.push_str(replacement);
                out.push('(');
                changed = true;
                i = j + 1;
                continue;
            }
        }
        let ch = line[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    (out, changed)
}

/// Replaces backtick-quoted identifiers outside single-quoted string literals.
fn rewrite_backticks_outside_strings(line: &str, open_q: char, close_q: char) -> (String, bool) {
    let mut out = String::with_capacity(line.len());
    let mut in_single = false;
    let mut in_backtick = false;
    let mut changed = false;

    for ch in line.chars() {
        if ch == '\'' && !in_backtick {
            in_single = !in_single;
            out.push(ch);
        } else if ch == '`' && !in_single {
            in_backtick = !in_backtick;
            out.push(if in_backtick { open_q } else { close_q });
            changed = true;
        } else {
            out.push(ch);
        }
    }
    (out, changed)
}

fn contains_ci_outside_strings(line: &str, needle: &str) -> bool {
    let bytes = line.as_bytes();
    let nlen = needle.len();
    let mut i = 0usize;
    let mut in_single = false;
    while i < bytes.len() {
        if bytes[i] == b'\'' {
            in_single = !in_single;
            i += 1;
            continue;
        }
        if !in_single
            && i + nlen <= bytes.len()
            && line.is_char_boundary(i)
            && line.is_char_boundary(i + nlen)
            && line[i..i + nlen].eq_ignore_ascii_case(needle)
        {
            return true;
        }
        i += 1;
    }
    false
}

fn strip_mysql_table_options_line(line: &str) -> (String, bool) {
    let upper = line.to_ascii_uppercase();
    if !(upper.contains("ENGINE=")
        || upper.contains("ENGINE =")
        || upper.contains("DEFAULT CHARSET")
        || upper.contains("CHARACTER SET")
        || upper.contains("COLLATE="))
    {
        return (line.to_string(), false);
    }
    if let Some(close_paren) = line.find(')') {
        let head = &line[..=close_paren];
        let tail = line[close_paren + 1..].trim();
        let has_semi = tail.ends_with(';');
        let rewritten = if has_semi {
            format!("{head};")
        } else {
            head.to_string()
        };
        return (rewritten, true);
    }
    (line.to_string(), false)
}

/// Pure multi-dialect SQL & DDL migration compatibility scanner and best-effort automatic rewriter.
pub fn assess_sql_migration_compatibility_pure(
    source_dialect: &str,
    target_dialect: &str,
    sql_or_ddl_batch: &str,
) -> MigrationAssessmentReportDto {
    let src = normalize_dialect_key(source_dialect);
    let tgt = normalize_dialect_key(target_dialect);

    let src_engine = DbEngineType::from_str_loose(&src);
    let stmts = split_sql_statements_for_dialect(sql_or_ddl_batch, &src_engine);
    let total_statements = stmts
        .iter()
        .filter(|s| {
            let t = s.trim();
            !t.is_empty() && !t.starts_with("--")
        })
        .count()
        .max(usize::from(!sql_or_ddl_batch.trim().is_empty()));

    let mut issues: Vec<MigrationIssueItemDto> = Vec::new();
    let mut rewritten_lines: Vec<String> = Vec::new();

    for (idx, raw_line) in sql_or_ddl_batch.lines().enumerate() {
        let line_no = idx + 1;
        let mut line = raw_line.to_string();
        let trimmed = raw_line.trim();
        if trimmed.starts_with("--") {
            rewritten_lines.push(line);
            continue;
        }

        // ---- Oracle / Dameng constructs ----
        if !is_oracle_like(&tgt) {
            let (l, hit) = replace_keyword_outside_strings(&line, "VARCHAR2", "VARCHAR");
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "data_type".to_string(),
                    construct: "VARCHAR2".to_string(),
                    line: line_no,
                    message: format!("目标方言 {tgt} 不使用 VARCHAR2 类型"),
                    suggestion: "已自动改写为标准 VARCHAR".to_string(),
                });
            }
            let (l, hit) = replace_keyword_outside_strings(&line, "NVARCHAR2", "VARCHAR");
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "data_type".to_string(),
                    construct: "NVARCHAR2".to_string(),
                    line: line_no,
                    message: format!("目标方言 {tgt} 不使用 NVARCHAR2 类型"),
                    suggestion: "已自动改写为 VARCHAR".to_string(),
                });
            }
            let num_target = if tgt == "postgresql" {
                "NUMERIC"
            } else {
                "DECIMAL"
            };
            let (l, hit) = replace_keyword_outside_strings(&line, "NUMBER", num_target);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "data_type".to_string(),
                    construct: "NUMBER".to_string(),
                    line: line_no,
                    message: format!("Oracle/达梦 NUMBER 类型在 {tgt} 中需映射为 {num_target} 或 BIGINT"),
                    suggestion: format!("已自动改写为 {num_target}，整数主键列可进一步调整为 BIGINT"),
                });
            }
            let clob_target = match tgt.as_str() {
                "postgresql" | "sqlite" => "TEXT",
                "sqlserver" => "NVARCHAR(MAX)",
                _ => "LONGTEXT",
            };
            let (l, hit) = replace_keyword_outside_strings(&line, "CLOB", clob_target);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "data_type".to_string(),
                    construct: "CLOB".to_string(),
                    line: line_no,
                    message: format!("大文本类型 CLOB 已映射为 {tgt} 对应的 {clob_target}"),
                    suggestion: format!("确认字段编码与长度满足 {clob_target} 约束"),
                });
            }
            if tgt == "postgresql" {
                let (l, hit) = replace_keyword_outside_strings(&line, "BLOB", "BYTEA");
                if hit {
                    line = l;
                    issues.push(MigrationIssueItemDto {
                        severity: "info".to_string(),
                        category: "data_type".to_string(),
                        construct: "BLOB".to_string(),
                        line: line_no,
                        message: "PostgreSQL 使用 BYTEA 存储二进制对象".to_string(),
                        suggestion: "已自动改写为 BYTEA".to_string(),
                    });
                }
            }

            let nvl_target = if tgt == "sqlserver" {
                "ISNULL"
            } else {
                "COALESCE"
            };
            let (l, hit) = replace_func_outside_strings(&line, "NVL", nvl_target);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "function".to_string(),
                    construct: "NVL()".to_string(),
                    line: line_no,
                    message: format!("空值函数 NVL() 在 {tgt} 中不兼容"),
                    suggestion: format!("已自动改写为标准 {nvl_target}()"),
                });
            }

            let sysdate_target = if is_mysql_like(&tgt) {
                "NOW()"
            } else if tgt == "sqlserver" {
                "GETDATE()"
            } else {
                "CURRENT_TIMESTAMP"
            };
            let (l, hit) = replace_keyword_outside_strings(&line, "SYSDATE", sysdate_target);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "function".to_string(),
                    construct: "SYSDATE".to_string(),
                    line: line_no,
                    message: format!("SYSDATE 在 {tgt} 中无内置等价伪列"),
                    suggestion: format!("已自动改写为 {sysdate_target}"),
                });
            }

            if contains_ci_outside_strings(&line, "DECODE(") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "function".to_string(),
                    construct: "DECODE()".to_string(),
                    line: line_no,
                    message: format!("Oracle 条件函数 DECODE() 在 {tgt} 中不受原生支持"),
                    suggestion: "请改写为 ANSI 标准 CASE WHEN expr = val THEN res ELSE default END".to_string(),
                });
            }

            if contains_ci_outside_strings(&line, "ROWNUM") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "pagination".to_string(),
                    construct: "ROWNUM".to_string(),
                    line: line_no,
                    message: format!("伪列 ROWNUM 分页写法在 {tgt} 中不可用"),
                    suggestion: if tgt == "sqlserver" {
                        "建议改写为 SELECT TOP N 或 ORDER BY ... OFFSET ... FETCH NEXT".to_string()
                    } else {
                        "建议改写为标准 LIMIT / OFFSET 或窗口函数 ROW_NUMBER() OVER()".to_string()
                    },
                });
            }

            if contains_ci_outside_strings(&line, "CONNECT BY")
                || contains_ci_outside_strings(&line, "START WITH")
            {
                issues.push(MigrationIssueItemDto {
                    severity: "error".to_string(),
                    category: "syntax".to_string(),
                    construct: "CONNECT BY".to_string(),
                    line: line_no,
                    message: format!("层次递归语法 CONNECT BY / START WITH 在 {tgt} 中无法直接执行"),
                    suggestion: "请重构为标准递归公用表表达式 WITH RECURSIVE (...)".to_string(),
                });
            }

            if contains_ci_outside_strings(&line, "(+)") {
                issues.push(MigrationIssueItemDto {
                    severity: "error".to_string(),
                    category: "syntax".to_string(),
                    construct: "(+) 外连接".to_string(),
                    line: line_no,
                    message: format!("Oracle 旧式外连接运算符 (+) 不被 {tgt} 支持"),
                    suggestion: "请改写为标准 ANSI LEFT JOIN / RIGHT JOIN".to_string(),
                });
            }

            if contains_ci_outside_strings(&line, ".NEXTVAL") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "sequence".to_string(),
                    construct: "SEQ.NEXTVAL".to_string(),
                    line: line_no,
                    message: format!("序列调用写法 .NEXTVAL 在 {tgt} 中语法不同"),
                    suggestion: if tgt == "postgresql" {
                        "PostgreSQL 请使用 nextval('seq_name') 或 IDENTITY 列".to_string()
                    } else {
                        "MySQL/TiDB 建议使用 AUTO_INCREMENT 自增列或分布式号段".to_string()
                    },
                });
            }

            if (tgt == "postgresql" || tgt == "sqlserver" || tgt == "sqlite")
                && contains_ci_outside_strings(&line, "FROM DUAL")
            {
                let (l, hit) = replace_keyword_outside_strings(&line, "FROM DUAL", "");
                if hit {
                    line = l.trim_end().to_string();
                    issues.push(MigrationIssueItemDto {
                        severity: "info".to_string(),
                        category: "syntax".to_string(),
                        construct: "FROM DUAL".to_string(),
                        line: line_no,
                        message: format!("{tgt} 无需虚表 FROM DUAL"),
                        suggestion: "已自动移除 FROM DUAL".to_string(),
                    });
                }
            }
        }

        // ---- MySQL / TiDB constructs when targeting non-MySQL ----
        if !is_mysql_like(&tgt) {
            let (open_q, close_q) = if tgt == "sqlserver" {
                ('[', ']')
            } else {
                ('"', '"')
            };
            let (l, hit) = rewrite_backticks_outside_strings(&line, open_q, close_q);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "identifier".to_string(),
                    construct: "反引号标识符 (`)".to_string(),
                    line: line_no,
                    message: format!("目标方言 {tgt} 不支持 MySQL 反引号标识符"),
                    suggestion: format!("已自动转换为 {open_q}ident{close_q}"),
                });
            }

            let auto_inc_target = if tgt == "sqlserver" {
                "IDENTITY(1,1)"
            } else if tgt == "sqlite" {
                "AUTOINCREMENT"
            } else {
                "GENERATED BY DEFAULT AS IDENTITY"
            };
            let (l, hit) = replace_keyword_outside_strings(&line, "AUTO_INCREMENT", auto_inc_target);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "syntax".to_string(),
                    construct: "AUTO_INCREMENT".to_string(),
                    line: line_no,
                    message: format!("AUTO_INCREMENT 为 MySQL 专属自增属性，{tgt} 语法不同"),
                    suggestion: format!("已自动改写为 {auto_inc_target}"),
                });
            }

            let (l, hit) = replace_func_outside_strings(
                &line,
                "IFNULL",
                if tgt == "sqlserver" {
                    "ISNULL"
                } else {
                    "COALESCE"
                },
            );
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "function".to_string(),
                    construct: "IFNULL()".to_string(),
                    line: line_no,
                    message: format!("IFNULL() 在 {tgt} 中不可用"),
                    suggestion: "已自动改写为标准空值函数".to_string(),
                });
            }

            let (l, hit) = replace_keyword_outside_strings(&line, "UNSIGNED", "");
            if hit {
                line = l.replace("  ", " ");
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "data_type".to_string(),
                    construct: "UNSIGNED".to_string(),
                    line: line_no,
                    message: format!("{tgt} 不支持无符号整数修饰符 UNSIGNED"),
                    suggestion: "已移除 UNSIGNED，必要时请提升整数位宽并补充 CHECK (col >= 0)".to_string(),
                });
            }

            if tgt == "postgresql" || is_oracle_like(&tgt) {
                let (l, hit) = replace_keyword_outside_strings(&line, "DATETIME", "TIMESTAMP");
                if hit {
                    line = l;
                    issues.push(MigrationIssueItemDto {
                        severity: "info".to_string(),
                        category: "data_type".to_string(),
                        construct: "DATETIME".to_string(),
                        line: line_no,
                        message: format!("{tgt} 使用 TIMESTAMP 替代 DATETIME"),
                        suggestion: "已自动改写为 TIMESTAMP".to_string(),
                    });
                }
            }

            if contains_ci_outside_strings(&line, "ON DUPLICATE KEY UPDATE") {
                issues.push(MigrationIssueItemDto {
                    severity: "error".to_string(),
                    category: "syntax".to_string(),
                    construct: "ON DUPLICATE KEY UPDATE".to_string(),
                    line: line_no,
                    message: format!("MySQL 冲突更新语法在 {tgt} 中不兼容"),
                    suggestion: if tgt == "postgresql" || tgt == "sqlite" {
                        "请改写为 INSERT ... ON CONFLICT (pk) DO UPDATE SET ...".to_string()
                    } else {
                        "请改写为标准 MERGE INTO 语句".to_string()
                    },
                });
            }

            if contains_ci_outside_strings(&line, "GROUP_CONCAT(") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "function".to_string(),
                    construct: "GROUP_CONCAT()".to_string(),
                    line: line_no,
                    message: format!("聚合拼接函数 GROUP_CONCAT() 在 {tgt} 中名称与语法不同"),
                    suggestion: if tgt == "postgresql" || tgt == "sqlserver" {
                        "请改写为 STRING_AGG(col, ',')".to_string()
                    } else {
                        "请改写为 LISTAGG(col, ',') WITHIN GROUP (ORDER BY ...)".to_string()
                    },
                });
            }

            let (l, hit) = strip_mysql_table_options_line(&line);
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "syntax".to_string(),
                    construct: "ENGINE / CHARSET 表选项".to_string(),
                    line: line_no,
                    message: format!("MySQL 表尾部存储引擎/字符集选项不被 {tgt} 识别"),
                    suggestion: "已在改写结果中移除不兼容的表尾选项".to_string(),
                });
            }
        }

        // ---- PostgreSQL constructs when targeting non-PostgreSQL ----
        if src == "postgresql" && tgt != "postgresql" {
            let (l, hit) = replace_keyword_outside_strings(
                &line,
                "BIGSERIAL",
                if is_mysql_like(&tgt) {
                    "BIGINT AUTO_INCREMENT"
                } else {
                    "BIGINT GENERATED BY DEFAULT AS IDENTITY"
                },
            );
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "data_type".to_string(),
                    construct: "BIGSERIAL".to_string(),
                    line: line_no,
                    message: format!("BIGSERIAL 为 PostgreSQL 专属自增类型，已按 {tgt} 改写"),
                    suggestion: "核对主键约束与自增起始值".to_string(),
                });
            }
            let (l, hit) = replace_keyword_outside_strings(
                &line,
                "JSONB",
                if is_mysql_like(&tgt) {
                    "JSON"
                } else if tgt == "sqlserver" {
                    "NVARCHAR(MAX)"
                } else {
                    "CLOB"
                },
            );
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "data_type".to_string(),
                    construct: "JSONB".to_string(),
                    line: line_no,
                    message: format!("二进制 JSONB 类型在 {tgt} 中需降级映射"),
                    suggestion: "已自动改写基础列类型，原 GIN 索引需同步调整".to_string(),
                });
            }
            if contains_ci_outside_strings(&line, "ILIKE") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "syntax".to_string(),
                    construct: "ILIKE".to_string(),
                    line: line_no,
                    message: format!("不区分大小写匹配运算符 ILIKE 在 {tgt} 中不受支持"),
                    suggestion: "建议改写为 LOWER(col) LIKE LOWER('pattern')".to_string(),
                });
            }
            if contains_ci_outside_strings(&line, "::") {
                issues.push(MigrationIssueItemDto {
                    severity: "warn".to_string(),
                    category: "syntax".to_string(),
                    construct: ":: 类型强转".to_string(),
                    line: line_no,
                    message: format!("PostgreSQL 双冒号强转语法在 {tgt} 中不兼容"),
                    suggestion: "请统一改写为 ANSI 标准 CAST(expr AS type)".to_string(),
                });
            }
        }

        // ---- SQL Server constructs when targeting non-SQL Server ----
        if src == "sqlserver" && tgt != "sqlserver" {
            let (l, hit) = replace_func_outside_strings(&line, "ISNULL", "COALESCE");
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "function".to_string(),
                    construct: "ISNULL()".to_string(),
                    line: line_no,
                    message: format!("ISNULL() 已改写为 {tgt} 标准 COALESCE()"),
                    suggestion: "验证参数类型一致".to_string(),
                });
            }
            let (l, hit) = replace_keyword_outside_strings(
                &line,
                "GETDATE()",
                if is_mysql_like(&tgt) {
                    "NOW()"
                } else {
                    "CURRENT_TIMESTAMP"
                },
            );
            if hit {
                line = l;
                issues.push(MigrationIssueItemDto {
                    severity: "info".to_string(),
                    category: "function".to_string(),
                    construct: "GETDATE()".to_string(),
                    line: line_no,
                    message: format!("GETDATE() 在 {tgt} 中已替换为当前时间函数"),
                    suggestion: "确认目标库会话时区配置".to_string(),
                });
            }
        }

        rewritten_lines.push(line);
    }

    let mut penalty: i32 = 0;
    let mut err_cnt = 0usize;
    let mut warn_cnt = 0usize;
    let mut info_cnt = 0usize;
    for issue in &issues {
        match issue.severity.as_str() {
            "error" => {
                err_cnt += 1;
                penalty += 15;
            }
            "warn" => {
                warn_cnt += 1;
                penalty += 7;
            }
            _ => {
                info_cnt += 1;
                penalty += 2;
            }
        }
    }
    let compatibility_score = (100 - penalty).clamp(0, 100) as u32;
    let rewritten_sql = rewritten_lines.join("\n");
    let summary = if issues.is_empty() {
        format!(
            "迁移兼容评估完成（{src} -> {tgt}）：共扫描 {total_statements} 条语句，未发现不兼容语法，兼容分 100/100"
        )
    } else {
        format!(
            "迁移兼容评估完成（{src} -> {tgt}）：兼容分 {compatibility_score}/100，发现 {err_cnt} 项阻断级、{warn_cnt} 项警告级、{info_cnt} 项提示级差异，已生成自动改写脚本"
        )
    };

    MigrationAssessmentReportDto {
        source_dialect: src,
        target_dialect: tgt,
        compatibility_score,
        total_statements,
        issues,
        rewritten_sql,
        summary,
    }
}

pub async fn assess_sql_migration_compatibility(
    state: &AppState,
    source_dialect: String,
    target_dialect: String,
    sql_or_ddl_batch: String,
    profile_id: Option<String>,
    db_name: Option<String>,
) -> Result<MigrationAssessmentReportDto, String> {
    let mut effective_sql = sql_or_ddl_batch;
    let mut effective_src = source_dialect;

    if effective_sql.trim().is_empty() {
        if let (Some(pid), Some(db)) = (
            profile_id.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            db_name.as_deref().map(str::trim).filter(|s| !s.is_empty()),
        ) {
            let (profile, backend) = state
                .resolve_backend_pub(pid, None)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            if effective_src.trim().is_empty() {
                effective_src = profile.db_type.as_pacer_db_type().to_string();
            }
            let tables = backend
                .list_tables(db)
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            let mut ddl_chunks = Vec::new();
            for tbl in tables.into_iter().take(50) {
                if let Ok(ddl) = backend.get_table_ddl(db, &tbl.name).await {
                    if !ddl.trim().is_empty() {
                        ddl_chunks.push(ddl);
                    }
                }
            }
            effective_sql = ddl_chunks.join("\n\n");
        }
    }

    if effective_sql.trim().is_empty() {
        return Err("请提供待评估的 SQL/DDL 文本，或选择目标数据源与库自动抽取 DDL".to_string());
    }
    if target_dialect.trim().is_empty() {
        return Err("请选择目标迁移方言".to_string());
    }

    Ok(assess_sql_migration_compatibility_pure(
        &effective_src,
        &target_dialect,
        &effective_sql,
    ))
}

// ============================================================================
// Engine 5: Multi-Table FK-Coordinated Synthetic Seeder
// ============================================================================

/// Kahn's topological sort over table names given `table -> [parent_tables_it_depends_on]`.
/// Self-references are ignored; returns `(ordered_tables, cyclic_tables)`.
pub fn topological_sort_tables(
    tables: &[String],
    dependencies: &BTreeMap<String, Vec<String>>,
) -> (Vec<String>, Vec<String>) {
    let mut canonical: HashMap<String, String> = HashMap::new();
    let mut unique_tables: Vec<String> = Vec::new();
    for t in tables {
        let low = t.trim().to_ascii_lowercase();
        if !low.is_empty() && !canonical.contains_key(&low) {
            canonical.insert(low, t.trim().to_string());
            unique_tables.push(t.trim().to_string());
        }
    }

    let mut in_degree: BTreeMap<String, usize> = BTreeMap::new();
    let mut dependents: BTreeMap<String, Vec<String>> = BTreeMap::new();
    for t in &unique_tables {
        in_degree.insert(t.clone(), 0);
        dependents.entry(t.clone()).or_default();
    }

    for (child_raw, parents) in dependencies {
        let Some(child) = canonical.get(&child_raw.trim().to_ascii_lowercase()).cloned() else {
            continue;
        };
        let mut seen_parents = HashSet::new();
        for p_raw in parents {
            let Some(parent) = canonical.get(&p_raw.trim().to_ascii_lowercase()).cloned() else {
                continue;
            };
            if parent.eq_ignore_ascii_case(&child) || !seen_parents.insert(parent.to_ascii_lowercase())
            {
                continue;
            }
            dependents.entry(parent).or_default().push(child.clone());
            *in_degree.entry(child.clone()).or_insert(0) += 1;
        }
    }

    // Deterministic queue (BTreeSet pops lexicographically smallest ready table)
    let mut ready: BTreeSet<String> = in_degree
        .iter()
        .filter(|(_, &deg)| deg == 0)
        .map(|(t, _)| t.clone())
        .collect();
    let mut ordered = Vec::with_capacity(unique_tables.len());

    while let Some(next) = ready.pop_first() {
        ordered.push(next.clone());
        if let Some(children) = dependents.get(&next) {
            for child in children {
                if let Some(deg) = in_degree.get_mut(child) {
                    *deg = deg.saturating_sub(1);
                    if *deg == 0 {
                        ready.insert(child.clone());
                    }
                }
            }
        }
    }

    let ordered_set: HashSet<String> = ordered.iter().cloned().collect();
    let cyclic: Vec<String> = unique_tables
        .into_iter()
        .filter(|t| !ordered_set.contains(t))
        .collect();
    for c in &cyclic {
        ordered.push(c.clone());
    }

    (ordered, cyclic)
}

pub struct SeedPrng(u64);

impl SeedPrng {
    pub fn from_seed(seed: u64) -> Self {
        Self(seed | 1)
    }

    fn seeded() -> Self {
        let b = *Uuid::new_v4().as_bytes();
        let s = u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]) | 1;
        Self(s)
    }

    pub fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    pub fn next_f64(&mut self) -> f64 {
        (self.next_u64() >> 11) as f64 / ((1u64 << 53) as f64)
    }

    pub fn range_u64(&mut self, lo: u64, hi_inclusive: u64) -> u64 {
        if hi_inclusive <= lo {
            return lo;
        }
        lo + (self.next_u64() % (hi_inclusive - lo + 1))
    }

    fn pick<'a, T>(&mut self, items: &'a [T]) -> &'a T {
        &items[(self.next_u64() as usize) % items.len()]
    }
}

/// Samples a parent primary key index according to `"pareto"` (80% traffic hits hot 20% parents)
/// or `"uniform"` distribution.
pub fn sample_parent_key_index(pool_len: usize, distribution: &str, rng: &mut SeedPrng) -> usize {
    if pool_len <= 1 {
        return 0;
    }
    if distribution.trim().eq_ignore_ascii_case("pareto") {
        let hot_len = (pool_len / 5).max(1);
        if rng.next_f64() < 0.80 {
            (rng.next_u64() as usize) % hot_len
        } else {
            let cold_len = pool_len.saturating_sub(hot_len).max(1);
            hot_len + ((rng.next_u64() as usize) % cold_len)
        }
    } else {
        (rng.next_u64() as usize) % pool_len
    }
}

const SEED_SURNAMES: &[&str] = &[
    "张", "王", "李", "赵", "陈", "刘", "杨", "黄", "周", "吴", "徐", "孙", "胡", "朱", "高",
    "林", "何", "郭", "马", "罗",
];
const SEED_GIVEN: &[&str] = &[
    "伟", "芳", "娜", "敏", "静", "强", "磊", "洋", "勇", "杰", "明", "超", "浩然", "子轩",
    "梓涵", "一诺", "欣怡", "思远", "嘉豪", "宇辰",
];
const SEED_CITIES: &[&str] = &[
    "北京", "上海", "深圳", "杭州", "广州", "成都", "南京", "武汉", "苏州", "西安",
];
const SEED_STATUSES: &[&str] = &["PAID", "PENDING", "SHIPPED", "COMPLETED", "ACTIVE"];
const SEED_TIERS: &[&str] = &["STANDARD", "SILVER", "GOLD", "VIP", "ENTERPRISE"];
const SEED_PHONE_PREFIXES: &[&str] = &["135", "136", "138", "139", "158", "159", "186", "188", "199"];

fn generate_domain_cell(col: &ColumnMeta, seq_id: i64, rng: &mut SeedPrng) -> Value {
    let name_low = col.name.to_ascii_lowercase();
    let ty_low = col.data_type.to_ascii_lowercase();

    if col.is_primary_key {
        if ty_low.contains("char") || ty_low.contains("text") || ty_low.contains("uuid") {
            return Value::String(Uuid::new_v4().to_string());
        }
        return json!(seq_id);
    }

    if name_low.contains("phone") || name_low.contains("mobile") || name_low.contains("tel") {
        let p = *rng.pick(SEED_PHONE_PREFIXES);
        let tail = rng.range_u64(10_000_000, 99_999_999);
        return Value::String(format!("{p}{tail}"));
    }
    if name_low.contains("email") || name_low.contains("mail") {
        return Value::String(format!("user_{seq_id}_{}@example.com", rng.range_u64(100, 999)));
    }
    if name_low.contains("name") || name_low.contains("customer") || name_low.contains("author") {
        return Value::String(format!("{}{}", rng.pick(SEED_SURNAMES), rng.pick(SEED_GIVEN)));
    }
    if name_low.contains("city") || name_low.contains("region") || name_low.contains("address") {
        return Value::String((*rng.pick(SEED_CITIES)).to_string());
    }
    if name_low.contains("status") || name_low.contains("state") {
        return Value::String((*rng.pick(SEED_STATUSES)).to_string());
    }
    if name_low.contains("tier") || name_low.contains("level") || name_low.contains("grade") {
        return Value::String((*rng.pick(SEED_TIERS)).to_string());
    }
    if name_low.contains("amount")
        || name_low.contains("price")
        || name_low.contains("total")
        || name_low.contains("cost")
        || name_low.contains("balance")
        || name_low.contains("fee")
    {
        let amt = round2(10.0 + rng.next_f64() * 4990.0);
        return json!(amt);
    }
    if name_low.contains("order_no") || name_low.contains("code") || name_low.contains("sku") {
        return Value::String(format!("ORD-2026-{seq_id:06}-{}", rng.range_u64(10, 99)));
    }
    if name_low.contains("time")
        || name_low.contains("created")
        || name_low.contains("updated")
        || ty_low.contains("datetime")
        || ty_low.contains("timestamp")
    {
        let base = NaiveDate::from_ymd_opt(2025, 1, 1)
            .and_then(|d| d.and_hms_opt(0, 0, 0))
            .unwrap_or_else(|| DateTime::UNIX_EPOCH.naive_utc());
        let dt = base + chrono::Duration::seconds(rng.range_u64(0, 365 * 86_400) as i64);
        return Value::String(dt.format("%Y-%m-%d %H:%M:%S").to_string());
    }
    if name_low.contains("date") || ty_low.contains("date") {
        let base = NaiveDate::from_ymd_opt(2025, 1, 1).unwrap_or_default();
        let d = base + chrono::Duration::days(rng.range_u64(0, 365) as i64);
        return Value::String(d.format("%Y-%m-%d").to_string());
    }
    if ty_low.contains("bool") || name_low.starts_with("is_") {
        return json!(rng.next_u64().is_multiple_of(2));
    }
    if ty_low.contains("dec")
        || ty_low.contains("num")
        || ty_low.contains("float")
        || ty_low.contains("double")
        || ty_low.contains("real")
    {
        return json!(round2(1.0 + rng.next_f64() * 999.0));
    }
    if ty_low.contains("int") || ty_low.contains("serial") {
        return json!(rng.range_u64(1, 1000));
    }
    Value::String(format!("val_{seq_id}"))
}

pub async fn seed_multi_table_fk_data(
    state: &AppState,
    profile_id: String,
    db_name: String,
    tables: Vec<MultiTableSeedTableSpecDto>,
    rows_per_root: usize,
    distribution: String,
    dry_run: bool,
) -> Result<MultiTableSeedResultDto, String> {
    let started = Instant::now();
    if tables.is_empty() {
        return Err("请至少选择一张需要关联造数的数据表".to_string());
    }
    if tables.len() > MAX_SEED_TABLES {
        return Err(format!("单次关联造数最多支持 {MAX_SEED_TABLES} 张表"));
    }

    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if !dry_run && is_profile_read_only(&profile) {
        return Err("当前连接为只读模式，禁止执行真实造数写入（可勾选 dryRun 仅预览 SQL）".to_string());
    }

    let eff_root_rows = rows_per_root.clamp(1, MAX_SEED_ROWS_PER_TABLE);
    let dist_norm = if distribution.trim().eq_ignore_ascii_case("uniform") {
        "uniform"
    } else {
        "pareto"
    };
    let engine = &profile.db_type;
    let dialect = engine.as_pacer_db_type();
    let db_opt = if db_name.trim().is_empty() {
        None
    } else {
        Some(db_name.as_str())
    };

    let existing_tables = backend
        .list_tables(&db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let whitelist: Vec<String> = existing_tables.into_iter().map(|t| t.name).collect();

    let mut table_names = Vec::with_capacity(tables.len());
    let mut row_count_overrides: HashMap<String, usize> = HashMap::new();
    let mut cols_by_table: HashMap<String, Vec<ColumnMeta>> = HashMap::new();
    let mut fks_by_table: HashMap<String, Vec<ForeignKeyMeta>> = HashMap::new();
    let mut deps: BTreeMap<String, Vec<String>> = BTreeMap::new();

    for spec in &tables {
        let tname = spec.table_name.trim();
        if tname.is_empty() {
            continue;
        }
        if !whitelist.iter().any(|w| w.eq_ignore_ascii_case(tname)) {
            return Err(format!("目标表不存在: {tname}"));
        }
        let actual_name = whitelist
            .iter()
            .find(|w| w.eq_ignore_ascii_case(tname))
            .cloned()
            .unwrap_or_else(|| tname.to_string());
        if let Some(rc) = spec.row_count {
            row_count_overrides.insert(
                actual_name.to_ascii_lowercase(),
                rc.clamp(1, MAX_SEED_ROWS_PER_TABLE),
            );
        }
        let cols = backend
            .list_columns(&db_name, &actual_name)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
        let fks = backend
            .list_foreign_keys(&db_name, &actual_name)
            .await
            .unwrap_or_default();
        let parent_list: Vec<String> = fks.iter().map(|fk| fk.referenced_table.clone()).collect();
        deps.insert(actual_name.clone(), parent_list);
        cols_by_table.insert(actual_name.to_ascii_lowercase(), cols);
        fks_by_table.insert(actual_name.to_ascii_lowercase(), fks);
        table_names.push(actual_name);
    }

    let (ordered_tables, cyclic_tables) = topological_sort_tables(&table_names, &deps);

    // Key pools: (table_lower, col_lower) -> Vec<Value>
    let mut key_pools: HashMap<(String, String), Vec<Value>> = HashMap::new();
    let mut rng = SeedPrng::seeded();
    let mut inserted_counts: BTreeMap<String, usize> = BTreeMap::new();
    let mut preview_statements: Vec<String> = Vec::new();
    let mut exec_statements: Vec<(String, usize, String)> = Vec::new();

    for tbl in &ordered_tables {
        let tlow = tbl.to_ascii_lowercase();
        let cols = cols_by_table.get(&tlow).cloned().unwrap_or_default();
        if cols.is_empty() {
            inserted_counts.insert(tbl.clone(), 0);
            continue;
        }
        let fks = fks_by_table.get(&tlow).cloned().unwrap_or_default();
        let fk_by_col: HashMap<String, &ForeignKeyMeta> = fks
            .iter()
            .map(|fk| (fk.column_name.to_ascii_lowercase(), fk))
            .collect();

        let has_in_set_parent = fks.iter().any(|fk| {
            let ref_low = fk.referenced_table.to_ascii_lowercase();
            ref_low != tlow && cols_by_table.contains_key(&ref_low)
        });
        let target_rows = row_count_overrides
            .get(&tlow)
            .copied()
            .unwrap_or_else(|| {
                if has_in_set_parent {
                    (eff_root_rows.saturating_mul(3)).min(MAX_SEED_ROWS_PER_TABLE)
                } else {
                    eff_root_rows
                }
            });

        // Pre-sample external FK pools not in this seed batch
        for fk in &fks {
            let pool_key = (
                fk.referenced_table.to_ascii_lowercase(),
                fk.referenced_column.to_ascii_lowercase(),
            );
            if !key_pools.contains_key(&pool_key)
                && whitelist
                    .iter()
                    .any(|w| w.eq_ignore_ascii_case(&fk.referenced_table))
            {
                let q_ref_tbl = quote_table(&db_name, &fk.referenced_table, engine);
                let q_ref_col = quote_ident(&fk.referenced_column, engine);
                let sample_sql = format!(
                    "SELECT DISTINCT {q_ref_col} FROM {q_ref_tbl} WHERE {q_ref_col} IS NOT NULL LIMIT 500"
                );
                if let Ok((_, rows)) =
                    run_collect_rows_capped(&backend, db_opt, &sample_sql, 500, 10).await
                {
                    let vals: Vec<Value> = rows
                        .into_iter()
                        .filter_map(|r| r.into_values().next())
                        .filter(|v| !v.is_null())
                        .collect();
                    if !vals.is_empty() {
                        key_pools.insert(pool_key, vals);
                    }
                }
            }
        }

        // Determine starting PK offset for integer PKs to avoid colliding with existing rows
        let mut pk_start: i64 = 1;
        if let Some(pk_col) = cols.iter().find(|c| c.is_primary_key) {
            let ty_low = pk_col.data_type.to_ascii_lowercase();
            if !(ty_low.contains("char") || ty_low.contains("text") || ty_low.contains("uuid")) {
                let q_tbl = quote_table(&db_name, tbl, engine);
                let q_pk = quote_ident(&pk_col.name, engine);
                let max_sql = format!("SELECT MAX({q_pk}) AS max_pk FROM {q_tbl}");
                if let Ok((_, rows)) =
                    run_collect_rows_capped(&backend, db_opt, &max_sql, 1, 8).await
                {
                    if let Some(cur_max) = rows
                        .first()
                        .and_then(|r| get_ci(r, "max_pk").parse::<i64>().ok())
                    {
                        pk_start = cur_max.saturating_add(1);
                    }
                }
            }
        }

        let col_names: Vec<String> = cols.iter().map(|c| c.name.clone()).collect();
        let quoted_cols: Vec<String> = cols
            .iter()
            .map(|c| {
                quote_safe_identifier(dialect, &c.name, Some(&col_names))
                    .unwrap_or_else(|_| quote_ident(&c.name, engine))
            })
            .collect();
        let q_tbl = quote_table(&db_name, tbl, engine);
        let cols_clause = quoted_cols.join(", ");

        let mut tuples = Vec::with_capacity(target_rows);
        for row_idx in 0..target_rows {
            let seq_id = pk_start.saturating_add(row_idx as i64);
            let mut row_lits = Vec::with_capacity(cols.len());
            for col in &cols {
                let clow = col.name.to_ascii_lowercase();
                let val = if let Some(fk) = fk_by_col.get(&clow) {
                    let parent_key = (
                        fk.referenced_table.to_ascii_lowercase(),
                        fk.referenced_column.to_ascii_lowercase(),
                    );
                    if let Some(pool) = key_pools.get(&parent_key).filter(|p| !p.is_empty()) {
                        let pick_idx = sample_parent_key_index(pool.len(), dist_norm, &mut rng);
                        pool[pick_idx].clone()
                    } else {
                        generate_domain_cell(col, seq_id, &mut rng)
                    }
                } else {
                    generate_domain_cell(col, seq_id, &mut rng)
                };

                // Record generated PK / candidate-referenced column values into key pool
                if col.is_primary_key || clow == "id" || clow.ends_with("_id") {
                    key_pools
                        .entry((tlow.clone(), clow))
                        .or_default()
                        .push(val.clone());
                }
                row_lits.push(sql_literal(&val, engine));
            }
            let tuple = format!("({})", row_lits.join(", "));
            if preview_statements.len() < 20 && row_idx < 3 {
                preview_statements.push(format!(
                    "INSERT INTO {q_tbl} ({cols_clause}) VALUES {tuple};"
                ));
            }
            tuples.push(tuple);
        }

        if dry_run {
            inserted_counts.insert(tbl.clone(), target_rows);
        } else {
            for batch in tuples.chunks(100) {
                let batch_sql = format!(
                    "INSERT INTO {q_tbl} ({cols_clause}) VALUES {};",
                    batch.join(", ")
                );
                exec_statements.push((tbl.clone(), batch.len(), batch_sql));
            }
        }
    }

    if !dry_run {
        let prev_tx = backend.transaction_status().await.unwrap_or_default();
        let started_tx = if prev_tx.supported && !prev_tx.in_transaction {
            backend.set_manual_transaction(true).await.is_ok()
        } else {
            false
        };

        let mut exec_err: Option<String> = None;
        for (tbl, batch_len, stmt) in exec_statements {
            let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
            match backend
                .execute_query(
                    QueryReq {
                        database: db_opt.map(ToString::to_string),
                        sql: stmt,
                        limit: None,
                        query_id: None,
                        timeout_sec: Some(60),
                    },
                    tx,
                )
                .await
            {
                Ok(sum) if sum.success => {
                    *inserted_counts.entry(tbl).or_insert(0) += batch_len;
                }
                Ok(sum) => {
                    exec_err = Some(state.redactor.redact_text(
                        sum.error_message.as_deref().unwrap_or("多表造数批量写入失败"),
                    ));
                    break;
                }
                Err(err) => {
                    exec_err = Some(state.redactor.redact_text(&err.to_string()));
                    break;
                }
            }
        }

        if let Some(err_msg) = exec_err {
            if started_tx {
                let _ = backend.rollback_transaction().await;
                let _ = backend.set_manual_transaction(prev_tx.manual_mode).await;
            }
            return Err(format!("多表外键造数失败，事务已完整回滚: {err_msg}"));
        }

        if started_tx {
            let _ = backend.commit_transaction().await;
            let _ = backend.set_manual_transaction(prev_tx.manual_mode).await;
        }
    }

    let total_rows: usize = inserted_counts.values().sum();
    let cycle_note = if cyclic_tables.is_empty() {
        String::new()
    } else {
        format!("（检测到循环依赖表: {}，已按默认顺序兜底）", cyclic_tables.join(", "))
    };
    let mode_label = if dry_run { "预演（未写库）" } else { "事务提交写入" };
    let summary = format!(
        "多表外键关联造数完成（{mode_label}，分布={dist_norm}）：按拓扑序 [{}] 共处理 {total_rows} 行{cycle_note}",
        ordered_tables.join(" -> ")
    );

    Ok(MultiTableSeedResultDto {
        ordered_tables,
        inserted_counts,
        preview_statements,
        dry_run,
        duration_ms: started.elapsed().as_millis() as u64,
        summary,
    })
}

// ============================================================================
// Engine 6: Serverless (Turso/LibSQL + Cloudflare D1) & Remote Parquet/CSV Lakehouse
// ============================================================================

fn is_forbidden_ssrf_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let o = v4.octets();
            v4.is_private()
                || v4.is_loopback()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_documentation()
                || v4.is_unspecified()
                || v4.is_multicast()
                // CGNAT 100.64.0.0/10 (includes Aliyun metadata 100.100.100.200)
                || (o[0] == 100 && (64..=127).contains(&o[1]))
                // Reserved 0.0.0.0/8 & 240.0.0.0/4
                || o[0] == 0
                || o[0] >= 240
        }
        IpAddr::V6(v6) => {
            if let Some(mapped_v4) = v6.to_ipv4_mapped() {
                return is_forbidden_ssrf_ip(IpAddr::V4(mapped_v4));
            }
            let seg0 = v6.segments()[0];
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                // Unique Local fc00::/7
                || (seg0 & 0xfe00) == 0xfc00
                // Link-local fe80::/10
                || (seg0 & 0xffc0) == 0xfe80
                // AWS IMDSv6 fd00:ec2::254
                || v6 == Ipv6Addr::new(0xfd00, 0x0ec2, 0, 0, 0, 0, 0, 0x0254)
        }
    }
}

/// Strict SSRF URL validator rejecting cloud metadata endpoints (`169.254.169.254`, etc.),
/// loopback addresses, and unauthorized private/internal network ranges.
pub fn validate_remote_lakehouse_url(raw_url: &str) -> Result<url::Url, String> {
    let trimmed = raw_url.trim();
    if trimmed.is_empty() {
        return Err("远端访问地址 endpointUrl 不能为空".to_string());
    }
    let normalized = if let Some(rest) = trimmed.strip_prefix("libsql://") {
        format!("https://{rest}")
    } else {
        trimmed.to_string()
    };
    let parsed = url::Url::parse(&normalized)
        .map_err(|e| format!("远端 URL 格式非法: {e}"))?;
    let scheme = parsed.scheme().to_ascii_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("安全限制：仅允许通过 https:// 或 http:// 访问远端云端库与对象存储".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("安全限制：URL 中禁止内嵌账号或密码，请通过独立令牌参数传递认证凭据".to_string());
    }
    let host = parsed
        .host_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "远端 URL 缺少有效主机名".to_string())?;
    let host_clean = host.trim_matches(|c| c == '[' || c == ']').to_ascii_lowercase();

    if matches!(
        host_clean.as_str(),
        "localhost"
            | "169.254.169.254"
            | "100.100.100.200"
            | "metadata.google.internal"
            | "metadata.goog"
            | "metadata"
            | "instance-data"
            | "fd00:ec2::254"
            | "0.0.0.0"
            | "::"
            | "::1"
    ) || host_clean.ends_with(".localhost")
        || host_clean.ends_with(".local")
        || host_clean.ends_with(".internal")
    {
        return Err(format!(
            "安全限制（SSRF 防护）：禁止访问云元数据或未授权内网/本机地址 ({host})"
        ));
    }

    if let Ok(ip) = host_clean.parse::<IpAddr>() {
        if is_forbidden_ssrf_ip(ip) {
            return Err(format!(
                "安全限制（SSRF 防护）：禁止访问私有网段、环回地址或链路本地地址 ({host})"
            ));
        }
    }

    Ok(parsed)
}

pub(crate) async fn verify_dns_public_addrs(url: &url::Url) -> Result<(), String> {
    let host = url
        .host_str()
        .ok_or_else(|| "远端 URL 缺少主机名".to_string())?;
    let host_clean = host.trim_matches(|c| c == '[' || c == ']');
    if let Ok(ip) = host_clean.parse::<IpAddr>() {
        if is_forbidden_ssrf_ip(ip) {
            return Err(format!(
                "安全限制（SSRF 防护）：目标地址 {ip} 属于禁止访问的内网或元数据网段"
            ));
        }
        return Ok(());
    }
    let port = url.port_or_known_default().unwrap_or(443);
    let addrs = tokio::net::lookup_host((host_clean, port))
        .await
        .map_err(|e| format!("解析远端主机 {host_clean} 失败: {e}"))?;
    let mut resolved_any = false;
    for sock in addrs {
        resolved_any = true;
        if is_forbidden_ssrf_ip(sock.ip()) {
            return Err(format!(
                "安全限制（SSRF 防护）：域名 {host_clean} 解析到受限内网或元数据 IP ({})",
                sock.ip()
            ));
        }
    }
    if !resolved_any {
        return Err(format!("未能解析主机 {host_clean} 的网络地址"));
    }
    Ok(())
}

/// Parses a Turso / LibSQL `/v2/pipeline` JSON response into columns and rows.
pub fn parse_turso_pipeline_response(
    body: &Value,
    limit: usize,
) -> Result<TabularRows, String> {
    let first = body
        .get("results")
        .and_then(Value::as_array)
        .and_then(|a| a.first())
        .ok_or_else(|| "Turso / LibSQL 响应缺少 results 数组".to_string())?;

    if first.get("type").and_then(Value::as_str) == Some("error") {
        let msg = first
            .get("error")
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .unwrap_or("LibSQL 执行返回错误");
        return Err(format!("Turso / LibSQL 查询失败: {msg}"));
    }

    let result = first
        .get("response")
        .and_then(|r| r.get("result"))
        .ok_or_else(|| "Turso / LibSQL 响应缺少 response.result 结构".to_string())?;

    let columns: Vec<String> = result
        .get("cols")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .enumerate()
                .map(|(i, c)| {
                    c.get("name")
                        .and_then(Value::as_str)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string)
                        .unwrap_or_else(|| format!("col_{}", i + 1))
                })
                .collect()
        })
        .unwrap_or_default();

    let raw_rows = result
        .get("rows")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut rows = Vec::with_capacity(raw_rows.len().min(limit));

    for row_val in raw_rows.into_iter().take(limit) {
        let Some(cells) = row_val.as_array() else {
            continue;
        };
        let mut map = BTreeMap::new();
        for (idx, col) in columns.iter().enumerate() {
            let cell = cells.get(idx).unwrap_or(&Value::Null);
            let parsed_cell = match cell.get("type").and_then(Value::as_str) {
                Some("null") => Value::Null,
                Some("integer") => cell
                    .get("value")
                    .and_then(|v| {
                        v.as_i64()
                            .or_else(|| v.as_str().and_then(|s| s.parse::<i64>().ok()))
                    })
                    .map(|n| json!(n))
                    .unwrap_or(Value::Null),
                Some("float") => cell
                    .get("value")
                    .and_then(|v| {
                        v.as_f64()
                            .or_else(|| v.as_str().and_then(|s| s.parse::<f64>().ok()))
                    })
                    .and_then(serde_json::Number::from_f64)
                    .map(Value::Number)
                    .unwrap_or(Value::Null),
                Some("text") | Some("blob") => cell
                    .get("value")
                    .cloned()
                    .or_else(|| cell.get("base64").cloned())
                    .unwrap_or(Value::Null),
                _ => cell.get("value").cloned().unwrap_or_else(|| cell.clone()),
            };
            map.insert(col.clone(), parsed_cell);
        }
        rows.push(map);
    }

    Ok((columns, rows))
}

/// Parses a Cloudflare D1 REST API JSON response into columns and rows.
pub fn parse_cloudflare_d1_response(
    body: &Value,
    limit: usize,
) -> Result<TabularRows, String> {
    let ok = body.get("success").and_then(Value::as_bool).unwrap_or(false);
    if !ok {
        let err_msg = body
            .get("errors")
            .and_then(Value::as_array)
            .and_then(|a| a.first())
            .and_then(|e| e.get("message"))
            .and_then(Value::as_str)
            .unwrap_or("Cloudflare D1 接口返回失败");
        return Err(format!("Cloudflare D1 查询失败: {err_msg}"));
    }

    let first_res = body
        .get("result")
        .and_then(Value::as_array)
        .and_then(|a| a.first())
        .ok_or_else(|| "Cloudflare D1 响应缺少 result 结果集".to_string())?;
    let raw_rows = first_res
        .get("results")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();

    let mut columns = Vec::new();
    let mut rows = Vec::with_capacity(raw_rows.len().min(limit));
    for item in raw_rows.into_iter().take(limit) {
        if let Some(obj) = item.as_object() {
            if columns.is_empty() {
                columns = obj.keys().cloned().collect();
            }
            let mut map = BTreeMap::new();
            for (k, v) in obj {
                map.insert(k.clone(), v.clone());
            }
            rows.push(map);
        }
    }

    Ok((columns, rows))
}

/// Parses downloaded Parquet or CSV bytes via `pacer-io` and executes a read-only SQL query
/// inside an isolated in-memory database table (`data`).
pub async fn query_remote_file_bytes_via_pacer_io(
    bytes: Vec<u8>,
    format: IoFormat,
    sql: &str,
    limit: usize,
) -> Result<TabularRows, String> {
    let ext = format.extension();
    let tmp_path = std::env::temp_dir().join(format!("pacer_remote_{}.{ext}", Uuid::new_v4()));

    let write_path = tmp_path.clone();
    let parsed_res = tokio::task::spawn_blocking(move || -> Result<TabularRows, String> {
        std::fs::write(&write_path, &bytes)
            .map_err(|e| format!("写入临时分析缓存文件失败: {e}"))?;
        let cancel = AtomicBool::new(false);
        let read_out = read_all_rows_cancellable(&write_path, format, None, true, None, &cancel);
        let _ = std::fs::remove_file(&write_path);
        let (headers, indexed_rows, _) =
            read_out.map_err(|e| format!("解析远端 {} 数据文件失败: {e}", ext.to_ascii_uppercase()))?;
        let mut mapped_rows = Vec::with_capacity(indexed_rows.len());
        for (_, row_vals) in indexed_rows {
            let mut map = BTreeMap::new();
            for (idx, h) in headers.iter().enumerate() {
                map.insert(h.clone(), row_vals.get(idx).cloned().unwrap_or(Value::Null));
            }
            mapped_rows.push(map);
        }
        Ok((headers, mapped_rows))
    })
    .await
    .map_err(|e| format!("解析远端文件任务异常: {e}"))?;

    let (headers, rows) = parsed_res?;
    run_in_memory_sqlite_query(&[("data".to_string(), headers, rows)], sql, limit).await
}

pub async fn query_serverless_or_remote_lakehouse(
    state: &AppState,
    request: ServerlessOrRemoteParquetRequest,
) -> Result<RemoteQueryOutputDto, String> {
    let started = Instant::now();
    if let Some(ref tok) = request.auth_token {
        let t = tok.trim();
        if !t.is_empty() {
            state.redactor.register_secret(t);
        }
    }

    let provider = request.provider.trim().to_ascii_lowercase();
    let eff_limit = request.limit.unwrap_or(500).clamp(1, 5_000);
    let clean_sql = validate_single_readonly_sql(&request.sql, &DbEngineType::Sqlite)?;

    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(45))
        .connect_timeout(Duration::from_secs(10))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| format!("初始化远端连接客户端失败: {e}"))?;

    match provider.as_str() {
        "turso_libsql" => {
            let mut parsed = validate_remote_lakehouse_url(&request.endpoint_url)?;
            verify_dns_public_addrs(&parsed).await?;
            let path = parsed.path().trim_end_matches('/');
            if !path.ends_with("/v2/pipeline") {
                parsed.set_path(&format!("{path}/v2/pipeline"));
            }

            let mut req_builder = client
                .post(parsed.as_str())
                .header("Content-Type", "application/json")
                .json(&json!({
                    "requests": [
                        { "type": "execute", "stmt": { "sql": clean_sql } },
                        { "type": "close" }
                    ]
                }));
            if let Some(tok) = request
                .auth_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                req_builder = req_builder.bearer_auth(tok);
            }

            let resp = req_builder
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("请求 Turso/LibSQL 失败: {e}")))?;
            if !resp.status().is_success() {
                let code = resp.status();
                let txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "Turso/LibSQL 接口返回 HTTP {code}: {}",
                    truncate_label(&txt, 200)
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析 Turso/LibSQL 响应失败: {e}"))?;
            let (columns, rows) = parse_turso_pipeline_response(&body, eff_limit)?;
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(RemoteQueryOutputDto {
                provider,
                columns,
                summary: format!("Turso/LibSQL 远端查询完成，返回 {} 行（耗时 {}ms）", rows.len(), duration_ms),
                rows,
                duration_ms,
            })
        }
        "cloudflare_d1" => {
            let target_url = if !request.endpoint_url.trim().is_empty()
                && request.endpoint_url.contains("/query")
            {
                request.endpoint_url.trim().to_string()
            } else {
                let acc = request
                    .account_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| "Cloudflare D1 需提供 accountId 或完整查询端点 URL".to_string())?;
                let db_id = request
                    .database_id
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| "Cloudflare D1 需提供 databaseId 或完整查询端点 URL".to_string())?;
                let valid_id = |s: &str| {
                    s.len() <= 128
                        && s.chars()
                            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
                };
                if !valid_id(acc) || !valid_id(db_id) {
                    return Err("Cloudflare D1 accountId 或 databaseId 包含非法字符".to_string());
                }
                format!(
                    "https://api.cloudflare.com/client/v4/accounts/{acc}/d1/database/{db_id}/query"
                )
            };
            let parsed = validate_remote_lakehouse_url(&target_url)?;
            verify_dns_public_addrs(&parsed).await?;
            let token = request
                .auth_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Cloudflare D1 查询需要提供 Bearer API Token".to_string())?;

            let resp = client
                .post(parsed.as_str())
                .bearer_auth(token)
                .header("Content-Type", "application/json")
                .json(&json!({ "sql": clean_sql }))
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("请求 Cloudflare D1 失败: {e}")))?;
            if !resp.status().is_success() {
                let code = resp.status();
                let txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "Cloudflare D1 返回 HTTP {code}: {}",
                    truncate_label(&txt, 200)
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析 Cloudflare D1 响应失败: {e}"))?;
            let (columns, rows) = parse_cloudflare_d1_response(&body, eff_limit)?;
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(RemoteQueryOutputDto {
                provider,
                columns,
                summary: format!("Cloudflare D1 查询完成，返回 {} 行（耗时 {}ms）", rows.len(), duration_ms),
                rows,
                duration_ms,
            })
        }
        "remote_parquet_http" | "remote_csv_http" => {
            let parsed = validate_remote_lakehouse_url(&request.endpoint_url)?;
            verify_dns_public_addrs(&parsed).await?;

            let mut req_builder = client.get(parsed.as_str());
            if let Some(tok) = request
                .auth_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                req_builder = req_builder.bearer_auth(tok);
            }

            let mut resp = req_builder
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("拉取远端数据文件失败: {e}")))?;
            if !resp.status().is_success() {
                return Err(format!("远端数据文件返回 HTTP {}", resp.status()));
            }
            if let Some(cl) = resp.content_length() {
                if cl as usize > MAX_REMOTE_LAKEHOUSE_BYTES {
                    return Err(format!(
                        "远端文件体积 ({:.1} MB) 超过 64 MB 安全流式上限，请改用分区文件或预过滤导出",
                        cl as f64 / (1024.0 * 1024.0)
                    ));
                }
            }

            let mut buf = Vec::new();
            while let Some(chunk) = resp
                .chunk()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("流式读取远端文件失败: {e}")))?
            {
                if buf.len().saturating_add(chunk.len()) > MAX_REMOTE_LAKEHOUSE_BYTES {
                    return Err("远端数据文件流式下载超过 64 MB 上限，已自动中止".to_string());
                }
                buf.extend_from_slice(&chunk);
            }
            let downloaded_bytes = buf.len();
            let io_fmt = if provider == "remote_parquet_http" {
                IoFormat::Parquet
            } else {
                IoFormat::Csv
            };

            let (columns, rows) =
                query_remote_file_bytes_via_pacer_io(buf, io_fmt, &clean_sql, eff_limit)
                    .await
                    .map_err(|e| state.redactor.redact_text(&e))?;
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(RemoteQueryOutputDto {
                provider,
                columns,
                summary: format!(
                    "远端文件拉取完成（{:.2} KB），内置分析引擎执行返回 {} 行（耗时 {}ms）",
                    downloaded_bytes as f64 / 1024.0,
                    rows.len(),
                    duration_ms
                ),
                rows,
                duration_ms,
            })
        }
        other => Err(format!(
            "不支持的远端数据源类型「{other}」（支持: turso_libsql / cloudflare_d1 / remote_parquet_http / remote_csv_http）"
        )),
    }
}

// ============================================================================
// Engine 7: Redis Cluster Topology & Non-Blocking Memory Usage Inspector
// ============================================================================

/// Pure parser for Redis `CLUSTER NODES` text output.
/// Computes per-node role/master/status/slots and total distinct covered slots (out of 16384).
pub fn parse_redis_cluster_nodes(raw: &str) -> (Vec<RedisClusterNodeSlotDto>, usize) {
    let mut covered = vec![false; REDIS_CLUSTER_SLOT_TOTAL];
    let mut nodes = Vec::new();

    for line in raw.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let parts: Vec<&str> = trimmed.split_whitespace().collect();
        if parts.len() < 8 {
            continue;
        }
        let node_id = parts[0].to_string();
        // Strip cluster bus port suffix (`10.0.0.1:7000@17000,host` -> `10.0.0.1:7000`)
        let address = parts[1].split('@').next().unwrap_or(parts[1]).to_string();
        let flags_raw = parts[2].to_ascii_lowercase();
        let flags: Vec<&str> = flags_raw.split(',').collect();

        let role = if flags.contains(&"master") {
            "master".to_string()
        } else {
            "replica".to_string()
        };
        let master_id = if parts[3] == "-" || role == "master" {
            None
        } else {
            Some(parts[3].to_string())
        };
        let link_state = parts[7];
        let status = if flags.contains(&"fail") {
            "fail".to_string()
        } else if flags.contains(&"fail?") {
            "pfail".to_string()
        } else if flags.contains(&"handshake") {
            "handshake".to_string()
        } else {
            link_state.to_string()
        };

        let mut slot_labels = Vec::new();
        let mut node_slot_count = 0usize;
        for token in &parts[8..] {
            // Skip migrating/importing annotations `[slot->-node]` or `[slot-<-node]` for slot count
            if token.starts_with('[') && token.ends_with(']') {
                slot_labels.push((*token).to_string());
                continue;
            }
            if let Some((a_str, b_str)) = token.split_once('-') {
                if let (Ok(a), Ok(b)) = (a_str.parse::<usize>(), b_str.parse::<usize>()) {
                    if a <= b && b < REDIS_CLUSTER_SLOT_TOTAL {
                        for flag in &mut covered[a..=b] {
                            *flag = true;
                        }
                        node_slot_count += b - a + 1;
                        slot_labels.push((*token).to_string());
                    }
                }
            } else if let Ok(s) = token.parse::<usize>() {
                if s < REDIS_CLUSTER_SLOT_TOTAL {
                    covered[s] = true;
                    node_slot_count += 1;
                    slot_labels.push((*token).to_string());
                }
            }
        }

        nodes.push(RedisClusterNodeSlotDto {
            node_id,
            address,
            role,
            master_id,
            slots: slot_labels.join(", "),
            slot_count: node_slot_count,
            status,
        });
    }

    nodes.sort_by(|a, b| {
        let ra = usize::from(a.role != "master");
        let rb = usize::from(b.role != "master");
        ra.cmp(&rb)
            .then_with(|| b.slot_count.cmp(&a.slot_count))
            .then_with(|| a.address.cmp(&b.address))
    });

    let total_covered = covered.into_iter().filter(|&x| x).count();
    (nodes, total_covered)
}

fn extract_redis_key_prefix(key: &str) -> String {
    if let Some((head, _)) = key.split_once(':') {
        if !head.is_empty() {
            return format!("{head}:*");
        }
    }
    if let Some((head, _)) = key.split_once('/') {
        if !head.is_empty() {
            return format!("{head}/*");
        }
    }
    if let Some((head, _)) = key.split_once('.') {
        if !head.is_empty() {
            return format!("{head}.*");
        }
    }
    "(root)".to_string()
}

pub fn aggregate_redis_prefix_stats(
    entries: &[(String, u64)],
) -> Vec<RedisPrefixMemoryEntryDto> {
    let mut agg: HashMap<String, (usize, u64)> = HashMap::new();
    let mut total_bytes = 0u64;
    for (key, bytes) in entries {
        total_bytes = total_bytes.saturating_add(*bytes);
        let pref = extract_redis_key_prefix(key);
        let e = agg.entry(pref).or_insert((0, 0));
        e.0 += 1;
        e.1 = e.1.saturating_add(*bytes);
    }
    let denom = total_bytes.max(1) as f64;
    let mut out: Vec<RedisPrefixMemoryEntryDto> = agg
        .into_iter()
        .map(|(prefix, (key_count, estimated_bytes))| RedisPrefixMemoryEntryDto {
            prefix,
            key_count,
            estimated_bytes,
            pct: round2((estimated_bytes as f64 / denom) * 100.0),
        })
        .collect();
    out.sort_by(|a, b| {
        b.estimated_bytes
            .cmp(&a.estimated_bytes)
            .then_with(|| b.key_count.cmp(&a.key_count))
            .then_with(|| a.prefix.cmp(&b.prefix))
    });
    out.truncate(30);
    out
}

fn quote_redis_arg(arg: &str) -> String {
    if arg.is_empty()
        || arg
            .chars()
            .any(|c| c.is_whitespace() || c == '"' || c == '\'' || c == '\\' || c.is_control())
    {
        let escaped = arg
            .replace('\\', "\\\\")
            .replace('"', "\\\"")
            .replace('\n', "\\n")
            .replace('\r', "\\r");
        format!("\"{escaped}\"")
    } else {
        arg.to_string()
    }
}

pub async fn redis_inspect_cluster_and_memory(
    state: &AppState,
    profile_id: String,
    db_index: u32,
    sample_keys: usize,
    publish_channel: Option<String>,
    publish_message: Option<String>,
) -> Result<RedisClusterAndMemoryDto, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if !matches!(profile.db_type, DbEngineType::Redis) {
        return Err(format!(
            "当前连接引擎为 {}，仅 Redis 连接支持集群槽位与大 Key 内存分析",
            profile.db_type.as_pacer_db_type()
        ));
    }

    let db_label = format!("db{db_index}");
    let eff_sample = if sample_keys == 0 {
        300
    } else {
        sample_keys.clamp(1, 2_000)
    };

    // 1. Inspect CLUSTER NODES (best-effort; standalone Redis gracefully returns is_cluster=false)
    let (is_cluster, cluster_nodes, total_slots_covered) = match run_collect_rows_capped(
        &backend,
        Some(&db_label),
        "CLUSTER NODES",
        10,
        10,
    )
    .await
    {
        Ok((_, rows)) => {
            let raw_text = rows
                .first()
                .map(|r| get_ci(r, "result"))
                .unwrap_or_default();
            let (nodes, covered) = parse_redis_cluster_nodes(&raw_text);
            (!nodes.is_empty(), nodes, covered)
        }
        Err(_) => (false, Vec::new(), 0),
    };

    // 2. Non-blocking SCAN sampling
    let mut sampled_keys: Vec<String> = Vec::new();
    let mut seen_keys: HashSet<String> = HashSet::new();
    let mut cursor = "0".to_string();

    for _ in 0..32 {
        let cmd = format!("SCAN {cursor} COUNT 100");
        let Ok((_, rows)) =
            run_collect_rows_capped(&backend, Some(&db_label), &cmd, 500, 10).await
        else {
            break;
        };
        let mut next_cursor = "0".to_string();
        for r in &rows {
            if let Some(c) = get_ci_opt(r, "cursor") {
                next_cursor = c;
            }
            if let Some(k) = get_ci_opt(r, "key") {
                if seen_keys.insert(k.clone()) {
                    sampled_keys.push(k);
                    if sampled_keys.len() >= eff_sample {
                        break;
                    }
                }
            }
        }
        cursor = next_cursor;
        if cursor == "0" || sampled_keys.len() >= eff_sample {
            break;
        }
    }

    // 3. Per-key MEMORY USAGE + TYPE + TTL inspection
    let mut prefix_input: Vec<(String, u64)> = Vec::with_capacity(sampled_keys.len());
    let mut big_keys: Vec<RedisBigKeyEntryDto> = Vec::with_capacity(sampled_keys.len());
    let mut total_estimated_bytes = 0u64;

    for key in &sampled_keys {
        let qk = quote_redis_arg(key);
        let key_type = run_collect_rows_capped(
            &backend,
            Some(&db_label),
            &format!("TYPE {qk}"),
            1,
            5,
        )
        .await
        .ok()
        .and_then(|(_, rows)| rows.first().and_then(|r| get_ci_opt(r, "result")))
        .unwrap_or_else(|| "unknown".to_string());

        let ttl_seconds = run_collect_rows_capped(
            &backend,
            Some(&db_label),
            &format!("TTL {qk}"),
            1,
            5,
        )
        .await
        .ok()
        .and_then(|(_, rows)| {
            rows.first()
                .and_then(|r| get_ci(r, "result").parse::<i64>().ok())
        })
        .unwrap_or(-1);

        let est_bytes = match run_collect_rows_capped(
            &backend,
            Some(&db_label),
            &format!("MEMORY USAGE {qk} SAMPLES 5"),
            1,
            5,
        )
        .await
        {
            Ok((_, rows)) => rows
                .first()
                .and_then(|r| get_ci(r, "result").parse::<u64>().ok())
                .unwrap_or(0),
            Err(_) => {
                // Fallback for older Redis instances without MEMORY USAGE
                let fallback_cmd = match key_type.as_str() {
                    "string" => Some(format!("STRLEN {qk}")),
                    "hash" => Some(format!("HLEN {qk}")),
                    "list" => Some(format!("LLEN {qk}")),
                    "set" => Some(format!("SCARD {qk}")),
                    "zset" => Some(format!("ZCARD {qk}")),
                    _ => None,
                };
                if let Some(fc) = fallback_cmd {
                    run_collect_rows_capped(&backend, Some(&db_label), &fc, 1, 5)
                        .await
                        .ok()
                        .and_then(|(_, rows)| {
                            rows.first()
                                .and_then(|r| get_ci(r, "result").parse::<u64>().ok())
                        })
                        .map(|n| {
                            if key_type == "string" {
                                n.saturating_add(64)
                            } else {
                                n.saturating_mul(64).saturating_add(64)
                            }
                        })
                        .unwrap_or(64)
                } else {
                    64
                }
            }
        };

        total_estimated_bytes = total_estimated_bytes.saturating_add(est_bytes);
        prefix_input.push((key.clone(), est_bytes));
        big_keys.push(RedisBigKeyEntryDto {
            key: key.clone(),
            key_type,
            estimated_bytes: est_bytes,
            ttl_seconds,
        });
    }

    let prefix_stats = aggregate_redis_prefix_stats(&prefix_input);
    big_keys.sort_by(|a, b| {
        b.estimated_bytes
            .cmp(&a.estimated_bytes)
            .then_with(|| a.key.cmp(&b.key))
    });
    big_keys.truncate(20);

    // 4. Optional Pub/Sub PUBLISH
    let mut published_receivers = None;
    if let (Some(ch), Some(msg)) = (
        publish_channel.as_deref().map(str::trim).filter(|s| !s.is_empty()),
        publish_message.as_deref(),
    ) {
        if is_profile_read_only(&profile) {
            return Err("当前 Redis 连接处于只读模式，禁止执行 PUBLISH 发布消息".to_string());
        }
        let pub_cmd = format!("PUBLISH {} {}", quote_redis_arg(ch), quote_redis_arg(msg));
        let (_, pub_rows) =
            run_collect_rows_capped(&backend, Some(&db_label), &pub_cmd, 1, 10)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
        let receivers = pub_rows
            .first()
            .and_then(|r| get_ci(r, "result").parse::<i64>().ok())
            .unwrap_or(0);
        published_receivers = Some(receivers);
    }

    let cluster_desc = if is_cluster {
        format!(
            "集群模式（{} 节点，已覆盖 {total_slots_covered}/{REDIS_CLUSTER_SLOT_TOTAL} 槽位）",
            cluster_nodes.len()
        )
    } else {
        "单机/主从模式".to_string()
    };
    let pub_desc = published_receivers
        .map(|n| format!("；Pub/Sub 消息已投递至 {n} 个订阅者"))
        .unwrap_or_default();
    let summary = format!(
        "Redis 巡检完成（{cluster_desc}）：非阻塞采样 {} 个 Key，估算占用 {:.2} KB，识别 {} 个前缀分组{pub_desc}",
        sampled_keys.len(),
        total_estimated_bytes as f64 / 1024.0,
        prefix_stats.len()
    );

    Ok(RedisClusterAndMemoryDto {
        is_cluster,
        total_slots_covered,
        cluster_nodes,
        sampled_key_count: sampled_keys.len(),
        total_estimated_bytes,
        prefix_stats,
        big_keys,
        published_receivers,
        summary,
    })
}

// ============================================================================
// Comprehensive Unit Tests
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands;
    use pacer_io::StreamingExportWriter;

    #[test]
    fn test_compute_data_profile_percentiles_histogram_and_patterns() {
        let cols = vec![
            "amount".to_string(),
            "email".to_string(),
            "status".to_string(),
        ];
        let mut rows = Vec::new();
        for i in 1..=20 {
            let mut m = BTreeMap::new();
            m.insert("amount".to_string(), json!(i as f64 * 10.0));
            if i % 5 == 0 {
                m.insert("email".to_string(), Value::Null);
            } else {
                m.insert("email".to_string(), json!(format!("user{i}@corp.cn")));
            }
            m.insert(
                "status".to_string(),
                json!(if i <= 14 { "PAID" } else { "PENDING" }),
            );
            rows.push(m);
        }

        let res = compute_data_profile_from_rows("orders".to_string(), &cols, &rows, 12);
        assert_eq!(res.sampled_rows, 20);
        assert_eq!(res.columns.len(), 3);

        // Numeric column: 10..=200 step 10 -> avg=105, p50=105, p95=190.5, 10 equal-width buckets
        let amt = &res.columns[0];
        assert_eq!(amt.inferred_type, "integer");
        assert_eq!(amt.null_count, 0);
        assert_eq!(amt.distinct_count, 20);
        assert_eq!(amt.min_value.as_deref(), Some("10"));
        assert_eq!(amt.max_value.as_deref(), Some("200"));
        assert_eq!(amt.avg_value, Some(105.0));
        assert_eq!(amt.p50_value, Some(105.0));
        assert_eq!(amt.p95_value, Some(190.5));
        assert_eq!(amt.top_values.len(), 10);
        assert_eq!(
            amt.top_values.iter().map(|b| b.count).sum::<usize>(),
            20
        );

        // Email column: 4 nulls (20%), pattern = EMAIL
        let email = &res.columns[1];
        assert_eq!(email.inferred_type, "string");
        assert_eq!(email.null_count, 4);
        assert_eq!(email.null_pct, 20.0);
        assert_eq!(email.top_pattern.as_deref(), Some("EMAIL"));
        assert!(email.min_len.unwrap() >= 13);

        // Categorical status column: PAID 14 (70%), PENDING 6 (30%)
        let status = &res.columns[2];
        assert_eq!(status.distinct_count, 2);
        assert_eq!(status.top_values[0].label, "PAID");
        assert_eq!(status.top_values[0].count, 14);
        assert_eq!(status.top_values[0].pct, 70.0);
    }

    #[test]
    fn test_blocking_tree_root_detection_and_downstream_count() {
        let sessions = vec![
            RawBlockingSession {
                session_id: "101".to_string(),
                blocking_session_id: None,
                user_name: Some("root".to_string()),
                host: Some("10.0.0.1".to_string()),
                db_name: Some("shop".to_string()),
                state: Some("Updating".to_string()),
                wait_event: None,
                wait_seconds: 0.0,
                sql_preview: "UPDATE accounts SET balance = balance - 10 WHERE id = 1".to_string(),
            },
            RawBlockingSession {
                session_id: "102".to_string(),
                blocking_session_id: Some("101".to_string()),
                user_name: Some("app".to_string()),
                host: None,
                db_name: Some("shop".to_string()),
                state: Some("LOCK WAIT".to_string()),
                wait_event: Some("row_lock".to_string()),
                wait_seconds: 12.5,
                sql_preview: "UPDATE accounts SET balance = balance + 5 WHERE id = 1".to_string(),
            },
            RawBlockingSession {
                session_id: "103".to_string(),
                blocking_session_id: Some("102".to_string()),
                user_name: Some("app".to_string()),
                host: None,
                db_name: Some("shop".to_string()),
                state: Some("LOCK WAIT".to_string()),
                wait_event: Some("row_lock".to_string()),
                wait_seconds: 8.0,
                sql_preview: "SELECT * FROM accounts WHERE id = 1 FOR UPDATE".to_string(),
            },
            RawBlockingSession {
                session_id: "104".to_string(),
                blocking_session_id: Some("101".to_string()),
                user_name: Some("app".to_string()),
                host: None,
                db_name: Some("shop".to_string()),
                state: Some("LOCK WAIT".to_string()),
                wait_event: Some("row_lock".to_string()),
                wait_seconds: 6.0,
                sql_preview: "DELETE FROM accounts WHERE id = 1".to_string(),
            },
        ];

        let (nodes, roots, blocked) = build_blocking_tree_nodes(sessions);
        assert_eq!(roots, 1);
        assert_eq!(blocked, 3);
        let n101 = nodes.iter().find(|n| n.session_id == "101").unwrap();
        assert!(n101.is_root_blocker);
        assert_eq!(n101.depth, 0);
        assert_eq!(n101.downstream_blocked_count, 3);

        let n102 = nodes.iter().find(|n| n.session_id == "102").unwrap();
        assert!(!n102.is_root_blocker);
        assert_eq!(n102.depth, 1);
        assert_eq!(n102.downstream_blocked_count, 1);

        let n103 = nodes.iter().find(|n| n.session_id == "103").unwrap();
        assert_eq!(n103.depth, 2);
        assert_eq!(n103.downstream_blocked_count, 0);
    }

    #[test]
    fn test_parse_innodb_deadlock_status_extracts_transactions_and_victim() {
        let sample = r#"
=====================================
2026-04-01 10:23:45 0x7f8811223344 INNODB MONITOR OUTPUT
=====================================
------------------------
LATEST DETECTED DEADLOCK
------------------------
2026-04-01 10:23:45 0x7f8811223344
*** (1) TRANSACTION:
TRANSACTION 4219801, ACTIVE 3 sec starting index read
mysql tables in use 1, locked 1
LOCK WAIT 2 lock struct(s), heap size 1128, 1 row lock(s)
MySQL thread id 88, OS thread handle 14022, query id 501 localhost app updating
UPDATE orders SET status = 'PAID' WHERE id = 2
*** (1) HOLDS THE LOCK(S):
RECORD LOCKS space id 12 page no 4 n bits 72 index PRIMARY of table `shop`.`orders` trx id 4219801 lock_mode X locks rec but not gap
*** (1) WAITING FOR THIS LOCK TO BE GRANTED:
RECORD LOCKS space id 12 page no 4 n bits 72 index PRIMARY of table `shop`.`orders` trx id 4219801 lock_mode X waiting
*** (2) TRANSACTION:
TRANSACTION 4219802, ACTIVE 2 sec starting index read
mysql tables in use 1, locked 1
MySQL thread id 91, OS thread handle 14023, query id 502 localhost app updating
UPDATE orders SET status = 'CANCELLED' WHERE id = 1
*** (2) HOLDS THE LOCK(S):
RECORD LOCKS space id 12 page no 4 n bits 72 index PRIMARY of table `shop`.`orders` trx id 4219802 lock_mode X locks rec but not gap
*** (2) WAITING FOR THIS LOCK TO BE GRANTED:
RECORD LOCKS space id 12 page no 4 n bits 72 index PRIMARY of table `shop`.`orders` trx id 4219802 lock_mode X waiting
*** WE ROLL BACK TRANSACTION (2)
------------
TRANSACTIONS
------------
Trx id counter 4219900
"#;
        let cycles = parse_innodb_deadlock_status(sample);
        assert_eq!(cycles.len(), 1);
        let c = &cycles[0];
        assert_eq!(c.detected_at.as_deref(), Some("2026-04-01 10:23:45"));
        assert_eq!(c.transactions.len(), 2);
        assert_eq!(c.transactions[0].tx_id, "4219801");
        assert_eq!(c.transactions[0].thread_id.as_deref(), Some("88"));
        assert!(c.transactions[0].sql_text.contains("UPDATE orders SET status = 'PAID'"));
        assert!(!c.transactions[0].is_victim);

        assert_eq!(c.transactions[1].tx_id, "4219802");
        assert_eq!(c.transactions[1].thread_id.as_deref(), Some("91"));
        assert!(c.transactions[1].is_victim);
        assert!(c.transactions[1].lock_detail.contains("[HOLD]"));
        assert!(c.transactions[1].lock_detail.contains("[WAIT]"));
    }

    #[tokio::test]
    async fn test_cross_instance_federated_sql_join_and_readonly_guard() {
        let dir = std::env::temp_dir().join(format!("pacer_fed_test_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo1 = commands::create_demo_sqlite_connection(&state, Some("Fed-A".to_string()))
            .await
            .unwrap();
        let demo2 = commands::create_demo_sqlite_connection(&state, Some("Fed-B".to_string()))
            .await
            .unwrap();

        let sources = vec![
            FederationSourceSpecDto {
                alias: "cust".to_string(),
                profile_id: demo1.id.clone(),
                db_name: "main".to_string(),
                table_or_sql: "customers".to_string(),
                limit: Some(100),
            },
            FederationSourceSpecDto {
                alias: "ord".to_string(),
                profile_id: demo2.id.clone(),
                db_name: "main".to_string(),
                table_or_sql: "SELECT id, customer_id, status FROM orders".to_string(),
                limit: Some(100),
            },
        ];

        // Write SQL MUST be rejected by read-only guard
        let err = execute_cross_instance_federated_sql(
            &state,
            sources.clone(),
            "DELETE FROM cust WHERE id = 1".to_string(),
            50,
        )
        .await
        .expect_err("write federated SQL must be rejected");
        assert!(err.contains("只读"));

        // Cross-instance JOIN + GROUP BY succeeds in isolated in-memory SQLite
        let out = execute_cross_instance_federated_sql(
            &state,
            sources,
            "SELECT c.id AS customer_id, c.full_name, COUNT(o.id) AS order_cnt \
             FROM cust c JOIN ord o ON c.id = o.customer_id \
             GROUP BY c.id, c.full_name ORDER BY order_cnt DESC"
                .to_string(),
            20,
        )
        .await
        .expect("federated JOIN should succeed");
        assert!(!out.rows.is_empty());
        assert_eq!(out.columns, vec!["customer_id", "full_name", "order_cnt"]);
        assert!(*out.source_row_counts.get("cust").unwrap() > 0);
        assert!(*out.source_row_counts.get("ord").unwrap() > 0);

        // Pushdown planner test: single-source WHERE predicate & column projection + LEFT JOIN safety
        let mut engines = HashMap::new();
        engines.insert("cust".to_string(), DbEngineType::MySql);
        engines.insert("ord".to_string(), DbEngineType::PostgreSql);
        let plan = extract_federation_pushdown_plan(
            "SELECT c.id, c.full_name, o.status, ROW_NUMBER() OVER (PARTITION BY c.id ORDER BY o.id DESC) AS rn \
             FROM cust c LEFT JOIN ord o ON c.id = o.customer_id \
             WHERE c.country = 'CN' AND o.status = 'PAID'",
            &["cust".to_string(), "ord".to_string()],
            &engines,
        );
        let cust_pd = plan.get("cust").expect("cust pushdown plan");
        assert!(cust_pd
            .columns
            .as_ref()
            .unwrap()
            .contains(&"country".to_string()));
        assert!(cust_pd
            .predicates
            .iter()
            .any(|p| p.contains("`country` = 'CN'")));
        // `ord` is on the nullable side of LEFT JOIN so WHERE o.status = 'PAID' must NOT be pushed down!
        let ord_pd = plan.get("ord").expect("ord pushdown plan");
        assert!(
            ord_pd.predicates.is_empty(),
            "LEFT JOIN right-side predicate must not be pushed down: {:?}",
            ord_pd.predicates
        );

        // E2E Federated WITH CTE + UNION ALL + Window Function + remote WHERE pushdown
        let pushed_sources = vec![
            FederationSourceSpecDto {
                alias: "cust".to_string(),
                profile_id: demo1.id.clone(),
                db_name: "main".to_string(),
                table_or_sql: "customers".to_string(),
                limit: Some(100),
            },
            FederationSourceSpecDto {
                alias: "ord".to_string(),
                profile_id: demo2.id.clone(),
                db_name: "main".to_string(),
                table_or_sql: "orders".to_string(),
                limit: Some(100),
            },
        ];
        let cte_out = execute_cross_instance_federated_sql(
            &state,
            pushed_sources.clone(),
            "WITH joined AS ( \
                SELECT c.id AS cid, c.full_name, o.status, o.total_amount AS amount FROM cust c JOIN ord o ON c.id = o.customer_id \
             ), \
             combined AS ( \
                SELECT cid, full_name, status, amount, 'live' AS src FROM joined \
                UNION ALL \
                SELECT cid, full_name, status, amount, 'mirror' AS src FROM joined \
             ) \
             SELECT cid, full_name, src, amount, \
                    ROW_NUMBER() OVER (PARTITION BY cid ORDER BY amount DESC) AS rn \
             FROM combined ORDER BY cid ASC, rn ASC"
                .to_string(),
            50,
        )
        .await
        .expect("federated CTE + UNION ALL + Window should succeed");
        assert!(!cte_out.rows.is_empty());
        assert_eq!(cte_out.columns, vec!["cid", "full_name", "src", "amount", "rn"]);

        let pushed_out = execute_cross_instance_federated_sql(
            &state,
            pushed_sources,
            "SELECT c.id, c.full_name, o.status FROM cust c JOIN ord o ON c.id = o.customer_id WHERE c.country = 'CN'"
                .to_string(),
            50,
        )
        .await
        .expect("federated query with single-source WHERE pushdown should succeed");
        assert!(!pushed_out.rows.is_empty());
        assert!(pushed_out.summary.contains("下推"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_migration_assessment_oracle_to_pg_and_tidb_and_mysql_to_pg() {
        let oracle_sql = r#"
CREATE TABLE emp (
  id NUMBER(19) PRIMARY KEY,
  name VARCHAR2(100) NOT NULL,
  bio CLOB,
  created_at DATE DEFAULT SYSDATE
);
SELECT NVL(name, 'N/A'), DECODE(status, 1, 'OK', 'ERR')
FROM emp
WHERE ROWNUM <= 10
START WITH manager_id IS NULL
CONNECT BY PRIOR id = manager_id;
"#;
        let pg_rep = assess_sql_migration_compatibility_pure("oracle", "postgresql", oracle_sql);
        assert_eq!(pg_rep.source_dialect, "oracle");
        assert_eq!(pg_rep.target_dialect, "postgresql");
        assert!(pg_rep.compatibility_score < 85);
        assert!(pg_rep.rewritten_sql.contains("NUMERIC(19)"));
        assert!(pg_rep.rewritten_sql.contains("VARCHAR(100)"));
        assert!(pg_rep.rewritten_sql.contains("TEXT"));
        assert!(pg_rep.rewritten_sql.contains("CURRENT_TIMESTAMP"));
        assert!(pg_rep.rewritten_sql.contains("COALESCE("));
        assert!(pg_rep.issues.iter().any(|i| i.construct == "CONNECT BY" && i.severity == "error"));
        assert!(pg_rep.issues.iter().any(|i| i.construct == "ROWNUM"));
        assert!(pg_rep.issues.iter().any(|i| i.construct == "DECODE()"));

        let tidb_rep = assess_sql_migration_compatibility_pure("oracle", "tidb", oracle_sql);
        assert!(tidb_rep.rewritten_sql.contains("DECIMAL(19)"));
        assert!(tidb_rep.rewritten_sql.contains("LONGTEXT"));
        assert!(tidb_rep.rewritten_sql.contains("NOW()"));

        let mysql_ddl = "CREATE TABLE `orders` (\n  `id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,\n  `created_at` DATETIME\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;";
        let mysql_to_pg = assess_sql_migration_compatibility_pure("mysql", "postgresql", mysql_ddl);
        assert!(mysql_to_pg.rewritten_sql.contains("\"orders\""));
        assert!(mysql_to_pg
            .rewritten_sql
            .contains("GENERATED BY DEFAULT AS IDENTITY"));
        assert!(mysql_to_pg.rewritten_sql.contains("TIMESTAMP"));
        assert!(!mysql_to_pg.rewritten_sql.contains("ENGINE=InnoDB"));
    }

    #[test]
    fn test_topological_sort_fk_and_pareto_distribution_skew() {
        let tables = vec![
            "order_items".to_string(),
            "orders".to_string(),
            "customers".to_string(),
            "products".to_string(),
        ];
        let mut deps = BTreeMap::new();
        deps.insert("orders".to_string(), vec!["customers".to_string()]);
        deps.insert(
            "order_items".to_string(),
            vec!["orders".to_string(), "products".to_string()],
        );
        // Self-reference should not trigger false cycle
        deps.insert("customers".to_string(), vec!["customers".to_string()]);

        let (ordered, cyclic) = topological_sort_tables(&tables, &deps);
        assert!(cyclic.is_empty());
        let pos = |t: &str| ordered.iter().position(|x| x == t).unwrap();
        assert!(pos("customers") < pos("orders"));
        assert!(pos("orders") < pos("order_items"));
        assert!(pos("products") < pos("order_items"));

        // Verify Pareto 80/20 skew vs Uniform over pool of 100 parents
        let mut rng = SeedPrng::from_seed(20260401);
        let mut hot_hits = 0usize;
        let samples = 2_000usize;
        for _ in 0..samples {
            if sample_parent_key_index(100, "pareto", &mut rng) < 20 {
                hot_hits += 1;
            }
        }
        assert!(
            hot_hits > 1_450 && hot_hits < 1_750,
            "expected ~80% Pareto hits in top 20% pool, got {hot_hits}/{samples}"
        );
    }

    #[tokio::test]
    async fn test_seed_multi_table_fk_data_dry_run_and_commit_on_demo_sqlite() {
        let dir = std::env::temp_dir().join(format!("pacer_seed_fk_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Make demo writable for real commit test
        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == demo.id) {
                if let ConnectionMode::Direct(ref mut d) = p.mode {
                    d.read_only = false;
                }
            }
        }
        let _ = commands::disconnect_connection_cmd(&state, demo.id.clone()).await;

        let specs = vec![
            MultiTableSeedTableSpecDto {
                table_name: "orders".to_string(),
                row_count: Some(6),
            },
            MultiTableSeedTableSpecDto {
                table_name: "customers".to_string(),
                row_count: Some(3),
            },
        ];

        // 1. Dry-run orders parents first and returns preview INSERTs
        let dry = seed_multi_table_fk_data(
            &state,
            demo.id.clone(),
            "main".to_string(),
            specs.clone(),
            3,
            "pareto".to_string(),
            true,
        )
        .await
        .expect("dry run seed");
        assert!(dry.dry_run);
        assert_eq!(dry.ordered_tables, vec!["customers", "orders"]);
        assert_eq!(dry.inserted_counts.get("customers"), Some(&3));
        assert_eq!(dry.inserted_counts.get("orders"), Some(&6));
        assert!(!dry.preview_statements.is_empty());

        // 2. Real transactional insert succeeds cleanly with FK referential integrity
        let live = seed_multi_table_fk_data(
            &state,
            demo.id.clone(),
            "main".to_string(),
            specs,
            3,
            "pareto".to_string(),
            false,
        )
        .await
        .expect("live multi-table seed");
        assert!(!live.dry_run);
        assert_eq!(live.inserted_counts.get("customers"), Some(&3));
        assert_eq!(live.inserted_counts.get("orders"), Some(&6));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_redis_cluster_16384_slot_parser_and_prefix_aggregation() {
        let cluster_out = "\
node-m1 10.0.0.1:7001@17001 myself,master - 0 1700000000 1 connected 0-5460\n\
node-m2 10.0.0.2:7002@17002 master - 0 1700000000 2 connected 5461-10922 [5461->-node-m3]\n\
node-m3 10.0.0.3:7003@17003 master - 0 1700000000 3 connected 10923-16383\n\
node-r1 10.0.0.4:7004@17004 slave node-m1 0 1700000000 4 connected\n";
        let (nodes, covered) = parse_redis_cluster_nodes(cluster_out);
        assert_eq!(covered, 16_384);
        assert_eq!(nodes.len(), 4);
        assert_eq!(nodes.iter().filter(|n| n.role == "master").count(), 3);
        let r1 = nodes.iter().find(|n| n.node_id == "node-r1").unwrap();
        assert_eq!(r1.role, "replica");
        assert_eq!(r1.master_id.as_deref(), Some("node-m1"));
        assert_eq!(r1.slot_count, 0);

        let stats = aggregate_redis_prefix_stats(&[
            ("session:1".to_string(), 300),
            ("session:2".to_string(), 500),
            ("cart:u1".to_string(), 200),
        ]);
        assert_eq!(stats[0].prefix, "session:*");
        assert_eq!(stats[0].key_count, 2);
        assert_eq!(stats[0].estimated_bytes, 800);
        assert_eq!(stats[0].pct, 80.0);
    }

    #[test]
    fn test_ssrf_guard_and_serverless_response_parsers() {
        // Blocked cloud metadata & private/loopback URLs
        assert!(validate_remote_lakehouse_url("http://169.254.169.254/latest/meta-data/").is_err());
        assert!(validate_remote_lakehouse_url("http://100.100.100.200/latest/meta-data/").is_err());
        assert!(validate_remote_lakehouse_url("http://metadata.google.internal/computeMetadata/v1/").is_err());
        assert!(validate_remote_lakehouse_url("http://127.0.0.1:8080/secret.parquet").is_err());
        assert!(validate_remote_lakehouse_url("http://10.0.0.5/internal.csv").is_err());
        assert!(validate_remote_lakehouse_url("http://192.168.1.10/data.parquet").is_err());
        assert!(validate_remote_lakehouse_url("http://[::1]/data.csv").is_err());
        assert!(validate_remote_lakehouse_url("file:///etc/passwd").is_err());
        assert!(validate_remote_lakehouse_url("https://user:pass@example.com/a.parquet").is_err());

        // Allowed public HTTPS & libsql:// endpoints
        assert!(validate_remote_lakehouse_url("https://bucket.s3.amazonaws.com/sales.parquet").is_ok());
        let libsql = validate_remote_lakehouse_url("libsql://my-db-org.turso.io").unwrap();
        assert_eq!(libsql.scheme(), "https");

        // Turso pipeline response parser
        let turso_json = json!({
            "results": [{
                "type": "ok",
                "response": {
                    "type": "execute",
                    "result": {
                        "cols": [{"name": "id"}, {"name": "title"}, {"name": "score"}],
                        "rows": [[
                            {"type": "integer", "value": "42"},
                            {"type": "text", "value": "hello"},
                            {"type": "float", "value": 9.5}
                        ]]
                    }
                }
            }]
        });
        let (tcols, trows) = parse_turso_pipeline_response(&turso_json, 10).unwrap();
        assert_eq!(tcols, vec!["id", "title", "score"]);
        assert_eq!(trows[0]["id"], json!(42));
        assert_eq!(trows[0]["title"], json!("hello"));
        assert_eq!(trows[0]["score"], json!(9.5));

        // Cloudflare D1 response parser
        let d1_json = json!({
            "success": true,
            "result": [{
                "results": [
                    { "id": 1, "name": "edge-user" },
                    { "id": 2, "name": "d1-user" }
                ]
            }]
        });
        let (dcols, drows) = parse_cloudflare_d1_response(&d1_json, 10).unwrap();
        assert_eq!(dcols.len(), 2);
        assert_eq!(drows.len(), 2);
        assert_eq!(drows[1]["name"], json!("d1-user"));
    }

    #[tokio::test]
    async fn test_remote_parquet_and_csv_bytes_query_via_pacer_io() {
        let dir = std::env::temp_dir().join(format!("pacer_pq_lake_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();

        // Build a genuine Parquet file using pacer-io, read its bytes, and query via SQL!
        let pq_path = dir.join("sales.parquet");
        let cols = vec!["region".to_string(), "amount".to_string()];
        let mut pw = StreamingExportWriter::create(&pq_path, IoFormat::Parquet, None, false).unwrap();
        pw.write_header(&cols).unwrap();
        pw.write_row(vec![json!("CN"), json!(100)]).unwrap();
        pw.write_row(vec![json!("CN"), json!(250)]).unwrap();
        pw.write_row(vec![json!("US"), json!(180)]).unwrap();
        pw.finish().unwrap();
        let pq_bytes = std::fs::read(&pq_path).unwrap();

        let (qcols, qrows) = query_remote_file_bytes_via_pacer_io(
            pq_bytes,
            IoFormat::Parquet,
            "SELECT region, SUM(amount) AS total_amt FROM data GROUP BY region ORDER BY total_amt DESC",
            10,
        )
        .await
        .expect("parquet SQL query");
        assert_eq!(qcols, vec!["region", "total_amt"]);
        assert_eq!(qrows.len(), 2);
        assert_eq!(qrows[0]["region"], json!("CN"));
        assert_eq!(qrows[0]["total_amt"], json!(350));

        // CSV bytes query
        let csv_bytes = b"dept,salary\neng,200\neng,300\nsales,150\n".to_vec();
        let (_, crows) = query_remote_file_bytes_via_pacer_io(
            csv_bytes,
            IoFormat::Csv,
            "SELECT dept, AVG(salary) AS avg_sal FROM data GROUP BY dept ORDER BY avg_sal DESC",
            10,
        )
        .await
        .expect("csv SQL query");
        assert_eq!(crows[0]["dept"], json!("eng"));
        assert_eq!(crows[0]["avg_sal"], json!(250.0));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_profile_table_data_and_lock_tree_e2e_on_demo_sqlite() {
        let dir = std::env::temp_dir().join(format!("pacer_prof_e2e_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let prof = profile_table_data(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "customers".to_string(),
            true,
            1000,
        )
        .await
        .expect("profile customers");
        assert!(prof.sampled_rows > 0);
        assert!(!prof.columns.is_empty());

        let lock_res = analyze_lock_blocking_tree(&state, demo.id.clone())
            .await
            .expect("lock tree on sqlite");
        assert_eq!(lock_res.engine, "sqlite");
        assert_eq!(lock_res.root_blocker_count, 0);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
