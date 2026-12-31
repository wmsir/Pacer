use std::collections::{BTreeMap, HashMap, HashSet};
use std::net::{IpAddr, SocketAddr};
use std::sync::Mutex as StdMutex;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use reqwest::Client;
use serde::Deserialize;
use serde_json::Value;
use tokio::sync::mpsc;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DbEngineType,
    DirectConfig, ExplainResult, IndexMeta, ObjectSearchHit, PingMetrics, QueryChunk, QueryReq,
    QuerySummary, TableMeta,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

use crate::sqlite::adaptive_chunk_size;
use crate::ssh_tunnel::{open_ssh_tunnel, SshTunnelHandle};
use crate::{i64_to_json, u64_to_json};

#[derive(Debug, Deserialize)]
struct ClickHouseMetaCol {
    name: String,
    #[serde(rename = "type")]
    _col_type: String,
}

#[derive(Debug, Deserialize)]
struct ClickHouseJsonCompact {
    #[serde(default)]
    meta: Vec<ClickHouseMetaCol>,
    #[serde(default)]
    data: Vec<Vec<Value>>,
    #[serde(default)]
    _rows: Option<usize>,
}

/// Native ClickHouse backend using its HTTP(S) JSONCompact protocol.
pub struct ClickHouseBackend {
    client: Client,
    base_url: String,
    default_db: String,
    username: String,
    password: Option<String>,
    read_only: bool,
    running_query_ids: StdMutex<HashMap<String, String>>,
    _ssh_tunnel: Option<SshTunnelHandle>,
}

struct ChRunningGuard<'a> {
    map: &'a StdMutex<HashMap<String, String>>,
    key: Option<String>,
}

impl Drop for ChRunningGuard<'_> {
    fn drop(&mut self) {
        if let Some(ref k) = self.key {
            if let Ok(mut g) = self.map.lock() {
                g.remove(k);
            }
        }
    }
}

impl ClickHouseBackend {
    pub async fn connect(config: &DirectConfig, password: Option<&str>) -> CoreResult<Self> {
        let host = config
            .host
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("localhost");
        let port = config.port.unwrap_or(8123);
        let jdbc_low = config.jdbc_url.to_ascii_lowercase();
        let use_ssl = config.ssl.as_ref().is_some_and(|s| s.enabled)
            || jdbc_low.contains("ssl=true")
            || jdbc_low.starts_with("https://")
            || jdbc_low.starts_with("jdbc:clickhouse:https://")
            || port == 8443;

        let ssh_tunnel = match config.ssh.as_ref().filter(|s| s.enabled) {
            Some(ssh_cfg) => Some(open_ssh_tunnel(ssh_cfg, host, port).await?),
            None => None,
        };
        let tunnel_local_port = ssh_tunnel.as_ref().map(SshTunnelHandle::local_port);
        let ssl_mode_low = config
            .ssl
            .as_ref()
            .and_then(|s| s.mode.as_deref())
            .map(|m| m.trim().to_ascii_lowercase());
        let transport = resolve_clickhouse_transport(
            host,
            port,
            use_ssl,
            tunnel_local_port,
            ssl_mode_low.as_deref(),
        );
        let base_url = transport.base_url;
        let ca_path = config
            .ssl
            .as_ref()
            .and_then(|s| s.ca_cert.as_deref())
            .map(str::trim)
            .filter(|s| !s.is_empty());

        let mut builder = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(8));
        if let Some((ref resolve_domain, resolve_addr)) = transport.resolve_override {
            builder = builder.resolve(resolve_domain, resolve_addr);
        }
        if transport.bypass_proxy {
            // Never route loopback or SSH-tunnel ClickHouse connections through system HTTP_PROXY.
            builder = builder.no_proxy();
        }
        if use_ssl {
            if let Some(ca) = ca_path {
                let pem = std::fs::read(ca).map_err(|e| {
                    CoreError::InvalidConfig(format!("读取 ClickHouse CA 证书失败 ({ca}): {e}"))
                })?;
                let cert = reqwest::Certificate::from_pem(&pem).map_err(|e| {
                    CoreError::InvalidConfig(format!("解析 ClickHouse PEM 证书失败 ({ca}): {e}"))
                })?;
                builder = builder.add_root_certificate(cert);
            }
            if transport.skip_cert_verify {
                builder = builder.danger_accept_invalid_certs(true);
                #[cfg(feature = "tls-native")]
                {
                    builder = builder.danger_accept_invalid_hostnames(true);
                }
            } else if transport.skip_hostname_verify {
                #[cfg(feature = "tls-native")]
                {
                    builder = builder.danger_accept_invalid_hostnames(true);
                }
                #[cfg(all(feature = "tls-rustls", not(feature = "tls-native")))]
                {
                    builder = builder.danger_accept_invalid_certs(true);
                }
            }
        }
        let client = builder
            .build()
            .map_err(|e| CoreError::Transport(format!("ClickHouse HTTP 客户端初始化失败: {e}")))?;

        let default_db = config
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("default")
            .to_string();

        let username = config
            .username
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("default")
            .to_string();

        let backend = Self {
            client,
            base_url,
            default_db,
            username,
            password: password.map(|p| p.to_string()),
            read_only: config.read_only,
            running_query_ids: StdMutex::new(HashMap::new()),
            _ssh_tunnel: ssh_tunnel,
        };

        // Validate connectivity immediately on connect.
        let _ = backend.query_compact("SELECT 1", None, None, Some(10)).await?;
        Ok(backend)
    }

    fn build_post_request(
        &self,
        sql: &str,
        database: Option<&str>,
        format_name: Option<&str>,
        ch_query_id: Option<&str>,
        timeout_sec: Option<u32>,
    ) -> reqwest::RequestBuilder {
        let mut params: Vec<(&str, String)> = Vec::new();
        if self.read_only {
            params.push(("readonly", "1".to_string()));
        }
        if let Some(fmt) = format_name {
            params.push(("default_format", fmt.to_string()));
        }
        if let Some(ch_qid) = ch_query_id {
            params.push(("query_id", ch_qid.to_string()));
        }
        if let Some(t) = timeout_sec.filter(|&s| s > 0) {
            params.push(("max_execution_time", t.to_string()));
        }

        let mut req = self
            .client
            .post(&self.base_url)
            .query(&params)
            .header("X-ClickHouse-User", &self.username);

        if let Some(ref pwd) = self.password {
            if !pwd.is_empty() {
                req = req.header("X-ClickHouse-Key", pwd);
            }
        }
        let db_hdr = database
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&self.default_db);
        if !db_hdr.is_empty() {
            req = req.header("X-ClickHouse-Database", db_hdr);
        }

        req.body(sql.to_string())
    }

    async fn post_raw(
        &self,
        sql: &str,
        database: Option<&str>,
        with_json_compact: bool,
        ch_query_id: Option<&str>,
        timeout_sec: Option<u32>,
    ) -> CoreResult<String> {
        const MAX_META_BODY_BYTES: usize = 32 * 1024 * 1024;
        let io_timeout = Duration::from_secs(u64::from(timeout_sec.filter(|&s| s > 0).unwrap_or(30)));
        let mut resp = tokio::time::timeout(
            io_timeout,
            self.build_post_request(
                sql,
                database,
                if with_json_compact { Some("JSONCompact") } else { None },
                ch_query_id,
                timeout_sec,
            )
            .send(),
        )
        .await
        .map_err(|_| CoreError::Transport("ClickHouse 请求超时".to_string()))?
        .map_err(|e| CoreError::Transport(format!("ClickHouse 请求失败: {e}")))?;
        let status = resp.status();
        let mut raw = Vec::new();
        while let Some(chunk) = tokio::time::timeout(io_timeout, resp.chunk())
            .await
            .map_err(|_| CoreError::Transport("读取 ClickHouse 响应超时".to_string()))?
            .map_err(|e| CoreError::ExecutionFailed(format!("读取 ClickHouse 响应失败: {e}")))?
        {
            if raw.len().saturating_add(chunk.len()) > MAX_META_BODY_BYTES {
                return Err(CoreError::ExecutionFailed(
                    "ClickHouse 元数据响应体超过 32MB 安全上限".to_string(),
                ));
            }
            raw.extend_from_slice(&chunk);
        }
        let body = String::from_utf8(raw).map_err(|e| {
            CoreError::ParseError(format!("ClickHouse 响应非有效 UTF-8: {e}"))
        })?;
        if !status.is_success() {
            return Err(CoreError::ExecutionFailed(body.trim().to_string()));
        }
        Ok(body)
    }

    async fn query_compact(
        &self,
        sql: &str,
        database: Option<&str>,
        ch_query_id: Option<&str>,
        timeout_sec: Option<u32>,
    ) -> CoreResult<(Vec<String>, Vec<BTreeMap<String, Value>>)> {
        let body = self
            .post_raw(sql, database, true, ch_query_id, timeout_sec)
            .await?;
        let trimmed = body.trim();
        if trimmed.is_empty() {
            return Ok((Vec::new(), Vec::new()));
        }
        let parsed: ClickHouseJsonCompact = serde_json::from_str(trimmed).map_err(|e| {
            CoreError::ParseError(format!("解析 ClickHouse JSONCompact 响应失败: {e}"))
        })?;
        let cols: Vec<String> = parsed.meta.into_iter().map(|m| m.name).collect();
        let mut rows = Vec::with_capacity(parsed.data.len());
        for raw_row in parsed.data {
            let mut map = BTreeMap::new();
            for (idx, col) in cols.iter().enumerate() {
                let v = raw_row.get(idx).cloned().unwrap_or(Value::Null);
                map.insert(col.clone(), normalize_ch_value(v));
            }
            rows.push(map);
        }
        Ok((cols, rows))
    }
}

fn normalize_ch_value(val: Value) -> Value {
    match val {
        Value::Number(ref n) => {
            if let Some(i) = n.as_i64() {
                i64_to_json(i)
            } else if let Some(u) = n.as_u64() {
                u64_to_json(u)
            } else {
                val
            }
        }
        other => other,
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ClickHouseTransport {
    base_url: String,
    resolve_override: Option<(String, SocketAddr)>,
    bypass_proxy: bool,
    skip_cert_verify: bool,
    skip_hostname_verify: bool,
}

fn is_ip_literal(host: &str) -> bool {
    host.trim_matches(|c| c == '[' || c == ']')
        .parse::<IpAddr>()
        .is_ok()
}

fn resolve_clickhouse_transport(
    original_host: &str,
    original_port: u16,
    use_ssl: bool,
    ssh_local_port: Option<u16>,
    ssl_mode: Option<&str>,
) -> ClickHouseTransport {
    let scheme = if use_ssl { "https" } else { "http" };
    let trimmed_mode = ssl_mode.map(str::trim).filter(|s| !s.is_empty());
    let skip_cert_verify = should_skip_ch_tls_verify(trimmed_mode);
    let mut skip_hostname_verify = should_skip_ch_tls_hostname(trimmed_mode);

    if let Some(local_port) = ssh_local_port {
        let local_addr = SocketAddr::from(([127, 0, 0, 1], local_port));
        if use_ssl && !is_ip_literal(original_host) {
            // RH5: Keep the real DB hostname in the HTTPS URL and override DNS resolution to
            // 127.0.0.1:<local_port> so TLS SNI and hostname verification validate against
            // `original_host` rather than failing against "127.0.0.1".
            return ClickHouseTransport {
                base_url: format!("https://{original_host}:{local_port}/"),
                resolve_override: Some((original_host.to_string(), local_addr)),
                bypass_proxy: true,
                skip_cert_verify,
                skip_hostname_verify,
            };
        }
        // Plaintext HTTP or IP-literal HTTPS over SSH: dial 127.0.0.1:<local_port> directly.
        // For IP-literal HTTPS without explicit mode, default to CA-chain verification (VerifyCa).
        if use_ssl && trimmed_mode.is_none() {
            skip_hostname_verify = true;
        }
        return ClickHouseTransport {
            base_url: format!("{scheme}://127.0.0.1:{local_port}/"),
            resolve_override: None,
            bypass_proxy: true,
            skip_cert_verify,
            skip_hostname_verify,
        };
    }

    let formatted_host = if original_host.contains(':') && !original_host.starts_with('[') {
        format!("[{original_host}]")
    } else {
        original_host.to_string()
    };
    let bypass_proxy = original_host.eq_ignore_ascii_case("localhost")
        || original_host == "127.0.0.1"
        || original_host == "::1"
        || original_host == "[::1]";
    ClickHouseTransport {
        base_url: format!("{scheme}://{formatted_host}:{original_port}/"),
        resolve_override: None,
        bypass_proxy,
        skip_cert_verify,
        skip_hostname_verify,
    }
}

fn should_skip_ch_tls_verify(ssl_mode: Option<&str>) -> bool {
    matches!(
        ssl_mode.map(str::trim),
        Some("insecure" | "skip-verify" | "skip_verify" | "no-verify" | "disable" | "disabled")
    )
}

fn should_skip_ch_tls_hostname(ssl_mode: Option<&str>) -> bool {
    should_skip_ch_tls_verify(ssl_mode) || matches!(ssl_mode.map(str::trim), Some("verify-ca" | "verify_ca"))
}

fn escape_ch_str(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('\'', "\\'")
        .replace('\0', "\\0")
}

/// Escapes backslashes BEFORE backticks so ClickHouse backtick identifiers cannot break out
/// via trailing `\` (e.g. ``foo\` ; DROP TABLE bar``).
fn escape_ch_ident(s: &str) -> String {
    s.replace('\\', "\\\\")
        .replace('`', "\\`")
        .replace('\0', "")
}

#[async_trait]
impl DbBackend for ClickHouseBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let started = Instant::now();
        let (_, rows) = self.query_compact("SELECT version() AS ver", None, None, Some(10)).await?;
        let ver = rows
            .first()
            .and_then(|r| r.get("ver"))
            .and_then(|v| v.as_str())
            .unwrap_or("unknown")
            .to_string();
        Ok(PingMetrics {
            success: true,
            latency_ms: started.elapsed().as_millis() as u64,
            server_version: Some(format!("ClickHouse {ver}")),
            message: format!("Connected to ClickHouse {ver}"),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let (_, rows) = self
            .query_compact(
                "SELECT name, engine, comment FROM system.databases ORDER BY name",
                None,
                None,
                None,
            )
            .await?;
        Ok(rows
            .into_iter()
            .map(|r| {
                let name = r
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_string();
                let is_system = matches!(
                    name.as_str(),
                    "system" | "INFORMATION_SCHEMA" | "information_schema"
                );
                let comment = r
                    .get("comment")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.is_empty())
                    .map(str::to_string)
                    .or_else(|| {
                        r.get("engine")
                            .and_then(|v| v.as_str())
                            .filter(|s| !s.is_empty())
                            .map(|e| format!("Engine: {e}"))
                    });
                DatabaseMeta {
                    name,
                    charset: Some("UTF-8".to_string()),
                    collation: None,
                    table_count: None,
                    data_size_mb: None,
                    is_system,
                    comment,
                }
            })
            .collect())
    }

    async fn list_tables(&self, db: &str) -> CoreResult<Vec<TableMeta>> {
        let target_db = if db.trim().is_empty() {
            &self.default_db
        } else {
            db.trim()
        };
        let sql = format!(
            "SELECT name, engine, total_rows, round(total_bytes / 1024.0, 2) AS size_kb, comment \
             FROM system.tables WHERE database = '{}' ORDER BY name",
            escape_ch_str(target_db)
        );
        let (_, rows) = self.query_compact(&sql, Some(target_db), None, None).await?;
        Ok(rows
            .into_iter()
            .map(|r| {
                let name = r
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_string();
                let engine = r
                    .get("engine")
                    .and_then(|v| v.as_str())
                    .map(str::to_string);
                let table_type = if engine
                    .as_deref()
                    .is_some_and(|e| e.to_ascii_lowercase().contains("view"))
                {
                    Some("VIEW".to_string())
                } else {
                    Some("TABLE".to_string())
                };
                let estimated_rows = r.get("total_rows").and_then(|v| match v {
                    Value::Number(n) => n.as_u64(),
                    Value::String(s) => s.parse::<u64>().ok(),
                    _ => None,
                });
                let data_size_kb = r.get("size_kb").and_then(|v| match v {
                    Value::Number(n) => n.as_f64(),
                    Value::String(s) => s.parse::<f64>().ok(),
                    _ => None,
                });
                let comment = r
                    .get("comment")
                    .and_then(|v| v.as_str())
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);
                TableMeta {
                    name,
                    table_type,
                    engine,
                    estimated_rows,
                    data_size_kb,
                    comment,
                }
            })
            .collect())
    }

    async fn list_columns(&self, db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let target_db = if db.trim().is_empty() {
            &self.default_db
        } else {
            db.trim()
        };
        let sql = format!(
            "SELECT name, type, default_expression, comment, is_in_primary_key \
             FROM system.columns WHERE database = '{}' AND table = '{}' ORDER BY position",
            escape_ch_str(target_db),
            escape_ch_str(table)
        );
        let (_, rows) = self.query_compact(&sql, Some(target_db), None, None).await?;
        Ok(rows
            .into_iter()
            .map(|r| {
                let data_type = r
                    .get("type")
                    .and_then(|v| v.as_str())
                    .unwrap_or("String")
                    .to_string();
                let nullable = data_type.starts_with("Nullable(");
                let is_pk = r
                    .get("is_in_primary_key")
                    .and_then(|v| match v {
                        Value::Number(n) => Some(n.as_i64().unwrap_or(0) > 0),
                        Value::Bool(b) => Some(*b),
                        _ => None,
                    })
                    .unwrap_or(false);
                ColumnMeta {
                    name: r
                        .get("name")
                        .and_then(|v| v.as_str())
                        .unwrap_or_default()
                        .to_string(),
                    data_type,
                    nullable,
                    is_primary_key: is_pk,
                    default_value: r
                        .get("default_expression")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.is_empty())
                        .map(str::to_string),
                    comment: r
                        .get("comment")
                        .and_then(|v| v.as_str())
                        .filter(|s| !s.is_empty())
                        .map(str::to_string),
                    masking_rule: None,
                }
            })
            .collect())
    }

    async fn list_indexes(&self, db: &str, table: &str) -> CoreResult<Vec<IndexMeta>> {
        let target_db = if db.trim().is_empty() {
            &self.default_db
        } else {
            db.trim()
        };
        let sql = format!(
            "SELECT name, expr, type FROM system.data_skipping_indices WHERE database = '{}' AND table = '{}'",
            escape_ch_str(target_db),
            escape_ch_str(table)
        );
        let Ok((_, rows)) = self.query_compact(&sql, Some(target_db), None, None).await else {
            return Ok(Vec::new());
        };
        Ok(rows
            .into_iter()
            .map(|r| IndexMeta {
                name: r
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_string(),
                unique: false,
                columns: r
                    .get("expr")
                    .and_then(|v| v.as_str())
                    .map(|s| vec![s.to_string()])
                    .unwrap_or_default(),
                index_type: r.get("type").and_then(|v| v.as_str()).map(str::to_string),
            })
            .collect())
    }

    async fn search_objects(&self, db: &str, query: &str) -> CoreResult<Vec<ObjectSearchHit>> {
        let needle = query.trim().to_ascii_lowercase();
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let target_db = if db.trim().is_empty() {
            &self.default_db
        } else {
            db.trim()
        };
        let pattern = escape_ch_str(&needle);
        let mut hits = Vec::new();
        let mut seen = HashSet::new();

        let tbl_sql = format!(
            "SELECT name, engine, comment FROM system.tables \
             WHERE database = '{}' AND positionCaseInsensitiveUTF8(name, '{}') > 0 \
             ORDER BY name LIMIT 150",
            escape_ch_str(target_db),
            pattern
        );
        if let Ok((_, tbl_rows)) = self.query_compact(&tbl_sql, Some(target_db), None, None).await {
            for r in tbl_rows {
                let name = r
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default()
                    .to_string();
                let engine = r.get("engine").and_then(|v| v.as_str()).unwrap_or("TABLE");
                let kind = if engine.to_ascii_lowercase().contains("view") {
                    "view"
                } else {
                    "table"
                };
                if seen.insert(format!("t:{name}")) {
                    hits.push(ObjectSearchHit {
                        kind: kind.to_string(),
                        database: target_db.to_string(),
                        table_name: name,
                        column_name: None,
                        data_type: Some(engine.to_string()),
                        comment: r
                            .get("comment")
                            .and_then(|v| v.as_str())
                            .filter(|s| !s.is_empty())
                            .map(str::to_string),
                    });
                }
            }
        }

        if hits.len() < 150 {
            let rem = 150 - hits.len();
            let col_sql = format!(
                "SELECT table, name, type, comment FROM system.columns \
                 WHERE database = '{}' AND positionCaseInsensitiveUTF8(name, '{}') > 0 \
                 ORDER BY table, position LIMIT {rem}",
                escape_ch_str(target_db),
                pattern
            );
            if let Ok((_, col_rows)) = self.query_compact(&col_sql, Some(target_db), None, None).await
            {
                for r in col_rows {
                    let tbl = r
                        .get("table")
                        .and_then(|v| v.as_str())
                        .unwrap_or_default()
                        .to_string();
                    let col = r
                        .get("name")
                        .and_then(|v| v.as_str())
                        .unwrap_or_default()
                        .to_string();
                    if seen.insert(format!("c:{tbl}.{col}")) {
                        hits.push(ObjectSearchHit {
                            kind: "column".to_string(),
                            database: target_db.to_string(),
                            table_name: tbl,
                            column_name: Some(col),
                            data_type: r.get("type").and_then(|v| v.as_str()).map(str::to_string),
                            comment: r
                                .get("comment")
                                .and_then(|v| v.as_str())
                                .filter(|s| !s.is_empty())
                                .map(str::to_string),
                        });
                    }
                }
            }
        }
        Ok(hits)
    }

    async fn get_table_ddl(&self, db: &str, table: &str) -> CoreResult<String> {
        let target_db = if db.trim().is_empty() {
            &self.default_db
        } else {
            db.trim()
        };
        let q_db = escape_ch_ident(target_db);
        let q_tbl = escape_ch_ident(table);
        let sql = format!("SHOW CREATE TABLE `{q_db}`.`{q_tbl}`");
        let (_, rows) = self
            .query_compact(&sql, Some(target_db), None, Some(30))
            .await?;
        let ddl = rows
            .first()
            .and_then(|r| r.get("statement").or_else(|| r.values().next()))
            .and_then(|v| v.as_str())
            .ok_or_else(|| CoreError::ExecutionFailed(format!("Table {target_db}.{table} not found")))?;
        Ok(if ddl.trim_end().ends_with(';') {
            ddl.to_string()
        } else {
            format!("{ddl};")
        })
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let started = Instant::now();
        let analysis = analyze_sql(&req.sql, &DbEngineType::ClickHouse);
        let is_read_only = matches!(analysis.overall_kind, SqlAccessKind::ReadOnly);

        if self.read_only && !is_read_only {
            return Err(CoreError::PermissionDenied(
                "Connection is marked read-only; DDL/DML blocked".to_string(),
            ));
        }

        let target_db = req
            .database
            .clone()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| self.default_db.clone());
        let ch_qid = req
            .query_id
            .as_ref()
            .map(|id| format!("pacer_{}", id.replace('\'', "")));
        let _guard = if let (Some(ref pacer_qid), Some(ref qid_val)) = (&req.query_id, &ch_qid) {
            if let Ok(mut g) = self.running_query_ids.lock() {
                g.insert(pacer_qid.clone(), qid_val.clone());
            }
            Some(ChRunningGuard {
                map: &self.running_query_ids,
                key: Some(pacer_qid.clone()),
            })
        } else {
            None
        };

        if !is_read_only {
            let _ = self
                .post_raw(
                    &req.sql,
                    Some(&target_db),
                    false,
                    ch_qid.as_deref(),
                    req.timeout_sec,
                )
                .await?;
            let _ = tx
                .send(QueryChunk {
                    columns: Vec::new(),
                    rows: Vec::new(),
                    batch_index: 0,
                    is_last: true,
                    masked_columns: BTreeMap::new(),
                })
                .await;
            return Ok(QuerySummary {
                success: true,
                database: target_db,
                total_rows: 0,
                affected_rows: None,
                is_dml_or_ddl: true,
                duration_ms: started.elapsed().as_millis() as u64,
                route_node: None,
                route_description: Some("ClickHouse Native HTTP".to_string()),
                masked_columns: BTreeMap::new(),
                error_message: None,
            });
        }

        const MAX_CH_STREAM_LINE_BYTES: usize = 32 * 1024 * 1024;
        let stream_io_timeout = Duration::from_secs(u64::from(
            req.timeout_sec.filter(|&s| s > 0).unwrap_or(60),
        ));
        let mut resp = tokio::time::timeout(
            stream_io_timeout,
            self.build_post_request(
                &req.sql,
                Some(&target_db),
                Some("JSONCompactEachRowWithNames"),
                ch_qid.as_deref(),
                req.timeout_sec,
            )
            .send(),
        )
        .await
        .map_err(|_| CoreError::Transport("ClickHouse 流式请求超时".to_string()))?
        .map_err(|e| CoreError::Transport(format!("ClickHouse 流式请求失败: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let mut err_buf = Vec::new();
            while let Some(chunk) = tokio::time::timeout(Duration::from_secs(15), resp.chunk())
                .await
                .map_err(|_| CoreError::Transport("读取 ClickHouse 错误响应超时".to_string()))?
                .map_err(|e| CoreError::ExecutionFailed(format!("读取 ClickHouse 错误失败: {e}")))?
            {
                let remaining = 64 * 1024usize.saturating_sub(err_buf.len());
                if remaining == 0 {
                    break;
                }
                err_buf.extend_from_slice(&chunk[..chunk.len().min(remaining)]);
            }
            let err_msg = String::from_utf8_lossy(&err_buf).trim().to_string();
            return Err(CoreError::ExecutionFailed(err_msg));
        }

        let max_rows = req.limit.map(|l| l as usize).unwrap_or(usize::MAX);
        let mut columns: Vec<String> = Vec::new();
        let mut batch: Vec<BTreeMap<String, Value>> = Vec::new();
        let mut batch_index: usize = 0;
        let mut total_rows: usize = 0;
        let mut line_buf: Vec<u8> = Vec::new();
        let mut header_parsed = false;
        let mut hit_limit = false;
        let mut receiver_closed = false;

        'stream: while let Some(chunk) = tokio::time::timeout(stream_io_timeout, resp.chunk())
            .await
            .map_err(|_| CoreError::Transport("读取 ClickHouse 流式数据超时".to_string()))?
            .map_err(|e| CoreError::ExecutionFailed(format!("读取 ClickHouse 流失败: {e}")))?
        {
            for &b in chunk.iter() {
                if b != b'\n' {
                    if line_buf.len() >= MAX_CH_STREAM_LINE_BYTES {
                        return Err(CoreError::ExecutionFailed(
                            "ClickHouse 单行响应超过 32MB 安全上限".to_string(),
                        ));
                    }
                    line_buf.push(b);
                    continue;
                }
                let line = std::mem::take(&mut line_buf);
                let trimmed = String::from_utf8_lossy(&line).trim().to_string();
                if trimmed.is_empty() {
                    continue;
                }
                if !header_parsed {
                    columns = serde_json::from_str::<Vec<String>>(&trimmed).map_err(|e| {
                        CoreError::ParseError(format!("解析 ClickHouse 列头失败: {e}"))
                    })?;
                    header_parsed = true;
                    continue;
                }
                if total_rows >= max_rows {
                    hit_limit = true;
                    break 'stream;
                }
                let raw_row = serde_json::from_str::<Vec<Value>>(&trimmed).map_err(|e| {
                    CoreError::ParseError(format!("解析 ClickHouse 行数据失败: {e}"))
                })?;
                let mut map = BTreeMap::new();
                for (idx, col) in columns.iter().enumerate() {
                    let v = raw_row.get(idx).cloned().unwrap_or(Value::Null);
                    map.insert(col.clone(), normalize_ch_value(v));
                }
                batch.push(map);
                total_rows += 1;

                let flush_sz = adaptive_chunk_size(columns.len());
                if batch.len() >= flush_sz {
                    let send_rows = std::mem::take(&mut batch);
                    if tx
                        .send(QueryChunk {
                            columns: if batch_index == 0 {
                                columns.clone()
                            } else {
                                Vec::new()
                            },
                            rows: send_rows,
                            batch_index,
                            is_last: false,
                            masked_columns: BTreeMap::new(),
                        })
                        .await
                        .is_err()
                    {
                        receiver_closed = true;
                        break 'stream;
                    }
                    batch_index += 1;
                }
                if total_rows >= max_rows {
                    hit_limit = true;
                    break 'stream;
                }
            }
        }

        if !hit_limit && !receiver_closed && !line_buf.is_empty() {
            let trimmed = String::from_utf8_lossy(&line_buf).trim().to_string();
            if !trimmed.is_empty() {
                if !header_parsed {
                    columns = serde_json::from_str::<Vec<String>>(&trimmed).map_err(|e| {
                        CoreError::ParseError(format!("解析 ClickHouse 列头失败: {e}"))
                    })?;
                } else if total_rows < max_rows {
                    let raw_row = serde_json::from_str::<Vec<Value>>(&trimmed).map_err(|e| {
                        CoreError::ParseError(format!("解析 ClickHouse 行数据失败: {e}"))
                    })?;
                    let mut map = BTreeMap::new();
                    for (idx, col) in columns.iter().enumerate() {
                        let v = raw_row.get(idx).cloned().unwrap_or(Value::Null);
                        map.insert(col.clone(), normalize_ch_value(v));
                    }
                    batch.push(map);
                    total_rows += 1;
                }
            }
        }

        if !receiver_closed {
            let _ = tx
                .send(QueryChunk {
                    columns: if batch_index == 0 {
                        columns.clone()
                    } else {
                        Vec::new()
                    },
                    rows: batch,
                    batch_index,
                    is_last: true,
                    masked_columns: BTreeMap::new(),
                })
                .await;
        }

        Ok(QuerySummary {
            success: true,
            database: target_db,
            total_rows,
            affected_rows: None,
            is_dml_or_ddl: false,
            duration_ms: started.elapsed().as_millis() as u64,
            route_node: None,
            route_description: Some("ClickHouse Native HTTP Stream".to_string()),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn cancel_running_query(&self, query_id: &str) -> CoreResult<bool> {
        let ch_qid = self
            .running_query_ids
            .lock()
            .ok()
            .and_then(|g| g.get(query_id).cloned());
        let Some(qid) = ch_qid else {
            return Ok(false);
        };
        let kill_sql = format!("KILL QUERY WHERE query_id = '{}' SYNC", escape_ch_str(&qid));
        let res = self.post_raw(&kill_sql, None, false, None, Some(5)).await;
        Ok(res.is_ok())
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        crate::validate_explain_sql(sql, &DbEngineType::ClickHouse, self.read_only)?;
        let started = Instant::now();
        let clean = sql.trim().trim_end_matches(';');
        let stripped = crate::strip_leading_sql_comments(clean, &DbEngineType::ClickHouse);
        let explain_sql = if crate::starts_with_sql_keyword_ci(stripped, "EXPLAIN") {
            clean.to_string()
        } else {
            format!("EXPLAIN {stripped}")
        };
        match self
            .query_compact(&explain_sql, Some(db), None, Some(30))
            .await
        {
            Ok((columns, rows)) => Ok(ExplainResult {
                success: true,
                columns,
                rows,
                duration_ms: started.elapsed().as_millis() as u64,
                error_message: None,
            }),
            Err(err) => Ok(ExplainResult {
                success: false,
                columns: Vec::new(),
                rows: Vec::new(),
                duration_ms: started.elapsed().as_millis() as u64,
                error_message: Some(err.to_string()),
            }),
        }
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    async fn read_http_request(socket: &mut tokio::net::TcpStream) -> (String, String) {
        let mut buf = Vec::new();
        let mut tmp = [0u8; 2048];
        let mut expected_total: Option<usize> = None;
        let mut header_end: Option<usize> = None;

        loop {
            let n = socket.read(&mut tmp).await.unwrap_or(0);
            if n == 0 {
                break;
            }
            buf.extend_from_slice(&tmp[..n]);
            if header_end.is_none() {
                if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                    let h_end = pos + 4;
                    header_end = Some(h_end);
                    let hdr_str = String::from_utf8_lossy(&buf[..pos]);
                    let mut cl = 0usize;
                    for line in hdr_str.lines() {
                        if let Some(v) = line.strip_prefix("Content-Length:").or_else(|| line.strip_prefix("content-length:")) {
                            cl = v.trim().parse::<usize>().unwrap_or(0);
                        }
                    }
                    expected_total = Some(h_end + cl);
                }
            }
            if let Some(total) = expected_total {
                if buf.len() >= total {
                    break;
                }
            }
        }
        let h_end = header_end.unwrap_or(buf.len());
        let head = String::from_utf8_lossy(&buf[..h_end]).to_string();
        let body = String::from_utf8_lossy(&buf[h_end..]).to_string();
        (head, body)
    }

    #[tokio::test]
    async fn test_clickhouse_connect_catalog_streaming_and_read_only() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            loop {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let (head, body) = read_http_request(&mut sock).await;
                    let json_resp = if head.contains("JSONCompactEachRowWithNames") && body.contains("SELECT id, label") {
                        "[\"id\",\"label\"]\n[9007199254740995,\"big\"]\n[1,\"ok\"]\n[2,\"extra\"]\n".to_string()
                    } else if body.contains("SELECT version()") {
                        serde_json::json!({
                            "meta": [{"name": "ver", "type": "String"}],
                            "data": [["24.8.1.1"]]
                        })
                        .to_string()
                    } else if body.contains("system.databases") {
                        serde_json::json!({
                            "meta": [
                                {"name": "name", "type": "String"},
                                {"name": "engine", "type": "String"},
                                {"name": "comment", "type": "String"}
                            ],
                            "data": [["analytics", "Atomic", "Main warehouse"]]
                        })
                        .to_string()
                    } else if body.contains("system.tables") {
                        serde_json::json!({
                            "meta": [
                                {"name": "name", "type": "String"},
                                {"name": "engine", "type": "String"},
                                {"name": "total_rows", "type": "UInt64"},
                                {"name": "size_kb", "type": "Float64"},
                                {"name": "comment", "type": "String"}
                            ],
                            "data": [["events", "MergeTree", "5000", 128.5, "Event stream"]]
                        })
                        .to_string()
                    } else {
                        serde_json::json!({
                            "meta": [{"name": "1", "type": "UInt8"}],
                            "data": [[1]]
                        })
                        .to_string()
                    };
                    let reply = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        json_resp.len(),
                        json_resp
                    );
                    let _ = sock.write_all(reply.as_bytes()).await;
                    let _ = sock.shutdown().await;
                });
            }
        });

        let mut cfg = DirectConfig {
            db_type: DbEngineType::ClickHouse,
            host: Some("127.0.0.1".to_string()),
            port: Some(addr.port()),
            database: Some("analytics".to_string()),
            jdbc_url: format!("jdbc:clickhouse://127.0.0.1:{}/analytics", addr.port()),
            driver_ref: None,
            driver_class: None,
            username: Some("default".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: false,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("session".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: None,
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

        let ch = ClickHouseBackend::connect(&cfg, Some("pass")).await.unwrap();
        let ping = ch.test_connection().await.unwrap();
        assert!(ping.success);
        assert!(ping.server_version.unwrap().contains("24.8.1.1"));

        let dbs = ch.list_databases().await.unwrap();
        assert_eq!(dbs[0].name, "analytics");
        let tbls = ch.list_tables("analytics").await.unwrap();
        assert_eq!(tbls[0].name, "events");
        assert_eq!(tbls[0].estimated_rows, Some(5000));

        let (tx, mut rx) = mpsc::channel(4);
        let sum = ch
            .execute_query(
                QueryReq {
                    database: Some("analytics".to_string()),
                    sql: "SELECT id, label FROM events".to_string(),
                    limit: Some(2),
                    query_id: Some("ch-q1".to_string()),
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();
        assert_eq!(sum.total_rows, 2);
        let chunk = rx.recv().await.unwrap();
        assert_eq!(chunk.rows[0]["id"], serde_json::json!("9007199254740995"));

        cfg.read_only = true;
        let ro = ClickHouseBackend::connect(&cfg, Some("pass")).await.unwrap();
        let (tx_ro, _) = mpsc::channel(2);
        let err = ro
            .execute_query(
                QueryReq {
                    database: Some("analytics".to_string()),
                    sql: "DROP TABLE events".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ro,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, CoreError::PermissionDenied(_)));

        server.abort();
    }

    #[test]
    fn test_clickhouse_tls_verification_defaults_strict() {
        assert!(!should_skip_ch_tls_verify(None));
        assert!(!should_skip_ch_tls_verify(Some("preferred")));
        assert!(!should_skip_ch_tls_verify(Some("required")));
        assert!(!should_skip_ch_tls_verify(Some("verify_ca")));
        assert!(!should_skip_ch_tls_verify(Some("verify_identity")));
        assert!(should_skip_ch_tls_verify(Some("insecure")));
        assert!(should_skip_ch_tls_verify(Some("disable")));

        assert!(!should_skip_ch_tls_hostname(Some("preferred")));
        assert!(!should_skip_ch_tls_hostname(Some("required")));
        assert!(should_skip_ch_tls_hostname(Some("verify_ca")));
        assert!(!should_skip_ch_tls_hostname(Some("verify_identity")));
    }

    #[test]
    fn test_rh5_clickhouse_ssh_https_preserves_original_hostname_via_resolve() {
        // SSH + HTTPS to a domain name preserves `https://{host}:{local_port}/` + `resolve` to 127.0.0.1
        // so SNI and hostname verification check the real DB host instead of 127.0.0.1.
        let t = resolve_clickhouse_transport("ch.prod.internal", 8443, true, Some(54321), None);
        assert_eq!(t.base_url, "https://ch.prod.internal:54321/");
        assert_eq!(
            t.resolve_override,
            Some((
                "ch.prod.internal".to_string(),
                SocketAddr::from(([127, 0, 0, 1], 54321))
            ))
        );
        assert!(t.bypass_proxy);
        assert!(!t.skip_cert_verify);
        assert!(!t.skip_hostname_verify);

        // SSH + HTTPS to an IP literal dials 127.0.0.1:<local_port> directly and defaults to CA-chain validation.
        let t_ip = resolve_clickhouse_transport("10.0.0.9", 8443, true, Some(54322), None);
        assert_eq!(t_ip.base_url, "https://127.0.0.1:54322/");
        assert!(t_ip.resolve_override.is_none());
        assert!(t_ip.bypass_proxy);
        assert!(!t_ip.skip_cert_verify);
        assert!(t_ip.skip_hostname_verify);

        // Explicit verify_identity on IP literal still enforces hostname verification.
        let t_ip_strict = resolve_clickhouse_transport(
            "10.0.0.9",
            8443,
            true,
            Some(54322),
            Some("verify_identity"),
        );
        assert!(!t_ip_strict.skip_hostname_verify);
    }

    #[test]
    fn test_r7_clickhouse_escapes_backslash_before_quotes_and_backticks() {
        // Backslash must be escaped first so `\` cannot escape the closing backtick or quote.
        assert_eq!(escape_ch_ident(r"tbl\`; DROP TABLE x"), r"tbl\\\`; DROP TABLE x");
        assert_eq!(escape_ch_ident(r"evil\"), r"evil\\");
        assert_eq!(escape_ch_str(r"val\'; DROP TABLE x"), r"val\\\'; DROP TABLE x");
    }

    #[tokio::test]
    async fn test_r1_clickhouse_readonly_sends_readonly_query_param() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let captured = std::sync::Arc::new(StdMutex::new(Vec::<String>::new()));
        let captured_srv = std::sync::Arc::clone(&captured);

        let server = tokio::spawn(async move {
            loop {
                let Ok((mut sock, _)) = listener.accept().await else {
                    break;
                };
                let cap = std::sync::Arc::clone(&captured_srv);
                tokio::spawn(async move {
                    let (head, _) = read_http_request(&mut sock).await;
                    if let Ok(mut g) = cap.lock() {
                        g.push(head);
                    }
                    let json_resp = r#"{"meta":[{"name":"1","type":"UInt8"}],"data":[[1]]}"#;
                    let reply = format!(
                        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        json_resp.len(),
                        json_resp
                    );
                    let _ = sock.write_all(reply.as_bytes()).await;
                    let _ = sock.shutdown().await;
                });
            }
        });

        let cfg = DirectConfig {
            db_type: DbEngineType::ClickHouse,
            host: Some("127.0.0.1".to_string()),
            port: Some(addr.port()),
            database: Some("default".to_string()),
            jdbc_url: format!("jdbc:clickhouse://127.0.0.1:{}/default", addr.port()),
            driver_ref: None,
            driver_class: None,
            username: Some("default".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: true,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("noAuth".to_string()),
            password_save_mode: Some("session".to_string()),
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: None,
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
        let _ro = ClickHouseBackend::connect(&cfg, None).await.unwrap();
        let headers = captured.lock().unwrap();
        assert!(!headers.is_empty());
        assert!(headers[0].contains("readonly=1"), "expected readonly=1 in request head: {}", headers[0]);
        server.abort();
    }
}
