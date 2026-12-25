use tauri::State;

use pacer_runtime::commands::AppState;
use pacer_runtime::studio_features::{
    vault_change_master_password_cmd, vault_delete_secret_cmd, vault_get_status_cmd,
    vault_has_secret_cmd, vault_lock_now_cmd, vault_set_master_password_cmd, vault_set_secret_cmd,
    VaultLockResult,
};
use pacer_security::VaultBackendStatus;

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

/// Removes a stored secret from the layered vault and active session password table.
#[tauri::command]
pub async fn vault_delete_secret(
    state: State<'_, AppState>,
    connection_id: String,
    kind: String,
) -> Result<(), String> {
    vault_delete_secret_cmd(&state, connection_id, kind).await
}

/// Exposes sanitized backend status (OS Keychain vs Fallback vs Locked) to the UI.
#[tauri::command]
pub fn vault_get_status(state: State<'_, AppState>) -> VaultBackendStatus {
    vault_get_status_cmd(&state)
}

/// Configures or unlocks the user master password for the fallback encrypted vault.
#[tauri::command]
pub async fn vault_set_master_password(
    state: State<'_, AppState>,
    password: String,
) -> Result<VaultBackendStatus, String> {
    vault_set_master_password_cmd(&state, password).await
}

/// Rotates the fallback vault master password and atomically re-encrypts all existing entries.
#[tauri::command]
pub async fn vault_change_master_password(
    state: State<'_, AppState>,
    old_password: String,
    new_password: String,
) -> Result<usize, String> {
    vault_change_master_password_cmd(&state, old_password, new_password).await
}

/// Immediately clears in-memory session passwords and locks the credential vault key cache.
#[tauri::command]
pub async fn vault_lock_now(state: State<'_, AppState>) -> Result<VaultLockResult, String> {
    Ok(vault_lock_now_cmd(&state).await)
}
