use std::collections::{BTreeMap, HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock as StdRwLock};
use std::time::{Duration, Instant};

use chrono::Local;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use subtle::ConstantTimeEq;
use tokio::io::{
    AsyncBufRead, AsyncBufReadExt, AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader,
};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{mpsc, watch, Mutex as AsyncMutex, RwLock as AsyncRwLock};
use uuid::Uuid;

use pacer_core::{
    write_atomic_restricted_file, ConnectionMode, ConnectionProfile, DbEngineType, EnvLevel,
    QueryChunk,
};
use pacer_security::OutputRedactor;
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::commands::{self, sanitize_sql_for_history, AppState, EventSink};
use crate::mcp_policy::{
    evaluate_mcp_statement, generate_mcp_auth_token, load_mcp_config, save_mcp_config,
    McpAuditEntryDto, McpPolicyConfigDto, McpPolicyEvalResultDto, McpServerConfigDto,
    DEFAULT_MCP_HOST, MCP_AUDIT_FILE,
};

pub const MCP_TOOL_COUNT: usize = 13;
const MAX_AUDIT_IN_MEMORY: usize = 500;
const MAX_AUDIT_ON_DISK: usize = 300;
const MAX_SSE_SESSIONS: usize = 64;
const MAX_HTTP_HEADER_BYTES: usize = 32 * 1024;
const MAX_HTTP_BODY_BYTES: usize = 2 * 1024 * 1024;
const HTTP_IO_TIMEOUT: Duration = Duration::from_secs(15);
const SSE_KEEPALIVE_INTERVAL: Duration = Duration::from_secs(15);
const MAX_AUDIT_PREVIEW_CHARS: usize = 400;

/// Ready-to-copy AI client configuration snippets for all three MCP transports.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpClientSnippetsDto {
    pub streamable_http_url: String,
    pub sse_url: String,
    pub executable_path: String,
    pub streamable_http_json: String,
    pub sse_json: String,
    pub stdio_json: String,
}

/// Live status, metrics, active configuration, and client snippets for the local MCP server.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct McpStatusDto {
    pub running: bool,
    pub bound_address: Option<String>,
    pub started_at: Option<String>,
    pub active_sse_sessions: usize,
    pub total_requests: u64,
    pub allowed_requests: u64,
    pub blocked_requests: u64,
    pub last_error: Option<String>,
    pub tool_count: usize,
    pub config: McpServerConfigDto,
    pub snippets: McpClientSnippetsDto,
}

#[derive(Default)]
struct McpRuntimeHandle {
    running: bool,
    bound_address: Option<String>,
    started_at: Option<String>,
    shutdown_tx: Option<watch::Sender<bool>>,
    server_task: Option<tokio::task::JoinHandle<()>>,
    last_error: Option<String>,
}

/// Runtime state for the embedded MCP JSON-RPC 2.0 server and audit ring buffer.
pub struct McpServerState {
    storage_dir: PathBuf,
    config: StdRwLock<McpServerConfigDto>,
    audit_logs: StdRwLock<VecDeque<McpAuditEntryDto>>,
    runtime: AsyncMutex<McpRuntimeHandle>,
    sse_sessions: AsyncRwLock<HashMap<String, mpsc::Sender<String>>>,
    total_requests: AtomicU64,
    allowed_requests: AtomicU64,
    blocked_requests: AtomicU64,
}

impl McpServerState {
    pub fn load(storage_dir: &Path) -> Arc<Self> {
        let config = load_mcp_config(storage_dir);
        let loaded_audits = load_audit_logs_from_disk(storage_dir);
        let mut allowed = 0u64;
        let mut blocked = 0u64;
        for entry in &loaded_audits {
            match entry.decision.as_str() {
                "ALLOWED" => allowed += 1,
                "BLOCKED" => blocked += 1,
                _ => {}
            }
        }
        let total = loaded_audits.len() as u64;

        Arc::new(Self {
            storage_dir: storage_dir.to_path_buf(),
            config: StdRwLock::new(config),
            audit_logs: StdRwLock::new(VecDeque::from(loaded_audits)),
            runtime: AsyncMutex::new(McpRuntimeHandle::default()),
            sse_sessions: AsyncRwLock::new(HashMap::new()),
            total_requests: AtomicU64::new(total),
            allowed_requests: AtomicU64::new(allowed),
            blocked_requests: AtomicU64::new(blocked),
        })
    }

    pub fn current_config(&self) -> McpServerConfigDto {
        self.config
            .read()
            .map(|g| g.clone())
            .unwrap_or_default()
    }

    pub async fn status(&self) -> McpStatusDto {
        let cfg = self.current_config();
        let (running, bound_address, started_at, last_error) = {
            let rt = self.runtime.lock().await;
            (
                rt.running,
                rt.bound_address.clone(),
                rt.started_at.clone(),
                rt.last_error.clone(),
            )
        };
        let active_sse_sessions = self.sse_sessions.read().await.len();
        let snippets = build_snippets(&cfg, bound_address.as_deref());
        McpStatusDto {
            running,
            bound_address,
            started_at,
            active_sse_sessions,
            total_requests: self.total_requests.load(Ordering::Relaxed),
            allowed_requests: self.allowed_requests.load(Ordering::Relaxed),
            blocked_requests: self.blocked_requests.load(Ordering::Relaxed),
            last_error,
            tool_count: MCP_TOOL_COUNT,
            config: cfg,
            snippets,
        }
    }

    pub fn record_audit(&self, entry: McpAuditEntryDto) {
        self.total_requests.fetch_add(1, Ordering::Relaxed);
        match entry.decision.as_str() {
            "ALLOWED" => {
                self.allowed_requests.fetch_add(1, Ordering::Relaxed);
            }
            "BLOCKED" => {
                self.blocked_requests.fetch_add(1, Ordering::Relaxed);
            }
            _ => {}
        }

        let snapshot: Option<Vec<McpAuditEntryDto>> = if let Ok(mut guard) = self.audit_logs.write()
        {
            guard.push_front(entry);
            while guard.len() > MAX_AUDIT_IN_MEMORY {
                guard.pop_back();
            }
            Some(guard.iter().take(MAX_AUDIT_ON_DISK).cloned().collect())
        } else {
            None
        };

        if let Some(items) = snapshot {
            let dir = self.storage_dir.clone();
            if tokio::runtime::Handle::try_current().is_ok() {
                tokio::task::spawn_blocking(move || {
                    let _ = persist_audit_logs_to_disk(&dir, &items);
                });
            } else {
                let _ = persist_audit_logs_to_disk(&dir, &items);
            }
        }
    }

    pub fn list_audit_logs(&self, limit: Option<usize>, decision: Option<&str>) -> Vec<McpAuditEntryDto> {
        let cap = limit.unwrap_or(100).clamp(1, MAX_AUDIT_IN_MEMORY);
        let filter = decision
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("ALL"));
        let Ok(guard) = self.audit_logs.read() else {
            return Vec::new();
        };
        guard
            .iter()
            .filter(|entry| {
                filter.is_none_or(|f| entry.decision.eq_ignore_ascii_case(f))
            })
            .take(cap)
            .cloned()
            .collect()
    }

    pub fn clear_audit_logs(&self) -> usize {
        let removed = if let Ok(mut guard) = self.audit_logs.write() {
            let n = guard.len();
            guard.clear();
            n
        } else {
            0
        };
        self.total_requests.store(0, Ordering::Relaxed);
        self.allowed_requests.store(0, Ordering::Relaxed);
        self.blocked_requests.store(0, Ordering::Relaxed);
        let _ = persist_audit_logs_to_disk(&self.storage_dir, &[]);
        removed
    }
}

fn load_audit_logs_from_disk(storage_dir: &Path) -> Vec<McpAuditEntryDto> {
    let path = storage_dir.join(MCP_AUDIT_FILE);
    let Ok(raw) = std::fs::read_to_string(&path) else {
        return Vec::new();
    };
    let mut entries = serde_json::from_str::<Vec<McpAuditEntryDto>>(&raw).unwrap_or_default();
    if entries.len() > MAX_AUDIT_ON_DISK {
        entries.truncate(MAX_AUDIT_ON_DISK);
    }
    entries
}

fn persist_audit_logs_to_disk(storage_dir: &Path, entries: &[McpAuditEntryDto]) -> Result<(), String> {
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let path = storage_dir.join(MCP_AUDIT_FILE);
    let json = serde_json::to_string_pretty(entries).map_err(|e| e.to_string())?;
    write_atomic_restricted_file(&path, json.as_bytes())
}

/// Builds ready-to-paste AI client configuration JSON snippets for Streamable HTTP, SSE, and Stdio.
pub fn build_snippets(config: &McpServerConfigDto, bound_addr: Option<&str>) -> McpClientSnippetsDto {
    let authority = bound_addr
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| format!("{}:{}", DEFAULT_MCP_HOST, config.port));

    let streamable_http_url = format!("http://{authority}/mcp");
    let sse_url = format!("http://{authority}/sse");
    let executable_path = std::env::current_exe()
        .ok()
        .map(|p| p.to_string_lossy().into_owned())
        .unwrap_or_else(|| "Pacer".to_string());

    let http_server_obj = if config.require_auth_token {
        json!({
            "type": "streamable-http",
            "url": streamable_http_url,
            "headers": {
                "Authorization": format!("Bearer {}", config.auth_token)
            }
        })
    } else {
        json!({
            "type": "streamable-http",
            "url": streamable_http_url
        })
    };

    let sse_server_obj = if config.require_auth_token {
        json!({
            "type": "sse",
            "url": sse_url,
            "headers": {
                "Authorization": format!("Bearer {}", config.auth_token)
            }
        })
    } else {
        json!({
            "type": "sse",
            "url": sse_url
        })
    };

    let streamable_http_json = serde_json::to_string_pretty(&json!({
        "mcpServers": {
            "pacer": http_server_obj
        }
    }))
    .unwrap_or_default();

    let sse_json = serde_json::to_string_pretty(&json!({
        "mcpServers": {
            "pacer": sse_server_obj
        }
    }))
    .unwrap_or_default();

    let stdio_json = serde_json::to_string_pretty(&json!({
        "mcpServers": {
            "pacer": {
                "command": executable_path,
                "args": ["--mcp-stdio"]
            }
        }
    }))
    .unwrap_or_default();

    McpClientSnippetsDto {
        streamable_http_url,
        sse_url,
        executable_path,
        streamable_http_json,
        sse_json,
        stdio_json,
    }
}

// ============================================================================
// IPC Command Handlers (9 Commands)
// ============================================================================

pub async fn mcp_get_status_cmd(state: &AppState) -> Result<McpStatusDto, String> {
    Ok(state.mcp_server.status().await)
}

pub async fn mcp_save_config_cmd(
    state: &AppState,
    mut config: McpServerConfigDto,
) -> Result<McpStatusDto, String> {
    let previous = state.mcp_server.current_config();
    if config.auth_token.trim().is_empty() && !previous.auth_token.trim().is_empty() {
        config.auth_token = previous.auth_token.clone();
    }
    config.normalize();
    let port_changed = config.port != previous.port;

    save_mcp_config(&state.storage_dir, &config)?;
    if let Ok(mut guard) = state.mcp_server.config.write() {
        *guard = config;
    }

    let was_running = state.mcp_server.runtime.lock().await.running;
    if was_running && port_changed {
        mcp_stop_server_cmd(state).await?;
        mcp_start_server_cmd(state).await?;
    }

    Ok(state.mcp_server.status().await)
}

pub async fn mcp_start_server_cmd(state: &AppState) -> Result<McpStatusDto, String> {
    let cfg = state.mcp_server.current_config();
    let bind_addr = format!("{}:{}", DEFAULT_MCP_HOST, cfg.port);
    start_server_on_addr(state, &bind_addr).await
}

async fn start_server_on_addr(state: &AppState, bind_addr: &str) -> Result<McpStatusDto, String> {
    {
        let rt = state.mcp_server.runtime.lock().await;
        if rt.running {
            drop(rt);
            return Ok(state.mcp_server.status().await);
        }
    }

    let cfg = state.mcp_server.current_config();
    let _ = save_mcp_config(&state.storage_dir, &cfg);

    let listener = match TcpListener::bind(bind_addr).await {
        Ok(l) => l,
        Err(err) => {
            let msg = format!("启动本地 MCP 服务失败（地址 {bind_addr} 可能已被占用）: {err}");
            let mut rt = state.mcp_server.runtime.lock().await;
            rt.last_error = Some(msg.clone());
            return Err(msg);
        }
    };

    let local_addr = listener
        .local_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| bind_addr.to_string());
    let (shutdown_tx, shutdown_rx) = watch::channel(false);
    let app_state = Arc::new(state.clone());

    let task_state = Arc::clone(&app_state);
    let server_task = tokio::spawn(async move {
        run_http_accept_loop(task_state, listener, shutdown_rx).await;
    });

    {
        let mut rt = state.mcp_server.runtime.lock().await;
        rt.running = true;
        rt.bound_address = Some(local_addr);
        rt.started_at = Some(Local::now().format("%Y-%m-%d %H:%M:%S").to_string());
        rt.shutdown_tx = Some(shutdown_tx);
        rt.server_task = Some(server_task);
        rt.last_error = None;
    }

    Ok(state.mcp_server.status().await)
}

pub async fn mcp_stop_server_cmd(state: &AppState) -> Result<McpStatusDto, String> {
    let handle_to_wait = {
        let mut rt = state.mcp_server.runtime.lock().await;
        if let Some(tx) = rt.shutdown_tx.take() {
            let _ = tx.send(true);
        }
        rt.running = false;
        rt.bound_address = None;
        rt.started_at = None;
        rt.server_task.take()
    };

    state.mcp_server.sse_sessions.write().await.clear();

    if let Some(task) = handle_to_wait {
        if tokio::time::timeout(Duration::from_secs(2), task)
            .await
            .is_err()
        {
            log::warn!("Timed out waiting for MCP accept loop task shutdown");
        }
    }

    Ok(state.mcp_server.status().await)
}

pub async fn mcp_regenerate_token_cmd(state: &AppState) -> Result<McpStatusDto, String> {
    let mut cfg = state.mcp_server.current_config();
    cfg.auth_token = generate_mcp_auth_token();
    save_mcp_config(&state.storage_dir, &cfg)?;
    if let Ok(mut guard) = state.mcp_server.config.write() {
        *guard = cfg;
    }
    Ok(state.mcp_server.status().await)
}

pub fn mcp_evaluate_sql_cmd(
    state: &AppState,
    sql: String,
    db_type: String,
    env: Option<String>,
    read_only: Option<bool>,
    policy: Option<McpPolicyConfigDto>,
) -> Result<McpPolicyEvalResultDto, String> {
    let engine = DbEngineType::from_str_loose(&db_type);
    let env_level = env
        .as_deref()
        .map(EnvLevel::from_str_loose)
        .unwrap_or(EnvLevel::Dev);
    let ro = read_only.unwrap_or(false);
    let effective_policy = match policy {
        Some(mut p) => {
            p.normalize();
            p
        }
        None => state.mcp_server.current_config().policy,
    };
    Ok(evaluate_mcp_statement(
        &sql,
        &engine,
        env_level,
        ro,
        &effective_policy,
    ))
}

pub fn mcp_list_audit_logs_cmd(
    state: &AppState,
    limit: Option<usize>,
    decision: Option<String>,
) -> Result<Vec<McpAuditEntryDto>, String> {
    Ok(state
        .mcp_server
        .list_audit_logs(limit, decision.as_deref()))
}

pub fn mcp_clear_audit_logs_cmd(state: &AppState) -> Result<usize, String> {
    Ok(state.mcp_server.clear_audit_logs())
}

pub async fn mcp_apply_preset_cmd(
    state: &AppState,
    preset: String,
) -> Result<McpStatusDto, String> {
    let mut cfg = state.mcp_server.current_config();
    cfg.policy.apply_preset(&preset)?;
    save_mcp_config(&state.storage_dir, &cfg)?;
    if let Ok(mut guard) = state.mcp_server.config.write() {
        *guard = cfg;
    }
    Ok(state.mcp_server.status().await)
}

// ============================================================================
// Stdio MCP Transport (`--mcp-stdio`)
// ============================================================================

/// Runs MCP JSON-RPC 2.0 over newline-delimited stdin/stdout.
/// All diagnostics strictly target stderr so stdout never carries non-JSON-RPC output.
pub async fn run_mcp_stdio(state: Arc<AppState>) -> Result<(), String> {
    let stdin = BufReader::new(tokio::io::stdin());
    let stdout = tokio::io::stdout();
    run_mcp_stdio_io(state, stdin, stdout).await
}

pub async fn run_mcp_stdio_io<R, W>(
    state: Arc<AppState>,
    mut reader: R,
    mut writer: W,
) -> Result<(), String>
where
    R: AsyncBufRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader
            .read_line(&mut line)
            .await
            .map_err(|e| format!("读取 MCP stdin 失败: {e}"))?;
        if n == 0 {
            break;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.len() > MAX_HTTP_BODY_BYTES {
            let err_resp = jsonrpc_error(Value::Null, -32600, "请求体积超过 2MB 上限");
            write_stdio_line(&mut writer, &err_resp).await?;
            continue;
        }

        let parsed: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(err) => {
                let err_resp =
                    jsonrpc_error(Value::Null, -32700, &format!("JSON 解析失败: {err}"));
                write_stdio_line(&mut writer, &err_resp).await?;
                continue;
            }
        };

        if let Some(resp) = handle_jsonrpc_payload(&state, "stdio", parsed).await {
            write_stdio_line(&mut writer, &resp).await?;
        }
    }
    Ok(())
}

async fn write_stdio_line<W: AsyncWrite + Unpin>(
    writer: &mut W,
    value: &Value,
) -> Result<(), String> {
    let mut line = serde_json::to_string(value).map_err(|e| e.to_string())?;
    line.push('\n');
    writer
        .write_all(line.as_bytes())
        .await
        .map_err(|e| format!("写入 MCP stdout 失败: {e}"))?;
    writer
        .flush()
        .await
        .map_err(|e| format!("刷新 MCP stdout 失败: {e}"))?;
    Ok(())
}

// ============================================================================
// HTTP/1.1 + Streamable HTTP (`/mcp`) + Classic SSE (`/sse` & `/messages`)
// ============================================================================

async fn run_http_accept_loop(
    state: Arc<AppState>,
    listener: TcpListener,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    loop {
        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
            }
            accepted = listener.accept() => {
                match accepted {
                    Ok((stream, _peer)) => {
                        let conn_state = Arc::clone(&state);
                        let conn_shutdown = shutdown_rx.clone();
                        tokio::spawn(async move {
                            handle_tcp_connection(conn_state, stream, conn_shutdown).await;
                        });
                    }
                    Err(err) => {
                        log::warn!("MCP TCP accept error: {err}");
                        tokio::time::sleep(Duration::from_millis(50)).await;
                    }
                }
            }
        }
    }
}

struct HttpRequest {
    method: String,
    target: String,
    keep_alive: bool,
    headers: HashMap<String, String>,
    body: Vec<u8>,
}

enum HttpReadError {
    Eof,
    BadRequest(&'static str),
    PayloadTooLarge,
    Timeout,
}

async fn read_http_request<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    buf: &mut Vec<u8>,
) -> Result<HttpRequest, HttpReadError> {
    let mut tmp = [0u8; 4096];

    let header_end = loop {
        if let Some(pos) = find_header_end(buf) {
            break pos;
        }
        if buf.len() >= MAX_HTTP_HEADER_BYTES {
            return Err(HttpReadError::BadRequest("HTTP 请求头超过 32KB 限制"));
        }
        let read_res = tokio::time::timeout(HTTP_IO_TIMEOUT, stream.read(&mut tmp)).await;
        let n = match read_res {
            Ok(Ok(0)) => {
                return if buf.is_empty() {
                    Err(HttpReadError::Eof)
                } else {
                    Err(HttpReadError::BadRequest("HTTP 请求提前中断"))
                };
            }
            Ok(Ok(n)) => n,
            Ok(Err(_)) => return Err(HttpReadError::Eof),
            Err(_) => return Err(HttpReadError::Timeout),
        };
        buf.extend_from_slice(&tmp[..n]);
    };

    let header_text = std::str::from_utf8(&buf[..header_end])
        .map_err(|_| HttpReadError::BadRequest("HTTP 请求头包含无效 UTF-8"))?;
    let mut lines = header_text.split("\r\n");
    let request_line = lines
        .next()
        .ok_or(HttpReadError::BadRequest("缺少 HTTP 请求行"))?;
    let mut req_parts = request_line.split_whitespace();
    let method = req_parts
        .next()
        .ok_or(HttpReadError::BadRequest("缺少 HTTP 方法"))?
        .to_ascii_uppercase();
    let target = req_parts
        .next()
        .ok_or(HttpReadError::BadRequest("缺少 HTTP 路径"))?
        .to_string();
    let version = req_parts.next().unwrap_or("HTTP/1.1").to_ascii_uppercase();

    let mut headers = HashMap::new();
    for line in lines {
        if line.is_empty() {
            continue;
        }
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    let conn_hdr = headers
        .get("connection")
        .map(|s| s.to_ascii_lowercase())
        .unwrap_or_default();
    let keep_alive = if version == "HTTP/1.0" {
        conn_hdr.contains("keep-alive")
    } else {
        !conn_hdr.contains("close")
    };

    if headers
        .get("expect")
        .is_some_and(|v| v.eq_ignore_ascii_case("100-continue"))
    {
        let _ = stream.write_all(b"HTTP/1.1 100 Continue\r\n\r\n").await;
        let _ = stream.flush().await;
    }

    buf.drain(..header_end + 4);

    let is_chunked = headers
        .get("transfer-encoding")
        .is_some_and(|v| v.to_ascii_lowercase().contains("chunked"));

    let body = if is_chunked {
        read_chunked_body(stream, buf).await?
    } else if let Some(cl_raw) = headers.get("content-length") {
        let content_len = cl_raw
            .parse::<usize>()
            .map_err(|_| HttpReadError::BadRequest("Content-Length 格式非法"))?;
        if content_len > MAX_HTTP_BODY_BYTES {
            return Err(HttpReadError::PayloadTooLarge);
        }
        while buf.len() < content_len {
            let remaining = content_len - buf.len();
            let to_read = remaining.min(tmp.len());
            let n = match tokio::time::timeout(HTTP_IO_TIMEOUT, stream.read(&mut tmp[..to_read]))
                .await
            {
                Ok(Ok(0)) => return Err(HttpReadError::BadRequest("HTTP 请求体长度不足")),
                Ok(Ok(n)) => n,
                Ok(Err(_)) => return Err(HttpReadError::Eof),
                Err(_) => return Err(HttpReadError::Timeout),
            };
            buf.extend_from_slice(&tmp[..n]);
        }
        buf.drain(..content_len).collect()
    } else {
        Vec::new()
    };

    Ok(HttpRequest {
        method,
        target,
        keep_alive,
        headers,
        body,
    })
}

async fn read_chunked_body<S: AsyncRead + Unpin>(
    stream: &mut S,
    raw: &mut Vec<u8>,
) -> Result<Vec<u8>, HttpReadError> {
    let mut out = Vec::new();
    let mut tmp = [0u8; 4096];

    loop {
        // Ensure we have the chunk-size line ending with \r\n.
        let line_end = loop {
            if let Some(pos) = find_crlf(raw) {
                break pos;
            }
            if raw.len() > MAX_HTTP_HEADER_BYTES {
                return Err(HttpReadError::BadRequest("Chunked 编码行异常过长"));
            }
            let n = match tokio::time::timeout(HTTP_IO_TIMEOUT, stream.read(&mut tmp)).await {
                Ok(Ok(0)) => return Err(HttpReadError::BadRequest("Chunked 请求提前结束")),
                Ok(Ok(n)) => n,
                Ok(Err(_)) => return Err(HttpReadError::Eof),
                Err(_) => return Err(HttpReadError::Timeout),
            };
            raw.extend_from_slice(&tmp[..n]);
        };

        let size_line = std::str::from_utf8(&raw[..line_end])
            .map_err(|_| HttpReadError::BadRequest("Chunked 大小行包含非法字符"))?;
        let hex_part = size_line.split(';').next().unwrap_or("").trim();
        let chunk_size = usize::from_str_radix(hex_part, 16)
            .map_err(|_| HttpReadError::BadRequest("Chunked 块大小非法"))?;
        raw.drain(..line_end + 2);

        if chunk_size == 0 {
            // Drain optional trailing CRLF after 0-chunk terminator.
            if raw.starts_with(b"\r\n") {
                raw.drain(..2);
            }
            break;
        }
        if out.len().saturating_add(chunk_size) > MAX_HTTP_BODY_BYTES {
            return Err(HttpReadError::PayloadTooLarge);
        }

        let needed = chunk_size + 2; // chunk bytes + trailing \r\n
        while raw.len() < needed {
            let n = match tokio::time::timeout(HTTP_IO_TIMEOUT, stream.read(&mut tmp)).await {
                Ok(Ok(0)) => return Err(HttpReadError::BadRequest("Chunked 块数据不完整")),
                Ok(Ok(n)) => n,
                Ok(Err(_)) => return Err(HttpReadError::Eof),
                Err(_) => return Err(HttpReadError::Timeout),
            };
            raw.extend_from_slice(&tmp[..n]);
        }

        out.extend_from_slice(&raw[..chunk_size]);
        raw.drain(..needed);
    }

    Ok(out)
}

fn find_header_end(buf: &[u8]) -> Option<usize> {
    buf.windows(4).position(|w| w == b"\r\n\r\n")
}

fn find_crlf(buf: &[u8]) -> Option<usize> {
    buf.windows(2).position(|w| w == b"\r\n")
}

async fn handle_tcp_connection(
    state: Arc<AppState>,
    mut stream: TcpStream,
    mut shutdown_rx: watch::Receiver<bool>,
) {
    let mut read_buf: Vec<u8> = Vec::with_capacity(4096);

    loop {
        if *shutdown_rx.borrow() {
            break;
        }

        let req_res = tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
                continue;
            }
            res = read_http_request(&mut stream, &mut read_buf) => res,
        };

        let req = match req_res {
            Ok(r) => r,
            Err(HttpReadError::Eof) => break,
            Err(HttpReadError::PayloadTooLarge) => {
                let _ = write_json_response(
                    &mut stream,
                    413,
                    "Payload Too Large",
                    &jsonrpc_error(Value::Null, -32600, "请求体超过 2MB 安全上限"),
                    &[],
                    false,
                )
                .await;
                break;
            }
            Err(HttpReadError::Timeout) => {
                if !read_buf.is_empty() {
                    let _ = write_json_response(
                        &mut stream,
                        408,
                        "Request Timeout",
                        &jsonrpc_error(Value::Null, -32600, "读取 HTTP 请求超时"),
                        &[],
                        false,
                    )
                    .await;
                }
                break;
            }
            Err(HttpReadError::BadRequest(msg)) => {
                let _ = write_json_response(
                    &mut stream,
                    400,
                    "Bad Request",
                    &jsonrpc_error(Value::Null, -32600, msg),
                    &[],
                    false,
                )
                .await;
                break;
            }
        };

        let keep_alive = req.keep_alive;

        // DNS rebinding guard: reject non-loopback Host headers.
        if let Some(host_hdr) = req.headers.get("host") {
            if !is_loopback_host(host_hdr) {
                let _ = write_json_response(
                    &mut stream,
                    403,
                    "Forbidden",
                    &jsonrpc_error(Value::Null, -32003, "安全限制：仅允许本机回环地址访问 MCP 服务"),
                    &[],
                    false,
                )
                .await;
                break;
            }
        }

        let cors_headers = build_safe_cors_headers(req.headers.get("origin").map(String::as_str));

        if req.method == "OPTIONS" {
            let mut extra = cors_headers;
            extra.push((
                "Access-Control-Allow-Methods".to_string(),
                "GET, POST, DELETE, OPTIONS".to_string(),
            ));
            extra.push((
                "Access-Control-Allow-Headers".to_string(),
                "Authorization, Content-Type, Accept, Mcp-Session-Id".to_string(),
            ));
            if write_empty_response(&mut stream, 204, "No Content", &extra, keep_alive)
                .await
                .is_err()
                || !keep_alive
            {
                break;
            }
            continue;
        }

        let (path, query_map) = split_target_and_query(&req.target);

        // Public health probe (no credentials or connection info leaked).
        if req.method == "GET" && path == "/health" {
            let body = json!({
                "status": "ok",
                "running": true,
                "toolCount": MCP_TOOL_COUNT
            });
            if write_json_response(&mut stream, 200, "OK", &body, &cors_headers, keep_alive)
                .await
                .is_err()
                || !keep_alive
            {
                break;
            }
            continue;
        }

        // Enforce Bearer token or `?token=...` auth (constant-time compare).
        let cfg = state.mcp_server.current_config();
        let mut authed_via_query_token: Option<String> = None;
        if cfg.require_auth_token {
            let header_tok =
                extract_bearer_token(req.headers.get("authorization").map(String::as_str));
            let query_tok = query_map.get("token").map(String::as_str);

            let provided = match (header_tok, query_tok) {
                (Some(tok), _) => Some(tok),
                (None, Some(tok)) => {
                    authed_via_query_token = Some(tok.to_string());
                    Some(tok)
                }
                (None, None) => None,
            };

            let authorized =
                provided.is_some_and(|cand| constant_time_eq_str(cand, &cfg.auth_token));

            if !authorized {
                let mut extra = cors_headers;
                extra.push((
                    "WWW-Authenticate".to_string(),
                    "Bearer realm=\"pacer-mcp\"".to_string(),
                ));
                if write_json_response(
                    &mut stream,
                    401,
                    "Unauthorized",
                    &jsonrpc_error(
                        Value::Null,
                        -32001,
                        "未授权访问：缺少或无效的 MCP 访问令牌（请提供 Authorization: Bearer <token>）",
                    ),
                    &extra,
                    keep_alive,
                )
                .await
                .is_err()
                    || !keep_alive
                {
                    break;
                }
                continue;
            }
        }

        let write_res = match (req.method.as_str(), path) {
            // Streamable HTTP endpoint
            ("POST", "/mcp") => match serde_json::from_slice::<Value>(&req.body) {
                Err(err) => {
                    write_json_response(
                        &mut stream,
                        400,
                        "Bad Request",
                        &jsonrpc_error(Value::Null, -32700, &format!("JSON 解析失败: {err}")),
                        &cors_headers,
                        keep_alive,
                    )
                    .await
                }
                Ok(payload) => {
                    let mut extra = cors_headers;
                    let session_id = req
                        .headers
                        .get("mcp-session-id")
                        .cloned()
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or_else(|| Uuid::new_v4().to_string());
                    extra.push(("Mcp-Session-Id".to_string(), session_id));

                    match handle_jsonrpc_payload(&state, "streamable_http", payload).await {
                        Some(resp) => {
                            write_json_response(&mut stream, 200, "OK", &resp, &extra, keep_alive)
                                .await
                        }
                        None => {
                            write_empty_response(&mut stream, 202, "Accepted", &extra, keep_alive)
                                .await
                        }
                    }
                }
            },
            ("DELETE", "/mcp") => {
                write_json_response(
                    &mut stream,
                    200,
                    "OK",
                    &json!({ "ok": true }),
                    &cors_headers,
                    keep_alive,
                )
                .await
            }
            ("GET", "/mcp") => {
                let mut extra = cors_headers;
                extra.push(("Allow".to_string(), "POST, DELETE, OPTIONS".to_string()));
                write_json_response(
                    &mut stream,
                    405,
                    "Method Not Allowed",
                    &jsonrpc_error(
                        Value::Null,
                        -32600,
                        "Streamable HTTP 请使用 POST /mcp，经典 SSE 请连接 GET /sse",
                    ),
                    &extra,
                    keep_alive,
                )
                .await
            }
            // Classic HTTP+SSE stream (takes ownership of stream)
            ("GET", "/sse") => {
                handle_sse_stream(
                    state,
                    stream,
                    shutdown_rx,
                    cors_headers,
                    authed_via_query_token,
                )
                .await;
                return;
            }
            // Classic HTTP+SSE message ingestion
            ("POST", "/messages") => {
                let session_id = query_map
                    .get("sessionId")
                    .map(String::as_str)
                    .filter(|s| !s.is_empty());
                if let Some(sid) = session_id {
                    let tx = state
                        .mcp_server
                        .sse_sessions
                        .read()
                        .await
                        .get(sid)
                        .cloned();
                    match tx {
                        None => {
                            write_json_response(
                                &mut stream,
                                404,
                                "Not Found",
                                &jsonrpc_error(Value::Null, -32004, "SSE 会话不存在或已断开"),
                                &cors_headers,
                                keep_alive,
                            )
                            .await
                        }
                        Some(tx) => match serde_json::from_slice::<Value>(&req.body) {
                            Err(err) => {
                                write_json_response(
                                    &mut stream,
                                    400,
                                    "Bad Request",
                                    &jsonrpc_error(
                                        Value::Null,
                                        -32700,
                                        &format!("JSON 解析失败: {err}"),
                                    ),
                                    &cors_headers,
                                    keep_alive,
                                )
                                .await
                            }
                            Ok(payload) => {
                                let mut delivery_failed = false;
                                if let Some(resp) = handle_jsonrpc_payload(&state, "sse", payload).await {
                                    if let Ok(serialized) = serde_json::to_string(&resp) {
                                        if tx.send(serialized).await.is_err() {
                                            delivery_failed = true;
                                        }
                                    }
                                }
                                if delivery_failed {
                                    write_json_response(
                                        &mut stream,
                                        410,
                                        "Gone",
                                        &jsonrpc_error(Value::Null, -32004, "SSE 客户端连接已关闭"),
                                        &cors_headers,
                                        keep_alive,
                                    )
                                    .await
                                } else {
                                    write_json_response(
                                        &mut stream,
                                        202,
                                        "Accepted",
                                        &json!({ "status": "accepted" }),
                                        &cors_headers,
                                        keep_alive,
                                    )
                                    .await
                                }
                            }
                        },
                    }
                } else {
                    write_json_response(
                        &mut stream,
                        400,
                        "Bad Request",
                        &jsonrpc_error(Value::Null, -32602, "缺少 sessionId 查询参数"),
                        &cors_headers,
                        keep_alive,
                    )
                    .await
                }
            }
            _ => {
                write_json_response(
                    &mut stream,
                    404,
                    "Not Found",
                    &jsonrpc_error(
                        Value::Null,
                        -32601,
                        "未找到路由（支持 GET /health, POST /mcp, GET /sse, POST /messages）",
                    ),
                    &cors_headers,
                    keep_alive,
                )
                .await
            }
        };

        if write_res.is_err() || !keep_alive {
            break;
        }
    }

    let _ = stream.shutdown().await;
}

async fn handle_sse_stream(
    state: Arc<AppState>,
    mut stream: TcpStream,
    mut shutdown_rx: watch::Receiver<bool>,
    cors_headers: Vec<(String, String)>,
    query_token_for_endpoint: Option<String>,
) {
    let session_id = Uuid::new_v4().to_string();
    let (tx, mut rx) = mpsc::channel::<String>(128);

    {
        let mut sessions = state.mcp_server.sse_sessions.write().await;
        if sessions.len() >= MAX_SSE_SESSIONS {
            drop(sessions);
            let _ = write_json_response(
                &mut stream,
                503,
                "Service Unavailable",
                &jsonrpc_error(Value::Null, -32005, "活跃 SSE 会话数已达上限，请稍后重试"),
                &cors_headers,
                false,
            )
            .await;
            return;
        }
        sessions.insert(session_id.clone(), tx);
    }

    let mut header_block = String::from(
        "HTTP/1.1 200 OK\r\n\
         Content-Type: text/event-stream; charset=utf-8\r\n\
         Cache-Control: no-cache, no-transform\r\n\
         Connection: keep-alive\r\n\
         X-Accel-Buffering: no\r\n",
    );
    for (k, v) in &cors_headers {
        header_block.push_str(&format!("{k}: {v}\r\n"));
    }
    header_block.push_str("\r\n");

    let endpoint_path = match query_token_for_endpoint {
        Some(tok) => format!("/messages?sessionId={session_id}&token={tok}"),
        None => format!("/messages?sessionId={session_id}"),
    };
    let endpoint_event = format!("event: endpoint\ndata: {endpoint_path}\n\n");

    if stream.write_all(header_block.as_bytes()).await.is_err()
        || stream.write_all(endpoint_event.as_bytes()).await.is_err()
        || stream.flush().await.is_err()
    {
        state.mcp_server.sse_sessions.write().await.remove(&session_id);
        return;
    }

    let mut keepalive = tokio::time::interval(SSE_KEEPALIVE_INTERVAL);
    keepalive.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    keepalive.tick().await; // consume immediate first tick

    loop {
        tokio::select! {
            _ = shutdown_rx.changed() => {
                if *shutdown_rx.borrow() {
                    break;
                }
            }
            maybe_msg = rx.recv() => {
                let Some(msg) = maybe_msg else {
                    break;
                };
                let frame = format!("event: message\ndata: {msg}\n\n");
                if stream.write_all(frame.as_bytes()).await.is_err()
                    || stream.flush().await.is_err()
                {
                    break;
                }
            }
            _ = keepalive.tick() => {
                if stream.write_all(b": keepalive\n\n").await.is_err()
                    || stream.flush().await.is_err()
                {
                    break;
                }
            }
        }
    }

    state.mcp_server.sse_sessions.write().await.remove(&session_id);
}

fn is_loopback_host(host: &str) -> bool {
    let trimmed = host.trim().to_ascii_lowercase();
    if trimmed.is_empty() {
        return true;
    }
    if let Some(rest) = trimmed.strip_prefix("[::1]") {
        return rest.is_empty() || rest.starts_with(':');
    }
    let host_only = trimmed.split(':').next().unwrap_or("");
    matches!(host_only, "127.0.0.1" | "localhost")
}

fn build_safe_cors_headers(origin: Option<&str>) -> Vec<(String, String)> {
    let Some(raw) = origin.map(str::trim).filter(|s| !s.is_empty()) else {
        return Vec::new();
    };
    let lower = raw.to_ascii_lowercase();
    let is_safe_origin = lower.starts_with("http://127.0.0.1")
        || lower.starts_with("http://localhost")
        || lower.starts_with("http://[::1]")
        || lower.starts_with("https://127.0.0.1")
        || lower.starts_with("https://localhost")
        || lower.starts_with("tauri://localhost")
        || lower.starts_with("http://tauri.localhost");
    if is_safe_origin {
        vec![
            ("Access-Control-Allow-Origin".to_string(), raw.to_string()),
            ("Vary".to_string(), "Origin".to_string()),
        ]
    } else {
        Vec::new()
    }
}

fn extract_bearer_token(header: Option<&str>) -> Option<&str> {
    let raw = header?.trim();
    let (scheme, token) = raw.split_once(char::is_whitespace)?;
    if scheme.eq_ignore_ascii_case("bearer") {
        let tok = token.trim();
        if !tok.is_empty() {
            return Some(tok);
        }
    }
    None
}

fn constant_time_eq_str(a: &str, b: &str) -> bool {
    if a.is_empty() || b.is_empty() {
        return false;
    }
    bool::from(a.as_bytes().ct_eq(b.as_bytes()))
}

fn split_target_and_query(target: &str) -> (&str, HashMap<String, String>) {
    let normalized = if let Some(rest) = target
        .strip_prefix("http://")
        .or_else(|| target.strip_prefix("https://"))
    {
        match rest.find('/') {
            Some(idx) => &rest[idx..],
            None => "/",
        }
    } else {
        target
    };
    let (path, qs) = match normalized.split_once('?') {
        Some((p, q)) => (p, Some(q)),
        None => (normalized, None),
    };
    let mut map = HashMap::new();
    if let Some(q) = qs {
        for pair in q.split('&') {
            if pair.is_empty() {
                continue;
            }
            let (k, v) = match pair.split_once('=') {
                Some((k, v)) => (percent_decode(k), percent_decode(v)),
                None => (percent_decode(pair), String::new()),
            };
            map.insert(k, v);
        }
    }
    (path, map)
}

fn percent_decode(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(val) = u8::from_str_radix(hex, 16) {
                    out.push(val);
                    i += 3;
                    continue;
                }
            }
        } else if bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

async fn write_json_response(
    stream: &mut TcpStream,
    status: u16,
    reason: &str,
    body: &Value,
    extra_headers: &[(String, String)],
    keep_alive: bool,
) -> std::io::Result<()> {
    let payload = serde_json::to_vec(body).unwrap_or_else(|_| b"{}".to_vec());
    let conn_val = if keep_alive { "keep-alive" } else { "close" };
    let mut resp = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Type: application/json; charset=utf-8\r\n\
         Content-Length: {}\r\n\
         Connection: {conn_val}\r\n",
        payload.len()
    );
    for (k, v) in extra_headers {
        resp.push_str(&format!("{k}: {v}\r\n"));
    }
    resp.push_str("\r\n");
    stream.write_all(resp.as_bytes()).await?;
    stream.write_all(&payload).await?;
    stream.flush().await
}

async fn write_empty_response(
    stream: &mut TcpStream,
    status: u16,
    reason: &str,
    extra_headers: &[(String, String)],
    keep_alive: bool,
) -> std::io::Result<()> {
    let conn_val = if keep_alive { "keep-alive" } else { "close" };
    let mut resp = format!(
        "HTTP/1.1 {status} {reason}\r\n\
         Content-Length: 0\r\n\
         Connection: {conn_val}\r\n"
    );
    for (k, v) in extra_headers {
        resp.push_str(&format!("{k}: {v}\r\n"));
    }
    resp.push_str("\r\n");
    stream.write_all(resp.as_bytes()).await?;
    stream.flush().await
}

// ============================================================================
// JSON-RPC 2.0 & MCP Protocol Dispatcher
// ============================================================================

fn jsonrpc_ok(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result
    })
}

fn jsonrpc_error(id: Value, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message
        }
    })
}

async fn handle_jsonrpc_payload(
    state: &Arc<AppState>,
    transport: &str,
    payload: Value,
) -> Option<Value> {
    match payload {
        Value::Array(items) => {
            if items.is_empty() {
                return Some(jsonrpc_error(Value::Null, -32600, "空批量 JSON-RPC 请求"));
            }
            let mut results = Vec::new();
            for item in items {
                if let Some(resp) = handle_single_jsonrpc(state, transport, item).await {
                    results.push(resp);
                }
            }
            if results.is_empty() {
                None
            } else {
                Some(Value::Array(results))
            }
        }
        other => handle_single_jsonrpc(state, transport, other).await,
    }
}

async fn handle_single_jsonrpc(
    state: &Arc<AppState>,
    transport: &str,
    msg: Value,
) -> Option<Value> {
    let Some(obj) = msg.as_object() else {
        return Some(jsonrpc_error(Value::Null, -32600, "JSON-RPC 请求必须为对象"));
    };

    let id = obj.get("id").cloned();
    let Some(method) = obj.get("method").and_then(Value::as_str) else {
        return id.map(|req_id| jsonrpc_error(req_id, -32600, "缺少 method 字段"));
    };
    let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));

    // Handle notifications (no `id` field -> no response sent).
    if matches!(
        method,
        "notifications/initialized"
            | "initialized"
            | "notifications/cancelled"
            | "notifications/roots/list_changed"
    ) {
        return id.map(|req_id| jsonrpc_ok(req_id, json!({})));
    }

    let req_id = id?;

    let result = match method {
        "initialize" => Ok(handle_initialize(&params)),
        "ping" => Ok(json!({})),
        "tools/list" => Ok(json!({ "tools": mcp_tool_definitions() })),
        "tools/call" => Ok(handle_tools_call(state, transport, &params).await),
        "resources/list" => Ok(json!({
            "resources": mcp_resource_definitions(),
            "resourceTemplates": pacer_mcp::mcp_resource_template_definitions()
        })),
        "resources/templates/list" => Ok(json!({
            "resourceTemplates": pacer_mcp::mcp_resource_template_definitions()
        })),
        "resources/read" => handle_resources_read(state, transport, &params).await,
        "prompts/list" => Ok(json!({ "prompts": mcp_prompt_definitions() })),
        "prompts/get" => handle_prompts_get(state, &params),
        other => Err((-32601, format!("不支持的 MCP 方法: {other}"))),
    };

    Some(match result {
        Ok(val) => jsonrpc_ok(req_id, val),
        Err((code, msg)) => jsonrpc_error(req_id, code, &msg),
    })
}

fn handle_initialize(params: &Value) -> Value {
    let requested = params
        .get("protocolVersion")
        .and_then(Value::as_str)
        .unwrap_or("2025-03-26");
    let negotiated = match requested {
        "2025-03-26" | "2024-11-05" => requested,
        _ => "2025-03-26",
    };

    json!({
        "protocolVersion": negotiated,
        "capabilities": {
            "tools": { "listChanged": false },
            "resources": { "subscribe": false, "listChanged": false },
            "prompts": { "listChanged": false }
        },
        "serverInfo": {
            "name": "pacer-mcp",
            "title": "Pacer Database MCP Server",
            "version": env!("CARGO_PKG_VERSION")
        },
        "instructions": "Pacer 本地数据库 MCP 服务：内置高危 SQL 与 Redis 安全策略引擎（默认严格只读）。建议先使用 list_connections、list_databases、list_tables、describe_table 浏览元信息，再通过 execute_query 执行只读查询；写入前请先调用 check_sql_policy 预检。"
    })
}

fn mcp_tool_definitions() -> Vec<Value> {
    vec![
        json!({
            "name": "list_connections",
            "description": "列出当前 MCP 安全策略授权访问的数据库连接清单（仅返回安全元信息，绝不包含密码或私钥）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "env": {
                        "type": "string",
                        "description": "可选，按环境筛选（DEV / TEST / SIT / UAT / PROD）"
                    },
                    "dbType": {
                        "type": "string",
                        "description": "可选，按数据库引擎类型筛选（如 mysql / postgresql / sqlite / redis）"
                    }
                },
                "additionalProperties": false
            }
        }),
        json!({
            "name": "list_databases",
            "description": "列出指定连接下的所有数据库 / Schema 清单。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID（来自 list_connections）"
                    }
                },
                "required": ["connectionId"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "list_tables",
            "description": "列出指定连接与数据库下的表与视图清单。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "数据库或 Schema 名称"
                    }
                },
                "required": ["connectionId", "database"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "describe_table",
            "description": "查询指定表的字段结构、索引、外键关系，并可选择返回建表 DDL。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "数据库或 Schema 名称"
                    },
                    "table": {
                        "type": "string",
                        "description": "表名或视图名"
                    },
                    "includeDdl": {
                        "type": "boolean",
                        "description": "是否同时返回建表 DDL（默认 false）"
                    }
                },
                "required": ["connectionId", "database", "table"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "execute_query",
            "description": "执行只读 SQL 查询（强制只读校验 + 策略审查 + 返回行数截断 + 超时控制）。禁止通过本工具执行写入或 DDL。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，目标数据库/Schema 名称"
                    },
                    "sql": {
                        "type": "string",
                        "description": "要执行的只读 SQL 查询语句"
                    },
                    "limit": {
                        "type": "integer",
                        "minimum": 1,
                        "maximum": 5000,
                        "description": "可选，最大返回行数（受策略 maxQueryRows 上限约束）"
                    }
                },
                "required": ["connectionId", "sql"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "explain_sql",
            "description": "查看单条 SQL 语句的执行计划（禁止多语句与写入型 EXPLAIN ANALYZE）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "目标数据库/Schema 名称"
                    },
                    "sql": {
                        "type": "string",
                        "description": "待分析执行计划的单条 SQL"
                    }
                },
                "required": ["connectionId", "database", "sql"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "execute_write_sql",
            "description": "在当前 MCP 安全策略全部规则放行前提下执行写入/变更 SQL（默认在严格只读模式、生产环境或命中高危规则如无 WHERE DELETE/UPDATE、1=1 永真绕过、TRUNCATE、DROP 时立即拦截）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，目标数据库/Schema 名称"
                    },
                    "sql": {
                        "type": "string",
                        "description": "待执行的 SQL 写入或变更语句"
                    }
                },
                "required": ["connectionId", "sql"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "execute_redis_command",
            "description": "在 Redis 数据源上执行经安全策略评估放行的 Redis 命令（自动拦截 FLUSHALL / FLUSHDB / CONFIG / KEYS / SHUTDOWN 等高危命令）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标 Redis 数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，Redis 逻辑库编号（如 0）"
                    },
                    "command": {
                        "type": "string",
                        "description": "单条 Redis 命令（如 GET key 或 SCAN 0 COUNT 50）"
                    }
                },
                "required": ["connectionId", "command"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "check_sql_policy",
            "description": "纯演练校验 SQL 或 Redis 命令是否符合当前 MCP 安全策略，不会实际触碰任何数据库。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "sql": {
                        "type": "string",
                        "description": "待校验的 SQL 语句或 Redis 命令"
                    },
                    "connectionId": {
                        "type": "string",
                        "description": "可选，关联数据源连接 ID（自动继承其数据库类型、环境与只读属性并校验白名单）"
                    },
                    "dbType": {
                        "type": "string",
                        "description": "可选，数据库引擎类型（默认 mysql）"
                    },
                    "env": {
                        "type": "string",
                        "description": "可选，环境级别（DEV / TEST / PROD）"
                    },
                    "readOnly": {
                        "type": "boolean",
                        "description": "可选，是否按只读连接模拟评估"
                    }
                },
                "required": ["sql"],
                "additionalProperties": false
            }
        }),
        json!({
            "name": "explain_visual_plan",
            "description": "生成结构化可视化执行计划算子树，自动识别瓶颈节点、预估与实际行数偏差以及全表扫描/临时排序告警（仅支持单条只读 SQL，生产环境禁止开启 analyze）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，数据库或 Schema 名称"
                    },
                    "sql": {
                        "type": "string",
                        "description": "待分析的单条只读 SQL 语句"
                    },
                    "analyze": {
                        "type": "boolean",
                        "description": "可选，是否执行实际耗时统计（默认 false；生产环境 PROD 强制禁止）"
                    }
                },
                "required": ["connectionId", "sql"],
                "additionalProperties": true
            }
        }),
        json!({
            "name": "advise_sql_indexes",
            "description": "基于查询谓词、排序分组及现网表索引元数据生成最左前缀组合索引建议与冗余索引清理提示（严格只读）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，数据库或 Schema 名称"
                    },
                    "sql": {
                        "type": "string",
                        "description": "待分析的单条只读 SQL 查询语句"
                    }
                },
                "required": ["connectionId", "sql"],
                "additionalProperties": true
            }
        }),
        json!({
            "name": "find_object_usages",
            "description": "检索目标表或列在数据库视图、存储过程、触发器与外键中的依赖引用，用于改表或重构前的影响面评估（只读）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "connectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "database": {
                        "type": "string",
                        "description": "可选，数据库或 Schema 名称"
                    },
                    "targetName": {
                        "type": "string",
                        "description": "要排查引用的表名或列名"
                    },
                    "parentTable": {
                        "type": "string",
                        "description": "可选，排查列引用时的所属表名"
                    }
                },
                "required": ["connectionId", "targetName"],
                "additionalProperties": true
            }
        }),
        json!({
            "name": "compare_table_schemas",
            "description": "跨数据源或跨库对比两张表的字段类型、可空性、主键、默认值及索引差异（严格只读，双端均遵循连接白名单与企业受管策略锁）。",
            "inputSchema": {
                "type": "object",
                "properties": {
                    "sourceConnectionId": {
                        "type": "string",
                        "description": "源数据源连接 ID"
                    },
                    "sourceDatabase": {
                        "type": "string",
                        "description": "可选，源数据库或 Schema 名称"
                    },
                    "sourceTable": {
                        "type": "string",
                        "description": "源表名"
                    },
                    "targetConnectionId": {
                        "type": "string",
                        "description": "目标数据源连接 ID"
                    },
                    "targetDatabase": {
                        "type": "string",
                        "description": "可选，目标数据库或 Schema 名称"
                    },
                    "targetTable": {
                        "type": "string",
                        "description": "目标表名"
                    }
                },
                "required": ["sourceConnectionId", "sourceTable", "targetConnectionId", "targetTable"],
                "additionalProperties": true
            }
        }),
    ]
}

fn mcp_resource_definitions() -> Vec<Value> {
    vec![
        json!({
            "uri": "pacer://connections",
            "name": "Authorized Connections",
            "description": "当前 MCP 策略允许访问的数据源连接清单（脱敏，不含密码或私钥）",
            "mimeType": "application/json"
        }),
        json!({
            "uri": "pacer://policy",
            "name": "Active MCP Security Policy",
            "description": "当前生效的 AI MCP 权限矩阵与高危操作拦截策略配置",
            "mimeType": "application/json"
        }),
        json!({
            "uri": "pacer://connection/{id}/table/{db}/{table}/ddl",
            "name": "Table DDL Resource",
            "description": "读取指定授权数据源连接下指定表的建表 DDL 结构（严格受连接授权与企业受管策略保护）",
            "mimeType": "text/plain"
        }),
    ]
}

async fn handle_resources_read(
    state: &Arc<AppState>,
    transport: &str,
    params: &Value,
) -> Result<Value, (i64, String)> {
    let started = Instant::now();
    let uri = params
        .get("uri")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| (-32602, "缺少 uri 参数".to_string()))?;

    let cfg = state.mcp_server.current_config();
    match uri {
        "pacer://connections" => {
            if !cfg.policy.operations.allow_metadata {
                return Err((-32003, "当前 MCP 策略未开启元数据浏览权限".to_string()));
            }
            let conns = collect_authorized_connections(state, &cfg.policy, None, None);
            let mut payload = json!({
                "untrusted_data": true,
                "trust_notice": pacer_mcp::UNTRUSTED_DATA_NOTICE,
                "total": conns.len(),
                "connections": conns
            });
            state.redactor.redact_json_value(&mut payload);
            let text = serde_json::to_string_pretty(&payload).unwrap_or_else(|_| "{}".to_string());
            Ok(json!({
                "contents": [{
                    "uri": "pacer://connections",
                    "mimeType": "application/json",
                    "text": text,
                    "_meta": {
                        "untrusted_data": true,
                        "trust_notice": pacer_mcp::UNTRUSTED_DATA_NOTICE
                    }
                }]
            }))
        }
        "pacer://policy" => {
            // Only expose policy rules; NEVER expose authToken!
            let text = serde_json::to_string_pretty(&cfg.policy).unwrap_or_else(|_| "{}".to_string());
            Ok(json!({
                "contents": [{
                    "uri": "pacer://policy",
                    "mimeType": "application/json",
                    "text": text
                }]
            }))
        }
        other => {
            if let Some((conn_id, db_name, table_name)) =
                pacer_mcp::parse_table_ddl_resource_uri(other)
            {
                if !cfg.policy.operations.allow_metadata {
                    let msg = "当前 MCP 策略未开启元数据浏览权限（resources/read）".to_string();
                    log_tool_audit(
                        state,
                        transport,
                        "resources/read",
                        None,
                        Some(&conn_id),
                        Some(&db_name),
                        other,
                        "BLOCKED",
                        vec!["OPERATION_METADATA_DENIED".to_string()],
                        msg.clone(),
                        started,
                        0,
                    );
                    return Err((-32003, msg));
                }
                let profile = match resolve_authorized_profile(state, &conn_id, &cfg.policy) {
                    Ok(p) => p,
                    Err((blocked, rule_ids, msg)) => {
                        log_tool_audit(
                            state,
                            transport,
                            "resources/read",
                            None,
                            Some(&conn_id),
                            Some(&db_name),
                            other,
                            if blocked { "BLOCKED" } else { "ERROR" },
                            rule_ids,
                            msg.clone(),
                            started,
                            0,
                        );
                        return Err((if blocked { -32003 } else { -32602 }, msg));
                    }
                };
                match commands::get_table_ddl_cmd(
                    state,
                    profile.id.clone(),
                    db_name.clone(),
                    table_name.clone(),
                )
                .await
                {
                    Ok(raw_ddl) => {
                        let safe_ddl = state.redactor.redact_text(&raw_ddl);
                        let annotated = format!(
                            "-- [untrusted_data=true] {}\n{}",
                            pacer_mcp::UNTRUSTED_DATA_NOTICE,
                            safe_ddl
                        );
                        log_tool_audit(
                            state,
                            transport,
                            "resources/read",
                            Some(&profile),
                            None,
                            Some(&db_name),
                            other,
                            "ALLOWED",
                            Vec::new(),
                            format!("已读取表 {db_name}.{table_name} 的 DDL 资源"),
                            started,
                            1,
                        );
                        return Ok(json!({
                            "contents": [{
                                "uri": other,
                                "mimeType": "text/plain",
                                "text": annotated,
                                "_meta": {
                                    "untrusted_data": true,
                                    "trust_notice": pacer_mcp::UNTRUSTED_DATA_NOTICE
                                }
                            }]
                        }));
                    }
                    Err(err) => {
                        let safe_err = state.redactor.redact_text(&err);
                        log_tool_audit(
                            state,
                            transport,
                            "resources/read",
                            Some(&profile),
                            None,
                            Some(&db_name),
                            other,
                            "ERROR",
                            Vec::new(),
                            safe_err.clone(),
                            started,
                            0,
                        );
                        return Err((-32000, safe_err));
                    }
                }
            }
            Err((-32602, format!("未找到 MCP 资源 URI: {other}")))
        }
    }
}

fn mcp_prompt_definitions() -> Vec<Value> {
    let mut prompts = vec![
        json!({
            "name": "explore_database_schema",
            "description": "安全探索数据源库表结构并生成只读分析 SQL 的标准工作流提示词",
            "arguments": [
                {
                    "name": "connectionId",
                    "description": "目标数据源连接 ID",
                    "required": true
                },
                {
                    "name": "question",
                    "description": "想了解的业务问题或分析目标",
                    "required": true
                }
            ]
        }),
        json!({
            "name": "audit_sql_safety",
            "description": "在执行任何变更前对 SQL 进行高危风险检查与改写建议",
            "arguments": [
                {
                    "name": "sql",
                    "description": "待审查的 SQL 语句",
                    "required": true
                }
            ]
        }),
    ];
    prompts.extend(pacer_mcp::mcp_prompt_definitions());
    prompts
}

fn handle_prompts_get(state: &Arc<AppState>, params: &Value) -> Result<Value, (i64, String)> {
    let name = params
        .get("name")
        .and_then(Value::as_str)
        .ok_or_else(|| (-32602, "缺少 prompt name 参数".to_string()))?;
    let args = params.get("arguments").and_then(Value::as_object);
    match name {
        "explore_database_schema" => {
            let conn_id = state.redactor.redact_text(
                args.and_then(|a| a.get("connectionId").or_else(|| a.get("connection_id")))
                    .and_then(Value::as_str)
                    .unwrap_or("<connectionId>"),
            );
            let question = state.redactor.redact_text(
                args.and_then(|a| a.get("question"))
                    .and_then(Value::as_str)
                    .unwrap_or("分析核心业务表结构"),
            );
            Ok(json!({
                "description": "安全探索库表结构并生成只读查询",
                "messages": [{
                    "role": "user",
                    "content": {
                        "type": "text",
                        "text": format!(
                            "请针对连接 {conn_id} 回答问题：{question}。请先调用 list_databases、list_tables 与 describe_table 了解真实字段名，再构造带 LIMIT 的只读 SQL 通过 execute_query 获取结果，严禁猜测表名或执行写操作。"
                        )
                    }
                }]
            }))
        }
        "audit_sql_safety" => {
            let sql = state.redactor.redact_text(
                args.and_then(|a| a.get("sql"))
                    .and_then(Value::as_str)
                    .unwrap_or(""),
            );
            Ok(json!({
                "description": "变更 SQL 安全预检与改写建议",
                "messages": [{
                    "role": "user",
                    "content": {
                        "type": "text",
                        "text": format!(
                            "请先调用 check_sql_policy 审查以下 SQL 是否存在无 WHERE、永真条件、TRUNCATE/DROP 或多语句风险，并给出安全的改写方案：\n```sql\n{sql}\n```"
                        )
                    }
                }]
            }))
        }
        other => pacer_mcp::render_mcp_prompt(other, args, state.redactor.as_ref()),
    }
}

// ============================================================================
// MCP Tool Execution & Policy Enforcement
// ============================================================================

fn tool_ok(mut payload: Value) -> Value {
    let redactor = pacer_security::Redactor::global();
    redactor.redact_json_value(&mut payload);
    if let Value::Object(ref mut map) = payload {
        if !map.contains_key("meta") && !map.contains_key("untrusted_data") {
            map.insert("untrusted_data".to_string(), json!(true));
        }
    }
    let text = serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string());
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": false
    })
}

fn tool_ok_isolated(state: &AppState, payload: Value, started: Instant) -> Value {
    let wrapped = pacer_mcp::wrap_isolated_payload(
        "allow_read_only",
        payload,
        started.elapsed().as_millis() as u64,
        &state.redactor,
    );
    tool_ok(wrapped)
}

fn tool_err_state(state: &AppState, mut payload: Value) -> Value {
    state.redactor.redact_json_value(&mut payload);
    tool_err(payload)
}

fn req_str_arg_any<'a>(args: &'a Value, keys: &[&str]) -> Result<&'a str, String> {
    for key in keys {
        if let Some(val) = args
            .get(*key)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Ok(val);
        }
    }
    Err(format!("缺少必需参数: {}", keys[0]))
}

fn opt_str_arg_any(args: &Value, keys: &[&str]) -> Option<String> {
    for key in keys {
        if let Some(val) = args
            .get(*key)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            return Some(val.to_string());
        }
    }
    None
}

fn default_db_for_mcp_profile(profile: &ConnectionProfile) -> String {
    match &profile.mode {
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string),
        ConnectionMode::PacerManaged { .. } => profile.fingerprint.database.clone(),
    }
    .unwrap_or_else(|| "main".to_string())
}

fn tool_err(mut payload: Value) -> Value {
    let redactor = pacer_security::Redactor::global();
    redactor.redact_json_value(&mut payload);
    let text = serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string());
    json!({
        "content": [{ "type": "text", "text": text }],
        "isError": true
    })
}

fn is_profile_read_only(profile: &ConnectionProfile) -> bool {
    matches!(
        &profile.mode,
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } if d.read_only
    ) || !profile.capabilities.can_dml
}

fn sanitize_profile_for_mcp(profile: &ConnectionProfile) -> Value {
    let mode_label = match &profile.mode {
        ConnectionMode::Direct(_) => "direct",
        ConnectionMode::Hybrid {
            prefer_server_proxy: true,
            ..
        } => "hybrid_proxy",
        ConnectionMode::Hybrid {
            prefer_server_proxy: false,
            ..
        } => "hybrid_direct",
        ConnectionMode::PacerManaged { .. } => "pacer_managed",
    };
    json!({
        "id": profile.id,
        "name": profile.name,
        "dbType": profile.db_type.as_pacer_db_type(),
        "env": profile.env.as_str(),
        "host": profile.fingerprint.host,
        "port": profile.fingerprint.port,
        "database": profile.fingerprint.database,
        "readOnly": is_profile_read_only(profile),
        "mode": mode_label,
        "comment": profile.comment,
        "tags": profile.tags
    })
}

fn collect_authorized_connections(
    state: &AppState,
    policy: &McpPolicyConfigDto,
    env_filter: Option<&str>,
    db_type_filter: Option<&str>,
) -> Vec<Value> {
    let all = commands::list_connections(state).unwrap_or_default();
    let server_allows_mcp = state.server_allows_local_mcp();
    let target_env = env_filter
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(EnvLevel::from_str_loose);
    let target_db = db_type_filter
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(DbEngineType::from_str_loose);

    all.into_iter()
        .filter(|p| policy.is_profile_allowed(p, server_allows_mcp).is_ok())
        .filter(|p| target_env.is_none_or(|e| p.env == e))
        .filter(|p| {
            target_db.as_ref().is_none_or(|d| {
                p.db_type == *d
                    || p.db_type
                        .canonical_family()
                        .eq_ignore_ascii_case(d.canonical_family())
            })
        })
        .map(|p| sanitize_profile_for_mcp(&p))
        .collect()
}

fn resolve_authorized_profile(
    state: &AppState,
    connection_id: &str,
    policy: &McpPolicyConfigDto,
) -> Result<ConnectionProfile, (bool, Vec<String>, String)> {
    let cid = connection_id.trim();
    if cid.is_empty() {
        return Err((false, Vec::new(), "connectionId 不能为空".to_string()));
    }
    if !policy.is_connection_allowed(cid) {
        return Err((
            true,
            vec!["CONNECTION_NOT_AUTHORIZED".to_string()],
            format!("安全策略已拦截：连接「{cid}」未加入 MCP 授权连接白名单"),
        ));
    }
    let all = commands::list_connections(state).unwrap_or_default();
    let profile = all
        .into_iter()
        .find(|p| p.id == cid)
        .ok_or_else(|| (false, Vec::new(), format!("未找到指定数据源连接: {cid}")))?;
    if let Err(reason) = policy.is_profile_allowed(&profile, state.server_allows_local_mcp()) {
        return Err((
            true,
            vec!["MANAGED_CONNECTION_MCP_BLOCKED".to_string()],
            reason,
        ));
    }
    Ok(profile)
}

fn make_preview(raw: &str) -> String {
    let sanitized = sanitize_sql_for_history(raw);
    let mut single_line = String::with_capacity(sanitized.len().min(MAX_AUDIT_PREVIEW_CHARS + 16));
    let mut prev_ws = false;
    let mut char_count = 0usize;
    for ch in sanitized.chars() {
        if char_count >= MAX_AUDIT_PREVIEW_CHARS {
            single_line.push_str(" ...");
            break;
        }
        if ch.is_whitespace() {
            if !prev_ws && !single_line.is_empty() {
                single_line.push(' ');
                char_count += 1;
                prev_ws = true;
            }
        } else {
            single_line.push(ch);
            char_count += 1;
            prev_ws = false;
        }
    }
    single_line
}

#[allow(clippy::too_many_arguments)]
fn log_tool_audit(
    state: &AppState,
    transport: &str,
    tool_name: &str,
    profile: Option<&ConnectionProfile>,
    fallback_profile_id: Option<&str>,
    database: Option<&str>,
    statement_preview: &str,
    decision: &str,
    rule_ids: Vec<String>,
    message: String,
    started: Instant,
    row_count: usize,
) {
    state.mcp_server.record_audit(McpAuditEntryDto {
        id: Uuid::new_v4().to_string(),
        timestamp: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
        transport: transport.to_string(),
        tool_name: tool_name.to_string(),
        profile_id: profile
            .map(|p| p.id.clone())
            .or_else(|| fallback_profile_id.map(ToString::to_string)),
        profile_name: profile.map(|p| p.name.clone()),
        database: database.map(ToString::to_string),
        statement_preview: make_preview(statement_preview),
        decision: decision.to_string(),
        rule_ids,
        message,
        duration_ms: started.elapsed().as_millis() as u64,
        row_count,
    });
}

fn req_str_arg<'a>(args: &'a Value, key: &str) -> Result<&'a str, String> {
    args.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| format!("缺少必需参数: {key}"))
}

fn opt_str_arg(args: &Value, key: &str) -> Option<String> {
    args.get(key)
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
}

async fn handle_tools_call(state: &Arc<AppState>, transport: &str, params: &Value) -> Value {
    let started = Instant::now();
    let Some(tool_name) = params.get("name").and_then(Value::as_str) else {
        return tool_err(json!({ "error": "缺少工具名称 name" }));
    };
    let args = params.get("arguments").cloned().unwrap_or_else(|| json!({}));
    let policy = state.mcp_server.current_config().policy;

    match tool_name {
        "list_connections" => {
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限，已拒绝列出连接".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    None,
                    None,
                    "list_connections",
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "ruleIds": ["OPERATION_METADATA_DENIED"],
                    "message": msg
                }));
            }
            let env_f = opt_str_arg(&args, "env");
            let db_f = opt_str_arg(&args, "dbType");
            let list = collect_authorized_connections(
                state,
                &policy,
                env_f.as_deref(),
                db_f.as_deref(),
            );
            let count = list.len();
            log_tool_audit(
                state,
                transport,
                tool_name,
                None,
                None,
                None,
                "list_connections",
                "ALLOWED",
                Vec::new(),
                format!("返回 {count} 个授权数据源连接"),
                started,
                count,
            );
            tool_ok(json!({
                "total": count,
                "restricted": policy.restrict_connections,
                "connections": list
            }))
        }
        "list_databases" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限（list_databases）".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    Some(conn_id),
                    None,
                    "list_databases",
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({ "blocked": true, "ruleIds": ["OPERATION_METADATA_DENIED"], "message": msg }));
            }
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        None,
                        "list_databases",
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };
            match commands::list_databases_cmd(state, profile.id.clone(), None).await {
                Ok(dbs) => {
                    let count = dbs.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        None,
                        "list_databases",
                        "ALLOWED",
                        Vec::new(),
                        format!("获取到 {count} 个数据库"),
                        started,
                        count,
                    );
                    tool_ok(json!({
                        "connectionId": profile.id,
                        "connectionName": profile.name,
                        "databases": dbs
                    }))
                }
                Err(err) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        None,
                        "list_databases",
                        "ERROR",
                        Vec::new(),
                        err.clone(),
                        started,
                        0,
                    );
                    tool_err(json!({ "error": err }))
                }
            }
        }
        "list_tables" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = match req_str_arg(&args, "database") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限（list_tables）".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    Some(conn_id),
                    Some(db_name),
                    "list_tables",
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({ "blocked": true, "ruleIds": ["OPERATION_METADATA_DENIED"], "message": msg }));
            }
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        Some(db_name),
                        "list_tables",
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };
            match commands::list_tables_cmd(state, profile.id.clone(), db_name.to_string()).await {
                Ok(tables) => {
                    let count = tables.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(db_name),
                        &format!("list_tables {db_name}"),
                        "ALLOWED",
                        Vec::new(),
                        format!("获取到 {count} 张表/视图"),
                        started,
                        count,
                    );
                    tool_ok(json!({
                        "connectionId": profile.id,
                        "database": db_name,
                        "total": count,
                        "tables": tables
                    }))
                }
                Err(err) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(db_name),
                        &format!("list_tables {db_name}"),
                        "ERROR",
                        Vec::new(),
                        err.clone(),
                        started,
                        0,
                    );
                    tool_err(json!({ "error": err }))
                }
            }
        }
        "describe_table" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = match req_str_arg(&args, "database") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let table_name = match req_str_arg(&args, "table") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let include_ddl = args
                .get("includeDdl")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限（describe_table）".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    Some(conn_id),
                    Some(db_name),
                    &format!("describe_table {db_name}.{table_name}"),
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({ "blocked": true, "ruleIds": ["OPERATION_METADATA_DENIED"], "message": msg }));
            }
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        Some(db_name),
                        &format!("describe_table {db_name}.{table_name}"),
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };
            let columns = match commands::list_columns_cmd(
                state,
                profile.id.clone(),
                db_name.to_string(),
                table_name.to_string(),
            )
            .await
            {
                Ok(cols) => cols,
                Err(err) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(db_name),
                        &format!("describe_table {db_name}.{table_name}"),
                        "ERROR",
                        Vec::new(),
                        err.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "error": err }));
                }
            };
            let indexes = commands::list_indexes_cmd(
                state,
                profile.id.clone(),
                db_name.to_string(),
                table_name.to_string(),
            )
            .await
            .unwrap_or_default();
            let foreign_keys = commands::list_foreign_keys_cmd(
                state,
                profile.id.clone(),
                db_name.to_string(),
                table_name.to_string(),
            )
            .await
            .unwrap_or_default();
            let ddl = if include_ddl {
                commands::get_table_ddl_cmd(
                    state,
                    profile.id.clone(),
                    db_name.to_string(),
                    table_name.to_string(),
                )
                .await
                .ok()
            } else {
                None
            };
            let col_count = columns.len();
            log_tool_audit(
                state,
                transport,
                tool_name,
                Some(&profile),
                None,
                Some(db_name),
                &format!("describe_table {db_name}.{table_name}"),
                "ALLOWED",
                Vec::new(),
                format!("返回 {col_count} 个字段与 {} 个索引", indexes.len()),
                started,
                col_count,
            );
            tool_ok(json!({
                "connectionId": profile.id,
                "database": db_name,
                "table": table_name,
                "columns": columns,
                "indexes": indexes,
                "foreignKeys": foreign_keys,
                "ddl": ddl
            }))
        }
        "execute_query" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = opt_str_arg(&args, "database");
            let req_limit = args
                .get("limit")
                .and_then(Value::as_u64)
                .and_then(|v| u32::try_from(v).ok());

            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        db_name.as_deref(),
                        sql,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };

            if matches!(profile.db_type, DbEngineType::Redis) {
                let msg = "当前连接为 Redis 引擎，请改用 execute_redis_command 工具执行命令".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    sql,
                    "ERROR",
                    Vec::new(),
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({ "error": msg }));
            }

            let is_ro = is_profile_read_only(&profile);
            let eval = evaluate_mcp_statement(sql, &profile.db_type, profile.env, is_ro, &policy);
            if !eval.allowed {
                let rule_ids: Vec<String> =
                    eval.violations.iter().map(|v| v.rule_id.clone()).collect();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    sql,
                    "BLOCKED",
                    rule_ids.clone(),
                    eval.summary.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "operationKind": eval.operation_kind,
                    "summary": eval.summary,
                    "ruleIds": rule_ids,
                    "violations": eval.violations
                }));
            }

            // Defense-in-depth: `execute_query` ALWAYS enforces read-only regardless of write flags.
            let ast_check = analyze_sql(sql, &profile.db_type);
            let is_strictly_readonly = matches!(ast_check.overall_kind, SqlAccessKind::ReadOnly)
                && matches!(
                    eval.operation_kind.as_str(),
                    "SELECT" | "METADATA" | "EXPLAIN"
                );
            if !is_strictly_readonly {
                let msg = format!(
                    "execute_query 仅允许执行只读查询（当前识别为 {}），写入或结构变更请改用 execute_write_sql 工具",
                    eval.operation_kind
                );
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    sql,
                    "BLOCKED",
                    vec!["READONLY_TOOL_WRITE_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "ruleIds": ["READONLY_TOOL_WRITE_DENIED"],
                    "message": msg,
                    "suggestion": "如需在非生产环境执行受控写入，请改用 execute_write_sql 并确保策略已授权"
                }));
            }

            let eff_limit = req_limit
                .unwrap_or(policy.max_query_rows)
                .clamp(1, policy.max_query_rows);
            execute_and_collect_mcp(
                state,
                transport,
                tool_name,
                &profile,
                db_name,
                sql,
                eff_limit,
                policy.query_timeout_sec,
                &eval.operation_kind,
                started,
            )
            .await
        }
        "explain_sql" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = match req_str_arg(&args, "database") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        Some(db_name),
                        sql,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };
            let is_ro = is_profile_read_only(&profile);
            let eval = evaluate_mcp_statement(sql, &profile.db_type, profile.env, is_ro, &policy);
            if !eval.allowed {
                let rule_ids: Vec<String> =
                    eval.violations.iter().map(|v| v.rule_id.clone()).collect();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    Some(db_name),
                    sql,
                    "BLOCKED",
                    rule_ids.clone(),
                    eval.summary.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "summary": eval.summary,
                    "ruleIds": rule_ids,
                    "violations": eval.violations
                }));
            }
            match commands::explain_sql_cmd(
                state,
                profile.id.clone(),
                db_name.to_string(),
                sql.to_string(),
            )
            .await
            {
                Ok(res) => {
                    let row_cnt = res.rows.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(db_name),
                        sql,
                        "ALLOWED",
                        Vec::new(),
                        format!("EXPLAIN 返回 {row_cnt} 行执行计划"),
                        started,
                        row_cnt,
                    );
                    tool_ok(json!({
                        "connectionId": profile.id,
                        "database": db_name,
                        "explain": res
                    }))
                }
                Err(err) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(db_name),
                        sql,
                        "ERROR",
                        Vec::new(),
                        err.clone(),
                        started,
                        0,
                    );
                    tool_err(json!({ "error": err }))
                }
            }
        }
        "execute_write_sql" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = opt_str_arg(&args, "database");
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        db_name.as_deref(),
                        sql,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };

            let is_ro = is_profile_read_only(&profile);
            let eval = evaluate_mcp_statement(sql, &profile.db_type, profile.env, is_ro, &policy);
            if !eval.allowed {
                let rule_ids: Vec<String> =
                    eval.violations.iter().map(|v| v.rule_id.clone()).collect();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    sql,
                    "BLOCKED",
                    rule_ids.clone(),
                    eval.summary.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "operationKind": eval.operation_kind,
                    "summary": eval.summary,
                    "ruleIds": rule_ids,
                    "violations": eval.violations
                }));
            }

            execute_and_collect_mcp(
                state,
                transport,
                tool_name,
                &profile,
                db_name,
                sql,
                policy.max_query_rows,
                policy.query_timeout_sec,
                &eval.operation_kind,
                started,
            )
            .await
        }
        "execute_redis_command" => {
            let conn_id = match req_str_arg(&args, "connectionId") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let command = match req_str_arg(&args, "command") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let db_name = opt_str_arg(&args, "database");
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        db_name.as_deref(),
                        command,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err(json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }));
                }
            };
            if !matches!(profile.db_type, DbEngineType::Redis) {
                let msg = format!(
                    "目标连接「{}」引擎为 {}，并非 Redis，请改用 execute_query 或 execute_write_sql",
                    profile.name,
                    profile.db_type.as_pacer_db_type()
                );
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    command,
                    "ERROR",
                    Vec::new(),
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({ "error": msg }));
            }

            let is_ro = is_profile_read_only(&profile);
            let eval = evaluate_mcp_statement(
                command,
                &DbEngineType::Redis,
                profile.env,
                is_ro,
                &policy,
            );
            if !eval.allowed {
                let rule_ids: Vec<String> =
                    eval.violations.iter().map(|v| v.rule_id.clone()).collect();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    db_name.as_deref(),
                    command,
                    "BLOCKED",
                    rule_ids.clone(),
                    eval.summary.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "blocked": true,
                    "operationKind": eval.operation_kind,
                    "summary": eval.summary,
                    "ruleIds": rule_ids,
                    "violations": eval.violations
                }));
            }

            execute_and_collect_mcp(
                state,
                transport,
                tool_name,
                &profile,
                db_name,
                command,
                policy.max_query_rows,
                policy.query_timeout_sec,
                &eval.operation_kind,
                started,
            )
            .await
        }
        "check_sql_policy" => {
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err(json!({ "error": e })),
            };
            let conn_id = opt_str_arg(&args, "connectionId");
            let mut db_type = opt_str_arg(&args, "dbType")
                .map(|s| DbEngineType::from_str_loose(&s))
                .unwrap_or(DbEngineType::MySql);
            let mut env_level = opt_str_arg(&args, "env")
                .map(|s| EnvLevel::from_str_loose(&s))
                .unwrap_or(EnvLevel::Dev);
            let mut read_only = args
                .get("readOnly")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let mut matched_profile: Option<ConnectionProfile> = None;
            let mut conn_blocked = false;

            if let Some(ref cid) = conn_id {
                if !policy.is_connection_allowed(cid) {
                    conn_blocked = true;
                }
                if let Ok(all) = commands::list_connections(state) {
                    if let Some(p) = all.into_iter().find(|c| &c.id == cid) {
                        if opt_str_arg(&args, "dbType").is_none() {
                            db_type = p.db_type.clone();
                        }
                        if opt_str_arg(&args, "env").is_none() {
                            env_level = p.env;
                        }
                        if args.get("readOnly").is_none() {
                            read_only = is_profile_read_only(&p);
                        }
                        matched_profile = Some(p);
                    }
                }
            }

            let mut eval = evaluate_mcp_statement(sql, &db_type, env_level, read_only, &policy);
            if conn_blocked {
                eval.allowed = false;
                eval.violations.insert(
                    0,
                    crate::mcp_policy::McpRuleViolationDto {
                        rule_id: "CONNECTION_NOT_AUTHORIZED".to_string(),
                        severity: "HIGH".to_string(),
                        statement_index: 0,
                        message: "指定连接未在 MCP 授权连接白名单中".to_string(),
                        suggestion: "请在 MCP 管理台的「授权连接范围」中勾选该数据源".to_string(),
                    },
                );
                eval.summary = "策略已拦截：指定连接未在 MCP 授权连接白名单中".to_string();
            }

            let rule_ids: Vec<String> = eval.violations.iter().map(|v| v.rule_id.clone()).collect();
            let note = if eval.allowed {
                format!("策略演练通过（{}）", eval.operation_kind)
            } else {
                format!("策略演练命中拦截：{}", eval.summary)
            };
            log_tool_audit(
                state,
                transport,
                tool_name,
                matched_profile.as_ref(),
                conn_id.as_deref(),
                None,
                sql,
                "ALLOWED",
                rule_ids,
                note,
                started,
                0,
            );

            tool_ok(serde_json::to_value(&eval).unwrap_or_else(|_| json!({})))
        }
        "explain_visual_plan" => {
            let conn_id = match req_str_arg_any(&args, &["connectionId", "connection_id"]) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let analyze = args.get("analyze").and_then(Value::as_bool).unwrap_or(false);
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        None,
                        sql,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(
                        state,
                        json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }),
                    );
                }
            };
            let db_name = opt_str_arg_any(&args, &["database", "dbName", "db_name"])
                .unwrap_or_else(|| default_db_for_mcp_profile(&profile));
            let is_ro = is_profile_read_only(&profile);
            let eval = evaluate_mcp_statement(sql, &profile.db_type, profile.env, is_ro, &policy);
            if !eval.allowed {
                let rule_ids: Vec<String> =
                    eval.violations.iter().map(|v| v.rule_id.clone()).collect();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    Some(&db_name),
                    sql,
                    "BLOCKED",
                    rule_ids.clone(),
                    eval.summary.clone(),
                    started,
                    0,
                );
                return tool_err_state(
                    state,
                    json!({
                        "blocked": true,
                        "summary": eval.summary,
                        "ruleIds": rule_ids,
                        "violations": eval.violations
                    }),
                );
            }
            if analyze && profile.env == EnvLevel::Prod {
                let msg =
                    "安全保护：生产环境 (PROD) 禁止执行实际执行计划分析 (analyze=true)，避免影响线上性能"
                        .to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    Some(&db_name),
                    sql,
                    "BLOCKED",
                    vec!["PROD_EXPLAIN_ANALYZE_BLOCKED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err_state(
                    state,
                    json!({
                        "blocked": true,
                        "ruleIds": ["PROD_EXPLAIN_ANALYZE_BLOCKED"],
                        "message": msg
                    }),
                );
            }
            match crate::datagrip_power::explain_visual_plan(
                state,
                profile.id.clone(),
                db_name.clone(),
                sql.to_string(),
                analyze,
            )
            .await
            {
                Ok(plan) => {
                    let node_cnt = plan.nodes.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        sql,
                        "ALLOWED",
                        Vec::new(),
                        format!("可视化执行计划解析完成（共 {node_cnt} 个算子节点）"),
                        started,
                        node_cnt,
                    );
                    tool_ok_isolated(
                        state,
                        serde_json::to_value(plan).unwrap_or_else(|_| json!({})),
                        started,
                    )
                }
                Err(err) => {
                    let safe_err = state.redactor.redact_text(&err);
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        sql,
                        "ERROR",
                        Vec::new(),
                        safe_err.clone(),
                        started,
                        0,
                    );
                    tool_err_state(state, json!({ "error": safe_err }))
                }
            }
        }
        "advise_sql_indexes" => {
            let conn_id = match req_str_arg_any(&args, &["connectionId", "connection_id"]) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let sql = match req_str_arg(&args, "sql") {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        None,
                        sql,
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(
                        state,
                        json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }),
                    );
                }
            };
            let db_name = opt_str_arg_any(&args, &["database", "dbName", "db_name"])
                .unwrap_or_else(|| default_db_for_mcp_profile(&profile));
            let ast_check = analyze_sql(sql, &profile.db_type);
            if ast_check.statements.len() != 1
                || !matches!(ast_check.overall_kind, SqlAccessKind::ReadOnly)
            {
                let msg = "advise_sql_indexes 仅支持分析单条只读查询语句".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(&profile),
                    None,
                    Some(&db_name),
                    sql,
                    "BLOCKED",
                    vec!["READONLY_TOOL_WRITE_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err_state(
                    state,
                    json!({
                        "blocked": true,
                        "ruleIds": ["READONLY_TOOL_WRITE_DENIED"],
                        "message": msg
                    }),
                );
            }
            match crate::studio_power::advise_sql_indexes(
                state,
                profile.id.clone(),
                db_name.clone(),
                sql.to_string(),
            )
            .await
            {
                Ok(advice) => {
                    let cnt = advice.items.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        sql,
                        "ALLOWED",
                        Vec::new(),
                        format!("索引顾问分析完成（生成 {cnt} 条建议）"),
                        started,
                        cnt,
                    );
                    tool_ok_isolated(
                        state,
                        serde_json::to_value(advice).unwrap_or_else(|_| json!({})),
                        started,
                    )
                }
                Err(err) => {
                    let safe_err = state.redactor.redact_text(&err);
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        sql,
                        "ERROR",
                        Vec::new(),
                        safe_err.clone(),
                        started,
                        0,
                    );
                    tool_err_state(state, json!({ "error": safe_err }))
                }
            }
        }
        "find_object_usages" => {
            let conn_id = match req_str_arg_any(&args, &["connectionId", "connection_id"]) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let target_name = match req_str_arg_any(
                &args,
                &["targetName", "target_name", "objectName", "object_name"],
            ) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let parent_table = opt_str_arg_any(&args, &["parentTable", "parent_table"]);
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限（find_object_usages）".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    Some(conn_id),
                    None,
                    &format!("find_object_usages({target_name})"),
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err_state(
                    state,
                    json!({ "blocked": true, "ruleIds": ["OPERATION_METADATA_DENIED"], "message": msg }),
                );
            }
            let profile = match resolve_authorized_profile(state, conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(conn_id),
                        None,
                        &format!("find_object_usages({target_name})"),
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(
                        state,
                        json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }),
                    );
                }
            };
            let db_name = opt_str_arg_any(&args, &["database", "dbName", "db_name"])
                .unwrap_or_else(|| default_db_for_mcp_profile(&profile));
            // Never pass arbitrary workspace_dir from MCP callers (strictly database metadata only).
            match crate::datagrip_power::find_database_object_usages(
                state,
                profile.id.clone(),
                db_name.clone(),
                target_name.to_string(),
                parent_table.clone(),
                None,
            )
            .await
            {
                Ok(usages) => {
                    let cnt = usages.len();
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        &format!("find_object_usages({db_name}.{target_name})"),
                        "ALLOWED",
                        Vec::new(),
                        format!("影响面排查完成（命中 {cnt} 处数据库对象依赖）"),
                        started,
                        cnt,
                    );
                    tool_ok_isolated(
                        state,
                        json!({
                            "connectionId": profile.id,
                            "database": db_name,
                            "targetName": target_name,
                            "parentTable": parent_table,
                            "totalUsages": cnt,
                            "usages": usages
                        }),
                        started,
                    )
                }
                Err(err) => {
                    let safe_err = state.redactor.redact_text(&err);
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&profile),
                        None,
                        Some(&db_name),
                        &format!("find_object_usages({db_name}.{target_name})"),
                        "ERROR",
                        Vec::new(),
                        safe_err.clone(),
                        started,
                        0,
                    );
                    tool_err_state(state, json!({ "error": safe_err }))
                }
            }
        }
        "compare_table_schemas" => {
            let src_conn_id =
                match req_str_arg_any(&args, &["sourceConnectionId", "source_connection_id"]) {
                    Ok(v) => v,
                    Err(e) => return tool_err_state(state, json!({ "error": e })),
                };
            let src_table = match req_str_arg_any(&args, &["sourceTable", "source_table"]) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            let tgt_conn_id =
                match req_str_arg_any(&args, &["targetConnectionId", "target_connection_id"]) {
                    Ok(v) => v,
                    Err(e) => return tool_err_state(state, json!({ "error": e })),
                };
            let tgt_table = match req_str_arg_any(&args, &["targetTable", "target_table"]) {
                Ok(v) => v,
                Err(e) => return tool_err_state(state, json!({ "error": e })),
            };
            if !policy.operations.allow_metadata {
                let msg = "当前 MCP 策略未开启元数据浏览权限（compare_table_schemas）".to_string();
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    None,
                    Some(src_conn_id),
                    None,
                    &format!("compare_table_schemas({src_table} vs {tgt_table})"),
                    "BLOCKED",
                    vec!["OPERATION_METADATA_DENIED".to_string()],
                    msg.clone(),
                    started,
                    0,
                );
                return tool_err_state(
                    state,
                    json!({ "blocked": true, "ruleIds": ["OPERATION_METADATA_DENIED"], "message": msg }),
                );
            }
            let src_profile = match resolve_authorized_profile(state, src_conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(src_conn_id),
                        None,
                        &format!("compare_table_schemas({src_table} vs {tgt_table})"),
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(
                        state,
                        json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }),
                    );
                }
            };
            let tgt_profile = match resolve_authorized_profile(state, tgt_conn_id, &policy) {
                Ok(p) => p,
                Err((blocked, rule_ids, msg)) => {
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        None,
                        Some(tgt_conn_id),
                        None,
                        &format!("compare_table_schemas({src_table} vs {tgt_table})"),
                        if blocked { "BLOCKED" } else { "ERROR" },
                        rule_ids.clone(),
                        msg.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(
                        state,
                        json!({ "blocked": blocked, "ruleIds": rule_ids, "message": msg }),
                    );
                }
            };
            let src_db = opt_str_arg_any(
                &args,
                &["sourceDatabase", "source_database", "sourceDb", "source_db"],
            )
            .unwrap_or_else(|| default_db_for_mcp_profile(&src_profile));
            let tgt_db = opt_str_arg_any(
                &args,
                &["targetDatabase", "target_database", "targetDb", "target_db"],
            )
            .unwrap_or_else(|| default_db_for_mcp_profile(&tgt_profile));

            let src_cols = match commands::list_columns_cmd(
                state,
                src_profile.id.clone(),
                src_db.clone(),
                src_table.to_string(),
            )
            .await
            {
                Ok(c) => c,
                Err(err) => {
                    let safe_err = state.redactor.redact_text(&err);
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&src_profile),
                        None,
                        Some(&src_db),
                        &format!("compare_table_schemas({src_table} vs {tgt_table})"),
                        "ERROR",
                        Vec::new(),
                        safe_err.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(state, json!({ "error": safe_err }));
                }
            };
            let src_idxs = commands::list_indexes_cmd(
                state,
                src_profile.id.clone(),
                src_db.clone(),
                src_table.to_string(),
            )
            .await
            .unwrap_or_default();

            let tgt_cols = match commands::list_columns_cmd(
                state,
                tgt_profile.id.clone(),
                tgt_db.clone(),
                tgt_table.to_string(),
            )
            .await
            {
                Ok(c) => c,
                Err(err) => {
                    let safe_err = state.redactor.redact_text(&err);
                    log_tool_audit(
                        state,
                        transport,
                        tool_name,
                        Some(&tgt_profile),
                        None,
                        Some(&tgt_db),
                        &format!("compare_table_schemas({src_table} vs {tgt_table})"),
                        "ERROR",
                        Vec::new(),
                        safe_err.clone(),
                        started,
                        0,
                    );
                    return tool_err_state(state, json!({ "error": safe_err }));
                }
            };
            let tgt_idxs = commands::list_indexes_cmd(
                state,
                tgt_profile.id.clone(),
                tgt_db.clone(),
                tgt_table.to_string(),
            )
            .await
            .unwrap_or_default();

            let src_info = pacer_mcp::SafeConnectionInfo {
                connection_id: src_profile.id.clone(),
                name: src_profile.name.clone(),
                dialect: src_profile.db_type.as_pacer_db_type().to_string(),
                env: src_profile.env.as_str().to_string(),
                readonly_mode: is_profile_read_only(&src_profile),
                policy_summary: format!("env={}", src_profile.env.as_str()),
            };
            let tgt_info = pacer_mcp::SafeConnectionInfo {
                connection_id: tgt_profile.id.clone(),
                name: tgt_profile.name.clone(),
                dialect: tgt_profile.db_type.as_pacer_db_type().to_string(),
                env: tgt_profile.env.as_str().to_string(),
                readonly_mode: is_profile_read_only(&tgt_profile),
                policy_summary: format!("env={}", tgt_profile.env.as_str()),
            };
            let diff = pacer_mcp::diff_table_schema_values(
                &src_info,
                &src_db,
                src_table,
                &json!({ "columns": src_cols, "indexes": src_idxs }),
                &tgt_info,
                &tgt_db,
                tgt_table,
                &json!({ "columns": tgt_cols, "indexes": tgt_idxs }),
            );
            log_tool_audit(
                state,
                transport,
                tool_name,
                Some(&src_profile),
                None,
                Some(&src_db),
                &format!("compare_table_schemas({src_db}.{src_table} vs {tgt_db}.{tgt_table})"),
                "ALLOWED",
                Vec::new(),
                diff.get("summary")
                    .and_then(Value::as_str)
                    .unwrap_or("结构对比完成")
                    .to_string(),
                started,
                0,
            );
            tool_ok_isolated(state, diff, started)
        }
        "inspect_schema" | "sample_rows" | "explain_query" | "trigger_export" => {
            pacer_mcp::dispatch_tool_call(state.as_ref(), transport, tool_name, args).await
        }
        other => tool_err(json!({ "error": format!("未知 MCP 工具: {other}") })),
    }
}

#[allow(clippy::too_many_arguments)]
async fn execute_and_collect_mcp(
    state: &AppState,
    transport: &str,
    tool_name: &str,
    profile: &ConnectionProfile,
    db_name: Option<String>,
    sql: &str,
    max_rows: u32,
    timeout_sec: u32,
    operation_kind: &str,
    started: Instant,
) -> Value {
    #[derive(Default)]
    struct Collector {
        columns: Vec<String>,
        rows: Vec<BTreeMap<String, Value>>,
        masked_columns: BTreeMap<String, String>,
        truncated: bool,
    }

    let cap = max_rows as usize;
    let collector = Arc::new(StdMutex::new(Collector::default()));
    let collector_c = Arc::clone(&collector);

    let sink = EventSink::new(move |chunk: QueryChunk| {
        if let Ok(mut guard) = collector_c.lock() {
            if guard.columns.is_empty() && !chunk.columns.is_empty() {
                guard.columns = chunk.columns;
            }
            for (k, v) in chunk.masked_columns {
                guard.masked_columns.insert(k, v);
            }
            for row in chunk.rows {
                if guard.rows.len() < cap {
                    guard.rows.push(row);
                } else {
                    guard.truncated = true;
                }
            }
        }
        Ok(())
    });

    match commands::execute_sql_cmd(
        state,
        profile.id.clone(),
        db_name.clone(),
        sql.to_string(),
        Some(max_rows),
        None,
        Some(timeout_sec),
        Some(false),
        sink,
    )
    .await
    {
        Ok(summary) => {
            let (columns, rows, masked_columns, truncated) = if let Ok(mut g) = collector.lock() {
                (
                    std::mem::take(&mut g.columns),
                    std::mem::take(&mut g.rows),
                    std::mem::take(&mut g.masked_columns),
                    g.truncated || summary.total_rows > cap,
                )
            } else {
                (Vec::new(), Vec::new(), BTreeMap::new(), false)
            };

            if !summary.success {
                let err_msg = summary
                    .error_message
                    .clone()
                    .unwrap_or_else(|| "执行失败".to_string());
                log_tool_audit(
                    state,
                    transport,
                    tool_name,
                    Some(profile),
                    None,
                    db_name.as_deref(),
                    sql,
                    "ERROR",
                    Vec::new(),
                    err_msg.clone(),
                    started,
                    0,
                );
                return tool_err(json!({
                    "connectionId": profile.id,
                    "database": summary.database,
                    "operationKind": operation_kind,
                    "error": err_msg,
                    "durationMs": summary.duration_ms
                }));
            }

            let row_count = rows.len();
            let audit_msg = if let Some(aff) = summary.affected_rows {
                format!("执行成功（{operation_kind}，影响 {aff} 行）")
            } else {
                format!("查询成功（返回 {row_count} 行）")
            };
            log_tool_audit(
                state,
                transport,
                tool_name,
                Some(profile),
                None,
                Some(&summary.database),
                sql,
                "ALLOWED",
                Vec::new(),
                audit_msg,
                started,
                row_count,
            );

            tool_ok(json!({
                "connectionId": profile.id,
                "database": summary.database,
                "operationKind": operation_kind,
                "success": true,
                "columns": columns,
                "rows": rows,
                "rowCount": row_count,
                "totalRows": summary.total_rows,
                "affectedRows": summary.affected_rows,
                "truncated": truncated,
                "maxRows": max_rows,
                "durationMs": summary.duration_ms,
                "maskedColumns": masked_columns
            }))
        }
        Err(err) => {
            log_tool_audit(
                state,
                transport,
                tool_name,
                Some(profile),
                None,
                db_name.as_deref(),
                sql,
                "ERROR",
                Vec::new(),
                err.clone(),
                started,
                0,
            );
            tool_err(json!({ "error": err }))
        }
    }
}

// ============================================================================
// End-to-End Integration Tests (Real TCP + SQLite + SSE + Stdio)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;

    async fn setup_state_with_demo_sqlite() -> (PathBuf, Arc<AppState>, ConnectionProfile) {
        let dir = std::env::temp_dir().join(format!("pacer_mcp_e2e_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let state = Arc::new(AppState::new(dir.clone(), false));
        let profile = commands::create_demo_sqlite_connection(&state, None)
            .await
            .expect("create demo sqlite connection");
        (dir, state, profile)
    }

    #[tokio::test]
    async fn test_mcp_e2e_tcp_streamable_http_auth_tools_audit_and_sse() {
        let (dir, state, profile) = setup_state_with_demo_sqlite().await;

        let status = start_server_on_addr(&state, "127.0.0.1:0")
            .await
            .expect("start ephemeral MCP server");
        assert!(status.running);
        let bound = status.bound_address.clone().expect("bound address");
        let token = status.config.auth_token.clone();
        assert!(!token.is_empty());

        let base = format!("http://{bound}");
        let http = reqwest::Client::builder()
            .no_proxy()
            .timeout(Duration::from_secs(10))
            .build()
            .expect("http client");

        // 1. Health endpoint works without auth and exposes no secrets.
        let health = http
            .get(format!("{base}/health"))
            .send()
            .await
            .expect("GET /health");
        assert_eq!(health.status(), reqwest::StatusCode::OK);
        let health_json: Value = health.json().await.unwrap();
        assert_eq!(health_json["status"], json!("ok"));
        assert_eq!(health_json["toolCount"], json!(MCP_TOOL_COUNT));

        // 2. Missing Bearer token -> 401 Unauthorized.
        let unauth = http
            .post(format!("{base}/mcp"))
            .json(&json!({ "jsonrpc": "2.0", "id": 1, "method": "tools/list" }))
            .send()
            .await
            .expect("POST /mcp without token");
        assert_eq!(unauth.status(), reqwest::StatusCode::UNAUTHORIZED);

        // Wrong Bearer token -> 401 Unauthorized.
        let wrong_tok = http
            .post(format!("{base}/mcp"))
            .bearer_auth("wrong-token-value")
            .json(&json!({ "jsonrpc": "2.0", "id": 1, "method": "tools/list" }))
            .send()
            .await
            .expect("POST /mcp wrong token");
        assert_eq!(wrong_tok.status(), reqwest::StatusCode::UNAUTHORIZED);

        // 3. Valid Bearer token -> initialize + tools/list (9 tools).
        let init_resp = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": {
                    "protocolVersion": "2025-03-26",
                    "clientInfo": { "name": "test-client", "version": "1.0" }
                }
            }))
            .send()
            .await
            .expect("initialize");
        assert_eq!(init_resp.status(), reqwest::StatusCode::OK);
        let init_json: Value = init_resp.json().await.unwrap();
        assert_eq!(init_json["result"]["protocolVersion"], json!("2025-03-26"));

        let list_resp: Value = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({ "jsonrpc": "2.0", "id": 2, "method": "tools/list" }))
            .send()
            .await
            .expect("tools/list")
            .json()
            .await
            .unwrap();
        let tools = list_resp["result"]["tools"].as_array().expect("tools array");
        assert_eq!(tools.len(), MCP_TOOL_COUNT);

        // 4. tools/call -> list_connections + execute_query against real Demo SQLite.
        let conns_resp: Value = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({
                "jsonrpc": "2.0",
                "id": 3,
                "method": "tools/call",
                "params": { "name": "list_connections", "arguments": {} }
            }))
            .send()
            .await
            .expect("list_connections")
            .json()
            .await
            .unwrap();
        assert_eq!(conns_resp["result"]["isError"], json!(false));
        let conns_text = conns_resp["result"]["content"][0]["text"].as_str().unwrap();
        assert!(conns_text.contains(&profile.id));

        let query_resp: Value = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({
                "jsonrpc": "2.0",
                "id": 4,
                "method": "tools/call",
                "params": {
                    "name": "execute_query",
                    "arguments": {
                        "connectionId": profile.id,
                        "database": "main",
                        "sql": "SELECT id, full_name FROM customers ORDER BY id LIMIT 3"
                    }
                }
            }))
            .send()
            .await
            .expect("execute_query")
            .json()
            .await
            .unwrap();
        assert_eq!(query_resp["result"]["isError"], json!(false));
        let q_text = query_resp["result"]["content"][0]["text"].as_str().unwrap();
        let q_data: Value = serde_json::from_str(q_text).unwrap();
        assert!(q_data["rowCount"].as_u64().unwrap_or(0) > 0);

        // 5. execute_write_sql with `DELETE FROM users` MUST be BLOCKED and audited!
        let del_resp: Value = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({
                "jsonrpc": "2.0",
                "id": 5,
                "method": "tools/call",
                "params": {
                    "name": "execute_write_sql",
                    "arguments": {
                        "connectionId": profile.id,
                        "database": "main",
                        "sql": "DELETE FROM users"
                    }
                }
            }))
            .send()
            .await
            .expect("execute_write_sql")
            .json()
            .await
            .unwrap();
        assert_eq!(del_resp["result"]["isError"], json!(true));
        let del_text = del_resp["result"]["content"][0]["text"].as_str().unwrap();
        let del_data: Value = serde_json::from_str(del_text).unwrap();
        assert_eq!(del_data["blocked"], json!(true));
        assert!(del_text.contains("DELETE_WITHOUT_WHERE"));

        // Verify BLOCKED audit log entry was recorded.
        let blocked_logs = mcp_list_audit_logs_cmd(&state, Some(50), Some("BLOCKED".to_string()))
            .expect("list audit logs");
        assert!(
            blocked_logs
                .iter()
                .any(|e| e.tool_name == "execute_write_sql"
                    && e.decision == "BLOCKED"
                    && e.rule_ids.iter().any(|r| r == "DELETE_WITHOUT_WHERE")),
            "expected BLOCKED audit log, got: {blocked_logs:?}"
        );

        // 5b. resources/list & resources/read (`pacer://policy` must never leak authToken).
        let res_read: Value = http
            .post(format!("{base}/mcp"))
            .bearer_auth(&token)
            .json(&json!({
                "jsonrpc": "2.0",
                "id": 6,
                "method": "resources/read",
                "params": { "uri": "pacer://policy" }
            }))
            .send()
            .await
            .expect("resources/read")
            .json()
            .await
            .unwrap();
        let policy_text = res_read["result"]["contents"][0]["text"].as_str().unwrap();
        assert!(policy_text.contains("strict_readonly"));
        assert!(!policy_text.contains(&token));

        // 5c. Protected storage guard must refuse direct file reads of `mcp_config.json`.
        let mcp_cfg_path = dir.join(crate::mcp_policy::MCP_CONFIG_FILE);
        assert!(mcp_cfg_path.is_file());
        assert!(state
            .validate_read_path(&mcp_cfg_path.to_string_lossy())
            .is_err());

        // 6. Classic SSE handshake -> receives `event: endpoint` and delivers message via POST /messages.
        let mut sse_stream = TcpStream::connect(&bound).await.expect("connect SSE");
        let sse_req = format!(
            "GET /sse HTTP/1.1\r\nHost: {bound}\r\nAuthorization: Bearer {token}\r\nAccept: text/event-stream\r\n\r\n"
        );
        sse_stream.write_all(sse_req.as_bytes()).await.unwrap();
        sse_stream.flush().await.unwrap();

        let mut sse_reader = BufReader::new(sse_stream);
        let mut endpoint_uri = String::new();
        for _ in 0..30 {
            let mut line = String::new();
            tokio::time::timeout(Duration::from_secs(3), sse_reader.read_line(&mut line))
                .await
                .expect("read SSE line timeout")
                .expect("read SSE line");
            if let Some(rest) = line.strip_prefix("data:") {
                endpoint_uri = rest.trim().to_string();
                break;
            }
        }
        assert!(
            endpoint_uri.starts_with("/messages?sessionId="),
            "unexpected SSE endpoint event: {endpoint_uri}"
        );

        // Send a JSON-RPC ping to the SSE session endpoint and read the pushed SSE `event: message`.
        let post_msg = http
            .post(format!("{base}{endpoint_uri}"))
            .bearer_auth(&token)
            .json(&json!({ "jsonrpc": "2.0", "id": 99, "method": "ping" }))
            .send()
            .await
            .expect("POST /messages");
        assert_eq!(post_msg.status(), reqwest::StatusCode::ACCEPTED);

        let mut pushed_json = String::new();
        for _ in 0..10 {
            let mut line = String::new();
            tokio::time::timeout(Duration::from_secs(3), sse_reader.read_line(&mut line))
                .await
                .expect("read SSE message timeout")
                .expect("read SSE message");
            if let Some(rest) = line.strip_prefix("data:") {
                pushed_json = rest.trim().to_string();
                break;
            }
        }
        let pushed_val: Value = serde_json::from_str(&pushed_json).expect("SSE message JSON");
        assert_eq!(pushed_val["id"], json!(99));
        assert_eq!(pushed_val["result"], json!({}));

        drop(sse_reader);
        let stopped = mcp_stop_server_cmd(&state).await.expect("stop MCP server");
        assert!(!stopped.running);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_mcp_stdio_roundtrip() {
        let (dir, state, profile) = setup_state_with_demo_sqlite().await;

        let input_lines = format!(
            "{}\n{}\n{}\n",
            json!({
                "jsonrpc": "2.0",
                "id": 1,
                "method": "initialize",
                "params": { "protocolVersion": "2024-11-05" }
            }),
            json!({
                "jsonrpc": "2.0",
                "method": "notifications/initialized"
            }),
            json!({
                "jsonrpc": "2.0",
                "id": 2,
                "method": "tools/call",
                "params": {
                    "name": "check_sql_policy",
                    "arguments": {
                        "connectionId": profile.id,
                        "sql": "DELETE FROM customers WHERE 1 = 1"
                    }
                }
            })
        );

        let reader = BufReader::new(std::io::Cursor::new(input_lines.into_bytes()));
        let mut output_bytes: Vec<u8> = Vec::new();
        run_mcp_stdio_io(Arc::clone(&state), reader, &mut output_bytes)
            .await
            .expect("stdio roundtrip");

        let out_text = String::from_utf8(output_bytes).expect("utf8 stdout");
        let lines: Vec<&str> = out_text.lines().collect();
        // Notification must NOT emit a response line -> strictly 2 response lines!
        assert_eq!(lines.len(), 2, "unexpected stdio output: {out_text}");

        let resp1: Value = serde_json::from_str(lines[0]).unwrap();
        assert_eq!(resp1["id"], json!(1));
        assert_eq!(resp1["result"]["protocolVersion"], json!("2024-11-05"));

        let resp2: Value = serde_json::from_str(lines[1]).unwrap();
        assert_eq!(resp2["id"], json!(2));
        let check_text = resp2["result"]["content"][0]["text"].as_str().unwrap();
        let check_val: Value = serde_json::from_str(check_text).unwrap();
        assert_eq!(check_val["allowed"], json!(false));
        assert!(check_text.contains("TAUTOLOGY_WHERE"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_mcp_server_four_new_tools_ddl_resource_prompts_and_managed_lock() {
        let (dir, state, profile) = setup_state_with_demo_sqlite().await;

        // Add an enterprise PacerManaged connection to verify allow_local_mcp blocking
        let managed = ConnectionProfile {
            id: "managed-lock-test".to_string(),
            project_id: None,
            source_uuid: None,
            name: "企业受管核心库".to_string(),
            db_type: DbEngineType::MySql,
            env: EnvLevel::Prod,
            color: None,
            comment: None,
            tags: Vec::new(),
            resource_groups: Vec::new(),
            capabilities: pacer_core::CapabilityFlags::default(),
            mode: ConnectionMode::PacerManaged {
                workspace_url: "https://pacer.internal".to_string(),
                instance_id: 77,
                env: EnvLevel::Prod,
            },
            fingerprint: pacer_core::ConnectionFingerprint {
                db_type: DbEngineType::MySql,
                host: Some("db.internal".to_string()),
                port: Some(3306),
                database: Some("core".to_string()),
            },
        };
        state.connections.write().unwrap().push(managed);

        // 1. explain_visual_plan on Demo SQLite
        let vp_resp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 101,
                "method": "tools/call",
                "params": {
                    "name": "explain_visual_plan",
                    "arguments": {
                        "connectionId": profile.id,
                        "database": "main",
                        "sql": "SELECT id, full_name FROM customers WHERE id > 1"
                    }
                }
            }),
        )
        .await
        .unwrap();
        assert_eq!(vp_resp["result"]["isError"], json!(false));
        let vp_text = vp_resp["result"]["content"][0]["text"].as_str().unwrap();
        assert!(vp_text.contains("\"untrusted_data\": true"));
        assert!(vp_text.contains("\"nodes\""));

        // 2. advise_sql_indexes on Demo SQLite
        let idx_resp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 102,
                "method": "tools/call",
                "params": {
                    "name": "advise_sql_indexes",
                    "arguments": {
                        "connectionId": profile.id,
                        "database": "main",
                        "sql": "SELECT * FROM orders WHERE customer_id = 1 AND status = 'PAID'"
                    }
                }
            }),
        )
        .await
        .unwrap();
        assert_eq!(idx_resp["result"]["isError"], json!(false));
        let idx_text = idx_resp["result"]["content"][0]["text"].as_str().unwrap();
        assert!(idx_text.contains("\"untrusted_data\": true"));
        assert!(idx_text.contains("\"analyzedTables\""));

        // 3. find_object_usages on Demo SQLite
        let usage_resp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 103,
                "method": "tools/call",
                "params": {
                    "name": "find_object_usages",
                    "arguments": {
                        "connectionId": profile.id,
                        "database": "main",
                        "targetName": "customers"
                    }
                }
            }),
        )
        .await
        .unwrap();
        assert_eq!(usage_resp["result"]["isError"], json!(false));
        let usage_text = usage_resp["result"]["content"][0]["text"].as_str().unwrap();
        assert!(usage_text.contains("\"untrusted_data\": true"));
        assert!(usage_text.contains("\"usages\""));

        // 4. compare_table_schemas across two tables in Demo SQLite
        let cmp_resp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 104,
                "method": "tools/call",
                "params": {
                    "name": "compare_table_schemas",
                    "arguments": {
                        "sourceConnectionId": profile.id,
                        "sourceDatabase": "main",
                        "sourceTable": "customers",
                        "targetConnectionId": profile.id,
                        "targetDatabase": "main",
                        "targetTable": "orders"
                    }
                }
            }),
        )
        .await
        .unwrap();
        assert_eq!(cmp_resp["result"]["isError"], json!(false));
        let cmp_text = cmp_resp["result"]["content"][0]["text"].as_str().unwrap();
        assert!(cmp_text.contains("\"isIdentical\": false"));

        // 5. resources/read for `pacer://connection/{id}/table/main/customers/ddl`
        let ddl_uri = format!("pacer://connection/{}/table/main/customers/ddl", profile.id);
        let ddl_resp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 105,
                "method": "resources/read",
                "params": { "uri": ddl_uri }
            }),
        )
        .await
        .unwrap();
        let ddl_text = ddl_resp["result"]["contents"][0]["text"].as_str().unwrap();
        assert!(ddl_text.contains("CREATE TABLE"));
        assert_eq!(
            ddl_resp["result"]["contents"][0]["_meta"]["untrusted_data"],
            json!(true)
        );

        // 6. Enterprise managed connection blocked on BOTH DDL resource & new tools
        let blocked_ddl = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 106,
                "method": "resources/read",
                "params": { "uri": "pacer://connection/managed-lock-test/table/core/users/ddl" }
            }),
        )
        .await
        .unwrap();
        assert_eq!(blocked_ddl["error"]["code"], json!(-32003));

        let blocked_cmp = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 107,
                "method": "tools/call",
                "params": {
                    "name": "compare_table_schemas",
                    "arguments": {
                        "sourceConnectionId": profile.id,
                        "sourceTable": "customers",
                        "targetConnectionId": "managed-lock-test",
                        "targetTable": "users"
                    }
                }
            }),
        )
        .await
        .unwrap();
        assert_eq!(blocked_cmp["result"]["isError"], json!(true));
        assert!(blocked_cmp["result"]["content"][0]["text"]
            .as_str()
            .unwrap()
            .contains("MANAGED_CONNECTION_MCP_BLOCKED"));

        // 7. prompts/list & prompts/get include the 3 new standard workflow prompts
        let plist = handle_jsonrpc_payload(
            &state,
            "test",
            json!({ "jsonrpc": "2.0", "id": 108, "method": "prompts/list" }),
        )
        .await
        .unwrap();
        let pnames: Vec<&str> = plist["result"]["prompts"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|p| p["name"].as_str())
            .collect();
        assert!(pnames.contains(&"slow_sql_tuning"));
        assert!(pnames.contains(&"safe_ddl_migration"));
        assert!(pnames.contains(&"data_quality_audit"));

        let pget = handle_jsonrpc_payload(
            &state,
            "test",
            json!({
                "jsonrpc": "2.0",
                "id": 109,
                "method": "prompts/get",
                "params": {
                    "name": "safe_ddl_migration",
                    "arguments": {
                        "connection_id": profile.id,
                        "database": "main",
                        "table": "customers"
                    }
                }
            }),
        )
        .await
        .unwrap();
        let ptxt = pget["result"]["messages"][0]["content"]["text"]
            .as_str()
            .unwrap();
        assert!(ptxt.contains("find_object_usages"));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
