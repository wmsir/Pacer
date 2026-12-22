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
use tokio::task::JoinSet;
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
/// Tracks all spawned forwarding child tasks and tears down both the listener and active streams cleanly.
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

    /// Gracefully stops the listener, signals and cancels all active forwarding child tasks,
    /// and awaits clean session teardown before returning.
    pub async fn stop(mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        if let Some(task) = self.task.take() {
            let mut handle = task;
            if tokio::time::timeout(Duration::from_secs(5), &mut handle)
                .await
                .is_err()
            {
                handle.abort();
                let _ = handle.await;
            }
        }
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
                let key_pair = load_secret_key(path, passphrase.as_deref().map(String::as_str))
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
                let key_pair =
                    decode_secret_key(pem.as_str(), passphrase.as_deref().map(String::as_str))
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
            let mut forward_tasks: JoinSet<()> = JoinSet::new();

            loop {
                // Reap completed forwarding child tasks to avoid unbounded handle growth.
                while forward_tasks.try_join_next().is_some() {}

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
                        let mut child_shutdown = shutdown_rx.clone();

                        forward_tasks.spawn(async move {
                            let channel_res = tokio::select! {
                                _ = child_shutdown.changed() => return,
                                res = async {
                                    let guard = sess.lock().await;
                                    guard
                                        .channel_open_direct_tcpip(
                                            r_host,
                                            remote_port,
                                            peer_addr.ip().to_string(),
                                            u32::from(peer_addr.port()),
                                        )
                                        .await
                                } => res,
                            };
                            if let Ok(channel) = channel_res {
                                let mut ssh_stream = channel.into_stream();
                                tokio::select! {
                                    _ = child_shutdown.changed() => {}
                                    _ = tokio::io::copy_bidirectional(&mut local_stream, &mut ssh_stream) => {}
                                }
                            }
                        });
                    }
                }
            }

            // Abort and drain all active forwarding child tasks so none leak after shutdown.
            forward_tasks.abort_all();
            while forward_tasks.join_next().await.is_some() {}

            let guard = shared_session.lock().await;
            let _ = guard
                .disconnect(russh::Disconnect::ByApplication, "pacer tunnel closed", "")
                .await;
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
            // Allow graceful cleanup (draining child forwarders & SSH disconnect) up to 3 seconds
            // when dropped inside a live Tokio runtime; otherwise abort immediately.
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(async move {
                    let mut t = task;
                    if tokio::time::timeout(Duration::from_secs(3), &mut t)
                        .await
                        .is_err()
                    {
                        t.abort();
                    }
                });
            } else {
                task.abort();
            }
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
/// Defaults to strict server certificate verification (`verify_server_cert = true`).
#[derive(Debug, Clone)]
pub struct TlsIsolationConfig {
    pub ca_bundle_path: Option<String>,
    pub client_cert_path: Option<String>,
    pub client_key_path: Option<String>,
    pub verify_server_cert: bool,
}

impl Default for TlsIsolationConfig {
    fn default() -> Self {
        Self {
            ca_bundle_path: None,
            client_cert_path: None,
            client_key_path: None,
            verify_server_cert: true,
        }
    }
}

/// Builds a verified TLS `ClientConfig` with isolated CA roots and optional mTLS client identity.
/// Refuses silent certificate-verification bypass.
pub fn build_tls_client_config(cfg: &TlsIsolationConfig) -> anyhow::Result<ClientConfig> {
    if !cfg.verify_server_cert {
        anyhow::bail!("安全基线禁止默认静默忽略无效 TLS 服务端证书，请提供有效 CA 证书链");
    }

    let mut root_store = RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());

    if let Some(ref ca_path) = cfg
        .ca_bundle_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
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
        cfg.client_cert_path
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
        cfg.client_key_path
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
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
    fn test_tls_default_is_strict_and_validates_ca_and_mtls_pairs() {
        #[allow(deprecated)]
        let _ = rustls::crypto::ring::default_provider().install_default();

        // Default config MUST be strict and immediately valid.
        let def = TlsIsolationConfig::default();
        assert!(def.verify_server_cert);
        assert!(build_tls_client_config(&def).is_ok());

        // Explicit unverified flag must be rejected.
        let bad = TlsIsolationConfig {
            verify_server_cert: false,
            ..Default::default()
        };
        assert!(build_tls_client_config(&bad).is_err());

        // Missing CA bundle file fails cleanly.
        let missing_ca = TlsIsolationConfig {
            ca_bundle_path: Some("/nonexistent/path/ca.pem".to_string()),
            ..Default::default()
        };
        assert!(build_tls_client_config(&missing_ca).is_err());

        // Half-configured mTLS (cert without key) fails cleanly.
        let partial_mtls = TlsIsolationConfig {
            client_cert_path: Some("client.pem".to_string()),
            client_key_path: None,
            ..Default::default()
        };
        let err = build_tls_client_config(&partial_mtls).unwrap_err();
        assert!(err.to_string().contains("双向 TLS"));
    }

    #[tokio::test]
    async fn test_ssh_forward_config_validates_inputs() {
        let missing_host = SshForwardConfig {
            ssh_host: "   ".to_string(),
            ssh_port: 22,
            username: "ops".to_string(),
            auth: SshAuthMethod::Password(Zeroizing::new("secret".to_string())),
            remote_db_host: "127.0.0.1".to_string(),
            remote_db_port: 3306,
            expected_host_fingerprint: None,
            strict_host_key_checking: true,
        };
        assert!(InProcessSshTunnel::start(missing_host).await.is_err());

        let zero_remote_port = SshForwardConfig {
            ssh_host: "127.0.0.1".to_string(),
            ssh_port: 22,
            username: "ops".to_string(),
            auth: SshAuthMethod::Password(Zeroizing::new("secret".to_string())),
            remote_db_host: "127.0.0.1".to_string(),
            remote_db_port: 0,
            expected_host_fingerprint: None,
            strict_host_key_checking: true,
        };
        assert!(InProcessSshTunnel::start(zero_remote_port).await.is_err());
    }
}
