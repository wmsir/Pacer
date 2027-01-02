use std::fs::File;
use std::io::BufReader;
use std::net::SocketAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use base64::Engine as _;
use pacer_core::SshConfigHostEntryDto;
use russh::client;
use russh::keys::{decode_secret_key, load_secret_key, HashAlg, PrivateKeyWithHashAlg, PublicKey};
use rustls::pki_types::CertificateDer;
use rustls::{ClientConfig, RootCertStore};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{watch, Mutex};
use tokio::task::JoinSet;
use url::Url;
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

/// Intermediate SSH jump hop configuration for multi-hop `ProxyJump` chaining.
pub struct SshJumpHopConfig {
    pub ssh_host: String,
    pub ssh_port: u16,
    pub username: String,
    pub auth: SshAuthMethod,
    pub expected_host_fingerprint: Option<String>,
    pub strict_host_key_checking: bool,
}

/// Supported upstream proxy protocols for SSH/database tunneling.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProxyKind {
    Socks5,
    HttpConnect,
}

/// Parsed SOCKS5 or HTTP CONNECT proxy configuration.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProxyTunnelConfig {
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    pub username: Option<String>,
    pub password: Option<String>,
}

/// Result of probing the host OS for an active SSH authentication agent.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SshAgentProbe {
    pub available: bool,
    pub endpoint: Option<String>,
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
    /// Optional intermediate ProxyJump hops traversed in order before connecting to `ssh_host`.
    pub jump_hosts: Vec<SshJumpHopConfig>,
    /// Optional SOCKS5 or HTTP CONNECT proxy used to dial the first hop.
    pub proxy: Option<ProxyTunnelConfig>,
    /// Optional keepalive heartbeat interval in seconds (clamped to 5..=300, default 30).
    pub keepalive_secs: Option<u64>,
    /// Whether the caller prefers SSH agent authentication when available.
    pub use_ssh_agent: bool,
}

/// Parses a `socks5://`, `socks5h://`, `http://`, or `https://` proxy URL into `ProxyTunnelConfig`.
pub fn parse_proxy_url(raw: &str) -> anyhow::Result<ProxyTunnelConfig> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        anyhow::bail!("代理地址不能为空");
    }
    if trimmed.chars().any(char::is_control) {
        anyhow::bail!("代理地址包含非法控制字符");
    }
    let parsed = Url::parse(trimmed)
        .map_err(|e| anyhow::anyhow!("代理 URL 格式无效 ({trimmed}): {e}"))?;
    let kind = match parsed.scheme().to_ascii_lowercase().as_str() {
        "socks5" | "socks5h" => ProxyKind::Socks5,
        "http" | "https" => ProxyKind::HttpConnect,
        other => anyhow::bail!("不支持的代理协议 '{other}'（仅支持 socks5 / socks5h / http / https）"),
    };
    let host = parsed
        .host_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| anyhow::anyhow!("代理 URL 缺少主机名"))?
        .to_string();
    let default_port = match kind {
        ProxyKind::Socks5 => 1080,
        ProxyKind::HttpConnect => 8080,
    };
    let port = parsed.port().unwrap_or(default_port);
    let username = if parsed.username().is_empty() {
        None
    } else {
        Some(parsed.username().to_string())
    };
    let password = parsed.password().map(ToString::to_string);
    Ok(ProxyTunnelConfig {
        kind,
        host,
        port,
        username,
        password,
    })
}

/// Probes whether a local SSH agent socket / Windows OpenSSH Authentication Agent pipe is reachable.
pub fn detect_ssh_agent() -> SshAgentProbe {
    #[cfg(target_env = "ohos")]
    {
        SshAgentProbe {
            available: false,
            endpoint: None,
        }
    }
    #[cfg(not(target_env = "ohos"))]
    {
        if let Ok(sock) = std::env::var("SSH_AUTH_SOCK") {
            let trimmed = sock.trim();
            if !trimmed.is_empty() && Path::new(trimmed).exists() {
                return SshAgentProbe {
                    available: true,
                    endpoint: Some(trimmed.to_string()),
                };
            }
        }
        #[cfg(target_os = "windows")]
        {
            const WIN_PIPE: &str = r"\\.\pipe\openssh-ssh-agent";
            if Path::new(WIN_PIPE).exists() {
                return SshAgentProbe {
                    available: true,
                    endpoint: Some(WIN_PIPE.to_string()),
                };
            }
        }
        SshAgentProbe {
            available: false,
            endpoint: None,
        }
    }
}

/// Parses OpenSSH `~/.ssh/config` contents into structured host entries.
/// Skips wildcard-only blocks (`*`, `?`, `!`) while honoring global `Host *` defaults when present.
pub fn parse_ssh_config_str(content: &str) -> Vec<SshConfigHostEntryDto> {
    #[derive(Default, Clone)]
    struct BlockProps {
        host_name: Option<String>,
        port: Option<u16>,
        user: Option<String>,
        identity_file: Option<String>,
        proxy_jump: Option<String>,
    }

    let mut global_defaults = BlockProps::default();
    let mut blocks: Vec<(Vec<String>, BlockProps)> = Vec::new();
    let mut cur_patterns: Vec<String> = Vec::new();
    let mut cur_props = BlockProps::default();
    let mut in_wildcard_default = false;

    let flush_block = |patterns: &mut Vec<String>,
                       props: &mut BlockProps,
                       is_wild: bool,
                       global: &mut BlockProps,
                       out: &mut Vec<(Vec<String>, BlockProps)>| {
        if is_wild {
            if props.user.is_some() && global.user.is_none() {
                global.user = props.user.clone();
            }
            if props.port.is_some() && global.port.is_none() {
                global.port = props.port;
            }
            if props.identity_file.is_some() && global.identity_file.is_none() {
                global.identity_file = props.identity_file.clone();
            }
            if props.proxy_jump.is_some() && global.proxy_jump.is_none() {
                global.proxy_jump = props.proxy_jump.clone();
            }
        } else if !patterns.is_empty() {
            out.push((std::mem::take(patterns), std::mem::take(props)));
        }
        patterns.clear();
        *props = BlockProps::default();
    };

    for raw_line in content.lines() {
        let stripped = strip_ssh_config_comment(raw_line).trim();
        if stripped.is_empty() {
            continue;
        }
        let Some((key, val)) = split_ssh_config_kv(stripped) else {
            continue;
        };
        let key_low = key.to_ascii_lowercase();
        let val_clean = val.trim().trim_matches('"').trim_matches('\'').trim();

        match key_low.as_str() {
            "host" => {
                flush_block(
                    &mut cur_patterns,
                    &mut cur_props,
                    in_wildcard_default,
                    &mut global_defaults,
                    &mut blocks,
                );
                let toks: Vec<String> = val_clean
                    .split_whitespace()
                    .map(ToString::to_string)
                    .collect();
                if toks.len() == 1 && toks[0] == "*" {
                    in_wildcard_default = true;
                } else {
                    in_wildcard_default = false;
                    cur_patterns = toks
                        .into_iter()
                        .filter(|t| !t.contains('*') && !t.contains('?') && !t.starts_with('!'))
                        .collect();
                }
            }
            "match" => {
                flush_block(
                    &mut cur_patterns,
                    &mut cur_props,
                    in_wildcard_default,
                    &mut global_defaults,
                    &mut blocks,
                );
                in_wildcard_default = false;
            }
            "hostname" if !val_clean.is_empty() && cur_props.host_name.is_none() => {
                cur_props.host_name = Some(val_clean.to_string());
            }
            "port" if cur_props.port.is_none() => {
                if let Ok(p) = val_clean.parse::<u16>() {
                    if p > 0 {
                        cur_props.port = Some(p);
                    }
                }
            }
            "user" if !val_clean.is_empty() && cur_props.user.is_none() => {
                cur_props.user = Some(val_clean.to_string());
            }
            "identityfile" if !val_clean.is_empty() && cur_props.identity_file.is_none() => {
                cur_props.identity_file = Some(val_clean.to_string());
            }
            "proxyjump"
                if !val_clean.is_empty()
                    && !val_clean.eq_ignore_ascii_case("none")
                    && cur_props.proxy_jump.is_none() =>
            {
                cur_props.proxy_jump = Some(val_clean.to_string());
            }
            _ => {}
        }
    }

    flush_block(
        &mut cur_patterns,
        &mut cur_props,
        in_wildcard_default,
        &mut global_defaults,
        &mut blocks,
    );

    let mut seen = std::collections::HashSet::new();
    let mut entries = Vec::new();
    for (aliases, props) in blocks {
        for alias in aliases {
            if !seen.insert(alias.clone()) {
                continue;
            }
            let host_name = props
                .host_name
                .clone()
                .unwrap_or_else(|| alias.clone());
            entries.push(SshConfigHostEntryDto {
                alias,
                host_name,
                port: props.port.or(global_defaults.port).unwrap_or(22),
                user: props.user.clone().or_else(|| global_defaults.user.clone()),
                identity_file: props
                    .identity_file
                    .clone()
                    .or_else(|| global_defaults.identity_file.clone()),
                proxy_jump: props
                    .proxy_jump
                    .clone()
                    .or_else(|| global_defaults.proxy_jump.clone()),
            });
        }
    }
    entries
}

fn strip_ssh_config_comment(line: &str) -> &str {
    let mut in_quotes = false;
    for (idx, ch) in line.char_indices() {
        if ch == '"' {
            in_quotes = !in_quotes;
        } else if ch == '#' && !in_quotes {
            return &line[..idx];
        }
    }
    line
}

fn split_ssh_config_kv(line: &str) -> Option<(&str, &str)> {
    let bytes = line.as_bytes();
    for (idx, &b) in bytes.iter().enumerate() {
        if b == b'=' || b.is_ascii_whitespace() {
            let key = line[..idx].trim();
            let rest = line[idx + 1..].trim_start_matches([' ', '\t', '=']);
            if !key.is_empty() && !rest.is_empty() {
                return Some((key, rest));
            }
            return None;
        }
    }
    None
}

/// Reads and parses the current user's `~/.ssh/config` file safely.
/// Returns an empty list if `~/.ssh/config` does not exist or on OHOS sandbox environments.
pub fn parse_local_ssh_config() -> Vec<SshConfigHostEntryDto> {
    #[cfg(target_env = "ohos")]
    {
        Vec::new()
    }
    #[cfg(not(target_env = "ohos"))]
    {
        let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) else {
            return Vec::new();
        };
        let config_path = PathBuf::from(home).join(".ssh").join("config");
        let Ok(content) = std::fs::read_to_string(config_path) else {
            return Vec::new();
        };
        parse_ssh_config_str(&content)
    }
}

/// Dials a target TCP endpoint through an optional SOCKS5 or HTTP CONNECT proxy.
async fn dial_tcp_with_proxy(
    target_host: &str,
    target_port: u16,
    proxy: Option<&ProxyTunnelConfig>,
) -> anyhow::Result<TcpStream> {
    let Some(px) = proxy else {
        let s = tokio::time::timeout(
            Duration::from_secs(10),
            TcpStream::connect((target_host, target_port)),
        )
        .await
        .map_err(|_| anyhow::anyhow!("TCP 连接超时 ({target_host}:{target_port})"))??;
        let _ = s.set_nodelay(true);
        return Ok(s);
    };

    let mut stream = tokio::time::timeout(
        Duration::from_secs(10),
        TcpStream::connect((px.host.as_str(), px.port)),
    )
    .await
    .map_err(|_| anyhow::anyhow!("连接代理服务器超时 ({}:{})", px.host, px.port))??;
    let _ = stream.set_nodelay(true);

    match px.kind {
        ProxyKind::Socks5 => {
            socks5_handshake(&mut stream, target_host, target_port, px).await?;
        }
        ProxyKind::HttpConnect => {
            http_connect_handshake(&mut stream, target_host, target_port, px).await?;
        }
    }
    Ok(stream)
}

async fn socks5_handshake(
    stream: &mut TcpStream,
    target_host: &str,
    target_port: u16,
    px: &ProxyTunnelConfig,
) -> anyhow::Result<()> {
    let has_auth = px.username.is_some();
    if has_auth {
        stream.write_all(&[0x05, 0x02, 0x00, 0x02]).await?;
    } else {
        stream.write_all(&[0x05, 0x01, 0x00]).await?;
    }
    let mut method_resp = [0u8; 2];
    stream.read_exact(&mut method_resp).await?;
    if method_resp[0] != 0x05 {
        anyhow::bail!("SOCKS5 代理协议版本不匹配");
    }
    match method_resp[1] {
        0x00 => {}
        0x02 => {
            let user = px.username.as_deref().unwrap_or("");
            let pass = px.password.as_deref().unwrap_or("");
            if user.len() > 255 || pass.len() > 255 {
                anyhow::bail!("SOCKS5 代理用户名或密码超过 255 字节");
            }
            let mut auth_buf = Vec::with_capacity(3 + user.len() + pass.len());
            auth_buf.push(0x01);
            auth_buf.push(user.len() as u8);
            auth_buf.extend_from_slice(user.as_bytes());
            auth_buf.push(pass.len() as u8);
            auth_buf.extend_from_slice(pass.as_bytes());
            stream.write_all(&auth_buf).await?;
            let mut auth_resp = [0u8; 2];
            stream.read_exact(&mut auth_resp).await?;
            if auth_resp[1] != 0x00 {
                anyhow::bail!("SOCKS5 代理身份认证失败");
            }
        }
        _ => anyhow::bail!("SOCKS5 代理拒绝了客户端支持的认证方式"),
    }

    let host_bytes = target_host.as_bytes();
    if host_bytes.len() > 255 {
        anyhow::bail!("目标主机名超过 SOCKS5 长度限制");
    }
    let mut req = Vec::with_capacity(7 + host_bytes.len());
    req.extend_from_slice(&[0x05, 0x01, 0x00, 0x03, host_bytes.len() as u8]);
    req.extend_from_slice(host_bytes);
    req.extend_from_slice(&target_port.to_be_bytes());
    stream.write_all(&req).await?;

    let mut hdr = [0u8; 4];
    stream.read_exact(&mut hdr).await?;
    if hdr[0] != 0x05 || hdr[1] != 0x00 {
        anyhow::bail!("SOCKS5 CONNECT 请求被拒绝 (reply=0x{:02x})", hdr[1]);
    }
    let skip_addr = match hdr[3] {
        0x01 => 4usize,
        0x04 => 16usize,
        0x03 => {
            let mut len_b = [0u8; 1];
            stream.read_exact(&mut len_b).await?;
            len_b[0] as usize
        }
        _ => anyhow::bail!("SOCKS5 返回未知地址类型"),
    };
    let mut tail = vec![0u8; skip_addr + 2];
    stream.read_exact(&mut tail).await?;
    Ok(())
}

async fn http_connect_handshake(
    stream: &mut TcpStream,
    target_host: &str,
    target_port: u16,
    px: &ProxyTunnelConfig,
) -> anyhow::Result<()> {
    let mut req = format!(
        "CONNECT {target_host}:{target_port} HTTP/1.1\r\nHost: {target_host}:{target_port}\r\n"
    );
    if let Some(ref user) = px.username {
        let cred = format!("{user}:{}", px.password.as_deref().unwrap_or(""));
        let b64 = base64::engine::general_purpose::STANDARD.encode(cred.as_bytes());
        req.push_str(&format!("Proxy-Authorization: Basic {b64}\r\n"));
    }
    req.push_str("\r\n");
    stream.write_all(req.as_bytes()).await?;
    stream.flush().await?;

    let mut resp = Vec::with_capacity(512);
    let mut byte = [0u8; 1];
    while resp.len() < 8192 {
        stream.read_exact(&mut byte).await?;
        resp.push(byte[0]);
        if resp.ends_with(b"\r\n\r\n") {
            break;
        }
    }
    let header_text = String::from_utf8_lossy(&resp);
    let first_line = header_text.lines().next().unwrap_or("");
    let status_ok = first_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .is_some_and(|code| (200..300).contains(&code));
    if !status_ok {
        anyhow::bail!("HTTP CONNECT 代理隧道建立失败: {first_line}");
    }
    Ok(())
}

async fn authenticate_ssh_session(
    session: &mut client::Handle<PacerSshHandler>,
    user: &str,
    auth: &SshAuthMethod,
) -> anyhow::Result<()> {
    let authed = match auth {
        SshAuthMethod::Password(pwd) => session.authenticate_password(user, pwd.as_str()).await?,
        SshAuthMethod::PrivateKeyFile { path, passphrase } => {
            let key_pair = load_secret_key(path, passphrase.as_deref().map(String::as_str))
                .map_err(|e| anyhow::anyhow!("加载 SSH 私钥文件失败: {e}"))?;
            let hash_alg = session.best_supported_rsa_hash().await?.flatten();
            session
                .authenticate_publickey(
                    user,
                    PrivateKeyWithHashAlg::new(Arc::new(key_pair), hash_alg),
                )
                .await?
        }
        SshAuthMethod::PrivateKeyPem { pem, passphrase } => {
            let key_pair = decode_secret_key(pem.as_str(), passphrase.as_deref().map(String::as_str))
                .map_err(|e| anyhow::anyhow!("解析内存 SSH 私钥失败: {e}"))?;
            let hash_alg = session.best_supported_rsa_hash().await?.flatten();
            session
                .authenticate_publickey(
                    user,
                    PrivateKeyWithHashAlg::new(Arc::new(key_pair), hash_alg),
                )
                .await?
        }
    };
    if !authed.success() {
        anyhow::bail!("SSH 身份认证被目标跳板机拒绝（用户: {user}）");
    }
    Ok(())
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

    /// Starts an in-process SSH session (optionally traversing multi-hop `ProxyJump` hosts and/or
    /// a SOCKS5/HTTP CONNECT proxy) and binds `127.0.0.1:0` so database drivers only ever see
    /// the local loopback socket and never access SSH private keys or passphrases.
    pub async fn start(cfg: SshForwardConfig) -> anyhow::Result<Self> {
        Self::start_on_local_port(cfg, 0).await
    }

    /// Starts an in-process SSH local port-forwarding tunnel bound strictly to
    /// `127.0.0.1:<preferred_local_port>` (`0` selects an OS ephemeral loopback port).
    pub async fn start_on_local_port(
        cfg: SshForwardConfig,
        preferred_local_port: u16,
    ) -> anyhow::Result<Self> {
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
        let keepalive = cfg.keepalive_secs.unwrap_or(30).clamp(5, 300);

        let client_cfg = Arc::new(client::Config {
            inactivity_timeout: Some(Duration::from_secs(keepalive.saturating_mul(10).max(300))),
            keepalive_interval: Some(Duration::from_secs(keepalive)),
            keepalive_max: 3,
            ..Default::default()
        });

        let mut hop_sessions: Vec<client::Handle<PacerSshHandler>> = Vec::new();

        // Traverse any configured intermediate ProxyJump hops first
        for hop in &cfg.jump_hosts {
            let hop_host = hop.ssh_host.trim().to_string();
            let hop_user = hop.username.trim().to_string();
            let hop_port = if hop.ssh_port == 0 { 22 } else { hop.ssh_port };
            if hop_host.is_empty() || hop_user.is_empty() {
                anyhow::bail!("多跳 SSH ProxyJump 中间节点主机名与用户名不能为空");
            }
            let hop_handler = PacerSshHandler {
                host: hop_host.clone(),
                port: hop_port,
                expected_fingerprint: hop.expected_host_fingerprint.clone(),
                strict_host_key_checking: hop.strict_host_key_checking,
            };
            let mut next_sess = if let Some(prev) = hop_sessions.last() {
                let channel = prev
                    .channel_open_direct_tcpip(
                        hop_host.clone(),
                        u32::from(hop_port),
                        "127.0.0.1",
                        0,
                    )
                    .await
                    .map_err(|e| anyhow::anyhow!("多跳 SSH 打开中转隧道至 {hop_host}:{hop_port} 失败: {e}"))?;
                tokio::time::timeout(
                    Duration::from_secs(12),
                    client::connect_stream(Arc::clone(&client_cfg), channel.into_stream(), hop_handler),
                )
                .await
                .map_err(|_| anyhow::anyhow!("多跳 SSH 握手超时 ({hop_host}:{hop_port})"))??
            } else {
                let tcp = dial_tcp_with_proxy(&hop_host, hop_port, cfg.proxy.as_ref()).await?;
                tokio::time::timeout(
                    Duration::from_secs(12),
                    client::connect_stream(Arc::clone(&client_cfg), tcp, hop_handler),
                )
                .await
                .map_err(|_| anyhow::anyhow!("跳板机 SSH 握手超时 ({hop_host}:{hop_port})"))??
            };
            authenticate_ssh_session(&mut next_sess, &hop_user, &hop.auth).await?;
            hop_sessions.push(next_sess);
        }

        let final_handler = PacerSshHandler {
            host: host.clone(),
            port: ssh_port,
            expected_fingerprint: cfg.expected_host_fingerprint.clone(),
            strict_host_key_checking: cfg.strict_host_key_checking,
        };

        let mut session = if let Some(prev) = hop_sessions.last() {
            let channel = prev
                .channel_open_direct_tcpip(host.clone(), u32::from(ssh_port), "127.0.0.1", 0)
                .await
                .map_err(|e| anyhow::anyhow!("多跳 SSH 转发至最终跳板机 {host}:{ssh_port} 失败: {e}"))?;
            tokio::time::timeout(
                Duration::from_secs(12),
                client::connect_stream(Arc::clone(&client_cfg), channel.into_stream(), final_handler),
            )
            .await
            .map_err(|_| anyhow::anyhow!("最终跳板机 SSH 握手超时 ({host}:{ssh_port})"))??
        } else {
            let tcp = dial_tcp_with_proxy(&host, ssh_port, cfg.proxy.as_ref()).await?;
            tokio::time::timeout(
                Duration::from_secs(10),
                client::connect_stream(Arc::clone(&client_cfg), tcp, final_handler),
            )
            .await
            .map_err(|_| anyhow::anyhow!("SSH 隧道握手超时 ({host}:{ssh_port})"))??
        };

        authenticate_ssh_session(&mut session, &user, &cfg.auth).await?;

        let bind_addr = format!("127.0.0.1:{preferred_local_port}");
        let listener = TcpListener::bind(&bind_addr).await?;
        let local_addr = listener.local_addr()?;
        let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
        let shared_session = Arc::new(Mutex::new(session));
        let remote_port = u32::from(cfg.remote_db_port);

        let task = tokio::spawn(async move {
            let mut forward_tasks: JoinSet<()> = JoinSet::new();

            loop {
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

            forward_tasks.abort_all();
            while forward_tasks.join_next().await.is_some() {}

            let guard = shared_session.lock().await;
            let _ = guard
                .disconnect(russh::Disconnect::ByApplication, "pacer tunnel closed", "")
                .await;
            drop(guard);

            for hop in hop_sessions.into_iter().rev() {
                let _ = hop
                    .disconnect(russh::Disconnect::ByApplication, "pacer jump closed", "")
                    .await;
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

        let def = TlsIsolationConfig::default();
        assert!(def.verify_server_cert);
        assert!(build_tls_client_config(&def).is_ok());

        let bad = TlsIsolationConfig {
            verify_server_cert: false,
            ..Default::default()
        };
        assert!(build_tls_client_config(&bad).is_err());

        let missing_ca = TlsIsolationConfig {
            ca_bundle_path: Some("/nonexistent/path/ca.pem".to_string()),
            ..Default::default()
        };
        assert!(build_tls_client_config(&missing_ca).is_err());

        let partial_mtls = TlsIsolationConfig {
            client_cert_path: Some("client.pem".to_string()),
            client_key_path: None,
            ..Default::default()
        };
        let err = build_tls_client_config(&partial_mtls).unwrap_err();
        assert!(err.to_string().contains("双向 TLS"));
    }

    #[test]
    fn test_parse_ssh_config_str_handles_proxyjump_and_wildcards() {
        let sample = r#"
# Global defaults
Host *
    User ops
    IdentityFile ~/.ssh/id_ed25519

Host bastion-hz
    HostName 10.20.30.40
    Port 2222
    User jumpadmin

Host prod-db-gw
    HostName=192.168.100.5 # inline comment
    Port 2200
    ProxyJump jumpadmin@bastion-hz:2222
"#;
        let entries = parse_ssh_config_str(sample);
        assert_eq!(entries.len(), 2);
        assert_eq!(entries[0].alias, "bastion-hz");
        assert_eq!(entries[0].host_name, "10.20.30.40");
        assert_eq!(entries[0].port, 2222);
        assert_eq!(entries[0].user.as_deref(), Some("jumpadmin"));
        assert_eq!(entries[0].identity_file.as_deref(), Some("~/.ssh/id_ed25519"));

        assert_eq!(entries[1].alias, "prod-db-gw");
        assert_eq!(entries[1].host_name, "192.168.100.5");
        assert_eq!(entries[1].port, 2200);
        assert_eq!(entries[1].user.as_deref(), Some("ops"));
        assert_eq!(
            entries[1].proxy_jump.as_deref(),
            Some("jumpadmin@bastion-hz:2222")
        );
    }

    #[test]
    fn test_parse_proxy_url_socks5_and_http() {
        let s5 = parse_proxy_url("socks5://alice:s3cr3t@127.0.0.1:1080").unwrap();
        assert_eq!(s5.kind, ProxyKind::Socks5);
        assert_eq!(s5.host, "127.0.0.1");
        assert_eq!(s5.port, 1080);
        assert_eq!(s5.username.as_deref(), Some("alice"));
        assert_eq!(s5.password.as_deref(), Some("s3cr3t"));

        let http = parse_proxy_url("http://proxy.corp.local:3128").unwrap();
        assert_eq!(http.kind, ProxyKind::HttpConnect);
        assert_eq!(http.port, 3128);

        assert!(parse_proxy_url("ftp://bad.local:21").is_err());
        assert!(parse_proxy_url("").is_err());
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
            jump_hosts: Vec::new(),
            proxy: None,
            keepalive_secs: Some(30),
            use_ssh_agent: false,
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
            jump_hosts: Vec::new(),
            proxy: None,
            keepalive_secs: None,
            use_ssh_agent: false,
        };
        assert!(InProcessSshTunnel::start(zero_remote_port).await.is_err());
    }
}
