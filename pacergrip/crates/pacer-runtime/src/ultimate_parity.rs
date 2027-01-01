use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::path::Path;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::{DateTime, Local, NaiveDateTime, TimeZone, Timelike, Utc};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map as JsonMap, Value};
use sha2::{Digest, Sha256};
use sqlx::{
    Column as SqlxColumn, Executor as SqlxExecutor, Row as SqlxRow, TypeInfo as SqlxTypeInfo,
    ValueRef as SqlxValueRef,
};
use tokio::sync::{mpsc, Semaphore};
use tokio::task::JoinSet;

use pacer_core::files::{canonicalize_existing_path, reject_traversal_components};
use pacer_core::{ConnectionMode, DbEngineType, QueryChunk, QueryReq};
use pacer_drivers::{
    es_json_to_table, extract_es_mapping_field_paths, parse_es_cat_shards, parse_es_ilm_explain,
    zip_compress_single_entry, zip_decompress_single_entry, zip_list_entries, ElasticsearchBackend,
};
use pacer_security::{base64_decode_flexible, base64_decode_url_safe, OutputRedactor};
use pacer_sql_ast::{quote_safe_identifier, quote_safe_table_ref};

use crate::commands::AppState;
use crate::competitor_power::{
    is_profile_read_only, quote_ident, quote_table, run_collect_rows_capped, sql_literal,
    validate_remote_lakehouse_url, validate_single_readonly_sql, value_to_display,
    verify_dns_public_addrs,
};
use crate::studio_power::{
    automation_list_tasks, automation_run_task, automation_save_task, gzip_decompress,
    inflate_raw_deflate, matches_cron_5_field,
};

const MAX_BINARY_DECOMPRESS_BYTES: usize = 4 * 1024 * 1024;
const MAX_BACKUP_CHUNK_FILE_BYTES: usize = 128 * 1024 * 1024;
const MAX_NOTEBOOK_CELLS: usize = 50;
const MAX_CATCHUP_LOOKBACK_MINUTES: i64 = 7 * 24 * 60;

type RowMap = BTreeMap<String, Value>;
type TabularRows = (Vec<String>, Vec<RowMap>);

// ============================================================================
// v0.10.26 Ultimate Competitor Parity DTOs (100% camelCase aligned with ipc.ts)
// ============================================================================

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VirtualFkRuleInputDto {
    pub from_table: String,
    pub from_column: String,
    pub to_table: String,
    pub to_column: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelatedRowsDrillRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub table_name: String,
    pub row_values: BTreeMap<String, Value>,
    #[serde(default)]
    pub direction: Option<String>,
    #[serde(default)]
    pub limit_per_relation: Option<usize>,
    #[serde(default)]
    pub virtual_fks: Option<Vec<VirtualFkRuleInputDto>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelatedRowsLinkResultDto {
    pub relation_kind: String,
    pub constraint_name: String,
    pub source_table: String,
    pub source_column: String,
    pub target_table: String,
    pub target_column: String,
    pub match_value: String,
    pub sql_executed: String,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub row_count: usize,
    pub truncated: bool,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RelatedRowsDrillResultDto {
    pub table_name: String,
    pub parent_links: Vec<RelatedRowsLinkResultDto>,
    pub child_links: Vec<RelatedRowsLinkResultDto>,
    pub total_relations: usize,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BinaryPayloadDecodeRequestDto {
    pub raw_value: String,
    #[serde(default)]
    pub encoding_hint: Option<String>,
    #[serde(default)]
    pub proto_field_map: Option<BTreeMap<String, String>>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BinaryDecodedLayerDto {
    pub layer: String,
    pub format: String,
    pub summary: String,
    pub preview_text: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub structured_json: Option<Value>,
    pub byte_length: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BinaryPayloadDecodeResultDto {
    pub detected_chain: Vec<String>,
    pub layers: Vec<BinaryDecodedLayerDto>,
    pub final_format: String,
    pub final_preview: String,
    pub jwt_expired: Option<bool>,
    pub byte_length: usize,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutineDebugRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub routine_name: String,
    pub routine_body: String,
    pub parameters: BTreeMap<String, String>,
    pub breakpoints: Vec<usize>,
    #[serde(default)]
    pub dry_run_rollback: Option<bool>,
    #[serde(default)]
    pub max_steps: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutineDebugFrameDto {
    pub step_index: usize,
    pub line_number: usize,
    pub statement: String,
    pub hit_breakpoint: bool,
    pub call_stack: Vec<String>,
    pub variables: BTreeMap<String, String>,
    pub elapsed_ms: u64,
    pub status: String,
    pub output_note: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutineDebugResultDto {
    pub routine_name: String,
    pub dialect: String,
    pub engine_mode: String,
    pub dry_run_rolled_back: bool,
    pub frames: Vec<RoutineDebugFrameDto>,
    pub final_variables: BTreeMap<String, String>,
    pub warnings: Vec<String>,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitRequestDto {
    pub workspace_path: String,
    pub action: String,
    #[serde(default)]
    pub target_path: Option<String>,
    #[serde(default)]
    pub branch_name: Option<String>,
    #[serde(default)]
    pub commit_message: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitFileStatusDto {
    pub path: String,
    pub index_status: String,
    pub work_tree_status: String,
    pub staged: bool,
    pub conflicted: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitCommitNodeDto {
    pub hash: String,
    pub short_hash: String,
    pub parents: Vec<String>,
    pub author: String,
    pub date: String,
    pub subject: String,
    pub refs: Vec<String>,
    pub graph_line: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GitBlameLineDto {
    pub line_number: usize,
    pub commit_hash: String,
    pub author: String,
    pub date: String,
    pub content: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceGitResultDto {
    pub is_git_repo: bool,
    pub current_branch: String,
    pub ahead: usize,
    pub behind: usize,
    pub files: Vec<GitFileStatusDto>,
    pub branches: Vec<String>,
    pub commits: Vec<GitCommitNodeDto>,
    pub blame_lines: Vec<GitBlameLineDto>,
    pub diff_text: String,
    pub stdout: String,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MppLakeStreamRequestDto {
    pub mode: String,
    #[serde(default)]
    pub profile_id: Option<String>,
    #[serde(default)]
    pub db_name: Option<String>,
    #[serde(default)]
    pub endpoint_url: Option<String>,
    #[serde(default)]
    pub auth_header: Option<String>,
    #[serde(default)]
    pub engine_vendor: Option<String>,
    #[serde(default)]
    pub index_or_topic: Option<String>,
    #[serde(default)]
    pub sql_or_dsl: Option<String>,
    #[serde(default)]
    pub bucket_interval: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MppLakeStreamResultDto {
    pub mode: String,
    pub vendor: String,
    pub summary: String,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub mapping_fields: Vec<String>,
    pub shards_or_nodes: Vec<BTreeMap<String, Value>>,
    pub jobs_or_policies: Vec<BTreeMap<String, Value>>,
    pub raw_json_preview: Option<String>,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ParallelBackupRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub tables: Vec<String>,
    pub output_dir: String,
    #[serde(default)]
    pub concurrency: Option<usize>,
    #[serde(default)]
    pub chunk_rows: Option<usize>,
    #[serde(default)]
    pub compress_gzip: Option<bool>,
    #[serde(default)]
    pub presigned_upload_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ParallelBackupTableDigestDto {
    pub table_name: String,
    pub file_name: String,
    pub row_count: usize,
    pub bytes_written: u64,
    pub sha256: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ParallelBackupResultDto {
    pub archive_dir: String,
    pub manifest_path: String,
    pub total_tables: usize,
    pub total_rows: usize,
    pub total_bytes: u64,
    pub tables: Vec<ParallelBackupTableDigestDto>,
    pub uploaded_remote: bool,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SelectiveRestoreRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub manifest_path: String,
    pub tables: Vec<String>,
    #[serde(default)]
    pub truncate_before_restore: Option<bool>,
    #[serde(default)]
    pub dry_run: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SelectiveRestoreResultDto {
    pub restored_tables: Vec<String>,
    pub total_rows_restored: usize,
    pub verified_checksums: bool,
    pub dry_run: bool,
    pub warnings: Vec<String>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotebookCellSpecDto {
    pub cell_id: String,
    pub alias: String,
    pub profile_id: String,
    pub db_name: String,
    pub sql: String,
    #[serde(default)]
    pub use_analytical_chain: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotebookPipelineRequestDto {
    pub cells: Vec<NotebookCellSpecDto>,
    #[serde(default)]
    pub row_limit_per_cell: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotebookCellRunResultDto {
    pub cell_id: String,
    pub alias: String,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub row_count: usize,
    pub duration_ms: u64,
    pub engine_used: String,
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NotebookPipelineResultDto {
    pub results: Vec<NotebookCellRunResultDto>,
    pub total_duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationCatchUpRequestDto {
    #[serde(default)]
    pub now_epoch_ms: Option<i64>,
    pub policy: String,
    #[serde(default)]
    pub dry_run: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationCatchUpEntryDto {
    pub task_id: String,
    pub task_name: String,
    pub cron_expr: String,
    pub missed_slots: usize,
    pub action_taken: String,
    pub last_run_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutomationCatchUpResultDto {
    pub checked_tasks: usize,
    pub missed_tasks: usize,
    pub executed_count: usize,
    pub entries: Vec<AutomationCatchUpEntryDto>,
    pub summary: String,
}

// ============================================================================
// Shared Internal Helpers
// ============================================================================

fn display_clean_path(path: &Path) -> String {
    let s = path.to_string_lossy().replace('\\', "/");
    if let Some(rest) = s.strip_prefix("//?/UNC/") {
        format!("//{rest}")
    } else if let Some(rest) = s.strip_prefix("//?/") {
        rest.to_string()
    } else {
        s
    }
}

fn sha256_hex(data: &[u8]) -> String {
    use std::fmt::Write as _;
    let digest = Sha256::digest(data);
    let mut out = String::with_capacity(64);
    for b in digest {
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn hex_encode_upper(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        let _ = write!(out, "{b:02X}");
    }
    out
}

fn lookup_row_value_ci<'a>(row: &'a BTreeMap<String, Value>, col: &str) -> Option<&'a Value> {
    if let Some(v) = row.get(col) {
        return Some(v);
    }
    row.iter()
        .find(|(k, _)| k.eq_ignore_ascii_case(col))
        .map(|(_, v)| v)
}

#[allow(clippy::too_many_arguments)]
fn format_limited_where_select(
    engine: &DbEngineType,
    db_name: &str,
    target_table: &str,
    target_col: &str,
    val: &Value,
    fetch_limit: usize,
    table_whitelist: &[String],
    col_whitelist: Option<&[String]>,
) -> Result<String, String> {
    let dialect = engine.as_pacer_db_type();
    let db_opt = if db_name.trim().is_empty()
        || (matches!(engine, DbEngineType::Sqlite) && db_name.trim().eq_ignore_ascii_case("main"))
    {
        None
    } else {
        Some(db_name.trim())
    };
    let q_tbl = quote_safe_table_ref(dialect, db_opt, target_table, Some(table_whitelist))
        .map_err(|e| e.to_string())?;
    let q_col =
        quote_safe_identifier(dialect, target_col, col_whitelist).map_err(|e| e.to_string())?;
    let lit = sql_literal(val, engine);
    let sql = match engine {
        DbEngineType::SqlServer => {
            format!("SELECT TOP ({fetch_limit}) * FROM {q_tbl} WHERE {q_col} = {lit}")
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!("SELECT * FROM {q_tbl} WHERE {q_col} = {lit} AND ROWNUM <= {fetch_limit}")
        }
        _ => format!("SELECT * FROM {q_tbl} WHERE {q_col} = {lit} LIMIT {fetch_limit}"),
    };
    Ok(sql)
}

// ============================================================================
// Command 1: Related Rows Drill-Down (Real FK + Virtual FK)
// ============================================================================

#[derive(Debug, Clone)]
struct RelationSpec {
    kind: &'static str,
    constraint_name: String,
    source_table: String,
    source_column: String,
    target_table: String,
    target_column: String,
}

pub async fn related_rows_drill_down(
    state: &AppState,
    request: RelatedRowsDrillRequestDto,
) -> Result<RelatedRowsDrillResultDto, String> {
    let started = Instant::now();
    let raw_table = request.table_name.trim();
    if raw_table.is_empty() {
        return Err("关联行钻取需要提供有效的目标表名".to_string());
    }

    let direction = request
        .direction
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("both")
        .to_ascii_lowercase();
    let want_parents = direction != "children";
    let want_children = direction != "parents";
    let limit = request.limit_per_relation.unwrap_or(50).clamp(1, 100);

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = &profile.db_type;

    let all_tables = backend
        .list_tables(&request.db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let whitelist: Vec<String> = all_tables.iter().map(|t| t.name.clone()).collect();
    let actual_table = whitelist
        .iter()
        .find(|t| t.eq_ignore_ascii_case(raw_table))
        .cloned()
        .ok_or_else(|| format!("表 '{raw_table}' 不存在于库 '{}'", request.db_name))?;

    let mut specs: Vec<RelationSpec> = Vec::new();
    let mut seen_rel: HashSet<(String, String, String, String, String)> = HashSet::new();
    let mut push_unique = |spec: RelationSpec| {
        let key = (
            spec.kind.to_string(),
            spec.source_table.to_ascii_lowercase(),
            spec.source_column.to_ascii_lowercase(),
            spec.target_table.to_ascii_lowercase(),
            spec.target_column.to_ascii_lowercase(),
        );
        if seen_rel.insert(key) {
            specs.push(spec);
        }
    };

    // 1. Real foreign keys on current table -> upstream parent links
    if want_parents {
        if let Ok(fks) = backend
            .list_foreign_keys(&request.db_name, &actual_table)
            .await
        {
            for fk in fks {
                if let Some(ref_tbl) = whitelist
                    .iter()
                    .find(|t| t.eq_ignore_ascii_case(&fk.referenced_table))
                {
                    push_unique(RelationSpec {
                        kind: "parent",
                        constraint_name: fk.name,
                        source_table: actual_table.clone(),
                        source_column: fk.column_name,
                        target_table: ref_tbl.clone(),
                        target_column: fk.referenced_column,
                    });
                }
            }
        }
    }

    // 2. Real foreign keys on sibling tables referencing `actual_table` -> downstream child links
    if want_children {
        for tbl in whitelist.iter().take(150) {
            if tbl.eq_ignore_ascii_case(&actual_table) {
                continue;
            }
            if let Ok(fks) = backend.list_foreign_keys(&request.db_name, tbl).await {
                for fk in fks {
                    if fk.referenced_table.eq_ignore_ascii_case(&actual_table) {
                        push_unique(RelationSpec {
                            kind: "child",
                            constraint_name: fk.name,
                            source_table: actual_table.clone(),
                            source_column: fk.referenced_column,
                            target_table: tbl.clone(),
                            target_column: fk.column_name,
                        });
                    }
                }
            }
        }
    }

    // 3. Merge user-defined virtual FKs
    if let Some(vfks) = request.virtual_fks {
        for vfk in vfks {
            let from_t = vfk.from_table.trim();
            let from_c = vfk.from_column.trim();
            let to_t = vfk.to_table.trim();
            let to_c = vfk.to_column.trim();
            if from_t.is_empty() || from_c.is_empty() || to_t.is_empty() || to_c.is_empty() {
                continue;
            }
            if want_parents && from_t.eq_ignore_ascii_case(&actual_table) {
                if let Some(target_t) = whitelist.iter().find(|t| t.eq_ignore_ascii_case(to_t)) {
                    push_unique(RelationSpec {
                        kind: "parent",
                        constraint_name: format!("virtual:{from_t}.{from_c}->{target_t}.{to_c}"),
                        source_table: actual_table.clone(),
                        source_column: from_c.to_string(),
                        target_table: target_t.clone(),
                        target_column: to_c.to_string(),
                    });
                }
            }
            if want_children && to_t.eq_ignore_ascii_case(&actual_table) {
                if let Some(target_t) = whitelist.iter().find(|t| t.eq_ignore_ascii_case(from_t)) {
                    push_unique(RelationSpec {
                        kind: "child",
                        constraint_name: format!("virtual:{target_t}.{from_c}->{actual_table}.{to_c}"),
                        source_table: actual_table.clone(),
                        source_column: to_c.to_string(),
                        target_table: target_t.clone(),
                        target_column: from_c.to_string(),
                    });
                }
            }
        }
    }

    let db_opt = if request.db_name.trim().is_empty() {
        None
    } else {
        Some(request.db_name.as_str())
    };

    let mut parent_links = Vec::new();
    let mut child_links = Vec::new();

    for spec in specs {
        let match_val = lookup_row_value_ci(&request.row_values, &spec.source_column);
        let Some(val) = match_val.filter(|v| !v.is_null()) else {
            let empty = RelatedRowsLinkResultDto {
                relation_kind: spec.kind.to_string(),
                constraint_name: spec.constraint_name,
                source_table: spec.source_table,
                source_column: spec.source_column,
                target_table: spec.target_table,
                target_column: spec.target_column,
                match_value: "NULL".to_string(),
                sql_executed: String::new(),
                columns: Vec::new(),
                rows: Vec::new(),
                row_count: 0,
                truncated: false,
                error: None,
            };
            if spec.kind == "parent" {
                parent_links.push(empty);
            } else {
                child_links.push(empty);
            }
            continue;
        };

        let col_whitelist: Option<Vec<String>> = backend
            .list_columns(&request.db_name, &spec.target_table)
            .await
            .ok()
            .filter(|c| !c.is_empty())
            .map(|c| c.into_iter().map(|m| m.name).collect());

        let fetch_limit = limit + 1;
        let link = match format_limited_where_select(
            engine,
            &request.db_name,
            &spec.target_table,
            &spec.target_column,
            val,
            fetch_limit,
            &whitelist,
            col_whitelist.as_deref(),
        ) {
            Ok(sql) => match run_collect_rows_capped(&backend, db_opt, &sql, fetch_limit, 15).await
            {
                Ok((columns, mut rows)) => {
                    let truncated = rows.len() > limit;
                    if truncated {
                        rows.truncate(limit);
                    }
                    let row_count = rows.len();
                    RelatedRowsLinkResultDto {
                        relation_kind: spec.kind.to_string(),
                        constraint_name: spec.constraint_name,
                        source_table: spec.source_table,
                        source_column: spec.source_column,
                        target_table: spec.target_table,
                        target_column: spec.target_column,
                        match_value: value_to_display(val),
                        sql_executed: sql,
                        columns,
                        rows,
                        row_count,
                        truncated,
                        error: None,
                    }
                }
                Err(err) => RelatedRowsLinkResultDto {
                    relation_kind: spec.kind.to_string(),
                    constraint_name: spec.constraint_name,
                    source_table: spec.source_table,
                    source_column: spec.source_column,
                    target_table: spec.target_table,
                    target_column: spec.target_column,
                    match_value: value_to_display(val),
                    sql_executed: sql,
                    columns: Vec::new(),
                    rows: Vec::new(),
                    row_count: 0,
                    truncated: false,
                    error: Some(state.redactor.redact_text(&err)),
                },
            },
            Err(err) => RelatedRowsLinkResultDto {
                relation_kind: spec.kind.to_string(),
                constraint_name: spec.constraint_name,
                source_table: spec.source_table,
                source_column: spec.source_column,
                target_table: spec.target_table,
                target_column: spec.target_column,
                match_value: value_to_display(val),
                sql_executed: String::new(),
                columns: Vec::new(),
                rows: Vec::new(),
                row_count: 0,
                truncated: false,
                error: Some(err),
            },
        };

        if spec.kind == "parent" {
            parent_links.push(link);
        } else {
            child_links.push(link);
        }
    }

    let total_relations = parent_links.len() + child_links.len();
    let total_rows: usize = parent_links
        .iter()
        .chain(child_links.iter())
        .map(|l| l.row_count)
        .sum();
    let duration_ms = started.elapsed().as_millis() as u64;
    let summary = format!(
        "关联行钻取完成（{}）：发现 {} 条上游父关系、{} 条下游子关系，共命中 {} 行关联记录（耗时 {}ms）",
        actual_table,
        parent_links.len(),
        child_links.len(),
        total_rows,
        duration_ms
    );

    Ok(RelatedRowsDrillResultDto {
        table_name: actual_table,
        parent_links,
        child_links,
        total_relations,
        duration_ms,
        summary,
    })
}

// ============================================================================
// Command 2: Pure-Rust Multi-Layer Binary Payload Decoder
// (Hex / Base64 / Base64URL / JWT / Gzip / Zlib / Deflate / Zstd / Snappy /
//  ZIP / MessagePack / Protobuf Wire Format)
// ============================================================================

fn adler32(data: &[u8]) -> u32 {
    const MOD_ADLER: u32 = 65521;
    let mut a: u32 = 1;
    let mut b: u32 = 0;
    for &byte in data {
        a = (a + u32::from(byte)) % MOD_ADLER;
        b = (b + a) % MOD_ADLER;
    }
    (b << 16) | a
}

/// Pure-Rust RFC 1950 Zlib decompressor backed by our RFC 1951 DEFLATE inflater + Adler-32 check.
pub fn zlib_decompress(data: &[u8], max_bytes: usize) -> Result<Vec<u8>, String> {
    if data.len() < 6 {
        return Err("Zlib 数据长度不足".to_string());
    }
    let cmf = data[0];
    let flg = data[1];
    if (cmf & 0x0F) != 8 || (cmf >> 4) > 7 {
        return Err("无效的 Zlib CMF 压缩头".to_string());
    }
    if ((u16::from(cmf) * 256 + u16::from(flg)) % 31) != 0 {
        return Err("Zlib 头部 FCHECK 校验失败".to_string());
    }
    let has_dict = (flg & 0x20) != 0;
    let start = if has_dict { 6 } else { 2 };
    if data.len() < start + 4 {
        return Err("Zlib 载荷截断".to_string());
    }
    let deflated = &data[start..data.len() - 4];
    let out = inflate_raw_deflate(deflated, max_bytes)?;
    let expected = u32::from_be_bytes([
        data[data.len() - 4],
        data[data.len() - 3],
        data[data.len() - 2],
        data[data.len() - 1],
    ]);
    let actual = adler32(&out);
    if actual != expected {
        return Err(format!(
            "Zlib Adler-32 校验失败 (期望 0x{expected:08x}, 实际 0x{actual:08x})"
        ));
    }
    Ok(out)
}

fn is_valid_zlib_header(data: &[u8]) -> bool {
    if data.len() < 6 {
        return false;
    }
    let cmf = data[0];
    let flg = data[1];
    (cmf & 0x0F) == 8
        && (cmf >> 4) <= 7
        && ((u16::from(cmf) * 256 + u16::from(flg)) % 31) == 0
}

fn decode_hex_string(raw: &str) -> Option<Vec<u8>> {
    let trimmed = raw.trim();
    // Handle Pacer BLOB preview markers like `<BLOB 4B: 0x1F8B0800>`
    let hex_part = if let Some(idx) = trimmed.find("0x").or_else(|| trimmed.find("0X")) {
        let rest = &trimmed[idx + 2..];
        rest.trim_end_matches('>').trim()
    } else if let Some(rest) = trimmed.strip_prefix("\\x").or_else(|| trimmed.strip_prefix("\\X"))
    {
        rest.trim()
    } else {
        trimmed
    };
    let clean: String = hex_part
        .chars()
        .filter(|c| !c.is_ascii_whitespace() && *c != ':' && *c != '-')
        .collect();
    if clean.is_empty() || !clean.len().is_multiple_of(2) {
        return None;
    }
    if !clean.bytes().all(|b| b.is_ascii_hexdigit()) {
        return None;
    }
    let bytes = clean.as_bytes();
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for idx in (0..bytes.len()).step_by(2) {
        let s = std::str::from_utf8(&bytes[idx..idx + 2]).ok()?;
        let byte = u8::from_str_radix(s, 16).ok()?;
        out.push(byte);
    }
    Some(out)
}

fn looks_like_base64_payload(raw: &str) -> bool {
    let compact: String = raw.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    if compact.len() < 8 {
        return false;
    }
    if compact.starts_with('{') || compact.starts_with('[') {
        return false;
    }
    compact.bytes().all(|b| {
        b.is_ascii_alphanumeric() || matches!(b, b'+' | b'/' | b'-' | b'_' | b'=')
    })
}

fn is_mostly_printable_utf8(bytes: &[u8]) -> Option<&str> {
    let s = std::str::from_utf8(bytes).ok()?;
    if s.is_empty() {
        return Some(s);
    }
    let bad = s
        .chars()
        .filter(|c| c.is_control() && !matches!(c, '\n' | '\r' | '\t'))
        .count();
    if bad * 20 <= s.chars().count().max(1) {
        Some(s)
    } else {
        None
    }
}

fn format_hex_dump_preview(bytes: &[u8], max_bytes: usize) -> String {
    use std::fmt::Write as _;
    let slice = &bytes[..bytes.len().min(max_bytes)];
    let mut out = String::new();
    for (row_idx, chunk) in slice.chunks(16).enumerate() {
        let _ = write!(out, "{:08x}  ", row_idx * 16);
        for i in 0..16 {
            if i < chunk.len() {
                let _ = write!(out, "{:02x} ", chunk[i]);
            } else {
                out.push_str("   ");
            }
            if i == 7 {
                out.push(' ');
            }
        }
        out.push_str(" |");
        for &b in chunk {
            let ch = if (0x20..=0x7E).contains(&b) {
                b as char
            } else {
                '.'
            };
            out.push(ch);
        }
        out.push_str("|\n");
    }
    if bytes.len() > max_bytes {
        let _ = writeln!(out, "... ({} more bytes omitted)", bytes.len() - max_bytes);
    }
    out.trim_end().to_string()
}

// --- Pure-Rust MessagePack Decoder ---

fn decode_msgpack_value(data: &[u8], pos: &mut usize, depth: usize) -> Result<Value, String> {
    if depth > 32 {
        return Err("MessagePack 嵌套层级超过 32 层上限".to_string());
    }
    if *pos >= data.len() {
        return Err("MessagePack 数据意外结束".to_string());
    }
    let tag = data[*pos];
    *pos += 1;

    let read_exact = |p: &mut usize, n: usize| -> Result<&[u8], String> {
        if p.saturating_add(n) > data.len() {
            return Err("MessagePack 字节长度越界".to_string());
        }
        let s = &data[*p..*p + n];
        *p += n;
        Ok(s)
    };

    match tag {
        0x00..=0x7F => Ok(json!(tag)),
        0xE0..=0xFF => Ok(json!(tag as i8)),
        0x80..=0x8F => {
            let len = usize::from(tag & 0x0F);
            decode_msgpack_map(data, pos, len, depth + 1)
        }
        0x90..=0x9F => {
            let len = usize::from(tag & 0x0F);
            decode_msgpack_array(data, pos, len, depth + 1)
        }
        0xA0..=0xBF => {
            let len = usize::from(tag & 0x1F);
            let s = read_exact(pos, len)?;
            Ok(Value::String(String::from_utf8_lossy(s).into_owned()))
        }
        0xC0 => Ok(Value::Null),
        0xC2 => Ok(Value::Bool(false)),
        0xC3 => Ok(Value::Bool(true)),
        0xC4 => {
            let len = usize::from(read_exact(pos, 1)?[0]);
            let b = read_exact(pos, len)?;
            Ok(Value::String(format!("0x{}", hex_encode_upper(b))))
        }
        0xC5 => {
            let lb = read_exact(pos, 2)?;
            let len = usize::from(u16::from_be_bytes([lb[0], lb[1]]));
            let b = read_exact(pos, len)?;
            Ok(Value::String(format!("0x{}", hex_encode_upper(b))))
        }
        0xC6 => {
            let lb = read_exact(pos, 4)?;
            let len = u32::from_be_bytes([lb[0], lb[1], lb[2], lb[3]]) as usize;
            let b = read_exact(pos, len)?;
            Ok(Value::String(format!("0x{}", hex_encode_upper(b))))
        }
        0xC7..=0xC9 => {
            let len = match tag {
                0xC7 => usize::from(read_exact(pos, 1)?[0]),
                0xC8 => {
                    let lb = read_exact(pos, 2)?;
                    usize::from(u16::from_be_bytes([lb[0], lb[1]]))
                }
                _ => {
                    let lb = read_exact(pos, 4)?;
                    u32::from_be_bytes([lb[0], lb[1], lb[2], lb[3]]) as usize
                }
            };
            let ext_type = read_exact(pos, 1)?[0] as i8;
            let payload = read_exact(pos, len)?;
            Ok(json!({ "$extType": ext_type, "hex": format!("0x{}", hex_encode_upper(payload)) }))
        }
        0xCA => {
            let b = read_exact(pos, 4)?;
            let f = f32::from_be_bytes([b[0], b[1], b[2], b[3]]);
            Ok(serde_json::Number::from_f64(f64::from(f))
                .map(Value::Number)
                .unwrap_or(Value::Null))
        }
        0xCB => {
            let b = read_exact(pos, 8)?;
            let f = f64::from_be_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]);
            Ok(serde_json::Number::from_f64(f)
                .map(Value::Number)
                .unwrap_or(Value::Null))
        }
        0xCC => Ok(json!(read_exact(pos, 1)?[0])),
        0xCD => {
            let b = read_exact(pos, 2)?;
            Ok(json!(u16::from_be_bytes([b[0], b[1]])))
        }
        0xCE => {
            let b = read_exact(pos, 4)?;
            Ok(json!(u32::from_be_bytes([b[0], b[1], b[2], b[3]])))
        }
        0xCF => {
            let b = read_exact(pos, 8)?;
            Ok(json!(u64::from_be_bytes([
                b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]
            ])))
        }
        0xD0 => Ok(json!(read_exact(pos, 1)?[0] as i8)),
        0xD1 => {
            let b = read_exact(pos, 2)?;
            Ok(json!(i16::from_be_bytes([b[0], b[1]])))
        }
        0xD2 => {
            let b = read_exact(pos, 4)?;
            Ok(json!(i32::from_be_bytes([b[0], b[1], b[2], b[3]])))
        }
        0xD3 => {
            let b = read_exact(pos, 8)?;
            Ok(json!(i64::from_be_bytes([
                b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]
            ])))
        }
        0xD4..=0xD8 => {
            let len = match tag {
                0xD4 => 1usize,
                0xD5 => 2,
                0xD6 => 4,
                0xD7 => 8,
                _ => 16,
            };
            let ext_type = read_exact(pos, 1)?[0] as i8;
            let payload = read_exact(pos, len)?;
            Ok(json!({ "$extType": ext_type, "hex": format!("0x{}", hex_encode_upper(payload)) }))
        }
        0xD9 => {
            let len = usize::from(read_exact(pos, 1)?[0]);
            let s = read_exact(pos, len)?;
            Ok(Value::String(String::from_utf8_lossy(s).into_owned()))
        }
        0xDA => {
            let lb = read_exact(pos, 2)?;
            let len = usize::from(u16::from_be_bytes([lb[0], lb[1]]));
            let s = read_exact(pos, len)?;
            Ok(Value::String(String::from_utf8_lossy(s).into_owned()))
        }
        0xDB => {
            let lb = read_exact(pos, 4)?;
            let len = u32::from_be_bytes([lb[0], lb[1], lb[2], lb[3]]) as usize;
            let s = read_exact(pos, len)?;
            Ok(Value::String(String::from_utf8_lossy(s).into_owned()))
        }
        0xDC => {
            let lb = read_exact(pos, 2)?;
            let len = usize::from(u16::from_be_bytes([lb[0], lb[1]]));
            decode_msgpack_array(data, pos, len, depth + 1)
        }
        0xDD => {
            let lb = read_exact(pos, 4)?;
            let len = u32::from_be_bytes([lb[0], lb[1], lb[2], lb[3]]) as usize;
            decode_msgpack_array(data, pos, len, depth + 1)
        }
        0xDE => {
            let lb = read_exact(pos, 2)?;
            let len = usize::from(u16::from_be_bytes([lb[0], lb[1]]));
            decode_msgpack_map(data, pos, len, depth + 1)
        }
        0xDF => {
            let lb = read_exact(pos, 4)?;
            let len = u32::from_be_bytes([lb[0], lb[1], lb[2], lb[3]]) as usize;
            decode_msgpack_map(data, pos, len, depth + 1)
        }
        other => Err(format!("未知 MessagePack 类型字节 0x{other:02X}")),
    }
}

fn decode_msgpack_array(
    data: &[u8],
    pos: &mut usize,
    len: usize,
    depth: usize,
) -> Result<Value, String> {
    if len > 100_000 {
        return Err("MessagePack 数组元素数超限".to_string());
    }
    let mut items = Vec::with_capacity(len.min(1024));
    for _ in 0..len {
        items.push(decode_msgpack_value(data, pos, depth)?);
    }
    Ok(Value::Array(items))
}

fn decode_msgpack_map(
    data: &[u8],
    pos: &mut usize,
    len: usize,
    depth: usize,
) -> Result<Value, String> {
    if len > 100_000 {
        return Err("MessagePack 映射键数量超限".to_string());
    }
    let mut map = JsonMap::with_capacity(len.min(1024));
    for _ in 0..len {
        let k = decode_msgpack_value(data, pos, depth)?;
        let v = decode_msgpack_value(data, pos, depth)?;
        let key_str = match k {
            Value::String(s) => s,
            other => other.to_string(),
        };
        map.insert(key_str, v);
    }
    Ok(Value::Object(map))
}

/// Decodes a complete MessagePack buffer into `serde_json::Value`, failing if trailing bytes remain.
pub fn decode_msgpack_full(data: &[u8]) -> Result<Value, String> {
    if data.is_empty() {
        return Err("MessagePack 缓冲区为空".to_string());
    }
    let mut pos = 0usize;
    let val = decode_msgpack_value(data, &mut pos, 0)?;
    if pos != data.len() {
        return Err(format!(
            "MessagePack 存在未消费尾部字节 ({} / {})",
            pos,
            data.len()
        ));
    }
    Ok(val)
}

// --- Pure-Rust Protobuf Wire-Format Recursive Decoder ---

fn read_proto_varint(data: &[u8], pos: &mut usize) -> Result<u64, String> {
    let mut result = 0u64;
    let mut shift = 0u32;
    while *pos < data.len() {
        let b = data[*pos];
        *pos += 1;
        result |= u64::from(b & 0x7F) << shift;
        if (b & 0x80) == 0 {
            return Ok(result);
        }
        shift += 7;
        if shift >= 64 {
            return Err("Protobuf Varint 超过 64 bit 长度上限".to_string());
        }
    }
    Err("Protobuf Varint 数据截断".to_string())
}

fn decode_protobuf_message_rec(
    data: &[u8],
    path_prefix: &str,
    field_map: Option<&BTreeMap<String, String>>,
    depth: usize,
) -> Result<Value, String> {
    if depth > 16 {
        return Err("Protobuf 嵌套层级超过 16 层上限".to_string());
    }
    if data.is_empty() {
        return Err("Protobuf 载荷为空".to_string());
    }
    let mut pos = 0usize;
    let mut map = JsonMap::new();
    let mut field_count = 0usize;

    while pos < data.len() {
        let tag = read_proto_varint(data, &mut pos)?;
        let field_num = tag >> 3;
        let wire_type = tag & 0x07;
        if field_num == 0 || field_num > 536_870_911 {
            return Err(format!("非法 Protobuf 字段号: {field_num}"));
        }
        let field_path = if path_prefix.is_empty() {
            field_num.to_string()
        } else {
            format!("{path_prefix}.{field_num}")
        };
        let label = field_map
            .and_then(|fm| fm.get(&field_path).or_else(|| fm.get(&field_num.to_string())))
            .cloned()
            .unwrap_or_else(|| format!("field_{field_num}"));

        let decoded_val = match wire_type {
            0 => {
                // Varint
                let v = read_proto_varint(data, &mut pos)?;
                if v > 9_007_199_254_740_991 {
                    Value::String(v.to_string())
                } else {
                    json!(v)
                }
            }
            1 => {
                // 64-bit fixed
                if pos + 8 > data.len() {
                    return Err("Protobuf fixed64 截断".to_string());
                }
                let raw = &data[pos..pos + 8];
                pos += 8;
                let u = u64::from_le_bytes([
                    raw[0], raw[1], raw[2], raw[3], raw[4], raw[5], raw[6], raw[7],
                ]);
                let f = f64::from_le_bytes([
                    raw[0], raw[1], raw[2], raw[3], raw[4], raw[5], raw[6], raw[7],
                ]);
                json!({
                    "fixed64": u.to_string(),
                    "double": if f.is_finite() { serde_json::Number::from_f64(f).map(Value::Number).unwrap_or(Value::Null) } else { Value::Null },
                    "hex": format!("0x{}", hex_encode_upper(raw)),
                })
            }
            2 => {
                // Length-delimited (string / bytes / embedded message)
                let len = read_proto_varint(data, &mut pos)? as usize;
                if pos.saturating_add(len) > data.len() {
                    return Err("Protobuf length-delimited 字段越界".to_string());
                }
                let slice = &data[pos..pos + len];
                pos += len;
                if slice.is_empty() {
                    Value::String(String::new())
                } else if let Some(text) = is_mostly_printable_utf8(slice) {
                    // Prefer UTF-8 string if all bytes are printable ASCII/UTF-8 text
                    if slice
                        .iter()
                        .all(|&b| b >= 0x20 || matches!(b, b'\n' | b'\r' | b'\t'))
                    {
                        Value::String(text.to_string())
                    } else if let Ok(nested) =
                        decode_protobuf_message_rec(slice, &field_path, field_map, depth + 1)
                    {
                        nested
                    } else {
                        Value::String(text.to_string())
                    }
                } else if let Ok(nested) =
                    decode_protobuf_message_rec(slice, &field_path, field_map, depth + 1)
                {
                    nested
                } else {
                    Value::String(format!("0x{}", hex_encode_upper(slice)))
                }
            }
            5 => {
                // 32-bit fixed
                if pos + 4 > data.len() {
                    return Err("Protobuf fixed32 截断".to_string());
                }
                let raw = &data[pos..pos + 4];
                pos += 4;
                let u = u32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
                let f = f32::from_le_bytes([raw[0], raw[1], raw[2], raw[3]]);
                json!({
                    "fixed32": u,
                    "float": if f.is_finite() { serde_json::Number::from_f64(f64::from(f)).map(Value::Number).unwrap_or(Value::Null) } else { Value::Null },
                    "hex": format!("0x{}", hex_encode_upper(raw)),
                })
            }
            other => return Err(format!("不支持的 Protobuf wire type: {other}")),
        };

        field_count += 1;
        // Repeated fields aggregate cleanly into JSON arrays
        if let Some(existing) = map.get_mut(&label) {
            if let Value::Array(arr) = existing {
                arr.push(decoded_val);
            } else {
                let prev = existing.take();
                *existing = Value::Array(vec![prev, decoded_val]);
            }
        } else {
            map.insert(label, decoded_val);
        }
    }

    if field_count == 0 {
        return Err("未解析出任何 Protobuf 字段".to_string());
    }
    Ok(Value::Object(map))
}

/// Decodes a Protobuf wire-format byte slice recursively into a JSON object tree,
/// optionally mapping numeric field IDs (or dotted nested paths) via `field_map`.
pub fn decode_protobuf_wire(
    data: &[u8],
    field_map: Option<&BTreeMap<String, String>>,
) -> Result<Value, String> {
    decode_protobuf_message_rec(data, "", field_map, 0)
}

fn try_decode_jwt(raw: &str) -> Option<(BinaryDecodedLayerDto, Option<bool>)> {
    let trimmed = raw
        .trim()
        .strip_prefix("Bearer ")
        .or_else(|| raw.trim().strip_prefix("bearer "))
        .unwrap_or(raw.trim());
    let parts: Vec<&str> = trimmed.split('.').collect();
    if parts.len() != 3 || parts[0].is_empty() || parts[1].is_empty() {
        return None;
    }
    let header_bytes = base64_decode_url_safe(parts[0]).ok()?;
    let payload_bytes = base64_decode_url_safe(parts[1]).ok()?;
    let header_json: Value = serde_json::from_slice(&header_bytes).ok()?;
    let payload_json: Value = serde_json::from_slice(&payload_bytes).ok()?;
    let hdr_obj = header_json.as_object()?;
    if !hdr_obj.contains_key("alg") && !hdr_obj.contains_key("typ") {
        return None;
    }
    let payload_obj = payload_json.as_object()?;
    let sig_len = base64_decode_url_safe(parts[2]).map(|b| b.len()).unwrap_or(0);
    let now_ts = Utc::now().timestamp();
    let jwt_expired = payload_obj
        .get("exp")
        .and_then(|v| v.as_i64().or_else(|| v.as_f64().map(|f| f as i64)))
        .map(|exp| now_ts > exp);

    let structured = json!({
        "header": header_json,
        "payload": payload_json,
        "signatureBytes": sig_len,
        "expired": jwt_expired,
    });
    let pretty = serde_json::to_string_pretty(&structured).unwrap_or_default();
    let alg = hdr_obj
        .get("alg")
        .and_then(Value::as_str)
        .unwrap_or("unknown");
    let exp_note = match jwt_expired {
        Some(true) => "已过期",
        Some(false) => "有效期内",
        None => "无 exp 字段",
    };
    let layer = BinaryDecodedLayerDto {
        layer: "jwt".to_string(),
        format: "jwt".to_string(),
        summary: format!("JWT ({alg}, {exp_note}, 签名 {sig_len} B)"),
        preview_text: pretty,
        structured_json: Some(structured),
        byte_length: trimmed.len(),
    };
    Some((layer, jwt_expired))
}

/// Pure-Rust multi-layer binary payload sniffer & decoder (`decode_binary_payload_cmd`).
pub fn decode_binary_payload(request: BinaryPayloadDecodeRequestDto) -> BinaryPayloadDecodeResultDto {
    let hint = request
        .encoding_hint
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("auto")
        .to_ascii_lowercase();
    let raw = request.raw_value.trim();

    let mut detected_chain: Vec<String> = Vec::new();
    let mut layers: Vec<BinaryDecodedLayerDto> = Vec::new();
    let mut warnings: Vec<String> = Vec::new();
    let mut jwt_expired: Option<bool> = None;

    if raw.is_empty() {
        return BinaryPayloadDecodeResultDto {
            detected_chain: vec!["empty".to_string()],
            layers: vec![BinaryDecodedLayerDto {
                layer: "raw".to_string(),
                format: "empty".to_string(),
                summary: "空值".to_string(),
                preview_text: String::new(),
                structured_json: None,
                byte_length: 0,
            }],
            final_format: "empty".to_string(),
            final_preview: String::new(),
            jwt_expired: None,
            byte_length: 0,
            warnings,
        };
    }

    // Fast path: JWT directly on text input
    if matches!(hint.as_str(), "auto" | "jwt") {
        if let Some((jwt_layer, expired)) = try_decode_jwt(raw) {
            jwt_expired = expired;
            detected_chain.push("jwt".to_string());
            let final_preview = jwt_layer.preview_text.clone();
            let byte_length = jwt_layer.byte_length;
            layers.push(jwt_layer);
            return BinaryPayloadDecodeResultDto {
                detected_chain,
                layers,
                final_format: "jwt".to_string(),
                final_preview,
                jwt_expired,
                byte_length,
                warnings,
            };
        } else if hint == "jwt" {
            warnings.push("未能按 JWT 三段式结构解码输入，回退至通用解析".to_string());
        }
    }

    // Layer 1: Decode outer text transport encoding (Hex / Base64 / UTF-8)
    let mut current_bytes: Vec<u8> = raw.as_bytes().to_vec();
    let explicitly_hex = hint == "hex"
        || raw.starts_with("0x")
        || raw.starts_with("0X")
        || raw.starts_with("\\x")
        || raw.starts_with("\\X")
        || raw.starts_with("<BLOB ");

    if explicitly_hex {
        if let Some(decoded) = decode_hex_string(raw) {
            detected_chain.push("hex".to_string());
            layers.push(BinaryDecodedLayerDto {
                layer: "transport".to_string(),
                format: "hex".to_string(),
                summary: format!("Hex 解码 ({} bytes)", decoded.len()),
                preview_text: format_hex_dump_preview(&decoded, 256),
                structured_json: None,
                byte_length: decoded.len(),
            });
            current_bytes = decoded;
        } else if hint == "hex" {
            warnings.push("输入不是合法的偶数长度 Hex 字符串".to_string());
        }
    }

    // Try Base64 / Base64URL either when explicitly hinted or in auto mode when text looks like Base64
    let should_try_b64 = hint == "base64"
        || (hint != "utf8"
            && current_bytes.len() >= 8
            && is_mostly_printable_utf8(&current_bytes).is_some_and(looks_like_base64_payload));
    if should_try_b64 {
        if let Ok(text_now) = std::str::from_utf8(&current_bytes) {
            match base64_decode_flexible(text_now) {
                Ok(decoded) if !decoded.is_empty() => {
                    // In auto mode, only accept Base64 unwrap if it yields magic/JSON/MsgPack/Protobuf/JWT/UTF-8
                    // (avoid decoding ordinary alphanumeric identifiers like "ORDER12345")
                    let has_known_magic = (decoded.len() >= 3
                        && decoded[0] == 0x1F
                        && decoded[1] == 0x8B
                        && decoded[2] == 0x08)
                        || is_valid_zlib_header(&decoded)
                        || decoded.starts_with(&[0x28, 0xB5, 0x2F, 0xFD])
                        || decoded.starts_with(&[0xFF, 0x06, 0x00, 0x00, 0x73, 0x4E, 0x61, 0x50, 0x70, 0x59])
                        || decoded.starts_with(&[0x50, 0x4B, 0x03, 0x04]);
                    let yields_json = std::str::from_utf8(&decoded)
                        .ok()
                        .map(str::trim)
                        .is_some_and(|s| {
                            (s.starts_with('{') || s.starts_with('['))
                                && serde_json::from_str::<Value>(s).is_ok()
                        });
                    let yields_msgpack = decode_msgpack_full(&decoded)
                        .ok()
                        .is_some_and(|v| matches!(v, Value::Object(_) | Value::Array(_)));
                    let yields_proto = is_mostly_printable_utf8(&decoded).is_none()
                        && decode_protobuf_wire(&decoded, request.proto_field_map.as_ref()).is_ok();
                    let yields_jwt = std::str::from_utf8(&decoded)
                        .ok()
                        .and_then(try_decode_jwt)
                        .is_some();
                    let has_b64_punctuation = text_now.contains('=')
                        || text_now.contains('+')
                        || text_now.contains('/')
                        || text_now.contains('_')
                        || text_now.contains('-');
                    let yields_clean_text =
                        has_b64_punctuation && is_mostly_printable_utf8(&decoded).is_some();

                    if hint == "base64"
                        || has_known_magic
                        || yields_json
                        || yields_msgpack
                        || yields_proto
                        || yields_jwt
                        || yields_clean_text
                    {
                        detected_chain.push("base64".to_string());
                        let prev = is_mostly_printable_utf8(&decoded)
                            .map(|s| s.chars().take(512).collect::<String>())
                            .unwrap_or_else(|| format_hex_dump_preview(&decoded, 256));
                        layers.push(BinaryDecodedLayerDto {
                            layer: "transport".to_string(),
                            format: "base64".to_string(),
                            summary: format!("Base64 / Base64URL 解码 ({} bytes)", decoded.len()),
                            preview_text: prev,
                            structured_json: None,
                            byte_length: decoded.len(),
                        });
                        current_bytes = decoded;
                    }
                }
                Err(err) if hint == "base64" => {
                    warnings.push(err);
                }
                _ => {}
            }
        }
    }

    // Layer 2: Compression & container sniffer loop (up to 4 nested compression layers)
    for _ in 0..4 {
        // Gzip (RFC 1952)
        if current_bytes.len() >= 18
            && current_bytes[0] == 0x1F
            && current_bytes[1] == 0x8B
            && current_bytes[2] == 0x08
        {
            match gzip_decompress(&current_bytes) {
                Ok(plain) => {
                    if plain.len() > MAX_BINARY_DECOMPRESS_BYTES {
                        warnings.push("GZIP 解压结果超过 4MB 预览上限，已截断".to_string());
                    }
                    let capped = plain[..plain.len().min(MAX_BINARY_DECOMPRESS_BYTES)].to_vec();
                    detected_chain.push("gzip".to_string());
                    let prev = is_mostly_printable_utf8(&capped)
                        .map(|s| s.chars().take(512).collect::<String>())
                        .unwrap_or_else(|| format_hex_dump_preview(&capped, 256));
                    layers.push(BinaryDecodedLayerDto {
                        layer: "compression".to_string(),
                        format: "gzip".to_string(),
                        summary: format!(
                            "GZIP 解压成功 ({} B -> {} B)",
                            current_bytes.len(),
                            capped.len()
                        ),
                        preview_text: prev,
                        structured_json: None,
                        byte_length: capped.len(),
                    });
                    current_bytes = capped;
                    continue;
                }
                Err(err) => {
                    warnings.push(format!("检测到 GZIP 魔数但解压失败: {err}"));
                    break;
                }
            }
        }

        // Zlib (RFC 1950)
        if is_valid_zlib_header(&current_bytes) || hint == "zlib" {
            match zlib_decompress(&current_bytes, MAX_BINARY_DECOMPRESS_BYTES) {
                Ok(plain) => {
                    detected_chain.push("zlib".to_string());
                    let prev = is_mostly_printable_utf8(&plain)
                        .map(|s| s.chars().take(512).collect::<String>())
                        .unwrap_or_else(|| format_hex_dump_preview(&plain, 256));
                    layers.push(BinaryDecodedLayerDto {
                        layer: "compression".to_string(),
                        format: "zlib".to_string(),
                        summary: format!(
                            "Zlib 解压成功 ({} B -> {} B)",
                            current_bytes.len(),
                            plain.len()
                        ),
                        preview_text: prev,
                        structured_json: None,
                        byte_length: plain.len(),
                    });
                    current_bytes = plain;
                    continue;
                }
                Err(err) => {
                    if hint == "zlib" {
                        warnings.push(format!("Zlib 解压失败: {err}"));
                    }
                }
            }
        }

        // Raw DEFLATE when user explicitly hinted `gzip` but header wasn't GZIP
        if hint == "gzip" && !detected_chain.iter().any(|c| c == "deflate") {
            if let Ok(plain) = inflate_raw_deflate(&current_bytes, MAX_BINARY_DECOMPRESS_BYTES) {
                detected_chain.push("deflate".to_string());
                layers.push(BinaryDecodedLayerDto {
                    layer: "compression".to_string(),
                    format: "deflate".to_string(),
                    summary: format!("Raw DEFLATE 解压 ({} B -> {} B)", current_bytes.len(), plain.len()),
                    preview_text: is_mostly_printable_utf8(&plain)
                        .map(|s| s.chars().take(512).collect::<String>())
                        .unwrap_or_else(|| format_hex_dump_preview(&plain, 256)),
                    structured_json: None,
                    byte_length: plain.len(),
                });
                current_bytes = plain;
                continue;
            }
        }

        // Zstd frame magic `28 B5 2F FD`
        if current_bytes.starts_with(&[0x28, 0xB5, 0x2F, 0xFD]) {
            detected_chain.push("zstd".to_string());
            let fhd = current_bytes.get(4).copied().unwrap_or(0);
            let single_segment = (fhd & 0x20) != 0;
            let content_checksum = (fhd & 0x04) != 0;
            let meta = json!({
                "magic": "0x28B52FFD",
                "compressedBytes": current_bytes.len(),
                "singleSegment": single_segment,
                "contentChecksum": content_checksum,
            });
            layers.push(BinaryDecodedLayerDto {
                layer: "compression".to_string(),
                format: "zstd".to_string(),
                summary: format!("检测到 Zstandard (Zstd) 压缩帧 ({} B)", current_bytes.len()),
                preview_text: serde_json::to_string_pretty(&meta).unwrap_or_default(),
                structured_json: Some(meta),
                byte_length: current_bytes.len(),
            });
            warnings.push("已识别 Zstd 压缩帧头（当前轻量解码器仅解析帧元信息与十六进制视图）".to_string());
            break;
        }

        // Snappy framing stream magic `FF 06 00 00 73 4E 61 50 70 59` (`sNaPpY`)
        if current_bytes.starts_with(&[0xFF, 0x06, 0x00, 0x00, 0x73, 0x4E, 0x61, 0x50, 0x70, 0x59])
        {
            detected_chain.push("snappy".to_string());
            let meta = json!({
                "magic": "sNaPpY (Framing Format)",
                "compressedBytes": current_bytes.len(),
            });
            layers.push(BinaryDecodedLayerDto {
                layer: "compression".to_string(),
                format: "snappy".to_string(),
                summary: format!("检测到 Snappy 流式压缩载荷 ({} B)", current_bytes.len()),
                preview_text: serde_json::to_string_pretty(&meta).unwrap_or_default(),
                structured_json: Some(meta),
                byte_length: current_bytes.len(),
            });
            warnings.push("已识别 Snappy 压缩流魔数（当前轻量解码器展示帧元信息与十六进制视图）".to_string());
            break;
        }

        // ZIP archive magic `PK\x03\x04`
        if current_bytes.starts_with(&[0x50, 0x4B, 0x03, 0x04]) {
            if let Ok(entries) = zip_list_entries(&current_bytes) {
                detected_chain.push("zip".to_string());
                let meta = json!({ "entryCount": entries.len(), "entries": entries });
                layers.push(BinaryDecodedLayerDto {
                    layer: "container".to_string(),
                    format: "zip".to_string(),
                    summary: format!("ZIP 压缩归档（含 {} 个条目）", entries.len()),
                    preview_text: serde_json::to_string_pretty(&meta).unwrap_or_default(),
                    structured_json: Some(meta),
                    byte_length: current_bytes.len(),
                });
                if entries.len() == 1 {
                    if let Ok((_, inner)) = zip_decompress_single_entry(
                        &current_bytes,
                        None,
                        MAX_BINARY_DECOMPRESS_BYTES,
                    ) {
                        current_bytes = inner;
                        continue;
                    }
                }
            }
        }

        break;
    }

    // Layer 3: Structured Payload Decoding (JWT / JSON / MessagePack / Protobuf / UTF-8 / Hex)
    if let Ok(as_str) = std::str::from_utf8(&current_bytes) {
        let trimmed = as_str.trim();
        // Nested JWT after base64/gzip unwrap
        if let Some((jwt_layer, expired)) = try_decode_jwt(trimmed) {
            jwt_expired = expired;
            detected_chain.push("jwt".to_string());
            let final_preview = jwt_layer.preview_text.clone();
            let blen = jwt_layer.byte_length;
            layers.push(jwt_layer);
            return BinaryPayloadDecodeResultDto {
                detected_chain,
                layers,
                final_format: "jwt".to_string(),
                final_preview,
                jwt_expired,
                byte_length: blen,
                warnings,
            };
        }

        // JSON object or array
        if (trimmed.starts_with('{') && trimmed.ends_with('}'))
            || (trimmed.starts_with('[') && trimmed.ends_with(']'))
        {
            if let Ok(val) = serde_json::from_str::<Value>(trimmed) {
                let pretty = serde_json::to_string_pretty(&val).unwrap_or_else(|_| trimmed.to_string());
                detected_chain.push("json".to_string());
                layers.push(BinaryDecodedLayerDto {
                    layer: "payload".to_string(),
                    format: "json".to_string(),
                    summary: format!("JSON 结构化文档 ({} bytes)", current_bytes.len()),
                    preview_text: pretty.clone(),
                    structured_json: Some(val),
                    byte_length: current_bytes.len(),
                });
                return BinaryPayloadDecodeResultDto {
                    detected_chain,
                    layers,
                    final_format: "json".to_string(),
                    final_preview: pretty,
                    jwt_expired,
                    byte_length: current_bytes.len(),
                    warnings,
                };
            }
        }
    }

    // Explicit or auto MessagePack
    let already_opaque_compressed = detected_chain
        .last()
        .is_some_and(|f| matches!(f.as_str(), "zstd" | "snappy"));
    if !already_opaque_compressed && (hint == "msgpack" || hint == "auto") {
        match decode_msgpack_full(&current_bytes) {
            Ok(val)
                if hint == "msgpack"
                    || matches!(val, Value::Object(_) | Value::Array(_)) =>
            {
                let pretty = serde_json::to_string_pretty(&val).unwrap_or_else(|_| val.to_string());
                detected_chain.push("msgpack".to_string());
                layers.push(BinaryDecodedLayerDto {
                    layer: "payload".to_string(),
                    format: "msgpack".to_string(),
                    summary: format!("MessagePack 二进制对象 ({} bytes)", current_bytes.len()),
                    preview_text: pretty.clone(),
                    structured_json: Some(val),
                    byte_length: current_bytes.len(),
                });
                return BinaryPayloadDecodeResultDto {
                    detected_chain,
                    layers,
                    final_format: "msgpack".to_string(),
                    final_preview: pretty,
                    jwt_expired,
                    byte_length: current_bytes.len(),
                    warnings,
                };
            }
            Err(err) if hint == "msgpack" => {
                warnings.push(format!("MessagePack 解码失败: {err}"));
            }
            _ => {}
        }
    }

    // Explicit or auto Protobuf Wire Format
    if !already_opaque_compressed
        && (hint == "protobuf"
            || (hint == "auto" && is_mostly_printable_utf8(&current_bytes).is_none()))
    {
        match decode_protobuf_wire(&current_bytes, request.proto_field_map.as_ref()) {
            Ok(val) => {
                let pretty = serde_json::to_string_pretty(&val).unwrap_or_else(|_| val.to_string());
                detected_chain.push("protobuf".to_string());
                layers.push(BinaryDecodedLayerDto {
                    layer: "payload".to_string(),
                    format: "protobuf".to_string(),
                    summary: format!("Protobuf Wire 格式解码 ({} bytes)", current_bytes.len()),
                    preview_text: pretty.clone(),
                    structured_json: Some(val),
                    byte_length: current_bytes.len(),
                });
                return BinaryPayloadDecodeResultDto {
                    detected_chain,
                    layers,
                    final_format: "protobuf".to_string(),
                    final_preview: pretty,
                    jwt_expired,
                    byte_length: current_bytes.len(),
                    warnings,
                };
            }
            Err(err) if hint == "protobuf" => {
                warnings.push(format!("Protobuf Wire 解析失败: {err}"));
            }
            _ => {}
        }
    }

    // UTF-8 text fallback
    if !already_opaque_compressed {
        if let Some(text) = is_mostly_printable_utf8(&current_bytes) {
            detected_chain.push("utf8".to_string());
            let preview = text.to_string();
            layers.push(BinaryDecodedLayerDto {
                layer: "payload".to_string(),
                format: "utf8".to_string(),
                summary: format!("UTF-8 文本 ({} bytes)", current_bytes.len()),
                preview_text: preview.clone(),
                structured_json: None,
                byte_length: current_bytes.len(),
            });
            return BinaryPayloadDecodeResultDto {
                detected_chain,
                layers,
                final_format: "utf8".to_string(),
                final_preview: preview,
                jwt_expired,
                byte_length: current_bytes.len(),
                warnings,
            };
        }
    }

    // Hex dump final fallback
    let final_fmt = detected_chain
        .last()
        .cloned()
        .unwrap_or_else(|| "binary".to_string());
    let hex_preview = format_hex_dump_preview(&current_bytes, 1024);
    if layers.is_empty() {
        detected_chain.push("binary".to_string());
        layers.push(BinaryDecodedLayerDto {
            layer: "payload".to_string(),
            format: "binary".to_string(),
            summary: format!("原始二进制载荷 ({} bytes)", current_bytes.len()),
            preview_text: hex_preview.clone(),
            structured_json: None,
            byte_length: current_bytes.len(),
        });
    }
    BinaryPayloadDecodeResultDto {
        detected_chain,
        layers,
        final_format: final_fmt,
        final_preview: hex_preview,
        jwt_expired,
        byte_length: current_bytes.len(),
        warnings,
    }
}

// ============================================================================
// Command 3: Stored Routine Step-by-Step Trace & Debugger
// ============================================================================

/// Parses a PL/pgSQL, MySQL, or Oracle stored procedure/function body into `(1-based line, stmt)` entries.
pub fn parse_routine_statements(body: &str) -> Vec<(usize, String)> {
    let mut out = Vec::new();
    let mut buf = String::new();
    let mut start_line = 0usize;
    let mut in_single = false;

    for (idx, raw_line) in body.lines().enumerate() {
        let line_no = idx + 1;
        let trimmed = raw_line.trim();
        if trimmed.is_empty() || trimmed.starts_with("--") {
            continue;
        }
        let chars: Vec<char> = raw_line.chars().collect();
        let mut i = 0usize;
        while i < chars.len() {
            let ch = chars[i];
            if ch == '\'' {
                in_single = !in_single;
                if start_line == 0 {
                    start_line = line_no;
                }
                buf.push(ch);
                i += 1;
                continue;
            }
            if !in_single && ch == '-' && i + 1 < chars.len() && chars[i + 1] == '-' {
                break;
            }
            if !in_single && ch == ';' {
                let stmt = buf.trim().to_string();
                if !stmt.is_empty() {
                    out.push((if start_line == 0 { line_no } else { start_line }, stmt));
                }
                buf.clear();
                start_line = 0;
                i += 1;
                continue;
            }
            if start_line == 0 && !ch.is_whitespace() {
                start_line = line_no;
            }
            buf.push(ch);
            i += 1;
        }
        if !buf.is_empty() {
            buf.push('\n');
        }
    }

    let rem = buf.trim().to_string();
    if !rem.is_empty() {
        out.push((start_line.max(1), rem));
    }
    out
}

fn eval_simple_routine_expr(expr: &str, vars: &BTreeMap<String, String>) -> String {
    let trimmed = expr.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if (trimmed.starts_with('\'') && trimmed.ends_with('\'') && trimmed.len() >= 2)
        || (trimmed.starts_with('"') && trimmed.ends_with('"') && trimmed.len() >= 2)
    {
        return trimmed[1..trimmed.len() - 1].to_string();
    }
    // Simple variable lookup (exact or case-insensitive, stripping leading `@` / `:`)
    let lookup_var = |tok: &str| -> Option<String> {
        let key = tok.trim().trim_start_matches(['@', ':']);
        if let Some(v) = vars.get(key) {
            return Some(v.clone());
        }
        vars.iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(key))
            .map(|(_, v)| v.clone())
    };
    if let Some(v) = lookup_var(trimmed) {
        return v;
    }
    // Simple binary arithmetic: `a + b`, `a - b`, `a * b`, `a / b`
    for op in [" + ", " - ", " * ", " / "] {
        if let Some((lhs, rhs)) = trimmed.split_once(op) {
            let lv = eval_simple_routine_expr(lhs, vars)
                .parse::<f64>()
                .ok();
            let rv = eval_simple_routine_expr(rhs, vars)
                .parse::<f64>()
                .ok();
            if let (Some(a), Some(b)) = (lv, rv) {
                let res = match op.trim() {
                    "+" => a + b,
                    "-" => a - b,
                    "*" => a * b,
                    "/" if b.abs() > f64::EPSILON => a / b,
                    _ => return trimmed.to_string(),
                };
                if (res - res.round()).abs() < 1e-9 && res.abs() < 1e15 {
                    return format!("{}", res.round() as i64);
                }
                return format!("{res:.4}")
                    .trim_end_matches('0')
                    .trim_end_matches('.')
                    .to_string();
            }
        }
    }
    // Simple string concatenation `a || b`
    if trimmed.contains("||") {
        let joined: String = trimmed
            .split("||")
            .map(|part| eval_simple_routine_expr(part, vars))
            .collect();
        return joined;
    }
    trimmed.to_string()
}

fn substitute_routine_vars_for_sql(sql: &str, vars: &BTreeMap<String, String>) -> String {
    let mut out = sql.to_string();
    for (k, v) in vars {
        let quoted = if v.parse::<f64>().is_ok() {
            v.clone()
        } else {
            format!("'{}'", v.replace('\'', "''"))
        };
        for prefix in [":", "@", "$"] {
            let token = format!("{prefix}{k}");
            if out.contains(&token) {
                out = out.replace(&token, &quoted);
            }
        }
    }
    out
}

pub async fn routine_debug_step_run(
    state: &AppState,
    request: RoutineDebugRequestDto,
) -> Result<RoutineDebugResultDto, String> {
    let started = Instant::now();
    let routine_name = if request.routine_name.trim().is_empty() {
        "anonymous_routine".to_string()
    } else {
        request.routine_name.trim().to_string()
    };
    let dry_run = request.dry_run_rollback.unwrap_or(true);
    let max_steps = request.max_steps.unwrap_or(120).clamp(1, 500);
    let breakpoints: HashSet<usize> = request.breakpoints.iter().copied().collect();

    let mut warnings = Vec::new();
    let mut dialect = "sql".to_string();
    let mut engine_mode = "static_trace".to_string();
    let mut dry_run_rolled_back = dry_run;

    let resolved = if !request.profile_id.trim().is_empty() {
        match state.resolve_backend_pub(&request.profile_id, None).await {
            Ok((profile, backend)) => {
                dialect = profile.db_type.as_pacer_db_type().to_string();
                if !dry_run && is_profile_read_only(&profile) {
                    return Err(
                        "只读连接禁止关闭事务回滚保护，请保持 dryRunRollback=true 执行存储过程试跑"
                            .to_string(),
                    );
                }
                Some((profile, backend))
            }
            Err(err) => {
                warnings.push(format!(
                    "连接实例失败，已自动降级为本地静态步进追踪: {}",
                    state.redactor.redact_text(&err)
                ));
                None
            }
        }
    } else {
        None
    };

    let db_opt = if request.db_name.trim().is_empty() {
        None
    } else {
        Some(request.db_name.as_str())
    };

    // Probe PostgreSQL `pldbgapi` live debugger extension when connected to PG family
    if let Some((ref profile, ref backend)) = resolved {
        if matches!(
            profile.db_type,
            DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase
        ) {
            if let Ok((_, rows)) = run_collect_rows_capped(
                backend,
                db_opt,
                "SELECT extname, extversion FROM pg_extension WHERE extname = 'pldbgapi'",
                1,
                5,
            )
            .await
            {
                if let Some(r) = rows.first() {
                    let ver = r
                        .get("extversion")
                        .map(value_to_display)
                        .unwrap_or_else(|| "1.x".to_string());
                    engine_mode = "pldbgapi_live".to_string();
                    warnings.push(format!(
                        "已探测到 PostgreSQL pldbgapi ({ver}) 调试扩展，启用安全事务隔离追踪模式"
                    ));
                }
            }
        }
    }

    // Open a rollback-guarded transaction / savepoint when live backend supports transactions
    let mut tx_opened_by_us = false;
    let mut prev_manual_mode = false;
    if let Some((ref _profile, ref backend)) = resolved {
        if let Ok(tx_st) = backend.transaction_status().await {
            if tx_st.supported && dry_run {
                prev_manual_mode = tx_st.manual_mode;
                if !tx_st.in_transaction && backend.set_manual_transaction(true).await.is_ok() {
                    tx_opened_by_us = true;
                }
                let (stx, _srx) = mpsc::channel::<QueryChunk>(2);
                let _ = backend
                    .execute_query(
                        QueryReq {
                            database: db_opt.map(ToString::to_string),
                            sql: "SAVEPOINT pacer_routine_dbg".to_string(),
                            limit: None,
                            query_id: None,
                            timeout_sec: Some(5),
                        },
                        stx,
                    )
                    .await;
                if engine_mode == "static_trace" {
                    engine_mode = "savepoint_trace".to_string();
                }
            }
        }
    }

    let statements = parse_routine_statements(&request.routine_body);
    let mut variables = request.parameters.clone();
    let mut call_stack = vec![routine_name.clone()];
    let mut frames = Vec::with_capacity(statements.len().min(max_steps));

    for (idx, (line_no, stmt)) in statements.into_iter().take(max_steps).enumerate() {
        let step_started = Instant::now();
        let upper = stmt.to_ascii_uppercase();
        let hit_bp = breakpoints.contains(&line_no);
        let mut status = if hit_bp { "breakpoint" } else { "ok" }.to_string();
        let mut note: Option<String> = None;

        // Track block nesting in call stack
        if upper.starts_with("BEGIN") {
            call_stack.push(format!("block@L{line_no}"));
        } else if upper.starts_with("IF ") || upper.starts_with("IF\n") {
            call_stack.push(format!("if@L{line_no}"));
        } else if (upper.starts_with("END IF") || upper == "END" || upper.starts_with("END "))
            && call_stack.len() > 1
        {
            call_stack.pop();
        }

        // Handle variable declaration: `DECLARE x INT DEFAULT 10` or `x INT := 10`
        if upper.starts_with("DECLARE ") {
            let rest = stmt[8..].trim();
            let tokens: Vec<&str> = rest.split_whitespace().collect();
            if let Some(var_name) = tokens.first() {
                let clean_var = var_name.trim_start_matches(['@', ':']).to_string();
                let init_val = if let Some(pos) = upper.find("DEFAULT ") {
                    eval_simple_routine_expr(&stmt[pos + 8..], &variables)
                } else if let Some((_, rhs)) = rest.split_once(":=") {
                    eval_simple_routine_expr(rhs, &variables)
                } else {
                    "NULL".to_string()
                };
                variables.insert(clean_var.clone(), init_val.clone());
                note = Some(format!("声明变量 {clean_var} = {init_val}"));
            }
        } else if upper.starts_with("SET ") {
            // MySQL / SQL Server `SET @var = expr`
            let rest = stmt[4..].trim();
            if let Some((lhs, rhs)) = rest.split_once('=') {
                let var_name = lhs.trim().trim_start_matches(['@', ':']).to_string();
                let val = eval_simple_routine_expr(rhs, &variables);
                variables.insert(var_name.clone(), val.clone());
                note = Some(format!("赋值 {var_name} = {val}"));
            }
        } else if let Some((lhs, rhs)) = stmt.split_once(":=") {
            // PL/pgSQL / Oracle `var := expr`
            let var_name = lhs
                .split_whitespace()
                .last()
                .unwrap_or("")
                .trim_start_matches(['@', ':'])
                .to_string();
            if !var_name.is_empty() && var_name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_') {
                let val = eval_simple_routine_expr(rhs, &variables);
                variables.insert(var_name.clone(), val.clone());
                note = Some(format!("赋值 {var_name} := {val}"));
            }
        } else if upper.starts_with("RAISE NOTICE") || upper.starts_with("DBMS_OUTPUT") {
            note = Some(format!("调试输出: {}", stmt.chars().take(120).collect::<String>()));
        } else if upper.starts_with("RETURN") {
            let expr = stmt[6..].trim();
            if !expr.is_empty() {
                let ret_val = eval_simple_routine_expr(expr, &variables);
                variables.insert("$return".to_string(), ret_val.clone());
                note = Some(format!("返回值: {ret_val}"));
            }
            status = "returned".to_string();
        } else if upper.starts_with("SELECT ") {
            // Execute live SELECT probe inside the rollback-guarded session if connected
            if let Some((ref profile, ref backend)) = resolved {
                let bound_sql = substitute_routine_vars_for_sql(&stmt, &variables);
                if validate_single_readonly_sql(&bound_sql, &profile.db_type).is_ok() {
                    match run_collect_rows_capped(backend, db_opt, &bound_sql, 5, 8).await {
                        Ok((cols, rows)) => {
                            if let Some(first) = rows.first() {
                                for col in cols.iter().take(6) {
                                    if let Some(v) = first.get(col) {
                                        variables.insert(col.clone(), value_to_display(v));
                                    }
                                }
                            }
                            note = Some(format!("实测查询返回 {} 行", rows.len()));
                        }
                        Err(err) => {
                            note = Some(format!(
                                "查询探针跳过: {}",
                                state.redactor.redact_text(&err)
                            ));
                        }
                    }
                }
            }
        } else if (upper.starts_with("INSERT ")
            || upper.starts_with("UPDATE ")
            || upper.starts_with("DELETE "))
            && dry_run
        {
            note = Some("干跑回滚保护模式：已记录 DML 步骤并将在结束时自动回滚".to_string());
        }

        frames.push(RoutineDebugFrameDto {
            step_index: idx + 1,
            line_number: line_no,
            statement: stmt,
            hit_breakpoint: hit_bp,
            call_stack: call_stack.clone(),
            variables: variables.clone(),
            elapsed_ms: step_started.elapsed().as_millis() as u64,
            status: status.clone(),
            output_note: note,
        });

        if status == "returned" {
            break;
        }
    }

    // Always roll back the savepoint & transaction on dry-run
    if let Some((ref _profile, ref backend)) = resolved {
        if dry_run {
            let (rtx, _rrx) = mpsc::channel::<QueryChunk>(2);
            let _ = backend
                .execute_query(
                    QueryReq {
                        database: db_opt.map(ToString::to_string),
                        sql: "ROLLBACK TO SAVEPOINT pacer_routine_dbg".to_string(),
                        limit: None,
                        query_id: None,
                        timeout_sec: Some(5),
                    },
                    rtx,
                )
                .await;
            if tx_opened_by_us {
                let _ = backend.rollback_transaction().await;
                let _ = backend.set_manual_transaction(prev_manual_mode).await;
            }
            dry_run_rolled_back = true;
        }
    }

    Ok(RoutineDebugResultDto {
        routine_name,
        dialect,
        engine_mode,
        dry_run_rolled_back,
        frames,
        final_variables: variables,
        warnings,
        duration_ms: started.elapsed().as_millis() as u64,
    })
}

// ============================================================================
// Command 4: Hardened Workspace Git Execution (`workspace_git_exec_cmd`)
// ============================================================================

#[cfg(target_os = "windows")]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_git_cmd(cmd: &mut std::process::Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_git_cmd(_cmd: &mut std::process::Command) {}

/// Validates a relative path passed to `git` commands (forbids `-` option injection and `..`).
pub fn validate_safe_git_target_path(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Git 目标路径不能为空".to_string());
    }
    if trimmed.starts_with('-') {
        return Err("安全限制：Git 文件路径禁止以 '-' 开头（防参数注入）".to_string());
    }
    if trimmed.chars().any(char::is_control) {
        return Err("安全限制：Git 文件路径包含非法控制字符".to_string());
    }
    let p = Path::new(trimmed);
    if p.is_absolute() || trimmed.starts_with('/') || trimmed.starts_with('\\') {
        return Err("安全限制：Git 文件路径必须为工作区内相对路径".to_string());
    }
    reject_traversal_components(p).map_err(|e| e.to_string())?;
    Ok(trimmed.to_string())
}

/// Validates a Git branch name strictly against option injection & shell metacharacters.
pub fn validate_safe_git_branch_name(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err("分支名称长度必须在 1~128 字符之间".to_string());
    }
    if trimmed.starts_with('-')
        || trimmed.starts_with('/')
        || trimmed.starts_with('.')
        || trimmed.ends_with('/')
        || trimmed.ends_with('.')
        || trimmed.ends_with(".lock")
        || trimmed.contains("..")
        || trimmed.contains("//")
        || trimmed.contains("@{")
    {
        return Err(format!("安全限制：非法或不安全的 Git 分支名 '{trimmed}'"));
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'/' | b'-'))
    {
        return Err(format!(
            "安全限制：Git 分支名仅允许英文字母、数字及 . _ / - ({trimmed})"
        ));
    }
    Ok(trimmed.to_string())
}

/// Parses `git status --porcelain=v1 -b` into `(branch, ahead, behind, files)`.
pub fn parse_git_status_detailed(output: &str) -> (String, usize, usize, Vec<GitFileStatusDto>) {
    let mut branch = "HEAD".to_string();
    let mut ahead = 0usize;
    let mut behind = 0usize;
    let mut files = Vec::new();

    for line in output.lines() {
        if let Some(hdr) = line.strip_prefix("## ") {
            let main_part = hdr.split("...").next().unwrap_or(hdr);
            let br = main_part
                .strip_prefix("No commits yet on ")
                .unwrap_or(main_part)
                .split_whitespace()
                .next()
                .unwrap_or("HEAD");
            branch = br.to_string();
            if let Some(bs) = hdr.find('[') {
                if let Some(be) = hdr[bs..].find(']') {
                    for part in hdr[bs + 1..bs + be].split(',') {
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
        let conflicted = matches!(
            (x, y),
            ('U', _) | (_, 'U') | ('A', 'A') | ('D', 'D')
        );
        let staged = x != ' ' && x != '?';
        files.push(GitFileStatusDto {
            path,
            index_status: x.to_string(),
            work_tree_status: y.to_string(),
            staged,
            conflicted,
        });
    }
    (branch, ahead, behind, files)
}

/// Parses `git log --graph --date=short --pretty=format:%x1f%H%x1f%h%x1f%P%x1f%an%x1f%ad%x1f%D%x1f%s`.
pub fn parse_git_log_graph_output(output: &str) -> Vec<GitCommitNodeDto> {
    let mut commits = Vec::new();
    for line in output.lines() {
        let Some(first_sep) = line.find('\x1f') else {
            continue;
        };
        let graph_line = line[..first_sep].to_string();
        let parts: Vec<&str> = line[first_sep + 1..].split('\x1f').collect();
        if parts.len() < 7 {
            continue;
        }
        let parents = parts[2]
            .split_whitespace()
            .map(ToString::to_string)
            .collect();
        let refs = parts[5]
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .collect();
        commits.push(GitCommitNodeDto {
            hash: parts[0].to_string(),
            short_hash: parts[1].to_string(),
            parents,
            author: parts[3].to_string(),
            date: parts[4].to_string(),
            subject: parts[6].to_string(),
            refs,
            graph_line,
        });
    }
    commits
}

/// Parses `git blame --line-porcelain -- <file>` output into structured `GitBlameLineDto` entries.
pub fn parse_git_blame_porcelain(output: &str) -> Vec<GitBlameLineDto> {
    let mut out = Vec::new();
    let mut cur_hash = String::new();
    let mut cur_line_no = 0usize;
    let mut cur_author = String::new();
    let mut cur_date = String::new();

    for line in output.lines() {
        if let Some(content) = line.strip_prefix('\t') {
            out.push(GitBlameLineDto {
                line_number: if cur_line_no == 0 {
                    out.len() + 1
                } else {
                    cur_line_no
                },
                commit_hash: cur_hash.clone(),
                author: cur_author.clone(),
                date: cur_date.clone(),
                content: content.to_string(),
            });
            continue;
        }
        if let Some(author) = line.strip_prefix("author ") {
            cur_author = author.trim().to_string();
        } else if let Some(ts_str) = line.strip_prefix("author-time ") {
            if let Ok(ts) = ts_str.trim().parse::<i64>() {
                cur_date = DateTime::<Utc>::from_timestamp(ts, 0)
                    .map(|dt| dt.format("%Y-%m-%d").to_string())
                    .unwrap_or_else(|| ts_str.trim().to_string());
            }
        } else {
            let parts: Vec<&str> = line.split_whitespace().collect();
            if parts.len() >= 3
                && parts[0].len() == 40
                && parts[0].bytes().all(|b| b.is_ascii_hexdigit())
            {
                cur_hash = parts[0].to_string();
                cur_line_no = parts[2].parse::<usize>().unwrap_or(out.len() + 1);
            }
        }
    }
    out
}

#[cfg(not(target_env = "ohos"))]
fn run_git_args(canon: &Path, args: &[&str]) -> Result<(bool, String, String), String> {
    let mut cmd = std::process::Command::new("git");
    cmd.arg("-C")
        .arg(canon)
        .args(args)
        .env("GIT_TERMINAL_PROMPT", "0");
    configure_hidden_git_cmd(&mut cmd);
    let output = cmd
        .output()
        .map_err(|e| format!("无法执行本机 git 命令: {e}"))?;
    let stdout = String::from_utf8_lossy(&output.stdout).into_owned();
    let stderr = String::from_utf8_lossy(&output.stderr).into_owned();
    Ok((output.status.success(), stdout, stderr))
}

pub async fn workspace_git_exec(
    state: &AppState,
    request: WorkspaceGitRequestDto,
) -> Result<WorkspaceGitResultDto, String> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (state, request);
        return Ok(WorkspaceGitResultDto {
            is_git_repo: false,
            current_branch: String::new(),
            ahead: 0,
            behind: 0,
            files: Vec::new(),
            branches: Vec::new(),
            commits: Vec::new(),
            blame_lines: Vec::new(),
            diff_text: String::new(),
            stdout: String::new(),
            summary: "当前运行平台不支持本地工作区 Git 命令行".to_string(),
        });
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let raw_dir = request.workspace_path.trim();
        if raw_dir.is_empty() {
            return Err("Git 工作区目录不能为空".to_string());
        }
        reject_traversal_components(Path::new(raw_dir)).map_err(|e| e.to_string())?;
        let canon = canonicalize_existing_path(Path::new(raw_dir)).map_err(|e| e.to_string())?;
        if !canon.is_dir() {
            return Err(format!("指定工作区路径不是有效目录: {raw_dir}"));
        }
        if let Ok(storage_canon) = canonicalize_existing_path(&state.storage_dir) {
            if canon == storage_canon {
                return Err("安全限制：禁止直接对内部状态根目录执行 Git 操作".to_string());
            }
        }

        let action = request.action.trim().to_ascii_lowercase();
        let safe_target = match request
            .target_path
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(p) => Some(validate_safe_git_target_path(p)?),
            None => None,
        };
        let safe_branch = match request
            .branch_name
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(b) => Some(validate_safe_git_branch_name(b)?),
            None => None,
        };
        let commit_msg = request
            .commit_message
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string);
        if let Some(ref m) = commit_msg {
            if m.contains('\0') {
                return Err("安全限制：提交说明包含非法 NUL 字符".to_string());
            }
        }
        let limit = request.limit.unwrap_or(40).clamp(1, 200);
        let redactor = Arc::clone(&state.redactor);

        tokio::task::spawn_blocking(move || -> Result<WorkspaceGitResultDto, String> {
            let (is_repo, st_out, _) =
                run_git_args(&canon, &["status", "--porcelain=v1", "-b"])?;
            if !is_repo {
                return Ok(WorkspaceGitResultDto {
                    is_git_repo: false,
                    current_branch: String::new(),
                    ahead: 0,
                    behind: 0,
                    files: Vec::new(),
                    branches: Vec::new(),
                    commits: Vec::new(),
                    blame_lines: Vec::new(),
                    diff_text: String::new(),
                    stdout: String::new(),
                    summary: "当前目录尚未初始化为 Git 仓库".to_string(),
                });
            }

            let (mut current_branch, mut ahead, mut behind, mut files) =
                parse_git_status_detailed(&st_out);
            let mut branches = Vec::new();
            let mut commits = Vec::new();
            let mut blame_lines = Vec::new();
            let mut diff_text = String::new();
            let mut stdout_acc = String::new();
            let summary: String;

            match action.as_str() {
                "status" => {
                    stdout_acc = st_out;
                    summary = format!(
                        "分支 {current_branch}（ahead {ahead} / behind {behind}），{} 个变更文件",
                        files.len()
                    );
                }
                "branches" => {
                    let (ok, out, err) =
                        run_git_args(&canon, &["branch", "--format=%(refname:short)"])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!("获取分支列表失败: {}", err.trim())));
                    }
                    branches = out
                        .lines()
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(ToString::to_string)
                        .collect();
                    stdout_acc = out;
                    summary = format!("当前分支 {current_branch}，共 {} 个本地分支", branches.len());
                }
                "checkout" => {
                    let br = safe_branch
                        .as_deref()
                        .ok_or_else(|| "切换分支需要提供 branchName".to_string())?;
                    let (ok, out, err) = run_git_args(&canon, &["checkout", br])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!(
                            "切换分支 {br} 失败: {}",
                            err.trim()
                        )));
                    }
                    stdout_acc = if out.trim().is_empty() { err } else { out };
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = format!("已切换至分支 {current_branch}");
                }
                "log_graph" => {
                    let lim_s = limit.to_string();
                    let (ok, out, err) = run_git_args(
                        &canon,
                        &[
                            "log",
                            "-n",
                            &lim_s,
                            "--graph",
                            "--date=short",
                            "--pretty=format:\x1f%H\x1f%h\x1f%P\x1f%an\x1f%ad\x1f%D\x1f%s",
                        ],
                    )?;
                    if !ok && !err.contains("does not have any commits") {
                        return Err(redactor.redact_text(&format!("读取提交图谱失败: {}", err.trim())));
                    }
                    commits = parse_git_log_graph_output(&out);
                    stdout_acc = out;
                    summary = format!("已加载 {} 条提交图谱记录", commits.len());
                }
                "blame" => {
                    let file = safe_target
                        .as_deref()
                        .ok_or_else(|| "执行 git blame 需要提供 targetPath".to_string())?;
                    let (ok, out, err) =
                        run_git_args(&canon, &["blame", "--line-porcelain", "--", file])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!(
                            "执行 git blame 失败: {}",
                            err.trim()
                        )));
                    }
                    blame_lines = parse_git_blame_porcelain(&out);
                    summary = format!("已解析 {file} 共 {} 行 Blame 追溯记录", blame_lines.len());
                }
                "diff" => {
                    let mut args = vec!["diff", "HEAD"];
                    if let Some(ref f) = safe_target {
                        args.push("--");
                        args.push(f.as_str());
                    }
                    let (ok, out, _) = run_git_args(&canon, &args)?;
                    diff_text = if ok && !out.trim().is_empty() {
                        out
                    } else {
                        let mut fb = vec!["diff"];
                        if let Some(ref f) = safe_target {
                            fb.push("--");
                            fb.push(f.as_str());
                        }
                        run_git_args(&canon, &fb)?.1
                    };
                    summary = format!("Diff 输出共 {} 字节", diff_text.len());
                }
                "stage" => {
                    let mut args = vec!["add"];
                    if let Some(ref f) = safe_target {
                        args.push("--");
                        args.push(f.as_str());
                    } else {
                        args.push("-A");
                    }
                    let (ok, out, err) = run_git_args(&canon, &args)?;
                    if !ok {
                        return Err(redactor.redact_text(&format!("暂存文件失败: {}", err.trim())));
                    }
                    stdout_acc = out;
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = "已暂存指定工作区改动".to_string();
                }
                "unstage" => {
                    let mut args = vec!["reset", "HEAD"];
                    if let Some(ref f) = safe_target {
                        args.push("--");
                        args.push(f.as_str());
                    }
                    let (ok, out, err) = run_git_args(&canon, &args)?;
                    if !ok {
                        // Fallback for repos without an initial commit yet (`git rm --cached`)
                        if let Some(ref f) = safe_target {
                            let (ok2, out2, err2) =
                                run_git_args(&canon, &["rm", "--cached", "--", f.as_str()])?;
                            if !ok2 {
                                return Err(redactor.redact_text(&format!(
                                    "取消暂存失败: {}",
                                    err2.trim()
                                )));
                            }
                            stdout_acc = out2;
                        } else {
                            return Err(redactor.redact_text(&format!(
                                "取消暂存失败: {}",
                                err.trim()
                            )));
                        }
                    } else {
                        stdout_acc = out;
                    }
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = "已取消暂存改动".to_string();
                }
                "commit" => {
                    let msg = commit_msg
                        .as_deref()
                        .ok_or_else(|| "执行提交需要提供 commitMessage".to_string())?;
                    if let Some(ref f) = safe_target {
                        let (a_ok, _, a_err) = run_git_args(&canon, &["add", "--", f.as_str()])?;
                        if !a_ok {
                            return Err(redactor.redact_text(&format!(
                                "提交前暂存失败: {}",
                                a_err.trim()
                            )));
                        }
                    }
                    let (ok, out, err) = run_git_args(&canon, &["commit", "-m", msg])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!(
                            "提交失败: {} {}",
                            err.trim(),
                            out.trim()
                        )));
                    }
                    stdout_acc = out;
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = "工作区改动已成功提交".to_string();
                }
                "pull" => {
                    let (ok, out, err) = run_git_args(&canon, &["pull", "--ff-only"])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!("拉取远端更新失败: {}", err.trim())));
                    }
                    stdout_acc = out;
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = format!("已拉取分支 {current_branch} 最新提交");
                }
                "push" => {
                    let (ok, out, err) = run_git_args(&canon, &["push"])?;
                    if !ok {
                        return Err(redactor.redact_text(&format!("推送至远端失败: {}", err.trim())));
                    }
                    stdout_acc = if out.trim().is_empty() { err } else { out };
                    if let Ok((true, refreshed, _)) =
                        run_git_args(&canon, &["status", "--porcelain=v1", "-b"])
                    {
                        (current_branch, ahead, behind, files) =
                            parse_git_status_detailed(&refreshed);
                    }
                    summary = format!("已推送分支 {current_branch} 至远端");
                }
                other => {
                    return Err(format!("不支持的 Git 操作类型: {other}"));
                }
            }

            Ok(WorkspaceGitResultDto {
                is_git_repo: true,
                current_branch: redactor.redact_text(&current_branch),
                ahead,
                behind,
                files,
                branches,
                commits,
                blame_lines,
                diff_text: redactor.redact_text(&diff_text),
                stdout: redactor.redact_text(&stdout_acc),
                summary: redactor.redact_text(&summary),
            })
        })
        .await
        .map_err(|e| format!("Git 工作区任务异常: {e}"))?
    }
}

// ============================================================================
// Command 5: MPP / Lakehouse / Search / Streaming / Time-Series Inspector
// ============================================================================

/// Validates a Kafka topic name or Elasticsearch index pattern strictly.
pub fn validate_safe_topic_or_index(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 249 {
        return Err("主题或索引名称长度必须在 1~249 字符之间".to_string());
    }
    if trimmed.contains("..")
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains('?')
        || trimmed.contains('#')
        || !trimmed
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-' | b'*' | b','))
    {
        return Err(format!("主题或索引名称包含非法字符: {trimmed}"));
    }
    Ok(trimmed.to_string())
}

/// Validates a time-series downsampling bucket interval (e.g. `10s`, `5m`, `1h`, `1d`).
pub fn validate_bucket_interval(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim().to_ascii_lowercase();
    if trimmed.is_empty() || trimmed.len() > 12 {
        return Err("降采样时间窗口格式无效（示例：10s / 5m / 1h / 1d）".to_string());
    }
    let split_idx = trimmed
        .bytes()
        .position(|b| !b.is_ascii_digit())
        .unwrap_or(trimmed.len());
    if split_idx == 0 || split_idx == trimmed.len() {
        return Err(format!("降采样时间窗口缺少数字或单位: {raw}"));
    }
    let num: u64 = trimmed[..split_idx]
        .parse()
        .map_err(|_| format!("降采样时间窗口数字非法: {raw}"))?;
    let unit = &trimmed[split_idx..];
    if num == 0 || !matches!(unit, "ms" | "s" | "m" | "h" | "d" | "w" | "y") {
        return Err(format!(
            "降采样时间窗口仅支持正整数与 ms/s/m/h/d/w/y 单位: {raw}"
        ));
    }
    Ok(trimmed)
}

/// Parses Snowflake, Databricks SQL, BigQuery, or Trino HTTPS REST SQL responses into tabular rows.
pub fn parse_cloud_warehouse_response(
    vendor: &str,
    body: &Value,
    limit: usize,
) -> Result<TabularRows, String> {
    let v_low = vendor.trim().to_ascii_lowercase();
    let cap = limit.clamp(1, 5_000);

    match v_low.as_str() {
        "snowflake" => {
            let cols: Vec<String> = body
                .get("resultSetMetaData")
                .and_then(|m| m.get("rowType"))
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .enumerate()
                        .map(|(i, c)| {
                            let name = c
                                .get("name")
                                .and_then(Value::as_str)
                                .unwrap_or("");
                            if name.is_empty() {
                                format!("col_{i}")
                            } else {
                                name.to_string()
                            }
                        })
                        .collect()
                })
                .unwrap_or_default();
            let raw_rows = body
                .get("data")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            let mut rows = Vec::with_capacity(raw_rows.len().min(cap));
            for r in raw_rows.into_iter().take(cap) {
                if let Some(arr) = r.as_array() {
                    let mut m = BTreeMap::new();
                    for (i, c) in cols.iter().enumerate() {
                        m.insert(c.clone(), arr.get(i).cloned().unwrap_or(Value::Null));
                    }
                    rows.push(m);
                }
            }
            Ok((cols, rows))
        }
        "databricks" => {
            let cols: Vec<String> = body
                .get("manifest")
                .and_then(|m| m.get("schema"))
                .and_then(|s| s.get("columns"))
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .enumerate()
                        .map(|(i, c)| {
                            c.get("name")
                                .and_then(Value::as_str)
                                .map(ToString::to_string)
                                .unwrap_or_else(|| format!("col_{i}"))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let raw_rows = body
                .get("result")
                .and_then(|r| r.get("data_array"))
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            let mut rows = Vec::with_capacity(raw_rows.len().min(cap));
            for r in raw_rows.into_iter().take(cap) {
                if let Some(arr) = r.as_array() {
                    let mut m = BTreeMap::new();
                    for (i, c) in cols.iter().enumerate() {
                        m.insert(c.clone(), arr.get(i).cloned().unwrap_or(Value::Null));
                    }
                    rows.push(m);
                }
            }
            Ok((cols, rows))
        }
        "bigquery" => {
            let cols: Vec<String> = body
                .get("schema")
                .and_then(|s| s.get("fields"))
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .enumerate()
                        .map(|(i, c)| {
                            c.get("name")
                                .and_then(Value::as_str)
                                .map(ToString::to_string)
                                .unwrap_or_else(|| format!("col_{i}"))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let raw_rows = body
                .get("rows")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            let mut rows = Vec::with_capacity(raw_rows.len().min(cap));
            for r in raw_rows.into_iter().take(cap) {
                if let Some(fields) = r.get("f").and_then(Value::as_array) {
                    let mut m = BTreeMap::new();
                    for (i, c) in cols.iter().enumerate() {
                        let v = fields
                            .get(i)
                            .and_then(|cell| cell.get("v"))
                            .cloned()
                            .unwrap_or(Value::Null);
                        m.insert(c.clone(), v);
                    }
                    rows.push(m);
                }
            }
            Ok((cols, rows))
        }
        "trino" => {
            let cols: Vec<String> = body
                .get("columns")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .enumerate()
                        .map(|(i, c)| {
                            c.get("name")
                                .and_then(Value::as_str)
                                .map(ToString::to_string)
                                .unwrap_or_else(|| format!("col_{i}"))
                        })
                        .collect()
                })
                .unwrap_or_default();
            let raw_rows = body
                .get("data")
                .and_then(Value::as_array)
                .cloned()
                .unwrap_or_default();
            let mut rows = Vec::with_capacity(raw_rows.len().min(cap));
            for r in raw_rows.into_iter().take(cap) {
                if let Some(arr) = r.as_array() {
                    let mut m = BTreeMap::new();
                    for (i, c) in cols.iter().enumerate() {
                        m.insert(c.clone(), arr.get(i).cloned().unwrap_or(Value::Null));
                    }
                    rows.push(m);
                }
            }
            Ok((cols, rows))
        }
        other => Err(format!("不支持的云数仓厂商类型: {other}")),
    }
}

/// Parses Kafka REST Proxy topic metadata & partition records payloads cleanly.
pub fn parse_kafka_rest_payload(
    body: &Value,
    limit: usize,
) -> (Vec<String>, Vec<RowMap>, Vec<RowMap>) {
    let cap = limit.clamp(1, 500);
    // 1. Array of topic names (`GET /topics`)
    if let Some(arr) = body.as_array() {
        if arr.iter().all(Value::is_string) {
            let rows: Vec<BTreeMap<String, Value>> = arr
                .iter()
                .take(cap)
                .map(|v| {
                    let mut m = BTreeMap::new();
                    m.insert("topic".to_string(), v.clone());
                    m
                })
                .collect();
            return (vec!["topic".to_string()], rows, Vec::new());
        }
        // 2. Array of consumed records (`[{ "topic", "partition", "offset", "key", "value" }]`)
        let cols = vec![
            "topic".to_string(),
            "partition".to_string(),
            "offset".to_string(),
            "key".to_string(),
            "value".to_string(),
        ];
        let mut rows = Vec::with_capacity(arr.len().min(cap));
        for item in arr.iter().take(cap) {
            let Some(obj) = item.as_object() else {
                continue;
            };
            let mut m = BTreeMap::new();
            for c in &cols {
                let v = obj.get(c).cloned().unwrap_or(Value::Null);
                let cell = match v {
                    Value::Object(_) | Value::Array(_) => Value::String(v.to_string()),
                    scalar => scalar,
                };
                m.insert(c.clone(), cell);
            }
            rows.push(m);
        }
        return (cols, rows, Vec::new());
    }

    // 3. Single topic detail object (`{ "name": "...", "partitions": [ { "partition": 0, "leader": 1, "replicas": [...] } ] }`)
    if let Some(parts) = body.get("partitions").and_then(Value::as_array) {
        let mut nodes = Vec::with_capacity(parts.len());
        for p in parts {
            let Some(obj) = p.as_object() else {
                continue;
            };
            let mut m = BTreeMap::new();
            m.insert(
                "partition".to_string(),
                obj.get("partition").cloned().unwrap_or(Value::Null),
            );
            m.insert(
                "leader".to_string(),
                obj.get("leader").cloned().unwrap_or(Value::Null),
            );
            let rep_count = obj
                .get("replicas")
                .and_then(Value::as_array)
                .map(|a| a.len())
                .unwrap_or(0);
            m.insert("replicaCount".to_string(), json!(rep_count));
            nodes.push(m);
        }
        return (
            vec![
                "partition".to_string(),
                "leader".to_string(),
                "replicaCount".to_string(),
            ],
            nodes.clone(),
            nodes,
        );
    }

    (Vec::new(), Vec::new(), Vec::new())
}

/// Builds a safe time-series downsampling query for InfluxDB (Flux / InfluxQL) or TDengine (`INTERVAL(...)`).
pub fn build_timeseries_downsample_query(
    vendor: &str,
    measurement_or_table: &str,
    bucket_interval: &str,
    raw_sql_or_dsl: Option<&str>,
    limit: usize,
) -> Result<String, String> {
    let interval = validate_bucket_interval(bucket_interval)?;
    let cap = limit.clamp(1, 5_000);
    if let Some(custom) = raw_sql_or_dsl.map(str::trim).filter(|s| !s.is_empty()) {
        return Ok(custom.to_string());
    }
    let target = validate_safe_topic_or_index(measurement_or_table)?;
    match vendor.trim().to_ascii_lowercase().as_str() {
        "influxdb_flux" | "flux" => Ok(format!(
            "from(bucket: \"{target}\") |> range(start: -24h) |> aggregateWindow(every: {interval}, fn: mean, createEmpty: false) |> limit(n: {cap})"
        )),
        "influxdb" | "influxql" => Ok(format!(
            "SELECT MEAN(*) FROM \"{target}\" WHERE time >= now() - 24h GROUP BY time({interval}) fill(none) LIMIT {cap}"
        )),
        _ => {
            // TDengine `INTERVAL(...)` downsampling query
            let q_tbl = format!("`{}`", target.replace('`', "``"));
            Ok(format!(
                "SELECT _wstart AS bucket_start, COUNT(*) AS sample_count FROM {q_tbl} INTERVAL({interval}) ORDER BY _wstart DESC LIMIT {cap}"
            ))
        }
    }
}

/// Parses TDengine REST (`/rest/sql`) or InfluxDB InfluxQL (`/query`) JSON responses into `(columns, rows)`.
pub fn parse_timeseries_rest_response(
    vendor: &str,
    body: &Value,
    limit: usize,
) -> Result<TabularRows, String> {
    let cap = limit.clamp(1, 5_000);
    // TDengine REST format: `{ "code": 0, "column_meta": [["ts", ...]], "data": [[...]] }`
    if let (Some(meta), Some(data)) = (
        body.get("column_meta").and_then(Value::as_array),
        body.get("data").and_then(Value::as_array),
    ) {
        let cols: Vec<String> = meta
            .iter()
            .enumerate()
            .map(|(i, c)| {
                c.as_array()
                    .and_then(|a| a.first())
                    .and_then(Value::as_str)
                    .map(ToString::to_string)
                    .unwrap_or_else(|| format!("col_{i}"))
            })
            .collect();
        let mut rows = Vec::with_capacity(data.len().min(cap));
        for r in data.iter().take(cap) {
            if let Some(arr) = r.as_array() {
                let mut m = BTreeMap::new();
                for (i, c) in cols.iter().enumerate() {
                    m.insert(c.clone(), arr.get(i).cloned().unwrap_or(Value::Null));
                }
                rows.push(m);
            }
        }
        return Ok((cols, rows));
    }

    // InfluxDB InfluxQL format: `{ "results": [{ "series": [{ "columns": [...], "values": [[...]] }] }] }`
    if let Some(series) = body
        .get("results")
        .and_then(Value::as_array)
        .and_then(|a| a.first())
        .and_then(|r| r.get("series"))
        .and_then(Value::as_array)
        .and_then(|s| s.first())
    {
        let cols: Vec<String> = series
            .get("columns")
            .and_then(Value::as_array)
            .map(|arr| {
                arr.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let values = series
            .get("values")
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default();
        let mut rows = Vec::with_capacity(values.len().min(cap));
        for r in values.into_iter().take(cap) {
            if let Some(arr) = r.as_array() {
                let mut m = BTreeMap::new();
                for (i, c) in cols.iter().enumerate() {
                    m.insert(c.clone(), arr.get(i).cloned().unwrap_or(Value::Null));
                }
                rows.push(m);
            }
        }
        return Ok((cols, rows));
    }

    Err(format!("未能识别 {vendor} 时序引擎的返回结果结构"))
}

fn attach_optional_auth(
    mut req: reqwest::RequestBuilder,
    auth_header: Option<&str>,
) -> reqwest::RequestBuilder {
    if let Some(auth) = auth_header.map(str::trim).filter(|s| !s.is_empty()) {
        if !auth.contains('\r') && !auth.contains('\n') {
            req = req.header("Authorization", auth);
        }
    }
    req
}

pub async fn mpp_lake_stream_inspect(
    state: &AppState,
    request: MppLakeStreamRequestDto,
) -> Result<MppLakeStreamResultDto, String> {
    let started = Instant::now();
    if let Some(ref auth) = request.auth_header {
        let t = auth.trim();
        if !t.is_empty() {
            state.redactor.register_secret(t);
        }
    }

    let mode = request.mode.trim().to_ascii_lowercase();
    let limit = request.limit.unwrap_or(200).clamp(1, 5_000);
    let vendor_hint = request
        .engine_vendor
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("auto")
        .to_ascii_lowercase();

    let http_client = reqwest::Client::builder()
        .timeout(Duration::from_secs(30))
        .connect_timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|e| format!("初始化 HTTP 客户端失败: {e}"))?;

    match mode.as_str() {
        "doris_starrocks_ops" => {
            let pid = request
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Doris / StarRocks 运维巡检需要提供 profileId".to_string())?;
            let (profile, backend) = state
                .resolve_backend_pub(pid, None)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            let vendor = if vendor_hint != "auto" {
                vendor_hint
            } else {
                profile.db_type.as_pacer_db_type().to_string()
            };
            let db_opt = request
                .db_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty());

            let mut shards_or_nodes = Vec::new();
            for (node_kind, probe_sql) in [
                ("FE", "SHOW FRONTENDS"),
                ("BE", "SHOW BACKENDS"),
            ] {
                if let Ok((_, rows)) = run_collect_rows_capped(&backend, db_opt, probe_sql, 200, 12).await {
                    for mut r in rows {
                        r.insert("nodeType".to_string(), Value::String(node_kind.to_string()));
                        shards_or_nodes.push(r);
                    }
                }
            }

            let mut jobs_or_policies = Vec::new();
            for (job_kind, job_sql) in [
                ("ROUTINE_LOAD", "SHOW ROUTINE LOAD"),
                ("MATERIALIZED_VIEW", "SHOW ALTER TABLE MATERIALIZED VIEW"),
                ("STREAM_LOAD", "SHOW STREAM LOAD"),
            ] {
                if let Ok((_, rows)) = run_collect_rows_capped(&backend, db_opt, job_sql, 100, 12).await {
                    for mut r in rows {
                        r.insert("jobKind".to_string(), Value::String(job_kind.to_string()));
                        jobs_or_policies.push(r);
                    }
                }
            }

            let (columns, rows) = if let Some(sql) = request
                .sql_or_dsl
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let clean = validate_single_readonly_sql(sql, &profile.db_type)?;
                run_collect_rows_capped(&backend, db_opt, &clean, limit, 20)
                    .await
                    .map_err(|e| state.redactor.redact_text(&e))?
            } else {
                let cols: Vec<String> = shards_or_nodes
                    .first()
                    .map(|r| r.keys().cloned().collect())
                    .unwrap_or_default();
                (cols, shards_or_nodes.clone())
            };

            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(MppLakeStreamResultDto {
                mode,
                vendor: vendor.clone(),
                summary: format!(
                    "{vendor} 集群巡检完成：发现 {} 个 FE/BE 节点、{} 个导入/物化视图作业（耗时 {}ms）",
                    shards_or_nodes.len(),
                    jobs_or_policies.len(),
                    duration_ms
                ),
                columns,
                rows,
                mapping_fields: Vec::new(),
                shards_or_nodes,
                jobs_or_policies,
                raw_json_preview: None,
                duration_ms,
            })
        }
        "cloud_warehouse_sql" => {
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "云数仓 SQL 探测需要提供 endpointUrl".to_string())?;
            let parsed_url = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed_url).await?;

            let raw_sql = request
                .sql_or_dsl
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "云数仓查询需要提供只读 SQL 语句".to_string())?;
            let clean_sql = validate_single_readonly_sql(raw_sql, &DbEngineType::PostgreSql)?;

            let vendor = if vendor_hint != "auto" {
                vendor_hint
            } else if raw_url.contains("snowflakecomputing.com") {
                "snowflake".to_string()
            } else if raw_url.contains("databricks") {
                "databricks".to_string()
            } else if raw_url.contains("bigquery") || raw_url.contains("googleapis.com") {
                "bigquery".to_string()
            } else {
                "trino".to_string()
            };

            let req_builder = match vendor.as_str() {
                "snowflake" => http_client
                    .post(parsed_url.as_str())
                    .header("Accept", "application/json")
                    .json(&json!({ "statement": clean_sql, "timeout": 30 })),
                "databricks" => http_client
                    .post(parsed_url.as_str())
                    .json(&json!({ "statement": clean_sql, "wait_timeout": "30s" })),
                "bigquery" => http_client
                    .post(parsed_url.as_str())
                    .json(&json!({ "query": clean_sql, "useLegacySql": false })),
                _ => http_client
                    .post(parsed_url.as_str())
                    .header("X-Trino-User", "pacer")
                    .body(clean_sql),
            };
            let resp = attach_optional_auth(req_builder, request.auth_header.as_deref())
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("请求云数仓失败: {e}")))?;
            if !resp.status().is_success() {
                let st = resp.status();
                let body_txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "云数仓 ({vendor}) 返回 HTTP {st}: {}",
                    body_txt.chars().take(240).collect::<String>()
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析云数仓响应 JSON 失败: {e}"))?;
            let (columns, rows) = parse_cloud_warehouse_response(&vendor, &body, limit)?;
            let preview = serde_json::to_string_pretty(&body)
                .ok()
                .map(|s| s.chars().take(4096).collect());
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(MppLakeStreamResultDto {
                mode,
                vendor: vendor.clone(),
                summary: format!(
                    "云数仓 ({vendor}) 查询完成，返回 {} 行（耗时 {}ms）",
                    rows.len(),
                    duration_ms
                ),
                columns,
                rows,
                mapping_fields: Vec::new(),
                shards_or_nodes: Vec::new(),
                jobs_or_policies: Vec::new(),
                raw_json_preview: preview,
                duration_ms,
            })
        }
        "elasticsearch_deep" => {
            let idx = request
                .index_or_topic
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("_all");
            if idx != "_all" {
                let _ = validate_safe_topic_or_index(idx)?;
            }

            if let Some(pid) = request
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let profile = state.get_profile_pub(pid)?;
                let direct = match &profile.mode {
                    ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d,
                    ConnectionMode::PacerManaged { .. } => {
                        return Err("当前连接为服务端纳管模式，请使用直连 ES 实例或提供 endpointUrl".to_string());
                    }
                };
                let pwd = state
                    .passwords
                    .read()
                    .ok()
                    .and_then(|g| g.get(pid).cloned());
                let es = ElasticsearchBackend::connect(direct, pwd.as_deref())
                    .await
                    .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

                let mapping_fields = es.fetch_mapping_field_paths(idx).await.unwrap_or_default();
                let shards = es.fetch_cat_shards(Some(idx)).await.unwrap_or_default();
                let ilms = es.fetch_ilm_explain(Some(idx)).await.unwrap_or_default();
                let (columns, rows, raw_preview) = if let Some(q) = request
                    .sql_or_dsl
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    let (c, r, raw) = es
                        .execute_sql_or_dsl(idx, q)
                        .await
                        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                    (c, r, Some(raw.chars().take(8192).collect()))
                } else {
                    (Vec::new(), Vec::new(), None)
                };
                let duration_ms = started.elapsed().as_millis() as u64;
                return Ok(MppLakeStreamResultDto {
                    mode,
                    vendor: "elasticsearch".to_string(),
                    summary: format!(
                        "Elasticsearch 深度探测完成：{} 个 Mapping 字段、{} 个分片、{} 条 ILM 策略、{} 行结果（耗时 {}ms）",
                        mapping_fields.len(),
                        shards.len(),
                        ilms.len(),
                        rows.len(),
                        duration_ms
                    ),
                    columns,
                    rows,
                    mapping_fields,
                    shards_or_nodes: shards,
                    jobs_or_policies: ilms,
                    raw_json_preview: raw_preview,
                    duration_ms,
                });
            }

            // Direct HTTPS endpoint mode (SSRF-hardened)
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Elasticsearch 深度探测需要提供 profileId 或 endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;
            let base = parsed.as_str().trim_end_matches('/');

            let mapping_url = if idx == "_all" {
                format!("{base}/_mapping")
            } else {
                format!("{base}/{idx}/_mapping")
            };
            let mapping_fields = match attach_optional_auth(
                http_client.get(&mapping_url),
                request.auth_header.as_deref(),
            )
            .send()
            .await
            {
                Ok(r) if r.status().is_success() => r
                    .json::<Value>()
                    .await
                    .map(|v| extract_es_mapping_field_paths(&v))
                    .unwrap_or_default(),
                _ => Vec::new(),
            };
            let shards = match attach_optional_auth(
                http_client.get(format!("{base}/_cat/shards?format=json")),
                request.auth_header.as_deref(),
            )
            .send()
            .await
            {
                Ok(r) if r.status().is_success() => r
                    .json::<Value>()
                    .await
                    .map(|v| parse_es_cat_shards(&v))
                    .unwrap_or_default(),
                _ => Vec::new(),
            };
            let ilms = match attach_optional_auth(
                http_client.get(format!("{base}/_all/_ilm/explain")),
                request.auth_header.as_deref(),
            )
            .send()
            .await
            {
                Ok(r) if r.status().is_success() => r
                    .json::<Value>()
                    .await
                    .map(|v| parse_es_ilm_explain(&v))
                    .unwrap_or_default(),
                _ => Vec::new(),
            };

            let (columns, rows, raw_preview) = if let Some(q) = request
                .sql_or_dsl
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let (url, body_str) = if q.starts_with('{') {
                    (format!("{base}/{idx}/_search"), q.to_string())
                } else {
                    (
                        format!("{base}/_sql?format=json"),
                        json!({ "query": q.trim_end_matches(';') }).to_string(),
                    )
                };
                let resp = attach_optional_auth(
                    http_client
                        .post(&url)
                        .header("Content-Type", "application/json")
                        .body(body_str),
                    request.auth_header.as_deref(),
                )
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("Elasticsearch 查询失败: {e}")))?;
                let val: Value = resp.json().await.unwrap_or(Value::Null);
                let (c, r) = es_json_to_table(&val);
                let prev = serde_json::to_string_pretty(&val)
                    .ok()
                    .map(|s| s.chars().take(8192).collect());
                (c, r, prev)
            } else {
                (Vec::new(), Vec::new(), None)
            };

            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(MppLakeStreamResultDto {
                mode,
                vendor: "elasticsearch".to_string(),
                summary: format!(
                    "Elasticsearch 探测完成：{} 字段、{} 分片、{} ILM 策略（耗时 {}ms）",
                    mapping_fields.len(),
                    shards.len(),
                    ilms.len(),
                    duration_ms
                ),
                columns,
                rows,
                mapping_fields,
                shards_or_nodes: shards,
                jobs_or_policies: ilms,
                raw_json_preview: raw_preview,
                duration_ms,
            })
        }
        "kafka_topic_browse" => {
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Kafka 主题浏览需要提供 REST Proxy endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;
            let base = parsed.as_str().trim_end_matches('/');

            let topic_opt = request
                .index_or_topic
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty());
            let target_url = if let Some(topic) = topic_opt {
                let safe_topic = validate_safe_topic_or_index(topic)?;
                format!("{base}/topics/{safe_topic}")
            } else {
                format!("{base}/topics")
            };

            let resp = attach_optional_auth(
                http_client
                    .get(&target_url)
                    .header("Accept", "application/vnd.kafka.v2+json, application/json"),
                request.auth_header.as_deref(),
            )
            .send()
            .await
            .map_err(|e| state.redactor.redact_text(&format!("请求 Kafka REST Proxy 失败: {e}")))?;
            if !resp.status().is_success() {
                return Err(format!("Kafka REST Proxy 返回 HTTP {}", resp.status()));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析 Kafka REST 响应失败: {e}"))?;
            let (columns, rows, shards_or_nodes) = parse_kafka_rest_payload(&body, limit);
            let preview = serde_json::to_string_pretty(&body)
                .ok()
                .map(|s| s.chars().take(4096).collect());
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(MppLakeStreamResultDto {
                mode,
                vendor: "kafka".to_string(),
                summary: format!(
                    "Kafka REST 探测完成：返回 {} 条记录 / {} 个分区（耗时 {}ms）",
                    rows.len(),
                    shards_or_nodes.len(),
                    duration_ms
                ),
                columns,
                rows,
                mapping_fields: Vec::new(),
                shards_or_nodes,
                jobs_or_policies: Vec::new(),
                raw_json_preview: preview,
                duration_ms,
            })
        }
        "timeseries_downsample" => {
            let interval = request
                .bucket_interval
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("5m");
            let vendor = if vendor_hint != "auto" {
                vendor_hint
            } else {
                "tdengine".to_string()
            };
            let target_metric = request
                .index_or_topic
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("metrics");
            let query_text = build_timeseries_downsample_query(
                &vendor,
                target_metric,
                interval,
                request.sql_or_dsl.as_deref(),
                limit,
            )?;

            if let Some(pid) = request
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let (profile, backend) = state
                    .resolve_backend_pub(pid, None)
                    .await
                    .map_err(|e| state.redactor.redact_text(&e))?;
                let clean = validate_single_readonly_sql(&query_text, &profile.db_type)?;
                let (columns, rows) =
                    run_collect_rows_capped(&backend, request.db_name.as_deref(), &clean, limit, 20)
                        .await
                        .map_err(|e| state.redactor.redact_text(&e))?;
                let duration_ms = started.elapsed().as_millis() as u64;
                return Ok(MppLakeStreamResultDto {
                    mode,
                    vendor: vendor.clone(),
                    summary: format!(
                        "时序降采样 ({vendor}, window={interval}) 完成，返回 {} 个聚合桶（耗时 {}ms）",
                        rows.len(),
                        duration_ms
                    ),
                    columns,
                    rows,
                    mapping_fields: Vec::new(),
                    shards_or_nodes: Vec::new(),
                    jobs_or_policies: Vec::new(),
                    raw_json_preview: None,
                    duration_ms,
                });
            }

            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "时序降采样查询需要提供 profileId 或 endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;

            let req_builder = if vendor.starts_with("influx") {
                http_client
                    .post(parsed.as_str())
                    .header("Content-Type", "application/vnd.flux")
                    .body(query_text)
            } else {
                http_client.post(parsed.as_str()).body(query_text)
            };
            let resp = attach_optional_auth(req_builder, request.auth_header.as_deref())
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("时序引擎请求失败: {e}")))?;
            if !resp.status().is_success() {
                return Err(format!("时序引擎 ({vendor}) 返回 HTTP {}", resp.status()));
            }
            let body: Value = resp.json().await.unwrap_or(Value::Null);
            let (columns, rows) = parse_timeseries_rest_response(&vendor, &body, limit)?;
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(MppLakeStreamResultDto {
                mode,
                vendor: vendor.clone(),
                summary: format!(
                    "时序降采样 ({vendor}, window={interval}) 完成，返回 {} 个数据桶（耗时 {}ms）",
                    rows.len(),
                    duration_ms
                ),
                columns,
                rows,
                mapping_fields: Vec::new(),
                shards_or_nodes: Vec::new(),
                jobs_or_policies: Vec::new(),
                raw_json_preview: serde_json::to_string_pretty(&body)
                    .ok()
                    .map(|s| s.chars().take(4096).collect()),
                duration_ms,
            })
        }
        other => Err(format!("不支持的多引擎探测模式: {other}")),
    }
}

// ============================================================================
// Commands 6 & 7: Parallel Chunked Backup & Selective Table Restore (`.pacer-bk`)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct BackupArchiveManifest {
    format: String,
    version: u32,
    engine: String,
    db_name: String,
    created_at: String,
    compressed: bool,
    tables: Vec<ParallelBackupTableDigestDto>,
}

fn sanitize_backup_filename_stem(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if ch.is_ascii_alphanumeric() || ch == '_' || ch == '-' {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    let trimmed = out.trim_matches('_');
    if trimmed.is_empty() {
        "table".to_string()
    } else {
        trimmed.chars().take(80).collect()
    }
}

pub async fn parallel_chunked_backup(
    state: &AppState,
    request: ParallelBackupRequestDto,
) -> Result<ParallelBackupResultDto, String> {
    let started = Instant::now();
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err("ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止本地明文备份导出".to_string());
    }

    let raw_out_dir = request.output_dir.trim();
    if raw_out_dir.is_empty() {
        return Err("并行备份输出目录不能为空".to_string());
    }
    reject_traversal_components(Path::new(raw_out_dir)).map_err(|e| e.to_string())?;

    // Validate optional presigned upload URL BEFORE doing heavy backup I/O
    let validated_upload_url = match request
        .presigned_upload_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(raw_url) => {
            state.redactor.register_secret(raw_url);
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;
            Some(parsed)
        }
        None => None,
    };

    let safe_db = sanitize_backup_filename_stem(&request.db_name);
    let stamp = Local::now().format("%Y%m%d_%H%M%S");
    let archive_name = format!("{safe_db}_{stamp}.pacer-bk");
    let candidate_manifest = Path::new(raw_out_dir).join(&archive_name).join("manifest.json");
    let manifest_path = state.validate_write_path_pub(&candidate_manifest.to_string_lossy())?;
    let archive_dir = manifest_path
        .parent()
        .ok_or_else(|| "无法确定备份归档目录".to_string())?
        .to_path_buf();
    std::fs::create_dir_all(&archive_dir)
        .map_err(|e| format!("创建并行备份目录失败: {e}"))?;

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = profile.db_type.clone();
    let listed = backend
        .list_tables(&request.db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let target_tables: Vec<String> = if request.tables.is_empty() {
        listed
            .into_iter()
            .filter(|t| {
                !t.table_type
                    .as_deref()
                    .is_some_and(|tt| tt.to_ascii_uppercase().contains("VIEW"))
            })
            .map(|t| t.name)
            .collect()
    } else {
        let mut out = Vec::new();
        for req_t in &request.tables {
            if let Some(found) = listed
                .iter()
                .find(|t| t.name.eq_ignore_ascii_case(req_t.trim()))
            {
                out.push(found.name.clone());
            } else {
                return Err(format!("备份目标表不存在: {req_t}"));
            }
        }
        out
    };

    if target_tables.is_empty() {
        return Err("未找到可备份的目标数据表".to_string());
    }

    let concurrency = request.concurrency.unwrap_or(4).clamp(1, 8);
    let chunk_rows = request.chunk_rows.unwrap_or(2_000).clamp(100, 50_000);
    let compress = request.compress_gzip.unwrap_or(true);
    let sem = Arc::new(Semaphore::new(concurrency));
    let mut join_set: JoinSet<Result<(usize, ParallelBackupTableDigestDto), String>> = JoinSet::new();

    for (idx, table_name) in target_tables.into_iter().enumerate() {
        let permit_sem = Arc::clone(&sem);
        let bk_backend = Arc::clone(&backend);
        let db_name = request.db_name.clone();
        let eng = engine.clone();
        let arch_dir = archive_dir.clone();

        join_set.spawn(async move {
            let _permit = permit_sem
                .acquire_owned()
                .await
                .map_err(|e| format!("并行备份信号量异常: {e}"))?;
            let t_start = Instant::now();
            let ddl = bk_backend.get_table_ddl(&db_name, &table_name).await.ok();
            let q_tbl = quote_table(&db_name, &table_name, &eng);
            let max_rows = chunk_rows.saturating_mul(20).min(200_000);
            let select_sql = match eng {
                DbEngineType::SqlServer => format!("SELECT TOP ({max_rows}) * FROM {q_tbl}"),
                DbEngineType::Oracle | DbEngineType::Dameng => {
                    format!("SELECT * FROM {q_tbl} WHERE ROWNUM <= {max_rows}")
                }
                _ => format!("SELECT * FROM {q_tbl} LIMIT {max_rows}"),
            };
            let db_opt = if db_name.trim().is_empty() {
                None
            } else {
                Some(db_name.as_str())
            };
            let (cols, rows) =
                run_collect_rows_capped(&bk_backend, db_opt, &select_sql, max_rows, 120).await?;

            let mut ndjson = Vec::with_capacity(rows.len().saturating_mul(128) + 256);
            let meta_line = json!({
                "_meta": {
                    "table": table_name,
                    "columns": cols,
                    "ddl": ddl,
                    "chunkRows": chunk_rows,
                }
            });
            ndjson.extend_from_slice(meta_line.to_string().as_bytes());
            ndjson.push(b'\n');
            for row in &rows {
                let encoded = serde_json::to_string(row)
                    .map_err(|e| format!("序列化表 {table_name} 行数据失败: {e}"))?;
                ndjson.extend_from_slice(encoded.as_bytes());
                ndjson.push(b'\n');
            }

            let stem = sanitize_backup_filename_stem(&table_name);
            let (file_name, payload_bytes) = if compress {
                let inner_name = format!("{stem}.ndjson");
                let zipped = zip_compress_single_entry(&inner_name, &ndjson)
                    .map_err(|e| format!("压缩表 {table_name} 备份分片失败: {e}"))?;
                (format!("{idx:03}_{stem}.ndjson.zip"), zipped)
            } else {
                (format!("{idx:03}_{stem}.ndjson"), ndjson)
            };

            let digest_hex = sha256_hex(&payload_bytes);
            let bytes_written = payload_bytes.len() as u64;
            let file_path = arch_dir.join(&file_name);
            tokio::task::spawn_blocking(move || std::fs::write(&file_path, &payload_bytes))
                .await
                .map_err(|e| format!("写入分片任务异常: {e}"))?
                .map_err(|e| format!("写入备份分片 {file_name} 失败: {e}"))?;

            Ok((
                idx,
                ParallelBackupTableDigestDto {
                    table_name,
                    file_name,
                    row_count: rows.len(),
                    bytes_written,
                    sha256: digest_hex,
                    duration_ms: t_start.elapsed().as_millis() as u64,
                },
            ))
        });
    }

    let mut indexed_digests = Vec::new();
    while let Some(res) = join_set.join_next().await {
        indexed_digests.push(res.map_err(|e| format!("并行备份任务异常: {e}"))??);
    }
    indexed_digests.sort_by_key(|(idx, _)| *idx);
    let table_digests: Vec<ParallelBackupTableDigestDto> =
        indexed_digests.into_iter().map(|(_, d)| d).collect();

    let manifest = BackupArchiveManifest {
        format: "pacer-bk".to_string(),
        version: 1,
        engine: engine.as_pacer_db_type().to_string(),
        db_name: request.db_name.clone(),
        created_at: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
        compressed: compress,
        tables: table_digests.clone(),
    };
    let manifest_bytes = serde_json::to_vec_pretty(&manifest)
        .map_err(|e| format!("序列化 manifest.json 失败: {e}"))?;
    std::fs::write(&manifest_path, &manifest_bytes)
        .map_err(|e| format!("写入 manifest.json 失败: {e}"))?;

    let mut uploaded_remote = false;
    if let Some(upload_url) = validated_upload_url {
        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(60))
            .connect_timeout(Duration::from_secs(10))
            .redirect(reqwest::redirect::Policy::none())
            .build()
            .map_err(|e| format!("初始化对象存储上传客户端失败: {e}"))?;
        let resp = client
            .put(upload_url.as_str())
            .header("Content-Type", "application/json")
            .body(manifest_bytes)
            .send()
            .await
            .map_err(|e| state.redactor.redact_text(&format!("预签名 URL 上传失败: {e}")))?;
        if !resp.status().is_success() {
            return Err(format!("预签名 URL 上传返回 HTTP {}", resp.status()));
        }
        uploaded_remote = true;
    }

    let total_tables = table_digests.len();
    let total_rows: usize = table_digests.iter().map(|t| t.row_count).sum();
    let total_bytes: u64 = table_digests.iter().map(|t| t.bytes_written).sum();
    let duration_ms = started.elapsed().as_millis() as u64;
    let disp_dir = display_clean_path(&archive_dir);
    let disp_manifest = display_clean_path(&manifest_path);

    Ok(ParallelBackupResultDto {
        archive_dir: disp_dir,
        manifest_path: disp_manifest,
        total_tables,
        total_rows,
        total_bytes,
        tables: table_digests,
        uploaded_remote,
        duration_ms,
        summary: format!(
            "并行分片备份完成（并发={concurrency}）：{total_tables} 张表、共 {total_rows} 行 ({total_bytes} B，耗时 {duration_ms}ms)"
        ),
    })
}

pub async fn selective_table_restore(
    state: &AppState,
    request: SelectiveRestoreRequestDto,
) -> Result<SelectiveRestoreResultDto, String> {
    let started = Instant::now();
    let dry_run = request.dry_run.unwrap_or(false);
    let truncate_before = request.truncate_before_restore.unwrap_or(false);

    let manifest_path = state.validate_read_path(&request.manifest_path)?;
    let archive_dir = manifest_path
        .parent()
        .ok_or_else(|| "无法定位备份清单所在目录".to_string())?;
    let raw_manifest = std::fs::read_to_string(&manifest_path)
        .map_err(|e| format!("读取备份清单 manifest.json 失败: {e}"))?;
    let manifest: BackupArchiveManifest = serde_json::from_str(&raw_manifest)
        .map_err(|e| format!("解析备份清单 manifest.json 失败: {e}"))?;
    if manifest.format != "pacer-bk" {
        return Err(format!("不支持的备份归档格式: {}", manifest.format));
    }

    let selected_entries: Vec<ParallelBackupTableDigestDto> = if request.tables.is_empty() {
        manifest.tables.clone()
    } else {
        let mut list = Vec::new();
        for req_t in &request.tables {
            let found = manifest
                .tables
                .iter()
                .find(|e| e.table_name.eq_ignore_ascii_case(req_t.trim()))
                .ok_or_else(|| format!("备份清单中未找到目标表: {req_t}"))?;
            list.push(found.clone());
        }
        list
    };
    if selected_entries.is_empty() {
        return Err("未选择需要恢复的数据表".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if !dry_run && is_profile_read_only(&profile) {
        return Err("当前连接处于只读模式，禁止执行真实恢复写入（可启用 dryRun 进行校验预演）".to_string());
    }
    let engine = &profile.db_type;
    let db_opt = if request.db_name.trim().is_empty() {
        None
    } else {
        Some(request.db_name.as_str())
    };

    let existing_tables: HashSet<String> = backend
        .list_tables(&request.db_name)
        .await
        .unwrap_or_default()
        .into_iter()
        .map(|t| t.name.to_ascii_lowercase())
        .collect();

    let mut restored_tables = Vec::with_capacity(selected_entries.len());
    let mut total_rows_restored = 0usize;
    let mut warnings = Vec::new();

    for entry in selected_entries {
        if entry.file_name.contains('/')
            || entry.file_name.contains('\\')
            || entry.file_name.contains("..")
        {
            return Err(format!(
                "安全限制：备份清单包含非法分片文件名 '{}'",
                entry.file_name
            ));
        }
        let chunk_path = archive_dir.join(&entry.file_name);
        let raw_bytes = std::fs::read(&chunk_path)
            .map_err(|e| format!("读取备份分片 {} 失败: {e}", entry.file_name))?;

        // Mandatory SHA-256 integrity verification BEFORE parsing or executing anything
        let actual_sha = sha256_hex(&raw_bytes);
        if !actual_sha.eq_ignore_ascii_case(&entry.sha256) {
            return Err(format!(
                "备份完整性校验失败（表 {}）：期望 SHA-256 {}，实际 {}",
                entry.table_name, entry.sha256, actual_sha
            ));
        }

        // Auto-detect ZIP / GZIP / raw NDJSON
        let plain_bytes = if raw_bytes.starts_with(&[0x50, 0x4B, 0x03, 0x04]) {
            zip_decompress_single_entry(&raw_bytes, None, MAX_BACKUP_CHUNK_FILE_BYTES)
                .map_err(|e| format!("解压表 {} 的 ZIP 分片失败: {e}", entry.table_name))?
                .1
        } else if raw_bytes.len() >= 18
            && raw_bytes[0] == 0x1F
            && raw_bytes[1] == 0x8B
            && raw_bytes[2] == 0x08
        {
            gzip_decompress(&raw_bytes)
                .map_err(|e| format!("解压表 {} 的 GZIP 分片失败: {e}", entry.table_name))?
        } else {
            raw_bytes
        };

        let text = String::from_utf8(plain_bytes)
            .map_err(|e| format!("解码表 {} 分片文本失败: {e}", entry.table_name))?;
        let mut columns: Vec<String> = Vec::new();
        let mut ddl: Option<String> = None;
        let mut rows: Vec<BTreeMap<String, Value>> = Vec::new();

        for (line_idx, line) in text.lines().enumerate() {
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            let val: Value = serde_json::from_str(trimmed).map_err(|e| {
                format!(
                    "解析表 {} 分片第 {} 行失败: {e}",
                    entry.table_name,
                    line_idx + 1
                )
            })?;
            if line_idx == 0 {
                if let Some(meta) = val.get("_meta") {
                    columns = meta
                        .get("columns")
                        .and_then(Value::as_array)
                        .map(|a| {
                            a.iter()
                                .filter_map(Value::as_str)
                                .map(ToString::to_string)
                                .collect()
                        })
                        .unwrap_or_default();
                    ddl = meta
                        .get("ddl")
                        .and_then(Value::as_str)
                        .map(ToString::to_string);
                    continue;
                }
            }
            if let Some(obj) = val.as_object() {
                if columns.is_empty() {
                    columns = obj.keys().cloned().collect();
                }
                let row: BTreeMap<String, Value> =
                    obj.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
                rows.push(row);
            }
        }

        if dry_run {
            restored_tables.push(entry.table_name);
            total_rows_restored += rows.len();
            continue;
        }

        let q_tbl = quote_table(&request.db_name, &entry.table_name, engine);
        let mut restored_via_script_session = false;
        if existing_tables.contains(&entry.table_name.to_ascii_lowercase()) && truncate_before {
            if let Ok(Some(mut sess)) = backend.open_script_session(db_opt, None).await {
                let (fk_off, fk_on, clear_sql) = match engine {
                    DbEngineType::Sqlite => (
                        Some("PRAGMA foreign_keys = OFF;"),
                        Some("PRAGMA foreign_keys = ON;"),
                        format!("DELETE FROM {q_tbl};"),
                    ),
                    DbEngineType::MySql
                    | DbEngineType::MariaDb
                    | DbEngineType::TiDb
                    | DbEngineType::OceanBase => (
                        Some("SET FOREIGN_KEY_CHECKS = 0;"),
                        Some("SET FOREIGN_KEY_CHECKS = 1;"),
                        format!("TRUNCATE TABLE {q_tbl};"),
                    ),
                    _ => (None, None, format!("TRUNCATE TABLE {q_tbl};")),
                };
                if let Some(off_sql) = fk_off {
                    let _ = sess.execute_statement(off_sql).await;
                }
                let exec_res: Result<usize, String> = async {
                    sess.execute_statement(&clear_sql)
                        .await
                        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                    let mut inserted = 0usize;
                    if !columns.is_empty() && !rows.is_empty() {
                        let quoted_cols = columns
                            .iter()
                            .map(|c| quote_ident(c, engine))
                            .collect::<Vec<_>>()
                            .join(", ");
                        for chunk in rows.chunks(100) {
                            let mut tuples = Vec::with_capacity(chunk.len());
                            for r in chunk {
                                let vals = columns
                                    .iter()
                                    .map(|c| sql_literal(r.get(c).unwrap_or(&Value::Null), engine))
                                    .collect::<Vec<_>>()
                                    .join(", ");
                                tuples.push(format!("({vals})"));
                            }
                            let ins_sql = format!(
                                "INSERT INTO {q_tbl} ({quoted_cols}) VALUES {};",
                                tuples.join(", ")
                            );
                            sess.execute_statement(&ins_sql)
                                .await
                                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                            inserted += chunk.len();
                        }
                    }
                    Ok(inserted)
                }
                .await;
                if let Some(on_sql) = fk_on {
                    let _ = sess.execute_statement(on_sql).await;
                }
                total_rows_restored += exec_res?;
                restored_via_script_session = true;
            }
        }

        if restored_via_script_session {
            restored_tables.push(entry.table_name);
            continue;
        }

        if !existing_tables.contains(&entry.table_name.to_ascii_lowercase()) {
            if let Some(ref create_ddl) = ddl {
                let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
                if let Err(err) = backend
                    .execute_query(
                        QueryReq {
                            database: db_opt.map(ToString::to_string),
                            sql: create_ddl.clone(),
                            limit: None,
                            query_id: None,
                            timeout_sec: Some(30),
                        },
                        tx,
                    )
                    .await
                {
                    warnings.push(format!(
                        "自动建表 {} 失败（继续尝试写入）: {}",
                        entry.table_name,
                        state.redactor.redact_text(&err.to_string())
                    ));
                }
            }
        } else if truncate_before {
            let clear_sql = match engine {
                DbEngineType::Sqlite => format!("DELETE FROM {q_tbl};"),
                _ => format!("TRUNCATE TABLE {q_tbl};"),
            };
            let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
            let sum = backend
                .execute_query(
                    QueryReq {
                        database: db_opt.map(ToString::to_string),
                        sql: clear_sql,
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
                    sum.error_message
                        .as_deref()
                        .unwrap_or("清空目标表数据失败"),
                ));
            }
        }

        if !columns.is_empty() && !rows.is_empty() {
            let quoted_cols = columns
                .iter()
                .map(|c| quote_ident(c, engine))
                .collect::<Vec<_>>()
                .join(", ");
            for chunk in rows.chunks(100) {
                let mut tuples = Vec::with_capacity(chunk.len());
                for r in chunk {
                    let vals = columns
                        .iter()
                        .map(|c| sql_literal(r.get(c).unwrap_or(&Value::Null), engine))
                        .collect::<Vec<_>>()
                        .join(", ");
                    tuples.push(format!("({vals})"));
                }
                let ins_sql = format!(
                    "INSERT INTO {q_tbl} ({quoted_cols}) VALUES {};",
                    tuples.join(", ")
                );
                let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
                let sum = backend
                    .execute_query(
                        QueryReq {
                            database: db_opt.map(ToString::to_string),
                            sql: ins_sql,
                            limit: None,
                            query_id: None,
                            timeout_sec: Some(60),
                        },
                        tx,
                    )
                    .await
                    .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                if !sum.success {
                    return Err(state.redactor.redact_text(
                        sum.error_message
                            .as_deref()
                            .unwrap_or("恢复写入数据批次失败"),
                    ));
                }
                total_rows_restored += chunk.len();
            }
        }
        restored_tables.push(entry.table_name);
    }

    let duration_ms = started.elapsed().as_millis() as u64;
    let mode_label = if dry_run { "SHA-256 校验预演" } else { "精准单表恢复" };
    let summary = format!(
        "{mode_label}完成：SHA-256 全部通过，共处理 {} 张表 / {} 行（耗时 {}ms）",
        restored_tables.len(),
        total_rows_restored,
        duration_ms
    );

    Ok(SelectiveRestoreResultDto {
        restored_tables,
        total_rows_restored,
        verified_checksums: true,
        dry_run,
        warnings,
        duration_ms,
        summary,
    })
}

// ============================================================================
// Command 8: Heterogeneous SQL Notebook Pipeline with In-Memory Chaining
// ============================================================================

fn sanitize_notebook_alias(raw: &str, idx: usize) -> String {
    let trimmed = raw.trim();
    let mut out = String::with_capacity(trimmed.len());
    for ch in trimmed.chars() {
        if ch.is_ascii_alphanumeric() || ch == '_' {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    let clean = out.trim_matches('_');
    if clean.is_empty() || clean.as_bytes()[0].is_ascii_digit() {
        format!("cell_{}", idx + 1)
    } else {
        clean.chars().take(64).collect()
    }
}

fn infer_nb_col_type(col: &str, rows: &[BTreeMap<String, Value>]) -> &'static str {
    let mut saw = false;
    let mut all_int = true;
    let mut all_real = true;
    for r in rows.iter().take(300) {
        let v = r.get(col).unwrap_or(&Value::Null);
        if v.is_null() {
            continue;
        }
        saw = true;
        match v {
            Value::Number(n) => {
                if n.as_i64().is_none() {
                    all_int = false;
                }
            }
            Value::Bool(_) => {}
            Value::String(s) => {
                let t = s.trim();
                if t.parse::<i64>().is_ok() && !(t.len() > 1 && t.starts_with('0')) {
                    // integer
                } else if t.parse::<f64>().is_ok_and(|f| f.is_finite())
                    && !(t.len() > 1 && t.starts_with('0') && !t.starts_with("0."))
                {
                    all_int = false;
                } else {
                    all_int = false;
                    all_real = false;
                    break;
                }
            }
            _ => {
                all_int = false;
                all_real = false;
                break;
            }
        }
    }
    if !saw {
        "TEXT"
    } else if all_int {
        "INTEGER"
    } else if all_real {
        "REAL"
    } else {
        "TEXT"
    }
}

fn nb_sqlite_literal(val: &Value, col_ty: &str) -> String {
    match val {
        Value::Null => "NULL".to_string(),
        Value::Bool(b) => if *b { "1" } else { "0" }.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => {
            let t = s.trim();
            match col_ty {
                "INTEGER" if t.parse::<i64>().is_ok() => t.to_string(),
                "REAL" if t.parse::<f64>().is_ok_and(|f| f.is_finite()) => t.to_string(),
                _ => format!("'{}'", s.replace('\'', "''")),
            }
        }
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

fn extract_nb_sqlite_cell(row: &sqlx::sqlite::SqliteRow, idx: usize) -> Value {
    let Ok(raw_ref) = row.try_get_raw(idx) else {
        return Value::Null;
    };
    if raw_ref.is_null() {
        return Value::Null;
    }
    let ty = raw_ref.type_info().name().to_ascii_uppercase();
    match ty.as_str() {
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
    Value::Null
}

async fn materialize_notebook_cell_table(
    pool: &sqlx::SqlitePool,
    alias: &str,
    columns: &[String],
    rows: &[BTreeMap<String, Value>],
) -> Result<(), String> {
    let q_tbl = format!("\"{}\"", alias.replace('"', "\"\""));
    let _ = pool.execute("PRAGMA query_only = OFF;").await;
    let drop_sql = format!("DROP TABLE IF EXISTS {q_tbl};");
    pool.execute(drop_sql.as_str())
        .await
        .map_err(|e| format!("清理内存单元表 {alias} 失败: {e}"))?;

    let eff_cols: Vec<String> = if !columns.is_empty() {
        columns.to_vec()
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

    let types: Vec<&'static str> = eff_cols
        .iter()
        .map(|c| infer_nb_col_type(c, rows))
        .collect();
    let col_defs: Vec<String> = safe_cols
        .iter()
        .zip(types.iter())
        .map(|(c, ty)| format!("\"{}\" {ty}", c.replace('"', "\"\"")))
        .collect();
    let create_sql = format!("CREATE TABLE {q_tbl} ({});", col_defs.join(", "));
    pool.execute(create_sql.as_str())
        .await
        .map_err(|e| format!("物化单元表 {alias} 失败: {e}"))?;

    if !rows.is_empty() {
        let col_list = safe_cols
            .iter()
            .map(|c| format!("\"{}\"", c.replace('"', "\"\"")))
            .collect::<Vec<_>>()
            .join(", ");
        let mut tx = pool
            .begin()
            .await
            .map_err(|e| format!("开启单元表写入事务失败: {e}"))?;
        for chunk in rows.chunks(200) {
            let mut tuples = Vec::with_capacity(chunk.len());
            for r in chunk {
                let vals: Vec<String> = eff_cols
                    .iter()
                    .zip(types.iter())
                    .map(|(orig_col, ty)| nb_sqlite_literal(r.get(orig_col).unwrap_or(&Value::Null), ty))
                    .collect();
                tuples.push(format!("({})", vals.join(", ")));
            }
            let ins = format!("INSERT INTO {q_tbl} ({col_list}) VALUES {};", tuples.join(", "));
            tx.execute(ins.as_str())
                .await
                .map_err(|e| format!("写入单元表 {alias} 数据失败: {e}"))?;
        }
        tx.commit()
            .await
            .map_err(|e| format!("提交单元表 {alias} 事务失败: {e}"))?;
    }

    Ok(())
}

pub async fn notebook_execute_pipeline(
    state: &AppState,
    request: NotebookPipelineRequestDto,
) -> Result<NotebookPipelineResultDto, String> {
    let started = Instant::now();
    if request.cells.is_empty() {
        return Err("SQL Notebook 流水线至少需要包含 1 个单元".to_string());
    }
    if request.cells.len() > MAX_NOTEBOOK_CELLS {
        return Err(format!("单次 Notebook 流水线最多执行 {MAX_NOTEBOOK_CELLS} 个单元"));
    }
    let row_limit = request.row_limit_per_cell.unwrap_or(1_000).clamp(1, 5_000);

    let chain_pool = sqlx::sqlite::SqlitePoolOptions::new()
        .max_connections(1)
        .acquire_timeout(Duration::from_secs(10))
        .connect("sqlite::memory:")
        .await
        .map_err(|e| format!("初始化 Notebook 隔离内存分析会话失败: {e}"))?;

    let mut results = Vec::with_capacity(request.cells.len());
    let mut succeeded = 0usize;

    for (idx, cell) in request.cells.into_iter().enumerate() {
        let cell_started = Instant::now();
        let alias = sanitize_notebook_alias(&cell.alias, idx);
        let use_chain = cell.use_analytical_chain.unwrap_or(false);

        let outcome: Result<(Vec<String>, Vec<RowMap>, String), String> =
            if use_chain {
                match validate_single_readonly_sql(&cell.sql, &DbEngineType::Sqlite) {
                    Ok(clean_sql) => {
                        let _ = chain_pool.execute("PRAGMA query_only = ON;").await;
                        let is_explain = clean_sql
                            .split_whitespace()
                            .next()
                            .is_some_and(|w| w.eq_ignore_ascii_case("EXPLAIN"));
                        let exec_sql = if is_explain {
                            clean_sql
                        } else {
                            format!("SELECT * FROM ({clean_sql}) AS _nb_q LIMIT {row_limit}")
                        };
                        let q_res = sqlx::query(&exec_sql).fetch_all(&chain_pool).await;
                        let _ = chain_pool.execute("PRAGMA query_only = OFF;").await;
                        match q_res {
                            Ok(fetched) => {
                                let cols: Vec<String> = fetched
                                    .first()
                                    .map(|r| {
                                        r.columns().iter().map(|c| c.name().to_string()).collect()
                                    })
                                    .unwrap_or_default();
                                let mut out_rows = Vec::with_capacity(fetched.len());
                                for row in &fetched {
                                    let mut m = BTreeMap::new();
                                    for (i, c) in cols.iter().enumerate() {
                                        m.insert(c.clone(), extract_nb_sqlite_cell(row, i));
                                    }
                                    out_rows.push(m);
                                }
                                Ok((cols, out_rows, "in-memory-chain".to_string()))
                            }
                            Err(e) => Err(format!("链式分析单元执行失败: {e}")),
                        }
                    }
                    Err(e) => Err(e),
                }
            } else {
                match state.resolve_backend_pub(&cell.profile_id, None).await {
                    Ok((profile, backend)) => {
                        let clean_res = if is_profile_read_only(&profile) {
                            validate_single_readonly_sql(&cell.sql, &profile.db_type)
                        } else {
                            let t = cell.sql.trim();
                            if t.is_empty() {
                                Err("单元 SQL 不能为空".to_string())
                            } else {
                                Ok(t.to_string())
                            }
                        };
                        match clean_res {
                            Ok(sql_to_run) => {
                                let db_opt = if cell.db_name.trim().is_empty() {
                                    None
                                } else {
                                    Some(cell.db_name.as_str())
                                };
                                match run_collect_rows_capped(
                                    &backend,
                                    db_opt,
                                    &sql_to_run,
                                    row_limit,
                                    45,
                                )
                                .await
                                {
                                    Ok((cols, rows)) => Ok((
                                        cols,
                                        rows,
                                        profile.db_type.as_pacer_db_type().to_string(),
                                    )),
                                    Err(e) => Err(e),
                                }
                            }
                            Err(e) => Err(e),
                        }
                    }
                    Err(e) => Err(e),
                }
            };

        match outcome {
            Ok((columns, rows, engine_used)) => {
                if let Err(mat_err) =
                    materialize_notebook_cell_table(&chain_pool, &alias, &columns, &rows).await
                {
                    results.push(NotebookCellRunResultDto {
                        cell_id: cell.cell_id,
                        alias,
                        columns,
                        row_count: rows.len(),
                        rows,
                        duration_ms: cell_started.elapsed().as_millis() as u64,
                        engine_used,
                        error: Some(state.redactor.redact_text(&mat_err)),
                    });
                } else {
                    succeeded += 1;
                    results.push(NotebookCellRunResultDto {
                        cell_id: cell.cell_id,
                        alias,
                        columns,
                        row_count: rows.len(),
                        rows,
                        duration_ms: cell_started.elapsed().as_millis() as u64,
                        engine_used,
                        error: None,
                    });
                }
            }
            Err(err) => {
                results.push(NotebookCellRunResultDto {
                    cell_id: cell.cell_id,
                    alias,
                    columns: Vec::new(),
                    rows: Vec::new(),
                    row_count: 0,
                    duration_ms: cell_started.elapsed().as_millis() as u64,
                    engine_used: if use_chain {
                        "in-memory-chain".to_string()
                    } else {
                        "remote".to_string()
                    },
                    error: Some(state.redactor.redact_text(&err)),
                });
            }
        }
    }

    chain_pool.close().await;
    let total_duration_ms = started.elapsed().as_millis() as u64;
    let summary = format!(
        "SQL Notebook 流水线执行完成：共 {} 个单元，成功 {} 个（总耗时 {}ms）",
        results.len(),
        succeeded,
        total_duration_ms
    );

    Ok(NotebookPipelineResultDto {
        results,
        total_duration_ms,
        summary,
    })
}

// ============================================================================
// Command 9: Automation Missed-Run Catch-Up Scheduler
// ============================================================================

fn parse_local_timestamp_str(raw: &str) -> Option<DateTime<Local>> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Ok(dt) = DateTime::parse_from_rfc3339(trimmed) {
        return Some(dt.with_timezone(&Local));
    }
    if let Ok(naive) = NaiveDateTime::parse_from_str(trimmed, "%Y-%m-%d %H:%M:%S") {
        return Local
            .from_local_datetime(&naive)
            .earliest();
    }
    if let Ok(naive) = NaiveDateTime::parse_from_str(trimmed, "%Y-%m-%d %H:%M") {
        return Local
            .from_local_datetime(&naive)
            .earliest();
    }
    None
}

/// Counts how many 5-field Cron trigger slots occurred strictly after `last_run_at` up to `now_dt`
/// (bounded by `max_lookback_minutes` for guaranteed sub-millisecond evaluation).
pub fn count_missed_cron_slots(
    cron_expr: &str,
    last_run_at: Option<&str>,
    now_dt: &DateTime<Local>,
    max_lookback_minutes: i64,
) -> usize {
    let expr = cron_expr.trim();
    if expr.split_whitespace().count() != 5 {
        return 0;
    }
    let Some(last_str) = last_run_at else {
        return 0;
    };
    let Some(last_dt) = parse_local_timestamp_str(last_str) else {
        return 0;
    };

    let now_min = now_dt
        .with_second(0)
        .and_then(|d| d.with_nanosecond(0))
        .unwrap_or(*now_dt);
    let last_min = last_dt
        .with_second(0)
        .and_then(|d| d.with_nanosecond(0))
        .unwrap_or(last_dt);
    if now_min <= last_min {
        return 0;
    }

    let min_window_start = now_min - chrono::Duration::minutes(max_lookback_minutes.max(1));
    let mut cursor = (last_min + chrono::Duration::minutes(1)).max(min_window_start);
    let mut missed = 0usize;
    while cursor <= now_min {
        if matches_cron_5_field(expr, &cursor) {
            missed += 1;
        }
        cursor += chrono::Duration::minutes(1);
    }
    missed
}

pub async fn automation_catch_up_missed_runs(
    state: &AppState,
    request: AutomationCatchUpRequestDto,
) -> Result<AutomationCatchUpResultDto, String> {
    let policy = request.policy.trim().to_ascii_lowercase();
    if policy != "skip" && policy != "run_latest_once" {
        return Err(format!(
            "不支持的补跑策略 '{}'（仅支持 skip 或 run_latest_once）",
            request.policy
        ));
    }
    let dry_run = request.dry_run.unwrap_or(false);
    let now_dt = match request.now_epoch_ms {
        Some(ms) => Local
            .timestamp_millis_opt(ms)
            .single()
            .unwrap_or_else(Local::now),
        None => Local::now(),
    };
    let now_str = now_dt.format("%Y-%m-%d %H:%M:%S").to_string();

    let tasks = automation_list_tasks(state).await?;
    let mut checked_tasks = 0usize;
    let mut missed_tasks = 0usize;
    let mut executed_count = 0usize;
    let mut entries = Vec::new();

    for mut task in tasks {
        if !task.enabled || task.schedule_cron.trim().is_empty() {
            continue;
        }
        checked_tasks += 1;
        let missed_slots = count_missed_cron_slots(
            &task.schedule_cron,
            task.last_run_at.as_deref(),
            &now_dt,
            MAX_CATCHUP_LOOKBACK_MINUTES,
        );
        if missed_slots == 0 {
            continue;
        }
        missed_tasks += 1;

        let action_taken = if policy == "skip" {
            if dry_run {
                "would_skip".to_string()
            } else {
                task.last_run_at = Some(now_str.clone());
                task.last_status = Some("skipped".to_string());
                task.last_message = Some(format!("已跳过休眠期间错过的 {missed_slots} 次调度窗口"));
                let _ = automation_save_task(state, task.clone()).await;
                "skipped".to_string()
            }
        } else if dry_run {
            "would_run_latest_once".to_string()
        } else {
            match automation_run_task(state, task.id.clone()).await {
                Ok(log) => {
                    executed_count += 1;
                    if log.success {
                        "executed_once".to_string()
                    } else {
                        format!("executed_with_error: {}", log.summary)
                    }
                }
                Err(err) => format!("execution_failed: {}", state.redactor.redact_text(&err)),
            }
        };

        entries.push(AutomationCatchUpEntryDto {
            task_id: task.id,
            task_name: task.name,
            cron_expr: task.schedule_cron,
            missed_slots,
            action_taken,
            last_run_at: task.last_run_at,
        });
    }

    let dry_note = if dry_run { "（预演模式）" } else { "" };
    let summary = format!(
        "自动化补跑巡检完成{dry_note}：检查 {checked_tasks} 个启用任务，发现 {missed_tasks} 个存在漏跑窗口，执行补跑 {executed_count} 次"
    );

    Ok(AutomationCatchUpResultDto {
        checked_tasks,
        missed_tasks,
        executed_count,
        entries,
        summary,
    })
}

// ============================================================================
// Comprehensive Unit Tests (20+ tests covering all 9 engines)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands;
    use crate::studio_power::{gzip_compress, AutomationTaskDto};
    use pacer_security::{base64_encode_standard, base64_encode_url_safe_no_pad};
    use uuid::Uuid;

    fn make_zlib_frame(raw: &[u8]) -> Vec<u8> {
        // Reuses RFC 1952 GZIP compressor's inner RFC 1951 DEFLATE payload and wraps it in RFC 1950 Zlib!
        let gz = gzip_compress(raw);
        let deflated = &gz[10..gz.len() - 8];
        let mut out = Vec::with_capacity(2 + deflated.len() + 4);
        out.push(0x78); // CMF: DEFLATE, 32K window
        out.push(0x9C); // FLG: default compression, FCHECK valid ((0x78*256+0x9C)%31 == 0)
        out.extend_from_slice(deflated);
        out.extend_from_slice(&adler32(raw).to_be_bytes());
        out
    }

    #[tokio::test]
    async fn test_related_rows_drill_down_real_fk_and_virtual_fk_on_demo_sqlite() {
        let dir = std::env::temp_dir().join(format!("pacer_drill_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Drill down from `orders` row -> upstream parent `customers`
        let mut order_row = BTreeMap::new();
        order_row.insert("id".to_string(), json!(1));
        order_row.insert("customer_id".to_string(), json!(1));
        let res_parent = related_rows_drill_down(
            &state,
            RelatedRowsDrillRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                table_name: "orders".to_string(),
                row_values: order_row,
                direction: Some("parents".to_string()),
                limit_per_relation: Some(10),
                virtual_fks: None,
            },
        )
        .await
        .expect("parent drill down");
        assert_eq!(res_parent.table_name, "orders");
        assert!(!res_parent.parent_links.is_empty());
        assert_eq!(res_parent.parent_links[0].target_table, "customers");
        assert_eq!(res_parent.parent_links[0].row_count, 1);

        // Drill down from `customers` row -> downstream child `orders` + custom virtual FK
        let mut cust_row = BTreeMap::new();
        cust_row.insert("id".to_string(), json!(1));
        let res_child = related_rows_drill_down(
            &state,
            RelatedRowsDrillRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                table_name: "customers".to_string(),
                row_values: cust_row,
                direction: Some("both".to_string()),
                limit_per_relation: Some(100),
                virtual_fks: Some(vec![VirtualFkRuleInputDto {
                    from_table: "orders".to_string(),
                    from_column: "customer_id".to_string(),
                    to_table: "customers".to_string(),
                    to_column: "id".to_string(),
                }]),
            },
        )
        .await
        .expect("child drill down");
        assert!(!res_child.child_links.is_empty());
        assert!(res_child.child_links[0].row_count > 0);
        // Duplicate virtual FK matching existing real FK must be deduplicated cleanly
        assert_eq!(res_child.child_links.len(), 1);

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_decode_binary_payload_hex_base64_gzip_json_chain() {
        let json_payload = br#"{"orderId":1001,"region":"CN","vip":true}"#;
        let gz = gzip_compress(json_payload);
        let b64 = base64_encode_standard(&gz);
        let hex = format!("0x{}", hex_encode_upper(b64.as_bytes()));

        let res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: hex,
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res.detected_chain, vec!["hex", "base64", "gzip", "json"]);
        assert_eq!(res.final_format, "json");
        assert!(res.final_preview.contains("\"orderId\": 1001"));
        assert!(res.layers.last().unwrap().structured_json.is_some());
    }

    #[test]
    fn test_decode_binary_payload_zlib_zstd_and_snappy_detection() {
        let payload = br#"{"compressed":"zlib_ok","count":42}"#;
        let zbytes = make_zlib_frame(payload);
        let res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: format!("0x{}", hex_encode_upper(&zbytes)),
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res.detected_chain, vec!["hex", "zlib", "json"]);
        assert_eq!(res.final_format, "json");
        assert!(res.final_preview.contains("zlib_ok"));

        // Zstd magic detection
        let zstd_hex = "0x28B52FFD2400010000";
        let zstd_res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: zstd_hex.to_string(),
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert!(zstd_res.detected_chain.contains(&"zstd".to_string()));
        assert!(!zstd_res.warnings.is_empty());

        // Snappy framing magic detection
        let snappy_hex = "0xFF060000734E6150705900040000";
        let snappy_res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: snappy_hex.to_string(),
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert!(snappy_res.detected_chain.contains(&"snappy".to_string()));
    }

    #[test]
    fn test_decode_binary_payload_jwt_valid_and_expired() {
        let hdr = base64_encode_url_safe_no_pad(br#"{"alg":"HS256","typ":"JWT"}"#);
        let future_exp = Utc::now().timestamp() + 3600;
        let past_exp = Utc::now().timestamp() - 3600;

        let valid_payload = base64_encode_url_safe_no_pad(
            format!(r#"{{"sub":"u1","exp":{future_exp}}}"#).as_bytes(),
        );
        let valid_jwt = format!("{hdr}.{valid_payload}.sig_bytes_here");
        let res_ok = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: valid_jwt,
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res_ok.final_format, "jwt");
        assert_eq!(res_ok.jwt_expired, Some(false));

        let expired_payload = base64_encode_url_safe_no_pad(
            format!(r#"{{"sub":"u2","exp":{past_exp}}}"#).as_bytes(),
        );
        let expired_jwt = format!("{hdr}.{expired_payload}.sig_bytes_here");
        let res_exp = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: expired_jwt,
            encoding_hint: Some("jwt".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res_exp.final_format, "jwt");
        assert_eq!(res_exp.jwt_expired, Some(true));
    }

    #[test]
    fn test_decode_binary_payload_msgpack_nested_structure() {
        // fixmap(2): "id" => 7, "tags" => fixarray(2)["db", true]
        let mut mp = Vec::new();
        mp.push(0x82); // fixmap len 2
        mp.push(0xA2); // fixstr "id"
        mp.extend_from_slice(b"id");
        mp.push(0x07); // pos fixint 7
        mp.push(0xA4); // fixstr "tags"
        mp.extend_from_slice(b"tags");
        mp.push(0x92); // fixarray len 2
        mp.push(0xA2);
        mp.extend_from_slice(b"db");
        mp.push(0xC3); // true

        let res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: format!("0x{}", hex_encode_upper(&mp)),
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res.final_format, "msgpack");
        let obj = res.layers.last().unwrap().structured_json.as_ref().unwrap();
        assert_eq!(obj["id"], json!(7));
        assert_eq!(obj["tags"], json!(["db", true]));
    }

    #[test]
    fn test_decode_binary_payload_protobuf_wire_recursive_and_field_map() {
        // Nested message: field 1 (string "CN")
        let inner = vec![0x0A, 0x02, b'C', b'N'];
        // Outer message:
        // field 1 (varint 150 -> 0x08 0x96 0x01)
        // field 2 (string "alice" -> 0x12 0x05 "alice")
        // field 3 (nested len-delimited -> 0x1A 0x04 <inner>)
        // field 4 (fixed32 42 -> 0x25 0x2A 0x00 0x00 0x00)
        // field 5 (fixed64 99 -> 0x29 0x63 0x00..0x00)
        let mut pb = vec![0x08, 0x96, 0x01, 0x12, 0x05];
        pb.extend_from_slice(b"alice");
        pb.push(0x1A);
        pb.push(inner.len() as u8);
        pb.extend_from_slice(&inner);
        pb.extend_from_slice(&[0x25, 0x2A, 0x00, 0x00, 0x00]);
        pb.extend_from_slice(&[0x29, 0x63, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00]);

        let mut fmap = BTreeMap::new();
        fmap.insert("1".to_string(), "userId".to_string());
        fmap.insert("2".to_string(), "username".to_string());
        fmap.insert("3".to_string(), "profile".to_string());
        fmap.insert("3.1".to_string(), "country".to_string());

        let res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: format!("0x{}", hex_encode_upper(&pb)),
            encoding_hint: Some("protobuf".to_string()),
            proto_field_map: Some(fmap),
        });
        assert_eq!(res.final_format, "protobuf");
        let parsed = res.layers.last().unwrap().structured_json.as_ref().unwrap();
        assert_eq!(parsed["userId"], json!(150));
        assert_eq!(parsed["username"], json!("alice"));
        assert_eq!(parsed["profile"]["country"], json!("CN"));
        assert_eq!(parsed["field_4"]["fixed32"], json!(42));
        assert_eq!(parsed["field_5"]["fixed64"], json!("99"));
    }

    #[test]
    fn test_parse_routine_statements_and_expression_eval() {
        let body = "\
DECLARE total INT DEFAULT 10;
BEGIN
  total := total + 5;
  -- comment line
  SET @label = 'ok';
  RETURN total;
END;";
        let stmts = parse_routine_statements(body);
        assert_eq!(stmts.len(), 5);
        assert_eq!(stmts[0].0, 1);
        assert_eq!(stmts[2].0, 5);
        assert!(stmts[3].1.contains("RETURN total"));
    }

    #[tokio::test]
    async fn test_routine_debug_step_run_with_breakpoints_and_savepoint_rollback() {
        let dir = std::env::temp_dir().join(format!("pacer_rdbg_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let body = "\
DECLARE bonus INT DEFAULT 10;
total := base_amt + bonus;
SELECT COUNT(*) AS cust_cnt FROM customers;
RETURN total;";
        let mut params = BTreeMap::new();
        params.insert("base_amt".to_string(), "40".to_string());

        let res = routine_debug_step_run(
            &state,
            RoutineDebugRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                routine_name: "calc_bonus".to_string(),
                routine_body: body.to_string(),
                parameters: params,
                breakpoints: vec![2],
                dry_run_rollback: Some(true),
                max_steps: Some(50),
            },
        )
        .await
        .expect("routine debug run");

        assert_eq!(res.routine_name, "calc_bonus");
        assert!(res.dry_run_rolled_back);
        assert_eq!(res.frames.len(), 4);
        assert!(res.frames[1].hit_breakpoint);
        assert_eq!(res.frames[1].status, "breakpoint");
        assert_eq!(res.final_variables.get("total").map(String::as_str), Some("50"));
        assert_eq!(res.final_variables.get("$return").map(String::as_str), Some("50"));
        assert!(res.final_variables.contains_key("cust_cnt"));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_git_security_validators_reject_injection_and_traversal() {
        assert!(validate_safe_git_target_path("--upload-pack=evil").is_err());
        assert!(validate_safe_git_target_path("-c").is_err());
        assert!(validate_safe_git_target_path("../secret.sql").is_err());
        assert!(validate_safe_git_target_path("/etc/passwd").is_err());
        assert!(validate_safe_git_target_path("sql/report.sql").is_ok());

        assert!(validate_safe_git_branch_name("--track").is_err());
        assert!(validate_safe_git_branch_name("feat;rm -rf /").is_err());
        assert!(validate_safe_git_branch_name("a..b").is_err());
        assert!(validate_safe_git_branch_name("refs/heads/x.lock").is_err());
        assert!(validate_safe_git_branch_name("feature/sql-audit-v2").is_ok());
    }

    #[test]
    fn test_parse_git_status_log_graph_and_blame_porcelain() {
        let st = "## main...origin/main [ahead 2, behind 1]\nM  a.sql\nUU conflict.sql\n?? new.sql\n";
        let (br, ahead, behind, files) = parse_git_status_detailed(st);
        assert_eq!(br, "main");
        assert_eq!(ahead, 2);
        assert_eq!(behind, 1);
        assert_eq!(files.len(), 3);
        assert!(files[0].staged);
        assert!(files[1].conflicted);
        assert!(!files[2].staged);

        let log = "* \x1faaaa1111bbbb2222cccc3333dddd4444eeee5555\x1faaaa111\x1f0000111\x1fAlice\x1f2026-06-01\x1fHEAD -> main\x1fInitial SQL\n";
        let commits = parse_git_log_graph_output(log);
        assert_eq!(commits.len(), 1);
        assert_eq!(commits[0].short_hash, "aaaa111");
        assert_eq!(commits[0].graph_line, "* ");
        assert_eq!(commits[0].refs, vec!["HEAD -> main"]);

        let blame = "0123456789abcdef0123456789abcdef01234567 1 1 1\nauthor Bob\nauthor-time 1700000000\n\tSELECT 1;\n";
        let blines = parse_git_blame_porcelain(blame);
        assert_eq!(blines.len(), 1);
        assert_eq!(blines[0].line_number, 1);
        assert_eq!(blines[0].author, "Bob");
        assert_eq!(blines[0].content, "SELECT 1;");
    }

    #[tokio::test]
    async fn test_workspace_git_exec_full_temp_repo_lifecycle_and_redaction() {
        let base = std::env::temp_dir().join(format!("pacer_git_e2e_{}", Uuid::new_v4()));
        let storage = base.join("storage");
        let repo = base.join("repo");
        std::fs::create_dir_all(&storage).unwrap();
        std::fs::create_dir_all(&repo).unwrap();

        let state = AppState::new(storage, true);
        state.redactor.register_secret("SUPER_SECRET_TOKEN_XYZ");

        // Init git repo; skip gracefully if git binary is absent
        let init_ok = std::process::Command::new("git")
            .arg("-C")
            .arg(&repo)
            .arg("init")
            .output()
            .map(|o| o.status.success())
            .unwrap_or(false);
        if !init_ok {
            let _ = std::fs::remove_dir_all(&base);
            return;
        }
        let _ = std::process::Command::new("git")
            .arg("-C")
            .arg(&repo)
            .args(["config", "user.email", "test@fwpt.cn"])
            .output();
        let _ = std::process::Command::new("git")
            .arg("-C")
            .arg(&repo)
            .args(["config", "user.name", "Pacer Test"])
            .output();

        std::fs::write(repo.join("query.sql"), "SELECT 1;\n").unwrap();

        let st1 = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "status".to_string(),
                target_path: None,
                branch_name: None,
                commit_message: None,
                limit: None,
            },
        )
        .await
        .expect("git status");
        assert!(st1.is_git_repo);
        assert_eq!(st1.files.len(), 1);

        let _ = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "stage".to_string(),
                target_path: Some("query.sql".to_string()),
                branch_name: None,
                commit_message: None,
                limit: None,
            },
        )
        .await
        .expect("git stage");

        let _ = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "commit".to_string(),
                target_path: None,
                branch_name: None,
                commit_message: Some("feat: add query".to_string()),
                limit: None,
            },
        )
        .await
        .expect("git commit");

        let log_res = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "log_graph".to_string(),
                target_path: None,
                branch_name: None,
                commit_message: None,
                limit: Some(10),
            },
        )
        .await
        .expect("git log_graph");
        assert_eq!(log_res.commits.len(), 1);
        assert_eq!(log_res.commits[0].subject, "feat: add query");

        let blame_res = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "blame".to_string(),
                target_path: Some("query.sql".to_string()),
                branch_name: None,
                commit_message: None,
                limit: None,
            },
        )
        .await
        .expect("git blame");
        assert_eq!(blame_res.blame_lines.len(), 1);
        assert_eq!(blame_res.blame_lines[0].content, "SELECT 1;");

        // Modify file with a registered secret and verify diff output redacts it!
        std::fs::write(
            repo.join("query.sql"),
            "SELECT 'SUPER_SECRET_TOKEN_XYZ';\n",
        )
        .unwrap();
        let diff_res = workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "diff".to_string(),
                target_path: Some("query.sql".to_string()),
                branch_name: None,
                commit_message: None,
                limit: None,
            },
        )
        .await
        .expect("git diff");
        assert!(!diff_res.diff_text.contains("SUPER_SECRET_TOKEN_XYZ"));

        // Option injection must be rejected
        assert!(workspace_git_exec(
            &state,
            WorkspaceGitRequestDto {
                workspace_path: repo.to_string_lossy().into_owned(),
                action: "checkout".to_string(),
                target_path: None,
                branch_name: Some("--orphan".to_string()),
                commit_message: None,
                limit: None,
            },
        )
        .await
        .is_err());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn test_cloud_warehouse_kafka_and_timeseries_parsers_and_validators() {
        // Snowflake
        let sf = json!({
            "resultSetMetaData": { "rowType": [{"name": "ID"}, {"name": "CITY"}] },
            "data": [["1", "Beijing"], ["2", "Shanghai"]]
        });
        let (sc, sr) = parse_cloud_warehouse_response("snowflake", &sf, 10).unwrap();
        assert_eq!(sc, vec!["ID", "CITY"]);
        assert_eq!(sr.len(), 2);

        // Databricks
        let dbx = json!({
            "manifest": { "schema": { "columns": [{"name": "k"}, {"name": "v"}] } },
            "result": { "data_array": [["a", "100"]] }
        });
        let (dc, dr) = parse_cloud_warehouse_response("databricks", &dbx, 10).unwrap();
        assert_eq!(dc, vec!["k", "v"]);
        assert_eq!(dr[0]["v"], json!("100"));

        // BigQuery
        let bq = json!({
            "schema": { "fields": [{"name": "day"}, {"name": "hits"}] },
            "rows": [{ "f": [{ "v": "2026-01-01" }, { "v": "999" }] }]
        });
        let (bc, br) = parse_cloud_warehouse_response("bigquery", &bq, 10).unwrap();
        assert_eq!(bc, vec!["day", "hits"]);
        assert_eq!(br[0]["hits"], json!("999"));

        // Trino
        let tr = json!({
            "columns": [{"name": "region"}, {"name": "cnt"}],
            "data": [["APAC", 42]]
        });
        let (tc, tr_rows) = parse_cloud_warehouse_response("trino", &tr, 10).unwrap();
        assert_eq!(tc, vec!["region", "cnt"]);
        assert_eq!(tr_rows[0]["cnt"], json!(42));

        // Kafka REST
        let kf_topics = json!(["orders.events", "payments.cdc"]);
        let (kc, kr, _) = parse_kafka_rest_payload(&kf_topics, 10);
        assert_eq!(kc, vec!["topic"]);
        assert_eq!(kr.len(), 2);

        let kf_meta = json!({
            "name": "orders.events",
            "partitions": [
                { "partition": 0, "leader": 1, "replicas": [{"broker": 1}, {"broker": 2}] }
            ]
        });
        let (_, _, nodes) = parse_kafka_rest_payload(&kf_meta, 10);
        assert_eq!(nodes.len(), 1);
        assert_eq!(nodes[0]["replicaCount"], json!(2));

        // Time-series downsampling query builder & parsers
        let td_q = build_timeseries_downsample_query("tdengine", "sensors", "5m", None, 100).unwrap();
        assert!(td_q.contains("INTERVAL(5m)"));
        let flux_q = build_timeseries_downsample_query("flux", "iot", "1h", None, 50).unwrap();
        assert!(flux_q.contains("aggregateWindow(every: 1h"));
        assert!(validate_bucket_interval("0m").is_err());
        assert!(validate_bucket_interval("5m; DROP TABLE x").is_err());
        assert!(validate_safe_topic_or_index("../etc").is_err());

        let td_resp = json!({
            "code": 0,
            "column_meta": [["bucket_start", "TIMESTAMP", 8], ["sample_count", "BIGINT", 8]],
            "data": [["2026-01-01 00:00:00", 128]]
        });
        let (td_c, td_r) = parse_timeseries_rest_response("tdengine", &td_resp, 10).unwrap();
        assert_eq!(td_c, vec!["bucket_start", "sample_count"]);
        assert_eq!(td_r[0]["sample_count"], json!(128));
    }

    #[tokio::test]
    async fn test_mpp_lake_stream_inspect_blocks_ssrf_metadata_and_loopback() {
        let dir = std::env::temp_dir().join(format!("pacer_mpp_ssrf_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        for (mode, url, sql) in [
            ("cloud_warehouse_sql", "http://169.254.169.254/latest", Some("SELECT 1")),
            ("kafka_topic_browse", "http://127.0.0.1:8082", None),
            ("elasticsearch_deep", "http://10.0.0.5:9200", None),
            ("timeseries_downsample", "http://metadata.google.internal/query", None),
        ] {
            let err = mpp_lake_stream_inspect(
                &state,
                MppLakeStreamRequestDto {
                    mode: mode.to_string(),
                    profile_id: None,
                    db_name: None,
                    endpoint_url: Some(url.to_string()),
                    auth_header: None,
                    engine_vendor: None,
                    index_or_topic: Some("metrics".to_string()),
                    sql_or_dsl: sql.map(ToString::to_string),
                    bucket_interval: Some("5m".to_string()),
                    limit: Some(10),
                },
            )
            .await
            .expect_err("SSRF endpoint must be blocked");
            assert!(err.contains("SSRF") || err.contains("禁止"), "unexpected error: {err}");
        }

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_parallel_chunked_backup_and_selective_restore_and_sha256_tamper_check() {
        let dir = std::env::temp_dir().join(format!("pacer_par_bk_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        // Make demo writable so selective restore can write back
        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == demo.id) {
                if let ConnectionMode::Direct(ref mut d) = p.mode {
                    d.read_only = false;
                }
            }
        }
        let _ = commands::disconnect_connection_cmd(&state, demo.id.clone()).await;

        let out_dir = dir.join("exports");

        // SSRF check on presigned upload URL
        let ssrf_err = parallel_chunked_backup(
            &state,
            ParallelBackupRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                tables: vec!["customers".to_string()],
                output_dir: out_dir.to_string_lossy().into_owned(),
                concurrency: Some(2),
                chunk_rows: Some(500),
                compress_gzip: Some(true),
                presigned_upload_url: Some("http://169.254.169.254/upload".to_string()),
            },
        )
        .await
        .expect_err("SSRF presigned URL must be rejected");
        assert!(ssrf_err.contains("SSRF"));

        // Run parallel compressed backup of both tables
        let bk = parallel_chunked_backup(
            &state,
            ParallelBackupRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                tables: vec!["customers".to_string(), "orders".to_string()],
                output_dir: out_dir.to_string_lossy().into_owned(),
                concurrency: Some(4),
                chunk_rows: Some(500),
                compress_gzip: Some(true),
                presigned_upload_url: None,
            },
        )
        .await
        .expect("parallel backup should succeed");

        assert_eq!(bk.total_tables, 2);
        assert!(bk.total_rows > 0);
        assert!(Path::new(&bk.manifest_path).is_file());
        assert!(bk.tables.iter().all(|t| t.file_name.ends_with(".ndjson.zip")));
        assert!(bk.tables.iter().all(|t| t.sha256.len() == 64));

        // 1. Dry-run selective restore of ONLY `orders`
        let dry_res = selective_table_restore(
            &state,
            SelectiveRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(true),
                dry_run: Some(true),
            },
        )
        .await
        .expect("dry-run selective restore");
        assert!(dry_res.dry_run);
        assert!(dry_res.verified_checksums);
        assert_eq!(dry_res.restored_tables, vec!["orders"]);
        assert!(dry_res.total_rows_restored > 0);

        // 2. Live selective restore (truncate + re-insert ONLY `orders`)
        let live_res = selective_table_restore(
            &state,
            SelectiveRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(true),
                dry_run: Some(false),
            },
        )
        .await
        .expect("live selective restore");
        assert!(!live_res.dry_run);
        assert!(live_res.verified_checksums);
        assert_eq!(live_res.restored_tables, vec!["orders"]);
        assert_eq!(live_res.total_rows_restored, dry_res.total_rows_restored);

        // 3. Tamper with the chunk file and verify SHA-256 verification fails closed!
        let orders_digest = bk.tables.iter().find(|t| t.table_name == "orders").unwrap();
        let chunk_file = Path::new(&bk.archive_dir).join(&orders_digest.file_name);
        let mut tampered = std::fs::read(&chunk_file).unwrap();
        tampered[0] ^= 0xFF;
        std::fs::write(&chunk_file, &tampered).unwrap();

        let tamper_err = selective_table_restore(
            &state,
            SelectiveRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(false),
                dry_run: Some(true),
            },
        )
        .await
        .expect_err("tampered chunk must fail SHA-256 verification");
        assert!(tamper_err.contains("SHA-256"));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_notebook_execute_pipeline_chaining_and_readonly_guard() {
        let dir = std::env::temp_dir().join(format!("pacer_nb_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let pipe = notebook_execute_pipeline(
            &state,
            NotebookPipelineRequestDto {
                cells: vec![
                    NotebookCellSpecDto {
                        cell_id: "c1".to_string(),
                        alias: "cell_1".to_string(),
                        profile_id: demo.id.clone(),
                        db_name: "main".to_string(),
                        sql: "SELECT id, full_name, country FROM customers".to_string(),
                        use_analytical_chain: Some(false),
                    },
                    NotebookCellSpecDto {
                        cell_id: "c2".to_string(),
                        alias: "cell_2".to_string(),
                        profile_id: demo.id.clone(),
                        db_name: "main".to_string(),
                        sql: "SELECT id AS order_id, customer_id, total_amount AS amount FROM orders".to_string(),
                        use_analytical_chain: Some(false),
                    },
                    NotebookCellSpecDto {
                        cell_id: "c3".to_string(),
                        alias: "joined_summary".to_string(),
                        profile_id: demo.id.clone(),
                        db_name: "main".to_string(),
                        sql: "WITH agg AS ( \
                                SELECT c.id, c.full_name, COUNT(o.order_id) AS cnt, SUM(o.amount) AS total_amt \
                                FROM cell_1 c JOIN cell_2 o ON c.id = o.customer_id \
                                GROUP BY c.id, c.full_name \
                              ) \
                              SELECT full_name, cnt, total_amt, \
                                     ROW_NUMBER() OVER (ORDER BY total_amt DESC) AS rnk \
                              FROM agg ORDER BY rnk ASC"
                            .to_string(),
                        use_analytical_chain: Some(true),
                    },
                    NotebookCellSpecDto {
                        cell_id: "c4".to_string(),
                        alias: "blocked_write".to_string(),
                        profile_id: demo.id.clone(),
                        db_name: "main".to_string(),
                        sql: "DELETE FROM cell_1 WHERE id = 1".to_string(),
                        use_analytical_chain: Some(true),
                    },
                ],
                row_limit_per_cell: Some(200),
            },
        )
        .await
        .expect("notebook pipeline run");

        assert_eq!(pipe.results.len(), 4);
        assert!(pipe.results[0].error.is_none());
        assert!(pipe.results[1].error.is_none());
        assert!(pipe.results[2].error.is_none());
        assert_eq!(pipe.results[2].engine_used, "in-memory-chain");
        assert!(!pipe.results[2].rows.is_empty());
        assert_eq!(pipe.results[2].rows[0]["rnk"], json!(1));
        // Cell 4 write SQL must be rejected by read-only analytical chain guard
        assert!(pipe.results[3]
            .error
            .as_deref()
            .unwrap_or("")
            .contains("只读"));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_automation_catch_up_missed_runs_skip_dry_run_and_execute_once() {
        let dir = std::env::temp_dir().join(format!("pacer_catchup_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let base_dt = Local
            .with_ymd_and_hms(2026, 5, 1, 10, 0, 0)
            .earliest()
            .unwrap();
        let now_dt = base_dt + chrono::Duration::minutes(65); // 11:05 -> */15 missed 10:15, 10:30, 10:45, 11:00 = 4 slots!
        assert_eq!(
            count_missed_cron_slots(
                "*/15 * * * *",
                Some("2026-05-01 10:00:00"),
                &now_dt,
                MAX_CATCHUP_LOOKBACK_MINUTES
            ),
            4
        );

        let task = AutomationTaskDto {
            id: "task-catchup-1".to_string(),
            name: "15m Health Check".to_string(),
            kind: "sql_script".to_string(),
            profile_id: demo.id.clone(),
            db_name: Some("main".to_string()),
            enabled: true,
            schedule_cron: "*/15 * * * *".to_string(),
            config_json: json!({ "sql": "SELECT COUNT(*) FROM customers" }).to_string(),
            last_run_at: Some("2026-05-01 10:00:00".to_string()),
            last_status: Some("ok".to_string()),
            last_message: None,
            webhook_url: None,
            webhook_kind: None,
            notify_on: None,
        };
        automation_save_task(&state, task).await.unwrap();

        // 1. Dry-run with `run_latest_once` reports 4 missed slots without executing
        let dry = automation_catch_up_missed_runs(
            &state,
            AutomationCatchUpRequestDto {
                now_epoch_ms: Some(now_dt.timestamp_millis()),
                policy: "run_latest_once".to_string(),
                dry_run: Some(true),
            },
        )
        .await
        .unwrap();
        assert_eq!(dry.checked_tasks, 1);
        assert_eq!(dry.missed_tasks, 1);
        assert_eq!(dry.executed_count, 0);
        assert_eq!(dry.entries[0].missed_slots, 4);
        assert_eq!(dry.entries[0].action_taken, "would_run_latest_once");

        // 2. Live catch-up with `run_latest_once` executes the task once
        let live = automation_catch_up_missed_runs(
            &state,
            AutomationCatchUpRequestDto {
                now_epoch_ms: Some(now_dt.timestamp_millis()),
                policy: "run_latest_once".to_string(),
                dry_run: Some(false),
            },
        )
        .await
        .unwrap();
        assert_eq!(live.missed_tasks, 1);
        assert_eq!(live.executed_count, 1);
        assert_eq!(live.entries[0].action_taken, "executed_once");

        // 3. Re-seed older timestamp and verify `skip` policy marks skipped cleanly
        let mut tasks_after = automation_list_tasks(&state).await.unwrap();
        tasks_after[0].last_run_at = Some("2026-05-01 10:00:00".to_string());
        automation_save_task(&state, tasks_after.remove(0))
            .await
            .unwrap();
        let skipped = automation_catch_up_missed_runs(
            &state,
            AutomationCatchUpRequestDto {
                now_epoch_ms: Some(now_dt.timestamp_millis()),
                policy: "skip".to_string(),
                dry_run: Some(false),
            },
        )
        .await
        .unwrap();
        assert_eq!(skipped.missed_tasks, 1);
        assert_eq!(skipped.executed_count, 0);
        assert_eq!(skipped.entries[0].action_taken, "skipped");

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_adler32_and_zlib_corrupt_checksum_rejected() {
        let data = b"hello zlib integrity check";
        let mut frame = make_zlib_frame(data);
        assert_eq!(zlib_decompress(&frame, 1024).unwrap(), data);
        let last = frame.len() - 1;
        frame[last] ^= 0x01;
        assert!(zlib_decompress(&frame, 1024).is_err());
    }

    #[test]
    fn test_decode_binary_payload_zip_container_unwrap_and_empty_input() {
        let zipped = zip_compress_single_entry("event.json", br#"{"zipped":true}"#).unwrap();
        let res = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: format!("0x{}", hex_encode_upper(&zipped)),
            encoding_hint: Some("auto".to_string()),
            proto_field_map: None,
        });
        assert_eq!(res.detected_chain, vec!["hex", "zip", "json"]);
        assert_eq!(res.final_format, "json");

        let empty = decode_binary_payload(BinaryPayloadDecodeRequestDto {
            raw_value: "   ".to_string(),
            encoding_hint: None,
            proto_field_map: None,
        });
        assert_eq!(empty.final_format, "empty");
    }

    #[test]
    fn test_decode_protobuf_repeated_fields_and_invalid_wire_type() {
        // Repeated field 1 varints: 10, 20, 30
        let pb = vec![0x08, 10, 0x08, 20, 0x08, 30];
        let val = decode_protobuf_wire(&pb, None).unwrap();
        assert_eq!(val["field_1"], json!([10, 20, 30]));

        // Wire type 6 is invalid
        let bad = vec![(1 << 3) | 6, 0x00];
        assert!(decode_protobuf_wire(&bad, None).is_err());
    }

    #[test]
    fn test_sanitize_notebook_alias_and_backup_filename_stem() {
        assert_eq!(sanitize_notebook_alias("sales_q1", 0), "sales_q1");
        assert_eq!(sanitize_notebook_alias("123bad", 2), "cell_3");
        assert_eq!(sanitize_notebook_alias("   ", 4), "cell_5");
        assert_eq!(sanitize_backup_filename_stem("app.orders/2026"), "app_orders_2026");
    }

    #[test]
    fn test_count_missed_cron_slots_never_run_and_future_last_run() {
        let now_dt = Local
            .with_ymd_and_hms(2026, 5, 1, 12, 0, 0)
            .earliest()
            .unwrap();
        assert_eq!(
            count_missed_cron_slots("*/5 * * * *", None, &now_dt, MAX_CATCHUP_LOOKBACK_MINUTES),
            0
        );
        assert_eq!(
            count_missed_cron_slots(
                "*/5 * * * *",
                Some("2026-05-01 13:00:00"),
                &now_dt,
                MAX_CATCHUP_LOOKBACK_MINUTES
            ),
            0
        );
        // Hourly cron `0 * * * *` from 08:00 to 12:00 -> 09:00, 10:00, 11:00, 12:00 = 4 slots
        assert_eq!(
            count_missed_cron_slots(
                "0 * * * *",
                Some("2026-05-01 08:00:00"),
                &now_dt,
                MAX_CATCHUP_LOOKBACK_MINUTES
            ),
            4
        );
    }
}
