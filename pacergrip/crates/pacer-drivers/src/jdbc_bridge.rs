use std::collections::{BTreeMap, HashMap};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex as StdMutex};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use serde_json::{json, Map, Value};
use sha2::{Digest, Sha256};
use tokio::sync::mpsc;
use uuid::Uuid;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DbEngineType,
    DirectConfig, ExplainResult, IndexMeta, PingMetrics, QueryChunk, QueryReq, QuerySummary,
    TableMeta,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::local_driver_registry::{
    configure_hidden_command, resolve_java_binaries, LocalDriverRegistry, LocalDriverTestResultDto,
};
use crate::ssh_tunnel::{open_ssh_tunnel, SshTunnelHandle};
use crate::{build_connection_init_stmts, validate_explain_sql};

const BRIDGE_JAVA_SOURCE: &str = include_str!("PacerJdbcBridge.java");
const PRECOMPILED_BRIDGE_JAR: &[u8] = include_bytes!("PacerJdbcBridge.jar");
const BRIDGE_CACHE_SUBDIR: &str = ".bridge-cache";
const BRIDGE_MAIN_CLASS: &str = "PacerJdbcBridge";

static COMPILE_MUTEX: StdMutex<()> = StdMutex::new(());
static REQ_SEQ: AtomicU64 = AtomicU64::new(1);

fn bridge_source_hash_prefix() -> String {
    use std::fmt::Write as _;
    let mut hasher = Sha256::new();
    hasher.update(BRIDGE_JAVA_SOURCE.as_bytes());
    hasher.update(PRECOMPILED_BRIDGE_JAR);
    let digest = hasher.finalize();
    let mut hex = String::with_capacity(16);
    for b in &digest[..8] {
        let _ = write!(hex, "{b:02x}");
    }
    hex
}

pub(crate) fn bridge_cache_dir(drivers_dir: &Path) -> PathBuf {
    drivers_dir
        .join(BRIDGE_CACHE_SUBDIR)
        .join(bridge_source_hash_prefix())
}

pub(crate) fn has_precompiled_bridge() -> bool {
    PRECOMPILED_BRIDGE_JAR.len() >= 4 && PRECOMPILED_BRIDGE_JAR[..4] == [0x50, 0x4B, 0x03, 0x04]
}

pub(crate) fn is_bridge_compiled(drivers_dir: &Path) -> bool {
    bridge_cache_dir(drivers_dir)
        .join(format!("{BRIDGE_MAIN_CLASS}.class"))
        .is_file()
}

fn extract_precompiled_bridge_to(cache_dir: &Path) -> CoreResult<usize> {
    let cursor = std::io::Cursor::new(PRECOMPILED_BRIDGE_JAR);
    let mut archive = zip::ZipArchive::new(cursor).map_err(|e| {
        CoreError::ExecutionFailed(format!("读取内置预编译 JDBC 桥接包失败: {e}"))
    })?;
    std::fs::create_dir_all(cache_dir).map_err(|e| {
        CoreError::Transport(format!("创建桥接缓存目录失败: {e}"))
    })?;

    let mut extracted = 0usize;
    for i in 0..archive.len() {
        let mut entry = archive.by_index(i).map_err(|e| {
            CoreError::ExecutionFailed(format!("读取预编译 JDBC 桥接条目失败: {e}"))
        })?;
        if entry.is_dir() {
            continue;
        }
        let name = entry.name().replace('\\', "/");
        if !name.ends_with(".class")
            || name.starts_with('/')
            || name.contains("..")
            || name.contains('\0')
            || name.contains(':')
        {
            continue;
        }
        let mut buf = Vec::with_capacity(entry.size().min(1024 * 1024) as usize);
        entry.read_to_end(&mut buf).map_err(|e| {
            CoreError::Transport(format!("解压预编译 JDBC 字节码失败 ({name}): {e}"))
        })?;
        let dst_p = cache_dir.join(&name);
        if let Some(parent) = dst_p.parent() {
            std::fs::create_dir_all(parent).map_err(|e| {
                CoreError::Transport(format!("创建桥接字节码子目录失败: {e}"))
            })?;
        }
        let fname = dst_p
            .file_name()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_else(|| "bridge.class".to_string());
        let tmp_dst = dst_p
            .parent()
            .unwrap_or(cache_dir)
            .join(format!(".{fname}.{}.tmp", Uuid::new_v4()));
        std::fs::write(&tmp_dst, &buf).map_err(|e| {
            let _ = std::fs::remove_file(&tmp_dst);
            CoreError::Transport(format!("写入桥接字节码临时文件失败: {e}"))
        })?;
        if let Err(err) = std::fs::rename(&tmp_dst, &dst_p) {
            let _ = std::fs::remove_file(&tmp_dst);
            if !dst_p.is_file() {
                return Err(CoreError::Transport(format!(
                    "原子落盘桥接字节码失败 ({name}): {err}"
                )));
            }
        }
        extracted += 1;
    }

    let main_class_file = cache_dir.join(format!("{BRIDGE_MAIN_CLASS}.class"));
    if extracted == 0 || !main_class_file.is_file() {
        return Err(CoreError::ExecutionFailed(
            "内置预编译 JDBC 桥接包缺少主类字节码".to_string(),
        ));
    }
    Ok(extracted)
}

/// Ensures `PacerJdbcBridge.class` is ready under `<drivers_dir>/.bridge-cache/<hash>/`.
/// Extracts embedded Java 11 precompiled bytecode directly (Zero-JDK, JRE-only compatible!),
/// falling back to `javac_bin` only when extraction fails.
pub(crate) fn ensure_bridge_compiled(
    drivers_dir: &Path,
    javac_bin: Option<&Path>,
) -> CoreResult<PathBuf> {
    let cache_dir = bridge_cache_dir(drivers_dir);
    let main_class_file = cache_dir.join(format!("{BRIDGE_MAIN_CLASS}.class"));
    if main_class_file.is_file() {
        return Ok(cache_dir);
    }

    let _guard = COMPILE_MUTEX
        .lock()
        .map_err(|e| CoreError::ExecutionFailed(format!("获取桥接编译锁失败: {e}")))?;

    if main_class_file.is_file() {
        return Ok(cache_dir);
    }

    if has_precompiled_bridge() && extract_precompiled_bridge_to(&cache_dir).is_ok() {
        return Ok(cache_dir);
    }

    let javac = javac_bin.ok_or_else(|| {
        CoreError::Unsupported(
            "预编译本地 JDBC 桥接解压失败，且未检测到本地 JDK 编译器 (javac)，请检查目录写权限或指定 JDK 11+ 目录"
                .to_string(),
        )
    })?;

    let tmp_build = std::env::temp_dir().join(format!("pacer_jdbc_build_{}", Uuid::new_v4()));
    let tmp_out = tmp_build.join("classes");
    std::fs::create_dir_all(&tmp_out).map_err(|e| {
        CoreError::Transport(format!("创建本地 JDBC 桥接临时编译目录失败: {e}"))
    })?;

    let src_file = tmp_build.join(format!("{BRIDGE_MAIN_CLASS}.java"));
    if let Err(err) = std::fs::write(&src_file, BRIDGE_JAVA_SOURCE.as_bytes()) {
        let _ = std::fs::remove_dir_all(&tmp_build);
        return Err(CoreError::Transport(format!(
            "写入本地 JDBC 桥接源码失败: {err}"
        )));
    }

    let mut cmd = Command::new(javac);
    cmd.args(["-encoding", "UTF-8", "-d"])
        .arg(&tmp_out)
        .arg(&src_file)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    configure_hidden_command(&mut cmd);

    let output = match cmd.output() {
        Ok(o) => o,
        Err(err) => {
            let _ = std::fs::remove_dir_all(&tmp_build);
            return Err(CoreError::Transport(format!(
                "启动 javac ({}) 失败: {err}",
                javac.display()
            )));
        }
    };

    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
        let detail = if !stderr.is_empty() { stderr } else { stdout };
        let _ = std::fs::remove_dir_all(&tmp_build);
        return Err(CoreError::ExecutionFailed(format!(
            "初始化本地 JDBC 桥接组件失败 (javac exit {}): {detail}",
            output.status
        )));
    }

    std::fs::create_dir_all(&cache_dir).map_err(|e| {
        let _ = std::fs::remove_dir_all(&tmp_build);
        CoreError::Transport(format!("创建桥接缓存目录失败: {e}"))
    })?;

    if let Ok(entries) = std::fs::read_dir(&tmp_out) {
        for entry in entries.flatten() {
            let src_p = entry.path();
            if src_p.is_file() {
                if let Some(fname) = src_p.file_name() {
                    let dst_p = cache_dir.join(fname);
                    let tmp_dst = cache_dir.join(format!(
                        ".{}.{}.tmp",
                        fname.to_string_lossy(),
                        Uuid::new_v4()
                    ));
                    if std::fs::copy(&src_p, &tmp_dst).is_ok() {
                        let _ = std::fs::rename(&tmp_dst, &dst_p);
                    }
                }
            }
        }
    }

    let _ = std::fs::remove_dir_all(&tmp_build);
    if !main_class_file.is_file() {
        return Err(CoreError::ExecutionFailed(
            "初始化本地 JDBC 桥接组件失败：未生成编译产物".to_string(),
        ));
    }
    Ok(cache_dir)
}

/// Reusable persistent subprocess client speaking single-line NDJSON over stdin/stdout.
/// Shared by both `JdbcBridgeBackend` and `OdbcBridgeBackend`.
pub(crate) struct NdjsonBridgeProcess {
    child: StdMutex<Option<Child>>,
    stdin: Arc<StdMutex<Option<ChildStdin>>>,
    pending: Arc<StdMutex<HashMap<String, mpsc::UnboundedSender<Value>>>>,
    stderr_tail: Arc<StdMutex<String>>,
    label: String,
}

impl NdjsonBridgeProcess {
    pub(crate) fn spawn(mut cmd: Command, label: &str) -> CoreResult<Self> {
        cmd.stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        configure_hidden_command(&mut cmd);

        let mut child = cmd.spawn().map_err(|e| {
            CoreError::Transport(format!("启动 {label} 子进程失败: {e}"))
        })?;
        let stdin = child.stdin.take().ok_or_else(|| {
            CoreError::Transport(format!("无法获取 {label} 标准输入管道"))
        })?;
        let stdout = child.stdout.take().ok_or_else(|| {
            CoreError::Transport(format!("无法获取 {label} 标准输出管道"))
        })?;
        let stderr = child.stderr.take();

        let pending: Arc<StdMutex<HashMap<String, mpsc::UnboundedSender<Value>>>> =
            Arc::new(StdMutex::new(HashMap::new()));
        let stderr_tail = Arc::new(StdMutex::new(String::new()));

        if let Some(mut err_pipe) = stderr {
            let tail_ref = Arc::clone(&stderr_tail);
            let thread_name = format!("pacer-{label}-stderr");
            let _ = std::thread::Builder::new().name(thread_name).spawn(move || {
                let mut buf = [0u8; 2048];
                while let Ok(n) = err_pipe.read(&mut buf) {
                    if n == 0 {
                        break;
                    }
                    let chunk = String::from_utf8_lossy(&buf[..n]);
                    if let Ok(mut guard) = tail_ref.lock() {
                        guard.push_str(&chunk);
                        if guard.len() > 4096 {
                            let trim_at = guard.len() - 4096;
                            let safe_idx = guard
                                .char_indices()
                                .find(|(i, _)| *i >= trim_at)
                                .map(|(i, _)| i)
                                .unwrap_or(0);
                            guard.drain(..safe_idx);
                        }
                    }
                }
            });
        }

        {
            let pending_ref = Arc::clone(&pending);
            let tail_ref = Arc::clone(&stderr_tail);
            let label_owned = label.to_string();
            let thread_name = format!("pacer-{label}-stdout");
            let _ = std::thread::Builder::new().name(thread_name).spawn(move || {
                let mut reader = BufReader::new(stdout);
                let mut line = String::new();
                loop {
                    line.clear();
                    match reader.read_line(&mut line) {
                        Ok(0) => break,
                        Ok(_) => {
                            let trimmed = line.trim();
                            if trimmed.is_empty() {
                                continue;
                            }
                            let Ok(val) = serde_json::from_str::<Value>(trimmed) else {
                                continue;
                            };
                            let id = val
                                .get("id")
                                .and_then(Value::as_str)
                                .unwrap_or("")
                                .to_string();
                            let msg_type = val
                                .get("type")
                                .and_then(Value::as_str)
                                .unwrap_or("");
                            let is_terminal = msg_type == "result" || msg_type == "error";

                            let sender = if let Ok(mut map) = pending_ref.lock() {
                                if is_terminal {
                                    map.remove(&id)
                                } else {
                                    map.get(&id).cloned()
                                }
                            } else {
                                None
                            };
                            if let Some(tx) = sender {
                                let _ = tx.send(val);
                            }
                        }
                        Err(_) => break,
                    }
                }

                // Notify any still-pending callers that the bridge exited unexpectedly.
                let err_detail = tail_ref
                    .lock()
                    .ok()
                    .map(|g| g.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .unwrap_or_else(|| format!("{label_owned} 桥接子进程已关闭"));
                if let Ok(mut map) = pending_ref.lock() {
                    for (id, tx) in map.drain() {
                        let _ = tx.send(json!({
                            "id": id,
                            "type": "error",
                            "error": err_detail,
                        }));
                    }
                }
            });
        }

        Ok(Self {
            child: StdMutex::new(Some(child)),
            stdin: Arc::new(StdMutex::new(Some(stdin))),
            pending,
            stderr_tail,
            label: label.to_string(),
        })
    }

    fn write_request(&self, payload: &Value) -> CoreResult<()> {
        let mut encoded = serde_json::to_string(payload)?;
        encoded.push('\n');
        let mut guard = self
            .stdin
            .lock()
            .map_err(|e| CoreError::Transport(format!("锁定 {} 输入流失败: {e}", self.label)))?;
        let Some(ref mut stdin) = *guard else {
            return Err(CoreError::Transport(format!(
                "{} 桥接进程已关闭",
                self.label
            )));
        };
        stdin
            .write_all(encoded.as_bytes())
            .and_then(|()| stdin.flush())
            .map_err(|e| {
                let tail = self
                    .stderr_tail
                    .lock()
                    .ok()
                    .map(|g| g.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .map(|s| format!(" ({s})"))
                    .unwrap_or_default();
                CoreError::Transport(format!(
                    "发送请求到 {} 桥接进程失败: {e}{tail}",
                    self.label
                ))
            })
    }

    pub(crate) async fn call(
        &self,
        op: &str,
        mut body: Map<String, Value>,
        timeout: Duration,
    ) -> CoreResult<Value> {
        let req_id = format!("r{}", REQ_SEQ.fetch_add(1, Ordering::Relaxed));
        body.insert("id".to_string(), Value::String(req_id.clone()));
        body.insert("op".to_string(), Value::String(op.to_string()));

        let (tx, mut rx) = mpsc::unbounded_channel();
        if let Ok(mut map) = self.pending.lock() {
            map.insert(req_id.clone(), tx);
        }

        if let Err(err) = self.write_request(&Value::Object(body)) {
            if let Ok(mut map) = self.pending.lock() {
                map.remove(&req_id);
            }
            return Err(err);
        }

        let recv_res = tokio::time::timeout(timeout, async {
            while let Some(msg) = rx.recv().await {
                match msg.get("type").and_then(Value::as_str) {
                    Some("result") => {
                        return Ok(msg.get("data").cloned().unwrap_or(Value::Null));
                    }
                    Some("error") => {
                        let emsg = msg
                            .get("error")
                            .and_then(Value::as_str)
                            .unwrap_or("桥接执行失败")
                            .to_string();
                        return Err(CoreError::ExecutionFailed(emsg));
                    }
                    _ => continue,
                }
            }
            Err(CoreError::Transport(format!(
                "{} 桥接通道意外关闭",
                self.label
            )))
        })
        .await;

        if let Ok(mut map) = self.pending.lock() {
            map.remove(&req_id);
        }

        match recv_res {
            Ok(inner) => inner,
            Err(_) => Err(CoreError::Transport(format!(
                "{} 操作 ({op}) 超时 ({}s)",
                self.label,
                timeout.as_secs()
            ))),
        }
    }

    pub(crate) async fn call_streaming<F>(
        &self,
        op: &str,
        mut body: Map<String, Value>,
        timeout: Duration,
        mut on_chunk: F,
    ) -> CoreResult<Value>
    where
        F: FnMut(Value) -> CoreResult<()>,
    {
        let req_id = format!("r{}", REQ_SEQ.fetch_add(1, Ordering::Relaxed));
        body.insert("id".to_string(), Value::String(req_id.clone()));
        body.insert("op".to_string(), Value::String(op.to_string()));

        let (tx, mut rx) = mpsc::unbounded_channel();
        if let Ok(mut map) = self.pending.lock() {
            map.insert(req_id.clone(), tx);
        }

        if let Err(err) = self.write_request(&Value::Object(body)) {
            if let Ok(mut map) = self.pending.lock() {
                map.remove(&req_id);
            }
            return Err(err);
        }

        let recv_res = tokio::time::timeout(timeout, async {
            while let Some(msg) = rx.recv().await {
                match msg.get("type").and_then(Value::as_str) {
                    Some("chunk") => {
                        let data = msg.get("data").cloned().unwrap_or(Value::Null);
                        on_chunk(data)?;
                    }
                    Some("result") => {
                        return Ok(msg.get("data").cloned().unwrap_or(Value::Null));
                    }
                    Some("error") => {
                        let emsg = msg
                            .get("error")
                            .and_then(Value::as_str)
                            .unwrap_or("桥接执行失败")
                            .to_string();
                        return Err(CoreError::ExecutionFailed(emsg));
                    }
                    _ => {}
                }
            }
            Err(CoreError::Transport(format!(
                "{} 桥接通道意外关闭",
                self.label
            )))
        })
        .await;

        if let Ok(mut map) = self.pending.lock() {
            map.remove(&req_id);
        }

        match recv_res {
            Ok(inner) => inner,
            Err(_) => Err(CoreError::Transport(format!(
                "{} 操作 ({op}) 超时 ({}s)",
                self.label,
                timeout.as_secs()
            ))),
        }
    }
}

impl Drop for NdjsonBridgeProcess {
    fn drop(&mut self) {
        if let Ok(mut guard) = self.stdin.lock() {
            if let Some(mut stdin) = guard.take() {
                let _ = stdin.write_all(b"{\"id\":\"close\",\"op\":\"close\"}\n");
                let _ = stdin.flush();
            }
        }
        if let Ok(mut guard) = self.child.lock() {
            if let Some(mut child) = guard.take() {
                let deadline = Instant::now() + Duration::from_millis(350);
                while Instant::now() < deadline {
                    if let Ok(Some(_)) = child.try_wait() {
                        return;
                    }
                    std::thread::sleep(Duration::from_millis(20));
                }
                let _ = child.kill();
                let _ = child.wait();
            }
        }
    }
}

/// Builds a JDBC URL from `DirectConfig` when `config.jdbc_url` is blank.
pub fn resolve_effective_jdbc_url(config: &DirectConfig) -> CoreResult<String> {
    let raw = config.jdbc_url.trim();
    if !raw.is_empty() {
        return Ok(raw.to_string());
    }
    let host = config
        .host
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("127.0.0.1");
    let port = config
        .port
        .or_else(|| config.db_type.default_port())
        .unwrap_or(3306);
    let db = config
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let url = match &config.db_type {
        DbEngineType::MySql | DbEngineType::TiDb => match db {
            Some(d) => format!("jdbc:mysql://{host}:{port}/{d}"),
            None => format!("jdbc:mysql://{host}:{port}"),
        },
        other if other.is_mpp_olap_engine() => match db {
            Some(d) => format!("jdbc:mysql://{host}:{port}/{d}"),
            None => format!("jdbc:mysql://{host}:{port}"),
        },
        DbEngineType::MariaDb => match db {
            Some(d) => format!("jdbc:mariadb://{host}:{port}/{d}"),
            None => format!("jdbc:mariadb://{host}:{port}"),
        },
        DbEngineType::OceanBase => match db {
            Some(d) => format!("jdbc:oceanbase://{host}:{port}/{d}"),
            None => format!("jdbc:oceanbase://{host}:{port}"),
        },
        DbEngineType::PostgreSql => format!("jdbc:postgresql://{host}:{port}/{}", db.unwrap_or("postgres")),
        DbEngineType::OpenGauss => format!("jdbc:opengauss://{host}:{port}/{}", db.unwrap_or("postgres")),
        DbEngineType::Kingbase => format!("jdbc:kingbase8://{host}:{port}/{}", db.unwrap_or("test")),
        DbEngineType::Oracle => format!("jdbc:oracle:thin:@//{host}:{port}/{}", db.unwrap_or("ORCL")),
        DbEngineType::Dameng => match db {
            Some(d) => format!("jdbc:dm://{host}:{port}/{d}"),
            None => format!("jdbc:dm://{host}:{port}"),
        },
        DbEngineType::SqlServer => match db {
            Some(d) => format!("jdbc:sqlserver://{host}:{port};databaseName={d}"),
            None => format!("jdbc:sqlserver://{host}:{port}"),
        },
        DbEngineType::ClickHouse => match db {
            Some(d) => format!("jdbc:clickhouse://{host}:{port}/{d}"),
            None => format!("jdbc:clickhouse://{host}:{port}/default"),
        },
        DbEngineType::Sqlite => format!("jdbc:sqlite:{}", db.unwrap_or(":memory:")),
        _ => {
            return Err(CoreError::InvalidConfig(
                "请填写有效的 JDBC URL 或主机与端口信息".to_string(),
            ));
        }
    };
    Ok(url)
}

/// Extracts `(host, port)` from `DirectConfig` or falls back to parsing `jdbc_url`.
pub fn extract_jdbc_target_host_port(config: &DirectConfig, jdbc_url: &str) -> Option<(String, u16)> {
    let default_port = config.db_type.default_port().unwrap_or(3306);
    if let Some(h) = config
        .host
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return Some((h.to_string(), config.port.unwrap_or(default_port)));
    }
    if let Some(pos) = jdbc_url.find("://") {
        let rest = &jdbc_url[pos + 3..];
        let auth_end = rest.find(['/', '?', ';']).unwrap_or(rest.len());
        let auth = &rest[..auth_end];
        let hp = auth.rsplit_once('@').map(|(_, r)| r).unwrap_or(auth);
        let first = hp.split(',').next().unwrap_or(hp);
        if let Some((h, p)) = first.rsplit_once(':') {
            if let Ok(port_num) = p.parse::<u16>() {
                return Some((h.to_string(), port_num));
            }
        }
        if !first.is_empty() {
            return Some((first.to_string(), default_port));
        }
    }
    // Oracle Thin `@//host:port/svc` or `@host:port:sid`
    if let Some(at_pos) = jdbc_url.find('@') {
        let after = &jdbc_url[at_pos + 1..];
        if let Some(slashes) = after.strip_prefix("//") {
            let hp = slashes.split(['/', '?', ';']).next().unwrap_or(slashes);
            if let Some((h, p)) = hp.rsplit_once(':') {
                if let Ok(port_num) = p.parse::<u16>() {
                    return Some((h.to_string(), port_num));
                }
            }
            if !hp.is_empty() {
                return Some((hp.to_string(), 1521));
            }
        } else if !after.starts_with('(') {
            let parts: Vec<&str> = after.split(':').collect();
            if parts.len() >= 2 {
                if let Ok(port_num) = parts[1].parse::<u16>() {
                    return Some((parts[0].to_string(), port_num));
                }
            }
        }
    }
    None
}

/// Rewrites the host & port segment of a JDBC URL to route through a local SSH tunnel endpoint.
pub fn rewrite_jdbc_url_host_port(url: &str, new_host: &str, new_port: u16) -> String {
    // 1. Standard `jdbc:<proto>://[user@]host[:port][/path][;params][?params]`
    if let Some(scheme_pos) = url.find("://") {
        let prefix = &url[..scheme_pos + 3];
        let rest = &url[scheme_pos + 3..];
        let auth_end = rest.find(['/', '?', ';']).unwrap_or(rest.len());
        let auth = &rest[..auth_end];
        let suffix = &rest[auth_end..];
        let userinfo_prefix = auth.rsplit_once('@').map(|(u, _)| format!("{u}@")).unwrap_or_default();
        return format!("{prefix}{userinfo_prefix}{new_host}:{new_port}{suffix}");
    }

    // 2. Oracle Thin `jdbc:oracle:thin:@//host:port/service` or `jdbc:oracle:thin:@host:port:sid`
    if let Some(at_pos) = url.find('@') {
        let before = &url[..=at_pos];
        let after = &url[at_pos + 1..];
        if let Some(slashes) = after.strip_prefix("//") {
            let hp_end = slashes.find(['/', '?', ';']).unwrap_or(slashes.len());
            let suffix = &slashes[hp_end..];
            return format!("{before}//{new_host}:{new_port}{suffix}");
        }
        if !after.starts_with('(') {
            let parts: Vec<&str> = after.splitn(3, ':').collect();
            if parts.len() == 3 {
                return format!("{before}{new_host}:{new_port}:{}", parts[2]);
            }
        }
    }

    url.to_string()
}

pub struct JdbcBridgeBackend {
    proc: NdjsonBridgeProcess,
    _ssh_tunnel: Option<SshTunnelHandle>,
    engine: DbEngineType,
    read_only: bool,
    jar_file_name: String,
    default_database: Option<String>,
    product_name: String,
    product_version: String,
    driver_major: i64,
    driver_minor: i64,
}

impl JdbcBridgeBackend {
    pub async fn connect(
        config: &DirectConfig,
        password: Option<&str>,
        registry: &LocalDriverRegistry,
        jar_file_name: &str,
        explicit_driver_class: Option<&str>,
    ) -> CoreResult<Self> {
        let primary_jar = registry.resolve_jar_path(jar_file_name)?;
        let aux_jars = registry.list_auxiliary_jars(jar_file_name);
        let drivers_dir = registry.drivers_dir();
        let custom_java = registry.custom_java_home();

        let (java_opt, javac_opt) = tokio::task::spawn_blocking(move || {
            resolve_java_binaries(custom_java.as_deref())
        })
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?;

        let java_bin = java_opt.ok_or_else(|| {
            CoreError::Unsupported(
                "未检测到本地 Java 运行环境，无法启动本地 JDBC 驱动；请安装 JDK 11+ 或在「本地驱动目录」中指定 Java 目录"
                    .to_string(),
            )
        })?;

        let drivers_dir_for_compile = drivers_dir.clone();
        let cache_dir = tokio::task::spawn_blocking(move || {
            ensure_bridge_compiled(&drivers_dir_for_compile, javac_opt.as_deref())
        })
        .await
        .map_err(|e| CoreError::ExecutionFailed(e.to_string()))??;

        let mut effective_url = resolve_effective_jdbc_url(config)?;
        let mut ssh_tunnel: Option<SshTunnelHandle> = None;
        if let Some(ref ssh) = config.ssh {
            if ssh.enabled {
                let (remote_host, remote_port) =
                    extract_jdbc_target_host_port(config, &effective_url).ok_or_else(|| {
                        CoreError::InvalidConfig(
                            "启用 SSH 隧道时无法从连接配置或 JDBC URL 中解析目标数据库主机与端口"
                                .to_string(),
                        )
                    })?;
                let tunnel = open_ssh_tunnel(ssh, &remote_host, remote_port).await?;
                effective_url =
                    rewrite_jdbc_url_host_port(&effective_url, "127.0.0.1", tunnel.local_port());
                ssh_tunnel = Some(tunnel);
            }
        }

        let init_stmts =
            build_connection_init_stmts(config.options.as_ref(), None, &config.db_type, config.read_only)?;

        let mut cmd = Command::new(&java_bin);
        cmd.args(["-Dfile.encoding=UTF-8", "-cp"])
            .arg(&cache_dir)
            .arg(BRIDGE_MAIN_CLASS);

        let proc = NdjsonBridgeProcess::spawn(cmd, "local-jdbc")?;

        let mut req_map = Map::new();
        req_map.insert(
            "primaryJar".to_string(),
            Value::String(primary_jar.to_string_lossy().into_owned()),
        );
        req_map.insert(
            "auxiliaryJars".to_string(),
            Value::Array(
                aux_jars
                    .into_iter()
                    .map(|p| Value::String(p.to_string_lossy().into_owned()))
                    .collect(),
            ),
        );
        if let Some(cls) = explicit_driver_class
            .or(config.external_driver_class.as_deref())
            .or(config.driver_class.as_deref())
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            req_map.insert("driverClass".to_string(), Value::String(cls.to_string()));
        }
        req_map.insert(
            "dbType".to_string(),
            Value::String(config.db_type.as_pacer_db_type().to_string()),
        );
        req_map.insert("jdbcUrl".to_string(), Value::String(effective_url));
        if let Some(u) = config
            .username
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            req_map.insert("username".to_string(), Value::String(u.to_string()));
        }
        if let Some(p) = password {
            req_map.insert("password".to_string(), Value::String(p.to_string()));
        }
        if !config.driver_properties.is_empty() {
            let props_obj: Map<String, Value> = config
                .driver_properties
                .iter()
                .map(|(k, v)| (k.clone(), Value::String(v.clone())))
                .collect();
            req_map.insert("properties".to_string(), Value::Object(props_obj));
        }
        if !init_stmts.is_empty() {
            req_map.insert(
                "initStatements".to_string(),
                Value::Array(init_stmts.into_iter().map(Value::String).collect()),
            );
        }

        let connect_data = proc.call("connect", req_map, Duration::from_secs(30)).await?;
        let product_name = connect_data
            .get("productName")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let product_version = connect_data
            .get("productVersion")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let driver_major = connect_data
            .get("driverMajorVersion")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        let driver_minor = connect_data
            .get("driverMinorVersion")
            .and_then(Value::as_i64)
            .unwrap_or(0);

        Ok(Self {
            proc,
            _ssh_tunnel: ssh_tunnel,
            engine: config.db_type.clone(),
            read_only: config.read_only,
            jar_file_name: jar_file_name.to_string(),
            default_database: config.database.clone(),
            product_name,
            product_version,
            driver_major,
            driver_minor,
        })
    }
}

#[async_trait]
impl DbBackend for JdbcBridgeBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let start = Instant::now();
        let res = self
            .proc
            .call("ping", Map::new(), Duration::from_secs(15))
            .await?;
        let latency_ms = start.elapsed().as_millis() as u64;
        let server_ver = res
            .get("serverVersion")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| {
                let combined = format!("{} {}", self.product_name, self.product_version)
                    .trim()
                    .to_string();
                if combined.is_empty() {
                    None
                } else {
                    Some(combined)
                }
            });
        let major = res
            .get("driverMajorVersion")
            .and_then(Value::as_i64)
            .unwrap_or(self.driver_major);
        let minor = res
            .get("driverMinorVersion")
            .and_then(Value::as_i64)
            .unwrap_or(self.driver_minor);

        Ok(PingMetrics {
            success: true,
            latency_ms,
            server_version: server_ver,
            message: format!(
                "本地外置 JDBC 驱动连接成功 ({} v{}.{})",
                self.jar_file_name, major, minor
            ),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let res = self
            .proc
            .call("list_databases", Map::new(), Duration::from_secs(20))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let is_system = v
                    .get("isSystem")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                Some(DatabaseMeta {
                    name,
                    charset: None,
                    collation: None,
                    table_count: None,
                    data_size_mb: None,
                    is_system,
                    comment: None,
                })
            })
            .collect())
    }

    async fn list_tables(&self, db: &str) -> CoreResult<Vec<TableMeta>> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        let res = self
            .proc
            .call("list_tables", req, Duration::from_secs(25))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let table_type = v
                    .get("tableType")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                let comment = v
                    .get("comment")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                Some(TableMeta {
                    name,
                    table_type,
                    engine: None,
                    estimated_rows: None,
                    data_size_kb: None,
                    comment,
                })
            })
            .collect())
    }

    async fn list_columns(&self, db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        req.insert("table".to_string(), Value::String(table.to_string()));
        let res = self
            .proc
            .call("list_columns", req, Duration::from_secs(25))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let data_type = v
                    .get("dataType")
                    .and_then(Value::as_str)
                    .unwrap_or("UNKNOWN")
                    .to_string();
                let nullable = v.get("nullable").and_then(Value::as_bool).unwrap_or(true);
                let is_primary_key = v
                    .get("isPrimaryKey")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                let default_value = v
                    .get("defaultValue")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                let comment = v
                    .get("comment")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                Some(ColumnMeta {
                    name,
                    data_type,
                    nullable,
                    is_primary_key,
                    default_value,
                    comment,
                    masking_rule: None,
                })
            })
            .collect())
    }

    async fn list_indexes(&self, db: &str, table: &str) -> CoreResult<Vec<IndexMeta>> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        req.insert("table".to_string(), Value::String(table.to_string()));
        let res = self
            .proc
            .call("list_indexes", req, Duration::from_secs(20))
            .await?;
        let arr = res.as_array().cloned().unwrap_or_default();
        Ok(arr
            .into_iter()
            .filter_map(|v| {
                let name = v.get("name")?.as_str()?.to_string();
                let unique = v.get("unique").and_then(Value::as_bool).unwrap_or(false);
                let columns = v
                    .get("columns")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .map(ToString::to_string)
                            .collect()
                    })
                    .unwrap_or_default();
                let index_type = v
                    .get("indexType")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                Some(IndexMeta {
                    name,
                    unique,
                    columns,
                    index_type,
                })
            })
            .collect())
    }

    async fn get_table_ddl(&self, db: &str, table: &str) -> CoreResult<String> {
        let mut req = Map::new();
        req.insert("db".to_string(), Value::String(db.to_string()));
        req.insert("table".to_string(), Value::String(table.to_string()));
        let res = self
            .proc
            .call("get_table_ddl", req, Duration::from_secs(25))
            .await?;
        Ok(res
            .get("ddl")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string())
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let analysis = analyze_sql(&req.sql, &self.engine);
        if self.read_only && !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
            return Err(CoreError::PermissionDenied(
                "Connection is marked read-only; write/DDL/admin SQL blocked".to_string(),
            ));
        }

        let target_db = req
            .database
            .clone()
            .or_else(|| self.default_database.clone())
            .unwrap_or_default();
        let timeout_sec = req.timeout_sec.unwrap_or(120).max(5);

        let mut body = Map::new();
        body.insert("database".to_string(), Value::String(target_db.clone()));
        body.insert("sql".to_string(), Value::String(req.sql));
        if let Some(lim) = req.limit {
            body.insert("limit".to_string(), Value::from(lim));
        }
        body.insert("timeoutSec".to_string(), Value::from(timeout_sec));
        if let Some(ref qid) = req.query_id {
            body.insert("queryId".to_string(), Value::String(qid.clone()));
        }

        let mut chunks_to_forward: Vec<QueryChunk> = Vec::new();
        let start = Instant::now();
        let summary_val = self
            .proc
            .call_streaming(
                "query",
                body,
                Duration::from_secs(u64::from(timeout_sec) + 15),
                |chunk_val| {
                    let columns: Vec<String> = chunk_val
                        .get("columns")
                        .and_then(Value::as_array)
                        .map(|a| {
                            a.iter()
                                .filter_map(Value::as_str)
                                .map(ToString::to_string)
                                .collect()
                        })
                        .unwrap_or_default();
                    let rows: Vec<BTreeMap<String, Value>> = chunk_val
                        .get("rows")
                        .and_then(Value::as_array)
                        .map(|a| {
                            a.iter()
                                .filter_map(|r| {
                                    let obj = r.as_object()?;
                                    Some(
                                        obj.iter()
                                            .map(|(k, v)| (k.clone(), v.clone()))
                                            .collect::<BTreeMap<String, Value>>(),
                                    )
                                })
                                .collect()
                        })
                        .unwrap_or_default();
                    let batch_index = chunk_val
                        .get("batchIndex")
                        .and_then(Value::as_u64)
                        .unwrap_or(0) as usize;
                    let is_last = chunk_val
                        .get("isLast")
                        .and_then(Value::as_bool)
                        .unwrap_or(false);
                    let chunk = QueryChunk {
                        columns,
                        rows,
                        batch_index,
                        is_last,
                        masked_columns: BTreeMap::new(),
                    };
                    if let Err(tokio::sync::mpsc::error::TrySendError::Full(c)) = tx.try_send(chunk) {
                        chunks_to_forward.push(c);
                    }
                    Ok(())
                },
            )
            .await?;

        for pending_chunk in chunks_to_forward {
            let _ = tx.send(pending_chunk).await;
        }

        let is_dml_or_ddl = summary_val
            .get("isDmlOrDdl")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let total_rows = summary_val
            .get("totalRows")
            .and_then(Value::as_u64)
            .unwrap_or(0) as usize;
        let affected_rows = summary_val.get("affectedRows").and_then(Value::as_u64);
        let duration_ms = summary_val
            .get("durationMs")
            .and_then(Value::as_u64)
            .unwrap_or_else(|| start.elapsed().as_millis() as u64);

        Ok(QuerySummary {
            success: true,
            database: target_db,
            total_rows,
            affected_rows,
            is_dml_or_ddl,
            duration_ms,
            route_node: Some("local-jdbc".to_string()),
            route_description: Some(format!(
                "本地外置 JDBC 驱动 ({} v{}.{})",
                self.jar_file_name, self.driver_major, self.driver_minor
            )),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn cancel_running_query(&self, query_id: &str) -> CoreResult<bool> {
        let mut req = Map::new();
        req.insert("queryId".to_string(), Value::String(query_id.to_string()));
        let res = self
            .proc
            .call("cancel", req, Duration::from_secs(5))
            .await?;
        Ok(res
            .get("cancelled")
            .and_then(Value::as_bool)
            .unwrap_or(false))
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        validate_explain_sql(sql, &self.engine, self.read_only)?;
        let mut req = Map::new();
        req.insert("database".to_string(), Value::String(db.to_string()));
        req.insert("sql".to_string(), Value::String(sql.to_string()));
        let res = self
            .proc
            .call("explain", req, Duration::from_secs(30))
            .await?;

        let columns: Vec<String> = res
            .get("columns")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .unwrap_or_default();
        let rows: Vec<BTreeMap<String, Value>> = res
            .get("rows")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(|r| {
                        let obj = r.as_object()?;
                        Some(
                            obj.iter()
                                .map(|(k, v)| (k.clone(), v.clone()))
                                .collect::<BTreeMap<String, Value>>(),
                        )
                    })
                    .collect()
            })
            .unwrap_or_default();
        let duration_ms = res.get("durationMs").and_then(Value::as_u64).unwrap_or(0);

        Ok(ExplainResult {
            success: true,
            columns,
            rows,
            duration_ms,
            error_message: None,
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

/// Probes a local JDBC driver JAR (driver loading only if `jdbc_url` is omitted, or full live
/// database handshake if `jdbc_url` is provided).
#[allow(clippy::too_many_arguments)]
pub async fn test_local_jdbc_driver(
    registry: &LocalDriverRegistry,
    db_type: &str,
    jar_file_name: Option<&str>,
    driver_class_name: Option<&str>,
    jdbc_url: Option<&str>,
    username: Option<&str>,
    password: Option<&str>,
) -> LocalDriverTestResultDto {
    let start = Instant::now();
    let engine = DbEngineType::from_str_loose(db_type);
    let binding = registry.binding_for(&engine);

    let effective_jar = jar_file_name
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| binding.as_ref().and_then(|b| b.jar_file_name.clone()));
    let effective_class = driver_class_name
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| binding.as_ref().and_then(|b| b.driver_class_name.clone()));

    let Some(jar_name) = effective_jar else {
        return LocalDriverTestResultDto {
            success: false,
            mode: "jdbc".to_string(),
            db_type: engine.as_pacer_db_type().to_string(),
            driver_info: None,
            server_version: None,
            latency_ms: start.elapsed().as_millis() as u64,
            message: "未指定要探测的本地 .jar 驱动包".to_string(),
        };
    };

    if let Some(url) = jdbc_url.map(str::trim).filter(|s| !s.is_empty()) {
        let cfg = DirectConfig {
            db_type: engine.clone(),
            host: None,
            port: None,
            database: None,
            jdbc_url: url.to_string(),
            driver_ref: None,
            driver_class: effective_class.clone(),
            username: username
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: true,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("urlOnly".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("never".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: Some("jdbc".to_string()),
            external_driver_jar: Some(jar_name.clone()),
            external_driver_class: effective_class.clone(),
            odbc_driver_name: None,
            odbc_connection_string: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        };

        return match JdbcBridgeBackend::connect(
            &cfg,
            password,
            registry,
            &jar_name,
            effective_class.as_deref(),
        )
        .await
        {
            Ok(backend) => {
                let ping_res = backend.test_connection().await;
                let drv_info = format!(
                    "{} (v{}.{})",
                    jar_name, backend.driver_major, backend.driver_minor
                );
                drop(backend);
                match ping_res {
                    Ok(metrics) => LocalDriverTestResultDto {
                        success: true,
                        mode: "jdbc".to_string(),
                        db_type: engine.as_pacer_db_type().to_string(),
                        driver_info: Some(drv_info),
                        server_version: metrics.server_version,
                        latency_ms: start.elapsed().as_millis() as u64,
                        message: metrics.message,
                    },
                    Err(err) => LocalDriverTestResultDto {
                        success: false,
                        mode: "jdbc".to_string(),
                        db_type: engine.as_pacer_db_type().to_string(),
                        driver_info: Some(drv_info),
                        server_version: None,
                        latency_ms: start.elapsed().as_millis() as u64,
                        message: format!("驱动加载成功但数据库探活失败: {err}"),
                    },
                }
            }
            Err(err) => LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(jar_name),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            },
        };
    }

    // Driver-only probe (no live database URL supplied)
    let primary_jar = match registry.resolve_jar_path(&jar_name) {
        Ok(p) => p,
        Err(err) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: None,
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
    };
    let aux_jars = registry.list_auxiliary_jars(&jar_name);
    let drivers_dir = registry.drivers_dir();
    let custom_java = registry.custom_java_home();

    let (java_opt, javac_opt) = match tokio::task::spawn_blocking(move || {
        resolve_java_binaries(custom_java.as_deref())
    })
    .await
    {
        Ok(pair) => pair,
        Err(err) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(jar_name),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
    };

    let Some(java_bin) = java_opt else {
        return LocalDriverTestResultDto {
            success: false,
            mode: "jdbc".to_string(),
            db_type: engine.as_pacer_db_type().to_string(),
            driver_info: Some(jar_name),
            server_version: None,
            latency_ms: start.elapsed().as_millis() as u64,
            message: "未检测到本地 Java 运行环境，请安装 JDK 11+ 或在上方指定 Java 目录"
                .to_string(),
        };
    };

    let cache_dir = match tokio::task::spawn_blocking(move || {
        ensure_bridge_compiled(&drivers_dir, javac_opt.as_deref())
    })
    .await
    {
        Ok(Ok(d)) => d,
        Ok(Err(err)) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(jar_name),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
        Err(err) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(jar_name),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
    };

    let mut cmd = Command::new(&java_bin);
    cmd.args(["-Dfile.encoding=UTF-8", "-cp"])
        .arg(&cache_dir)
        .arg(BRIDGE_MAIN_CLASS);

    let proc = match NdjsonBridgeProcess::spawn(cmd, "local-jdbc-probe") {
        Ok(p) => p,
        Err(err) => {
            return LocalDriverTestResultDto {
                success: false,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(jar_name),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: err.to_string(),
            };
        }
    };

    let mut req = Map::new();
    req.insert(
        "primaryJar".to_string(),
        Value::String(primary_jar.to_string_lossy().into_owned()),
    );
    req.insert(
        "auxiliaryJars".to_string(),
        Value::Array(
            aux_jars
                .into_iter()
                .map(|p| Value::String(p.to_string_lossy().into_owned()))
                .collect(),
        ),
    );
    if let Some(cls) = effective_class {
        req.insert("driverClass".to_string(), Value::String(cls));
    }

    match proc.call("probe_driver", req, Duration::from_secs(15)).await {
        Ok(data) => {
            let cls = data
                .get("driverClass")
                .and_then(Value::as_str)
                .unwrap_or("unknown");
            let major = data.get("majorVersion").and_then(Value::as_i64).unwrap_or(0);
            let minor = data.get("minorVersion").and_then(Value::as_i64).unwrap_or(0);
            LocalDriverTestResultDto {
                success: true,
                mode: "jdbc".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: Some(format!("{cls} (JDBC {major}.{minor})")),
                server_version: None,
                latency_ms: start.elapsed().as_millis() as u64,
                message: format!(
                    "本地 JDBC 驱动包 {jar_name} 探测通过：已成功加载 {cls} (v{major}.{minor})"
                ),
            }
        }
        Err(err) => LocalDriverTestResultDto {
            success: false,
            mode: "jdbc".to_string(),
            db_type: engine.as_pacer_db_type().to_string(),
            driver_info: Some(jar_name),
            server_version: None,
            latency_ms: start.elapsed().as_millis() as u64,
            message: err.to_string(),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ensure_bridge_compiled_zero_jdk_extracts_valid_java11_bytecode() {
        let tmp_dir = std::env::temp_dir().join(format!("pacer_zero_jdk_bridge_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&tmp_dir).unwrap();

        let cache_dir = ensure_bridge_compiled(&tmp_dir, None)
            .expect("ensure_bridge_compiled must succeed without javac");
        let main_class = cache_dir.join("PacerJdbcBridge.class");
        assert!(main_class.is_file(), "PacerJdbcBridge.class must exist");
        assert!(is_bridge_compiled(&tmp_dir));

        let bytes = std::fs::read(&main_class).unwrap();
        assert!(bytes.len() > 16, "class file must be non-empty");
        assert_eq!(&bytes[0..4], &[0xCA, 0xFE, 0xBA, 0xBE], "invalid JVM magic");
        let major_version = u16::from_be_bytes([bytes[6], bytes[7]]);
        assert_eq!(major_version, 55, "expected Java 11 bytecode (major version 55)");

        let class_count = std::fs::read_dir(&cache_dir)
            .unwrap()
            .flatten()
            .filter(|e| {
                e.path()
                    .extension()
                    .and_then(|s| s.to_str())
                    .is_some_and(|ext| ext == "class")
            })
            .count();
        assert!(
            class_count >= 5,
            "expected at least 5 extracted bridge .class files, got {class_count}"
        );

        // Idempotent second call returns identical cache directory cleanly
        let cache_dir2 = ensure_bridge_compiled(&tmp_dir, None).unwrap();
        assert_eq!(cache_dir, cache_dir2);

        let _ = std::fs::remove_dir_all(&tmp_dir);
    }

    #[test]
    fn test_rewrite_jdbc_url_host_port_across_engines() {
        assert_eq!(
            rewrite_jdbc_url_host_port(
                "jdbc:mysql://db.prod.internal:3306/orders?useSSL=true",
                "127.0.0.1",
                45100
            ),
            "jdbc:mysql://127.0.0.1:45100/orders?useSSL=true"
        );
        assert_eq!(
            rewrite_jdbc_url_host_port(
                "jdbc:oracle:thin:@//ora.internal:1521/ORCLPDB1",
                "127.0.0.1",
                45101
            ),
            "jdbc:oracle:thin:@//127.0.0.1:45101/ORCLPDB1"
        );
        assert_eq!(
            rewrite_jdbc_url_host_port(
                "jdbc:oracle:thin:@ora.internal:1521:ORCL",
                "127.0.0.1",
                45102
            ),
            "jdbc:oracle:thin:@127.0.0.1:45102:ORCL"
        );
        assert_eq!(
            rewrite_jdbc_url_host_port("jdbc:dm://10.0.2.8:5236/SYSDBA", "127.0.0.1", 45103),
            "jdbc:dm://127.0.0.1:45103/SYSDBA"
        );
        assert_eq!(
            rewrite_jdbc_url_host_port(
                "jdbc:sqlserver://mssql.internal:1433;databaseName=erp",
                "127.0.0.1",
                45104
            ),
            "jdbc:sqlserver://127.0.0.1:45104;databaseName=erp"
        );
    }

    const FAKE_JDBC_DRIVER_JAVA: &str = r#"
package fake.jdbc;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.logging.Logger;

public final class FakeDriver implements Driver {
    @Override
    public Connection connect(String url, Properties info) throws SQLException {
        if (url == null || !url.startsWith("jdbc:fake:")) {
            return null;
        }
        String pwd = info == null ? null : info.getProperty("password");
        if ("wrong_pwd".equals(pwd)) {
            throw new SQLException("invalid fake credentials");
        }
        return createConnection();
    }

    @Override
    public boolean acceptsURL(String url) {
        return url != null && url.startsWith("jdbc:fake:");
    }

    @Override
    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
        return new DriverPropertyInfo[0];
    }

    @Override
    public int getMajorVersion() { return 23; }

    @Override
    public int getMinorVersion() { return 5; }

    @Override
    public boolean jdbcCompliant() { return true; }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    private static Connection createConnection() {
        final boolean[] closed = new boolean[]{false};
        return (Connection) Proxy.newProxyInstance(
            FakeDriver.class.getClassLoader(),
            new Class<?>[]{Connection.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "isClosed": return closed[0];
                    case "close": closed[0] = true; return null;
                    case "isValid": return !closed[0];
                    case "getCatalog": return "APP_SCHEMA";
                    case "getSchema": return "APP_SCHEMA";
                    case "setCatalog":
                    case "setSchema": return null;
                    case "getMetaData": return createMetaData();
                    case "createStatement": return createStatement();
                    default: return defaultReturn(method.getReturnType());
                }
            }
        );
    }

    private static DatabaseMetaData createMetaData() {
        return (DatabaseMetaData) Proxy.newProxyInstance(
            FakeDriver.class.getClassLoader(),
            new Class<?>[]{DatabaseMetaData.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getDatabaseProductName": return "FakeOracleDB";
                    case "getDatabaseProductVersion": return "19.22.0.0.0";
                    case "getDriverName": return "Fake Oracle JDBC Driver";
                    case "getDriverVersion": return "23.5.0";
                    case "getDriverMajorVersion": return 23;
                    case "getDriverMinorVersion": return 5;
                    case "getSchemas":
                        return createResultSet(
                            Arrays.asList("TABLE_SCHEM"),
                            Arrays.asList(
                                new Object[]{"APP_SCHEMA"},
                                new Object[]{"SYS"}
                            )
                        );
                    case "getCatalogs":
                        return createResultSet(
                            Arrays.asList("TABLE_CAT"),
                            Collections.singletonList(new Object[]{"APP_SCHEMA"})
                        );
                    case "getTables":
                        return createResultSet(
                            Arrays.asList("TABLE_NAME", "TABLE_TYPE", "REMARKS"),
                            Arrays.asList(
                                new Object[]{"USERS", "TABLE", "用户表"},
                                new Object[]{"ORDERS", "TABLE", "订单表"}
                            )
                        );
                    case "getPrimaryKeys":
                        return createResultSet(
                            Arrays.asList("COLUMN_NAME"),
                            Collections.singletonList(new Object[]{"ID"})
                        );
                    case "getColumns":
                        return createResultSet(
                            Arrays.asList("COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "DECIMAL_DIGITS", "NULLABLE", "IS_NULLABLE", "COLUMN_DEF", "REMARKS"),
                            Arrays.asList(
                                new Object[]{"ID", "NUMBER", 19, 0, DatabaseMetaData.columnNoNulls, "NO", null, "主键"},
                                new Object[]{"EMAIL", "VARCHAR2", 128, 0, DatabaseMetaData.columnNullable, "YES", null, "邮箱"}
                            )
                        );
                    case "getIndexInfo":
                        return createResultSet(
                            Arrays.asList("TYPE", "INDEX_NAME", "COLUMN_NAME", "NON_UNIQUE", "ORDINAL_POSITION"),
                            Collections.singletonList(
                                new Object[]{(int) DatabaseMetaData.tableIndexOther, "IDX_USERS_EMAIL", "EMAIL", false, 1}
                            )
                        );
                    default: return defaultReturn(method.getReturnType());
                }
            }
        );
    }

    private static Statement createStatement() {
        final ResultSet[] currentRs = new ResultSet[]{null};
        final long[] updateCount = new long[]{-1L};
        return (Statement) Proxy.newProxyInstance(
            FakeDriver.class.getClassLoader(),
            new Class<?>[]{Statement.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "execute": {
                        String sql = String.valueOf(args[0]).trim().toUpperCase();
                        if (sql.startsWith("SELECT") || sql.startsWith("EXPLAIN")) {
                            currentRs[0] = createResultSet(
                                Arrays.asList("ID", "EMAIL", "RAW_BIN"),
                                Arrays.asList(
                                    new Object[]{9223372036854775001L, "alice@fwpt.cn", new byte[]{(byte) 0xCA, (byte) 0xFE}},
                                    new Object[]{42L, null, null}
                                )
                            );
                            updateCount[0] = -1L;
                            return true;
                        }
                        currentRs[0] = null;
                        updateCount[0] = 3L;
                        return false;
                    }
                    case "getResultSet": return currentRs[0];
                    case "getLargeUpdateCount": return updateCount[0];
                    case "getUpdateCount": return (int) updateCount[0];
                    case "setMaxRows":
                    case "setQueryTimeout":
                    case "cancel":
                    case "close": return null;
                    default: return defaultReturn(method.getReturnType());
                }
            }
        );
    }

    private static ResultSet createResultSet(List<String> cols, List<Object[]> rows) {
        final int[] idx = new int[]{-1};
        ResultSetMetaData rsmd = (ResultSetMetaData) Proxy.newProxyInstance(
            FakeDriver.class.getClassLoader(),
            new Class<?>[]{ResultSetMetaData.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getColumnCount": return cols.size();
                    case "getColumnLabel":
                    case "getColumnName": return cols.get(((Integer) args[0]) - 1);
                    default: return defaultReturn(method.getReturnType());
                }
            }
        );

        return (ResultSet) Proxy.newProxyInstance(
            FakeDriver.class.getClassLoader(),
            new Class<?>[]{ResultSet.class},
            (proxy, method, args) -> {
                switch (method.getName()) {
                    case "next":
                        idx[0]++;
                        return idx[0] < rows.size();
                    case "getMetaData": return rsmd;
                    case "getObject": {
                        Object[] row = rows.get(idx[0]);
                        return args[0] instanceof Integer ? row[((Integer) args[0]) - 1] : row[cols.indexOf(args[0])];
                    }
                    case "getString": {
                        Object[] row = rows.get(idx[0]);
                        Object v = args[0] instanceof Integer ? row[((Integer) args[0]) - 1] : row[cols.indexOf(args[0])];
                        return v == null ? null : String.valueOf(v);
                    }
                    case "getInt": {
                        Object[] row = rows.get(idx[0]);
                        Object v = args[0] instanceof Integer ? row[((Integer) args[0]) - 1] : row[cols.indexOf(args[0])];
                        return v instanceof Number ? ((Number) v).intValue() : 0;
                    }
                    case "getBoolean": {
                        Object[] row = rows.get(idx[0]);
                        Object v = args[0] instanceof Integer ? row[((Integer) args[0]) - 1] : row[cols.indexOf(args[0])];
                        return v instanceof Boolean && (Boolean) v;
                    }
                    case "close": return null;
                    default: return defaultReturn(method.getReturnType());
                }
            }
        );
    }

    private static Object defaultReturn(Class<?> ret) {
        if (ret == boolean.class) return false;
        if (ret == int.class) return 0;
        if (ret == long.class) return 0L;
        if (ret == short.class) return (short) 0;
        if (ret == byte.class) return (byte) 0;
        if (ret == double.class) return 0.0;
        if (ret == float.class) return 0.0f;
        return null;
    }
}
"#;

    #[tokio::test]
    async fn test_jdbc_bridge_end_to_end_with_dynamically_compiled_fake_driver_jar() {
        let (java_opt, javac_opt) = resolve_java_binaries(None);
        let (Some(_java), Some(javac)) = (java_opt, javac_opt) else {
            // Skip cleanly on CI runners without JDK installed.
            return;
        };

        let base = std::env::temp_dir().join(format!("pacer_jdbc_e2e_{}", Uuid::new_v4()));
        let build_dir = base.join("build");
        let classes_dir = base.join("classes");
        let storage_dir = base.join("storage");
        let staging_dir = base.join("staging");
        std::fs::create_dir_all(&build_dir).unwrap();
        std::fs::create_dir_all(&classes_dir).unwrap();
        std::fs::create_dir_all(&storage_dir).unwrap();
        std::fs::create_dir_all(&staging_dir).unwrap();

        let java_file = build_dir.join("FakeDriver.java");
        std::fs::write(&java_file, FAKE_JDBC_DRIVER_JAVA).unwrap();

        let mut compile_cmd = Command::new(&javac);
        compile_cmd
            .args(["-encoding", "UTF-8", "-d"])
            .arg(&classes_dir)
            .arg(&java_file);
        configure_hidden_command(&mut compile_cmd);
        let compile_out = compile_cmd.output().expect("run javac on FakeDriver");
        assert!(
            compile_out.status.success(),
            "FakeDriver compile failed: {}",
            String::from_utf8_lossy(&compile_out.stderr)
        );

        let fake_jar_path = staging_dir.join("ojdbc-fake-23.5.jar");
        {
            let f = std::fs::File::create(&fake_jar_path).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);
            z.start_file("META-INF/MANIFEST.MF", opts).unwrap();
            z.write_all(b"Manifest-Version: 1.0\r\nImplementation-Version: 23.5.0\r\n")
                .unwrap();
            z.start_file("META-INF/services/java.sql.Driver", opts)
                .unwrap();
            z.write_all(b"fake.jdbc.FakeDriver\n").unwrap();
            let class_bytes = std::fs::read(classes_dir.join("fake/jdbc/FakeDriver.class")).unwrap();
            z.start_file("fake/jdbc/FakeDriver.class", opts).unwrap();
            z.write_all(&class_bytes).unwrap();
            z.finish().unwrap();
        }

        let registry = LocalDriverRegistry::new(&storage_dir);
        let (overview, _) = registry
            .import_jar(&fake_jar_path, Some("oracle"), None)
            .expect("import fake jar");
        assert_eq!(overview.jars.len(), 1);
        assert_eq!(
            overview.jars[0].detected_drivers[0].class_name,
            "fake.jdbc.FakeDriver"
        );

        // 1. Driver-only probe
        let probe = test_local_jdbc_driver(
            &registry,
            "oracle",
            Some("ojdbc-fake-23.5.jar"),
            None,
            None,
            None,
            None,
        )
        .await;
        assert!(probe.success, "probe failed: {}", probe.message);
        assert!(probe.driver_info.as_deref().unwrap_or("").contains("23.5"));

        // 2. Full connection via connect_direct_with_local_drivers (Oracle auto-routes to bound JAR!)
        let mk_cfg = |read_only: bool| DirectConfig {
            db_type: DbEngineType::Oracle,
            host: Some("127.0.0.1".to_string()),
            port: Some(1521),
            database: Some("APP_SCHEMA".to_string()),
            jdbc_url: "jdbc:fake://127.0.0.1:1521/APP_SCHEMA".to_string(),
            driver_ref: None,
            driver_class: None,
            username: Some("scott".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("urlOnly".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("never".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: Some("auto".to_string()),
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        };

        let backend = crate::connect_direct_with_local_drivers(
            &mk_cfg(false),
            Some("tiger"),
            &registry,
        )
        .await
        .expect("connect fake jdbc");

        let ping = backend.test_connection().await.unwrap();
        assert!(ping.success);
        assert!(ping.server_version.unwrap().contains("FakeOracleDB"));
        assert!(ping.message.contains("ojdbc-fake-23.5.jar"));
        assert!(ping.message.contains("v23.5"));

        let dbs = backend.list_databases().await.unwrap();
        assert!(dbs.iter().any(|d| d.name == "APP_SCHEMA" && !d.is_system));
        assert!(dbs.iter().any(|d| d.name == "SYS" && d.is_system));

        let tables = backend.list_tables("APP_SCHEMA").await.unwrap();
        assert!(tables.iter().any(|t| t.name == "USERS"));

        let cols = backend.list_columns("APP_SCHEMA", "USERS").await.unwrap();
        assert!(cols.iter().any(|c| c.name == "ID" && c.is_primary_key && !c.nullable));
        assert!(cols.iter().any(|c| c.name == "EMAIL" && c.nullable));

        let idxs = backend.list_indexes("APP_SCHEMA", "USERS").await.unwrap();
        assert!(idxs.iter().any(|i| i.name == "IDX_USERS_EMAIL" && i.unique));

        let ddl = backend.get_table_ddl("APP_SCHEMA", "USERS").await.unwrap();
        assert!(ddl.contains("CREATE TABLE") && ddl.contains("USERS"));

        let (tx, mut rx) = mpsc::channel(8);
        let summary = backend
            .execute_query(
                QueryReq {
                    database: Some("APP_SCHEMA".to_string()),
                    sql: "SELECT ID, EMAIL, RAW_BIN FROM USERS".to_string(),
                    limit: Some(100),
                    query_id: Some("q-jdbc-1".to_string()),
                    timeout_sec: Some(15),
                },
                tx,
            )
            .await
            .unwrap();
        assert!(summary.success);
        assert_eq!(summary.total_rows, 2);
        assert_eq!(summary.route_node.as_deref(), Some("local-jdbc"));

        let chunk = rx.recv().await.expect("expected query chunk");
        assert_eq!(chunk.columns, vec!["ID", "EMAIL", "RAW_BIN"]);
        // Snowflake 64-bit integer (> 2^53 - 1) preserved losslessly as string!
        assert_eq!(chunk.rows[0]["ID"], Value::String("9223372036854775001".to_string()));
        assert_eq!(chunk.rows[0]["EMAIL"], Value::String("alice@fwpt.cn".to_string()));
        assert!(chunk.rows[0]["RAW_BIN"].as_str().unwrap().contains("<BLOB 2B: 0xCAFE>"));
        assert_eq!(chunk.rows[1]["ID"], serde_json::json!(42));
        assert_eq!(chunk.rows[1]["EMAIL"], Value::Null);

        // DML update count
        let (tx_dml, _rx_dml) = mpsc::channel(4);
        let dml_sum = backend
            .execute_query(
                QueryReq {
                    database: Some("APP_SCHEMA".to_string()),
                    sql: "UPDATE USERS SET EMAIL = 'x@fwpt.cn' WHERE ID = 42".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_dml,
            )
            .await
            .unwrap();
        assert!(dml_sum.is_dml_or_ddl);
        assert_eq!(dml_sum.affected_rows, Some(3));
        drop(backend);

        // 3. Read-only AST guard blocks mutating SQL before reaching Java driver!
        let ro_backend = crate::connect_direct_with_local_drivers(
            &mk_cfg(true),
            Some("tiger"),
            &registry,
        )
        .await
        .expect("connect read-only fake jdbc");
        let (tx_ro, _rx_ro) = mpsc::channel(4);
        let ro_err = ro_backend
            .execute_query(
                QueryReq {
                    database: Some("APP_SCHEMA".to_string()),
                    sql: "DELETE FROM USERS WHERE ID = 1".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ro,
            )
            .await
            .unwrap_err();
        assert!(matches!(ro_err, CoreError::PermissionDenied(_)));
        drop(ro_backend);

        let _ = std::fs::remove_dir_all(&base);
    }
}
