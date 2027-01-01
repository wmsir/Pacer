use std::collections::{BTreeMap, BTreeSet};
use std::net::{IpAddr, SocketAddr};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use reqwest::{Client, Method};
use serde::{Deserialize, Serialize};
use serde_json::{Map as JsonMap, Value as JsonValue};
use tokio::sync::mpsc;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DirectConfig,
    ExplainResult, IndexMeta, ObjectSearchHit, PingMetrics, QueryChunk, QueryReq, QuerySummary,
    TableMeta,
};

use crate::sqlite::stream_chunks;
use crate::ssh_tunnel::{open_ssh_tunnel, SshTunnelHandle};

const IO_TIMEOUT: Duration = Duration::from_secs(20);
const MAX_BODY_BYTES: usize = 32 * 1024 * 1024;

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum EsAuthMode {
    None,
    Basic { username: String, password: String },
    Bearer(String),
    ApiKey(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct EsEndpointResponse {
    pub status: u16,
    pub duration_ms: u64,
    pub body_text: String,
}

/// Native Elasticsearch / OpenSearch REST driver powered by `reqwest`.
pub struct ElasticsearchBackend {
    client: Client,
    base_url: String,
    default_index: String,
    auth: EsAuthMode,
    read_only: bool,
    _ssh_tunnel: Option<SshTunnelHandle>,
}

/// Resolves authentication mode (Basic / Bearer / ApiKey) from `DirectConfig` & password.
pub fn resolve_es_auth(config: &DirectConfig, password: Option<&str>) -> EsAuthMode {
    let explicit_mode = config
        .driver_properties
        .get("esAuthType")
        .or_else(|| config.driver_properties.get("auth_type"))
        .map(|s| s.trim().to_ascii_lowercase())
        .or_else(|| {
            config
                .auth_type
                .as_deref()
                .map(|s| s.trim().to_ascii_lowercase())
        });

    let pwd = password.map(str::trim).filter(|s| !s.is_empty());
    let prop_api_key = config
        .driver_properties
        .get("apiKey")
        .or_else(|| config.driver_properties.get("api_key"))
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());
    let prop_bearer = config
        .driver_properties
        .get("bearerToken")
        .or_else(|| config.driver_properties.get("token"))
        .map(|s| s.trim())
        .filter(|s| !s.is_empty());

    if let Some(key) = prop_api_key {
        return EsAuthMode::ApiKey(key.to_string());
    }
    if let Some(tok) = prop_bearer {
        return EsAuthMode::Bearer(tok.to_string());
    }

    match explicit_mode.as_deref() {
        Some("apikey" | "api_key" | "api-key") => {
            if let Some(k) = pwd {
                return EsAuthMode::ApiKey(k.to_string());
            }
        }
        Some("bearer" | "token") => {
            if let Some(t) = pwd {
                return EsAuthMode::Bearer(t.to_string());
            }
        }
        Some("noauth" | "none") => return EsAuthMode::None,
        _ => {}
    }

    if let Some(p) = pwd {
        if let Some(rest) = p.strip_prefix("ApiKey ").or_else(|| p.strip_prefix("apikey ")) {
            return EsAuthMode::ApiKey(rest.trim().to_string());
        }
        if let Some(rest) = p.strip_prefix("Bearer ").or_else(|| p.strip_prefix("bearer ")) {
            return EsAuthMode::Bearer(rest.trim().to_string());
        }
    }

    if let Some(user) = config
        .username
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        return EsAuthMode::Basic {
            username: user.to_string(),
            password: pwd.unwrap_or_default().to_string(),
        };
    }

    EsAuthMode::None
}

/// Validates and normalizes an Elasticsearch REST path to prevent SSRF / header injection.
pub fn sanitize_es_path(raw: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok("/".to_string());
    }
    if trimmed.contains("://")
        || trimmed.starts_with("//")
        || trimmed.contains('\r')
        || trimmed.contains('\n')
        || trimmed.contains('\0')
    {
        return Err(CoreError::InvalidConfig(
            "Elasticsearch 请求路径非法：仅允许站内相对路径（如 /_cat/indices 或 /my_idx/_search）"
                .to_string(),
        ));
    }
    if trimmed.starts_with('/') {
        Ok(trimmed.to_string())
    } else {
        Ok(format!("/{trimmed}"))
    }
}

/// Determines whether an Elasticsearch REST method + path pair performs a mutation.
pub fn is_mutating_es_request(method: &str, path: &str) -> bool {
    let m = method.trim().to_ascii_uppercase();
    if matches!(m.as_str(), "GET" | "HEAD") {
        return false;
    }
    if m == "POST" {
        let base_path = path.split('?').next().unwrap_or(path).to_ascii_lowercase();
        let safe_post_suffixes = [
            "/_search",
            "/_msearch",
            "/_count",
            "/_sql",
            "/_sql/translate",
            "/_query",
            "/_plugins/_sql",
            "/_opendistro/_sql",
            "/_analyze",
            "/_explain",
            "/_validate/query",
        ];
        if safe_post_suffixes.iter().any(|s| base_path.ends_with(s)) {
            return false;
        }
    }
    true
}

impl ElasticsearchBackend {
    pub async fn connect(config: &DirectConfig, password: Option<&str>) -> CoreResult<Self> {
        let host = config
            .host
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("127.0.0.1");
        let port = config.port.unwrap_or(9200);
        let url_low = config.jdbc_url.to_ascii_lowercase();
        let use_ssl = config.ssl.as_ref().is_some_and(|s| s.enabled)
            || url_low.starts_with("https://")
            || url_low.starts_with("jdbc:es:https://")
            || url_low.contains("ssl=true");

        let ssh_tunnel = match config.ssh.as_ref().filter(|s| s.enabled) {
            Some(ssh_cfg) => Some(open_ssh_tunnel(ssh_cfg, host, port).await?),
            None => None,
        };
        let scheme = if use_ssl { "https" } else { "http" };
        let is_ip = host
            .trim_matches(|c| c == '[' || c == ']')
            .parse::<IpAddr>()
            .is_ok();

        let (base_url, resolve_override, bypass_proxy) = if let Some(ref tunnel) = ssh_tunnel {
            let lp = tunnel.local_port();
            if use_ssl && !is_ip {
                (
                    format!("https://{host}:{lp}"),
                    Some((host.to_string(), SocketAddr::from(([127, 0, 0, 1], lp)))),
                    true,
                )
            } else {
                (format!("{scheme}://127.0.0.1:{lp}"), None, true)
            }
        } else {
            let formatted_host = if host.contains(':') && !host.starts_with('[') {
                format!("[{host}]")
            } else {
                host.to_string()
            };
            let local = host.eq_ignore_ascii_case("localhost")
                || host == "127.0.0.1"
                || host == "::1"
                || host == "[::1]";
            (format!("{scheme}://{formatted_host}:{port}"), None, local)
        };

        let mut builder = Client::builder()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(8));
        if let Some((ref domain, addr)) = resolve_override {
            builder = builder.resolve(domain, addr);
        }
        if bypass_proxy {
            builder = builder.no_proxy();
        }
        if use_ssl {
            if let Some(ca_path) = config
                .ssl
                .as_ref()
                .and_then(|s| s.ca_cert.as_deref())
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let pem = std::fs::read(ca_path).map_err(|e| {
                    CoreError::InvalidConfig(format!("读取 Elasticsearch CA 证书失败: {e}"))
                })?;
                let cert = reqwest::Certificate::from_pem(&pem).map_err(|e| {
                    CoreError::InvalidConfig(format!("解析 Elasticsearch CA 证书失败: {e}"))
                })?;
                builder = builder.add_root_certificate(cert);
            }
            let ssl_mode = config
                .ssl
                .as_ref()
                .and_then(|s| s.mode.as_deref())
                .map(|m| m.trim().to_ascii_lowercase());
            if matches!(
                ssl_mode.as_deref(),
                Some("insecure" | "skip-verify" | "skip_verify" | "no-verify" | "disable")
            ) {
                builder = builder.danger_accept_invalid_certs(true);
            }
        }

        let client = builder.build().map_err(|e| {
            CoreError::Transport(format!("Elasticsearch HTTP 客户端初始化失败: {e}"))
        })?;

        let default_index = config
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("_all")
            .to_string();

        let backend = Self {
            client,
            base_url,
            default_index,
            auth: resolve_es_auth(config, password),
            read_only: config.read_only,
            _ssh_tunnel: ssh_tunnel,
        };
        // Quick connectivity verification
        let resp = backend.es_query_endpoint("GET", "/", None).await?;
        if resp.status >= 400 {
            return Err(CoreError::Transport(format!(
                "Elasticsearch 连接返回 HTTP {}: {}",
                resp.status,
                resp.body_text.chars().take(300).collect::<String>()
            )));
        }
        Ok(backend)
    }

    pub async fn es_query_endpoint(
        &self,
        method: &str,
        path: &str,
        body_json: Option<&str>,
    ) -> CoreResult<EsEndpointResponse> {
        let started = Instant::now();
        let clean_path = sanitize_es_path(path)?;
        if self.read_only && is_mutating_es_request(method, &clean_path) {
            return Err(CoreError::PermissionDenied(format!(
                "只读连接禁止执行写操作: {} {}",
                method.to_ascii_uppercase(),
                clean_path
            )));
        }
        let parsed_method = Method::from_bytes(method.trim().to_ascii_uppercase().as_bytes())
            .map_err(|_| CoreError::InvalidConfig(format!("无效 HTTP 方法: {method}")))?;
        let url = format!("{}{clean_path}", self.base_url);
        let mut req = self
            .client
            .request(parsed_method, &url)
            .header("Accept", "application/json");
        match &self.auth {
            EsAuthMode::None => {}
            EsAuthMode::Basic { username, password } => {
                req = req.basic_auth(username, Some(password));
            }
            EsAuthMode::Bearer(token) => {
                req = req.header("Authorization", format!("Bearer {token}"));
            }
            EsAuthMode::ApiKey(key) => {
                req = req.header("Authorization", format!("ApiKey {key}"));
            }
        }
        if let Some(body) = body_json.map(str::trim).filter(|s| !s.is_empty()) {
            req = req
                .header("Content-Type", "application/json")
                .body(body.to_string());
        }

        let mut resp = tokio::time::timeout(IO_TIMEOUT, req.send())
            .await
            .map_err(|_| CoreError::Transport("Elasticsearch 请求超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("Elasticsearch 请求失败: {e}")))?;

        let status = resp.status().as_u16();
        let mut raw = Vec::new();
        while let Some(chunk) = tokio::time::timeout(IO_TIMEOUT, resp.chunk())
            .await
            .map_err(|_| CoreError::Transport("读取 Elasticsearch 响应超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("读取 Elasticsearch 响应失败: {e}")))?
        {
            if raw.len().saturating_add(chunk.len()) > MAX_BODY_BYTES {
                return Err(CoreError::ExecutionFailed(
                    "Elasticsearch 响应体超过 32MB 安全上限".to_string(),
                ));
            }
            raw.extend_from_slice(&chunk);
        }
        let body_text = String::from_utf8_lossy(&raw).into_owned();
        Ok(EsEndpointResponse {
            status,
            duration_ms: started.elapsed().as_millis() as u64,
            body_text,
        })
    }

    /// Fetches all recursive dot-separated field paths (including `.fields.<sub_field>`) from `_mapping`.
    pub async fn fetch_mapping_field_paths(&self, index: &str) -> CoreResult<Vec<String>> {
        let idx = index.trim();
        let path = if idx.is_empty() || idx == "_all" {
            "/_mapping".to_string()
        } else {
            format!("/{idx}/_mapping")
        };
        let resp = self.es_query_endpoint("GET", &path, None).await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取 Elasticsearch Mapping 失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).map_err(|e| {
            CoreError::ParseError(format!("解析 Elasticsearch Mapping JSON 失败: {e}"))
        })?;
        Ok(extract_es_mapping_field_paths(&parsed))
    }

    /// Executes Query DSL, ES SQL (`/_sql`), OpenSearch SQL (`/_plugins/_sql`), or ES|QL (`/_query`)
    /// and flattens hits or nested `aggregations` into 2D tabular `(columns, rows, raw_json)`.
    pub async fn execute_sql_or_dsl(
        &self,
        index: &str,
        sql_or_dsl: &str,
    ) -> CoreResult<(Vec<String>, Vec<BTreeMap<String, JsonValue>>, String)> {
        let target_index = if index.trim().is_empty() {
            self.default_index.as_str()
        } else {
            index.trim()
        };
        let trimmed = sql_or_dsl.trim();
        let is_esql = trimmed.len() >= 4
            && (trimmed[..4].eq_ignore_ascii_case("FROM")
                || trimmed.to_ascii_uppercase().starts_with("ROW ")
                || trimmed.to_ascii_uppercase().starts_with("SHOW "));
        let (method, path, body) = if is_esql {
            (
                "POST".to_string(),
                "/_query?format=json".to_string(),
                Some(serde_json::json!({ "query": trimmed }).to_string()),
            )
        } else {
            parse_es_query_input(trimmed, target_index)
        };
        let mut resp = self
            .es_query_endpoint(&method, &path, body.as_deref())
            .await?;
        if path.starts_with("/_sql") && matches!(resp.status, 404 | 405) {
            if let Ok(os_resp) = self
                .es_query_endpoint("POST", "/_plugins/_sql", body.as_deref())
                .await
            {
                if os_resp.status < 400 {
                    resp = os_resp;
                }
            }
        }
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "Elasticsearch HTTP {}: {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text)
            .unwrap_or_else(|_| JsonValue::String(resp.body_text.clone()));
        let (cols, rows) = es_json_to_table(&parsed);
        let raw_preview = serde_json::to_string_pretty(&parsed).unwrap_or(resp.body_text);
        Ok((cols, rows, raw_preview))
    }

    /// Fetches and parses `_cat/shards?format=json` for the whole cluster or an index pattern.
    pub async fn fetch_cat_shards(
        &self,
        index_pattern: Option<&str>,
    ) -> CoreResult<Vec<BTreeMap<String, JsonValue>>> {
        let path = match index_pattern.map(str::trim).filter(|s| !s.is_empty() && *s != "_all") {
            Some(pat) => format!("/_cat/shards/{pat}?format=json"),
            None => "/_cat/shards?format=json".to_string(),
        };
        let resp = self.es_query_endpoint("GET", &path, None).await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取 Elasticsearch 分片状态失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).unwrap_or(JsonValue::Null);
        Ok(parse_es_cat_shards(&parsed))
    }

    /// Fetches and parses `_ilm/explain` lifecycle phase & policy status across indices.
    pub async fn fetch_ilm_explain(
        &self,
        index_pattern: Option<&str>,
    ) -> CoreResult<Vec<BTreeMap<String, JsonValue>>> {
        let path = match index_pattern.map(str::trim).filter(|s| !s.is_empty() && *s != "_all") {
            Some(pat) => format!("/{pat}/_ilm/explain"),
            None => "/_all/_ilm/explain".to_string(),
        };
        let resp = self.es_query_endpoint("GET", &path, None).await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取 Elasticsearch ILM 策略失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).unwrap_or(JsonValue::Null);
        Ok(parse_es_ilm_explain(&parsed))
    }
}

fn collect_mapping_field_paths_rec(
    prefix: &str,
    props: &JsonMap<String, JsonValue>,
    out: &mut BTreeSet<String>,
    depth: usize,
) {
    if depth > 24 {
        return;
    }
    for (field, def) in props {
        let full_name = if prefix.is_empty() {
            field.clone()
        } else {
            format!("{prefix}.{field}")
        };
        if let Some(obj) = def.as_object() {
            if obj.get("type").and_then(JsonValue::as_str).is_some() {
                out.insert(full_name.clone());
            }
            if let Some(sub_fields) = obj.get("fields").and_then(JsonValue::as_object) {
                for (sub_name, sub_def) in sub_fields {
                    let sub_path = format!("{full_name}.{sub_name}");
                    if sub_def
                        .as_object()
                        .and_then(|o| o.get("type"))
                        .and_then(JsonValue::as_str)
                        .is_some()
                    {
                        out.insert(sub_path);
                    }
                }
            }
            if let Some(nested) = obj.get("properties").and_then(JsonValue::as_object) {
                collect_mapping_field_paths_rec(&full_name, nested, out, depth + 1);
            }
        }
    }
}

/// Recursively extracts all dot-separated field paths (including multi-field `.keyword` etc.)
/// from an Elasticsearch `_mapping` response or raw `properties` map for Query DSL autocompletion.
pub fn extract_es_mapping_field_paths(mapping_root: &JsonValue) -> Vec<String> {
    let mut fields = BTreeSet::new();
    let Some(root_obj) = mapping_root.as_object() else {
        return Vec::new();
    };
    if let Some(props) = root_obj.get("properties").and_then(JsonValue::as_object) {
        collect_mapping_field_paths_rec("", props, &mut fields, 0);
        return fields.into_iter().collect();
    }
    if let Some(props) = root_obj
        .get("mappings")
        .and_then(|m| m.get("properties"))
        .and_then(JsonValue::as_object)
    {
        collect_mapping_field_paths_rec("", props, &mut fields, 0);
        return fields.into_iter().collect();
    }
    for idx_val in root_obj.values() {
        if let Some(props) = idx_val
            .get("mappings")
            .and_then(|m| m.get("properties"))
            .and_then(JsonValue::as_object)
        {
            collect_mapping_field_paths_rec("", props, &mut fields, 0);
        }
    }
    fields.into_iter().collect()
}

fn flatten_es_agg_node(
    aggs_obj: &JsonMap<String, JsonValue>,
    prefix_row: &BTreeMap<String, JsonValue>,
    out_rows: &mut Vec<BTreeMap<String, JsonValue>>,
    depth: usize,
) {
    if depth > 16 || out_rows.len() >= 10_000 {
        return;
    }

    // Collect sibling scalar metric aggregations first so they attach to bucket rows at this level.
    let mut base_row = prefix_row.clone();
    let mut bucket_aggs: Vec<(&str, &JsonMap<String, JsonValue>)> = Vec::new();

    for (agg_name, agg_val) in aggs_obj {
        let Some(agg_map) = agg_val.as_object() else {
            continue;
        };
        if agg_map.contains_key("buckets") {
            bucket_aggs.push((agg_name.as_str(), agg_map));
            continue;
        }
        // Single-value metric aggregation (`avg`, `sum`, `min`, `max`, `cardinality`, `value_count`)
        if let Some(v) = agg_map.get("value_as_string").or_else(|| agg_map.get("value")) {
            base_row.insert(agg_name.clone(), v.clone());
            continue;
        }
        // `percentiles` / `percentile_ranks`
        if let Some(vals_obj) = agg_map.get("values").and_then(JsonValue::as_object) {
            for (pct, pv) in vals_obj {
                base_row.insert(format!("{agg_name}.p{pct}"), pv.clone());
            }
            continue;
        }
        // `stats` / `extended_stats`
        if agg_map.contains_key("count") && agg_map.contains_key("min") && agg_map.contains_key("max") {
            for stat_k in ["count", "min", "max", "avg", "sum", "std_deviation"] {
                if let Some(sv) = agg_map.get(stat_k) {
                    base_row.insert(format!("{agg_name}.{stat_k}"), sv.clone());
                }
            }
            continue;
        }
        // `top_hits`
        if let Some(hits_total) = agg_map
            .get("hits")
            .and_then(|h| h.get("total"))
            .and_then(|t| t.get("value").or(Some(t)))
        {
            base_row.insert(format!("{agg_name}.hits_total"), hits_total.clone());
            continue;
        }
        // Wrapper single-bucket aggregations (`filter`, `global`, `nested`, `reverse_nested`)
        if let Some(doc_cnt) = agg_map.get("doc_count") {
            let mut sub_row = base_row.clone();
            sub_row.insert(format!("{agg_name}.doc_count"), doc_cnt.clone());
            let sub_aggs: JsonMap<String, JsonValue> = agg_map
                .iter()
                .filter(|(k, v)| k.as_str() != "doc_count" && v.is_object())
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect();
            if sub_aggs.is_empty() {
                out_rows.push(sub_row);
            } else {
                flatten_es_agg_node(&sub_aggs, &sub_row, out_rows, depth + 1);
            }
        }
    }

    if bucket_aggs.is_empty() {
        if !base_row.is_empty() && base_row.len() > prefix_row.len() {
            out_rows.push(base_row);
        } else if !prefix_row.is_empty() && out_rows.is_empty() {
            out_rows.push(prefix_row.clone());
        }
        return;
    }

    for (agg_name, agg_map) in bucket_aggs {
        let Some(buckets_val) = agg_map.get("buckets") else {
            continue;
        };
        let normalized_buckets: Vec<(JsonValue, &JsonMap<String, JsonValue>)> = match buckets_val {
            JsonValue::Array(arr) => arr
                .iter()
                .filter_map(|item| {
                    let obj = item.as_object()?;
                    let key_val = obj
                        .get("key_as_string")
                        .or_else(|| obj.get("key"))
                        .cloned()
                        .unwrap_or(JsonValue::Null);
                    Some((key_val, obj))
                })
                .collect(),
            JsonValue::Object(obj_map) => obj_map
                .iter()
                .filter_map(|(k, v)| Some((JsonValue::String(k.clone()), v.as_object()?)))
                .collect(),
            _ => Vec::new(),
        };

        for (bucket_key, bucket_obj) in normalized_buckets {
            if out_rows.len() >= 10_000 {
                break;
            }
            let mut row = base_row.clone();
            row.insert(agg_name.to_string(), bucket_key);
            if let Some(dc) = bucket_obj.get("doc_count") {
                row.insert(format!("{agg_name}.doc_count"), dc.clone());
            }

            let mut sub_aggs = JsonMap::new();
            for (k, v) in bucket_obj {
                if matches!(
                    k.as_str(),
                    "key" | "key_as_string" | "doc_count" | "from" | "from_as_string" | "to" | "to_as_string"
                ) {
                    continue;
                }
                if v.is_object() {
                    sub_aggs.insert(k.clone(), v.clone());
                }
            }
            if sub_aggs.is_empty() {
                out_rows.push(row);
            } else {
                let before = out_rows.len();
                flatten_es_agg_node(&sub_aggs, &row, out_rows, depth + 1);
                if out_rows.len() == before {
                    out_rows.push(row);
                }
            }
        }
    }
}

/// Recursively flattens nested Elasticsearch `aggregations` / `aggs` bucket & metric responses
/// into 2D tabular `(columns, rows)`.
pub fn flatten_es_aggregations(
    val: &JsonValue,
) -> (Vec<String>, Vec<BTreeMap<String, JsonValue>>) {
    let Some(aggs_obj) = val
        .get("aggregations")
        .or_else(|| val.get("aggs"))
        .and_then(JsonValue::as_object)
    else {
        return (Vec::new(), Vec::new());
    };
    let mut rows = Vec::new();
    flatten_es_agg_node(aggs_obj, &BTreeMap::new(), &mut rows, 0);
    let mut cols = Vec::new();
    let mut seen = BTreeSet::new();
    for r in &rows {
        for k in r.keys() {
            if seen.insert(k.clone()) {
                cols.push(k.clone());
            }
        }
    }
    (cols, rows)
}

/// Parses Elasticsearch `_cat/shards?format=json` JSON array into normalized shard metadata rows.
pub fn parse_es_cat_shards(val: &JsonValue) -> Vec<BTreeMap<String, JsonValue>> {
    let Some(arr) = val.as_array() else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(arr.len());
    for item in arr {
        let Some(obj) = item.as_object() else {
            continue;
        };
        let mut row = BTreeMap::new();
        for (src_k, dst_k) in [
            ("index", "index"),
            ("shard", "shard"),
            ("prirep", "prirep"),
            ("state", "state"),
            ("docs", "docs"),
            ("store", "store"),
            ("ip", "ip"),
            ("node", "node"),
            ("unassigned.reason", "unassignedReason"),
        ] {
            if let Some(v) = obj.get(src_k) {
                row.insert(dst_k.to_string(), v.clone());
            }
        }
        if !row.is_empty() {
            out.push(row);
        }
    }
    out
}

/// Parses Elasticsearch `_ilm/explain` JSON response into normalized per-index ILM status rows.
pub fn parse_es_ilm_explain(val: &JsonValue) -> Vec<BTreeMap<String, JsonValue>> {
    let Some(indices) = val.get("indices").and_then(JsonValue::as_object) else {
        return Vec::new();
    };
    let mut out = Vec::with_capacity(indices.len());
    for (idx_name, info) in indices {
        let Some(obj) = info.as_object() else {
            continue;
        };
        let mut row = BTreeMap::new();
        row.insert("index".to_string(), JsonValue::String(idx_name.clone()));
        for (src_k, dst_k) in [
            ("managed", "managed"),
            ("policy", "policy"),
            ("phase", "phase"),
            ("action", "action"),
            ("step", "step"),
            ("age", "age"),
            ("failed_step", "failedStep"),
            ("is_auto_retryable_error", "autoRetryable"),
        ] {
            if let Some(v) = obj.get(src_k) {
                row.insert(dst_k.to_string(), v.clone());
            }
        }
        if let Some(step_info) = obj.get("step_info") {
            if !step_info.is_null() {
                row.insert(
                    "stepInfo".to_string(),
                    JsonValue::String(step_info.to_string()),
                );
            }
        }
        out.push(row);
    }
    out
}

/// Flattens Elasticsearch `_mapping` `properties` tree into dot-separated `ColumnMeta` entries.
pub fn flatten_es_mapping_properties(
    prefix: &str,
    props: &JsonMap<String, JsonValue>,
    out: &mut Vec<ColumnMeta>,
) {
    for (field, def) in props {
        let full_name = if prefix.is_empty() {
            field.clone()
        } else {
            format!("{prefix}.{field}")
        };
        if let Some(obj) = def.as_object() {
            if let Some(ty) = obj.get("type").and_then(JsonValue::as_str) {
                out.push(ColumnMeta {
                    name: full_name.clone(),
                    data_type: ty.to_string(),
                    nullable: true,
                    is_primary_key: false,
                    default_value: None,
                    comment: obj
                        .get("format")
                        .and_then(JsonValue::as_str)
                        .map(|f| format!("format: {f}")),
                    masking_rule: None,
                });
            }
            if let Some(nested) = obj.get("properties").and_then(JsonValue::as_object) {
                flatten_es_mapping_properties(&full_name, nested, out);
            }
        }
    }
}

/// Converts Elasticsearch `_search` or `_sql` JSON payloads into tabular `(columns, rows)`.
pub fn es_json_to_table(val: &JsonValue) -> (Vec<String>, Vec<BTreeMap<String, JsonValue>>) {
    // 1. `_sql` / `_plugins/_sql` tabular format: `{ "columns": [{"name": ...}], "rows": [[...]] }`
    if let (Some(cols_arr), Some(rows_arr)) = (
        val.get("columns").and_then(JsonValue::as_array),
        val.get("rows").and_then(JsonValue::as_array),
    ) {
        let columns: Vec<String> = cols_arr
            .iter()
            .enumerate()
            .map(|(i, c)| {
                c.get("name")
                    .and_then(JsonValue::as_str)
                    .map(ToString::to_string)
                    .unwrap_or_else(|| format!("col_{i}"))
            })
            .collect();
        let mut rows = Vec::with_capacity(rows_arr.len());
        for raw in rows_arr {
            if let Some(vals) = raw.as_array() {
                let mut map = BTreeMap::new();
                for (i, col) in columns.iter().enumerate() {
                    map.insert(col.clone(), vals.get(i).cloned().unwrap_or(JsonValue::Null));
                }
                rows.push(map);
            }
        }
        return (columns, rows);
    }

    // 2. `_search` response with `hits` (and/or `aggregations`)
    if let Some(hits) = val
        .get("hits")
        .and_then(|h| h.get("hits"))
        .and_then(JsonValue::as_array)
    {
        if hits.is_empty() && (val.get("aggregations").is_some() || val.get("aggs").is_some()) {
            let (acols, arows) = flatten_es_aggregations(val);
            if !arows.is_empty() {
                return (acols, arows);
            }
        }
        let mut source_keys = BTreeSet::new();
        for hit in hits {
            if let Some(src) = hit.get("_source").and_then(JsonValue::as_object) {
                for k in src.keys() {
                    source_keys.insert(k.clone());
                }
            }
        }
        let mut columns = vec!["_id".to_string(), "_index".to_string(), "_score".to_string()];
        columns.extend(source_keys.iter().cloned());

        let mut rows = Vec::with_capacity(hits.len());
        for hit in hits {
            let mut map = BTreeMap::new();
            map.insert(
                "_id".to_string(),
                hit.get("_id").cloned().unwrap_or(JsonValue::Null),
            );
            map.insert(
                "_index".to_string(),
                hit.get("_index").cloned().unwrap_or(JsonValue::Null),
            );
            map.insert(
                "_score".to_string(),
                hit.get("_score").cloned().unwrap_or(JsonValue::Null),
            );
            if let Some(src) = hit.get("_source").and_then(JsonValue::as_object) {
                for k in &source_keys {
                    let v = src.get(k).cloned().unwrap_or(JsonValue::Null);
                    let cell = match v {
                        JsonValue::Object(_) | JsonValue::Array(_) => {
                            JsonValue::String(v.to_string())
                        }
                        scalar => scalar,
                    };
                    map.insert(k.clone(), cell);
                }
            }
            rows.push(map);
        }
        return (columns, rows);
    }

    // 2b. Standalone `aggregations` response without `hits`
    if val.get("aggregations").is_some() || val.get("aggs").is_some() {
        let (acols, arows) = flatten_es_aggregations(val);
        if !arows.is_empty() {
            return (acols, arows);
        }
    }

    // 3. Array of objects (e.g. `_cat/indices?format=json`)
    if let Some(arr) = val.as_array() {
        let mut keys = BTreeSet::new();
        for item in arr {
            if let Some(obj) = item.as_object() {
                for k in obj.keys() {
                    keys.insert(k.clone());
                }
            }
        }
        if !keys.is_empty() {
            let columns: Vec<String> = keys.into_iter().collect();
            let mut rows = Vec::with_capacity(arr.len());
            for item in arr {
                let mut map = BTreeMap::new();
                if let Some(obj) = item.as_object() {
                    for col in &columns {
                        map.insert(col.clone(), obj.get(col).cloned().unwrap_or(JsonValue::Null));
                    }
                }
                rows.push(map);
            }
            return (columns, rows);
        }
    }

    // 4. Fallback: single JSON response document
    let mut row = BTreeMap::new();
    row.insert(
        "response".to_string(),
        JsonValue::String(serde_json::to_string_pretty(val).unwrap_or_else(|_| val.to_string())),
    );
    (vec!["response".to_string()], vec![row])
}

/// Parses REST console syntax (`GET /path\n{body}`), pure JSON DSL, or SQL query.
pub fn parse_es_query_input(raw: &str, default_index: &str) -> (String, String, Option<String>) {
    let trimmed = raw.trim();
    let mut lines = trimmed.lines();
    if let Some(first_line) = lines.next() {
        let parts: Vec<&str> = first_line.split_whitespace().collect();
        if parts.len() >= 2
            && matches!(
                parts[0].to_ascii_uppercase().as_str(),
                "GET" | "POST" | "PUT" | "DELETE" | "HEAD"
            )
        {
            let body: String = lines.collect::<Vec<_>>().join("\n");
            let body_opt = if body.trim().is_empty() {
                None
            } else {
                Some(body)
            };
            return (
                parts[0].to_ascii_uppercase(),
                parts[1].to_string(),
                body_opt,
            );
        }
    }
    if trimmed.starts_with('{') {
        let idx = if default_index.trim().is_empty() {
            "_all"
        } else {
            default_index.trim()
        };
        return (
            "POST".to_string(),
            format!("/{idx}/_search"),
            Some(trimmed.to_string()),
        );
    }
    // SQL query mode -> POST /_sql?format=json
    let payload = serde_json::json!({ "query": trimmed.trim_end_matches(';') }).to_string();
    (
        "POST".to_string(),
        "/_sql?format=json".to_string(),
        Some(payload),
    )
}

#[async_trait]
impl DbBackend for ElasticsearchBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let resp = self.es_query_endpoint("GET", "/", None).await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "Elasticsearch HTTP {}: {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).unwrap_or(JsonValue::Null);
        let ver = parsed
            .get("version")
            .and_then(|v| v.get("number"))
            .and_then(JsonValue::as_str)
            .unwrap_or("unknown");
        let dist = parsed
            .get("version")
            .and_then(|v| v.get("distribution"))
            .and_then(JsonValue::as_str)
            .unwrap_or("Elasticsearch");
        let cluster = parsed
            .get("cluster_name")
            .and_then(JsonValue::as_str)
            .unwrap_or("cluster");
        Ok(PingMetrics {
            success: true,
            latency_ms: resp.duration_ms,
            server_version: Some(format!("{dist} {ver}")),
            message: format!("Connected to {dist} {ver} ({cluster})"),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let resp = self.es_query_endpoint("GET", "/", None).await?;
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).unwrap_or(JsonValue::Null);
        let cluster = parsed
            .get("cluster_name")
            .and_then(JsonValue::as_str)
            .filter(|s| !s.is_empty())
            .unwrap_or("default")
            .to_string();
        Ok(vec![DatabaseMeta {
            name: cluster,
            charset: Some("UTF-8".to_string()),
            collation: None,
            table_count: None,
            data_size_mb: None,
            is_system: false,
            comment: Some("Elasticsearch Cluster".to_string()),
        }])
    }

    async fn list_tables(&self, _db: &str) -> CoreResult<Vec<TableMeta>> {
        let resp = self
            .es_query_endpoint("GET", "/_cat/indices?format=json&bytes=b", None)
            .await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取 Elasticsearch 索引列表失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let items: Vec<JsonValue> = serde_json::from_str(&resp.body_text).unwrap_or_default();
        let mut tables = Vec::with_capacity(items.len());
        for item in items {
            let Some(name) = item.get("index").and_then(JsonValue::as_str) else {
                continue;
            };
            let docs = item
                .get("docs.count")
                .and_then(JsonValue::as_str)
                .and_then(|s| s.parse::<u64>().ok());
            let size_kb = item
                .get("store.size")
                .and_then(JsonValue::as_str)
                .and_then(|s| s.parse::<f64>().ok())
                .map(|b| (b / 1024.0 * 100.0).round() / 100.0);
            let health = item
                .get("health")
                .and_then(JsonValue::as_str)
                .unwrap_or("unknown");
            let status = item
                .get("status")
                .and_then(JsonValue::as_str)
                .unwrap_or("open");
            tables.push(TableMeta {
                name: name.to_string(),
                table_type: Some("INDEX".to_string()),
                engine: Some(format!("health:{health}")),
                estimated_rows: docs,
                data_size_kb: size_kb,
                comment: Some(format!("status={status}")),
            });
        }
        tables.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(tables)
    }

    async fn list_columns(&self, _db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let resp = self
            .es_query_endpoint("GET", &format!("/{table}/_mapping"), None)
            .await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取索引 Mapping 失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let parsed: JsonValue = serde_json::from_str(&resp.body_text).map_err(|e| {
            CoreError::ParseError(format!("解析 Elasticsearch Mapping 失败: {e}"))
        })?;

        let mut cols = vec![ColumnMeta {
            name: "_id".to_string(),
            data_type: "keyword".to_string(),
            nullable: false,
            is_primary_key: true,
            default_value: None,
            comment: Some("Document ID".to_string()),
            masking_rule: None,
        }];
        if let Some(root) = parsed.as_object() {
            for idx_val in root.values() {
                if let Some(props) = idx_val
                    .get("mappings")
                    .and_then(|m| m.get("properties"))
                    .and_then(JsonValue::as_object)
                {
                    flatten_es_mapping_properties("", props, &mut cols);
                    break;
                }
            }
        }
        Ok(cols)
    }

    async fn list_indexes(&self, _db: &str, table: &str) -> CoreResult<Vec<IndexMeta>> {
        Ok(vec![IndexMeta {
            name: "_id".to_string(),
            unique: true,
            columns: vec!["_id".to_string()],
            index_type: Some(format!("Inverted Index ({table})")),
        }])
    }

    async fn search_objects(&self, db: &str, query: &str) -> CoreResult<Vec<ObjectSearchHit>> {
        let needle = query.trim().to_ascii_lowercase();
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let indices = self.list_tables(db).await?;
        Ok(indices
            .into_iter()
            .filter(|t| t.name.to_ascii_lowercase().contains(&needle))
            .map(|t| ObjectSearchHit {
                kind: "index".to_string(),
                database: db.to_string(),
                table_name: t.name,
                column_name: None,
                data_type: Some("INDEX".to_string()),
                comment: t.comment,
            })
            .collect())
    }

    async fn get_table_ddl(&self, _db: &str, table: &str) -> CoreResult<String> {
        let resp = self
            .es_query_endpoint("GET", &format!("/{table}/_mapping"), None)
            .await?;
        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "获取索引 Mapping 失败 (HTTP {}): {}",
                resp.status, resp.body_text
            )));
        }
        let pretty = serde_json::from_str::<JsonValue>(&resp.body_text)
            .ok()
            .and_then(|v| serde_json::to_string_pretty(&v).ok())
            .unwrap_or(resp.body_text);
        Ok(pretty)
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let target_index = req
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&self.default_index);
        let (method, path, body) = parse_es_query_input(&req.sql, target_index);
        let mut resp = self
            .es_query_endpoint(&method, &path, body.as_deref())
            .await?;

        // OpenSearch SQL fallback if `/_sql?format=json` returns 404/405
        if path.starts_with("/_sql") && matches!(resp.status, 404 | 405) {
            if let Ok(os_resp) = self
                .es_query_endpoint("POST", "/_plugins/_sql", body.as_deref())
                .await
            {
                if os_resp.status < 400 {
                    resp = os_resp;
                }
            }
        }

        if resp.status >= 400 {
            return Err(CoreError::ExecutionFailed(format!(
                "Elasticsearch HTTP {}: {}",
                resp.status, resp.body_text
            )));
        }

        let parsed: JsonValue = serde_json::from_str(&resp.body_text)
            .unwrap_or_else(|_| JsonValue::String(resp.body_text.clone()));
        let (columns, rows) = es_json_to_table(&parsed);
        let total_rows = rows.len();
        stream_chunks(&columns, rows, &tx).await;

        Ok(QuerySummary {
            success: true,
            database: target_index.to_string(),
            total_rows,
            affected_rows: None,
            is_dml_or_ddl: is_mutating_es_request(&method, &path),
            duration_ms: resp.duration_ms,
            route_node: Some("direct-elasticsearch".to_string()),
            route_description: Some(self.base_url.clone()),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        let target_index = if db.trim().is_empty() {
            &self.default_index
        } else {
            db.trim()
        };
        let trimmed = sql.trim();
        let resp = if trimmed.starts_with('{') {
            self.es_query_endpoint(
                "POST",
                &format!("/{target_index}/_search?explain=true"),
                Some(trimmed),
            )
            .await?
        } else {
            let payload = serde_json::json!({ "query": trimmed.trim_end_matches(';') }).to_string();
            self.es_query_endpoint("POST", "/_sql/translate", Some(&payload))
                .await?
        };
        let mut row = BTreeMap::new();
        row.insert("explain".to_string(), JsonValue::String(resp.body_text));
        Ok(ExplainResult {
            success: resp.status < 400,
            columns: vec!["explain".to_string()],
            rows: vec![row],
            duration_ms: resp.duration_ms,
            error_message: if resp.status >= 400 {
                Some(format!("HTTP {}", resp.status))
            } else {
                None
            },
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn test_sanitize_es_path_and_readonly_guard() {
        assert_eq!(sanitize_es_path("_cat/indices").unwrap(), "/_cat/indices");
        assert_eq!(sanitize_es_path("/orders/_search").unwrap(), "/orders/_search");
        assert!(sanitize_es_path("http://169.254.169.254/latest").is_err());
        assert!(sanitize_es_path("//evil.example.com/x").is_err());
        assert!(sanitize_es_path("/ok\r\nX-Injected: 1").is_err());

        assert!(!is_mutating_es_request("GET", "/_cat/indices"));
        assert!(!is_mutating_es_request("POST", "/orders/_search"));
        assert!(!is_mutating_es_request("POST", "/_sql?format=json"));
        assert!(is_mutating_es_request("PUT", "/orders/_doc/1"));
        assert!(is_mutating_es_request("DELETE", "/orders"));
        assert!(is_mutating_es_request("POST", "/orders/_delete_by_query"));
    }

    #[test]
    fn test_flatten_mapping_and_table_conversion() {
        let mapping = json!({
            "order_no": { "type": "keyword" },
            "created_at": { "type": "date", "format": "strict_date_optional_time" },
            "customer": {
                "properties": {
                    "name": { "type": "text" },
                    "vip": { "type": "boolean" }
                }
            }
        });
        let mut cols = Vec::new();
        flatten_es_mapping_properties("", mapping.as_object().unwrap(), &mut cols);
        let names: Vec<&str> = cols.iter().map(|c| c.name.as_str()).collect();
        assert!(names.contains(&"order_no"));
        assert!(names.contains(&"created_at"));
        assert!(names.contains(&"customer.name"));
        assert!(names.contains(&"customer.vip"));

        let search_resp = json!({
            "hits": {
                "hits": [
                    { "_id": "1", "_index": "orders", "_score": 1.0, "_source": { "amount": 99.5, "city": "Beijing" } },
                    { "_id": "2", "_index": "orders", "_score": 0.9, "_source": { "amount": 42.0, "city": "Shanghai" } }
                ]
            }
        });
        let (scols, srows) = es_json_to_table(&search_resp);
        assert_eq!(scols, vec!["_id", "_index", "_score", "amount", "city"]);
        assert_eq!(srows.len(), 2);
        assert_eq!(srows[0]["city"], json!("Beijing"));

        let sql_resp = json!({
            "columns": [{ "name": "city", "type": "keyword" }, { "name": "cnt", "type": "long" }],
            "rows": [["Beijing", 12], ["Shanghai", 8]]
        });
        let (qcols, qrows) = es_json_to_table(&sql_resp);
        assert_eq!(qcols, vec!["city", "cnt"]);
        assert_eq!(qrows.len(), 2);
        assert_eq!(qrows[1]["cnt"], json!(8));
    }

    #[test]
    fn test_parse_es_query_input_variants() {
        let (m1, p1, b1) = parse_es_query_input("GET /_cat/indices?v", "logs");
        assert_eq!(m1, "GET");
        assert_eq!(p1, "/_cat/indices?v");
        assert!(b1.is_none());

        let (m2, p2, b2) =
            parse_es_query_input(r#"{"query":{"match_all":{}}}"#, "orders");
        assert_eq!(m2, "POST");
        assert_eq!(p2, "/orders/_search");
        assert!(b2.is_some());

        let (m3, p3, b3) = parse_es_query_input("SELECT * FROM orders LIMIT 5;", "orders");
        assert_eq!(m3, "POST");
        assert_eq!(p3, "/_sql?format=json");
        assert!(b3.unwrap().contains("SELECT * FROM orders LIMIT 5"));
    }

    #[test]
    fn test_extract_mapping_field_paths_nested_and_multifields() {
        let mapping_resp = json!({
            "orders-2026": {
                "mappings": {
                    "properties": {
                        "title": {
                            "type": "text",
                            "fields": {
                                "keyword": { "type": "keyword", "ignore_above": 256 }
                            }
                        },
                        "customer": {
                            "properties": {
                                "region": { "type": "keyword" },
                                "address": {
                                    "properties": {
                                        "city": { "type": "keyword" }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        });
        let paths = extract_es_mapping_field_paths(&mapping_resp);
        assert!(paths.contains(&"title".to_string()));
        assert!(paths.contains(&"title.keyword".to_string()));
        assert!(paths.contains(&"customer.region".to_string()));
        assert!(paths.contains(&"customer.address.city".to_string()));
    }

    #[test]
    fn test_flatten_nested_aggregations_and_es_json_to_table_auto_fallback() {
        let agg_resp = json!({
            "hits": { "total": { "value": 42 }, "hits": [] },
            "aggregations": {
                "by_region": {
                    "buckets": [
                        {
                            "key": "CN",
                            "doc_count": 30,
                            "by_status": {
                                "buckets": [
                                    {
                                        "key": "PAID",
                                        "doc_count": 25,
                                        "avg_amount": { "value": 120.5 },
                                        "latency_pct": { "values": { "50.0": 18.0, "95.0": 62.0 } }
                                    },
                                    {
                                        "key": "REFUND",
                                        "doc_count": 5,
                                        "avg_amount": { "value": 40.0 }
                                    }
                                ]
                            }
                        },
                        {
                            "key": "US",
                            "doc_count": 12,
                            "by_status": {
                                "buckets": [
                                    {
                                        "key": "PAID",
                                        "doc_count": 12,
                                        "avg_amount": { "value": 210.0 }
                                    }
                                ]
                            }
                        }
                    ]
                }
            }
        });
        let (cols, rows) = es_json_to_table(&agg_resp);
        assert_eq!(rows.len(), 3);
        assert!(cols.contains(&"by_region".to_string()));
        assert!(cols.contains(&"by_status".to_string()));
        assert!(cols.contains(&"avg_amount".to_string()));
        assert_eq!(rows[0]["by_region"], json!("CN"));
        assert_eq!(rows[0]["by_status"], json!("PAID"));
        assert_eq!(rows[0]["avg_amount"], json!(120.5));
        assert_eq!(rows[0]["latency_pct.p95.0"], json!(62.0));
        assert_eq!(rows[2]["by_region"], json!("US"));
    }

    #[test]
    fn test_parse_es_cat_shards_and_ilm_explain() {
        let shards_json = json!([
            {
                "index": "logs-2026.01",
                "shard": "0",
                "prirep": "p",
                "state": "STARTED",
                "docs": "12000",
                "store": "12mb",
                "ip": "10.0.0.1",
                "node": "es-data-1"
            },
            {
                "index": "logs-2026.01",
                "shard": "0",
                "prirep": "r",
                "state": "UNASSIGNED",
                "unassigned.reason": "CLUSTER_RECOVERED"
            }
        ]);
        let shards = parse_es_cat_shards(&shards_json);
        assert_eq!(shards.len(), 2);
        assert_eq!(shards[0]["node"], json!("es-data-1"));
        assert_eq!(shards[1]["unassignedReason"], json!("CLUSTER_RECOVERED"));

        let ilm_json = json!({
            "indices": {
                "logs-2026.01": {
                    "managed": true,
                    "policy": "logs-hot-warm-delete",
                    "phase": "warm",
                    "action": "forcemerge",
                    "step": "forcemerge",
                    "age": "14.2d"
                }
            }
        });
        let ilms = parse_es_ilm_explain(&ilm_json);
        assert_eq!(ilms.len(), 1);
        assert_eq!(ilms[0]["index"], json!("logs-2026.01"));
        assert_eq!(ilms[0]["policy"], json!("logs-hot-warm-delete"));
        assert_eq!(ilms[0]["phase"], json!("warm"));
    }
}
