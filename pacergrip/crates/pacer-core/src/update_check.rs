use std::cmp::Ordering;
use std::net::{IpAddr, Ipv4Addr, UdpSocket};
use std::path::Path;
use url::{Host, Url};

pub const DEFAULT_UPDATE_SERVER_URL: &str = "https://fwpt.cn/pacer/api";
pub const GITHUB_RELEASES_API_URL: &str =
    "https://api.github.com/repos/wmsir/Pacer/releases?per_page=10";
pub const GITHUB_RELEASES_PAGE_URL: &str = "https://github.com/wmsir/Pacer/releases";

pub fn normalize_version_str(raw: &str) -> String {
    let mut s = raw.trim();
    let lower = s.to_ascii_lowercase();
    if lower.starts_with("pacer-v") {
        s = &s["pacer-v".len()..];
    } else if lower.starts_with('v') {
        s = &s[1..];
    }
    if let Some((head, _)) = s.split_once(['-', '+']) {
        s = head;
    }
    let s = s.trim();
    if s.is_empty() {
        return String::new();
    }
    let parts: Vec<&str> = s.split('.').collect();
    if parts.len() > 3 || parts.iter().any(|p| p.is_empty() || !p.chars().all(|c| c.is_ascii_digit())) {
        return String::new();
    }
    s.to_string()
}

fn parse_semver_parts(raw: &str) -> [u64; 3] {
    let norm = normalize_version_str(raw);
    if norm.is_empty() {
        return [0, 0, 0];
    }
    let mut out = [0u64; 3];
    for (idx, seg) in norm.split('.').take(3).enumerate() {
        out[idx] = seg.parse::<u64>().unwrap_or(0);
    }
    out
}

pub fn compare_semver(current: &str, latest: &str) -> Ordering {
    let a = parse_semver_parts(current);
    let b = parse_semver_parts(latest);
    a.cmp(&b)
}

pub fn is_update_available(current: &str, latest: &str) -> bool {
    let norm_curr = normalize_version_str(current);
    let norm_latest = normalize_version_str(latest);
    if norm_curr.is_empty() || norm_latest.is_empty() {
        return false;
    }
    compare_semver(&norm_curr, &norm_latest) == Ordering::Less
}

fn is_rfc1918_ipv4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    octets[0] == 10
        || (octets[0] == 172 && (16..=31).contains(&octets[1]))
        || (octets[0] == 192 && octets[1] == 168)
}

fn is_local_or_lan_host(parsed: &Url) -> bool {
    match parsed.host() {
        Some(Host::Domain(domain)) => domain.eq_ignore_ascii_case("localhost"),
        Some(Host::Ipv4(ip)) => ip.is_loopback() || is_rfc1918_ipv4(ip),
        Some(Host::Ipv6(ip)) => ip.is_loopback(),
        None => false,
    }
}

/// Validates and normalizes the telemetry & version check server URL.
/// Enforces HTTPS on public hosts and allows plaintext HTTP strictly on loopback or RFC1918 LAN.
pub fn normalize_update_server_url(raw: Option<&str>) -> Result<String, String> {
    let candidate = raw
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            std::env::var("PACER_UPDATE_SERVER_URL")
                .ok()
                .map(|v| v.trim().to_string())
                .filter(|v| !v.is_empty())
        })
        .unwrap_or_else(|| DEFAULT_UPDATE_SERVER_URL.to_string());

    if candidate.chars().any(|c| c.is_control() || c.is_whitespace()) || candidate.contains('\\') {
        return Err("更新服务器地址包含非法空白、反斜杠或控制字符".to_string());
    }

    let parsed = Url::parse(&candidate)
        .map_err(|e| format!("更新服务器地址格式无效: {e}"))?;

    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("更新服务器地址不允许内嵌账号或密码凭据".to_string());
    }

    match parsed.host() {
        Some(Host::Ipv4(ip)) if ip.is_unspecified() || ip.is_link_local() => {
            return Err("禁止使用通配地址 (0.0.0.0) 或链路本地地址 (169.254.*)".to_string());
        }
        Some(Host::Ipv6(ip)) if ip.is_unspecified() => {
            return Err("禁止使用未指定 IPv6 地址 (::)".to_string());
        }
        Some(Host::Domain(d)) if d.eq_ignore_ascii_case("0.0.0.0") => {
            return Err("禁止使用通配地址 0.0.0.0".to_string());
        }
        None => return Err("更新服务器地址缺少主机名".to_string()),
        _ => {}
    }

    match parsed.scheme() {
        "https" => {}
        "http" => {
            if !is_local_or_lan_host(&parsed) {
                return Err("公网更新服务器地址必须使用 HTTPS 加密协议".to_string());
            }
        }
        _ => return Err("更新服务器地址仅支持 HTTPS 或局域网 HTTP 协议".to_string()),
    }

    Ok(parsed.as_str().trim_end_matches('/').to_string())
}

/// Validates external download/release URLs before delegating to the OS browser launcher.
pub fn validate_external_download_url(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty()
        || trimmed.chars().any(|c| c.is_control() || c.is_whitespace())
        || trimmed.contains(['\'', '"', '`', '$', '&', '|', ';', '<', '>', '\\'])
    {
        return Err("下载地址包含非法或危险字符，已拒绝打开".to_string());
    }

    let parsed = Url::parse(trimmed).map_err(|e| format!("下载地址格式无效: {e}"))?;
    if parsed.scheme() != "https" {
        return Err("仅允许通过 HTTPS 加密链接打开官方发布页面".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("下载地址不允许携带内嵌凭据".to_string());
    }

    let host = parsed
        .host_str()
        .unwrap_or_default()
        .to_ascii_lowercase();
    let path = parsed.path();
    let allowed = if host == "github.com" {
        path == "/wmsir/Pacer" || path.starts_with("/wmsir/Pacer/")
    } else {
        host == "fwpt.cn" || host.ends_with(".fwpt.cn")
    };

    if !allowed {
        return Err(format!("不在受信任官方发布域名白名单中: {host}"));
    }

    Ok(parsed.to_string())
}

/// Discovers the outbound-routing local LAN IPv4 without transmitting any network packet.
pub fn detect_local_ipv4() -> Option<String> {
    for target in ["223.5.5.5:80", "8.8.8.8:80"] {
        if let Ok(socket) = UdpSocket::bind("0.0.0.0:0") {
            if socket.connect(target).is_ok() {
                if let Ok(addr) = socket.local_addr() {
                    if let IpAddr::V4(v4) = addr.ip() {
                        if !v4.is_loopback() && !v4.is_unspecified() && !v4.is_link_local() {
                            return Some(v4.to_string());
                        }
                    }
                }
            }
        }
    }
    None
}

/// Loads or generates a persistent random UUID v4 identifier for this Pacer installation.
pub fn load_or_create_install_id(workspace_dir: &Path) -> String {
    let id_path = workspace_dir.join("client_id.txt");
    if let Ok(existing) = std::fs::read_to_string(&id_path) {
        let trimmed = existing.trim();
        if trimmed.len() >= 16
            && trimmed.len() <= 64
            && trimmed
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-')
        {
            return trimmed.to_string();
        }
    }
    let fresh = uuid::Uuid::new_v4().to_string();
    let _ = std::fs::create_dir_all(workspace_dir);
    let _ = std::fs::write(&id_path, format!("{fresh}\n"));
    fresh
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cmp::Ordering;

    #[test]
    fn test_semver_comparison_and_update_available() {
        assert_eq!(compare_semver("0.10.5", "0.10.6"), Ordering::Less);
        assert_eq!(compare_semver("0.10.9", "0.10.10"), Ordering::Less);
        assert_eq!(compare_semver("pacer-v0.10.6", "0.10.6"), Ordering::Equal);
        assert_eq!(compare_semver("v0.10.6-rc1", "0.10.6"), Ordering::Equal);
        assert_eq!(compare_semver("0.11.0", "0.10.99"), Ordering::Greater);
        assert!(is_update_available("0.10.5", "pacer-v0.10.6"));
        assert!(!is_update_available("0.10.6", "pacer-v0.10.6"));
        assert!(!is_update_available("0.10.7", "pacer-v0.10.6"));
    }

    #[test]
    fn test_normalize_update_server_url_security_policy() {
        assert_eq!(
            normalize_update_server_url(Some("https://fwpt.cn/pacer/api/")).unwrap(),
            "https://fwpt.cn/pacer/api"
        );
        assert_eq!(
            normalize_update_server_url(Some("http://127.0.0.1:8088/api/")).unwrap(),
            "http://127.0.0.1:8088/api"
        );
        assert_eq!(
            normalize_update_server_url(Some("http://192.168.1.25:8088/api")).unwrap(),
            "http://192.168.1.25:8088/api"
        );
        assert!(normalize_update_server_url(Some("http://fwpt.cn/pacer/api")).is_err());
        assert!(normalize_update_server_url(Some("http://169.254.169.254/latest")).is_err());
        assert!(normalize_update_server_url(Some("https://0.0.0.0:8080/api")).is_err());
        assert!(normalize_update_server_url(Some("https://user:pass@fwpt.cn/api")).is_err());
        assert!(normalize_update_server_url(Some("javascript:alert(1)")).is_err());
    }

    #[test]
    fn test_validate_external_download_url_allowlist() {
        assert!(validate_external_download_url(
            "https://github.com/wmsir/Pacer/releases/tag/pacer-v0.10.6"
        )
        .is_ok());
        assert!(validate_external_download_url("https://fwpt.cn/pacer/download").is_ok());
        assert!(validate_external_download_url("https://dl.fwpt.cn/pacer.exe").is_ok());
        assert!(validate_external_download_url("http://github.com/wmsir/Pacer").is_err());
        assert!(validate_external_download_url("https://github.com/evil/repo").is_err());
        assert!(validate_external_download_url("https://github.com/wmsir/Pacer & calc").is_err());
    }

    #[test]
    fn test_load_or_create_install_id_persists() {
        let dir = std::env::temp_dir().join(format!("pacer_id_test_{}", uuid::Uuid::new_v4()));
        let first = load_or_create_install_id(&dir);
        let second = load_or_create_install_id(&dir);
        assert_eq!(first, second);
        assert!(first.len() >= 32);
        let _ = std::fs::remove_dir_all(&dir);
    }
}
