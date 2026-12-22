use tauri::State;

use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{grid_commit_edits_cmd, CellEditDelta, CommitOutcome};

#[tauri::command]
pub async fn grid_commit_edits(
    state: State<'_, AppState>,
    connection_id: String,
    database: Option<String>,
    table: String,
    deltas: Vec<CellEditDelta>,
) -> Result<CommitOutcome, String> {
    grid_commit_edits_cmd(&state, connection_id, database, table, deltas).await
}
