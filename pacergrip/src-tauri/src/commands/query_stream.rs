use tauri::ipc::Channel;
use tauri::State;

use pacer_runtime::commands::{AppState, EventSink};
use pacer_runtime::studio_features::{
    query_stream_cancel_cmd, query_stream_start_cmd, ResultBatch,
};

#[tauri::command]
pub async fn query_stream_start(
    state: State<'_, AppState>,
    connection_id: String,
    database: Option<String>,
    sql: String,
    page_size: usize,
    on_batch: Channel<ResultBatch>,
) -> Result<String, String> {
    let sink = EventSink::new(move |batch| on_batch.send(batch).map_err(|e| e.to_string()));
    query_stream_start_cmd(&state, connection_id, database, sql, page_size, sink).await
}

#[tauri::command]
pub async fn query_stream_cancel(
    state: State<'_, AppState>,
    query_id: String,
) -> Result<(), String> {
    query_stream_cancel_cmd(&state, query_id).await
}
