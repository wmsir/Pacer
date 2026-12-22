use std::fs::File;
use std::io::BufReader;
use std::net::SocketAddr;
use std::path::Path;
use std::sync::Arc;
use std::time::Duration;

use russh::client;
use russh::keys::{decode_secret_key, load_secret_key, HashAlg, PrivateKeyWithHashAlg, PublicKey};
use rustls::pki_types::CertificateDer;
use rustls::{ClientConfig, RootCertStore};
use tokio::net::TcpListener;
use tokio::sync::{watch, Mutex};
use zeroize::Zeroizing;

/// Authentication method for in-process SSH port-forwarding tunnels.
pub enum SshAuthMethod {
    Password(Zeroizing<String>),
    PrivateKeyFile {
        path: String,
        passphrase: Option<Zeroizing<String>>,
    },
    PrivateKeyPem {
        pem: Zeroizing<String>,
        passphrase: Option<Zeroizing<String>>,
    },
}

/// Configuration for establishing an isolated in-process SSH local port-forwarding tunnel.
pub struct SshForwardConfig {
    pub ssh_host: String,
    pub ssh_port: u16,
    pub username: String,
    pub auth: SshAuthMethod,
    pub remote_db_host: String,
    pub remote_db_port: u16,
    /// Optional pinned SHA-256 fingerprint (`SHA256:...`). When set, server host key must match.
    pub expected_host_fingerprint: Option<String>,
    /// Strict verification is enabled by default; setting `false` requires explicit user opt-in.
    pub strict_host_key_checking: bool,
}

/// Handle to a running in-process SSH local port forwarder bound exclusively to `127.0.0.1`.
/// Dropping the handle cancels the listener and tears down the SSH session cleanly.
pub struct InProcessSshTunnel {
    local_addr: SocketAddr,
    shutdown_tx: Option<watch::Sender<bool>>,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl InProcessSshTunnel {
    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    pub fn local_port(&self) -> u16 {
        self.local_addr.port()
    }

    pub fn loopback_host(&self) -> &'static str {
        "127.0.0.1"
    }

    /// Starts an in-process SSH session and binds `127.0.0.1:0` so database drivers only ever see
    /// the local loopback socket and never access SSH private keys or passphrases.
    pub async fn start(cfg: SshForwardConfig) -> anyhow::Result<Self> {
        let host = cfg.ssh_host.trim().to_string();
        let user = cfg.username.trim().to_string();
        let remote_host = cfg.remote_db_host.trim().to_string();
        if host.is_empty() || user.is_empty() {
            anyhow::bail!("SSH 主机与用户名不能为空");
        }
        if remote_host.is_empty() || cfg.remote_db_port == 0 {
            anyhow::bail!("目标数据库主机或端口无效");
        }
        let ssh_port = if cfg.ssh_port == 0 { 22 } else { cfg.ssh_port };

        let client_cfg = Arc::new(client::Config {
            inactivity_timeout: Some(Duration::from_secs(300)),
            keepalive_interval: Some(Duration::from_secs(30)),
            keepalive_max: 3,
            ..Default::default()
        });

        let handler = PacerSshHandler {
            host: host.clone(),
            port: ssh_port,
            expected_fingerprint: cfg.expected_host_fingerprint.clone(),
            strict_host_key_checking: cfg.strict_host_key_checking,
        };

        let mut session = tokio::time::timeout(
            Duration::from_secs(10),
            client::connect(client_cfg, (host.as_str(), ssh_port), handler),
        )
        .await
        .map_err(|_| anyhow::anyhow!("SSH 隧道握手超时 ({host}:{ssh_port})"))??;

        let authed = match &cfg.auth {
            SshAuthMethod::Password(pwd) => {
                session
                    .authenticate_password(user.as_str(), pwd.as_str())
                    .await?
            }
            SshAuthMethod::PrivateKeyFile { path, passphrase } => {
                let key_pair = load_secret_key(
                    path,
                    passphrase.as_ref().map(|p| p.as_str()),
                )
                .map_err(|e| anyhow::anyhow!("加载 SSH 私钥文件失败: {e}"))?;
                let hash_alg = session.best_supported_rsa_hash().await?.flatten();
                session
                    .authenticate_publickey(
                        user.as_str(),
                        PrivateKeyWithHashAlg::new(Arc::new(key_pair), hash_alg),
                    )
                    .await?
            }
            SshAuthMethod::PrivateKeyPem { pem, passphrase } => {
                let key_pair = decode_secret_key(
                    pem.as_str(),
                    passphrase.as_ref().map(|p| p.as_str()),
                )
                .map_err(|e| anyhow::anyhow!("解析内存 SSH 私钥失败: {e}"))?;
                let hash_alg = session.best_supported_rsa_hash().await?.flatten();
                session
                    .authenticate_publickey(
                        user.as_str(),
                        PrivateKeyWithHashAlg::new(Arc::new(key_pair), hash_alg),
                    )
                    .await?
            }
        };

        if !authed.success() {
            anyhow::bail!("SSH 身份认证被目标跳板机拒绝（用户: {user}）");
        }

        let listener = TcpListener::bind("127.0.0.1:0").await?;
        let local_addr = listener.local_addr()?;
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let shared_session = Arc::new(Mutex::new(session));
        let remote_port = u32::from(cfg.remote_db_port);

        let task = tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = shutdown_rx.changed() => {
                        if *shutdown_rx.borrow() {
                            break;
                        }
                    }
                    accepted = listener.accept() => {
                        let Ok((mut local_stream, peer_addr)) = accepted else {
                            break;
                        };
                        let sess = Arc::clone(&shared_session);
                        let r_host = remote_host.clone();
                        tokio::spawn(async move {
                            let channel_res = {
                                let guard = sess.lock().await;
                                guard
                                    .channel_open_direct_tcpip(
                                        r_host,
                                        remote_port,
                                        peer_addr.ip().to_string(),
                                        u32::from(peer_addr.port()),
                                    )
                                    .await
                            };
                            if let Ok(channel) = channel_res {
                                let mut ssh_stream = channel.into_stream();
                                let _ = tokio::io::copy_bidirectional(&mut local_stream, &mut ssh_stream).await;
                            }
                        });
                    }
                }
            }
        });

        Ok(Self {
            local_addr,
            shutdown_tx: Some(shutdown_tx),
            task: Some(task),
        })
    }
}

impl Drop for InProcessSshTunnel {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

struct PacerSshHandler {
    host: String,
    port: u16,
    expected_fingerprint: Option<String>,
    strict_host_key_checking: bool,
}

impl client::Handler for PacerSshHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKey,
    ) -> Result<bool, Self::Error> {
        let actual_fp = server_public_key.fingerprint(HashAlg::Sha256).to_string();
        if let Some(ref expected) = self.expected_fingerprint {
            return Ok(expected.trim().eq_ignore_ascii_case(&actual_fp));
        }
        if !self.strict_host_key_checking {
            return Ok(true);
        }
        // Check ~/.ssh/known_hosts via russh's built-in host verifier.
        match russh::keys::known_hosts::check_known_hosts(&self.host, self.port, server_public_key)
        {
            Ok(true) => Ok(true),
            _ => Ok(false),
        }
    }
}

/// TLS certificate bundle & mutual-TLS options managed inside `pacer-security`.
#[derive(Debug, Clone, Default)]
pub struct TlsIsolationConfig {
    pub ca_bundle_path: Option<String>,
    pub client_cert_path: Option<String>,
    pub client_key_path: Option<String>,
    pub verify_server_cert: bool,
}

/// Builds a verified TLS `ClientConfig` with isolated CA roots and optional mTLS client identity.
/// Refuses silent certificate-verification bypass unless explicitly disabled by caller.
pub fn build_tls_client_config(cfg: &TlsIsolationConfig) -> anyhow::Result<ClientConfig> {
    if !cfg.verify_server_cert {
        anyhow::bail!("安全基线禁止默认静默忽略无效 TLS 服务端证书，请提供有效 CA 证书链");
    }

    let mut root_store = RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());

    if let Some(ref ca_path) = cfg.ca_bundle_path.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let certs = load_pem_certs(Path::new(ca_path))?;
        if certs.is_empty() {
            anyhow::bail!("指定的 CA 证书文件未包含有效的 PEM 证书: {ca_path}");
        }
        let (added, _) = root_store.add_parsable_certificates(certs);
        if added == 0 {
            anyhow::bail!("无法解析 CA 证书文件中的任何有效根证书: {ca_path}");
        }
    }

    let builder = ClientConfig::builder().with_root_certificates(root_store);

    match (
        cfg.client_cert_path.as_deref().map(str::trim).filter(|s| !s.is_empty()),
        cfg.client_key_path.as_deref().map(str::trim).filter(|s| !s.is_empty()),
    ) {
        (Some(cert_path), Some(key_path)) => {
            let certs = load_pem_certs(Path::new(cert_path))?;
            if certs.is_empty() {
                anyhow::bail!("客户端证书文件为空或格式无效: {cert_path}");
            }
            let key_file = File::open(key_path)?;
            let mut key_reader = BufReader::new(key_file);
            let private_key = rustls_pemfile::private_key(&mut key_reader)?
                .ok_or_else(|| anyhow::anyhow!("客户端私钥文件中未找到有效私钥: {key_path}"))?;
            let client_cfg = builder
                .with_client_auth_cert(certs, private_key)
                .map_err(|e| anyhow::anyhow!("配置双向 TLS 客户端证书失败: {e}"))?;
            Ok(client_cfg)
        }
        (None, None) => Ok(builder.with_no_client_auth()),
        _ => anyhow::bail!("启用双向 TLS 认证时必须同时提供客户端证书与私钥路径"),
    }
}

fn load_pem_certs(path: &Path) -> anyhow::Result<Vec<CertificateDer<'static>>> {
    let f = File::open(path)?;
    let mut reader = BufReader::new(f);
    let mut certs = Vec::new();
    for cert in rustls_pemfile::certs(&mut reader) {
        certs.push(cert?);
    }
    Ok(certs)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_tls_builder_rejects_unverified_default_and_builds_verified_config() {
        #[allow(deprecated)]
        let _ = rustls::crypto::ring::default_provider().install_default();
        let bad = TlsIsolationConfig {
            verify_server_cert: false,
            ..Default::default()
        };
        assert!(build_tls_client_config(&bad).is_err());

        let good = TlsIsolationConfig {
            verify_server_cert: true,
            ..Default::default()
        };
        assert!(build_tls_client_config(&good).is_ok());
    }
}
