use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex as StdMutex};
use std::time::{Duration, Instant};

use axum::extract::State;
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use rand::rngs::OsRng;
use rand::RngCore;
use serde_json::{json, Value};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::sync::{oneshot, watch, Mutex as AsyncMutex};
use tokio::task::JoinSet;

use crate::policy_bridge::McpHost;
use crate::tools::{dispatch_tool_call, mcp_tool_definitions};

pub const MAX_STDIO_LINE_BYTES: usize = 2 * 1024 * 1024;
const MAX_ACTIVE_SESSIONS: usize = 256;
const SESSION_IDLE_TTL: Duration = Duration::from_secs(2 * 60 * 60);

/// Generates a 256-bit cryptographically random hex bearer token directly from the OS CSPRNG.
pub fn generate_ephemeral_bearer_token() -> String {
    random_hex_bytes(32)
}

fn generate_session_id() -> String {
    random_hex_bytes(16)
}

fn random_hex_bytes(len: usize) -> String {
    let mut bytes = vec![0u8; len];
    OsRng.fill_bytes(&mut bytes);
    let mut hex = String::with_capacity(len * 2);
    for b in bytes {
        use std::fmt::Write as _;
        let _ = write!(hex, "{b:02x}");
    }
    hex
}

fn jsonrpc_ok(id: Value, result: Value) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "result": result
    })
}

fn jsonrpc_err(id: Value, code: i64, message: &str) -> Value {
    json!({
        "jsonrpc": "2.0",
        "id": id,
        "error": {
            "code": code,
            "message": message
        }
    })
}

fn normalize_request_id(id: &Value) -> Option<String> {
    match id {
        Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_string()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

/// Tracks in-flight JSON-RPC requests so `notifications/cancelled` and `DELETE /mcp`
/// can immediately abort execution and invoke database-level cancellation.
#[derive(Default)]
struct InFlightRegistry {
    entries: StdMutex<HashMap<String, watch::Sender<bool>>>,
}

struct InFlightGuard<'a> {
    registry: &'a InFlightRegistry,
    key: String,
}

impl Drop for InFlightGuard<'_> {
    fn drop(&mut self) {
        if let Ok(mut map) = self.registry.entries.lock() {
            map.remove(&self.key);
        }
    }
}

impl InFlightRegistry {
    fn register(&self, req_key: &str) -> (watch::Receiver<bool>, InFlightGuard<'_>) {
        let (tx, rx) = watch::channel(false);
        if let Ok(mut map) = self.entries.lock() {
            map.insert(req_key.to_string(), tx);
        }
        (
            rx,
            InFlightGuard {
                registry: self,
                key: req_key.to_string(),
            },
        )
    }

    fn cancel_one(&self, req_key: &str) -> bool {
        let sender = self
            .entries
            .lock()
            .ok()
            .and_then(|mut map| map.remove(req_key));
        if let Some(tx) = sender {
            let _ = tx.send(true);
            true
        } else {
            false
        }
    }

    fn cancel_all(&self) -> Vec<String> {
        let drained: Vec<(String, watch::Sender<bool>)> = self
            .entries
            .lock()
            .map(|mut map| map.drain().collect())
            .unwrap_or_default();
        let mut keys = Vec::with_capacity(drained.len());
        for (k, tx) in drained {
            let _ = tx.send(true);
            keys.push(k);
        }
        keys
    }
}

struct ActiveSession {
    session_id: String,
    last_active: StdMutex<Instant>,
    cancel_tx: watch::Sender<bool>,
    inflight: InFlightRegistry,
}

impl ActiveSession {
    fn new(session_id: String) -> Self {
        let (cancel_tx, _) = watch::channel(false);
        Self {
            session_id,
            last_active: StdMutex::new(Instant::now()),
            cancel_tx,
            inflight: InFlightRegistry::default(),
        }
    }

    fn touch(&self) {
        if let Ok(mut ts) = self.last_active.lock() {
            *ts = Instant::now();
        }
    }

    fn idle_elapsed(&self) -> Duration {
        self.last_active
            .lock()
            .map(|ts| ts.elapsed())
            .unwrap_or(Duration::ZERO)
    }
}

#[derive(Default)]
struct SessionManager {
    sessions: StdMutex<HashMap<String, Arc<ActiveSession>>>,
}

impl SessionManager {
    fn create_session(&self) -> Arc<ActiveSession> {
        let mut map = self
            .sessions
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        map.retain(|_, s| s.idle_elapsed() < SESSION_IDLE_TTL);
        if map.len() >= MAX_ACTIVE_SESSIONS {
            if let Some(oldest_key) = map
                .iter()
                .max_by_key(|(_, s)| s.idle_elapsed())
                .map(|(k, _)| k.clone())
            {
                if let Some(evicted) = map.remove(&oldest_key) {
                    let _ = evicted.cancel_tx.send(true);
                    let _ = evicted.inflight.cancel_all();
                }
            }
        }
        let sid = generate_session_id();
        let session = Arc::new(ActiveSession::new(sid.clone()));
        map.insert(sid, Arc::clone(&session));
        session
    }

    fn get_session(&self, session_id: &str) -> Option<Arc<ActiveSession>> {
        let mut map = self
            .sessions
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let sess = map.get(session_id).cloned()?;
        if sess.idle_elapsed() >= SESSION_IDLE_TTL {
            map.remove(session_id);
            let _ = sess.cancel_tx.send(true);
            let _ = sess.inflight.cancel_all();
            return None;
        }
        sess.touch();
        Some(sess)
    }

    fn terminate_session(&self, session_id: &str) -> Option<(Arc<ActiveSession>, Vec<String>)> {
        let sess = {
            let mut map = self
                .sessions
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            map.remove(session_id)?
        };
        let _ = sess.cancel_tx.send(true);
        let cancelled_ids = sess.inflight.cancel_all();
        Some((sess, cancelled_ids))
    }

    fn terminate_all(&self) -> Vec<(String, Vec<String>)> {
        let drained: Vec<(String, Arc<ActiveSession>)> = {
            let mut map = self
                .sessions
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            map.drain().collect()
        };
        let mut out = Vec::with_capacity(drained.len());
        for (sid, sess) in drained {
            let _ = sess.cancel_tx.send(true);
            let ids = sess.inflight.cancel_all();
            out.push((format!("http:{sid}"), ids));
        }
        out
    }
}

/// Processes a single JSON-RPC 2.0 MCP message (or batch) across stdio and Streamable HTTP.
pub async fn handle_jsonrpc_value(
    host: &dyn McpHost,
    caller_id: &str,
    payload: Value,
) -> Option<Value> {
    handle_jsonrpc_value_with_cancel(host, caller_id, payload, None, None).await
}

async fn handle_jsonrpc_value_with_cancel(
    host: &dyn McpHost,
    caller_id: &str,
    payload: Value,
    inflight: Option<&InFlightRegistry>,
    session_cancel: Option<watch::Receiver<bool>>,
) -> Option<Value> {
    match payload {
        Value::Array(items) => {
            let mut out = Vec::new();
            for item in items {
                if let Some(resp) = handle_single_message(
                    host,
                    caller_id,
                    item,
                    inflight,
                    session_cancel.clone(),
                )
                .await
                {
                    out.push(resp);
                }
            }
            if out.is_empty() {
                None
            } else {
                Some(Value::Array(out))
            }
        }
        single => {
            handle_single_message(host, caller_id, single, inflight, session_cancel).await
        }
    }
}

async fn handle_single_message(
    host: &dyn McpHost,
    caller_id: &str,
    msg: Value,
    inflight: Option<&InFlightRegistry>,
    mut session_cancel: Option<watch::Receiver<bool>>,
) -> Option<Value> {
    let Some(obj) = msg.as_object() else {
        return Some(jsonrpc_err(Value::Null, -32600, "JSON-RPC 请求必须为对象"));
    };
    let id = obj.get("id").cloned();
    let Some(method) = obj.get("method").and_then(Value::as_str) else {
        return id.map(|req_id| jsonrpc_err(req_id, -32600, "缺少 method 字段"));
    };
    let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));

    if method == "notifications/cancelled" {
        let target_id = params
            .get("requestId")
            .or_else(|| params.get("request_id"))
            .and_then(normalize_request_id);
        let mut cancelled = false;
        if let Some(ref rid) = target_id {
            if let Some(reg) = inflight {
                cancelled = reg.cancel_one(rid);
            }
            host.cancel_request(caller_id, rid).await;
        }
        return id.map(|req_id| {
            jsonrpc_ok(
                req_id,
                json!({ "cancelled": cancelled, "requestId": target_id }),
            )
        });
    }

    if matches!(method, "notifications/initialized" | "initialized") {
        return id.map(|req_id| jsonrpc_ok(req_id, json!({})));
    }

    let req_id = id?;
    let req_key = normalize_request_id(&req_id);
    let registered = match (inflight, req_key.as_deref()) {
        (Some(reg), Some(key)) => Some(reg.register(key)),
        _ => None,
    };

    let resp = match method {
        "initialize" => {
            let protocol = params
                .get("protocolVersion")
                .and_then(Value::as_str)
                .unwrap_or("2025-03-26");
            jsonrpc_ok(
                req_id,
                json!({
                    "protocolVersion": protocol,
                    "capabilities": {
                        "tools": { "listChanged": false }
                    },
                    "serverInfo": {
                        "name": "pacer-mcp",
                        "version": env!("CARGO_PKG_VERSION")
                    },
                    "instructions": "Pacer Studio 内置数据库 MCP 服务：所有返回行均标记 untrusted_data=true；写操作与高危 SQL 受四类 AST 权限引擎与人工审批门禁保护。"
                }),
            )
        }
        "ping" => jsonrpc_ok(req_id, json!({})),
        "tools/list" => jsonrpc_ok(req_id, json!({ "tools": mcp_tool_definitions() })),
        "tools/call" => {
            let Some(name) = params.get("name").and_then(Value::as_str) else {
                return Some(jsonrpc_err(req_id, -32602, "缺少工具名称 name"));
            };
            let args = params
                .get("arguments")
                .cloned()
                .unwrap_or_else(|| json!({}));

            let call_fut = dispatch_tool_call(host, caller_id, name, args);
            match (registered, session_cancel.as_mut()) {
                (Some((mut req_rx, _guard)), Some(sess_rx)) => {
                    tokio::select! {
                        tool_res = call_fut => jsonrpc_ok(req_id, tool_res),
                        _ = wait_true(&mut req_rx) => {
                            if let Some(ref key) = req_key {
                                host.cancel_request(caller_id, key).await;
                            }
                            jsonrpc_err(req_id, -32800, "请求已被客户端取消")
                        }
                        _ = wait_true(sess_rx) => {
                            if let Some(ref key) = req_key {
                                host.cancel_request(caller_id, key).await;
                            }
                            jsonrpc_err(req_id, -32800, "所属 MCP 会话已终止，在途请求已取消")
                        }
                    }
                }
                (Some((mut req_rx, _guard)), None) => {
                    tokio::select! {
                        tool_res = call_fut => jsonrpc_ok(req_id, tool_res),
                        _ = wait_true(&mut req_rx) => {
                            if let Some(ref key) = req_key {
                                host.cancel_request(caller_id, key).await;
                            }
                            jsonrpc_err(req_id, -32800, "请求已被客户端取消")
                        }
                    }
                }
                (None, Some(sess_rx)) => {
                    tokio::select! {
                        tool_res = call_fut => jsonrpc_ok(req_id, tool_res),
                        _ = wait_true(sess_rx) => {
                            jsonrpc_err(req_id, -32800, "所属 MCP 会话已终止，在途请求已取消")
                        }
                    }
                }
                (None, None) => jsonrpc_ok(req_id, call_fut.await),
            }
        }
        other => jsonrpc_err(req_id, -32601, &format!("不支持的 MCP 方法: {other}")),
    };
    Some(resp)
}

async fn wait_true(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
    // Sender dropped without signaling true: wait forever rather than spuriously cancelling.
    std::future::pending::<()>().await;
}

enum BoundedLine {
    Eof,
    Line(String),
    TooLong,
}

/// Reads a single newline-delimited frame using a bounded `take(max_bytes + 1)` reader so
/// oversized/malicious lines NEVER cause unbounded heap allocation or OOM DoS.
async fn read_bounded_line<R: AsyncBufRead + Unpin>(
    reader: &mut R,
    max_bytes: usize,
) -> std::io::Result<BoundedLine> {
    let mut buf = Vec::with_capacity(4096.min(max_bytes + 1));
    let cap = (max_bytes + 1) as u64;
    let n = reader.take(cap).read_until(b'\n', &mut buf).await?;
    if n == 0 {
        return Ok(BoundedLine::Eof);
    }

    let ended_with_newline = buf.ends_with(b"\n");
    let effective_len = buf
        .iter()
        .rev()
        .take_while(|&&b| b == b'\n' || b == b'\r')
        .count();
    let payload_len = buf.len().saturating_sub(effective_len);

    if payload_len > max_bytes || (!ended_with_newline && buf.len() > max_bytes) {
        // Drain the rest of this oversized line in fixed-buffer slices without allocating.
        if !ended_with_newline {
            loop {
                let avail = reader.fill_buf().await?;
                if avail.is_empty() {
                    break;
                }
                if let Some(pos) = avail.iter().position(|&b| b == b'\n') {
                    let consume_len = pos + 1;
                    reader.consume(consume_len);
                    break;
                }
                let consume_len = avail.len();
                reader.consume(consume_len);
            }
        }
        return Ok(BoundedLine::TooLong);
    }

    let text = String::from_utf8(buf)
        .map_err(|e| std::io::Error::new(std::io::ErrorKind::InvalidData, e))?;
    Ok(BoundedLine::Line(text))
}

/// Runs the zero-port stdio MCP transport (`pacer --mcp-stdio`).
pub async fn run_stdio_transport(host: Arc<dyn McpHost>) -> anyhow::Result<()> {
    let reader = BufReader::new(tokio::io::stdin());
    let writer = tokio::io::stdout();
    run_stdio_io(host, reader, writer).await
}

pub async fn run_stdio_io<R, W>(
    host: Arc<dyn McpHost>,
    mut reader: R,
    writer: W,
) -> anyhow::Result<()>
where
    R: AsyncBufRead + Unpin,
    W: AsyncWrite + Unpin + Send + 'static,
{
    let caller_id = format!("stdio:{}", generate_session_id());
    let inflight = Arc::new(InFlightRegistry::default());
    let shared_writer = Arc::new(AsyncMutex::new(writer));
    let mut active_tasks: JoinSet<()> = JoinSet::new();

    loop {
        while active_tasks.try_join_next().is_some() {}

        let raw_line = match read_bounded_line(&mut reader, MAX_STDIO_LINE_BYTES).await {
            Ok(BoundedLine::Eof) => break,
            Ok(BoundedLine::TooLong) => {
                let mut w = shared_writer.lock().await;
                write_line(
                    &mut *w,
                    &jsonrpc_err(Value::Null, -32600, "请求体超过 2MB 上限"),
                )
                .await?;
                continue;
            }
            Ok(BoundedLine::Line(l)) => l,
            Err(err) if err.kind() == std::io::ErrorKind::InvalidData => {
                let mut w = shared_writer.lock().await;
                write_line(
                    &mut *w,
                    &jsonrpc_err(Value::Null, -32700, "请求包含非法 UTF-8 字节序列"),
                )
                .await?;
                continue;
            }
            Err(err) => return Err(err.into()),
        };

        let trimmed = raw_line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let parsed: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(e) => {
                let mut w = shared_writer.lock().await;
                write_line(
                    &mut *w,
                    &jsonrpc_err(Value::Null, -32700, &format!("JSON 解析失败: {e}")),
                )
                .await?;
                continue;
            }
        };

        // Handle cancellation notifications immediately inline so they abort in-flight tasks without waiting.
        if parsed
            .get("method")
            .and_then(Value::as_str)
            .is_some_and(|m| m == "notifications/cancelled")
        {
            if let Some(resp) = handle_jsonrpc_value_with_cancel(
                host.as_ref(),
                &caller_id,
                parsed,
                Some(inflight.as_ref()),
                None,
            )
            .await
            {
                let mut w = shared_writer.lock().await;
                write_line(&mut *w, &resp).await?;
            }
            continue;
        }

        // Dispatch tool calls concurrently so subsequent `notifications/cancelled` lines can cancel them;
        // fast metadata/protocol requests still execute cleanly in order.
        let is_tool_call = parsed
            .get("method")
            .and_then(Value::as_str)
            .is_some_and(|m| m == "tools/call");

        if is_tool_call {
            let h = Arc::clone(&host);
            let cid = caller_id.clone();
            let reg = Arc::clone(&inflight);
            let w_arc = Arc::clone(&shared_writer);
            active_tasks.spawn(async move {
                if let Some(resp) =
                    handle_jsonrpc_value_with_cancel(h.as_ref(), &cid, parsed, Some(reg.as_ref()), None)
                        .await
                {
                    let mut w = w_arc.lock().await;
                    let _ = write_line(&mut *w, &resp).await;
                }
            });
        } else if let Some(resp) = handle_jsonrpc_value_with_cancel(
            host.as_ref(),
            &caller_id,
            parsed,
            Some(inflight.as_ref()),
            None,
        )
        .await
        {
            let mut w = shared_writer.lock().await;
            write_line(&mut *w, &resp).await?;
        }
    }

    // Drain in-flight spawned tool tasks cleanly on EOF.
    while active_tasks.join_next().await.is_some() {}
    Ok(())
}

async fn write_line<W: AsyncWrite + Unpin>(writer: &mut W, val: &Value) -> anyhow::Result<()> {
    let mut s = serde_json::to_string(val)?;
    s.push('\n');
    writer.write_all(s.as_bytes()).await?;
    writer.flush().await?;
    Ok(())
}

#[derive(Clone)]
struct HttpAppState {
    host: Arc<dyn McpHost>,
    bearer_token: Arc<String>,
    sessions: Arc<SessionManager>,
}

/// Loopback-only (`127.0.0.1`) Streamable HTTP MCP Server handle powered by `axum`.
pub struct StreamableHttpHandle {
    local_addr: SocketAddr,
    bearer_token: String,
    sessions: Arc<SessionManager>,
    host: Arc<dyn McpHost>,
    shutdown_tx: Option<oneshot::Sender<()>>,
    task: Option<tokio::task::JoinHandle<()>>,
}

impl StreamableHttpHandle {
    pub fn local_addr(&self) -> SocketAddr {
        self.local_addr
    }

    pub fn bearer_token(&self) -> &str {
        &self.bearer_token
    }

    /// Gracefully terminates active sessions, signals server shutdown, and awaits clean drain
    /// (falling back to abort only if graceful drain exceeds 5 seconds).
    pub async fn stop(mut self) {
        let cancelled = self.sessions.terminate_all();
        for (caller_id, req_ids) in cancelled {
            for rid in req_ids {
                self.host.cancel_request(&caller_id, &rid).await;
            }
        }
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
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
}

impl Drop for StreamableHttpHandle {
    fn drop(&mut self) {
        let _ = self.sessions.terminate_all();
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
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

/// Starts Streamable HTTP transport bound strictly to `127.0.0.1:<port>` (`port = 0` chooses a random port)
/// with a 256-bit OS-CSPRNG Bearer Token, server-issued sessions, and strict loopback `Host` + `Origin` checks.
pub async fn start_streamable_http(
    host: Arc<dyn McpHost>,
    port: u16,
    custom_token: Option<String>,
) -> anyhow::Result<StreamableHttpHandle> {
    let token = custom_token
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(generate_ephemeral_bearer_token);

    let listener = TcpListener::bind(("127.0.0.1", port)).await?;
    let local_addr = listener.local_addr()?;
    let sessions = Arc::new(SessionManager::default());

    let app_state = HttpAppState {
        host: Arc::clone(&host),
        bearer_token: Arc::new(token.clone()),
        sessions: Arc::clone(&sessions),
    };

    let router = Router::new()
        .route("/health", get(http_health))
        .route("/mcp", post(http_mcp_post).delete(http_mcp_delete))
        .with_state(app_state);

    let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
    let task = tokio::spawn(async move {
        let server = axum::serve(listener, router).with_graceful_shutdown(async move {
            let _ = shutdown_rx.await;
        });
        let _ = server.await;
    });

    Ok(StreamableHttpHandle {
        local_addr,
        bearer_token: token,
        sessions,
        host,
        shutdown_tx: Some(shutdown_tx),
        task: Some(task),
    })
}

async fn http_health(headers: HeaderMap) -> Response {
    if !validate_loopback_headers(&headers) {
        return (
            StatusCode::FORBIDDEN,
            Json(jsonrpc_err(Value::Null, -32003, "仅允许本机回环 Host/Origin 访问")),
        )
            .into_response();
    }
    (
        StatusCode::OK,
        Json(json!({
            "status": "ok",
            "tool_count": mcp_tool_definitions().len()
        })),
    )
        .into_response()
}

async fn http_mcp_delete(State(st): State<HttpAppState>, headers: HeaderMap) -> Response {
    if !validate_loopback_headers(&headers) {
        return (
            StatusCode::FORBIDDEN,
            Json(jsonrpc_err(Value::Null, -32003, "仅允许本机回环 Host/Origin 访问")),
        )
            .into_response();
    }
    if !verify_bearer(&headers, st.bearer_token.as_str()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(jsonrpc_err(Value::Null, -32001, "缺少或无效的 Bearer Token")),
        )
            .into_response();
    }

    let Some(session_id) = headers
        .get("mcp-session-id")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        return (
            StatusCode::BAD_REQUEST,
            Json(jsonrpc_err(Value::Null, -32600, "缺少 Mcp-Session-Id 请求头")),
        )
            .into_response();
    };

    let Some((session, cancelled_ids)) = st.sessions.terminate_session(session_id) else {
        return (
            StatusCode::NOT_FOUND,
            Json(jsonrpc_err(Value::Null, -32004, "MCP 会话不存在或已终止")),
        )
            .into_response();
    };

    let caller_id = format!("http:{}", session.session_id);
    for rid in &cancelled_ids {
        st.host.cancel_request(&caller_id, rid).await;
    }

    (
        StatusCode::OK,
        Json(json!({
            "ok": true,
            "session_id": session.session_id,
            "cancelled_requests": cancelled_ids.len()
        })),
    )
        .into_response()
}

fn payload_contains_initialize(payload: &Value) -> bool {
    match payload {
        Value::Object(map) => map.get("method").and_then(Value::as_str) == Some("initialize"),
        Value::Array(items) => items.iter().any(payload_contains_initialize),
        _ => false,
    }
}

async fn http_mcp_post(
    State(st): State<HttpAppState>,
    headers: HeaderMap,
    Json(payload): Json<Value>,
) -> Response {
    if !validate_loopback_headers(&headers) {
        return (
            StatusCode::FORBIDDEN,
            Json(jsonrpc_err(Value::Null, -32003, "仅允许本机回环 Host/Origin 访问")),
        )
            .into_response();
    }
    if !verify_bearer(&headers, st.bearer_token.as_str()) {
        return (
            StatusCode::UNAUTHORIZED,
            Json(jsonrpc_err(Value::Null, -32001, "缺少或无效的 Bearer Token")),
        )
            .into_response();
    }

    let supplied_sid = headers
        .get("mcp-session-id")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let session = match supplied_sid {
        Some(sid) => match st.sessions.get_session(sid) {
            Some(existing) => existing,
            None => {
                return (
                    StatusCode::NOT_FOUND,
                    Json(jsonrpc_err(
                        Value::Null,
                        -32004,
                        "无效或已终止的 Mcp-Session-Id，请重新调用 initialize 建立会话",
                    )),
                )
                    .into_response();
            }
        },
        None => {
            if payload_contains_initialize(&payload) {
                st.sessions.create_session()
            } else {
                return (
                    StatusCode::BAD_REQUEST,
                    Json(jsonrpc_err(
                        Value::Null,
                        -32600,
                        "缺少服务端签发的 Mcp-Session-Id，请先调用 initialize 建立会话",
                    )),
                )
                    .into_response();
            }
        }
    };

    let caller_id = format!("http:{}", session.session_id);
    let session_cancel = session.cancel_tx.subscribe();

    match handle_jsonrpc_value_with_cancel(
        st.host.as_ref(),
        &caller_id,
        payload,
        Some(&session.inflight),
        Some(session_cancel),
    )
    .await
    {
        Some(resp) => {
            let mut res = (StatusCode::OK, Json(resp)).into_response();
            if let Ok(hv) = HeaderValue::from_str(&session.session_id) {
                res.headers_mut().insert("Mcp-Session-Id", hv);
            }
            res
        }
        None => {
            let mut res = StatusCode::ACCEPTED.into_response();
            if let Ok(hv) = HeaderValue::from_str(&session.session_id) {
                res.headers_mut().insert("Mcp-Session-Id", hv);
            }
            res
        }
    }
}

fn verify_bearer(headers: &HeaderMap, expected: &str) -> bool {
    let Some(raw) = headers.get("authorization").and_then(|v| v.to_str().ok()) else {
        return false;
    };
    let Some((scheme, tok)) = raw.trim().split_once(char::is_whitespace) else {
        return false;
    };
    if !scheme.eq_ignore_ascii_case("bearer") {
        return false;
    }
    let candidate = tok.trim();
    if candidate.is_empty() || expected.is_empty() {
        return false;
    }
    bool::from(candidate.as_bytes().ct_eq(expected.as_bytes()))
}

/// Strictly validates `Host` (required & loopback) and optional `Origin` (when present, must be loopback).
pub(crate) fn validate_loopback_headers(headers: &HeaderMap) -> bool {
    let Some(host_raw) = headers.get("host") else {
        return false;
    };
    let Ok(host_str) = host_raw.to_str() else {
        return false;
    };
    if !is_loopback_host(host_str) {
        return false;
    }

    if let Some(origin_raw) = headers.get("origin") {
        let Ok(origin_str) = origin_raw.to_str() else {
            return false;
        };
        if !is_loopback_origin(origin_str) {
            return false;
        }
    }
    true
}

pub(crate) fn is_loopback_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    if h.is_empty()
        || h.chars()
            .any(|c| c.is_whitespace() || matches!(c, '/' | '@' | '?' | '#' | '\\'))
    {
        return false;
    }
    if let Some(rest) = h.strip_prefix("[::1]") {
        if rest.is_empty() {
            return true;
        }
        return rest
            .strip_prefix(':')
            .is_some_and(|port| !port.is_empty() && port.parse::<u16>().is_ok());
    }
    match h.split_once(':') {
        Some((name, port)) => {
            matches!(name, "127.0.0.1" | "localhost")
                && !port.is_empty()
                && port.parse::<u16>().is_ok()
        }
        None => matches!(h.as_str(), "127.0.0.1" | "localhost"),
    }
}

pub(crate) fn is_loopback_origin(origin: &str) -> bool {
    let o = origin.trim();
    if o.is_empty() {
        return false;
    }
    let lower = o.to_ascii_lowercase();
    let rest = if let Some(r) = lower.strip_prefix("http://") {
        r
    } else if let Some(r) = lower.strip_prefix("https://") {
        r
    } else {
        return false;
    };
    let authority = rest.strip_suffix('/').unwrap_or(rest);
    is_loopback_host(authority)
}
