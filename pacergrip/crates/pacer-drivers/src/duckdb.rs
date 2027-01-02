use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::{Map as JsonMap, Value as JsonValue};
use sqlx::sqlite::{SqliteConnectOptions, SqlitePool, SqlitePoolOptions, SqliteRow};
use sqlx::{Column, Executor, Row, TypeInfo, ValueRef};
use tokio::sync::mpsc;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DbEngineType,
    DirectConfig, ExplainResult, PingMetrics, QueryChunk, QueryReq, QuerySummary, TableMeta,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::i64_to_json;
use crate::sqlite::stream_chunks;

const MAX_INMEM_LOAD_ROWS: usize = 200_000;
const DEFAULT_QUERY_LIMIT: usize = 500;
const MAX_QUERY_LIMIT: usize = 50_000;

/// Result returned by `duckdb_query_local_file` or in-memory analytical file SQL queries.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DuckDbQueryOutput {
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, JsonValue>>,
    pub duration_ms: u64,
    pub engine_used: String,
}

/// Alias-to-path mapping for multi-file local analytical SQL queries.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DuckDbMultiFileAliasDto {
    pub alias: String,
    pub path: String,
}

/// Result returned by `duckdb_query_multi_files` with resolved table aliases.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DuckDbMultiFileQueryOutput {
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, JsonValue>>,
    pub duration_ms: u64,
    pub engine_used: String,
    pub aliases: Vec<DuckDbMultiFileAliasDto>,
}

/// Single parsed tabular dataset loaded into a shared multi-table in-memory analytical SQLite session.
#[derive(Debug, Clone)]
pub struct InMemoryTableInput {
    pub alias: String,
    pub path: String,
    pub headers: Vec<String>,
    pub rows: Vec<Vec<JsonValue>>,
}

#[cfg(target_os = "windows")]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_cmd(cmd: &mut std::process::Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_hidden_cmd(_cmd: &mut std::process::Command) {}

/// Detects whether a local `duckdb` CLI executable is installed and responds cleanly.
pub fn is_duckdb_cli_available() -> bool {
    #[cfg(target_env = "ohos")]
    {
        false
    }
    #[cfg(not(target_env = "ohos"))]
    {
        let mut cmd = std::process::Command::new("duckdb");
        cmd.arg("--version");
        configure_hidden_cmd(&mut cmd);
        cmd.output().map(|o| o.status.success()).unwrap_or(false)
    }
}

/// Sanitizes a file stem into a safe SQL identifier for auto-registered table/view aliases.
pub fn sanitize_table_alias(path: &Path) -> String {
    let raw = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("data")
        .trim();
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if ch.is_ascii_alphanumeric() || ch == '_' {
            out.push(ch.to_ascii_lowercase());
        } else {
            out.push('_');
        }
    }
    let trimmed = out.trim_matches('_').to_string();
    if trimmed.is_empty() || trimmed.as_bytes()[0].is_ascii_digit() {
        format!("t_{trimmed}")
    } else {
        trimmed
    }
}

/// Builds collision-free sanitized SQL table aliases for multiple local files
/// (e.g. `orders.csv`, `users.json`, `dir2/orders.csv` -> `orders`, `users`, `orders_2`).
pub fn build_unique_file_aliases(paths: &[PathBuf]) -> Vec<DuckDbMultiFileAliasDto> {
    let mut used = HashSet::new();
    let mut out = Vec::with_capacity(paths.len());
    for path in paths {
        let base = sanitize_table_alias(path);
        let mut candidate = base.clone();
        let mut seq = 2usize;
        while !used.insert(candidate.to_ascii_lowercase()) {
            candidate = format!("{base}_{seq}");
            seq += 1;
        }
        out.push(DuckDbMultiFileAliasDto {
            alias: candidate,
            path: path.to_string_lossy().replace('\\', "/"),
        });
    }
    out
}

/// Attempts to run a read-only cross-file SQL query over multiple local data files via `duckdb` CLI.
/// Returns `Ok(Some(output))` when CLI succeeds, or `Ok(None)` when CLI is unavailable or any file
/// requires the built-in offline engine (e.g. `.xlsx`).
pub async fn try_query_multi_files_via_duckdb_cli(
    files: &[(String, PathBuf)],
    sql: &str,
    limit: usize,
) -> CoreResult<Option<DuckDbMultiFileQueryOutput>> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (files, sql, limit);
        Ok(None)
    }

    #[cfg(not(target_env = "ohos"))]
    {
        if files.is_empty() {
            return Err(CoreError::InvalidConfig("请至少提供一个本地数据文件".to_string()));
        }
        let clean_sql = validate_readonly_analytics_sql(sql)?;
        let eff_limit = limit.clamp(1, MAX_QUERY_LIMIT);

        for (_, p) in files {
            let ext = p
                .extension()
                .and_then(|s| s.to_str())
                .unwrap_or("")
                .to_ascii_lowercase();
            if !matches!(
                ext.as_str(),
                "parquet" | "pq" | "csv" | "tsv" | "json" | "ndjson" | "jsonl"
            ) {
                return Ok(None);
            }
        }

        let files_owned: Vec<(String, PathBuf)> = files.to_vec();
        let started = Instant::now();
        let res =
            tokio::task::spawn_blocking(move || -> CoreResult<Option<DuckDbMultiFileQueryOutput>> {
                if !is_duckdb_cli_available() {
                    return Ok(None);
                }
                let mut preamble = String::new();
                let mut aliases = Vec::with_capacity(files_owned.len());
                let mut has_data_alias = false;

                for (idx, (alias, path)) in files_owned.iter().enumerate() {
                    let norm_path = path.to_string_lossy().replace('\\', "/");
                    let escaped_path = escape_sql_single_quoted(&norm_path)?;
                    let ext = path
                        .extension()
                        .and_then(|s| s.to_str())
                        .unwrap_or("")
                        .to_ascii_lowercase();
                    let reader_expr = match ext.as_str() {
                        "parquet" | "pq" => format!("read_parquet('{escaped_path}')"),
                        "csv" | "tsv" => format!("read_csv_auto('{escaped_path}')"),
                        "json" | "ndjson" | "jsonl" => format!("read_json_auto('{escaped_path}')"),
                        _ => return Ok(None),
                    };
                    let q_alias = quote_sqlite_ident(alias);
                    preamble.push_str(&format!(
                        "CREATE TEMP VIEW {q_alias} AS SELECT * FROM {reader_expr};\n"
                    ));
                    let pos_alias = format!("f{}", idx + 1);
                    if !files_owned
                        .iter()
                        .any(|(a, _)| a.eq_ignore_ascii_case(&pos_alias))
                    {
                        preamble.push_str(&format!(
                            "CREATE TEMP VIEW {} AS SELECT * FROM {q_alias};\n",
                            quote_sqlite_ident(&pos_alias)
                        ));
                    }
                    if alias.eq_ignore_ascii_case("data") {
                        has_data_alias = true;
                    }
                    aliases.push(DuckDbMultiFileAliasDto {
                        alias: alias.clone(),
                        path: norm_path,
                    });
                }

                if !has_data_alias {
                    if let Some((first_alias, _)) = files_owned.first() {
                        preamble.push_str(&format!(
                            "CREATE TEMP VIEW \"data\" AS SELECT * FROM {};\n",
                            quote_sqlite_ident(first_alias)
                        ));
                    }
                }

                let wrapped_sql = format!(
                    "{preamble}SELECT * FROM ({clean_sql}) AS _pacer_q LIMIT {eff_limit};"
                );
                let mut cmd = std::process::Command::new("duckdb");
                cmd.arg("-json").arg(":memory:").arg("-c").arg(&wrapped_sql);
                configure_hidden_cmd(&mut cmd);

                let output = cmd.output().map_err(|e| {
                    CoreError::ExecutionFailed(format!("调用本机 duckdb CLI 失败: {e}"))
                })?;
                if !output.status.success() {
                    let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
                    return Err(CoreError::ExecutionFailed(format!(
                        "DuckDB 多文件查询执行失败: {stderr}"
                    )));
                }
                let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
                let (columns, rows) = parse_duckdb_json_array(&stdout)?;
                Ok(Some(DuckDbMultiFileQueryOutput {
                    columns,
                    rows,
                    duration_ms: started.elapsed().as_millis() as u64,
                    engine_used: "duckdb-cli".to_string(),
                    aliases,
                }))
            })
            .await
            .map_err(|e| CoreError::ExecutionFailed(format!("DuckDB 多文件任务异常: {e}")))??;

        Ok(res)
    }
}

/// Loads multiple tabular files into a single isolated read-only in-memory SQLite instance so
/// cross-file JOINs (`SELECT ... FROM orders o JOIN users u ON ...`) execute 100% offline.
pub async fn query_multi_tables_in_memory_sqlite(
    tables: &[InMemoryTableInput],
    sql: &str,
    limit: usize,
) -> CoreResult<DuckDbMultiFileQueryOutput> {
    let started = Instant::now();
    if tables.is_empty() {
        return Err(CoreError::InvalidConfig("请至少提供一个本地数据文件".to_string()));
    }
    let clean_sql = validate_readonly_analytics_sql(sql)?;
    let eff_limit = limit.clamp(1, MAX_QUERY_LIMIT);

    let opts = SqliteConnectOptions::new()
        .filename(":memory:")
        .create_if_missing(true);
    let pool: SqlitePool = SqlitePoolOptions::new()
        .max_connections(1)
        .acquire_timeout(Duration::from_secs(10))
        .connect_with(opts)
        .await
        .map_err(|e| CoreError::Transport(format!("初始化内置多文件分析引擎失败: {e}")))?;

    let mut aliases = Vec::with_capacity(tables.len());
    let mut has_data_table = false;
    let per_table_row_cap = (MAX_INMEM_LOAD_ROWS / tables.len().max(1)).max(10_000);

    for tbl in tables {
        let q_tbl = quote_sqlite_ident(&tbl.alias);
        if tbl.alias.eq_ignore_ascii_case("data") {
            has_data_table = true;
        }
        aliases.push(DuckDbMultiFileAliasDto {
            alias: tbl.alias.clone(),
            path: tbl.path.clone(),
        });

        if tbl.headers.is_empty() {
            let create_empty = format!("CREATE TABLE {q_tbl} (\"_empty\" TEXT);");
            pool.execute(create_empty.as_str())
                .await
                .map_err(|e| CoreError::ExecutionFailed(format!("创建空分析内存表失败: {e}")))?;
            continue;
        }

        let mut safe_cols: Vec<String> = Vec::with_capacity(tbl.headers.len());
        let mut used = BTreeSet::new();
        for (idx, h) in tbl.headers.iter().enumerate() {
            let base = if h.trim().is_empty() {
                format!("col_{}", idx + 1)
            } else {
                h.trim().to_string()
            };
            let mut candidate = base.clone();
            let mut seq = 2usize;
            while !used.insert(candidate.to_ascii_lowercase()) {
                candidate = format!("{base}_{seq}");
                seq += 1;
            }
            safe_cols.push(candidate);
        }

        let affinities = infer_column_affinities(safe_cols.len(), &tbl.rows);
        let col_defs: Vec<String> = safe_cols
            .iter()
            .zip(affinities.iter())
            .map(|(col, aff)| {
                let ty = match aff {
                    InferredAffinity::Integer => "INTEGER",
                    InferredAffinity::Real => "REAL",
                    InferredAffinity::Text => "TEXT",
                };
                format!("{} {ty}", quote_sqlite_ident(col))
            })
            .collect();
        let create_ddl = format!("CREATE TABLE {q_tbl} ({});", col_defs.join(", "));
        pool.execute(create_ddl.as_str())
            .await
            .map_err(|e| CoreError::ExecutionFailed(format!("创建分析内存表失败: {e}")))?;

        let quoted_col_list = safe_cols
            .iter()
            .map(|c| quote_sqlite_ident(c))
            .collect::<Vec<_>>()
            .join(", ");
        let mut tx = pool
            .begin()
            .await
            .map_err(|e| CoreError::ExecutionFailed(format!("开启分析写入事务失败: {e}")))?;
        let capped_rows = &tbl.rows[..tbl.rows.len().min(per_table_row_cap)];
        for chunk in capped_rows.chunks(200) {
            let mut tuples = Vec::with_capacity(chunk.len());
            for row in chunk {
                let vals: Vec<String> = (0..safe_cols.len())
                    .map(|cidx| {
                        let v = row.get(cidx).unwrap_or(&JsonValue::Null);
                        format_sqlite_literal(v, affinities[cidx])
                    })
                    .collect();
                tuples.push(format!("({})", vals.join(", ")));
            }
            let insert_sql = format!(
                "INSERT INTO {q_tbl} ({quoted_col_list}) VALUES {};",
                tuples.join(", ")
            );
            tx.execute(insert_sql.as_str()).await.map_err(|e| {
                CoreError::ExecutionFailed(format!("装载数据至内存分析引擎失败: {e}"))
            })?;
        }
        tx.commit()
            .await
            .map_err(|e| CoreError::ExecutionFailed(format!("提交分析装载事务失败: {e}")))?;
    }

    if !has_data_table {
        if let Some(first) = tables.first() {
            let view_ddl = format!(
                "CREATE VIEW \"data\" AS SELECT * FROM {};",
                quote_sqlite_ident(&first.alias)
            );
            let _ = pool.execute(view_ddl.as_str()).await;
        }
    }

    // Auto-bind positional views `f1`, `f2`, ... alongside stem-sanitized table names
    for (idx, tbl) in tables.iter().enumerate() {
        let pos_alias = format!("f{}", idx + 1);
        if !tables
            .iter()
            .any(|t| t.alias.eq_ignore_ascii_case(&pos_alias))
        {
            let pos_view_ddl = format!(
                "CREATE VIEW {} AS SELECT * FROM {};",
                quote_sqlite_ident(&pos_alias),
                quote_sqlite_ident(&tbl.alias)
            );
            let _ = pool.execute(pos_view_ddl.as_str()).await;
        }
    }

    pool.execute("PRAGMA query_only = ON;")
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("设置分析引擎只读模式失败: {e}")))?;

    let is_explain = clean_sql
        .split_whitespace()
        .next()
        .is_some_and(|w| w.eq_ignore_ascii_case("EXPLAIN"));
    let exec_sql = if is_explain {
        clean_sql
    } else {
        build_capped_sqlite_analytics_sql(&clean_sql, eff_limit)
    };

    let fetched = sqlx::query(&exec_sql)
        .fetch_all(&pool)
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("多文件分析 SQL 执行失败: {e}")))?;

    let columns: Vec<String> = fetched
        .first()
        .map(|r| r.columns().iter().map(|c| c.name().to_string()).collect())
        .unwrap_or_default();

    let mut out_rows = Vec::with_capacity(fetched.len());
    for row in &fetched {
        let mut map = BTreeMap::new();
        for (i, col) in columns.iter().enumerate() {
            map.insert(col.clone(), extract_sqlite_row_cell(row, i));
        }
        out_rows.push(map);
    }

    pool.close().await;

    Ok(DuckDbMultiFileQueryOutput {
        columns,
        rows: out_rows,
        duration_ms: started.elapsed().as_millis() as u64,
        engine_used: "builtin-sqlite-analytics".to_string(),
        aliases,
    })
}

/// Wraps an analytical `SELECT` / `WITH` CTE / `UNION` / Window query safely for SQLite with a row cap.
fn build_capped_sqlite_analytics_sql(clean_sql: &str, eff_limit: usize) -> String {
    let trimmed = clean_sql.trim().trim_end_matches(';').trim();
    format!("SELECT * FROM ({trimmed}) AS _pacer_q LIMIT {eff_limit}")
}

/// Validates that a local-file analytical SQL query is strictly read-only.
fn validate_readonly_analytics_sql(sql: &str) -> CoreResult<String> {
    let trimmed = sql.trim().trim_end_matches(';').trim();
    if trimmed.is_empty() {
        return Err(CoreError::InvalidConfig("SQL 查询语句不能为空".to_string()));
    }
    let analysis = analyze_sql(trimmed, &DbEngineType::Sqlite);
    if analysis.statements.len() > 1 {
        return Err(CoreError::PermissionDenied(
            "安全限制：本地文件分析查询仅允许执行单条只读 SQL 语句".to_string(),
        ));
    }
    if !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
        return Err(CoreError::PermissionDenied(
            "安全限制：本地文件分析仅允许只读 SELECT / WITH / EXPLAIN 查询".to_string(),
        ));
    }
    let upper = trimmed.to_ascii_uppercase();
    if upper.contains("COPY ") && upper.contains(" TO ") {
        return Err(CoreError::PermissionDenied(
            "安全限制：禁止通过本地文件分析 SQL 执行 COPY TO 写盘操作".to_string(),
        ));
    }
    Ok(trimmed.to_string())
}

fn escape_sql_single_quoted(s: &str) -> CoreResult<String> {
    if s.contains('\0') {
        return Err(CoreError::InvalidConfig("路径不能包含 NUL 字符".to_string()));
    }
    Ok(s.replace('\'', "''"))
}

fn quote_sqlite_ident(name: &str) -> String {
    format!("\"{}\"", name.replace('"', "\"\""))
}

/// Attempts to run a read-only SQL query over a local data file using native `duckdb` CLI.
/// Returns `Ok(Some(output))` when CLI succeeds, or `Ok(None)` when `duckdb` CLI is unavailable.
pub async fn try_query_local_file_via_duckdb_cli(
    file_path: &Path,
    sql: &str,
    limit: usize,
) -> CoreResult<Option<DuckDbQueryOutput>> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (file_path, sql, limit);
        Ok(None)
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let clean_sql = validate_readonly_analytics_sql(sql)?;
        let eff_limit = limit.clamp(1, MAX_QUERY_LIMIT);
        let path_owned = file_path.to_path_buf();
        let ext = path_owned
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();

        if !matches!(
            ext.as_str(),
            "duckdb" | "ddb" | "parquet" | "pq" | "csv" | "tsv" | "json" | "ndjson" | "jsonl"
        ) {
            return Ok(None);
        }

        let started = Instant::now();
        let res = tokio::task::spawn_blocking(move || -> CoreResult<Option<DuckDbQueryOutput>> {
            if !is_duckdb_cli_available() {
                return Ok(None);
            }
            let norm_path = path_owned.to_string_lossy().replace('\\', "/");
            let escaped_path = escape_sql_single_quoted(&norm_path)?;
            let alias = sanitize_table_alias(&path_owned);
            let q_alias = quote_sqlite_ident(&alias);

            let (db_arg, preamble) = if matches!(ext.as_str(), "duckdb" | "ddb") {
                (norm_path.clone(), String::new())
            } else {
                let reader_expr = match ext.as_str() {
                    "parquet" | "pq" => format!("read_parquet('{escaped_path}')"),
                    "csv" | "tsv" => format!("read_csv_auto('{escaped_path}')"),
                    "json" | "ndjson" | "jsonl" => format!("read_json_auto('{escaped_path}')"),
                    _ => return Ok(None),
                };
                let mut pre = format!("CREATE TEMP VIEW data AS SELECT * FROM {reader_expr};\n");
                if !alias.eq_ignore_ascii_case("data") {
                    pre.push_str(&format!(
                        "CREATE TEMP VIEW {q_alias} AS SELECT * FROM data;\n"
                    ));
                }
                if !alias.eq_ignore_ascii_case("f1") {
                    pre.push_str("CREATE TEMP VIEW \"f1\" AS SELECT * FROM data;\n");
                }
                (":memory:".to_string(), pre)
            };

            let wrapped_sql = format!(
                "{preamble}SELECT * FROM ({clean_sql}) AS _pacer_q LIMIT {eff_limit};"
            );

            let mut cmd = std::process::Command::new("duckdb");
            if db_arg != ":memory:" {
                cmd.arg("-readonly");
            }
            cmd.arg("-json").arg(&db_arg).arg("-c").arg(&wrapped_sql);
            configure_hidden_cmd(&mut cmd);

            let output = cmd.output().map_err(|e| {
                CoreError::ExecutionFailed(format!("调用本机 duckdb CLI 失败: {e}"))
            })?;
            if !output.status.success() {
                let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
                return Err(CoreError::ExecutionFailed(format!(
                    "DuckDB 执行失败: {stderr}"
                )));
            }
            let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
            let (columns, rows) = parse_duckdb_json_array(&stdout)?;
            Ok(Some(DuckDbQueryOutput {
                columns,
                rows,
                duration_ms: started.elapsed().as_millis() as u64,
                engine_used: "duckdb-cli".to_string(),
            }))
        })
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("DuckDB 任务异常: {e}")))??;

        Ok(res)
    }
}

type TabularRows = (Vec<String>, Vec<BTreeMap<String, JsonValue>>);

fn parse_duckdb_json_array(raw: &str) -> CoreResult<TabularRows> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed == "[]" {
        return Ok((Vec::new(), Vec::new()));
    }
    let parsed: JsonValue = serde_json::from_str(trimmed)
        .map_err(|e| CoreError::ParseError(format!("解析 DuckDB JSON 结果失败: {e}")))?;
    let Some(arr) = parsed.as_array() else {
        return Ok((Vec::new(), Vec::new()));
    };
    let mut columns = Vec::new();
    let mut seen = BTreeSet::new();
    for item in arr {
        if let Some(obj) = item.as_object() {
            for k in obj.keys() {
                if seen.insert(k.clone()) {
                    columns.push(k.clone());
                }
            }
        }
    }
    let mut rows = Vec::with_capacity(arr.len());
    for item in arr {
        if let Some(obj) = item.as_object() {
            let mut map = BTreeMap::new();
            for col in &columns {
                map.insert(col.clone(), obj.get(col).cloned().unwrap_or(JsonValue::Null));
            }
            rows.push(map);
        }
    }
    Ok((columns, rows))
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum InferredAffinity {
    Integer,
    Real,
    Text,
}

fn has_leading_zero_code_prefix(t: &str) -> bool {
    let digits = t.strip_prefix('-').unwrap_or(t);
    digits.len() > 1
        && digits.starts_with('0')
        && !digits.starts_with("0.")
        && !digits.starts_with("0e")
        && !digits.starts_with("0E")
        || t.starts_with('+')
}

fn infer_column_affinities(col_count: usize, rows: &[Vec<JsonValue>]) -> Vec<InferredAffinity> {
    let sample = rows.iter().take(2_000);
    let mut affinities = vec![Option::<InferredAffinity>::None; col_count];

    for row in sample {
        for (idx, cell) in row.iter().enumerate().take(col_count) {
            let detected = match cell {
                JsonValue::Null => continue,
                JsonValue::Bool(_) => InferredAffinity::Integer,
                JsonValue::Number(n) => {
                    if n.is_i64() || n.is_u64() {
                        InferredAffinity::Integer
                    } else {
                        InferredAffinity::Real
                    }
                }
                JsonValue::String(s) => {
                    let t = s.trim();
                    if t.is_empty() {
                        continue;
                    }
                    if has_leading_zero_code_prefix(t) {
                        InferredAffinity::Text
                    } else if t.parse::<i64>().is_ok() {
                        InferredAffinity::Integer
                    } else if t.parse::<f64>().is_ok_and(f64::is_finite) {
                        InferredAffinity::Real
                    } else {
                        InferredAffinity::Text
                    }
                }
                _ => InferredAffinity::Text,
            };
            affinities[idx] = match (affinities[idx], detected) {
                (None, d) => Some(d),
                (Some(InferredAffinity::Integer), InferredAffinity::Integer) => {
                    Some(InferredAffinity::Integer)
                }
                (Some(InferredAffinity::Integer), InferredAffinity::Real)
                | (Some(InferredAffinity::Real), InferredAffinity::Integer)
                | (Some(InferredAffinity::Real), InferredAffinity::Real) => {
                    Some(InferredAffinity::Real)
                }
                _ => Some(InferredAffinity::Text),
            };
        }
    }

    affinities
        .into_iter()
        .map(|a| a.unwrap_or(InferredAffinity::Text))
        .collect()
}

fn format_sqlite_literal(val: &JsonValue, affinity: InferredAffinity) -> String {
    match val {
        JsonValue::Null => "NULL".to_string(),
        JsonValue::Bool(b) => if *b { "1" } else { "0" }.to_string(),
        JsonValue::Number(n) => match n.as_f64() {
            Some(f) if !f.is_finite() => "NULL".to_string(),
            _ => n.to_string(),
        },
        JsonValue::String(s) => {
            let t = s.trim();
            if t.is_empty() && matches!(affinity, InferredAffinity::Integer | InferredAffinity::Real)
            {
                return "NULL".to_string();
            }
            match affinity {
                InferredAffinity::Integer
                    if !has_leading_zero_code_prefix(t) && t.parse::<i64>().is_ok() =>
                {
                    t.to_string()
                }
                InferredAffinity::Real
                    if !has_leading_zero_code_prefix(t)
                        && t.parse::<f64>().is_ok_and(f64::is_finite) =>
                {
                    t.to_string()
                }
                _ => format!("'{}'", s.replace('\'', "''")),
            }
        }
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

fn extract_sqlite_row_cell(row: &SqliteRow, idx: usize) -> JsonValue {
    let raw = match row.try_get_raw(idx) {
        Ok(v) => v,
        Err(_) => return JsonValue::Null,
    };
    if raw.is_null() {
        return JsonValue::Null;
    }
    let type_name = raw.type_info().name().to_ascii_uppercase();
    match type_name.as_str() {
        "INTEGER" | "INT" | "BIGINT" | "SMALLINT" | "TINYINT" | "INT4" | "INT8" => {
            if let Ok(v) = row.try_get::<i64, _>(idx) {
                return i64_to_json(v);
            }
        }
        "REAL" | "FLOAT" | "DOUBLE" | "NUMERIC" | "DECIMAL" => {
            if let Ok(v) = row.try_get::<f64, _>(idx) {
                return serde_json::Number::from_f64(v)
                    .map(JsonValue::Number)
                    .unwrap_or(JsonValue::Null);
            }
        }
        "BOOLEAN" | "BOOL" => {
            if let Ok(v) = row.try_get::<bool, _>(idx) {
                return JsonValue::Bool(v);
            }
        }
        _ => {}
    }
    if let Ok(s) = row.try_get::<String, _>(idx) {
        JsonValue::String(s)
    } else if let Ok(v) = row.try_get::<i64, _>(idx) {
        i64_to_json(v)
    } else if let Ok(v) = row.try_get::<f64, _>(idx) {
        serde_json::Number::from_f64(v)
            .map(JsonValue::Number)
            .unwrap_or(JsonValue::Null)
    } else if let Ok(b) = row.try_get::<Vec<u8>, _>(idx) {
        JsonValue::String(format!("<BLOB {} bytes>", b.len()))
    } else {
        JsonValue::Null
    }
}

/// Executes full analytical SQL (JOIN/GROUP BY/CTE/Window Functions) over arbitrary tabular rows
/// inside an isolated, read-only in-memory SQLite engine.
/// Registers both `data` and `table_alias` (if different) as queryable table/view names.
pub async fn query_rows_in_memory_sqlite(
    table_alias: &str,
    headers: &[String],
    rows: &[Vec<JsonValue>],
    sql: &str,
    limit: usize,
) -> CoreResult<DuckDbQueryOutput> {
    let started = Instant::now();
    let clean_sql = validate_readonly_analytics_sql(sql)?;
    let eff_limit = limit.clamp(1, MAX_QUERY_LIMIT);

    if headers.is_empty() {
        return Ok(DuckDbQueryOutput {
            columns: Vec::new(),
            rows: Vec::new(),
            duration_ms: started.elapsed().as_millis() as u64,
            engine_used: "builtin-sqlite-analytics".to_string(),
        });
    }

    // Deduplicate column names cleanly
    let mut safe_cols: Vec<String> = Vec::with_capacity(headers.len());
    let mut used = BTreeSet::new();
    for (idx, h) in headers.iter().enumerate() {
        let base = if h.trim().is_empty() {
            format!("col_{}", idx + 1)
        } else {
            h.trim().to_string()
        };
        let mut candidate = base.clone();
        let mut seq = 2usize;
        while !used.insert(candidate.to_ascii_lowercase()) {
            candidate = format!("{base}_{seq}");
            seq += 1;
        }
        safe_cols.push(candidate);
    }

    let affinities = infer_column_affinities(safe_cols.len(), rows);

    let opts = SqliteConnectOptions::new()
        .filename(":memory:")
        .create_if_missing(true);
    let pool: SqlitePool = SqlitePoolOptions::new()
        .max_connections(1)
        .acquire_timeout(Duration::from_secs(10))
        .connect_with(opts)
        .await
        .map_err(|e| CoreError::Transport(format!("初始化内置分析引擎失败: {e}")))?;

    let col_defs: Vec<String> = safe_cols
        .iter()
        .zip(affinities.iter())
        .map(|(col, aff)| {
            let ty = match aff {
                InferredAffinity::Integer => "INTEGER",
                InferredAffinity::Real => "REAL",
                InferredAffinity::Text => "TEXT",
            };
            format!("{} {ty}", quote_sqlite_ident(col))
        })
        .collect();
    let create_ddl = format!("CREATE TABLE \"data\" ({});", col_defs.join(", "));
    pool.execute(create_ddl.as_str())
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("创建分析内存表失败: {e}")))?;

    let clean_alias = table_alias.trim();
    if !clean_alias.is_empty() && !clean_alias.eq_ignore_ascii_case("data") {
        let view_ddl = format!(
            "CREATE VIEW {} AS SELECT * FROM \"data\";",
            quote_sqlite_ident(clean_alias)
        );
        let _ = pool.execute(view_ddl.as_str()).await;
    }
    if !clean_alias.eq_ignore_ascii_case("f1") {
        let _ = pool
            .execute("CREATE VIEW \"f1\" AS SELECT * FROM \"data\";")
            .await;
    }

    // Batch-insert rows inside a single transaction for high throughput
    let quoted_col_list = safe_cols
        .iter()
        .map(|c| quote_sqlite_ident(c))
        .collect::<Vec<_>>()
        .join(", ");
    let mut tx = pool
        .begin()
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("开启分析写入事务失败: {e}")))?;
    let capped_rows = &rows[..rows.len().min(MAX_INMEM_LOAD_ROWS)];
    for chunk in capped_rows.chunks(200) {
        let mut tuples = Vec::with_capacity(chunk.len());
        for row in chunk {
            let vals: Vec<String> = (0..safe_cols.len())
                .map(|cidx| {
                    let v = row.get(cidx).unwrap_or(&JsonValue::Null);
                    format_sqlite_literal(v, affinities[cidx])
                })
                .collect();
            tuples.push(format!("({})", vals.join(", ")));
        }
        let insert_sql = format!(
            "INSERT INTO \"data\" ({quoted_col_list}) VALUES {};",
            tuples.join(", ")
        );
        tx.execute(insert_sql.as_str())
            .await
            .map_err(|e| CoreError::ExecutionFailed(format!("装载数据至内存分析引擎失败: {e}")))?;
    }
    tx.commit()
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("提交分析装载事务失败: {e}")))?;

    // Enforce strict read-only before running user query
    pool.execute("PRAGMA query_only = ON;")
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("设置分析引擎只读模式失败: {e}")))?;

    let is_explain = clean_sql
        .split_whitespace()
        .next()
        .is_some_and(|w| w.eq_ignore_ascii_case("EXPLAIN"));
    let exec_sql = if is_explain {
        clean_sql
    } else {
        build_capped_sqlite_analytics_sql(&clean_sql, eff_limit)
    };

    let fetched = sqlx::query(&exec_sql)
        .fetch_all(&pool)
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("分析 SQL 执行失败: {e}")))?;

    let columns: Vec<String> = fetched
        .first()
        .map(|r| r.columns().iter().map(|c| c.name().to_string()).collect())
        .unwrap_or_default();

    let mut out_rows = Vec::with_capacity(fetched.len());
    for row in &fetched {
        let mut map = BTreeMap::new();
        for (i, col) in columns.iter().enumerate() {
            map.insert(col.clone(), extract_sqlite_row_cell(row, i));
        }
        out_rows.push(map);
    }

    pool.close().await;

    Ok(DuckDbQueryOutput {
        columns,
        rows: out_rows,
        duration_ms: started.elapsed().as_millis() as u64,
        engine_used: "builtin-sqlite-analytics".to_string(),
    })
}

// ============================================================================
// Built-In Zero-Dependency Local CSV / TSV / JSON / NDJSON Readers
// ============================================================================

fn parse_csv_line(line: &str, delim: char) -> Vec<String> {
    let mut fields = Vec::new();
    let mut cur = String::new();
    let mut chars = line.chars().peekable();
    let mut in_quotes = false;
    while let Some(ch) = chars.next() {
        if in_quotes {
            if ch == '"' {
                if chars.peek() == Some(&'"') {
                    chars.next();
                    cur.push('"');
                } else {
                    in_quotes = false;
                }
            } else {
                cur.push(ch);
            }
        } else if ch == '"' && cur.is_empty() {
            in_quotes = true;
        } else if ch == delim {
            fields.push(std::mem::take(&mut cur));
        } else {
            cur.push(ch);
        }
    }
    fields.push(cur);
    fields
}

/// Lightweight zero-dependency reader for local `.csv` / `.tsv` / `.json` / `.ndjson` files.
pub fn load_local_csv_or_json_rows(path: &Path) -> CoreResult<(Vec<String>, Vec<Vec<JsonValue>>)> {
    let ext = path
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or("")
        .to_ascii_lowercase();
    let file = std::fs::File::open(path)
        .map_err(|e| CoreError::Transport(format!("打开本地数据文件失败 ({}): {e}", path.display())))?;

    if matches!(ext.as_str(), "csv" | "tsv") {
        let delim = if ext == "tsv" { '\t' } else { ',' };
        let reader = BufReader::new(file);
        let mut lines = reader.lines();
        let first_line = match lines.next() {
            Some(Ok(l)) => l.trim_start_matches('\u{FEFF}').to_string(),
            Some(Err(e)) => {
                return Err(CoreError::ParseError(format!("读取 CSV 头部失败: {e}")));
            }
            None => return Ok((Vec::new(), Vec::new())),
        };
        let headers = parse_csv_line(&first_line, delim);
        let mut rows = Vec::new();
        for line_res in lines.take(MAX_INMEM_LOAD_ROWS) {
            let line = line_res
                .map_err(|e| CoreError::ParseError(format!("读取 CSV 数据行失败: {e}")))?;
            if line.trim().is_empty() {
                continue;
            }
            let cells = parse_csv_line(&line, delim)
                .into_iter()
                .map(|s| {
                    if s.is_empty() {
                        JsonValue::Null
                    } else {
                        JsonValue::String(s)
                    }
                })
                .collect();
            rows.push(cells);
        }
        return Ok((headers, rows));
    }

    if matches!(ext.as_str(), "json" | "ndjson" | "jsonl") {
        let raw = std::fs::read_to_string(path)
            .map_err(|e| CoreError::Transport(format!("读取 JSON 数据文件失败: {e}")))?;
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Ok((Vec::new(), Vec::new()));
        }
        let objects: Vec<JsonMap<String, JsonValue>> = if trimmed.starts_with('[') {
            let arr: Vec<JsonValue> = serde_json::from_str(trimmed)
                .map_err(|e| CoreError::ParseError(format!("解析 JSON 数组失败: {e}")))?;
            arr.into_iter()
                .take(MAX_INMEM_LOAD_ROWS)
                .map(|v| match v {
                    JsonValue::Object(m) => m,
                    other => {
                        let mut m = JsonMap::new();
                        m.insert("value".to_string(), other);
                        m
                    }
                })
                .collect()
        } else {
            let mut list = Vec::new();
            for line in trimmed.lines().take(MAX_INMEM_LOAD_ROWS) {
                let l = line.trim();
                if l.is_empty() {
                    continue;
                }
                let val: JsonValue = serde_json::from_str(l)
                    .map_err(|e| CoreError::ParseError(format!("解析 NDJSON 行失败: {e}")))?;
                match val {
                    JsonValue::Object(m) => list.push(m),
                    other => {
                        let mut m = JsonMap::new();
                        m.insert("value".to_string(), other);
                        list.push(m);
                    }
                }
            }
            list
        };

        let mut headers = Vec::new();
        let mut seen = BTreeSet::new();
        for obj in &objects {
            for k in obj.keys() {
                if seen.insert(k.clone()) {
                    headers.push(k.clone());
                }
            }
        }
        let rows: Vec<Vec<JsonValue>> = objects
            .into_iter()
            .map(|obj| {
                headers
                    .iter()
                    .map(|h| obj.get(h).cloned().unwrap_or(JsonValue::Null))
                    .collect()
            })
            .collect();
        return Ok((headers, rows));
    }

    Err(CoreError::Unsupported(format!(
        "当前独立文件读取器不支持 .{ext} 格式（请通过运行时 pacer-io 引擎或安装本机 duckdb CLI 查询 Parquet/XLSX）"
    )))
}

/// Queries a local `.csv`/`.tsv`/`.json`/`.ndjson`/`.parquet`/`.duckdb` file directly:
/// uses native `duckdb` CLI when installed, otherwise executes in the built-in SQLite analytical engine.
pub async fn duckdb_query_local_file_standalone(
    file_path: &Path,
    sql: &str,
    limit: usize,
) -> CoreResult<DuckDbQueryOutput> {
    if let Some(cli_out) = try_query_local_file_via_duckdb_cli(file_path, sql, limit).await? {
        return Ok(cli_out);
    }
    let path_owned = file_path.to_path_buf();
    let alias = sanitize_table_alias(&path_owned);
    let (headers, rows) = tokio::task::spawn_blocking(move || load_local_csv_or_json_rows(&path_owned))
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("读取本地数据文件任务失败: {e}")))??;
    query_rows_in_memory_sqlite(&alias, &headers, &rows, sql, limit).await
}

// ============================================================================
// DbBackend Implementation for `DbEngineType::DuckDb`
// ============================================================================

/// Local analytical file / DuckDB database backend.
pub struct DuckDbBackend {
    target_path: PathBuf,
    table_alias: String,
    read_only: bool,
}

impl DuckDbBackend {
    pub async fn connect(config: &DirectConfig) -> CoreResult<Self> {
        let raw_path = config
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .or_else(|| {
                config
                    .jdbc_url
                    .trim()
                    .strip_prefix("jdbc:duckdb:")
                    .or_else(|| config.jdbc_url.trim().strip_prefix("duckdb://"))
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
            })
            .unwrap_or(":memory:");

        let target_path = PathBuf::from(raw_path);
        if raw_path != ":memory:" && !target_path.exists() {
            return Err(CoreError::InvalidConfig(format!(
                "DuckDB / 本地分析文件不存在: {}",
                target_path.display()
            )));
        }
        let table_alias = sanitize_table_alias(&target_path);
        Ok(Self {
            target_path,
            table_alias,
            read_only: config.read_only,
        })
    }
}

#[async_trait]
impl DbBackend for DuckDbBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let started = Instant::now();
        let cli_ok = is_duckdb_cli_available();
        let engine_label = if cli_ok {
            "DuckDB CLI"
        } else {
            "Built-in Analytical SQL Engine"
        };
        Ok(PingMetrics {
            success: true,
            latency_ms: started.elapsed().as_millis() as u64,
            server_version: Some(engine_label.to_string()),
            message: format!("Ready ({engine_label}) -> {}", self.target_path.display()),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        Ok(vec![DatabaseMeta {
            name: "main".to_string(),
            charset: Some("UTF-8".to_string()),
            collation: None,
            table_count: Some(1),
            data_size_mb: std::fs::metadata(&self.target_path)
                .ok()
                .map(|m| (m.len() as f64 / (1024.0 * 1024.0) * 100.0).round() / 100.0),
            is_system: false,
            comment: Some(self.target_path.display().to_string()),
        }])
    }

    async fn list_tables(&self, _db: &str) -> CoreResult<Vec<TableMeta>> {
        if self.target_path.to_string_lossy() == ":memory:" {
            return Ok(Vec::new());
        }
        let ext = self
            .target_path
            .extension()
            .and_then(|s| s.to_str())
            .unwrap_or("")
            .to_ascii_lowercase();
        if matches!(ext.as_str(), "duckdb" | "ddb") && is_duckdb_cli_available() {
            if let Ok(Some(out)) = try_query_local_file_via_duckdb_cli(
                &self.target_path,
                "SELECT table_name, table_type FROM information_schema.tables WHERE table_schema = 'main'",
                500,
            )
            .await
            {
                return Ok(out
                    .rows
                    .into_iter()
                    .map(|r| TableMeta {
                        name: r
                            .get("table_name")
                            .and_then(JsonValue::as_str)
                            .unwrap_or_default()
                            .to_string(),
                        table_type: r
                            .get("table_type")
                            .and_then(JsonValue::as_str)
                            .map(ToString::to_string),
                        engine: Some("DuckDB".to_string()),
                        estimated_rows: None,
                        data_size_kb: None,
                        comment: None,
                    })
                    .collect());
            }
        }
        let size_kb = std::fs::metadata(&self.target_path)
            .ok()
            .map(|m| (m.len() as f64 / 1024.0 * 100.0).round() / 100.0);
        Ok(vec![TableMeta {
            name: self.table_alias.clone(),
            table_type: Some("FILE_VIEW".to_string()),
            engine: Some(ext.to_ascii_uppercase()),
            estimated_rows: None,
            data_size_kb: size_kb,
            comment: Some(format!("Alias: data / {}", self.table_alias)),
        }])
    }

    async fn list_columns(&self, _db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let q = format!("SELECT * FROM {} LIMIT 1", quote_sqlite_ident(table));
        let out = duckdb_query_local_file_standalone(&self.target_path, &q, 1).await?;
        Ok(out
            .columns
            .into_iter()
            .map(|name| ColumnMeta {
                name,
                data_type: "ANY".to_string(),
                nullable: true,
                is_primary_key: false,
                default_value: None,
                comment: None,
                masking_rule: None,
            })
            .collect())
    }

    async fn get_table_ddl(&self, _db: &str, table: &str) -> CoreResult<String> {
        let cols = self.list_columns("main", table).await?;
        let col_lines: Vec<String> = cols
            .iter()
            .map(|c| format!("  \"{}\" {}", c.name, c.data_type))
            .collect();
        Ok(format!(
            "-- Virtual analytical dataset: {}\nCREATE VIEW \"{}\" AS\nSELECT\n{}\nFROM data;",
            self.target_path.display(),
            table,
            col_lines.join(",\n")
        ))
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let limit = req
            .limit
            .map(|l| l as usize)
            .unwrap_or(DEFAULT_QUERY_LIMIT);
        let out = duckdb_query_local_file_standalone(&self.target_path, &req.sql, limit).await?;
        let total_rows = out.rows.len();
        stream_chunks(&out.columns, out.rows, &tx).await;
        Ok(QuerySummary {
            success: true,
            database: req.database.unwrap_or_else(|| "main".to_string()),
            total_rows,
            affected_rows: None,
            is_dml_or_ddl: false,
            duration_ms: out.duration_ms,
            route_node: Some(out.engine_used),
            route_description: Some(self.target_path.display().to_string()),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn explain(&self, _db: &str, sql: &str) -> CoreResult<ExplainResult> {
        let clean = validate_readonly_analytics_sql(sql)?;
        let out = duckdb_query_local_file_standalone(
            &self.target_path,
            &format!("EXPLAIN QUERY PLAN {clean}"),
            100,
        )
        .await?;
        Ok(ExplainResult {
            success: true,
            columns: out.columns,
            rows: out.rows,
            duration_ms: out.duration_ms,
            error_message: None,
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn test_builtin_analytics_engine_csv_and_json_queries() {
        let dir = std::env::temp_dir().join(format!("pacer_duckdb_test_{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();

        let csv_path = dir.join("sales_2026.csv");
        std::fs::write(
            &csv_path,
            "id,region,amount,status\n1,East,120.5,PAID\n2,West,80.0,PAID\n3,East,49.5,REFUND\n4,East,30.0,PAID\n",
        )
        .unwrap();

        let (headers, rows) = load_local_csv_or_json_rows(&csv_path).unwrap();
        let res = query_rows_in_memory_sqlite(
            "sales_2026",
            &headers,
            &rows,
            "SELECT region, COUNT(*) AS cnt, ROUND(SUM(amount), 2) AS total FROM sales_2026 WHERE status = 'PAID' GROUP BY region ORDER BY total DESC",
            100,
        )
        .await
        .unwrap();

        assert_eq!(res.engine_used, "builtin-sqlite-analytics");
        assert_eq!(res.columns, vec!["region", "cnt", "total"]);
        assert_eq!(res.rows.len(), 2);
        assert_eq!(res.rows[0]["region"], json!("East"));
        assert_eq!(res.rows[0]["cnt"], json!(2));
        assert_eq!(res.rows[0]["total"], json!(150.5));

        // Mutating SQL must be rejected in local file analytics
        let err = query_rows_in_memory_sqlite(
            "sales_2026",
            &headers,
            &rows,
            "DELETE FROM data WHERE id = 1",
            100,
        )
        .await
        .unwrap_err();
        assert!(matches!(err, CoreError::PermissionDenied(_)));

        // NDJSON test
        let ndjson_path = dir.join("events.ndjson");
        std::fs::write(
            &ndjson_path,
            "{\"user\":\"alice\",\"clicks\":5}\n{\"user\":\"bob\",\"clicks\":12}\n",
        )
        .unwrap();
        let (j_hdrs, j_rows) = load_local_csv_or_json_rows(&ndjson_path).unwrap();
        let j_res = query_rows_in_memory_sqlite(
            "events",
            &j_hdrs,
            &j_rows,
            "SELECT user, clicks FROM data WHERE clicks >= 10",
            10,
        )
        .await
        .unwrap();
        assert_eq!(j_res.rows.len(), 1);
        assert_eq!(j_res.rows[0]["user"], json!("bob"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_multi_file_alias_dedup_and_cross_join() {
        let aliases = build_unique_file_aliases(&[
            PathBuf::from("/tmp/a/orders.csv"),
            PathBuf::from("/tmp/b/users.json"),
            PathBuf::from("/tmp/c/orders.csv"),
        ]);
        assert_eq!(aliases.len(), 3);
        assert_eq!(aliases[0].alias, "orders");
        assert_eq!(aliases[1].alias, "users");
        assert_eq!(aliases[2].alias, "orders_2");

        let tables = vec![
            InMemoryTableInput {
                alias: "orders".to_string(),
                path: "/tmp/a/orders.csv".to_string(),
                headers: vec![
                    "order_id".to_string(),
                    "user_id".to_string(),
                    "amount".to_string(),
                ],
                rows: vec![
                    vec![json!(101), json!(1), json!(80.5)],
                    vec![json!(102), json!(2), json!(120.0)],
                    vec![json!(103), json!(1), json!(19.5)],
                ],
            },
            InMemoryTableInput {
                alias: "users".to_string(),
                path: "/tmp/b/users.json".to_string(),
                headers: vec!["id".to_string(), "name".to_string()],
                rows: vec![
                    vec![json!(1), json!("Alice")],
                    vec![json!(2), json!("Bob")],
                ],
            },
        ];

        let out = query_multi_tables_in_memory_sqlite(
            &tables,
            "SELECT u.name, COUNT(o.order_id) AS order_cnt, ROUND(SUM(o.amount), 2) AS total_amount \
             FROM orders o JOIN users u ON o.user_id = u.id \
             GROUP BY u.name ORDER BY total_amount DESC",
            50,
        )
        .await
        .unwrap();

        assert_eq!(out.aliases.len(), 2);
        assert_eq!(out.rows.len(), 2);
        assert_eq!(out.rows[0]["name"], json!("Bob"));
        assert_eq!(out.rows[0]["total_amount"], json!(120.0));
        assert_eq!(out.rows[1]["name"], json!("Alice"));
        assert_eq!(out.rows[1]["order_cnt"], json!(2));
        assert_eq!(out.rows[1]["total_amount"], json!(100.0));

        // Verify WITH CTE + UNION ALL + Window Function (ROW_NUMBER / SUM OVER)
        let advanced = query_multi_tables_in_memory_sqlite(
            &tables,
            "WITH base AS ( \
                SELECT u.name, o.amount, 'primary' AS bucket FROM orders o JOIN users u ON o.user_id = u.id \
                UNION ALL \
                SELECT u.name, o.amount * 0.5 AS amount, 'bonus' AS bucket FROM orders o JOIN users u ON o.user_id = u.id \
             ) \
             SELECT name, bucket, amount, \
                    ROW_NUMBER() OVER (PARTITION BY name ORDER BY amount DESC) AS rn, \
                    ROUND(SUM(amount) OVER (PARTITION BY name), 2) AS running_total \
             FROM base ORDER BY name ASC, rn ASC",
            50,
        )
        .await
        .expect("CTE + UNION ALL + Window function should succeed");
        assert_eq!(advanced.rows.len(), 6);
        assert_eq!(advanced.columns, vec!["name", "bucket", "amount", "rn", "running_total"]);
        assert_eq!(advanced.rows[0]["name"], json!("Alice"));
        assert_eq!(advanced.rows[0]["rn"], json!(1));
        assert_eq!(advanced.rows[0]["running_total"], json!(150.0));
    }
}
