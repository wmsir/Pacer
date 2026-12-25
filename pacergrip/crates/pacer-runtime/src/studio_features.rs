use std::collections::{BTreeMap, HashMap};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::{mpsc, oneshot};
use uuid::Uuid;
use zeroize::Zeroizing;

use pacer_core::{
    write_atomic_restricted_file, ConnectionMode, ConnectionProfile, DbBackend, DbEngineType,
    QueryChunk, QueryReq,
};
use pacer_io::{
    derive_errors_csv_path, execute_bulk_import, preview_import_file, read_all_rows_cancellable,
    BulkBatchSink, ExportStartRequest, ImportPreview, ImportStartRequest, IoDirection, IoFormat,
    IoJobState, IoProgressEvent, StreamingExportWriter, PROGRESS_THROTTLE_MS,
};
use pacer_mcp::{
    McpApprovalOutcome, McpApprovalRequest, McpAuditRecord, McpColumnInfo, McpHost, RawQueryOutput,
    SafeConnectionInfo, SandboxedExportOutcome,
};
use pacer_security::{
    secret_kinds, OutputRedactor, Redactor, SecretVault, VaultBackendStatus,
};
use pacer_sql_ast::{
    quote_safe_identifier, quote_safe_table_ref, ActionCategory, CallerType, ConnectionPolicy,
    Decision, DefaultSqlPolicyEngine, SqlPolicyEngine,
};

use crate::approval::ApprovalRequestPayload;
use crate::audit_store::{
    generate_least_privilege_sql_templates, AuditFilter, AuditLogEntry, LeastPrivilegeTemplate,
};
use crate::commands::{self, AppState, EventSink};

pub const IO_PROGRESS_EVENT: &str = "io:progress";
const CONNECTION_POLICIES_FILE: &str = "connection_policies.json";

/// Streamed batch emitted over Tauri v2 `Channel<ResultBatch>` by `query_stream_start`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ResultBatch {
    pub query_id: String,
    pub batch_index: usize,
    pub columns: Vec<String>,
    pub rows: Vec<Vec<Value>>,
    pub total_rows_so_far: usize,
    pub is_last: bool,
    pub duration_ms: u64,
    pub error: Option<String>,
}

/// Structured optimistic-lock cell edit sent from `EditCommitBar.vue` to `grid_commit_edits`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CellEditDelta {
    pub row_index: usize,
    pub pk_columns: Vec<String>,
    pub pk_values: Vec<Value>,
    pub column: String,
    pub old_value: Value,
    pub new_value: Value,
}

/// Conflict detail returned when optimistic locking detects a concurrent modification (`rows_affected != 1`).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CommitConflict {
    pub row_index: usize,
    pub column: String,
    pub reason: String,
}

/// Transactional commit result returned by `grid_commit_edits`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CommitOutcome {
    pub committed: bool,
    pub updated_rows: usize,
    pub conflicts: Vec<CommitConflict>,
    pub executed_sql_count: usize,
    pub message: String,
}

/// Immediate lock result returned by `vault_lock_now`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VaultLockResult {
    pub locked: bool,
    pub cleared_passwords: usize,
    pub evicted_connections: usize,
    pub vault_status: VaultBackendStatus,
}

pub(crate) fn load_connection_policies_from_disk(
    storage_dir: &Path,
) -> HashMap<String, ConnectionPolicy> {
    let path = storage_dir.join(CONNECTION_POLICIES_FILE);
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return HashMap::new();
    };
    let mut map = serde_json::from_str::<HashMap<String, ConnectionPolicy>>(&raw)
        .unwrap_or_default();
    for policy in map.values_mut() {
        policy.sanitize();
    }
    map
}

pub(crate) fn save_connection_policies_to_disk(
    storage_dir: &Path,
    policies: &HashMap<String, ConnectionPolicy>,
) -> Result<(), String> {
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string_pretty(policies).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&storage_dir.join(CONNECTION_POLICIES_FILE), json.as_bytes())
}

fn effective_policy_for_profile(state: &AppState, profile: &ConnectionProfile) -> ConnectionPolicy {
    if let Ok(guard) = state.connection_policies.read() {
        if let Some(existing) = guard.get(&profile.id) {
            let mut p = existing.clone();
            p.env = profile.env.as_str().to_string();
            p.sanitize();
            return p;
        }
    }
    let mut p = ConnectionPolicy::default_for_env(&profile.id, profile.env.as_str());
    let profile_ro = matches!(
        &profile.mode,
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } if d.read_only
    );
    p.readonly_default = profile_ro;
    p.sanitize();
    p
}

fn default_database_for_profile(profile: &ConnectionProfile) -> Option<String> {
    match &profile.mode {
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string),
        ConnectionMode::PacerManaged { .. } => profile.fingerprint.database.clone(),
    }
}

/// Streams a SQL query in `page_size` chunks (default 500) over Tauri v2 `Channel<ResultBatch>`
/// with cooperative cancellation, AST four-category policy enforcement, and SQLite audit logging.
pub async fn query_stream_start_cmd(
    state: &AppState,
    connection_id: String,
    database: Option<String>,
    sql: String,
    page_size: usize,
    on_batch: EventSink<ResultBatch>,
) -> Result<String, String> {
    let (profile, backend) = state
        .resolve_backend_pub(&connection_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let policy = effective_policy_for_profile(state, &profile);
    let engine = DefaultSqlPolicyEngine;
    let eval = engine.evaluate(&dialect, &sql, CallerType::User, &policy);
    let sql_redacted = state.redactor.redact_text(&sql);
    let query_id = Uuid::now_v7().to_string();

    let mut approval_result: Option<String> = None;
    match eval.decision {
        Decision::Deny => {
            let _ = state
                .audit_store
                .insert(AuditLogEntry {
                    id: String::new(),
                    ts_ms: chrono::Utc::now().timestamp_millis(),
                    connection_id: profile.id.clone(),
                    connection_name: profile.name.clone(),
                    env: profile.env.as_str().to_string(),
                    dialect: dialect.clone(),
                    caller_type: CallerType::User.as_str().to_string(),
                    caller_id: Some(query_id.clone()),
                    sql_redacted,
                    action_category: eval.category.as_str().to_string(),
                    policy_decision: Decision::Deny.as_str().to_string(),
                    approval_result: None,
                    duration_ms: 0,
                    row_count: None,
                    status: "denied".to_string(),
                    error_redacted: Some(eval.reason.clone()),
                })
                .await;
            return Err(format!("安全策略已拦截 ({}): {}", eval.category.as_str(), eval.reason));
        }
        Decision::Ask => {
            let req = ApprovalRequestPayload {
                approval_id: Uuid::new_v4().to_string(),
                caller_type: CallerType::User,
                caller_id: query_id.clone(),
                connection_id: profile.id.clone(),
                connection_name: profile.name.clone(),
                env: profile.env.as_str().to_string(),
                dialect: dialect.clone(),
                action_category: eval.category,
                reason: eval.reason.clone(),
                sql_redacted: sql_redacted.clone(),
                estimated_rows: None,
                timeout_sec: 120,
            };
            let outcome = state.approval.request_approval(req, None).await;
            approval_result = Some(outcome.as_str().to_string());
            if outcome != McpApprovalOutcome::ApprovedOnce {
                let reason = match outcome {
                    McpApprovalOutcome::Timeout => "审批超时（120s），已自动拒绝执行".to_string(),
                    _ => "用户已拒绝执行该语句".to_string(),
                };
                let _ = state
                    .audit_store
                    .insert(AuditLogEntry {
                        id: String::new(),
                        ts_ms: chrono::Utc::now().timestamp_millis(),
                        connection_id: profile.id.clone(),
                        connection_name: profile.name.clone(),
                        env: profile.env.as_str().to_string(),
                        dialect: dialect.clone(),
                        caller_type: CallerType::User.as_str().to_string(),
                        caller_id: Some(query_id.clone()),
                        sql_redacted,
                        action_category: eval.category.as_str().to_string(),
                        policy_decision: Decision::Ask.as_str().to_string(),
                        approval_result,
                        duration_ms: 0,
                        row_count: None,
                        status: "denied".to_string(),
                        error_redacted: Some(reason.clone()),
                    })
                    .await;
                return Err(reason);
            }
        }
        Decision::Allow => {}
    }

    let (cancel_tx, mut cancel_rx) = oneshot::channel::<()>();
    {
        let mut guard = state.running_queries.write().await;
        guard.insert(
            query_id.clone(),
            commands::RunningQueryHandle {
                cancel_tx,
                backend: Arc::clone(&backend),
            },
        );
    }

    let eff_batch_size = page_size.clamp(50, 5_000);
    let qid_ret = query_id.clone();
    let st_clone = state.clone();
    let effective_db = database.or_else(|| default_database_for_profile(&profile));

    tokio::spawn(async move {
        let started = Instant::now();
        let (chunk_tx, mut chunk_rx) = mpsc::channel::<QueryChunk>(32);
        let req = QueryReq {
            database: effective_db,
            sql: sql.clone(),
            limit: None,
            query_id: Some(query_id.clone()),
            timeout_sec: None,
        };

        let sink_clone = on_batch.clone();
        let qid_fwd = query_id.clone();
        let fwd_handle = tokio::spawn(async move {
            let mut cols: Vec<String> = Vec::new();
            let mut pending: Vec<Vec<Value>> = Vec::with_capacity(eff_batch_size);
            let mut batch_index = 0usize;
            let mut total_rows = 0usize;

            while let Some(chunk) = chunk_rx.recv().await {
                if cols.is_empty() && !chunk.columns.is_empty() {
                    cols = chunk.columns.clone();
                }
                for row_map in chunk.rows {
                    let row_vec: Vec<Value> = cols
                        .iter()
                        .map(|c| row_map.get(c).cloned().unwrap_or(Value::Null))
                        .collect();
                    pending.push(row_vec);
                    total_rows += 1;
                    if pending.len() >= eff_batch_size {
                        let out = std::mem::take(&mut pending);
                        let _ = sink_clone.send(ResultBatch {
                            query_id: qid_fwd.clone(),
                            batch_index,
                            columns: cols.clone(),
                            rows: out,
                            total_rows_so_far: total_rows,
                            is_last: false,
                            duration_ms: started.elapsed().as_millis() as u64,
                            error: None,
                        });
                        batch_index += 1;
                    }
                }
            }

            let _ = sink_clone.send(ResultBatch {
                query_id: qid_fwd,
                batch_index,
                columns: cols,
                rows: pending,
                total_rows_so_far: total_rows,
                is_last: true,
                duration_ms: started.elapsed().as_millis() as u64,
                error: None,
            });
            total_rows
        });

        let exec_res = tokio::select! {
            _ = &mut cancel_rx => {
                let _ = backend.cancel_running_query(&query_id).await;
                Err(("cancelled".to_string(), "查询已取消".to_string()))
            }
            res = backend.execute_query(req, chunk_tx) => {
                match res {
                    Ok(summary) if summary.success => Ok(summary),
                    Ok(summary) => Err((
                        "error".to_string(),
                        st_clone.redactor.redact_text(
                            summary.error_message.as_deref().unwrap_or("查询执行失败")
                        )
                    )),
                    Err(err) => Err((
                        "error".to_string(),
                        st_clone.redactor.redact_text(&err.to_string())
                    )),
                }
            }
        };

        st_clone.running_queries.write().await.remove(&query_id);
        let streamed_rows = fwd_handle.await.unwrap_or(0);
        let duration_ms = started.elapsed().as_millis() as u64;

        match exec_res {
            Ok(summary) => {
                let row_cnt = summary
                    .affected_rows
                    .map(|n| n as i64)
                    .unwrap_or(streamed_rows.max(summary.total_rows) as i64);
                let _ = st_clone
                    .audit_store
                    .insert(AuditLogEntry {
                        id: String::new(),
                        ts_ms: chrono::Utc::now().timestamp_millis(),
                        connection_id: profile.id,
                        connection_name: profile.name,
                        env: profile.env.as_str().to_string(),
                        dialect,
                        caller_type: CallerType::User.as_str().to_string(),
                        caller_id: Some(query_id),
                        sql_redacted,
                        action_category: eval.category.as_str().to_string(),
                        policy_decision: eval.decision.as_str().to_string(),
                        approval_result,
                        duration_ms: duration_ms as i64,
                        row_count: Some(row_cnt),
                        status: "ok".to_string(),
                        error_redacted: None,
                    })
                    .await;
            }
            Err((status, err_msg)) => {
                let _ = on_batch.send(ResultBatch {
                    query_id: query_id.clone(),
                    batch_index: usize::MAX,
                    columns: Vec::new(),
                    rows: Vec::new(),
                    total_rows_so_far: streamed_rows,
                    is_last: true,
                    duration_ms,
                    error: Some(err_msg.clone()),
                });
                let _ = st_clone
                    .audit_store
                    .insert(AuditLogEntry {
                        id: String::new(),
                        ts_ms: chrono::Utc::now().timestamp_millis(),
                        connection_id: profile.id,
                        connection_name: profile.name,
                        env: profile.env.as_str().to_string(),
                        dialect,
                        caller_type: CallerType::User.as_str().to_string(),
                        caller_id: Some(query_id),
                        sql_redacted,
                        action_category: eval.category.as_str().to_string(),
                        policy_decision: eval.decision.as_str().to_string(),
                        approval_result,
                        duration_ms: duration_ms as i64,
                        row_count: Some(streamed_rows as i64),
                        status,
                        error_redacted: Some(err_msg),
                    })
                    .await;
            }
        }
    });

    Ok(qid_ret)
}

/// Cancels an active streaming query both locally and at the database engine level.
pub async fn query_stream_cancel_cmd(state: &AppState, query_id: String) -> Result<(), String> {
    let _ = commands::cancel_query_cmd(state, query_id).await?;
    Ok(())
}

/// Executes structured inline grid edits inside a single atomic transaction using optimistic
/// locking (`WHERE pk = ? AND col = old_val`). Automatically rolls back and reports conflicts
/// if any row's affected row count differs from `1`.
pub async fn grid_commit_edits_cmd(
    state: &AppState,
    connection_id: String,
    database: Option<String>,
    table: String,
    deltas: Vec<CellEditDelta>,
) -> Result<CommitOutcome, String> {
    if deltas.is_empty() {
        return Ok(CommitOutcome {
            committed: true,
            updated_rows: 0,
            conflicts: Vec::new(),
            executed_sql_count: 0,
            message: "没有待提交的修改".to_string(),
        });
    }

    let (profile, backend) = state
        .resolve_backend_pub(&connection_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let eff_db = database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| default_database_for_profile(&profile))
        .unwrap_or_else(|| "main".to_string());

    // 1. Verify target table exists & retrieve columns/PK metadata.
    let tables = backend
        .list_tables(&eff_db)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let table_names: Vec<String> = tables.into_iter().map(|t| t.name).collect();
    let safe_table = quote_safe_table_ref(&dialect, Some(&eff_db), &table, Some(&table_names))
        .map_err(|e| e.to_string())?;

    let columns_meta = backend
        .list_columns(&eff_db, &table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let col_names: Vec<String> = columns_meta.iter().map(|c| c.name.clone()).collect();
    let real_pk_cols: Vec<String> = columns_meta
        .iter()
        .filter(|c| c.is_primary_key)
        .map(|c| c.name.clone())
        .collect();

    if real_pk_cols.is_empty() {
        let indexes = backend.list_indexes(&eff_db, &table).await.unwrap_or_default();
        let has_unique_non_null = indexes.iter().any(|idx| {
            idx.unique
                && !idx.columns.is_empty()
                && idx.columns.iter().all(|c| {
                    columns_meta
                        .iter()
                        .any(|m| m.name.eq_ignore_ascii_case(c) && !m.nullable)
                })
        });
        if !has_unique_non_null {
            return Err("安全限制：目标表不含主键或唯一非空索引，禁止行内事务修改".to_string());
        }
    }

    // 2. Build optimistic-lock UPDATE statements & evaluate each via 4-category AST policy engine.
    let mut statements: Vec<(usize, String, String)> = Vec::with_capacity(deltas.len());
    for delta in &deltas {
        if delta.pk_columns.is_empty() || delta.pk_columns.len() != delta.pk_values.len() {
            return Err(format!(
                "第 {} 行缺少完整主键值，无法生成乐观锁更新语句",
                delta.row_index + 1
            ));
        }
        let q_target_col = quote_safe_identifier(&dialect, &delta.column, Some(&col_names))
            .map_err(|e| e.to_string())?;
        let new_lit = sql_literal_for_value(&delta.new_value, &profile.db_type);

        let mut where_parts = Vec::with_capacity(delta.pk_columns.len() + 1);
        for (pk_col, pk_val) in delta.pk_columns.iter().zip(delta.pk_values.iter()) {
            let q_pk = quote_safe_identifier(&dialect, pk_col, Some(&col_names))
                .map_err(|e| e.to_string())?;
            if pk_val.is_null() {
                return Err(format!("主键值 `{pk_col}` 为空，拒绝执行不安全的行内更新"));
            }
            where_parts.push(format!(
                "{q_pk} = {}",
                sql_literal_for_value(pk_val, &profile.db_type)
            ));
        }
        // Optimistic lock predicate matching previous cell value
        if delta.old_value.is_null() {
            where_parts.push(format!("{q_target_col} IS NULL"));
        } else {
            where_parts.push(format!(
                "{q_target_col} = {}",
                sql_literal_for_value(&delta.old_value, &profile.db_type)
            ));
        }

        let stmt = format!(
            "UPDATE {safe_table} SET {q_target_col} = {new_lit} WHERE {}",
            where_parts.join(" AND ")
        );
        statements.push((delta.row_index, delta.column.clone(), stmt));
    }

    // 3. Policy evaluation via pacer-sql-ast (WriteDml) + single interactive approval if Ask.
    let policy = effective_policy_for_profile(state, &profile);
    let ast_engine = DefaultSqlPolicyEngine;
    let mut requires_ask = false;
    let mut combined_preview = Vec::new();
    for (_, _, stmt) in &statements {
        let eval = ast_engine.evaluate(&dialect, stmt, CallerType::User, &policy);
        if eval.decision == Decision::Deny {
            return Err(format!("权限引擎已拦截行内提交 ({}): {}", eval.category.as_str(), eval.reason));
        }
        if eval.decision == Decision::Ask {
            requires_ask = true;
        }
        combined_preview.push(state.redactor.redact_text(stmt));
    }

    let mut approval_res: Option<String> = None;
    if requires_ask {
        let req = ApprovalRequestPayload {
            approval_id: Uuid::new_v4().to_string(),
            caller_type: CallerType::User,
            caller_id: format!("grid_edit:{table}"),
            connection_id: profile.id.clone(),
            connection_name: profile.name.clone(),
            env: profile.env.as_str().to_string(),
            dialect: dialect.clone(),
            action_category: ActionCategory::WriteDml,
            reason: format!("网格行内事务提交：共 {} 项乐观锁变更", statements.len()),
            sql_redacted: combined_preview.join(";\n"),
            estimated_rows: Some(statements.len() as u64),
            timeout_sec: 120,
        };
        let outcome = state.approval.request_approval(req, None).await;
        approval_res = Some(outcome.as_str().to_string());
        if outcome != McpApprovalOutcome::ApprovedOnce {
            return Err("用户已拒绝或审批超时，已取消行内修改提交".to_string());
        }
    }

    // 4. Execute inside a single atomic transaction; rollback immediately on any conflict (`affected_rows != 1`).
    let started = Instant::now();
    let prev_tx = backend.transaction_status().await.unwrap_or_default();
    let started_tx = if prev_tx.supported && !prev_tx.in_transaction {
        backend.set_manual_transaction(true).await.is_ok()
    } else {
        false
    };

    let mut updated_rows = 0usize;
    let mut conflicts = Vec::new();
    let mut executed = 0usize;

    for (row_index, col, stmt) in &statements {
        executed += 1;
        let (tx, _rx) = mpsc::channel::<QueryChunk>(4);
        let res = backend
            .execute_query(
                QueryReq {
                    database: Some(eff_db.clone()),
                    sql: stmt.clone(),
                    limit: None,
                    query_id: None,
                    timeout_sec: Some(30),
                },
                tx,
            )
            .await;

        match res {
            Ok(summary) if summary.success => {
                let affected = summary.affected_rows.unwrap_or(0);
                if affected != 1 {
                    conflicts.push(CommitConflict {
                        row_index: *row_index,
                        column: col.clone(),
                        reason: format!(
                            "乐观锁冲突：期望影响 1 行，实际影响 {affected} 行（数据可能已被其他会话修改或删除）"
                        ),
                    });
                    break;
                }
                updated_rows += 1;
            }
            Ok(summary) => {
                conflicts.push(CommitConflict {
                    row_index: *row_index,
                    column: col.clone(),
                    reason: state.redactor.redact_text(
                        summary.error_message.as_deref().unwrap_or("执行更新失败"),
                    ),
                });
                break;
            }
            Err(err) => {
                conflicts.push(CommitConflict {
                    row_index: *row_index,
                    column: col.clone(),
                    reason: state.redactor.redact_text(&err.to_string()),
                });
                break;
            }
        }
    }

    let committed = if conflicts.is_empty() {
        if started_tx {
            let _ = backend.commit_transaction().await;
            let _ = backend.set_manual_transaction(prev_tx.manual_mode).await;
        }
        true
    } else {
        if started_tx {
            let _ = backend.rollback_transaction().await;
            let _ = backend.set_manual_transaction(prev_tx.manual_mode).await;
        }
        false
    };

    let duration_ms = started.elapsed().as_millis() as i64;
    let _ = state
        .audit_store
        .insert(AuditLogEntry {
            id: String::new(),
            ts_ms: chrono::Utc::now().timestamp_millis(),
            connection_id: profile.id,
            connection_name: profile.name,
            env: profile.env.as_str().to_string(),
            dialect,
            caller_type: CallerType::User.as_str().to_string(),
            caller_id: Some(format!("grid_edit:{table}")),
            sql_redacted: combined_preview.join(";\n"),
            action_category: ActionCategory::WriteDml.as_str().to_string(),
            policy_decision: if requires_ask { "Ask" } else { "Allow" }.to_string(),
            approval_result: approval_res,
            duration_ms,
            row_count: Some(if committed { updated_rows as i64 } else { 0 }),
            status: if committed { "ok" } else { "error" }.to_string(),
            error_redacted: conflicts.first().map(|c| c.reason.clone()),
        })
        .await;

    let message = if committed {
        format!("事务提交成功：已精确更新 {updated_rows} 处变更")
    } else {
        format!(
            "检测到并发冲突或写入失败，事务已完整回滚（{}）",
            conflicts
                .first()
                .map(|c| c.reason.as_str())
                .unwrap_or("未知错误")
        )
    };

    Ok(CommitOutcome {
        committed,
        updated_rows: if committed { updated_rows } else { 0 },
        conflicts,
        executed_sql_count: executed,
        message,
    })
}

/// Inspects an import file (CSV / XLSX / JSON / Parquet), sampling 1,000 rows for type inference
/// & target dialect SQL mapping and returning the first 50 rows plus data quality warnings.
pub async fn io_preview_import_cmd(
    state: &AppState,
    connection_id: String,
    file_path: String,
    format: IoFormat,
    sheet_name: Option<String>,
    has_headers: Option<bool>,
) -> Result<ImportPreview, String> {
    let valid_path = state.validate_read_path(&file_path)?;
    let profile = state.get_profile_pub(&connection_id)?;
    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let headers_flag = has_headers.unwrap_or(true);

    tokio::task::spawn_blocking(move || {
        preview_import_file(
            &valid_path,
            format,
            &dialect,
            sheet_name.as_deref(),
            headers_flag,
        )
        .map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

struct BackendBulkSink {
    backend: Arc<dyn DbBackend>,
    db_type: DbEngineType,
    database: Option<String>,
    safe_table: String,
    quoted_cols: Vec<String>,
    redactor: Arc<Redactor>,
}

impl BackendBulkSink {
    fn build_insert_sql(&self, rows: &[Vec<Value>]) -> String {
        let cols_clause = self.quoted_cols.join(", ");
        let mut tuples = Vec::with_capacity(rows.len());
        for row in rows {
            let vals: Vec<String> = (0..self.quoted_cols.len())
                .map(|i| {
                    let v = row.get(i).unwrap_or(&Value::Null);
                    sql_literal_for_value(v, &self.db_type)
                })
                .collect();
            tuples.push(format!("({})", vals.join(", ")));
        }
        format!(
            "INSERT INTO {} ({cols_clause}) VALUES {}",
            self.safe_table,
            tuples.join(", ")
        )
    }
}

#[async_trait]
impl BulkBatchSink for BackendBulkSink {
    async fn insert_batch(&self, _columns: &[String], rows: &[Vec<Value>]) -> Result<usize, String> {
        if rows.is_empty() {
            return Ok(0);
        }
        let sql = self.build_insert_sql(rows);
        let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
        let summary = self
            .backend
            .execute_query(
                QueryReq {
                    database: self.database.clone(),
                    sql,
                    limit: None,
                    query_id: None,
                    timeout_sec: Some(60),
                },
                tx,
            )
            .await
            .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
        if !summary.success {
            return Err(self.redactor.redact_text(
                summary.error_message.as_deref().unwrap_or("批量写入失败"),
            ));
        }
        Ok(rows.len())
    }

    async fn insert_single(&self, _columns: &[String], row: &[Value]) -> Result<(), String> {
        self.insert_batch(&[], std::slice::from_ref(&row.to_vec()))
            .await
            .map(|_| ())
    }
}

/// Launches an asynchronous streaming chunked import job, emitting throttled `io:progress` events.
pub async fn io_start_import_cmd(
    state: &AppState,
    request: ImportStartRequest,
) -> Result<String, String> {
    let valid_path = state.validate_read_path(&request.file_path)?;
    let (profile, backend) = state
        .resolve_backend_pub(&request.connection_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let eff_db = request
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| default_database_for_profile(&profile))
        .unwrap_or_else(|| "main".to_string());

    let tables = backend
        .list_tables(&eff_db)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let table_names: Vec<String> = tables.into_iter().map(|t| t.name).collect();
    let safe_table =
        quote_safe_table_ref(&dialect, Some(&eff_db), &request.table, Some(&table_names))
            .map_err(|e| e.to_string())?;

    let cols_meta = backend
        .list_columns(&eff_db, &request.table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let allowed_cols: Vec<String> = cols_meta.into_iter().map(|c| c.name).collect();

    // Policy check for WriteDml before spawning import.
    let policy = effective_policy_for_profile(state, &profile);
    let sample_sql = format!("INSERT INTO {safe_table} DEFAULT VALUES");
    let eval = DefaultSqlPolicyEngine.evaluate(&dialect, &sample_sql, CallerType::User, &policy);
    if eval.decision == Decision::Deny {
        return Err(format!("导入被安全策略拦截: {}", eval.reason));
    }
    if eval.decision == Decision::Ask {
        let outcome = state
            .approval
            .request_approval(
                ApprovalRequestPayload {
                    approval_id: Uuid::new_v4().to_string(),
                    caller_type: CallerType::User,
                    caller_id: format!("io_import:{}", request.table),
                    connection_id: profile.id.clone(),
                    connection_name: profile.name.clone(),
                    env: profile.env.as_str().to_string(),
                    dialect: dialect.clone(),
                    action_category: ActionCategory::WriteDml,
                    reason: format!("批量文件导入至表 {}（格式: {:?}）", request.table, request.format),
                    sql_redacted: format!("BULK IMPORT INTO {safe_table}"),
                    estimated_rows: None,
                    timeout_sec: 120,
                },
                None,
            )
            .await;
        if outcome != McpApprovalOutcome::ApprovedOnce {
            return Err("用户已拒绝或审批超时，取消批量导入".to_string());
        }
    }

    let job_id = Uuid::now_v7().to_string();
    let cancel_flag = state.io_jobs.register_job(&job_id);
    let ret_job_id = job_id.clone();
    let st_clone = state.clone();
    let exports_dir = state.storage_dir.join("exports");

    tokio::spawn(async move {
        let delim = request
            .delimiter
            .as_deref()
            .and_then(|s| s.as_bytes().first().copied());
        let read_path = valid_path.clone();
        let sheet = request.sheet_name.clone();
        let fmt = request.format;
        let has_hdr = request.has_headers;
        let flag_read = Arc::clone(&cancel_flag);

        let read_res = tokio::task::spawn_blocking(move || {
            read_all_rows_cancellable(&read_path, fmt, sheet.as_deref(), has_hdr, delim, &flag_read)
        })
        .await;

        let (src_headers, raw_rows, total_bytes) = match read_res {
            Ok(Ok(data)) => data,
            Ok(Err(err)) => {
                st_clone.approval.emit_host_event(
                    IO_PROGRESS_EVENT,
                    serde_json::to_value(IoProgressEvent {
                        job_id: job_id.clone(),
                        direction: IoDirection::Import,
                        rows_processed: 0,
                        bytes_processed: 0,
                        rows_per_sec: 0.0,
                        error_count: 1,
                        state: IoJobState::Failed,
                        message: Some(st_clone.redactor.redact_text(&err.to_string())),
                    })
                    .unwrap_or_else(|_| json!({})),
                );
                st_clone.io_jobs.finish_job(&job_id);
                return;
            }
            Err(err) => {
                st_clone.approval.emit_host_event(
                    IO_PROGRESS_EVENT,
                    serde_json::to_value(IoProgressEvent {
                        job_id: job_id.clone(),
                        direction: IoDirection::Import,
                        rows_processed: 0,
                        bytes_processed: 0,
                        rows_per_sec: 0.0,
                        error_count: 1,
                        state: IoJobState::Failed,
                        message: Some(err.to_string()),
                    })
                    .unwrap_or_else(|_| json!({})),
                );
                st_clone.io_jobs.finish_job(&job_id);
                return;
            }
        };

        // Resolve source->target column index mapping.
        let mut target_cols = Vec::new();
        let mut src_indices = Vec::new();
        if request.mappings.is_empty() {
            for (idx, h) in src_headers.iter().enumerate() {
                if let Some(matched) = allowed_cols.iter().find(|c| c.eq_ignore_ascii_case(h)) {
                    target_cols.push(matched.clone());
                    src_indices.push(idx);
                }
            }
        } else {
            for m in &request.mappings {
                let dst = m.target_column.trim();
                if dst.is_empty() {
                    continue;
                }
                if let Some(src_idx) = src_headers
                    .iter()
                    .position(|h| h.eq_ignore_ascii_case(m.source_column.trim()))
                {
                    if allowed_cols.iter().any(|c| c.eq_ignore_ascii_case(dst)) {
                        target_cols.push(dst.to_string());
                        src_indices.push(src_idx);
                    }
                }
            }
        }

        let quoted_cols: Vec<String> = match target_cols
            .iter()
            .map(|c| quote_safe_identifier(&dialect, c, Some(&allowed_cols)))
            .collect::<Result<Vec<_>, _>>()
        {
            Ok(v) if !v.is_empty() => v,
            _ => {
                st_clone.approval.emit_host_event(
                    IO_PROGRESS_EVENT,
                    serde_json::to_value(IoProgressEvent {
                        job_id: job_id.clone(),
                        direction: IoDirection::Import,
                        rows_processed: 0,
                        bytes_processed: 0,
                        rows_per_sec: 0.0,
                        error_count: 1,
                        state: IoJobState::Failed,
                        message: Some("未找到任何有效的目标列映射".to_string()),
                    })
                    .unwrap_or_else(|_| json!({})),
                );
                st_clone.io_jobs.finish_job(&job_id);
                return;
            }
        };

        let projected_rows: Vec<(usize, Vec<Value>)> = raw_rows
            .into_iter()
            .map(|(row_no, vals)| {
                let mapped: Vec<Value> = src_indices
                    .iter()
                    .map(|&i| vals.get(i).cloned().unwrap_or(Value::Null))
                    .collect();
                (row_no, mapped)
            })
            .collect();

        let sink = BackendBulkSink {
            backend,
            db_type: profile.db_type.clone(),
            database: Some(eff_db),
            safe_table,
            quoted_cols,
            redactor: Arc::clone(&st_clone.redactor),
        };
        let err_csv = derive_errors_csv_path(&valid_path, &exports_dir);
        let emitter_state = st_clone.clone();
        let _outcome = execute_bulk_import(
            job_id.clone(),
            target_cols,
            projected_rows,
            total_bytes,
            request.batch_size,
            request.error_strategy,
            Some(err_csv),
            cancel_flag,
            &sink,
            move |ev| {
                if let Ok(v) = serde_json::to_value(&ev) {
                    emitter_state.approval.emit_host_event(IO_PROGRESS_EVENT, v);
                }
            },
        )
        .await;

        st_clone.io_jobs.finish_job(&job_id);
    });

    Ok(ret_job_id)
}

/// Launches an asynchronous streaming export job (CSV / XLSX / JSON-NDJSON / Parquet) emitting `io:progress`.
pub async fn io_start_export_cmd(
    state: &AppState,
    request: ExportStartRequest,
) -> Result<String, String> {
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出无水印本地数据文件（CSV/XLSX/JSON/Parquet），请通过企业治理平台发起带水印加密导出申请"
                .to_string(),
        );
    }
    let valid_out = state.validate_write_path_pub(&request.file_path)?;
    let (profile, backend) = state
        .resolve_backend_pub(&request.connection_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let dialect = profile.db_type.as_pacer_db_type().to_string();
    let policy = effective_policy_for_profile(state, &profile);
    let eval = DefaultSqlPolicyEngine.evaluate(&dialect, &request.sql, CallerType::User, &policy);
    if eval.category != ActionCategory::ReadSchema || eval.decision == Decision::Deny {
        return Err(format!("导出仅支持单条只读查询（{}）", eval.reason));
    }

    let job_id = Uuid::now_v7().to_string();
    let cancel_flag = state.io_jobs.register_job(&job_id);
    let ret_job_id = job_id.clone();
    let st_clone = state.clone();
    let eff_db = request
        .database
        .or_else(|| default_database_for_profile(&profile));

    tokio::spawn(async move {
        let started = Instant::now();
        let res = run_streaming_export_job(
            &st_clone,
            &job_id,
            backend,
            eff_db,
            request.sql,
            valid_out,
            request.format,
            request.sheet_name.as_deref(),
            request.ndjson,
            request.max_rows,
            Arc::clone(&cancel_flag),
            started,
        )
        .await;

        if let Err(err_msg) = res {
            let state_kind = if cancel_flag.load(Ordering::Acquire) {
                IoJobState::Cancelled
            } else {
                IoJobState::Failed
            };
            st_clone.approval.emit_host_event(
                IO_PROGRESS_EVENT,
                serde_json::to_value(IoProgressEvent {
                    job_id: job_id.clone(),
                    direction: IoDirection::Export,
                    rows_processed: 0,
                    bytes_processed: 0,
                    rows_per_sec: 0.0,
                    error_count: if state_kind == IoJobState::Failed { 1 } else { 0 },
                    state: state_kind,
                    message: Some(st_clone.redactor.redact_text(&err_msg)),
                })
                .unwrap_or_else(|_| json!({})),
            );
        }
        st_clone.io_jobs.finish_job(&job_id);
    });

    Ok(ret_job_id)
}

#[allow(clippy::too_many_arguments)]
async fn run_streaming_export_job(
    state: &AppState,
    job_id: &str,
    backend: Arc<dyn DbBackend>,
    database: Option<String>,
    sql: String,
    out_path: PathBuf,
    format: IoFormat,
    sheet_name: Option<&str>,
    ndjson: bool,
    max_rows: Option<u32>,
    cancel_flag: Arc<AtomicBool>,
    started: Instant,
) -> Result<(usize, u64), String> {
    let mut writer = StreamingExportWriter::create(&out_path, format, sheet_name, ndjson)
        .map_err(|e| e.to_string())?;
    let (chunk_tx, mut chunk_rx) = mpsc::channel::<QueryChunk>(32);
    let qid = format!("exp-{job_id}");

    let exec_backend = Arc::clone(&backend);
    let qid_exec = qid.clone();
    let exec_task = tokio::spawn(async move {
        exec_backend
            .execute_query(
                QueryReq {
                    database,
                    sql,
                    limit: max_rows,
                    query_id: Some(qid_exec),
                    timeout_sec: Some(300),
                },
                chunk_tx,
            )
            .await
    });

    let mut cols: Vec<String> = Vec::new();
    let mut rows_written = 0usize;
    let mut last_emit = Instant::now() - Duration::from_millis(PROGRESS_THROTTLE_MS * 2);

    while let Some(chunk) = chunk_rx.recv().await {
        if cancel_flag.load(Ordering::Acquire) {
            let _ = backend.cancel_running_query(&qid).await;
            return Err("导出任务已取消".to_string());
        }
        if cols.is_empty() && !chunk.columns.is_empty() {
            cols = chunk.columns.clone();
            writer.write_header(&cols).map_err(|e| e.to_string())?;
        }
        for row_map in chunk.rows {
            let row_vec: Vec<Value> = cols
                .iter()
                .map(|c| row_map.get(c).cloned().unwrap_or(Value::Null))
                .collect();
            writer.write_row(row_vec).map_err(|e| e.to_string())?;
            rows_written += 1;
        }
        if last_emit.elapsed() >= Duration::from_millis(PROGRESS_THROTTLE_MS) {
            last_emit = Instant::now();
            let elapsed = started.elapsed().as_secs_f64().max(0.001);
            let bytes = std::fs::metadata(&out_path).map(|m| m.len()).unwrap_or(0);
            state.approval.emit_host_event(
                IO_PROGRESS_EVENT,
                serde_json::to_value(IoProgressEvent {
                    job_id: job_id.to_string(),
                    direction: IoDirection::Export,
                    rows_processed: rows_written,
                    bytes_processed: bytes,
                    rows_per_sec: (rows_written as f64) / elapsed,
                    error_count: 0,
                    state: IoJobState::Running,
                    message: None,
                })
                .unwrap_or_else(|_| json!({})),
            );
        }
    }

    match exec_task.await {
        Ok(Ok(summary)) if summary.success => {}
        Ok(Ok(summary)) => {
            return Err(summary
                .error_message
                .unwrap_or_else(|| "导出查询执行失败".to_string()));
        }
        Ok(Err(err)) => return Err(err.to_string()),
        Err(err) => return Err(err.to_string()),
    }

    let final_rows = writer.finish().map_err(|e| e.to_string())?;
    let bytes = std::fs::metadata(&out_path).map(|m| m.len()).unwrap_or(0);
    let elapsed = started.elapsed().as_secs_f64().max(0.001);
    state.approval.emit_host_event(
        IO_PROGRESS_EVENT,
        serde_json::to_value(IoProgressEvent {
            job_id: job_id.to_string(),
            direction: IoDirection::Export,
            rows_processed: final_rows,
            bytes_processed: bytes,
            rows_per_sec: (final_rows as f64) / elapsed,
            error_count: 0,
            state: IoJobState::Completed,
            message: Some(format!("导出完成：共 {final_rows} 行")),
        })
        .unwrap_or_else(|_| json!({})),
    );
    Ok((final_rows, bytes))
}

/// Cancels an active streaming import or export job.
pub async fn io_cancel_job_cmd(state: &AppState, job_id: String) -> Result<(), String> {
    state.io_jobs.cancel_job(job_id.trim());
    Ok(())
}

/// Stores a secret in the layered OS Keychain / Argon2id+AES-256-GCM vault.
/// Plaintext is immediately wrapped in `Zeroizing<String>` and registered with `Redactor`.
/// NOTE: There is intentionally NO corresponding `vault_get_secret` IPC command.
pub async fn vault_set_secret_cmd(
    state: &AppState,
    connection_id: String,
    kind: String,
    value: String,
) -> Result<(), String> {
    state.touch_activity();
    let secret = Zeroizing::new(value);
    state.redactor.register_secret(secret.as_str());
    state
        .secret_vault
        .set_secret(&connection_id, &kind, secret.clone())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    // Sync active session map for direct drivers when writing DB/SSH secrets.
    if let Ok(mut pwds) = state.passwords.write() {
        match kind.trim() {
            secret_kinds::DB_PASSWORD => {
                pwds.insert(connection_id.trim().to_string(), secret.as_str().to_string());
            }
            secret_kinds::SSH_PASSPHRASE => {
                pwds.insert(
                    format!("ssh_pass:{}", connection_id.trim()),
                    secret.as_str().to_string(),
                );
            }
            _ => {}
        }
    }
    Ok(())
}

/// Checks whether a secret exists for `(connection_id, kind)` without ever exposing plaintext.
pub async fn vault_has_secret_cmd(
    state: &AppState,
    connection_id: String,
    kind: String,
) -> Result<bool, String> {
    if state
        .secret_vault
        .has_secret(&connection_id, &kind)
        .await
        .unwrap_or(false)
    {
        return Ok(true);
    }
    if kind.trim() == secret_kinds::DB_PASSWORD {
        if let Ok(pwds) = state.passwords.read() {
            return Ok(pwds
                .get(connection_id.trim())
                .is_some_and(|v| !v.is_empty()));
        }
    }
    Ok(false)
}

/// Deletes a secret from the layered vault and active session password map.
pub async fn vault_delete_secret_cmd(
    state: &AppState,
    connection_id: String,
    kind: String,
) -> Result<(), String> {
    state
        .secret_vault
        .delete_secret(&connection_id, &kind)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    if let Ok(mut pwds) = state.passwords.write() {
        match kind.trim() {
            secret_kinds::DB_PASSWORD => {
                pwds.remove(connection_id.trim());
            }
            secret_kinds::SSH_PASSPHRASE => {
                pwds.remove(&format!("ssh_pass:{}", connection_id.trim()));
            }
            _ => {}
        }
    }
    Ok(())
}

/// Returns sanitized credential vault storage backend status (OS Keychain vs Fallback vs Locked).
pub fn vault_get_status_cmd(state: &AppState) -> VaultBackendStatus {
    state.secret_vault.status()
}

/// Sets or unlocks the user master password for the fallback Argon2id + AES-256-GCM vault.
/// If already unlocked with existing entries, atomically re-encrypts all entries under the new password.
pub async fn vault_set_master_password_cmd(
    state: &AppState,
    password: String,
) -> Result<VaultBackendStatus, String> {
    state.touch_activity();
    state
        .secret_vault
        .set_master_password_async(Zeroizing::new(password))
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    Ok(state.secret_vault.status())
}

/// Explicitly rotates the fallback vault master password, verifying `old_password` and atomically
/// re-encrypting all stored records with a fresh random salt and nonces.
pub async fn vault_change_master_password_cmd(
    state: &AppState,
    old_password: String,
    new_password: String,
) -> Result<usize, String> {
    state.touch_activity();
    state
        .secret_vault
        .change_master_password_async(Zeroizing::new(old_password), Zeroizing::new(new_password))
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))
}

/// Immediately clears and zeroizes in-memory session passwords, locks the layered secret vault
/// derived key cache, and evicts active direct database connections.
pub async fn vault_lock_now_cmd(state: &AppState) -> VaultLockResult {
    state.lock_vault_now().await
}

/// Resolves an active interactive permission approval modal request.
pub async fn permission_respond_approval_cmd(
    state: &AppState,
    approval_id: String,
    approved: bool,
) -> Result<(), String> {
    state.approval.respond(&approval_id, approved)
}

pub fn permission_get_connection_policy_cmd(
    state: &AppState,
    connection_id: String,
) -> Result<ConnectionPolicy, String> {
    let profile = state.get_profile_pub(&connection_id)?;
    Ok(effective_policy_for_profile(state, &profile))
}

pub fn permission_save_connection_policy_cmd(
    state: &AppState,
    mut policy: ConnectionPolicy,
) -> Result<ConnectionPolicy, String> {
    let profile = state.get_profile_pub(&policy.connection_id)?;
    policy.env = profile.env.as_str().to_string();
    policy.sanitize();
    let snapshot = {
        let mut guard = state
            .connection_policies
            .write()
            .map_err(|_| "策略存储锁异常".to_string())?;
        guard.insert(policy.connection_id.clone(), policy.clone());
        guard.clone()
    };
    save_connection_policies_to_disk(&state.storage_dir, &snapshot)?;
    Ok(policy)
}

pub async fn audit_search_history_cmd(
    state: &AppState,
    filter: AuditFilter,
) -> Result<Vec<AuditLogEntry>, String> {
    state.audit_store.search(filter).await
}

pub fn audit_generate_least_privilege_sql_cmd(
    dialect: Option<String>,
    database: Option<String>,
) -> Vec<LeastPrivilegeTemplate> {
    generate_least_privilege_sql_templates(dialect.as_deref(), database.as_deref())
}

fn sql_literal_for_value(val: &Value, _db_type: &DbEngineType) -> String {
    match val {
        Value::Null => "NULL".to_string(),
        Value::Bool(b) => if *b { "TRUE" } else { "FALSE" }.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => format!("'{}'", s.replace('\'', "''")),
        other => format!("'{}'", other.to_string().replace('\'', "''")),
    }
}

// ============================================================================
// Implementation of `pacer_mcp::McpHost` for `AppState`
// ============================================================================

#[async_trait]
impl McpHost for AppState {
    async fn list_safe_connections(&self, env_filter: Option<&str>) -> Vec<SafeConnectionInfo> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let server_allows_mcp = self.server_allows_local_mcp();
        let all = commands::list_connections(self).unwrap_or_default();
        let target_env = env_filter
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_ascii_uppercase);

        all.into_iter()
            .filter(|p| policy_cfg.is_profile_allowed(p, server_allows_mcp).is_ok())
            .filter(|p| {
                target_env
                    .as_deref()
                    .is_none_or(|e| p.env.as_str().eq_ignore_ascii_case(e))
            })
            .map(|p| {
                let conn_pol = effective_policy_for_profile(self, &p);
                SafeConnectionInfo {
                    connection_id: p.id.clone(),
                    name: p.name.clone(),
                    dialect: p.db_type.as_pacer_db_type().to_string(),
                    env: p.env.as_str().to_string(),
                    readonly_mode: conn_pol.readonly_default,
                    policy_summary: conn_pol.policy_summary(),
                }
            })
            .collect()
    }

    async fn get_connection_info(&self, connection_id: &str) -> Result<SafeConnectionInfo, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let p = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&p, self.server_allows_local_mcp())?;
        let conn_pol = effective_policy_for_profile(self, &p);
        Ok(SafeConnectionInfo {
            connection_id: p.id,
            name: p.name,
            dialect: p.db_type.as_pacer_db_type().to_string(),
            env: p.env.as_str().to_string(),
            readonly_mode: conn_pol.readonly_default,
            policy_summary: conn_pol.policy_summary(),
        })
    }

    async fn get_connection_policy(&self, connection_id: &str) -> Result<ConnectionPolicy, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let p = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&p, self.server_allows_local_mcp())?;
        Ok(effective_policy_for_profile(self, &p))
    }

    async fn inspect_schema(
        &self,
        connection_id: &str,
        database: Option<&str>,
        table: Option<&str>,
        include_indexes: bool,
    ) -> Result<Value, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let pre_profile = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&pre_profile, self.server_allows_local_mcp())?;
        let (profile, backend) = self.resolve_backend_pub(connection_id, None).await?;
        let eff_db = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| default_database_for_profile(&profile));

        match (eff_db, table.map(str::trim).filter(|s| !s.is_empty())) {
            (Some(db), Some(tbl)) => {
                let columns = backend
                    .list_columns(&db, tbl)
                    .await
                    .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
                let foreign_keys = backend.list_foreign_keys(&db, tbl).await.unwrap_or_default();
                let indexes = if include_indexes {
                    backend.list_indexes(&db, tbl).await.unwrap_or_default()
                } else {
                    Vec::new()
                };
                Ok(json!({
                    "connection_id": profile.id,
                    "database": db,
                    "table": tbl,
                    "columns": columns,
                    "foreign_keys": foreign_keys,
                    "indexes": indexes
                }))
            }
            (Some(db), None) => {
                let tables = backend
                    .list_tables(&db)
                    .await
                    .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
                Ok(json!({
                    "connection_id": profile.id,
                    "database": db,
                    "tables": tables
                }))
            }
            (None, _) => {
                let dbs = backend
                    .list_databases()
                    .await
                    .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
                Ok(json!({
                    "connection_id": profile.id,
                    "databases": dbs
                }))
            }
        }
    }

    async fn list_table_whitelist(
        &self,
        connection_id: &str,
        database: Option<&str>,
    ) -> Result<Vec<String>, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let pre_profile = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&pre_profile, self.server_allows_local_mcp())?;
        let (profile, backend) = self.resolve_backend_pub(connection_id, None).await?;
        let eff_db = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| default_database_for_profile(&profile))
            .unwrap_or_else(|| "main".to_string());
        let tables = backend
            .list_tables(&eff_db)
            .await
            .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
        Ok(tables.into_iter().map(|t| t.name).collect())
    }

    async fn execute_sql_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
        max_rows: usize,
        timeout_ms: u64,
    ) -> Result<RawQueryOutput, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let pre_profile = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&pre_profile, self.server_allows_local_mcp())?;
        let (profile, backend) = self.resolve_backend_pub(connection_id, None).await?;
        let eff_db = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| default_database_for_profile(&profile));
        let cap = max_rows.clamp(1, 500);
        let timeout_sec = ((timeout_ms.clamp(1_000, 15_000)) / 1_000).max(1) as u32;

        let (tx, mut rx) = mpsc::channel::<QueryChunk>(16);
        let collector = tokio::spawn(async move {
            let mut cols: Vec<String> = Vec::new();
            let mut rows: Vec<Vec<Value>> = Vec::new();
            let mut truncated = false;
            while let Some(chunk) = rx.recv().await {
                if cols.is_empty() && !chunk.columns.is_empty() {
                    cols = chunk.columns.clone();
                }
                for row_map in chunk.rows {
                    if rows.len() >= cap {
                        truncated = true;
                        continue;
                    }
                    let row_vec: Vec<Value> = cols
                        .iter()
                        .map(|c| row_map.get(c).cloned().unwrap_or(Value::Null))
                        .collect();
                    rows.push(row_vec);
                }
            }
            (cols, rows, truncated)
        });

        let summary = backend
            .execute_query(
                QueryReq {
                    database: eff_db,
                    sql: sql.to_string(),
                    limit: Some(cap as u32),
                    query_id: None,
                    timeout_sec: Some(timeout_sec),
                },
                tx,
            )
            .await
            .map_err(|e| self.redactor.redact_text(&e.to_string()))?;

        let (cols, rows, truncated) = collector.await.unwrap_or_default();
        if !summary.success {
            return Err(self.redactor.redact_text(
                summary.error_message.as_deref().unwrap_or("SQL 执行失败"),
            ));
        }

        let col_infos = cols
            .into_iter()
            .map(|name| McpColumnInfo {
                name,
                col_type: "ANY".to_string(),
            })
            .collect();
        Ok(RawQueryOutput {
            columns: col_infos,
            rows,
            rows_truncated: truncated || summary.total_rows > cap,
            affected_rows: summary.affected_rows,
        })
    }

    async fn explain_sql_for_mcp(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
    ) -> Result<RawQueryOutput, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let pre_profile = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&pre_profile, self.server_allows_local_mcp())?;
        let (profile, backend) = self.resolve_backend_pub(connection_id, None).await?;
        let eff_db = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| default_database_for_profile(&profile))
            .unwrap_or_else(|| "main".to_string());
        let exp = backend
            .explain(&eff_db, sql)
            .await
            .map_err(|e| self.redactor.redact_text(&e.to_string()))?;
        if !exp.success {
            return Err(self.redactor.redact_text(
                exp.error_message.as_deref().unwrap_or("执行计划获取失败"),
            ));
        }
        let cols: Vec<McpColumnInfo> = exp
            .columns
            .iter()
            .map(|c| McpColumnInfo {
                name: c.clone(),
                col_type: "TEXT".to_string(),
            })
            .collect();
        let rows: Vec<Vec<Value>> = exp
            .rows
            .into_iter()
            .map(|m: BTreeMap<String, Value>| {
                exp.columns
                    .iter()
                    .map(|c| m.get(c).cloned().unwrap_or(Value::Null))
                    .collect()
            })
            .collect();
        Ok(RawQueryOutput {
            columns: cols,
            rows,
            rows_truncated: false,
            affected_rows: None,
        })
    }

    async fn trigger_sandboxed_export(
        &self,
        connection_id: &str,
        database: Option<&str>,
        sql: &str,
        format: IoFormat,
    ) -> Result<SandboxedExportOutcome, String> {
        let policy_cfg = self.mcp_server.current_config().policy;
        let pre_profile = self.get_profile_pub(connection_id)?;
        policy_cfg.is_profile_allowed(&pre_profile, self.server_allows_local_mcp())?;
        let (profile, backend) = self.resolve_backend_pub(connection_id, None).await?;
        let eff_db = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| default_database_for_profile(&profile));

        // Sandbox invariant: MCP export ALWAYS writes inside `<storage_dir>/exports/` with generated filename.
        let job_id = Uuid::now_v7().to_string();
        let file_name = format!("mcp_export_{job_id}.{}", format.extension());
        let exports_dir = self.storage_dir.join("exports");
        std::fs::create_dir_all(&exports_dir).map_err(|e| e.to_string())?;
        let out_path = exports_dir.join(&file_name);

        let cancel_flag = Arc::new(AtomicBool::new(false));
        let (rows_exported, bytes_written) = run_streaming_export_job(
            self,
            &job_id,
            backend,
            eff_db,
            sql.to_string(),
            out_path,
            format,
            Some("Export"),
            false,
            Some(50_000),
            cancel_flag,
            Instant::now(),
        )
        .await?;

        Ok(SandboxedExportOutcome {
            job_id,
            format,
            relative_file_name: format!("exports/{file_name}"),
            rows_exported,
            bytes_written,
            status: "completed".to_string(),
        })
    }

    async fn request_approval(&self, req: McpApprovalRequest) -> McpApprovalOutcome {
        self.approval.request_approval(req.into(), None).await
    }

    async fn record_audit(&self, record: McpAuditRecord) {
        let _ = self
            .audit_store
            .insert(AuditLogEntry {
                id: String::new(),
                ts_ms: chrono::Utc::now().timestamp_millis(),
                connection_id: record.connection_id,
                connection_name: record.connection_name,
                env: record.env,
                dialect: record.dialect,
                caller_type: CallerType::McpAgent.as_str().to_string(),
                caller_id: Some(record.caller_id),
                sql_redacted: record.sql_redacted,
                action_category: record.action_category.as_str().to_string(),
                policy_decision: record.policy_decision.as_str().to_string(),
                approval_result: record.approval_result,
                duration_ms: record.duration_ms as i64,
                row_count: record.row_count,
                status: record.status,
                error_redacted: record.error_redacted,
            })
            .await;
    }

    async fn cancel_request(&self, caller_id: &str, request_id: &str) {
        let composite_id = format!("mcp:{caller_id}:{request_id}");
        let _ = commands::cancel_query_cmd(self, composite_id).await;
        let _ = commands::cancel_query_cmd(self, request_id.to_string()).await;
    }

    fn redactor(&self) -> Arc<Redactor> {
        Arc::clone(&self.redactor)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use pacer_core::{ConnectionMode, DirectConfig};
    use pacer_sql_ast::Decision;

    #[tokio::test]
    async fn test_grid_commit_edits_optimistic_lock_and_rollback_on_conflict() {
        let dir = std::env::temp_dir().join(format!("pacer_grid_edit_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();
        // Allow WriteDml without modal prompt in automated unit test
        let mut pol = permission_get_connection_policy_cmd(&state, demo.id.clone()).unwrap();
        pol.readonly_default = false;
        pol.user_rules[ActionCategory::WriteDml.as_index()] = Decision::Allow;
        permission_save_connection_policy_cmd(&state, pol).unwrap();

        // Ensure demo connection is writable
        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == demo.id) {
                if let ConnectionMode::Direct(DirectConfig {
                    ref mut read_only, ..
                }) = p.mode
                {
                    *read_only = false;
                }
            }
        }
        let _ = commands::disconnect_connection_cmd(&state, demo.id.clone()).await;

        let tables = commands::list_tables_cmd(&state, demo.id.clone(), "main".to_string())
            .await
            .unwrap();
        let target_table = tables
            .iter()
            .find(|t| t.name == "customers")
            .map(|t| t.name.clone())
            .unwrap_or_else(|| tables[0].name.clone());
        let cols = commands::list_columns_cmd(
            &state,
            demo.id.clone(),
            "main".to_string(),
            target_table.clone(),
        )
        .await
        .unwrap();
        let pk_col = cols
            .iter()
            .find(|c| c.is_primary_key)
            .map(|c| c.name.clone())
            .unwrap();
        let edit_col = cols
            .iter()
            .find(|c| !c.is_primary_key && c.data_type.to_ascii_uppercase().contains("TEXT"))
            .map(|c| c.name.clone())
            .unwrap_or_else(|| cols[1].name.clone());

        // Fetch first row
        let raw = state
            .execute_sql_for_mcp(
                &demo.id,
                Some("main"),
                &format!("SELECT \"{pk_col}\", \"{edit_col}\" FROM \"{target_table}\" ORDER BY \"{pk_col}\" LIMIT 2"),
                2,
                5_000,
            )
            .await
            .unwrap();
        assert!(raw.rows.len() >= 2);
        let pk0 = raw.rows[0][0].clone();
        let old0 = raw.rows[0][1].clone();
        let pk1 = raw.rows[1][0].clone();

        // 1. Valid edit commits cleanly
        let ok_res = grid_commit_edits_cmd(
            &state,
            demo.id.clone(),
            Some("main".to_string()),
            target_table.clone(),
            vec![CellEditDelta {
                row_index: 0,
                pk_columns: vec![pk_col.clone()],
                pk_values: vec![pk0.clone()],
                column: edit_col.clone(),
                old_value: old0.clone(),
                new_value: json!("Updated_Optimistic_OK"),
            }],
        )
        .await
        .unwrap();
        assert!(ok_res.committed, "expected commit ok: {}", ok_res.message);
        assert_eq!(ok_res.updated_rows, 1);

        // 2. Batch where row 0 is valid and row 1 has a stale old_value -> ENTIRE transaction MUST roll back!
        let conflict_res = grid_commit_edits_cmd(
            &state,
            demo.id.clone(),
            Some("main".to_string()),
            target_table.clone(),
            vec![
                CellEditDelta {
                    row_index: 0,
                    pk_columns: vec![pk_col.clone()],
                    pk_values: vec![pk0.clone()],
                    column: edit_col.clone(),
                    old_value: json!("Updated_Optimistic_OK"),
                    new_value: json!("Should_Be_Rolled_Back"),
                },
                CellEditDelta {
                    row_index: 1,
                    pk_columns: vec![pk_col.clone()],
                    pk_values: vec![pk1],
                    column: edit_col.clone(),
                    old_value: json!("STALE_CONCURRENT_VALUE_MISMATCH"),
                    new_value: json!("Never_Applied"),
                },
            ],
        )
        .await
        .unwrap();
        assert!(!conflict_res.committed);
        assert_eq!(conflict_res.conflicts.len(), 1);
        assert_eq!(conflict_res.conflicts[0].row_index, 1);

        // Verify row 0 was rolled back and still holds "Updated_Optimistic_OK"
        let after = state
            .execute_sql_for_mcp(
                &demo.id,
                Some("main"),
                &format!(
                    "SELECT \"{edit_col}\" FROM \"{target_table}\" WHERE \"{pk_col}\" = {}",
                    sql_literal_for_value(&pk0, &DbEngineType::Sqlite)
                ),
                1,
                5_000,
            )
            .await
            .unwrap();
        assert_eq!(after.rows[0][0], json!("Updated_Optimistic_OK"));

        // Verify vault IPC fails closed without master password in portable mode, then unlocks,
        // stores, verifies existence, and deletes cleanly without ever exposing plaintext.
        assert!(vault_set_secret_cmd(
            &state,
            demo.id.clone(),
            secret_kinds::API_KEY.to_string(),
            "sk-live-secret-999999999999".to_string(),
        )
        .await
        .is_err());

        let status = vault_set_master_password_cmd(&state, "StudioMaster#2026".to_string())
            .await
            .unwrap();
        assert!(status.master_password_configured);

        vault_set_secret_cmd(
            &state,
            demo.id.clone(),
            secret_kinds::API_KEY.to_string(),
            "sk-live-secret-999999999999".to_string(),
        )
        .await
        .unwrap();
        assert!(
            vault_has_secret_cmd(&state, demo.id.clone(), secret_kinds::API_KEY.to_string())
                .await
                .unwrap()
        );
        vault_delete_secret_cmd(&state, demo.id.clone(), secret_kinds::API_KEY.to_string())
            .await
            .unwrap();
        assert!(
            !vault_has_secret_cmd(&state, demo.id.clone(), secret_kinds::API_KEY.to_string())
                .await
                .unwrap()
        );

        let _ = commands::disconnect_connection_cmd(&state, demo.id.clone()).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_pacer_managed_connection_blocked_from_local_mcp_by_default() {
        let dir = std::env::temp_dir().join(format!("pacer_mcp_managed_lock_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let managed_profile = ConnectionProfile {
            id: "managed-prod-1".to_string(),
            project_id: Some("pacer-managed-project".to_string()),
            source_uuid: None,
            name: "企业生产核心库(受管)".to_string(),
            db_type: DbEngineType::MySql,
            env: pacer_core::EnvLevel::Prod,
            color: Some("#dc2626".to_string()),
            comment: None,
            tags: vec!["managed".to_string()],
            resource_groups: Vec::new(),
            fingerprint: pacer_core::ConnectionFingerprint {
                db_type: DbEngineType::MySql,
                host: Some("prod.internal".to_string()),
                port: Some(3306),
                database: Some("core".to_string()),
            },
            mode: ConnectionMode::PacerManaged {
                workspace_url: "https://pacer.internal".to_string(),
                instance_id: 99,
                env: pacer_core::EnvLevel::Prod,
            },
            capabilities: pacer_core::CapabilityFlags::default(),
        };
        state.connections.write().unwrap().push(managed_profile);

        // Local Direct connection is listed, whereas enterprise PacerManaged connection is hidden & blocked
        let listed = state.list_safe_connections(None).await;
        assert!(listed.iter().any(|c| c.connection_id == demo.id));
        assert!(
            !listed.iter().any(|c| c.connection_id == "managed-prod-1"),
            "PacerManaged connection MUST NOT appear in local MCP list_connections by default"
        );
        let err = state
            .get_connection_info("managed-prod-1")
            .await
            .expect_err("PacerManaged must be blocked from MCP get_connection_info");
        assert!(err.contains("企业受管连接"));
        assert!(state
            .inspect_schema("managed-prod-1", None, None, false)
            .await
            .is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
