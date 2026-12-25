use aes_gcm::aead::{Aead, KeyInit, Payload};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

pub const PORTABLE_ENVELOPE_FORMAT: &str = "pacer-encrypted-envelope";
pub const PORTABLE_ENVELOPE_VERSION: u32 = 2;
const LEGACY_ENVELOPE_VERSION: u32 = 1;
const SALT_LEN: usize = 16;
const NONCE_LEN: usize = 12;

const DEFAULT_ARGON2_MEMORY_KIB: u32 = 19_456;
const DEFAULT_ARGON2_ITERATIONS: u32 = 2;
const DEFAULT_ARGON2_PARALLELISM: u32 = 1;

const MIN_ARGON2_MEMORY_KIB: u32 = 8_192;
const MAX_ARGON2_MEMORY_KIB: u32 = 524_288;
const MIN_ARGON2_ITERATIONS: u32 = 1;
const MAX_ARGON2_ITERATIONS: u32 = 20;
const MIN_ARGON2_PARALLELISM: u32 = 1;
const MAX_ARGON2_PARALLELISM: u32 = 8;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PortableKdfParams {
    pub memory_kib: u32,
    pub iterations: u32,
    pub parallelism: u32,
}

impl Default for PortableKdfParams {
    fn default() -> Self {
        Self {
            memory_kib: DEFAULT_ARGON2_MEMORY_KIB,
            iterations: DEFAULT_ARGON2_ITERATIONS,
            parallelism: DEFAULT_ARGON2_PARALLELISM,
        }
    }
}

/// Self-contained Argon2id + AES-256-GCM envelope used for passphrase-protected
/// cross-computer `.pacer-conn` bundles and end-to-end encrypted cloud backups.
/// Version 2 records explicit Argon2id KDF parameters and binds header metadata via GCM AAD.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EncryptedPortableEnvelope {
    pub format: String,
    pub version: u32,
    pub kdf: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kdf_params: Option<PortableKdfParams>,
    pub cipher: String,
    pub salt_b64: String,
    pub nonce_b64: String,
    pub ciphertext_b64: String,
}

fn build_envelope_aad(
    format: &str,
    version: u32,
    kdf: &str,
    params: &PortableKdfParams,
    cipher: &str,
    salt_b64: &str,
) -> Vec<u8> {
    format!(
        "{format}|v{version}|{kdf}|m={}:t={}:p={}|{cipher}|{salt_b64}",
        params.memory_kib, params.iterations, params.parallelism
    )
    .into_bytes()
}

fn validate_kdf_params(params: &PortableKdfParams) -> anyhow::Result<()> {
    if !(MIN_ARGON2_MEMORY_KIB..=MAX_ARGON2_MEMORY_KIB).contains(&params.memory_kib) {
        anyhow::bail!("加密封包 KDF 内存参数超出安全范围: {} KiB", params.memory_kib);
    }
    if !(MIN_ARGON2_ITERATIONS..=MAX_ARGON2_ITERATIONS).contains(&params.iterations) {
        anyhow::bail!("加密封包 KDF 迭代次数超出安全范围: {}", params.iterations);
    }
    if !(MIN_ARGON2_PARALLELISM..=MAX_ARGON2_PARALLELISM).contains(&params.parallelism) {
        anyhow::bail!("加密封包 KDF 并行度超出安全范围: {}", params.parallelism);
    }
    Ok(())
}

fn derive_portable_key(
    passphrase: &str,
    salt: &[u8],
    kdf_params: &PortableKdfParams,
) -> anyhow::Result<Zeroizing<[u8; 32]>> {
    validate_kdf_params(kdf_params)?;
    let params = Params::new(
        kdf_params.memory_kib,
        kdf_params.iterations,
        kdf_params.parallelism,
        Some(32),
    )
    .map_err(|e| anyhow::anyhow!("Argon2id 参数初始化失败: {e}"))?;
    let argon2 = Argon2::new(Algorithm::Argon2id, Version::V0x13, params);
    let mut key = Zeroizing::new([0u8; 32]);
    argon2
        .hash_password_into(passphrase.as_bytes(), salt, key.as_mut())
        .map_err(|e| anyhow::anyhow!("Argon2id 密钥派生失败: {e}"))?;
    Ok(key)
}

pub fn encrypt_portable_payload(
    plaintext: &[u8],
    passphrase: &str,
) -> anyhow::Result<EncryptedPortableEnvelope> {
    if passphrase.trim().is_empty() {
        anyhow::bail!("加密口令不能为空");
    }
    let mut salt = [0u8; SALT_LEN];
    let mut nonce_bytes = [0u8; NONCE_LEN];
    OsRng.fill_bytes(&mut salt);
    OsRng.fill_bytes(&mut nonce_bytes);

    let kdf_params = PortableKdfParams::default();
    let salt_b64 = STANDARD.encode(salt);
    let kdf = "argon2id".to_string();
    let cipher_name = "aes-256-gcm".to_string();
    let aad = build_envelope_aad(
        PORTABLE_ENVELOPE_FORMAT,
        PORTABLE_ENVELOPE_VERSION,
        &kdf,
        &kdf_params,
        &cipher_name,
        &salt_b64,
    );

    let key = derive_portable_key(passphrase, &salt, &kdf_params)?;
    let cipher = Aes256Gcm::new_from_slice(key.as_slice())
        .map_err(|e| anyhow::anyhow!("初始化 AES-256-GCM 失败: {e}"))?;
    let ciphertext = cipher
        .encrypt(
            Nonce::from_slice(&nonce_bytes),
            Payload {
                msg: plaintext,
                aad: &aad,
            },
        )
        .map_err(|e| anyhow::anyhow!("AES-256-GCM 加密失败: {e}"))?;

    Ok(EncryptedPortableEnvelope {
        format: PORTABLE_ENVELOPE_FORMAT.to_string(),
        version: PORTABLE_ENVELOPE_VERSION,
        kdf,
        kdf_params: Some(kdf_params),
        cipher: cipher_name,
        salt_b64,
        nonce_b64: STANDARD.encode(nonce_bytes),
        ciphertext_b64: STANDARD.encode(ciphertext),
    })
}

pub fn decrypt_portable_payload(
    envelope: &EncryptedPortableEnvelope,
    passphrase: &str,
) -> anyhow::Result<Zeroizing<Vec<u8>>> {
    if envelope.format != PORTABLE_ENVELOPE_FORMAT {
        anyhow::bail!("不支持的加密封包格式: {}", envelope.format);
    }
    if envelope.cipher != "aes-256-gcm" {
        anyhow::bail!("不支持的加密算法: {}", envelope.cipher);
    }
    if passphrase.trim().is_empty() {
        anyhow::bail!("该连接备份已加密，请输入正确的解密口令");
    }
    let salt = STANDARD
        .decode(envelope.salt_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（salt 无效）"))?;
    if salt.len() != SALT_LEN {
        anyhow::bail!("加密封包已损坏（salt 长度无效，应为 {SALT_LEN} 字节）");
    }
    let nonce_bytes = STANDARD
        .decode(envelope.nonce_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（nonce 无效）"))?;
    if nonce_bytes.len() != NONCE_LEN {
        anyhow::bail!("加密封包已损坏（nonce 长度无效）");
    }
    let ciphertext = STANDARD
        .decode(envelope.ciphertext_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（密文无效）"))?;

    match envelope.version {
        PORTABLE_ENVELOPE_VERSION => {
            if envelope.kdf != "argon2id" {
                anyhow::bail!("不支持的 KDF 算法: {}", envelope.kdf);
            }
            let kdf_params = envelope
                .kdf_params
                .as_ref()
                .ok_or_else(|| anyhow::anyhow!("加密封包缺少 KDF 参数（kdfParams）"))?;
            let aad = build_envelope_aad(
                &envelope.format,
                envelope.version,
                &envelope.kdf,
                kdf_params,
                &envelope.cipher,
                envelope.salt_b64.trim(),
            );
            let key = derive_portable_key(passphrase, &salt, kdf_params)?;
            let cipher = Aes256Gcm::new_from_slice(key.as_slice())
                .map_err(|e| anyhow::anyhow!("初始化 AES-256-GCM 失败: {e}"))?;
            let plain = cipher
                .decrypt(
                    Nonce::from_slice(&nonce_bytes),
                    Payload {
                        msg: ciphertext.as_ref(),
                        aad: &aad,
                    },
                )
                .map_err(|_| anyhow::anyhow!("解密失败：口令不正确或备份信封头/内容已被篡改"))?;
            Ok(Zeroizing::new(plain))
        }
        LEGACY_ENVELOPE_VERSION => {
            if envelope.kdf != "argon2id-v1" && envelope.kdf != "argon2id" {
                anyhow::bail!("不支持的 KDF 算法: {}", envelope.kdf);
            }
            let kdf_params = envelope.kdf_params.clone().unwrap_or_default();
            let key = derive_portable_key(passphrase, &salt, &kdf_params)?;
            let cipher = Aes256Gcm::new_from_slice(key.as_slice())
                .map_err(|e| anyhow::anyhow!("初始化 AES-256-GCM 失败: {e}"))?;
            let plain = cipher
                .decrypt(Nonce::from_slice(&nonce_bytes), ciphertext.as_ref())
                .map_err(|_| anyhow::anyhow!("解密失败：口令不正确或备份内容已被篡改"))?;
            Ok(Zeroizing::new(plain))
        }
        other => anyhow::bail!("不支持的加密封包版本: v{other}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn portable_envelope_v2_round_trip_aad_and_header_validation() {
        let secret = br#"{"connections":[{"name":"prod-db"}],"credentials":{"c1":"s3cr3t!"}}"#;
        let env = encrypt_portable_payload(secret, "MySyncPass#2026").expect("encrypt");
        assert_eq!(env.format, PORTABLE_ENVELOPE_FORMAT);
        assert_eq!(env.version, PORTABLE_ENVELOPE_VERSION);
        assert_eq!(env.kdf, "argon2id");
        assert_eq!(env.cipher, "aes-256-gcm");
        assert_eq!(env.kdf_params, Some(PortableKdfParams::default()));
        assert!(!env.ciphertext_b64.contains("s3cr3t!"));

        let dec = decrypt_portable_payload(&env, "MySyncPass#2026").expect("decrypt");
        assert_eq!(dec.as_slice(), secret);

        // Wrong passphrase fails closed
        assert!(decrypt_portable_payload(&env, "WrongPass").is_err());
        assert!(decrypt_portable_payload(&env, "   ").is_err());

        // Tampered ciphertext fails authentication tag check
        let mut tampered = env.clone();
        let mut raw = STANDARD.decode(&tampered.ciphertext_b64).unwrap();
        raw[0] ^= 0xFF;
        tampered.ciphertext_b64 = STANDARD.encode(raw);
        assert!(decrypt_portable_payload(&tampered, "MySyncPass#2026").is_err());

        // Tampered envelope header metadata must fail validation / AAD check
        let mut bad_ver = env.clone();
        bad_ver.version = 99;
        assert!(decrypt_portable_payload(&bad_ver, "MySyncPass#2026").is_err());

        let mut bad_kdf = env.clone();
        bad_kdf.kdf = "pbkdf2".to_string();
        assert!(decrypt_portable_payload(&bad_kdf, "MySyncPass#2026").is_err());

        let mut bad_cipher = env.clone();
        bad_cipher.cipher = "aes-128-ctr".to_string();
        assert!(decrypt_portable_payload(&bad_cipher, "MySyncPass#2026").is_err());

        let mut bad_salt = env.clone();
        bad_salt.salt_b64 = STANDARD.encode([1u8; 8]);
        assert!(decrypt_portable_payload(&bad_salt, "MySyncPass#2026").is_err());

        let mut bad_params = env.clone();
        bad_params.kdf_params = Some(PortableKdfParams {
            memory_kib: 19_456,
            iterations: 3,
            parallelism: 1,
        });
        assert!(decrypt_portable_payload(&bad_params, "MySyncPass#2026").is_err());
    }

    #[test]
    fn portable_envelope_remains_backward_compatible_with_v1() {
        let secret = br#"{"legacy":true}"#;
        let salt = [7u8; SALT_LEN];
        let nonce = [9u8; NONCE_LEN];
        let key = derive_portable_key("LegacyPass#1", &salt, &PortableKdfParams::default()).unwrap();
        let cipher = Aes256Gcm::new_from_slice(key.as_slice()).unwrap();
        let ct = cipher
            .encrypt(Nonce::from_slice(&nonce), secret.as_ref())
            .unwrap();
        let legacy_env = EncryptedPortableEnvelope {
            format: PORTABLE_ENVELOPE_FORMAT.to_string(),
            version: LEGACY_ENVELOPE_VERSION,
            kdf: "argon2id-v1".to_string(),
            kdf_params: None,
            cipher: "aes-256-gcm".to_string(),
            salt_b64: STANDARD.encode(salt),
            nonce_b64: STANDARD.encode(nonce),
            ciphertext_b64: STANDARD.encode(ct),
        };
        let dec = decrypt_portable_payload(&legacy_env, "LegacyPass#1").expect("v1 decrypt");
        assert_eq!(dec.as_slice(), secret);
    }
}
