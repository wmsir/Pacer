use tauri::State;

use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{vault_has_secret_cmd, vault_set_secret_cmd};

/// Writes a secret into the layered vault. Plaintext is never returned to the frontend.
#[tauri::command]
pub async fn vault_set_secret(
    state: State<'_, AppState>,
    connection_id: String,
    kind: String,
    value: String,
) -> Result<(), String> {
    vault_set_secret_cmd(&state, connection_id, kind, value).await
}

/// Checks whether a secret exists for `(connection_id, kind)` (boolean only; zero plaintext exposure).
#[tauri::command]
pub async fn vault_has_secret(
    state: State<'_, AppState>,
    connection_id: String,
    kind: String,
) -> Result<bool, String> {
    vault_has_secret_cmd(&state, connection_id, kind).await
}
