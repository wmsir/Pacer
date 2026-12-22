use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use sqlx::sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePoolOptions, SqliteSynchronous};
use sqlx::{QueryBuilder, Row, Sqlite, SqlitePool};
use tokio::sync::OnceCell;
use uuid::Uuid;

use pacer_core::DbEngineType;
use pacer_security::{OutputRedactor, Redactor};

pub const DEFAULT_AUDIT_MAX_ENTRIES: i64 = 50_000;
const PRUNE_CHECK_INTERVAL: u64 = 100;

/// A single row from the local SQLite `query_audit_log` table.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AuditLogEntry {
    pub id: String,
    pub ts_ms: i64,
    pub connection_id: String,
    pub connection_name: String,
    pub env: String,
    pub dialect: String,
    pub caller_type: String,
    pub caller_id: Option<String>,
    pub sql_redacted: String,
    pub action_category: String,
    pub policy_decision: String,
    pub approval_result: Option<String>,
    pub duration_ms: i64,
    pub row_count: Option<i64>,
    pub status: String,
    pub error_redacted: Option<String>,
}

/// Search filter for `audit_search_history`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AuditFilter {
    pub connection_id: Option<String>,
    pub caller_type: Option<String>,
    pub env: Option<String>,
    pub action_category: Option<String>,
    pub status: Option<String>,
    pub keyword: Option<String>,
    pub from_ts_ms: Option<i64>,
    pub to_ts_ms: Option<i64>,
    pub limit: Option<u32>,
    pub offset: Option<u32>,
}

/// Generated least-privilege DB account SQL template for DBA execution.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LeastPrivilegeTemplate {
    pub dialect_label: String,
    pub title: String,
    pub description: String,
    pub sql: String,
    pub checklist: Vec<String>,
}

/// Local SQLite (WAL mode) query history and governance audit store (`audit.db`)
/// with bounded retention capacity and parameterized LIKE wildcard escaping.
pub struct AuditStore {
    db_path: PathBuf,
    pool: OnceCell<SqlitePool>,
    redactor: Arc<Redactor>,
    max_entries: i64,
    insert_counter: AtomicU64,
}

impl AuditStore {
    pub fn new(db_path: impl Into<PathBuf>, redactor: Arc<Redactor>) -> Self {
        Self::with_max_entries(db_path, redactor, DEFAULT_AUDIT_MAX_ENTRIES)
    }

    pub fn with_max_entries(
        db_path: impl Into<PathBuf>,
        redactor: Arc<Redactor>,
        max_entries: i64,
    ) -> Self {
        Self {
            db_path: db_path.into(),
            pool: OnceCell::new(),
            redactor,
            max_entries: max_entries.max(10),
            insert_counter: AtomicU64::new(0),
        }
    }

    pub fn db_path(&self) -> &Path {
        &self.db_path
    }

    async fn get_pool(&self) -> Result<&SqlitePool, String> {
        self.pool
            .get_or_try_init(|| async {
                if let Some(parent) = self.db_path.parent() {
                    std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
                }
                let opts = SqliteConnectOptions::new()
                    .filename(&self.db_path)
                    .create_if_missing(true)
                    .journal_mode(SqliteJournalMode::Wal)
                    .synchronous(SqliteSynchronous::Normal)
                    .busy_timeout(Duration::from_secs(5));
                let pool = SqlitePoolOptions::new()
                    .max_connections(4)
                    .connect_with(opts)
                    .await
                    .map_err(|e| format!("初始化本地审计库失败: {e}"))?;

                init_schema(&pool).await?;
                Ok(pool)
            })
            .await
    }

    /// Inserts an audit entry after scrubbing SQL and error messages through `Redactor`,
    /// periodically pruning excess historical rows to enforce bounded disk usage.
    pub async fn insert(&self, mut entry: AuditLogEntry) -> Result<String, String> {
        let pool = self.get_pool().await?;
        if entry.id.trim().is_empty() {
            entry.id = Uuid::now_v7().to_string();
        }
        if entry.ts_ms <= 0 {
            entry.ts_ms = chrono::Utc::now().timestamp_millis();
        }
        entry.sql_redacted = self.redactor.redact_text(&entry.sql_redacted);
        entry.error_redacted = entry
            .error_redacted
            .map(|e| self.redactor.redact_text(&e));

        sqlx::query(
            r#"
            INSERT INTO query_audit_log (
                id, ts_ms, connection_id, connection_name, env, dialect,
                caller_type, caller_id, sql_redacted, action_category,
                policy_decision, approval_result, duration_ms, row_count,
                status, error_redacted
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            "#,
        )
        .bind(&entry.id)
        .bind(entry.ts_ms)
        .bind(&entry.connection_id)
        .bind(&entry.connection_name)
        .bind(&entry.env)
        .bind(&entry.dialect)
        .bind(&entry.caller_type)
        .bind(&entry.caller_id)
        .bind(&entry.sql_redacted)
        .bind(&entry.action_category)
        .bind(&entry.policy_decision)
        .bind(&entry.approval_result)
        .bind(entry.duration_ms)
        .bind(entry.row_count)
        .bind(&entry.status)
        .bind(&entry.error_redacted)
        .execute(pool)
        .await
        .map_err(|e| format!("写入本地审计表失败: {e}"))?;

        let count = self.insert_counter.fetch_add(1, Ordering::Relaxed) + 1;
        let prune_cadence = if self.max_entries < PRUNE_CHECK_INTERVAL as i64 {
            1
        } else {
            PRUNE_CHECK_INTERVAL
        };
        if count.is_multiple_of(prune_cadence) {
            if let Err(err) = self.prune_to_limit(self.max_entries).await {
                log::warn!("Audit store retention prune failed: {err}");
            }
        }

        Ok(entry.id)
    }

    /// Prunes the oldest rows beyond `max_entries` to prevent unbounded local SQLite growth.
    pub async fn prune_to_limit(&self, max_entries: i64) -> Result<u64, String> {
        let pool = self.get_pool().await?;
        let keep = max_entries.max(1);
        let res = sqlx::query(
            r#"
            DELETE FROM query_audit_log
            WHERE rowid NOT IN (
                SELECT rowid FROM query_audit_log
                ORDER BY ts_ms DESC, rowid DESC
                LIMIT ?
            )
            "#,
        )
        .bind(keep)
        .execute(pool)
        .await
        .map_err(|e| format!("清理超限审计日志失败: {e}"))?;
        Ok(res.rows_affected())
    }

    /// Searches local audit history with multi-dimensional filtering (caller, connection, env, status, keyword).
    pub async fn search(&self, filter: AuditFilter) -> Result<Vec<AuditLogEntry>, String> {
        let pool = self.get_pool().await?;
        let limit = i64::from(filter.limit.unwrap_or(200).clamp(1, 2_000));
        let offset = i64::from(filter.offset.unwrap_or(0));

        let mut qb: QueryBuilder<'_, Sqlite> = QueryBuilder::new(
            "SELECT id, ts_ms, connection_id, connection_name, env, dialect, \
             caller_type, caller_id, sql_redacted, action_category, policy_decision, \
             approval_result, duration_ms, row_count, status, error_redacted \
             FROM query_audit_log WHERE 1=1",
        );

        if let Some(cid) = filter.connection_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            qb.push(" AND connection_id = ").push_bind(cid.to_string());
        }
        if let Some(caller) = filter
            .caller_type
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
        {
            qb.push(" AND caller_type = ")
                .push_bind(caller.to_ascii_lowercase());
        }
        if let Some(env) = filter
            .env
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
        {
            qb.push(" AND env = ").push_bind(env.to_ascii_uppercase());
        }
        if let Some(cat) = filter
            .action_category
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
        {
            qb.push(" AND action_category = ")
                .push_bind(cat.to_string());
        }
        if let Some(st) = filter
            .status
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.eq_ignore_ascii_case("all"))
        {
            qb.push(" AND status = ")
                .push_bind(st.to_ascii_lowercase());
        }
        if let Some(from_ts) = filter.from_ts_ms {
            qb.push(" AND ts_ms >= ").push_bind(from_ts);
        }
        if let Some(to_ts) = filter.to_ts_ms {
            qb.push(" AND ts_ms <= ").push_bind(to_ts);
        }
        if let Some(kw) = filter.keyword.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            let escaped = escape_like_pattern(kw);
            let pattern = format!("%{escaped}%");
            qb.push(" AND (sql_redacted LIKE ")
                .push_bind(pattern.clone())
                .push(" ESCAPE '\\' OR connection_name LIKE ")
                .push_bind(pattern.clone())
                .push(" ESCAPE '\\' OR COALESCE(error_redacted, '') LIKE ")
                .push_bind(pattern)
                .push(" ESCAPE '\\')");
        }

        qb.push(" ORDER BY ts_ms DESC, rowid DESC LIMIT ")
            .push_bind(limit)
            .push(" OFFSET ")
            .push_bind(offset);

        let rows = qb
            .build()
            .fetch_all(pool)
            .await
            .map_err(|e| format!("检索本地审计日志失败: {e}"))?;

        let mut out = Vec::with_capacity(rows.len());
        for row in rows {
            out.push(AuditLogEntry {
                id: row
                    .try_get("id")
                    .map_err(|e| format!("解析审计字段 id 失败: {e}"))?,
                ts_ms: row
                    .try_get("ts_ms")
                    .map_err(|e| format!("解析审计字段 ts_ms 失败: {e}"))?,
                connection_id: row
                    .try_get("connection_id")
                    .map_err(|e| format!("解析审计字段 connection_id 失败: {e}"))?,
                connection_name: row
                    .try_get("connection_name")
                    .map_err(|e| format!("解析审计字段 connection_name 失败: {e}"))?,
                env: row
                    .try_get("env")
                    .map_err(|e| format!("解析审计字段 env 失败: {e}"))?,
                dialect: row
                    .try_get("dialect")
                    .map_err(|e| format!("解析审计字段 dialect 失败: {e}"))?,
                caller_type: row
                    .try_get("caller_type")
                    .map_err(|e| format!("解析审计字段 caller_type 失败: {e}"))?,
                caller_id: row
                    .try_get("caller_id")
                    .map_err(|e| format!("解析审计字段 caller_id 失败: {e}"))?,
                sql_redacted: row
                    .try_get("sql_redacted")
                    .map_err(|e| format!("解析审计字段 sql_redacted 失败: {e}"))?,
                action_category: row
                    .try_get("action_category")
                    .map_err(|e| format!("解析审计字段 action_category 失败: {e}"))?,
                policy_decision: row
                    .try_get("policy_decision")
                    .map_err(|e| format!("解析审计字段 policy_decision 失败: {e}"))?,
                approval_result: row
                    .try_get("approval_result")
                    .map_err(|e| format!("解析审计字段 approval_result 失败: {e}"))?,
                duration_ms: row
                    .try_get("duration_ms")
                    .map_err(|e| format!("解析审计字段 duration_ms 失败: {e}"))?,
                row_count: row
                    .try_get("row_count")
                    .map_err(|e| format!("解析审计字段 row_count 失败: {e}"))?,
                status: row
                    .try_get("status")
                    .map_err(|e| format!("解析审计字段 status 失败: {e}"))?,
                error_redacted: row
                    .try_get("error_redacted")
                    .map_err(|e| format!("解析审计字段 error_redacted 失败: {e}"))?,
            });
        }
        Ok(out)
    }
}

/// Escapes SQLite `LIKE` wildcards (`\`, `%`, `_`) so user search terms match literally.
fn escape_like_pattern(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 8);
    for ch in input.chars() {
        match ch {
            '\\' | '%' | '_' => {
                out.push('\\');
                out.push(ch);
            }
            _ => out.push(ch),
        }
    }
    out
}

async fn init_schema(pool: &SqlitePool) -> Result<(), String> {
    let stmts = [
        r#"
        CREATE TABLE IF NOT EXISTS query_audit_log (
            id              TEXT PRIMARY KEY,
            ts_ms           INTEGER NOT NULL,
            connection_id   TEXT NOT NULL,
            connection_name TEXT NOT NULL,
            env             TEXT NOT NULL,
            dialect         TEXT NOT NULL,
            caller_type     TEXT NOT NULL,
            caller_id       TEXT,
            sql_redacted    TEXT NOT NULL,
            action_category TEXT NOT NULL,
            policy_decision TEXT NOT NULL,
            approval_result TEXT,
            duration_ms     INTEGER NOT NULL DEFAULT 0,
            row_count       INTEGER,
            status          TEXT NOT NULL,
            error_redacted  TEXT
        )
        "#,
        "CREATE INDEX IF NOT EXISTS idx_audit_ts ON query_audit_log(ts_ms DESC)",
        "CREATE INDEX IF NOT EXISTS idx_audit_conn_caller ON query_audit_log(connection_id, caller_type, ts_ms DESC)",
        "CREATE INDEX IF NOT EXISTS idx_audit_status ON query_audit_log(status, ts_ms DESC)",
    ];
    for ddl in stmts {
        sqlx::query(ddl)
            .execute(pool)
            .await
            .map_err(|e| format!("初始化审计表结构失败: {e}"))?;
    }
    Ok(())
}

/// Generates copy-ready least-privilege read-only DB account SQL templates for DBA execution.
/// Client never attempts privilege escalation on behalf of the user.
pub fn generate_least_privilege_sql_templates(
    dialect: Option<&str>,
    target_database: Option<&str>,
) -> Vec<LeastPrivilegeTemplate> {
    let db = target_database
        .map(str::trim)
        .filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_'))
        .unwrap_or("target_schema");
    let pg_db = target_database
        .map(str::trim)
        .filter(|s| !s.is_empty() && s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_'))
        .unwrap_or("target_db");

    let mysql_tpl = LeastPrivilegeTemplate {
        dialect_label: "MySQL / TiDB".to_string(),
        title: "AI Agent 专用最小权限只读账号模板（MySQL / TiDB）".to_string(),
        description: "仅授予目标库 SELECT 与 SHOW VIEW 权限并限制每小时查询配额，由 DBA 在目标实例执行。".to_string(),
        sql: format!(
            "-- MySQL / TiDB：AI Agent 专用最小权限只读账号模板\n\
             CREATE USER 'pacer_ai_ro'@'%' IDENTIFIED BY '<STRONG_RANDOM_PASSWORD>';\n\
             GRANT SELECT, SHOW VIEW ON `{db}`.* TO 'pacer_ai_ro'@'%';\n\
             ALTER USER 'pacer_ai_ro'@'%' WITH MAX_QUERIES_PER_HOUR 3600;\n\
             FLUSH PRIVILEGES;"
        ),
        checklist: vec![
            "请将 <STRONG_RANDOM_PASSWORD> 替换为至少 20 位高熵随机口令，并存入系统凭据库".to_string(),
            "建议进一步将 '%' 收窄为办公网/堡垒机出口 CIDR 网段".to_string(),
            "严禁向 AI 账号授予 FILE、SUPER、PROCESS 或写权限".to_string(),
        ],
    };

    let pg_tpl = LeastPrivilegeTemplate {
        dialect_label: "PostgreSQL / openGauss".to_string(),
        title: "AI Agent 专用最小权限只读账号模板（PostgreSQL / openGauss）".to_string(),
        description: "强制会话级只读事务与 15 秒语句超时保护，由 DBA 在目标实例执行。".to_string(),
        sql: format!(
            "-- PostgreSQL / openGauss：AI Agent 专用最小权限只读账号模板\n\
             CREATE ROLE pacer_ai_ro LOGIN PASSWORD '<STRONG_RANDOM_PASSWORD>';\n\
             GRANT CONNECT ON DATABASE {pg_db} TO pacer_ai_ro;\n\
             GRANT USAGE ON SCHEMA public TO pacer_ai_ro;\n\
             GRANT SELECT ON ALL TABLES IN SCHEMA public TO pacer_ai_ro;\n\
             ALTER ROLE pacer_ai_ro SET default_transaction_read_only = on;\n\
             ALTER ROLE pacer_ai_ro SET statement_timeout = '15s';"
        ),
        checklist: vec![
            "如需覆盖后续新建表，可额外执行 ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO pacer_ai_ro;".to_string(),
            "default_transaction_read_only = on 与 statement_timeout = '15s' 在服务端硬性兜底防误改与慢查询".to_string(),
            "禁止赋予 SUPERUSER、CREATEDB、CREATEROLE 或 pg_execute_server_program 角色".to_string(),
        ],
    };

    let selected = dialect.map(DbEngineType::from_str_loose);
    match selected {
        Some(DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase) => {
            vec![pg_tpl, mysql_tpl]
        }
        _ => vec![mysql_tpl, pg_tpl],
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_entry(ts_ms: i64, caller_type: &str, sql: &str) -> AuditLogEntry {
        AuditLogEntry {
            id: String::new(),
            ts_ms,
            connection_id: "c1".to_string(),
            connection_name: "Prod DB".to_string(),
            env: "PROD".to_string(),
            dialect: "postgres".to_string(),
            caller_type: caller_type.to_string(),
            caller_id: Some("caller-1".to_string()),
            sql_redacted: sql.to_string(),
            action_category: "ReadSchema".to_string(),
            policy_decision: "Allow".to_string(),
            approval_result: None,
            duration_ms: 12,
            row_count: Some(1),
            status: "ok".to_string(),
            error_redacted: None,
        }
    }

    #[tokio::test]
    async fn test_audit_store_wal_insert_redact_and_multi_filter_search() {
        let dir = std::env::temp_dir().join(format!("pacer_audit_test_{}", Uuid::new_v4()));
        let db_path = dir.join("audit.db");
        let redactor = Arc::new(Redactor::new());
        redactor.register_secret("SecretPwd!9876");

        let store = AuditStore::new(&db_path, Arc::clone(&redactor));

        store
            .insert(AuditLogEntry {
                sql_redacted: "SELECT * FROM users WHERE token = 'SecretPwd!9876' AND rate = '100%'".to_string(),
                ..mk_entry(1_700_000_001_000, "mcp_agent", "")
            })
            .await
            .unwrap();

        store
            .insert(AuditLogEntry {
                caller_id: Some("tab-1".to_string()),
                sql_redacted: "UPDATE orders SET status = 'PAID' WHERE id = 9".to_string(),
                action_category: "WriteDml".to_string(),
                policy_decision: "Ask".to_string(),
                approval_result: Some("approved_once".to_string()),
                duration_ms: 35,
                ..mk_entry(1_700_000_002_000, "user", "")
            })
            .await
            .unwrap();

        let agent_rows = store
            .search(AuditFilter {
                caller_type: Some("mcp_agent".to_string()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(agent_rows.len(), 1);
        assert!(!agent_rows[0].sql_redacted.contains("SecretPwd!9876"));
        assert!(agent_rows[0].sql_redacted.contains("[REDACTED_SECRET]"));

        // Wildcard '%' in keyword MUST match literally, NOT match all rows!
        let pct_rows = store
            .search(AuditFilter {
                keyword: Some("100%".to_string()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(pct_rows.len(), 1);
        assert!(pct_rows[0].sql_redacted.contains("100%"));

        let no_pct_match = store
            .search(AuditFilter {
                keyword: Some("PAID%".to_string()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert!(no_pct_match.is_empty());

        let user_rows = store
            .search(AuditFilter {
                caller_type: Some("user".to_string()),
                ..Default::default()
            })
            .await
            .unwrap();
        assert_eq!(user_rows.len(), 1);
        assert_eq!(user_rows[0].approval_result.as_deref(), Some("approved_once"));

        // Verify bounded capacity pruning
        let bounded = AuditStore::with_max_entries(dir.join("bounded.db"), Arc::clone(&redactor), 10);
        for i in 0..15 {
            bounded
                .insert(mk_entry(
                    1_700_000_000_000 + i,
                    "user",
                    &format!("SELECT {i}"),
                ))
                .await
                .unwrap();
        }
        let remaining = bounded.search(AuditFilter::default()).await.unwrap();
        assert_eq!(remaining.len(), 10);
        assert_eq!(remaining[0].sql_redacted, "SELECT 14");
        assert_eq!(remaining[9].sql_redacted, "SELECT 5");

        let tpls = generate_least_privilege_sql_templates(Some("mysql"), Some("shop"));
        assert_eq!(tpls.len(), 2);
        assert!(tpls[0].sql.contains("GRANT SELECT, SHOW VIEW ON `shop`.*"));
        assert!(tpls[1].sql.contains("default_transaction_read_only = on"));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
