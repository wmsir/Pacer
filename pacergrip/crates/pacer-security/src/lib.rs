pub mod portable_crypto;
pub mod redactor;
pub mod secret;
pub mod tunnel;
pub mod vault;

pub use portable_crypto::{
    decrypt_portable_payload, encrypt_portable_payload, EncryptedPortableEnvelope,
    PORTABLE_ENVELOPE_FORMAT, PORTABLE_ENVELOPE_VERSION,
};
pub use redactor::{
    OutputRedactor, Redactor, REDACTED_PRIVATE_KEY_MARKER, REDACTED_SECRET_MARKER,
};
pub use secret::{
    format_vault_key, secret_fingerprint, secret_kinds, validate_secret_kind, SecretHandle,
};
pub use tunnel::{
    build_tls_client_config, InProcessSshTunnel, SshAuthMethod, SshForwardConfig, SshJumpHopConfig,
    TlsIsolationConfig,
};
pub use vault::{LayeredSecretVault, SecretVault, VaultBackendKind, VaultBackendStatus};

use base64::engine::general_purpose::{STANDARD, STANDARD_NO_PAD, URL_SAFE, URL_SAFE_NO_PAD};
use base64::Engine as _;

/// Decodes standard Base64 (with or without `=` padding) after stripping ASCII whitespace.
pub fn base64_decode_standard(input: &str) -> Result<Vec<u8>, String> {
    let compact: String = input.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    if compact.is_empty() {
        return Ok(Vec::new());
    }
    STANDARD
        .decode(&compact)
        .or_else(|_| STANDARD_NO_PAD.decode(compact.trim_end_matches('=')))
        .map_err(|e| format!("Base64 解码失败: {e}"))
}

/// Decodes Base64URL (with or without `=` padding) after stripping ASCII whitespace.
pub fn base64_decode_url_safe(input: &str) -> Result<Vec<u8>, String> {
    let compact: String = input.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    if compact.is_empty() {
        return Ok(Vec::new());
    }
    URL_SAFE_NO_PAD
        .decode(compact.trim_end_matches('='))
        .or_else(|_| URL_SAFE.decode(&compact))
        .map_err(|e| format!("Base64URL 解码失败: {e}"))
}

/// Decodes either standard Base64 or Base64URL (auto-detecting URL-safe `-` / `_` characters).
pub fn base64_decode_flexible(input: &str) -> Result<Vec<u8>, String> {
    let compact: String = input.chars().filter(|c| !c.is_ascii_whitespace()).collect();
    if compact.is_empty() {
        return Ok(Vec::new());
    }
    if compact.contains('-') || compact.contains('_') {
        base64_decode_url_safe(&compact)
    } else {
        base64_decode_standard(&compact).or_else(|_| base64_decode_url_safe(&compact))
    }
}

/// Encodes raw bytes as standard padded Base64.
pub fn base64_encode_standard(data: &[u8]) -> String {
    STANDARD.encode(data)
}

/// Encodes raw bytes as unpadded Base64URL (RFC 7515 / JWT compatible).
pub fn base64_encode_url_safe_no_pad(data: &[u8]) -> String {
    URL_SAFE_NO_PAD.encode(data)
}

/// Compile-size and DFA-bounded regular expression wrapper backed by linear-time matching,
/// preventing ReDoS and oversized pattern compilation in user-supplied rules.
pub struct BoundedRegex(regex::Regex);

impl BoundedRegex {
    const MAX_PATTERN_CHARS: usize = 512;
    const MAX_COMPILED_SIZE_BYTES: usize = 2 * 1024 * 1024;

    pub fn compile(pattern: &str) -> Result<Self, String> {
        if pattern.is_empty() {
            return Err("正则表达式不能为空".to_string());
        }
        if pattern.chars().count() > Self::MAX_PATTERN_CHARS {
            return Err(format!(
                "正则表达式过长（超过 {} 字符上限）",
                Self::MAX_PATTERN_CHARS
            ));
        }
        let compiled = regex::RegexBuilder::new(pattern)
            .size_limit(Self::MAX_COMPILED_SIZE_BYTES)
            .dfa_size_limit(Self::MAX_COMPILED_SIZE_BYTES)
            .build()
            .map_err(|e| format!("正则表达式语法无效或超出复杂度上限: {e}"))?;
        Ok(Self(compiled))
    }

    pub fn is_match(&self, text: &str) -> bool {
        self.0.is_match(text)
    }

    /// Replaces all matches in `text` with `replacement` and returns `(output, match_count)`.
    pub fn replace_all_counted(&self, text: &str, replacement: &str) -> (String, usize) {
        let count = self.0.find_iter(text).count();
        if count == 0 {
            return (text.to_string(), 0);
        }
        let replaced = self.0.replace_all(text, replacement).into_owned();
        (replaced, count)
    }
}
