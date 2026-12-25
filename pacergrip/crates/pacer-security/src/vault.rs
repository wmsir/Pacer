use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::{Arc, RwLock};

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

use pacer_core::write_atomic_restricted_file;

use crate::redactor::{OutputRedactor, Redactor};
use crate::secret::{format_vault_key, validate_secret_kind};

const KEYCHAIN_SERVICE: &str = "cn.fwpt.pacer";
const FALLBACK_VAULT_FILE: &str = "vault_v4_gcm.json";
#[cfg(target_os = "windows")]
const DPAPI_KEY_FILE: &str = "vault_v4.dpapi";
#[cfg(target_os = "windows")]
const DPAPI_ENTROPY: &[u8] = b"cn.fwpt.pacer.vault.v4";
const SALT_LEN: usize = 16;
const NONCE_LEN: usize = 12;

/// Zero-leak secret storage contract. Callers receive `Zeroizing<String>` only inside native code;
/// front-end IPC must NEVER expose `get_secret`.
#[async_trait::async_trait]
pub trait SecretVault: Send + Sync {
    async fn set_secret(
        &self,
        connection_id: &str,
        kind: &str,
        value: Zeroizing<String>,
    ) -> anyhow::Result<()>;
    async fn get_secret(
        &self,
        connection_id: &str,
        kind: &str,
    ) -> anyhow::Result<Option<Zeroizing<String>>>;
    async fn has_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<bool>;
    async fn delete_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<()>;
}

/// Active credential storage backend reported to diagnostics / UI without exposing secrets.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VaultBackendKind {
    OsKeychain,
    DpapiFallback,
    MasterPasswordFallback,
    Locked,
}

/// Sanitized storage backend health snapshot surfaced to the UI.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VaultBackendStatus {
    pub active_backend: VaultBackendKind,
    pub prefer_os_keychain: bool,
    pub keychain_available: bool,
    pub master_password_configured: bool,
    pub dpapi_available: bool,
    pub fallback_file_present: bool,
    pub last_keychain_error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct EncryptedRecord {
    nonce_b64: String,
    ciphertext_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct FallbackVaultFile {
    version: u32,
    kdf: String,
    salt_b64: String,
    entries: BTreeMap<String, EncryptedRecord>,
}

struct CachedDerivedKey {
    salt_b64: String,
    key: Zeroizing<[u8; 32]>,
}

struct KeychainHealth {
    available: bool,
    last_error: Option<String>,
}

struct VaultInner {
    storage_dir: PathBuf,
    prefer_os_keychain: bool,
    master_password: RwLock<Option<Zeroizing<String>>>,
    cached_key: RwLock<Option<CachedDerivedKey>>,
    keychain_health: RwLock<KeychainHealth>,
    active_backend: RwLock<VaultBackendKind>,
    redactor: Arc<Redactor>,
    file_lock: RwLock<()>,
}

/// Layered credential vault:
/// - Primary: OS Keychain (`Windows Credential Manager` / `macOS Keychain` / `Linux Secret Service` via pure-Rust zbus)
///   keyed as `cn.fwpt.pacer::{connection_id}::{kind}`.
/// - Fallback (Windows non-portable): OS DPAPI-protected 256-bit key (`CryptProtectData`) + AES-256-GCM.
/// - Fallback (headless / portable / cross-platform): Explicit user-supplied master password +
///   Argon2id-derived 256-bit key (cached in `Zeroizing<[u8; 32]>`) + AES-256-GCM (independent 96-bit nonce per entry).
/// - Never writes plaintext key seeds alongside ciphertext on disk.
#[derive(Clone)]
pub struct LayeredSecretVault {
    inner: Arc<VaultInner>,
}

impl LayeredSecretVault {
    pub fn new(
        storage_dir: impl Into<PathBuf>,
        prefer_os_keychain: bool,
        redactor: Arc<Redactor>,
    ) -> Self {
        let dir = storage_dir.into();
        let initial_backend = if prefer_os_keychain && os_keychain::is_supported_platform() {
            VaultBackendKind::OsKeychain
        } else {
            VaultBackendKind::Locked
        };
        Self {
            inner: Arc::new(VaultInner {
                storage_dir: dir,
                prefer_os_keychain,
                master_password: RwLock::new(None),
                cached_key: RwLock::new(None),
                keychain_health: RwLock::new(KeychainHealth {
                    available: prefer_os_keychain && os_keychain::is_supported_platform(),
                    last_error: None,
                }),
                active_backend: RwLock::new(initial_backend),
                redactor,
                file_lock: RwLock::new(()),
            }),
        }
    }

    /// Returns a sanitized status snapshot of the active credential storage backend.
    pub fn status(&self) -> VaultBackendStatus {
        self.inner.status()
    }

    /// Configures or rotates the user master password for the Argon2id + AES-256-GCM fallback vault.
    /// - If the vault is currently unlocked with a prior password (or DPAPI key) and has existing entries,
    ///   all entries are atomically decrypted, re-encrypted under a fresh salt + nonces, and persisted.
    /// - If the vault file already exists on disk while locked, verifies the supplied password against
    ///   existing ciphertext before unlocking (fail-closed on mismatch).
    pub fn set_master_password(&self, password: Zeroizing<String>) -> anyhow::Result<()> {
        self.inner.set_master_password_blocking(password)
    }

    /// Async wrapper running Argon2id / re-encryption on a blocking worker thread.
    pub async fn set_master_password_async(
        &self,
        password: Zeroizing<String>,
    ) -> anyhow::Result<()> {
        let inner = Arc::clone(&self.inner);
        tokio::task::spawn_blocking(move || inner.set_master_password_blocking(password))
            .await
            .map_err(|e| anyhow::anyhow!("主密码设置任务异常: {e}"))?
    }

    /// Explicitly rotates the fallback vault master password by verifying `old_password`,
    /// decrypting all historical records, generating a fresh random salt and per-entry 96-bit nonces,
    /// re-encrypting every record, and atomically replacing `vault_v4_gcm.json`.
    pub fn change_master_password(
        &self,
        old_password: Zeroizing<String>,
        new_password: Zeroizing<String>,
    ) -> anyhow::Result<usize> {
        self.inner
            .change_master_password_blocking(old_password, new_password)
    }

    /// Async wrapper for `change_master_password` avoiding blocking the Tokio runtime.
    pub async fn change_master_password_async(
        &self,
        old_password: Zeroizing<String>,
        new_password: Zeroizing<String>,
    ) -> anyhow::Result<usize> {
        let inner = Arc::clone(&self.inner);
        tokio::task::spawn_blocking(move || {
            inner.change_master_password_blocking(old_password, new_password)
        })
        .await
        .map_err(|e| anyhow::anyhow!("主密码轮换任务异常: {e}"))?
    }

    /// Unlocks an existing fallback vault using `password` and verifies decryption when entries exist.
    pub fn unlock_with_master_password(&self, password: Zeroizing<String>) -> anyhow::Result<()> {
        self.inner.unlock_with_master_password_blocking(password)
    }

    /// Immediately wipes the in-memory master password and derived 256-bit AES key cache
    /// (both wrapped in `Zeroizing`), transitioning the vault backend status to `Locked`.
    pub fn lock_now(&self) -> VaultBackendStatus {
        self.inner.lock_now()
    }

    /// Returns `true` when either the master password or derived AES key is currently cached in memory.
    pub fn has_unlocked_secret_cache(&self) -> bool {
        self.inner.has_unlocked_secret_cache()
    }
}

impl VaultInner {
    fn fallback_path(&self) -> PathBuf {
        self.storage_dir.join(FALLBACK_VAULT_FILE)
    }

    fn status(&self) -> VaultBackendStatus {
        let mp_set = self
            .master_password
            .read()
            .map(|g| g.is_some())
            .unwrap_or(false);
        let (kc_avail, last_err) = self
            .keychain_health
            .read()
            .map(|g| (g.available, g.last_error.clone()))
            .unwrap_or((false, None));
        let active = self
            .active_backend
            .read()
            .map(|g| *g)
            .unwrap_or(VaultBackendKind::Locked);
        let dpapi_avail = self.can_use_dpapi_fallback();
        let fallback_file_present = self.fallback_path().is_file();

        VaultBackendStatus {
            active_backend: active,
            prefer_os_keychain: self.prefer_os_keychain,
            keychain_available: kc_avail,
            master_password_configured: mp_set,
            dpapi_available: dpapi_avail,
            fallback_file_present,
            last_keychain_error: last_err,
        }
    }

    fn can_use_dpapi_fallback(&self) -> bool {
        #[cfg(target_os = "windows")]
        {
            self.prefer_os_keychain
        }
        #[cfg(not(target_os = "windows"))]
        {
            false
        }
    }

    fn set_active_backend(&self, kind: VaultBackendKind) {
        if let Ok(mut guard) = self.active_backend.write() {
            *guard = kind;
        }
    }

    fn record_keychain_ok(&self) {
        if let Ok(mut health) = self.keychain_health.write() {
            health.available = true;
            health.last_error = None;
        }
        self.set_active_backend(VaultBackendKind::OsKeychain);
    }

    fn record_keychain_error(&self, op: &str, err: &str) {
        let safe_err = self.redactor.redact_text(err);
        log::warn!("OS keychain {op} failed, evaluating secure fallback: {safe_err}");
        if let Ok(mut health) = self.keychain_health.write() {
            health.available = false;
            health.last_error = Some(safe_err);
        }
        let mp_set = self
            .master_password
            .read()
            .map(|g| g.is_some())
            .unwrap_or(false);
        let next_backend = if mp_set {
            VaultBackendKind::MasterPasswordFallback
        } else if self.can_use_dpapi_fallback() {
            VaultBackendKind::DpapiFallback
        } else {
            VaultBackendKind::Locked
        };
        self.set_active_backend(next_backend);
    }

    fn invalidate_key_cache(&self) {
        if let Ok(mut guard) = self.cached_key.write() {
            *guard = None;
        }
    }

    fn lock_now(&self) -> VaultBackendStatus {
        if let Ok(mut mp) = self.master_password.write() {
            *mp = None;
        }
        self.invalidate_key_cache();
        self.set_active_backend(VaultBackendKind::Locked);
        self.status()
    }

    fn has_unlocked_secret_cache(&self) -> bool {
        let has_mp = self.master_password.read().is_ok_and(|g| g.is_some());
        let has_key = self.cached_key.read().is_ok_and(|g| g.is_some());
        has_mp || has_key
    }

    fn current_master_password(&self) -> anyhow::Result<Option<Zeroizing<String>>> {
        let guard = self
            .master_password
            .read()
            .map_err(|_| anyhow::anyhow!("vault master password lock poisoned"))?;
        Ok(guard.clone())
    }

    fn try_keychain_set(&self, key: &str, value: &str) -> bool {
        if !self.prefer_os_keychain {
            return false;
        }
        match os_keychain::set(key, value) {
            Ok(()) => {
                self.record_keychain_ok();
                true
            }
            Err(err) => {
                self.record_keychain_error("set", &err);
                false
            }
        }
    }

    fn try_keychain_get(&self, key: &str) -> Option<Option<Zeroizing<String>>> {
        if !self.prefer_os_keychain {
            return None;
        }
        match os_keychain::get(key) {
            Ok(val) => {
                self.record_keychain_ok();
                Some(val)
            }
            Err(err) => {
                self.record_keychain_error("get", &err);
                None
            }
        }
    }

    fn try_keychain_delete(&self, key: &str) -> bool {
        if !self.prefer_os_keychain {
            return false;
        }
        match os_keychain::delete(key) {
            Ok(()) => {
                self.record_keychain_ok();
                true
            }
            Err(err) => {
                self.record_keychain_error("delete", &err);
                false
            }
        }
    }

    fn load_or_init_fallback_file(&self, kdf_name: &str) -> anyhow::Result<FallbackVaultFile> {
        let path = self.fallback_path();
        if !path.is_file() {
            let mut salt = [0u8; SALT_LEN];
            OsRng.fill_bytes(&mut salt);
            return Ok(FallbackVaultFile {
                version: 4,
                kdf: kdf_name.to_string(),
                salt_b64: STANDARD.encode(salt),
                entries: BTreeMap::new(),
            });
        }
        let raw = std::fs::read_to_string(&path)?;
        let parsed: FallbackVaultFile = serde_json::from_str(&raw)?;
        Ok(parsed)
    }

    fn save_fallback_file(&self, vault: &FallbackVaultFile) -> anyhow::Result<()> {
        std::fs::create_dir_all(&self.storage_dir)?;
        let json = serde_json::to_string_pretty(vault)?;
        write_atomic_restricted_file(&self.fallback_path(), json.as_bytes())
            .map_err(|e| anyhow::anyhow!(e))
    }

    fn resolve_aes_key_for_vault(&self, vault: &FallbackVaultFile) -> anyhow::Result<Zeroizing<[u8; 32]>> {
        // 1. Check in-memory zeroizing key cache matching the vault's salt.
        if let Ok(guard) = self.cached_key.read() {
            if let Some(ref cached) = *guard {
                if cached.salt_b64 == vault.salt_b64 {
                    return Ok(cached.key.clone());
                }
            }
        }

        // 2. If a user master password is set, derive via Argon2id and cache.
        if let Some(mp) = self.current_master_password()? {
            if vault.kdf == "dpapi" {
                anyhow::bail!("当前凭据库使用系统 DPAPI 保护，请先通过迁移或轮换接口切换为主密码模式");
            }
            let derived = derive_argon2id_key(mp.as_str(), &vault.salt_b64)?;
            if let Ok(mut guard) = self.cached_key.write() {
                *guard = Some(CachedDerivedKey {
                    salt_b64: vault.salt_b64.clone(),
                    key: derived.clone(),
                });
            }
            self.set_active_backend(VaultBackendKind::MasterPasswordFallback);
            return Ok(derived);
        }

        // 3. On Windows non-portable mode, allow hardware/user-bound DPAPI key wrapping (never plaintext).
        #[cfg(target_os = "windows")]
        if self.can_use_dpapi_fallback() && (vault.kdf == "dpapi" || vault.entries.is_empty()) {
            let key = load_or_create_dpapi_key(&self.storage_dir)?;
            if let Ok(mut guard) = self.cached_key.write() {
                *guard = Some(CachedDerivedKey {
                    salt_b64: vault.salt_b64.clone(),
                    key: key.clone(),
                });
            }
            self.set_active_backend(VaultBackendKind::DpapiFallback);
            return Ok(key);
        }

        self.set_active_backend(VaultBackendKind::Locked);
        anyhow::bail!(
            "回退凭据库未解锁：当前环境无可用系统钥匙串且未设置主密码，请先设置主密码后再写入或读取凭据"
        )
    }

    fn set_master_password_blocking(&self, password: Zeroizing<String>) -> anyhow::Result<()> {
        if password.is_empty() {
            anyhow::bail!("主密码不能为空");
        }
        self.redactor.register_secret(password.as_str());

        let existing_mp = self.current_master_password()?;
        let path = self.fallback_path();
        if path.is_file() {
            if let Some(old_pw) = existing_mp {
                // Already unlocked -> atomically re-encrypt all existing entries under the new password!
                self.change_master_password_blocking(old_pw, password)?;
                return Ok(());
            }
            // Locked with an existing file on disk: check if entries exist.
            let _guard = self
                .file_lock
                .write()
                .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
            let vault = self.load_or_init_fallback_file("argon2id")?;
            if !vault.entries.is_empty() {
                if vault.kdf == "dpapi" && self.can_use_dpapi_fallback() {
                    // Upgrade DPAPI-encrypted entries to user master password atomically.
                    #[cfg(target_os = "windows")]
                    {
                        let old_key = load_or_create_dpapi_key(&self.storage_dir)?;
                        let plain_entries = decrypt_all_entries(&vault, &old_key)?;
                        let (new_vault, new_key) =
                            encrypt_all_entries_with_password(&plain_entries, password.as_str())?;
                        self.save_fallback_file(&new_vault)?;
                        self.install_master_password(password, Some((new_vault.salt_b64, new_key)))?;
                        return Ok(());
                    }
                }
                // Verify the supplied password against existing Argon2id ciphertext before unlocking.
                let derived = derive_argon2id_key(password.as_str(), &vault.salt_b64)?;
                verify_vault_key(&vault, &derived)?;
                self.install_master_password(password, Some((vault.salt_b64, derived)))?;
                return Ok(());
            }
        }

        self.install_master_password(password, None)
    }

    fn unlock_with_master_password_blocking(
        &self,
        password: Zeroizing<String>,
    ) -> anyhow::Result<()> {
        if password.is_empty() {
            anyhow::bail!("主密码不能为空");
        }
        self.redactor.register_secret(password.as_str());
        let _guard = self
            .file_lock
            .read()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        if self.fallback_path().is_file() {
            let vault = self.load_or_init_fallback_file("argon2id")?;
            let derived = derive_argon2id_key(password.as_str(), &vault.salt_b64)?;
            if !vault.entries.is_empty() {
                verify_vault_key(&vault, &derived)?;
            }
            return self.install_master_password(password, Some((vault.salt_b64, derived)));
        }
        self.install_master_password(password, None)
    }

    fn change_master_password_blocking(
        &self,
        old_password: Zeroizing<String>,
        new_password: Zeroizing<String>,
    ) -> anyhow::Result<usize> {
        if old_password.is_empty() || new_password.is_empty() {
            anyhow::bail!("旧主密码与新主密码均不能为空");
        }
        self.redactor.register_secret(old_password.as_str());
        self.redactor.register_secret(new_password.as_str());

        let _guard = self
            .file_lock
            .write()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;

        if !self.fallback_path().is_file() {
            self.install_master_password(new_password, None)?;
            return Ok(0);
        }

        let vault = self.load_or_init_fallback_file("argon2id")?;
        if vault.entries.is_empty() {
            let (new_vault, new_key) =
                encrypt_all_entries_with_password(&[], new_password.as_str())?;
            self.save_fallback_file(&new_vault)?;
            self.install_master_password(new_password, Some((new_vault.salt_b64, new_key)))?;
            return Ok(0);
        }

        let old_key = derive_argon2id_key(old_password.as_str(), &vault.salt_b64)?;
        let plain_entries = decrypt_all_entries(&vault, &old_key)?;
        let count = plain_entries.len();

        let (new_vault, new_key) =
            encrypt_all_entries_with_password(&plain_entries, new_password.as_str())?;
        self.save_fallback_file(&new_vault)?;
        self.install_master_password(new_password, Some((new_vault.salt_b64, new_key)))?;
        Ok(count)
    }

    fn install_master_password(
        &self,
        password: Zeroizing<String>,
        cached: Option<(String, Zeroizing<[u8; 32]>)>,
    ) -> anyhow::Result<()> {
        {
            let mut mp_guard = self
                .master_password
                .write()
                .map_err(|_| anyhow::anyhow!("vault master password lock poisoned"))?;
            *mp_guard = Some(password);
        }
        if let Ok(mut ck) = self.cached_key.write() {
            *ck = cached.map(|(salt_b64, key)| CachedDerivedKey { salt_b64, key });
        }
        if !self.prefer_os_keychain
            || !self
                .keychain_health
                .read()
                .map(|h| h.available)
                .unwrap_or(false)
        {
            self.set_active_backend(VaultBackendKind::MasterPasswordFallback);
        }
        Ok(())
    }

    fn fallback_set(&self, key: &str, value: &Zeroizing<String>) -> anyhow::Result<()> {
        let _guard = self
            .file_lock
            .write()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        let desired_kdf = if self.current_master_password()?.is_some() {
            "argon2id"
        } else if self.can_use_dpapi_fallback() {
            "dpapi"
        } else {
            "argon2id"
        };
        let mut vault = self.load_or_init_fallback_file(desired_kdf)?;
        let aes_key = self.resolve_aes_key_for_vault(&vault)?;
        let cipher = Aes256Gcm::new_from_slice(aes_key.as_slice())
            .map_err(|e| anyhow::anyhow!("AES-256-GCM 初始化失败: {e}"))?;

        let mut nonce_bytes = [0u8; NONCE_LEN];
        OsRng.fill_bytes(&mut nonce_bytes);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let ciphertext = cipher
            .encrypt(nonce, value.as_bytes())
            .map_err(|_| anyhow::anyhow!("凭据加密失败"))?;

        vault.entries.insert(
            key.to_string(),
            EncryptedRecord {
                nonce_b64: STANDARD.encode(nonce_bytes),
                ciphertext_b64: STANDARD.encode(ciphertext),
            },
        );
        self.save_fallback_file(&vault)
    }

    fn fallback_get(&self, key: &str) -> anyhow::Result<Option<Zeroizing<String>>> {
        let _guard = self
            .file_lock
            .read()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        let path = self.fallback_path();
        if !path.is_file() {
            return Ok(None);
        }
        let vault = self.load_or_init_fallback_file("argon2id")?;
        let Some(rec) = vault.entries.get(key) else {
            return Ok(None);
        };
        let aes_key = self.resolve_aes_key_for_vault(&vault)?;
        let plain = decrypt_record(rec, &aes_key)?;
        let text = String::from_utf8(plain.as_slice().to_vec())
            .map_err(|e| anyhow::anyhow!("凭据 UTF-8 解码失败: {e}"))?;
        let secret = Zeroizing::new(text);
        self.redactor.register_secret(secret.as_str());
        Ok(Some(secret))
    }

    fn fallback_has(&self, key: &str) -> anyhow::Result<bool> {
        let _guard = self
            .file_lock
            .read()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        if !self.fallback_path().is_file() {
            return Ok(false);
        }
        let vault = self.load_or_init_fallback_file("argon2id")?;
        Ok(vault.entries.contains_key(key))
    }

    fn fallback_delete(&self, key: &str) -> anyhow::Result<()> {
        let _guard = self
            .file_lock
            .write()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        if !self.fallback_path().is_file() {
            return Ok(());
        }
        let mut vault = self.load_or_init_fallback_file("argon2id")?;
        if vault.entries.remove(key).is_some() {
            self.save_fallback_file(&vault)?;
        }
        Ok(())
    }

    fn set_secret_blocking(
        &self,
        connection_id: &str,
        kind: &str,
        value: Zeroizing<String>,
    ) -> anyhow::Result<()> {
        let cid = connection_id.trim();
        if cid.is_empty() {
            anyhow::bail!("connection_id 不能为空");
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);

        self.redactor.register_secret(value.as_str());

        if self.try_keychain_set(&key, value.as_str()) {
            // Remove any stale fallback copy so OS Keychain stays the single source of truth.
            let _ = self.fallback_delete(&key);
            return Ok(());
        }
        self.fallback_set(&key, &value)
    }

    fn get_secret_blocking(
        &self,
        connection_id: &str,
        kind: &str,
    ) -> anyhow::Result<Option<Zeroizing<String>>> {
        let cid = connection_id.trim();
        if cid.is_empty() {
            return Ok(None);
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);

        if let Some(Some(secret)) = self.try_keychain_get(&key) {
            self.redactor.register_secret(secret.as_str());
            return Ok(Some(secret));
        }
        self.fallback_get(&key)
    }

    fn has_secret_blocking(&self, connection_id: &str, kind: &str) -> anyhow::Result<bool> {
        let cid = connection_id.trim();
        if cid.is_empty() {
            return Ok(false);
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);

        if let Some(Some(_)) = self.try_keychain_get(&key) {
            return Ok(true);
        }
        self.fallback_has(&key)
    }

    fn delete_secret_blocking(&self, connection_id: &str, kind: &str) -> anyhow::Result<()> {
        let cid = connection_id.trim();
        if cid.is_empty() {
            return Ok(());
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);
        let _ = self.try_keychain_delete(&key);
        let res = self.fallback_delete(&key);
        if res.is_err() {
            self.invalidate_key_cache();
        }
        res
    }
}

#[async_trait::async_trait]
impl SecretVault for LayeredSecretVault {
    async fn set_secret(
        &self,
        connection_id: &str,
        kind: &str,
        value: Zeroizing<String>,
    ) -> anyhow::Result<()> {
        let inner = Arc::clone(&self.inner);
        let cid = connection_id.to_string();
        let k = kind.to_string();
        tokio::task::spawn_blocking(move || inner.set_secret_blocking(&cid, &k, value))
            .await
            .map_err(|e| anyhow::anyhow!("凭据写入任务异常: {e}"))?
    }

    async fn get_secret(
        &self,
        connection_id: &str,
        kind: &str,
    ) -> anyhow::Result<Option<Zeroizing<String>>> {
        let inner = Arc::clone(&self.inner);
        let cid = connection_id.to_string();
        let k = kind.to_string();
        tokio::task::spawn_blocking(move || inner.get_secret_blocking(&cid, &k))
            .await
            .map_err(|e| anyhow::anyhow!("凭据读取任务异常: {e}"))?
    }

    async fn has_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<bool> {
        let inner = Arc::clone(&self.inner);
        let cid = connection_id.to_string();
        let k = kind.to_string();
        tokio::task::spawn_blocking(move || inner.has_secret_blocking(&cid, &k))
            .await
            .map_err(|e| anyhow::anyhow!("凭据状态校验任务异常: {e}"))?
    }

    async fn delete_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<()> {
        let inner = Arc::clone(&self.inner);
        let cid = connection_id.to_string();
        let k = kind.to_string();
        tokio::task::spawn_blocking(move || inner.delete_secret_blocking(&cid, &k))
            .await
            .map_err(|e| anyhow::anyhow!("凭据删除任务异常: {e}"))?
    }
}

fn derive_argon2id_key(password: &str, salt_b64: &str) -> anyhow::Result<Zeroizing<[u8; 32]>> {
    let salt = STANDARD.decode(salt_b64)?;
    let params = Params::new(19_456, 2, 1, Some(32))
        .map_err(|e| anyhow::anyhow!("Argon2id 参数初始化失败: {e}"))?;
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = Zeroizing::new([0u8; 32]);
    argon2
        .hash_password_into(password.as_bytes(), &salt, key.as_mut())
        .map_err(|e| anyhow::anyhow!("Argon2id 密钥派生失败: {e}"))?;
    Ok(key)
}

fn decrypt_record(
    rec: &EncryptedRecord,
    aes_key: &Zeroizing<[u8; 32]>,
) -> anyhow::Result<Zeroizing<Vec<u8>>> {
    let cipher = Aes256Gcm::new_from_slice(aes_key.as_slice())
        .map_err(|e| anyhow::anyhow!("AES-256-GCM 初始化失败: {e}"))?;
    let nonce_bytes = STANDARD.decode(&rec.nonce_b64)?;
    if nonce_bytes.len() != NONCE_LEN {
        anyhow::bail!("Vault 记录 Nonce 长度非法");
    }
    let ct = STANDARD.decode(&rec.ciphertext_b64)?;
    let plain = cipher
        .decrypt(Nonce::from_slice(&nonce_bytes), ct.as_slice())
        .map_err(|_| {
            anyhow::anyhow!("凭据库解密或认证标签校验失败（主密码不匹配或文件受损）")
        })?;
    Ok(Zeroizing::new(plain))
}

fn verify_vault_key(
    vault: &FallbackVaultFile,
    aes_key: &Zeroizing<[u8; 32]>,
) -> anyhow::Result<()> {
    if let Some((_, first_rec)) = vault.entries.iter().next() {
        let _ = decrypt_record(first_rec, aes_key)?;
    }
    Ok(())
}

fn decrypt_all_entries(
    vault: &FallbackVaultFile,
    aes_key: &Zeroizing<[u8; 32]>,
) -> anyhow::Result<Vec<(String, Zeroizing<Vec<u8>>)>> {
    let mut out = Vec::with_capacity(vault.entries.len());
    for (k, rec) in &vault.entries {
        let plain = decrypt_record(rec, aes_key)?;
        out.push((k.clone(), plain));
    }
    Ok(out)
}

fn encrypt_all_entries_with_password(
    entries: &[(String, Zeroizing<Vec<u8>>)],
    new_password: &str,
) -> anyhow::Result<(FallbackVaultFile, Zeroizing<[u8; 32]>)> {
    let mut salt = [0u8; SALT_LEN];
    OsRng.fill_bytes(&mut salt);
    let salt_b64 = STANDARD.encode(salt);
    let new_key = derive_argon2id_key(new_password, &salt_b64)?;
    let cipher = Aes256Gcm::new_from_slice(new_key.as_slice())
        .map_err(|e| anyhow::anyhow!("AES-256-GCM 初始化失败: {e}"))?;

    let mut encrypted = BTreeMap::new();
    for (k, plain) in entries {
        let mut nonce_bytes = [0u8; NONCE_LEN];
        OsRng.fill_bytes(&mut nonce_bytes);
        let ciphertext = cipher
            .encrypt(Nonce::from_slice(&nonce_bytes), plain.as_slice())
            .map_err(|_| anyhow::anyhow!("凭据重加密失败"))?;
        encrypted.insert(
            k.clone(),
            EncryptedRecord {
                nonce_b64: STANDARD.encode(nonce_bytes),
                ciphertext_b64: STANDARD.encode(ciphertext),
            },
        );
    }

    let file = FallbackVaultFile {
        version: 4,
        kdf: "argon2id".to_string(),
        salt_b64,
        entries: encrypted,
    };
    Ok((file, new_key))
}

#[cfg(target_os = "windows")]
mod win_dpapi {
    use super::DPAPI_ENTROPY;

    #[repr(C)]
    struct CryptoApiBlob {
        cb_data: u32,
        pb_data: *mut u8,
    }

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            p_data_in: *const CryptoApiBlob,
            sz_data_descr: *const u16,
            p_optional_entropy: *const CryptoApiBlob,
            pv_reserved: *mut core::ffi::c_void,
            p_prompt_struct: *mut core::ffi::c_void,
            dw_flags: u32,
            p_data_out: *mut CryptoApiBlob,
        ) -> i32;

        fn CryptUnprotectData(
            p_data_in: *const CryptoApiBlob,
            ppsz_data_descr: *mut *mut u16,
            p_optional_entropy: *const CryptoApiBlob,
            pv_reserved: *mut core::ffi::c_void,
            p_prompt_struct: *mut core::ffi::c_void,
            dw_flags: u32,
            p_data_out: *mut CryptoApiBlob,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(hmem: *mut core::ffi::c_void) -> *mut core::ffi::c_void;
    }

    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 0x1;

    pub fn protect(plain: &[u8]) -> anyhow::Result<Vec<u8>> {
        let input = CryptoApiBlob {
            cb_data: u32::try_from(plain.len())?,
            pb_data: plain.as_ptr() as *mut u8,
        };
        let entropy = CryptoApiBlob {
            cb_data: u32::try_from(DPAPI_ENTROPY.len())?,
            pb_data: DPAPI_ENTROPY.as_ptr() as *mut u8,
        };
        let mut output = CryptoApiBlob {
            cb_data: 0,
            pb_data: core::ptr::null_mut(),
        };
        // SAFETY: `input` and `entropy` point to valid byte slices for the synchronous FFI call.
        let ok = unsafe {
            CryptProtectData(
                &input,
                core::ptr::null(),
                &entropy,
                core::ptr::null_mut(),
                core::ptr::null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        };
        if ok == 0 || output.pb_data.is_null() {
            anyhow::bail!("Windows DPAPI 加密保护失败");
        }
        // SAFETY: `CryptProtectData` succeeded and allocated `output.pb_data`, freed via `LocalFree`.
        let out = unsafe {
            let bytes =
                core::slice::from_raw_parts(output.pb_data, output.cb_data as usize).to_vec();
            let _ = LocalFree(output.pb_data as *mut core::ffi::c_void);
            bytes
        };
        Ok(out)
    }

    pub fn unprotect(cipher: &[u8]) -> anyhow::Result<Vec<u8>> {
        let input = CryptoApiBlob {
            cb_data: u32::try_from(cipher.len())?,
            pb_data: cipher.as_ptr() as *mut u8,
        };
        let entropy = CryptoApiBlob {
            cb_data: u32::try_from(DPAPI_ENTROPY.len())?,
            pb_data: DPAPI_ENTROPY.as_ptr() as *mut u8,
        };
        let mut output = CryptoApiBlob {
            cb_data: 0,
            pb_data: core::ptr::null_mut(),
        };
        // SAFETY: `input` and `entropy` point to valid byte slices for the synchronous FFI call.
        let ok = unsafe {
            CryptUnprotectData(
                &input,
                core::ptr::null_mut(),
                &entropy,
                core::ptr::null_mut(),
                core::ptr::null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        };
        if ok == 0 || output.pb_data.is_null() {
            anyhow::bail!("Windows DPAPI 解密失败");
        }
        // SAFETY: `CryptUnprotectData` succeeded and allocated `output.pb_data`, freed via `LocalFree`.
        let out = unsafe {
            let bytes =
                core::slice::from_raw_parts(output.pb_data, output.cb_data as usize).to_vec();
            let _ = LocalFree(output.pb_data as *mut core::ffi::c_void);
            bytes
        };
        Ok(out)
    }
}

#[cfg(target_os = "windows")]
fn load_or_create_dpapi_key(storage_dir: &std::path::Path) -> anyhow::Result<Zeroizing<[u8; 32]>> {
    use zeroize::Zeroize as _;
    let key_file = storage_dir.join(DPAPI_KEY_FILE);
    if key_file.is_file() {
        let blob = std::fs::read(&key_file)?;
        let mut plain = win_dpapi::unprotect(&blob)?;
        if plain.len() != 32 {
            plain.zeroize();
            anyhow::bail!("DPAPI 密钥长度异常");
        }
        let mut key = Zeroizing::new([0u8; 32]);
        key.copy_from_slice(&plain);
        plain.zeroize();
        return Ok(key);
    }
    let mut key = Zeroizing::new([0u8; 32]);
    OsRng.fill_bytes(key.as_mut());
    let protected = win_dpapi::protect(key.as_slice())?;
    std::fs::create_dir_all(storage_dir)?;
    write_atomic_restricted_file(&key_file, &protected).map_err(|e| anyhow::anyhow!(e))?;
    Ok(key)
}

#[cfg(any(
    target_os = "windows",
    target_os = "macos",
    all(target_os = "linux", not(target_env = "ohos"))
))]
mod os_keychain {
    use super::KEYCHAIN_SERVICE;
    use zeroize::Zeroizing;

    pub fn is_supported_platform() -> bool {
        true
    }

    pub fn set(key: &str, value: &str) -> Result<(), String> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key).map_err(|e| e.to_string())?;
        entry.set_password(value).map_err(|e| e.to_string())
    }

    pub fn get(key: &str) -> Result<Option<Zeroizing<String>>, String> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key).map_err(|e| e.to_string())?;
        match entry.get_password() {
            Ok(pwd) => Ok(Some(Zeroizing::new(pwd))),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(err) => Err(err.to_string()),
        }
    }

    pub fn delete(key: &str) -> Result<(), String> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key).map_err(|e| e.to_string())?;
        match entry.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(err) => Err(err.to_string()),
        }
    }
}

#[cfg(not(any(
    target_os = "windows",
    target_os = "macos",
    all(target_os = "linux", not(target_env = "ohos"))
)))]
mod os_keychain {
    use zeroize::Zeroizing;

    pub fn is_supported_platform() -> bool {
        false
    }

    pub fn set(_key: &str, _value: &str) -> Result<(), String> {
        Err("当前运行平台未提供原生系统钥匙串服务".to_string())
    }

    pub fn get(_key: &str) -> Result<Option<Zeroizing<String>>, String> {
        Err("当前运行平台未提供原生系统钥匙串服务".to_string())
    }

    pub fn delete(_key: &str) -> Result<(), String> {
        Err("当前运行平台未提供原生系统钥匙串服务".to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::secret::secret_kinds;

    #[tokio::test]
    async fn test_fallback_requires_master_password_never_writes_plaintext_seed() {
        let dir = std::env::temp_dir().join(format!("pacer_sec_locked_{}", rand::random::<u64>()));
        let _ = std::fs::remove_dir_all(&dir);
        let redactor = Arc::new(Redactor::new());
        let vault = LayeredSecretVault::new(&dir, false, Arc::clone(&redactor));

        // Never writes `.vault_v4.seed` next to ciphertext
        assert!(!dir.join(".vault_v4.seed").exists());
        assert_eq!(vault.status().active_backend, VaultBackendKind::Locked);

        // Writing without master password must fail closed
        let err = vault
            .set_secret(
                "conn-1",
                secret_kinds::DB_PASSWORD,
                Zeroizing::new("Secret#1".to_string()),
            )
            .await
            .unwrap_err();
        assert!(err.to_string().contains("主密码"));
        assert!(!dir.join(".vault_v4.seed").exists());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_fallback_argon2id_aes_gcm_roundtrip_and_master_password_reencryption() {
        let dir = std::env::temp_dir().join(format!("pacer_sec_vault_{}", rand::random::<u64>()));
        let _ = std::fs::remove_dir_all(&dir);
        let redactor = Arc::new(Redactor::new());
        let vault = LayeredSecretVault::new(&dir, false, Arc::clone(&redactor));
        vault
            .set_master_password_async(Zeroizing::new("Master#Pass!99".to_string()))
            .await
            .unwrap();
        assert_eq!(
            vault.status().active_backend,
            VaultBackendKind::MasterPasswordFallback
        );
        assert!(vault.status().master_password_configured);

        assert!(!vault
            .has_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap());

        vault
            .set_secret(
                "conn-1",
                secret_kinds::DB_PASSWORD,
                Zeroizing::new("DbSecret#42".to_string()),
            )
            .await
            .unwrap();
        vault
            .set_secret(
                "conn-2",
                secret_kinds::SSH_PASSPHRASE,
                Zeroizing::new("SshSecret#88".to_string()),
            )
            .await
            .unwrap();

        let got = vault
            .get_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap()
            .unwrap();
        assert_eq!(got.as_str(), "DbSecret#42");

        // Secret must be automatically registered with Redactor
        assert!(!redactor
            .redact_text("err with DbSecret#42 inside")
            .contains("DbSecret#42"));

        // Ensure ciphertext on disk contains no plaintext and no `.vault_v4.seed` exists
        let disk_before = std::fs::read_to_string(dir.join(FALLBACK_VAULT_FILE)).unwrap();
        assert!(!disk_before.contains("DbSecret#42"));
        assert!(!dir.join(".vault_v4.seed").exists());

        // Rotate master password via set_master_password -> MUST re-encrypt all existing entries with fresh salt
        vault
            .set_master_password_async(Zeroizing::new("Rotated#Master!2026".to_string()))
            .await
            .unwrap();
        let disk_after = std::fs::read_to_string(dir.join(FALLBACK_VAULT_FILE)).unwrap();
        assert_ne!(disk_before, disk_after);
        assert_eq!(
            vault
                .get_secret("conn-1", secret_kinds::DB_PASSWORD)
                .await
                .unwrap()
                .unwrap()
                .as_str(),
            "DbSecret#42"
        );
        assert_eq!(
            vault
                .get_secret("conn-2", secret_kinds::SSH_PASSPHRASE)
                .await
                .unwrap()
                .unwrap()
                .as_str(),
            "SshSecret#88"
        );

        // Cold restart: old password fails unlock, new password unlocks cleanly
        let cold_vault = LayeredSecretVault::new(&dir, false, Arc::clone(&redactor));
        assert!(cold_vault
            .unlock_with_master_password(Zeroizing::new("Master#Pass!99".to_string()))
            .is_err());
        cold_vault
            .unlock_with_master_password(Zeroizing::new("Rotated#Master!2026".to_string()))
            .unwrap();
        assert_eq!(
            cold_vault
                .get_secret("conn-1", secret_kinds::DB_PASSWORD)
                .await
                .unwrap()
                .unwrap()
                .as_str(),
            "DbSecret#42"
        );

        // Explicit change_master_password rejects wrong old password without corrupting disk
        assert!(cold_vault
            .change_master_password_async(
                Zeroizing::new("WrongOld".to_string()),
                Zeroizing::new("Third#Pass".to_string()),
            )
            .await
            .is_err());
        let rotated_count = cold_vault
            .change_master_password_async(
                Zeroizing::new("Rotated#Master!2026".to_string()),
                Zeroizing::new("Third#Pass!77".to_string()),
            )
            .await
            .unwrap();
        assert_eq!(rotated_count, 2);
        assert_eq!(
            cold_vault
                .get_secret("conn-2", secret_kinds::SSH_PASSPHRASE)
                .await
                .unwrap()
                .unwrap()
                .as_str(),
            "SshSecret#88"
        );

        cold_vault
            .delete_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap();
        assert!(!cold_vault
            .has_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap());

        // Locking vault immediately wipes cached key & master password and blocks reads until re-unlocked
        assert!(cold_vault.has_unlocked_secret_cache());
        let locked_status = cold_vault.lock_now();
        assert_eq!(locked_status.active_backend, VaultBackendKind::Locked);
        assert!(!locked_status.master_password_configured);
        assert!(!cold_vault.has_unlocked_secret_cache());
        assert!(cold_vault
            .get_secret("conn-2", secret_kinds::SSH_PASSPHRASE)
            .await
            .is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
