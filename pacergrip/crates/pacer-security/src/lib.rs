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
    build_tls_client_config, InProcessSshTunnel, SshAuthMethod, SshForwardConfig,
    TlsIsolationConfig,
};
pub use vault::{LayeredSecretVault, SecretVault, VaultBackendKind, VaultBackendStatus};
