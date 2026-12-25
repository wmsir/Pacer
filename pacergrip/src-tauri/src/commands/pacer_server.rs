use std::collections::BTreeMap;

use tauri::State;

use pacer_client::{
    DesktopAuditSyncResultDto, DesktopMdmPolicy, ForwardProdTicketResultDto, ManagedQueryRequest,
    PacerInstance, SqlQueryResultDto,
};
use pacer_runtime::commands::AppState;
use pacer_runtime::pacer_server::{
    pacer_forward_prod_ticket_cmd, pacer_get_mdm_policy_cmd, pacer_managed_execute_query_cmd,
    pacer_managed_get_columns_cmd, pacer_managed_list_databases_cmd,
    pacer_managed_list_instances_cmd, pacer_managed_list_tables_cmd,
    pacer_sync_audit_to_server_cmd, ForwardProdTicketInput,
};

/// Returns the active enterprise Desktop MDM policy, optionally refreshing from Pacer Server.
#[tauri::command]
pub async fn pacer_get_mdm_policy(
    state: State<'_, AppState>,
    refresh_remote: Option<bool>,
) -> Result<DesktopMdmPolicy, String> {
    pacer_get_mdm_policy_cmd(&state, refresh_remote.unwrap_or(false)).await
}

/// Lists sanitized enterprise managed instances via Pacer Server gateway (zero DB credentials on client).
#[tauri::command]
pub async fn pacer_managed_list_instances(
    state: State<'_, AppState>,
) -> Result<Vec<PacerInstance>, String> {
    pacer_managed_list_instances_cmd(&state).await
}

/// Lists databases for a managed instance via Pacer Server enterprise gateway.
#[tauri::command]
pub async fn pacer_managed_list_databases(
    state: State<'_, AppState>,
    instance_id: i64,
) -> Result<Vec<String>, String> {
    pacer_managed_list_databases_cmd(&state, instance_id).await
}

/// Lists tables for a managed instance database via Pacer Server enterprise gateway.
#[tauri::command]
pub async fn pacer_managed_list_tables(
    state: State<'_, AppState>,
    instance_id: i64,
    db_name: String,
) -> Result<Vec<BTreeMap<String, serde_json::Value>>, String> {
    pacer_managed_list_tables_cmd(&state, instance_id, db_name).await
}

/// Lists columns for a managed instance table via Pacer Server enterprise gateway.
#[tauri::command]
pub async fn pacer_managed_get_columns(
    state: State<'_, AppState>,
    instance_id: i64,
    db_name: String,
    table_name: String,
) -> Result<Vec<BTreeMap<String, serde_json::Value>>, String> {
    pacer_managed_get_columns_cmd(&state, instance_id, db_name, table_name).await
}

/// Executes a read-only query through Pacer Server enterprise managed gateway with server-side
/// AST masking and sensitive row budget enforcement.
#[tauri::command]
pub async fn pacer_managed_execute_query(
    state: State<'_, AppState>,
    req: ManagedQueryRequest,
) -> Result<SqlQueryResultDto, String> {
    pacer_managed_execute_query_cmd(&state, req).await
}

/// Syncs recent redacted local audit entries to Pacer Server tamper-evident audit chain.
#[tauri::command]
pub async fn pacer_sync_audit_to_server(
    state: State<'_, AppState>,
    limit: Option<u32>,
) -> Result<DesktopAuditSyncResultDto, String> {
    pacer_sync_audit_to_server_cmd(&state, limit).await
}

/// Forwards an intercepted PROD DML/DDL/Admin change SQL script directly into Pacer Server
/// Web approval workflow and returns the created ticket reference.
#[tauri::command]
pub async fn pacer_forward_prod_ticket(
    state: State<'_, AppState>,
    req: ForwardProdTicketInput,
) -> Result<ForwardProdTicketResultDto, String> {
    pacer_forward_prod_ticket_cmd(&state, req).await
}
