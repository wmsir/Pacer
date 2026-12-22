use tauri::State;

use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{
    permission_get_connection_policy_cmd, permission_respond_approval_cmd,
    permission_save_connection_policy_cmd,
};
use pacer_sql_ast::ConnectionPolicy;

#[tauri::command]
pub async fn permission_respond_approval(
    state: State<'_, AppState>,
    approval_id: String,
    approved: bool,
) -> Result<(), String> {
    permission_respond_approval_cmd(&state, approval_id, approved).await
}

#[tauri::command]
pub fn permission_get_connection_policy(
    state: State<'_, AppState>,
    connection_id: String,
) -> Result<ConnectionPolicy, String> {
    permission_get_connection_policy_cmd(&state, connection_id)
}

#[tauri::command]
pub fn permission_save_connection_policy(
    state: State<'_, AppState>,
    policy: ConnectionPolicy,
) -> Result<ConnectionPolicy, String> {
    permission_save_connection_policy_cmd(&state, policy)
}
