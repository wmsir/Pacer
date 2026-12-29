use std::path::Path;
use std::time::Duration;

use pacer_core::update_check::{
    compare_semver, detect_local_ipv4, is_update_available, load_or_create_install_id,
    normalize_update_server_url, normalize_version_str, validate_external_download_url,
    DEFAULT_UPDATE_SERVER_URL, OFFICIAL_DOWNLOAD_PAGE_URL, OFFICIAL_MANIFEST_URL,
};
use reqwest::{redirect::Policy, Client};
use serde::{Deserialize, Serialize};
use url::Url;

const MAX_UPDATE_RESPONSE_BYTES: usize = 256 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateCheckResultDto {
    pub current_version: String,
    pub latest_version: String,
    pub min_version: String,
    pub has_update: bool,
    pub force_update: bool,
    pub download_url: String,
    pub release_notes: String,
    pub published_at: String,
    pub source: String,
    pub server_reported: bool,
    pub server_url: String,
    pub reported_ip: Option<String>,
    pub local_ip: Option<String>,
    pub install_id: String,
    pub checked_at: String,
    pub error: Option<String>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ClientCheckRequestPayload {
    app: String,
    version: String,
    os: String,
    arch: String,
    install_id: String,
    local_ip: Option<String>,
    locale: String,
    trigger: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ServerCheckEnvelope {
    code: Option<String>,
    message: Option<String>,
    data: Option<ServerCheckData>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ServerCheckData {
    latest_version: Option<String>,
    min_version: Option<String>,
    has_update: Option<bool>,
    force_update: Option<bool>,
    download_url: Option<String>,
    release_notes: Option<String>,
    published_at: Option<String>,
    client_ip: Option<String>,
    recorded: Option<bool>,
}

#[derive(Debug, Deserialize)]
struct OfficialManifestAsset {
    name: Option<String>,
    url: Option<String>,
    browser_download_url: Option<String>,
}

#[derive(Debug, Deserialize)]
struct OfficialManifestPayload {
    version: Option<String>,
    tag_name: Option<String>,
    download_url: Option<String>,
    notes: Option<String>,
    published_at: Option<String>,
    pub_date: Option<String>,
    #[serde(default)]
    assets: Vec<OfficialManifestAsset>,
}

fn is_running_portable_exe() -> bool {
    #[cfg(target_os = "windows")]
    {
        if let Ok(exe) = std::env::current_exe() {
            let name = exe
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or("")
                .to_ascii_lowercase();
            if name.contains("portable") {
                return true;
            }
            if let Some(dir) = exe.parent() {
                if dir.join("portable.flag").is_file() {
                    return true;
                }
            }
        }
    }
    false
}

fn pick_pacer_manifest_asset_url(assets: &[OfficialManifestAsset]) -> Option<String> {
    let os = current_platform_os();
    let arch = std::env::consts::ARCH;
    let portable = is_running_portable_exe();
    let mut best: Option<&OfficialManifestAsset> = None;
    for a in assets {
        let name = a.name.as_deref().unwrap_or("").to_ascii_lowercase();
        if name.is_empty() {
            continue;
        }
        let matched = match os {
            "windows" => {
                if portable {
                    name.contains("portable") && name.ends_with(".exe")
                } else {
                    name.contains("setup") && name.ends_with(".exe")
                }
            }
            "macos" => {
                if arch == "aarch64" {
                    (name.contains("aarch64") || name.contains("arm64")) && name.ends_with(".dmg")
                } else {
                    (name.contains("x64") || name.contains("x86_64")) && name.ends_with(".dmg")
                }
            }
            "harmonyos" => name.ends_with(".hap"),
            _ => false,
        };
        if matched {
            best = Some(a);
            break;
        }
    }
    let chosen = best?;
    let raw = chosen
        .browser_download_url
        .as_deref()
        .filter(|s| !s.trim().is_empty())
        .or_else(|| chosen.url.as_deref().filter(|s| !s.trim().is_empty()))?;
    let full = if raw.starts_with('/') {
        format!("https://fwpt.cn{raw}")
    } else {
        raw.to_string()
    };
    validate_external_download_url(&full).ok()
}

fn current_platform_os() -> &'static str {
    if cfg!(target_env = "ohos") {
        "harmonyos"
    } else {
        std::env::consts::OS
    }
}

async fn read_bounded_body(mut resp: reqwest::Response, max_bytes: usize) -> Result<Vec<u8>, String> {
    if let Some(len) = resp.content_length() {
        if len > max_bytes as u64 {
            return Err(format!("更新响应体过大 ({len} 字节)"));
        }
    }
    let mut buf = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|e| e.to_string())? {
        if buf.len().saturating_add(chunk.len()) > max_bytes {
            return Err(format!("更新响应体超过 {max_bytes} 字节上限"));
        }
        buf.extend_from_slice(&chunk);
    }
    Ok(buf)
}

fn build_http_client(target_url: &str) -> Result<Client, String> {
    pacer_drivers::ensure_tls_provider();
    let bypass_proxy = Url::parse(target_url).ok().is_some_and(|u| {
        matches!(
            u.host(),
            Some(url::Host::Domain(d)) if d.eq_ignore_ascii_case("localhost")
        ) || matches!(u.host(), Some(url::Host::Ipv4(ip)) if ip.is_loopback() || ip.is_private())
            || matches!(u.host(), Some(url::Host::Ipv6(ip)) if ip.is_loopback())
    });

    let mut builder = Client::builder()
        .redirect(Policy::none())
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(8));
    if bypass_proxy {
        builder = builder.no_proxy();
    }
    builder
        .build()
        .map_err(|e| format!("初始化 HTTP 客户端失败: {e}"))
}

async fn query_server_check_update(
    normalized_server_url: &str,
    payload: &ClientCheckRequestPayload,
) -> Result<ServerCheckData, String> {
    let client = build_http_client(normalized_server_url)?;
    let endpoint = format!("{normalized_server_url}/v1/client/check-update");
    let user_agent = format!(
        "Pacer-Desktop/{} ({}; {})",
        payload.version, payload.os, payload.arch
    );

    let resp = client
        .post(&endpoint)
        .header("Accept", "application/json")
        .header("User-Agent", user_agent)
        .header("X-FWPT-Client-App", "pacer")
        .header("X-FWPT-Client-Version", &payload.version)
        .header("X-FWPT-Client-Platform", &payload.os)
        .header("X-FWPT-Client-Arch", &payload.arch)
        .header("X-FWPT-Client-Intent", "self-update")
        .json(payload)
        .send()
        .await
        .map_err(|e| format!("请求版本检测服务器失败: {e}"))?;

    let status = resp.status();
    let bytes = read_bounded_body(resp, MAX_UPDATE_RESPONSE_BYTES).await?;
    if !status.is_success() {
        let preview = String::from_utf8_lossy(&bytes);
        let brief: String = preview.chars().take(120).collect();
        return Err(format!("服务器返回状态 {}: {}", status.as_u16(), brief.trim()));
    }

    let parsed: ServerCheckEnvelope = serde_json::from_slice(&bytes)
        .map_err(|e| format!("服务器返回 JSON 格式无效: {e}"))?;
    if parsed.code.as_deref().unwrap_or("") != "00000" {
        return Err(
            parsed
                .message
                .unwrap_or_else(|| "服务器拒绝了版本检测请求".to_string()),
        );
    }
    parsed
        .data
        .ok_or_else(|| "服务器响应缺少 data 字段".to_string())
}

async fn query_official_manifest_fallback(
    current_version: &str,
) -> Result<OfficialManifestPayload, String> {
    let client = build_http_client(OFFICIAL_MANIFEST_URL)?;
    let user_agent = format!("Pacer-Desktop/{current_version}");
    let resp = client
        .get(OFFICIAL_MANIFEST_URL)
        .header("Accept", "application/json")
        .header("User-Agent", user_agent)
        .header("X-FWPT-Client-App", "pacer")
        .header("X-FWPT-Client-Version", current_version)
        .header("X-FWPT-Client-Platform", current_platform_os())
        .header("X-FWPT-Client-Arch", std::env::consts::ARCH)
        .header("X-FWPT-Client-Intent", "self-update")
        .send()
        .await
        .map_err(|e| format!("请求官方更新清单失败: {e}"))?;

    let status = resp.status();
    let bytes = read_bounded_body(resp, MAX_UPDATE_RESPONSE_BYTES).await?;
    if !status.is_success() {
        return Err(format!("官方更新清单返回状态 {}", status.as_u16()));
    }

    let payload: OfficialManifestPayload = serde_json::from_slice(&bytes)
        .map_err(|e| format!("解析官方更新清单 JSON 失败: {e}"))?;
    let ver = payload
        .version
        .as_deref()
        .or(payload.tag_name.as_deref())
        .unwrap_or("");
    if normalize_version_str(ver).is_empty() {
        return Err("官方更新清单中未包含有效版本号".to_string());
    }
    Ok(payload)
}

pub async fn check_app_update(
    workspace_dir: &Path,
    server_url: Option<String>,
    locale: Option<String>,
    trigger: Option<String>,
) -> UpdateCheckResultDto {
    let current_version = env!("CARGO_PKG_VERSION").to_string();
    let install_id = load_or_create_install_id(workspace_dir);
    let local_ip = detect_local_ipv4();
    let checked_at = chrono::Utc::now().to_rfc3339();
    let os_name = current_platform_os().to_string();
    let arch = std::env::consts::ARCH.to_string();

    let safe_locale = locale
        .map(|s| s.trim().chars().take(24).collect::<String>())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "zh-CN".to_string());
    let safe_trigger = trigger
        .map(|s| s.trim().chars().take(24).collect::<String>())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "startup".to_string());

    let normalized_server_url = match normalize_update_server_url(server_url.as_deref()) {
        Ok(url) => url,
        Err(err) => {
            return UpdateCheckResultDto {
                current_version: current_version.clone(),
                latest_version: current_version,
                min_version: "0.0.0".to_string(),
                has_update: false,
                force_update: false,
                download_url: OFFICIAL_DOWNLOAD_PAGE_URL.to_string(),
                release_notes: String::new(),
                published_at: String::new(),
                source: "offline".to_string(),
                server_reported: false,
                server_url: server_url.unwrap_or_else(|| DEFAULT_UPDATE_SERVER_URL.to_string()),
                reported_ip: None,
                local_ip,
                install_id,
                checked_at,
                error: Some(err),
            };
        }
    };

    let payload = ClientCheckRequestPayload {
        app: if cfg!(target_env = "ohos") {
            "pacer-harmonyos".to_string()
        } else {
            "pacer-desktop".to_string()
        },
        version: current_version.clone(),
        os: os_name,
        arch,
        install_id: install_id.clone(),
        local_ip: local_ip.clone(),
        locale: safe_locale,
        trigger: safe_trigger,
    };

    match query_server_check_update(&normalized_server_url, &payload).await {
        Ok(data) => {
            let latest_version = data
                .latest_version
                .as_deref()
                .map(normalize_version_str)
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| current_version.clone());
            let min_version = data
                .min_version
                .as_deref()
                .map(normalize_version_str)
                .filter(|v| !v.is_empty())
                .unwrap_or_else(|| "0.0.0".to_string());
            let has_update = data
                .has_update
                .unwrap_or_else(|| is_update_available(&current_version, &latest_version));
            let force_update = data.force_update.unwrap_or_else(|| {
                min_version != "0.0.0"
                    && compare_semver(&current_version, &min_version) == std::cmp::Ordering::Less
            });
            let server_download_url = data
                .download_url
                .filter(|u| !u.trim().is_empty() && validate_external_download_url(u).is_ok())
                .unwrap_or_else(|| OFFICIAL_DOWNLOAD_PAGE_URL.to_string());
            let download_url = if has_update
                && !server_download_url.contains("/downloads/pacer/")
            {
                match query_official_manifest_fallback(&current_version).await {
                    Ok(manifest) => pick_pacer_manifest_asset_url(&manifest.assets)
                        .unwrap_or(server_download_url),
                    Err(_) => server_download_url,
                }
            } else {
                server_download_url
            };

            UpdateCheckResultDto {
                current_version,
                latest_version,
                min_version,
                has_update,
                force_update,
                download_url,
                release_notes: data.release_notes.unwrap_or_default(),
                published_at: data.published_at.unwrap_or_default(),
                source: "server".to_string(),
                server_reported: data.recorded.unwrap_or(true),
                server_url: normalized_server_url,
                reported_ip: data.client_ip.filter(|ip| !ip.trim().is_empty()),
                local_ip,
                install_id,
                checked_at,
                error: None,
            }
        }
        Err(server_err) => match query_official_manifest_fallback(&current_version).await {
            Ok(manifest) => {
                let raw_ver = manifest
                    .version
                    .as_deref()
                    .or(manifest.tag_name.as_deref())
                    .unwrap_or("");
                let latest_version = normalize_version_str(raw_ver);
                let has_update = is_update_available(&current_version, &latest_version);
                let download_url = pick_pacer_manifest_asset_url(&manifest.assets)
                    .or_else(|| {
                        manifest
                            .download_url
                            .filter(|u| !u.trim().is_empty() && validate_external_download_url(u).is_ok())
                    })
                    .unwrap_or_else(|| OFFICIAL_DOWNLOAD_PAGE_URL.to_string());
                let notes = manifest
                    .notes
                    .unwrap_or_default()
                    .chars()
                    .take(1200)
                    .collect::<String>();

                UpdateCheckResultDto {
                    current_version,
                    latest_version,
                    min_version: "0.0.0".to_string(),
                    has_update,
                    force_update: false,
                    download_url,
                    release_notes: notes,
                    published_at: manifest.published_at.or(manifest.pub_date).unwrap_or_default(),
                    source: "official-mirror".to_string(),
                    server_reported: false,
                    server_url: normalized_server_url,
                    reported_ip: None,
                    local_ip,
                    install_id,
                    checked_at,
                    error: Some(format!("主更新接口暂不可达，已切换官网高速清单检测: {server_err}")),
                }
            }
            Err(mirror_err) => UpdateCheckResultDto {
                current_version: current_version.clone(),
                latest_version: current_version,
                min_version: "0.0.0".to_string(),
                has_update: false,
                force_update: false,
                download_url: OFFICIAL_DOWNLOAD_PAGE_URL.to_string(),
                release_notes: String::new(),
                published_at: String::new(),
                source: "offline".to_string(),
                server_reported: false,
                server_url: normalized_server_url,
                reported_ip: None,
                local_ip,
                install_id,
                checked_at,
                error: Some(format!("{server_err}; {mirror_err}")),
            },
        },
    }
}

/// Exchanges a direct `https://fwpt.cn/downloads/pacer/...` installer URL for a short-lived,
/// IP-bound client self-update download URL using only local software identity (no user login needed).
pub async fn resolve_client_update_download_url(raw_url: &str) -> String {
    let trimmed = raw_url.trim();
    let path = if let Some(rest) = trimmed.strip_prefix("https://fwpt.cn") {
        rest.split(['?', '#']).next().unwrap_or("")
    } else if let Some(rest) = trimmed.strip_prefix("https://www.fwpt.cn") {
        rest.split(['?', '#']).next().unwrap_or("")
    } else {
        return trimmed.to_string();
    };
    if !path.starts_with("/downloads/pacer/")
        || path.ends_with("/latest.json")
        || path.ends_with("/SHA256SUMS.txt")
    {
        return trimmed.to_string();
    }
    let current = env!("CARGO_PKG_VERSION");
    let os_name = current_platform_os();
    let arch = std::env::consts::ARCH;
    let ticket_url = "https://fwpt.cn/api/v1/downloads/client-update-ticket";
    let Ok(client) = build_http_client(ticket_url) else {
        return trimmed.to_string();
    };
    let body = serde_json::json!({
        "app": "pacer",
        "version": current,
        "platform": os_name,
        "arch": arch,
        "path": path,
    });
    if let Ok(resp) = client
        .post(ticket_url)
        .header("Accept", "application/json")
        .header("User-Agent", format!("Pacer-Desktop/{current} ({os_name}; {arch})"))
        .header("X-FWPT-Client-App", "pacer")
        .header("X-FWPT-Client-Version", current)
        .header("X-FWPT-Client-Platform", os_name)
        .header("X-FWPT-Client-Arch", arch)
        .header("X-FWPT-Client-Intent", "self-update")
        .json(&body)
        .send()
        .await
    {
        if resp.status().is_success() {
            if let Ok(bytes) = read_bounded_body(resp, 64 * 1024).await {
                if let Ok(v) = serde_json::from_slice::<serde_json::Value>(&bytes) {
                    if let Some(dl) = v.pointer("/data/download_url").and_then(|x| x.as_str()) {
                        if dl.starts_with("https://fwpt.cn/") {
                            return dl.to_string();
                        }
                    }
                }
            }
        }
    }
    trimmed.to_string()
}

pub fn open_external_url(url: &str) -> Result<(), String> {
    let safe_url = validate_external_download_url(url)?;

    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(&safe_url)
            .spawn()
            .map_err(|e| format!("无法打开系统浏览器: {e}"))?;
    }

    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(&safe_url)
            .spawn()
            .map_err(|e| format!("无法打开系统浏览器: {e}"))?;
    }

    #[cfg(target_env = "ohos")]
    {
        let _ = safe_url;
        return Err("请在鸿蒙宿主桥接层调用系统浏览器打开链接".to_string());
    }

    #[cfg(all(not(target_os = "windows"), not(target_os = "macos"), not(target_env = "ohos")))]
    {
        std::process::Command::new("xdg-open")
            .arg(&safe_url)
            .spawn()
            .map_err(|e| format!("无法打开系统浏览器: {e}"))?;
    }

    Ok(())
}
