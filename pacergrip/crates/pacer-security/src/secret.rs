use std::fmt;

use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

use crate::redactor::OutputRedactor;

/// Well-known credential kinds stored in the layered secret vault.
pub mod secret_kinds {
    pub const DB_PASSWORD: &str = "db_password";
    pub const SSH_PASSWORD: &str = "ssh_password";
    pub const SSH_PASSPHRASE: &str = "ssh_passphrase";
    pub const SSH_PRIVATE_KEY: &str = "ssh_private_key";
    pub const SSL_CLIENT_KEY_PASS: &str = "ssl_client_key_pass";
    pub const API_KEY: &str = "api_key";

    pub const ALL: &[&str] = &[
        DB_PASSWORD,
        SSH_PASSWORD,
        SSH_PASSPHRASE,
        SSH_PRIVATE_KEY,
        SSL_CLIENT_KEY_PASS,
        API_KEY,
    ];
}

/// Validates that a secret kind identifier contains only safe ASCII key characters.
pub fn validate_secret_kind(kind: &str) -> anyhow::Result<String> {
    let trimmed = kind.trim();
    if trimmed.is_empty() || trimmed.len() > 64 {
        anyhow::bail!("凭据类型标识长度非法");
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
    {
        anyhow::bail!("凭据类型标识包含非法字符");
    }
    Ok(trimmed.to_string())
}

/// Formats the canonical OS keychain entry key: `cn.fwpt.pacer::{connection_id}::{kind}`.
pub fn format_vault_key(connection_id: &str, kind: &str) -> String {
    format!("cn.fwpt.pacer::{}::{}", connection_id.trim(), kind.trim())
}

/// Computes a non-reversible short SHA-256 fingerprint for diagnostics without exposing plaintext.
pub fn secret_fingerprint(secret: &str) -> String {
    let digest = Sha256::digest(secret.as_bytes());
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        use std::fmt::Write as _;
        let _ = write!(hex, "{b:02x}");
    }
    format!("sha256:{hex}")
}

/// Zeroizing credential handle that never renders plaintext in `Debug` or `Display` output
/// and tracks its non-reversible fingerprint.
#[derive(Clone)]
pub struct SecretHandle {
    value: Zeroizing<String>,
    fingerprint: String,
}

impl SecretHandle {
    pub fn new(value: Zeroizing<String>) -> Self {
        let fingerprint = secret_fingerprint(value.as_str());
        Self { value, fingerprint }
    }

    /// Creates a handle and immediately registers the secret with `redactor` so it can never leak.
    pub fn new_registered(value: Zeroizing<String>, redactor: &dyn OutputRedactor) -> Self {
        redactor.register_secret(value.as_str());
        Self::new(value)
    }

    /// Borrows the raw secret solely at the connection handshake boundary.
    pub fn expose(&self) -> &str {
        self.value.as_str()
    }

    pub fn into_zeroizing(self) -> Zeroizing<String> {
        self.value
    }

    pub fn fingerprint(&self) -> &str {
        &self.fingerprint
    }

    pub fn is_empty(&self) -> bool {
        self.value.is_empty()
    }
}

impl fmt::Debug for SecretHandle {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("SecretHandle")
            .field("fingerprint", &self.fingerprint)
            .field("value", &"[REDACTED_SECRET]")
            .finish()
    }
}
