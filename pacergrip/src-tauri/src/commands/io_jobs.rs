use tauri::State;

use pacer_io::{ExportStartRequest, ImportPreview, ImportStartRequest, IoFormat};
use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{
    io_cancel_job_cmd, io_preview_import_cmd, io_start_export_cmd, io_start_import_cmd,
};

#[tauri::command]
pub async fn io_preview_import(
    state: State<'_, AppState>,
    connection_id: String,
    file_path: String,
    format: IoFormat,
    sheet_name: Option<String>,
    has_headers: Option<bool>,
) -> Result<ImportPreview, String> {
    io_preview_import_cmd(
        &state,
        connection_id,
        file_path,
        format,
        sheet_name,
        has_headers,
    )
    .await
}

#[tauri::command]
pub async fn io_start_import(
    state: State<'_, AppState>,
    request: ImportStartRequest,
) -> Result<String, String> {
    io_start_import_cmd(&state, request).await
}

#[tauri::command]
pub async fn io_start_export(
    state: State<'_, AppState>,
    request: ExportStartRequest,
) -> Result<String, String> {
    io_start_export_cmd(&state, request).await
}

#[tauri::command]
pub async fn io_cancel_job(state: State<'_, AppState>, job_id: String) -> Result<(), String> {
    io_cancel_job_cmd(&state, job_id).await
}
