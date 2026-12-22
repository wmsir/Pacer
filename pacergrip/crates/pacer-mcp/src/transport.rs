use std::net::SocketAddr;
use std::sync::Arc;

use axum::extract::State;
use axum::http::{HeaderMap, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use uuid::Uuid;

use crate::policy_bridge::McpHost;
use crate::tools::{dispatch_tool_call, mcp_tool_definitions};

const MAX_STDIO_LINE_BYTES: usize = 2 * 1024 * 1024;

/// Generates a 256-bit cryptographically random hex bearer token for loopback Streamable HTTP.
pub fn generate_ephemeral_bearer_token() -> String {
    let mut hasher = Sha256::new();
    for _ in 0..4 {
        hasher.update(Uuid::new_v4().as_bytes());
    }
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(64);
    for b in digest {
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

/// Processes a single JSON-RPC 2.0 MCP message (or batch) across stdio and Streamable HTTP.
pub async fn handle_jsonrpc_value(
    host: &dyn McpHost,
    caller_id: &str,
    payload: Value,
) -> Option<Value> {
    match payload {
        Value::Array(items) => {
            let mut out = Vec::new();
            for item in items {
                if let Some(resp) = handle_single_message(host, caller_id, item).await {
                    out.push(resp);
                }
            }
            if out.is_empty() {
                None
            } else {
                Some(Value::Array(out))
            }
        }
        single => handle_single_message(host, caller_id, single).await,
    }
}

async fn handle_single_message(
    host: &dyn McpHost,
    caller_id: &str,
    msg: Value,
) -> Option<Value> {
    let Some(obj) = msg.as_object() else {
        return Some(jsonrpc_err(Value::Null, -32600, "JSON-RPC 请求必须为对象"));
    };
    let id = obj.get("id").cloned();
    let Some(method) = obj.get("method").and_then(Value::as_str) else {
        return id.map(|req_id| jsonrpc_err(req_id, -32600, "缺少 method 字段"));
    };
    let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));

    if matches!(
        method,
        "notifications/initialized" | "initialized" | "notifications/cancelled"
    ) {
        return id.map(|req_id| jsonrpc_ok(req_id, json!({})));
    }

    let req_id = id?;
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
            let tool_res = dispatch_tool_call(host, caller_id, name, args).await;
            jsonrpc_ok(req_id, tool_res)
        }
        other => jsonrpc_err(req_id, -32601, &format!("不支持的 MCP 方法: {other}")),
    };
    Some(resp)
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
    mut writer: W,
) -> anyhow::Result<()>
where
    R: AsyncBufRead + Unpin,
    W: AsyncWrite + Unpin,
{
    let caller_id = format!("stdio:{}", Uuid::new_v4());
    let mut line = String::new();
    loop {
        line.clear();
        let n = reader.read_line(&mut line).await?;
        if n == 0 {
            break;
        }
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.len() > MAX_STDIO_LINE_BYTES {
            write_line(
                &mut writer,
                &jsonrpc_err(Value::Null, -32600, "请求体超过 2MB 上限"),
            )
            .await?;
            continue;
        }
        let parsed: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(e) => {
                write_line(
                    &mut writer,
                    &jsonrpc_err(Value::Null, -32700, &format!("JSON 解析失败: {e}")),
                )
                .await?;
                continue;
            }
        };
        if let Some(resp) = handle_jsonrpc_value(host.as_ref(), &caller_id, parsed).await {
            write_line(&mut writer, &resp).await?;
        }
    }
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
}

/// Loopback-only (`127.0.0.1`) Streamable HTTP MCP Server handle powered by `axum`.
pub struct StreamableHttpHandle {
    local_addr: SocketAddr,
    bearer_token: String,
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

    pub fn stop(mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

impl Drop for StreamableHttpHandle {
    fn drop(&mut self) {
        if let Some(tx) = self.shutdown_tx.take() {
            let _ = tx.send(());
        }
        if let Some(task) = self.task.take() {
            task.abort();
        }
    }
}

/// Starts Streamable HTTP transport bound strictly to `127.0.0.1:<port>` (`port = 0` chooses a random port)
/// with a 256-bit Bearer Token and strict loopback `Host` + `Origin` validation.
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

    let app_state = HttpAppState {
        host,
        bearer_token: Arc::new(token.clone()),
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
    (StatusCode::OK, Json(json!({ "ok": true }))).into_response()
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

    let session_id = headers
        .get("mcp-session-id")
        .and_then(|v| v.to_str().ok())
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .unwrap_or_else(|| Uuid::new_v4().to_string());
    let caller_id = format!("http:{session_id}");

    match handle_jsonrpc_value(st.host.as_ref(), &caller_id, payload).await {
        Some(resp) => {
            let mut res = (StatusCode::OK, Json(resp)).into_response();
            if let Ok(hv) = HeaderValue::from_str(&session_id) {
                res.headers_mut().insert("Mcp-Session-Id", hv);
            }
            res
        }
        None => StatusCode::ACCEPTED.into_response(),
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

fn validate_loopback_headers(headers: &HeaderMap) -> bool {
    if let Some(host) = headers.get("host").and_then(|v| v.to_str().ok()) {
        if !is_loopback_host(host) {
            return false;
        }
    }
    if let Some(origin) = headers.get("origin").and_then(|v| v.to_str().ok()) {
        if !is_loopback_origin(origin) {
            return false;
        }
    }
    true
}

fn is_loopback_host(host: &str) -> bool {
    let h = host.trim().to_ascii_lowercase();
    if h.is_empty() {
        return true;
    }
    if let Some(rest) = h.strip_prefix("[::1]") {
        return rest.is_empty() || rest.starts_with(':');
    }
    let only = h.split(':').next().unwrap_or("");
    matches!(only, "127.0.0.1" | "localhost")
}

fn is_loopback_origin(origin: &str) -> bool {
    let o = origin.trim().to_ascii_lowercase();
    if o.is_empty() {
        return true;
    }
    o.starts_with("http://127.0.0.1")
        || o.starts_with("https://127.0.0.1")
        || o.starts_with("http://localhost")
        || o.starts_with("https://localhost")
        || o.starts_with("http://[::1]")
        || o.starts_with("https://[::1]")
}
