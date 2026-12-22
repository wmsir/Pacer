use aes_gcm::aead::{Aead, KeyInit};
use aes_gcm::{Aes256Gcm, Nonce};
use argon2::{Algorithm, Argon2, Params, Version};
use base64::engine::general_purpose::STANDARD;
use base64::Engine as _;
use rand::rngs::OsRng;
use rand::RngCore;
use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

pub const PORTABLE_ENVELOPE_FORMAT: &str = "pacer-encrypted-envelope";
pub const PORTABLE_ENVELOPE_VERSION: u32 = 1;
const SALT_LEN: usize = 16;
const NONCE_LEN: usize = 12;

/// Self-contained Argon2id + AES-256-GCM envelope used for passphrase-protected
/// cross-computer `.pacer-conn` bundles and optional end-to-end encrypted cloud backups.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EncryptedPortableEnvelope {
    pub format: String,
    pub version: u32,
    pub kdf: String,
    pub cipher: String,
    pub salt_b64: String,
    pub nonce_b64: String,
    pub ciphertext_b64: String,
}

fn derive_portable_key(passphrase: &str, salt: &[u8]) -> anyhow::Result<Zeroizing<[u8; 32]>> {
    // Balanced Argon2id parameters: ~19 MiB RAM, 2 iterations, 1 lane (OWASP minimum interactive)
    let params = Params::new(19_456, 2, 1, Some(32))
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

    let key = derive_portable_key(passphrase, &salt)?;
    let cipher = Aes256Gcm::new_from_slice(key.as_slice())
        .map_err(|e| anyhow::anyhow!("初始化 AES-256-GCM 失败: {e}"))?;
    let ciphertext = cipher
        .encrypt(Nonce::from_slice(&nonce_bytes), plaintext)
        .map_err(|e| anyhow::anyhow!("AES-256-GCM 加密失败: {e}"))?;

    Ok(EncryptedPortableEnvelope {
        format: PORTABLE_ENVELOPE_FORMAT.to_string(),
        version: PORTABLE_ENVELOPE_VERSION,
        kdf: "argon2id-v1".to_string(),
        cipher: "aes-256-gcm".to_string(),
        salt_b64: STANDARD.encode(salt),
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
    if passphrase.trim().is_empty() {
        anyhow::bail!("该连接备份已加密，请输入正确的解密口令");
    }
    let salt = STANDARD
        .decode(envelope.salt_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（salt 无效）"))?;
    let nonce_bytes = STANDARD
        .decode(envelope.nonce_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（nonce 无效）"))?;
    if nonce_bytes.len() != NONCE_LEN {
        anyhow::bail!("加密封包已损坏（nonce 长度无效）");
    }
    let ciphertext = STANDARD
        .decode(envelope.ciphertext_b64.trim())
        .map_err(|_| anyhow::anyhow!("加密封包已损坏（密文无效）"))?;

    let key = derive_portable_key(passphrase, &salt)?;
    let cipher = Aes256Gcm::new_from_slice(key.as_slice())
        .map_err(|e| anyhow::anyhow!("初始化 AES-256-GCM 失败: {e}"))?;
    let plain = cipher
        .decrypt(Nonce::from_slice(&nonce_bytes), ciphertext.as_ref())
        .map_err(|_| anyhow::anyhow!("解密失败：口令不正确或备份内容已被篡改"))?;

    Ok(Zeroizing::new(plain))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn portable_envelope_round_trip_and_tamper_rejection() {
        let secret = br#"{"connections":[{"name":"prod-db"}],"credentials":{"c1":"s3cr3t!"}}"#;
        let env = encrypt_portable_payload(secret, "MySyncPass#2026").expect("encrypt");
        assert_eq!(env.format, PORTABLE_ENVELOPE_FORMAT);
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
    }
}
