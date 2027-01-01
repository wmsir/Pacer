pub mod clickhouse;
pub mod duckdb;
pub mod elasticsearch;
pub mod jdbc_bridge;
pub mod local_driver_registry;
pub mod mongodb;
pub mod mysql;
pub mod odbc_bridge;
pub mod postgres;
pub mod redis;
pub mod sqlite;
pub mod sqlserver;
pub mod ssh_tunnel;

use std::sync::Arc;
use std::time::Duration;

use pacer_core::{
    ConnectionOptionsConfig, CoreError, CoreResult, DbBackend, DbEngineType, DirectConfig,
};
use pacer_sql_ast::{analyze_sql, SqlAccessKind};

pub use clickhouse::ClickHouseBackend;
pub use duckdb::{
    build_unique_file_aliases, duckdb_query_local_file_standalone, is_duckdb_cli_available,
    query_multi_tables_in_memory_sqlite, query_rows_in_memory_sqlite, sanitize_table_alias,
    try_query_local_file_via_duckdb_cli, try_query_multi_files_via_duckdb_cli, DuckDbBackend,
    DuckDbMultiFileAliasDto, DuckDbMultiFileQueryOutput, DuckDbQueryOutput, InMemoryTableInput,
};
pub use elasticsearch::{
    es_json_to_table, extract_es_mapping_field_paths, flatten_es_aggregations, parse_es_cat_shards,
    parse_es_ilm_explain, parse_es_query_input, ElasticsearchBackend, EsEndpointResponse,
};
pub use jdbc_bridge::{test_local_jdbc_driver, JdbcBridgeBackend};
pub use local_driver_registry::{
    normalize_local_db_type, official_jdbc_driver_catalog, validate_driver_class_name,
    validate_safe_jar_file_name, DownloadableJdbcDriverDto, DownloadedJdbcDriverResultDto,
    LocalDetectedJdbcDriverDto, LocalDriverEngineBindingDto, LocalDriverEnvDto, LocalDriverJarDto,
    LocalDriverOverviewDto, LocalDriverRegistry, LocalDriverTestResultDto,
    LocalEngineDriverBinding, LocalOdbcDriverDto, LocalOdbcDsnDto,
};
pub use mongodb::{
    MongoBackend, MongoCollectionInfo, MongoFindOutput, MongoGridFsFileDto, MongoIndexInfo,
    MongoMutateOutput,
};
pub use mysql::MySqlBackend;
pub use odbc_bridge::{
    build_odbc_connection_string, sanitize_odbc_connection_string, test_local_odbc_driver,
    OdbcBridgeBackend,
};
pub use postgres::PostgresBackend;
pub use redis::RedisBackend;
pub use sqlite::{create_demo_sqlite_db, SqliteBackend};
pub use sqlserver::SqlServerBackend;
pub use ssh_tunnel::{
    detect_ssh_agent_available, parse_local_ssh_config, parse_ssh_config_str, SshTunnelHandle,
};

/// Compresses a single named entry into a standard DEFLATE ZIP archive byte buffer.
pub fn zip_compress_single_entry(entry_name: &str, data: &[u8]) -> CoreResult<Vec<u8>> {
    use std::io::Write as _;
    let clean_name = entry_name.trim().replace('\\', "/");
    if clean_name.is_empty()
        || clean_name.starts_with('/')
        || clean_name.contains("..")
        || clean_name.contains('\0')
    {
        return Err(CoreError::InvalidConfig(format!(
            "非法的 ZIP 压缩条目名: {entry_name}"
        )));
    }
    let mut cursor = std::io::Cursor::new(Vec::with_capacity(data.len() / 2 + 64));
    {
        let mut writer = zip::ZipWriter::new(&mut cursor);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated);
        writer
            .start_file(&clean_name, opts)
            .map_err(|e| CoreError::ExecutionFailed(format!("创建 ZIP 条目失败: {e}")))?;
        writer
            .write_all(data)
            .map_err(|e| CoreError::ExecutionFailed(format!("写入 ZIP 条目失败: {e}")))?;
        writer
            .finish()
            .map_err(|e| CoreError::ExecutionFailed(format!("封装 ZIP 归档失败: {e}")))?;
    }
    Ok(cursor.into_inner())
}

/// Decompresses the first (or named) file entry from a ZIP archive with a strict safety cap.
pub fn zip_decompress_single_entry(
    zip_bytes: &[u8],
    expected_entry: Option<&str>,
    max_bytes: usize,
) -> CoreResult<(String, Vec<u8>)> {
    use std::io::Read as _;
    let cap = max_bytes.max(1024);
    let mut archive = zip::ZipArchive::new(std::io::Cursor::new(zip_bytes))
        .map_err(|e| CoreError::ParseError(format!("解析 ZIP 归档失败: {e}")))?;
    if archive.is_empty() {
        return Err(CoreError::ParseError("ZIP 归档为空".to_string()));
    }
    let mut entry = if let Some(name) = expected_entry {
        archive
            .by_name(name)
            .map_err(|e| CoreError::ParseError(format!("ZIP 归档缺少条目 {name}: {e}")))?
    } else {
        archive
            .by_index(0)
            .map_err(|e| CoreError::ParseError(format!("读取 ZIP 首个条目失败: {e}")))?
    };
    let entry_name = entry.name().to_string();
    let mut out = Vec::with_capacity((entry.size() as usize).min(cap));
    let mut chunk = [0u8; 8192];
    loop {
        let n = entry
            .read(&mut chunk)
            .map_err(|e| CoreError::ParseError(format!("解压 ZIP 内容失败: {e}")))?;
        if n == 0 {
            break;
        }
        if out.len().saturating_add(n) > cap {
            return Err(CoreError::ExecutionFailed(format!(
                "ZIP 条目解压体积超过安全上限 ({cap} bytes)"
            )));
        }
        out.extend_from_slice(&chunk[..n]);
    }
    Ok((entry_name, out))
}

/// Lists entry names inside a ZIP archive (capped at 200 entries).
pub fn zip_list_entries(zip_bytes: &[u8]) -> CoreResult<Vec<String>> {
    let mut archive = zip::ZipArchive::new(std::io::Cursor::new(zip_bytes))
        .map_err(|e| CoreError::ParseError(format!("解析 ZIP 归档失败: {e}")))?;
    let mut names = Vec::with_capacity(archive.len().min(200));
    for i in 0..archive.len().min(200) {
        if let Ok(entry) = archive.by_index(i) {
            names.push(entry.name().to_string());
        }
    }
    Ok(names)
}

/// Installs the default rustls crypto provider (`ring`) once when `tls-rustls` is active.
pub fn ensure_tls_provider() {
    #[cfg(feature = "tls-rustls")]
    {
        #[allow(deprecated)]
        let _ = rustls::crypto::ring::default_provider().install_default();
    }
}

pub(crate) const JS_MAX_SAFE_INTEGER: i64 = 9_007_199_254_740_991;

/// Encodes signed 64-bit integers losslessly for JavaScript / Excel consumers:
/// numbers exceeding `Number.MAX_SAFE_INTEGER` (2^53 - 1, e.g. 19-digit Snowflake IDs)
/// are emitted as exact decimal strings so WebView JSON.parse never rounds trailing digits.
pub(crate) fn i64_to_json(v: i64) -> serde_json::Value {
    if v.abs() > JS_MAX_SAFE_INTEGER {
        serde_json::Value::String(v.to_string())
    } else {
        serde_json::Value::from(v)
    }
}

/// Encodes unsigned 64-bit integers losslessly for JavaScript / Excel consumers.
pub(crate) fn u64_to_json(v: u64) -> serde_json::Value {
    if v > JS_MAX_SAFE_INTEGER as u64 {
        serde_json::Value::String(v.to_string())
    } else {
        serde_json::Value::from(v)
    }
}

pub(crate) fn resolve_pool_limits(
    options: Option<&ConnectionOptionsConfig>,
) -> (u32, Option<Duration>, bool) {
    let Some(opts) = options else {
        return (6, Some(Duration::from_secs(180)), true);
    };
    let max_conns = if opts.single_session_mode { 1 } else { 6 };
    let idle_timeout = if opts.auto_disconnect_enabled {
        Some(Duration::from_secs(u64::from(
            opts.auto_disconnect_sec.unwrap_or(300).max(10),
        )))
    } else {
        Some(Duration::from_secs(180))
    };
    (max_conns, idle_timeout, true)
}

/// Validates a session time zone string against a strict allowlist (`^[A-Za-z0-9_/+:-]{1,64}$`)
/// to prevent quote/backslash SQL injection (e.g. MySQL `\'` breakout) in `SET time_zone`.
pub fn validate_time_zone(raw: &str) -> CoreResult<&str> {
    let tz = raw.trim();
    if tz.is_empty() || tz.len() > 64 {
        return Err(CoreError::InvalidConfig(
            "非法的时区格式：长度必须在 1~64 个字符之间".to_string(),
        ));
    }
    if tz.contains("--")
        || tz.contains("/*")
        || tz.contains("*/")
        || !tz.bytes().all(|b| {
            b.is_ascii_alphanumeric() || matches!(b, b'_' | b'/' | b'+' | b':' | b'-')
        })
    {
        return Err(CoreError::InvalidConfig(format!(
            "安全限制：非法的时区参数 '{tz}'（仅允许字母、数字及 _ / + : -）"
        )));
    }
    Ok(tz)
}

pub(crate) fn build_connection_init_stmts(
    options: Option<&ConnectionOptionsConfig>,
    tz_prefix: Option<&str>,
    engine: &DbEngineType,
    read_only: bool,
) -> CoreResult<Vec<String>> {
    let mut out = Vec::new();
    let Some(opts) = options else {
        return Ok(out);
    };
    if let (Some(prefix), Some(tz_raw)) = (
        tz_prefix,
        opts.time_zone
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty()),
    ) {
        let tz = validate_time_zone(tz_raw)?;
        out.push(format!("{prefix}'{tz}'"));
    }
    if let Some(script) = opts.startup_script.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let analysis = analyze_sql(script, engine);
        if read_only && !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
            return Err(CoreError::PermissionDenied(
                "安全限制：只读连接禁止在启动脚本 (startup_script) 中执行写操作、DDL、管理语句或未解析 SQL"
                    .to_string(),
            ));
        }
        for stmt in analysis.statements {
            let trimmed = stmt.sql.trim();
            if !trimmed.is_empty() {
                out.push(trimmed.to_string());
            }
        }
    }
    Ok(out)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum TxStatementKind {
    Begin,
    Commit,
    Rollback,
    Other,
}

/// Strips leading whitespace and SQL comments (`-- ...`, `/* ... */`, and `# ...` on MySQL-family)
/// without stripping MySQL/MariaDB executable comments (`/*!...*/`, `/*M!...*/`), returning the
/// slice starting at the first executable SQL token.
pub(crate) fn strip_leading_sql_comments<'a>(sql: &'a str, engine: &DbEngineType) -> &'a str {
    let allow_hash = engine.is_mpp_olap_engine()
        || matches!(
            engine,
            DbEngineType::MySql | DbEngineType::MariaDb | DbEngineType::TiDb | DbEngineType::OceanBase
        );
    let allow_nested = matches!(
        engine,
        DbEngineType::PostgreSql
            | DbEngineType::OpenGauss
            | DbEngineType::Kingbase
            | DbEngineType::SqlServer
    );
    let mut s = sql.trim_start();
    loop {
        if let Some(rest) = s.strip_prefix("--") {
            match rest.find('\n') {
                Some(idx) => s = rest[idx + 1..].trim_start(),
                None => return "",
            }
        } else if allow_hash && s.starts_with('#') {
            match s.find('\n') {
                Some(idx) => s = s[idx + 1..].trim_start(),
                None => return "",
            }
        } else if s.starts_with("/*") {
            if allow_hash && (s.starts_with("/*!") || s.starts_with("/*M!")) {
                break;
            }
            if allow_nested {
                let bytes = s.as_bytes();
                let mut depth = 0usize;
                let mut i = 0usize;
                let mut closed = None;
                while i + 1 < bytes.len() {
                    if bytes[i] == b'/' && bytes[i + 1] == b'*' {
                        depth += 1;
                        i += 2;
                        continue;
                    }
                    if bytes[i] == b'*' && bytes[i + 1] == b'/' {
                        depth = depth.saturating_sub(1);
                        i += 2;
                        if depth == 0 {
                            closed = Some(i);
                            break;
                        }
                        continue;
                    }
                    i += 1;
                }
                match closed {
                    Some(end) => s = s[end..].trim_start(),
                    None => break,
                }
            } else if let Some(idx) = s[2..].find("*/") {
                s = s[2 + idx + 2..].trim_start();
            } else {
                break;
            }
        } else {
            break;
        }
    }
    s
}

/// Returns true if `s` starts with ASCII SQL keyword `kw` followed by EOF or a non-identifier char.
pub(crate) fn starts_with_sql_keyword_ci(s: &str, kw: &str) -> bool {
    if s.len() < kw.len() || !s[..kw.len()].eq_ignore_ascii_case(kw) {
        return false;
    }
    match s.as_bytes().get(kw.len()) {
        None => true,
        Some(&b) => !(b.is_ascii_alphanumeric() || b == b'_'),
    }
}

/// Strips leading `--` and `/* ... */` comments to inspect the opening transaction keyword.
pub(crate) fn classify_tx_statement(sql: &str) -> TxStatementKind {
    let mut s = sql.trim_start();
    loop {
        if let Some(rest) = s.strip_prefix("--") {
            match rest.find('\n') {
                Some(idx) => s = rest[idx + 1..].trim_start(),
                None => return TxStatementKind::Other,
            }
        } else if let Some(rest) = s.strip_prefix("/*") {
            match rest.find("*/") {
                Some(idx) => s = rest[idx + 2..].trim_start(),
                None => return TxStatementKind::Other,
            }
        } else {
            break;
        }
    }

    let cleaned = s.trim_end_matches(|c: char| c.is_whitespace() || c == ';');
    let tokens: Vec<String> = cleaned
        .split_whitespace()
        .take(3)
        .map(|t| t.to_ascii_uppercase())
        .collect();
    if tokens.is_empty() {
        return TxStatementKind::Other;
    }

    match tokens[0].as_str() {
        "BEGIN" => {
            if tokens.len() == 1
                || matches!(tokens[1].as_str(), "WORK" | "TRANSACTION" | "DEFERRED" | "IMMEDIATE" | "EXCLUSIVE")
            {
                TxStatementKind::Begin
            } else {
                TxStatementKind::Other
            }
        }
        "START" if tokens.get(1).map(String::as_str) == Some("TRANSACTION") => {
            TxStatementKind::Begin
        }
        "COMMIT" | "END" => TxStatementKind::Commit,
        "ROLLBACK" => {
            if tokens.get(1).map(String::as_str) == Some("TO") {
                TxStatementKind::Other
            } else {
                TxStatementKind::Rollback
            }
        }
        _ => TxStatementKind::Other,
    }
}

/// Validates SQL before running driver `explain()` to block multi-statement injection,
/// `EXPLAIN ANALYZE <DML>`, DDL/DCL, and non-read-only operations on read-only connections.
pub fn validate_explain_sql(sql: &str, engine: &DbEngineType, read_only: bool) -> CoreResult<()> {
    let analysis = analyze_sql(sql, engine);
    if analysis.statements.is_empty() {
        return Err(CoreError::InvalidConfig(
            "EXPLAIN 需要提供有效的 SQL 语句".to_string(),
        ));
    }
    if analysis.statements.len() > 1 {
        return Err(CoreError::PermissionDenied(
            "安全限制：EXPLAIN 仅允许单条 SQL 语句，禁止拼接多条语句".to_string(),
        ));
    }
    let stmt = &analysis.statements[0];
    let is_read_only = matches!(analysis.overall_kind, SqlAccessKind::ReadOnly);
    if read_only && !is_read_only {
        return Err(CoreError::PermissionDenied(
            "Connection is marked read-only; EXPLAIN of mutating/DDL/unknown SQL blocked"
                .to_string(),
        ));
    }
    if !is_read_only
        && (stmt.statement_type.starts_with("EXPLAIN_ANALYZE_")
            || matches!(
                analysis.overall_kind,
                SqlAccessKind::WriteDdl | SqlAccessKind::AdminOrDcl | SqlAccessKind::Unknown
            ))
    {
        return Err(CoreError::PermissionDenied(format!(
            "安全限制：禁止通过 EXPLAIN 执行高危或会实际修改数据的语句 ({})",
            stmt.statement_type
        )));
    }
    Ok(())
}

/// Connects directly to a supported database engine using native Rust async drivers.
pub async fn connect_direct(
    config: &DirectConfig,
    password: Option<&str>,
) -> CoreResult<Arc<dyn DbBackend>> {
    match &config.db_type {
        DbEngineType::Sqlite => Ok(Arc::new(SqliteBackend::connect(config).await?)),
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => {
            Ok(Arc::new(MySqlBackend::connect(config, password).await?))
        }
        other if other.is_mpp_olap_engine() => {
            Ok(Arc::new(MySqlBackend::connect(config, password).await?))
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            Ok(Arc::new(PostgresBackend::connect(config, password).await?))
        }
        DbEngineType::ClickHouse => {
            Ok(Arc::new(ClickHouseBackend::connect(config, password).await?))
        }
        DbEngineType::SqlServer => {
            Ok(Arc::new(SqlServerBackend::connect(config, password).await?))
        }
        DbEngineType::Redis => Ok(Arc::new(RedisBackend::connect(config, password).await?)),
        DbEngineType::MongoDb => Ok(Arc::new(MongoBackend::connect(config, password).await?)),
        DbEngineType::Elasticsearch => Ok(Arc::new(
            ElasticsearchBackend::connect(config, password).await?,
        )),
        DbEngineType::DuckDb => Ok(Arc::new(DuckDbBackend::connect(config).await?)),
        other => Err(CoreError::Unsupported(format!(
            "客户端暂未内置 {:?} 原生直连驱动；可在「本地驱动目录」放入官方 JDBC (.jar) 或配置系统 ODBC 驱动直连，或切换至「Pacer 服务端纳管代理」通道。",
            other
        ))),
    }
}

/// Connects directly to a database engine with optional local external JDBC / ODBC driver routing.
/// Preserves the original `connect_direct` contract while honoring per-connection overrides and
/// workspace-level `LocalDriverRegistry` engine bindings.
pub async fn connect_direct_with_local_drivers(
    config: &DirectConfig,
    password: Option<&str>,
    registry: &LocalDriverRegistry,
) -> CoreResult<Arc<dyn DbBackend>> {
    let override_mode = config
        .driver_override_mode
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase)
        .unwrap_or_else(|| "auto".to_string());

    let binding = registry.binding_for(&config.db_type);

    match override_mode.as_str() {
        "builtin" => connect_direct(config, password).await,
        "jdbc" => {
            let jar_name = config
                .external_driver_jar
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| {
                    binding
                        .as_ref()
                        .filter(|b| b.mode.eq_ignore_ascii_case("jdbc"))
                        .and_then(|b| b.jar_file_name.clone())
                })
                .or_else(|| registry.find_matching_jar_for(&config.db_type).map(|(j, _)| j))
                .ok_or_else(|| {
                    CoreError::InvalidConfig(
                        "当前连接已指定「本地 JDBC 驱动」模式，但未选择 .jar 驱动包；请在连接设置或「本地驱动目录」中导入并绑定官方 JDBC 驱动包"
                            .to_string(),
                    )
                })?;
            let driver_class = config
                .external_driver_class
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| {
                    binding
                        .as_ref()
                        .filter(|b| b.mode.eq_ignore_ascii_case("jdbc"))
                        .and_then(|b| b.driver_class_name.clone())
                });
            let backend = JdbcBridgeBackend::connect(
                config,
                password,
                registry,
                &jar_name,
                driver_class.as_deref(),
            )
            .await?;
            Ok(Arc::new(backend))
        }
        "odbc" => {
            let drv_name = config
                .odbc_driver_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| {
                    binding
                        .as_ref()
                        .filter(|b| b.mode.eq_ignore_ascii_case("odbc"))
                        .and_then(|b| b.odbc_driver_name.clone())
                });
            let conn_tpl = config
                .odbc_connection_string
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .or_else(|| {
                    binding
                        .as_ref()
                        .filter(|b| b.mode.eq_ignore_ascii_case("odbc"))
                        .and_then(|b| b.odbc_connection_string.clone())
                });
            if drv_name.is_none() && conn_tpl.is_none() {
                return Err(CoreError::InvalidConfig(
                    "当前连接已指定「本地 ODBC 驱动」模式，但未选择系统 ODBC 驱动或填写连接串"
                        .to_string(),
                ));
            }
            let backend = OdbcBridgeBackend::connect(
                config,
                password,
                drv_name.as_deref(),
                conn_tpl.as_deref(),
            )
            .await?;
            Ok(Arc::new(backend))
        }
        "auto" => {
            if let Some(ref b) = binding {
                if b.mode.eq_ignore_ascii_case("jdbc") {
                    if let Some(ref jar_name) = b.jar_file_name {
                        let backend = JdbcBridgeBackend::connect(
                            config,
                            password,
                            registry,
                            jar_name,
                            b.driver_class_name.as_deref(),
                        )
                        .await?;
                        return Ok(Arc::new(backend));
                    }
                } else if b.mode.eq_ignore_ascii_case("odbc") {
                    let backend = OdbcBridgeBackend::connect(
                        config,
                        password,
                        b.odbc_driver_name.as_deref(),
                        b.odbc_connection_string.as_deref(),
                    )
                    .await?;
                    return Ok(Arc::new(backend));
                }
            }

            if config.db_type.has_native_direct_driver() {
                return connect_direct(config, password).await;
            }

            // For engines without a bundled native direct driver (e.g. Oracle / Dameng),
            // automatically adopt a matching JAR already present in the local drivers directory.
            if let Some((jar_name, class_opt)) = registry.find_matching_jar_for(&config.db_type) {
                let backend = JdbcBridgeBackend::connect(
                    config,
                    password,
                    registry,
                    &jar_name,
                    class_opt.as_deref(),
                )
                .await?;
                return Ok(Arc::new(backend));
            }

            connect_direct(config, password).await
        }
        other => Err(CoreError::InvalidConfig(format!(
            "不支持的直连驱动模式: {other}（仅支持 auto / builtin / jdbc / odbc）"
        ))),
    }
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;

    use tokio::sync::mpsc;

    use pacer_core::QueryReq;

    use super::*;

    fn sqlite_config(path: &std::path::Path, read_only: bool) -> DirectConfig {
        let p = path.to_string_lossy().replace('\\', "/");
        DirectConfig {
            db_type: DbEngineType::Sqlite,
            host: None,
            port: None,
            database: Some(p.clone()),
            jdbc_url: format!("jdbc:sqlite:{p}"),
            driver_ref: Some("sqlite.xerial".to_string()),
            driver_class: None,
            username: None,
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only,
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
        }
    }

    #[tokio::test]
    async fn test_sqlite_demo_connect_catalog_and_ddl() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_drv_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);

        create_demo_sqlite_db(&tmp).await.unwrap();
        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        let ping = backend.test_connection().await.unwrap();
        assert!(ping.success);
        assert!(ping.server_version.unwrap().contains("SQLite"));

        let dbs = backend.list_databases().await.unwrap();
        assert!(dbs.iter().any(|d| d.name == "main"));

        let tables = backend.list_tables("main").await.unwrap();
        let table_names: Vec<&str> = tables.iter().map(|t| t.name.as_str()).collect();
        assert!(table_names.contains(&"customers"));
        assert!(table_names.contains(&"orders"));

        let cols = backend.list_columns("main", "customers").await.unwrap();
        assert!(cols.iter().any(|c| c.name == "id" && c.is_primary_key));
        assert!(cols.iter().any(|c| c.name == "email" && !c.nullable));

        let ddl = backend.get_table_ddl("main", "customers").await.unwrap();
        assert!(ddl.contains("CREATE TABLE"));
        assert!(ddl.contains("customers"));

        let indexes = backend.list_indexes("main", "orders").await.unwrap();
        assert!(indexes.iter().any(|i| i.name == "idx_orders_customer"));
        assert!(indexes.iter().any(|i| i.name == "idx_orders_status"));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_sqlite_dml_affected_rows_and_read_only_guard() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_dml_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let rw = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();
        let (tx, _rx) = mpsc::channel(8);
        let summary = rw
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "UPDATE customers SET tier = 'GOLD' WHERE country = 'CN';".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();
        assert!(summary.is_dml_or_ddl);
        assert_eq!(summary.affected_rows, Some(3));
        drop(rw);

        let ro = connect_direct(&sqlite_config(&tmp, true), None)
            .await
            .unwrap();
        let (tx2, _rx2) = mpsc::channel(8);
        let err = ro
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "DELETE FROM customers WHERE id = 1;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx2,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, CoreError::PermissionDenied(_)));
        drop(ro);

        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_sqlite_streaming_over_500_rows_and_mixed_types() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_stream_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        let (tx_ddl, _rx_ddl) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "CREATE TABLE items_big (id INTEGER, score REAL, note TEXT, raw_bin BLOB);"
                        .to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ddl,
            )
            .await
            .unwrap();

        let (tx_ins, _rx_ins) = mpsc::channel(4);
        let insert_sql = "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM cnt WHERE x < 650) \
                          INSERT INTO items_big SELECT x, x * 1.5, CASE WHEN x % 2 = 0 THEN NULL ELSE 'row-' || x END, X'CAFE' FROM cnt;";
        let ins_sum = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: insert_sql.to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ins,
            )
            .await
            .unwrap();
        assert_eq!(ins_sum.affected_rows, Some(650));

        let (tx, mut rx) = mpsc::channel(8);
        let sel_sum = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT id, score, note, raw_bin FROM items_big ORDER BY id;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();
        assert_eq!(sel_sum.total_rows, 650);

        let mut chunks = Vec::new();
        while let Some(c) = rx.recv().await {
            chunks.push(c);
        }
        assert_eq!(chunks.len(), 2);
        assert_eq!(chunks[0].rows.len(), 500);
        assert!(!chunks[0].is_last);
        assert_eq!(chunks[1].rows.len(), 150);
        assert!(chunks[1].is_last);
        assert_eq!(chunks[0].rows[0]["id"], 1);
        assert_eq!(chunks[0].rows[0]["note"], "row-1");
        assert_eq!(chunks[0].rows[1]["note"], serde_json::Value::Null);
        assert!(chunks[0].rows[0]["raw_bin"]
            .as_str()
            .unwrap()
            .contains("<BLOB"));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_sqlite_explain_query_plan() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_exp_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();
        let explain = backend
            .explain("main", "SELECT * FROM orders WHERE customer_id = 1;")
            .await
            .unwrap();
        assert!(explain.success);
        assert!(!explain.columns.is_empty());
        assert!(!explain.rows.is_empty());

        // RL4: Leading comments before EXPLAIN must not cause double-EXPLAIN syntax errors.
        let explain_commented = backend
            .explain(
                "main",
                "-- inspect query plan\n/* block */\nEXPLAIN QUERY PLAN SELECT * FROM orders WHERE customer_id = 1;",
            )
            .await
            .unwrap();
        assert!(explain_commented.success);
        assert!(!explain_commented.rows.is_empty());

        let explain_commented_select = backend
            .explain(
                "main",
                "-- inspect query plan\nSELECT * FROM orders WHERE customer_id = 1;",
            )
            .await
            .unwrap();
        assert!(explain_commented_select.success);
        assert!(!explain_commented_select.rows.is_empty());

        assert_eq!(
            strip_leading_sql_comments(
                "# mysql comment\n/* block */\nEXPLAIN SELECT 1",
                &DbEngineType::MySql
            ),
            "EXPLAIN SELECT 1"
        );
        assert_eq!(
            strip_leading_sql_comments(
                "/* outer /* inner */ still comment */ EXPLAIN SELECT 1",
                &DbEngineType::PostgreSql
            ),
            "EXPLAIN SELECT 1"
        );
        assert!(starts_with_sql_keyword_ci("EXPLAIN SELECT 1", "EXPLAIN"));
        assert!(!starts_with_sql_keyword_ci("EXPLAIN_LOG", "EXPLAIN"));

        drop(backend);

        let ro = connect_direct(&sqlite_config(&tmp, true), None)
            .await
            .unwrap();
        let err_ea = ro
            .explain("main", "EXPLAIN ANALYZE DELETE FROM orders WHERE id = 1;")
            .await
            .unwrap_err();
        assert!(matches!(err_ea, CoreError::PermissionDenied(_)));
        let err_multi = ro
            .explain("main", "SELECT 1; DROP TABLE orders;")
            .await
            .unwrap_err();
        assert!(matches!(err_multi, CoreError::PermissionDenied(_)));
        drop(ro);

        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_unsupported_direct_engine_returns_clear_error() {
        let cfg = DirectConfig {
            db_type: DbEngineType::Oracle,
            host: Some("127.0.0.1".to_string()),
            port: Some(1521),
            database: Some("ORCL".to_string()),
            jdbc_url: "jdbc:oracle:thin:@//127.0.0.1:1521/ORCL".to_string(),
            driver_ref: None,
            driver_class: None,
            username: Some("scott".to_string()),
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
        let err = match connect_direct(&cfg, Some("tiger")).await {
            Ok(_) => panic!("expected Unsupported error for Oracle"),
            Err(e) => e,
        };
        assert!(matches!(err, CoreError::Unsupported(_)));
    }

    #[tokio::test]
    async fn test_sqlite_missing_file_returns_transport_error() {
        let missing = std::env::temp_dir().join("definitely_missing_pacergrip_file.db");
        let _ = std::fs::remove_file(&missing);
        let err = match connect_direct(&sqlite_config(&missing, false), None).await {
            Ok(_) => panic!("expected Transport error for missing SQLite file"),
            Err(e) => e,
        };
        assert!(matches!(err, CoreError::Transport(_)));
    }

    #[tokio::test]
    async fn test_sqlite_empty_table_returns_columns_with_zero_rows() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_empty_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        let (tx_ddl, _rx_ddl) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "CREATE TABLE empty_activities (id INTEGER PRIMARY KEY, title TEXT, status TEXT, created_at TEXT);".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ddl,
            )
            .await
            .unwrap();

        let (tx, mut rx) = mpsc::channel(8);
        let summary = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT * FROM empty_activities LIMIT 100;".to_string(),
                    limit: Some(100),
                    query_id: None,
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();
        assert!(summary.success);
        assert!(!summary.is_dml_or_ddl);
        assert_eq!(summary.total_rows, 0);

        let mut chunks = Vec::new();
        while let Some(c) = rx.recv().await {
            chunks.push(c);
        }
        assert_eq!(chunks.len(), 1);
        assert!(chunks[0].rows.is_empty());
        assert_eq!(
            chunks[0].columns,
            vec!["id", "title", "status", "created_at"]
        );

        let (tx2, mut rx2) = mpsc::channel(8);
        let summary2 = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT id AS activity_id, title FROM empty_activities WHERE id > 999;"
                        .to_string(),
                    limit: Some(100),
                    query_id: None,
                    timeout_sec: None,
                },
                tx2,
            )
            .await
            .unwrap();
        assert!(summary2.success);
        assert_eq!(summary2.total_rows, 0);
        let chunk2 = rx2.recv().await.expect("expected metadata chunk for zero rows");
        assert!(chunk2.rows.is_empty());
        assert_eq!(chunk2.columns, vec!["activity_id", "title"]);

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_sqlite_connection_options_startup_script_and_single_session() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_opts_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let mut cfg = sqlite_config(&tmp, false);
        cfg.options = Some(ConnectionOptionsConfig {
            single_session_mode: true,
            auto_disconnect_enabled: true,
            auto_disconnect_sec: Some(120),
            keep_alive_enabled: true,
            keep_alive_sec: Some(60),
            startup_script: Some("PRAGMA foreign_keys = ON;".to_string()),
            ..Default::default()
        });

        let backend = connect_direct(&cfg, None).await.unwrap();
        let (tx, mut rx) = mpsc::channel(4);
        let sum = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT * FROM pragma_foreign_keys;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx,
            )
            .await
            .unwrap();
        assert!(sum.success);
        let chunk = rx.recv().await.expect("expected PRAGMA foreign_keys row");
        assert_eq!(chunk.rows[0]["foreign_keys"], serde_json::json!(1));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    async fn read_mock_resp_cmd<R: tokio::io::AsyncBufRead + Unpin>(
        reader: &mut R,
    ) -> std::io::Result<Option<Vec<String>>> {
        use tokio::io::{AsyncBufReadExt, AsyncReadExt};
        let mut header = String::new();
        let n = reader.read_line(&mut header).await?;
        if n == 0 {
            return Ok(None);
        }
        let trimmed = header.trim();
        let count: usize = trimmed
            .strip_prefix('*')
            .and_then(|s| s.parse::<usize>().ok())
            .unwrap_or(0);
        let mut args = Vec::with_capacity(count);
        for _ in 0..count {
            let mut len_line = String::new();
            reader.read_line(&mut len_line).await?;
            let byte_len: usize = len_line
                .trim()
                .strip_prefix('$')
                .and_then(|s| s.parse::<usize>().ok())
                .unwrap_or(0);
            let mut buf = vec![0u8; byte_len + 2];
            reader.read_exact(&mut buf).await?;
            buf.truncate(byte_len);
            args.push(String::from_utf8_lossy(&buf).to_string());
        }
        Ok(Some(args))
    }

    fn resp_bulk(s: &str) -> Vec<u8> {
        format!("${}\r\n{}\r\n", s.len(), s).into_bytes()
    }

    fn resp_bulk_array(items: &[&str]) -> Vec<u8> {
        let mut out = format!("*{}\r\n", items.len()).into_bytes();
        for item in items {
            out.extend_from_slice(&resp_bulk(item));
        }
        out
    }

    #[tokio::test]
    async fn test_redis_connect_scan_get_hgetall_and_read_only_guard() {
        use tokio::io::{AsyncWriteExt, BufReader};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server_task = tokio::spawn(async move {
            loop {
                let Ok((socket, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let (r, mut w) = socket.into_split();
                    let mut reader = BufReader::new(r);
                    while let Ok(Some(args)) = read_mock_resp_cmd(&mut reader).await {
                        if args.is_empty() {
                            continue;
                        }
                        let cmd = args[0].to_ascii_uppercase();
                        let reply: Vec<u8> = match cmd.as_str() {
                            "AUTH" => {
                                if args.last().map(String::as_str) == Some("secret_pass") {
                                    b"+OK\r\n".to_vec()
                                } else {
                                    b"-WRONGPASS invalid username-password pair\r\n".to_vec()
                                }
                            }
                            "PING" => b"+PONG\r\n".to_vec(),
                            "SELECT" => b"+OK\r\n".to_vec(),
                            "INFO" => {
                                let sec = args.get(1).map(|s| s.to_ascii_lowercase());
                                match sec.as_deref() {
                                    Some("server") => resp_bulk(
                                        "# Server\r\nredis_version:7.2.4\r\nredis_mode:standalone\r\n",
                                    ),
                                    Some("keyspace") => resp_bulk(
                                        "# Keyspace\r\ndb0:keys=2,expires=1,avg_ttl=60000\r\n",
                                    ),
                                    _ => resp_bulk(
                                        "# Server\r\nredis_version:7.2.4\r\n# Keyspace\r\ndb0:keys=2,expires=1,avg_ttl=60000\r\n",
                                    ),
                                }
                            }
                            "CONFIG" => resp_bulk_array(&["databases", "16"]),
                            "SCAN" => {
                                let all_keys = ["user:1001", "rank:scores"];
                                let match_idx = args.iter().position(|a| a.eq_ignore_ascii_case("MATCH"));
                                let pat = match_idx.and_then(|i| args.get(i + 1)).map(String::as_str);
                                let filtered: Vec<&str> = match pat {
                                    Some(p) => {
                                        let needle = p.trim_matches('*').to_ascii_lowercase();
                                        all_keys
                                            .iter()
                                            .copied()
                                            .filter(|k| k.to_ascii_lowercase().contains(&needle))
                                            .collect()
                                    }
                                    None => all_keys.to_vec(),
                                };
                                let mut out = b"*2\r\n".to_vec();
                                out.extend_from_slice(&resp_bulk("0"));
                                out.extend_from_slice(&resp_bulk_array(&filtered));
                                out
                            }
                            "TYPE" => match args.get(1).map(String::as_str) {
                                Some("user:1001") => b"+hash\r\n".to_vec(),
                                Some("rank:scores") => b"+zset\r\n".to_vec(),
                                _ => b"+string\r\n".to_vec(),
                            },
                            "TTL" => match args.get(1).map(String::as_str) {
                                Some("user:1001") => b":3600\r\n".to_vec(),
                                _ => b":-1\r\n".to_vec(),
                            },
                            "OBJECT" => b"+listpack\r\n".to_vec(),
                            "MEMORY" => b":128\r\n".to_vec(),
                            "HLEN" | "ZCARD" => b":2\r\n".to_vec(),
                            "HSCAN" => {
                                let mut out = b"*2\r\n".to_vec();
                                out.extend_from_slice(&resp_bulk("0"));
                                out.extend_from_slice(&resp_bulk_array(&["name", "Alice", "role", "admin"]));
                                out
                            }
                            "GET" => resp_bulk("hello_redis"),
                            "HGETALL" => resp_bulk_array(&["name", "Alice", "role", "admin"]),
                            "ZRANGE" => resp_bulk_array(&["pacer", "99.5", "redis", "88"]),
                            "SET" => b"+OK\r\n".to_vec(),
                            _ => b"-ERR unknown command\r\n".to_vec(),
                        };
                        if w.write_all(&reply).await.is_err() {
                            break;
                        }
                    }
                });
            }
        });

        let make_cfg = |read_only: bool| DirectConfig {
            db_type: DbEngineType::Redis,
            host: Some("127.0.0.1".to_string()),
            port: Some(addr.port()),
            database: Some("0".to_string()),
            jdbc_url: format!("redis://127.0.0.1:{}/0", addr.port()),
            driver_ref: None,
            driver_class: None,
            username: None,
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only,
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

        let backend = connect_direct(&make_cfg(false), Some("secret_pass"))
            .await
            .expect("Redis backend should connect with password");

        let ping = backend.test_connection().await.unwrap();
        assert!(ping.success);
        assert_eq!(ping.server_version.as_deref(), Some("Redis 7.2.4 (standalone)"));

        let dbs = backend.list_databases().await.unwrap();
        assert_eq!(dbs.len(), 16);
        assert_eq!(dbs[0].name, "db0");
        assert_eq!(dbs[0].table_count, Some(2));

        let tables = backend.list_tables("db0").await.unwrap();
        assert_eq!(tables.len(), 2);
        assert_eq!(tables[0].name, "rank:scores");
        assert_eq!(tables[0].table_type.as_deref(), Some("zset"));
        assert_eq!(tables[0].engine.as_deref(), Some("永久"));
        assert_eq!(tables[1].name, "user:1001");
        assert_eq!(tables[1].table_type.as_deref(), Some("hash"));

        let ddl = backend.get_table_ddl("db0", "user:1001").await.unwrap();
        assert!(ddl.contains("HGETALL user:1001"));

        let cols = backend.list_columns("db0", "user:1001").await.unwrap();
        assert!(cols.iter().any(|c| c.name == "name" && c.default_value.as_deref() == Some("Alice")));

        let hits = backend.search_objects("db0", "user").await.unwrap();
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].kind, "key");
        assert_eq!(hits[0].table_name, "user:1001");
        assert_eq!(hits[0].data_type.as_deref(), Some("hash"));

        let (tx_h, mut rx_h) = mpsc::channel(4);
        let sum_h = backend
            .execute_query(
                QueryReq {
                    database: Some("db0".to_string()),
                    sql: "HGETALL user:1001".to_string(),
                    limit: Some(100),
                    query_id: None,
                    timeout_sec: None,
                },
                tx_h,
            )
            .await
            .unwrap();
        assert_eq!(sum_h.total_rows, 2);
        let chunk_h = rx_h.recv().await.unwrap();
        assert_eq!(chunk_h.columns, vec!["field", "value"]);
        assert_eq!(chunk_h.rows[0]["field"], serde_json::json!("name"));
        assert_eq!(chunk_h.rows[0]["value"], serde_json::json!("Alice"));

        let (tx_z, mut rx_z) = mpsc::channel(4);
        let sum_z = backend
            .execute_query(
                QueryReq {
                    database: Some("db0".to_string()),
                    sql: "ZRANGE rank:scores 0 99 WITHSCORES".to_string(),
                    limit: Some(100),
                    query_id: None,
                    timeout_sec: None,
                },
                tx_z,
            )
            .await
            .unwrap();
        assert_eq!(sum_z.total_rows, 2);
        let chunk_z = rx_z.recv().await.unwrap();
        assert_eq!(chunk_z.columns, vec!["member", "score"]);
        assert_eq!(chunk_z.rows[0]["member"], serde_json::json!("pacer"));
        assert_eq!(chunk_z.rows[0]["score"], serde_json::json!("99.5"));

        let explain = backend.explain("db0", "HGETALL user:1001").await.unwrap();
        assert!(explain.success);
        assert!(explain.rows.iter().any(|r| r["property"] == "memory_usage" && r["value"] == "128 bytes"));

        // Verify read-only connection permits GET/INFO but blocks SET and FLUSHALL
        let ro_backend = connect_direct(&make_cfg(true), Some("secret_pass"))
            .await
            .unwrap();
        let (tx_ro_ok, _) = mpsc::channel(4);
        assert!(ro_backend
            .execute_query(
                QueryReq {
                    database: Some("db0".to_string()),
                    sql: "GET greeting".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ro_ok,
            )
            .await
            .is_ok());

        let (tx_ro_err, _) = mpsc::channel(4);
        let err = ro_backend
            .execute_query(
                QueryReq {
                    database: Some("db0".to_string()),
                    sql: "SET greeting blocked".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ro_err,
            )
            .await
            .unwrap_err();
        assert!(matches!(err, CoreError::PermissionDenied(_)));

        server_task.abort();
    }

    #[test]
    fn test_long_integer_json_precision_preservation() {
        assert_eq!(i64_to_json(42), serde_json::json!(42));
        assert_eq!(i64_to_json(-9_007_199_254_740_991), serde_json::json!(-9_007_199_254_740_991i64));
        assert_eq!(
            i64_to_json(1_892_345_678_901_234_567),
            serde_json::json!("1892345678901234567")
        );
        assert_eq!(
            i64_to_json(-1_892_345_678_901_234_567),
            serde_json::json!("-1892345678901234567")
        );
        assert_eq!(
            u64_to_json(18_446_744_073_709_551_615),
            serde_json::json!("18446744073709551615")
        );
    }

    #[tokio::test]
    async fn test_sqlite_search_objects_finds_tables_and_columns() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_search_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);

        create_demo_sqlite_db(&tmp).await.unwrap();
        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        let order_hits = backend.search_objects("main", "order").await.unwrap();
        assert!(order_hits
            .iter()
            .any(|h| h.kind == "table" && h.table_name == "orders"));

        let email_hits = backend.search_objects("main", "EMAIL").await.unwrap();
        assert!(email_hits.iter().any(|h| {
            h.kind == "column"
                && h.table_name == "customers"
                && h.column_name.as_deref() == Some("email")
        }));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[test]
    fn test_adaptive_chunk_size_scales_for_wide_tables() {
        assert_eq!(crate::sqlite::adaptive_chunk_size(0), 500);
        assert_eq!(crate::sqlite::adaptive_chunk_size(5), 500);
        assert_eq!(crate::sqlite::adaptive_chunk_size(10), 500);
        assert_eq!(crate::sqlite::adaptive_chunk_size(76), 78);
        assert_eq!(crate::sqlite::adaptive_chunk_size(300), 25);
    }

    #[test]
    fn test_classify_tx_statement_with_comments() {
        assert_eq!(classify_tx_statement("BEGIN;"), TxStatementKind::Begin);
        assert_eq!(
            classify_tx_statement("-- comment\nSTART TRANSACTION;"),
            TxStatementKind::Begin
        );
        assert_eq!(classify_tx_statement("/* x */ COMMIT;"), TxStatementKind::Commit);
        assert_eq!(classify_tx_statement("ROLLBACK;"), TxStatementKind::Rollback);
        assert_eq!(
            classify_tx_statement("ROLLBACK TO sp1;"),
            TxStatementKind::Other
        );
        assert_eq!(
            classify_tx_statement("SELECT 1;"),
            TxStatementKind::Other
        );
    }

    #[tokio::test]
    async fn test_sqlite_foreign_keys_routines_and_acid_transactions() {
        let tmp = std::env::temp_dir().join(format!(
            "pacergrip_acid_fk_{}.db",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        // 1. Foreign keys on `orders` -> `customers(id)`
        let fks = backend.list_foreign_keys("main", "orders").await.unwrap();
        assert!(fks.iter().any(|fk| {
            fk.column_name == "customer_id"
                && fk.referenced_table == "customers"
                && fk.referenced_column == "id"
        }));

        // 2. Create a trigger and verify `list_routines`
        let (tx_trig, _) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "CREATE TRIGGER trg_customers_touch AFTER UPDATE ON customers BEGIN SELECT 1; END;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_trig,
            )
            .await
            .unwrap();
        let routines = backend.list_routines("main").await.unwrap();
        assert!(routines
            .iter()
            .any(|r| r.name == "trg_customers_touch" && r.kind == "TRIGGER"));

        // 3. ACID manual transaction mode: insert -> visible -> rollback -> gone -> insert -> commit -> persists
        let st = backend.set_manual_transaction(true).await.unwrap();
        assert!(st.supported && st.manual_mode && !st.in_transaction);

        let (tx_ins, _) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "INSERT INTO customers (full_name, email, tier, country, created_at) VALUES ('Temp Tx User', 'temp@tx.local', 'VIP', 'CN', '2026-11-25');".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ins,
            )
            .await
            .unwrap();

        let st_mid = backend.transaction_status().await.unwrap();
        assert!(st_mid.in_transaction);
        assert_eq!(st_mid.pending_statements, 1);

        // Visible inside the same transaction
        let (tx_sel1, mut rx_sel1) = mpsc::channel(4);
        let sum1 = backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "SELECT * FROM customers WHERE email = 'temp@tx.local';".to_string(),
                    limit: Some(10),
                    query_id: None,
                    timeout_sec: None,
                },
                tx_sel1,
            )
            .await
            .unwrap();
        assert_eq!(sum1.total_rows, 1);
        let _ = rx_sel1.recv().await;

        // Rollback removes it
        let st_rb = backend.rollback_transaction().await.unwrap();
        assert!(!st_rb.in_transaction && st_rb.pending_statements == 0);

        let (tx_sel2, _rx_sel2) = mpsc::channel(4);
        let sum2 = backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "SELECT * FROM customers WHERE email = 'temp@tx.local';".to_string(),
                    limit: Some(10),
                    query_id: None,
                    timeout_sec: None,
                },
                tx_sel2,
            )
            .await
            .unwrap();
        assert_eq!(sum2.total_rows, 0);

        // Re-insert and commit -> persists
        let (tx_ins2, _) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "INSERT INTO customers (full_name, email, tier, country, created_at) VALUES ('Committed User', 'committed@tx.local', 'VIP', 'CN', '2026-11-25');".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ins2,
            )
            .await
            .unwrap();
        let st_cm = backend.commit_transaction().await.unwrap();
        assert!(!st_cm.in_transaction && st_cm.pending_statements == 0);

        let (tx_sel3, _) = mpsc::channel(4);
        let sum3 = backend
            .execute_query(
                QueryReq {
                    database: Some("main".to_string()),
                    sql: "SELECT * FROM customers WHERE email = 'committed@tx.local';".to_string(),
                    limit: Some(10),
                    query_id: None,
                    timeout_sec: None,
                },
                tx_sel3,
            )
            .await
            .unwrap();
        assert_eq!(sum3.total_rows, 1);

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_sqlite_streaming_limit_and_exact_chunk_boundary() {
        let tmp = std::env::temp_dir().join(format!(
            "pacergrip_stream_exact_{}.db",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        let (tx_ddl, _) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "CREATE TABLE items_exact (id INTEGER PRIMARY KEY, label TEXT);"
                        .to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ddl,
            )
            .await
            .unwrap();

        let (tx_ins, _) = mpsc::channel(4);
        let ins_sum = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM cnt WHERE x < 500) \
                          INSERT INTO items_exact SELECT x, 'item-' || x FROM cnt;"
                        .to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_ins,
            )
            .await
            .unwrap();
        assert_eq!(ins_sum.affected_rows, Some(500));

        // 1. Exact 500-row boundary
        let (tx_exact, mut rx_exact) = mpsc::channel(8);
        let sum_exact = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT id, label FROM items_exact ORDER BY id;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_exact,
            )
            .await
            .unwrap();
        assert!(sum_exact.success);
        assert_eq!(sum_exact.total_rows, 500);
        let mut exact_chunks = Vec::new();
        while let Some(c) = rx_exact.recv().await {
            exact_chunks.push(c);
        }
        let exact_rows: usize = exact_chunks.iter().map(|c| c.rows.len()).sum();
        assert_eq!(exact_rows, 500);
        assert_eq!(exact_chunks[0].columns, vec!["id", "label"]);
        assert!(exact_chunks.last().is_some_and(|c| c.is_last));

        // 2. Early limit truncation stops stream cleanly and leaves backend healthy
        let (tx_lim, mut rx_lim) = mpsc::channel(8);
        let sum_lim = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT id, label FROM items_exact ORDER BY id;".to_string(),
                    limit: Some(120),
                    query_id: Some("test-lim-q1".to_string()),
                    timeout_sec: None,
                },
                tx_lim,
            )
            .await
            .unwrap();
        assert!(sum_lim.success);
        assert_eq!(sum_lim.total_rows, 120);
        let mut lim_rows = 0usize;
        while let Some(c) = rx_lim.recv().await {
            lim_rows += c.rows.len();
        }
        assert_eq!(lim_rows, 120);

        let (tx_after, mut rx_after) = mpsc::channel(4);
        let sum_after = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT COUNT(*) AS cnt FROM items_exact;".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx_after,
            )
            .await
            .unwrap();
        assert_eq!(sum_after.total_rows, 1);
        let chunk_after = rx_after.recv().await.unwrap();
        assert_eq!(chunk_after.rows[0]["cnt"], serde_json::json!(500));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[test]
    fn test_resolve_pool_limits_defaults_and_single_session() {
        let (max_c, idle, test_acquire) = resolve_pool_limits(None);
        assert_eq!(max_c, 6);
        assert_eq!(idle, Some(Duration::from_secs(180)));
        assert!(test_acquire);

        let single = ConnectionOptionsConfig {
            single_session_mode: true,
            auto_disconnect_enabled: true,
            auto_disconnect_sec: Some(45),
            keep_alive_enabled: false,
            ..Default::default()
        };
        let (s_max, s_idle, s_test) = resolve_pool_limits(Some(&single));
        assert_eq!(s_max, 1);
        assert_eq!(s_idle, Some(Duration::from_secs(45)));
        assert!(s_test);
    }

    #[test]
    fn test_r6_time_zone_validation_and_startup_script_gate() {
        assert_eq!(validate_time_zone("+08:00").unwrap(), "+08:00");
        assert_eq!(validate_time_zone("Asia/Shanghai").unwrap(), "Asia/Shanghai");
        assert_eq!(validate_time_zone("UTC").unwrap(), "UTC");
        assert!(validate_time_zone("UTC'; DROP TABLE users;--").is_err());
        assert!(validate_time_zone(r"UTC\'; DROP TABLE users").is_err());
        assert!(validate_time_zone("Asia/Shanghai -- comment").is_err());
        assert!(validate_time_zone("Asia/Shanghai; SELECT 1").is_err());

        let evil_tz = ConnectionOptionsConfig {
            time_zone: Some("UTC'; DROP TABLE x; --".to_string()),
            ..Default::default()
        };
        assert!(build_connection_init_stmts(
            Some(&evil_tz),
            Some("SET time_zone = "),
            &DbEngineType::MySql,
            false
        )
        .is_err());

        let mutating_startup = ConnectionOptionsConfig {
            startup_script: Some("DELETE FROM audit_logs;".to_string()),
            ..Default::default()
        };
        assert!(matches!(
            build_connection_init_stmts(
                Some(&mutating_startup),
                Some("SET time_zone = "),
                &DbEngineType::MySql,
                true
            ),
            Err(CoreError::PermissionDenied(_))
        ));

        let unparseable_startup = ConnectionOptionsConfig {
            startup_script: Some("/* unclosed comment".to_string()),
            ..Default::default()
        };
        assert!(matches!(
            build_connection_init_stmts(
                Some(&unparseable_startup),
                Some("SET time_zone = "),
                &DbEngineType::MySql,
                true
            ),
            Err(CoreError::PermissionDenied(_))
        ));

        let readonly_startup = ConnectionOptionsConfig {
            time_zone: Some("+08:00".to_string()),
            startup_script: Some("SELECT 1;".to_string()),
            ..Default::default()
        };
        let stmts = build_connection_init_stmts(
            Some(&readonly_startup),
            Some("SET time_zone = "),
            &DbEngineType::MySql,
            true,
        )
        .unwrap();
        assert_eq!(stmts, vec!["SET time_zone = '+08:00'", "SELECT 1"]);
    }

    #[tokio::test]
    async fn test_r13_sqlite_catalog_skips_count_star_full_scans() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_r13_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();
        let backend = connect_direct(&sqlite_config(&tmp, true), None)
            .await
            .unwrap();

        let dbs = backend.list_databases().await.unwrap();
        let main_db = dbs.iter().find(|d| d.name == "main").unwrap();
        assert!(main_db.table_count.unwrap_or(0) >= 2);

        let tables = backend.list_tables("main").await.unwrap();
        assert!(!tables.is_empty());
        assert!(
            tables.iter().all(|t| t.estimated_rows.is_none()),
            "list_tables must not run full-table SELECT COUNT(*) scans"
        );

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_r14_sqlite_manual_tx_error_rolls_back_and_closes_dirty_conn() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_r14_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let mut cfg = sqlite_config(&tmp, false);
        cfg.options = Some(ConnectionOptionsConfig {
            single_session_mode: true,
            transaction_control: Some("manual".to_string()),
            ..Default::default()
        });
        let backend = connect_direct(&cfg, None).await.unwrap();

        let (tx1, _rx1) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "INSERT INTO customers (full_name, email, country, tier, created_at) VALUES ('Ghost', 'ghost@r14.test', 'US', 'FREE', '2026-01-01 00:00:00');".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx1,
            )
            .await
            .unwrap();
        assert!(backend.transaction_status().await.unwrap().in_transaction);

        // Trigger a statement failure inside the open transaction.
        let (tx2, _rx2) = mpsc::channel(4);
        let err = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "INSERT INTO non_existent_table_r14 VALUES (1);".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx2,
            )
            .await;
        assert!(err.is_err());
        assert!(!backend.transaction_status().await.unwrap().in_transaction);

        // Subsequent query on the same pool must NOT see the uncommitted Ghost row or a locked tx.
        let (tx3, mut rx3) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT COUNT(*) AS cnt FROM customers WHERE email = 'ghost@r14.test';".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx3,
            )
            .await
            .unwrap();
        let chunk = rx3.recv().await.unwrap();
        assert_eq!(chunk.rows[0]["cnt"], serde_json::json!(0));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }

    #[tokio::test]
    async fn test_r12_redis_cancel_drops_desynced_connection_and_reconnects_cleanly() {
        use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        let server = tokio::spawn(async move {
            loop {
                let Ok((sock, _)) = listener.accept().await else {
                    break;
                };
                tokio::spawn(async move {
                    let (rd, mut wr) = sock.into_split();
                    let mut reader = BufReader::new(rd);
                    loop {
                        let mut line = String::new();
                        if reader.read_line(&mut line).await.unwrap_or(0) == 0 {
                            break;
                        }
                        let Some(count_str) = line.trim().strip_prefix('*') else {
                            break;
                        };
                        let Ok(argc) = count_str.parse::<usize>() else {
                            break;
                        };
                        let mut args = Vec::with_capacity(argc);
                        for _ in 0..argc {
                            let mut len_line = String::new();
                            if reader.read_line(&mut len_line).await.unwrap_or(0) == 0 {
                                return;
                            }
                            let mut val_line = String::new();
                            if reader.read_line(&mut val_line).await.unwrap_or(0) == 0 {
                                return;
                            }
                            args.push(val_line.trim_end_matches(&['\r', '\n'][..]).to_string());
                        }
                        if args.first().map(|s| s.to_ascii_uppercase()).as_deref() == Some("GET")
                            && args.get(1).map(String::as_str) == Some("slow_key")
                        {
                            // Delay reply so client cancels mid-flight, then emit a stale value.
                            tokio::time::sleep(Duration::from_millis(250)).await;
                            let _ = wr.write_all(b"$11\r\nstale_reply\r\n").await;
                        } else if args.first().map(|s| s.to_ascii_uppercase()).as_deref()
                            == Some("GET")
                            && args.get(1).map(String::as_str) == Some("fresh_key")
                        {
                            let _ = wr.write_all(b"$11\r\nfresh_reply\r\n").await;
                        } else {
                            let _ = wr.write_all(b"+PONG\r\n").await;
                        }
                    }
                });
            }
        });

        let cfg = DirectConfig {
            db_type: DbEngineType::Redis,
            host: Some("127.0.0.1".to_string()),
            port: Some(addr.port()),
            database: Some("0".to_string()),
            jdbc_url: format!("redis://127.0.0.1:{}/0", addr.port()),
            driver_ref: None,
            driver_class: None,
            username: None,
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
        let backend = RedisBackend::connect(&cfg, None).await.unwrap();

        // Start a slow Redis query and cancel its future mid-flight.
        let (tx1, _rx1) = mpsc::channel(4);
        let cancelled = tokio::time::timeout(
            Duration::from_millis(40),
            backend.execute_query(
                QueryReq {
                    database: None,
                    sql: "GET slow_key".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx1,
            ),
        )
        .await;
        assert!(cancelled.is_err(), "first query should be cancelled mid-flight");

        // Wait past the server's stale reply window, then run a fresh query.
        tokio::time::sleep(Duration::from_millis(300)).await;
        let (tx2, mut rx2) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "GET fresh_key".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx2,
            )
            .await
            .unwrap();
        let chunk = rx2.recv().await.unwrap();
        assert_eq!(chunk.rows[0]["result"], serde_json::json!("fresh_reply"));

        server.abort();
    }

    #[tokio::test]
    async fn test_rm7_sqlite_early_stop_cleans_up_non_tx_and_preserves_active_tx() {
        let tmp = std::env::temp_dir().join(format!("pacergrip_rm7_{}.db", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        create_demo_sqlite_db(&tmp).await.unwrap();

        let backend = connect_direct(&sqlite_config(&tmp, false), None)
            .await
            .unwrap();

        // Enable manual transaction mode, run an early-stopped SELECT *before* starting a tx.
        backend.set_manual_transaction(true).await.unwrap();
        let (tx0, mut rx0) = mpsc::channel(4);
        let sum0 = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT * FROM customers;".to_string(),
                    limit: Some(1),
                    query_id: None,
                    timeout_sec: None,
                },
                tx0,
            )
            .await
            .unwrap();
        assert_eq!(sum0.total_rows, 1);
        while rx0.recv().await.is_some() {}
        let st0 = backend.transaction_status().await.unwrap();
        assert!(!st0.in_transaction);

        // Now start a manual tx via INSERT, then run an early-stopped SELECT inside the tx.
        let (tx1, _rx1) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "INSERT INTO customers (full_name, email, tier, country, created_at) VALUES ('RM7 Test', 'rm7@example.com', 'VIP', 'CN', '2026-06-01');".to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx1,
            )
            .await
            .unwrap();
        let st1 = backend.transaction_status().await.unwrap();
        assert!(st1.in_transaction);
        assert_eq!(st1.pending_statements, 1);

        let (tx2, mut rx2) = mpsc::channel(4);
        let sum2 = backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT * FROM customers;".to_string(),
                    limit: Some(2),
                    query_id: None,
                    timeout_sec: None,
                },
                tx2,
            )
            .await
            .unwrap();
        assert_eq!(sum2.total_rows, 2);
        assert!(sum2.error_message.is_none());
        while rx2.recv().await.is_some() {}

        // Transaction must still be active and cleanly committable after early-stopped SELECT.
        let st2 = backend.transaction_status().await.unwrap();
        assert!(st2.in_transaction);
        backend.commit_transaction().await.unwrap();

        let (tx3, mut rx3) = mpsc::channel(4);
        backend
            .execute_query(
                QueryReq {
                    database: None,
                    sql: "SELECT COUNT(*) AS cnt FROM customers WHERE email = 'rm7@example.com';"
                        .to_string(),
                    limit: None,
                    query_id: None,
                    timeout_sec: None,
                },
                tx3,
            )
            .await
            .unwrap();
        let c3 = rx3.recv().await.unwrap();
        assert_eq!(c3.rows[0]["cnt"], serde_json::json!(1));

        drop(backend);
        let _ = std::fs::remove_file(&tmp);
    }
}
