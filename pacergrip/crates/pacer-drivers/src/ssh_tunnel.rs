use std::collections::HashSet;
use std::net::TcpListener;
use std::path::{Path, PathBuf};
#[cfg_attr(target_env = "ohos", allow(unused_imports))]
use std::process::{Child, Command, Stdio};
#[cfg_attr(target_env = "ohos", allow(unused_imports))]
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
#[cfg_attr(target_env = "ohos", allow(unused_imports))]
use std::time::{Duration, Instant};

#[cfg_attr(target_env = "ohos", allow(unused_imports))]
use tokio::net::TcpStream;

use pacer_core::{CoreError, CoreResult, SshConfigHostEntryDto, SshJumpHop, SshTunnelConfig};

#[cfg_attr(target_env = "ohos", allow(dead_code))]
static ASKPASS_SEQ: AtomicU64 = AtomicU64::new(1);

/// Active SSH local port-forwarding tunnel (`ssh -N -L 127.0.0.1:<local>:<remote_host>:<remote_port>`).
/// Automatically terminates the subprocess and cleans up temporary askpass helper files on drop.
pub struct SshTunnelHandle {
    child: Mutex<Option<Child>>,
    local_port: u16,
    askpass_path: Option<PathBuf>,
}

impl SshTunnelHandle {
    pub fn local_port(&self) -> u16 {
        self.local_port
    }
}

impl Drop for SshTunnelHandle {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.child.lock() {
            if let Some(mut proc) = guard.take() {
                let _ = proc.kill();
                let _ = proc.wait();
            }
        }
        if let Some(ref p) = self.askpass_path {
            let _ = std::fs::remove_file(p);
        }
    }
}

/// Allocates an ephemeral loopback port unless the user specified an explicit positive port.
pub fn allocate_local_port(requested: Option<u16>) -> CoreResult<u16> {
    if let Some(port) = requested.filter(|&p| p > 0) {
        return Ok(port);
    }
    let listener = TcpListener::bind("127.0.0.1:0").map_err(|e| {
        CoreError::Transport(format!("Failed to bind local port for SSH tunnel: {e}"))
    })?;
    let port = listener
        .local_addr()
        .map_err(|e| CoreError::Transport(format!("Failed reading local tunnel port: {e}")))?
        .port();
    drop(listener);
    Ok(port)
}

/// Expands leading `~/` to the current user's home directory.
pub fn expand_tilde(raw: &str) -> String {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed.strip_prefix("~/").or_else(|| trimmed.strip_prefix("~\\")) {
        if let Ok(home) = std::env::var("USERPROFILE").or_else(|_| std::env::var("HOME")) {
            return Path::new(&home).join(rest).to_string_lossy().into_owned();
        }
    }
    trimmed.to_string()
}

/// Probes whether a local SSH agent socket (`SSH_AUTH_SOCK` or Windows OpenSSH pipe) is active.
pub fn detect_ssh_agent_available() -> bool {
    #[cfg(target_env = "ohos")]
    {
        false
    }
    #[cfg(not(target_env = "ohos"))]
    {
        if let Ok(sock) = std::env::var("SSH_AUTH_SOCK") {
            let trimmed = sock.trim();
            if !trimmed.is_empty() && Path::new(trimmed).exists() {
                return true;
            }
        }
        #[cfg(target_os = "windows")]
        {
            if Path::new(r"\\.\pipe\openssh-ssh-agent").exists() {
                return true;
            }
        }
        false
    }
}

/// Parses OpenSSH `~/.ssh/config` contents into `SshConfigHostEntryDto` entries.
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
    let mut in_wildcard = false;

    let flush = |patterns: &mut Vec<String>,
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
        let mut in_q = false;
        let mut end = raw_line.len();
        for (idx, ch) in raw_line.char_indices() {
            if ch == '"' {
                in_q = !in_q;
            } else if ch == '#' && !in_q {
                end = idx;
                break;
            }
        }
        let line = raw_line[..end].trim();
        if line.is_empty() {
            continue;
        }
        let split_pos = line
            .bytes()
            .position(|b| b == b'=' || b.is_ascii_whitespace());
        let Some(pos) = split_pos else {
            continue;
        };
        let key = line[..pos].trim().to_ascii_lowercase();
        let val = line[pos + 1..]
            .trim_start_matches([' ', '\t', '='])
            .trim()
            .trim_matches('"')
            .trim_matches('\'')
            .trim();
        if val.is_empty() {
            continue;
        }
        match key.as_str() {
            "host" => {
                flush(
                    &mut cur_patterns,
                    &mut cur_props,
                    in_wildcard,
                    &mut global_defaults,
                    &mut blocks,
                );
                let toks: Vec<String> = val.split_whitespace().map(ToString::to_string).collect();
                if toks.len() == 1 && toks[0] == "*" {
                    in_wildcard = true;
                } else {
                    in_wildcard = false;
                    cur_patterns = toks
                        .into_iter()
                        .filter(|t| !t.contains('*') && !t.contains('?') && !t.starts_with('!'))
                        .collect();
                }
            }
            "match" => {
                flush(
                    &mut cur_patterns,
                    &mut cur_props,
                    in_wildcard,
                    &mut global_defaults,
                    &mut blocks,
                );
                in_wildcard = false;
            }
            "hostname" if cur_props.host_name.is_none() => {
                cur_props.host_name = Some(val.to_string());
            }
            "port" if cur_props.port.is_none() => {
                if let Ok(p) = val.parse::<u16>() {
                    if p > 0 {
                        cur_props.port = Some(p);
                    }
                }
            }
            "user" if cur_props.user.is_none() => {
                cur_props.user = Some(val.to_string());
            }
            "identityfile" if cur_props.identity_file.is_none() => {
                cur_props.identity_file = Some(val.to_string());
            }
            "proxyjump" if cur_props.proxy_jump.is_none() && !val.eq_ignore_ascii_case("none") => {
                cur_props.proxy_jump = Some(val.to_string());
            }
            _ => {}
        }
    }

    flush(
        &mut cur_patterns,
        &mut cur_props,
        in_wildcard,
        &mut global_defaults,
        &mut blocks,
    );

    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for (aliases, props) in blocks {
        for alias in aliases {
            if !seen.insert(alias.clone()) {
                continue;
            }
            let host_name = props.host_name.clone().unwrap_or_else(|| alias.clone());
            out.push(SshConfigHostEntryDto {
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
    out
}

/// Reads and parses local `~/.ssh/config`. Returns an empty vector if unavailable.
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
        let path = PathBuf::from(home).join(".ssh").join("config");
        let Ok(content) = std::fs::read_to_string(path) else {
            return Vec::new();
        };
        parse_ssh_config_str(&content)
    }
}

fn validate_ssh_token(value: &str, label: &str) -> CoreResult<()> {
    if value.is_empty() {
        return Err(CoreError::InvalidConfig(format!("{label}不能为空")));
    }
    if value.starts_with('-') {
        return Err(CoreError::InvalidConfig(format!(
            "{label} 不能以 '-' 开头"
        )));
    }
    if value.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(CoreError::InvalidConfig(format!(
            "{label} 包含非法空白或控制字符"
        )));
    }
    Ok(())
}

/// Formats and strictly validates multi-hop `ProxyJump` (`-J`) specification string.
pub fn format_proxy_jump_chain(hops: &[SshJumpHop]) -> CoreResult<Option<String>> {
    if hops.is_empty() {
        return Ok(None);
    }
    let mut parts = Vec::with_capacity(hops.len());
    for hop in hops {
        let host = hop.host.trim();
        validate_ssh_token(host, "ProxyJump 主机")?;
        if host.contains(',') || host.contains('@') {
            return Err(CoreError::InvalidConfig(
                "ProxyJump 主机名包含非法分隔符".to_string(),
            ));
        }
        let port = if hop.port == 0 { 22 } else { hop.port };
        let user = hop.username.trim();
        if !user.is_empty() {
            validate_ssh_token(user, "ProxyJump 用户名")?;
            if user.contains(',') || user.contains('@') {
                return Err(CoreError::InvalidConfig(
                    "ProxyJump 用户名包含非法分隔符".to_string(),
                ));
            }
            parts.push(format!("{user}@{host}:{port}"));
        } else {
            parts.push(format!("{host}:{port}"));
        }
    }
    Ok(Some(parts.join(",")))
}

/// Validates an optional SOCKS5/HTTP proxy URL string for safe tunnel configuration.
pub fn validate_proxy_url(raw: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(CoreError::InvalidConfig("代理 URL 不能为空".to_string()));
    }
    if trimmed.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err(CoreError::InvalidConfig(
            "代理 URL 包含非法空白或控制字符".to_string(),
        ));
    }
    let low = trimmed.to_ascii_lowercase();
    if !(low.starts_with("socks5://")
        || low.starts_with("socks5h://")
        || low.starts_with("http://")
        || low.starts_with("https://"))
    {
        return Err(CoreError::InvalidConfig(
            "代理 URL 仅支持 socks5://、socks5h://、http:// 或 https:// 协议".to_string(),
        ));
    }
    Ok(trimmed.to_string())
}

/// Builds clean OpenSSH CLI arguments for local port forwarding with multi-hop ProxyJump,
/// SSH agent toggle, and configurable keepalive heartbeats.
pub fn build_ssh_args(
    ssh: &SshTunnelConfig,
    local_port: u16,
    remote_host: &str,
    remote_port: u16,
) -> CoreResult<Vec<String>> {
    let host = ssh.host.trim();
    let user = ssh.username.trim();
    if host.is_empty() || user.is_empty() {
        return Err(CoreError::InvalidConfig(
            "SSH 隧道需要填写 SSH 主机和用户名".to_string(),
        ));
    }
    validate_ssh_token(host, "SSH 主机")?;
    validate_ssh_token(user, "SSH 用户名")?;
    let target_host = remote_host.trim();
    if target_host.is_empty() || remote_port == 0 {
        return Err(CoreError::InvalidConfig(
            "SSH 隧道目标数据库主机或端口无效".to_string(),
        ));
    }
    validate_ssh_token(target_host, "目标数据库主机")?;

    let ssh_port = if ssh.port == 0 { 22 } else { ssh.port };
    let auth_norm = ssh.auth_type.trim().to_ascii_uppercase();
    let has_secret = ssh
        .password
        .as_deref()
        .is_some_and(|s| !s.is_empty())
        || ssh
            .passphrase
            .as_deref()
            .is_some_and(|s| !s.is_empty());

    let keepalive_secs = ssh.keepalive_secs.unwrap_or(30).clamp(5, 300);

    let mut args = vec![
        "-N".to_string(),
        "-T".to_string(),
        "-o".to_string(),
        "ExitOnForwardFailure=yes".to_string(),
        "-o".to_string(),
        "StrictHostKeyChecking=yes".to_string(),
        "-o".to_string(),
        format!("ServerAliveInterval={keepalive_secs}"),
        "-o".to_string(),
        "ServerAliveCountMax=3".to_string(),
        "-o".to_string(),
        "ConnectTimeout=8".to_string(),
    ];

    if let Some(proxy_raw) = ssh
        .proxy_url
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let _validated = validate_proxy_url(proxy_raw)?;
    }

    if let Some(jump_chain) = format_proxy_jump_chain(&ssh.ssh_jump_hosts)? {
        args.push("-J".to_string());
        args.push(jump_chain);
    }

    if !has_secret && auth_norm != "PASSWORD" {
        args.push("-o".to_string());
        args.push("BatchMode=yes".to_string());
    }

    if ssh.use_ssh_agent || auth_norm == "AGENT" {
        args.push("-o".to_string());
        args.push("IdentitiesOnly=no".to_string());
    }

    args.push("-p".to_string());
    args.push(ssh_port.to_string());
    args.push("-L".to_string());
    args.push(format!(
        "127.0.0.1:{local_port}:{target_host}:{remote_port}"
    ));

    if matches!(auth_norm.as_str(), "KEY_PAIR" | "KEY" | "PUBLIC_KEY") {
        if let Some(key_path) = ssh.key_file.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            if key_path.starts_with('-') || key_path.chars().any(char::is_control) {
                return Err(CoreError::InvalidConfig(
                    "SSH 私钥路径不能以 '-' 开头或包含控制字符".to_string(),
                ));
            }
            args.push("-i".to_string());
            args.push(expand_tilde(key_path));
        }
    }

    args.push("--".to_string());
    args.push(format!("{user}@{host}"));
    Ok(args)
}

#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn resolve_ssh_executable() -> PathBuf {
    #[cfg(target_os = "windows")]
    {
        let sys_ssh = PathBuf::from(r"C:\Windows\System32\OpenSSH\ssh.exe");
        if sys_ssh.is_file() {
            return sys_ssh;
        }
    }
    PathBuf::from("ssh")
}

#[cfg(target_os = "windows")]
fn configure_subprocess_platform(cmd: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn configure_subprocess_platform(_cmd: &mut Command) {}

#[cfg_attr(target_env = "ohos", allow(dead_code))]
fn create_askpass_script(env_var: &str) -> CoreResult<PathBuf> {
    let seq = ASKPASS_SEQ.fetch_add(1, Ordering::Relaxed);
    let rand_id = uuid::Uuid::new_v4();
    #[cfg(target_os = "windows")]
    let path = {
        let p = std::env::temp_dir().join(format!("pacer_askpass_{seq}_{rand_id}.cmd"));
        let body = format!(
            "@echo off\r\n\"%SystemRoot%\\System32\\WindowsPowerShell\\v1.0\\powershell.exe\" -NoProfile -NonInteractive -Command \"[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; [Console]::Out.WriteLine([Environment]::GetEnvironmentVariable('{env_var}'))\"\r\n"
        );
        std::fs::write(&p, body.as_bytes()).map_err(|e| {
            CoreError::Transport(format!("Failed writing temporary SSH askpass helper: {e}"))
        })?;
        p
    };
    #[cfg(not(target_os = "windows"))]
    let path = {
        use std::io::Write as _;
        let p = std::env::temp_dir().join(format!("pacer_askpass_{seq}_{rand_id}.sh"));
        let body = format!("#!/bin/sh\nprintf '%s\\n' \"${env_var}\"\n");
        let mut open_opts = std::fs::OpenOptions::new();
        open_opts.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            open_opts.mode(0o700);
        }
        let mut f = open_opts.open(&p).map_err(|e| {
            CoreError::Transport(format!("Failed creating temporary SSH askpass helper: {e}"))
        })?;
        f.write_all(body.as_bytes()).map_err(|e| {
            let _ = std::fs::remove_file(&p);
            CoreError::Transport(format!("Failed writing temporary SSH askpass helper: {e}"))
        })?;
        p
    };
    Ok(path)
}

/// Opens a live OpenSSH local port-forwarding tunnel and waits until the local forwarded socket accepts connections.
pub async fn open_ssh_tunnel(
    ssh: &SshTunnelConfig,
    remote_host: &str,
    remote_port: u16,
) -> CoreResult<SshTunnelHandle> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (ssh, remote_host, remote_port);
        return Err(CoreError::InvalidConfig(
            "HarmonyOS 沙箱应用环境不支持调用系统 ssh 子进程建立跳板机隧道，请使用直连地址或通过网络侧安全网关连接。".to_string(),
        ));
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let local_port = allocate_local_port(ssh.local_port)?;
        let args = build_ssh_args(ssh, local_port, remote_host, remote_port)?;
        let ssh_bin = resolve_ssh_executable();

        let auth_norm = ssh.auth_type.trim().to_ascii_uppercase();
        let secret = if matches!(auth_norm.as_str(), "KEY_PAIR" | "KEY" | "PUBLIC_KEY") {
            ssh.passphrase.as_deref().filter(|s| !s.is_empty())
        } else {
            ssh.password
                .as_deref()
                .filter(|s| !s.is_empty())
                .or_else(|| ssh.passphrase.as_deref().filter(|s| !s.is_empty()))
        };

        let mut cmd = Command::new(&ssh_bin);
        cmd.args(&args)
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::piped());
        configure_subprocess_platform(&mut cmd);

        let mut askpass_path: Option<PathBuf> = None;
        if let Some(secret_val) = secret {
            const ENV_KEY: &str = "PACER_SSH_SECRET";
            let script = create_askpass_script(ENV_KEY)?;
            cmd.env(ENV_KEY, secret_val)
                .env("SSH_ASKPASS", &script)
                .env("SSH_ASKPASS_REQUIRE", "force")
                .env("DISPLAY", ":0");
            askpass_path = Some(script);
        }

        let child = cmd.spawn().map_err(|e| {
            if let Some(ref p) = askpass_path {
                let _ = std::fs::remove_file(p);
            }
            CoreError::Transport(format!(
                "启动 SSH 隧道进程失败 ({}): {e}。请确认系统已安装 OpenSSH 客户端 (`ssh`)。",
                ssh_bin.display()
            ))
        })?;

        let mut handle = SshTunnelHandle {
            child: Mutex::new(Some(child)),
            local_port,
            askpass_path,
        };

        let deadline = Instant::now() + Duration::from_secs(9);
        loop {
            if TcpStream::connect(("127.0.0.1", local_port)).await.is_ok() {
                if let Some(p) = handle.askpass_path.take() {
                    let _ = std::fs::remove_file(p);
                }
                if let Ok(mut guard) = handle.child.lock() {
                    if let Some(ref mut proc) = *guard {
                        if let Some(mut stderr) = proc.stderr.take() {
                            let _ = std::thread::Builder::new()
                                .name("pacer-ssh-stderr".to_string())
                                .spawn(move || {
                                    use std::io::Read;
                                    let mut buf = [0u8; 4096];
                                    while let Ok(n) = stderr.read(&mut buf) {
                                        if n == 0 {
                                            break;
                                        }
                                    }
                                });
                        }
                    }
                }
                return Ok(handle);
            }

            if let Ok(mut guard) = handle.child.lock() {
                if let Some(ref mut proc) = *guard {
                    if let Ok(Some(status)) = proc.try_wait() {
                        let mut err_buf = String::new();
                        if let Some(mut stderr) = proc.stderr.take() {
                            use std::io::Read;
                            let _ = stderr.read_to_string(&mut err_buf);
                        }
                        let detail = err_buf.trim();
                        let host_key_hint = if detail
                            .to_ascii_lowercase()
                            .contains("host key verification failed")
                        {
                            "（StrictHostKeyChecking=yes：请先验证跳板机指纹并写入 ~/.ssh/known_hosts 后重试）"
                        } else {
                            ""
                        };
                        return Err(CoreError::Transport(format!(
                            "SSH 隧道连接失败 (exit {status}): {}{host_key_hint}",
                            if detail.is_empty() {
                                "请检查跳板机地址、端口、私钥权限或口令"
                            } else {
                                detail
                            }
                        )));
                    }
                }
            }

            if Instant::now() >= deadline {
                return Err(CoreError::Transport(format!(
                    "SSH 隧道建立超时 ({}@{} -> {remote_host}:{remote_port})",
                    ssh.username, ssh.host
                )));
            }

            tokio::time::sleep(Duration::from_millis(80)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn base_ssh_cfg() -> SshTunnelConfig {
        SshTunnelConfig {
            id: None,
            config_name: None,
            host: "bastion.prod.internal".to_string(),
            port: 2222,
            username: "deploy".to_string(),
            auth_type: "KEY_PAIR".to_string(),
            key_file: Some("/tmp/id_ed25519".to_string()),
            local_port: None,
            enabled: true,
            password: None,
            passphrase: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            keepalive_secs: None,
        }
    }

    #[test]
    fn test_build_ssh_args_key_and_password_modes() {
        let key_cfg = base_ssh_cfg();
        let args = build_ssh_args(&key_cfg, 45123, "10.0.1.5", 3306).unwrap();
        assert!(args.contains(&"-L".to_string()));
        assert!(args.contains(&"127.0.0.1:45123:10.0.1.5:3306".to_string()));
        assert!(args.contains(&"-i".to_string()));
        assert!(args.contains(&"/tmp/id_ed25519".to_string()));
        assert!(args.contains(&"StrictHostKeyChecking=yes".to_string()));
        assert!(!args.contains(&"StrictHostKeyChecking=accept-new".to_string()));
        assert!(args.contains(&"BatchMode=yes".to_string()));
        assert_eq!(args.last().map(String::as_str), Some("deploy@bastion.prod.internal"));

        let pwd_cfg = SshTunnelConfig {
            auth_type: "PASSWORD".to_string(),
            key_file: None,
            password: Some("s3cr3t".to_string()),
            ..key_cfg
        };
        let pwd_args = build_ssh_args(&pwd_cfg, 45124, "db.internal", 5432).unwrap();
        assert!(!pwd_args.contains(&"BatchMode=yes".to_string()));
        assert!(pwd_args.contains(&"127.0.0.1:45124:db.internal:5432".to_string()));
    }

    #[test]
    fn test_build_ssh_args_multihop_keepalive_agent_and_proxy() {
        let mut cfg = base_ssh_cfg();
        cfg.keepalive_secs = Some(15);
        cfg.use_ssh_agent = true;
        cfg.proxy_url = Some("socks5://127.0.0.1:1080".to_string());
        cfg.ssh_jump_hosts = vec![
            SshJumpHop {
                host: "edge1.corp.local".to_string(),
                port: 2201,
                username: "hop1".to_string(),
                ..Default::default()
            },
            SshJumpHop {
                host: "edge2.corp.local".to_string(),
                port: 22,
                username: "hop2".to_string(),
                ..Default::default()
            },
        ];

        let args = build_ssh_args(&cfg, 46000, "10.0.2.8", 5432).unwrap();
        assert!(args.contains(&"ServerAliveInterval=15".to_string()));
        assert!(args.contains(&"IdentitiesOnly=no".to_string()));
        let j_pos = args.iter().position(|a| a == "-J").expect("-J arg");
        assert_eq!(
            args[j_pos + 1],
            "hop1@edge1.corp.local:2201,hop2@edge2.corp.local:22"
        );

        // Reject injected jump hop
        cfg.ssh_jump_hosts[0].host = "-oProxyCommand=calc".to_string();
        assert!(build_ssh_args(&cfg, 46000, "10.0.2.8", 5432).is_err());

        // Reject invalid proxy protocol
        let mut bad_proxy = base_ssh_cfg();
        bad_proxy.proxy_url = Some("ftp://bad:21".to_string());
        assert!(build_ssh_args(&bad_proxy, 46000, "10.0.2.8", 5432).is_err());
    }

    #[test]
    fn test_parse_ssh_config_entries() {
        let cfg = "Host db-prod\n  HostName 10.9.8.7\n  Port 2202\n  User dba\n  ProxyJump jump1\n";
        let list = parse_ssh_config_str(cfg);
        assert_eq!(list.len(), 1);
        assert_eq!(list[0].alias, "db-prod");
        assert_eq!(list[0].host_name, "10.9.8.7");
        assert_eq!(list[0].port, 2202);
        assert_eq!(list[0].user.as_deref(), Some("dba"));
        assert_eq!(list[0].proxy_jump.as_deref(), Some("jump1"));
    }

    #[test]
    fn test_build_ssh_args_rejects_missing_host_or_port() {
        let bad = SshTunnelConfig {
            host: "".to_string(),
            port: 22,
            username: "ops".to_string(),
            auth_type: "AGENT".to_string(),
            key_file: None,
            ..base_ssh_cfg()
        };
        assert!(build_ssh_args(&bad, 15000, "127.0.0.1", 3306).is_err());

        let injected_user = SshTunnelConfig {
            host: "bastion.internal".to_string(),
            username: "-oProxyCommand=calc".to_string(),
            ..bad.clone()
        };
        assert!(build_ssh_args(&injected_user, 15000, "127.0.0.1", 3306).is_err());

        let injected_target = SshTunnelConfig {
            host: "bastion.internal".to_string(),
            username: "ops".to_string(),
            ..bad
        };
        assert!(build_ssh_args(&injected_target, 15000, "-oBadOpt", 3306).is_err());
        let ok_args = build_ssh_args(&injected_target, 15000, "10.0.0.1", 3306).unwrap();
        let len = ok_args.len();
        assert_eq!(ok_args[len - 2], "--");
        assert_eq!(ok_args[len - 1], "ops@bastion.internal");

        let free_port = allocate_local_port(None).unwrap();
        assert!(free_port > 0);
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn test_windows_askpass_preserves_bang_and_shell_metacharacters() {
        let env_key = "PACER_TEST_ASKPASS_SECRET";
        let secret = "P@ss!w0rd!%&|<>^\"'test!";
        let script_path = create_askpass_script(env_key).unwrap();
        let content = std::fs::read_to_string(&script_path).unwrap();
        assert!(!content.contains("EnableDelayedExpansion"));

        let out = Command::new("cmd")
            .args(["/c", &script_path.to_string_lossy()])
            .env(env_key, secret)
            .output()
            .unwrap();
        let _ = std::fs::remove_file(&script_path);
        assert!(out.status.success());
        let printed = String::from_utf8_lossy(&out.stdout);
        assert_eq!(printed.trim_end_matches(&['\r', '\n'][..]), secret);
    }
}
