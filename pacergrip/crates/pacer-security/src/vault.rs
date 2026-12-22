use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};

use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use zeroize::{Zeroize, Zeroizing};

use pacer_core::write_atomic_restricted_file;

use crate::redactor::{OutputRedactor, Redactor};
use crate::secret::{format_vault_key, validate_secret_kind};

const KEYCHAIN_SERVICE: &str = "cn.fwpt.pacer";
const FALLBACK_VAULT_FILE: &str = "vault_v4_gcm.json";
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

/// Layered credential vault:
/// - Primary: OS Keychain (`Windows Credential Manager` / `macOS Keychain` / `Linux Secret Service`)
///   keyed as `cn.fwpt.pacer::{connection_id}::{kind}`.
/// - Fallback: Local file encrypted with Argon2id-derived 256-bit key + AES-256-GCM
///   (independent 96-bit random nonce per entry).
pub struct LayeredSecretVault {
    storage_dir: PathBuf,
    prefer_os_keychain: bool,
    master_password: RwLock<Zeroizing<String>>,
    redactor: Arc<Redactor>,
    file_lock: RwLock<()>,
}

impl LayeredSecretVault {
    pub fn new(
        storage_dir: impl Into<PathBuf>,
        prefer_os_keychain: bool,
        redactor: Arc<Redactor>,
    ) -> Self {
        let dir = storage_dir.into();
        let default_mp = derive_default_fallback_passphrase(&dir);
        Self {
            storage_dir: dir,
            prefer_os_keychain,
            master_password: RwLock::new(default_mp),
            redactor,
            file_lock: RwLock::new(()),
        }
    }

    /// Configures a user-supplied master password for the Argon2id + AES-256-GCM fallback vault.
    pub fn set_master_password(&self, password: Zeroizing<String>) -> anyhow::Result<()> {
        if password.is_empty() {
            anyhow::bail!("主密码不能为空");
        }
        self.redactor.register_secret(password.as_str());
        let mut guard = self
            .master_password
            .write()
            .map_err(|_| anyhow::anyhow!("vault master password lock poisoned"))?;
        *guard = password;
        Ok(())
    }

    fn fallback_path(&self) -> PathBuf {
        self.storage_dir.join(FALLBACK_VAULT_FILE)
    }

    fn current_master_password(&self) -> anyhow::Result<Zeroizing<String>> {
        let guard = self
            .master_password
            .read()
            .map_err(|_| anyhow::anyhow!("vault master password lock poisoned"))?;
        Ok(guard.clone())
    }

    fn try_keychain_set(&self, key: &str, value: &str) -> Option<()> {
        if !self.prefer_os_keychain {
            return None;
        }
        os_keychain::set(key, value).ok()
    }

    fn try_keychain_get(&self, key: &str) -> Option<Option<Zeroizing<String>>> {
        if !self.prefer_os_keychain {
            return None;
        }
        os_keychain::get(key).ok()
    }

    fn try_keychain_delete(&self, key: &str) -> Option<()> {
        if !self.prefer_os_keychain {
            return None;
        }
        os_keychain::delete(key).ok()
    }

    fn load_or_init_fallback_file(&self) -> anyhow::Result<FallbackVaultFile> {
        let path = self.fallback_path();
        if !path.is_file() {
            let mut salt = [0u8; SALT_LEN];
            OsRng.fill_bytes(&mut salt);
            return Ok(FallbackVaultFile {
                version: 4,
                kdf: "argon2id".to_string(),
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

    fn derive_aes_key(&self, salt_b64: &str) -> anyhow::Result<[u8; 32]> {
        let salt = STANDARD.decode(salt_b64)?;
        let mp = self.current_master_password()?;
        let params = Params::new(19_456, 2, 1, Some(32))
            .map_err(|e| anyhow::anyhow!("Argon2id 参数初始化失败: {e}"))?;
        let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
        let mut key = [0u8; 32];
        argon2
            .hash_password_into(mp.as_bytes(), &salt, &mut key)
            .map_err(|e| anyhow::anyhow!("Argon2id 密钥派生失败: {e}"))?;
        Ok(key)
    }

    fn fallback_set(&self, key: &str, value: &Zeroizing<String>) -> anyhow::Result<()> {
        let _guard = self
            .file_lock
            .write()
            .map_err(|_| anyhow::anyhow!("vault file lock poisoned"))?;
        let mut vault = self.load_or_init_fallback_file()?;
        let mut aes_key = self.derive_aes_key(&vault.salt_b64)?;
        let cipher = Aes256Gcm::new_from_slice(&aes_key)
            .map_err(|e| anyhow::anyhow!("AES-256-GCM 初始化失败: {e}"))?;
        aes_key.zeroize();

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
        let vault = self.load_or_init_fallback_file()?;
        let Some(rec) = vault.entries.get(key) else {
            return Ok(None);
        };
        let mut aes_key = self.derive_aes_key(&vault.salt_b64)?;
        let cipher = Aes256Gcm::new_from_slice(&aes_key)
            .map_err(|e| anyhow::anyhow!("AES-256-GCM 初始化失败: {e}"))?;
        aes_key.zeroize();

        let nonce_bytes = STANDARD.decode(&rec.nonce_b64)?;
        if nonce_bytes.len() != NONCE_LEN {
            anyhow::bail!("Vault 记录 Nonce 长度非法");
        }
        let ct = STANDARD.decode(&rec.ciphertext_b64)?;
        let mut plain = cipher
            .decrypt(Nonce::from_slice(&nonce_bytes), ct.as_slice())
            .map_err(|_| anyhow::anyhow!("凭据库解密或认证标签校验失败（主密码不匹配或文件受损）"))?;
        let text = String::from_utf8(plain.clone()).map_err(|e| {
            plain.zeroize();
            anyhow::anyhow!("凭据 UTF-8 解码失败: {e}")
        })?;
        plain.zeroize();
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
        let vault = self.load_or_init_fallback_file()?;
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
        let mut vault = self.load_or_init_fallback_file()?;
        if vault.entries.remove(key).is_some() {
            self.save_fallback_file(&vault)?;
        }
        Ok(())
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
        let cid = connection_id.trim();
        if cid.is_empty() {
            anyhow::bail!("connection_id 不能为空");
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);

        self.redactor.register_secret(value.as_str());

        if self.try_keychain_set(&key, value.as_str()).is_some() {
            // Remove any stale fallback copy so OS Keychain stays the single source of truth.
            let _ = self.fallback_delete(&key);
            return Ok(());
        }
        self.fallback_set(&key, &value)
    }

    async fn get_secret(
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

    async fn has_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<bool> {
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

    async fn delete_secret(&self, connection_id: &str, kind: &str) -> anyhow::Result<()> {
        let cid = connection_id.trim();
        if cid.is_empty() {
            return Ok(());
        }
        let valid_kind = validate_secret_kind(kind)?;
        let key = format_vault_key(cid, &valid_kind);
        let _ = self.try_keychain_delete(&key);
        self.fallback_delete(&key)
    }
}

fn derive_default_fallback_passphrase(storage_dir: &Path) -> Zeroizing<String> {
    let key_file = storage_dir.join(".vault_v4.seed");
    if let Ok(raw) = std::fs::read_to_string(&key_file) {
        let trimmed = raw.trim();
        if trimmed.len() >= 32 {
            return Zeroizing::new(trimmed.to_string());
        }
    }
    let mut seed = [0u8; 32];
    OsRng.fill_bytes(&mut seed);
    let encoded = STANDARD.encode(seed);
    seed.zeroize();
    let _ = std::fs::create_dir_all(storage_dir);
    let _ = write_atomic_restricted_file(&key_file, encoded.as_bytes());
    Zeroizing::new(encoded)
}

#[cfg(any(
    target_os = "windows",
    target_os = "macos",
    all(target_os = "linux", not(target_env = "ohos"))
))]
mod os_keychain {
    use super::KEYCHAIN_SERVICE;
    use zeroize::Zeroizing;

    pub fn set(key: &str, value: &str) -> Result<(), keyring::Error> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key)?;
        entry.set_password(value)
    }

    pub fn get(key: &str) -> Result<Option<Zeroizing<String>>, keyring::Error> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key)?;
        match entry.get_password() {
            Ok(pwd) => Ok(Some(Zeroizing::new(pwd))),
            Err(keyring::Error::NoEntry) => Ok(None),
            Err(err) => Err(err),
        }
    }

    pub fn delete(key: &str) -> Result<(), keyring::Error> {
        let entry = keyring::Entry::new(KEYCHAIN_SERVICE, key)?;
        match entry.delete_credential() {
            Ok(()) | Err(keyring::Error::NoEntry) => Ok(()),
            Err(err) => Err(err),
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

    pub fn set(_key: &str, _value: &str) -> Result<(), ()> {
        Err(())
    }

    pub fn get(_key: &str) -> Result<Option<Zeroizing<String>>, ()> {
        Err(())
    }

    pub fn delete(_key: &str) -> Result<(), ()> {
        Err(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::secret::secret_kinds;

    #[tokio::test]
    async fn test_fallback_argon2id_aes_gcm_vault_roundtrip_and_redaction() {
        let dir = std::env::temp_dir().join(format!("pacer_sec_vault_{}", rand::random::<u64>()));
        let _ = std::fs::remove_dir_all(&dir);
        let redactor = Arc::new(Redactor::new());
        let vault = LayeredSecretVault::new(&dir, false, Arc::clone(&redactor));
        vault
            .set_master_password(Zeroizing::new("Master#Pass!99".to_string()))
            .unwrap();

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
        assert!(vault
            .has_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap());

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

        // Ensure ciphertext on disk contains no plaintext
        let disk = std::fs::read_to_string(dir.join(FALLBACK_VAULT_FILE)).unwrap();
        assert!(!disk.contains("DbSecret#42"));

        // Wrong master password fails authenticated AES-GCM decryption
        vault
            .set_master_password(Zeroizing::new("WrongMaster".to_string()))
            .unwrap();
        assert!(vault
            .get_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .is_err());

        vault
            .delete_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap();
        assert!(!vault
            .has_secret("conn-1", secret_kinds::DB_PASSWORD)
            .await
            .unwrap());

        let _ = std::fs::remove_dir_all(&dir);
    }
}
