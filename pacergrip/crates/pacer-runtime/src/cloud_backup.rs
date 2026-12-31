use std::collections::{BTreeMap, HashMap, HashSet};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

use pacer_core::{
    write_atomic_restricted_file, ConnectionMode, ConnectionProfile, WorkspaceProject,
};
use pacer_security::{
    decrypt_portable_payload, encrypt_portable_payload, secret_kinds, EncryptedPortableEnvelope,
    SecretVault, PORTABLE_ENVELOPE_FORMAT,
};

use crate::commands::{AppState, ExportResultDto};

pub const PORTABLE_BUNDLE_FORMAT: &str = "pacer-connection-bundle";
pub const PORTABLE_BUNDLE_VERSION: u32 = 1;
const MAX_PORTABLE_BUNDLE_BYTES: usize = 8 * 1024 * 1024;
const PACER_MANAGED_PROJECT_ID: &str = "pacer-managed-project";

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PortableConnectionBundle {
    pub format: String,
    pub version: u32,
    pub exported_at: String,
    #[serde(default)]
    pub device_name: String,
    #[serde(default)]
    pub app_version: String,
    #[serde(default)]
    pub include_credentials: bool,
    #[serde(default)]
    pub projects: Vec<WorkspaceProject>,
    #[serde(default)]
    pub connections: Vec<ConnectionProfile>,
    /// Credential map keyed by profile ID (DB password) or `ssh_pwd:<id>` / `ssh_pass:<id>` / `ssl_key_pwd:<id>`.
    /// Never includes platform session tokens (`__pacer_server_*`, `__pacer_plugin_*`).
    #[serde(default)]
    pub credentials: BTreeMap<String, String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PortableBundleInspectDto {
    pub format: String,
    pub encrypted: bool,
    pub include_credentials: bool,
    pub exported_at: Option<String>,
    pub device_name: Option<String>,
    pub app_version: Option<String>,
    pub project_count: usize,
    pub connection_count: usize,
    pub credential_count: usize,
    pub connection_names: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PortableBundleImportResultDto {
    pub imported_projects: usize,
    pub imported_connections: usize,
    pub updated_connections: usize,
    pub imported_credentials: usize,
    pub warnings: Vec<String>,
    pub profiles: Vec<ConnectionProfile>,
}

fn current_device_name() -> String {
    for env_key in ["COMPUTERNAME", "HOSTNAME", "HOST", "USER", "USERNAME"] {
        if let Ok(val) = std::env::var(env_key) {
            let clean = val.trim();
            if !clean.is_empty() {
                return clean.chars().take(64).collect();
            }
        }
    }
    "Pacer-Desktop".to_string()
}

fn is_portable_connection(profile: &ConnectionProfile) -> bool {
    !matches!(profile.mode, ConnectionMode::PacerManaged { .. })
}

fn is_allowed_credential_key_for_profiles(key: &str, allowed_ids: &HashSet<String>) -> bool {
    if key.starts_with("__pacer_server_") || key.starts_with("__pacer_plugin_") {
        return false;
    }
    if allowed_ids.contains(key) {
        return true;
    }
    for prefix in ["ssh_pwd:", "ssh_pass:", "ssl_key_pwd:"] {
        if let Some(pid) = key.strip_prefix(prefix) {
            if allowed_ids.contains(pid) {
                return true;
            }
        }
    }
    false
}

/// Collects all local (non-managed) projects, connections, and associated database/SSH/SSL secrets
/// into a self-contained `PortableConnectionBundle`.
pub async fn build_portable_bundle(
    state: &AppState,
    include_credentials: bool,
    profile_ids: Option<Vec<String>>,
) -> Result<PortableConnectionBundle, String> {
    let selected_all = state.filter_profiles_pub(profile_ids)?;
    let connections: Vec<ConnectionProfile> = selected_all
        .into_iter()
        .filter(is_portable_connection)
        .collect();

    let allowed_ids: HashSet<String> = connections.iter().map(|c| c.id.clone()).collect();
    let referenced_project_ids: HashSet<String> = connections
        .iter()
        .filter_map(|c| c.project_id.clone())
        .collect();

    let all_projects = state
        .projects
        .read()
        .map_err(|e| e.to_string())?
        .clone();
    let projects: Vec<WorkspaceProject> = all_projects
        .into_iter()
        .filter(|p| {
            p.id != PACER_MANAGED_PROJECT_ID
                && (referenced_project_ids.is_empty()
                    || referenced_project_ids.contains(&p.id)
                    || connections.is_empty())
        })
        .collect();

    let mut credentials = BTreeMap::new();
    if include_credentials && !allowed_ids.is_empty() {
        let mem_and_disk = state.collect_passwords_pub();
        for (k, v) in mem_and_disk {
            if !v.is_empty() && is_allowed_credential_key_for_profiles(&k, &allowed_ids) {
                credentials.insert(k, v);
            }
        }
        // Also pull any secrets stored exclusively in LayeredSecretVault (Keychain / v4 vault)
        for pid in &allowed_ids {
            let extra_keys: [(String, &str); 4] = [
                (pid.clone(), secret_kinds::DB_PASSWORD),
                (format!("ssh_pwd:{pid}"), secret_kinds::SSH_PASSWORD),
                (format!("ssh_pass:{pid}"), secret_kinds::SSH_PASSPHRASE),
                (format!("ssl_key_pwd:{pid}"), secret_kinds::SSL_CLIENT_KEY_PASS),
            ];
            for (cred_key, secret_kind) in extra_keys {
                if let std::collections::btree_map::Entry::Vacant(entry) =
                    credentials.entry(cred_key)
                {
                    if let Ok(Some(val)) = state.secret_vault.get_secret(pid, secret_kind).await {
                        if !val.is_empty() {
                            entry.insert(val.to_string());
                        }
                    }
                }
            }
        }
    }

    Ok(PortableConnectionBundle {
        format: PORTABLE_BUNDLE_FORMAT.to_string(),
        version: PORTABLE_BUNDLE_VERSION,
        exported_at: Utc::now().to_rfc3339(),
        device_name: current_device_name(),
        app_version: env!("CARGO_PKG_VERSION").to_string(),
        include_credentials,
        projects,
        connections,
        credentials,
    })
}

pub fn encode_bundle_payload(
    bundle: &PortableConnectionBundle,
    passphrase: Option<&str>,
) -> Result<(String, bool), String> {
    let raw_json = serde_json::to_vec_pretty(bundle)
        .map_err(|e| format!("序列化连接备份包失败: {e}"))?;
    if let Some(pass) = passphrase.map(str::trim).filter(|s| !s.is_empty()) {
        let env = encrypt_portable_payload(&raw_json, pass).map_err(|e| e.to_string())?;
        let text = serde_json::to_string_pretty(&env)
            .map_err(|e| format!("序列化加密封包失败: {e}"))?;
        Ok((text, true))
    } else {
        let text = String::from_utf8(raw_json)
            .map_err(|e| format!("编码连接备份包失败: {e}"))?;
        Ok((text, false))
    }
}

pub fn inspect_bundle_text(text: &str) -> Result<PortableBundleInspectDto, String> {
    if text.len() > MAX_PORTABLE_BUNDLE_BYTES {
        return Err("连接备份包超过 8MB 安全上限".to_string());
    }
    let val: serde_json::Value = serde_json::from_str(text.trim())
        .map_err(|e| format!("无效的 Pacer 连接包格式（JSON 解析失败）: {e}"))?;
    let format = val
        .get("format")
        .and_then(|v| v.as_str())
        .unwrap_or("")
        .to_string();

    if format == PORTABLE_ENVELOPE_FORMAT {
        let _env: EncryptedPortableEnvelope = serde_json::from_value(val)
            .map_err(|e| format!("加密连接包结构不完整: {e}"))?;
        return Ok(PortableBundleInspectDto {
            format,
            encrypted: true,
            include_credentials: true,
            exported_at: None,
            device_name: None,
            app_version: None,
            project_count: 0,
            connection_count: 0,
            credential_count: 0,
            connection_names: Vec::new(),
        });
    }

    if format == PORTABLE_BUNDLE_FORMAT {
        let bundle: PortableConnectionBundle = serde_json::from_value(val)
            .map_err(|e| format!("Pacer 连接包结构不完整: {e}"))?;
        let names = bundle
            .connections
            .iter()
            .take(12)
            .map(|c| c.name.clone())
            .collect();
        return Ok(PortableBundleInspectDto {
            format: bundle.format,
            encrypted: false,
            include_credentials: bundle.include_credentials || !bundle.credentials.is_empty(),
            exported_at: Some(bundle.exported_at),
            device_name: Some(bundle.device_name),
            app_version: Some(bundle.app_version),
            project_count: bundle.projects.len(),
            connection_count: bundle.connections.len(),
            credential_count: bundle.credentials.len(),
            connection_names: names,
        });
    }

    Err("不是有效的 Pacer 连接备份包（请确认选择的是 .pacer-conn 文件）".to_string())
}

pub fn decode_bundle_payload(
    text: &str,
    passphrase: Option<&str>,
) -> Result<PortableConnectionBundle, String> {
    if text.len() > MAX_PORTABLE_BUNDLE_BYTES {
        return Err("连接备份包超过 8MB 安全上限".to_string());
    }
    let val: serde_json::Value = serde_json::from_str(text.trim())
        .map_err(|e| format!("连接备份包格式无效: {e}"))?;
    let format = val.get("format").and_then(|v| v.as_str()).unwrap_or("");
    if format == PORTABLE_ENVELOPE_FORMAT {
        let env: EncryptedPortableEnvelope = serde_json::from_value(val)
            .map_err(|e| format!("加密连接包结构不完整: {e}"))?;
        let pass = passphrase
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| "PASSPHRASE_REQUIRED: 该连接备份已设置端到端加密口令，请输入口令后继续".to_string())?;
        let plain = decrypt_portable_payload(&env, pass).map_err(|e| e.to_string())?;
        serde_json::from_slice(plain.as_slice())
            .map_err(|e| format!("解密后的连接包内容格式无效: {e}"))
    } else if format == PORTABLE_BUNDLE_FORMAT {
        serde_json::from_value(val)
            .map_err(|e| format!("连接备份包结构不完整: {e}"))
    } else {
        Err("无法识别的连接备份包格式（支持 .pacer-conn）".to_string())
    }
}

fn find_matching_profile_index(
    existing: &[ConnectionProfile],
    incoming: &ConnectionProfile,
) -> Option<usize> {
    if let Some(pos) = existing.iter().position(|p| p.id == incoming.id) {
        return Some(pos);
    }
    let inc_host = incoming.fingerprint.host.as_deref().unwrap_or("").trim();
    existing.iter().position(|p| {
        is_portable_connection(p)
            && p.name.eq_ignore_ascii_case(&incoming.name)
            && p.db_type == incoming.db_type
            && p.fingerprint.host.as_deref().unwrap_or("").trim().eq_ignore_ascii_case(inc_host)
            && p.fingerprint.port == incoming.fingerprint.port
            && p.fingerprint.database == incoming.fingerprint.database
    })
}

/// Applies a decoded `PortableConnectionBundle` into `AppState`, merging or replacing local
/// projects, connections, and all DB/SSH/SSL credentials so they are immediately ready to use.
pub async fn apply_portable_bundle(
    state: &AppState,
    bundle: PortableConnectionBundle,
    merge_mode: Option<&str>,
) -> Result<PortableBundleImportResultDto, String> {
    let replace_mode = merge_mode
        .map(str::trim)
        .is_some_and(|m| m.eq_ignore_ascii_case("replace"));

    let mut warnings = Vec::new();
    let mut project_id_map: HashMap<String, String> = HashMap::new();
    let mut imported_projects = 0usize;

    // 1. Merge projects
    {
        let mut proj_guard = state.projects.write().map_err(|e| e.to_string())?;
        for inc_proj in &bundle.projects {
            if inc_proj.id == PACER_MANAGED_PROJECT_ID || inc_proj.name.trim().is_empty() {
                continue;
            }
            if let Some(existing) = proj_guard
                .iter()
                .find(|p| p.id == inc_proj.id || p.name.eq_ignore_ascii_case(inc_proj.name.trim()))
            {
                project_id_map.insert(inc_proj.id.clone(), existing.id.clone());
            } else {
                let mut cloned = inc_proj.clone();
                if cloned.id.trim().is_empty() {
                    cloned.id = format!("proj-{}", uuid::Uuid::new_v4());
                }
                project_id_map.insert(inc_proj.id.clone(), cloned.id.clone());
                proj_guard.push(cloned);
                imported_projects += 1;
            }
        }
    }

    let fallback_project_id = state.default_project_id_pub();
    let mut imported_connections = 0usize;
    let mut updated_connections = 0usize;
    let mut imported_credentials = 0usize;
    let mut touched_ids = Vec::new();
    let mut imported_profiles = Vec::new();
    let mut secret_vault_writes: Vec<(String, &'static str, String)> = Vec::new();

    // 2. Sanitize incoming profiles (cross-OS local cert/key path safety)
    let mut sanitized_profiles = Vec::with_capacity(bundle.connections.len());
    for mut prof in bundle.connections {
        if !is_portable_connection(&prof) {
            continue;
        }
        let orig_id = prof.id.clone();
        if let ConnectionMode::Direct(ref mut d)
        | ConnectionMode::Hybrid {
            direct: ref mut d, ..
        } = prof.mode
        {
            state.sanitize_direct_config_pub(d);
            let stripped = state.strip_disallowed_imported_auxiliary_paths_pub(d, Some(&orig_id));
            if !stripped.is_empty() {
                warnings.push(format!(
                    "连接「{}」包含原电脑的本地文件路径（{}），跨机恢复时已自动清理，如需证书/私钥请在本机重新选择。",
                    prof.name,
                    stripped.join("、")
                ));
            }
        }
        sanitized_profiles.push((orig_id, prof));
    }

    // 3. Merge/Replace connections & restore credentials into passwords + persisted_passwords
    {
        let mut conn_guard = state.connections.write().map_err(|e| e.to_string())?;
        let mut pwd_guard = state.passwords.write().map_err(|e| e.to_string())?;
        let mut vault_guard = state
            .persisted_passwords
            .write()
            .map_err(|e| e.to_string())?;

        if replace_mode {
            let removed_ids: Vec<String> = conn_guard
                .iter()
                .filter(|c| is_portable_connection(c))
                .map(|c| c.id.clone())
                .collect();
            conn_guard.retain(|c| !is_portable_connection(c));
            for rid in removed_ids {
                touched_ids.push(rid);
            }
        }

        for (orig_id, mut prof) in sanitized_profiles {
            let mapped_proj = prof
                .project_id
                .as_ref()
                .and_then(|pid| project_id_map.get(pid).cloned())
                .unwrap_or_else(|| fallback_project_id.clone());
            prof.project_id = Some(mapped_proj);

            let matched_idx = if replace_mode {
                None
            } else {
                find_matching_profile_index(&conn_guard, &prof)
            };

            let target_id = if let Some(idx) = matched_idx {
                conn_guard[idx].id.clone()
            } else if prof.id.trim().is_empty() {
                format!("conn-{}", uuid::Uuid::new_v4())
            } else {
                prof.id.clone()
            };
            prof.id = target_id.clone();

            // Restore DB password
            if let Some(db_pwd) = bundle.credentials.get(&orig_id).filter(|s| !s.is_empty()) {
                pwd_guard.insert(target_id.clone(), db_pwd.clone());
                vault_guard.insert(target_id.clone(), db_pwd.clone());
                secret_vault_writes.push((
                    target_id.clone(),
                    secret_kinds::DB_PASSWORD,
                    db_pwd.clone(),
                ));
                if let ConnectionMode::Direct(ref mut d)
                | ConnectionMode::Hybrid {
                    direct: ref mut d, ..
                } = prof.mode
                {
                    d.has_saved_password = true;
                }
                imported_credentials += 1;
            } else if pwd_guard.contains_key(&target_id) || vault_guard.contains_key(&target_id) {
                if let ConnectionMode::Direct(ref mut d)
                | ConnectionMode::Hybrid {
                    direct: ref mut d, ..
                } = prof.mode
                {
                    d.has_saved_password = true;
                }
            }

            // Restore SSH password / passphrase & SSL client key password
            let aux_mappings = [
                ("ssh_pwd:", secret_kinds::SSH_PASSWORD),
                ("ssh_pass:", secret_kinds::SSH_PASSPHRASE),
                ("ssl_key_pwd:", secret_kinds::SSL_CLIENT_KEY_PASS),
            ];
            for (prefix, kind) in aux_mappings {
                let src_key = format!("{prefix}{orig_id}");
                if let Some(val) = bundle.credentials.get(&src_key).filter(|s| !s.is_empty()) {
                    let dst_key = format!("{prefix}{target_id}");
                    pwd_guard.insert(dst_key.clone(), val.clone());
                    vault_guard.insert(dst_key, val.clone());
                    secret_vault_writes.push((target_id.clone(), kind, val.clone()));
                    imported_credentials += 1;
                }
            }

            if let Some(idx) = matched_idx {
                conn_guard[idx] = prof.clone();
                updated_connections += 1;
            } else {
                conn_guard.push(prof.clone());
                imported_connections += 1;
            }
            touched_ids.push(target_id);
            imported_profiles.push(prof);
        }
    }

    // Best-effort mirror into LayeredSecretVault (OS Keychain / v4 vault)
    for (pid, kind, val) in secret_vault_writes {
        let _ = state
            .secret_vault
            .set_secret(&pid, kind, Zeroizing::new(val))
            .await;
    }

    state.remove_active_backends_pub(&touched_ids).await;
    state.persist_projects_pub()?;
    state.persist_connections_pub()?;
    if imported_credentials > 0 {
        state.persist_vault_pub()?;
    }

    Ok(PortableBundleImportResultDto {
        imported_projects,
        imported_connections,
        updated_connections,
        imported_credentials,
        warnings,
        profiles: imported_profiles,
    })
}

pub async fn export_pacer_bundle_cmd(
    state: &AppState,
    path: String,
    include_passwords: Option<bool>,
    passphrase: Option<String>,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    if !state.effective_mdm_policy().allow_connection_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地连接配置包 (.pacer-conn)"
                .to_string(),
        );
    }
    let out_path = state.validate_write_path_pub(&path)?;
    let include_pwds = include_passwords.unwrap_or(true);
    let bundle = build_portable_bundle(state, include_pwds, profile_ids).await?;
    let count = bundle.connections.len();
    let pass_owned = passphrase.filter(|s| !s.trim().is_empty());

    tokio::task::spawn_blocking(move || {
        let (encoded, _encrypted) = encode_bundle_payload(&bundle, pass_owned.as_deref())?;
        if let Some(parent) = out_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        write_atomic_restricted_file(&out_path, encoded.as_bytes()).map_err(|e| e.to_string())?;
        let display = crate::commands::normalize_display_path(&out_path);
        Ok(ExportResultDto {
            path: display.clone(),
            count,
            included_passwords: include_pwds,
            files: vec![display],
        })
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn inspect_pacer_bundle_cmd(
    state: &AppState,
    path: String,
) -> Result<PortableBundleInspectDto, String> {
    let canon = state.validate_import_dbeaver_path_pub(&path)?;
    tokio::task::spawn_blocking(move || {
        let meta = std::fs::metadata(&canon).map_err(|e| format!("读取连接包失败: {e}"))?;
        if meta.len() > MAX_PORTABLE_BUNDLE_BYTES as u64 {
            return Err("连接备份包超过 8MB 安全上限".to_string());
        }
        let text =
            std::fs::read_to_string(&canon).map_err(|e| format!("读取连接包内容失败: {e}"))?;
        inspect_bundle_text(&text)
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn import_pacer_bundle_cmd(
    state: &AppState,
    path: String,
    passphrase: Option<String>,
    merge_mode: Option<String>,
) -> Result<PortableBundleImportResultDto, String> {
    let canon = state.validate_import_dbeaver_path_pub(&path)?;
    let pass_owned = passphrase.filter(|s| !s.trim().is_empty());
    let bundle = tokio::task::spawn_blocking(move || {
        let meta = std::fs::metadata(&canon).map_err(|e| format!("读取连接包失败: {e}"))?;
        if meta.len() > MAX_PORTABLE_BUNDLE_BYTES as u64 {
            return Err("连接备份包超过 8MB 安全上限".to_string());
        }
        let text =
            std::fs::read_to_string(&canon).map_err(|e| format!("读取连接包内容失败: {e}"))?;
        decode_bundle_payload(&text, pass_owned.as_deref())
    })
    .await
    .map_err(|e| e.to_string())??;

    apply_portable_bundle(state, bundle, merge_mode.as_deref()).await
}

#[cfg(feature = "pacer-extension")]
pub async fn pacer_cloud_backup_meta_cmd(
    state: &AppState,
) -> Result<pacer_client::ClientBackupMetaDto, String> {
    let client = state.pacer_server.current_client()?;
    client
        .get_client_backup_meta()
        .await
        .map_err(|e| e.to_string())
}

fn compute_payload_sha256_hex(payload: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(payload.as_bytes());
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(digest.len() * 2);
    for b in digest {
        use std::fmt::Write as _;
        let _ = write!(&mut hex, "{b:02x}");
    }
    hex
}

pub fn verify_backup_payload_sha256(payload: &str, expected_sha256: Option<&str>) -> Result<(), String> {
    if let Some(expected) = expected_sha256.map(str::trim).filter(|s| !s.is_empty()) {
        let actual = compute_payload_sha256_hex(payload);
        if !actual.eq_ignore_ascii_case(expected) {
            return Err("云端连接备份完整性校验失败（SHA-256 不匹配），已拦截导入以防篡改".to_string());
        }
    }
    Ok(())
}

pub fn encode_cloud_backup_payload(
    bundle: &PortableConnectionBundle,
    passphrase: Option<&str>,
) -> Result<(String, bool), String> {
    let clean_pass = passphrase.map(str::trim).filter(|s| !s.is_empty());
    if !bundle.credentials.is_empty() && clean_pass.is_none() {
        return Err(
            "PASSPHRASE_REQUIRED: 含账号密码的云端备份必须设置同步加密口令，以确保凭据在上传前完成本地端到端零知识加密"
                .to_string(),
        );
    }
    encode_bundle_payload(bundle, clean_pass)
}

#[cfg(feature = "pacer-extension")]
pub async fn pacer_cloud_backup_upload_cmd(
    state: &AppState,
    passphrase: Option<String>,
    include_passwords: Option<bool>,
) -> Result<pacer_client::ClientBackupMetaDto, String> {
    let client = state.pacer_server.current_client()?;
    let include_pwds = include_passwords.unwrap_or(true);
    let bundle = build_portable_bundle(state, include_pwds, None).await?;
    let project_count = bundle.projects.len();
    let connection_count = bundle.connections.len();
    let credential_count = bundle.credentials.len();
    let device_name = bundle.device_name.clone();
    let app_version = bundle.app_version.clone();

    let explicit_pass = passphrase
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let effective_pass: Option<Zeroizing<String>> = if let Some(p) = explicit_pass {
        let zp = Zeroizing::new(p);
        if let Ok(mut guard) = state.cloud_sync_passphrase.write() {
            *guard = Some(zp.clone());
        }
        Some(zp)
    } else {
        state
            .cloud_sync_passphrase
            .read()
            .ok()
            .and_then(|g| g.clone())
    };

    let (payload, has_sync_passphrase) = tokio::task::spawn_blocking(move || {
        encode_cloud_backup_payload(&bundle, effective_pass.as_deref().map(String::as_str))
    })
    .await
    .map_err(|e| e.to_string())??;

    let req = pacer_client::ClientBackupUploadRequest {
        format_version: PORTABLE_BUNDLE_VERSION,
        payload,
        device_name: Some(device_name),
        app_version: Some(app_version),
        project_count,
        connection_count,
        credential_count,
        has_sync_passphrase,
    };
    client
        .upload_client_backup(&req)
        .await
        .map_err(|e| e.to_string())
}

#[cfg(feature = "pacer-extension")]
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudBackupRestoreResultDto {
    pub meta: pacer_client::ClientBackupMetaDto,
    pub result: PortableBundleImportResultDto,
}

#[cfg(feature = "pacer-extension")]
pub async fn pacer_cloud_backup_restore_cmd(
    state: &AppState,
    passphrase: Option<String>,
    merge_mode: Option<String>,
) -> Result<CloudBackupRestoreResultDto, String> {
    let client = state.pacer_server.current_client()?;
    let dl = client
        .download_client_backup()
        .await
        .map_err(|e| e.to_string())?;
    if !dl.exists {
        return Err("当前官方账号云端尚未保存连接配置备份".to_string());
    }
    let payload = dl
        .payload
        .clone()
        .filter(|s| !s.trim().is_empty())
        .ok_or_else(|| "云端备份内容为空".to_string())?;

    verify_backup_payload_sha256(&payload, dl.payload_sha256.as_deref())?;

    let pass_owned = passphrase
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let pass_for_cache = pass_owned.clone();
    let bundle = tokio::task::spawn_blocking(move || {
        decode_bundle_payload(&payload, pass_owned.as_deref())
    })
    .await
    .map_err(|e| e.to_string())??;

    if let Some(p) = pass_for_cache {
        if let Ok(mut guard) = state.cloud_sync_passphrase.write() {
            *guard = Some(Zeroizing::new(p));
        }
    }

    let import_res = apply_portable_bundle(state, bundle, merge_mode.as_deref()).await?;
    let meta = pacer_client::ClientBackupMetaDto {
        exists: dl.exists,
        format_version: dl.format_version,
        payload_sha256: dl.payload_sha256,
        device_name: dl.device_name,
        app_version: dl.app_version,
        project_count: dl.project_count,
        connection_count: dl.connection_count,
        credential_count: dl.credential_count,
        has_sync_passphrase: dl.has_sync_passphrase,
        revision: dl.revision,
        updated_at: dl.updated_at,
    };

    Ok(CloudBackupRestoreResultDto {
        meta,
        result: import_res,
    })
}

#[cfg(feature = "pacer-extension")]
pub async fn pacer_cloud_backup_delete_cmd(state: &AppState) -> Result<bool, String> {
    let client = state.pacer_server.current_client()?;
    let res = client
        .delete_client_backup()
        .await
        .map_err(|e| e.to_string())?;
    Ok(res
        .get("deleted")
        .and_then(|v| v.as_bool())
        .unwrap_or(true))
}

#[cfg(test)]
mod tests {
    use super::*;
    use pacer_core::{
        CapabilityFlags, ConnectionFingerprint, DbEngineType, DirectConfig, EnvLevel,
        SshTunnelConfig,
    };
    use uuid::Uuid;

    fn make_temp_state() -> (std::path::PathBuf, AppState) {
        let dir = std::env::temp_dir().join(format!("pacer_backup_test_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        (dir, state)
    }

    #[tokio::test]
    async fn portable_bundle_transfers_connections_and_passwords_between_computers() {
        let (dir_a, state_a) = make_temp_state();
        let (dir_b, state_b) = make_temp_state();

        let proj_id = "proj-core-prod".to_string();
        state_a.projects.write().unwrap().push(WorkspaceProject {
            id: proj_id.clone(),
            name: "核心业务库".to_string(),
            description: Some("跨机同步测试项目".to_string()),
            color: Some("#3574F0".to_string()),
            root_dir: None,
            created_at: Utc::now().to_rfc3339(),
        });

        let conn_id = "conn-mysql-1".to_string();
        let direct = DirectConfig {
            db_type: DbEngineType::MySql,
            host: Some("10.10.0.12".to_string()),
            port: Some(3306),
            username: Some("app_reader".to_string()),
            database: Some("orders_db".to_string()),
            jdbc_url: "jdbc:mysql://10.10.0.12:3306/orders_db".to_string(),
            driver_ref: None,
            driver_class: None,
            driver_properties: Default::default(),
            ssh: Some(SshTunnelConfig {
                id: None,
                config_name: Some("bastion".to_string()),
                host: "jump.internal".to_string(),
                port: 22,
                username: "ops".to_string(),
                auth_type: "PASSWORD".to_string(),
                key_file: None,
                local_port: None,
                enabled: true,
                password: None,
                passphrase: None,
                ssh_jump_hosts: Vec::new(),
                use_ssh_agent: false,
                proxy_url: None,
                keepalive_secs: None,
            }),
            ssl: None,
            read_only: false,
            schema_pattern: Some("orders_*, -tmp_*".to_string()),
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            has_saved_password: true,
            driver_override_mode: None,
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        };
        state_a.connections.write().unwrap().push(ConnectionProfile {
            id: conn_id.clone(),
            name: "生产订单只读库".to_string(),
            project_id: Some(proj_id.clone()),
            source_uuid: None,
            db_type: DbEngineType::MySql,
            env: EnvLevel::Prod,
            color: Some("#EF4444".to_string()),
            comment: Some("含跳板机密码".to_string()),
            tags: Vec::new(),
            resource_groups: Vec::new(),
            capabilities: CapabilityFlags::default(),
            fingerprint: ConnectionFingerprint {
                db_type: DbEngineType::MySql,
                host: Some("10.10.0.12".to_string()),
                port: Some(3306),
                database: Some("orders_db".to_string()),
            },
            mode: ConnectionMode::Direct(direct),
        });

        {
            let mut pwds = state_a.passwords.write().unwrap();
            let mut vault = state_a.persisted_passwords.write().unwrap();
            pwds.insert(conn_id.clone(), "DbPass#999".to_string());
            vault.insert(conn_id.clone(), "DbPass#999".to_string());
            pwds.insert(format!("ssh_pwd:{conn_id}"), "JumpPass#888".to_string());
            vault.insert(format!("ssh_pwd:{conn_id}"), "JumpPass#888".to_string());
            // Ensure platform tokens are NEVER exported!
            pwds.insert("__pacer_server_access_token__".to_string(), "SECRET_JWT".to_string());
            vault.insert("__pacer_server_access_token__".to_string(), "SECRET_JWT".to_string());
        }

        // Export encrypted bundle from Computer A
        let bundle = build_portable_bundle(&state_a, true, None)
            .await
            .expect("build bundle");
        assert_eq!(bundle.connections.len(), 1);
        assert_eq!(bundle.credentials.get(&conn_id).map(String::as_str), Some("DbPass#999"));
        assert_eq!(
            bundle
                .credentials
                .get(&format!("ssh_pwd:{conn_id}"))
                .map(String::as_str),
            Some("JumpPass#888")
        );
        assert!(!bundle.credentials.contains_key("__pacer_server_access_token__"));

        let (encoded, encrypted) =
            encode_bundle_payload(&bundle, Some("TransferPass!2026")).expect("encode");
        assert!(encrypted);
        assert!(!encoded.contains("DbPass#999"));

        let info = inspect_bundle_text(&encoded).expect("inspect");
        assert!(info.encrypted);

        // Wrong passphrase rejected on Computer B
        assert!(decode_bundle_payload(&encoded, Some("BadPass")).is_err());

        // Correct passphrase restores full project + connection + credentials on Computer B
        let decoded =
            decode_bundle_payload(&encoded, Some("TransferPass!2026")).expect("decode");
        let res = apply_portable_bundle(&state_b, decoded, Some("merge"))
            .await
            .expect("apply");
        assert_eq!(res.imported_projects, 1);
        assert_eq!(res.imported_connections, 1);
        assert_eq!(res.imported_credentials, 2);

        let restored_conns = state_b.connections.read().unwrap().clone();
        assert_eq!(restored_conns.len(), 1);
        assert_eq!(restored_conns[0].name, "生产订单只读库");
        assert_eq!(
            state_b
                .persisted_passwords
                .read()
                .unwrap()
                .get(&conn_id)
                .map(String::as_str),
            Some("DbPass#999")
        );
        assert_eq!(
            state_b
                .persisted_passwords
                .read()
                .unwrap()
                .get(&format!("ssh_pwd:{conn_id}"))
                .map(String::as_str),
            Some("JumpPass#888")
        );

        // Cloud backup MUST reject uploading plaintext credentials without a sync passphrase
        let err = encode_cloud_backup_payload(&bundle, None)
            .expect_err("cloud backup with credentials must require passphrase");
        assert!(err.contains("PASSPHRASE_REQUIRED"));
        let (cloud_encoded, cloud_encrypted) =
            encode_cloud_backup_payload(&bundle, Some("CloudPass#2026")).expect("cloud encrypt");
        assert!(cloud_encrypted);
        assert!(!cloud_encoded.contains("DbPass#999"));
        let expected_sha = compute_payload_sha256_hex(&cloud_encoded);
        assert!(verify_backup_payload_sha256(&cloud_encoded, Some(&expected_sha)).is_ok());
        assert!(verify_backup_payload_sha256(&cloud_encoded, Some(&"0".repeat(64))).is_err());

        // Re-importing same bundle updates in place without duplicating
        let decoded2 =
            decode_bundle_payload(&encoded, Some("TransferPass!2026")).expect("decode 2");
        let res2 = apply_portable_bundle(&state_b, decoded2, Some("merge"))
            .await
            .expect("apply 2");
        assert_eq!(res2.imported_connections, 0);
        assert_eq!(res2.updated_connections, 1);
        assert_eq!(state_b.connections.read().unwrap().len(), 1);

        let _ = std::fs::remove_dir_all(&dir_a);
        let _ = std::fs::remove_dir_all(&dir_b);
    }
}
