use std::collections::{BTreeMap, HashSet};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::RwLock;
use std::time::Duration;

use chrono::{DateTime, Local};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use pacer_core::{write_atomic_restricted_file, CoreError, CoreResult, DbEngineType};

pub const LOCAL_DRIVERS_CONFIG_FILE: &str = "local_drivers.json";
pub const DEFAULT_LOCAL_DRIVERS_SUBDIR: &str = "drivers";
pub const MAX_LOCAL_DRIVER_JAR_BYTES: u64 = 128 * 1024 * 1024;

const MANAGED_ENGINES: &[(&str, &str, bool)] = &[
    ("mysql", "MySQL", true),
    ("mariadb", "MariaDB", true),
    ("tidb", "TiDB", true),
    ("oceanbase", "OceanBase", true),
    ("postgresql", "PostgreSQL", true),
    ("opengauss", "openGauss", true),
    ("kingbase", "人大金仓 (Kingbase)", true),
    ("oracle", "Oracle", false),
    ("dameng", "达梦 (DM8)", false),
    ("sqlserver", "SQL Server", true),
    ("clickhouse", "ClickHouse", true),
    ("db2", "IBM Db2", false),
    ("trino", "Trino", false),
];

const WELL_KNOWN_DRIVER_CLASSES: &[(&str, &str)] = &[
    ("oracle/jdbc/OracleDriver.class", "oracle.jdbc.OracleDriver"),
    (
        "oracle/jdbc/driver/OracleDriver.class",
        "oracle.jdbc.driver.OracleDriver",
    ),
    ("dm/jdbc/driver/DmDriver.class", "dm.jdbc.driver.DmDriver"),
    ("com/kingbase8/Driver.class", "com.kingbase8.Driver"),
    ("org/opengauss/Driver.class", "org.opengauss.Driver"),
    (
        "com/huawei/gauss200/jdbc/Driver.class",
        "com.huawei.gauss200.jdbc.Driver",
    ),
    ("com/mysql/cj/jdbc/Driver.class", "com.mysql.cj.jdbc.Driver"),
    ("com/mysql/jdbc/Driver.class", "com.mysql.jdbc.Driver"),
    ("org/mariadb/jdbc/Driver.class", "org.mariadb.jdbc.Driver"),
    ("com/oceanbase/jdbc/Driver.class", "com.oceanbase.jdbc.Driver"),
    ("org/postgresql/Driver.class", "org.postgresql.Driver"),
    (
        "com/microsoft/sqlserver/jdbc/SQLServerDriver.class",
        "com.microsoft.sqlserver.jdbc.SQLServerDriver",
    ),
    (
        "net/sourceforge/jtds/jdbc/Driver.class",
        "net.sourceforge.jtds.jdbc.Driver",
    ),
    (
        "com/clickhouse/jdbc/ClickHouseDriver.class",
        "com.clickhouse.jdbc.ClickHouseDriver",
    ),
    (
        "ru/yandex/clickhouse/ClickHouseDriver.class",
        "ru.yandex.clickhouse.ClickHouseDriver",
    ),
    ("com/ibm/db2/jcc/DB2Driver.class", "com.ibm.db2.jcc.DB2Driver"),
    ("io/trino/jdbc/TrinoDriver.class", "io.trino.jdbc.TrinoDriver"),
    ("org/sqlite/JDBC.class", "org.sqlite.JDBC"),
];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadableJdbcDriverDto {
    pub key: String,
    pub name: String,
    pub engine: String,
    pub driver_class: String,
    pub version: String,
    pub file_name: String,
    pub primary_url: String,
    pub fallback_url: String,
    pub installed: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DownloadedJdbcDriverResultDto {
    pub file_name: String,
    pub sha256: String,
    pub bytes: u64,
    pub bound_engine: String,
}

struct OfficialJdbcDriverSpec {
    key: &'static str,
    name: &'static str,
    engine: &'static str,
    driver_class: &'static str,
    version: &'static str,
    file_name: &'static str,
    maven_path: &'static str,
}

const ALIYUN_MAVEN_PUBLIC: &str = "https://maven.aliyun.com/repository/public";
const MAVEN_CENTRAL_PUBLIC: &str = "https://repo1.maven.org/maven2";

const OFFICIAL_JDBC_CATALOG: &[OfficialJdbcDriverSpec] = &[
    OfficialJdbcDriverSpec {
        key: "oracle",
        name: "Oracle Database JDBC (ojdbc11)",
        engine: "oracle",
        driver_class: "oracle.jdbc.OracleDriver",
        version: "23.4.0.24.05",
        file_name: "ojdbc11-23.4.0.24.05.jar",
        maven_path: "com/oracle/database/jdbc/ojdbc11/23.4.0.24.05/ojdbc11-23.4.0.24.05.jar",
    },
    OfficialJdbcDriverSpec {
        key: "dameng",
        name: "达梦数据库 DM8 JDBC (DmJdbcDriver18)",
        engine: "dameng",
        driver_class: "dm.jdbc.driver.DmDriver",
        version: "8.1.3.140",
        file_name: "DmJdbcDriver18-8.1.3.140.jar",
        maven_path: "com/dameng/DmJdbcDriver18/8.1.3.140/DmJdbcDriver18-8.1.3.140.jar",
    },
    OfficialJdbcDriverSpec {
        key: "oceanbase",
        name: "OceanBase 官方 JDBC (oceanbase-client)",
        engine: "oceanbase",
        driver_class: "com.oceanbase.jdbc.Driver",
        version: "2.4.11",
        file_name: "oceanbase-client-2.4.11.jar",
        maven_path: "com/oceanbase/oceanbase-client/2.4.11/oceanbase-client-2.4.11.jar",
    },
    OfficialJdbcDriverSpec {
        key: "postgresql",
        name: "PostgreSQL 官方 JDBC (pgjdbc)",
        engine: "postgresql",
        driver_class: "org.postgresql.Driver",
        version: "42.7.4",
        file_name: "postgresql-42.7.4.jar",
        maven_path: "org/postgresql/postgresql/42.7.4/postgresql-42.7.4.jar",
    },
    OfficialJdbcDriverSpec {
        key: "clickhouse",
        name: "ClickHouse 官方 JDBC (clickhouse-jdbc)",
        engine: "clickhouse",
        driver_class: "com.clickhouse.jdbc.ClickHouseDriver",
        version: "0.7.1",
        file_name: "clickhouse-jdbc-0.7.1-all.jar",
        maven_path: "com/clickhouse/clickhouse-jdbc/0.7.1/clickhouse-jdbc-0.7.1-all.jar",
    },
    OfficialJdbcDriverSpec {
        key: "db2",
        name: "IBM Db2 官方 JDBC (jcc)",
        engine: "db2",
        driver_class: "com.ibm.db2.jcc.DB2Driver",
        version: "11.5.9.0",
        file_name: "jcc-11.5.9.0.jar",
        maven_path: "com/ibm/db2/jcc/11.5.9.0/jcc-11.5.9.0.jar",
    },
    OfficialJdbcDriverSpec {
        key: "trino",
        name: "Trino 官方 JDBC (trino-jdbc)",
        engine: "trino",
        driver_class: "io.trino.jdbc.TrinoDriver",
        version: "466",
        file_name: "trino-jdbc-466.jar",
        maven_path: "io/trino/trino-jdbc/466/trino-jdbc-466.jar",
    },
    OfficialJdbcDriverSpec {
        key: "mysql",
        name: "MySQL / Doris / StarRocks 官方 JDBC (mysql-connector-j)",
        engine: "mysql",
        driver_class: "com.mysql.cj.jdbc.Driver",
        version: "9.1.0",
        file_name: "mysql-connector-j-9.1.0.jar",
        maven_path: "com/mysql/mysql-connector-j/9.1.0/mysql-connector-j-9.1.0.jar",
    },
];

/// Returns the curated catalog of official JDBC drivers with domestic mirror + Maven Central URLs.
pub fn official_jdbc_driver_catalog() -> Vec<DownloadableJdbcDriverDto> {
    OFFICIAL_JDBC_CATALOG
        .iter()
        .map(|spec| DownloadableJdbcDriverDto {
            key: spec.key.to_string(),
            name: spec.name.to_string(),
            engine: spec.engine.to_string(),
            driver_class: spec.driver_class.to_string(),
            version: spec.version.to_string(),
            file_name: spec.file_name.to_string(),
            primary_url: format!("{ALIYUN_MAVEN_PUBLIC}/{}", spec.maven_path),
            fallback_url: format!("{MAVEN_CENTRAL_PUBLIC}/{}", spec.maven_path),
            installed: false,
        })
        .collect()
}

/// Validates downloaded JAR bytes: verifies non-empty size <= 128 MB and `PK\x03\x04` header,
/// returning the lowercase SHA-256 hex digest.
pub fn validate_downloaded_jar_bytes(bytes: &[u8], file_name: &str) -> CoreResult<String> {
    if bytes.len() < 4 {
        return Err(CoreError::InvalidConfig(format!(
            "下载的驱动包文件不完整 ({file_name})"
        )));
    }
    if (bytes.len() as u64) > MAX_LOCAL_DRIVER_JAR_BYTES {
        let mb = bytes.len() as f64 / (1024.0 * 1024.0);
        return Err(CoreError::InvalidConfig(format!(
            "下载的驱动包体积超过 128 MB 安全上限 ({mb:.1} MB): {file_name}"
        )));
    }
    if bytes[..4] != [0x50, 0x4B, 0x03, 0x04] {
        return Err(CoreError::InvalidConfig(format!(
            "下载的驱动包不是有效的 JAR/ZIP 归档格式（缺少 PK 文件头）: {file_name}"
        )));
    }
    let mut hasher = Sha256::new();
    hasher.update(bytes);
    Ok(encode_hex_lower(&hasher.finalize()))
}

async fn download_jar_with_limit(
    client: &reqwest::Client,
    url: &str,
    file_name: &str,
) -> Result<Vec<u8>, String> {
    let mut resp = client
        .get(url)
        .send()
        .await
        .map_err(|e| format!("网络请求失败: {e}"))?;
    if !resp.status().is_success() {
        return Err(format!("HTTP 状态码异常: {}", resp.status()));
    }
    if let Some(len) = resp.content_length() {
        if len > MAX_LOCAL_DRIVER_JAR_BYTES {
            return Err(format!(
                "远端驱动包体积超限 ({:.1} MB > 128 MB): {file_name}",
                len as f64 / (1024.0 * 1024.0)
            ));
        }
    }
    let cap = resp
        .content_length()
        .map(|l| (l as usize).min(16 * 1024 * 1024))
        .unwrap_or(256 * 1024);
    let mut buf = Vec::with_capacity(cap);
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| format!("读取下载数据流失败: {e}"))?
    {
        if (buf.len() as u64).saturating_add(chunk.len() as u64) > MAX_LOCAL_DRIVER_JAR_BYTES {
            return Err(format!(
                "驱动包下载字节数超过 128 MB 安全上限: {file_name}"
            ));
        }
        buf.extend_from_slice(&chunk);
    }
    if buf.len() < 4 || buf[..4] != [0x50, 0x4B, 0x03, 0x04] {
        return Err(format!(
            "下载内容不是合法的 JAR/ZIP 归档（缺少 PK 文件头）: {file_name}"
        ));
    }
    Ok(buf)
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalOdbcDriverDto {
    pub name: String,
    pub platform: String,
    #[serde(default)]
    pub attributes: BTreeMap<String, String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalOdbcDsnDto {
    pub name: String,
    pub driver: Option<String>,
    pub scope: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriverEnvDto {
    pub java_available: bool,
    pub javac_available: bool,
    pub java_executable: Option<String>,
    pub java_version: Option<String>,
    pub custom_java_home: Option<String>,
    pub odbc_bridge_available: bool,
    pub odbc_bridge_kind: String,
    pub odbc_drivers: Vec<LocalOdbcDriverDto>,
    pub odbc_dsns: Vec<LocalOdbcDsnDto>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDetectedJdbcDriverDto {
    pub class_name: String,
    pub inferred_db_types: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriverJarDto {
    pub file_name: String,
    pub full_path: String,
    pub size_bytes: u64,
    pub sha256: String,
    pub modified_at: String,
    pub manifest_version: Option<String>,
    pub detected_drivers: Vec<LocalDetectedJdbcDriverDto>,
    pub bound_db_types: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriverEngineBindingDto {
    pub db_type: String,
    pub display_name: String,
    pub has_builtin_direct: bool,
    pub mode: String,
    pub jar_file_name: Option<String>,
    pub driver_class_name: Option<String>,
    pub odbc_driver_name: Option<String>,
    pub odbc_connection_string: Option<String>,
    pub status: String,
    pub status_message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriverOverviewDto {
    pub drivers_dir: String,
    pub is_custom_dir: bool,
    pub env: LocalDriverEnvDto,
    pub jars: Vec<LocalDriverJarDto>,
    pub engines: Vec<LocalDriverEngineBindingDto>,
    pub last_scanned_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriverTestResultDto {
    pub success: bool,
    pub mode: String,
    pub db_type: String,
    pub driver_info: Option<String>,
    pub server_version: Option<String>,
    pub latency_ms: u64,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalEngineDriverBinding {
    pub mode: String,
    #[serde(default)]
    pub jar_file_name: Option<String>,
    #[serde(default)]
    pub driver_class_name: Option<String>,
    #[serde(default)]
    pub odbc_driver_name: Option<String>,
    #[serde(default)]
    pub odbc_connection_string: Option<String>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDriversPersistedConfig {
    #[serde(default)]
    pub custom_drivers_dir: Option<String>,
    #[serde(default)]
    pub custom_java_home: Option<String>,
    #[serde(default)]
    pub bindings: BTreeMap<String, LocalEngineDriverBinding>,
}

struct RegistryInner {
    config: LocalDriversPersistedConfig,
    cached_env: Option<LocalDriverEnvDto>,
    last_scanned_at: String,
}

pub struct LocalDriverRegistry {
    storage_dir: PathBuf,
    inner: RwLock<RegistryInner>,
}

#[cfg(target_os = "windows")]
pub(crate) fn configure_hidden_command(cmd: &mut Command) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
pub(crate) fn configure_hidden_command(_cmd: &mut Command) {}

pub fn normalize_local_db_type(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    let low = trimmed.to_ascii_lowercase();
    if low == "db2" || low == "ibm_db2" || low == "ibmdb2" {
        return Some("db2".to_string());
    }
    if low == "trino" || low == "presto" {
        return Some("trino".to_string());
    }
    if low == "doris" || low == "starrocks" {
        return Some("mysql".to_string());
    }
    let parsed = DbEngineType::from_str_loose(trimmed);
    match parsed {
        DbEngineType::Unknown(_) => None,
        other => Some(other.as_pacer_db_type().to_string()),
    }
}

pub fn display_path_string(path: &Path) -> String {
    let s = path.to_string_lossy().replace('\\', "/");
    if let Some(rest) = s.strip_prefix("//?/UNC/") {
        format!("//{rest}")
    } else if let Some(rest) = s.strip_prefix("//?/") {
        rest.to_string()
    } else {
        s
    }
}

/// Validates a single-segment `.jar` filename, rejecting traversal, directory separators,
/// control characters, hidden dotfiles, and shell metacharacters.
pub fn validate_safe_jar_file_name(raw: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 200 {
        return Err(CoreError::InvalidConfig(
            "驱动包文件名不能为空且长度不能超过 200 个字符".to_string(),
        ));
    }
    if trimmed.starts_with('.') || trimmed.ends_with('.') || trimmed.contains("..") {
        return Err(CoreError::InvalidConfig(format!(
            "非法的驱动包文件名（禁止包含相对路径或隐藏前缀）: {trimmed}"
        )));
    }
    if trimmed.contains(['/', '\\', ':', '\0'])
        || trimmed.chars().any(|c| {
            c.is_control()
                || matches!(
                    c,
                    ';' | '|' | '&' | '$' | '<' | '>' | '\'' | '"' | '`' | '*' | '?'
                )
        })
    {
        return Err(CoreError::InvalidConfig(format!(
            "非法的驱动包文件名（包含禁止的字符或路径分隔符）: {trimmed}"
        )));
    }
    if !trimmed.to_ascii_lowercase().ends_with(".jar") {
        return Err(CoreError::InvalidConfig(format!(
            "仅支持 .jar 格式的数据库驱动包: {trimmed}"
        )));
    }
    Ok(trimmed.to_string())
}

pub fn validate_driver_class_name(raw: &str) -> CoreResult<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return Err(CoreError::InvalidConfig(
            "JDBC 驱动类名不能为空且长度不能超过 256 个字符".to_string(),
        ));
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'$'))
        || trimmed.starts_with('.')
        || trimmed.ends_with('.')
        || trimmed.contains("..")
    {
        return Err(CoreError::InvalidConfig(format!(
            "非法的 JDBC 驱动类名: {trimmed}"
        )));
    }
    Ok(trimmed.to_string())
}

fn push_unique_db_type(out: &mut Vec<String>, k: &str) {
    if !out.iter().any(|existing| existing == k) {
        out.push(k.to_string());
    }
}

pub fn infer_db_types_for_driver(class_name: &str, file_name: &str) -> Vec<String> {
    let cls = class_name.trim().to_ascii_lowercase();
    let mut out = Vec::new();

    if cls.starts_with("oracle.jdbc.") || cls.contains("oracledriver") {
        push_unique_db_type(&mut out, "oracle");
    } else if cls.starts_with("dm.jdbc.") || cls.contains("dmdriver") {
        push_unique_db_type(&mut out, "dameng");
    } else if cls.starts_with("com.kingbase") || cls.contains("kingbase") {
        push_unique_db_type(&mut out, "kingbase");
    } else if cls.starts_with("org.opengauss.") || cls.contains("gauss") {
        push_unique_db_type(&mut out, "opengauss");
    } else if cls.starts_with("com.oceanbase.") || cls.contains("oceanbase") {
        push_unique_db_type(&mut out, "oceanbase");
    } else if cls.starts_with("org.mariadb.") || cls.contains("mariadb") {
        push_unique_db_type(&mut out, "mariadb");
        push_unique_db_type(&mut out, "mysql");
    } else if cls.starts_with("com.mysql.") || cls.contains("mysql") {
        push_unique_db_type(&mut out, "mysql");
        push_unique_db_type(&mut out, "tidb");
        push_unique_db_type(&mut out, "oceanbase");
        push_unique_db_type(&mut out, "mariadb");
    } else if cls.starts_with("org.postgresql.") || cls.contains("postgres") {
        push_unique_db_type(&mut out, "postgresql");
        push_unique_db_type(&mut out, "opengauss");
        push_unique_db_type(&mut out, "kingbase");
    } else if cls.starts_with("com.microsoft.sqlserver.")
        || cls.starts_with("net.sourceforge.jtds.")
        || cls.contains("sqlserver")
    {
        push_unique_db_type(&mut out, "sqlserver");
    } else if cls.starts_with("com.clickhouse.")
        || cls.starts_with("ru.yandex.clickhouse.")
        || cls.contains("clickhouse")
    {
        push_unique_db_type(&mut out, "clickhouse");
    } else if cls.starts_with("com.ibm.db2.") || cls.contains("db2driver") {
        push_unique_db_type(&mut out, "db2");
    } else if cls.starts_with("io.trino.") || cls.contains("trinodriver") {
        push_unique_db_type(&mut out, "trino");
    } else if cls.starts_with("org.sqlite.") {
        push_unique_db_type(&mut out, "sqlite");
    }

    if out.is_empty() {
        let fname = file_name.to_ascii_lowercase();
        if fname.contains("ojdbc") || fname.contains("oracle") {
            push_unique_db_type(&mut out, "oracle");
        } else if fname.contains("dmjdbc") || fname.contains("dameng") {
            push_unique_db_type(&mut out, "dameng");
        } else if fname.contains("kingbase") {
            push_unique_db_type(&mut out, "kingbase");
        } else if fname.contains("opengauss") || fname.contains("gauss") {
            push_unique_db_type(&mut out, "opengauss");
        } else if fname.contains("oceanbase") {
            push_unique_db_type(&mut out, "oceanbase");
        } else if fname.contains("mariadb") {
            push_unique_db_type(&mut out, "mariadb");
            push_unique_db_type(&mut out, "mysql");
        } else if fname.contains("mysql") {
            push_unique_db_type(&mut out, "mysql");
            push_unique_db_type(&mut out, "tidb");
        } else if fname.contains("postgresql") || fname.contains("postgres") {
            push_unique_db_type(&mut out, "postgresql");
        } else if fname.contains("mssql") || fname.contains("sqlserver") || fname.contains("jtds") {
            push_unique_db_type(&mut out, "sqlserver");
        } else if fname.contains("clickhouse") {
            push_unique_db_type(&mut out, "clickhouse");
        } else if fname.contains("jcc") || fname.contains("db2") {
            push_unique_db_type(&mut out, "db2");
        } else if fname.contains("trino") {
            push_unique_db_type(&mut out, "trino");
        }
    }

    out
}

fn parse_manifest_version(manifest_text: &str) -> Option<String> {
    let mut logical_lines: Vec<String> = Vec::new();
    for raw_line in manifest_text.lines() {
        let line = raw_line.trim_end_matches('\r');
        if let Some(cont) = line.strip_prefix(' ') {
            if let Some(last) = logical_lines.last_mut() {
                last.push_str(cont);
            }
        } else if !line.trim().is_empty() {
            logical_lines.push(line.to_string());
        }
    }

    let mut impl_ver: Option<String> = None;
    let mut bundle_ver: Option<String> = None;
    let mut spec_ver: Option<String> = None;

    for line in logical_lines {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim();
            let val = v.trim();
            if val.is_empty() {
                continue;
            }
            if key.eq_ignore_ascii_case("Implementation-Version") && impl_ver.is_none() {
                impl_ver = Some(val.to_string());
            } else if key.eq_ignore_ascii_case("Bundle-Version") && bundle_ver.is_none() {
                bundle_ver = Some(val.to_string());
            } else if key.eq_ignore_ascii_case("Specification-Version") && spec_ver.is_none() {
                spec_ver = Some(val.to_string());
            }
        }
    }

    impl_ver.or(bundle_ver).or(spec_ver)
}

fn parse_spi_driver_classes(text: &str) -> Vec<String> {
    let mut classes = Vec::new();
    for raw_line in text.lines() {
        let no_comment = raw_line.split('#').next().unwrap_or("").trim();
        if no_comment.is_empty() {
            continue;
        }
        if let Ok(valid) = validate_driver_class_name(no_comment) {
            if !classes.contains(&valid) {
                classes.push(valid);
            }
        }
    }
    classes
}

fn encode_hex_lower(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for b in bytes {
        let _ = write!(out, "{b:02x}");
    }
    out
}

/// Validates and inspects a JDBC `.jar` archive in-process (magic bytes, size <= 128MB,
/// SHA-256 digest, `META-INF/services/java.sql.Driver`, and `META-INF/MANIFEST.MF`).
pub fn inspect_jar_file(path: &Path) -> CoreResult<LocalDriverJarDto> {
    let raw_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or_else(|| CoreError::InvalidConfig("无法识别驱动包文件名".to_string()))?;
    let file_name = validate_safe_jar_file_name(raw_name)?;

    let meta = std::fs::metadata(path).map_err(|e| {
        CoreError::InvalidConfig(format!("无法读取驱动包文件 ({}): {e}", path.display()))
    })?;
    if !meta.is_file() {
        return Err(CoreError::InvalidConfig(format!(
            "目标路径不是有效的驱动包文件: {}",
            path.display()
        )));
    }
    let size_bytes = meta.len();
    if size_bytes < 4 {
        return Err(CoreError::InvalidConfig(format!(
            "驱动包文件过小或已损坏: {file_name}"
        )));
    }
    if size_bytes > MAX_LOCAL_DRIVER_JAR_BYTES {
        let mb = size_bytes as f64 / (1024.0 * 1024.0);
        return Err(CoreError::InvalidConfig(format!(
            "驱动包体积超限 ({mb:.1} MB，上限 128 MB): {file_name}"
        )));
    }

    let mut file = File::open(path).map_err(|e| {
        CoreError::InvalidConfig(format!("无法打开驱动包文件 ({file_name}): {e}"))
    })?;
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic).map_err(|e| {
        CoreError::InvalidConfig(format!("无法读取驱动包文件头 ({file_name}): {e}"))
    })?;
    if magic != [0x50, 0x4B, 0x03, 0x04] {
        return Err(CoreError::InvalidConfig(format!(
            "文件 {file_name} 不是有效的 JAR/ZIP 归档格式（缺少 PK 文件头）"
        )));
    }

    // Stream SHA-256 without loading large JARs entirely into memory.
    file.seek(SeekFrom::Start(0))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    let sha256 = encode_hex_lower(&hasher.finalize());

    file.seek(SeekFrom::Start(0))?;
    let mut archive = zip::ZipArchive::new(file).map_err(|e| {
        CoreError::ParseError(format!("解析 JAR 归档 {file_name} 失败（文件可能已损坏）: {e}"))
    })?;

    let mut driver_classes: Vec<String> = Vec::new();
    if let Ok(spi_entry) = archive.by_name("META-INF/services/java.sql.Driver") {
        let mut spi_text = String::new();
        let _ = spi_entry.take(64 * 1024).read_to_string(&mut spi_text);
        driver_classes = parse_spi_driver_classes(&spi_text);
    }

    // Fallback scan for legacy vendor drivers without META-INF/services SPI descriptor.
    if driver_classes.is_empty() {
        for (entry_path, class_name) in WELL_KNOWN_DRIVER_CLASSES {
            if archive.by_name(entry_path).is_ok() {
                driver_classes.push((*class_name).to_string());
            }
        }
    }

    let mut manifest_version: Option<String> = None;
    if let Ok(mf_entry) = archive.by_name("META-INF/MANIFEST.MF") {
        let mut mf_text = String::new();
        let _ = mf_entry.take(128 * 1024).read_to_string(&mut mf_text);
        manifest_version = parse_manifest_version(&mf_text);
    }

    let detected_drivers = driver_classes
        .into_iter()
        .map(|class_name| {
            let inferred_db_types = infer_db_types_for_driver(&class_name, &file_name);
            LocalDetectedJdbcDriverDto {
                class_name,
                inferred_db_types,
            }
        })
        .collect();

    let modified_at = meta
        .modified()
        .ok()
        .map(|t| {
            let dt: DateTime<Local> = DateTime::from(t);
            dt.format("%Y-%m-%d %H:%M:%S").to_string()
        })
        .unwrap_or_default();

    Ok(LocalDriverJarDto {
        file_name,
        full_path: display_path_string(path),
        size_bytes,
        sha256,
        modified_at,
        manifest_version,
        detected_drivers,
        bound_db_types: Vec::new(),
    })
}

fn bin_name(base: &str) -> String {
    #[cfg(target_os = "windows")]
    {
        format!("{base}.exe")
    }
    #[cfg(not(target_os = "windows"))]
    {
        base.to_string()
    }
}

fn probe_command_version(bin: &Path, arg: &str) -> Option<String> {
    #[cfg(target_env = "ohos")]
    {
        let _ = (bin, arg);
        return None;
    }
    #[cfg(not(target_env = "ohos"))]
    {
        let mut cmd = Command::new(bin);
        cmd.arg(arg)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        configure_hidden_command(&mut cmd);
        let out = cmd.output().ok()?;
        if !out.status.success() {
            return None;
        }
        let stderr_str = String::from_utf8_lossy(&out.stderr);
        let stdout_str = String::from_utf8_lossy(&out.stdout);
        let first_line = stdout_str
            .lines()
            .chain(stderr_str.lines())
            .map(str::trim)
            .find(|l| !l.is_empty())?;
        Some(first_line.to_string())
    }
}

fn candidate_bins_from_home(home: &Path) -> (PathBuf, PathBuf) {
    let java_exe = bin_name("java");
    let javac_exe = bin_name("javac");
    if home.join(&java_exe).is_file() {
        return (home.join(&java_exe), home.join(&javac_exe));
    }
    let bin_dir = home.join("bin");
    (bin_dir.join(&java_exe), bin_dir.join(&javac_exe))
}

/// Resolves working `(java_path, javac_path)` checking `custom_java_home`, `JAVA_HOME`,
/// `PATH`, and common platform JDK install locations.
pub fn resolve_java_binaries(custom_java_home: Option<&str>) -> (Option<PathBuf>, Option<PathBuf>) {
    #[cfg(target_env = "ohos")]
    {
        let _ = custom_java_home;
        return (None, None);
    }

    #[cfg(not(target_env = "ohos"))]
    {
        let mut homes: Vec<PathBuf> = Vec::new();
        if let Some(custom) = custom_java_home
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            homes.push(PathBuf::from(custom));
        }
        if let Ok(java_home) = std::env::var("JAVA_HOME") {
            let trimmed = java_home.trim();
            if !trimmed.is_empty() {
                homes.push(PathBuf::from(trimmed));
            }
        }

        #[cfg(target_os = "macos")]
        {
            let mut cmd = Command::new("/usr/libexec/java_home");
            cmd.stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::null());
            if let Ok(out) = cmd.output() {
                if out.status.success() {
                    let s = String::from_utf8_lossy(&out.stdout).trim().to_string();
                    if !s.is_empty() {
                        homes.push(PathBuf::from(s));
                    }
                }
            }
        }

        for home in &homes {
            let (java_p, javac_p) = candidate_bins_from_home(home);
            if java_p.is_file() && probe_command_version(&java_p, "-version").is_some() {
                let javac_ok = if javac_p.is_file()
                    && probe_command_version(&javac_p, "-version").is_some()
                {
                    Some(javac_p)
                } else {
                    None
                };
                return (Some(java_p), javac_ok);
            }
        }

        // Fallback to PATH
        let path_java = PathBuf::from(bin_name("java"));
        let path_javac = PathBuf::from(bin_name("javac"));
        if probe_command_version(&path_java, "-version").is_some() {
            let javac_ok = if probe_command_version(&path_javac, "-version").is_some() {
                Some(path_javac)
            } else {
                None
            };
            return (Some(path_java), javac_ok);
        }

        // Common JDK directories on Windows when JAVA_HOME / PATH is unset
        #[cfg(target_os = "windows")]
        {
            let roots = [
                r"C:\Program Files\Java",
                r"C:\Program Files\Eclipse Adoptium",
                r"C:\Program Files\Microsoft",
                r"C:\Program Files\Amazon Corretto",
                r"C:\Program Files\Zulu",
            ];
            for root in roots {
                let Ok(entries) = std::fs::read_dir(root) else {
                    continue;
                };
                let mut subdirs: Vec<PathBuf> = entries
                    .flatten()
                    .map(|e| e.path())
                    .filter(|p| p.is_dir())
                    .collect();
                subdirs.sort();
                subdirs.reverse();
                for sub in subdirs {
                    let (java_p, javac_p) = candidate_bins_from_home(&sub);
                    if java_p.is_file() && probe_command_version(&java_p, "-version").is_some() {
                        let javac_ok = if javac_p.is_file()
                            && probe_command_version(&javac_p, "-version").is_some()
                        {
                            Some(javac_p)
                        } else {
                            None
                        };
                        return (Some(java_p), javac_ok);
                    }
                }
            }
        }

        (None, None)
    }
}

/// Parses `reg query` output lines containing `REG_SZ` values (`<name>    REG_SZ    <data>`).
pub fn parse_reg_query_sz_entries(stdout: &str) -> Vec<(String, String)> {
    let mut out = Vec::new();
    for raw_line in stdout.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with("HKEY_") || line.starts_with("End of search") {
            continue;
        }
        let marker = "REG_SZ";
        let Some(pos) = line.find(marker) else {
            continue;
        };
        let name = line[..pos].trim();
        let val = line[pos + marker.len()..].trim();
        if !name.is_empty() && name != "(Default)" {
            out.push((name.to_string(), val.to_string()));
        }
    }
    out
}

/// Parses standard Unix/macOS `odbcinst.ini` content into discovered ODBC drivers.
pub fn parse_odbcinst_ini(content: &str, platform: &str) -> Vec<LocalOdbcDriverDto> {
    let mut sections: Vec<(String, BTreeMap<String, String>)> = Vec::new();
    let mut cur_name: Option<String> = None;
    let mut cur_attrs: BTreeMap<String, String> = BTreeMap::new();

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') && line.len() > 2 {
            if let Some(prev) = cur_name.take() {
                sections.push((prev, std::mem::take(&mut cur_attrs)));
            }
            cur_name = Some(line[1..line.len() - 1].trim().to_string());
        } else if let Some((k, v)) = line.split_once('=') {
            let key = k.trim();
            let val = v.trim();
            if !key.is_empty() {
                cur_attrs.insert(key.to_string(), val.to_string());
            }
        }
    }
    if let Some(prev) = cur_name.take() {
        sections.push((prev, cur_attrs));
    }

    let mut out: Vec<LocalOdbcDriverDto> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();

    // First collect concrete driver sections (skipping meta sections)
    for (name, attrs) in &sections {
        if name.eq_ignore_ascii_case("ODBC") || name.eq_ignore_ascii_case("ODBC Drivers") {
            continue;
        }
        let key = name.to_ascii_lowercase();
        if seen.insert(key) {
            out.push(LocalOdbcDriverDto {
                name: name.clone(),
                platform: platform.to_string(),
                attributes: attrs.clone(),
            });
        }
    }

    // Also pick up drivers declared only under [ODBC Drivers]
    for (name, attrs) in &sections {
        if !name.eq_ignore_ascii_case("ODBC Drivers") {
            continue;
        }
        for (drv_name, status) in attrs {
            if status.eq_ignore_ascii_case("Installed") || !status.is_empty() {
                let key = drv_name.to_ascii_lowercase();
                if seen.insert(key) {
                    out.push(LocalOdbcDriverDto {
                        name: drv_name.clone(),
                        platform: platform.to_string(),
                        attributes: BTreeMap::new(),
                    });
                }
            }
        }
    }

    out
}

/// Parses standard Unix/macOS `odbc.ini` content into discovered ODBC DSNs.
pub fn parse_odbc_ini(content: &str, scope: &str) -> Vec<LocalOdbcDsnDto> {
    let mut sections: Vec<(String, BTreeMap<String, String>)> = Vec::new();
    let mut cur_name: Option<String> = None;
    let mut cur_attrs: BTreeMap<String, String> = BTreeMap::new();

    for raw_line in content.lines() {
        let line = raw_line.trim();
        if line.is_empty() || line.starts_with('#') || line.starts_with(';') {
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') && line.len() > 2 {
            if let Some(prev) = cur_name.take() {
                sections.push((prev, std::mem::take(&mut cur_attrs)));
            }
            cur_name = Some(line[1..line.len() - 1].trim().to_string());
        } else if let Some((k, v)) = line.split_once('=') {
            let key = k.trim();
            let val = v.trim();
            if !key.is_empty() {
                cur_attrs.insert(key.to_string(), val.to_string());
            }
        }
    }
    if let Some(prev) = cur_name.take() {
        sections.push((prev, cur_attrs));
    }

    let mut out: Vec<LocalOdbcDsnDto> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();

    for (name, attrs) in &sections {
        if name.eq_ignore_ascii_case("ODBC Data Sources") {
            for (dsn_name, drv) in attrs {
                let key = dsn_name.to_ascii_lowercase();
                if seen.insert(key) {
                    out.push(LocalOdbcDsnDto {
                        name: dsn_name.clone(),
                        driver: if drv.is_empty() {
                            None
                        } else {
                            Some(drv.clone())
                        },
                        scope: scope.to_string(),
                    });
                }
            }
        }
    }

    for (name, attrs) in &sections {
        if name.eq_ignore_ascii_case("ODBC Data Sources") || name.eq_ignore_ascii_case("ODBC") {
            continue;
        }
        let key = name.to_ascii_lowercase();
        if seen.insert(key) {
            let driver = attrs
                .iter()
                .find(|(k, _)| k.eq_ignore_ascii_case("Driver"))
                .map(|(_, v)| v.clone())
                .filter(|v| !v.is_empty());
            out.push(LocalOdbcDsnDto {
                name: name.clone(),
                driver,
                scope: scope.to_string(),
            });
        }
    }

    out
}

#[cfg(target_os = "windows")]
fn run_reg_query(key: &str) -> Vec<(String, String)> {
    let mut cmd = Command::new("reg");
    cmd.args(["query", key])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
    configure_hidden_command(&mut cmd);
    let Ok(out) = cmd.output() else {
        return Vec::new();
    };
    if !out.status.success() {
        return Vec::new();
    }
    let text = String::from_utf8_lossy(&out.stdout);
    parse_reg_query_sz_entries(&text)
}

#[cfg(target_os = "windows")]
fn detect_odbc_env_platform() -> (bool, String, Vec<LocalOdbcDriverDto>, Vec<LocalOdbcDsnDto>) {
    let mut drivers: Vec<LocalOdbcDriverDto> = Vec::new();
    let mut seen_drivers: HashSet<String> = HashSet::new();
    for key in [
        r"HKLM\SOFTWARE\ODBC\ODBCINST.INI\ODBC Drivers",
        r"HKCU\SOFTWARE\ODBC\ODBCINST.INI\ODBC Drivers",
    ] {
        for (name, val) in run_reg_query(key) {
            if !val.is_empty() && seen_drivers.insert(name.to_ascii_lowercase()) {
                let mut attributes = BTreeMap::new();
                attributes.insert("status".to_string(), val);
                drivers.push(LocalOdbcDriverDto {
                    name,
                    platform: "windows".to_string(),
                    attributes,
                });
            }
        }
    }
    drivers.sort_by_key(|a| a.name.to_ascii_lowercase());

    let mut dsns: Vec<LocalOdbcDsnDto> = Vec::new();
    let mut seen_dsns: HashSet<(String, String)> = HashSet::new();
    for (scope, key) in [
        ("system", r"HKLM\SOFTWARE\ODBC\ODBC.INI\ODBC Data Sources"),
        ("user", r"HKCU\SOFTWARE\ODBC\ODBC.INI\ODBC Data Sources"),
    ] {
        for (name, driver) in run_reg_query(key) {
            if seen_dsns.insert((scope.to_string(), name.to_ascii_lowercase())) {
                dsns.push(LocalOdbcDsnDto {
                    name,
                    driver: if driver.is_empty() {
                        None
                    } else {
                        Some(driver)
                    },
                    scope: scope.to_string(),
                });
            }
        }
    }

    let ps_exe = PathBuf::from(r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe");
    let ps_available = if ps_exe.is_file() {
        let mut cmd = Command::new(&ps_exe);
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-Command",
            "Add-Type -AssemblyName System.Data; [void][System.Data.Odbc.OdbcConnection]; Write-Output OK",
        ])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());
        configure_hidden_command(&mut cmd);
        cmd.output()
            .is_ok_and(|o| o.status.success() && String::from_utf8_lossy(&o.stdout).contains("OK"))
    } else {
        false
    };

    let kind = if ps_available {
        "windows-dotnet-odbc".to_string()
    } else {
        "unavailable".to_string()
    };

    (ps_available, kind, drivers, dsns)
}

#[cfg(all(not(target_os = "windows"), not(target_env = "ohos")))]
fn detect_odbc_env_platform() -> (bool, String, Vec<LocalOdbcDriverDto>, Vec<LocalOdbcDsnDto>) {
    let platform = if cfg!(target_os = "macos") {
        "macos"
    } else {
        "linux"
    };

    let mut driver_files: Vec<PathBuf> = vec![
        PathBuf::from("/etc/odbcinst.ini"),
        PathBuf::from("/opt/homebrew/etc/odbcinst.ini"),
        PathBuf::from("/usr/local/etc/odbcinst.ini"),
    ];
    if let Ok(env_p) = std::env::var("ODBCINSTINI") {
        if !env_p.trim().is_empty() {
            driver_files.push(PathBuf::from(env_p.trim()));
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        driver_files.push(PathBuf::from(home).join(".odbcinst.ini"));
    }

    let mut drivers: Vec<LocalOdbcDriverDto> = Vec::new();
    let mut seen_drivers: HashSet<String> = HashSet::new();
    for path in driver_files {
        if let Ok(text) = std::fs::read_to_string(&path) {
            for drv in parse_odbcinst_ini(&text, platform) {
                if seen_drivers.insert(drv.name.to_ascii_lowercase()) {
                    drivers.push(drv);
                }
            }
        }
    }
    drivers.sort_by_key(|a| a.name.to_ascii_lowercase());

    let mut dsns: Vec<LocalOdbcDsnDto> = Vec::new();
    let mut seen_dsns: HashSet<(String, String)> = HashSet::new();
    let mut system_odbc_files = vec![
        PathBuf::from("/etc/odbc.ini"),
        PathBuf::from("/opt/homebrew/etc/odbc.ini"),
        PathBuf::from("/usr/local/etc/odbc.ini"),
    ];
    if let Ok(sys_dir) = std::env::var("ODBCSYSINI") {
        if !sys_dir.trim().is_empty() {
            system_odbc_files.push(PathBuf::from(sys_dir.trim()).join("odbc.ini"));
        }
    }
    for path in system_odbc_files {
        if let Ok(text) = std::fs::read_to_string(&path) {
            for dsn in parse_odbc_ini(&text, "system") {
                if seen_dsns.insert((dsn.scope.clone(), dsn.name.to_ascii_lowercase())) {
                    dsns.push(dsn);
                }
            }
        }
    }
    let mut user_odbc_files: Vec<PathBuf> = Vec::new();
    if let Ok(env_p) = std::env::var("ODBCINI") {
        if !env_p.trim().is_empty() {
            user_odbc_files.push(PathBuf::from(env_p.trim()));
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        user_odbc_files.push(PathBuf::from(home).join(".odbc.ini"));
    }
    for path in user_odbc_files {
        if let Ok(text) = std::fs::read_to_string(&path) {
            for dsn in parse_odbc_ini(&text, "user") {
                if seen_dsns.insert((dsn.scope.clone(), dsn.name.to_ascii_lowercase())) {
                    dsns.push(dsn);
                }
            }
        }
    }

    let pyodbc_ok = Command::new("python3")
        .args(["-c", "import pyodbc; print('OK')"])
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .is_ok_and(|o| o.status.success() && String::from_utf8_lossy(&o.stdout).contains("OK"));

    if pyodbc_ok {
        return (true, "python-pyodbc".to_string(), drivers, dsns);
    }

    let isql_ok = Command::new("isql")
        .arg("--version")
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .output()
        .is_ok_and(|o| o.status.success());

    if isql_ok {
        return (false, "isql-detected-needs-pyodbc".to_string(), drivers, dsns);
    }

    (false, "unavailable".to_string(), drivers, dsns)
}

#[cfg(target_env = "ohos")]
fn detect_odbc_env_platform() -> (bool, String, Vec<LocalOdbcDriverDto>, Vec<LocalOdbcDsnDto>) {
    (false, "unavailable".to_string(), Vec::new(), Vec::new())
}

pub fn detect_local_driver_env(custom_java_home: Option<&str>) -> LocalDriverEnvDto {
    let normalized_custom_java = custom_java_home
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);
    let (java_bin, javac_bin) = resolve_java_binaries(normalized_custom_java.as_deref());
    let java_version = java_bin
        .as_deref()
        .and_then(|p| probe_command_version(p, "-version"));
    let java_available = java_bin.is_some() && java_version.is_some();
    let javac_available = javac_bin.is_some();
    let java_executable = java_bin.map(|p| display_path_string(&p));

    let (odbc_bridge_available, odbc_bridge_kind, odbc_drivers, odbc_dsns) =
        detect_odbc_env_platform();

    LocalDriverEnvDto {
        java_available,
        javac_available,
        java_executable,
        java_version,
        custom_java_home: normalized_custom_java,
        odbc_bridge_available,
        odbc_bridge_kind,
        odbc_drivers,
        odbc_dsns,
    }
}

impl LocalDriverRegistry {
    pub fn new(storage_dir: &Path) -> Self {
        let cfg_path = storage_dir.join(LOCAL_DRIVERS_CONFIG_FILE);
        let config = std::fs::read_to_string(&cfg_path)
            .ok()
            .and_then(|raw| serde_json::from_str::<LocalDriversPersistedConfig>(&raw).ok())
            .unwrap_or_default();

        let default_dir = storage_dir.join(DEFAULT_LOCAL_DRIVERS_SUBDIR);
        let _ = std::fs::create_dir_all(&default_dir);

        Self {
            storage_dir: storage_dir.to_path_buf(),
            inner: RwLock::new(RegistryInner {
                config,
                cached_env: None,
                last_scanned_at: String::new(),
            }),
        }
    }

    pub fn default_drivers_dir(&self) -> PathBuf {
        self.storage_dir.join(DEFAULT_LOCAL_DRIVERS_SUBDIR)
    }

    pub fn drivers_dir(&self) -> PathBuf {
        if let Ok(guard) = self.inner.read() {
            if let Some(ref custom) = guard.config.custom_drivers_dir {
                let trimmed = custom.trim();
                if !trimmed.is_empty() {
                    return PathBuf::from(trimmed);
                }
            }
        }
        self.default_drivers_dir()
    }

    pub fn custom_drivers_dir(&self) -> Option<PathBuf> {
        self.inner.read().ok().and_then(|guard| {
            guard
                .config
                .custom_drivers_dir
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(PathBuf::from)
        })
    }

    pub fn custom_java_home(&self) -> Option<String> {
        self.inner.read().ok().and_then(|guard| {
            guard
                .config
                .custom_java_home
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
        })
    }

    pub fn binding_for(&self, engine: &DbEngineType) -> Option<LocalEngineDriverBinding> {
        let key = engine.as_pacer_db_type();
        let guard = self.inner.read().ok()?;
        guard.config.bindings.get(key).cloned()
    }

    pub fn cached_env(&self) -> LocalDriverEnvDto {
        if let Ok(guard) = self.inner.read() {
            if let Some(ref env) = guard.cached_env {
                return env.clone();
            }
        }
        let custom_java = self.custom_java_home();
        let env = detect_local_driver_env(custom_java.as_deref());
        if let Ok(mut guard) = self.inner.write() {
            guard.cached_env = Some(env.clone());
        }
        env
    }

    fn persist_config(&self, cfg: &LocalDriversPersistedConfig) -> CoreResult<()> {
        let path = self.storage_dir.join(LOCAL_DRIVERS_CONFIG_FILE);
        let json = serde_json::to_string_pretty(cfg)?;
        write_atomic_restricted_file(&path, json.as_bytes()).map_err(CoreError::Transport)
    }

    fn scan_jars_in_dir(
        dir: &Path,
        bindings: &BTreeMap<String, LocalEngineDriverBinding>,
    ) -> Vec<LocalDriverJarDto> {
        let Ok(entries) = std::fs::read_dir(dir) else {
            return Vec::new();
        };
        let mut jars = Vec::new();
        for entry in entries.flatten() {
            let path = entry.path();
            if !path.is_file() {
                continue;
            }
            let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
                continue;
            };
            if name.starts_with('.') || !name.to_ascii_lowercase().ends_with(".jar") {
                continue;
            }
            if let Ok(mut dto) = inspect_jar_file(&path) {
                for (db_type, binding) in bindings {
                    if binding.mode.eq_ignore_ascii_case("jdbc")
                        && binding
                            .jar_file_name
                            .as_deref()
                            .is_some_and(|j| j.eq_ignore_ascii_case(&dto.file_name))
                    {
                        dto.bound_db_types.push(db_type.clone());
                    }
                }
                jars.push(dto);
            }
        }
        jars.sort_by_key(|a| a.file_name.to_ascii_lowercase());
        jars
    }

    fn build_overview(&self, force_env_rescan: bool) -> LocalDriverOverviewDto {
        let (cfg, cached_env) = match self.inner.read() {
            Ok(g) => (g.config.clone(), g.cached_env.clone()),
            Err(_) => (LocalDriversPersistedConfig::default(), None),
        };

        let env = if force_env_rescan || cached_env.is_none() {
            detect_local_driver_env(cfg.custom_java_home.as_deref())
        } else {
            cached_env.unwrap_or_else(|| detect_local_driver_env(cfg.custom_java_home.as_deref()))
        };

        let is_custom_dir = cfg
            .custom_drivers_dir
            .as_deref()
            .is_some_and(|s| !s.trim().is_empty());
        let drivers_dir = if is_custom_dir {
            PathBuf::from(cfg.custom_drivers_dir.as_deref().unwrap_or_default().trim())
        } else {
            self.default_drivers_dir()
        };
        let _ = std::fs::create_dir_all(&drivers_dir);

        let jars = Self::scan_jars_in_dir(&drivers_dir, &cfg.bindings);
        let has_cached_bridge = crate::jdbc_bridge::is_bridge_compiled(&drivers_dir)
            || crate::jdbc_bridge::has_precompiled_bridge();
        let now_str = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();

        if let Ok(mut guard) = self.inner.write() {
            guard.cached_env = Some(env.clone());
            guard.last_scanned_at = now_str.clone();
        }

        let engines = MANAGED_ENGINES
            .iter()
            .map(|(db_type, display_name, has_builtin)| {
                let binding = cfg.bindings.get(*db_type);
                let mode = binding
                    .map(|b| b.mode.as_str())
                    .filter(|m| matches!(*m, "builtin" | "jdbc" | "odbc"))
                    .unwrap_or("builtin")
                    .to_string();
                let jar_file_name = binding.and_then(|b| b.jar_file_name.clone());
                let driver_class_name = binding.and_then(|b| b.driver_class_name.clone());
                let odbc_driver_name = binding.and_then(|b| b.odbc_driver_name.clone());
                let odbc_connection_string = binding.and_then(|b| b.odbc_connection_string.clone());

                let (status, status_message) = match mode.as_str() {
                    "jdbc" => {
                        let matched_jar = jar_file_name.as_deref().and_then(|jf| {
                            jars.iter()
                                .find(|j| j.file_name.eq_ignore_ascii_case(jf))
                        });
                        match matched_jar {
                            None => (
                                "MISSING".to_string(),
                                "未选择或在本地驱动目录未找到绑定的 .jar 驱动包".to_string(),
                            ),
                            Some(jar) => {
                                if !env.java_available {
                                    (
                                        "NEEDS_RUNTIME".to_string(),
                                        "驱动包已就绪，但未检测到本地 Java 运行环境（请在上方指定 JDK 目录或安装 JDK 11+）".to_string(),
                                    )
                                } else if !env.javac_available && !has_cached_bridge {
                                    (
                                        "NEEDS_RUNTIME".to_string(),
                                        "驱动包已就绪，首次启用本地 JDBC 桥接需要 JDK 编译器 (javac)，请安装 JDK 或在上方指定 JDK 目录".to_string(),
                                    )
                                } else {
                                    let cls_hint = driver_class_name
                                        .as_deref()
                                        .or_else(|| {
                                            jar.detected_drivers
                                                .first()
                                                .map(|d| d.class_name.as_str())
                                        })
                                        .unwrap_or("自动发现");
                                    (
                                        "READY".to_string(),
                                        format!("已就绪 · {} ({cls_hint})", jar.file_name),
                                    )
                                }
                            }
                        }
                    }
                    "odbc" => {
                        let has_drv = odbc_driver_name
                            .as_deref()
                            .is_some_and(|s| !s.trim().is_empty());
                        let has_cs = odbc_connection_string
                            .as_deref()
                            .is_some_and(|s| !s.trim().is_empty());
                        if !has_drv && !has_cs {
                            (
                                "MISSING".to_string(),
                                "请选择系统已安装的 ODBC 驱动或填写自定义 ODBC 连接串".to_string(),
                            )
                        } else if !env.odbc_bridge_available {
                            (
                                "NEEDS_RUNTIME".to_string(),
                                "未检测到可用的本地 ODBC 桥接运行环境（macOS / Linux 请安装 unixODBC 与 python3 pyodbc）".to_string(),
                            )
                        } else if has_drv
                            && !has_cs
                            && !env.odbc_drivers.iter().any(|d| {
                                d.name.eq_ignore_ascii_case(
                                    odbc_driver_name.as_deref().unwrap_or_default().trim(),
                                )
                            })
                        {
                            (
                                "MISSING".to_string(),
                                format!(
                                    "系统未找到名为「{}」的 ODBC 驱动，请先安装对应官方 ODBC 驱动",
                                    odbc_driver_name.as_deref().unwrap_or_default()
                                ),
                            )
                        } else {
                            let label = odbc_driver_name
                                .as_deref()
                                .filter(|s| !s.trim().is_empty())
                                .unwrap_or("自定义 ODBC 连接串");
                            ("READY".to_string(), format!("已就绪 · 本地 ODBC ({label})"))
                        }
                    }
                    _ => {
                        if *has_builtin {
                            ("READY".to_string(), "使用客户端内置直连驱动".to_string())
                        } else if let Some(candidate) = jars.iter().find(|j| {
                            j.detected_drivers.iter().any(|d| {
                                d.inferred_db_types
                                    .iter()
                                    .any(|t| t.eq_ignore_ascii_case(db_type))
                            })
                        }) {
                            (
                                "MISSING".to_string(),
                                format!(
                                    "检测到目录中已有匹配驱动包 ({})，可切换为「本地 JDBC」接管直连，或使用服务端纳管代理",
                                    candidate.file_name
                                ),
                            )
                        } else {
                            (
                                "MISSING".to_string(),
                                "暂未内置直连驱动；请导入官方 JDBC (.jar)、选择本地 ODBC 驱动，或使用 Pacer 服务端纳管代理".to_string(),
                            )
                        }
                    }
                };

                LocalDriverEngineBindingDto {
                    db_type: (*db_type).to_string(),
                    display_name: (*display_name).to_string(),
                    has_builtin_direct: *has_builtin,
                    mode,
                    jar_file_name,
                    driver_class_name,
                    odbc_driver_name,
                    odbc_connection_string,
                    status,
                    status_message,
                }
            })
            .collect();

        LocalDriverOverviewDto {
            drivers_dir: display_path_string(&drivers_dir),
            is_custom_dir,
            env,
            jars,
            engines,
            last_scanned_at: now_str,
        }
    }

    pub fn overview(&self) -> LocalDriverOverviewDto {
        self.build_overview(false)
    }

    pub fn rescan(&self) -> LocalDriverOverviewDto {
        self.build_overview(true)
    }

    /// Updates `custom_drivers_dir` and/or `custom_java_home`.
    /// Passing `None` keeps the existing setting; passing `Some("")` resets that setting to default.
    pub fn set_config(
        &self,
        drivers_dir: Option<String>,
        custom_java_home: Option<String>,
    ) -> CoreResult<LocalDriverOverviewDto> {
        let mut cfg = self
            .inner
            .read()
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
            .config
            .clone();

        if let Some(raw_dir) = drivers_dir {
            let trimmed = raw_dir.trim();
            if trimmed.is_empty() {
                cfg.custom_drivers_dir = None;
            } else {
                let target = PathBuf::from(trimmed);
                std::fs::create_dir_all(&target).map_err(|e| {
                    CoreError::InvalidConfig(format!("无法访问或创建本地驱动目录 ({trimmed}): {e}"))
                })?;
                if !target.is_dir() {
                    return Err(CoreError::InvalidConfig(format!(
                        "指定路径不是有效的目录: {trimmed}"
                    )));
                }
                cfg.custom_drivers_dir = Some(display_path_string(&target));
            }
        }

        if let Some(raw_java) = custom_java_home {
            let trimmed = raw_java.trim();
            if trimmed.is_empty() {
                cfg.custom_java_home = None;
            } else {
                let target = PathBuf::from(trimmed);
                if !target.is_dir() {
                    return Err(CoreError::InvalidConfig(format!(
                        "指定的 Java 目录不存在: {trimmed}"
                    )));
                }
                let (java_p, _) = candidate_bins_from_home(&target);
                if !java_p.is_file() {
                    return Err(CoreError::InvalidConfig(format!(
                        "指定目录内未找到可执行的 java 程序 ({}): 请选择 JDK 根目录或 bin 目录",
                        java_p.display()
                    )));
                }
                cfg.custom_java_home = Some(display_path_string(&target));
            }
        }

        self.persist_config(&cfg)?;
        if let Ok(mut guard) = self.inner.write() {
            guard.config = cfg;
            guard.cached_env = None;
        }
        Ok(self.build_overview(true))
    }

    /// Validates and copies a `.jar` file into the active local drivers directory.
    /// Optionally binds it to `db_type` immediately. Returns `(overview, affected_db_types)`.
    pub fn import_jar(
        &self,
        source_path: &Path,
        db_type: Option<&str>,
        driver_class_name: Option<&str>,
    ) -> CoreResult<(LocalDriverOverviewDto, Vec<String>)> {
        let inspected = inspect_jar_file(source_path)?;
        let target_dir = self.drivers_dir();
        std::fs::create_dir_all(&target_dir).map_err(|e| {
            CoreError::Transport(format!("创建本地驱动目录失败 ({}): {e}", target_dir.display()))
        })?;
        let dest_path = target_dir.join(&inspected.file_name);

        // Avoid copying onto itself when importing a file already inside the drivers directory.
        let same_file = match (std::fs::canonicalize(source_path), std::fs::canonicalize(&dest_path)) {
            (Ok(a), Ok(b)) => a == b,
            _ => false,
        };
        if !same_file {
            let tmp_path =
                target_dir.join(format!(".{}.{}.tmp", inspected.file_name, Uuid::new_v4()));
            if let Err(err) = std::fs::copy(source_path, &tmp_path) {
                let _ = std::fs::remove_file(&tmp_path);
                return Err(CoreError::Transport(format!(
                    "复制驱动包到本地驱动目录失败: {err}"
                )));
            }
            if let Err(err) = std::fs::rename(&tmp_path, &dest_path) {
                let _ = std::fs::remove_file(&tmp_path);
                return Err(CoreError::Transport(format!(
                    "保存驱动包到本地驱动目录失败: {err}"
                )));
            }
        }

        let mut affected_db_types = Vec::new();
        if let Some(raw_db) = db_type.map(str::trim).filter(|s| !s.is_empty()) {
            let norm = normalize_local_db_type(raw_db).ok_or_else(|| {
                CoreError::InvalidConfig(format!("不支持的数据库引擎标识: {raw_db}"))
            })?;
            let explicit_cls = match driver_class_name.map(str::trim).filter(|s| !s.is_empty()) {
                Some(c) => Some(validate_driver_class_name(c)?),
                None => inspected
                    .detected_drivers
                    .first()
                    .map(|d| d.class_name.clone()),
            };
            let mut cfg = self
                .inner
                .read()
                .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
                .config
                .clone();
            cfg.bindings.insert(
                norm.clone(),
                LocalEngineDriverBinding {
                    mode: "jdbc".to_string(),
                    jar_file_name: Some(inspected.file_name.clone()),
                    driver_class_name: explicit_cls,
                    odbc_driver_name: None,
                    odbc_connection_string: None,
                },
            );
            self.persist_config(&cfg)?;
            if let Ok(mut guard) = self.inner.write() {
                guard.config = cfg;
            }
            affected_db_types.push(norm);
        } else if let Ok(guard) = self.inner.read() {
            for (k, b) in &guard.config.bindings {
                if b.jar_file_name
                    .as_deref()
                    .is_some_and(|j| j.eq_ignore_ascii_case(&inspected.file_name))
                {
                    affected_db_types.push(k.clone());
                }
            }
        }

        Ok((self.build_overview(false), affected_db_types))
    }

    /// Deletes a `.jar` file from the active local drivers directory and clears any bindings using it.
    pub fn delete_jar(&self, file_name: &str) -> CoreResult<(LocalDriverOverviewDto, Vec<String>)> {
        let safe_name = validate_safe_jar_file_name(file_name)?;
        let target_path = self.drivers_dir().join(&safe_name);
        if target_path.is_file() {
            std::fs::remove_file(&target_path).map_err(|e| {
                CoreError::Transport(format!("删除驱动包 {safe_name} 失败: {e}"))
            })?;
        }

        let mut affected = Vec::new();
        let mut cfg = self
            .inner
            .read()
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
            .config
            .clone();
        let keys_to_remove: Vec<String> = cfg
            .bindings
            .iter()
            .filter_map(|(k, b)| {
                if b.mode.eq_ignore_ascii_case("jdbc")
                    && b.jar_file_name
                        .as_deref()
                        .is_some_and(|j| j.eq_ignore_ascii_case(&safe_name))
                {
                    Some(k.clone())
                } else {
                    None
                }
            })
            .collect();
        for k in keys_to_remove {
            cfg.bindings.remove(&k);
            affected.push(k);
        }
        self.persist_config(&cfg)?;
        if let Ok(mut guard) = self.inner.write() {
            guard.config = cfg;
        }
        Ok((self.build_overview(false), affected))
    }

    pub fn bind_engine(
        &self,
        db_type: &str,
        mode: &str,
        jar_file_name: Option<&str>,
        driver_class_name: Option<&str>,
        odbc_driver_name: Option<&str>,
        odbc_connection_string: Option<&str>,
    ) -> CoreResult<LocalDriverOverviewDto> {
        let norm_db = normalize_local_db_type(db_type).ok_or_else(|| {
            CoreError::InvalidConfig(format!("不支持的数据库引擎标识: {db_type}"))
        })?;
        let norm_mode = mode.trim().to_ascii_lowercase();
        let mut cfg = self
            .inner
            .read()
            .map_err(|e| CoreError::ExecutionFailed(e.to_string()))?
            .config
            .clone();

        match norm_mode.as_str() {
            "builtin" => {
                cfg.bindings.remove(&norm_db);
            }
            "jdbc" => {
                let raw_jar = jar_file_name
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        CoreError::InvalidConfig(
                            "切换为本地 JDBC 模式时必须选择一个 .jar 驱动包".to_string(),
                        )
                    })?;
                let safe_jar = validate_safe_jar_file_name(raw_jar)?;
                let jar_path = self.drivers_dir().join(&safe_jar);
                if !jar_path.is_file() {
                    return Err(CoreError::InvalidConfig(format!(
                        "本地驱动目录中未找到驱动包: {safe_jar}"
                    )));
                }
                let inspected = inspect_jar_file(&jar_path)?;
                let cls = match driver_class_name.map(str::trim).filter(|s| !s.is_empty()) {
                    Some(c) => Some(validate_driver_class_name(c)?),
                    None => inspected
                        .detected_drivers
                        .first()
                        .map(|d| d.class_name.clone()),
                };
                cfg.bindings.insert(
                    norm_db,
                    LocalEngineDriverBinding {
                        mode: "jdbc".to_string(),
                        jar_file_name: Some(safe_jar),
                        driver_class_name: cls,
                        odbc_driver_name: None,
                        odbc_connection_string: None,
                    },
                );
            }
            "odbc" => {
                let drv = odbc_driver_name
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                let cs = odbc_connection_string
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string);
                if drv.is_none() && cs.is_none() {
                    return Err(CoreError::InvalidConfig(
                        "切换为本地 ODBC 模式时请选择系统 ODBC 驱动或填写自定义连接串".to_string(),
                    ));
                }
                cfg.bindings.insert(
                    norm_db,
                    LocalEngineDriverBinding {
                        mode: "odbc".to_string(),
                        jar_file_name: None,
                        driver_class_name: None,
                        odbc_driver_name: drv,
                        odbc_connection_string: cs,
                    },
                );
            }
            other => {
                return Err(CoreError::InvalidConfig(format!(
                    "不支持的本地驱动模式: {other}（仅支持 builtin / jdbc / odbc）"
                )));
            }
        }

        self.persist_config(&cfg)?;
        if let Ok(mut guard) = self.inner.write() {
            guard.config = cfg;
        }
        Ok(self.build_overview(false))
    }

    pub fn resolve_jar_path(&self, file_name: &str) -> CoreResult<PathBuf> {
        let safe_name = validate_safe_jar_file_name(file_name)?;
        let path = self.drivers_dir().join(&safe_name);
        if !path.is_file() {
            return Err(CoreError::InvalidConfig(format!(
                "本地驱动目录 ({}) 中未找到驱动包: {safe_name}",
                self.drivers_dir().display()
            )));
        }
        Ok(path)
    }

    /// Lists auxiliary `.jar` files in the local drivers directory (excluding `primary_file_name`),
    /// so companion dependency JARs (e.g. `orai18n.jar`, `ons.jar`) are available on the classpath.
    pub fn list_auxiliary_jars(&self, primary_file_name: &str) -> Vec<PathBuf> {
        let dir = self.drivers_dir();
        let Ok(entries) = std::fs::read_dir(&dir) else {
            return Vec::new();
        };
        let mut aux: Vec<PathBuf> = entries
            .flatten()
            .map(|e| e.path())
            .filter(|p| {
                p.is_file()
                    && p.file_name()
                        .and_then(|n| n.to_str())
                        .is_some_and(|name| {
                            !name.starts_with('.')
                                && name.to_ascii_lowercase().ends_with(".jar")
                                && !name.eq_ignore_ascii_case(primary_file_name)
                        })
            })
            .collect();
        aux.sort();
        aux
    }

    /// Lists curated official JDBC drivers together with local installation state.
    pub fn list_downloadable_jdbc_drivers(&self) -> Vec<DownloadableJdbcDriverDto> {
        let dir = self.drivers_dir();
        let existing_names: HashSet<String> = std::fs::read_dir(&dir)
            .ok()
            .into_iter()
            .flat_map(|rd| rd.flatten())
            .filter_map(|e| {
                if e.path().is_file() {
                    e.file_name().to_str().map(|s| s.to_ascii_lowercase())
                } else {
                    None
                }
            })
            .collect();

        official_jdbc_driver_catalog()
            .into_iter()
            .map(|mut item| {
                item.installed = existing_names.contains(&item.file_name.to_ascii_lowercase());
                item
            })
            .collect()
    }

    /// Downloads an official JDBC driver from Aliyun Maven mirror with Maven Central fallback,
    /// verifies the `PK\x03\x04` archive header and 128 MB cap, writes atomically, computes SHA-256,
    /// and binds the target engine in the local driver registry.
    pub async fn download_official_jdbc_driver(
        &self,
        driver_key: &str,
    ) -> CoreResult<DownloadedJdbcDriverResultDto> {
        let needle = driver_key.trim().to_ascii_lowercase();
        let spec = OFFICIAL_JDBC_CATALOG
            .iter()
            .find(|s| s.key.eq_ignore_ascii_case(&needle) || s.engine.eq_ignore_ascii_case(&needle))
            .ok_or_else(|| {
                CoreError::InvalidConfig(format!("未找到官方 JDBC 驱动目录项: {driver_key}"))
            })?;

        let safe_name = validate_safe_jar_file_name(spec.file_name)?;
        let primary_url = format!("{ALIYUN_MAVEN_PUBLIC}/{}", spec.maven_path);
        let fallback_url = format!("{MAVEN_CENTRAL_PUBLIC}/{}", spec.maven_path);

        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(120))
            .connect_timeout(Duration::from_secs(15))
            .user_agent("PacerGrip/1.0")
            .build()
            .map_err(|e| CoreError::Transport(format!("初始化驱动下载客户端失败: {e}")))?;

        let mut last_err = String::new();
        let mut downloaded: Option<Vec<u8>> = None;

        for url in [&primary_url, &fallback_url] {
            match download_jar_with_limit(&client, url, &safe_name).await {
                Ok(bytes) => {
                    downloaded = Some(bytes);
                    break;
                }
                Err(err) => {
                    last_err = format!("{url} -> {err}");
                }
            }
        }

        let bytes = downloaded.ok_or_else(|| {
            CoreError::Transport(format!(
                "下载官方驱动 {} 失败（主镜像与备用源均不可用）：{last_err}",
                spec.name
            ))
        })?;

        let sha256 = validate_downloaded_jar_bytes(&bytes, &safe_name)?;
        let byte_len = bytes.len() as u64;
        let target_dir = self.drivers_dir();
        std::fs::create_dir_all(&target_dir).map_err(|e| {
            CoreError::Transport(format!(
                "创建本地驱动目录失败 ({}): {e}",
                target_dir.display()
            ))
        })?;
        let tmp_path = target_dir.join(format!(".{safe_name}.{}.tmp", Uuid::new_v4()));
        let dest_path = target_dir.join(&safe_name);

        if let Err(err) = std::fs::write(&tmp_path, &bytes) {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(CoreError::Transport(format!(
                "写入驱动包临时文件失败 ({safe_name}): {err}"
            )));
        }
        if let Err(err) = std::fs::rename(&tmp_path, &dest_path) {
            let _ = std::fs::remove_file(&tmp_path);
            return Err(CoreError::Transport(format!(
                "原子保存驱动包失败 ({safe_name}): {err}"
            )));
        }

        // Verify ZIP structure cleanly before binding
        if let Err(err) = inspect_jar_file(&dest_path) {
            let _ = std::fs::remove_file(&dest_path);
            return Err(err);
        }

        self.bind_engine(
            spec.engine,
            "jdbc",
            Some(&safe_name),
            Some(spec.driver_class),
            None,
            None,
        )?;

        Ok(DownloadedJdbcDriverResultDto {
            file_name: safe_name,
            sha256,
            bytes: byte_len,
            bound_engine: spec.engine.to_string(),
        })
    }

    /// Searches the local drivers directory for a `.jar` whose detected drivers match `engine`.
    pub fn find_matching_jar_for(&self, engine: &DbEngineType) -> Option<(String, Option<String>)> {
        let target = engine.as_pacer_db_type();
        let dir = self.drivers_dir();
        let bindings = self
            .inner
            .read()
            .map(|g| g.config.bindings.clone())
            .unwrap_or_default();
        let jars = Self::scan_jars_in_dir(&dir, &bindings);
        for jar in jars {
            for det in &jar.detected_drivers {
                if det
                    .inferred_db_types
                    .iter()
                    .any(|t| t.eq_ignore_ascii_case(target))
                {
                    return Some((jar.file_name, Some(det.class_name.clone())));
                }
            }
        }
        None
    }
}

#[cfg(test)]
mod tests {
    use std::io::Write as _;

    use super::*;

    fn create_sample_jar(path: &Path, spi_content: Option<&str>, manifest_content: Option<&str>) {
        let file = File::create(path).unwrap();
        let mut zip = zip::ZipWriter::new(file);
        let opts = zip::write::SimpleFileOptions::default()
            .compression_method(zip::CompressionMethod::Deflated);
        if let Some(mf) = manifest_content {
            zip.start_file("META-INF/MANIFEST.MF", opts).unwrap();
            zip.write_all(mf.as_bytes()).unwrap();
        }
        if let Some(spi) = spi_content {
            zip.start_file("META-INF/services/java.sql.Driver", opts)
                .unwrap();
            zip.write_all(spi.as_bytes()).unwrap();
        }
        zip.finish().unwrap();
    }

    #[test]
    fn test_validate_safe_jar_file_name_rejects_traversal_and_bad_ext() {
        assert_eq!(
            validate_safe_jar_file_name("ojdbc11.jar").unwrap(),
            "ojdbc11.jar"
        );
        assert_eq!(
            validate_safe_jar_file_name("mysql-connector-j-9.1.0.jar").unwrap(),
            "mysql-connector-j-9.1.0.jar"
        );
        assert!(validate_safe_jar_file_name("../evil.jar").is_err());
        assert!(validate_safe_jar_file_name("sub/ojdbc11.jar").is_err());
        assert!(validate_safe_jar_file_name("sub\\ojdbc11.jar").is_err());
        assert!(validate_safe_jar_file_name(".hidden.jar").is_err());
        assert!(validate_safe_jar_file_name("driver.zip").is_err());
        assert!(validate_safe_jar_file_name("a;rm -rf.jar").is_err());
    }

    #[test]
    fn test_inspect_jar_extracts_spi_manifest_version_and_sha256() {
        let dir = std::env::temp_dir().join(format!("pacer_jar_inspect_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();

        let jar_path = dir.join("DmJdbcDriver18.jar");
        create_sample_jar(
            &jar_path,
            Some("# Dameng JDBC Driver\ndm.jdbc.driver.DmDriver\n"),
            Some("Manifest-Version: 1.0\r\nImplementation-Version: 8.1.3.\r\n 140\r\n"),
        );

        let dto = inspect_jar_file(&jar_path).unwrap();
        assert_eq!(dto.file_name, "DmJdbcDriver18.jar");
        assert_eq!(dto.sha256.len(), 64);
        assert_eq!(dto.manifest_version.as_deref(), Some("8.1.3.140"));
        assert_eq!(dto.detected_drivers.len(), 1);
        assert_eq!(dto.detected_drivers[0].class_name, "dm.jdbc.driver.DmDriver");
        assert_eq!(
            dto.detected_drivers[0].inferred_db_types,
            vec!["dameng".to_string()]
        );

        // Non-PK file must be rejected
        let fake_path = dir.join("not_a_jar.jar");
        std::fs::write(&fake_path, b"NOT_A_ZIP_HEADER").unwrap();
        assert!(inspect_jar_file(&fake_path).is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_registry_import_bind_delete_and_persistence() {
        let storage = std::env::temp_dir().join(format!("pacer_reg_test_{}", Uuid::new_v4()));
        let staging = std::env::temp_dir().join(format!("pacer_reg_stage_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&storage).unwrap();
        std::fs::create_dir_all(&staging).unwrap();

        let src_jar = staging.join("ojdbc11.jar");
        create_sample_jar(
            &src_jar,
            Some("oracle.jdbc.OracleDriver\n"),
            Some("Manifest-Version: 1.0\nBundle-Version: 23.4.0.24.05\n"),
        );

        let reg = LocalDriverRegistry::new(&storage);
        let (ov, affected) = reg
            .import_jar(&src_jar, Some("oracle"), None)
            .expect("import oracle jar");
        assert_eq!(affected, vec!["oracle".to_string()]);
        assert_eq!(ov.jars.len(), 1);
        assert_eq!(ov.jars[0].file_name, "ojdbc11.jar");
        assert_eq!(ov.jars[0].bound_db_types, vec!["oracle".to_string()]);

        let oracle_entry = ov
            .engines
            .iter()
            .find(|e| e.db_type == "oracle")
            .expect("oracle engine");
        assert_eq!(oracle_entry.mode, "jdbc");
        assert_eq!(oracle_entry.jar_file_name.as_deref(), Some("ojdbc11.jar"));
        assert_eq!(
            oracle_entry.driver_class_name.as_deref(),
            Some("oracle.jdbc.OracleDriver")
        );

        // Reload from disk to confirm atomic persistence in local_drivers.json
        let reg2 = LocalDriverRegistry::new(&storage);
        let binding = reg2
            .binding_for(&DbEngineType::Oracle)
            .expect("persisted oracle binding");
        assert_eq!(binding.mode, "jdbc");
        assert_eq!(binding.jar_file_name.as_deref(), Some("ojdbc11.jar"));

        // Bind SQL Server to ODBC
        let ov_odbc = reg2
            .bind_engine(
                "sqlserver",
                "odbc",
                None,
                None,
                Some("ODBC Driver 18 for SQL Server"),
                None,
            )
            .expect("bind odbc");
        let ss = ov_odbc
            .engines
            .iter()
            .find(|e| e.db_type == "sqlserver")
            .unwrap();
        assert_eq!(ss.mode, "odbc");
        assert_eq!(
            ss.odbc_driver_name.as_deref(),
            Some("ODBC Driver 18 for SQL Server")
        );

        // Delete jar clears binding cleanly
        let (ov_del, del_affected) = reg2.delete_jar("ojdbc11.jar").expect("delete jar");
        assert_eq!(del_affected, vec!["oracle".to_string()]);
        assert!(ov_del.jars.is_empty());
        assert!(reg2.binding_for(&DbEngineType::Oracle).is_none());

        let _ = std::fs::remove_dir_all(&storage);
        let _ = std::fs::remove_dir_all(&staging);
    }

    #[test]
    fn test_official_jdbc_driver_catalog_and_jar_validation() {
        let catalog = official_jdbc_driver_catalog();
        assert_eq!(catalog.len(), 8);

        let keys: Vec<&str> = catalog.iter().map(|d| d.key.as_str()).collect();
        for expected in [
            "oracle",
            "dameng",
            "oceanbase",
            "postgresql",
            "clickhouse",
            "db2",
            "trino",
            "mysql",
        ] {
            assert!(keys.contains(&expected), "missing catalog key {expected}");
        }

        for item in &catalog {
            assert!(
                item.primary_url
                    .starts_with("https://maven.aliyun.com/repository/public/"),
                "primary mirror mismatch for {}",
                item.key
            );
            assert!(
                item.fallback_url
                    .starts_with("https://repo1.maven.org/maven2/"),
                "fallback mirror mismatch for {}",
                item.key
            );
            assert!(validate_safe_jar_file_name(&item.file_name).is_ok());
            assert!(validate_driver_class_name(&item.driver_class).is_ok());
            assert!(normalize_local_db_type(&item.engine).is_some());
        }

        // Valid PK\x03\x04 header passes and yields 64-char SHA-256
        let sha = validate_downloaded_jar_bytes(b"PK\x03\x04dummyjarbytes", "ojdbc11.jar")
            .expect("valid PK header");
        assert_eq!(sha.len(), 64);

        // HTML error page / non-ZIP payload must be rejected
        assert!(validate_downloaded_jar_bytes(b"<html>404</html>", "ojdbc11.jar").is_err());

        // Installed detection reflects local drivers directory
        let storage = std::env::temp_dir().join(format!("pacer_cat_test_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&storage).unwrap();
        let reg = LocalDriverRegistry::new(&storage);
        let before = reg.list_downloadable_jdbc_drivers();
        assert!(before.iter().all(|d| !d.installed));
        let jar_dest = reg.drivers_dir().join("mysql-connector-j-9.1.0.jar");
        create_sample_jar(&jar_dest, Some("com.mysql.cj.jdbc.Driver\n"), None);
        let after = reg.list_downloadable_jdbc_drivers();
        assert!(after
            .iter()
            .find(|d| d.key == "mysql")
            .is_some_and(|d| d.installed));
        let _ = std::fs::remove_dir_all(&storage);
    }

    #[test]
    fn test_parse_windows_reg_query_and_unix_odbc_ini_formats() {
        let reg_out = r#"
HKEY_LOCAL_MACHINE\SOFTWARE\ODBC\ODBCINST.INI\ODBC Drivers
    SQL Server    REG_SZ    Installed
    ODBC Driver 18 for SQL Server    REG_SZ    Installed
    MySQL ODBC 9.1 Unicode Driver    REG_SZ    Installed
"#;
        let entries = parse_reg_query_sz_entries(reg_out);
        assert_eq!(entries.len(), 3);
        assert_eq!(
            entries[1],
            (
                "ODBC Driver 18 for SQL Server".to_string(),
                "Installed".to_string()
            )
        );

        let odbcinst = r#"
[ODBC Drivers]
PostgreSQL Unicode = Installed

[PostgreSQL Unicode]
Description = PostgreSQL ODBC driver (Unicode)
Driver = /opt/homebrew/lib/psqlodbcw.so

[ODBC Driver 18 for SQL Server]
Description = Microsoft ODBC Driver 18 for SQL Server
Driver = /opt/homebrew/lib/libmsodbcsql.18.dylib
"#;
        let drvs = parse_odbcinst_ini(odbcinst, "macos");
        assert_eq!(drvs.len(), 2);
        assert_eq!(drvs[0].name, "PostgreSQL Unicode");
        assert_eq!(drvs[1].name, "ODBC Driver 18 for SQL Server");
        assert_eq!(
            drvs[1].attributes.get("Driver").map(String::as_str),
            Some("/opt/homebrew/lib/libmsodbcsql.18.dylib")
        );

        let odbcini = r#"
[ODBC Data Sources]
ProdPG = PostgreSQL Unicode

[ProdPG]
Driver = PostgreSQL Unicode
Servername = db.internal

[SoloDsn]
Driver = ODBC Driver 18 for SQL Server
"#;
        let dsns = parse_odbc_ini(odbcini, "user");
        assert_eq!(dsns.len(), 2);
        assert_eq!(dsns[0].name, "ProdPG");
        assert_eq!(dsns[0].driver.as_deref(), Some("PostgreSQL Unicode"));
        assert_eq!(dsns[1].name, "SoloDsn");
        assert_eq!(
            dsns[1].driver.as_deref(),
            Some("ODBC Driver 18 for SQL Server")
        );
    }
}
