use std::collections::HashSet;
use std::sync::{Arc, OnceLock, RwLock};

use base64::engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD};
use base64::Engine as _;
use regex::Regex;
use serde_json::Value;
use zeroize::Zeroizing;

pub const REDACTED_SECRET_MARKER: &str = "[REDACTED_SECRET]";
pub const REDACTED_PRIVATE_KEY_MARKER: &str = "[REDACTED_PRIVATE_KEY]";

/// Outbound sanitization contract enforced across MCP responses, errors, logs, and SQL history.
pub trait OutputRedactor: Send + Sync {
    fn register_secret(&self, secret: &str);
    fn redact_text(&self, input: &str) -> String;
}

struct RegexPatterns {
    pem_key: Regex,
    conn_uri_pwd: Regex,
    bearer_auth: Regex,
    api_key_prefixes: Regex,
    sql_pwd_literal: Regex,
}

fn compiled_patterns() -> &'static RegexPatterns {
    static PATTERNS: OnceLock<RegexPatterns> = OnceLock::new();
    PATTERNS.get_or_init(|| RegexPatterns {
        pem_key: Regex::new(
            r"(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
        )
        .expect("valid pem regex"),
        conn_uri_pwd: Regex::new(
            r"([a-zA-Z][a-zA-Z0-9+.\-]{1,24}://[^:/@\s]{1,128}:)([^@\s/]{1,256})@",
        )
        .expect("valid uri regex"),
        bearer_auth: Regex::new(r"(?i)(\bAuthorization\s*:\s*Bearer\s+)([A-Za-z0-9._\-+/=]{8,})")
            .expect("valid bearer regex"),
        api_key_prefixes: Regex::new(
            r"\b(?:sk-[A-Za-z0-9_\-]{12,}|ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AKIA[0-9A-Z]{16}|xox[baprs]-[A-Za-z0-9\-]{10,})\b",
        )
        .expect("valid api key regex"),
        sql_pwd_literal: Regex::new(
            r"(?i)(\b(?:IDENTIFIED\s+BY|PASSWORD\s*=|PASSWORD)\s*)'([^']*)'",
        )
        .expect("valid sql password regex"),
    })
}

/// Two-layer outbound redaction gateway:
/// 1. Exact replacement of registered active credentials and their URL-encoded / Base64 encodings.
/// 2. Structured regex masking for connection URIs, Bearer tokens, PEM private keys, API keys, and SQL passwords.
pub struct Redactor {
    /// Stored sorted longest-first in `Zeroizing<String>` so secrets are cleared on drop.
    secrets: RwLock<Vec<Zeroizing<String>>>,
    seen: RwLock<HashSet<String>>,
}

impl Default for Redactor {
    fn default() -> Self {
        Self::new()
    }
}

impl Redactor {
    pub fn new() -> Self {
        Self {
            secrets: RwLock::new(Vec::new()),
            seen: RwLock::new(HashSet::new()),
        }
    }

    /// Returns the process-wide singleton redactor shared by vault, MCP, errors, and audit store.
    pub fn global() -> Arc<Self> {
        static GLOBAL: OnceLock<Arc<Redactor>> = OnceLock::new();
        Arc::clone(GLOBAL.get_or_init(|| Arc::new(Redactor::new())))
    }

    fn insert_variant(&self, variant: String) {
        if variant.len() < 4 || variant == REDACTED_SECRET_MARKER {
            return;
        }
        let inserted = match self.seen.write() {
            Ok(mut set) => set.insert(variant.clone()),
            Err(_) => return,
        };
        if !inserted {
            return;
        }
        if let Ok(mut list) = self.secrets.write() {
            list.push(Zeroizing::new(variant));
            list.sort_by_key(|a| std::cmp::Reverse(a.len()));
        }
    }

    /// Redacts a string and returns `(redacted_text, replacement_hits)`.
    pub fn redact_text_counted(&self, input: &str) -> (String, usize) {
        if input.is_empty() {
            return (String::new(), 0);
        }
        let mut out = input.to_string();
        let mut hits = 0usize;

        // Layer 1: exact registered secrets & encoding variants.
        if let Ok(list) = self.secrets.read() {
            for secret in list.iter() {
                let needle = secret.as_str();
                if !needle.is_empty() && out.contains(needle) {
                    let count = out.matches(needle).count();
                    hits += count;
                    out = out.replace(needle, REDACTED_SECRET_MARKER);
                }
            }
        }

        // Layer 2: structured regexes.
        let pat = compiled_patterns();

        if pat.pem_key.is_match(&out) {
            hits += pat.pem_key.find_iter(&out).count();
            out = pat
                .pem_key
                .replace_all(&out, REDACTED_PRIVATE_KEY_MARKER)
                .into_owned();
        }
        if pat.conn_uri_pwd.is_match(&out) {
            hits += pat.conn_uri_pwd.find_iter(&out).count();
            out = pat
                .conn_uri_pwd
                .replace_all(&out, format!("${{1}}{REDACTED_SECRET_MARKER}@"))
                .into_owned();
        }
        if pat.bearer_auth.is_match(&out) {
            hits += pat.bearer_auth.find_iter(&out).count();
            out = pat
                .bearer_auth
                .replace_all(&out, format!("${{1}}{REDACTED_SECRET_MARKER}"))
                .into_owned();
        }
        if pat.api_key_prefixes.is_match(&out) {
            hits += pat.api_key_prefixes.find_iter(&out).count();
            out = pat
                .api_key_prefixes
                .replace_all(&out, REDACTED_SECRET_MARKER)
                .into_owned();
        }
        if pat.sql_pwd_literal.is_match(&out) {
            hits += pat.sql_pwd_literal.find_iter(&out).count();
            out = pat
                .sql_pwd_literal
                .replace_all(&out, format!("${{1}}'{REDACTED_SECRET_MARKER}'"))
                .into_owned();
        }

        (out, hits)
    }

    /// Recursively redacts all string values in a JSON tree and returns total redacted field count.
    pub fn redact_json_value(&self, value: &mut Value) -> usize {
        match value {
            Value::String(s) => {
                let (clean, hits) = self.redact_text_counted(s);
                if hits > 0 {
                    *s = clean;
                    1
                } else {
                    0
                }
            }
            Value::Array(items) => items.iter_mut().map(|v| self.redact_json_value(v)).sum(),
            Value::Object(map) => map.values_mut().map(|v| self.redact_json_value(v)).sum(),
            _ => 0,
        }
    }
}

impl OutputRedactor for Redactor {
    fn register_secret(&self, secret: &str) {
        let trimmed = secret.trim();
        if trimmed.len() < 4 {
            return;
        }
        self.insert_variant(trimmed.to_string());

        let url_encoded = percent_encode_secret(trimmed);
        if url_encoded != trimmed {
            self.insert_variant(url_encoded);
        }

        let b64_std = STANDARD.encode(trimmed.as_bytes());
        self.insert_variant(b64_std);

        let b64_url = URL_SAFE_NO_PAD.encode(trimmed.as_bytes());
        self.insert_variant(b64_url);
    }

    fn redact_text(&self, input: &str) -> String {
        self.redact_text_counted(input).0
    }
}

fn percent_encode_secret(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 3);
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            use std::fmt::Write as _;
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_redactor_masks_registered_secrets_variants_and_structured_patterns() {
        let redactor = Redactor::new();
        let raw_pwd = "My$up3rS3cret!Pass@2026";
        redactor.register_secret(raw_pwd);

        let url_variant = percent_encode_secret(raw_pwd);
        let b64_variant = STANDARD.encode(raw_pwd.as_bytes());

        let sample = format!(
            "connect failed: mysql://root:{raw_pwd}@10.0.0.5:3306/app; url={url_variant}; b64={b64_variant}; Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.abc.def; key=sk-proj1234567890abcdef; ALTER USER 'u' IDENTIFIED BY 'topsecret123';"
        );
        let (clean, hits) = redactor.redact_text_counted(&sample);
        assert!(hits >= 5);
        assert!(!clean.contains(raw_pwd));
        assert!(!clean.contains(&url_variant));
        assert!(!clean.contains(&b64_variant));
        assert!(!clean.contains("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9"));
        assert!(!clean.contains("sk-proj1234567890abcdef"));
        assert!(!clean.contains("topsecret123"));
        assert!(clean.contains(REDACTED_SECRET_MARKER));

        let pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjE=\n-----END OPENSSH PRIVATE KEY-----";
        let pem_clean = redactor.redact_text(pem);
        assert_eq!(pem_clean, REDACTED_PRIVATE_KEY_MARKER);
    }
}
