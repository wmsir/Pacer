pub mod approval;
pub mod audit;
pub mod grid_edit;
pub mod io_jobs;
pub mod pacer_server;
pub mod query_stream;
pub mod vault;

use std::collections::BTreeMap;

use tauri::ipc::Channel;
use tauri::State;
use tauri_plugin_dialog::DialogExt;
use tokio::sync::oneshot;

use pacer_core::{
    ColumnMeta, ConnectionProfile, DatabaseMeta, DbEngineType, DbeaverDiscoveryItem, ExplainResult,
    ExtensionMeta, FileStatsDto, ForeignKeyMeta, IndexMeta, MarkdownSqlBlock, ObjectSearchHit,
    OpenedFileDto, PingMetrics, QueryChunk, QueryExportProgress, QueryExportResult,
    QueryHistoryEntry, QuerySummary, RoutineMeta, SqlScriptProgress, SqlScriptRunResult, TableMeta,
    TransactionStatus, WorkspaceFileEntry, WorkspaceProject, XlsxSheetPreview,
};
use pacer_runtime::commands as rt;
use pacer_sql_ast::ScriptAnalysis;

pub use pacer_runtime::commands::{
    AppState, ConnectionDraft, DialogFilterDto, EventSink, ExportResultDto, LocalPluginManifest,
    ProjectDraft, SqlDumpRequest, SqlDumpResultDto, WorkspaceInfoDto,
};

#[tauri::command]
pub fn list_projects_cmd(state: State<'_, AppState>) -> Result<Vec<WorkspaceProject>, String> {
    rt::list_projects_cmd(&state)
}

#[tauri::command]
pub fn save_project_cmd(
    state: State<'_, AppState>,
    draft: ProjectDraft,
) -> Result<WorkspaceProject, String> {
    rt::save_project_cmd(&state, draft)
}

#[tauri::command]
pub fn delete_project_cmd(
    state: State<'_, AppState>,
    project_id: String,
) -> Result<Vec<WorkspaceProject>, String> {
    rt::delete_project_cmd(&state, project_id)
}

#[tauri::command]
pub fn ensure_project_scripts_dir_cmd(
    state: State<'_, AppState>,
    project_id: String,
) -> Result<WorkspaceProject, String> {
    rt::ensure_project_scripts_dir_cmd(&state, project_id)
}

#[tauri::command]
pub fn bind_project_root_dir_cmd(
    state: State<'_, AppState>,
    project_id: String,
    dir_path: Option<String>,
) -> Result<WorkspaceProject, String> {
    rt::bind_project_root_dir_cmd(&state, project_id, dir_path)
}

#[tauri::command]
pub fn assign_connection_project_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    project_id: String,
) -> Result<ConnectionProfile, String> {
    rt::assign_connection_project_cmd(&state, profile_id, project_id)
}

#[tauri::command]
pub fn list_connections(state: State<'_, AppState>) -> Result<Vec<ConnectionProfile>, String> {
    rt::list_connections(&state)
}

#[tauri::command]
pub async fn save_connection(
    state: State<'_, AppState>,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<ConnectionProfile, String> {
    rt::save_connection(&state, draft, password).await
}

#[tauri::command]
pub async fn set_profile_proxy_mode(
    state: State<'_, AppState>,
    profile_id: String,
    use_server_proxy: bool,
    pacer_instance_id: Option<i64>,
) -> Result<ConnectionProfile, String> {
    rt::set_profile_proxy_mode_cmd(&state, profile_id, use_server_proxy, pacer_instance_id).await
}

#[tauri::command]
pub async fn test_connection_draft_cmd(
    state: State<'_, AppState>,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<PingMetrics, String> {
    rt::test_connection_draft_cmd(&state, draft, password).await
}

#[tauri::command]
pub async fn list_databases_draft_cmd(
    state: State<'_, AppState>,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<Vec<DatabaseMeta>, String> {
    rt::list_databases_draft_cmd(&state, draft, password).await
}

#[tauri::command]
pub async fn delete_connection(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<(), String> {
    rt::delete_connection(&state, profile_id).await
}

#[tauri::command]
pub async fn test_connection_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    password: Option<String>,
) -> Result<PingMetrics, String> {
    rt::test_connection_cmd(&state, profile_id, password).await
}

#[tauri::command]
pub async fn disconnect_connection_cmd(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<bool, String> {
    rt::disconnect_connection_cmd(&state, profile_id).await
}

#[tauri::command]
pub async fn list_active_connections_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<String>, String> {
    rt::list_active_connections_cmd(&state).await
}

#[tauri::command]
pub async fn create_demo_sqlite_connection(
    state: State<'_, AppState>,
    project_id: Option<String>,
) -> Result<ConnectionProfile, String> {
    rt::create_demo_sqlite_connection(&state, project_id).await
}

#[tauri::command]
pub async fn discover_dbeaver_cmd() -> Vec<DbeaverDiscoveryItem> {
    rt::discover_dbeaver_cmd().await
}

#[tauri::command]
pub async fn pick_dialog_path_cmd(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    kind: String,
    default_path: Option<String>,
    filters: Option<Vec<DialogFilterDto>>,
) -> Result<Option<String>, String> {
    let mut builder = app.dialog().file();
    if let Some(ref flts) = filters {
        for f in flts {
            let ext_refs: Vec<&str> = f.extensions.iter().map(String::as_str).collect();
            if !ext_refs.is_empty() {
                builder = builder.add_filter(&f.name, &ext_refs);
            }
        }
    }
    if let Some(def) = default_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        if pacer_core::files::reject_traversal_components(std::path::Path::new(def)).is_ok() {
            let def_path = std::path::Path::new(def);
            let initial_dir = if def_path.is_dir() {
                Some(def_path.to_path_buf())
            } else {
                def_path
                    .parent()
                    .filter(|p| p.is_dir())
                    .map(std::path::Path::to_path_buf)
            };
            if let Some(dir) = initial_dir {
                builder = builder.set_directory(dir);
            }
        }
        if kind == "saveFile" {
            let safe_name = def.rsplit(['/', '\\']).next().unwrap_or(def);
            if !safe_name.is_empty() {
                builder = builder.set_file_name(safe_name);
            }
        }
    }

    let (tx, rx) = oneshot::channel();
    match kind.as_str() {
        "openDir" => {
            builder.pick_folder(move |picked| {
                let _ = tx.send(picked);
            });
        }
        "saveFile" => {
            builder.save_file(move |picked| {
                let _ = tx.send(picked);
            });
        }
        "openFile" | "openTextFile" => {
            builder.pick_file(move |picked| {
                let _ = tx.send(picked);
            });
        }
        other => return Err(format!("不支持的对话框类型: {other}")),
    }

    let Some(file_path) = rx
        .await
        .map_err(|e| format!("等待系统文件对话框失败: {e}"))?
    else {
        return Ok(None);
    };
    let pb = file_path
        .into_path()
        .map_err(|e| format!("所选路径不是有效本地文件系统路径: {e}"))?;

    state.approve_dialog_path(&kind, &pb).map(Some)
}

#[tauri::command]
pub async fn import_dbeaver_path_cmd(
    state: State<'_, AppState>,
    path: String,
    include_passwords: Option<bool>,
    project_id: Option<String>,
) -> Result<Vec<ConnectionProfile>, String> {
    rt::import_dbeaver_path_cmd(&state, path, include_passwords, project_id).await
}

#[tauri::command]
pub async fn import_dbeaver_text_cmd(
    state: State<'_, AppState>,
    text: String,
    project_id: Option<String>,
) -> Result<Vec<ConnectionProfile>, String> {
    rt::import_dbeaver_text_cmd(&state, text, project_id).await
}

#[tauri::command]
pub async fn export_dbeaver_json_cmd(
    state: State<'_, AppState>,
    profile_ids: Option<Vec<String>>,
) -> Result<String, String> {
    rt::export_dbeaver_json_cmd(&state, profile_ids).await
}

#[tauri::command]
pub async fn export_dbeaver_dbp_cmd(
    state: State<'_, AppState>,
    path: String,
    include_passwords: bool,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    rt::export_dbeaver_dbp_cmd(&state, path, include_passwords, profile_ids).await
}

#[tauri::command]
pub async fn export_dbeaver_folder_cmd(
    state: State<'_, AppState>,
    dir_path: String,
    include_passwords: bool,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    rt::export_dbeaver_folder_cmd(&state, dir_path, include_passwords, profile_ids).await
}

#[tauri::command]
pub async fn export_connections_xlsx_cmd(
    state: State<'_, AppState>,
    path: String,
    include_passwords: Option<bool>,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    rt::export_connections_xlsx_cmd(&state, path, include_passwords, profile_ids).await
}

#[tauri::command]
pub async fn export_rows_xlsx_cmd(
    state: State<'_, AppState>,
    path: String,
    sheet_name: String,
    columns: Vec<String>,
    rows: Vec<BTreeMap<String, serde_json::Value>>,
) -> Result<usize, String> {
    rt::export_rows_xlsx_cmd(&state, path, sheet_name, columns, rows).await
}

#[tauri::command]
pub async fn list_databases_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    password: Option<String>,
) -> Result<Vec<DatabaseMeta>, String> {
    rt::list_databases_cmd(&state, profile_id, password).await
}

#[tauri::command]
pub async fn list_tables_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
) -> Result<Vec<TableMeta>, String> {
    rt::list_tables_cmd(&state, profile_id, db_name).await
}

#[tauri::command]
pub async fn list_columns_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<ColumnMeta>, String> {
    rt::list_columns_cmd(&state, profile_id, db_name, table_name).await
}

#[tauri::command]
pub async fn get_table_ddl_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<String, String> {
    rt::get_table_ddl_cmd(&state, profile_id, db_name, table_name).await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn execute_sql_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: Option<String>,
    sql: String,
    limit: Option<u32>,
    query_id: Option<String>,
    timeout_sec: Option<u32>,
    skip_history: Option<bool>,
    session_id: Option<String>,
    on_chunk: Channel<QueryChunk>,
) -> Result<QuerySummary, String> {
    let sink = EventSink::new(move |chunk| on_chunk.send(chunk).map_err(|e| e.to_string()));
    rt::execute_sql_for_session_cmd(
        &state,
        profile_id,
        db_name,
        sql,
        limit,
        query_id,
        timeout_sec,
        skip_history,
        sink,
        session_id,
    )
    .await
}

#[tauri::command]
pub async fn explain_sql_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<ExplainResult, String> {
    rt::explain_sql_cmd(&state, profile_id, db_name, sql).await
}

#[tauri::command]
pub async fn analyze_sql_cmd(sql: String, db_type: DbEngineType) -> Result<ScriptAnalysis, String> {
    rt::analyze_sql_cmd(sql, db_type).await
}

#[tauri::command]
pub fn list_query_history_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<QueryHistoryEntry>, String> {
    rt::list_query_history_cmd(&state)
}

#[tauri::command]
pub fn list_extensions_cmd(state: State<'_, AppState>) -> Vec<ExtensionMeta> {
    rt::list_extensions_cmd(&state)
}

#[tauri::command]
pub async fn list_indexes_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<IndexMeta>, String> {
    rt::list_indexes_cmd(&state, profile_id, db_name, table_name).await
}

#[tauri::command]
pub async fn cancel_query_cmd(
    state: State<'_, AppState>,
    query_id: String,
) -> Result<bool, String> {
    rt::cancel_query_cmd(&state, query_id).await
}

#[tauri::command]
pub async fn list_foreign_keys_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<ForeignKeyMeta>, String> {
    rt::list_foreign_keys_cmd(&state, profile_id, db_name, table_name).await
}

#[tauri::command]
pub async fn list_routines_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
) -> Result<Vec<RoutineMeta>, String> {
    rt::list_routines_cmd(&state, profile_id, db_name).await
}

#[tauri::command]
pub async fn get_transaction_status_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    rt::get_transaction_status_for_session_cmd(&state, profile_id, session_id).await
}

#[tauri::command]
pub async fn set_transaction_mode_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    manual: bool,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    rt::set_transaction_mode_for_session_cmd(&state, profile_id, manual, session_id).await
}

#[tauri::command]
pub async fn commit_transaction_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    rt::commit_transaction_for_session_cmd(&state, profile_id, session_id).await
}

#[tauri::command]
pub async fn rollback_transaction_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    rt::rollback_transaction_for_session_cmd(&state, profile_id, session_id).await
}

#[tauri::command]
pub async fn format_sql_cmd(sql: String) -> Result<String, String> {
    rt::format_sql_cmd(sql).await
}

#[tauri::command]
pub async fn extract_statement_at_cursor_cmd(
    sql: String,
    cursor_offset: usize,
) -> Result<Option<String>, String> {
    rt::extract_statement_at_cursor_cmd(sql, cursor_offset).await
}

#[tauri::command]
pub async fn extract_markdown_sql_blocks_cmd(
    content: String,
) -> Result<Vec<MarkdownSqlBlock>, String> {
    rt::extract_markdown_sql_blocks_cmd(content).await
}

#[tauri::command]
pub async fn open_text_file_cmd(
    state: State<'_, AppState>,
    path: String,
    encoding_override: Option<String>,
) -> Result<OpenedFileDto, String> {
    rt::open_text_file_cmd(&state, path, encoding_override).await
}

#[tauri::command]
pub async fn save_text_file_cmd(
    state: State<'_, AppState>,
    path: String,
    content: String,
    encoding: String,
    line_ending: String,
    with_bom: bool,
) -> Result<FileStatsDto, String> {
    rt::save_text_file_cmd(&state, path, content, encoding, line_ending, with_bom).await
}

#[tauri::command]
pub async fn list_workspace_files_cmd(
    state: State<'_, AppState>,
    dir_path: String,
) -> Result<Vec<WorkspaceFileEntry>, String> {
    rt::list_workspace_files_cmd(&state, dir_path).await
}

#[tauri::command]
pub async fn create_workspace_file_cmd(
    state: State<'_, AppState>,
    parent_dir: String,
    file_name: String,
    initial_content: Option<String>,
) -> Result<OpenedFileDto, String> {
    rt::create_workspace_file_cmd(&state, parent_dir, file_name, initial_content).await
}

#[tauri::command]
pub async fn create_workspace_dir_cmd(
    state: State<'_, AppState>,
    parent_dir: String,
    dir_name: String,
) -> Result<WorkspaceFileEntry, String> {
    rt::create_workspace_dir_cmd(&state, parent_dir, dir_name).await
}

#[tauri::command]
pub async fn rename_workspace_entry_cmd(
    state: State<'_, AppState>,
    old_path: String,
    new_name: String,
) -> Result<WorkspaceFileEntry, String> {
    rt::rename_workspace_entry_cmd(&state, old_path, new_name).await
}

#[tauri::command]
pub async fn duplicate_workspace_file_cmd(
    state: State<'_, AppState>,
    source_path: String,
    new_name: Option<String>,
) -> Result<OpenedFileDto, String> {
    rt::duplicate_workspace_file_cmd(&state, source_path, new_name).await
}

#[tauri::command]
pub async fn delete_workspace_entry_cmd(
    state: State<'_, AppState>,
    target_path: String,
    recursive: Option<bool>,
) -> Result<(), String> {
    rt::delete_workspace_entry_cmd(&state, target_path, recursive).await
}

#[tauri::command]
pub async fn create_demo_markdown_file_cmd(
    state: State<'_, AppState>,
) -> Result<OpenedFileDto, String> {
    rt::create_demo_markdown_file_cmd(&state).await
}

#[tauri::command]
pub async fn reveal_in_explorer_cmd(
    state: State<'_, AppState>,
    path: String,
) -> Result<(), String> {
    rt::reveal_in_explorer_cmd(&state, path).await
}

#[tauri::command]
pub fn get_workspace_info_cmd(state: State<'_, AppState>) -> WorkspaceInfoDto {
    rt::get_workspace_info_cmd(&state)
}

#[tauri::command]
pub async fn save_console_scratch_cmd(
    state: State<'_, AppState>,
    file_name: String,
    content: String,
) -> Result<String, String> {
    rt::save_console_scratch_cmd(&state, file_name, content).await
}

#[tauri::command]
pub async fn list_local_plugins_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<LocalPluginManifest>, String> {
    rt::list_local_plugins_cmd(&state).await
}

#[tauri::command]
pub async fn create_sample_plugin_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<LocalPluginManifest>, String> {
    rt::create_sample_plugin_cmd(&state).await
}

#[tauri::command]
pub async fn search_objects_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    query: String,
) -> Result<Vec<ObjectSearchHit>, String> {
    rt::search_objects_cmd(&state, profile_id, db_name, query).await
}

#[tauri::command]
pub async fn export_sql_dump_cmd(
    state: State<'_, AppState>,
    req: SqlDumpRequest,
) -> Result<SqlDumpResultDto, String> {
    rt::export_sql_dump_cmd(&state, req).await
}

#[tauri::command]
pub async fn toggle_history_pin_cmd(
    state: State<'_, AppState>,
    history_id: String,
) -> Result<bool, String> {
    rt::toggle_history_pin_cmd(&state, history_id).await
}

#[tauri::command]
pub async fn delete_history_entry_cmd(
    state: State<'_, AppState>,
    history_id: String,
) -> Result<bool, String> {
    rt::delete_history_entry_cmd(&state, history_id).await
}

#[tauri::command]
pub async fn read_xlsx_sheet_cmd(
    state: State<'_, AppState>,
    path: String,
    sheet_name: Option<String>,
    max_rows: Option<usize>,
) -> Result<XlsxSheetPreview, String> {
    rt::read_xlsx_sheet_cmd(&state, path, sheet_name, max_rows).await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn run_sql_file_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: Option<String>,
    path: String,
    continue_on_error: bool,
    query_id: Option<String>,
    on_progress: Channel<SqlScriptProgress>,
) -> Result<SqlScriptRunResult, String> {
    let sink = EventSink::new(move |p| on_progress.send(p).map_err(|e| e.to_string()));
    rt::run_sql_file_cmd(
        &state,
        profile_id,
        db_name,
        path,
        continue_on_error,
        query_id,
        sink,
    )
    .await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn export_query_to_file_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: Option<String>,
    sql: String,
    format: String,
    path: String,
    sheet_name: Option<String>,
    query_id: Option<String>,
    on_progress: Channel<QueryExportProgress>,
) -> Result<QueryExportResult, String> {
    let sink = EventSink::new(move |p| on_progress.send(p).map_err(|e| e.to_string()));
    rt::export_query_to_file_cmd(
        &state, profile_id, db_name, sql, format, path, sheet_name, query_id, sink,
    )
    .await
}

#[tauri::command]
pub async fn check_app_update_cmd(
    state: State<'_, AppState>,
    server_url: Option<String>,
    locale: Option<String>,
    trigger: Option<String>,
) -> Result<pacer_runtime::updater::UpdateCheckResultDto, String> {
    rt::check_app_update_cmd(&state, server_url, locale, trigger).await
}

#[tauri::command]
pub async fn open_external_url_cmd(url: String) -> Result<(), String> {
    rt::open_external_url_cmd(url).await
}

// ============================================================================
// Pacer Enterprise Server Integrated Governance Commands
// ============================================================================

#[tauri::command]
pub async fn pacer_probe_server_cmd(
    server_url: String,
    allow_insecure_lan_http: Option<bool>,
) -> Result<pacer_runtime::pacer_server::PacerServerProbeDto, String> {
    pacer_runtime::pacer_server::pacer_probe_server_cmd(
        server_url,
        allow_insecure_lan_http.unwrap_or(false),
    )
    .await
}

#[tauri::command]
pub async fn pacer_get_session_cmd(
    state: State<'_, AppState>,
    verify_remote: Option<bool>,
) -> Result<pacer_runtime::pacer_server::PacerSessionDto, String> {
    pacer_runtime::pacer_server::pacer_get_session_cmd(&state, verify_remote.unwrap_or(false)).await
}

#[tauri::command]
pub async fn pacer_send_sms_code_cmd(
    server_url: String,
    allow_insecure_lan_http: Option<bool>,
    tenant_id: Option<String>,
    phone: String,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_send_sms_code_cmd(
        server_url,
        allow_insecure_lan_http.unwrap_or(false),
        tenant_id,
        phone,
    )
    .await
}

#[tauri::command]
pub async fn pacer_login_cmd(
    state: State<'_, AppState>,
    req: pacer_runtime::pacer_server::PacerLoginInput,
) -> Result<pacer_runtime::pacer_server::PacerLoginOutput, String> {
    pacer_runtime::pacer_server::pacer_login_cmd(&state, req).await
}

#[tauri::command]
pub async fn pacer_qr_generate_cmd(
    server_url: String,
    allow_insecure_lan_http: Option<bool>,
    tenant_id: Option<String>,
    channel: String,
) -> Result<pacer_client::QrLoginDto, String> {
    pacer_runtime::pacer_server::pacer_qr_generate_cmd(
        server_url,
        allow_insecure_lan_http.unwrap_or(false),
        tenant_id,
        channel,
    )
    .await
}

#[tauri::command]
pub async fn pacer_qr_poll_cmd(
    state: State<'_, AppState>,
    server_url: String,
    allow_insecure_lan_http: Option<bool>,
    tenant_id: Option<String>,
    qr_key: String,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_qr_poll_cmd(
        &state,
        server_url,
        allow_insecure_lan_http.unwrap_or(false),
        tenant_id,
        qr_key,
    )
    .await
}

#[tauri::command]
pub async fn pacer_logout_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_runtime::pacer_server::PacerSessionDto, String> {
    pacer_runtime::pacer_server::pacer_logout_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_sync_instances_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_runtime::pacer_server::PacerSyncResultDto, String> {
    pacer_runtime::pacer_server::pacer_sync_instances_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_audit_check_cmd(
    state: State<'_, AppState>,
    sql: String,
    db_type: Option<String>,
    env: Option<String>,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_audit_check_cmd(&state, sql, db_type, env).await
}

#[tauri::command]
pub async fn pacer_dry_run_cmd(
    state: State<'_, AppState>,
    instance_id: i64,
    db_name: Option<String>,
    sql_text: String,
) -> Result<pacer_client::DryRunResultDto, String> {
    pacer_runtime::pacer_server::pacer_dry_run_cmd(&state, instance_id, db_name, sql_text).await
}

#[tauri::command]
pub async fn pacer_preview_workflow_cmd(
    state: State<'_, AppState>,
    instance_id: i64,
    ticket_type: Option<String>,
    expected_rows: Option<i64>,
    sql_snippet: Option<String>,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_preview_workflow_cmd(
        &state,
        instance_id,
        ticket_type,
        expected_rows,
        sql_snippet,
    )
    .await
}

#[tauri::command]
pub async fn pacer_submit_ticket_cmd(
    state: State<'_, AppState>,
    req: pacer_client::SubmitTicketRequest,
) -> Result<pacer_client::SqlTicketDto, String> {
    pacer_runtime::pacer_server::pacer_submit_ticket_cmd(&state, req).await
}

#[tauri::command]
pub async fn pacer_ticket_workbench_cmd(
    state: State<'_, AppState>,
    page: Option<u32>,
    size: Option<u32>,
    scope: Option<String>,
    status: Option<String>,
    instance_id: Option<i64>,
    keyword: Option<String>,
) -> Result<pacer_client::TicketWorkbenchResponseDto, String> {
    pacer_runtime::pacer_server::pacer_ticket_workbench_cmd(
        &state,
        page,
        size,
        scope,
        status,
        instance_id,
        keyword,
    )
    .await
}

#[tauri::command]
pub async fn pacer_pending_approvals_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<pacer_client::PendingApprovalDto>, String> {
    pacer_runtime::pacer_server::pacer_pending_approvals_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_ticket_detail_cmd(
    state: State<'_, AppState>,
    ticket_id: String,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_ticket_detail_cmd(&state, ticket_id).await
}

#[tauri::command]
pub async fn pacer_ticket_progress_cmd(
    state: State<'_, AppState>,
    ticket_id: String,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_ticket_progress_cmd(&state, ticket_id).await
}

#[tauri::command]
pub async fn pacer_ticket_action_cmd(
    state: State<'_, AppState>,
    req: pacer_runtime::pacer_server::PacerTicketActionInput,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_ticket_action_cmd(&state, req).await
}

#[tauri::command]
pub async fn pacer_list_sessions_cmd(
    state: State<'_, AppState>,
    instance_id: i64,
) -> Result<Vec<pacer_client::DbSessionDto>, String> {
    pacer_runtime::pacer_server::pacer_list_sessions_cmd(&state, instance_id).await
}

#[tauri::command]
pub async fn pacer_kill_session_cmd(
    state: State<'_, AppState>,
    instance_id: i64,
    process_id: i64,
) -> Result<(), String> {
    pacer_runtime::pacer_server::pacer_kill_session_cmd(&state, instance_id, process_id).await
}

#[tauri::command]
pub async fn toggle_local_plugin_cmd(
    state: State<'_, AppState>,
    plugin_id: String,
    enabled: bool,
) -> Result<Vec<LocalPluginManifest>, String> {
    rt::toggle_local_plugin_cmd(&state, plugin_id, enabled).await
}

#[tauri::command]
pub async fn save_governance_plugin_cmd(
    state: State<'_, AppState>,
    manifest: LocalPluginManifest,
) -> Result<Vec<LocalPluginManifest>, String> {
    rt::save_governance_plugin_cmd(&state, manifest).await
}

#[tauri::command]
pub async fn delete_local_plugin_cmd(
    state: State<'_, AppState>,
    plugin_id: String,
) -> Result<Vec<LocalPluginManifest>, String> {
    rt::delete_local_plugin_cmd(&state, plugin_id).await
}

#[tauri::command]
pub fn pacer_get_client_prefs_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_runtime::pacer_server::PacerClientPrefsDto, String> {
    pacer_runtime::pacer_server::pacer_get_client_prefs_cmd(&state)
}

#[tauri::command]
pub fn pacer_save_client_prefs_cmd(
    state: State<'_, AppState>,
    prefs: pacer_runtime::pacer_server::PacerClientPrefsDto,
) -> Result<pacer_runtime::pacer_server::PacerClientPrefsDto, String> {
    pacer_runtime::pacer_server::pacer_save_client_prefs_cmd(&state, prefs)
}

#[tauri::command]
pub async fn pacer_get_non_prod_policy_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_client::NonProdGovernancePolicyDto, String> {
    pacer_runtime::pacer_server::pacer_get_non_prod_policy_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_update_non_prod_policy_cmd(
    state: State<'_, AppState>,
    policy: pacer_client::NonProdGovernancePolicyDto,
) -> Result<pacer_client::NonProdGovernancePolicyDto, String> {
    pacer_runtime::pacer_server::pacer_update_non_prod_policy_cmd(&state, policy).await
}

#[tauri::command]
pub async fn pacer_record_change_cmd(
    state: State<'_, AppState>,
    req: pacer_client::ClientChangeRecordRequest,
) -> Result<pacer_client::SqlTicketDto, String> {
    pacer_runtime::pacer_server::pacer_record_change_cmd(&state, req).await
}

#[tauri::command]
pub async fn pacer_custom_plugin_invoke_cmd(
    state: State<'_, AppState>,
    req: pacer_runtime::pacer_server::CustomPluginInvokeInput,
) -> Result<serde_json::Value, String> {
    pacer_runtime::pacer_server::pacer_custom_plugin_invoke_cmd(&state, req).await
}

#[tauri::command]
pub async fn pacer_list_server_drivers(
    state: State<'_, AppState>,
) -> Result<pacer_client::ServerDriverOverviewDto, String> {
    pacer_runtime::pacer_server::pacer_list_server_drivers_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_reload_server_drivers(
    state: State<'_, AppState>,
) -> Result<pacer_client::ServerDriverReloadResultDto, String> {
    pacer_runtime::pacer_server::pacer_reload_server_drivers_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_upload_server_driver(
    state: State<'_, AppState>,
    file_path: String,
    db_type: Option<String>,
    driver_class_name: Option<String>,
) -> Result<pacer_client::ServerDriverUploadResultDto, String> {
    pacer_runtime::pacer_server::pacer_upload_server_driver_cmd(
        &state,
        file_path,
        db_type,
        driver_class_name,
    )
    .await
}

#[tauri::command]
pub async fn pacer_bind_server_driver(
    state: State<'_, AppState>,
    db_type: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
) -> Result<pacer_client::ServerDriverOverviewDto, String> {
    pacer_runtime::pacer_server::pacer_bind_server_driver_cmd(
        &state,
        db_type,
        jar_file_name,
        driver_class_name,
    )
    .await
}

#[tauri::command]
pub async fn pacer_delete_server_driver(
    state: State<'_, AppState>,
    file_name: String,
) -> Result<pacer_client::ServerDriverOverviewDto, String> {
    pacer_runtime::pacer_server::pacer_delete_server_driver_cmd(&state, file_name).await
}

#[tauri::command]
pub async fn pacer_test_server_driver(
    state: State<'_, AppState>,
    db_type: String,
    jdbc_url: Option<String>,
    username: Option<String>,
    password: Option<String>,
) -> Result<pacer_client::ServerDriverTestResultDto, String> {
    pacer_runtime::pacer_server::pacer_test_server_driver_cmd(
        &state,
        db_type,
        jdbc_url,
        username,
        password,
    )
    .await
}

#[tauri::command]
pub async fn pick_jdbc_driver_jar(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
) -> Result<Option<String>, String> {
    let builder = app
        .dialog()
        .file()
        .add_filter("数据库驱动包 (.jar)", &["jar"]);
    let (tx, rx) = oneshot::channel();
    builder.pick_file(move |picked| {
        let _ = tx.send(picked);
    });
    let Some(file_path) = rx
        .await
        .map_err(|e| format!("等待系统文件对话框失败: {e}"))?
    else {
        return Ok(None);
    };
    let pb = file_path
        .into_path()
        .map_err(|e| format!("所选路径不是有效本地文件系统路径: {e}"))?;
    let is_jar = pb
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("jar"));
    if !is_jar {
        return Err("请选择扩展名为 .jar 的数据库驱动包文件".to_string());
    }
    state.approve_dialog_path("openFile", &pb).map(Some)
}

// ============================================================================
// Local External Drivers Directory (JDBC / ODBC Direct Bridge) Commands
// ============================================================================

#[tauri::command]
pub async fn local_drivers_overview(
    state: State<'_, AppState>,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_overview_cmd(&state).await
}

#[tauri::command]
pub async fn local_drivers_rescan(
    state: State<'_, AppState>,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_rescan_cmd(&state).await
}

#[tauri::command]
pub async fn local_drivers_set_config(
    state: State<'_, AppState>,
    drivers_dir: Option<String>,
    custom_java_home: Option<String>,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_set_config_cmd(&state, drivers_dir, custom_java_home).await
}

#[tauri::command]
pub async fn local_drivers_import_jar(
    state: State<'_, AppState>,
    source_path: String,
    db_type: Option<String>,
    driver_class_name: Option<String>,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_import_jar_cmd(&state, source_path, db_type, driver_class_name).await
}

#[tauri::command]
pub async fn local_drivers_delete_jar(
    state: State<'_, AppState>,
    file_name: String,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_delete_jar_cmd(&state, file_name).await
}

#[tauri::command]
pub async fn local_drivers_bind_engine(
    state: State<'_, AppState>,
    db_type: String,
    mode: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
    odbc_driver_name: Option<String>,
    odbc_connection_string: Option<String>,
) -> Result<rt::LocalDriverOverviewDto, String> {
    rt::local_drivers_bind_engine_cmd(
        &state,
        db_type,
        mode,
        jar_file_name,
        driver_class_name,
        odbc_driver_name,
        odbc_connection_string,
    )
    .await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn local_drivers_test(
    state: State<'_, AppState>,
    db_type: String,
    mode: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
    odbc_driver_name: Option<String>,
    odbc_connection_string: Option<String>,
    jdbc_url: Option<String>,
    username: Option<String>,
    password: Option<String>,
) -> Result<rt::LocalDriverTestResultDto, String> {
    rt::local_drivers_test_cmd(
        &state,
        db_type,
        mode,
        jar_file_name,
        driver_class_name,
        odbc_driver_name,
        odbc_connection_string,
        jdbc_url,
        username,
        password,
    )
    .await
}

#[tauri::command]
pub async fn local_drivers_open_dir(state: State<'_, AppState>) -> Result<String, String> {
    rt::local_drivers_open_dir_cmd(&state).await
}

#[tauri::command]
pub async fn pick_local_drivers_dir(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    title: Option<String>,
) -> Result<Option<String>, String> {
    let mut builder = app.dialog().file();
    if let Some(t) = title.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        builder = builder.set_title(t);
    }
    let (tx, rx) = oneshot::channel();
    builder.pick_folder(move |picked| {
        let _ = tx.send(picked);
    });
    let Some(dir_path) = rx
        .await
        .map_err(|e| format!("等待系统目录选择对话框失败: {e}"))?
    else {
        return Ok(None);
    };
    let pb = dir_path
        .into_path()
        .map_err(|e| format!("所选路径不是有效本地文件系统目录: {e}"))?;
    state.approve_dialog_path("openDir", &pb).map(Some)
}

#[cfg(target_os = "windows")]
fn read_windows_install_locale() -> Option<String> {
    use std::ffi::OsString;
    use std::os::windows::ffi::{OsStrExt, OsStringExt};

    #[link(name = "advapi32")]
    extern "system" {
        fn RegGetValueW(
            hkey: isize,
            lp_sub_key: *const u16,
            lp_value: *const u16,
            dw_flags: u32,
            pdw_type: *mut u32,
            pv_data: *mut u8,
            pcb_data: *mut u32,
        ) -> i32;
    }

    const HKEY_CURRENT_USER: isize = 0x8000_0001u32 as i32 as isize;
    const RRF_RT_REG_SZ: u32 = 0x0000_0002;

    let sub_key: Vec<u16> = std::ffi::OsStr::new("Software\\FWPT\\Pacer")
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();
    let value_name: Vec<u16> = std::ffi::OsStr::new("InstallLocale")
        .encode_wide()
        .chain(std::iter::once(0))
        .collect();

    let mut buf = [0u16; 64];
    let mut byte_len: u32 = (buf.len() * 2) as u32;
    let status = unsafe {
        RegGetValueW(
            HKEY_CURRENT_USER,
            sub_key.as_ptr(),
            value_name.as_ptr(),
            RRF_RT_REG_SZ,
            std::ptr::null_mut(),
            buf.as_mut_ptr() as *mut u8,
            &mut byte_len,
        )
    };
    if status != 0 || byte_len < 2 {
        return None;
    }
    let u16_len = (byte_len as usize / 2).min(buf.len());
    let slice = &buf[..u16_len];
    let end = slice.iter().position(|&c| c == 0).unwrap_or(slice.len());
    let s = OsString::from_wide(&slice[..end])
        .to_string_lossy()
        .trim()
        .to_string();
    if s.is_empty() {
        None
    } else {
        Some(s)
    }
}

#[cfg(target_os = "windows")]
fn detect_os_locale() -> Option<String> {
    use std::ffi::OsString;
    use std::os::windows::ffi::OsStringExt;

    #[link(name = "kernel32")]
    extern "system" {
        fn GetUserDefaultUILanguage() -> u16;
        fn GetUserDefaultLocaleName(lp_locale_name: *mut u16, cch_locale_name: i32) -> i32;
    }

    let lang_id = unsafe { GetUserDefaultUILanguage() };
    let mapped = match lang_id {
        0x0404 | 0x0C04 | 0x1404 => Some("zh-TW"),
        0x0804 | 0x1004 => Some("zh-CN"),
        _ => match lang_id & 0x03FF {
            0x09 => Some("en"),
            0x04 => Some("zh-CN"),
            0x07 => Some("de"),
            0x11 => Some("ja"),
            0x39 => Some("hi"),
            0x0C => Some("fr"),
            0x19 => Some("ru"),
            0x10 => Some("it"),
            0x16 => Some("pt"),
            0x12 => Some("ko"),
            0x0A => Some("es"),
            0x1F => Some("tr"),
            0x21 => Some("id"),
            0x13 => Some("nl"),
            0x01 => Some("ar"),
            0x2A => Some("vi"),
            _ => None,
        },
    };
    if let Some(tag) = mapped {
        return Some(tag.to_string());
    }

    let mut buf = [0u16; 85];
    let len = unsafe { GetUserDefaultLocaleName(buf.as_mut_ptr(), buf.len() as i32) };
    if len > 1 {
        let s = OsString::from_wide(&buf[..(len as usize - 1)])
            .to_string_lossy()
            .trim()
            .to_string();
        if !s.is_empty() {
            return Some(s);
        }
    }
    None
}

#[cfg(target_os = "macos")]
fn detect_os_locale() -> Option<String> {
    if let Ok(out) = std::process::Command::new("defaults")
        .args(["read", "-g", "AppleLanguages"])
        .output()
    {
        if out.status.success() {
            let text = String::from_utf8_lossy(&out.stdout);
            for line in text.lines() {
                let cleaned = line
                    .trim()
                    .trim_matches(|c| c == '(' || c == ')' || c == ',' || c == '"');
                if !cleaned.is_empty() {
                    return Some(cleaned.to_string());
                }
            }
        }
    }
    if let Ok(out) = std::process::Command::new("defaults")
        .args(["read", "-g", "AppleLocale"])
        .output()
    {
        if out.status.success() {
            let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
            if !s.is_empty() {
                return Some(s);
            }
        }
    }
    None
}

#[cfg(not(any(target_os = "windows", target_os = "macos")))]
fn detect_os_locale() -> Option<String> {
    for key in ["LC_ALL", "LC_MESSAGES", "LANG"] {
        if let Ok(val) = std::env::var(key) {
            let trimmed = val.trim();
            if !trimmed.is_empty() && trimmed != "C" && trimmed != "POSIX" {
                return Some(trimmed.split('.').next().unwrap_or(trimmed).to_string());
            }
        }
    }
    None
}

#[tauri::command]
pub fn get_initial_locale_cmd() -> Option<String> {
    #[cfg(target_os = "windows")]
    {
        if let Some(install_locale) = read_windows_install_locale() {
            return Some(install_locale);
        }
    }
    detect_os_locale()
}

// ============================================================================
// AI MCP Server Mode & High-Risk SQL Security Policy Commands
// ============================================================================

#[tauri::command]
pub async fn mcp_get_status(state: State<'_, AppState>) -> Result<rt::McpStatusDto, String> {
    rt::mcp_get_status_cmd(&state).await
}

#[tauri::command]
pub async fn mcp_save_config(
    state: State<'_, AppState>,
    config: rt::McpServerConfigDto,
) -> Result<rt::McpStatusDto, String> {
    rt::mcp_save_config_cmd(&state, config).await
}

#[tauri::command]
pub async fn mcp_start_server(state: State<'_, AppState>) -> Result<rt::McpStatusDto, String> {
    rt::mcp_start_server_cmd(&state).await
}

#[tauri::command]
pub async fn mcp_stop_server(state: State<'_, AppState>) -> Result<rt::McpStatusDto, String> {
    rt::mcp_stop_server_cmd(&state).await
}

#[tauri::command]
pub async fn mcp_regenerate_token(state: State<'_, AppState>) -> Result<rt::McpStatusDto, String> {
    rt::mcp_regenerate_token_cmd(&state).await
}

#[tauri::command]
pub fn mcp_evaluate_sql(
    state: State<'_, AppState>,
    sql: String,
    db_type: String,
    env: Option<String>,
    read_only: Option<bool>,
    policy: Option<rt::McpPolicyConfigDto>,
) -> Result<rt::McpPolicyEvalResultDto, String> {
    rt::mcp_evaluate_sql_cmd(&state, sql, db_type, env, read_only, policy)
}

#[tauri::command]
pub fn mcp_list_audit_logs(
    state: State<'_, AppState>,
    limit: Option<usize>,
    decision: Option<String>,
) -> Result<Vec<rt::McpAuditEntryDto>, String> {
    rt::mcp_list_audit_logs_cmd(&state, limit, decision)
}

#[tauri::command]
pub fn mcp_clear_audit_logs(state: State<'_, AppState>) -> Result<usize, String> {
    rt::mcp_clear_audit_logs_cmd(&state)
}

#[tauri::command]
pub async fn mcp_apply_preset(
    state: State<'_, AppState>,
    preset: String,
) -> Result<rt::McpStatusDto, String> {
    rt::mcp_apply_preset_cmd(&state, preset).await
}

// ============================================================================
// Portable Cross-PC Connection Bundle (.pacer-conn) & FWPT Cloud Backup Sync
// ============================================================================

#[tauri::command]
pub async fn export_pacer_bundle_cmd(
    state: State<'_, AppState>,
    path: String,
    include_passwords: Option<bool>,
    passphrase: Option<String>,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    pacer_runtime::cloud_backup::export_pacer_bundle_cmd(
        &state,
        path,
        include_passwords,
        passphrase,
        profile_ids,
    )
    .await
}

#[tauri::command]
pub async fn inspect_pacer_bundle_cmd(
    state: State<'_, AppState>,
    path: String,
) -> Result<pacer_runtime::cloud_backup::PortableBundleInspectDto, String> {
    pacer_runtime::cloud_backup::inspect_pacer_bundle_cmd(&state, path).await
}

#[tauri::command]
pub async fn import_pacer_bundle_cmd(
    state: State<'_, AppState>,
    path: String,
    passphrase: Option<String>,
    merge_mode: Option<String>,
) -> Result<pacer_runtime::cloud_backup::PortableBundleImportResultDto, String> {
    pacer_runtime::cloud_backup::import_pacer_bundle_cmd(&state, path, passphrase, merge_mode).await
}

#[tauri::command]
pub async fn pacer_cloud_backup_meta_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_client::ClientBackupMetaDto, String> {
    pacer_runtime::cloud_backup::pacer_cloud_backup_meta_cmd(&state).await
}

#[tauri::command]
pub async fn pacer_cloud_backup_upload_cmd(
    state: State<'_, AppState>,
    passphrase: Option<String>,
    include_passwords: Option<bool>,
) -> Result<pacer_client::ClientBackupMetaDto, String> {
    pacer_runtime::cloud_backup::pacer_cloud_backup_upload_cmd(&state, passphrase, include_passwords)
        .await
}

#[tauri::command]
pub async fn pacer_cloud_backup_restore_cmd(
    state: State<'_, AppState>,
    passphrase: Option<String>,
    merge_mode: Option<String>,
) -> Result<pacer_runtime::cloud_backup::CloudBackupRestoreResultDto, String> {
    pacer_runtime::cloud_backup::pacer_cloud_backup_restore_cmd(&state, passphrase, merge_mode)
        .await
}

#[tauri::command]
pub async fn pacer_cloud_backup_delete_cmd(state: State<'_, AppState>) -> Result<bool, String> {
    pacer_runtime::cloud_backup::pacer_cloud_backup_delete_cmd(&state).await
}

// ============================================================================
// v0.10.22 Competitive Parity Power Studio Commands
// ============================================================================

#[tauri::command]
pub async fn find_in_database_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::FindInDatabaseRequest,
) -> Result<pacer_runtime::studio_power::FindInDatabaseResultDto, String> {
    pacer_runtime::studio_power::find_in_database(&state, request).await
}

#[tauri::command]
pub async fn whole_db_schema_diff_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::WholeDbSchemaDiffRequest,
) -> Result<pacer_runtime::studio_power::WholeDbSchemaDiffResultDto, String> {
    pacer_runtime::studio_power::whole_db_schema_diff(&state, request).await
}

#[tauri::command]
pub async fn streaming_data_diff_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::StreamingDataDiffRequest,
) -> Result<pacer_runtime::studio_power::StreamingDataDiffResultDto, String> {
    pacer_runtime::studio_power::streaming_data_diff(&state, request).await
}

#[tauri::command]
pub async fn mock_data_insert_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::MockDataInsertRequest,
) -> Result<pacer_runtime::studio_power::MockDataInsertResultDto, String> {
    pacer_runtime::studio_power::mock_data_insert(&state, request).await
}

#[tauri::command]
pub async fn list_db_users_cmd(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<Vec<pacer_runtime::studio_power::DbUserPrivilegeDto>, String> {
    pacer_runtime::studio_power::list_db_users(&state, profile_id).await
}

#[tauri::command]
pub async fn execute_db_privilege_sql_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    statements: Vec<String>,
) -> Result<pacer_runtime::studio_power::ExecuteDbPrivilegeSqlResultDto, String> {
    pacer_runtime::studio_power::execute_db_privilege_sql(&state, profile_id, statements).await
}

#[tauri::command]
pub async fn list_db_objects_extra_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
) -> Result<pacer_runtime::studio_power::DbExtraObjectsDto, String> {
    pacer_runtime::studio_power::list_db_objects_extra(&state, profile_id, db_name).await
}

#[tauri::command]
pub async fn git_workspace_status_cmd(
    state: State<'_, AppState>,
    dir_path: String,
) -> Result<pacer_runtime::studio_power::GitWorkspaceStatusDto, String> {
    pacer_runtime::studio_power::git_workspace_status(&state, dir_path).await
}

#[tauri::command]
pub async fn git_workspace_diff_cmd(
    state: State<'_, AppState>,
    dir_path: String,
    file_path: Option<String>,
) -> Result<String, String> {
    pacer_runtime::studio_power::git_workspace_diff(&state, dir_path, file_path).await
}

#[tauri::command]
pub async fn git_workspace_commit_cmd(
    state: State<'_, AppState>,
    dir_path: String,
    message: String,
    files: Option<Vec<String>>,
) -> Result<String, String> {
    pacer_runtime::studio_power::git_workspace_commit(&state, dir_path, message, files).await
}

#[tauri::command]
pub async fn automation_list_tasks_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<pacer_runtime::studio_power::AutomationTaskDto>, String> {
    pacer_runtime::studio_power::automation_list_tasks(&state).await
}

#[tauri::command]
pub async fn automation_save_task_cmd(
    state: State<'_, AppState>,
    task: pacer_runtime::studio_power::AutomationTaskDto,
) -> Result<Vec<pacer_runtime::studio_power::AutomationTaskDto>, String> {
    pacer_runtime::studio_power::automation_save_task(&state, task).await
}

#[tauri::command]
pub async fn automation_delete_task_cmd(
    state: State<'_, AppState>,
    task_id: String,
) -> Result<Vec<pacer_runtime::studio_power::AutomationTaskDto>, String> {
    pacer_runtime::studio_power::automation_delete_task(&state, task_id).await
}

#[tauri::command]
pub async fn automation_run_task_cmd(
    state: State<'_, AppState>,
    task_id: String,
) -> Result<pacer_runtime::studio_power::AutomationRunLogDto, String> {
    pacer_runtime::studio_power::automation_run_task(&state, task_id).await
}

#[tauri::command]
pub async fn enhanced_sql_dump_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::EnhancedSqlDumpRequest,
) -> Result<pacer_runtime::studio_power::EnhancedSqlDumpResultDto, String> {
    pacer_runtime::studio_power::enhanced_sql_dump(&state, request).await
}

#[tauri::command]
pub async fn enhanced_sql_restore_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::EnhancedSqlRestoreRequest,
) -> Result<pacer_runtime::studio_power::EnhancedSqlRestoreResultDto, String> {
    pacer_runtime::studio_power::enhanced_sql_restore(&state, request).await
}

#[tauri::command]
pub async fn server_monitor_snapshot_cmd(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<pacer_runtime::studio_power::ServerMonitorSnapshotDto, String> {
    pacer_runtime::studio_power::server_monitor_snapshot(&state, profile_id).await
}

#[tauri::command]
pub async fn mongo_list_collections_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
) -> Result<Vec<pacer_runtime::studio_power::MongoCollectionInfo>, String> {
    pacer_runtime::studio_power::mongo_list_collections(&state, profile_id, db_name).await
}

#[tauri::command]
pub async fn mongo_find_documents_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::MongoFindRequest,
) -> Result<pacer_runtime::studio_power::MongoFindOutput, String> {
    pacer_runtime::studio_power::mongo_find_documents(&state, request).await
}

#[tauri::command]
pub async fn mongo_mutate_document_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::studio_power::MongoMutateRequest,
) -> Result<pacer_runtime::studio_power::MongoMutateOutput, String> {
    pacer_runtime::studio_power::mongo_mutate_document(&state, request).await
}

#[tauri::command]
pub async fn mongo_aggregate_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    collection: String,
    pipeline_json: String,
) -> Result<pacer_runtime::studio_power::MongoFindOutput, String> {
    pacer_runtime::studio_power::mongo_aggregate(
        &state,
        profile_id,
        db_name,
        collection,
        pipeline_json,
    )
    .await
}

#[tauri::command]
pub async fn mongo_list_indexes_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    collection: String,
) -> Result<Vec<pacer_runtime::studio_power::MongoIndexInfo>, String> {
    pacer_runtime::studio_power::mongo_list_indexes(&state, profile_id, db_name, collection).await
}

#[tauri::command]
pub async fn duckdb_query_local_file_cmd(
    state: State<'_, AppState>,
    file_path: String,
    sql: String,
    limit: Option<usize>,
    export_path: Option<String>,
) -> Result<pacer_runtime::studio_power::DuckDbQueryOutput, String> {
    pacer_runtime::studio_power::duckdb_query_local_file_with_export(
        &state,
        file_path,
        sql,
        limit,
        export_path,
    )
    .await
}

#[tauri::command]
pub async fn es_query_endpoint_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    method: String,
    path: String,
    body_json: Option<String>,
) -> Result<pacer_runtime::studio_power::EsEndpointResponse, String> {
    pacer_runtime::studio_power::es_query_endpoint(&state, profile_id, method, path, body_json)
        .await
}

#[tauri::command]
pub async fn parse_local_ssh_config_cmd() -> Result<Vec<pacer_core::SshConfigHostEntryDto>, String> {
    pacer_runtime::studio_power::parse_local_ssh_config().await
}

#[tauri::command]
pub async fn read_large_file_slice_cmd(
    state: State<'_, AppState>,
    path: String,
    offset_bytes: u64,
    max_bytes: Option<usize>,
) -> Result<pacer_runtime::studio_power::LargeFileSliceDto, String> {
    pacer_runtime::studio_power::read_large_file_slice(&state, path, offset_bytes, max_bytes).await
}

#[tauri::command]
pub async fn ai_sql_assist_cmd(
    request: pacer_runtime::studio_power::AiSqlAssistRequest,
) -> Result<pacer_runtime::studio_power::AiSqlAssistResultDto, String> {
    pacer_runtime::studio_power::ai_sql_assist(request).await
}

#[tauri::command]
pub async fn open_detached_editor_window_cmd(
    app: tauri::AppHandle,
    window_label: String,
    title: String,
    query_string: String,
) -> Result<bool, String> {
    use tauri::{Manager, WebviewUrl, WebviewWindowBuilder};

    let clean_label: String = window_label
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '-' || *c == '_')
        .take(48)
        .collect();
    let final_label = if clean_label.starts_with("detached-") {
        clean_label
    } else {
        format!("detached-{clean_label}")
    };

    if let Some(existing) = app.get_webview_window(&final_label) {
        let _ = existing.show();
        let _ = existing.set_focus();
        return Ok(true);
    }

    let safe_query: String = query_string
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(*c, '=' | '&' | '-' | '_' | '.' | '%'))
        .take(256)
        .collect();
    let rel_url = if safe_query.is_empty() {
        "index.html".to_string()
    } else {
        format!("index.html?{safe_query}")
    };
    let safe_title = if title.trim().is_empty() {
        "Pacer Studio".to_string()
    } else {
        title.trim().chars().take(120).collect()
    };

    WebviewWindowBuilder::new(&app, &final_label, WebviewUrl::App(rel_url.into()))
        .title(&safe_title)
        .inner_size(1240.0, 820.0)
        .min_inner_size(800.0, 560.0)
        .resizable(true)
        .build()
        .map_err(|e| format!("创建独立副屏窗口失败: {e}"))?;

    Ok(true)
}

// ============================================================================
// v0.10.23 Competitive Parity Commands (Cron, Drivers, Multi-File, Profiler, OLAP)
// ============================================================================

#[tauri::command]
pub async fn automation_list_logs_cmd(
    state: State<'_, AppState>,
    task_id: Option<String>,
) -> Result<Vec<pacer_runtime::studio_power::AutomationRunLogDto>, String> {
    pacer_runtime::studio_power::automation_list_logs(&state, task_id).await
}

#[tauri::command]
pub async fn automation_test_webhook_cmd(
    webhook_url: String,
    webhook_kind: String,
) -> Result<pacer_runtime::studio_power::WebhookTestResultDto, String> {
    pacer_runtime::studio_power::automation_test_webhook(webhook_url, webhook_kind).await
}

#[tauri::command]
pub async fn list_downloadable_jdbc_drivers_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<pacer_runtime::studio_power::DownloadableJdbcDriverDto>, String> {
    pacer_runtime::studio_power::list_downloadable_jdbc_drivers(&state).await
}

#[tauri::command]
pub async fn download_official_jdbc_driver_cmd(
    state: State<'_, AppState>,
    driver_key: String,
) -> Result<pacer_runtime::studio_power::DownloadedJdbcDriverResultDto, String> {
    pacer_runtime::studio_power::download_official_jdbc_driver(&state, driver_key).await
}

#[tauri::command]
pub async fn duckdb_query_multi_files_cmd(
    state: State<'_, AppState>,
    file_paths: Vec<String>,
    sql: String,
    limit: Option<usize>,
    export_path: Option<String>,
) -> Result<pacer_runtime::studio_power::DuckDbMultiFileQueryOutput, String> {
    pacer_runtime::studio_power::duckdb_query_multi_files_with_export(
        &state,
        file_paths,
        sql,
        limit,
        export_path,
    )
    .await
}

#[tauri::command]
pub async fn mongo_gridfs_list_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    bucket: Option<String>,
    limit: Option<u32>,
) -> Result<Vec<pacer_runtime::studio_power::MongoGridFsFileDto>, String> {
    pacer_runtime::studio_power::mongo_gridfs_list(&state, profile_id, db_name, bucket, limit).await
}

#[tauri::command]
pub async fn mongo_watch_changes_poll_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    collection: Option<String>,
    limit: Option<u32>,
) -> Result<Vec<serde_json::Value>, String> {
    pacer_runtime::studio_power::mongo_watch_changes_poll(
        &state,
        profile_id,
        db_name,
        collection,
        limit,
    )
    .await
}

#[tauri::command]
pub async fn generate_cloud_auth_token_cmd(
    request: pacer_runtime::studio_power::CloudAuthTokenRequest,
) -> Result<pacer_runtime::studio_power::CloudAuthTokenResultDto, String> {
    pacer_runtime::studio_power::generate_cloud_auth_token(request).await
}

#[tauri::command]
pub async fn profile_sql_execution_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<pacer_runtime::studio_power::SqlProfileResultDto, String> {
    pacer_runtime::studio_power::profile_sql_execution(&state, profile_id, db_name, sql).await
}

#[tauri::command]
pub async fn advise_sql_indexes_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<pacer_runtime::studio_power::IndexAdviceResultDto, String> {
    pacer_runtime::studio_power::advise_sql_indexes(&state, profile_id, db_name, sql).await
}

#[tauri::command]
pub async fn inspect_olap_cluster_metadata_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: Option<String>,
) -> Result<pacer_runtime::studio_power::OlapClusterSnapshotDto, String> {
    pacer_runtime::studio_power::inspect_olap_cluster_metadata(&state, profile_id, db_name).await
}

// ============================================================================
// v0.10.24 DataGrip Parity Commands (Sessions, Explain, Usages, Cache, Stream)
// ============================================================================

#[tauri::command]
pub async fn list_console_sessions_cmd(
    state: State<'_, AppState>,
    profile_id: Option<String>,
) -> Result<Vec<pacer_runtime::datagrip_power::ConsoleSessionInfoDto>, String> {
    pacer_runtime::datagrip_power::list_console_sessions(&state, profile_id).await
}

#[tauri::command]
pub async fn close_console_session_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    session_id: String,
) -> Result<bool, String> {
    pacer_runtime::datagrip_power::close_console_session(&state, profile_id, session_id).await
}

#[tauri::command]
pub async fn set_session_search_path_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    schemas: Vec<String>,
    session_id: Option<String>,
) -> Result<Vec<String>, String> {
    pacer_runtime::datagrip_power::set_session_search_path(
        &state, profile_id, db_name, schemas, session_id,
    )
    .await
}

#[tauri::command]
pub async fn explain_visual_plan_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    sql: String,
    analyze: Option<bool>,
) -> Result<pacer_runtime::datagrip_power::VisualExplainPlanDto, String> {
    pacer_runtime::datagrip_power::explain_visual_plan(
        &state,
        profile_id,
        db_name,
        sql,
        analyze.unwrap_or(false),
    )
    .await
}

#[tauri::command]
pub async fn find_database_object_usages_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    target_name: String,
    parent_table: Option<String>,
    workspace_dir: Option<String>,
) -> Result<Vec<pacer_runtime::datagrip_power::DbObjectUsageHitDto>, String> {
    pacer_runtime::datagrip_power::find_database_object_usages(
        &state,
        profile_id,
        db_name,
        target_name,
        parent_table,
        workspace_dir,
    )
    .await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn preview_safe_rename_refactor_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    target_kind: String,
    table_name: String,
    old_name: String,
    new_name: String,
    workspace_dir: Option<String>,
) -> Result<pacer_runtime::datagrip_power::SafeRenameRefactorPlanDto, String> {
    pacer_runtime::datagrip_power::preview_safe_rename_refactor(
        &state,
        profile_id,
        db_name,
        target_kind,
        table_name,
        old_name,
        new_name,
        workspace_dir,
    )
    .await
}

#[tauri::command]
pub async fn load_schema_cache_snapshot_cmd(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<Option<pacer_runtime::datagrip_power::SchemaCacheSnapshotDto>, String> {
    pacer_runtime::datagrip_power::load_schema_cache_snapshot(&state, profile_id).await
}

#[tauri::command]
pub async fn save_schema_cache_snapshot_cmd(
    state: State<'_, AppState>,
    snapshot: pacer_runtime::datagrip_power::SchemaCacheSnapshotDto,
) -> Result<bool, String> {
    pacer_runtime::datagrip_power::save_schema_cache_snapshot(&state, snapshot).await
}

#[tauri::command]
pub async fn run_large_sql_script_stream_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    file_path: String,
    continue_on_error: Option<bool>,
    session_id: Option<String>,
) -> Result<pacer_runtime::datagrip_power::StreamingSqlScriptProgressDto, String> {
    pacer_runtime::datagrip_power::run_large_sql_script_stream(
        &state,
        profile_id,
        db_name,
        file_path,
        continue_on_error.unwrap_or(false),
        session_id,
    )
    .await
}

// ============================================================================
// v0.10.25 Full Competitor Parity Commands
// ============================================================================

#[tauri::command]
pub async fn profile_table_data_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    sql_or_table: String,
    is_table: Option<bool>,
    sample_limit: Option<usize>,
) -> Result<pacer_runtime::competitor_power::TableDataProfileResultDto, String> {
    pacer_runtime::competitor_power::profile_table_data(
        &state,
        profile_id,
        db_name,
        sql_or_table,
        is_table.unwrap_or(true),
        sample_limit.unwrap_or(5000),
    )
    .await
}

#[tauri::command]
pub async fn analyze_lock_blocking_tree_cmd(
    state: State<'_, AppState>,
    profile_id: String,
) -> Result<pacer_runtime::competitor_power::LockBlockingAnalysisDto, String> {
    pacer_runtime::competitor_power::analyze_lock_blocking_tree(&state, profile_id).await
}

#[tauri::command]
pub async fn execute_cross_instance_federated_sql_cmd(
    state: State<'_, AppState>,
    sources: Vec<pacer_runtime::competitor_power::FederationSourceSpecDto>,
    federated_sql: String,
    limit: Option<usize>,
) -> Result<pacer_runtime::competitor_power::FederatedQueryOutputDto, String> {
    pacer_runtime::competitor_power::execute_cross_instance_federated_sql(
        &state,
        sources,
        federated_sql,
        limit.unwrap_or(1000),
    )
    .await
}

#[tauri::command]
pub async fn assess_sql_migration_compatibility_cmd(
    state: State<'_, AppState>,
    source_dialect: String,
    target_dialect: String,
    sql_or_ddl_batch: String,
    profile_id: Option<String>,
    db_name: Option<String>,
) -> Result<pacer_runtime::competitor_power::MigrationAssessmentReportDto, String> {
    pacer_runtime::competitor_power::assess_sql_migration_compatibility(
        &state,
        source_dialect,
        target_dialect,
        sql_or_ddl_batch,
        profile_id,
        db_name,
    )
    .await
}

#[tauri::command]
pub async fn seed_multi_table_fk_data_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_name: String,
    tables: Vec<pacer_runtime::competitor_power::MultiTableSeedTableSpecDto>,
    rows_per_root: Option<usize>,
    distribution: Option<String>,
    dry_run: Option<bool>,
) -> Result<pacer_runtime::competitor_power::MultiTableSeedResultDto, String> {
    pacer_runtime::competitor_power::seed_multi_table_fk_data(
        &state,
        profile_id,
        db_name,
        tables,
        rows_per_root.unwrap_or(50),
        distribution.unwrap_or_else(|| "pareto".to_string()),
        dry_run.unwrap_or(false),
    )
    .await
}

#[tauri::command]
pub async fn query_serverless_or_remote_lakehouse_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::competitor_power::ServerlessOrRemoteParquetRequest,
) -> Result<pacer_runtime::competitor_power::RemoteQueryOutputDto, String> {
    pacer_runtime::competitor_power::query_serverless_or_remote_lakehouse(&state, request).await
}

#[tauri::command]
pub async fn redis_inspect_cluster_and_memory_cmd(
    state: State<'_, AppState>,
    profile_id: String,
    db_index: Option<u32>,
    sample_keys: Option<usize>,
    publish_channel: Option<String>,
    publish_message: Option<String>,
) -> Result<pacer_runtime::competitor_power::RedisClusterAndMemoryDto, String> {
    pacer_runtime::competitor_power::redis_inspect_cluster_and_memory(
        &state,
        profile_id,
        db_index.unwrap_or(0),
        sample_keys.unwrap_or(300),
        publish_channel,
        publish_message,
    )
    .await
}

// ============================================================================
// v0.10.26 Ultimate Competitor Parity Commands (ALL async fn per desktop gate)
// ============================================================================

#[tauri::command]
pub async fn related_rows_drill_down_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::RelatedRowsDrillRequestDto,
) -> Result<pacer_runtime::ultimate_parity::RelatedRowsDrillResultDto, String> {
    pacer_runtime::ultimate_parity::related_rows_drill_down(&state, request).await
}

#[tauri::command]
pub async fn decode_binary_payload_cmd(
    request: pacer_runtime::ultimate_parity::BinaryPayloadDecodeRequestDto,
) -> Result<pacer_runtime::ultimate_parity::BinaryPayloadDecodeResultDto, String> {
    Ok(pacer_runtime::ultimate_parity::decode_binary_payload(request))
}

#[tauri::command]
pub async fn routine_debug_step_run_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::RoutineDebugRequestDto,
) -> Result<pacer_runtime::ultimate_parity::RoutineDebugResultDto, String> {
    pacer_runtime::ultimate_parity::routine_debug_step_run(&state, request).await
}

#[tauri::command]
pub async fn workspace_git_exec_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::WorkspaceGitRequestDto,
) -> Result<pacer_runtime::ultimate_parity::WorkspaceGitResultDto, String> {
    pacer_runtime::ultimate_parity::workspace_git_exec(&state, request).await
}

#[tauri::command]
pub async fn mpp_lake_stream_inspect_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::MppLakeStreamRequestDto,
) -> Result<pacer_runtime::ultimate_parity::MppLakeStreamResultDto, String> {
    pacer_runtime::ultimate_parity::mpp_lake_stream_inspect(&state, request).await
}

#[tauri::command]
pub async fn parallel_chunked_backup_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::ParallelBackupRequestDto,
) -> Result<pacer_runtime::ultimate_parity::ParallelBackupResultDto, String> {
    pacer_runtime::ultimate_parity::parallel_chunked_backup(&state, request).await
}

#[tauri::command]
pub async fn selective_table_restore_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::SelectiveRestoreRequestDto,
) -> Result<pacer_runtime::ultimate_parity::SelectiveRestoreResultDto, String> {
    pacer_runtime::ultimate_parity::selective_table_restore(&state, request).await
}

#[tauri::command]
pub async fn notebook_execute_pipeline_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::NotebookPipelineRequestDto,
) -> Result<pacer_runtime::ultimate_parity::NotebookPipelineResultDto, String> {
    pacer_runtime::ultimate_parity::notebook_execute_pipeline(&state, request).await
}

#[tauri::command]
pub async fn automation_catch_up_missed_runs_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::ultimate_parity::AutomationCatchUpRequestDto,
) -> Result<pacer_runtime::ultimate_parity::AutomationCatchUpResultDto, String> {
    pacer_runtime::ultimate_parity::automation_catch_up_missed_runs(&state, request).await
}

// ============================================================================
// v0.10.27 Next-Gen Competitor Parity Commands (ALL async fn per desktop gate)
// ============================================================================

#[tauri::command]
pub async fn vector_semantic_explore_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::VectorSemanticExploreRequestDto,
) -> Result<pacer_runtime::nextgen_parity::VectorSemanticExploreResultDto, String> {
    pacer_runtime::nextgen_parity::vector_semantic_explore(&state, request).await
}

#[tauri::command]
pub async fn cloud_tunnel_manage_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::CloudTunnelRequestDto,
) -> Result<pacer_runtime::nextgen_parity::CloudTunnelResultDto, String> {
    pacer_runtime::nextgen_parity::cloud_tunnel_manage(&state, request).await
}

#[tauri::command]
pub async fn routine_debug_session_action_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::RoutineDebugSessionActionRequestDto,
) -> Result<pacer_runtime::nextgen_parity::RoutineDebugSessionStateDto, String> {
    pacer_runtime::nextgen_parity::routine_debug_session_action(&state, request).await
}

#[tauri::command]
pub async fn streaming_volume_backup_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::StreamingVolumeBackupRequestDto,
) -> Result<pacer_runtime::nextgen_parity::StreamingVolumeBackupResultDto, String> {
    pacer_runtime::nextgen_parity::streaming_volume_backup(&state, request).await
}

#[tauri::command]
pub async fn streaming_volume_restore_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::StreamingVolumeRestoreRequestDto,
) -> Result<pacer_runtime::nextgen_parity::StreamingVolumeRestoreResultDto, String> {
    pacer_runtime::nextgen_parity::streaming_volume_restore(&state, request).await
}

#[tauri::command]
pub async fn graph_and_clickhouse_ops_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::nextgen_parity::GraphAndClickhouseRequestDto,
) -> Result<pacer_runtime::nextgen_parity::GraphAndClickhouseResultDto, String> {
    pacer_runtime::nextgen_parity::graph_and_clickhouse_ops(&state, request).await
}

#[tauri::command]
pub async fn analyze_column_lineage_local_cmd(
    request: pacer_runtime::nextgen_parity::LocalColumnLineageRequestDto,
) -> Result<pacer_runtime::nextgen_parity::LocalColumnLineageResultDto, String> {
    pacer_runtime::nextgen_parity::analyze_column_lineage_local(request)
}

#[tauri::command]
pub async fn set_tray_resident_policy_cmd(
    state: State<'_, AppState>,
    keep_in_tray: bool,
) -> Result<pacer_runtime::nextgen_parity::TrayResidentStatusDto, String> {
    pacer_runtime::nextgen_parity::set_tray_resident_policy(&state, keep_in_tray).await
}

#[tauri::command]
pub async fn get_tray_resident_status_cmd(
    state: State<'_, AppState>,
) -> Result<pacer_runtime::nextgen_parity::TrayResidentStatusDto, String> {
    pacer_runtime::nextgen_parity::get_tray_resident_status(&state).await
}

// ============================================================================
// v0.10.28 Omni Flagship Competitor Parity Commands (ALL async fn per gate)
// ============================================================================

#[tauri::command]
pub async fn discover_competitor_configs_cmd(
    state: State<'_, AppState>,
) -> Result<Vec<pacer_runtime::omni_flagship::CompetitorConfigCandidateDto>, String> {
    pacer_runtime::omni_flagship::discover_competitor_configs(&state).await
}

#[tauri::command]
pub async fn import_competitor_connections_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::CompetitorImportRequestDto,
) -> Result<pacer_runtime::omni_flagship::CompetitorImportResultDto, String> {
    pacer_runtime::omni_flagship::import_competitor_connections(&state, request).await
}

#[tauri::command]
pub async fn generate_modify_table_alter_ddl_cmd(
    request: pacer_runtime::omni_flagship::VisualModifyTableRequestDto,
) -> Result<pacer_runtime::omni_flagship::VisualModifyTablePlanDto, String> {
    pacer_runtime::omni_flagship::generate_modify_table_alter_ddl(request)
}

#[tauri::command]
pub async fn generate_database_dictionary_doc_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::DataDictionaryExportRequestDto,
) -> Result<pacer_runtime::omni_flagship::DataDictionaryExportResultDto, String> {
    pacer_runtime::omni_flagship::generate_database_dictionary_doc(&state, request).await
}

#[tauri::command]
pub async fn cross_db_table_data_sync_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::CrossDbTableSyncRequestDto,
) -> Result<pacer_runtime::omni_flagship::CrossDbTableSyncResultDto, String> {
    pacer_runtime::omni_flagship::cross_db_table_data_sync(&state, request).await
}

#[tauri::command]
pub async fn run_sql_unit_test_suite_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::StudioSqlUnitTestSuiteRequestDto,
) -> Result<pacer_runtime::omni_flagship::StudioSqlUnitTestSuiteResultDto, String> {
    pacer_runtime::omni_flagship::run_sql_unit_test_suite(&state, request).await
}

#[tauri::command]
pub async fn export_sql_lint_sarif_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::StudioSarifExportRequestDto,
) -> Result<pacer_runtime::omni_flagship::StudioSarifExportResultDto, String> {
    pacer_runtime::omni_flagship::export_sql_lint_sarif(&state, request)
}

#[tauri::command]
pub async fn lookup_fk_candidate_rows_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::FkLookupRequestDto,
) -> Result<Vec<pacer_runtime::omni_flagship::FkLookupCandidateDto>, String> {
    pacer_runtime::omni_flagship::lookup_fk_candidate_rows(&state, request).await
}

#[tauri::command]
pub async fn logical_shard_query_studio_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::omni_flagship::StudioLogicalShardQueryRequestDto,
) -> Result<pacer_runtime::omni_flagship::StudioLogicalShardQueryResultDto, String> {
    pacer_runtime::omni_flagship::logical_shard_query_studio(&state, request).await
}

// ============================================================================
// v0.10.29 Zenith Competitor Excellence Commands (ALL async fn per gate)
// ============================================================================

#[tauri::command]
pub async fn inspect_object_quick_doc_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::ObjectQuickDocRequestDto,
) -> Result<pacer_runtime::zenith_excellence::ObjectQuickDocResultDto, String> {
    pacer_runtime::zenith_excellence::inspect_object_quick_doc(&state, request).await
}

#[tauri::command]
pub async fn parse_sql_structure_outline_cmd(
    request: pacer_runtime::zenith_excellence::SqlStructureOutlineRequestDto,
) -> Result<pacer_runtime::zenith_excellence::SqlStructureOutlineResultDto, String> {
    pacer_runtime::zenith_excellence::parse_sql_structure_outline(request)
}

#[tauri::command]
pub async fn build_surgical_json_path_update_cmd(
    request: pacer_runtime::zenith_excellence::SurgicalJsonPathUpdateRequestDto,
) -> Result<pacer_runtime::zenith_excellence::SurgicalJsonPathUpdateResultDto, String> {
    pacer_runtime::zenith_excellence::build_surgical_json_path_update(request)
}

#[tauri::command]
pub async fn tail_table_live_changes_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::LiveTableTailRequestDto,
) -> Result<pacer_runtime::zenith_excellence::LiveTableTailResultDto, String> {
    pacer_runtime::zenith_excellence::tail_table_live_changes(&state, request).await
}

#[tauri::command]
pub async fn clean_and_preview_import_data_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::DirtyImportCleanRequestDto,
) -> Result<pacer_runtime::zenith_excellence::DirtyImportCleanResultDto, String> {
    pacer_runtime::zenith_excellence::clean_and_preview_import_data(&state, request).await
}

#[tauri::command]
pub async fn simulate_pg_rls_policy_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::PgRlsPolicySimRequestDto,
) -> Result<pacer_runtime::zenith_excellence::PgRlsPolicySimResultDto, String> {
    pacer_runtime::zenith_excellence::simulate_pg_rls_policy(&state, request).await
}

#[tauri::command]
pub async fn detect_plan_regression_studio_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::StudioPlanRegressionRequestDto,
) -> Result<pacer_runtime::zenith_excellence::StudioPlanRegressionResultDto, String> {
    pacer_runtime::zenith_excellence::detect_plan_regression_studio(&state, request).await
}

#[tauri::command]
pub async fn evaluate_custom_policy_dsl_studio_cmd(
    request: pacer_runtime::zenith_excellence::StudioPolicyDslEvalRequestDto,
) -> Result<pacer_runtime::zenith_excellence::StudioPolicyDslEvalResultDto, String> {
    pacer_runtime::zenith_excellence::evaluate_custom_policy_dsl_studio(request)
}

#[tauri::command]
pub async fn export_redacted_diagnostic_bundle_cmd(
    state: State<'_, AppState>,
    request: pacer_runtime::zenith_excellence::DiagnosticBundleExportRequestDto,
) -> Result<pacer_runtime::zenith_excellence::DiagnosticBundleExportResultDto, String> {
    pacer_runtime::zenith_excellence::export_redacted_diagnostic_bundle(&state, request).await
}
