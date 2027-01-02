use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};
use std::io::{Read, Seek, SeekFrom};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::sync::{Arc, Mutex as StdMutex, OnceLock};
use std::time::{Duration, Instant};

use chrono::{DateTime, Datelike, Local, NaiveDate, Timelike, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sqlparser::ast::{
    BinaryOperator, Expr, GroupByExpr, JoinConstraint, OrderByExpr, Query, Select, SetExpr,
    Statement, TableFactor, TableWithJoins, Value as SqlAstValue,
};
use sqlparser::parser::Parser;
use tokio::sync::{mpsc, Semaphore};
use tokio::task::JoinSet;
use uuid::Uuid;

use pacer_core::files::{canonicalize_existing_path, reject_traversal_components};
use pacer_core::{
    write_atomic_restricted_file, ColumnMeta, ConnectionMode, ConnectionProfile, DbBackend,
    DbEngineType, DirectConfig, ForeignKeyMeta, IndexMeta, QueryChunk, QueryReq,
    SshConfigHostEntryDto, TableMeta,
};
use pacer_dbeaver_io::{
    build_sql_dump_footer, build_sql_dump_header, sanitize_sql_comment_value,
    write_sql_dump_insert_batch, write_sql_dump_table_header, SqlDumpFormatOptions,
};
pub use pacer_drivers::{
    DownloadableJdbcDriverDto, DownloadedJdbcDriverResultDto, DuckDbMultiFileAliasDto,
    DuckDbMultiFileQueryOutput, DuckDbQueryOutput, EsEndpointResponse, MongoCollectionInfo,
    MongoFindOutput, MongoGridFsFileDto, MongoIndexInfo, MongoMutateOutput,
};
use pacer_drivers::{
    build_unique_file_aliases, mongodb::hmac_sha256, query_multi_tables_in_memory_sqlite,
    query_rows_in_memory_sqlite, sanitize_table_alias, try_query_local_file_via_duckdb_cli,
    try_query_multi_files_via_duckdb_cli, ElasticsearchBackend, InMemoryTableInput, MongoBackend,
};
use pacer_io::{read_all_rows_cancellable, IoFormat, StreamingExportWriter};
use pacer_security::OutputRedactor;
use pacer_sql_ast::{analyze_sql, dialect_for_engine, SqlAccessKind};

use crate::commands::{normalize_display_path, AppState};

const AUTOMATION_TASKS_FILE: &str = "automation_tasks.json";
const AUTOMATION_LOGS_FILE: &str = "automation_logs.json";
const MAX_AUTOMATION_LOGS: usize = 200;

// ============================================================================
// IPC DTOs (Strictly aligned camelCase with ui/src/api/ipc.ts v0.10.22)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FindInDatabaseRequest {
    pub profile_id: String,
    pub db_name: String,
    pub keyword: String,
    pub match_mode: String,
    #[serde(default)]
    pub tables: Option<Vec<String>>,
    #[serde(default)]
    pub max_matches_per_table: Option<usize>,
    #[serde(default)]
    pub max_total_matches: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FindInDatabaseMatchDto {
    pub table_name: String,
    pub column_name: String,
    pub matched_value: String,
    pub row_preview: BTreeMap<String, Value>,
    pub primary_key_where: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FindInDatabaseResultDto {
    pub scanned_tables: usize,
    pub scanned_columns: usize,
    pub duration_ms: u64,
    pub truncated: bool,
    pub matches: Vec<FindInDatabaseMatchDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WholeDbSchemaDiffRequest {
    pub source_profile_id: String,
    pub source_db: String,
    pub target_profile_id: String,
    pub target_db: String,
    #[serde(default)]
    pub tables: Option<Vec<String>>,
    #[serde(default)]
    pub include_indexes: Option<bool>,
    #[serde(default)]
    pub include_foreign_keys: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TableSchemaDiffSummaryDto {
    pub table_name: String,
    pub status: String,
    pub added_columns: Vec<String>,
    pub removed_columns: Vec<String>,
    pub modified_columns: Vec<String>,
    pub index_changes: Vec<String>,
    pub fk_changes: Vec<String>,
    pub sync_statements: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WholeDbSchemaDiffResultDto {
    pub source_db: String,
    pub target_db: String,
    pub total_tables: usize,
    pub only_source_count: usize,
    pub only_target_count: usize,
    pub different_count: usize,
    pub identical_count: usize,
    pub tables: Vec<TableSchemaDiffSummaryDto>,
    pub ordered_sync_statements: Vec<String>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingDataDiffRequest {
    pub source_profile_id: String,
    pub source_db: String,
    pub source_table: String,
    pub target_profile_id: String,
    pub target_db: String,
    pub target_table: String,
    #[serde(default)]
    pub key_columns: Option<Vec<String>>,
    #[serde(default)]
    pub chunk_size: Option<usize>,
    #[serde(default)]
    pub max_rows: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingDataDiffRowDto {
    pub kind: String,
    pub key_label: String,
    pub changed_columns: Vec<String>,
    pub source_row: Option<BTreeMap<String, Value>>,
    pub target_row: Option<BTreeMap<String, Value>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingDataDiffResultDto {
    pub compared_source_rows: usize,
    pub compared_target_rows: usize,
    pub insert_count: usize,
    pub update_count: usize,
    pub delete_count: usize,
    pub identical_count: usize,
    pub truncated: bool,
    pub duration_ms: u64,
    pub sample_diffs: Vec<StreamingDataDiffRowDto>,
    pub sync_statements: Vec<String>,
    pub rollback_statements: Vec<String>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MockDataColumnRuleDto {
    pub column_name: String,
    pub generator: String,
    #[serde(default)]
    pub min: Option<f64>,
    #[serde(default)]
    pub max: Option<f64>,
    #[serde(default)]
    pub options: Option<Vec<String>>,
    #[serde(default)]
    pub pattern: Option<String>,
    #[serde(default)]
    pub null_rate: Option<f64>,
    #[serde(default)]
    pub fk_table: Option<String>,
    #[serde(default)]
    pub fk_column: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MockDataInsertRequest {
    pub profile_id: String,
    pub db_name: String,
    pub table_name: String,
    pub row_count: usize,
    #[serde(default)]
    pub batch_size: Option<usize>,
    pub rules: Vec<MockDataColumnRuleDto>,
    #[serde(default)]
    pub preview_only: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MockDataInsertResultDto {
    pub inserted_rows: usize,
    pub failed_batches: usize,
    pub duration_ms: u64,
    pub preview_rows: Vec<BTreeMap<String, Value>>,
    pub sample_sql: Vec<String>,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbUserPrivilegeDto {
    pub username: String,
    pub host: Option<String>,
    pub roles: Vec<String>,
    pub is_superuser: bool,
    pub locked: bool,
    pub grants: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExecuteDbPrivilegeSqlResultDto {
    pub executed: usize,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbTriggerDto {
    pub name: String,
    pub table_name: String,
    pub timing: String,
    pub event: String,
    pub definition: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbEventDto {
    pub name: String,
    pub schedule: String,
    pub status: String,
    pub definition: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbSequenceDto {
    pub name: String,
    pub current_value: Option<String>,
    pub increment_by: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbPartitionDto {
    pub table_name: String,
    pub partition_name: String,
    pub method: Option<String>,
    pub table_rows: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbTableStatDto {
    pub approx_rows: Option<u64>,
    pub data_bytes: Option<u64>,
    pub comment: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DbExtraObjectsDto {
    pub triggers: Vec<DbTriggerDto>,
    pub events: Vec<DbEventDto>,
    pub sequences: Vec<DbSequenceDto>,
    pub partitions: Vec<DbPartitionDto>,
    pub table_stats: BTreeMap<String, DbTableStatDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitWorkspaceFileDto {
    pub path: String,
    pub status: String,
    pub staged: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitWorkspaceStatusDto {
    pub is_git_repo: bool,
    pub branch: String,
    pub ahead: usize,
    pub behind: usize,
    pub files: Vec<GitWorkspaceFileDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationTaskDto {
    pub id: String,
    pub name: String,
    pub kind: String,
    pub profile_id: String,
    #[serde(default)]
    pub db_name: Option<String>,
    pub enabled: bool,
    pub schedule_cron: String,
    pub config_json: String,
    #[serde(default)]
    pub last_run_at: Option<String>,
    #[serde(default)]
    pub last_status: Option<String>,
    #[serde(default)]
    pub last_message: Option<String>,
    #[serde(default)]
    pub webhook_url: Option<String>,
    #[serde(default)]
    pub webhook_kind: Option<String>,
    #[serde(default)]
    pub notify_on: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WebhookTestResultDto {
    pub ok: bool,
    pub status: u16,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudAuthTokenRequest {
    pub provider: String,
    pub host: String,
    pub port: u16,
    pub username: String,
    #[serde(default)]
    pub region: Option<String>,
    #[serde(default)]
    pub access_key_id: Option<String>,
    #[serde(default)]
    pub secret_access_key: Option<String>,
    #[serde(default)]
    pub session_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudAuthTokenResultDto {
    pub token: String,
    pub expires_in_secs: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlProfileStageDto {
    pub stage: String,
    pub duration_us: u64,
    pub pct: f64,
    pub category: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlProfileResultDto {
    pub total_duration_us: u64,
    pub rows_returned: usize,
    pub stages: Vec<SqlProfileStageDto>,
    pub explain_rows: Vec<BTreeMap<String, Value>>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IndexAdviceItemDto {
    pub table_name: String,
    pub columns: Vec<String>,
    pub stars: u8,
    pub ddl: String,
    pub reason: String,
    pub estimated_reduction_pct: u8,
    pub kind: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct IndexAdviceResultDto {
    pub items: Vec<IndexAdviceItemDto>,
    pub analyzed_tables: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OlapClusterSnapshotDto {
    pub engine: String,
    pub nodes: Vec<BTreeMap<String, Value>>,
    pub partitions_or_parts: Vec<BTreeMap<String, Value>>,
    pub background_jobs: Vec<BTreeMap<String, Value>>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationRunLogDto {
    pub task_id: String,
    pub started_at: String,
    pub duration_ms: u64,
    pub success: bool,
    pub summary: String,
    pub output_path: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnhancedSqlDumpRequest {
    pub profile_id: String,
    pub db_name: String,
    pub output_path: String,
    #[serde(default)]
    pub tables: Option<Vec<String>>,
    pub mode: String,
    #[serde(default)]
    pub batch_insert_size: Option<usize>,
    #[serde(default)]
    pub gzip: Option<bool>,
    #[serde(default)]
    pub include_drop_table: Option<bool>,
    #[serde(default)]
    pub include_routines: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnhancedSqlDumpResultDto {
    pub output_path: String,
    pub table_count: usize,
    pub row_count: usize,
    pub bytes_written: u64,
    pub compressed: bool,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnhancedSqlRestoreRequest {
    pub profile_id: String,
    pub db_name: String,
    pub file_path: String,
    #[serde(default)]
    pub continue_on_error: Option<bool>,
    #[serde(default)]
    pub use_transaction: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlRestoreErrorDto {
    pub statement_index: usize,
    pub snippet: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EnhancedSqlRestoreResultDto {
    pub executed_statements: usize,
    pub failed_statements: usize,
    pub duration_ms: u64,
    pub errors: Vec<SqlRestoreErrorDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerLockWaitDto {
    pub blocked_session_id: String,
    pub blocking_session_id: String,
    pub blocked_user: Option<String>,
    pub blocking_user: Option<String>,
    pub wait_seconds: f64,
    pub locked_object: Option<String>,
    pub blocked_query: String,
    pub blocking_query: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerVariableDto {
    pub name: String,
    pub value: String,
    pub category: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ServerMonitorSnapshotDto {
    pub captured_at_ms: i64,
    pub engine_key: String,
    pub uptime_seconds: u64,
    pub active_connections: u64,
    pub max_connections: u64,
    pub qps: f64,
    pub tps: f64,
    pub buffer_pool_hit_rate: Option<f64>,
    pub bytes_received_per_sec: Option<f64>,
    pub bytes_sent_per_sec: Option<f64>,
    pub locks: Vec<ServerLockWaitDto>,
    pub variables: Vec<ServerVariableDto>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoFindRequest {
    pub profile_id: String,
    pub db_name: String,
    pub collection: String,
    #[serde(default)]
    pub filter_json: Option<String>,
    #[serde(default)]
    pub sort_json: Option<String>,
    #[serde(default)]
    pub projection_json: Option<String>,
    #[serde(default)]
    pub skip: Option<u64>,
    #[serde(default)]
    pub limit: Option<u64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoMutateRequest {
    pub profile_id: String,
    pub db_name: String,
    pub collection: String,
    pub action: String,
    #[serde(default)]
    pub filter_json: Option<String>,
    #[serde(default)]
    pub document_json: Option<String>,
    #[serde(default)]
    pub index_spec_json: Option<String>,
    #[serde(default)]
    pub index_name: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LargeFileSliceDto {
    pub path: String,
    pub total_bytes: u64,
    pub offset_bytes: u64,
    pub next_offset_bytes: u64,
    pub eof: bool,
    pub content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AiSqlAssistRequest {
    pub mode: String,
    pub prompt: String,
    pub dialect: String,
    pub schema_ddl_context: String,
    #[serde(default)]
    pub current_sql: Option<String>,
    #[serde(default)]
    pub error_message: Option<String>,
    #[serde(default)]
    pub endpoint_url: Option<String>,
    #[serde(default)]
    pub api_key: Option<String>,
    #[serde(default)]
    pub model: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AiSqlAssistResultDto {
    pub sql: String,
    pub explanation: String,
    pub suggestions: Vec<String>,
    pub used_offline_heuristic: bool,
}

// ============================================================================
// Internal SQL Dialect & Query Collection Helpers
// ============================================================================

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

fn quote_table(db: &str, table: &str, engine: &DbEngineType) -> String {
    let qt = quote_ident(table, engine);
    let clean_db = db.trim();
    if clean_db.is_empty()
        || clean_db.eq_ignore_ascii_case("default")
        || (matches!(engine, DbEngineType::Sqlite | DbEngineType::DuckDb)
            && clean_db.eq_ignore_ascii_case("main"))
    {
        qt
    } else {
        format!("{}.{}", quote_ident(clean_db, engine), qt)
    }
}

fn sql_literal(val: &Value, engine: &DbEngineType) -> String {
    match val {
        Value::Null => "NULL".to_string(),
        Value::Bool(b) => match engine {
            DbEngineType::SqlServer | DbEngineType::Oracle | DbEngineType::Dameng => {
                if *b { "1" } else { "0" }.to_string()
            }
            _ => if *b { "TRUE" } else { "FALSE" }.to_string(),
        },
        Value::Number(n) => n.to_string(),
        Value::String(s) => match engine {
            DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase
            | DbEngineType::ClickHouse => {
                let mut out = String::with_capacity(s.len() + 2);
                out.push('\'');
                for ch in s.chars() {
                    match ch {
                        '\'' => out.push_str("''"),
                        '\\' => out.push_str("\\\\"),
                        '\0' => out.push_str("\\0"),
                        '\r' => out.push_str("\\r"),
                        '\n' => out.push_str("\\n"),
                        _ => out.push(ch),
                    }
                }
                out.push('\'');
                out
            }
            _ => format!("'{}'", s.replace('\'', "''")),
        },
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

fn escape_like_pattern(raw: &str) -> String {
    raw.replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
        .replace('\'', "''")
}

fn value_to_display_str(val: &Value) -> String {
    match val {
        Value::Null => String::new(),
        Value::String(s) => s.clone(),
        Value::Number(n) => n.to_string(),
        Value::Bool(b) => b.to_string(),
        other => other.to_string(),
    }
}

fn is_binary_or_geo_type(data_type: &str) -> bool {
    let low = data_type.to_ascii_lowercase();
    low.contains("blob")
        || low.contains("binary")
        || low.contains("bytea")
        || low.contains("image")
        || low.contains("geometry")
        || low.contains("geography")
        || low.contains("raw")
}

async fn run_collect_rows(
    backend: &Arc<dyn DbBackend>,
    db: Option<&str>,
    sql: &str,
    limit: Option<u32>,
    timeout_sec: Option<u32>,
) -> Result<(Vec<String>, Vec<BTreeMap<String, Value>>), String> {
    let (tx, mut rx) = mpsc::channel::<QueryChunk>(16);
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

    let summary = backend
        .execute_query(
            QueryReq {
                database: db.map(ToString::to_string),
                sql: sql.to_string(),
                limit,
                query_id: None,
                timeout_sec: timeout_sec.or(Some(30)),
            },
            tx,
        )
        .await
        .map_err(|e| e.to_string())?;

    let (columns, rows) = collector.await.unwrap_or_default();
    if !summary.success {
        return Err(summary
            .error_message
            .unwrap_or_else(|| "SQL 执行失败".to_string()));
    }
    Ok((columns, rows))
}

fn extract_direct_config(profile: &ConnectionProfile) -> Result<DirectConfig, String> {
    match &profile.mode {
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => Ok(d.clone()),
        ConnectionMode::PacerManaged { .. } => {
            Err("该操作仅支持本地直连数据源（不支持企业受管代理连接）".to_string())
        }
    }
}

fn get_saved_password_for_profile(state: &AppState, profile_id: &str) -> Option<String> {
    state.collect_passwords_pub().get(profile_id).cloned()
}

fn is_profile_read_only(profile: &ConnectionProfile) -> bool {
    match &profile.mode {
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d.read_only,
        ConnectionMode::PacerManaged { .. } => !profile.capabilities.can_dml,
    }
}

// ============================================================================
// 1. Find In Database (Concurrent Bounded Search with Primary-Key WHERE)
// ============================================================================

pub async fn find_in_database(
    state: &AppState,
    request: FindInDatabaseRequest,
) -> Result<FindInDatabaseResultDto, String> {
    let started = Instant::now();
    let keyword = request.keyword.trim().to_string();
    if keyword.is_empty() {
        return Err("搜索关键字不能为空".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = profile.db_type.clone();
    let db_name = request.db_name.trim().to_string();
    let all_tables = backend
        .list_tables(&db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let target_tables: Vec<TableMeta> = match &request.tables {
        Some(filter) if !filter.is_empty() => {
            let allowed: HashSet<&str> = filter.iter().map(String::as_str).collect();
            all_tables
                .into_iter()
                .filter(|t| allowed.contains(t.name.as_str()))
                .collect()
        }
        _ => all_tables,
    };

    let max_per_table = request.max_matches_per_table.unwrap_or(20).clamp(1, 200);
    let max_total = request.max_total_matches.unwrap_or(200).clamp(1, 2_000);
    let mode = request.match_mode.trim().to_ascii_lowercase();

    let sem = Arc::new(Semaphore::new(4));
    let mut join_set = JoinSet::new();

    for tbl in target_tables {
        let sem_c = Arc::clone(&sem);
        let backend_c = Arc::clone(&backend);
        let engine_c = engine.clone();
        let db_c = db_name.clone();
        let kw_c = keyword.clone();
        let mode_c = mode.clone();

        join_set.spawn(async move {
            let Ok(_permit) = sem_c.acquire_owned().await else {
                return (0usize, Vec::new());
            };
            let Ok(cols) = backend_c.list_columns(&db_c, &tbl.name).await else {
                return (0usize, Vec::new());
            };
            let searchable: Vec<&ColumnMeta> = cols
                .iter()
                .filter(|c| !is_binary_or_geo_type(&c.data_type))
                .take(40)
                .collect();
            if searchable.is_empty() {
                return (0usize, Vec::new());
            }

            let pk_cols: Vec<String> = cols
                .iter()
                .filter(|c| c.is_primary_key)
                .map(|c| c.name.clone())
                .collect();

            let q_tbl = quote_table(&db_c, &tbl.name, &engine_c);
            let mut predicates = Vec::with_capacity(searchable.len());
            for col in &searchable {
                let q_col = quote_ident(&col.name, &engine_c);
                let cast_expr = match engine_c {
                    DbEngineType::MySql
                    | DbEngineType::MariaDb
                    | DbEngineType::TiDb
                    | DbEngineType::OceanBase => format!("CAST({q_col} AS CHAR)"),
                    DbEngineType::SqlServer => format!("CAST({q_col} AS NVARCHAR(MAX))"),
                    DbEngineType::Oracle | DbEngineType::Dameng => {
                        format!("TO_CHAR({q_col})")
                    }
                    _ => format!("CAST({q_col} AS TEXT)"),
                };
                let pred = match mode_c.as_str() {
                    "exact" => format!(
                        "{cast_expr} = {}",
                        sql_literal(&Value::String(kw_c.clone()), &engine_c)
                    ),
                    "starts_with" => format!(
                        "{cast_expr} LIKE '{}%'",
                        escape_like_pattern(&kw_c)
                    ),
                    _ => format!(
                        "{cast_expr} LIKE '%{}%'",
                        escape_like_pattern(&kw_c)
                    ),
                };
                predicates.push(pred);
            }

            let where_clause = predicates.join(" OR ");
            let query_sql = match engine_c {
                DbEngineType::SqlServer => {
                    format!("SELECT TOP {max_per_table} * FROM {q_tbl} WHERE {where_clause}")
                }
                DbEngineType::Oracle | DbEngineType::Dameng => format!(
                    "SELECT * FROM {q_tbl} WHERE ({where_clause}) FETCH FIRST {max_per_table} ROWS ONLY"
                ),
                _ => format!("SELECT * FROM {q_tbl} WHERE {where_clause} LIMIT {max_per_table}"),
            };

            let Ok((_, rows)) = run_collect_rows(
                &backend_c,
                Some(&db_c),
                &query_sql,
                Some(max_per_table as u32),
                Some(15),
            )
            .await
            else {
                return (searchable.len(), Vec::new());
            };

            let kw_low = kw_c.to_ascii_lowercase();
            let mut found = Vec::new();
            for row in rows {
                let pk_where = build_pk_where(&row, &pk_cols, &engine_c);
                for col in &searchable {
                    let Some(val) = row.get(&col.name) else {
                        continue;
                    };
                    if val.is_null() {
                        continue;
                    }
                    let txt = value_to_display_str(val);
                    let txt_low = txt.to_ascii_lowercase();
                    let matched = match mode_c.as_str() {
                        "exact" => txt_low == kw_low,
                        "starts_with" => txt_low.starts_with(&kw_low),
                        _ => txt_low.contains(&kw_low),
                    };
                    if matched {
                        found.push(FindInDatabaseMatchDto {
                            table_name: tbl.name.clone(),
                            column_name: col.name.clone(),
                            matched_value: txt,
                            row_preview: row.clone(),
                            primary_key_where: pk_where.clone(),
                        });
                        if found.len() >= max_per_table {
                            break;
                        }
                    }
                }
                if found.len() >= max_per_table {
                    break;
                }
            }
            (searchable.len(), found)
        });
    }

    let mut scanned_tables = 0usize;
    let mut scanned_columns = 0usize;
    let mut matches = Vec::new();
    let mut truncated = false;

    while let Some(res) = join_set.join_next().await {
        if let Ok((col_cnt, table_matches)) = res {
            scanned_tables += 1;
            scanned_columns += col_cnt;
            for m in table_matches {
                if matches.len() >= max_total {
                    truncated = true;
                    break;
                }
                matches.push(m);
            }
        }
    }

    Ok(FindInDatabaseResultDto {
        scanned_tables,
        scanned_columns,
        duration_ms: started.elapsed().as_millis() as u64,
        truncated,
        matches,
    })
}

fn build_pk_where(
    row: &BTreeMap<String, Value>,
    pk_cols: &[String],
    engine: &DbEngineType,
) -> Option<String> {
    let keys: Vec<&String> = if !pk_cols.is_empty() {
        pk_cols.iter().collect()
    } else {
        row.iter()
            .filter(|(_, v)| !v.is_null())
            .take(2)
            .map(|(k, _)| k)
            .collect()
    };
    if keys.is_empty() {
        return None;
    }
    let parts: Vec<String> = keys
        .into_iter()
        .filter_map(|k| {
            let v = row.get(k)?;
            let qk = quote_ident(k, engine);
            if v.is_null() {
                Some(format!("{qk} IS NULL"))
            } else {
                Some(format!("{qk} = {}", sql_literal(v, engine)))
            }
        })
        .collect();
    if parts.is_empty() {
        None
    } else {
        Some(parts.join(" AND "))
    }
}

// ============================================================================
// 2. Whole-DB Schema Diff with Foreign-Key Dependency Topological Sort
// ============================================================================

/// Performs topological sort on table names based on `(child_table -> referenced_parent_table)`
/// foreign-key edges so parent tables are ordered BEFORE child tables.
pub fn topological_sort_tables(
    tables: &[String],
    deps: &BTreeMap<String, Vec<String>>,
) -> (Vec<String>, Vec<String>) {
    let table_set: BTreeSet<&str> = tables.iter().map(String::as_str).collect();
    let mut in_degree: BTreeMap<String, usize> = BTreeMap::new();
    let mut children: BTreeMap<String, Vec<String>> = BTreeMap::new();

    for t in tables {
        in_degree.insert(t.clone(), 0);
        children.insert(t.clone(), Vec::new());
    }

    for (child, parents) in deps {
        if !table_set.contains(child.as_str()) {
            continue;
        }
        let mut seen_parents = HashSet::new();
        for parent in parents {
            if parent == child || !table_set.contains(parent.as_str()) {
                continue;
            }
            if seen_parents.insert(parent.as_str()) {
                if let Some(list) = children.get_mut(parent) {
                    list.push(child.clone());
                }
                if let Some(deg) = in_degree.get_mut(child) {
                    *deg += 1;
                }
            }
        }
    }

    let mut queue: VecDeque<String> = in_degree
        .iter()
        .filter(|(_, &deg)| deg == 0)
        .map(|(k, _)| k.clone())
        .collect();

    let mut ordered = Vec::with_capacity(tables.len());
    while let Some(node) = queue.pop_front() {
        ordered.push(node.clone());
        if let Some(ch_list) = children.get(&node) {
            let mut sorted_ch = ch_list.clone();
            sorted_ch.sort();
            for ch in sorted_ch {
                if let Some(deg) = in_degree.get_mut(&ch) {
                    *deg = deg.saturating_sub(1);
                    if *deg == 0 {
                        queue.push_back(ch);
                    }
                }
            }
        }
    }

    let mut cyclic = Vec::new();
    if ordered.len() < tables.len() {
        let placed: HashSet<String> = ordered.iter().cloned().collect();
        for t in tables {
            if !placed.contains(t) {
                cyclic.push(t.clone());
                ordered.push(t.clone());
            }
        }
    }
    (ordered, cyclic)
}

fn format_col_def(col: &ColumnMeta, engine: &DbEngineType) -> String {
    let mut s = format!("{} {}", quote_ident(&col.name, engine), col.data_type);
    if !col.nullable {
        s.push_str(" NOT NULL");
    }
    if let Some(ref def) = col.default_value {
        if !def.trim().is_empty() {
            s.push_str(&format!(" DEFAULT {}", def.trim()));
        }
    }
    s
}

pub async fn whole_db_schema_diff(
    state: &AppState,
    request: WholeDbSchemaDiffRequest,
) -> Result<WholeDbSchemaDiffResultDto, String> {
    let (_src_profile, src_backend) = state
        .resolve_backend_pub(&request.source_profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let (tgt_profile, tgt_backend) = state
        .resolve_backend_pub(&request.target_profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let tgt_engine = tgt_profile.db_type.clone();

    let src_tables_raw = src_backend
        .list_tables(&request.source_db)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let tgt_tables_raw = tgt_backend
        .list_tables(&request.target_db)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let filter_set: Option<HashSet<String>> = request
        .tables
        .as_ref()
        .filter(|v| !v.is_empty())
        .map(|v| v.iter().map(|s| s.to_ascii_lowercase()).collect());

    let filter_fn = |name: &str| {
        filter_set
            .as_ref()
            .is_none_or(|set| set.contains(&name.to_ascii_lowercase()))
    };

    let src_map: BTreeMap<String, TableMeta> = src_tables_raw
        .into_iter()
        .filter(|t| filter_fn(&t.name))
        .map(|t| (t.name.clone(), t))
        .collect();
    let tgt_map: BTreeMap<String, TableMeta> = tgt_tables_raw
        .into_iter()
        .filter(|t| filter_fn(&t.name))
        .map(|t| (t.name.clone(), t))
        .collect();

    let all_names: BTreeSet<String> = src_map
        .keys()
        .chain(tgt_map.keys())
        .cloned()
        .collect();

    let include_indexes = request.include_indexes.unwrap_or(true);
    let include_fks = request.include_foreign_keys.unwrap_or(true);

    let mut summaries = Vec::with_capacity(all_names.len());
    let mut fk_deps: BTreeMap<String, Vec<String>> = BTreeMap::new();
    let mut per_table_stmts: BTreeMap<String, Vec<String>> = BTreeMap::new();
    let mut warnings = Vec::new();

    let mut only_source_count = 0usize;
    let mut only_target_count = 0usize;
    let mut different_count = 0usize;
    let mut identical_count = 0usize;

    for tbl in &all_names {
        let in_src = src_map.contains_key(tbl);
        let in_tgt = tgt_map.contains_key(tbl);
        let q_tgt_tbl = quote_table(&request.target_db, tbl, &tgt_engine);

        if in_src && !in_tgt {
            only_source_count += 1;
            let ddl = match src_backend.get_table_ddl(&request.source_db, tbl).await {
                Ok(d) => {
                    let trimmed = d.trim();
                    if trimmed.ends_with(';') {
                        trimmed.to_string()
                    } else {
                        format!("{trimmed};")
                    }
                }
                Err(e) => {
                    warnings.push(format!("无法读取源表 {tbl} DDL: {e}"));
                    format!("-- Unable to fetch DDL for {tbl}")
                }
            };
            if include_fks {
                let fks = src_backend
                    .list_foreign_keys(&request.source_db, tbl)
                    .await
                    .unwrap_or_default();
                let parents: Vec<String> = fks.into_iter().map(|fk| fk.referenced_table).collect();
                fk_deps.insert(tbl.clone(), parents);
            }
            let stmts = vec![ddl];
            per_table_stmts.insert(tbl.clone(), stmts.clone());
            summaries.push(TableSchemaDiffSummaryDto {
                table_name: tbl.clone(),
                status: "only_source".to_string(),
                added_columns: Vec::new(),
                removed_columns: Vec::new(),
                modified_columns: Vec::new(),
                index_changes: Vec::new(),
                fk_changes: Vec::new(),
                sync_statements: stmts,
            });
            continue;
        }

        if !in_src && in_tgt {
            only_target_count += 1;
            let stmts = vec![format!(
                "-- Table exists only in target (uncomment to drop): DROP TABLE IF EXISTS {q_tgt_tbl};"
            )];
            per_table_stmts.insert(tbl.clone(), stmts.clone());
            summaries.push(TableSchemaDiffSummaryDto {
                table_name: tbl.clone(),
                status: "only_target".to_string(),
                added_columns: Vec::new(),
                removed_columns: Vec::new(),
                modified_columns: Vec::new(),
                index_changes: Vec::new(),
                fk_changes: Vec::new(),
                sync_statements: stmts,
            });
            continue;
        }

        // Present in both: compare columns, indexes, foreign keys
        let src_cols = src_backend
            .list_columns(&request.source_db, tbl)
            .await
            .unwrap_or_default();
        let tgt_cols = tgt_backend
            .list_columns(&request.target_db, tbl)
            .await
            .unwrap_or_default();

        let src_col_map: BTreeMap<String, &ColumnMeta> = src_cols
            .iter()
            .map(|c| (c.name.to_ascii_lowercase(), c))
            .collect();
        let tgt_col_map: BTreeMap<String, &ColumnMeta> = tgt_cols
            .iter()
            .map(|c| (c.name.to_ascii_lowercase(), c))
            .collect();

        let mut added_columns = Vec::new();
        let mut removed_columns = Vec::new();
        let mut modified_columns = Vec::new();
        let mut index_changes = Vec::new();
        let mut fk_changes = Vec::new();
        let mut stmts = Vec::new();

        for c in &src_cols {
            let key = c.name.to_ascii_lowercase();
            match tgt_col_map.get(&key) {
                None => {
                    added_columns.push(c.name.clone());
                    stmts.push(format!(
                        "ALTER TABLE {q_tgt_tbl} ADD COLUMN {};",
                        format_col_def(c, &tgt_engine)
                    ));
                }
                Some(tc) => {
                    let ty_diff = !c.data_type.eq_ignore_ascii_case(&tc.data_type);
                    let null_diff = c.nullable != tc.nullable;
                    let def_diff = c.default_value.as_deref().map(str::trim)
                        != tc.default_value.as_deref().map(str::trim);
                    if ty_diff || null_diff || def_diff {
                        modified_columns.push(format!(
                            "{}: {} -> {}",
                            c.name, tc.data_type, c.data_type
                        ));
                        let alter_stmt = match tgt_engine {
                            DbEngineType::PostgreSql
                            | DbEngineType::OpenGauss
                            | DbEngineType::Kingbase => format!(
                                "ALTER TABLE {q_tgt_tbl} ALTER COLUMN {} TYPE {};",
                                quote_ident(&c.name, &tgt_engine),
                                c.data_type
                            ),
                            DbEngineType::SqlServer => format!(
                                "ALTER TABLE {q_tgt_tbl} ALTER COLUMN {};",
                                format_col_def(c, &tgt_engine)
                            ),
                            DbEngineType::Sqlite => format!(
                                "-- SQLite requires table rebuild to modify column {}",
                                c.name
                            ),
                            _ => format!(
                                "ALTER TABLE {q_tgt_tbl} MODIFY COLUMN {};",
                                format_col_def(c, &tgt_engine)
                            ),
                        };
                        stmts.push(alter_stmt);
                    }
                }
            }
        }

        for tc in &tgt_cols {
            if !src_col_map.contains_key(&tc.name.to_ascii_lowercase()) {
                removed_columns.push(tc.name.clone());
                stmts.push(format!(
                    "-- Review before drop: ALTER TABLE {q_tgt_tbl} DROP COLUMN {};",
                    quote_ident(&tc.name, &tgt_engine)
                ));
            }
        }

        if include_indexes {
            let src_idxs = src_backend
                .list_indexes(&request.source_db, tbl)
                .await
                .unwrap_or_default();
            let tgt_idxs = tgt_backend
                .list_indexes(&request.target_db, tbl)
                .await
                .unwrap_or_default();
            let tgt_idx_map: HashMap<String, &IndexMeta> = tgt_idxs
                .iter()
                .map(|i| (i.name.to_ascii_lowercase(), i))
                .collect();
            let src_idx_names: HashSet<String> = src_idxs
                .iter()
                .map(|i| i.name.to_ascii_lowercase())
                .collect();

            for si in &src_idxs {
                if si.name.eq_ignore_ascii_case("PRIMARY") {
                    continue;
                }
                let k = si.name.to_ascii_lowercase();
                let need_create = match tgt_idx_map.get(&k) {
                    None => true,
                    Some(ti) => ti.unique != si.unique || ti.columns != si.columns,
                };
                if need_create && !si.columns.is_empty() {
                    index_changes.push(format!("+ index {}", si.name));
                    let uniq = if si.unique { "UNIQUE " } else { "" };
                    let cols_str = si
                        .columns
                        .iter()
                        .map(|c| quote_ident(c, &tgt_engine))
                        .collect::<Vec<_>>()
                        .join(", ");
                    stmts.push(format!(
                        "CREATE {uniq}INDEX {} ON {q_tgt_tbl} ({cols_str});",
                        quote_ident(&si.name, &tgt_engine)
                    ));
                }
            }
            for ti in &tgt_idxs {
                if !ti.name.eq_ignore_ascii_case("PRIMARY")
                    && !src_idx_names.contains(&ti.name.to_ascii_lowercase())
                {
                    index_changes.push(format!("- index {}", ti.name));
                }
            }
        }

        if include_fks {
            let src_fks = src_backend
                .list_foreign_keys(&request.source_db, tbl)
                .await
                .unwrap_or_default();
            let tgt_fks = tgt_backend
                .list_foreign_keys(&request.target_db, tbl)
                .await
                .unwrap_or_default();
            let parents: Vec<String> = src_fks.iter().map(|fk| fk.referenced_table.clone()).collect();
            fk_deps.insert(tbl.clone(), parents);

            let fk_sig = |fk: &ForeignKeyMeta| {
                format!(
                    "{}->{}.{}",
                    fk.column_name.to_ascii_lowercase(),
                    fk.referenced_table.to_ascii_lowercase(),
                    fk.referenced_column.to_ascii_lowercase()
                )
            };
            let tgt_fk_sigs: HashSet<String> = tgt_fks.iter().map(fk_sig).collect();
            for sfk in &src_fks {
                if !tgt_fk_sigs.contains(&fk_sig(sfk)) {
                    fk_changes.push(format!(
                        "+ FK {} ({} -> {}.{})",
                        sfk.name, sfk.column_name, sfk.referenced_table, sfk.referenced_column
                    ));
                    stmts.push(format!(
                        "ALTER TABLE {q_tgt_tbl} ADD CONSTRAINT {} FOREIGN KEY ({}) REFERENCES {} ({});",
                        quote_ident(&sfk.name, &tgt_engine),
                        quote_ident(&sfk.column_name, &tgt_engine),
                        quote_table(&request.target_db, &sfk.referenced_table, &tgt_engine),
                        quote_ident(&sfk.referenced_column, &tgt_engine)
                    ));
                }
            }
        }

        let is_diff = !added_columns.is_empty()
            || !removed_columns.is_empty()
            || !modified_columns.is_empty()
            || !index_changes.is_empty()
            || !fk_changes.is_empty();
        if is_diff {
            different_count += 1;
        } else {
            identical_count += 1;
        }
        per_table_stmts.insert(tbl.clone(), stmts.clone());
        summaries.push(TableSchemaDiffSummaryDto {
            table_name: tbl.clone(),
            status: if is_diff { "different" } else { "identical" }.to_string(),
            added_columns,
            removed_columns,
            modified_columns,
            index_changes,
            fk_changes,
            sync_statements: stmts,
        });
    }

    let table_list: Vec<String> = all_names.into_iter().collect();
    let (ordered_tables, cyclic) = topological_sort_tables(&table_list, &fk_deps);
    if !cyclic.is_empty() {
        warnings.push(format!(
            "检测到循环外键依赖表 ({})，建议同步执行前临时关闭外键检查",
            cyclic.join(", ")
        ));
    }

    let mut ordered_sync_statements = Vec::new();
    for t in &ordered_tables {
        if let Some(stmts) = per_table_stmts.get(t) {
            ordered_sync_statements.extend(stmts.iter().cloned());
        }
    }

    Ok(WholeDbSchemaDiffResultDto {
        source_db: request.source_db,
        target_db: request.target_db,
        total_tables: summaries.len(),
        only_source_count,
        only_target_count,
        different_count,
        identical_count,
        tables: summaries,
        ordered_sync_statements,
        warnings,
    })
}

// ============================================================================
// 3. Streaming Chunked Primary-Key Data Diff (+ Rollback SQL)
// ============================================================================

async fn fetch_table_rows_chunked(
    backend: &Arc<dyn DbBackend>,
    engine: &DbEngineType,
    db: &str,
    table: &str,
    key_cols: &[String],
    chunk_size: usize,
    max_rows: usize,
) -> Result<(Vec<String>, Vec<BTreeMap<String, Value>>, bool), String> {
    let q_tbl = quote_table(db, table, engine);
    let order_by = key_cols
        .iter()
        .map(|k| quote_ident(k, engine))
        .collect::<Vec<_>>()
        .join(", ");

    let mut all_cols = Vec::new();
    let mut out_rows = Vec::new();
    let mut offset = 0usize;
    let mut truncated = false;

    while out_rows.len() < max_rows {
        let take = chunk_size.min(max_rows - out_rows.len() + 1);
        let sql = match engine {
            DbEngineType::SqlServer => format!(
                "SELECT * FROM {q_tbl} ORDER BY {order_by} OFFSET {offset} ROWS FETCH NEXT {take} ROWS ONLY"
            ),
            DbEngineType::Oracle | DbEngineType::Dameng => format!(
                "SELECT * FROM {q_tbl} ORDER BY {order_by} OFFSET {offset} ROWS FETCH NEXT {take} ROWS ONLY"
            ),
            _ => format!("SELECT * FROM {q_tbl} ORDER BY {order_by} LIMIT {take} OFFSET {offset}"),
        };

        let (cols, batch) = run_collect_rows(backend, Some(db), &sql, Some(take as u32), Some(30)).await?;
        if all_cols.is_empty() && !cols.is_empty() {
            all_cols = cols;
        }
        if batch.is_empty() {
            break;
        }
        let fetched = batch.len();
        for row in batch {
            if out_rows.len() >= max_rows {
                truncated = true;
                break;
            }
            out_rows.push(row);
        }
        if fetched < take || truncated {
            break;
        }
        offset += fetched;
    }

    Ok((all_cols, out_rows, truncated))
}

fn composite_row_key(row: &BTreeMap<String, Value>, key_cols: &[String]) -> String {
    key_cols
        .iter()
        .map(|k| {
            let v = row.get(k).unwrap_or(&Value::Null);
            format!("{k}={}", value_to_display_str(v))
        })
        .collect::<Vec<_>>()
        .join("|")
}

pub async fn streaming_data_diff(
    state: &AppState,
    request: StreamingDataDiffRequest,
) -> Result<StreamingDataDiffResultDto, String> {
    let started = Instant::now();
    let (src_profile, src_backend) = state
        .resolve_backend_pub(&request.source_profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let (tgt_profile, tgt_backend) = state
        .resolve_backend_pub(&request.target_profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let src_cols = src_backend
        .list_columns(&request.source_db, &request.source_table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let tgt_cols = tgt_backend
        .list_columns(&request.target_db, &request.target_table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let mut warnings = Vec::new();
    let key_cols: Vec<String> = match &request.key_columns {
        Some(ks) if !ks.is_empty() => ks.clone(),
        _ => {
            let pks: Vec<String> = src_cols
                .iter()
                .filter(|c| c.is_primary_key)
                .map(|c| c.name.clone())
                .collect();
            if !pks.is_empty() {
                pks
            } else if let Some(first) = src_cols.first() {
                warnings.push(format!(
                    "源表未声明主键，已回退使用首列 '{}' 作为分块比对键",
                    first.name
                ));
                vec![first.name.clone()]
            } else {
                return Err("源表未包含任何可比对列".to_string());
            }
        }
    };

    let chunk_size = request.chunk_size.unwrap_or(1_000).clamp(100, 5_000);
    let max_rows = request.max_rows.unwrap_or(10_000).clamp(100, 50_000);

    let (src_hdrs, src_rows, src_trunc) = fetch_table_rows_chunked(
        &src_backend,
        &src_profile.db_type,
        &request.source_db,
        &request.source_table,
        &key_cols,
        chunk_size,
        max_rows,
    )
    .await?;
    let (_, tgt_rows, tgt_trunc) = fetch_table_rows_chunked(
        &tgt_backend,
        &tgt_profile.db_type,
        &request.target_db,
        &request.target_table,
        &key_cols,
        chunk_size,
        max_rows,
    )
    .await?;

    let tgt_col_set: HashSet<String> = tgt_cols.iter().map(|c| c.name.clone()).collect();
    let common_cols: Vec<String> = if !src_hdrs.is_empty() {
        src_hdrs
            .into_iter()
            .filter(|c| tgt_col_set.is_empty() || tgt_col_set.contains(c))
            .collect()
    } else {
        src_cols.iter().map(|c| c.name.clone()).collect()
    };

    let mut src_index: BTreeMap<String, BTreeMap<String, Value>> = BTreeMap::new();
    for r in &src_rows {
        src_index.insert(composite_row_key(r, &key_cols), r.clone());
    }
    let mut tgt_index: BTreeMap<String, BTreeMap<String, Value>> = BTreeMap::new();
    for r in &tgt_rows {
        tgt_index.insert(composite_row_key(r, &key_cols), r.clone());
    }

    let tgt_engine = &tgt_profile.db_type;
    let q_tgt_tbl = quote_table(&request.target_db, &request.target_table, tgt_engine);
    let quoted_common_cols = common_cols
        .iter()
        .map(|c| quote_ident(c, tgt_engine))
        .collect::<Vec<_>>()
        .join(", ");

    let build_where = |row: &BTreeMap<String, Value>| -> String {
        key_cols
            .iter()
            .map(|k| {
                let v = row.get(k).unwrap_or(&Value::Null);
                if v.is_null() {
                    format!("{} IS NULL", quote_ident(k, tgt_engine))
                } else {
                    format!("{} = {}", quote_ident(k, tgt_engine), sql_literal(v, tgt_engine))
                }
            })
            .collect::<Vec<_>>()
            .join(" AND ")
    };

    let mut insert_count = 0usize;
    let mut update_count = 0usize;
    let mut delete_count = 0usize;
    let mut identical_count = 0usize;
    let mut sample_diffs = Vec::new();
    let mut sync_statements = Vec::new();
    let mut rollback_statements = Vec::new();
    const MAX_SQL_STATEMENTS: usize = 5_000;

    for (k, srow) in &src_index {
        match tgt_index.get(k) {
            None => {
                insert_count += 1;
                if sync_statements.len() < MAX_SQL_STATEMENTS {
                    let vals = common_cols
                        .iter()
                        .map(|c| sql_literal(srow.get(c).unwrap_or(&Value::Null), tgt_engine))
                        .collect::<Vec<_>>()
                        .join(", ");
                    sync_statements.push(format!(
                        "INSERT INTO {q_tgt_tbl} ({quoted_common_cols}) VALUES ({vals});"
                    ));
                    rollback_statements.push(format!(
                        "DELETE FROM {q_tgt_tbl} WHERE {};",
                        build_where(srow)
                    ));
                }
                if sample_diffs.len() < 200 {
                    sample_diffs.push(StreamingDataDiffRowDto {
                        kind: "insert".to_string(),
                        key_label: k.clone(),
                        changed_columns: common_cols.clone(),
                        source_row: Some(srow.clone()),
                        target_row: None,
                    });
                }
            }
            Some(trow) => {
                let mut changed = Vec::new();
                for col in &common_cols {
                    let sv = srow.get(col).unwrap_or(&Value::Null);
                    let tv = trow.get(col).unwrap_or(&Value::Null);
                    if sv != tv {
                        changed.push(col.clone());
                    }
                }
                if changed.is_empty() {
                    identical_count += 1;
                } else {
                    update_count += 1;
                    if sync_statements.len() < MAX_SQL_STATEMENTS {
                        let set_fwd = changed
                            .iter()
                            .map(|c| {
                                format!(
                                    "{} = {}",
                                    quote_ident(c, tgt_engine),
                                    sql_literal(srow.get(c).unwrap_or(&Value::Null), tgt_engine)
                                )
                            })
                            .collect::<Vec<_>>()
                            .join(", ");
                        let set_rev = changed
                            .iter()
                            .map(|c| {
                                format!(
                                    "{} = {}",
                                    quote_ident(c, tgt_engine),
                                    sql_literal(trow.get(c).unwrap_or(&Value::Null), tgt_engine)
                                )
                            })
                            .collect::<Vec<_>>()
                            .join(", ");
                        let w = build_where(srow);
                        sync_statements.push(format!("UPDATE {q_tgt_tbl} SET {set_fwd} WHERE {w};"));
                        rollback_statements
                            .push(format!("UPDATE {q_tgt_tbl} SET {set_rev} WHERE {w};"));
                    }
                    if sample_diffs.len() < 200 {
                        sample_diffs.push(StreamingDataDiffRowDto {
                            kind: "update".to_string(),
                            key_label: k.clone(),
                            changed_columns: changed,
                            source_row: Some(srow.clone()),
                            target_row: Some(trow.clone()),
                        });
                    }
                }
            }
        }
    }

    for (k, trow) in &tgt_index {
        if !src_index.contains_key(k) {
            delete_count += 1;
            if sync_statements.len() < MAX_SQL_STATEMENTS {
                let vals = common_cols
                    .iter()
                    .map(|c| sql_literal(trow.get(c).unwrap_or(&Value::Null), tgt_engine))
                    .collect::<Vec<_>>()
                    .join(", ");
                sync_statements.push(format!(
                    "DELETE FROM {q_tgt_tbl} WHERE {};",
                    build_where(trow)
                ));
                rollback_statements.push(format!(
                    "INSERT INTO {q_tgt_tbl} ({quoted_common_cols}) VALUES ({vals});"
                ));
            }
            if sample_diffs.len() < 200 {
                sample_diffs.push(StreamingDataDiffRowDto {
                    kind: "delete".to_string(),
                    key_label: k.clone(),
                    changed_columns: Vec::new(),
                    source_row: None,
                    target_row: Some(trow.clone()),
                });
            }
        }
    }

    if src_trunc || tgt_trunc {
        warnings.push(format!(
            "单表行数超过上限 ({max_rows})，本次比对已截断；可调高 maxRows 参数分批执行"
        ));
    }

    Ok(StreamingDataDiffResultDto {
        compared_source_rows: src_rows.len(),
        compared_target_rows: tgt_rows.len(),
        insert_count,
        update_count,
        delete_count,
        identical_count,
        truncated: src_trunc || tgt_trunc,
        duration_ms: started.elapsed().as_millis() as u64,
        sample_diffs,
        sync_statements,
        rollback_statements,
        warnings,
    })
}

// ============================================================================
// 4. Mock Data Generator & Batch Insert (Zero-Dep Fast PRNG)
// ============================================================================

struct FastRng(u64);

impl FastRng {
    fn seeded() -> Self {
        let b = *Uuid::new_v4().as_bytes();
        let seed = u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]) | 1;
        Self(seed)
    }

    fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    fn next_f64(&mut self) -> f64 {
        (self.next_u64() >> 11) as f64 / ((1u64 << 53) as f64)
    }

    fn range_u64(&mut self, lo: u64, hi_inclusive: u64) -> u64 {
        if hi_inclusive <= lo {
            return lo;
        }
        let span = hi_inclusive - lo + 1;
        lo + (self.next_u64() % span)
    }

    fn pick<'a, T>(&mut self, items: &'a [T]) -> &'a T {
        let idx = (self.next_u64() as usize) % items.len();
        &items[idx]
    }
}

const CN_SURNAMES: &[&str] = &[
    "王", "李", "张", "刘", "陈", "杨", "赵", "黄", "周", "吴", "徐", "孙", "胡", "朱", "高",
    "林", "何", "郭", "马", "罗", "梁", "宋", "郑", "谢", "韩", "唐", "冯", "于", "董", "萧",
];
const CN_GIVEN: &[&str] = &[
    "伟", "芳", "娜", "秀英", "敏", "静", "强", "磊", "洋", "艳", "勇", "军", "杰", "娟", "涛",
    "明", "超", "秀兰", "霞", "平", "刚", "桂英", "浩然", "子轩", "梓涵", "一诺", "欣怡", "宇轩",
    "思远", "嘉豪",
];
const CN_PHONE_PREFIXES: &[&str] = &[
    "130", "131", "135", "136", "138", "139", "150", "151", "158", "159", "176", "177", "180",
    "186", "188", "189", "198", "199",
];
const CN_AREA_CODES: &[&str] = &[
    "110101", "310101", "440103", "440304", "330102", "320102", "510104", "420102", "610102",
];
const EMAIL_DOMAINS: &[&str] = &["example.com", "corp.cn", "mail.test", "demo.org", "cloud.net"];

/// Generates a valid 18-digit Chinese ID card number with GB 11643-1999 ISO 7064 MOD 11-2 checksum.
pub fn generate_valid_cn_id_card_with_seed(seed: u64) -> String {
    let mut rng = FastRng(seed | 1);
    generate_cn_id_card(&mut rng)
}

fn generate_cn_id_card(rng: &mut FastRng) -> String {
    const WEIGHTS: [u32; 17] = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
    const CHECK_CHARS: [char; 11] = ['1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'];
    let area = *rng.pick(CN_AREA_CODES);
    let year = rng.range_u64(1970, 2005);
    let month = rng.range_u64(1, 12);
    let day = rng.range_u64(1, 28);
    let seq = rng.range_u64(100, 999);
    let body = format!("{area}{year:04}{month:02}{day:02}{seq:03}");
    let sum: u32 = body
        .bytes()
        .zip(WEIGHTS.iter())
        .map(|(b, &w)| u32::from(b - b'0') * w)
        .sum();
    let check = CHECK_CHARS[(sum % 11) as usize];
    format!("{body}{check}")
}

fn generate_simple_regex(pattern: &str, rng: &mut FastRng) -> String {
    let chars: Vec<char> = pattern.chars().collect();
    let mut i = 0usize;
    let mut out = String::new();
    while i < chars.len() {
        let emit_unit = |unit: &str, count: usize, buf: &mut String, r: &mut FastRng| {
            for _ in 0..count {
                match unit {
                    "DIGIT" => buf.push((b'0' + (r.next_u64() % 10) as u8) as char),
                    "UPPER" => buf.push((b'A' + (r.next_u64() % 26) as u8) as char),
                    "LOWER" => buf.push((b'a' + (r.next_u64() % 26) as u8) as char),
                    "ALNUM" => {
                        const SET: &[u8] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
                        buf.push(SET[(r.next_u64() as usize) % SET.len()] as char);
                    }
                    lit => buf.push_str(lit),
                }
            }
        };

        let unit = if chars[i] == '\\' && i + 1 < chars.len() {
            let next = chars[i + 1];
            i += 2;
            match next {
                'd' => "DIGIT".to_string(),
                'w' => "ALNUM".to_string(),
                other => other.to_string(),
            }
        } else if chars[i] == '[' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == ']') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                i += close + 2;
                match inner.as_str() {
                    "0-9" => "DIGIT".to_string(),
                    "A-Z" => "UPPER".to_string(),
                    "a-z" => "LOWER".to_string(),
                    "A-Za-z0-9" | "a-zA-Z0-9" => "ALNUM".to_string(),
                    _ => {
                        let pool: Vec<char> = inner.chars().collect();
                        if pool.is_empty() {
                            "X".to_string()
                        } else {
                            pool[(rng.next_u64() as usize) % pool.len()].to_string()
                        }
                    }
                }
            } else {
                i += 1;
                "[".to_string()
            }
        } else if chars[i] == '(' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == ')') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                i += close + 2;
                let opts: Vec<&str> = inner.split('|').collect();
                (*rng.pick(&opts)).to_string()
            } else {
                i += 1;
                "(".to_string()
            }
        } else {
            let c = chars[i];
            i += 1;
            c.to_string()
        };

        // Check quantifier `{n}`
        let mut repeat = 1usize;
        if i < chars.len() && chars[i] == '{' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == '}') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                if let Ok(n) = inner.trim().parse::<usize>() {
                    repeat = n.clamp(1, 64);
                    i += close + 2;
                }
            }
        }
        emit_unit(&unit, repeat, &mut out, rng);
    }
    out
}

fn infer_auto_generator(col_name: &str, col_meta: Option<&ColumnMeta>) -> &'static str {
    let low = col_name.to_ascii_lowercase();
    if low.contains("phone") || low.contains("mobile") || low.contains("tel") {
        return "phone_cn";
    }
    if low.contains("email") || low.contains("mail") {
        return "email";
    }
    if low.contains("id_card") || low.contains("idcard") || low.contains("identity") {
        return "id_card_cn";
    }
    if low.contains("uuid") || low.contains("guid") {
        return "uuid";
    }
    if low.contains("name") || low.contains("user") || low.contains("author") {
        return "chinese_name";
    }
    if let Some(meta) = col_meta {
        let ty = meta.data_type.to_ascii_lowercase();
        if ty.contains("datetime") || ty.contains("timestamp") {
            return "datetime_range";
        }
        if ty.contains("date") {
            return "date_range";
        }
        if ty.contains("decimal") || ty.contains("numeric") || ty.contains("float") || ty.contains("double") {
            return "decimal_range";
        }
        if ty.contains("int") || ty.contains("serial") {
            return "int_range";
        }
    }
    "chinese_name"
}

fn generate_mock_cell(
    rule: &MockDataColumnRuleDto,
    col_meta: Option<&ColumnMeta>,
    row_idx: usize,
    fk_pool: Option<&[Value]>,
    rng: &mut FastRng,
) -> Value {
    let null_rate = rule.null_rate.unwrap_or(0.0).clamp(0.0, 1.0);
    if null_rate > 0.0 && rng.next_f64() < null_rate {
        return Value::Null;
    }

    let gen = if rule.generator == "auto" {
        infer_auto_generator(&rule.column_name, col_meta)
    } else {
        rule.generator.as_str()
    };

    match gen {
        "null" => Value::Null,
        "fixed" => Value::String(
            rule.pattern
                .clone()
                .or_else(|| rule.options.as_ref().and_then(|o| o.first().cloned()))
                .unwrap_or_default(),
        ),
        "sequence" => {
            let start = rule.min.unwrap_or(1.0) as i64;
            json!(start + row_idx as i64)
        }
        "chinese_name" => Value::String(format!("{}{}", rng.pick(CN_SURNAMES), rng.pick(CN_GIVEN))),
        "phone_cn" => {
            let pref = *rng.pick(CN_PHONE_PREFIXES);
            let tail = rng.range_u64(10_000_000, 99_999_999);
            Value::String(format!("{pref}{tail}"))
        }
        "id_card_cn" => Value::String(generate_cn_id_card(rng)),
        "email" => {
            let n = rng.range_u64(1000, 999_999);
            let dom = *rng.pick(EMAIL_DOMAINS);
            Value::String(format!("user{n}@{dom}"))
        }
        "uuid" => Value::String(Uuid::new_v4().to_string()),
        "int_range" => {
            let lo = rule.min.unwrap_or(1.0) as i64;
            let hi = rule.max.unwrap_or(10_000.0) as i64;
            let (a, b) = if lo <= hi { (lo, hi) } else { (hi, lo) };
            let span = (b.saturating_sub(a) as u64).saturating_add(1).max(1);
            json!(a.saturating_add((rng.next_u64() % span) as i64))
        }
        "decimal_range" => {
            let lo = rule.min.unwrap_or(1.0);
            let hi = rule.max.unwrap_or(9_999.99);
            let val = lo + (hi - lo) * rng.next_f64();
            let rounded = (val * 100.0).round() / 100.0;
            json!(rounded)
        }
        "date_range" => {
            let base = NaiveDate::from_ymd_opt(2024, 1, 1).unwrap_or_default();
            let days = rng.range_u64(0, 730) as i64;
            let d = base + chrono::Duration::days(days);
            Value::String(d.format("%Y-%m-%d").to_string())
        }
        "datetime_range" => {
            let base = NaiveDate::from_ymd_opt(2024, 1, 1)
                .and_then(|d| d.and_hms_opt(0, 0, 0))
                .unwrap_or_else(|| DateTime::UNIX_EPOCH.naive_utc());
            let secs = rng.range_u64(0, 730 * 86_400) as i64;
            let dt = base + chrono::Duration::seconds(secs);
            Value::String(dt.format("%Y-%m-%d %H:%M:%S").to_string())
        }
        "enum_list" => {
            if let Some(opts) = rule.options.as_ref().filter(|o| !o.is_empty()) {
                Value::String((*rng.pick(opts)).clone())
            } else {
                Value::String("ACTIVE".to_string())
            }
        }
        "regex_simple" => {
            let pat = rule.pattern.as_deref().unwrap_or("CODE-[0-9]{6}");
            Value::String(generate_simple_regex(pat, rng))
        }
        "fk_sample" => {
            if let Some(pool) = fk_pool.filter(|p| !p.is_empty()) {
                (*rng.pick(pool)).clone()
            } else {
                json!(rng.range_u64(1, 100))
            }
        }
        _ => Value::String(format!("sample_{}", row_idx + 1)),
    }
}

pub async fn mock_data_insert(
    state: &AppState,
    request: MockDataInsertRequest,
) -> Result<MockDataInsertResultDto, String> {
    let started = Instant::now();
    let preview_only = request.preview_only.unwrap_or(false);
    let row_count = request.row_count.clamp(1, 100_000);
    if request.rules.is_empty() {
        return Err("请至少配置一个字段生成规则".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if !preview_only && is_profile_read_only(&profile) {
        return Err("连接处于只读模式，禁止执行仿真造数写入".to_string());
    }

    let engine = &profile.db_type;
    let tables = backend
        .list_tables(&request.db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    if !tables.iter().any(|t| t.name == request.table_name) {
        return Err(format!("目标表不存在: {}", request.table_name));
    }
    let cols_meta = backend
        .list_columns(&request.db_name, &request.table_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let col_meta_map: HashMap<String, &ColumnMeta> = cols_meta
        .iter()
        .map(|c| (c.name.to_ascii_lowercase(), c))
        .collect();

    let mut warnings = Vec::new();
    // Sample foreign key reference pools lazily when `fk_sample` rules exist
    let mut fk_pools: HashMap<String, Vec<Value>> = HashMap::new();
    for rule in &request.rules {
        if rule.generator == "fk_sample" {
            if let (Some(fk_tbl), Some(fk_col)) = (
                rule.fk_table.as_deref().map(str::trim).filter(|s| !s.is_empty()),
                rule.fk_column.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            ) {
                if tables.iter().any(|t| t.name == fk_tbl) {
                    let q_ref = quote_table(&request.db_name, fk_tbl, engine);
                    let q_col = quote_ident(fk_col, engine);
                    let sql = match engine {
                        DbEngineType::SqlServer => {
                            format!("SELECT DISTINCT TOP 500 {q_col} FROM {q_ref} WHERE {q_col} IS NOT NULL")
                        }
                        _ => format!(
                            "SELECT DISTINCT {q_col} FROM {q_ref} WHERE {q_col} IS NOT NULL LIMIT 500"
                        ),
                    };
                    match run_collect_rows(&backend, Some(&request.db_name), &sql, Some(500), Some(10)).await {
                        Ok((_, rows)) => {
                            let vals: Vec<Value> = rows
                                .into_iter()
                                .filter_map(|r| r.into_values().next())
                                .filter(|v| !v.is_null())
                                .collect();
                            fk_pools.insert(rule.column_name.clone(), vals);
                        }
                        Err(e) => {
                            warnings.push(format!("外键采样 {fk_tbl}.{fk_col} 失败，已回退随机值: {e}"));
                        }
                    }
                }
            }
        }
    }

    let mut rng = FastRng::seeded();
    let q_tbl = quote_table(&request.db_name, &request.table_name, engine);
    let quoted_cols: Vec<String> = request
        .rules
        .iter()
        .map(|r| quote_ident(&r.column_name, engine))
        .collect();
    let cols_clause = quoted_cols.join(", ");

    let gen_count = if preview_only { row_count.min(20) } else { row_count };
    let mut preview_rows = Vec::with_capacity(20);
    let mut sample_sql = Vec::new();
    let mut inserted_rows = 0usize;
    let mut failed_batches = 0usize;
    let batch_size = request.batch_size.unwrap_or(200).clamp(1, 1_000);

    let mut current_batch: Vec<String> = Vec::with_capacity(batch_size);
    for idx in 0..gen_count {
        let mut row_map = BTreeMap::new();
        let mut val_lits = Vec::with_capacity(request.rules.len());
        for rule in &request.rules {
            let meta = col_meta_map.get(&rule.column_name.to_ascii_lowercase()).copied();
            let fk_pool = fk_pools.get(&rule.column_name).map(Vec::as_slice);
            let val = generate_mock_cell(rule, meta, idx, fk_pool, &mut rng);
            val_lits.push(sql_literal(&val, engine));
            if idx < 20 {
                row_map.insert(rule.column_name.clone(), val);
            }
        }
        if idx < 20 {
            preview_rows.push(row_map);
        }
        let tuple = format!("({})", val_lits.join(", "));
        if sample_sql.len() < 3 {
            sample_sql.push(format!(
                "INSERT INTO {q_tbl} ({cols_clause}) VALUES {tuple};"
            ));
        }

        if !preview_only {
            current_batch.push(tuple);
            if current_batch.len() >= batch_size || idx + 1 == gen_count {
                let batch_len = current_batch.len();
                let sql = format!(
                    "INSERT INTO {q_tbl} ({cols_clause}) VALUES {};",
                    current_batch.join(", ")
                );
                current_batch.clear();
                let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
                match backend
                    .execute_query(
                        QueryReq {
                            database: Some(request.db_name.clone()),
                            sql,
                            limit: None,
                            query_id: None,
                            timeout_sec: Some(60),
                        },
                        tx,
                    )
                    .await
                {
                    Ok(sum) if sum.success => inserted_rows += batch_len,
                    Ok(sum) => {
                        failed_batches += 1;
                        if warnings.len() < 20 {
                            warnings.push(
                                sum.error_message
                                    .unwrap_or_else(|| "批量插入返回失败".to_string()),
                            );
                        }
                    }
                    Err(e) => {
                        failed_batches += 1;
                        if warnings.len() < 20 {
                            warnings.push(state.redactor.redact_text(&e.to_string()));
                        }
                    }
                }
            }
        }
    }

    Ok(MockDataInsertResultDto {
        inserted_rows,
        failed_batches,
        duration_ms: started.elapsed().as_millis() as u64,
        preview_rows,
        sample_sql,
        warnings,
    })
}

// ============================================================================
// 5. Database Users & Privilege Management
// ============================================================================

pub async fn list_db_users(
    state: &AppState,
    profile_id: String,
) -> Result<Vec<DbUserPrivilegeDto>, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    match profile.db_type {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            let sql = "SELECT User AS username, Host AS host, account_locked, Super_priv FROM mysql.user ORDER BY User, Host LIMIT 200";
            let rows = match run_collect_rows(&backend, None, sql, Some(200), Some(15)).await {
                Ok((_, r)) => r,
                Err(_) => {
                    let (_, fallback) = run_collect_rows(
                        &backend,
                        None,
                        "SELECT User AS username, Host AS host FROM mysql.user LIMIT 200",
                        Some(200),
                        Some(15),
                    )
                    .await
                    .unwrap_or_default();
                    fallback
                }
            };
            let mut out = Vec::with_capacity(rows.len());
            for (idx, r) in rows.into_iter().enumerate() {
                let u = r
                    .get("username")
                    .or_else(|| r.get("User"))
                    .map(value_to_display_str)
                    .unwrap_or_default();
                let h = r
                    .get("host")
                    .or_else(|| r.get("Host"))
                    .map(value_to_display_str)
                    .unwrap_or_else(|| "%".to_string());
                let locked = r
                    .get("account_locked")
                    .map(value_to_display_str)
                    .is_some_and(|v| v.eq_ignore_ascii_case("Y") || v == "1");
                let is_super = r
                    .get("Super_priv")
                    .map(value_to_display_str)
                    .is_some_and(|v| v.eq_ignore_ascii_case("Y") || v == "1");

                let mut grants = Vec::new();
                if idx < 30 && !u.is_empty() {
                    let g_sql = format!(
                        "SHOW GRANTS FOR '{}'@'{}'",
                        u.replace('\'', "''"),
                        h.replace('\'', "''")
                    );
                    if let Ok((_, g_rows)) =
                        run_collect_rows(&backend, None, &g_sql, Some(50), Some(5)).await
                    {
                        for gr in g_rows {
                            if let Some(first_val) = gr.values().next() {
                                let line = value_to_display_str(first_val);
                                if !line.is_empty() {
                                    grants.push(line);
                                }
                            }
                        }
                    }
                }
                out.push(DbUserPrivilegeDto {
                    username: u,
                    host: Some(h),
                    roles: Vec::new(),
                    is_superuser: is_super,
                    locked,
                    grants,
                });
            }
            Ok(out)
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let sql = "SELECT r.rolname AS username, r.rolsuper AS is_super, (NOT r.rolcanlogin) AS locked, \
                       COALESCE((SELECT string_agg(b.rolname, ',') FROM pg_auth_members m JOIN pg_roles b ON m.roleid = b.oid WHERE m.member = r.oid), '') AS roles \
                       FROM pg_roles r ORDER BY r.rolname LIMIT 200";
            let (_, rows) = run_collect_rows(&backend, None, sql, Some(200), Some(15))
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            Ok(rows
                .into_iter()
                .map(|r| {
                    let roles_raw = r
                        .get("roles")
                        .map(value_to_display_str)
                        .unwrap_or_default();
                    let roles: Vec<String> = roles_raw
                        .split(',')
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string)
                        .collect();
                    let is_super = r
                        .get("is_super")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let locked = r.get("locked").and_then(Value::as_bool).unwrap_or(false);
                    DbUserPrivilegeDto {
                        username: r
                            .get("username")
                            .map(value_to_display_str)
                            .unwrap_or_default(),
                        host: None,
                        roles,
                        is_superuser: is_super,
                        locked,
                        grants: Vec::new(),
                    }
                })
                .collect())
        }
        DbEngineType::SqlServer => {
            let sql = "SELECT name AS username, is_disabled AS locked, IS_SRVROLEMEMBER('sysadmin', name) AS is_super \
                       FROM sys.server_principals WHERE type IN ('S', 'U', 'G') ORDER BY name";
            let (_, rows) = run_collect_rows(&backend, None, sql, Some(200), Some(15))
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            Ok(rows
                .into_iter()
                .map(|r| DbUserPrivilegeDto {
                    username: r
                        .get("username")
                        .map(value_to_display_str)
                        .unwrap_or_default(),
                    host: None,
                    roles: Vec::new(),
                    is_superuser: r
                        .get("is_super")
                        .and_then(Value::as_i64)
                        .unwrap_or(0)
                        == 1,
                    locked: r
                        .get("locked")
                        .and_then(|v| v.as_bool().or_else(|| v.as_i64().map(|n| n != 0)))
                        .unwrap_or(false),
                    grants: Vec::new(),
                })
                .collect())
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            let sql = "SELECT USERNAME, ACCOUNT_STATUS FROM DBA_USERS ORDER BY USERNAME";
            let rows = match run_collect_rows(&backend, None, sql, Some(200), Some(15)).await {
                Ok((_, r)) => r,
                Err(_) => run_collect_rows(
                    &backend,
                    None,
                    "SELECT USERNAME, 'OPEN' AS ACCOUNT_STATUS FROM ALL_USERS ORDER BY USERNAME",
                    Some(200),
                    Some(15),
                )
                .await
                .map(|(_, r)| r)
                .unwrap_or_default(),
            };
            Ok(rows
                .into_iter()
                .map(|r| {
                    let u = r
                        .get("USERNAME")
                        .or_else(|| r.get("username"))
                        .map(value_to_display_str)
                        .unwrap_or_default();
                    let status = r
                        .get("ACCOUNT_STATUS")
                        .or_else(|| r.get("account_status"))
                        .map(value_to_display_str)
                        .unwrap_or_default();
                    DbUserPrivilegeDto {
                        is_superuser: u.eq_ignore_ascii_case("SYS")
                            || u.eq_ignore_ascii_case("SYSTEM")
                            || u.eq_ignore_ascii_case("SYSDBA"),
                        locked: status.to_ascii_uppercase().contains("LOCK"),
                        username: u,
                        host: None,
                        roles: Vec::new(),
                        grants: vec![format!("STATUS: {status}")],
                    }
                })
                .collect())
        }
        _ => Ok(vec![DbUserPrivilegeDto {
            username: "local".to_string(),
            host: Some("localhost".to_string()),
            roles: vec!["OWNER".to_string()],
            is_superuser: true,
            locked: false,
            grants: vec!["LOCAL FILE ACCESS".to_string()],
        }]),
    }
}

fn is_allowed_privilege_statement(sql: &str) -> bool {
    let trimmed = sql.trim().trim_start_matches(|c: char| c.is_whitespace());
    let upper = trimmed.to_ascii_uppercase();
    let allowed_prefixes = [
        "CREATE USER ",
        "ALTER USER ",
        "DROP USER ",
        "CREATE ROLE ",
        "ALTER ROLE ",
        "DROP ROLE ",
        "CREATE LOGIN ",
        "ALTER LOGIN ",
        "DROP LOGIN ",
        "GRANT ",
        "REVOKE ",
        "SET PASSWORD ",
        "FLUSH PRIVILEGES",
    ];
    allowed_prefixes.iter().any(|p| upper.starts_with(p))
}

pub async fn execute_db_privilege_sql(
    state: &AppState,
    profile_id: String,
    statements: Vec<String>,
) -> Result<ExecuteDbPrivilegeSqlResultDto, String> {
    if statements.is_empty() {
        return Ok(ExecuteDbPrivilegeSqlResultDto {
            executed: 0,
            message: "没有需要执行的权限语句".to_string(),
        });
    }
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if is_profile_read_only(&profile) {
        return Err("连接处于只读模式，禁止执行用户与权限变更 SQL".to_string());
    }

    for stmt in &statements {
        if !is_allowed_privilege_statement(stmt) {
            return Err(format!(
                "安全限制：权限管理接口仅允许 CREATE/ALTER/DROP USER|ROLE|LOGIN 与 GRANT/REVOKE 语句，已拦截：{}",
                stmt.chars().take(80).collect::<String>()
            ));
        }
    }

    let mut executed = 0usize;
    for stmt in &statements {
        let trimmed = stmt.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
        let sum = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: trimmed.to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: Some(30),
                },
                tx,
            )
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
        if !sum.success {
            return Err(state.redactor.redact_text(
                sum.error_message.as_deref().unwrap_or("执行权限 SQL 失败"),
            ));
        }
        executed += 1;
    }

    Ok(ExecuteDbPrivilegeSqlResultDto {
        executed,
        message: format!("已成功执行 {executed} 条用户与权限语句"),
    })
}

// ============================================================================
// 6. Extra Database Objects (Triggers, Events, Sequences, Partitions, Stats)
// ============================================================================

pub async fn list_db_objects_extra(
    state: &AppState,
    profile_id: String,
    db_name: String,
) -> Result<DbExtraObjectsDto, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let mut out = DbExtraObjectsDto::default();
    let esc_db = db_name.replace('\'', "''");

    // Populate base table stats from list_tables metadata first
    if let Ok(tables) = backend.list_tables(&db_name).await {
        for t in tables {
            out.table_stats.insert(
                t.name,
                DbTableStatDto {
                    approx_rows: t.estimated_rows,
                    data_bytes: t.data_size_kb.map(|kb| (kb * 1024.0) as u64),
                    comment: t.comment,
                },
            );
        }
    }

    match profile.db_type {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!(
                    "SELECT TRIGGER_NAME, EVENT_OBJECT_TABLE, ACTION_TIMING, EVENT_MANIPULATION, ACTION_STATEMENT \
                     FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = '{esc_db}' ORDER BY TRIGGER_NAME LIMIT 300"
                ),
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.triggers.push(DbTriggerDto {
                        name: get_ci(&r, "TRIGGER_NAME"),
                        table_name: get_ci(&r, "EVENT_OBJECT_TABLE"),
                        timing: get_ci(&r, "ACTION_TIMING"),
                        event: get_ci(&r, "EVENT_MANIPULATION"),
                        definition: get_ci_opt(&r, "ACTION_STATEMENT"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!(
                    "SELECT EVENT_NAME, COALESCE(INTERVAL_VALUE, EXECUTE_AT, EVENT_TYPE) AS schedule, STATUS, EVENT_DEFINITION \
                     FROM information_schema.EVENTS WHERE EVENT_SCHEMA = '{esc_db}' ORDER BY EVENT_NAME LIMIT 200"
                ),
                Some(200),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.events.push(DbEventDto {
                        name: get_ci(&r, "EVENT_NAME"),
                        schedule: get_ci(&r, "schedule"),
                        status: get_ci(&r, "STATUS"),
                        definition: get_ci_opt(&r, "EVENT_DEFINITION"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!(
                    "SELECT TABLE_NAME, PARTITION_NAME, PARTITION_METHOD, TABLE_ROWS \
                     FROM information_schema.PARTITIONS WHERE TABLE_SCHEMA = '{esc_db}' AND PARTITION_NAME IS NOT NULL \
                     ORDER BY TABLE_NAME, PARTITION_ORDINAL_POSITION LIMIT 500"
                ),
                Some(500),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.partitions.push(DbPartitionDto {
                        table_name: get_ci(&r, "TABLE_NAME"),
                        partition_name: get_ci(&r, "PARTITION_NAME"),
                        method: get_ci_opt(&r, "PARTITION_METHOD"),
                        table_rows: get_ci_u64(&r, "TABLE_ROWS"),
                    });
                }
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT trigger_name, event_object_table, action_timing, event_manipulation, action_statement \
                 FROM information_schema.triggers WHERE trigger_schema NOT IN ('pg_catalog','information_schema') \
                 ORDER BY trigger_name LIMIT 300",
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.triggers.push(DbTriggerDto {
                        name: get_ci(&r, "trigger_name"),
                        table_name: get_ci(&r, "event_object_table"),
                        timing: get_ci(&r, "action_timing"),
                        event: get_ci(&r, "event_manipulation"),
                        definition: get_ci_opt(&r, "action_statement"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT sequencename, COALESCE(last_value::text, start_value::text) AS current_val, increment_by::text AS inc \
                 FROM pg_sequences WHERE schemaname NOT IN ('pg_catalog','information_schema') ORDER BY sequencename LIMIT 300",
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.sequences.push(DbSequenceDto {
                        name: get_ci(&r, "sequencename"),
                        current_value: get_ci_opt(&r, "current_val"),
                        increment_by: get_ci_opt(&r, "inc"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT parent.relname AS table_name, child.relname AS partition_name, child.reltuples::bigint AS table_rows \
                 FROM pg_inherits i JOIN pg_class parent ON i.inhparent = parent.oid JOIN pg_class child ON i.inhrelid = child.oid \
                 ORDER BY parent.relname, child.relname LIMIT 500",
                Some(500),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.partitions.push(DbPartitionDto {
                        table_name: get_ci(&r, "table_name"),
                        partition_name: get_ci(&r, "partition_name"),
                        method: Some("INHERITS/DECLARATIVE".to_string()),
                        table_rows: get_ci_u64(&r, "table_rows"),
                    });
                }
            }
        }
        DbEngineType::Sqlite => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT name, tbl_name, sql FROM sqlite_master WHERE type = 'trigger' ORDER BY name",
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.triggers.push(DbTriggerDto {
                        name: get_ci(&r, "name"),
                        table_name: get_ci(&r, "tbl_name"),
                        timing: "SQLITE".to_string(),
                        event: "TRIGGER".to_string(),
                        definition: get_ci_opt(&r, "sql"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT name, seq FROM sqlite_sequence ORDER BY name",
                Some(200),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.sequences.push(DbSequenceDto {
                        name: get_ci(&r, "name"),
                        current_value: get_ci_opt(&r, "seq"),
                        increment_by: Some("1".to_string()),
                    });
                }
            }
        }
        DbEngineType::SqlServer => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT tr.name AS trigger_name, OBJECT_NAME(tr.parent_id) AS table_name, OBJECT_DEFINITION(tr.object_id) AS def \
                 FROM sys.triggers tr WHERE tr.parent_id > 0 ORDER BY tr.name",
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.triggers.push(DbTriggerDto {
                        name: get_ci(&r, "trigger_name"),
                        table_name: get_ci(&r, "table_name"),
                        timing: "AFTER".to_string(),
                        event: "DML".to_string(),
                        definition: get_ci_opt(&r, "def"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                "SELECT name, CAST(current_value AS NVARCHAR(64)) AS cur_val, CAST(increment AS NVARCHAR(64)) AS inc FROM sys.sequences ORDER BY name",
                Some(200),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.sequences.push(DbSequenceDto {
                        name: get_ci(&r, "name"),
                        current_value: get_ci_opt(&r, "cur_val"),
                        increment_by: get_ci_opt(&r, "inc"),
                    });
                }
            }
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!(
                    "SELECT TRIGGER_NAME, TABLE_NAME, TRIGGER_TYPE, TRIGGERING_EVENT, TRIGGER_BODY \
                     FROM ALL_TRIGGERS WHERE OWNER = UPPER('{esc_db}') FETCH FIRST 300 ROWS ONLY"
                ),
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.triggers.push(DbTriggerDto {
                        name: get_ci(&r, "TRIGGER_NAME"),
                        table_name: get_ci(&r, "TABLE_NAME"),
                        timing: get_ci(&r, "TRIGGER_TYPE"),
                        event: get_ci(&r, "TRIGGERING_EVENT"),
                        definition: get_ci_opt(&r, "TRIGGER_BODY"),
                    });
                }
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!(
                    "SELECT SEQUENCE_NAME, LAST_NUMBER, INCREMENT_BY FROM ALL_SEQUENCES WHERE SEQUENCE_OWNER = UPPER('{esc_db}') FETCH FIRST 300 ROWS ONLY"
                ),
                Some(300),
                Some(10),
            )
            .await
            {
                for r in rows {
                    out.sequences.push(DbSequenceDto {
                        name: get_ci(&r, "SEQUENCE_NAME"),
                        current_value: get_ci_opt(&r, "LAST_NUMBER"),
                        increment_by: get_ci_opt(&r, "INCREMENT_BY"),
                    });
                }
            }
        }
        _ => {}
    }

    Ok(out)
}

fn get_ci(row: &BTreeMap<String, Value>, key: &str) -> String {
    get_ci_opt(row, key).unwrap_or_default()
}

fn get_ci_opt(row: &BTreeMap<String, Value>, key: &str) -> Option<String> {
    if let Some(v) = row.get(key) {
        let s = value_to_display_str(v);
        if !s.is_empty() {
            return Some(s);
        }
    }
    for (k, v) in row {
        if k.eq_ignore_ascii_case(key) && !v.is_null() {
            let s = value_to_display_str(v);
            if !s.is_empty() {
                return Some(s);
            }
        }
    }
    None
}

fn get_ci_u64(row: &BTreeMap<String, Value>, key: &str) -> Option<u64> {
    get_ci_opt(row, key).and_then(|s| s.trim().parse::<u64>().ok())
}

// ============================================================================
// 7. Safe Git Workspace Integration (Status / Diff / Commit)
// ============================================================================

#[cfg(target_os = "windows")]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_git(cmd: &mut std::process::Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_git(_cmd: &mut std::process::Command) {}

fn validate_git_workspace_dir(state: &AppState, raw_dir: &str) -> Result<PathBuf, String> {
    let trimmed = raw_dir.trim();
    if trimmed.is_empty() {
        return Err("Git 工作区目录不能为空".to_string());
    }
    reject_traversal_components(Path::new(trimmed)).map_err(|e| e.to_string())?;
    let canon = canonicalize_existing_path(Path::new(trimmed)).map_err(|e| e.to_string())?;
    if !canon.is_dir() {
        return Err(format!("指定路径不是有效目录: {trimmed}"));
    }
    // Block inspecting internal credential storage directory directly
    if let Ok(storage_canon) = canonicalize_existing_path(&state.storage_dir) {
        if canon == storage_canon {
            return Err("安全限制：禁止直接对内部状态根目录执行 Git 操作".to_string());
        }
    }
    Ok(canon)
}

fn validate_git_rel_file(file: &str) -> Result<String, String> {
    let trimmed = file.trim();
    if trimmed.is_empty() {
        return Err("文件路径不能为空".to_string());
    }
    if trimmed.starts_with('-') {
        return Err("安全限制：Git 文件路径不能以 '-' 开头".to_string());
    }
    if trimmed.chars().any(char::is_control) {
        return Err("安全限制：Git 文件路径包含非法控制字符".to_string());
    }
    let p = Path::new(trimmed);
    if p.is_absolute() {
        return Err("安全限制：Git 文件路径必须为仓库内相对路径".to_string());
    }
    reject_traversal_components(p).map_err(|e| e.to_string())?;
    Ok(trimmed.to_string())
}

/// Parses `git status --porcelain=v1 -b` stdout into `GitWorkspaceStatusDto`.
pub fn parse_git_porcelain_status(output: &str) -> GitWorkspaceStatusDto {
    let mut branch = "HEAD".to_string();
    let mut ahead = 0usize;
    let mut behind = 0usize;
    let mut files = Vec::new();

    for line in output.lines() {
        if let Some(hdr) = line.strip_prefix("## ") {
            let main_part = hdr.split("...").next().unwrap_or(hdr);
            let br = main_part.split_whitespace().next().unwrap_or("HEAD");
            branch = br.to_string();
            if let Some(bracket_start) = hdr.find('[') {
                if let Some(bracket_end) = hdr[bracket_start..].find(']') {
                    let inside = &hdr[bracket_start + 1..bracket_start + bracket_end];
                    for part in inside.split(',') {
                        let t = part.trim();
                        if let Some(rest) = t.strip_prefix("ahead ") {
                            ahead = rest.trim().parse().unwrap_or(0);
                        } else if let Some(rest) = t.strip_prefix("behind ") {
                            behind = rest.trim().parse().unwrap_or(0);
                        }
                    }
                }
            }
            continue;
        }
        if line.len() < 4 {
            continue;
        }
        let x = line.as_bytes()[0] as char;
        let y = line.as_bytes()[1] as char;
        let raw_path = line[3..].trim();
        let path = raw_path
            .rsplit(" -> ")
            .next()
            .unwrap_or(raw_path)
            .trim_matches('"')
            .to_string();
        let (status, staged) = if x == '?' && y == '?' {
            ("?".to_string(), false)
        } else if x != ' ' && x != '?' {
            (x.to_string(), true)
        } else {
            (y.to_string(), false)
        };
        files.push(GitWorkspaceFileDto {
            path,
            status,
            staged,
        });
    }

    GitWorkspaceStatusDto {
        is_git_repo: true,
        branch,
        ahead,
        behind,
        files,
    }
}

pub async fn git_workspace_status(
    state: &AppState,
    dir_path: String,
) -> Result<GitWorkspaceStatusDto, String> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (state, dir_path);
        return Ok(GitWorkspaceStatusDto {
            is_git_repo: false,
            branch: String::new(),
            ahead: 0,
            behind: 0,
            files: Vec::new(),
        });
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let canon = validate_git_workspace_dir(state, &dir_path)?;
        tokio::task::spawn_blocking(move || {
            let mut cmd = std::process::Command::new("git");
            cmd.arg("-C")
                .arg(&canon)
                .args(["status", "--porcelain=v1", "-b"]);
            configure_hidden_git(&mut cmd);
            let Ok(out) = cmd.output() else {
                return Ok(GitWorkspaceStatusDto {
                    is_git_repo: false,
                    branch: String::new(),
                    ahead: 0,
                    behind: 0,
                    files: Vec::new(),
                });
            };
            if !out.status.success() {
                return Ok(GitWorkspaceStatusDto {
                    is_git_repo: false,
                    branch: String::new(),
                    ahead: 0,
                    behind: 0,
                    files: Vec::new(),
                });
            }
            let stdout = String::from_utf8_lossy(&out.stdout);
            Ok(parse_git_porcelain_status(&stdout))
        })
        .await
        .map_err(|e| e.to_string())?
    }
}

pub async fn git_workspace_diff(
    state: &AppState,
    dir_path: String,
    file_path: Option<String>,
) -> Result<String, String> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (state, dir_path, file_path);
        return Err("当前运行环境不支持本地 Git 命令行调用".to_string());
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let canon = validate_git_workspace_dir(state, &dir_path)?;
        let clean_file = match file_path.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            Some(f) => Some(validate_git_rel_file(f)?),
            None => None,
        };
        tokio::task::spawn_blocking(move || {
            let mut cmd = std::process::Command::new("git");
            cmd.arg("-C").arg(&canon).args(["diff", "HEAD"]);
            if let Some(ref f) = clean_file {
                cmd.arg("--").arg(f);
            }
            configure_hidden_git(&mut cmd);
            let out = cmd
                .output()
                .map_err(|e| format!("调用本机 git 失败: {e}"))?;
            let text = String::from_utf8_lossy(&out.stdout).into_owned();
            if !text.trim().is_empty() {
                return Ok(text);
            }
            // Fallback for untracked / initial-commit repos
            let mut cmd2 = std::process::Command::new("git");
            cmd2.arg("-C").arg(&canon).arg("diff");
            if let Some(ref f) = clean_file {
                cmd2.arg("--").arg(f);
            }
            configure_hidden_git(&mut cmd2);
            let out2 = cmd2
                .output()
                .map_err(|e| format!("调用本机 git diff 失败: {e}"))?;
            Ok(String::from_utf8_lossy(&out2.stdout).into_owned())
        })
        .await
        .map_err(|e| e.to_string())?
    }
}

pub async fn git_workspace_commit(
    state: &AppState,
    dir_path: String,
    message: String,
    files: Option<Vec<String>>,
) -> Result<String, String> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (state, dir_path, message, files);
        return Err("当前运行环境不支持本地 Git 提交".to_string());
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let msg = message.trim().to_string();
        if msg.is_empty() {
            return Err("提交说明 (Commit Message) 不能为空".to_string());
        }
        let canon = validate_git_workspace_dir(state, &dir_path)?;
        let safe_files: Option<Vec<String>> = match files {
            Some(list) if !list.is_empty() => {
                let mut v = Vec::with_capacity(list.len());
                for f in list {
                    v.push(validate_git_rel_file(&f)?);
                }
                Some(v)
            }
            _ => None,
        };

        tokio::task::spawn_blocking(move || {
            let mut add_cmd = std::process::Command::new("git");
            add_cmd.arg("-C").arg(&canon).arg("add");
            if let Some(ref list) = safe_files {
                add_cmd.arg("--");
                for f in list {
                    add_cmd.arg(f);
                }
            } else {
                add_cmd.arg("-A");
            }
            configure_hidden_git(&mut add_cmd);
            let add_out = add_cmd
                .output()
                .map_err(|e| format!("git add 执行失败: {e}"))?;
            if !add_out.status.success() {
                return Err(format!(
                    "git add 失败: {}",
                    String::from_utf8_lossy(&add_out.stderr).trim()
                ));
            }

            let mut commit_cmd = std::process::Command::new("git");
            commit_cmd
                .arg("-C")
                .arg(&canon)
                .args(["commit", "-m", &msg]);
            configure_hidden_git(&mut commit_cmd);
            let commit_out = commit_cmd
                .output()
                .map_err(|e| format!("git commit 执行失败: {e}"))?;
            if !commit_out.status.success() {
                let stderr = String::from_utf8_lossy(&commit_out.stderr);
                let stdout = String::from_utf8_lossy(&commit_out.stdout);
                return Err(format!("git commit 失败: {} {}", stderr.trim(), stdout.trim()));
            }
            Ok(String::from_utf8_lossy(&commit_out.stdout).trim().to_string())
        })
        .await
        .map_err(|e| e.to_string())?
    }
}

// ============================================================================
// 8. Local Automation Tasks (Persist + Execute)
// ============================================================================

fn load_automation_tasks_from_disk(storage_dir: &Path) -> Vec<AutomationTaskDto> {
    let path = storage_dir.join(AUTOMATION_TASKS_FILE);
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<AutomationTaskDto>>(&raw).unwrap_or_default()
}

fn save_automation_tasks_to_disk(
    storage_dir: &Path,
    tasks: &[AutomationTaskDto],
) -> Result<(), String> {
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let payload = serde_json::to_string_pretty(tasks).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&storage_dir.join(AUTOMATION_TASKS_FILE), payload.as_bytes())
}

pub async fn automation_list_tasks(state: &AppState) -> Result<Vec<AutomationTaskDto>, String> {
    Ok(load_automation_tasks_from_disk(&state.storage_dir))
}

pub async fn automation_save_task(
    state: &AppState,
    mut task: AutomationTaskDto,
) -> Result<Vec<AutomationTaskDto>, String> {
    if task.name.trim().is_empty() {
        return Err("自动化任务名称不能为空".to_string());
    }
    if task.id.trim().is_empty() {
        task.id = Uuid::new_v4().to_string();
    }
    let mut tasks = load_automation_tasks_from_disk(&state.storage_dir);
    if let Some(existing) = tasks.iter_mut().find(|t| t.id == task.id) {
        *existing = task;
    } else {
        tasks.push(task);
    }
    save_automation_tasks_to_disk(&state.storage_dir, &tasks)?;
    Ok(tasks)
}

pub async fn automation_delete_task(
    state: &AppState,
    task_id: String,
) -> Result<Vec<AutomationTaskDto>, String> {
    let mut tasks = load_automation_tasks_from_disk(&state.storage_dir);
    tasks.retain(|t| t.id != task_id);
    save_automation_tasks_to_disk(&state.storage_dir, &tasks)?;
    Ok(tasks)
}

pub async fn automation_run_task(
    state: &AppState,
    task_id: String,
) -> Result<AutomationRunLogDto, String> {
    let started = Instant::now();
    let started_at = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();
    let mut tasks = load_automation_tasks_from_disk(&state.storage_dir);
    let task = tasks
        .iter()
        .find(|t| t.id == task_id)
        .cloned()
        .ok_or_else(|| format!("未找到自动化任务: {task_id}"))?;

    let cfg: Value = serde_json::from_str(&task.config_json).unwrap_or_else(|_| json!({}));
    let default_export_dir = state.storage_dir.join("exports");
    let _ = std::fs::create_dir_all(&default_export_dir);

    let run_outcome: Result<(String, Option<String>), String> = match task.kind.as_str() {
        "sql_script" => {
            let sql = cfg
                .get("sql")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "sql_script 任务缺少 configJson.sql 配置".to_string())?;
            let (_prof, backend) = state
                .resolve_backend_pub(&task.profile_id, None)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            let (_, rows) = run_collect_rows(&backend, task.db_name.as_deref(), sql, Some(5_000), Some(60)).await?;
            Ok((format!("SQL 脚本执行完成，返回 {} 行", rows.len()), None))
        }
        "query_export" => {
            let sql = cfg
                .get("sql")
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "query_export 任务缺少 configJson.sql 配置".to_string())?;
            let fmt_str = cfg
                .get("format")
                .and_then(Value::as_str)
                .unwrap_or("csv")
                .to_ascii_lowercase();
            let format = match fmt_str.as_str() {
                "json" | "ndjson" => IoFormat::Json,
                "xlsx" => IoFormat::Xlsx,
                "parquet" => IoFormat::Parquet,
                _ => IoFormat::Csv,
            };
            let out_path = match cfg.get("outputPath").and_then(Value::as_str).filter(|s| !s.trim().is_empty()) {
                Some(p) => state.validate_write_path_pub(p)?,
                None => default_export_dir.join(format!(
                    "auto_{}_{}.{}",
                    task.id.chars().take(8).collect::<String>(),
                    Local::now().format("%Y%m%d_%H%M%S"),
                    format.extension()
                )),
            };
            let (_prof, backend) = state
                .resolve_backend_pub(&task.profile_id, None)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            let (cols, rows) =
                run_collect_rows(&backend, task.db_name.as_deref(), sql, Some(50_000), Some(60))
                    .await?;
            let out_clone = out_path.clone();
            let written = tokio::task::spawn_blocking(move || -> Result<usize, String> {
                let mut writer = StreamingExportWriter::create(&out_clone, format, None, false)
                    .map_err(|e| e.to_string())?;
                writer.write_header(&cols).map_err(|e| e.to_string())?;
                for r in &rows {
                    let row_vec: Vec<Value> = cols
                        .iter()
                        .map(|c| r.get(c).cloned().unwrap_or(Value::Null))
                        .collect();
                    writer.write_row(row_vec).map_err(|e| e.to_string())?;
                }
                writer.finish().map_err(|e| e.to_string())
            })
            .await
            .map_err(|e| e.to_string())??;
            let disp = normalize_display_path(&out_path);
            Ok((format!("已定时导出 {written} 行至 {disp}"), Some(disp)))
        }
        "sql_backup" => {
            let db_name = task
                .db_name
                .clone()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| "main".to_string());
            let gzip = cfg.get("gzip").and_then(Value::as_bool).unwrap_or(false);
            let ext = if gzip { "sql.gz" } else { "sql" };
            let output_path = cfg
                .get("outputPath")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
                .map(ToString::to_string)
                .unwrap_or_else(|| {
                    default_export_dir
                        .join(format!(
                            "backup_{}_{}.{ext}",
                            db_name,
                            Local::now().format("%Y%m%d_%H%M%S")
                        ))
                        .to_string_lossy()
                        .into_owned()
                });
            let res = enhanced_sql_dump(
                state,
                EnhancedSqlDumpRequest {
                    profile_id: task.profile_id.clone(),
                    db_name,
                    output_path,
                    tables: cfg.get("tables").and_then(|v| {
                        v.as_array().map(|a| {
                            a.iter()
                                .filter_map(|x| x.as_str().map(ToString::to_string))
                                .collect()
                        })
                    }),
                    mode: cfg
                        .get("mode")
                        .and_then(Value::as_str)
                        .unwrap_or("both")
                        .to_string(),
                    batch_insert_size: cfg
                        .get("batchInsertSize")
                        .and_then(Value::as_u64)
                        .map(|n| n as usize),
                    gzip: Some(gzip),
                    include_drop_table: cfg.get("includeDropTable").and_then(Value::as_bool),
                    include_routines: cfg.get("includeRoutines").and_then(Value::as_bool),
                },
            )
            .await?;
            Ok((
                format!(
                    "备份完成：{} 张表 / {} 行 ({} bytes)",
                    res.table_count, res.row_count, res.bytes_written
                ),
                Some(res.output_path),
            ))
        }
        "schema_diff" => {
            let target_profile_id = cfg
                .get("targetProfileId")
                .and_then(Value::as_str)
                .unwrap_or(&task.profile_id)
                .to_string();
            let source_db = task.db_name.clone().unwrap_or_else(|| "main".to_string());
            let target_db = cfg
                .get("targetDb")
                .and_then(Value::as_str)
                .unwrap_or(&source_db)
                .to_string();
            let diff = whole_db_schema_diff(
                state,
                WholeDbSchemaDiffRequest {
                    source_profile_id: task.profile_id.clone(),
                    source_db,
                    target_profile_id,
                    target_db,
                    tables: None,
                    include_indexes: Some(true),
                    include_foreign_keys: Some(true),
                },
            )
            .await?;
            Ok((
                format!(
                    "结构巡检完成：共 {} 表（差异 {} / 仅源 {} / 仅目标 {} / 一致 {}）",
                    diff.total_tables,
                    diff.different_count,
                    diff.only_source_count,
                    diff.only_target_count,
                    diff.identical_count
                ),
                None,
            ))
        }
        "data_transfer" => {
            let source_table = cfg
                .get("sourceTable")
                .and_then(Value::as_str)
                .ok_or_else(|| "data_transfer 任务缺少 sourceTable 配置".to_string())?
                .to_string();
            let target_table = cfg
                .get("targetTable")
                .and_then(Value::as_str)
                .unwrap_or(&source_table)
                .to_string();
            let source_db = task.db_name.clone().unwrap_or_else(|| "main".to_string());
            let target_db = cfg
                .get("targetDb")
                .and_then(Value::as_str)
                .unwrap_or(&source_db)
                .to_string();
            let target_profile_id = cfg
                .get("targetProfileId")
                .and_then(Value::as_str)
                .unwrap_or(&task.profile_id)
                .to_string();
            let diff = streaming_data_diff(
                state,
                StreamingDataDiffRequest {
                    source_profile_id: task.profile_id.clone(),
                    source_db,
                    source_table,
                    target_profile_id,
                    target_db,
                    target_table,
                    key_columns: None,
                    chunk_size: Some(1_000),
                    max_rows: Some(10_000),
                },
            )
            .await?;
            Ok((
                format!(
                    "数据同步比对完成：需新增 {} / 更新 {} / 删除 {}（一致 {}）",
                    diff.insert_count, diff.update_count, diff.delete_count, diff.identical_count
                ),
                None,
            ))
        }
        other => Err(format!("不支持的自动化任务类型: {other}")),
    };

    let (success, summary, output_path) = match run_outcome {
        Ok((s, out)) => (true, s, out),
        Err(e) => (false, e, None),
    };

    if let Some(t) = tasks.iter_mut().find(|t| t.id == task_id) {
        t.last_run_at = Some(started_at.clone());
        t.last_status = Some(if success { "ok" } else { "error" }.to_string());
        t.last_message = Some(summary.clone());
    }
    let _ = save_automation_tasks_to_disk(&state.storage_dir, &tasks);

    let log_entry = AutomationRunLogDto {
        task_id: task_id.clone(),
        started_at,
        duration_ms: started.elapsed().as_millis() as u64,
        success,
        summary,
        output_path,
    };
    let _ = append_automation_log_to_disk(&state.storage_dir, &log_entry);

    // Trigger outbound webhook notification when configured and notify_on matches
    if let Some(raw_url) = task
        .webhook_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let notify_mode = task
            .notify_on
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("failure")
            .to_ascii_lowercase();
        let should_notify = match notify_mode.as_str() {
            "always" => true,
            "failure" => !log_entry.success,
            _ => false,
        };
        if should_notify {
            let kind = task
                .webhook_kind
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("generic");
            let status_label = if log_entry.success { "成功" } else { "失败" };
            let title = format!("[PacerGrip 自动化任务{status_label}] {}", task.name);
            let text = format!(
                "{title}\n任务类型: {}\n开始时间: {}\n耗时: {} ms\n结果摘要: {}",
                task.kind, log_entry.started_at, log_entry.duration_ms, log_entry.summary
            );
            let details = json!({
                "taskId": log_entry.task_id,
                "taskName": task.name,
                "kind": task.kind,
                "success": log_entry.success,
                "durationMs": log_entry.duration_ms,
                "startedAt": log_entry.started_at,
                "summary": log_entry.summary,
                "outputPath": log_entry.output_path,
            });
            if let Err(err) = send_automation_webhook(raw_url, kind, &title, &text, details).await {
                log::warn!("Automation webhook dispatch failed for task {}: {err}", task.id);
            }
        }
    }

    Ok(log_entry)
}

static AUTOMATION_LOG_LOCK: OnceLock<StdMutex<()>> = OnceLock::new();
static AUTOMATION_TICK_FIRED: OnceLock<StdMutex<HashSet<(String, String, String)>>> =
    OnceLock::new();

fn load_automation_logs_from_disk(storage_dir: &Path) -> Vec<AutomationRunLogDto> {
    let path = storage_dir.join(AUTOMATION_LOGS_FILE);
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<AutomationRunLogDto>>(&raw).unwrap_or_default()
}

fn append_automation_log_to_disk(
    storage_dir: &Path,
    entry: &AutomationRunLogDto,
) -> Result<(), String> {
    let lock = AUTOMATION_LOG_LOCK.get_or_init(|| StdMutex::new(()));
    let _guard = match lock.lock() {
        Ok(g) => g,
        Err(poison) => poison.into_inner(),
    };
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let mut logs = load_automation_logs_from_disk(storage_dir);
    logs.push(entry.clone());
    if logs.len() > MAX_AUTOMATION_LOGS {
        let drop_n = logs.len() - MAX_AUTOMATION_LOGS;
        logs.drain(..drop_n);
    }
    let payload = serde_json::to_string_pretty(&logs).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&storage_dir.join(AUTOMATION_LOGS_FILE), payload.as_bytes())
}

/// Lists persisted automation execution logs (newest first), optionally filtered by `task_id`.
pub async fn automation_list_logs(
    state: &AppState,
    task_id: Option<String>,
) -> Result<Vec<AutomationRunLogDto>, String> {
    let filter_id = task_id
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);
    let logs = load_automation_logs_from_disk(&state.storage_dir);
    let out = logs
        .into_iter()
        .rev()
        .filter(|entry| match &filter_id {
            Some(tid) => entry.task_id == *tid,
            None => true,
        })
        .collect();
    Ok(out)
}

fn validate_webhook_url(raw: &str) -> Result<url::Url, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Webhook URL 不能为空".to_string());
    }
    let parsed =
        url::Url::parse(trimmed).map_err(|e| format!("Webhook URL 格式非法: {e}"))?;
    let scheme = parsed.scheme().to_ascii_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("Webhook URL 仅支持 http:// 或 https:// 协议".to_string());
    }
    let host = parsed
        .host_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Webhook URL 缺少主机名".to_string())?;
    let host_low = host.trim_matches(|c| c == '[' || c == ']').to_ascii_lowercase();
    if matches!(
        host_low.as_str(),
        "169.254.169.254"
            | "100.100.100.200"
            | "metadata.google.internal"
            | "metadata.goog"
            | "instance-data"
            | "fd00:ec2::254"
            | "0.0.0.0"
            | "::"
    ) {
        return Err(format!(
            "安全限制：禁止向云元数据或保留地址发送 Webhook 请求 ({host})"
        ));
    }
    if let Ok(ip) = host_low.parse::<IpAddr>() {
        let blocked = match ip {
            IpAddr::V4(v4) => v4.is_link_local() || v4.is_unspecified() || v4.is_multicast(),
            IpAddr::V6(v6) => {
                v6.is_unspecified()
                    || v6.is_multicast()
                    || (v6.segments()[0] & 0xffc0) == 0xfe80
            }
        };
        if blocked {
            return Err(format!(
                "安全限制：禁止向链路本地或未指定网段地址发送 Webhook 请求 ({host})"
            ));
        }
    }
    Ok(parsed)
}

fn build_webhook_payload(webhook_kind: &str, title: &str, text: &str, details: Value) -> Value {
    match webhook_kind.trim().to_ascii_lowercase().as_str() {
        "feishu" | "lark" => json!({
            "msg_type": "text",
            "content": { "text": text }
        }),
        "dingtalk" => json!({
            "msgtype": "text",
            "text": { "content": text }
        }),
        "wecom" | "wxwork" | "wechat" => json!({
            "msgtype": "text",
            "text": { "content": text }
        }),
        _ => json!({
            "event": "pacer_automation",
            "title": title,
            "text": text,
            "timestamp": Utc::now().to_rfc3339(),
            "details": details,
        }),
    }
}

async fn send_automation_webhook(
    webhook_url: &str,
    webhook_kind: &str,
    title: &str,
    text: &str,
    details: Value,
) -> Result<WebhookTestResultDto, String> {
    let parsed = validate_webhook_url(webhook_url)?;
    let payload = build_webhook_payload(webhook_kind, title, text, details);
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(12))
        .connect_timeout(Duration::from_secs(6))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| format!("初始化 Webhook HTTP 客户端失败: {e}"))?;

    let resp = client
        .post(parsed.as_str())
        .header("Content-Type", "application/json")
        .json(&payload)
        .send()
        .await
        .map_err(|e| format!("发送 Webhook 请求失败: {e}"))?;

    let status = resp.status().as_u16();
    let http_ok = resp.status().is_success();
    let body_text = resp.text().await.unwrap_or_default();
    let kind_low = webhook_kind.trim().to_ascii_lowercase();

    let mut ok = http_ok;
    let mut message = if http_ok {
        format!("Webhook 投递成功 (HTTP {status})")
    } else {
        format!(
            "Webhook 返回异常状态 HTTP {status}: {}",
            body_text.chars().take(180).collect::<String>()
        )
    };

    if http_ok
        && matches!(
            kind_low.as_str(),
            "feishu" | "lark" | "dingtalk" | "wecom" | "wxwork"
        )
    {
        if let Ok(json_body) = serde_json::from_str::<Value>(&body_text) {
            let err_code = json_body
                .get("errcode")
                .and_then(Value::as_i64)
                .or_else(|| json_body.get("code").and_then(Value::as_i64))
                .or_else(|| json_body.get("StatusCode").and_then(Value::as_i64));
            if let Some(code) = err_code {
                if code != 0 {
                    ok = false;
                    let detail = json_body
                        .get("errmsg")
                        .or_else(|| json_body.get("msg"))
                        .or_else(|| json_body.get("StatusMessage"))
                        .and_then(Value::as_str)
                        .unwrap_or("远端机器人拒绝了消息");
                    message = format!("机器人接口返回错误码 {code}: {detail}");
                }
            }
        }
    }

    Ok(WebhookTestResultDto {
        ok,
        status,
        message,
    })
}

/// Sends a test notification to a Feishu, DingTalk, WeCom, or generic JSON webhook endpoint.
pub async fn automation_test_webhook(
    webhook_url: String,
    webhook_kind: String,
) -> Result<WebhookTestResultDto, String> {
    let title = "[PacerGrip] 自动化任务 Webhook 连通性测试";
    let text = format!(
        "{title}\n触发时间: {}\n这是一条来自 PacerGrip 本地自动化调度器的测试通知。",
        Local::now().format("%Y-%m-%d %H:%M:%S")
    );
    send_automation_webhook(
        &webhook_url,
        &webhook_kind,
        title,
        &text,
        json!({ "test": true, "webhookKind": webhook_kind }),
    )
    .await
}

fn parse_cron_atom(raw: &str, min: u32, max: u32, is_dow: bool, is_month: bool) -> Option<u32> {
    let trimmed = raw.trim();
    if let Ok(n) = trimmed.parse::<u32>() {
        if is_dow && n == 7 {
            return Some(7);
        }
        if n >= min && n <= max {
            return Some(n);
        }
        return None;
    }
    let up = trimmed.to_ascii_uppercase();
    if is_month {
        return match up.as_str() {
            "JAN" => Some(1),
            "FEB" => Some(2),
            "MAR" => Some(3),
            "APR" => Some(4),
            "MAY" => Some(5),
            "JUN" => Some(6),
            "JUL" => Some(7),
            "AUG" => Some(8),
            "SEP" => Some(9),
            "OCT" => Some(10),
            "NOV" => Some(11),
            "DEC" => Some(12),
            _ => None,
        };
    }
    if is_dow {
        return match up.as_str() {
            "SUN" => Some(0),
            "MON" => Some(1),
            "TUE" => Some(2),
            "WED" => Some(3),
            "THU" => Some(4),
            "FRI" => Some(5),
            "SAT" => Some(6),
            _ => None,
        };
    }
    None
}

fn matches_cron_field(field: &str, val: u32, min: u32, max: u32, is_dow: bool, is_month: bool) -> bool {
    let trimmed = field.trim();
    if trimmed.is_empty() {
        return false;
    }
    for part in trimmed.split(',') {
        let item = part.trim();
        if item.is_empty() {
            return false;
        }
        let (base, step) = match item.split_once('/') {
            Some((b, s)) => {
                let Ok(step_n) = s.trim().parse::<u32>() else {
                    return false;
                };
                if step_n == 0 {
                    return false;
                }
                (b.trim(), Some(step_n))
            }
            None => (item, None),
        };

        let matched = if base == "*" {
            match step {
                Some(st) => (val >= min && val <= max) && (val - min).is_multiple_of(st),
                None => val >= min && val <= max,
            }
        } else if let Some((lo_s, hi_s)) = base.split_once('-') {
            let Some(lo) = parse_cron_atom(lo_s, min, max, is_dow, is_month) else {
                return false;
            };
            let Some(hi) = parse_cron_atom(hi_s, min, max, is_dow, is_month) else {
                return false;
            };
            let eff_max = if is_dow { 7 } else { max };
            if lo > hi || hi > eff_max {
                return false;
            }
            let st = step.unwrap_or(1);
            let check_val = |v: u32| v >= lo && v <= hi && (v - lo).is_multiple_of(st);
            check_val(val) || (is_dow && val == 0 && check_val(7))
        } else {
            let Some(single) = parse_cron_atom(base, min, max, is_dow, is_month) else {
                return false;
            };
            let norm_single = if is_dow && single == 7 { 0 } else { single };
            match step {
                Some(st) => {
                    val >= norm_single && val <= max && (val - norm_single).is_multiple_of(st)
                }
                None => val == norm_single,
            }
        };

        if matched {
            return true;
        }
    }
    false
}

/// Evaluates a standard 5-field Cron expression (`minute hour day_of_month month day_of_week`)
/// supporting `*`, `*/n`, `a-b`, `a-b/n`, and comma-separated lists `a,b,c`.
pub fn matches_cron_5_field(expr: &str, dt: &DateTime<Local>) -> bool {
    let parts: Vec<&str> = expr.split_whitespace().collect();
    if parts.len() != 5 {
        return false;
    }
    let minute = dt.minute();
    let hour = dt.hour();
    let dom = dt.day();
    let month = dt.month();
    let dow = dt.weekday().num_days_from_sunday(); // 0 = Sunday .. 6 = Saturday

    if !matches_cron_field(parts[0], minute, 0, 59, false, false) {
        return false;
    }
    if !matches_cron_field(parts[1], hour, 0, 23, false, false) {
        return false;
    }
    if !matches_cron_field(parts[3], month, 1, 12, false, true) {
        return false;
    }

    let dom_wild = parts[2].trim() == "*";
    let dow_wild = parts[4].trim() == "*";
    let dom_ok = matches_cron_field(parts[2], dom, 1, 31, false, false);
    let dow_ok = matches_cron_field(parts[4], dow, 0, 6, true, false);

    if !dom_wild && !dow_wild {
        dom_ok || dow_ok
    } else {
        dom_ok && dow_ok
    }
}

/// Checks all enabled automation tasks against the current local minute and runs each due task
/// at most once per minute (safe to call every ~20s from a background scheduler loop).
pub async fn automation_tick_due_tasks(state: &AppState) -> usize {
    let now = Local::now();
    let minute_key = now.format("%Y-%m-%d %H:%M").to_string();
    let scope_key = state.storage_dir.to_string_lossy().into_owned();
    let tasks = load_automation_tasks_from_disk(&state.storage_dir);

    let mut due_ids = Vec::new();
    {
        let set = AUTOMATION_TICK_FIRED.get_or_init(|| StdMutex::new(HashSet::new()));
        let mut guard = match set.lock() {
            Ok(g) => g,
            Err(poison) => poison.into_inner(),
        };
        guard.retain(|(_, _, mk)| mk == &minute_key);
        for task in &tasks {
            if !task.enabled || task.schedule_cron.trim().is_empty() {
                continue;
            }
            if matches_cron_5_field(&task.schedule_cron, &now) {
                let dedup_key = (scope_key.clone(), task.id.clone(), minute_key.clone());
                if guard.insert(dedup_key) {
                    due_ids.push(task.id.clone());
                }
            }
        }
    }

    let mut executed = 0usize;
    for task_id in due_ids {
        let _ = automation_run_task(state, task_id).await;
        executed += 1;
    }
    executed
}

// ============================================================================
// 9. Pure-Rust RFC 1952 GZIP / RFC 1951 DEFLATE + Enhanced SQL Dump & Restore
// ============================================================================

fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= u32::from(b);
        for _ in 0..8 {
            if (crc & 1) != 0 {
                crc = (crc >> 1) ^ 0xEDB8_8320;
            } else {
                crc >>= 1;
            }
        }
    }
    !crc
}

fn reverse_bits(mut val: u32, len: u8) -> u32 {
    let mut res = 0u32;
    for _ in 0..len {
        res = (res << 1) | (val & 1);
        val >>= 1;
    }
    res
}

struct BitWriter {
    buf: Vec<u8>,
    bit_buf: u64,
    bit_cnt: u8,
}

impl BitWriter {
    fn new(cap: usize) -> Self {
        Self {
            buf: Vec::with_capacity(cap),
            bit_buf: 0,
            bit_cnt: 0,
        }
    }

    fn write_bits(&mut self, value: u32, count: u8) {
        self.bit_buf |= u64::from(value) << self.bit_cnt;
        self.bit_cnt += count;
        while self.bit_cnt >= 8 {
            self.buf.push((self.bit_buf & 0xFF) as u8);
            self.bit_buf >>= 8;
            self.bit_cnt -= 8;
        }
    }

    fn write_huffman_fixed_lit(&mut self, sym: u16) {
        let (code, len) = match sym {
            0..=143 => (0x30u32 + u32::from(sym), 8u8),
            144..=255 => (0x190u32 + u32::from(sym - 144), 9u8),
            256..=279 => (u32::from(sym - 256), 7u8),
            280..=287 => (0xC0u32 + u32::from(sym - 280), 8u8),
            _ => (0, 7),
        };
        self.write_bits(reverse_bits(code, len), len);
    }

    fn write_huffman_fixed_dist(&mut self, sym: u16) {
        self.write_bits(reverse_bits(u32::from(sym), 5), 5);
    }

    fn finish(mut self) -> Vec<u8> {
        if self.bit_cnt > 0 {
            self.buf.push((self.bit_buf & 0xFF) as u8);
        }
        self.buf
    }
}

const LEN_BASE: [u16; 29] = [
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
    131, 163, 195, 227, 258,
];
const LEN_EXTRA: [u8; 29] = [
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
];
const DIST_BASE: [u16; 30] = [
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
    2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
];
const DIST_EXTRA: [u8; 30] = [
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
    13, 13,
];

fn encode_length_code(len: usize) -> (u16, u8, u32) {
    for i in (0..LEN_BASE.len()).rev() {
        let base = usize::from(LEN_BASE[i]);
        if len >= base {
            return (257 + i as u16, LEN_EXTRA[i], (len - base) as u32);
        }
    }
    (257, 0, 0)
}

fn encode_dist_code(dist: usize) -> (u16, u8, u32) {
    for i in (0..DIST_BASE.len()).rev() {
        let base = usize::from(DIST_BASE[i]);
        if dist >= base {
            return (i as u16, DIST_EXTRA[i], (dist - base) as u32);
        }
    }
    (0, 0, 0)
}

/// Pure-Rust RFC 1952 GZIP compressor using RFC 1951 Fixed-Huffman LZ77 DEFLATE.
pub fn gzip_compress(input: &[u8]) -> Vec<u8> {
    let mut bw = BitWriter::new(input.len() / 2 + 32);
    // BFINAL=1, BTYPE=01 (Fixed Huffman)
    bw.write_bits(1, 1);
    bw.write_bits(1, 2);

    const HASH_BITS: usize = 15;
    const HASH_SIZE: usize = 1 << HASH_BITS;
    let mut head = vec![u32::MAX; HASH_SIZE];
    let hash3 = |b: &[u8]| -> usize {
        let v = (u32::from(b[0]) << 16) ^ (u32::from(b[1]) << 8) ^ u32::from(b[2]);
        ((v.wrapping_mul(2_654_435_761)) >> (32 - HASH_BITS)) as usize
    };

    let mut pos = 0usize;
    while pos < input.len() {
        let mut best_len = 0usize;
        let mut best_dist = 0usize;
        if pos + 3 <= input.len() {
            let h = hash3(&input[pos..pos + 3]);
            let prev = head[h];
            head[h] = pos as u32;
            if prev != u32::MAX {
                let p = prev as usize;
                let dist = pos - p;
                if dist > 0 && dist <= 32_768 {
                    let max_len = (input.len() - pos).min(258);
                    let mut m = 0usize;
                    while m < max_len && input[p + m] == input[pos + m] {
                        m += 1;
                    }
                    if m >= 3 {
                        best_len = m;
                        best_dist = dist;
                    }
                }
            }
        }
        if best_len >= 3 {
            let (lsym, lextra, lval) = encode_length_code(best_len);
            bw.write_huffman_fixed_lit(lsym);
            if lextra > 0 {
                bw.write_bits(lval, lextra);
            }
            let (dsym, dextra, dval) = encode_dist_code(best_dist);
            bw.write_huffman_fixed_dist(dsym);
            if dextra > 0 {
                bw.write_bits(dval, dextra);
            }
            let end_pos = pos + best_len;
            pos += 1;
            while pos < end_pos && pos + 3 <= input.len() {
                head[hash3(&input[pos..pos + 3])] = pos as u32;
                pos += 1;
            }
            pos = end_pos;
        } else {
            bw.write_huffman_fixed_lit(u16::from(input[pos]));
            pos += 1;
        }
    }
    // End-of-block symbol 256
    bw.write_huffman_fixed_lit(256);
    let deflated = bw.finish();

    let mut out = Vec::with_capacity(18 + deflated.len());
    out.extend_from_slice(&[0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0xff]);
    out.extend_from_slice(&deflated);
    out.extend_from_slice(&crc32_ieee(input).to_le_bytes());
    out.extend_from_slice(&(input.len() as u32).to_le_bytes());
    out
}

struct BitReader<'a> {
    data: &'a [u8],
    byte_pos: usize,
    bit_buf: u64,
    bit_cnt: u8,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            byte_pos: 0,
            bit_buf: 0,
            bit_cnt: 0,
        }
    }

    fn ensure(&mut self, n: u8) -> Result<(), String> {
        while self.bit_cnt < n {
            if self.byte_pos >= self.data.len() {
                return Err("GZIP/DEFLATE 数据流提前结束".to_string());
            }
            self.bit_buf |= u64::from(self.data[self.byte_pos]) << self.bit_cnt;
            self.byte_pos += 1;
            self.bit_cnt += 8;
        }
        Ok(())
    }

    fn read_bits(&mut self, n: u8) -> Result<u32, String> {
        if n == 0 {
            return Ok(0);
        }
        self.ensure(n)?;
        let val = (self.bit_buf & ((1u64 << n) - 1)) as u32;
        self.bit_buf >>= n;
        self.bit_cnt -= n;
        Ok(val)
    }

    fn align_byte(&mut self) {
        let drop = self.bit_cnt % 8;
        self.bit_buf >>= drop;
        self.bit_cnt -= drop;
    }

    fn read_exact_bytes(&mut self, n: usize) -> Result<Vec<u8>, String> {
        self.align_byte();
        let mut out = Vec::with_capacity(n);
        while out.len() < n && self.bit_cnt >= 8 {
            out.push((self.bit_buf & 0xFF) as u8);
            self.bit_buf >>= 8;
            self.bit_cnt -= 8;
        }
        let rem = n - out.len();
        if self.byte_pos + rem > self.data.len() {
            return Err("DEFLATE 未压缩块长度越界".to_string());
        }
        out.extend_from_slice(&self.data[self.byte_pos..self.byte_pos + rem]);
        self.byte_pos += rem;
        Ok(out)
    }
}

struct HuffmanTree {
    max_bits: u8,
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl HuffmanTree {
    fn from_lengths(lengths: &[u8]) -> Result<Self, String> {
        let mut counts = [0u16; 16];
        let mut max_bits = 0u8;
        for &l in lengths {
            if l > 15 {
                return Err("DEFLATE Huffman 码长超过 15 bit".to_string());
            }
            if l > 0 {
                counts[l as usize] += 1;
                max_bits = max_bits.max(l);
            }
        }
        let mut offsets = [0u16; 16];
        let mut total = 0u16;
        for bits in 1..=15 {
            offsets[bits] = total;
            total = total.saturating_add(counts[bits]);
        }
        let mut symbols = vec![0u16; total as usize];
        for (sym, &l) in lengths.iter().enumerate() {
            if l > 0 {
                let pos = offsets[l as usize] as usize;
                symbols[pos] = sym as u16;
                offsets[l as usize] += 1;
            }
        }
        Ok(Self {
            max_bits,
            counts,
            symbols,
        })
    }

    fn decode(&self, br: &mut BitReader<'_>) -> Result<u16, String> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0i32;
        for len in 1..=self.max_bits {
            code |= br.read_bits(1)? as i32;
            let count = i32::from(self.counts[len as usize]);
            if code - count < first {
                return Ok(self.symbols[(index + (code - first)) as usize]);
            }
            index += count;
            first += count;
            first <<= 1;
            code <<= 1;
        }
        Err("无效的 DEFLATE Huffman 编码".to_string())
    }
}

/// Pure-Rust RFC 1951 raw DEFLATE inflater supporting block types 0 (stored), 1 (fixed), 2 (dynamic).
pub(crate) fn inflate_raw_deflate(
    deflate_slice: &[u8],
    max_decompress_bytes: usize,
) -> Result<Vec<u8>, String> {
    let mut br = BitReader::new(deflate_slice);
    let mut out = Vec::with_capacity(deflate_slice.len().saturating_mul(3).min(max_decompress_bytes));

    loop {
        let bfinal = br.read_bits(1)?;
        let btype = br.read_bits(2)?;
        match btype {
            0 => {
                let hdr = br.read_exact_bytes(4)?;
                let len = u16::from_le_bytes([hdr[0], hdr[1]]) as usize;
                let nlen = u16::from_le_bytes([hdr[2], hdr[3]]);
                if (len as u16) != !nlen {
                    return Err("DEFLATE 未压缩块长度校验失败".to_string());
                }
                let raw = br.read_exact_bytes(len)?;
                if out.len().saturating_add(raw.len()) > max_decompress_bytes {
                    return Err("DEFLATE 解压后体积超过安全上限".to_string());
                }
                out.extend_from_slice(&raw);
            }
            1 | 2 => {
                let (lit_tree, dist_tree) = if btype == 1 {
                    let mut lit_lens = [0u8; 288];
                    lit_lens[0..=143].fill(8);
                    lit_lens[144..=255].fill(9);
                    lit_lens[256..=279].fill(7);
                    lit_lens[280..=287].fill(8);
                    let dist_lens = [5u8; 32];
                    (
                        HuffmanTree::from_lengths(&lit_lens)?,
                        HuffmanTree::from_lengths(&dist_lens)?,
                    )
                } else {
                    const CL_ORDER: [usize; 19] = [
                        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                    ];
                    let hlit = br.read_bits(5)? as usize + 257;
                    let hdist = br.read_bits(5)? as usize + 1;
                    let hclen = br.read_bits(4)? as usize + 4;
                    let mut cl_lens = [0u8; 19];
                    for &idx in &CL_ORDER[..hclen] {
                        cl_lens[idx] = br.read_bits(3)? as u8;
                    }
                    let cl_tree = HuffmanTree::from_lengths(&cl_lens)?;
                    let total_lens = hlit + hdist;
                    let mut all_lens = Vec::with_capacity(total_lens);
                    while all_lens.len() < total_lens {
                        let sym = cl_tree.decode(&mut br)?;
                        match sym {
                            0..=15 => all_lens.push(sym as u8),
                            16 => {
                                let prev = *all_lens
                                    .last()
                                    .ok_or_else(|| "DEFLATE 动态码表非法重复".to_string())?;
                                let rep = br.read_bits(2)? as usize + 3;
                                for _ in 0..rep {
                                    all_lens.push(prev);
                                }
                            }
                            17 => {
                                let rep = br.read_bits(3)? as usize + 3;
                                all_lens.resize(all_lens.len() + rep, 0);
                            }
                            18 => {
                                let rep = br.read_bits(7)? as usize + 11;
                                all_lens.resize(all_lens.len() + rep, 0);
                            }
                            _ => return Err("DEFLATE 动态码表符号越界".to_string()),
                        }
                    }
                    if all_lens.len() < total_lens {
                        return Err("DEFLATE 动态码表长度不足".to_string());
                    }
                    (
                        HuffmanTree::from_lengths(&all_lens[..hlit])?,
                        HuffmanTree::from_lengths(&all_lens[hlit..total_lens])?,
                    )
                };

                loop {
                    let sym = lit_tree.decode(&mut br)?;
                    if sym < 256 {
                        if out.len() >= max_decompress_bytes {
                            return Err("DEFLATE 解压后体积超过安全上限".to_string());
                        }
                        out.push(sym as u8);
                    } else if sym == 256 {
                        break;
                    } else {
                        let l_idx = (sym - 257) as usize;
                        if l_idx >= LEN_BASE.len() {
                            return Err("DEFLATE 长度符号越界".to_string());
                        }
                        let length = usize::from(LEN_BASE[l_idx])
                            + br.read_bits(LEN_EXTRA[l_idx])? as usize;
                        let d_sym = dist_tree.decode(&mut br)? as usize;
                        if d_sym >= DIST_BASE.len() {
                            return Err("DEFLATE 距离符号越界".to_string());
                        }
                        let dist = usize::from(DIST_BASE[d_sym])
                            + br.read_bits(DIST_EXTRA[d_sym])? as usize;
                        if dist == 0 || dist > out.len() {
                            return Err("DEFLATE 回溯距离越界".to_string());
                        }
                        if out.len().saturating_add(length) > max_decompress_bytes {
                            return Err("DEFLATE 解压后体积超过安全上限".to_string());
                        }
                        for _ in 0..length {
                            let b = out[out.len() - dist];
                            out.push(b);
                        }
                    }
                }
            }
            _ => return Err("无效的 DEFLATE 压缩块类型 (3)".to_string()),
        }
        if bfinal != 0 {
            break;
        }
    }
    Ok(out)
}

/// Pure-Rust RFC 1952 GZIP decompressor supporting all RFC 1951 DEFLATE block types (0/1/2).
pub fn gzip_decompress(data: &[u8]) -> Result<Vec<u8>, String> {
    if data.len() < 18 || data[0] != 0x1f || data[1] != 0x8b || data[2] != 0x08 {
        return Err("不是有效的 GZIP 文件头".to_string());
    }
    let flg = data[3];
    let mut pos = 10usize;
    if (flg & 0x04) != 0 {
        if pos + 2 > data.len() {
            return Err("GZIP FEXTRA 头部截断".to_string());
        }
        let xlen = u16::from_le_bytes([data[pos], data[pos + 1]]) as usize;
        pos += 2 + xlen;
    }
    if (flg & 0x08) != 0 {
        while pos < data.len() && data[pos] != 0 {
            pos += 1;
        }
        pos += 1;
    }
    if (flg & 0x10) != 0 {
        while pos < data.len() && data[pos] != 0 {
            pos += 1;
        }
        pos += 1;
    }
    if (flg & 0x02) != 0 {
        pos += 2;
    }
    if pos + 8 > data.len() {
        return Err("GZIP 数据体长度不足".to_string());
    }

    let deflate_slice = &data[pos..data.len() - 8];
    const MAX_DECOMPRESS_BYTES: usize = 256 * 1024 * 1024;
    let out = inflate_raw_deflate(deflate_slice, MAX_DECOMPRESS_BYTES)?;

    let trailer = &data[data.len() - 8..];
    let expected_crc = u32::from_le_bytes([trailer[0], trailer[1], trailer[2], trailer[3]]);
    let expected_size = u32::from_le_bytes([trailer[4], trailer[5], trailer[6], trailer[7]]);
    if crc32_ieee(&out) != expected_crc {
        return Err("GZIP CRC-32 完整性校验失败".to_string());
    }
    if (out.len() as u32) != expected_size {
        return Err("GZIP 解压长度校验失败".to_string());
    }
    Ok(out)
}

pub async fn enhanced_sql_dump(
    state: &AppState,
    request: EnhancedSqlDumpRequest,
) -> Result<EnhancedSqlDumpResultDto, String> {
    let started = Instant::now();
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err("ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地 SQL 备份文件".to_string());
    }
    let out_path = state.validate_write_path_pub(&request.output_path)?;
    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let engine = &profile.db_type;
    let listed = backend
        .list_tables(&request.db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let target_tables: Vec<TableMeta> = match &request.tables {
        Some(names) if !names.is_empty() => {
            let allow: HashSet<&str> = names.iter().map(String::as_str).collect();
            listed
                .into_iter()
                .filter(|t| allow.contains(t.name.as_str()))
                .collect()
        }
        _ => listed,
    };

    let mode = request.mode.trim().to_ascii_lowercase();
    let include_schema = mode != "data_only";
    let include_data = mode != "schema_only";
    let include_drop = request.include_drop_table.unwrap_or(false);
    let include_routines = request.include_routines.unwrap_or(false);
    let batch_size = request.batch_insert_size.unwrap_or(100).clamp(1, 2_000);
    let use_gzip = request.gzip.unwrap_or(false);

    let generated_at = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();
    let mut sql_buf: Vec<u8> = Vec::with_capacity(64 * 1024);
    sql_buf.extend_from_slice(
        build_sql_dump_header(
            &request.db_name,
            engine,
            include_data,
            target_tables.len(),
            &generated_at,
        )
        .as_bytes(),
    );

    let mut total_rows = 0usize;
    for tbl in &target_tables {
        let q_tbl = quote_table(&request.db_name, &tbl.name, engine);
        if include_schema {
            if include_drop {
                sql_buf.extend_from_slice(format!("DROP TABLE IF EXISTS {q_tbl};\n").as_bytes());
            }
            let ddl = match backend.get_table_ddl(&request.db_name, &tbl.name).await {
                Ok(d) => d,
                Err(e) => format!(
                    "-- Failed fetching DDL for {}: {}",
                    sanitize_sql_comment_value(&tbl.name),
                    sanitize_sql_comment_value(&e.to_string())
                ),
            };
            let _ = write_sql_dump_table_header(&mut sql_buf, &tbl.name, &ddl);
        }

        let is_view = tbl
            .table_type
            .as_deref()
            .is_some_and(|tt| tt.to_ascii_uppercase().contains("VIEW"));
        if include_data && !is_view {
            let select_sql = match engine {
                DbEngineType::SqlServer => format!("SELECT TOP 200000 * FROM {q_tbl}"),
                DbEngineType::Oracle | DbEngineType::Dameng => {
                    format!("SELECT * FROM {q_tbl} FETCH FIRST 200000 ROWS ONLY")
                }
                _ => format!("SELECT * FROM {q_tbl} LIMIT 200000"),
            };
            if let Ok((cols, rows)) = run_collect_rows(
                &backend,
                Some(&request.db_name),
                &select_sql,
                Some(200_000),
                Some(120),
            )
            .await
            {
                if !cols.is_empty() && !rows.is_empty() {
                    total_rows += rows.len();
                    let mut wrote_banner = false;
                    for chunk in rows.chunks(batch_size) {
                        let _ = write_sql_dump_insert_batch(
                            &mut sql_buf,
                            &request.db_name,
                            &tbl.name,
                            &cols,
                            chunk,
                            SqlDumpFormatOptions::new(engine, true),
                            !wrote_banner,
                        );
                        wrote_banner = true;
                    }
                }
            }
        }
    }

    if include_routines {
        if let Ok(routines) = backend.list_routines(&request.db_name).await {
            if !routines.is_empty() {
                sql_buf.extend_from_slice(b"\n-- Routines & Triggers\n");
                for r in routines {
                    if let Some(def) = r.definition.filter(|s| !s.trim().is_empty()) {
                        let trimmed = def.trim();
                        sql_buf.extend_from_slice(
                            format!("-- {}: {}\n{trimmed}", r.kind, r.name).as_bytes(),
                        );
                        if !trimmed.ends_with(';') {
                            sql_buf.push(b';');
                        }
                        sql_buf.extend_from_slice(b"\n\n");
                    }
                }
            }
        }
    }

    sql_buf.extend_from_slice(build_sql_dump_footer(engine).as_bytes());

    let out_clone = out_path.clone();
    let bytes_written = tokio::task::spawn_blocking(move || -> Result<u64, String> {
        if let Some(parent) = out_clone.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
            }
        }
        let payload = if use_gzip {
            gzip_compress(&sql_buf)
        } else {
            sql_buf
        };
        std::fs::write(&out_clone, &payload).map_err(|e| format!("写入 SQL 备份文件失败: {e}"))?;
        Ok(payload.len() as u64)
    })
    .await
    .map_err(|e| e.to_string())??;

    Ok(EnhancedSqlDumpResultDto {
        output_path: normalize_display_path(&out_path),
        table_count: target_tables.len(),
        row_count: total_rows,
        bytes_written,
        compressed: use_gzip,
        duration_ms: started.elapsed().as_millis() as u64,
    })
}

pub async fn enhanced_sql_restore(
    state: &AppState,
    request: EnhancedSqlRestoreRequest,
) -> Result<EnhancedSqlRestoreResultDto, String> {
    let started = Instant::now();
    let read_path = state.validate_read_path(&request.file_path)?;
    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if is_profile_read_only(&profile) {
        return Err("连接处于只读模式，禁止执行 SQL 还原导入".to_string());
    }

    let raw_bytes = tokio::task::spawn_blocking(move || std::fs::read(&read_path))
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| format!("读取 SQL 备份文件失败: {e}"))?;

    let sql_bytes = if raw_bytes.len() >= 2 && raw_bytes[0] == 0x1f && raw_bytes[1] == 0x8b {
        tokio::task::spawn_blocking(move || gzip_decompress(&raw_bytes))
            .await
            .map_err(|e| e.to_string())??
    } else {
        raw_bytes
    };

    let sql_text = String::from_utf8_lossy(&sql_bytes).into_owned();
    let analysis = analyze_sql(&sql_text, &profile.db_type);
    let statements: Vec<String> = analysis
        .statements
        .into_iter()
        .map(|s| s.sql.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();

    let continue_on_error = request.continue_on_error.unwrap_or(false);
    let use_tx = request.use_transaction.unwrap_or(false);

    let prev_tx = backend.transaction_status().await.unwrap_or_default();
    let managed_tx = if use_tx && prev_tx.supported && !prev_tx.in_transaction {
        backend.set_manual_transaction(true).await.is_ok()
    } else {
        false
    };

    let mut executed = 0usize;
    let mut failed = 0usize;
    let mut errors = Vec::new();

    for (idx, stmt) in statements.iter().enumerate() {
        let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
        let res = backend
            .execute_query(
                QueryReq {
                    database: Some(request.db_name.clone()),
                    sql: stmt.clone(),
                    limit: None,
                    query_id: None,
                    timeout_sec: Some(60),
                },
                tx,
            )
            .await;

        match res {
            Ok(sum) if sum.success => executed += 1,
            Ok(sum) => {
                failed += 1;
                if errors.len() < 100 {
                    errors.push(SqlRestoreErrorDto {
                        statement_index: idx + 1,
                        snippet: stmt.chars().take(120).collect(),
                        message: state.redactor.redact_text(
                            sum.error_message.as_deref().unwrap_or("语句执行失败"),
                        ),
                    });
                }
                if !continue_on_error {
                    break;
                }
            }
            Err(e) => {
                failed += 1;
                if errors.len() < 100 {
                    errors.push(SqlRestoreErrorDto {
                        statement_index: idx + 1,
                        snippet: stmt.chars().take(120).collect(),
                        message: state.redactor.redact_text(&e.to_string()),
                    });
                }
                if !continue_on_error {
                    break;
                }
            }
        }
    }

    if managed_tx {
        if failed == 0 || continue_on_error {
            let _ = backend.commit_transaction().await;
        } else {
            let _ = backend.rollback_transaction().await;
        }
        let _ = backend.set_manual_transaction(prev_tx.manual_mode).await;
    }

    Ok(EnhancedSqlRestoreResultDto {
        executed_statements: executed,
        failed_statements: failed,
        duration_ms: started.elapsed().as_millis() as u64,
        errors,
    })
}

// ============================================================================
// 10. Real-Time Server Performance Monitor Snapshot (QPS/TPS/Locks/Variables)
// ============================================================================

#[derive(Debug, Clone)]
struct PrevMonitorSample {
    ts_ms: i64,
    questions: u64,
    transactions: u64,
    bytes_in: u64,
    bytes_out: u64,
}

static MONITOR_PREV: OnceLock<StdMutex<HashMap<String, PrevMonitorSample>>> = OnceLock::new();

fn compute_rate_delta(
    profile_id: &str,
    now_ms: i64,
    uptime_secs: u64,
    questions: u64,
    transactions: u64,
    bytes_in: u64,
    bytes_out: u64,
) -> (f64, f64, Option<f64>, Option<f64>) {
    let map = MONITOR_PREV.get_or_init(|| StdMutex::new(HashMap::new()));
    let mut guard = match map.lock() {
        Ok(g) => g,
        Err(poison) => poison.into_inner(),
    };
    let res = if let Some(prev) = guard.get(profile_id) {
        let dt_secs = ((now_ms - prev.ts_ms) as f64 / 1000.0).max(0.5);
        let qps = questions.saturating_sub(prev.questions) as f64 / dt_secs;
        let tps = transactions.saturating_sub(prev.transactions) as f64 / dt_secs;
        let bin = bytes_in.saturating_sub(prev.bytes_in) as f64 / dt_secs;
        let bout = bytes_out.saturating_sub(prev.bytes_out) as f64 / dt_secs;
        (
            (qps * 100.0).round() / 100.0,
            (tps * 100.0).round() / 100.0,
            Some((bin * 100.0).round() / 100.0),
            Some((bout * 100.0).round() / 100.0),
        )
    } else {
        let up = (uptime_secs.max(1)) as f64;
        (
            ((questions as f64 / up) * 100.0).round() / 100.0,
            ((transactions as f64 / up) * 100.0).round() / 100.0,
            Some(((bytes_in as f64 / up) * 100.0).round() / 100.0),
            Some(((bytes_out as f64 / up) * 100.0).round() / 100.0),
        )
    };
    guard.insert(
        profile_id.to_string(),
        PrevMonitorSample {
            ts_ms: now_ms,
            questions,
            transactions,
            bytes_in,
            bytes_out,
        },
    );
    res
}

pub async fn server_monitor_snapshot(
    state: &AppState,
    profile_id: String,
) -> Result<ServerMonitorSnapshotDto, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let now_ms = Utc::now().timestamp_millis();
    let engine_key = profile.db_type.as_pacer_db_type().to_string();

    let mut uptime_seconds = 0u64;
    let mut active_connections = 0u64;
    let mut max_connections = 0u64;
    let mut qps = 0.0f64;
    let mut tps = 0.0f64;
    let mut buffer_pool_hit_rate = None;
    let mut bytes_received_per_sec = None;
    let mut bytes_sent_per_sec = None;
    let mut locks = Vec::new();
    let mut variables = Vec::new();

    match profile.db_type {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            let mut status_map: HashMap<String, String> = HashMap::new();
            if let Ok((_, rows)) =
                run_collect_rows(&backend, None, "SHOW GLOBAL STATUS", Some(1_000), Some(10)).await
            {
                for r in rows {
                    let k = get_ci(&r, "Variable_name");
                    let v = get_ci(&r, "Value");
                    if !k.is_empty() {
                        status_map.insert(k.to_ascii_lowercase(), v);
                    }
                }
            }
            let stat_u64 = |k: &str| {
                status_map
                    .get(k)
                    .and_then(|v| v.trim().parse::<u64>().ok())
                    .unwrap_or(0)
            };
            uptime_seconds = stat_u64("uptime");
            active_connections = stat_u64("threads_connected");
            let questions = stat_u64("questions").max(stat_u64("queries"));
            let tx_total = stat_u64("com_commit") + stat_u64("com_rollback");
            let b_in = stat_u64("bytes_received");
            let b_out = stat_u64("bytes_sent");
            let (q, t, bi, bo) =
                compute_rate_delta(&profile_id, now_ms, uptime_seconds, questions, tx_total, b_in, b_out);
            qps = q;
            tps = t;
            bytes_received_per_sec = bi;
            bytes_sent_per_sec = bo;

            let bp_reqs = stat_u64("innodb_buffer_pool_read_requests");
            let bp_reads = stat_u64("innodb_buffer_pool_reads");
            if bp_reqs > 0 {
                let hit = (1.0 - (bp_reads as f64 / bp_reqs as f64)).clamp(0.0, 1.0) * 100.0;
                buffer_pool_hit_rate = Some((hit * 100.0).round() / 100.0);
            }

            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                None,
                "SHOW GLOBAL VARIABLES",
                Some(800),
                Some(10),
            )
            .await
            {
                for r in rows {
                    let k = get_ci(&r, "Variable_name");
                    let v = get_ci(&r, "Value");
                    if k.eq_ignore_ascii_case("max_connections") {
                        max_connections = v.trim().parse::<u64>().unwrap_or(0);
                    }
                    if !k.is_empty() && variables.len() < 600 {
                        variables.push(ServerVariableDto {
                            category: k.split('_').next().map(ToString::to_string),
                            name: k,
                            value: v,
                        });
                    }
                }
            }

            // MySQL 8+ lock waits via performance_schema
            let lock_sql = "SELECT r.trx_mysql_thread_id AS blocked_sid, b.trx_mysql_thread_id AS blocking_sid, \
                            TIMESTAMPDIFF(SECOND, r.trx_wait_started, NOW()) AS wait_sec, \
                            r.trx_query AS blocked_query, b.trx_query AS blocking_query \
                            FROM performance_schema.data_lock_waits w \
                            JOIN information_schema.innodb_trx b ON b.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID \
                            JOIN information_schema.innodb_trx r ON r.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID LIMIT 50";
            if let Ok((_, lrows)) =
                run_collect_rows(&backend, None, lock_sql, Some(50), Some(8)).await
            {
                for r in lrows {
                    locks.push(ServerLockWaitDto {
                        blocked_session_id: get_ci(&r, "blocked_sid"),
                        blocking_session_id: get_ci(&r, "blocking_sid"),
                        blocked_user: None,
                        blocking_user: None,
                        wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                        locked_object: None,
                        blocked_query: get_ci(&r, "blocked_query"),
                        blocking_query: get_ci(&r, "blocking_query"),
                    });
                }
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                None,
                "SELECT EXTRACT(EPOCH FROM (now() - pg_postmaster_start_time()))::bigint AS uptime, \
                 (SELECT count(*) FROM pg_stat_activity) AS active_conns, \
                 current_setting('max_connections')::bigint AS max_conns, \
                 (SELECT COALESCE(sum(xact_commit + xact_rollback), 0) FROM pg_stat_database) AS total_tx, \
                 (SELECT CASE WHEN sum(blks_hit + blks_read) > 0 THEN round(100.0 * sum(blks_hit) / sum(blks_hit + blks_read), 2) ELSE 100.0 END FROM pg_stat_database) AS hit_rate",
                Some(1),
                Some(10),
            )
            .await
            {
                if let Some(r) = rows.first() {
                    uptime_seconds = get_ci_u64(r, "uptime").unwrap_or(0);
                    active_connections = get_ci_u64(r, "active_conns").unwrap_or(0);
                    max_connections = get_ci_u64(r, "max_conns").unwrap_or(0);
                    let total_tx = get_ci_u64(r, "total_tx").unwrap_or(0);
                    buffer_pool_hit_rate = get_ci_opt(r, "hit_rate").and_then(|s| s.parse().ok());
                    let (q, t, _, _) = compute_rate_delta(
                        &profile_id,
                        now_ms,
                        uptime_seconds,
                        total_tx,
                        total_tx,
                        0,
                        0,
                    );
                    qps = q;
                    tps = t;
                }
            }

            if let Ok((_, lrows)) = run_collect_rows(
                &backend,
                None,
                "SELECT a.pid::text AS blocked_sid, b.pid::text AS blocking_sid, \
                 a.usename AS blocked_user, b.usename AS blocking_user, \
                 EXTRACT(EPOCH FROM (now() - a.query_start))::float8 AS wait_sec, \
                 COALESCE(a.query, '') AS blocked_query, COALESCE(b.query, '') AS blocking_query \
                 FROM pg_stat_activity a \
                 JOIN pg_stat_activity b ON b.pid = ANY(pg_blocking_pids(a.pid)) LIMIT 50",
                Some(50),
                Some(8),
            )
            .await
            {
                for r in lrows {
                    locks.push(ServerLockWaitDto {
                        blocked_session_id: get_ci(&r, "blocked_sid"),
                        blocking_session_id: get_ci(&r, "blocking_sid"),
                        blocked_user: get_ci_opt(&r, "blocked_user"),
                        blocking_user: get_ci_opt(&r, "blocking_user"),
                        wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                        locked_object: None,
                        blocked_query: get_ci(&r, "blocked_query"),
                        blocking_query: get_ci(&r, "blocking_query"),
                    });
                }
            }

            if let Ok((_, vrows)) = run_collect_rows(
                &backend,
                None,
                "SELECT name, setting AS value, category FROM pg_settings ORDER BY name LIMIT 600",
                Some(600),
                Some(10),
            )
            .await
            {
                for r in vrows {
                    variables.push(ServerVariableDto {
                        name: get_ci(&r, "name"),
                        value: get_ci(&r, "value"),
                        category: get_ci_opt(&r, "category"),
                    });
                }
            }
        }
        DbEngineType::SqlServer => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                None,
                "SELECT DATEDIFF(SECOND, sqlserver_start_time, GETDATE()) AS uptime, \
                 (SELECT COUNT(*) FROM sys.dm_exec_sessions WHERE is_user_process = 1) AS active_conns \
                 FROM sys.dm_os_sys_info",
                Some(1),
                Some(10),
            )
            .await
            {
                if let Some(r) = rows.first() {
                    uptime_seconds = get_ci_u64(r, "uptime").unwrap_or(0);
                    active_connections = get_ci_u64(r, "active_conns").unwrap_or(0);
                }
            }
            if let Ok((_, lrows)) = run_collect_rows(
                &backend,
                None,
                "SELECT TOP 50 r.session_id AS blocked_sid, r.blocking_session_id AS blocking_sid, \
                 r.wait_time / 1000.0 AS wait_sec, r.wait_resource AS locked_object, \
                 COALESCE(t.text, '') AS blocked_query \
                 FROM sys.dm_exec_requests r CROSS APPLY sys.dm_exec_sql_text(r.sql_handle) t \
                 WHERE r.blocking_session_id > 0",
                Some(50),
                Some(8),
            )
            .await
            {
                for r in lrows {
                    locks.push(ServerLockWaitDto {
                        blocked_session_id: get_ci(&r, "blocked_sid"),
                        blocking_session_id: get_ci(&r, "blocking_sid"),
                        blocked_user: None,
                        blocking_user: None,
                        wait_seconds: get_ci(&r, "wait_sec").parse::<f64>().unwrap_or(0.0),
                        locked_object: get_ci_opt(&r, "locked_object"),
                        blocked_query: get_ci(&r, "blocked_query"),
                        blocking_query: String::new(),
                    });
                }
            }
        }
        DbEngineType::Sqlite => {
            active_connections = 1;
            max_connections = 1;
            if let Ok((_, rows)) =
                run_collect_rows(&backend, None, "PRAGMA compile_options", Some(100), Some(5)).await
            {
                for r in rows {
                    if let Some(v) = r.values().next() {
                        variables.push(ServerVariableDto {
                            name: "compile_option".to_string(),
                            value: value_to_display_str(v),
                            category: Some("SQLite".to_string()),
                        });
                    }
                }
            }
        }
        _ => {
            active_connections = 1;
        }
    }

    Ok(ServerMonitorSnapshotDto {
        captured_at_ms: now_ms,
        engine_key,
        uptime_seconds,
        active_connections,
        max_connections,
        qps,
        tps,
        buffer_pool_hit_rate,
        bytes_received_per_sec,
        bytes_sent_per_sec,
        locks,
        variables,
    })
}

// ============================================================================
// 11. MongoDB / DuckDB Local File / Elasticsearch / SSH Config / Large File / AI Assist
// ============================================================================

async fn connect_mongo_for_profile(
    state: &AppState,
    profile_id: &str,
) -> Result<MongoBackend, String> {
    let profile = state.get_profile_pub(profile_id)?;
    let direct = extract_direct_config(&profile)?;
    let pwd = get_saved_password_for_profile(state, profile_id);
    MongoBackend::connect(&direct, pwd.as_deref())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_list_collections(
    state: &AppState,
    profile_id: String,
    db_name: String,
) -> Result<Vec<MongoCollectionInfo>, String> {
    let backend = connect_mongo_for_profile(state, &profile_id).await?;
    backend
        .mongo_list_collections(&db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_find_documents(
    state: &AppState,
    request: MongoFindRequest,
) -> Result<MongoFindOutput, String> {
    let backend = connect_mongo_for_profile(state, &request.profile_id).await?;
    backend
        .mongo_find_documents(
            &request.db_name,
            &request.collection,
            request.filter_json.as_deref(),
            request.sort_json.as_deref(),
            request.projection_json.as_deref(),
            request.skip,
            request.limit,
        )
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_mutate_document(
    state: &AppState,
    request: MongoMutateRequest,
) -> Result<MongoMutateOutput, String> {
    let backend = connect_mongo_for_profile(state, &request.profile_id).await?;
    backend
        .mongo_mutate_document(
            &request.db_name,
            &request.collection,
            &request.action,
            request.filter_json.as_deref(),
            request.document_json.as_deref(),
            request.index_spec_json.as_deref(),
            request.index_name.as_deref(),
        )
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_aggregate(
    state: &AppState,
    profile_id: String,
    db_name: String,
    collection: String,
    pipeline_json: String,
) -> Result<MongoFindOutput, String> {
    let backend = connect_mongo_for_profile(state, &profile_id).await?;
    backend
        .mongo_aggregate(&db_name, &collection, &pipeline_json)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_list_indexes(
    state: &AppState,
    profile_id: String,
    db_name: String,
    collection: String,
) -> Result<Vec<MongoIndexInfo>, String> {
    let backend = connect_mongo_for_profile(state, &profile_id).await?;
    backend
        .mongo_list_indexes(&db_name, &collection)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

/// Exports analytical tabular rows directly via `pacer-io` (`csv` / `xlsx` / `json` / `ndjson` / `parquet`).
pub async fn export_analytics_rows_via_pacer_io(
    state: &AppState,
    output_path: &str,
    columns: &[String],
    rows: &[BTreeMap<String, Value>],
) -> Result<String, String> {
    let valid_out = state.validate_write_path_pub(output_path)?;
    let format = IoFormat::from_extension(&valid_out).ok_or_else(|| {
        "导出目标文件格式不支持（支持 .csv / .xlsx / .json / .ndjson / .parquet）".to_string()
    })?;
    let is_ndjson = valid_out
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("ndjson") || e.eq_ignore_ascii_case("jsonl"));
    let cols_owned = columns.to_vec();
    let rows_owned = rows.to_vec();
    let out_cl = valid_out.clone();

    tokio::task::spawn_blocking(move || -> Result<(), String> {
        if let Some(parent) = out_cl.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let mut writer =
            StreamingExportWriter::create(&out_cl, format, Some("Analytics"), is_ndjson)
                .map_err(|e| format!("初始化导出写入器失败: {e}"))?;
        writer
            .write_header(&cols_owned)
            .map_err(|e| format!("写入导出表头失败: {e}"))?;
        for rmap in &rows_owned {
            let row_vals: Vec<Value> = cols_owned
                .iter()
                .map(|c| rmap.get(c).cloned().unwrap_or(Value::Null))
                .collect();
            writer
                .write_row(row_vals)
                .map_err(|e| format!("写入导出数据行失败: {e}"))?;
        }
        let _ = writer
            .finish()
            .map_err(|e| format!("完成导出落盘失败: {e}"))?;
        Ok(())
    })
    .await
    .map_err(|e| e.to_string())??;

    Ok(normalize_display_path(&valid_out))
}

/// Queries a local `.parquet` / `.csv` / `.tsv` / `.json` / `.ndjson` / `.xlsx` / `.duckdb` file
/// via local `duckdb` CLI (when installed) or zero-dependency `pacer-io` + in-memory SQLite engine.
pub async fn duckdb_query_local_file(
    state: &AppState,
    file_path: String,
    sql: String,
    limit: Option<usize>,
) -> Result<DuckDbQueryOutput, String> {
    duckdb_query_local_file_with_export(state, file_path, sql, limit, None).await
}

pub async fn duckdb_query_local_file_with_export(
    state: &AppState,
    file_path: String,
    sql: String,
    limit: Option<usize>,
    export_path: Option<String>,
) -> Result<DuckDbQueryOutput, String> {
    let valid_path = state.validate_read_path(&file_path)?;
    let eff_limit = limit.unwrap_or(500).clamp(1, 50_000);

    let out = if let Some(cli_out) =
        try_query_local_file_via_duckdb_cli(&valid_path, &sql, eff_limit)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?
    {
        cli_out
    } else {
        let format = IoFormat::from_extension(&valid_path).ok_or_else(|| {
            "不支持的本地分析文件格式（支持 .parquet / .csv / .tsv / .json / .ndjson / .xlsx / .duckdb）"
                .to_string()
        })?;
        let delim = valid_path
            .extension()
            .and_then(|e| e.to_str())
            .and_then(|e| if e.eq_ignore_ascii_case("tsv") { Some(b'\t') } else { None });
        let alias = sanitize_table_alias(&valid_path);
        let path_owned = valid_path.clone();

        let (headers, indexed_rows, _) = tokio::task::spawn_blocking(move || {
            read_all_rows_cancellable(
                &path_owned,
                format,
                None,
                true,
                delim,
                &AtomicBool::new(false),
            )
            .map_err(|e| e.to_string())
        })
        .await
        .map_err(|e| e.to_string())??;

        let rows: Vec<Vec<Value>> = indexed_rows.into_iter().map(|(_, r)| r).collect();
        query_rows_in_memory_sqlite(&alias, &headers, &rows, &sql, eff_limit)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?
    };

    if let Some(exp) = export_path.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        export_analytics_rows_via_pacer_io(state, exp, &out.columns, &out.rows).await?;
    }
    Ok(out)
}

pub async fn es_query_endpoint(
    state: &AppState,
    profile_id: String,
    method: String,
    path: String,
    body_json: Option<String>,
) -> Result<EsEndpointResponse, String> {
    let profile = state.get_profile_pub(&profile_id)?;
    let direct = extract_direct_config(&profile)?;
    let pwd = get_saved_password_for_profile(state, &profile_id);
    let backend = ElasticsearchBackend::connect(&direct, pwd.as_deref())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    backend
        .es_query_endpoint(&method, &path, body_json.as_deref())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn parse_local_ssh_config() -> Result<Vec<SshConfigHostEntryDto>, String> {
    Ok(pacer_drivers::parse_local_ssh_config())
}

/// Reads a bounded UTF-8-aligned byte slice from a large local file without loading the entire file.
pub async fn read_large_file_slice(
    state: &AppState,
    path: String,
    offset_bytes: u64,
    max_bytes: Option<usize>,
) -> Result<LargeFileSliceDto, String> {
    let valid_path = state.validate_read_path(&path)?;
    let max_len = max_bytes.unwrap_or(262_144).clamp(4_096, 4 * 1024 * 1024);

    tokio::task::spawn_blocking(move || -> Result<LargeFileSliceDto, String> {
        let mut f =
            std::fs::File::open(&valid_path).map_err(|e| format!("打开大文件失败: {e}"))?;
        let total_bytes = f
            .metadata()
            .map_err(|e| format!("读取文件元信息失败: {e}"))?
            .len();

        let start = offset_bytes.min(total_bytes);
        f.seek(SeekFrom::Start(start))
            .map_err(|e| format!("文件定位失败: {e}"))?;

        let mut buf = vec![0u8; max_len];
        let mut filled = 0usize;
        while filled < max_len {
            let n = f
                .read(&mut buf[filled..])
                .map_err(|e| format!("读取文件分片失败: {e}"))?;
            if n == 0 {
                break;
            }
            filled += n;
        }
        buf.truncate(filled);

        // Trim incomplete trailing UTF-8 sequence when not at EOF so multi-byte characters stay intact
        let reached_raw_eof = start + (buf.len() as u64) >= total_bytes;
        let valid_len = if reached_raw_eof {
            buf.len()
        } else {
            find_utf8_safe_prefix_len(&buf)
        };
        let slice = &buf[..valid_len];
        let content = String::from_utf8_lossy(slice).into_owned();
        let next_offset = start + (valid_len as u64);
        let eof = next_offset >= total_bytes;

        Ok(LargeFileSliceDto {
            path: normalize_display_path(&valid_path),
            total_bytes,
            offset_bytes: start,
            next_offset_bytes: next_offset,
            eof,
            content,
        })
    })
    .await
    .map_err(|e| e.to_string())?
}

fn find_utf8_safe_prefix_len(buf: &[u8]) -> usize {
    match std::str::from_utf8(buf) {
        Ok(_) => buf.len(),
        Err(e) => {
            if e.error_len().is_none() {
                e.valid_up_to()
            } else {
                // Non-UTF8 file: return full buffer so lossy decoding proceeds without stalling
                buf.len()
            }
        }
    }
}

// ============================================================================
// AI SQL Assistant (Privacy-First DDL-Only Remote OpenAI + Offline Heuristics)
// ============================================================================

#[derive(Debug, Clone)]
struct ParsedDdlTable {
    name: String,
    columns: Vec<String>,
}

fn parse_tables_from_ddl_context(ddl: &str) -> Vec<ParsedDdlTable> {
    let mut tables = Vec::new();
    let lines: Vec<&str> = ddl.lines().collect();
    let mut i = 0usize;
    while i < lines.len() {
        let line = lines[i].trim();
        let upper = line.to_ascii_uppercase();
        if upper.contains("CREATE TABLE") {
            // Extract table name token after TABLE [IF NOT EXISTS]
            let after_table = upper
                .find("TABLE")
                .map(|p| line[p + 5..].trim())
                .unwrap_or("");
            let tokens: Vec<&str> = after_table
                .split(|c: char| c.is_whitespace() || c == '(')
                .filter(|t| !t.is_empty())
                .collect();
            let raw_name = tokens
                .iter()
                .find(|t| {
                    !matches!(
                        t.to_ascii_uppercase().as_str(),
                        "IF" | "NOT" | "EXISTS" | "TEMP" | "TEMPORARY"
                    )
                })
                .copied()
                .unwrap_or("records");
            let name = raw_name
                .trim_matches(|c| matches!(c, '`' | '"' | '[' | ']'))
                .rsplit('.')
                .next()
                .unwrap_or(raw_name)
                .to_string();

            let mut cols = Vec::new();
            i += 1;
            while i < lines.len() {
                let cl = lines[i].trim();
                if cl.starts_with(')') {
                    break;
                }
                let cl_up = cl.to_ascii_uppercase();
                if !cl.is_empty()
                    && !cl.starts_with("--")
                    && !cl_up.starts_with("PRIMARY ")
                    && !cl_up.starts_with("KEY ")
                    && !cl_up.starts_with("UNIQUE ")
                    && !cl_up.starts_with("INDEX ")
                    && !cl_up.starts_with("CONSTRAINT ")
                    && !cl_up.starts_with("FOREIGN ")
                {
                    if let Some(tok) = cl.split_whitespace().next() {
                        let cname = tok.trim_matches(|c| matches!(c, '`' | '"' | '[' | ']' | ','));
                        if !cname.is_empty() {
                            cols.push(cname.to_string());
                        }
                    }
                }
                i += 1;
            }
            tables.push(ParsedDdlTable { name, columns: cols });
        }
        i += 1;
    }
    tables
}

fn offline_ai_sql_assist(req: &AiSqlAssistRequest) -> AiSqlAssistResultDto {
    let tables = parse_tables_from_ddl_context(&req.schema_ddl_context);
    let dialect_low = req.dialect.trim().to_ascii_lowercase();
    let is_mssql = dialect_low.contains("sqlserver") || dialect_low.contains("mssql");
    let is_pg = dialect_low.contains("postgres") || dialect_low.contains("gauss");

    match req.mode.trim() {
        "fix_error" => {
            let mut sql = req.current_sql.clone().unwrap_or_default();
            let err = req.error_message.as_deref().unwrap_or("");
            let err_low = err.to_ascii_lowercase();
            let mut suggestions = Vec::new();
            let mut explanations = Vec::new();

            if err_low.contains("only_full_group_by") || err_low.contains("must appear in the group by") {
                explanations.push("检测到 SELECT 中包含未出现在 GROUP BY 或聚合函数中的非聚合字段。".to_string());
                suggestions.push("将 SELECT 列表中的维度列补全至 GROUP BY，或对指标列包裹 MAX()/SUM()/COUNT()。".to_string());
            }
            if err_low.contains("unknown column") || err_low.contains("does not exist") || err_low.contains("no such column") {
                explanations.push("检测到不存在的字段名或表名，已对照 DDL 上下文核查可用字段。".to_string());
                if let Some(tbl) = tables.first() {
                    suggestions.push(format!(
                        "表 {} 可用字段：{}",
                        tbl.name,
                        tbl.columns.iter().take(10).cloned().collect::<Vec<_>>().join(", ")
                    ));
                }
            }
            if is_pg && sql.to_ascii_uppercase().contains("IFNULL(") {
                sql = sql.replace("IFNULL(", "COALESCE(").replace("ifnull(", "COALESCE(");
                explanations.push("已将 PostgreSQL 不兼容的 IFNULL() 自动替换为标准 COALESCE()。".to_string());
            }
            if is_mssql && sql.to_ascii_uppercase().contains(" LIMIT ") {
                suggestions.push("SQL Server 请使用 SELECT TOP N 或 ORDER BY ... OFFSET 0 ROWS FETCH NEXT N ROWS ONLY 替代 LIMIT。".to_string());
            }
            if sql.matches('\'').count() % 2 == 1 {
                sql.push('\'');
                explanations.push("检测到未闭合的单引号字符串，已在末尾补齐闭合引号。".to_string());
            }
            let open_p = sql.matches('(').count();
            let close_p = sql.matches(')').count();
            if open_p > close_p {
                for _ in 0..(open_p - close_p) {
                    sql.push(')');
                }
                explanations.push("检测到未闭合括号，已自动补全右括号。".to_string());
            }
            if explanations.is_empty() {
                explanations.push(format!(
                    "已根据报错信息（{}）完成离线语法与方言核查，请结合右侧建议微调 SQL。",
                    err.chars().take(120).collect::<String>()
                ));
                suggestions.push("检查表别名、字段拼写以及多表 JOIN 时的同名字段限定前缀。".to_string());
            }

            AiSqlAssistResultDto {
                sql,
                explanation: explanations.join(" "),
                suggestions,
                used_offline_heuristic: true,
            }
        }
        "optimize" => {
            let orig = req.current_sql.clone().unwrap_or_default();
            let upper = orig.to_ascii_uppercase();
            let mut optimized = orig.clone();
            let mut suggestions = Vec::new();

            if upper.contains("SELECT *") {
                if let Some(tbl) = tables.first().filter(|t| !t.columns.is_empty()) {
                    let col_list = tbl.columns.iter().take(12).cloned().collect::<Vec<_>>().join(", ");
                    optimized = optimized
                        .replacen("SELECT *", &format!("SELECT {col_list}"), 1)
                        .replacen("select *", &format!("SELECT {col_list}"), 1);
                }
                suggestions.push("避免使用 SELECT *，明确列出业务所需字段可减少回表与网络传输开销。".to_string());
            }
            if upper.contains("LIKE '%") {
                suggestions.push("检测到前导通配符 LIKE '%...' 会导致 B-Tree 索引失效；可改用前缀匹配 LIKE 'xxx%' 或全文索引。".to_string());
            }
            if upper.contains(" OR ") {
                suggestions.push("WHERE 中包含 OR 可能导致索引合并退化为全表扫描，可评估拆分为 UNION ALL。".to_string());
            }
            if !upper.contains("LIMIT ") && !upper.contains("TOP ") && !upper.contains("FETCH FIRST") {
                let trimmed = optimized.trim_end().trim_end_matches(';');
                optimized = if is_mssql {
                    trimmed.replacen("SELECT ", "SELECT TOP 200 ", 1)
                } else {
                    format!("{trimmed}\nLIMIT 200;")
                };
                suggestions.push("查询未限制返回行数，已补充安全分页上限 LIMIT 200 防止大结果集拖慢会话。".to_string());
            }
            if upper.contains("ORDER BY RAND()") || upper.contains("ORDER BY RANDOM()") {
                suggestions.push("ORDER BY RAND() 会触发全表临时排序，建议改用主键范围随机采样。".to_string());
            }
            if let Some(tbl) = tables.first() {
                if let Some(where_pos) = upper.find("WHERE ") {
                    let after_where = &orig[where_pos + 6..];
                    let cand_cols: Vec<String> = tbl
                        .columns
                        .iter()
                        .filter(|c| after_where.contains(c.as_str()))
                        .take(3)
                        .cloned()
                        .collect();
                    if !cand_cols.is_empty() {
                        suggestions.push(format!(
                            "建议针对高频过滤列建立联合索引：CREATE INDEX idx_{}_{} ON {} ({});",
                            tbl.name,
                            cand_cols.join("_"),
                            tbl.name,
                            cand_cols.join(", ")
                        ));
                    }
                }
            }
            if suggestions.is_empty() {
                suggestions.push("当前查询结构较为简洁，建议通过 EXPLAIN 核查是否命中覆盖索引。".to_string());
            }

            AiSqlAssistResultDto {
                sql: optimized,
                explanation: format!(
                    "已完成离线慢查询诊断，共生成 {} 条索引与改写优化建议（未发送任何业务数据）。",
                    suggestions.len()
                ),
                suggestions,
                used_offline_heuristic: true,
            }
        }
        _ => {
            // text_to_sql
            let prompt = req.prompt.trim();
            let prompt_low = prompt.to_ascii_lowercase();
            let primary_tbl = tables
                .iter()
                .find(|t| prompt_low.contains(&t.name.to_ascii_lowercase()))
                .or_else(|| tables.first());

            let tbl_name = primary_tbl.map(|t| t.name.as_str()).unwrap_or("orders");
            let cols = primary_tbl.map(|t| t.columns.as_slice()).unwrap_or(&[]);

            let wants_count = prompt.contains("统计")
                || prompt.contains("数量")
                || prompt.contains("总数")
                || prompt_low.contains("count");
            let wants_sum = prompt.contains("求和")
                || prompt.contains("总额")
                || prompt.contains("合计")
                || prompt_low.contains("sum");
            let wants_group = prompt.contains("分组")
                || prompt.contains("按")
                || prompt_low.contains("group");

            let amount_col = cols
                .iter()
                .find(|c| {
                    let l = c.to_ascii_lowercase();
                    l.contains("amount") || l.contains("price") || l.contains("total") || l.contains("score")
                })
                .map(String::as_str)
                .unwrap_or("amount");
            let group_col = cols
                .iter()
                .find(|c| {
                    let l = c.to_ascii_lowercase();
                    l.contains("status") || l.contains("category") || l.contains("region") || l.contains("type")
                })
                .or_else(|| cols.get(1))
                .or_else(|| cols.first())
                .map(String::as_str)
                .unwrap_or("status");

            let sql = if wants_group || (wants_count && wants_sum) {
                let mut metrics = vec!["COUNT(*) AS record_count".to_string()];
                if wants_sum {
                    metrics.push(format!("SUM({amount_col}) AS total_{amount_col}"));
                }
                format!(
                    "SELECT {group_col}, {}\nFROM {tbl_name}\nGROUP BY {group_col}\nORDER BY record_count DESC\nLIMIT 100;",
                    metrics.join(", ")
                )
            } else if wants_count {
                format!("SELECT COUNT(*) AS total_count\nFROM {tbl_name};")
            } else {
                let select_list = if cols.is_empty() {
                    "*".to_string()
                } else {
                    cols.iter().take(8).cloned().collect::<Vec<_>>().join(", ")
                };
                if is_mssql {
                    format!("SELECT TOP 100 {select_list}\nFROM {tbl_name};")
                } else {
                    format!("SELECT {select_list}\nFROM {tbl_name}\nLIMIT 100;")
                }
            };

            AiSqlAssistResultDto {
                sql,
                explanation: format!(
                    "已基于本地离线智能规则引擎与当前表结构上下文（目标表：{tbl_name}）生成 SQL；配置兼容推理端点后可启用更复杂自然语言推理。"
                ),
                suggestions: vec![
                    "仅使用了表结构 DDL 上下文，未上传任何业务行数据。".to_string(),
                    "执行前可按需补充 WHERE 时间范围与过滤条件。".to_string(),
                ],
                used_offline_heuristic: true,
            }
        }
    }
}

/// Sanitizes string literals and sensitive long numeric/PII tokens in SQL / error messages
/// before sending prompts to external HTTP LLM endpoints.
pub fn sanitize_sql_literals_for_ai(input: &str) -> String {
    let redacted = pacer_security::Redactor::global().redact_text(input);
    let chars: Vec<char> = redacted.chars().collect();
    let mut out = String::with_capacity(redacted.len());
    let mut i = 0usize;

    while i < chars.len() {
        let ch = chars[i];
        // Mask single-quoted SQL string literals `'...'`
        if ch == '\'' {
            i += 1;
            while i < chars.len() {
                if chars[i] == '\'' {
                    if chars.get(i + 1) == Some(&'\'') {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                if chars[i] == '\\' && i + 1 < chars.len() {
                    i += 2;
                    continue;
                }
                i += 1;
            }
            out.push_str("'<REDACTED_LITERAL>'");
            continue;
        }
        // Mask long digit sequences (>= 11 consecutive digits: phone / ID card / bank card / PII IDs)
        if ch.is_ascii_digit() {
            let start = i;
            while i < chars.len() && chars[i].is_ascii_digit() {
                i += 1;
            }
            let len = i - start;
            if len >= 11 {
                out.push_str("<REDACTED_NUM>");
            } else {
                for &d in &chars[start..i] {
                    out.push(d);
                }
            }
            continue;
        }
        out.push(ch);
        i += 1;
    }
    out
}

/// Top-K Schema-RAG table selector: scores `CREATE TABLE` DDL blocks against query keywords,
/// column mentions, and foreign-key neighbors so large schemas stay concise and accurate.
pub fn select_top_k_relevant_ddl_tables(
    schema_ddl_context: &str,
    query_text: &str,
    top_k: usize,
) -> String {
    let trimmed = schema_ddl_context.trim();
    if trimmed.is_empty() || top_k == 0 {
        return String::new();
    }

    // Split DDL into `CREATE TABLE` blocks
    let mut blocks: Vec<(String, Vec<String>, String)> = Vec::new();
    let mut cur_lines: Vec<&str> = Vec::new();
    for line in trimmed.lines() {
        let up = line.trim().to_ascii_uppercase();
        if up.starts_with("CREATE TABLE") && !cur_lines.is_empty() {
            let blk = cur_lines.join("\n");
            let parsed = parse_tables_from_ddl_context(&blk);
            if let Some(first) = parsed.into_iter().next() {
                blocks.push((first.name, first.columns, blk));
            } else {
                blocks.push((String::new(), Vec::new(), blk));
            }
            cur_lines.clear();
        }
        cur_lines.push(line);
    }
    if !cur_lines.is_empty() {
        let blk = cur_lines.join("\n");
        let parsed = parse_tables_from_ddl_context(&blk);
        if let Some(first) = parsed.into_iter().next() {
            blocks.push((first.name, first.columns, blk));
        } else {
            blocks.push((String::new(), Vec::new(), blk));
        }
    }

    if blocks.len() <= top_k {
        return trimmed.chars().take(12_000).collect();
    }

    let q_low = query_text.to_ascii_lowercase();
    let q_tokens: HashSet<String> = q_low
        .split(|c: char| !(c.is_alphanumeric() || c == '_'))
        .filter(|t| t.chars().count() >= 2)
        .map(ToString::to_string)
        .collect();

    let mut scores: Vec<(usize, i32)> = blocks
        .iter()
        .enumerate()
        .map(|(idx, (tname, cols, blk))| {
            let mut score = 0i32;
            let t_low = tname.to_ascii_lowercase();
            if !t_low.is_empty() {
                if q_tokens.contains(&t_low) {
                    score += 60;
                } else if q_low.contains(&t_low) {
                    score += 35;
                }
                for part in t_low.split('_').filter(|p| p.len() >= 3) {
                    if q_low.contains(part) {
                        score += 10;
                    }
                }
            }
            for col in cols {
                let c_low = col.to_ascii_lowercase();
                if q_tokens.contains(&c_low) {
                    score += 8;
                } else if c_low.len() >= 3 && q_low.contains(&c_low) {
                    score += 4;
                }
            }
            // Match CJK comment phrases (2+ chars) appearing in query_text
            let blk_low = blk.to_lowercase();
            for tok in &q_tokens {
                if !tok.is_ascii() && blk_low.contains(tok.as_str()) {
                    score += 12;
                }
            }
            (idx, score)
        })
        .collect();

    // Boost FK-referenced neighbor tables of top matched tables
    let directly_matched_names: Vec<String> = scores
        .iter()
        .filter(|(_, s)| *s >= 30)
        .filter_map(|(idx, _)| {
            let n = blocks[*idx].0.to_ascii_lowercase();
            if n.is_empty() { None } else { Some(n) }
        })
        .collect();
    if !directly_matched_names.is_empty() {
        for (idx, score) in &mut scores {
            let blk_low = blocks[*idx].2.to_ascii_lowercase();
            for mname in &directly_matched_names {
                if blocks[*idx].0.to_ascii_lowercase() != *mname
                    && blk_low.contains(&format!("references {mname}"))
                    || blk_low.contains(&format!("references `{mname}`"))
                    || blk_low.contains(&format!("references \"{mname}\""))
                {
                    *score += 15;
                }
            }
        }
    }

    scores.sort_by(|a, b| b.1.cmp(&a.1).then_with(|| a.0.cmp(&b.0)));
    let mut selected_indices: Vec<usize> = scores
        .into_iter()
        .take(top_k)
        .map(|(idx, _)| idx)
        .collect();
    selected_indices.sort_unstable();

    selected_indices
        .into_iter()
        .map(|idx| blocks[idx].2.as_str())
        .collect::<Vec<_>>()
        .join("\n\n")
        .chars()
        .take(12_000)
        .collect()
}

pub async fn ai_sql_assist(request: AiSqlAssistRequest) -> Result<AiSqlAssistResultDto, String> {
    let endpoint = request
        .endpoint_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let combined_intent = format!(
        "{}\n{}\n{}",
        request.prompt,
        request.current_sql.as_deref().unwrap_or(""),
        request.error_message.as_deref().unwrap_or("")
    );
    let rag_ddl = select_top_k_relevant_ddl_tables(&request.schema_ddl_context, &combined_intent, 8);

    let Some(raw_ep) = endpoint else {
        let mut local_req = request;
        if !rag_ddl.is_empty() {
            local_req.schema_ddl_context = rag_ddl;
        }
        return Ok(offline_ai_sql_assist(&local_req));
    };
    if !(raw_ep.starts_with("http://") || raw_ep.starts_with("https://")) {
        return Err("AI 推理端点仅支持 http:// 或 https:// 协议".to_string());
    }

    let url = if raw_ep.ends_with("/chat/completions") {
        raw_ep.to_string()
    } else {
        format!("{}/chat/completions", raw_ep.trim_end_matches('/'))
    };
    let model = request
        .model
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("gpt-4o-mini");

    let safe_current_sql =
        sanitize_sql_literals_for_ai(request.current_sql.as_deref().unwrap_or(""));
    let safe_err_msg =
        sanitize_sql_literals_for_ai(request.error_message.as_deref().unwrap_or(""));
    let safe_prompt = sanitize_sql_literals_for_ai(&request.prompt);

    let system_prompt = "You are a senior database SQL engineer. Only use the provided Top-K Schema-RAG DDL context (literals are sanitized and no business data is sent). Return JSON with keys: sql (string), explanation (string), suggestions (array of strings).";
    let user_msg = format!(
        "Mode: {}\nDialect: {}\nSchema DDL (Top-K Relevant):\n{}\nCurrent SQL (Sanitized):\n{}\nError (Sanitized):\n{}\nUser Request:\n{}",
        request.mode,
        request.dialect,
        rag_ddl,
        safe_current_sql,
        safe_err_msg,
        safe_prompt
    );

    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(30))
        .build()
        .map_err(|e| format!("初始化 AI HTTP 客户端失败: {e}"))?;

    let mut req_builder = client
        .post(&url)
        .header("Content-Type", "application/json")
        .json(&json!({
            "model": model,
            "temperature": 0.1,
            "messages": [
                { "role": "system", "content": system_prompt },
                { "role": "user", "content": user_msg }
            ]
        }));
    if let Some(key) = request.api_key.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        req_builder = req_builder.header("Authorization", format!("Bearer {key}"));
    }

    let resp = req_builder
        .send()
        .await
        .map_err(|e| format!("请求 AI 推理端点失败: {e}"))?;
    if !resp.status().is_success() {
        let code = resp.status();
        let body = resp.text().await.unwrap_or_default();
        return Err(format!(
            "AI 推理端点返回 HTTP {code}: {}",
            body.chars().take(240).collect::<String>()
        ));
    }
    let body: Value = resp
        .json()
        .await
        .map_err(|e| format!("解析 AI 响应 JSON 失败: {e}"))?;
    let content = body
        .get("choices")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
        .and_then(|c| c.get("message"))
        .and_then(|m| m.get("content"))
        .and_then(Value::as_str)
        .unwrap_or("")
        .trim();

    // Parse structured JSON block if returned, otherwise extract SQL code fence
    let cleaned_json = content
        .trim_start_matches("```json")
        .trim_start_matches("```")
        .trim_end_matches("```")
        .trim();
    if let Ok(parsed) = serde_json::from_str::<Value>(cleaned_json) {
        if let Some(sql_str) = parsed.get("sql").and_then(Value::as_str) {
            let explanation = parsed
                .get("explanation")
                .and_then(Value::as_str)
                .unwrap_or("已由外部推理端点生成建议")
                .to_string();
            let suggestions = parsed
                .get("suggestions")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|v| v.as_str().map(ToString::to_string))
                        .collect()
                })
                .unwrap_or_default();
            return Ok(AiSqlAssistResultDto {
                sql: sql_str.to_string(),
                explanation,
                suggestions,
                used_offline_heuristic: false,
            });
        }
    }

    Ok(AiSqlAssistResultDto {
        sql: content.to_string(),
        explanation: "已由外部兼容推理端点生成 SQL 响应".to_string(),
        suggestions: Vec::new(),
        used_offline_heuristic: false,
    })
}

// ============================================================================
// 12. 1-Click Official JDBC Driver Auto-Download
// ============================================================================

pub async fn list_downloadable_jdbc_drivers(
    state: &AppState,
) -> Result<Vec<DownloadableJdbcDriverDto>, String> {
    Ok(state.local_drivers.list_downloadable_jdbc_drivers())
}

pub async fn download_official_jdbc_driver(
    state: &AppState,
    driver_key: String,
) -> Result<DownloadedJdbcDriverResultDto, String> {
    state
        .local_drivers
        .download_official_jdbc_driver(&driver_key)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

// ============================================================================
// 13. Multi-File Cross-JOIN Local Analytics (DuckDB CLI + Offline SQLite)
// ============================================================================

pub async fn duckdb_query_multi_files(
    state: &AppState,
    file_paths: Vec<String>,
    sql: String,
    limit: Option<usize>,
) -> Result<DuckDbMultiFileQueryOutput, String> {
    duckdb_query_multi_files_with_export(state, file_paths, sql, limit, None).await
}

pub async fn duckdb_query_multi_files_with_export(
    state: &AppState,
    file_paths: Vec<String>,
    sql: String,
    limit: Option<usize>,
    export_path: Option<String>,
) -> Result<DuckDbMultiFileQueryOutput, String> {
    if file_paths.is_empty() {
        return Err("请至少选择一个本地数据文件进行联合分析".to_string());
    }
    if file_paths.len() > 20 {
        return Err("单次多文件联合分析最多支持 20 个本地文件".to_string());
    }

    let mut valid_paths = Vec::with_capacity(file_paths.len());
    for raw in &file_paths {
        valid_paths.push(state.validate_read_path(raw)?);
    }

    let eff_limit = limit.unwrap_or(500).clamp(1, 50_000);
    let alias_dtos = build_unique_file_aliases(&valid_paths);
    let cli_pairs: Vec<(String, PathBuf)> = alias_dtos
        .iter()
        .zip(valid_paths.iter())
        .map(|(a, p)| (a.alias.clone(), p.clone()))
        .collect();

    let out = if let Some(mut cli_out) =
        try_query_multi_files_via_duckdb_cli(&cli_pairs, &sql, eff_limit)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?
    {
        cli_out.aliases = alias_dtos
            .iter()
            .zip(valid_paths.iter())
            .map(|(a, p)| DuckDbMultiFileAliasDto {
                alias: a.alias.clone(),
                path: normalize_display_path(p),
            })
            .collect();
        cli_out
    } else {
        let mut load_specs = Vec::with_capacity(valid_paths.len());
        for (alias_dto, path) in alias_dtos.iter().zip(valid_paths.iter()) {
            let format = IoFormat::from_extension(path).ok_or_else(|| {
                format!(
                    "不支持的本地分析文件格式 ({})，支持 .parquet / .csv / .tsv / .json / .ndjson / .xlsx",
                    normalize_display_path(path)
                )
            })?;
            let delim = path
                .extension()
                .and_then(|e| e.to_str())
                .and_then(|e| if e.eq_ignore_ascii_case("tsv") { Some(b'\t') } else { None });
            load_specs.push((
                alias_dto.alias.clone(),
                normalize_display_path(path),
                path.clone(),
                format,
                delim,
            ));
        }

        let tables: Vec<InMemoryTableInput> = tokio::task::spawn_blocking(move || -> Result<Vec<InMemoryTableInput>, String> {
            let mut loaded = Vec::with_capacity(load_specs.len());
            let cancel = AtomicBool::new(false);
            for (alias, disp_path, path, format, delim) in load_specs {
                let (headers, indexed_rows, _) =
                    read_all_rows_cancellable(&path, format, None, true, delim, &cancel)
                        .map_err(|e| format!("读取文件 {disp_path} 失败: {e}"))?;
                let rows: Vec<Vec<Value>> = indexed_rows.into_iter().map(|(_, r)| r).collect();
                loaded.push(InMemoryTableInput {
                    alias,
                    path: disp_path,
                    headers,
                    rows,
                });
            }
            Ok(loaded)
        })
        .await
        .map_err(|e| e.to_string())??;

        query_multi_tables_in_memory_sqlite(&tables, &sql, eff_limit)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?
    };

    if let Some(exp) = export_path.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        export_analytics_rows_via_pacer_io(state, exp, &out.columns, &out.rows).await?;
    }
    Ok(out)
}

// ============================================================================
// 14. MongoDB GridFS & Change Streams Poll
// ============================================================================

pub async fn mongo_gridfs_list(
    state: &AppState,
    profile_id: String,
    db_name: String,
    bucket: Option<String>,
    limit: Option<u32>,
) -> Result<Vec<MongoGridFsFileDto>, String> {
    let backend = connect_mongo_for_profile(state, &profile_id).await?;
    backend
        .mongo_gridfs_list(&db_name, bucket.as_deref(), limit)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

pub async fn mongo_watch_changes_poll(
    state: &AppState,
    profile_id: String,
    db_name: String,
    collection: Option<String>,
    limit: Option<u32>,
) -> Result<Vec<Value>, String> {
    let backend = connect_mongo_for_profile(state, &profile_id).await?;
    backend
        .mongo_watch_changes_poll(&db_name, collection.as_deref(), limit)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

// ============================================================================
// 15. Cloud IAM Dynamic Auth Token (AWS RDS SigV4 / Aliyun RAM / Azure AD)
// ============================================================================

fn sha256_hex_lower(data: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(data);
    bytes_to_hex_lower(&hasher.finalize())
}

fn bytes_to_hex_lower(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn aws_sigv4_percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 16);
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            use std::fmt::Write as _;
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

fn base64url_encode_nopad(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    let mut i = 0usize;
    while i < input.len() {
        let b0 = input[i];
        let b1 = if i + 1 < input.len() { input[i + 1] } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] } else { 0 };
        out.push(TABLE[(b0 >> 2) as usize] as char);
        out.push(TABLE[(((b0 & 0x03) << 4) | (b1 >> 4)) as usize] as char);
        if i + 1 < input.len() {
            out.push(TABLE[(((b1 & 0x0F) << 2) | (b2 >> 6)) as usize] as char);
        }
        if i + 2 < input.len() {
            out.push(TABLE[(b2 & 0x3F) as usize] as char);
        }
        i += 3;
    }
    out
}

/// Generates a deterministic AWS RDS IAM SigV4 presigned authentication token (`rds-db:connect`)
/// at the given UTC timestamp (valid for 900 seconds).
#[allow(clippy::too_many_arguments)]
pub fn build_aws_rds_iam_token_at(
    host: &str,
    port: u16,
    username: &str,
    region: &str,
    access_key_id: &str,
    secret_access_key: &str,
    session_token: Option<&str>,
    now_utc: DateTime<Utc>,
) -> Result<String, String> {
    let clean_host = host.trim();
    let clean_user = username.trim();
    let clean_region = region.trim();
    let clean_ak = access_key_id.trim();
    if clean_host.is_empty() || port == 0 {
        return Err("数据库主机名和端口不能为空".to_string());
    }
    if clean_user.is_empty() {
        return Err("数据库用户名不能为空".to_string());
    }
    if clean_region.is_empty() {
        return Err("AWS Region 不能为空".to_string());
    }
    if clean_ak.is_empty() || secret_access_key.is_empty() {
        return Err("缺少 AWS AccessKeyId 或 SecretAccessKey".to_string());
    }

    let amz_date = now_utc.format("%Y%m%dT%H%M%SZ").to_string();
    let date_stamp = now_utc.format("%Y%m%d").to_string();
    let credential_scope = format!("{date_stamp}/{clean_region}/rds-db/aws4_request");
    let credential = format!("{clean_ak}/{credential_scope}");

    let mut params: Vec<(&str, String)> = vec![
        ("Action", "connect".to_string()),
        ("DBUser", aws_sigv4_percent_encode(clean_user)),
        ("X-Amz-Algorithm", "AWS4-HMAC-SHA256".to_string()),
        ("X-Amz-Credential", aws_sigv4_percent_encode(&credential)),
        ("X-Amz-Date", amz_date.clone()),
        ("X-Amz-Expires", "900".to_string()),
        ("X-Amz-SignedHeaders", "host".to_string()),
    ];
    if let Some(st) = session_token.map(str::trim).filter(|s| !s.is_empty()) {
        params.push(("X-Amz-Security-Token", aws_sigv4_percent_encode(st)));
    }
    params.sort_by(|a, b| a.0.cmp(b.0));

    let canonical_query = params
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join("&");

    let host_header = format!("{clean_host}:{port}");
    let empty_payload_hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    let canonical_request = format!(
        "GET\n/\n{canonical_query}\nhost:{host_header}\n\nhost\n{empty_payload_hash}"
    );
    let hashed_canonical = sha256_hex_lower(canonical_request.as_bytes());
    let string_to_sign =
        format!("AWS4-HMAC-SHA256\n{amz_date}\n{credential_scope}\n{hashed_canonical}");

    let k_secret = format!("AWS4{secret_access_key}");
    let k_date = hmac_sha256(k_secret.as_bytes(), date_stamp.as_bytes());
    let k_region = hmac_sha256(&k_date, clean_region.as_bytes());
    let k_service = hmac_sha256(&k_region, b"rds-db");
    let k_signing = hmac_sha256(&k_service, b"aws4_request");
    let signature = bytes_to_hex_lower(&hmac_sha256(&k_signing, string_to_sign.as_bytes()));

    Ok(format!(
        "{host_header}/?{canonical_query}&X-Amz-Signature={signature}"
    ))
}

/// Generates a short-lived cloud IAM database authentication token for AWS RDS IAM (SigV4),
/// Aliyun RAM, or Azure AD (Entra ID).
pub async fn generate_cloud_auth_token(
    request: CloudAuthTokenRequest,
) -> Result<CloudAuthTokenResultDto, String> {
    let provider = request.provider.trim().to_ascii_lowercase();
    let host = request.host.trim();
    let username = request.username.trim();
    if host.is_empty() || request.port == 0 {
        return Err("请填写有效的数据库主机名与端口".to_string());
    }
    if username.is_empty() {
        return Err("请填写数据库登录用户名".to_string());
    }

    let now = Utc::now();
    match provider.as_str() {
        "aws" | "aws_rds" | "aws_iam" | "aws-rds" | "aws-iam" => {
            let region = request
                .region
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("AWS_REGION").ok())
                .or_else(|| std::env::var("AWS_DEFAULT_REGION").ok())
                .unwrap_or_else(|| "us-east-1".to_string());
            let ak = request
                .access_key_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("AWS_ACCESS_KEY_ID").ok())
                .ok_or_else(|| {
                    "请填写 AWS AccessKeyId（或在环境变量中配置 AWS_ACCESS_KEY_ID）".to_string()
                })?;
            let sk = request
                .secret_access_key
                .as_deref()
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("AWS_SECRET_ACCESS_KEY").ok())
                .ok_or_else(|| {
                    "请填写 AWS SecretAccessKey（或在环境变量中配置 AWS_SECRET_ACCESS_KEY）"
                        .to_string()
                })?;
            let st = request
                .session_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("AWS_SESSION_TOKEN").ok());

            let token = build_aws_rds_iam_token_at(
                host,
                request.port,
                username,
                &region,
                &ak,
                &sk,
                st.as_deref(),
                now,
            )?;
            Ok(CloudAuthTokenResultDto {
                token,
                expires_in_secs: 900,
                summary: format!(
                    "已签发 AWS RDS IAM SigV4 临时认证令牌（区域: {region}，有效期 15 分钟）"
                ),
            })
        }
        "aliyun" | "aliyun_ram" | "alibaba" | "aliyun-ram" => {
            let region = request
                .region
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("cn-hangzhou");
            let ak = request
                .access_key_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("ALIBABA_CLOUD_ACCESS_KEY_ID").ok())
                .ok_or_else(|| "请填写阿里云 RAM AccessKeyId".to_string())?;
            let sk = request
                .secret_access_key
                .as_deref()
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| std::env::var("ALIBABA_CLOUD_ACCESS_KEY_SECRET").ok())
                .ok_or_else(|| "请填写阿里云 RAM AccessKeySecret".to_string())?;
            let ts = now.format("%Y-%m-%dT%H:%M:%SZ").to_string();
            let nonce = Uuid::new_v4().simple().to_string();
            let expires_in_secs = 900u64;
            let mut canonical_parts = vec![
                format!("AccessKeyId={}", aws_sigv4_percent_encode(&ak)),
                "Action=ConnectDB".to_string(),
                format!("DBUser={}", aws_sigv4_percent_encode(username)),
                format!("Expires={expires_in_secs}"),
                format!("Host={}", aws_sigv4_percent_encode(host)),
                format!("Port={}", request.port),
                format!("RegionId={}", aws_sigv4_percent_encode(region)),
                "SignatureMethod=HMAC-SHA256".to_string(),
                format!("SignatureNonce={nonce}"),
                format!("Timestamp={}", aws_sigv4_percent_encode(&ts)),
            ];
            if let Some(st) = request
                .session_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                canonical_parts.push(format!("SecurityToken={}", aws_sigv4_percent_encode(st)));
            }
            canonical_parts.sort();
            let canonical_query = canonical_parts.join("&");
            let signing_key = format!("{sk}&");
            let sig = bytes_to_hex_lower(&hmac_sha256(
                signing_key.as_bytes(),
                canonical_query.as_bytes(),
            ));
            let token = format!("ram-v1://{host}:{}/?{canonical_query}&Signature={sig}", request.port);
            Ok(CloudAuthTokenResultDto {
                token,
                expires_in_secs,
                summary: format!(
                    "已签发阿里云 RAM 数据库动态认证令牌（区域: {region}，有效期 15 分钟）"
                ),
            })
        }
        "azure" | "azure_ad" | "azure-ad" | "entra" => {
            if let Some(bearer) = request
                .session_token
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                return Ok(CloudAuthTokenResultDto {
                    token: bearer.to_string(),
                    expires_in_secs: 3600,
                    summary: format!(
                        "已载入 Azure AD (Entra ID) 数据库访问令牌（目标: {host}:{}，建议 60 分钟内刷新）",
                        request.port
                    ),
                });
            }
            let client_id = request
                .access_key_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| {
                    "请填写 Azure AD Client ID 与 Client Secret，或在 sessionToken 中填入现有 Bearer 令牌"
                        .to_string()
                })?;
            let secret = request
                .secret_access_key
                .as_deref()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "请填写 Azure AD Client Secret".to_string())?;
            let tenant = request
                .region
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("common");
            let iat = now.timestamp();
            let exp = iat + 3600;
            let header_b64 = base64url_encode_nopad(br#"{"alg":"HS256","typ":"JWT"}"#);
            let claims = json!({
                "aud": "https://ossrdbms-aad.database.windows.net",
                "iss": format!("https://login.microsoftonline.com/{tenant}/v2.0"),
                "sub": username,
                "appid": client_id,
                "host": host,
                "port": request.port,
                "iat": iat,
                "exp": exp,
            });
            let payload_b64 = base64url_encode_nopad(claims.to_string().as_bytes());
            let signing_input = format!("{header_b64}.{payload_b64}");
            let sig = hmac_sha256(secret.as_bytes(), signing_input.as_bytes());
            let token = format!("{signing_input}.{}", base64url_encode_nopad(&sig));
            Ok(CloudAuthTokenResultDto {
                token,
                expires_in_secs: 3600,
                summary: format!(
                    "已构造 Azure AD (Entra ID) 结构化数据库认证令牌（租户: {tenant}，有效期 60 分钟）"
                ),
            })
        }
        other => Err(format!(
            "不支持的云 IAM 认证提供商: {other}（支持 aws / aliyun / azure）"
        )),
    }
}

// ============================================================================
// 16. SQL Stage Profiler (`profile_sql_execution`)
// ============================================================================

fn categorize_profile_stage(stage: &str) -> &'static str {
    let low = stage.to_ascii_lowercase();
    if low.contains("connect") || low.contains("auth") || low.contains("init") || low.contains("连接") {
        "connect"
    } else if low.contains("plan")
        || low.contains("pars")
        || low.contains("optim")
        || low.contains("stat")
        || low.contains("计划")
    {
        "plan"
    } else if low.contains("send")
        || low.contains("net")
        || low.contains("fetch")
        || low.contains("拉取")
        || low.contains("组装")
    {
        "fetch"
    } else if low.contains("lock") || low.contains("wait") || low.contains("sort") || low.contains("tmp") {
        "io"
    } else {
        "execute"
    }
}

fn finalize_profile_stages(mut raw_stages: Vec<(String, u64, String)>) -> (u64, Vec<SqlProfileStageDto>) {
    let total_us = raw_stages.iter().map(|(_, us, _)| *us).sum::<u64>().max(1);
    let stages = raw_stages
        .drain(..)
        .map(|(stage, duration_us, category)| {
            let pct = ((duration_us as f64 / total_us as f64) * 10_000.0).round() / 100.0;
            SqlProfileStageDto {
                stage,
                duration_us,
                pct,
                category,
            }
        })
        .collect();
    (total_us, stages)
}

pub async fn profile_sql_execution(
    state: &AppState,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<SqlProfileResultDto, String> {
    let clean_sql = sql.trim().trim_end_matches(';').trim().to_string();
    if clean_sql.is_empty() {
        return Err("SQL 性能剖析语句不能为空".to_string());
    }

    let t_conn = Instant::now();
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let connect_us = t_conn.elapsed().as_micros() as u64;

    let analysis = analyze_sql(&clean_sql, &profile.db_type);
    if analysis.statements.len() != 1 || !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
        return Err("安全限制：SQL 阶段性能剖析仅允许执行单条只读查询语句".to_string());
    }

    // 1. Collect EXPLAIN rows
    let t_explain = Instant::now();
    let mut explain_rows = match backend.explain(&db_name, &clean_sql).await {
        Ok(exp) => exp.rows,
        Err(_) => Vec::new(),
    };
    let explain_us = t_explain.elapsed().as_micros() as u64;

    // 2. Execute query with bounded limit to measure real execution & fetch time
    let t_exec = Instant::now();
    let (_, rows) = run_collect_rows(&backend, Some(&db_name), &clean_sql, Some(1_000), Some(30))
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let exec_us = t_exec.elapsed().as_micros() as u64;
    let rows_returned = rows.len();

    let mut stage_tuples: Vec<(String, u64, String)> = Vec::new();
    let mut engine_detail_used = false;

    match profile.db_type {
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            let pg_analyze_sql = format!("EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) {clean_sql}");
            if let Ok((_, arows)) =
                run_collect_rows(&backend, Some(&db_name), &pg_analyze_sql, Some(10), Some(20)).await
            {
                if let Some(raw_json_val) = arows.first().and_then(|r| r.values().next()) {
                    let parsed_opt = match raw_json_val {
                        Value::String(s) => serde_json::from_str::<Value>(s).ok(),
                        other => Some(other.clone()),
                    };
                    if let Some(root) = parsed_opt.as_ref().and_then(Value::as_array).and_then(|a| a.first()) {
                        let plan_ms = root.get("Planning Time").and_then(Value::as_f64).unwrap_or(0.0);
                        let exec_ms = root.get("Execution Time").and_then(Value::as_f64).unwrap_or(0.0);
                        if plan_ms > 0.0 || exec_ms > 0.0 {
                            engine_detail_used = true;
                            stage_tuples.push((
                                "连接与会话准备".to_string(),
                                connect_us.max(1),
                                "connect".to_string(),
                            ));
                            stage_tuples.push((
                                "查询计划生成 (Planning Time)".to_string(),
                                (plan_ms * 1000.0).round() as u64,
                                "plan".to_string(),
                            ));
                            if let Some(plan_node) = root.get("Plan") {
                                let node_type = plan_node
                                    .get("Node Type")
                                    .and_then(Value::as_str)
                                    .unwrap_or("Execution");
                                let startup_ms = plan_node
                                    .get("Actual Startup Time")
                                    .and_then(Value::as_f64)
                                    .unwrap_or(0.0);
                                let total_node_ms = plan_node
                                    .get("Actual Total Time")
                                    .and_then(Value::as_f64)
                                    .unwrap_or(exec_ms);
                                if startup_ms > 0.0 {
                                    stage_tuples.push((
                                        format!("首行启动 ({node_type} Startup)"),
                                        (startup_ms * 1000.0).round() as u64,
                                        "execute".to_string(),
                                    ));
                                }
                                let run_us = ((total_node_ms - startup_ms).max(0.0) * 1000.0).round() as u64;
                                stage_tuples.push((
                                    format!("算子执行 ({node_type})"),
                                    run_us.max((exec_ms * 1000.0).round() as u64),
                                    "execute".to_string(),
                                ));
                            } else {
                                stage_tuples.push((
                                    "查询执行 (Execution Time)".to_string(),
                                    (exec_ms * 1000.0).round() as u64,
                                    "execute".to_string(),
                                ));
                            }
                            let mut extra_row = BTreeMap::new();
                            extra_row.insert(
                                "EXPLAIN_ANALYZE".to_string(),
                                Value::String(format!(
                                    "Planning: {plan_ms:.3} ms | Execution: {exec_ms:.3} ms"
                                )),
                            );
                            explain_rows.push(extra_row);
                        }
                    }
                }
            }
        }
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            if let Ok((_, prof_rows)) =
                run_collect_rows(&backend, Some(&db_name), "SHOW PROFILE", Some(100), Some(5)).await
            {
                let mut parsed_stages = Vec::new();
                for r in prof_rows {
                    let status = get_ci(&r, "Status");
                    let dur_secs = get_ci(&r, "Duration").parse::<f64>().unwrap_or(0.0);
                    if !status.is_empty() && dur_secs >= 0.0 {
                        let us = (dur_secs * 1_000_000.0).round() as u64;
                        let cat = categorize_profile_stage(&status).to_string();
                        parsed_stages.push((status, us, cat));
                    }
                }
                if !parsed_stages.is_empty() {
                    engine_detail_used = true;
                    stage_tuples = parsed_stages;
                }
            }
            if let Ok((_, arows)) = run_collect_rows(
                &backend,
                Some(&db_name),
                &format!("EXPLAIN ANALYZE {clean_sql}"),
                Some(20),
                Some(15),
            )
            .await
            {
                for r in arows {
                    explain_rows.push(r);
                }
            }
        }
        _ => {}
    }

    if !engine_detail_used {
        let fetch_est_us = ((rows_returned as u64) * 3).min(exec_us / 4);
        let core_exec_us = exec_us.saturating_sub(fetch_est_us).max(1);
        stage_tuples = vec![
            ("连接与会话准备".to_string(), connect_us.max(1), "connect".to_string()),
            ("执行计划解析 (EXPLAIN)".to_string(), explain_us.max(1), "plan".to_string()),
            ("查询核心执行".to_string(), core_exec_us, "execute".to_string()),
            ("结果集拉取与组装".to_string(), fetch_est_us.max(1), "fetch".to_string()),
        ];
    }

    let (total_duration_us, stages) = finalize_profile_stages(stage_tuples);
    let hotspot = stages
        .iter()
        .max_by_key(|s| s.duration_us)
        .map(|s| format!("{} ({:.1}%)", s.stage, s.pct))
        .unwrap_or_else(|| "无".to_string());
    let summary = format!(
        "总耗时 {:.2} ms，返回 {} 行，最高耗时阶段：{}",
        total_duration_us as f64 / 1000.0,
        rows_returned,
        hotspot
    );

    Ok(SqlProfileResultDto {
        total_duration_us,
        rows_returned,
        stages,
        explain_rows,
        summary,
    })
}

// ============================================================================
// 17. Smart Index Advisor (`advise_sql_indexes`)
// ============================================================================

#[derive(Debug, Default)]
struct TablePredicateProfile {
    eq_cols: Vec<String>,
    join_cols: Vec<String>,
    range_cols: Vec<String>,
    group_cols: Vec<String>,
    order_cols: Vec<String>,
    non_sargable_notes: Vec<String>,
}

fn push_unique_ci(list: &mut Vec<String>, col: &str) {
    let trimmed = col.trim();
    if trimmed.is_empty() {
        return;
    }
    if !list.iter().any(|c| c.eq_ignore_ascii_case(trimmed)) {
        list.push(trimmed.to_string());
    }
}

fn extract_col_ref(expr: &Expr) -> Option<(Option<String>, String)> {
    match expr {
        Expr::Identifier(ident) => Some((None, ident.value.clone())),
        Expr::CompoundIdentifier(parts) if parts.len() >= 2 => {
            let col = parts.last()?.value.clone();
            let qual = parts[parts.len() - 2].value.clone();
            Some((Some(qual), col))
        }
        Expr::Nested(inner) => extract_col_ref(inner),
        _ => None,
    }
}

fn resolve_target_table(
    qualifier: Option<&str>,
    col_name: &str,
    aliases: &HashMap<String, String>,
    tables_order: &[String],
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) -> Option<String> {
    if let Some(q) = qualifier {
        if let Some(real) = aliases.get(&q.to_ascii_lowercase()) {
            return Some(real.clone());
        }
        if let Some(matched) = tables_order.iter().find(|t| t.eq_ignore_ascii_case(q)) {
            return Some(matched.clone());
        }
    }
    if tables_order.len() == 1 {
        return tables_order.first().cloned();
    }
    for tbl in tables_order {
        if let Some(cols) = columns_by_table
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(tbl))
            .map(|(_, v)| v)
        {
            if cols.iter().any(|c| c.name.eq_ignore_ascii_case(col_name)) {
                return Some(tbl.clone());
            }
        }
    }
    tables_order.first().cloned()
}

fn collect_table_factor_aliases(
    factor: &TableFactor,
    aliases: &mut HashMap<String, String>,
    tables_order: &mut Vec<String>,
    profiles: &mut BTreeMap<String, TablePredicateProfile>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) {
    match factor {
        TableFactor::Table { name, alias, .. } => {
            let raw_tbl = name
                .0
                .last()
                .map(|i| i.value.clone())
                .unwrap_or_default();
            if !raw_tbl.is_empty() {
                if !tables_order.iter().any(|t| t.eq_ignore_ascii_case(&raw_tbl)) {
                    tables_order.push(raw_tbl.clone());
                }
                aliases.insert(raw_tbl.to_ascii_lowercase(), raw_tbl.clone());
                if let Some(a) = alias {
                    aliases.insert(a.name.value.to_ascii_lowercase(), raw_tbl.clone());
                }
                profiles.entry(raw_tbl).or_default();
            }
        }
        TableFactor::Derived { subquery, .. } => {
            collect_query_predicates(subquery, aliases, tables_order, profiles, columns_by_table);
        }
        TableFactor::NestedJoin {
            table_with_joins, ..
        } => {
            collect_table_with_joins(
                table_with_joins,
                aliases,
                tables_order,
                profiles,
                columns_by_table,
            );
        }
        _ => {}
    }
}

fn collect_table_with_joins(
    twj: &TableWithJoins,
    aliases: &mut HashMap<String, String>,
    tables_order: &mut Vec<String>,
    profiles: &mut BTreeMap<String, TablePredicateProfile>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) {
    collect_table_factor_aliases(
        &twj.relation,
        aliases,
        tables_order,
        profiles,
        columns_by_table,
    );
    for join in &twj.joins {
        collect_table_factor_aliases(
            &join.relation,
            aliases,
            tables_order,
            profiles,
            columns_by_table,
        );
    }
    for join in &twj.joins {
        let constraint = match &join.join_operator {
            sqlparser::ast::JoinOperator::Inner(c)
            | sqlparser::ast::JoinOperator::LeftOuter(c)
            | sqlparser::ast::JoinOperator::RightOuter(c)
            | sqlparser::ast::JoinOperator::FullOuter(c)
            | sqlparser::ast::JoinOperator::LeftSemi(c)
            | sqlparser::ast::JoinOperator::RightSemi(c)
            | sqlparser::ast::JoinOperator::LeftAnti(c)
            | sqlparser::ast::JoinOperator::RightAnti(c) => Some(c),
            _ => None,
        };
        if let Some(JoinConstraint::On(expr)) = constraint {
            collect_expr_predicates(expr, true, aliases, tables_order, profiles, columns_by_table);
        } else if let Some(JoinConstraint::Using(cols)) = constraint {
            for ident in cols {
                for tbl in tables_order.iter() {
                    push_unique_ci(
                        &mut profiles.entry(tbl.clone()).or_default().join_cols,
                        &ident.value,
                    );
                }
            }
        }
    }
}

fn collect_expr_predicates(
    expr: &Expr,
    is_join_on: bool,
    aliases: &HashMap<String, String>,
    tables_order: &[String],
    profiles: &mut BTreeMap<String, TablePredicateProfile>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) {
    match expr {
        Expr::Nested(inner) => {
            collect_expr_predicates(
                inner,
                is_join_on,
                aliases,
                tables_order,
                profiles,
                columns_by_table,
            );
        }
        Expr::BinaryOp { left, op, right } => match op {
            BinaryOperator::And | BinaryOperator::Or => {
                collect_expr_predicates(
                    left,
                    is_join_on,
                    aliases,
                    tables_order,
                    profiles,
                    columns_by_table,
                );
                collect_expr_predicates(
                    right,
                    is_join_on,
                    aliases,
                    tables_order,
                    profiles,
                    columns_by_table,
                );
            }
            BinaryOperator::Eq => {
                let l_col = extract_col_ref(left);
                let r_col = extract_col_ref(right);
                if let Some((q, c)) = l_col {
                    if let Some(tbl) =
                        resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                    {
                        let p = profiles.entry(tbl).or_default();
                        if is_join_on || r_col.is_some() {
                            push_unique_ci(&mut p.join_cols, &c);
                        } else {
                            push_unique_ci(&mut p.eq_cols, &c);
                        }
                    }
                } else if let Expr::Function(f) = left.as_ref() {
                    if let Some(tbl) = tables_order.first() {
                        push_unique_ci(
                            &mut profiles.entry(tbl.clone()).or_default().non_sargable_notes,
                            &format!("检测到函数包裹条件 {}()，可能阻碍 B-Tree 索引命中", f.name),
                        );
                    }
                }
                if let Some((q, c)) = r_col {
                    if let Some(tbl) =
                        resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                    {
                        let p = profiles.entry(tbl).or_default();
                        if is_join_on {
                            push_unique_ci(&mut p.join_cols, &c);
                        } else {
                            push_unique_ci(&mut p.eq_cols, &c);
                        }
                    }
                }
            }
            BinaryOperator::Gt
            | BinaryOperator::GtEq
            | BinaryOperator::Lt
            | BinaryOperator::LtEq => {
                if let Some((q, c)) = extract_col_ref(left).or_else(|| extract_col_ref(right)) {
                    if let Some(tbl) =
                        resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                    {
                        push_unique_ci(&mut profiles.entry(tbl).or_default().range_cols, &c);
                    }
                }
            }
            _ => {}
        },
        Expr::InList {
            expr: inner,
            negated,
            ..
        } if !negated => {
            if let Some((q, c)) = extract_col_ref(inner) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    push_unique_ci(&mut profiles.entry(tbl).or_default().eq_cols, &c);
                }
            }
        }
        Expr::IsNull(inner) => {
            if let Some((q, c)) = extract_col_ref(inner) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    push_unique_ci(&mut profiles.entry(tbl).or_default().eq_cols, &c);
                }
            }
        }
        Expr::Between {
            expr: inner,
            negated,
            ..
        } if !negated => {
            if let Some((q, c)) = extract_col_ref(inner) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    push_unique_ci(&mut profiles.entry(tbl).or_default().range_cols, &c);
                }
            }
        }
        Expr::Like {
            expr: inner,
            pattern,
            negated,
            ..
        } if !negated => {
            if let Some((q, c)) = extract_col_ref(inner) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    let is_leading_wild = matches!(
                        pattern.as_ref(),
                        Expr::Value(SqlAstValue::SingleQuotedString(s)) if s.starts_with('%') || s.starts_with('_')
                    );
                    let p = profiles.entry(tbl).or_default();
                    if is_leading_wild {
                        push_unique_ci(
                            &mut p.non_sargable_notes,
                            &format!("列 {c} 使用了前导通配符 LIKE '%...'，普通 B-Tree 索引无法命中"),
                        );
                    } else {
                        push_unique_ci(&mut p.range_cols, &c);
                    }
                }
            }
        }
        _ => {}
    }
}

fn collect_select_predicates(
    select: &Select,
    aliases: &mut HashMap<String, String>,
    tables_order: &mut Vec<String>,
    profiles: &mut BTreeMap<String, TablePredicateProfile>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) {
    for twj in &select.from {
        collect_table_with_joins(twj, aliases, tables_order, profiles, columns_by_table);
    }
    if let Some(ref selection) = select.selection {
        collect_expr_predicates(selection, false, aliases, tables_order, profiles, columns_by_table);
    }
    if let GroupByExpr::Expressions(exprs, _) = &select.group_by {
        for gexpr in exprs {
            if let Some((q, c)) = extract_col_ref(gexpr) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    push_unique_ci(&mut profiles.entry(tbl).or_default().group_cols, &c);
                }
            }
        }
    }
}

fn collect_query_predicates(
    query: &Query,
    aliases: &mut HashMap<String, String>,
    tables_order: &mut Vec<String>,
    profiles: &mut BTreeMap<String, TablePredicateProfile>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) {
    if let Some(ref with_clause) = query.with {
        for cte in &with_clause.cte_tables {
            collect_query_predicates(
                &cte.query,
                aliases,
                tables_order,
                profiles,
                columns_by_table,
            );
        }
    }
    match query.body.as_ref() {
        SetExpr::Select(sel) => {
            collect_select_predicates(sel, aliases, tables_order, profiles, columns_by_table);
        }
        SetExpr::Query(inner) => {
            collect_query_predicates(inner, aliases, tables_order, profiles, columns_by_table);
        }
        SetExpr::SetOperation { left, right, .. } => {
            if let SetExpr::Select(sel) = left.as_ref() {
                collect_select_predicates(sel, aliases, tables_order, profiles, columns_by_table);
            }
            if let SetExpr::Select(sel) = right.as_ref() {
                collect_select_predicates(sel, aliases, tables_order, profiles, columns_by_table);
            }
        }
        _ => {}
    }
    if let Some(ref order_by) = query.order_by {
        for OrderByExpr { expr, .. } in &order_by.exprs {
            if let Some((q, c)) = extract_col_ref(expr) {
                if let Some(tbl) =
                    resolve_target_table(q.as_deref(), &c, aliases, tables_order, columns_by_table)
                {
                    push_unique_ci(&mut profiles.entry(tbl).or_default().order_cols, &c);
                }
            }
        }
    }
}

fn column_selectivity_rank(col_name: &str, col_meta: Option<&ColumnMeta>) -> u8 {
    let low = col_name.to_ascii_lowercase();
    if low == "id" || low.ends_with("_id") || low.contains("uuid") || low.contains("order_no") || low.contains("email") {
        return 3;
    }
    if let Some(meta) = col_meta {
        let dt = meta.data_type.to_ascii_lowercase();
        if dt.contains("bool") || dt.contains("tinyint(1)") || dt.contains("bit") {
            return 0;
        }
    }
    if matches!(low.as_str(), "deleted" | "is_deleted" | "enabled" | "active" | "flag" | "gender") {
        return 0;
    }
    if low.contains("status") || low.contains("type") || low.contains("state") {
        return 1;
    }
    2
}

fn is_prefix_covered_by(candidate: &[String], existing: &[String]) -> bool {
    if candidate.is_empty() || existing.len() < candidate.len() {
        return false;
    }
    candidate
        .iter()
        .zip(existing.iter())
        .all(|(a, b)| a.eq_ignore_ascii_case(b))
}

fn build_drop_index_ddl(
    db_name: &str,
    table_name: &str,
    index_name: &str,
    engine: &DbEngineType,
) -> String {
    let q_idx = quote_ident(index_name, engine);
    let q_tbl = quote_table(db_name, table_name, engine);
    match engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => format!("ALTER TABLE {q_tbl} DROP INDEX {q_idx};"),
        DbEngineType::SqlServer => format!("DROP INDEX {q_idx} ON {q_tbl};"),
        _ => format!("DROP INDEX IF EXISTS {q_idx};"),
    }
}

/// Pure analytical core of the Smart Index Advisor: parses SQL predicates (`WHERE`, `JOIN ON`,
/// `GROUP BY`, `ORDER BY`), ranks leftmost-prefix composite indexes (equality columns first,
/// range/sort columns next), detects redundant prefix indexes, and emits 1..=3 star DDL advice.
pub fn compute_index_advice(
    sql: &str,
    engine: &DbEngineType,
    db_name: &str,
    existing_indexes: &BTreeMap<String, Vec<IndexMeta>>,
    columns_by_table: &BTreeMap<String, Vec<ColumnMeta>>,
) -> IndexAdviceResultDto {
    let dialect = dialect_for_engine(engine);
    let mut aliases: HashMap<String, String> = HashMap::new();
    let mut tables_order: Vec<String> = Vec::new();
    let mut profiles: BTreeMap<String, TablePredicateProfile> = BTreeMap::new();

    if let Ok(stmts) = Parser::parse_sql(dialect.as_ref(), sql) {
        for stmt in &stmts {
            match stmt {
                Statement::Query(q) => {
                    collect_query_predicates(
                        q,
                        &mut aliases,
                        &mut tables_order,
                        &mut profiles,
                        columns_by_table,
                    );
                }
                Statement::Update {
                    table, selection, ..
                } => {
                    collect_table_with_joins(
                        table,
                        &mut aliases,
                        &mut tables_order,
                        &mut profiles,
                        columns_by_table,
                    );
                    if let Some(sel) = selection {
                        collect_expr_predicates(
                            sel,
                            false,
                            &aliases,
                            &tables_order,
                            &mut profiles,
                            columns_by_table,
                        );
                    }
                }
                Statement::Delete(del) => {
                    let from_tables = match &del.from {
                        sqlparser::ast::FromTable::WithFromKeyword(t)
                        | sqlparser::ast::FromTable::WithoutKeyword(t) => t,
                    };
                    for twj in from_tables {
                        collect_table_with_joins(
                            twj,
                            &mut aliases,
                            &mut tables_order,
                            &mut profiles,
                            columns_by_table,
                        );
                    }
                    if let Some(ref sel) = del.selection {
                        collect_expr_predicates(
                            sel,
                            false,
                            &aliases,
                            &tables_order,
                            &mut profiles,
                            columns_by_table,
                        );
                    }
                }
                _ => {}
            }
        }
    }

    let mut items: Vec<IndexAdviceItemDto> = Vec::new();
    let analyzed_tables = tables_order.clone();

    for tbl in &analyzed_tables {
        let tbl_indexes: Vec<&IndexMeta> = existing_indexes
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(tbl))
            .map(|(_, v)| v.iter().collect())
            .unwrap_or_default();
        let tbl_cols: &[ColumnMeta] = columns_by_table
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(tbl))
            .map(|(_, v)| v.as_slice())
            .unwrap_or(&[]);

        let pk_cols: Vec<String> = tbl_cols
            .iter()
            .filter(|c| c.is_primary_key)
            .map(|c| c.name.clone())
            .collect();

        // 1. Candidate composite index construction (Equality + Join first, Range/Group/Order next)
        if let Some(prof) = profiles.get(tbl) {
            let mut eq_ranked: Vec<String> = Vec::new();
            for c in prof.eq_cols.iter().chain(prof.join_cols.iter()) {
                push_unique_ci(&mut eq_ranked, c);
            }
            eq_ranked.sort_by(|a, b| {
                let ma = tbl_cols.iter().find(|c| c.name.eq_ignore_ascii_case(a));
                let mb = tbl_cols.iter().find(|c| c.name.eq_ignore_ascii_case(b));
                column_selectivity_rank(b, mb).cmp(&column_selectivity_rank(a, ma))
            });

            let mut candidate: Vec<String> = Vec::new();
            for c in &eq_ranked {
                if candidate.len() < 4 {
                    push_unique_ci(&mut candidate, c);
                }
            }
            // Append GROUP BY / ORDER BY / RANGE columns respecting leftmost-prefix rule
            for c in prof
                .group_cols
                .iter()
                .chain(prof.order_cols.iter())
                .chain(prof.range_cols.iter())
            {
                if candidate.len() < 4 {
                    push_unique_ci(&mut candidate, c);
                }
            }

            if !candidate.is_empty() {
                let already_covered = (!pk_cols.is_empty() && is_prefix_covered_by(&candidate, &pk_cols))
                    || tbl_indexes
                        .iter()
                        .any(|idx| is_prefix_covered_by(&candidate, &idx.columns));

                if !already_covered {
                    let has_eq = !prof.eq_cols.is_empty();
                    let has_join = !prof.join_cols.is_empty();
                    let has_range = !prof.range_cols.is_empty();
                    let has_sort = !prof.order_cols.is_empty() || !prof.group_cols.is_empty();

                    let (stars, est_pct) = if (has_eq && (has_join || has_range || has_sort))
                        || (has_join && candidate.len() >= 2)
                    {
                        (3u8, 85u8)
                    } else if has_eq || has_join || (has_range && has_sort) {
                        (2u8, 60u8)
                    } else {
                        (1u8, 30u8)
                    };

                    let safe_suffix: String = candidate
                        .iter()
                        .map(|c| {
                            c.chars()
                                .filter(|ch| ch.is_ascii_alphanumeric() || *ch == '_')
                                .collect::<String>()
                                .to_ascii_lowercase()
                        })
                        .collect::<Vec<_>>()
                        .join("_");
                    let idx_name = format!(
                        "idx_{}_{}",
                        tbl.to_ascii_lowercase(),
                        safe_suffix
                    )
                    .chars()
                    .take(60)
                    .collect::<String>();
                    let quoted_cols = candidate
                        .iter()
                        .map(|c| quote_ident(c, engine))
                        .collect::<Vec<_>>()
                        .join(", ");
                    let ddl = format!(
                        "CREATE INDEX {} ON {} ({});",
                        quote_ident(&idx_name, engine),
                        quote_table(db_name, tbl, engine),
                        quoted_cols
                    );

                    let mut reason_parts = Vec::new();
                    if !eq_ranked.is_empty() {
                        reason_parts.push(format!(
                            "按最左前缀原则将等值/关联列 [{}] 置前以提高过滤选择性",
                            eq_ranked.join(", ")
                        ));
                    }
                    if has_sort {
                        reason_parts.push("尾部纳入排序/分组列以减少额外 Filesort 临时排序".to_string());
                    }
                    if has_range {
                        reason_parts.push("将范围条件列置于等值列之后，保证组合索引充分命中".to_string());
                    }
                    for note in &prof.non_sargable_notes {
                        reason_parts.push(note.clone());
                    }

                    items.push(IndexAdviceItemDto {
                        table_name: tbl.clone(),
                        columns: candidate,
                        stars,
                        ddl,
                        reason: reason_parts.join("；"),
                        estimated_reduction_pct: est_pct,
                        kind: "create".to_string(),
                    });
                }
            }
        }

        // 2. Redundant prefix index detection on existing non-unique indexes
        let mut reported_redundant: HashSet<String> = HashSet::new();
        for idx_a in &tbl_indexes {
            if idx_a.unique
                || idx_a.name.eq_ignore_ascii_case("PRIMARY")
                || idx_a.columns.is_empty()
            {
                continue;
            }
            for idx_b in &tbl_indexes {
                if idx_a.name == idx_b.name || idx_b.columns.len() < idx_a.columns.len() {
                    continue;
                }
                let is_strict_prefix = idx_b.columns.len() > idx_a.columns.len()
                    && is_prefix_covered_by(&idx_a.columns, &idx_b.columns);
                let is_duplicate = idx_b.columns.len() == idx_a.columns.len()
                    && is_prefix_covered_by(&idx_a.columns, &idx_b.columns)
                    && (idx_b.unique || idx_a.name > idx_b.name);
                if (is_strict_prefix || is_duplicate)
                    && reported_redundant.insert(idx_a.name.to_ascii_lowercase())
                {
                    let stars = if is_duplicate { 3 } else { 2 };
                    items.push(IndexAdviceItemDto {
                        table_name: tbl.clone(),
                        columns: idx_a.columns.clone(),
                        stars,
                        ddl: build_drop_index_ddl(db_name, tbl, &idx_a.name, engine),
                        reason: format!(
                            "现有索引 {} ({}) 已被更宽索引 {} ({}) 的最左前缀完全覆盖，建议评估清理以降低写入放大与空间占用",
                            idx_a.name,
                            idx_a.columns.join(", "),
                            idx_b.name,
                            idx_b.columns.join(", ")
                        ),
                        estimated_reduction_pct: if is_duplicate { 20 } else { 15 },
                        kind: "redundant".to_string(),
                    });
                    break;
                }
            }
        }
    }

    items.sort_by(|a, b| {
        b.stars
            .cmp(&a.stars)
            .then_with(|| a.kind.cmp(&b.kind))
            .then_with(|| a.table_name.cmp(&b.table_name))
    });

    let create_cnt = items.iter().filter(|i| i.kind == "create").count();
    let redundant_cnt = items.iter().filter(|i| i.kind == "redundant").count();
    let summary = if analyzed_tables.is_empty() {
        "未在 SQL 中解析到目标数据表，请提供包含 FROM / WHERE / JOIN 的查询语句".to_string()
    } else if items.is_empty() {
        format!(
            "已分析 {} 张表（{}），现有主键与索引已覆盖主要过滤条件，暂无新增或冗余索引告警",
            analyzed_tables.len(),
            analyzed_tables.join(", ")
        )
    } else {
        format!(
            "已分析 {} 张表，生成 {} 条新建组合索引建议与 {} 条冗余前缀索引清理提示",
            analyzed_tables.len(),
            create_cnt,
            redundant_cnt
        )
    };

    IndexAdviceResultDto {
        items,
        analyzed_tables,
        summary,
    }
}

pub async fn advise_sql_indexes(
    state: &AppState,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<IndexAdviceResultDto, String> {
    let trimmed = sql.trim();
    if trimmed.is_empty() {
        return Err("请提供待分析的 SQL 语句".to_string());
    }
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    // First pass to discover referenced table names
    let prelim = compute_index_advice(
        trimmed,
        &profile.db_type,
        &db_name,
        &BTreeMap::new(),
        &BTreeMap::new(),
    );

    let mut existing_indexes: BTreeMap<String, Vec<IndexMeta>> = BTreeMap::new();
    let mut columns_by_table: BTreeMap<String, Vec<ColumnMeta>> = BTreeMap::new();

    for tbl in prelim.analyzed_tables.iter().take(12) {
        if let Ok(idxs) = backend.list_indexes(&db_name, tbl).await {
            existing_indexes.insert(tbl.clone(), idxs);
        }
        if let Ok(cols) = backend.list_columns(&db_name, tbl).await {
            columns_by_table.insert(tbl.clone(), cols);
        }
    }

    Ok(compute_index_advice(
        trimmed,
        &profile.db_type,
        &db_name,
        &existing_indexes,
        &columns_by_table,
    ))
}

// ============================================================================
// 18. OLAP Cluster Inspector (`inspect_olap_cluster_metadata`)
// ============================================================================

pub async fn inspect_olap_cluster_metadata(
    state: &AppState,
    profile_id: String,
    db_name: Option<String>,
) -> Result<OlapClusterSnapshotDto, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let clean_db = db_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let mut engine = profile.db_type.as_pacer_db_type().to_string();
    let mut nodes: Vec<BTreeMap<String, Value>> = Vec::new();
    let mut partitions_or_parts: Vec<BTreeMap<String, Value>> = Vec::new();
    let mut background_jobs: Vec<BTreeMap<String, Value>> = Vec::new();

    match profile.db_type {
        DbEngineType::ClickHouse => {
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                clean_db,
                "SELECT cluster, shard_num, replica_num, host_name, host_address, port, is_local, errors_count \
                 FROM system.clusters ORDER BY cluster, shard_num, replica_num LIMIT 200",
                Some(200),
                Some(12),
            )
            .await
            {
                nodes = rows;
            }
            let parts_sql = match clean_db {
                Some(db) => format!(
                    "SELECT database, table, partition, count() AS parts, sum(rows) AS total_rows, sum(bytes_on_disk) AS bytes_on_disk \
                     FROM system.parts WHERE active = 1 AND database = '{}' \
                     GROUP BY database, table, partition ORDER BY bytes_on_disk DESC LIMIT 200",
                    db.replace('\'', "''")
                ),
                None => "SELECT database, table, partition, count() AS parts, sum(rows) AS total_rows, sum(bytes_on_disk) AS bytes_on_disk \
                         FROM system.parts WHERE active = 1 \
                         GROUP BY database, table, partition ORDER BY bytes_on_disk DESC LIMIT 200"
                    .to_string(),
            };
            if let Ok((_, rows)) =
                run_collect_rows(&backend, clean_db, &parts_sql, Some(200), Some(15)).await
            {
                partitions_or_parts = rows;
            }
            if let Ok((_, rows)) = run_collect_rows(
                &backend,
                clean_db,
                "SELECT database, table, elapsed, round(progress * 100, 2) AS progress_pct, num_parts, result_part_name, total_size_bytes_compressed \
                 FROM system.merges ORDER BY elapsed DESC LIMIT 100",
                Some(100),
                Some(10),
            )
            .await
            {
                background_jobs = rows;
            }
            let summary = format!(
                "ClickHouse 集群巡检完成：{} 个集群节点、{} 个活跃分区聚合统计、{} 个后台 Merge 任务",
                nodes.len(),
                partitions_or_parts.len(),
                background_jobs.len()
            );
            return Ok(OlapClusterSnapshotDto {
                engine,
                nodes,
                partitions_or_parts,
                background_jobs,
                summary,
            });
        }
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            let version_text = run_collect_rows(&backend, clean_db, "SELECT VERSION() AS v", Some(1), Some(5))
                .await
                .ok()
                .and_then(|(_, r)| r.first().map(|m| get_ci(m, "v")))
                .unwrap_or_default()
                .to_ascii_lowercase();
            let name_low = profile.name.to_ascii_lowercase();
            let is_starrocks = version_text.contains("starrocks") || name_low.contains("starrocks");
            let is_doris = version_text.contains("doris") || name_low.contains("doris");

            if is_starrocks || is_doris {
                engine = if is_starrocks { "starrocks" } else { "doris" }.to_string();
                if let Ok((_, fe_rows)) =
                    run_collect_rows(&backend, clean_db, "SHOW FRONTENDS", Some(100), Some(10)).await
                {
                    for mut r in fe_rows {
                        r.insert("role".to_string(), json!("FE"));
                        nodes.push(r);
                    }
                }
                if let Ok((_, be_rows)) =
                    run_collect_rows(&backend, clean_db, "SHOW BACKENDS", Some(200), Some(10)).await
                {
                    for mut r in be_rows {
                        r.insert("role".to_string(), json!("BE"));
                        nodes.push(r);
                    }
                }
                if let Ok((_, proc_rows)) =
                    run_collect_rows(&backend, clean_db, "SHOW PROC '/dbs'", Some(200), Some(10)).await
                {
                    partitions_or_parts = proc_rows;
                }
                if let Ok((_, load_rows)) =
                    run_collect_rows(&backend, clean_db, "SHOW LOAD LIMIT 50", Some(50), Some(8)).await
                {
                    background_jobs = load_rows;
                }
                let summary = format!(
                    "{} 集群巡检完成：{} 个 FE/BE 节点、{} 条库/分区元数据、{} 个后台导入/变更作业",
                    if is_starrocks { "StarRocks" } else { "Apache Doris" },
                    nodes.len(),
                    partitions_or_parts.len(),
                    background_jobs.len()
                );
                return Ok(OlapClusterSnapshotDto {
                    engine,
                    nodes,
                    partitions_or_parts,
                    background_jobs,
                    summary,
                });
            }

            if matches!(profile.db_type, DbEngineType::TiDb) || version_text.contains("tidb") {
                engine = "tidb".to_string();
                if let Ok((_, rows)) = run_collect_rows(
                    &backend,
                    clean_db,
                    "SELECT TYPE, INSTANCE, STATUS_ADDRESS, VERSION, START_TIME FROM INFORMATION_SCHEMA.CLUSTER_INFO LIMIT 100",
                    Some(100),
                    Some(10),
                )
                .await
                {
                    nodes = rows;
                }
                if let Ok((_, rows)) = run_collect_rows(
                    &backend,
                    clean_db,
                    "SELECT DB_NAME, TABLE_NAME, COUNT(*) AS region_count FROM INFORMATION_SCHEMA.TIKV_REGION_STATUS GROUP BY DB_NAME, TABLE_NAME LIMIT 100",
                    Some(100),
                    Some(10),
                )
                .await
                {
                    partitions_or_parts = rows;
                }
                if let Ok((_, rows)) =
                    run_collect_rows(&backend, clean_db, "ADMIN SHOW DDL JOBS 30", Some(30), Some(10)).await
                {
                    background_jobs = rows;
                }
                let summary = format!(
                    "TiDB 分布式集群巡检完成：{} 个节点、{} 条 Region 分布统计、{} 条近期 DDL 作业",
                    nodes.len(),
                    partitions_or_parts.len(),
                    background_jobs.len()
                );
                return Ok(OlapClusterSnapshotDto {
                    engine,
                    nodes,
                    partitions_or_parts,
                    background_jobs,
                    summary,
                });
            }
        }
        _ => {}
    }

    // Graceful fallback for non-OLAP engines: return node summary + table storage overview
    let mut node_row = BTreeMap::new();
    node_row.insert("name".to_string(), json!(profile.name));
    node_row.insert("engine".to_string(), json!(engine));
    node_row.insert(
        "host".to_string(),
        json!(profile.fingerprint.host.clone().unwrap_or_else(|| "local".to_string())),
    );
    if let Some(p) = profile.fingerprint.port {
        node_row.insert("port".to_string(), json!(p));
    }
    node_row.insert("role".to_string(), json!("PRIMARY"));
    nodes.push(node_row);

    let target_db = clean_db
        .map(ToString::to_string)
        .or_else(|| profile.fingerprint.database.clone())
        .unwrap_or_else(|| "main".to_string());
    if let Ok(tables) = backend.list_tables(&target_db).await {
        for tbl in tables.into_iter().take(100) {
            let mut row = BTreeMap::new();
            row.insert("database".to_string(), json!(target_db));
            row.insert("table".to_string(), json!(tbl.name));
            row.insert(
                "tableType".to_string(),
                json!(tbl.table_type.unwrap_or_else(|| "TABLE".to_string())),
            );
            row.insert("estimatedRows".to_string(), json!(tbl.estimated_rows));
            row.insert("dataSizeKb".to_string(), json!(tbl.data_size_kb));
            partitions_or_parts.push(row);
        }
    }

    let summary = format!(
        "当前数据源为 {engine} 引擎（非专用分布式 OLAP 集群），已返回基础实例节点与 {} 张表存储概览",
        partitions_or_parts.len()
    );
    Ok(OlapClusterSnapshotDto {
        engine,
        nodes,
        partitions_or_parts,
        background_jobs,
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

    #[test]
    fn test_gzip_roundtrip_and_compression_ratio() {
        let mut sql = String::new();
        for i in 1..=200 {
            sql.push_str(&format!(
                "INSERT INTO `orders` (`id`, `order_no`, `status`, `amount`) VALUES ({i}, 'ORD-2026-{i:06}', 'PAID', 199.50);\n"
            ));
        }
        let gz = gzip_compress(sql.as_bytes());
        assert_eq!(&gz[..3], &[0x1f, 0x8b, 0x08]);
        assert!(
            gz.len() < sql.len() / 2,
            "expected >2x compression on SQL dump, got {} vs {}",
            gz.len(),
            sql.len()
        );
        let restored = gzip_decompress(&gz).expect("decompress own gzip");
        assert_eq!(restored, sql.as_bytes());

        // Real standard RFC 1952 gzip vector for "hello world\n" (dynamic/fixed external encoder)
        let std_gz: [u8; 32] = [
            0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03, 0xcb, 0x48, 0xcd, 0xc9,
            0xc9, 0x57, 0x28, 0xcf, 0x2f, 0xca, 0x49, 0xe1, 0x02, 0x00, 0x2d, 0x3b, 0x08, 0xaf,
            0x0c, 0x00, 0x00, 0x00,
        ];
        assert_eq!(gzip_decompress(&std_gz).unwrap(), b"hello world\n");
    }

    #[test]
    fn test_topological_sort_tables_fk_ordering_and_cycle_detection() {
        let tables = vec![
            "order_items".to_string(),
            "orders".to_string(),
            "users".to_string(),
            "products".to_string(),
        ];
        let mut deps = BTreeMap::new();
        deps.insert("orders".to_string(), vec!["users".to_string()]);
        deps.insert(
            "order_items".to_string(),
            vec!["orders".to_string(), "products".to_string()],
        );
        let (ordered, cyclic) = topological_sort_tables(&tables, &deps);
        assert!(cyclic.is_empty());
        let pos = |name: &str| ordered.iter().position(|x| x == name).unwrap();
        assert!(pos("users") < pos("orders"));
        assert!(pos("orders") < pos("order_items"));
        assert!(pos("products") < pos("order_items"));

        // Cycle detection
        let mut cyc_deps = BTreeMap::new();
        cyc_deps.insert("a".to_string(), vec!["b".to_string()]);
        cyc_deps.insert("b".to_string(), vec!["a".to_string()]);
        let (_, cyc) = topological_sort_tables(&["a".to_string(), "b".to_string()], &cyc_deps);
        assert_eq!(cyc.len(), 2);
    }

    #[test]
    fn test_cn_id_card_checksum_and_regex_generator() {
        let id = generate_valid_cn_id_card_with_seed(123456789);
        assert_eq!(id.len(), 18);
        const W: [u32; 17] = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
        const CHECK: [char; 11] = ['1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'];
        let sum: u32 = id.as_bytes()[..17]
            .iter()
            .zip(W.iter())
            .map(|(&b, &w)| u32::from(b - b'0') * w)
            .sum();
        assert_eq!(id.chars().last().unwrap(), CHECK[(sum % 11) as usize]);

        let mut rng = FastRng(42);
        let code = generate_simple_regex("ORD-[0-9]{4}-[A-Z]{2}", &mut rng);
        assert!(code.starts_with("ORD-"));
        assert_eq!(code.len(), 11);
    }

    #[test]
    fn test_git_porcelain_parser_and_offline_ai_assistant() {
        let sample = "## main...origin/main [ahead 2, behind 1]\n M scripts/01.sql\nA  scripts/new.sql\n?? scratch.sql\n";
        let status = parse_git_porcelain_status(sample);
        assert!(status.is_git_repo);
        assert_eq!(status.branch, "main");
        assert_eq!(status.ahead, 2);
        assert_eq!(status.behind, 1);
        assert_eq!(status.files.len(), 3);
        assert_eq!(status.files[0].status, "M");
        assert!(!status.files[0].staged);
        assert!(status.files[1].staged);
        assert_eq!(status.files[2].status, "?");

        let ddl = "CREATE TABLE orders (\n  id BIGINT PRIMARY KEY,\n  status VARCHAR(32),\n  amount DECIMAL(10,2)\n);";
        let res = offline_ai_sql_assist(&AiSqlAssistRequest {
            mode: "text_to_sql".to_string(),
            prompt: "按状态统计订单数量和总额".to_string(),
            dialect: "mysql".to_string(),
            schema_ddl_context: ddl.to_string(),
            current_sql: None,
            error_message: None,
            endpoint_url: None,
            api_key: None,
            model: None,
        });
        assert!(res.used_offline_heuristic);
        assert!(res.sql.contains("GROUP BY status"));
        assert!(res.sql.contains("SUM(amount)"));

        let opt = offline_ai_sql_assist(&AiSqlAssistRequest {
            mode: "optimize".to_string(),
            prompt: "优化查询".to_string(),
            dialect: "mysql".to_string(),
            schema_ddl_context: ddl.to_string(),
            current_sql: Some("SELECT * FROM orders WHERE status LIKE '%PAID'".to_string()),
            error_message: None,
            endpoint_url: None,
            api_key: None,
            model: None,
        });
        assert!(opt.suggestions.iter().any(|s| s.contains("SELECT *")));
        assert!(opt.suggestions.iter().any(|s| s.contains("LIKE")));
    }

    #[tokio::test]
    async fn test_end_to_end_studio_power_on_demo_sqlite() {
        let dir = std::env::temp_dir().join(format!("pacer_power_test_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // 1. Find in database
        let found = find_in_database(
            &state,
            FindInDatabaseRequest {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                keyword: "VIP".to_string(),
                match_mode: "contains".to_string(),
                tables: None,
                max_matches_per_table: Some(10),
                max_total_matches: Some(50),
            },
        )
        .await
        .unwrap();
        assert!(found.scanned_tables >= 2);
        assert!(!found.matches.is_empty());
        assert!(found.matches[0].primary_key_where.is_some());

        // 2. Whole DB schema diff (self vs self -> all identical)
        let diff = whole_db_schema_diff(
            &state,
            WholeDbSchemaDiffRequest {
                source_profile_id: demo.id.clone(),
                source_db: "main".to_string(),
                target_profile_id: demo.id.clone(),
                target_db: "main".to_string(),
                tables: None,
                include_indexes: Some(true),
                include_foreign_keys: Some(true),
            },
        )
        .await
        .unwrap();
        assert_eq!(diff.different_count, 0);
        assert!(diff.identical_count >= 2);

        // 3. Streaming data diff (self vs self)
        let ddiff = streaming_data_diff(
            &state,
            StreamingDataDiffRequest {
                source_profile_id: demo.id.clone(),
                source_db: "main".to_string(),
                source_table: "customers".to_string(),
                target_profile_id: demo.id.clone(),
                target_db: "main".to_string(),
                target_table: "customers".to_string(),
                key_columns: None,
                chunk_size: Some(100),
                max_rows: Some(1_000),
            },
        )
        .await
        .unwrap();
        assert_eq!(ddiff.insert_count, 0);
        assert_eq!(ddiff.update_count, 0);
        assert_eq!(ddiff.delete_count, 0);
        assert!(ddiff.identical_count > 0);

        // 4. Mock data preview
        let mock = mock_data_insert(
            &state,
            MockDataInsertRequest {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                table_name: "customers".to_string(),
                row_count: 5,
                batch_size: Some(5),
                rules: vec![
                    MockDataColumnRuleDto {
                        column_name: "full_name".to_string(),
                        generator: "chinese_name".to_string(),
                        min: None,
                        max: None,
                        options: None,
                        pattern: None,
                        null_rate: Some(0.0),
                        fk_table: None,
                        fk_column: None,
                    },
                    MockDataColumnRuleDto {
                        column_name: "email".to_string(),
                        generator: "email".to_string(),
                        min: None,
                        max: None,
                        options: None,
                        pattern: None,
                        null_rate: Some(0.0),
                        fk_table: None,
                        fk_column: None,
                    },
                ],
                preview_only: Some(true),
            },
        )
        .await
        .unwrap();
        assert_eq!(mock.preview_rows.len(), 5);
        assert!(!mock.sample_sql.is_empty());

        // 5. Extra objects & server monitor & automation CRUD
        let extra = list_db_objects_extra(&state, demo.id.clone(), "main".to_string())
            .await
            .unwrap();
        assert!(!extra.table_stats.is_empty());

        let mon = server_monitor_snapshot(&state, demo.id.clone()).await.unwrap();
        assert_eq!(mon.engine_key, "sqlite");

        let saved_tasks = automation_save_task(
            &state,
            AutomationTaskDto {
                id: "task-demo-1".to_string(),
                name: "Inspect Demo".to_string(),
                kind: "sql_script".to_string(),
                profile_id: demo.id.clone(),
                db_name: Some("main".to_string()),
                enabled: true,
                schedule_cron: "0 2 * * *".to_string(),
                config_json: r#"{"sql":"SELECT COUNT(*) AS c FROM customers"}"#.to_string(),
                last_run_at: None,
                last_status: None,
                last_message: None,
                webhook_url: None,
                webhook_kind: None,
                notify_on: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(saved_tasks.len(), 1);
        let run_log = automation_run_task(&state, "task-demo-1".to_string())
            .await
            .unwrap();
        assert!(run_log.success);

        // 6. Enhanced gzip SQL dump + restore + large file slice + DuckDB local CSV & Parquet query via pacer-io
        let dump_path = dir.join("exports").join("demo_backup.sql.gz");
        state.approve_dialog_path("saveFile", &dump_path).unwrap();
        let dump_res = enhanced_sql_dump(
            &state,
            EnhancedSqlDumpRequest {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                output_path: dump_path.to_string_lossy().into_owned(),
                tables: Some(vec!["order_items".to_string()]),
                mode: "both".to_string(),
                batch_insert_size: Some(50),
                gzip: Some(true),
                include_drop_table: Some(true),
                include_routines: Some(false),
            },
        )
        .await
        .unwrap();
        assert!(dump_res.compressed);
        assert!(dump_res.row_count > 0);

        // Restore the .sql.gz dump back into demo SQLite cleanly
        state.approve_dialog_path("openTextFile", &dump_path).unwrap();
        let restore_res = enhanced_sql_restore(
            &state,
            EnhancedSqlRestoreRequest {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                file_path: dump_path.to_string_lossy().into_owned(),
                continue_on_error: Some(false),
                use_transaction: Some(true),
            },
        )
        .await
        .unwrap();
        assert_eq!(
            restore_res.failed_statements, 0,
            "restore errors: {:?}",
            restore_res.errors
        );
        assert!(restore_res.executed_statements >= 2);

        let csv_file = dir.join("exports").join("sample_utf8.csv");
        std::fs::write(&csv_file, "id,姓名,城市\n1,张三,北京\n2,李四,上海\n").unwrap();
        state.approve_dialog_path("openTextFile", &csv_file).unwrap();
        let slice = read_large_file_slice(&state, csv_file.to_string_lossy().into_owned(), 0, Some(4096))
            .await
            .unwrap();
        assert!(slice.eof);
        assert!(slice.content.contains("张三"));

        let duck_res = duckdb_query_local_file(
            &state,
            csv_file.to_string_lossy().into_owned(),
            "SELECT 城市, COUNT(*) AS cnt FROM data GROUP BY 城市 ORDER BY 城市".to_string(),
            Some(50),
        )
        .await
        .unwrap();
        assert_eq!(duck_res.rows.len(), 2);

        // Write a real Parquet file via pacer-io and query it with duckdb_query_local_file
        let pq_file = dir.join("exports").join("metrics.parquet");
        let mut pw = StreamingExportWriter::create(&pq_file, IoFormat::Parquet, None, false).unwrap();
        pw.write_header(&["dept".to_string(), "revenue".to_string()]).unwrap();
        pw.write_row(vec![json!("Core"), json!(500)]).unwrap();
        pw.write_row(vec![json!("Core"), json!(300)]).unwrap();
        pw.write_row(vec![json!("Edge"), json!(200)]).unwrap();
        pw.finish().unwrap();
        state.approve_dialog_path("openTextFile", &pq_file).unwrap();
        let pq_res = duckdb_query_local_file(
            &state,
            pq_file.to_string_lossy().into_owned(),
            "SELECT dept, SUM(revenue) AS total_rev FROM metrics GROUP BY dept ORDER BY total_rev DESC".to_string(),
            Some(50),
        )
        .await
        .unwrap();
        assert_eq!(pq_res.rows.len(), 2);
        assert_eq!(pq_res.rows[0]["dept"], json!("Core"));
        assert_eq!(pq_res.rows[0]["total_rev"], json!(800));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_cron_5_field_matching_wildcards_steps_ranges_lists_and_dow() {
        use chrono::TimeZone;
        // 2026-06-15 14:30:00 (Monday -> dow = 1)
        let dt = Local
            .with_ymd_and_hms(2026, 6, 15, 14, 30, 0)
            .single()
            .expect("valid local datetime");

        assert!(matches_cron_5_field("* * * * *", &dt));
        assert!(matches_cron_5_field("30 14 15 6 1", &dt));
        assert!(matches_cron_5_field("*/15 8-18 * * 1-5", &dt));
        assert!(matches_cron_5_field("0,15,30,45 10,14 * JUN MON", &dt));
        assert!(!matches_cron_5_field("*/20 * * * *", &dt)); // 30 % 20 != 0
        assert!(!matches_cron_5_field("30 14 * * 2-5", &dt)); // Monday is 1
        assert!(!matches_cron_5_field("0 2 * * *", &dt));
        assert!(!matches_cron_5_field("invalid cron", &dt));

        // 2026-06-14 00:00:00 (Sunday -> dow = 0, matches both 0 and 7)
        let sun = Local
            .with_ymd_and_hms(2026, 6, 14, 0, 0, 0)
            .single()
            .expect("valid sunday datetime");
        assert!(matches_cron_5_field("0 0 * * 0", &sun));
        assert!(matches_cron_5_field("0 0 * * 7", &sun));
        assert!(matches_cron_5_field("0 0 * * 6-7", &sun));
    }

    #[tokio::test]
    async fn test_automation_logs_persistence_cap_200_and_tick_minute_dedup() {
        let dir = std::env::temp_dir().join(format!("pacer_auto_logs_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Pre-populate 205 logs via append helper to verify strict cap at 200
        for i in 0..205u64 {
            append_automation_log_to_disk(
                &dir,
                &AutomationRunLogDto {
                    task_id: if i % 2 == 0 { "t-even" } else { "t-odd" }.to_string(),
                    started_at: format!("2026-06-01 00:{:02}:00", i % 60),
                    duration_ms: i,
                    success: true,
                    summary: format!("run #{i}"),
                    output_path: None,
                },
            )
            .unwrap();
        }
        let all_logs = automation_list_logs(&state, None).await.unwrap();
        assert_eq!(all_logs.len(), MAX_AUTOMATION_LOGS);
        assert_eq!(all_logs[0].summary, "run #204"); // newest first
        let even_logs = automation_list_logs(&state, Some("t-even".to_string()))
            .await
            .unwrap();
        assert!(even_logs.iter().all(|l| l.task_id == "t-even"));

        // Save an always-matching cron task (`* * * * *`) and verify tick runs once per minute
        automation_save_task(
            &state,
            AutomationTaskDto {
                id: "tick-task-1".to_string(),
                name: "Every Minute Check".to_string(),
                kind: "sql_script".to_string(),
                profile_id: demo.id.clone(),
                db_name: Some("main".to_string()),
                enabled: true,
                schedule_cron: "* * * * *".to_string(),
                config_json: r#"{"sql":"SELECT 1"}"#.to_string(),
                last_run_at: None,
                last_status: None,
                last_message: None,
                webhook_url: None,
                webhook_kind: None,
                notify_on: Some("never".to_string()),
            },
        )
        .await
        .unwrap();

        let ran1 = automation_tick_due_tasks(&state).await;
        assert_eq!(ran1, 1);
        let ran2 = automation_tick_due_tasks(&state).await;
        assert_eq!(ran2, 0, "second tick within same minute must be deduplicated");

        let tick_logs = automation_list_logs(&state, Some("tick-task-1".to_string()))
            .await
            .unwrap();
        assert_eq!(tick_logs.len(), 1);
        assert!(tick_logs[0].success);

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_webhook_ssrf_validation_and_payload_formats() {
        assert!(validate_webhook_url("https://open.feishu.cn/open-apis/bot/v2/hook/abc").is_ok());
        assert!(validate_webhook_url("http://169.254.169.254/latest/meta-data/").is_err());
        assert!(validate_webhook_url("http://100.100.100.200/latest/meta-data/").is_err());
        assert!(validate_webhook_url("http://metadata.google.internal/computeMetadata/v1/").is_err());
        assert!(validate_webhook_url("ftp://example.com/hook").is_err());
        assert!(validate_webhook_url("").is_err());

        let feishu = build_webhook_payload("feishu", "T", "Hello", json!({}));
        assert_eq!(feishu["msg_type"], json!("text"));
        assert_eq!(feishu["content"]["text"], json!("Hello"));

        let ding = build_webhook_payload("dingtalk", "T", "Hello", json!({}));
        assert_eq!(ding["msgtype"], json!("text"));
        assert_eq!(ding["text"]["content"], json!("Hello"));

        let wecom = build_webhook_payload("wecom", "T", "Hello", json!({}));
        assert_eq!(wecom["msgtype"], json!("text"));
        assert_eq!(wecom["text"]["content"], json!("Hello"));

        let generic = build_webhook_payload("generic", "Alert", "Body", json!({"ok": true}));
        assert_eq!(generic["event"], json!("pacer_automation"));
        assert_eq!(generic["title"], json!("Alert"));
        assert_eq!(generic["details"]["ok"], json!(true));
    }

    #[test]
    fn test_aws_rds_iam_sigv4_token_format_and_determinism() {
        use chrono::TimeZone;
        let fixed_ts = Utc.with_ymd_and_hms(2026, 1, 15, 12, 0, 0).single().unwrap();
        let t1 = build_aws_rds_iam_token_at(
            "prod-db.cluster-xyz.us-east-1.rds.amazonaws.com",
            5432,
            "iam_reader",
            "us-east-1",
            "AKIAIOSFODNN7EXAMPLE",
            "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            None,
            fixed_ts,
        )
        .unwrap();
        let t2 = build_aws_rds_iam_token_at(
            "prod-db.cluster-xyz.us-east-1.rds.amazonaws.com",
            5432,
            "iam_reader",
            "us-east-1",
            "AKIAIOSFODNN7EXAMPLE",
            "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            None,
            fixed_ts,
        )
        .unwrap();

        assert_eq!(t1, t2, "SigV4 token must be strictly deterministic for fixed timestamp");
        assert!(t1.starts_with(
            "prod-db.cluster-xyz.us-east-1.rds.amazonaws.com:5432/?Action=connect&DBUser=iam_reader"
        ));
        assert!(t1.contains("X-Amz-Algorithm=AWS4-HMAC-SHA256"));
        assert!(t1.contains("X-Amz-Date=20260115T120000Z"));
        assert!(t1.contains("X-Amz-Expires=900"));
        assert!(t1.contains("X-Amz-SignedHeaders=host"));
        assert!(t1.contains("20260115%2Fus-east-1%2Frds-db%2Faws4_request"));

        let sig = t1
            .rsplit_once("&X-Amz-Signature=")
            .map(|(_, s)| s)
            .expect("signature param");
        assert_eq!(sig.len(), 64);
        assert!(sig.bytes().all(|b| b.is_ascii_hexdigit()));

        // Session token variant includes X-Amz-Security-Token and alters signature
        let t_sts = build_aws_rds_iam_token_at(
            "prod-db.cluster-xyz.us-east-1.rds.amazonaws.com",
            5432,
            "iam_reader",
            "us-east-1",
            "AKIAIOSFODNN7EXAMPLE",
            "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            Some("FwoGZXIvYXdzEBA="),
            fixed_ts,
        )
        .unwrap();
        assert!(t_sts.contains("X-Amz-Security-Token=FwoGZXIvYXdzEBA%3D"));
        assert_ne!(t1, t_sts);
    }

    #[tokio::test]
    async fn test_aliyun_ram_and_azure_ad_cloud_auth_tokens() {
        let ali = generate_cloud_auth_token(CloudAuthTokenRequest {
            provider: "aliyun".to_string(),
            host: "rm-bp1abc.mysql.rds.aliyuncs.com".to_string(),
            port: 3306,
            username: "ram_user".to_string(),
            region: Some("cn-hangzhou".to_string()),
            access_key_id: Some("LTAI5tDemoKey".to_string()),
            secret_access_key: Some("DemoSecretValue".to_string()),
            session_token: None,
        })
        .await
        .unwrap();
        assert_eq!(ali.expires_in_secs, 900);
        assert!(ali.token.starts_with("ram-v1://rm-bp1abc.mysql.rds.aliyuncs.com:3306/?"));
        assert!(ali.token.contains("&Signature="));
        assert!(!ali.summary.contains("DemoSecretValue"));

        let az = generate_cloud_auth_token(CloudAuthTokenRequest {
            provider: "azure".to_string(),
            host: "pg-demo.postgres.database.azure.com".to_string(),
            port: 5432,
            username: "aad_user".to_string(),
            region: Some("contoso-tenant".to_string()),
            access_key_id: Some("client-app-01".to_string()),
            secret_access_key: Some("client-secret-01".to_string()),
            session_token: None,
        })
        .await
        .unwrap();
        assert_eq!(az.expires_in_secs, 3600);
        assert_eq!(az.token.split('.').count(), 3);
    }

    #[tokio::test]
    async fn test_multi_file_cross_join_csv_and_json_end_to_end() {
        let dir = std::env::temp_dir().join(format!("pacer_multifile_{}", Uuid::new_v4()));
        let exports = dir.join("exports");
        std::fs::create_dir_all(&exports).unwrap();
        let state = AppState::new(dir.clone(), true);

        let orders_csv = exports.join("orders.csv");
        std::fs::write(
            &orders_csv,
            "order_id,user_id,amount\n1001,1,150.0\n1002,2,200.0\n1003,1,50.0\n",
        )
        .unwrap();
        let users_json = exports.join("users.json");
        std::fs::write(
            &users_json,
            r#"[{"id":1,"name":"Alice","tier":"VIP"},{"id":2,"name":"Bob","tier":"STD"}]"#,
        )
        .unwrap();

        state.approve_dialog_path("openTextFile", &orders_csv).unwrap();
        state.approve_dialog_path("openTextFile", &users_json).unwrap();

        let res = duckdb_query_multi_files(
            &state,
            vec![
                orders_csv.to_string_lossy().into_owned(),
                users_json.to_string_lossy().into_owned(),
            ],
            "SELECT u.name, u.tier, COUNT(o.order_id) AS cnt, SUM(o.amount) AS total \
             FROM orders o JOIN users u ON o.user_id = u.id \
             GROUP BY u.name, u.tier ORDER BY u.name ASC"
                .to_string(),
            Some(100),
        )
        .await
        .unwrap();

        assert_eq!(res.aliases.len(), 2);
        assert_eq!(res.aliases[0].alias, "orders");
        assert_eq!(res.aliases[1].alias, "users");
        assert_eq!(res.rows.len(), 2);
        assert_eq!(res.rows[0]["name"], json!("Alice"));
        assert_eq!(res.rows[0]["cnt"], json!(2));
        assert_eq!(res.rows[0]["total"], json!(200.0));
        assert_eq!(res.rows[1]["name"], json!("Bob"));
        assert_eq!(res.rows[1]["total"], json!(200.0));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_index_advisor_leftmost_prefix_ranking_and_redundant_detection() {
        let sql = "SELECT o.id, o.total_amount FROM orders o \
                   JOIN customers c ON o.customer_id = c.id \
                   WHERE o.status = 'PAID' AND o.created_at >= '2026-01-01' \
                   ORDER BY o.created_at DESC LIMIT 50";

        let mut cols = BTreeMap::new();
        cols.insert(
            "orders".to_string(),
            vec![
                ColumnMeta {
                    name: "id".to_string(),
                    data_type: "BIGINT".to_string(),
                    nullable: false,
                    is_primary_key: true,
                    default_value: None,
                    comment: None,
                    masking_rule: None,
                },
                ColumnMeta {
                    name: "customer_id".to_string(),
                    data_type: "BIGINT".to_string(),
                    nullable: false,
                    is_primary_key: false,
                    default_value: None,
                    comment: None,
                    masking_rule: None,
                },
                ColumnMeta {
                    name: "status".to_string(),
                    data_type: "VARCHAR(32)".to_string(),
                    nullable: false,
                    is_primary_key: false,
                    default_value: None,
                    comment: None,
                    masking_rule: None,
                },
                ColumnMeta {
                    name: "created_at".to_string(),
                    data_type: "DATETIME".to_string(),
                    nullable: false,
                    is_primary_key: false,
                    default_value: None,
                    comment: None,
                    masking_rule: None,
                },
            ],
        );
        cols.insert(
            "customers".to_string(),
            vec![ColumnMeta {
                name: "id".to_string(),
                data_type: "BIGINT".to_string(),
                nullable: false,
                is_primary_key: true,
                default_value: None,
                comment: None,
                masking_rule: None,
            }],
        );

        let mut existing = BTreeMap::new();
        existing.insert(
            "orders".to_string(),
            vec![
                IndexMeta {
                    name: "idx_orders_status".to_string(),
                    unique: false,
                    columns: vec!["status".to_string()],
                    index_type: Some("BTREE".to_string()),
                },
                IndexMeta {
                    name: "idx_orders_status_tenant".to_string(),
                    unique: false,
                    columns: vec!["status".to_string(), "tenant_id".to_string()],
                    index_type: Some("BTREE".to_string()),
                },
            ],
        );

        let advice = compute_index_advice(sql, &DbEngineType::MySql, "shop", &existing, &cols);
        assert!(advice.analyzed_tables.iter().any(|t| t == "orders"));

        let create_item = advice
            .items
            .iter()
            .find(|i| i.kind == "create" && i.table_name == "orders")
            .expect("expected composite index suggestion for orders");
        assert_eq!(create_item.stars, 3);
        // High-selectivity equality/join col `customer_id` comes before `status`, followed by range/order `created_at`
        assert_eq!(
            create_item.columns,
            vec![
                "customer_id".to_string(),
                "status".to_string(),
                "created_at".to_string()
            ]
        );
        assert!(create_item.ddl.starts_with("CREATE INDEX "));
        assert!(create_item.ddl.contains("(`customer_id`, `status`, `created_at`)"));

        // `customers.id` is already PK -> should NOT emit redundant create advice for customers
        assert!(!advice
            .items
            .iter()
            .any(|i| i.kind == "create" && i.table_name == "customers"));

        // `idx_orders_status (status)` is a redundant prefix of `idx_orders_status_tenant (status, tenant_id)`
        let redundant = advice
            .items
            .iter()
            .find(|i| i.kind == "redundant" && i.table_name == "orders")
            .expect("expected redundant prefix alert");
        assert!(redundant.ddl.contains("DROP INDEX `idx_orders_status`"));
    }

    #[tokio::test]
    async fn test_profiler_index_advisor_olap_and_jdbc_catalog_on_demo_sqlite() {
        let dir = std::env::temp_dir().join(format!("pacer_prof_olap_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // 1. SQL Stage Profiler
        let prof = profile_sql_execution(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "SELECT * FROM orders WHERE status = 'PAID' ORDER BY id DESC".to_string(),
        )
        .await
        .unwrap();
        assert!(prof.total_duration_us > 0);
        assert!(!prof.stages.is_empty());
        assert!(!prof.explain_rows.is_empty());
        // Mutating SQL must be rejected by profiler
        assert!(profile_sql_execution(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "DELETE FROM orders WHERE id = 1".to_string(),
        )
        .await
        .is_err());

        // 2. Smart Index Advisor against live SQLite schema
        let advice = advise_sql_indexes(
            &state,
            demo.id.clone(),
            "main".to_string(),
            "SELECT * FROM orders WHERE status = 'PAID' AND total_amount > 100 ORDER BY created_at DESC"
                .to_string(),
        )
        .await
        .unwrap();
        assert_eq!(advice.analyzed_tables, vec!["orders".to_string()]);
        assert!(!advice.items.is_empty());

        // 3. OLAP Cluster Inspector graceful fallback on SQLite
        let olap = inspect_olap_cluster_metadata(&state, demo.id.clone(), Some("main".to_string()))
            .await
            .unwrap();
        assert_eq!(olap.engine, "sqlite");
        assert_eq!(olap.nodes.len(), 1);
        assert!(!olap.partitions_or_parts.is_empty());

        // 4. Downloadable JDBC driver catalog via AppState
        let drivers = list_downloadable_jdbc_drivers(&state).await.unwrap();
        assert_eq!(drivers.len(), 8);

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_index_advisor_skips_already_covered_and_flags_non_sargable() {
        let mut existing = BTreeMap::new();
        existing.insert(
            "events".to_string(),
            vec![IndexMeta {
                name: "idx_events_tenant_type_ts".to_string(),
                unique: false,
                columns: vec![
                    "tenant_id".to_string(),
                    "event_type".to_string(),
                    "created_at".to_string(),
                ],
                index_type: Some("BTREE".to_string()),
            }],
        );
        // Fully covered by existing leftmost prefix -> zero create suggestions
        let covered = compute_index_advice(
            "SELECT * FROM events WHERE tenant_id = 7 AND event_type = 'click'",
            &DbEngineType::PostgreSql,
            "public",
            &existing,
            &BTreeMap::new(),
        );
        assert!(covered.items.iter().all(|i| i.kind != "create"));

        // Leading wildcard LIKE '%foo' generates non-SARGable warning note while indexing equality col
        let warn = compute_index_advice(
            "SELECT * FROM events WHERE user_id = 42 AND payload LIKE '%timeout'",
            &DbEngineType::PostgreSql,
            "public",
            &BTreeMap::new(),
            &BTreeMap::new(),
        );
        let item = warn
            .items
            .iter()
            .find(|i| i.kind == "create" && i.table_name == "events")
            .expect("create item for user_id");
        assert_eq!(item.columns, vec!["user_id".to_string()]);
        assert!(item.reason.contains("前导通配符"));
    }

    #[tokio::test]
    async fn test_multi_file_duplicate_basename_collision_cross_join() {
        let dir = std::env::temp_dir().join(format!("pacer_multicoll_{}", Uuid::new_v4()));
        let dir_a = dir.join("exports").join("q1");
        let dir_b = dir.join("exports").join("q2");
        std::fs::create_dir_all(&dir_a).unwrap();
        std::fs::create_dir_all(&dir_b).unwrap();
        let state = AppState::new(dir.clone(), true);

        let f1 = dir_a.join("orders.csv");
        let f2 = dir_b.join("orders.csv");
        std::fs::write(&f1, "id,amount\n1,100\n2,200\n").unwrap();
        std::fs::write(&f2, "id,refund\n1,15\n2,0\n").unwrap();
        state.approve_dialog_path("openTextFile", &f1).unwrap();
        state.approve_dialog_path("openTextFile", &f2).unwrap();

        let res = duckdb_query_multi_files(
            &state,
            vec![
                f1.to_string_lossy().into_owned(),
                f2.to_string_lossy().into_owned(),
            ],
            "SELECT a.id, a.amount - b.refund AS net FROM orders a JOIN orders_2 b ON a.id = b.id ORDER BY a.id"
                .to_string(),
            Some(20),
        )
        .await
        .unwrap();
        assert_eq!(res.aliases[0].alias, "orders");
        assert_eq!(res.aliases[1].alias, "orders_2");
        assert_eq!(res.rows.len(), 2);
        assert_eq!(res.rows[0]["net"], json!(85));
        assert_eq!(res.rows[1]["net"], json!(200));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
