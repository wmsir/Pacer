use std::collections::BTreeMap;
use std::path::Path;
use std::str::FromStr;
use std::sync::Mutex as StdMutex;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use futures_util::TryStreamExt;
use serde_json::Value as JsonValue;
use sqlx::pool::PoolConnection;
use sqlx::sqlite::{SqliteConnectOptions, SqlitePool, SqlitePoolOptions, SqliteRow};
use sqlx::{Column, Connection, Executor, Row, Sqlite, SqliteConnection, TypeInfo, ValueRef};
use tokio::sync::{mpsc, Mutex};

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DbEngineType,
    DbScriptSession, DirectConfig, ExplainResult, ForeignKeyMeta, IndexMeta, ObjectSearchHit,
    PingMetrics, QueryChunk, QueryReq, QuerySummary, RoutineMeta, TableMeta, TransactionStatus,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::{
    build_connection_init_stmts, classify_tx_statement, resolve_pool_limits, TxStatementKind,
};

const STREAM_CHUNK_SIZE: usize = 500;

struct SqliteTxSession {
    manual_mode: bool,
    conn: Option<PoolConnection<Sqlite>>,
    in_transaction: bool,
    pending_statements: u32,
}

struct SqliteTxRunGuard<'a> {
    state: &'a StdMutex<SqliteTxSession>,
    conn: Option<PoolConnection<Sqlite>>,
    restore_in_tx: bool,
    disarmed: bool,
}

impl<'a> Drop for SqliteTxRunGuard<'a> {
    fn drop(&mut self) {
        if !self.disarmed {
            if self.restore_in_tx {
                if let Ok(mut g) = self.state.lock() {
                    g.in_transaction = false;
                    g.pending_statements = 0;
                    g.conn = None;
                }
            }
            if let Some(conn) = self.conn.take() {
                if self.restore_in_tx {
                    if let Ok(handle) = tokio::runtime::Handle::try_current() {
                        handle.spawn(async move {
                            let _ = conn.close().await;
                        });
                    } else {
                        let _ = conn.detach();
                    }
                }
            }
        }
    }
}

struct SqliteScriptSession {
    conn: PoolConnection<Sqlite>,
    read_only: bool,
}

#[async_trait]
impl DbScriptSession for SqliteScriptSession {
    async fn execute_statement(&mut self, sql: &str) -> CoreResult<()> {
        let analysis = analyze_sql(sql, &DbEngineType::Sqlite);
        if self.read_only && !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
            return Err(CoreError::PermissionDenied(
                "Connection is marked read-only; DML/DDL execution blocked".to_string(),
            ));
        }
        self.conn
            .execute(sql)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
        Ok(())
    }
}

/// Native SQLite backend powered by `sqlx`.
pub struct SqliteBackend {
    pool: SqlitePool,
    db_path: String,
    read_only: bool,
    tx: StdMutex<SqliteTxSession>,
    tx_op: Mutex<()>,
}

impl SqliteBackend {
    pub async fn connect(config: &DirectConfig) -> CoreResult<Self> {
        let db_path = resolve_sqlite_path(config)?;
        let mut opts = if db_path == ":memory:" {
            SqliteConnectOptions::from_str("sqlite::memory:")
                .map_err(|e| CoreError::InvalidConfig(e.to_string()))?
        } else {
            SqliteConnectOptions::new()
                .filename(&db_path)
                .create_if_missing(false)
        };
        if config.read_only {
            opts = opts.read_only(true);
        }

        let (max_conns, idle_timeout, test_before_acquire) =
            resolve_pool_limits(config.options.as_ref());
        let init_stmts = build_connection_init_stmts(
            config.options.as_ref(),
            None,
            &DbEngineType::Sqlite,
            config.read_only,
        )?;
        let read_only = config.read_only;
        let mut pool_opts = SqlitePoolOptions::new()
            .max_connections(max_conns)
            .test_before_acquire(test_before_acquire);
        if let Some(idle) = idle_timeout {
            pool_opts = pool_opts.idle_timeout(Some(idle));
        }
        if !init_stmts.is_empty() || read_only {
            let stmts = init_stmts.clone();
            pool_opts = pool_opts.after_connect(move |conn, _meta| {
                let stmts = stmts.clone();
                Box::pin(async move {
                    for stmt in &stmts {
                        let _ = conn.execute(stmt.as_str()).await;
                    }
                    if read_only {
                        conn.execute("PRAGMA query_only = ON").await?;
                    }
                    Ok(())
                })
            });
        }

        let pool = pool_opts
            .connect_with(opts)
            .await
            .map_err(|e| CoreError::Transport(format!("SQLite connection failed ({db_path}): {e}")))?;

        let manual_mode = config
            .options
            .as_ref()
            .and_then(|o| o.transaction_control.as_deref())
            .is_some_and(|m| m.eq_ignore_ascii_case("manual"));

        Ok(Self {
            pool,
            db_path,
            read_only: config.read_only,
            tx: StdMutex::new(SqliteTxSession {
                manual_mode,
                conn: None,
                in_transaction: false,
                pending_statements: 0,
            }),
            tx_op: Mutex::new(()),
        })
    }
}

fn resolve_sqlite_path(config: &DirectConfig) -> CoreResult<String> {
    let resolved = if let Some(db) = config.database.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(db.to_string())
    } else {
        let raw = config.jdbc_url.trim();
        raw.strip_prefix("jdbc:sqlite:")
            .or_else(|| raw.strip_prefix("sqlite:"))
            .map(|rest| rest.split('?').next().unwrap_or(rest).trim().to_string())
            .filter(|s| !s.is_empty())
    };
    let Some(path) = resolved else {
        return Err(CoreError::InvalidConfig(
            "SQLite connection requires a database file path".to_string(),
        ));
    };
    if path != ":memory:" {
        pacer_core::files::reject_traversal_components(Path::new(&path))?;
    }
    Ok(path)
}

#[async_trait]
impl DbBackend for SqliteBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let started = Instant::now();
        let version: String = sqlx::query_scalar("SELECT sqlite_version()")
            .fetch_one(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        Ok(PingMetrics {
            success: true,
            latency_ms: started.elapsed().as_millis() as u64,
            server_version: Some(format!("SQLite {version}")),
            message: format!("Connected to {}", self.db_path),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let rows = sqlx::query("PRAGMA database_list")
            .fetch_all(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        // R13: Count tables directly from `sqlite_master` without invoking `list_tables` or scanning rows.
        let table_count = sqlx::query_scalar::<_, i64>(
            "SELECT COUNT(*) FROM sqlite_master \
             WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%'",
        )
        .fetch_one(&self.pool)
        .await
        .ok()
        .and_then(|c| u64::try_from(c).ok())
        .unwrap_or(0);

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            let name: String = row.try_get("name").unwrap_or_else(|_| "main".to_string());
            let file: String = row.try_get("file").unwrap_or_default();
            out.push(DatabaseMeta {
                is_system: name != "main",
                table_count: if name == "main" { Some(table_count) } else { None },
                charset: Some("UTF-8".to_string()),
                collation: Some("BINARY".to_string()),
                data_size_mb: None,
                comment: if file.is_empty() { None } else { Some(file) },
                name,
            });
        }
        Ok(out)
    }

    async fn list_tables(&self, _db: &str) -> CoreResult<Vec<TableMeta>> {
        let rows = sqlx::query(
            "SELECT name, type FROM sqlite_master \
             WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' \
             ORDER BY name",
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            let name: String = row.try_get("name").unwrap_or_default();
            let obj_type: String = row.try_get("type").unwrap_or_else(|_| "table".to_string());
            out.push(TableMeta {
                name,
                table_type: Some(obj_type.to_ascii_uppercase()),
                engine: Some("SQLite".to_string()),
                estimated_rows: None,
                data_size_kb: None,
                comment: None,
            });
        }
        Ok(out)
    }

    async fn list_columns(&self, _db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let sql = format!("PRAGMA table_info(\"{}\")", table.replace('"', "\"\""));
        let rows = sqlx::query(&sql)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            let name: String = row.try_get("name").unwrap_or_default();
            let data_type: String = row
                .try_get::<String, _>("type")
                .ok()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "ANY".to_string());
            let notnull: i64 = row.try_get("notnull").unwrap_or(0);
            let pk: i64 = row.try_get("pk").unwrap_or(0);
            let dflt_value: Option<String> = row.try_get("dflt_value").ok().flatten();

            out.push(ColumnMeta {
                name,
                data_type,
                nullable: notnull == 0 && pk == 0,
                is_primary_key: pk > 0,
                default_value: dflt_value,
                comment: None,
                masking_rule: None,
            });
        }
        Ok(out)
    }

    async fn list_indexes(&self, _db: &str, table: &str) -> CoreResult<Vec<IndexMeta>> {
        let sql = format!("PRAGMA index_list(\"{}\")", table.replace('"', "\"\""));
        let rows = sqlx::query(&sql)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            let idx_name: String = row.try_get("name").unwrap_or_default();
            let unique: i64 = row.try_get("unique").unwrap_or(0);
            let origin: Option<String> = row.try_get("origin").ok();

            let info_sql = format!("PRAGMA index_info(\"{}\")", idx_name.replace('"', "\"\""));
            let col_rows = sqlx::query(&info_sql)
                .fetch_all(&self.pool)
                .await
                .unwrap_or_default();
            let columns: Vec<String> = col_rows
                .into_iter()
                .filter_map(|r| r.try_get::<Option<String>, _>("name").ok().flatten())
                .collect();

            out.push(IndexMeta {
                name: idx_name,
                unique: unique != 0,
                columns,
                index_type: origin.map(|o| match o.as_str() {
                    "pk" => "PRIMARY".to_string(),
                    "u" => "UNIQUE".to_string(),
                    _ => "BTREE".to_string(),
                }),
            });
        }
        Ok(out)
    }

    async fn list_foreign_keys(
        &self,
        _db: &str,
        table: &str,
    ) -> CoreResult<Vec<ForeignKeyMeta>> {
        let sql = format!("PRAGMA foreign_key_list(\"{}\")", table.replace('"', "\"\""));
        let rows = sqlx::query(&sql)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            let id: i64 = row.try_get("id").unwrap_or(0);
            let seq: i64 = row.try_get("seq").unwrap_or(0);
            let ref_table: String = row.try_get("table").unwrap_or_default();
            let from_col: String = row.try_get("from").unwrap_or_default();
            let to_col: Option<String> = row.try_get("to").ok().flatten();
            let on_update: Option<String> = row.try_get("on_update").ok().flatten();
            let on_delete: Option<String> = row.try_get("on_delete").ok().flatten();
            if ref_table.is_empty() || from_col.is_empty() {
                continue;
            }
            let referenced_column = to_col
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "id".to_string());
            out.push(ForeignKeyMeta {
                name: format!("fk_{table}_{from_col}_{id}_{seq}"),
                column_name: from_col,
                referenced_table: ref_table,
                referenced_column,
                on_delete,
                on_update,
            });
        }
        Ok(out)
    }

    async fn list_routines(&self, _db: &str) -> CoreResult<Vec<RoutineMeta>> {
        let rows = sqlx::query(
            "SELECT name, tbl_name, sql FROM sqlite_master \
             WHERE type = 'trigger' AND name NOT LIKE 'sqlite_%' \
             ORDER BY name",
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        Ok(rows
            .into_iter()
            .map(|row| {
                let tbl: Option<String> = row.try_get("tbl_name").ok().flatten();
                RoutineMeta {
                    name: row.try_get("name").unwrap_or_default(),
                    kind: "TRIGGER".to_string(),
                    return_type: None,
                    definition: row.try_get("sql").ok().flatten(),
                    comment: tbl.map(|t| format!("ON {t}")),
                }
            })
            .collect())
    }

    async fn search_objects(&self, db: &str, query: &str) -> CoreResult<Vec<ObjectSearchHit>> {
        let needle = query.trim().to_ascii_lowercase();
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let db_label = if db.trim().is_empty() {
            "main".to_string()
        } else {
            db.to_string()
        };
        let rows = sqlx::query(
            "SELECT name, type FROM sqlite_master \
             WHERE type IN ('table', 'view') AND name NOT LIKE 'sqlite_%' \
             ORDER BY name",
        )
        .fetch_all(&self.pool)
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let mut hits = Vec::new();
        for row in &rows {
            if hits.len() >= 150 {
                break;
            }
            let table_name: String = row.try_get("name").unwrap_or_default();
            let obj_type: String = row.try_get("type").unwrap_or_else(|_| "table".to_string());
            let kind = if obj_type.eq_ignore_ascii_case("view") {
                "view"
            } else {
                "table"
            };
            if table_name.to_ascii_lowercase().contains(&needle) {
                hits.push(ObjectSearchHit {
                    kind: kind.to_string(),
                    database: db_label.clone(),
                    table_name: table_name.clone(),
                    column_name: None,
                    data_type: Some(obj_type.to_ascii_uppercase()),
                    comment: None,
                });
            }
        }

        if hits.len() < 150 {
            let remaining = (150 - hits.len()) as i64;
            let like_pat = format!("%{}%", needle.replace('%', "\\%").replace('_', "\\_"));
            let fast_col_query = sqlx::query(
                "SELECT m.name AS tbl, p.name AS col, p.type AS col_type \
                 FROM sqlite_master m \
                 JOIN pragma_table_info(m.name) p \
                 WHERE m.type IN ('table', 'view') \
                   AND m.name NOT LIKE 'sqlite_%' \
                   AND lower(p.name) LIKE ? ESCAPE '\\' \
                 LIMIT ?",
            )
            .bind(&like_pat)
            .bind(remaining)
            .fetch_all(&self.pool)
            .await;

            match fast_col_query {
                Ok(col_rows) => {
                    for cr in col_rows {
                        if hits.len() >= 150 {
                            break;
                        }
                        let table_name: String = cr.try_get("tbl").unwrap_or_default();
                        let col_name: String = cr.try_get("col").unwrap_or_default();
                        let col_type: String = cr
                            .try_get::<String, _>("col_type")
                            .ok()
                            .filter(|s| !s.is_empty())
                            .unwrap_or_else(|| "ANY".to_string());
                        hits.push(ObjectSearchHit {
                            kind: "column".to_string(),
                            database: db_label.clone(),
                            table_name,
                            column_name: Some(col_name),
                            data_type: Some(col_type),
                            comment: None,
                        });
                    }
                }
                Err(_) => {
                    for row in rows {
                        if hits.len() >= 150 {
                            break;
                        }
                        let table_name: String = row.try_get("name").unwrap_or_default();
                        let pragma =
                            format!("PRAGMA table_info(\"{}\")", table_name.replace('"', "\"\""));
                        if let Ok(col_rows) = sqlx::query(&pragma).fetch_all(&self.pool).await {
                            for cr in col_rows {
                                if hits.len() >= 150 {
                                    break;
                                }
                                let col_name: String = cr.try_get("name").unwrap_or_default();
                                let col_type: String = cr
                                    .try_get::<String, _>("type")
                                    .ok()
                                    .filter(|s| !s.is_empty())
                                    .unwrap_or_else(|| "ANY".to_string());
                                if col_name.to_ascii_lowercase().contains(&needle) {
                                    hits.push(ObjectSearchHit {
                                        kind: "column".to_string(),
                                        database: db_label.clone(),
                                        table_name: table_name.clone(),
                                        column_name: Some(col_name),
                                        data_type: Some(col_type),
                                        comment: None,
                                    });
                                }
                            }
                        }
                    }
                }
            }
        }
        Ok(hits)
    }

    async fn get_table_ddl(&self, _db: &str, table: &str) -> CoreResult<String> {
        let ddl: Option<String> =
            sqlx::query_scalar("SELECT sql FROM sqlite_master WHERE name = ? LIMIT 1")
                .bind(table)
                .fetch_optional(&self.pool)
                .await
                .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
                .flatten();

        ddl.ok_or_else(|| CoreError::ExecutionFailed(format!("DDL not found for table {table}")))
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let started = Instant::now();
        let analysis = analyze_sql(&req.sql, &DbEngineType::Sqlite);
        let is_read_only = matches!(analysis.overall_kind, SqlAccessKind::ReadOnly);

        if self.read_only && !is_read_only {
            return Err(CoreError::PermissionDenied(
                "Connection is marked read-only; DML/DDL execution blocked".to_string(),
            ));
        }

        let db_label = req.database.clone().unwrap_or_else(|| "main".to_string());
        let stmt_kind = classify_tx_statement(&req.sql);
        let (manual_mode, in_tx_snapshot) = {
            let g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            (g.manual_mode, g.in_transaction)
        };

        if !manual_mode && !in_tx_snapshot && matches!(stmt_kind, TxStatementKind::Other) {
            let mut conn = self
                .pool
                .acquire()
                .await
                .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
            let (summary, stopped_early) = exec_sqlite_on_conn(
                &mut conn,
                &req.sql,
                &db_label,
                req.limit,
                is_read_only,
                &tx,
                started,
            )
            .await?;
            if stopped_early {
                let _ = conn.close().await;
            }
            return Ok(summary);
        }

        let _tx_op_guard = self.tx_op.lock().await;
        let (mut manual_mode, mut in_tx, mut conn_opt) = {
            let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            (g.manual_mode, g.in_transaction, g.conn.take())
        };
        if conn_opt.is_none() {
            conn_opt = Some(
                self.pool
                    .acquire()
                    .await
                    .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?,
            );
        }
        let mut conn = conn_opt.ok_or_else(|| {
            CoreError::Transport("Missing SQLite session connection".to_string())
        })?;

        match stmt_kind {
            TxStatementKind::Begin => {
                if !in_tx {
                    conn.execute("BEGIN")
                        .await
                        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
                    in_tx = true;
                }
                if let Ok(mut g) = self.tx.lock() {
                    g.in_transaction = in_tx;
                    g.pending_statements = 0;
                    g.conn = Some(conn);
                }
                send_empty_dml_chunk(&tx).await;
                return Ok(QuerySummary {
                    success: true,
                    database: db_label,
                    total_rows: 0,
                    affected_rows: Some(0),
                    is_dml_or_ddl: true,
                    duration_ms: started.elapsed().as_millis() as u64,
                    route_node: Some("DIRECT".to_string()),
                    route_description: Some("SQLite manual transaction started (BEGIN)".to_string()),
                    masked_columns: BTreeMap::new(),
                    error_message: None,
                });
            }
            TxStatementKind::Commit => {
                let res = if in_tx {
                    conn.execute("COMMIT").await
                } else {
                    Ok(Default::default())
                };
                if let Ok(mut g) = self.tx.lock() {
                    g.in_transaction = false;
                    g.pending_statements = 0;
                    g.conn = None;
                }
                if let Err(e) = res {
                    let _ = conn.execute("ROLLBACK").await;
                    let _ = conn.close().await;
                    return Err(CoreError::ExecutionFailed(e.to_string()));
                }
                send_empty_dml_chunk(&tx).await;
                return Ok(QuerySummary {
                    success: true,
                    database: db_label,
                    total_rows: 0,
                    affected_rows: Some(0),
                    is_dml_or_ddl: true,
                    duration_ms: started.elapsed().as_millis() as u64,
                    route_node: Some("DIRECT".to_string()),
                    route_description: Some("SQLite transaction committed".to_string()),
                    masked_columns: BTreeMap::new(),
                    error_message: None,
                });
            }
            TxStatementKind::Rollback => {
                let res = if in_tx {
                    conn.execute("ROLLBACK").await
                } else {
                    Ok(Default::default())
                };
                if let Ok(mut g) = self.tx.lock() {
                    g.in_transaction = false;
                    g.pending_statements = 0;
                    g.conn = None;
                }
                if let Err(e) = res {
                    let _ = conn.close().await;
                    return Err(CoreError::ExecutionFailed(e.to_string()));
                }
                send_empty_dml_chunk(&tx).await;
                return Ok(QuerySummary {
                    success: true,
                    database: db_label,
                    total_rows: 0,
                    affected_rows: Some(0),
                    is_dml_or_ddl: true,
                    duration_ms: started.elapsed().as_millis() as u64,
                    route_node: Some("DIRECT".to_string()),
                    route_description: Some("SQLite transaction rolled back".to_string()),
                    masked_columns: BTreeMap::new(),
                    error_message: None,
                });
            }
            TxStatementKind::Other => {
                if !in_tx && manual_mode && !is_read_only {
                    conn.execute("BEGIN")
                        .await
                        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
                    in_tx = true;
                    if let Ok(mut g) = self.tx.lock() {
                        g.in_transaction = true;
                    }
                }
                let mut run_guard = SqliteTxRunGuard {
                    state: &self.tx,
                    conn: Some(conn),
                    restore_in_tx: in_tx,
                    disarmed: false,
                };
                let exec_res = exec_sqlite_on_conn(
                    run_guard.conn.as_mut().expect("tx conn present"),
                    &req.sql,
                    &db_label,
                    req.limit,
                    is_read_only,
                    &tx,
                    started,
                )
                .await;
                match exec_res {
                    Ok((mut summary, stopped_early)) => {
                        run_guard.disarmed = true;
                        let mut conn = run_guard.conn.take().expect("tx conn present");
                        if stopped_early && !in_tx {
                            // RM7: Consistently close non-transactional connections on early stop.
                            let _ = conn.close().await;
                            return Ok(summary);
                        }
                        if stopped_early && in_tx {
                            // RM7: Synchronize the SQLite worker thread after dropping the
                            // early-stopped cursor stream before returning `conn` to the active tx.
                            let synced = tokio::time::timeout(Duration::from_secs(3), conn.ping())
                                .await
                                .is_ok_and(|r| r.is_ok());
                            if !synced {
                                let _ = conn.close().await;
                                if let Ok(mut g) = self.tx.lock() {
                                    g.in_transaction = false;
                                    g.pending_statements = 0;
                                    g.conn = None;
                                }
                                let warn = "警告：查询提前截断导致 SQLite 会话重置，当前未提交事务已自动回滚"
                                    .to_string();
                                summary.route_description = Some(format!(
                                    "{} ({warn})",
                                    summary.route_description.as_deref().unwrap_or("DIRECT")
                                ));
                                summary.error_message = Some(warn);
                                return Ok(summary);
                            }
                        }
                        if let Ok(mut g) = self.tx.lock() {
                            manual_mode = g.manual_mode;
                            g.in_transaction = in_tx;
                            if in_tx && !is_read_only {
                                g.pending_statements = g.pending_statements.saturating_add(1);
                            }
                            if in_tx || manual_mode {
                                g.conn = Some(conn);
                                return Ok(summary);
                            }
                        }
                        if stopped_early {
                            let _ = conn.close().await;
                        }
                        return Ok(summary);
                    }
                    Err(err) => {
                        run_guard.disarmed = true;
                        if let Ok(mut g) = self.tx.lock() {
                            g.in_transaction = false;
                            g.pending_statements = 0;
                            g.conn = None;
                        }
                        if let Some(mut dirty_conn) = run_guard.conn.take() {
                            if in_tx {
                                let _ = dirty_conn.execute("ROLLBACK").await;
                            }
                            let _ = dirty_conn.close().await;
                        }
                        return Err(err);
                    }
                }
            }
        }
    }

    async fn explain(&self, _db: &str, sql: &str) -> CoreResult<ExplainResult> {
        crate::validate_explain_sql(sql, &DbEngineType::Sqlite, self.read_only)?;
        let started = Instant::now();
        let trimmed = sql.trim().trim_end_matches(';');
        let stripped = crate::strip_leading_sql_comments(trimmed, &DbEngineType::Sqlite);
        let explain_sql = if crate::starts_with_sql_keyword_ci(stripped, "EXPLAIN") {
            trimmed.to_string()
        } else {
            format!("EXPLAIN QUERY PLAN {stripped}")
        };

        let rows = sqlx::query(&explain_sql)
            .fetch_all(&self.pool)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let columns: Vec<String> = rows
            .first()
            .map(|r| r.columns().iter().map(|c| c.name().to_string()).collect())
            .unwrap_or_default();
        let mapped = rows
            .iter()
            .map(|r| sqlite_row_to_map(r, &columns))
            .collect();

        Ok(ExplainResult {
            success: true,
            columns,
            rows: mapped,
            duration_ms: started.elapsed().as_millis() as u64,
            error_message: None,
        })
    }

    async fn transaction_status(&self) -> CoreResult<TransactionStatus> {
        let g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
        Ok(TransactionStatus {
            supported: true,
            manual_mode: g.manual_mode,
            in_transaction: g.in_transaction,
            pending_statements: g.pending_statements,
        })
    }

    async fn set_manual_transaction(&self, enabled: bool) -> CoreResult<TransactionStatus> {
        let _op = self.tx_op.lock().await;
        let (in_tx, conn_opt) = {
            let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            g.manual_mode = enabled;
            if !enabled {
                (g.in_transaction, g.conn.take())
            } else {
                (false, None)
            }
        };
        if let Some(mut conn) = conn_opt {
            if in_tx && conn.execute("ROLLBACK").await.is_err() {
                let _ = conn.close().await;
            }
        }
        let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
        if !enabled {
            g.in_transaction = false;
            g.pending_statements = 0;
        }
        Ok(TransactionStatus {
            supported: true,
            manual_mode: g.manual_mode,
            in_transaction: g.in_transaction,
            pending_statements: g.pending_statements,
        })
    }

    async fn commit_transaction(&self) -> CoreResult<TransactionStatus> {
        let _op = self.tx_op.lock().await;
        let (in_tx, conn_opt) = {
            let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            (g.in_transaction, g.conn.take())
        };
        let mut commit_err = None;
        if in_tx {
            if let Some(mut conn) = conn_opt {
                if let Err(e) = conn.execute("COMMIT").await {
                    let _ = conn.execute("ROLLBACK").await;
                    let _ = conn.close().await;
                    commit_err = Some(CoreError::ExecutionFailed(e.to_string()));
                }
            }
        }
        let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
        g.in_transaction = false;
        g.pending_statements = 0;
        if let Some(err) = commit_err {
            return Err(err);
        }
        Ok(TransactionStatus {
            supported: true,
            manual_mode: g.manual_mode,
            in_transaction: false,
            pending_statements: 0,
        })
    }

    async fn rollback_transaction(&self) -> CoreResult<TransactionStatus> {
        let _op = self.tx_op.lock().await;
        let (in_tx, conn_opt) = {
            let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            (g.in_transaction, g.conn.take())
        };
        let mut rb_err = None;
        if in_tx {
            if let Some(mut conn) = conn_opt {
                if let Err(e) = conn.execute("ROLLBACK").await {
                    let _ = conn.close().await;
                    rb_err = Some(CoreError::ExecutionFailed(e.to_string()));
                }
            }
        }
        let mut g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
        g.in_transaction = false;
        g.pending_statements = 0;
        if let Some(err) = rb_err {
            return Err(err);
        }
        Ok(TransactionStatus {
            supported: true,
            manual_mode: g.manual_mode,
            in_transaction: false,
            pending_statements: 0,
        })
    }

    async fn open_script_session(
        &self,
        _db: Option<&str>,
        _query_id: Option<&str>,
    ) -> CoreResult<Option<Box<dyn DbScriptSession>>> {
        let (manual_mode, in_tx) = {
            let g = self.tx.lock().map_err(|e| CoreError::Transport(e.to_string()))?;
            (g.manual_mode, g.in_transaction)
        };
        if manual_mode || in_tx {
            return Ok(None);
        }
        let conn = self
            .pool
            .acquire()
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
        Ok(Some(Box::new(SqliteScriptSession {
            conn,
            read_only: self.read_only,
        })))
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

async fn send_empty_dml_chunk(tx: &mpsc::Sender<QueryChunk>) {
    let _ = tx
        .send(QueryChunk {
            columns: Vec::new(),
            rows: Vec::new(),
            batch_index: 0,
            is_last: true,
            masked_columns: BTreeMap::new(),
        })
        .await;
}

async fn exec_sqlite_on_conn(
    conn: &mut SqliteConnection,
    sql: &str,
    db_label: &str,
    limit: Option<u32>,
    is_read_only: bool,
    tx: &mpsc::Sender<QueryChunk>,
    started: Instant,
) -> CoreResult<(QuerySummary, bool)> {
    if !is_read_only {
        let result = conn
            .execute(sql)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
        send_empty_dml_chunk(tx).await;
        return Ok((
            QuerySummary {
                success: true,
                database: db_label.to_string(),
                total_rows: 0,
                affected_rows: Some(result.rows_affected()),
                is_dml_or_ddl: true,
                duration_ms: started.elapsed().as_millis() as u64,
                route_node: Some("DIRECT".to_string()),
                route_description: Some("SQLite native direct execution".to_string()),
                masked_columns: BTreeMap::new(),
                error_message: None,
            },
            false,
        ));
    }

    let max_rows = limit.map(|l| l as usize).unwrap_or(usize::MAX);
    let mut columns: Option<Vec<String>> = None;
    let mut chunk_size = STREAM_CHUNK_SIZE;
    let mut batch: Vec<BTreeMap<String, JsonValue>> = Vec::new();
    let mut batch_index: usize = 0;
    let mut total_rows: usize = 0;
    let mut stopped_early = false;
    let mut receiver_closed = false;

    {
        let mut stream = conn.fetch(sql);
        while let Some(row) = stream
            .try_next()
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
        {
            if total_rows >= max_rows {
                stopped_early = true;
                break;
            }
            let cols = columns.get_or_insert_with(|| {
                let c: Vec<String> = row.columns().iter().map(|col| col.name().to_string()).collect();
                chunk_size = adaptive_chunk_size(c.len());
                c
            });
            batch.push(sqlite_row_to_map(&row, cols));
            total_rows += 1;

            if batch.len() >= chunk_size && total_rows < max_rows {
                let send_rows = std::mem::take(&mut batch);
                let chunk = QueryChunk {
                    columns: if batch_index == 0 {
                        cols.clone()
                    } else {
                        Vec::new()
                    },
                    rows: send_rows,
                    batch_index,
                    is_last: false,
                    masked_columns: BTreeMap::new(),
                };
                batch_index += 1;
                if tx.send(chunk).await.is_err() {
                    receiver_closed = true;
                    stopped_early = true;
                    break;
                }
            }
        }
    }

    let final_cols = match columns {
        Some(c) => c,
        None => match conn.describe(sql).await {
            Ok(desc) => desc.columns().iter().map(|c| c.name().to_string()).collect(),
            Err(_) => Vec::new(),
        },
    };

    if !receiver_closed {
        let _ = tx
            .send(QueryChunk {
                columns: if batch_index == 0 {
                    final_cols
                } else {
                    Vec::new()
                },
                rows: batch,
                batch_index,
                is_last: true,
                masked_columns: BTreeMap::new(),
            })
            .await;
    }

    Ok((
        QuerySummary {
            success: true,
            database: db_label.to_string(),
            total_rows,
            affected_rows: None,
            is_dml_or_ddl: false,
            duration_ms: started.elapsed().as_millis() as u64,
            route_node: Some("DIRECT".to_string()),
            route_description: Some("SQLite native direct execution".to_string()),
            masked_columns: BTreeMap::new(),
            error_message: None,
        },
        stopped_early,
    ))
}

fn sqlite_row_to_map(row: &SqliteRow, columns: &[String]) -> BTreeMap<String, JsonValue> {
    let mut map = BTreeMap::new();
    for (idx, col_name) in columns.iter().enumerate() {
        let val = decode_sqlite_cell(row, idx);
        map.insert(col_name.clone(), val);
    }
    map
}

fn decode_sqlite_cell(row: &SqliteRow, idx: usize) -> JsonValue {
    let Ok(raw) = row.try_get_raw(idx) else {
        return JsonValue::Null;
    };
    if raw.is_null() {
        return JsonValue::Null;
    }

    let type_name = raw.type_info().name().to_ascii_uppercase();
    match type_name.as_str() {
        "INTEGER" | "INT" => row
            .try_get::<i64, _>(idx)
            .map(crate::i64_to_json)
            .unwrap_or(JsonValue::Null),
        "REAL" | "FLOAT" | "DOUBLE" => row
            .try_get::<f64, _>(idx)
            .ok()
            .and_then(serde_json::Number::from_f64)
            .map(JsonValue::Number)
            .unwrap_or(JsonValue::Null),
        "TEXT" => row
            .try_get::<String, _>(idx)
            .map(JsonValue::String)
            .unwrap_or(JsonValue::Null),
        "BLOB" => row
            .try_get::<Vec<u8>, _>(idx)
            .map(|bytes| JsonValue::String(format!("<BLOB {} bytes>", bytes.len())))
            .unwrap_or(JsonValue::Null),
        _ => {
            if let Ok(v) = row.try_get::<i64, _>(idx) {
                crate::i64_to_json(v)
            } else if let Ok(v) = row.try_get::<f64, _>(idx) {
                serde_json::Number::from_f64(v)
                    .map(JsonValue::Number)
                    .unwrap_or(JsonValue::Null)
            } else if let Ok(v) = row.try_get::<String, _>(idx) {
                JsonValue::String(v)
            } else if let Ok(v) = row.try_get::<Vec<u8>, _>(idx) {
                JsonValue::String(format!("<BLOB {} bytes>", v.len()))
            } else {
                JsonValue::Null
            }
        }
    }
}

/// Balances IPC chunk byte sizes for wide tables (fewer rows/chunk when dozens of columns exist).
pub(crate) fn adaptive_chunk_size(col_count: usize) -> usize {
    let cols = col_count.max(1);
    (6_000 / cols).clamp(25, STREAM_CHUNK_SIZE)
}

pub(crate) async fn stream_chunks(
    columns: &[String],
    mut rows: Vec<BTreeMap<String, JsonValue>>,
    tx: &mpsc::Sender<QueryChunk>,
) {
    if rows.is_empty() {
        let _ = tx
            .send(QueryChunk {
                columns: columns.to_vec(),
                rows: Vec::new(),
                batch_index: 0,
                is_last: true,
                masked_columns: BTreeMap::new(),
            })
            .await;
        return;
    }

    let chunk_size = adaptive_chunk_size(columns.len());
    let mut batch_index: usize = 0;
    while !rows.is_empty() {
        let take = rows.len().min(chunk_size);
        let slice: Vec<_> = rows.drain(..take).collect();
        let is_last = rows.is_empty();
        let chunk = QueryChunk {
            columns: if batch_index == 0 {
                columns.to_vec()
            } else {
                Vec::new()
            },
            rows: slice,
            batch_index,
            is_last,
            masked_columns: BTreeMap::new(),
        };
        batch_index += 1;
        if tx.send(chunk).await.is_err() {
            break;
        }
    }
}

/// Creates a sample SQLite database with tables & seed rows if it does not yet exist.
pub async fn create_demo_sqlite_db(path: &Path) -> CoreResult<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }

    let opts = SqliteConnectOptions::new()
        .filename(path)
        .create_if_missing(true);

    let pool = SqlitePoolOptions::new()
        .max_connections(1)
        .connect_with(opts)
        .await
        .map_err(|e| CoreError::ExecutionFailed(format!("failed creating demo SQLite DB: {e}")))?;

    let schema_sql = r#"
    CREATE TABLE IF NOT EXISTS customers (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        full_name TEXT NOT NULL,
        email TEXT NOT NULL UNIQUE,
        tier TEXT NOT NULL DEFAULT 'STANDARD',
        country TEXT NOT NULL DEFAULT 'CN',
        created_at TEXT NOT NULL
    );
    CREATE TABLE IF NOT EXISTS products (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        sku TEXT NOT NULL UNIQUE,
        title TEXT NOT NULL,
        category TEXT NOT NULL,
        unit_price REAL NOT NULL,
        stock_qty INTEGER NOT NULL DEFAULT 0
    );
    CREATE TABLE IF NOT EXISTS orders (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        order_no TEXT NOT NULL UNIQUE,
        customer_id INTEGER NOT NULL REFERENCES customers(id),
        status TEXT NOT NULL,
        total_amount REAL NOT NULL,
        ordered_at TEXT NOT NULL
    );
    CREATE TABLE IF NOT EXISTS order_items (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        order_id INTEGER NOT NULL REFERENCES orders(id),
        product_id INTEGER NOT NULL REFERENCES products(id),
        quantity INTEGER NOT NULL,
        unit_price REAL NOT NULL
    );
    CREATE INDEX IF NOT EXISTS idx_orders_customer ON orders(customer_id);
    CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status);
    "#;

    pool.execute(schema_sql)
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM customers")
        .fetch_one(&pool)
        .await
        .unwrap_or(0);

    if count == 0 {
        let seed_sql = r#"
        INSERT INTO customers (full_name, email, tier, country, created_at) VALUES
          ('Alice Chen', 'alice.chen@example.com', 'VIP', 'CN', '2026-01-10 09:15:00'),
          ('Bob Lin', 'bob.lin@example.com', 'STANDARD', 'CN', '2026-02-14 14:22:00'),
          ('Charlie Wu', 'charlie.wu@example.com', 'ENTERPRISE', 'SG', '2026-03-01 11:05:00'),
          ('Diana Zhao', 'diana.zhao@example.com', 'VIP', 'CN', '2026-04-18 16:40:00');

        INSERT INTO products (sku, title, category, unit_price, stock_qty) VALUES
          ('SKU-DB-01', 'NVMe SSD 2TB', 'Hardware', 1299.00, 42),
          ('SKU-DB-02', 'Mechanical Keyboard Pro', 'Peripherals', 699.50, 88),
          ('SKU-DB-03', 'USB-C 10GbE Adapter', 'Networking', 249.00, 120),
          ('SKU-DB-04', '27" 4K IPS Monitor', 'Displays', 2499.00, 15);

        INSERT INTO orders (order_no, customer_id, status, total_amount, ordered_at) VALUES
          ('ORD-2026-1001', 1, 'PAID', 1998.50, '2026-05-02 10:12:00'),
          ('ORD-2026-1002', 2, 'SHIPPED', 249.00, '2026-05-03 18:30:00'),
          ('ORD-2026-1003', 3, 'PENDING', 4998.00, '2026-05-05 08:45:00'),
          ('ORD-2026-1004', 4, 'PAID', 1299.00, '2026-05-06 13:20:00');

        INSERT INTO order_items (order_id, product_id, quantity, unit_price) VALUES
          (1, 1, 1, 1299.00),
          (1, 2, 1, 699.50),
          (2, 3, 1, 249.00),
          (3, 4, 2, 2499.00),
          (4, 1, 1, 1299.00);
        "#;
        pool.execute(seed_sql)
            .await
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;
    }

    pool.close().await;
    Ok(())
}
