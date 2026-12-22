use tauri::State;

use pacer_runtime::audit_store::{AuditFilter, AuditLogEntry, LeastPrivilegeTemplate};
use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{
    audit_generate_least_privilege_sql_cmd, audit_search_history_cmd,
};

#[tauri::command]
pub async fn audit_search_history(
    state: State<'_, AppState>,
    filter: AuditFilter,
) -> Result<Vec<AuditLogEntry>, String> {
    audit_search_history_cmd(&state, filter).await
}

#[tauri::command]
pub fn audit_generate_least_privilege_sql(
    dialect: Option<String>,
    database: Option<String>,
) -> Vec<LeastPrivilegeTemplate> {
    audit_generate_least_privilege_sql_cmd(dialect, database)
}
