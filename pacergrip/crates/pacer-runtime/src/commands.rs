use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex as StdMutex, RwLock};
use std::time::{Duration, Instant};

use chrono::Local;
use serde::{Deserialize, Serialize};
/// Platform-agnostic streaming event sink bridging desktop Tauri Channels and HarmonyOS N-API queues.
pub struct EventSink<T> {
    sender: Arc<dyn Fn(T) -> Result<(), String> + Send + Sync>,
}

impl<T> Clone for EventSink<T> {
    fn clone(&self) -> Self {
        Self {
            sender: Arc::clone(&self.sender),
        }
    }
}

impl<T> EventSink<T> {
    pub fn new(f: impl Fn(T) -> Result<(), String> + Send + Sync + 'static) -> Self {
        Self {
            sender: Arc::new(f),
        }
    }

    pub fn send(&self, value: T) -> Result<(), String> {
        (self.sender)(value)
    }
}
use tokio::sync::{mpsc, oneshot, Mutex as AsyncMutex, RwLock as AsyncRwLock};
use uuid::Uuid;
use zeroize::Zeroize;

use pacer_core::files::{
    canonicalize_existing_path, canonicalize_target_path, is_path_within_any_root,
    reject_traversal_components,
};

use pacer_core::{
    load_vault_passwords_checked, save_vault_passwords, write_atomic_restricted_file, AuditEvent,
    CapabilityFlags, ColumnMeta, ConnectionFingerprint, ConnectionMode, ConnectionOptionsConfig,
    ConnectionProfile, CoreError, DatabaseMeta, DbBackend, DbEngineType, DbeaverDiscoveryItem,
    DesktopMdmPolicy, DirectConfig, EnvLevel, ExplainResult, ExtensionMeta, ExtensionRegistry,
    FileStatsDto, ForeignKeyMeta, IndexMeta, MarkdownSqlBlock, ObjectSearchHit, OpenedFileDto,
    PingMetrics, PreExecuteDecision, QueryChunk, QueryExportProgress, QueryExportResult,
    QueryHistoryEntry, QueryReq, QuerySummary, RoutineMeta, SqlScriptProgress, SqlScriptRunResult,
    SshTunnelConfig, SslConfig, TableMeta, TransactionStatus, VaultLoadOutcome, WorkspaceFileEntry,
    WorkspaceProject, XlsxSheetPreview,
};
use pacer_dbeaver_io::{
    build_jdbc_url, build_limited_select_sql, build_sql_dump_footer, build_sql_dump_header,
    discover_local_dbeaver_files, export_to_dbeaver_dbp_bytes, export_to_dbeaver_folder,
    export_to_dbeaver_json_with_folders, import_dbeaver_from_path, is_sensitive_property_key,
    parse_connection_url, parse_dbeaver_text, read_xlsx_sheet_preview, sanitize_connection_url,
    sanitize_sql_comment_value, strip_sensitive_driver_properties, write_csv_row,
    write_sql_dump_insert_batch, write_sql_dump_table_header, write_xlsx_file,
    ImportedDbeaverConnection, SqlDumpFormatOptions, SqlScriptStreamReader, StreamingXlsxWriter,
    MAX_XLSX_PREVIEW_ROWS,
};
use pacer_drivers::{
    connect_direct_with_local_drivers, create_demo_sqlite_db, sanitize_odbc_connection_string,
    test_local_jdbc_driver, test_local_odbc_driver, validate_driver_class_name,
    validate_safe_jar_file_name, LocalDriverRegistry,
};
pub use pacer_drivers::{LocalDriverOverviewDto, LocalDriverTestResultDto};
use pacer_sql_ast::{
    analyze_sql, extract_markdown_sql_blocks, extract_statement_at_cursor, format_sql,
    ScriptAnalysis, SqlAccessKind,
};

use crate::files::{
    ensure_demo_markdown_file, list_workspace_files, open_text_file, save_text_file,
};

#[cfg(feature = "pacer-extension")]
pub use pacer_client::PacerClient;

const MAX_HISTORY_ENTRIES: usize = 2_000;
const DEFAULT_PROJECT_ID: &str = "default-project";
const MAX_DBEAVER_IMPORT_TEXT_BYTES: usize = 50 * 1024 * 1024;
const APPROVED_PATHS_FILE: &str = "approved_paths.json";
const MAX_PERSISTED_APPROVED_FILES: usize = 256;
const MAX_PERSISTED_APPROVED_DIRS: usize = 64;

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
struct PersistedApprovedPaths {
    #[serde(default)]
    read_files: Vec<String>,
    #[serde(default)]
    write_files: Vec<String>,
    #[serde(default)]
    dirs: Vec<String>,
}

fn paths_match(a: &Path, b: &Path) -> bool {
    let an = normalize_display_path(a);
    let bn = normalize_display_path(b);
    #[cfg(target_os = "windows")]
    {
        an.eq_ignore_ascii_case(&bn)
    }
    #[cfg(not(target_os = "windows"))]
    {
        an == bn
    }
}

fn path_set_contains(set: &HashSet<PathBuf>, target: &Path) -> bool {
    #[cfg(target_os = "windows")]
    {
        if set.contains(target) {
            return true;
        }
        let tn = normalize_display_path(target);
        set.iter()
            .any(|p| normalize_display_path(p).eq_ignore_ascii_case(&tn))
    }
    #[cfg(not(target_os = "windows"))]
    {
        set.contains(target)
    }
}

fn push_bounded_display_path(list: &mut Vec<String>, value: String, max_len: usize) {
    #[cfg(target_os = "windows")]
    list.retain(|existing| !existing.eq_ignore_ascii_case(&value));
    #[cfg(not(target_os = "windows"))]
    list.retain(|existing| existing != &value);
    list.push(value);
    if list.len() > max_len {
        let excess = list.len() - max_len;
        list.drain(..excess);
    }
}

#[derive(Clone)]
pub struct CachedBackend {
    pub backend: Arc<dyn DbBackend>,
    pub last_used: Arc<StdMutex<Instant>>,
    pub idle_evict_secs: u64,
}

impl CachedBackend {
    fn new(backend: Arc<dyn DbBackend>, idle_evict_secs: u64) -> Self {
        Self {
            backend,
            last_used: Arc::new(StdMutex::new(Instant::now())),
            idle_evict_secs,
        }
    }

    pub fn touch(&self) {
        if let Ok(mut guard) = self.last_used.lock() {
            *guard = Instant::now();
        }
    }

    pub(crate) fn idle_secs(&self) -> u64 {
        self.last_used
            .lock()
            .map(|g| g.elapsed().as_secs())
            .unwrap_or(0)
    }
}

pub const SESSION_KEY_SEPARATOR: &str = "@@session@@";

fn is_in_memory_sqlite_profile(profile: &ConnectionProfile) -> bool {
    if !matches!(profile.db_type, DbEngineType::Sqlite) {
        return false;
    }
    let direct = match &profile.mode {
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => d,
        _ => return false,
    };
    let raw_db = direct
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or_else(|| {
            let u = direct.jdbc_url.trim();
            let stripped = u
                .strip_prefix("jdbc:sqlite:")
                .or_else(|| u.strip_prefix("sqlite://"))
                .or_else(|| u.strip_prefix("sqlite:"))
                .unwrap_or(u);
            let without_query = stripped.split('?').next().unwrap_or(stripped).trim();
            if without_query.is_empty() {
                None
            } else {
                Some(without_query.to_string())
            }
        });
    match raw_db {
        Some(s) => {
            let low = s.to_ascii_lowercase();
            low == ":memory:" || low.starts_with("file::memory:")
        }
        None => false,
    }
}

pub(crate) fn build_session_cache_key(
    profile: &ConnectionProfile,
    session_id: Option<&str>,
) -> String {
    let trimmed = session_id.map(str::trim).filter(|s| !s.is_empty());
    let Some(sid) = trimmed else {
        return profile.id.clone();
    };
    if sid.eq_ignore_ascii_case("default") || is_in_memory_sqlite_profile(profile) {
        return profile.id.clone();
    }
    format!("{}{SESSION_KEY_SEPARATOR}{sid}", profile.id)
}

pub struct RunningQueryHandle {
    pub cancel_tx: oneshot::Sender<()>,
    pub backend: Arc<dyn DbBackend>,
}

struct DirectPathValidationCtx {
    storage_base: PathBuf,
    demo_sqlite: PathBuf,
    plugins_dir: PathBuf,
    existing_canon_paths: HashSet<PathBuf>,
    readable_dirs: Vec<PathBuf>,
    temp_root: Option<PathBuf>,
}

pub struct AppStateInner {
    pub projects: RwLock<Vec<WorkspaceProject>>,
    pub connections: RwLock<Vec<ConnectionProfile>>,
    /// Active session + persisted passwords in memory.
    pub passwords: RwLock<HashMap<String, String>>,
    /// Subset of passwords persisted to disk (`Save: Forever`).
    pub persisted_passwords: RwLock<HashMap<String, String>>,
    /// Non-empty when an existing `credentials.dat` failed to unlock at startup (RM1).
    /// While set, `persist_vault()` refuses to overwrite `credentials.dat` to prevent silent data loss.
    pub vault_locked_error: RwLock<Option<String>>,
    pub active_backends: AsyncRwLock<HashMap<String, CachedBackend>>,
    pub session_search_paths: RwLock<HashMap<String, Vec<String>>>,
    pub connect_locks: AsyncRwLock<HashMap<String, Arc<AsyncMutex<()>>>>,
    pub running_queries: AsyncRwLock<HashMap<String, RunningQueryHandle>>,
    pub history: RwLock<Vec<QueryHistoryEntry>>,
    pub history_dirty: Arc<AtomicBool>,
    pub extensions: ExtensionRegistry,
    #[cfg(feature = "pacer-extension")]
    pub pacer_server: Arc<crate::pacer_server::PacerServerState>,
    pub local_drivers: Arc<LocalDriverRegistry>,
    pub mcp_server: Arc<crate::mcp_server::McpServerState>,
    pub redactor: Arc<pacer_security::Redactor>,
    pub secret_vault: Arc<pacer_security::LayeredSecretVault>,
    pub audit_store: Arc<crate::audit_store::AuditStore>,
    pub approval: Arc<crate::approval::ApprovalCoordinator>,
    pub io_jobs: Arc<pacer_io::IoJobManager>,
    pub connection_policies: RwLock<HashMap<String, pacer_sql_ast::ConnectionPolicy>>,
    pub mdm_policy: RwLock<DesktopMdmPolicy>,
    pub last_activity_epoch_ms: AtomicI64,
    pub last_synced_audit_ts_ms: AtomicI64,
    pub storage_dir: PathBuf,
    pub is_portable: bool,
    pub approved_read_paths: RwLock<HashSet<PathBuf>>,
    pub approved_write_paths: RwLock<HashSet<PathBuf>>,
    pub approved_dirs: RwLock<HashSet<PathBuf>>,
    pub approved_config_paths: RwLock<HashSet<PathBuf>>,
    pub cloud_sync_passphrase: RwLock<Option<zeroize::Zeroizing<String>>>,
    persisted_approved_paths: StdMutex<PersistedApprovedPaths>,
}

#[derive(Clone)]
pub struct AppState(Arc<AppStateInner>);

impl std::ops::Deref for AppState {
    type Target = AppStateInner;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl AppState {
    pub fn new(storage_dir: PathBuf, is_portable: bool) -> Self {
        pacer_drivers::ensure_tls_provider();
        let mut projects = load_projects_from_disk(&storage_dir);
        if projects.is_empty() {
            projects.push(default_workspace_project());
        }
        let valid_project_ids: Vec<String> = projects.iter().map(|p| p.id.clone()).collect();
        let fallback_project_id = valid_project_ids[0].clone();

        let mut connections = load_connections_from_disk(&storage_dir);
        let (persisted, vault_locked_error) = match load_vault_passwords_checked(
            &storage_dir,
            is_portable,
        ) {
            VaultLoadOutcome::Loaded(map) => (map, None),
            VaultLoadOutcome::Missing => (HashMap::new(), None),
            VaultLoadOutcome::UnlockFailed(reason) => {
                log::error!(
                        "Startup vault unlock failed for '{}': {reason}; vault writes locked to avoid data loss",
                        storage_dir.display()
                    );
                (HashMap::new(), Some(reason))
            }
        };
        for profile in &mut connections {
            let needs_project = match profile.project_id.as_deref() {
                Some(pid) => !valid_project_ids.iter().any(|id| id == pid),
                None => true,
            };
            if needs_project {
                profile.project_id = Some(fallback_project_id.clone());
            }
            if let ConnectionMode::Direct(ref mut d)
            | ConnectionMode::Hybrid {
                direct: ref mut d, ..
            } = profile.mode
            {
                sanitize_direct_config_in_place(d);
                if vault_locked_error.is_none() {
                    d.has_saved_password = persisted.contains_key(&profile.id);
                }
            }
        }
        let history = load_history_from_disk(&storage_dir);
        let _ = std::fs::create_dir_all(storage_dir.join("consoles"));
        let _ = std::fs::create_dir_all(storage_dir.join("plugins"));
        let _ = std::fs::create_dir_all(storage_dir.join("docs"));
        let _ = std::fs::create_dir_all(storage_dir.join("exports"));
        let _ = std::fs::create_dir_all(storage_dir.join("projects"));

        let local_drivers = Arc::new(LocalDriverRegistry::new(&storage_dir));
        let mut initial_dirs = HashSet::new();
        for proj in &projects {
            if let Some(ref rd) = proj.root_dir {
                if let Ok(canon) = canonicalize_existing_path(Path::new(rd)) {
                    if canon.is_dir() {
                        initial_dirs.insert(canon);
                    }
                }
            }
        }
        if let Some(custom_drv_dir) = local_drivers.custom_drivers_dir() {
            if let Ok(canon) = canonicalize_existing_path(&custom_drv_dir) {
                if canon.is_dir() {
                    initial_dirs.insert(canon);
                }
            }
        }

        #[cfg(feature = "pacer-extension")]
        let pacer_server = crate::pacer_server::PacerServerState::load(&storage_dir, &persisted);
        #[allow(unused_mut)]
        let mut extensions = ExtensionRegistry::new();
        #[cfg(feature = "pacer-extension")]
        extensions.register_governance(Arc::new(
            crate::pacer_server::PacerGovernanceExtension::new(Arc::clone(&pacer_server)),
        ));

        let mcp_server = crate::mcp_server::McpServerState::load(&storage_dir);
        let redactor = pacer_security::Redactor::global();
        for secret_val in persisted.values() {
            use pacer_security::OutputRedactor as _;
            redactor.register_secret(secret_val);
        }
        let secret_vault = Arc::new(pacer_security::LayeredSecretVault::new(
            &storage_dir,
            !is_portable,
            Arc::clone(&redactor),
        ));
        let audit_store = Arc::new(crate::audit_store::AuditStore::new(
            storage_dir.join("audit.db"),
            Arc::clone(&redactor),
        ));
        let approval = Arc::new(crate::approval::ApprovalCoordinator::new());
        let io_jobs = Arc::new(pacer_io::IoJobManager::new());
        let connection_policies =
            crate::studio_features::load_connection_policies_from_disk(&storage_dir);

        let state = Self(Arc::new(AppStateInner {
            projects: RwLock::new(projects),
            connections: RwLock::new(connections),
            passwords: RwLock::new(persisted.clone()),
            persisted_passwords: RwLock::new(persisted),
            vault_locked_error: RwLock::new(vault_locked_error),
            active_backends: AsyncRwLock::new(HashMap::new()),
            session_search_paths: RwLock::new(HashMap::new()),
            connect_locks: AsyncRwLock::new(HashMap::new()),
            running_queries: AsyncRwLock::new(HashMap::new()),
            history: RwLock::new(history),
            history_dirty: Arc::new(AtomicBool::new(false)),
            extensions,
            #[cfg(feature = "pacer-extension")]
            pacer_server,
            local_drivers,
            mcp_server,
            redactor,
            secret_vault,
            audit_store,
            approval,
            io_jobs,
            connection_policies: RwLock::new(connection_policies),
            mdm_policy: RwLock::new(
                DesktopMdmPolicy::default()
                    .with_enterprise_build_restrictions(cfg!(feature = "enterprise-managed")),
            ),
            last_activity_epoch_ms: AtomicI64::new(chrono::Utc::now().timestamp_millis()),
            last_synced_audit_ts_ms: AtomicI64::new(0),
            storage_dir,
            is_portable,
            approved_read_paths: RwLock::new(HashSet::new()),
            approved_write_paths: RwLock::new(HashSet::new()),
            approved_dirs: RwLock::new(initial_dirs),
            approved_config_paths: RwLock::new(HashSet::new()),
            cloud_sync_passphrase: RwLock::new(None),
            persisted_approved_paths: StdMutex::new(PersistedApprovedPaths::default()),
        }));

        state.load_persisted_approved_paths();

        // Pre-authorize existing non-protected local paths already persisted on user profiles.
        if let Ok(conns) = state.connections.read() {
            let storage_base = canonicalize_existing_path(&state.storage_dir)
                .unwrap_or_else(|_| state.storage_dir.clone());
            let demo_sqlite = storage_base.join("demo_store.sqlite");
            if let Ok(mut approved) = state.approved_config_paths.write() {
                for profile in conns.iter() {
                    if let ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } =
                        &profile.mode
                    {
                        for (field, raw) in collect_direct_local_paths(d) {
                            if reject_traversal_components(Path::new(&raw)).is_err() {
                                continue;
                            }
                            let expanded = if field == "ssh.key_file" {
                                expand_tilde_path(&raw)
                            } else {
                                PathBuf::from(&raw)
                            };
                            if let Ok(canon) = canonicalize_target_path(&expanded, false) {
                                if canon == demo_sqlite
                                    || (!state.is_protected_storage_target(&canon)
                                        && !is_path_within_any_root(
                                            &canon,
                                            std::slice::from_ref(&storage_base),
                                        ))
                                {
                                    approved.insert(canon);
                                }
                            }
                        }
                    }
                }
            }
        }

        state
    }

    fn protected_storage_paths(&self) -> Vec<PathBuf> {
        let protected_names = [
            "credentials.dat",
            "credentials.dat.bak",
            "vault.key",
            "vault_v3.key",
            "vault.dpapi",
            "vault_v3.dpapi",
            "vault_v4_gcm.json",
            "vault_v4.dpapi",
            ".vault_v4.seed",
            "audit.db",
            "audit.db-wal",
            "audit.db-shm",
            "approved_paths.json",
            "connection_policies.json",
            "connections.json",
            "projects.json",
            "history.json",
            "pacer_server.json",
            "local_drivers.json",
            "mcp_config.json",
            "mcp_audit.json",
            "demo_store.sqlite",
            ".pacer-portable",
            "pacer.portable",
        ];
        let base = canonicalize_existing_path(&self.storage_dir)
            .unwrap_or_else(|_| self.storage_dir.clone());
        protected_names
            .into_iter()
            .map(|name| base.join(name))
            .collect()
    }

    pub(crate) fn is_protected_storage_target(&self, canonical_target: &Path) -> bool {
        if let Ok(base) = canonicalize_existing_path(&self.storage_dir) {
            if canonical_target == base {
                return true;
            }
            if canonical_target.parent() == Some(base.as_path()) {
                if let Some(fname) = canonical_target.file_name().and_then(|n| n.to_str()) {
                    if fname.starts_with('.') || fname.ends_with(".tmp") {
                        return true;
                    }
                }
            }
        }
        let protected = self.protected_storage_paths();
        is_path_within_any_root(canonical_target, &protected)
    }

    fn canonical_writable_dirs(&self) -> Vec<PathBuf> {
        let mut dirs = Vec::new();
        for sub in ["consoles", "docs", "exports", "projects"] {
            if let Ok(c) = canonicalize_existing_path(&self.storage_dir.join(sub)) {
                dirs.push(c);
            }
        }
        if let Ok(guard) = self.approved_dirs.read() {
            dirs.extend(guard.iter().cloned());
        }
        dirs
    }

    fn is_protected_root_dir(&self, canonical_target: &Path) -> bool {
        if let Ok(base) = canonicalize_existing_path(&self.storage_dir) {
            if canonical_target == base {
                return true;
            }
            for sub in ["consoles", "docs", "exports", "plugins", "projects"] {
                if let Ok(c) = canonicalize_existing_path(&self.storage_dir.join(sub)) {
                    if canonical_target == c {
                        return true;
                    }
                }
            }
        }
        if self
            .approved_dirs
            .read()
            .is_ok_and(|g| path_set_contains(&g, canonical_target))
        {
            return true;
        }
        if let Ok(projects) = self.projects.read() {
            for proj in projects.iter() {
                if let Some(ref rd) = proj.root_dir {
                    if canonicalize_existing_path(Path::new(rd))
                        .is_ok_and(|c| paths_match(canonical_target, &c))
                    {
                        return true;
                    }
                }
            }
        }
        false
    }

    fn is_inside_plugins_dir(&self, canonical_target: &Path) -> bool {
        if let Ok(plugins_dir) = canonicalize_existing_path(&self.storage_dir.join("plugins")) {
            is_path_within_any_root(canonical_target, &[plugins_dir])
        } else {
            false
        }
    }

    fn is_active_demo_handbook(&self, canonical_target: &Path) -> bool {
        let handbook = self.storage_dir.join("示例查询手册.md");
        if let Ok(canon) = canonicalize_target_path(&handbook, false) {
            paths_match(canonical_target, &canon)
        } else {
            false
        }
    }

    fn is_default_workspace_covered_dir(&self, canonical_target: &Path) -> bool {
        let mut defaults = Vec::new();
        for sub in ["consoles", "docs", "exports", "projects"] {
            if let Ok(c) = canonicalize_existing_path(&self.storage_dir.join(sub)) {
                defaults.push(c);
            }
        }
        is_path_within_any_root(canonical_target, &defaults)
    }

    fn is_default_workspace_covered_file(&self, canonical_target: &Path) -> bool {
        self.is_active_demo_handbook(canonical_target)
            || self.is_default_workspace_covered_dir(canonical_target)
    }

    fn load_persisted_approved_paths(&self) {
        let path = self.storage_dir.join(APPROVED_PATHS_FILE);
        let Ok(raw) = std::fs::read_to_string(&path) else {
            return;
        };
        let parsed = match serde_json::from_str::<PersistedApprovedPaths>(&raw) {
            Ok(p) => p,
            Err(err) => {
                log::warn!("Ignoring malformed {APPROVED_PATHS_FILE}: {err}");
                return;
            }
        };
        let storage_base = canonicalize_existing_path(&self.storage_dir)
            .unwrap_or_else(|_| self.storage_dir.clone());
        let mut sanitized = PersistedApprovedPaths::default();

        for raw_dir in parsed.dirs {
            if reject_traversal_components(Path::new(&raw_dir)).is_err() {
                continue;
            }
            if let Ok(canon) = canonicalize_existing_path(Path::new(&raw_dir)) {
                if !canon.is_dir()
                    || self.is_protected_storage_target(&canon)
                    || self.is_inside_plugins_dir(&canon)
                {
                    continue;
                }
                if let Ok(mut g) = self.approved_dirs.write() {
                    g.insert(canon.clone());
                }
                if !self.is_default_workspace_covered_dir(&canon) {
                    push_bounded_display_path(
                        &mut sanitized.dirs,
                        normalize_display_path(&canon),
                        MAX_PERSISTED_APPROVED_DIRS,
                    );
                }
            }
        }

        for raw_file in parsed.read_files {
            if reject_traversal_components(Path::new(&raw_file)).is_err() {
                continue;
            }
            if let Ok(canon) = canonicalize_existing_path(Path::new(&raw_file)) {
                if !canon.is_file()
                    || self.is_protected_storage_target(&canon)
                    || self.is_inside_plugins_dir(&canon)
                {
                    continue;
                }
                if let Ok(mut g) = self.approved_read_paths.write() {
                    g.insert(canon.clone());
                }
                if let Ok(mut g) = self.approved_config_paths.write() {
                    g.insert(canon.clone());
                }
                if !self.is_default_workspace_covered_file(&canon) {
                    push_bounded_display_path(
                        &mut sanitized.read_files,
                        normalize_display_path(&canon),
                        MAX_PERSISTED_APPROVED_FILES,
                    );
                }
            }
        }

        for raw_file in parsed.write_files {
            if reject_traversal_components(Path::new(&raw_file)).is_err() {
                continue;
            }
            if let Ok(canon) = canonicalize_target_path(Path::new(&raw_file), false) {
                let directly_in_storage_root = canon
                    .parent()
                    .is_some_and(|p| paths_match(p, &storage_base));
                if self.is_protected_storage_target(&canon)
                    || self.is_inside_plugins_dir(&canon)
                    || (directly_in_storage_root && !self.is_active_demo_handbook(&canon))
                {
                    continue;
                }
                if let Ok(mut g) = self.approved_write_paths.write() {
                    g.insert(canon.clone());
                }
                if let Ok(mut g) = self.approved_config_paths.write() {
                    g.insert(canon.clone());
                }
                if !self.is_default_workspace_covered_file(&canon) {
                    push_bounded_display_path(
                        &mut sanitized.write_files,
                        normalize_display_path(&canon),
                        MAX_PERSISTED_APPROVED_FILES,
                    );
                }
            }
        }

        if let Ok(mut guard) = self.persisted_approved_paths.lock() {
            *guard = sanitized;
        }
    }

    fn save_persisted_approved_paths_locked(&self, grants: &PersistedApprovedPaths) {
        let target = self.storage_dir.join(APPROVED_PATHS_FILE);
        match serde_json::to_vec_pretty(grants) {
            Ok(bytes) => {
                if let Err(err) = write_atomic_restricted_file(&target, &bytes) {
                    log::warn!("Failed to persist {APPROVED_PATHS_FILE}: {err}");
                }
            }
            Err(err) => {
                log::warn!("Failed to serialize {APPROVED_PATHS_FILE}: {err}");
            }
        }
    }

    fn persist_approved_read(&self, canon: &Path, allow_write: bool) {
        if self.is_protected_storage_target(canon)
            || self.is_inside_plugins_dir(canon)
            || self.is_default_workspace_covered_file(canon)
        {
            return;
        }
        let display = normalize_display_path(canon);
        if let Ok(mut guard) = self.persisted_approved_paths.lock() {
            push_bounded_display_path(
                &mut guard.read_files,
                display.clone(),
                MAX_PERSISTED_APPROVED_FILES,
            );
            if allow_write {
                push_bounded_display_path(
                    &mut guard.write_files,
                    display,
                    MAX_PERSISTED_APPROVED_FILES,
                );
            }
            self.save_persisted_approved_paths_locked(&guard);
        }
    }

    fn persist_approved_write(&self, canon: &Path) {
        let storage_base = canonicalize_existing_path(&self.storage_dir)
            .unwrap_or_else(|_| self.storage_dir.clone());
        let directly_in_storage_root = canon
            .parent()
            .is_some_and(|p| paths_match(p, &storage_base));
        if self.is_protected_storage_target(canon)
            || self.is_inside_plugins_dir(canon)
            || self.is_default_workspace_covered_file(canon)
            || directly_in_storage_root
        {
            return;
        }
        let display = normalize_display_path(canon);
        if let Ok(mut guard) = self.persisted_approved_paths.lock() {
            push_bounded_display_path(
                &mut guard.write_files,
                display,
                MAX_PERSISTED_APPROVED_FILES,
            );
            self.save_persisted_approved_paths_locked(&guard);
        }
    }

    fn persist_approved_dir(&self, canon: &Path) {
        if self.is_protected_storage_target(canon)
            || self.is_inside_plugins_dir(canon)
            || self.is_default_workspace_covered_dir(canon)
        {
            return;
        }
        let display = normalize_display_path(canon);
        if let Ok(mut guard) = self.persisted_approved_paths.lock() {
            push_bounded_display_path(&mut guard.dirs, display, MAX_PERSISTED_APPROVED_DIRS);
            self.save_persisted_approved_paths_locked(&guard);
        }
    }

    fn validate_managed_entry_path(&self, raw: &str) -> Result<PathBuf, String> {
        let canon = canonicalize_existing_path(Path::new(raw)).map_err(map_err)?;
        if self.is_protected_storage_target(&canon) {
            return Err("安全限制：禁止修改或删除内部状态或凭据文件".to_string());
        }
        if let Ok(plugins_dir) = canonicalize_existing_path(&self.storage_dir.join("plugins")) {
            if is_path_within_any_root(&canon, &[plugins_dir]) {
                return Err("安全限制：禁止通过脚本管理器修改本地插件目录".to_string());
            }
        }
        if self.is_protected_root_dir(&canon) {
            return Err("安全限制：禁止直接重命名或删除工作区/项目根目录本身".to_string());
        }
        let dirs = self.canonical_writable_dirs();
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        Err(format!(
            "安全限制：拒绝操作未授权目录之外的路径 ({raw})"
        ))
    }

    pub(crate) fn canonical_readable_dirs(&self) -> Vec<PathBuf> {
        let mut dirs = self.canonical_writable_dirs();
        if let Ok(c) = canonicalize_existing_path(&self.storage_dir.join("plugins")) {
            dirs.push(c);
        }
        dirs
    }

    fn dbeaver_discovery_roots() -> Vec<PathBuf> {
        let mut roots = Vec::new();
        if let Ok(appdata) = std::env::var("APPDATA") {
            roots.push(PathBuf::from(&appdata).join("DBeaverData"));
        }
        if let Ok(userprofile) = std::env::var("USERPROFILE") {
            roots.push(PathBuf::from(&userprofile).join(".dbeaver4"));
            roots.push(
                PathBuf::from(&userprofile)
                    .join("AppData")
                    .join("Roaming")
                    .join("DBeaverData"),
            );
        }
        if let Ok(home) = std::env::var("HOME") {
            let h = PathBuf::from(&home);
            roots.push(h.join("Library").join("DBeaverData"));
            roots.push(h.join(".local").join("share").join("DBeaverData"));
            roots.push(h.join(".dbeaver4"));
        }
        roots
            .into_iter()
            .filter_map(|p| canonicalize_existing_path(&p).ok())
            .collect()
    }

    pub(crate) fn validate_read_path(&self, raw: &str) -> Result<PathBuf, String> {
        let canon = canonicalize_existing_path(Path::new(raw)).map_err(map_err)?;
        if self.is_protected_storage_target(&canon) {
            return Err("安全限制：禁止直接读取内部状态或凭据库文件".to_string());
        }
        if self
            .approved_read_paths
            .read()
            .is_ok_and(|g| path_set_contains(&g, &canon))
            || self
                .approved_write_paths
                .read()
                .is_ok_and(|g| path_set_contains(&g, &canon))
        {
            return Ok(canon);
        }
        if self.is_active_demo_handbook(&canon) {
            return Ok(canon);
        }
        let dirs = self.canonical_readable_dirs();
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        Err(format!(
            "安全限制：拒绝读取未授权工作区或未通过系统对话框选择的文件 ({raw})"
        ))
    }

    pub(crate) fn validate_write_path_pub(&self, raw: &str) -> Result<PathBuf, String> {
        self.validate_write_path(raw)
    }

    pub(crate) fn get_profile_pub(&self, profile_id: &str) -> Result<ConnectionProfile, String> {
        self.get_profile(profile_id)
    }

    pub(crate) fn server_allows_local_mcp(&self) -> bool {
        #[cfg(feature = "pacer-extension")]
        {
            if !self.pacer_server.is_connected() {
                return false;
            }
            let mdm = self.effective_mdm_policy();
            if mdm.enterprise_managed_active {
                mdm.allow_local_mcp_managed
            } else {
                self.pacer_server.server_allows_local_mcp() || mdm.allow_local_mcp_managed
            }
        }
        #[cfg(not(feature = "pacer-extension"))]
        {
            false
        }
    }

    /// Returns the effective desktop MDM policy merged with compile-time enterprise build guards.
    pub fn effective_mdm_policy(&self) -> DesktopMdmPolicy {
        let base = self
            .mdm_policy
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        base.with_enterprise_build_restrictions(cfg!(feature = "enterprise-managed"))
    }

    pub fn set_mdm_policy(&self, policy: DesktopMdmPolicy) {
        if let Ok(mut guard) = self.mdm_policy.write() {
            *guard = policy
                .with_enterprise_build_restrictions(cfg!(feature = "enterprise-managed"));
        }
    }

    pub fn reset_mdm_policy(&self) {
        self.set_mdm_policy(DesktopMdmPolicy::default());
    }

    pub fn touch_activity(&self) {
        self.last_activity_epoch_ms
            .store(chrono::Utc::now().timestamp_millis(), Ordering::Relaxed);
    }

    pub fn set_last_activity_epoch_ms(&self, epoch_ms: i64) {
        self.last_activity_epoch_ms
            .store(epoch_ms, Ordering::Relaxed);
    }

    /// Immediately wipes and zeroizes in-memory passwords, locks the secret vault key cache,
    /// clears transient cloud sync passphrase, and evicts active direct DB sessions.
    pub async fn lock_vault_now(&self) -> crate::studio_features::VaultLockResult {
        let mut cleared_passwords = 0usize;
        if let Ok(mut pwds) = self.passwords.write() {
            for (_, mut val) in pwds.drain() {
                val.zeroize();
                cleared_passwords += 1;
            }
        }
        if let Ok(mut pass) = self.cloud_sync_passphrase.write() {
            *pass = None;
        }
        let vault_status = self.secret_vault.lock_now();

        let direct_ids: Vec<String> = self
            .connections
            .read()
            .map(|list| {
                list.iter()
                    .filter(|p| {
                        matches!(
                            p.mode,
                            ConnectionMode::Direct(_)
                                | ConnectionMode::Hybrid {
                                    prefer_server_proxy: false,
                                    ..
                                }
                        )
                    })
                    .map(|p| p.id.clone())
                    .collect()
            })
            .unwrap_or_default();

        let evicted_connections = if direct_ids.is_empty() {
            0
        } else {
            let mut removed = Vec::new();
            let mut evicted_keys = Vec::new();
            {
                let mut guard = self.active_backends.write().await;
                let matching_keys: Vec<String> = guard
                    .keys()
                    .filter(|k| {
                        direct_ids.iter().any(|id| {
                            k.as_str() == id.as_str()
                                || k.starts_with(&format!("{id}{SESSION_KEY_SEPARATOR}"))
                        })
                    })
                    .cloned()
                    .collect();
                for key in matching_keys {
                    if let Some(entry) = guard.remove(&key) {
                        evicted_keys.push(key);
                        removed.push(entry);
                    }
                }
            }
            if let Ok(mut sp) = self.session_search_paths.write() {
                for key in &evicted_keys {
                    sp.remove(key);
                }
            }
            let count = removed.len();
            if !removed.is_empty() {
                let _ = tokio::task::spawn_blocking(move || drop(removed)).await;
            }
            count
        };

        crate::studio_features::VaultLockResult {
            locked: true,
            cleared_passwords,
            evicted_connections,
            vault_status,
        }
    }

    /// Checks idle duration against MDM `vault_lock_timeout_sec`; locks the vault automatically
    /// when idle exceeds the threshold and emits a `vault:locked` notification event.
    pub async fn check_and_enforce_idle_vault_lock(&self) -> bool {
        let timeout_sec = self.effective_mdm_policy().vault_lock_timeout_sec;
        if timeout_sec == 0 {
            return false;
        }
        let now_ms = chrono::Utc::now().timestamp_millis();
        let last_ms = self.last_activity_epoch_ms.load(Ordering::Relaxed);
        let timeout_ms = i64::try_from(timeout_sec)
            .unwrap_or(i64::MAX / 1000)
            .saturating_mul(1000);
        if now_ms.saturating_sub(last_ms) < timeout_ms {
            return false;
        }

        let has_mem_pwds = self.passwords.read().is_ok_and(|g| !g.is_empty());
        let has_sync_pass = self.cloud_sync_passphrase.read().is_ok_and(|g| g.is_some());
        let has_vault_cache = self.secret_vault.has_unlocked_secret_cache();
        let has_active_direct = {
            let guard = self.active_backends.read().await;
            !guard.is_empty()
        };
        if !has_mem_pwds && !has_sync_pass && !has_vault_cache && !has_active_direct {
            return false;
        }

        let res = self.lock_vault_now().await;
        self.last_activity_epoch_ms.store(now_ms, Ordering::Relaxed);
        self.approval.emit_host_event(
            "vault:locked",
            serde_json::json!({
                "reason": "idle_timeout",
                "timeoutSec": timeout_sec,
                "clearedPasswords": res.cleared_passwords,
                "evictedConnections": res.evicted_connections,
            }),
        );
        true
    }

    pub(crate) async fn resolve_backend_pub(
        &self,
        profile_id: &str,
        password_override: Option<String>,
    ) -> Result<(ConnectionProfile, Arc<dyn DbBackend>), String> {
        self.resolve_backend(profile_id, password_override).await
    }

    pub fn set_host_event_emitter(&self, emitter: crate::approval::HostEventEmitter) {
        self.approval.set_emitter(emitter);
    }

    fn validate_write_path(&self, raw: &str) -> Result<PathBuf, String> {
        let canon = canonicalize_target_path(Path::new(raw), false).map_err(map_err)?;
        if self.is_protected_storage_target(&canon) {
            return Err("安全限制：禁止写入或覆盖内部状态或凭据库文件".to_string());
        }
        if self.is_inside_plugins_dir(&canon) {
            return Err("安全限制：禁止通过通用文件接口修改本地插件目录".to_string());
        }
        if self.is_active_demo_handbook(&canon) {
            return Ok(canon);
        }
        if self
            .approved_write_paths
            .read()
            .is_ok_and(|g| path_set_contains(&g, &canon))
        {
            return Ok(canon);
        }
        let dirs = self.canonical_writable_dirs();
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        Err(format!(
            "安全限制：拒绝写入未授权目录或未通过保存对话框选择的路径 ({raw})"
        ))
    }

    pub(crate) fn validate_dir_path(&self, raw: &str, for_write: bool) -> Result<PathBuf, String> {
        let canon = canonicalize_existing_path(Path::new(raw)).map_err(map_err)?;
        if !canon.is_dir() {
            return Err(format!("目录不存在: {raw}"));
        }
        let dirs = if for_write {
            self.canonical_writable_dirs()
        } else {
            self.canonical_readable_dirs()
        };
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        if for_write
            && canonicalize_existing_path(&self.storage_dir)
                .is_ok_and(|base| paths_match(&canon, &base))
        {
            return Err(
                "工作空间根目录包含内部配置，请切换到 projects、consoles 或 docs 子目录后再新建或保存文件"
                    .to_string(),
            );
        }
        Err(format!("安全限制：拒绝访问未授权工作区之外的目录 ({raw})"))
    }

    fn validate_import_dbeaver_path(&self, raw: &str) -> Result<PathBuf, String> {
        let canon = canonicalize_existing_path(Path::new(raw)).map_err(map_err)?;
        if self.is_protected_storage_target(&canon) {
            return Err("安全限制：禁止从内部凭据存储路径导入".to_string());
        }
        if self
            .approved_read_paths
            .read()
            .is_ok_and(|g| path_set_contains(&g, &canon))
        {
            return Ok(canon);
        }
        let mut dirs = self.canonical_readable_dirs();
        dirs.extend(Self::dbeaver_discovery_roots());
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        Err(format!(
            "安全限制：仅允许从已发现的 DBeaver 工作区、已挂载目录或通过文件选择框选定的路径导入 ({raw})"
        ))
    }

    fn validate_reveal_path(&self, raw: &str) -> Result<PathBuf, String> {
        let canon = canonicalize_existing_path(Path::new(raw)).map_err(map_err)?;
        if canonicalize_existing_path(&self.storage_dir)
            .is_ok_and(|base| paths_match(&canon, &base))
        {
            return Ok(canon);
        }
        if self.is_protected_storage_target(&canon) {
            return Err("安全限制：禁止直接定位内部凭据或状态文件".to_string());
        }
        if self.is_active_demo_handbook(&canon) {
            return Ok(canon);
        }
        if self
            .approved_read_paths
            .read()
            .is_ok_and(|g| path_set_contains(&g, &canon))
            || self
                .approved_write_paths
                .read()
                .is_ok_and(|g| path_set_contains(&g, &canon))
        {
            return Ok(canon);
        }
        let dirs = self.canonical_readable_dirs();
        if is_path_within_any_root(&canon, &dirs) {
            return Ok(canon);
        }
        Err(format!(
            "安全限制：拒绝在系统文件管理器中打开未授权路径 ({raw})"
        ))
    }

    fn approve_read_path(&self, canon: PathBuf, allow_write: bool) {
        if let Ok(mut g) = self.approved_read_paths.write() {
            g.insert(canon.clone());
        }
        if allow_write {
            if let Ok(mut g) = self.approved_write_paths.write() {
                g.insert(canon);
            }
        }
    }

    fn approve_write_path(&self, canon: PathBuf) {
        if let Ok(mut g) = self.approved_write_paths.write() {
            g.insert(canon);
        }
    }

    fn approve_dir(&self, canon: PathBuf) {
        if let Ok(mut g) = self.approved_dirs.write() {
            g.insert(canon);
        }
    }

    fn approve_config_path(&self, canon: PathBuf) {
        if let Ok(mut g) = self.approved_config_paths.write() {
            g.insert(canon);
        }
    }

    fn build_direct_path_validation_ctx(
        &self,
        existing_profile_id: Option<&str>,
    ) -> DirectPathValidationCtx {
        let storage_base = canonicalize_existing_path(&self.storage_dir)
            .unwrap_or_else(|_| self.storage_dir.clone());
        let demo_sqlite = storage_base.join("demo_store.sqlite");
        let plugins_dir = storage_base.join("plugins");
        let mut existing_canon_paths = HashSet::new();
        if let Some(saved) = saved_direct_for_id(self, existing_profile_id) {
            for (field, raw) in collect_direct_local_paths(&saved) {
                let expanded = if field == "ssh.key_file" {
                    expand_tilde_path(&raw)
                } else {
                    PathBuf::from(&raw)
                };
                if let Ok(c) = canonicalize_target_path(&expanded, false) {
                    existing_canon_paths.insert(c);
                }
            }
        }
        DirectPathValidationCtx {
            storage_base,
            demo_sqlite,
            plugins_dir,
            existing_canon_paths,
            readable_dirs: self.canonical_readable_dirs(),
            temp_root: canonicalize_existing_path(&std::env::temp_dir()).ok(),
        }
    }

    fn validate_single_direct_local_path(
        &self,
        field: &str,
        raw_path: &str,
        ctx: &DirectPathValidationCtx,
    ) -> Result<(), String> {
        if raw_path.contains('\0') {
            return Err(format!("安全限制：连接配置项 {field} 包含非法空字符"));
        }
        reject_traversal_components(Path::new(raw_path)).map_err(map_err)?;
        let expanded = if field == "ssh.key_file" {
            expand_tilde_path(raw_path)
        } else {
            PathBuf::from(raw_path)
        };
        let canon = canonicalize_target_path(&expanded, false).map_err(map_err)?;

        if field == "sqlite.database" && canon == ctx.demo_sqlite {
            return Ok(());
        }
        if self.is_protected_storage_target(&canon) {
            return Err(format!(
                "安全限制：连接配置项 {field} 禁止指向 Pacer 内部凭据库或状态文件 ({raw_path})"
            ));
        }
        if is_path_within_any_root(&canon, std::slice::from_ref(&ctx.plugins_dir)) {
            return Err(format!(
                "安全限制：连接配置项 {field} 禁止指向本地插件目录 ({raw_path})"
            ));
        }
        if field != "sqlite.database"
            && is_path_within_any_root(&canon, std::slice::from_ref(&ctx.storage_base))
        {
            return Err(format!(
                "安全限制：连接配置项 {field} 禁止指向 Pacer 内部存储目录 ({raw_path})"
            ));
        }

        let explicitly_approved = self
            .approved_config_paths
            .read()
            .is_ok_and(|g| path_set_contains(&g, &canon))
            || self
                .approved_read_paths
                .read()
                .is_ok_and(|g| path_set_contains(&g, &canon))
            || self
                .approved_write_paths
                .read()
                .is_ok_and(|g| path_set_contains(&g, &canon))
            || ctx.existing_canon_paths.contains(&canon)
            || is_path_within_any_root(&canon, &ctx.readable_dirs);
        if explicitly_approved {
            return Ok(());
        }

        let in_standard_dir = match field {
            "ssh.key_file" => standard_ssh_key_roots()
                .into_iter()
                .any(|root| is_path_within_any_root(&canon, &[root])),
            "socket_path" => standard_socket_roots()
                .into_iter()
                .any(|root| is_path_within_any_root(&canon, &[root])),
            "ssl.ca_cert" | "ssl.client_cert" | "ssl.client_key" => standard_ssl_cert_roots()
                .into_iter()
                .any(|root| is_path_within_any_root(&canon, &[root])),
            "sqlite.database" => ctx
                .temp_root
                .as_ref()
                .is_some_and(|t| is_path_within_any_root(&canon, std::slice::from_ref(t))),
            _ => false,
        };
        if in_standard_dir {
            return Ok(());
        }

        Err(format!(
            "安全限制：连接配置项 {field} 指向未授权的本地路径 ({raw_path})，请先通过系统文件选择对话框选择该文件或将其所在目录挂载到工作区"
        ))
    }

    /// Validates all local filesystem paths embedded in a `DirectConfig` (`sqlite` file path,
    /// `ssl.*` cert/key paths, `socket_path`, and `ssh.key_file`) against symlink traversal,
    /// protected app storage/vault paths, and unauthorized host directories (R5).
    fn validate_direct_config_paths(
        &self,
        direct: &DirectConfig,
        existing_profile_id: Option<&str>,
    ) -> Result<(), String> {
        if let Some(jar) = direct
            .external_driver_jar
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            validate_safe_jar_file_name(jar).map_err(map_err)?;
        }
        if let Some(cls) = direct
            .external_driver_class
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            validate_driver_class_name(cls).map_err(map_err)?;
        }
        let paths = collect_direct_local_paths(direct);
        if paths.is_empty() {
            return Ok(());
        }

        let ctx = self.build_direct_path_validation_ctx(existing_profile_id);
        for (field, raw_path) in paths {
            self.validate_single_direct_local_path(field, &raw_path, &ctx)?;
        }

        Ok(())
    }

    /// Strips any auxiliary local paths (`ssl.*`, `ssh.key_file`, `socket_path` / socket props)
    /// that fall outside the local allowlist during DBeaver batch imports (RM9), returning a list
    /// of stripped field descriptions so the import batch can continue safely with a warning.
    fn strip_disallowed_imported_auxiliary_paths(
        &self,
        direct: &mut DirectConfig,
        existing_profile_id: Option<&str>,
    ) -> Vec<String> {
        let ctx = self.build_direct_path_validation_ctx(existing_profile_id);
        let is_allowed = |field: &str, raw: &str| {
            self.validate_single_direct_local_path(field, raw, &ctx)
                .is_ok()
        };

        let mut stripped = Vec::new();
        if let Some(ref mut ssl) = direct.ssl {
            if let Some(ca) = ssl
                .ca_cert
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                if !is_allowed("ssl.ca_cert", ca) {
                    stripped.push(format!("ssl.ca_cert={ca}"));
                    ssl.ca_cert = None;
                }
            }
            if let Some(cert) = ssl
                .client_cert
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                if !is_allowed("ssl.client_cert", cert) {
                    stripped.push(format!("ssl.client_cert={cert}"));
                    ssl.client_cert = None;
                }
            }
            if let Some(key) = ssl
                .client_key
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                if !is_allowed("ssl.client_key", key) {
                    stripped.push(format!("ssl.client_key={key}"));
                    ssl.client_key = None;
                }
            }
        }
        if let Some(ref mut ssh) = direct.ssh {
            if let Some(kf) = ssh
                .key_file
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                if !is_allowed("ssh.key_file", kf) {
                    stripped.push(format!("ssh.key_file={kf}"));
                    ssh.key_file = None;
                }
            }
        }
        if let Some(sock) = direct
            .socket_path
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
        {
            if !is_allowed("socket_path", &sock) {
                stripped.push(format!("socket_path={sock}"));
                direct.socket_path = None;
                if direct.connection_type.as_deref() == Some("socket") {
                    direct.connection_type = Some("default".to_string());
                }
            }
        }
        let disallowed_sock_keys: Vec<(String, String)> = ["socket", "socketPath", "unixSocket"]
            .into_iter()
            .filter_map(|key| {
                let val = direct.driver_properties.get(key)?.trim();
                if !val.is_empty() && !is_allowed("socket_path", val) {
                    Some((key.to_string(), val.to_string()))
                } else {
                    None
                }
            })
            .collect();
        for (key, val) in disallowed_sock_keys {
            stripped.push(format!("driver_properties.{key}={val}"));
            direct.driver_properties.remove(&key);
        }
        stripped
    }

    pub(crate) async fn remove_exact_active_backend_key(&self, cache_key: &str) -> bool {
        let removed = {
            let mut guard = self.active_backends.write().await;
            guard.remove(cache_key)
        };
        if let Ok(mut sp) = self.session_search_paths.write() {
            sp.remove(cache_key);
        }
        let existed = removed.is_some();
        if let Some(handle) = removed {
            let _ = tokio::task::spawn_blocking(move || drop(handle)).await;
        }
        existed
    }

    async fn remove_active_backend(&self, profile_id: &str) -> bool {
        let session_prefix = format!("{profile_id}{SESSION_KEY_SEPARATOR}");
        let removed: Vec<CachedBackend> = {
            let mut guard = self.active_backends.write().await;
            let keys: Vec<String> = guard
                .keys()
                .filter(|k| k.as_str() == profile_id || k.starts_with(&session_prefix))
                .cloned()
                .collect();
            keys.into_iter()
                .filter_map(|k| guard.remove(&k))
                .collect()
        };
        if let Ok(mut sp) = self.session_search_paths.write() {
            sp.retain(|k, _| k.as_str() != profile_id && !k.starts_with(&session_prefix));
        }
        let existed = !removed.is_empty();
        if !removed.is_empty() {
            let _ = tokio::task::spawn_blocking(move || drop(removed)).await;
        }
        existed
    }

    async fn remove_active_backends(&self, profile_ids: &[String]) {
        let prefixes: Vec<String> = profile_ids
            .iter()
            .map(|id| format!("{id}{SESSION_KEY_SEPARATOR}"))
            .collect();
        let removed: Vec<CachedBackend> = {
            let mut guard = self.active_backends.write().await;
            let keys: Vec<String> = guard
                .keys()
                .filter(|k| {
                    profile_ids.iter().any(|id| k.as_str() == id.as_str())
                        || prefixes.iter().any(|p| k.starts_with(p))
                })
                .cloned()
                .collect();
            keys.into_iter()
                .filter_map(|k| guard.remove(&k))
                .collect()
        };
        if let Ok(mut sp) = self.session_search_paths.write() {
            sp.retain(|k, _| {
                !profile_ids.iter().any(|id| k.as_str() == id.as_str())
                    && !prefixes.iter().any(|p| k.starts_with(p))
            });
        }
        if !removed.is_empty() {
            let _ = tokio::task::spawn_blocking(move || drop(removed)).await;
        }
    }

    async fn insert_active_backend(&self, profile_id: String, entry: CachedBackend) {
        let replaced = {
            let mut guard = self.active_backends.write().await;
            guard.insert(profile_id, entry)
        };
        if let Some(old) = replaced {
            let _ = tokio::task::spawn_blocking(move || drop(old)).await;
        }
    }

    fn persist_projects(&self) -> Result<(), String> {
        let snapshot = self.projects.read().map_err(|e| e.to_string())?.clone();
        std::fs::create_dir_all(&self.storage_dir).map_err(|e| e.to_string())?;
        let path = self.storage_dir.join("projects.json");
        let json = serde_json::to_string_pretty(&snapshot).map_err(|e| e.to_string())?;
        write_atomic_restricted_file(&path, json.as_bytes())?;
        Ok(())
    }

    fn default_project_id(&self) -> String {
        self.projects
            .read()
            .ok()
            .and_then(|g| g.first().map(|p| p.id.clone()))
            .unwrap_or_else(|| DEFAULT_PROJECT_ID.to_string())
    }

    fn persist_connections(&self) -> Result<(), String> {
        let snapshot = self.connections.read().map_err(|e| e.to_string())?.clone();
        std::fs::create_dir_all(&self.storage_dir).map_err(|e| e.to_string())?;
        let path = self.storage_dir.join("connections.json");
        let json = serde_json::to_string_pretty(&snapshot).map_err(|e| e.to_string())?;
        write_atomic_restricted_file(&path, json.as_bytes())?;
        Ok(())
    }

    fn persist_vault(&self) -> Result<(), String> {
        if let Ok(lock_err) = self.vault_locked_error.read() {
            if let Some(ref reason) = *lock_err {
                return Err(format!(
                    "安全保护：启动时未能解锁现有凭据库 credentials.dat（{reason}），已拒绝覆写以防止历史密码丢失。请解锁系统凭据库（钥匙串/DPAPI）后重启重试。"
                ));
            }
        }
        let snapshot = self
            .persisted_passwords
            .read()
            .map_err(|e| e.to_string())?
            .clone();
        save_vault_passwords(&self.storage_dir, self.is_portable, &snapshot)
    }

    pub(crate) async fn remove_active_backends_pub(&self, profile_ids: &[String]) {
        self.remove_active_backends(profile_ids).await;
    }

    pub(crate) async fn evict_local_direct_backends(&self, db_type_filter: Option<&str>) -> usize {
        let filter_engine = db_type_filter
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(DbEngineType::from_str_loose);
        let target_ids: Vec<String> = self
            .connections
            .read()
            .map(|list| {
                list.iter()
                    .filter(|p| {
                        let is_local_direct = matches!(
                            p.mode,
                            ConnectionMode::Direct(_)
                                | ConnectionMode::Hybrid {
                                    prefer_server_proxy: false,
                                    ..
                                }
                        );
                        if !is_local_direct {
                            return false;
                        }
                        match &filter_engine {
                            Some(target) => {
                                p.db_type == *target
                                    || p.db_type
                                        .canonical_family()
                                        .eq_ignore_ascii_case(target.canonical_family())
                            }
                            None => true,
                        }
                    })
                    .map(|p| p.id.clone())
                    .collect()
            })
            .unwrap_or_default();
        let count = target_ids.len();
        if count > 0 {
            self.remove_active_backends(&target_ids).await;
        }
        count
    }

    #[cfg(feature = "pacer-extension")]
    pub(crate) async fn evict_pacer_proxy_backends(&self, db_type_filter: Option<&str>) -> usize {
        let filter_engine = db_type_filter
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(DbEngineType::from_str_loose);
        let target_ids: Vec<String> = self
            .connections
            .read()
            .map(|list| {
                list.iter()
                    .filter(|p| {
                        let is_proxy = matches!(
                            p.mode,
                            ConnectionMode::PacerManaged { .. }
                                | ConnectionMode::Hybrid {
                                    prefer_server_proxy: true,
                                    ..
                                }
                        );
                        if !is_proxy {
                            return false;
                        }
                        match &filter_engine {
                            Some(target) => {
                                p.db_type == *target
                                    || p.db_type
                                        .canonical_family()
                                        .eq_ignore_ascii_case(target.canonical_family())
                            }
                            None => true,
                        }
                    })
                    .map(|p| p.id.clone())
                    .collect()
            })
            .unwrap_or_default();
        let count = target_ids.len();
        if count > 0 {
            self.remove_active_backends(&target_ids).await;
        }
        count
    }

    #[cfg(feature = "pacer-extension")]
    fn format_unsupported_direct_error(
        &self,
        profile_id: Option<&str>,
        existing_instance_id: Option<i64>,
        fp: &ConnectionFingerprint,
        raw_reason: &str,
    ) -> String {
        let engine_label = fp.db_type.as_pacer_db_type().to_ascii_uppercase();
        if self.pacer_server.is_connected() {
            let matched = existing_instance_id
                .filter(|&id| id > 0)
                .map(|id| {
                    let name = self
                        .pacer_server
                        .instances
                        .read()
                        .ok()
                        .and_then(|m| m.get(&id).map(|i| i.name.clone()))
                        .unwrap_or_else(|| format!("实例 #{id}"));
                    (id, name)
                })
                .or_else(|| {
                    let pid = profile_id?;
                    let bound_id = self
                        .pacer_server
                        .config
                        .read()
                        .ok()
                        .and_then(|g| g.as_ref().and_then(|c| c.prefs.local_instance_bindings.get(pid).copied()))?;
                    let name = self
                        .pacer_server
                        .instances
                        .read()
                        .ok()
                        .and_then(|m| m.get(&bound_id).map(|i| i.name.clone()))
                        .unwrap_or_else(|| format!("实例 #{bound_id}"));
                    Some((bound_id, name))
                })
                .or_else(|| self.pacer_server.find_matching_instance(fp));

            if let Some((inst_id, inst_name)) = matched {
                return format!(
                    "PACER_PROXY_RECOMMENDED[instanceId={inst_id}]: 本地客户端暂未内置 {engine_label} 直连驱动，已匹配到 Pacer 服务端纳管实例「{inst_name}」，可一键切换为「Pacer 服务端纳管代理」通道免驱动直连，或在「本地驱动目录」放入官方 JDBC (.jar) / 配置本地 ODBC 驱动直连。"
                );
            }
            return format!(
                "PACER_PROXY_RECOMMENDED: 本地客户端暂未内置 {engine_label} 直连驱动。可在「本地驱动目录」放入官方 JDBC (.jar) 或选择系统 ODBC 驱动直连，也可切换为「Pacer 服务端纳管代理」通道绑定服务端实例。"
            );
        }
        format!(
            "PACER_PROXY_RECOMMENDED: 本地客户端暂未内置 {engine_label} 直连驱动（{raw_reason}）。可在「本地驱动目录」放入官方 JDBC (.jar) 或配置系统 ODBC 驱动直连，也可登录 Pacer 服务端通过「服务端纳管代理」通道连接。"
        )
    }

    #[cfg(not(feature = "pacer-extension"))]
    fn format_unsupported_direct_error(
        &self,
        _profile_id: Option<&str>,
        _existing_instance_id: Option<i64>,
        fp: &ConnectionFingerprint,
        raw_reason: &str,
    ) -> String {
        format!(
            "PACER_PROXY_RECOMMENDED: 本地客户端暂未内置 {} 直连驱动（{raw_reason}）。可在「本地驱动目录」放入官方 JDBC (.jar) 或配置系统 ODBC 驱动直连。",
            fp.db_type.as_pacer_db_type().to_ascii_uppercase()
        )
    }

    pub(crate) fn persist_projects_pub(&self) -> Result<(), String> {
        self.persist_projects()
    }

    pub(crate) fn persist_connections_pub(&self) -> Result<(), String> {
        self.persist_connections()
    }

    pub(crate) fn persist_vault_pub(&self) -> Result<(), String> {
        self.persist_vault()
    }

    pub(crate) fn collect_passwords_pub(&self) -> HashMap<String, String> {
        self.collect_passwords()
    }

    pub(crate) fn filter_profiles_pub(
        &self,
        profile_ids: Option<Vec<String>>,
    ) -> Result<Vec<ConnectionProfile>, String> {
        self.filter_profiles(profile_ids)
    }

    pub(crate) fn default_project_id_pub(&self) -> String {
        self.default_project_id()
    }

    pub(crate) fn validate_import_dbeaver_path_pub(&self, raw: &str) -> Result<PathBuf, String> {
        self.validate_import_dbeaver_path(raw)
    }

    pub(crate) fn sanitize_direct_config_pub(&self, direct: &mut DirectConfig) {
        sanitize_direct_config_in_place(direct);
    }

    pub(crate) fn strip_disallowed_imported_auxiliary_paths_pub(
        &self,
        direct: &mut DirectConfig,
        existing_profile_id: Option<&str>,
    ) -> Vec<String> {
        self.strip_disallowed_imported_auxiliary_paths(direct, existing_profile_id)
    }

    fn get_profile(&self, profile_id: &str) -> Result<ConnectionProfile, String> {
        let guard = self.connections.read().map_err(|e| e.to_string())?;
        guard
            .iter()
            .find(|p| p.id == profile_id)
            .cloned()
            .ok_or_else(|| format!("connection profile not found: {profile_id}"))
    }

    fn collect_passwords(&self) -> HashMap<String, String> {
        let mut merged = self
            .persisted_passwords
            .read()
            .map(|g| g.clone())
            .unwrap_or_default();
        if let Ok(session) = self.passwords.read() {
            for (k, v) in session.iter() {
                if !v.is_empty() {
                    merged.insert(k.clone(), v.clone());
                }
            }
        }
        // 严禁在 DBeaver 导出等场景泄露 Pacer 服务端会话令牌
        merged
            .retain(|k, _| !k.starts_with("__pacer_server_") && !k.starts_with("__pacer_plugin_"));
        merged
    }

    fn folder_map_by_profile(&self) -> HashMap<String, String> {
        let proj_names: HashMap<String, String> = self
            .projects
            .read()
            .map(|list| {
                list.iter()
                    .map(|p| (p.id.clone(), p.name.clone()))
                    .collect()
            })
            .unwrap_or_default();
        let mut out = HashMap::new();
        if let Ok(conns) = self.connections.read() {
            for p in conns.iter() {
                if let Some(ref pid) = p.project_id {
                    if let Some(pname) = proj_names.get(pid) {
                        out.insert(p.id.clone(), pname.clone());
                    }
                }
            }
        }
        out
    }

    fn filter_profiles(
        &self,
        profile_ids: Option<Vec<String>>,
    ) -> Result<Vec<ConnectionProfile>, String> {
        let all = self.connections.read().map_err(|e| e.to_string())?.clone();
        Ok(match profile_ids {
            Some(ids) if !ids.is_empty() => all
                .into_iter()
                .filter(|p| ids.iter().any(|id| id == &p.id))
                .collect(),
            _ => all,
        })
    }

    async fn merge_imported_dbeaver(
        &self,
        incoming: Vec<ImportedDbeaverConnection>,
        target_project_id: Option<String>,
    ) -> Result<Vec<ConnectionProfile>, String> {
        let fallback_pid = target_project_id
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| self.default_project_id());
        let mut profiles = Vec::with_capacity(incoming.len());
        let mut changed_vault = false;

        // Validate and sanitize imported configs before mutating state.
        // RM9: Strip disallowed auxiliary paths (`ssl.*`, `ssh.key_file`, `socket_path`) with a
        // warning instead of aborting the entire DBeaver import batch.
        let mut sanitized_incoming = Vec::with_capacity(incoming.len());
        for mut item in incoming {
            let mut stripped_warnings = Vec::new();
            if let ConnectionMode::Direct(ref mut d)
            | ConnectionMode::Hybrid {
                direct: ref mut d, ..
            } = item.profile.mode
            {
                sanitize_direct_config_in_place(d);
                stripped_warnings =
                    self.strip_disallowed_imported_auxiliary_paths(d, Some(&item.profile.id));
                self.validate_direct_config_paths(d, Some(&item.profile.id))?;
            }
            if !stripped_warnings.is_empty() {
                log::warn!(
                    "DBeaver import stripped disallowed auxiliary local paths on '{}': {}",
                    item.profile.name,
                    stripped_warnings.join(", ")
                );
                let note = format!(
                    "[安全提示] 导入时已移除未授权本地路径（{}），如需使用请在连接设置中重新选择文件。",
                    stripped_warnings.join("、")
                );
                item.profile.comment = match item.profile.comment.take() {
                    Some(existing) if !existing.trim().is_empty() => {
                        Some(format!("{existing}\n{note}"))
                    }
                    _ => Some(note),
                };
            }
            sanitized_incoming.push(item);
        }

        {
            let mut guard = self.connections.write().map_err(|e| e.to_string())?;
            let mut pwd_guard = self.passwords.write().map_err(|e| e.to_string())?;
            let mut vault_guard = self
                .persisted_passwords
                .write()
                .map_err(|e| e.to_string())?;

            for mut item in sanitized_incoming {
                let target_id = if let Some(existing) = guard.iter().find(|p| {
                    p.id == item.profile.id
                        || (p.source_uuid.is_some() && p.source_uuid == item.profile.source_uuid)
                }) {
                    existing.id.clone()
                } else {
                    item.profile.id.clone()
                };
                item.profile.id = target_id.clone();
                item.profile.project_id = Some(fallback_pid.clone());

                if let Some(pwd) = item.password {
                    pwd_guard.insert(target_id.clone(), pwd.clone());
                    if item.save_password {
                        vault_guard.insert(target_id.clone(), pwd);
                        changed_vault = true;
                    }
                    if let ConnectionMode::Direct(ref mut d)
                    | ConnectionMode::Hybrid {
                        direct: ref mut d, ..
                    } = item.profile.mode
                    {
                        d.has_saved_password = true;
                    }
                } else if pwd_guard.contains_key(&target_id) {
                    if let ConnectionMode::Direct(ref mut d)
                    | ConnectionMode::Hybrid {
                        direct: ref mut d, ..
                    } = item.profile.mode
                    {
                        d.has_saved_password = true;
                    }
                }

                if let Some(existing) = guard.iter_mut().find(|p| p.id == target_id) {
                    *existing = item.profile.clone();
                } else {
                    guard.push(item.profile.clone());
                }
                profiles.push(item.profile);
            }
        }

        let evicted_ids: Vec<String> = profiles.iter().map(|p| p.id.clone()).collect();
        self.remove_active_backends(&evicted_ids).await;

        self.persist_connections()?;
        if changed_vault {
            self.persist_vault()?;
        }
        Ok(profiles)
    }

    async fn profile_connect_lock(&self, profile_id: &str) -> Arc<AsyncMutex<()>> {
        if let Some(lock) = self.connect_locks.read().await.get(profile_id).cloned() {
            return lock;
        }
        let mut guard = self.connect_locks.write().await;
        Arc::clone(
            guard
                .entry(profile_id.to_string())
                .or_insert_with(|| Arc::new(AsyncMutex::new(()))),
        )
    }

    pub async fn evict_backend_if_error_msg(&self, profile_id: &str, msg: &str) {
        if looks_like_broken_transport_error(msg) {
            self.remove_active_backend(profile_id).await;
        }
    }

    pub async fn evict_backend_key_if_error_msg(&self, cache_key: &str, msg: &str) {
        if looks_like_broken_transport_error(msg) {
            self.remove_exact_active_backend_key(cache_key).await;
        }
    }

    async fn resolve_backend(
        &self,
        profile_id: &str,
        password_override: Option<String>,
    ) -> Result<(ConnectionProfile, Arc<dyn DbBackend>), String> {
        self.resolve_backend_for_session(profile_id, None, password_override)
            .await
    }

    pub(crate) async fn resolve_backend_for_session(
        &self,
        profile_id: &str,
        session_id: Option<&str>,
        password_override: Option<String>,
    ) -> Result<(ConnectionProfile, Arc<dyn DbBackend>), String> {
        self.check_and_enforce_idle_vault_lock().await;
        self.touch_activity();
        let profile = self.get_profile(profile_id)?;
        let cache_key = build_session_cache_key(&profile, session_id);
        let mdm = self.effective_mdm_policy();

        if mdm.enforce_managed_gateway {
            let forced_instance_id: Option<i64> = match &profile.mode {
                ConnectionMode::PacerManaged { instance_id, .. } => Some(*instance_id),
                ConnectionMode::Hybrid {
                    pacer_instance_id, ..
                } => Some(*pacer_instance_id),
                ConnectionMode::Direct(_) => {
                    #[cfg(feature = "pacer-extension")]
                    {
                        self.pacer_server
                            .config
                            .read()
                            .ok()
                            .and_then(|g| {
                                g.as_ref().and_then(|c| {
                                    c.prefs.local_instance_bindings.get(profile_id).copied()
                                })
                            })
                            .or_else(|| {
                                self.pacer_server
                                    .find_matching_instance(&profile.fingerprint)
                                    .map(|(id, _)| id)
                            })
                    }
                    #[cfg(not(feature = "pacer-extension"))]
                    {
                        None
                    }
                }
            };
            let Some(inst_id) = forced_instance_id else {
                return Err(
                    "ENTERPRISE_MDM_BLOCKED: 企业已开启「强制受管网关代理模式」，禁止本地直连未纳管数据库，请使用企业托管数据源或联系管理员纳管"
                        .to_string(),
                );
            };
            #[cfg(feature = "pacer-extension")]
            {
                let backend = self
                    .pacer_server
                    .resolve_proxy_backend_with_hint(inst_id, Some(&profile.db_type))?;
                self.insert_active_backend(
                    cache_key,
                    CachedBackend::new(Arc::clone(&backend), 1800),
                )
                .await;
                return Ok((profile, backend));
            }
            #[cfg(not(feature = "pacer-extension"))]
            {
                let _ = inst_id;
                return Err(
                    "ENTERPRISE_MDM_BLOCKED: 当前构建未启用企业受管网关代理模块".to_string(),
                );
            }
        }

        if password_override.is_none() {
            if let Some(cached) = self.active_backends.read().await.get(&cache_key).cloned() {
                cached.touch();
                return Ok((profile, Arc::clone(&cached.backend)));
            }
        }

        let connect_lock = self.profile_connect_lock(&cache_key).await;
        let _connect_guard = connect_lock.lock().await;

        let mut transient_override: Option<String> = None;
        if let Some(pwd) = password_override {
            let is_never = matches!(
                &profile.mode,
                ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. }
                    if d.password_save_mode.as_deref() == Some("never")
            );
            if is_never {
                transient_override = Some(pwd);
            } else if let Ok(mut guard) = self.passwords.write() {
                guard.insert(profile_id.to_string(), pwd);
            }
            self.remove_active_backend(profile_id).await;
        } else if let Some(cached) = self.active_backends.read().await.get(&cache_key).cloned() {
            cached.touch();
            return Ok((profile, Arc::clone(&cached.backend)));
        }

        let stored_pwd = if transient_override.is_some() {
            transient_override.clone()
        } else {
            self.passwords
                .read()
                .map_err(|e| e.to_string())?
                .get(profile_id)
                .cloned()
        };
        if let Some(ref mut tmp) = transient_override {
            tmp.zeroize();
        }

        let (mut direct, hybrid_instance_id) = match &profile.mode {
            ConnectionMode::Hybrid {
                pacer_instance_id,
                prefer_server_proxy: true,
                ..
            } => {
                #[cfg(feature = "pacer-extension")]
                {
                    let backend = self
                        .pacer_server
                        .resolve_proxy_backend_with_hint(*pacer_instance_id, Some(&profile.db_type))?;
                    self.insert_active_backend(
                        cache_key,
                        CachedBackend::new(Arc::clone(&backend), 1800),
                    )
                    .await;
                    return Ok((profile, backend));
                }
                #[cfg(not(feature = "pacer-extension"))]
                {
                    let _ = pacer_instance_id;
                    return Err(
                        "Connection is configured to use Pacer server proxy; enable pacer-extension to execute."
                            .to_string(),
                    );
                }
            }
            ConnectionMode::Direct(d) => (d.clone(), None),
            ConnectionMode::Hybrid {
                direct: d,
                pacer_instance_id,
                ..
            } => (d.clone(), Some(*pacer_instance_id)),
            ConnectionMode::PacerManaged { instance_id, .. } => {
                #[cfg(feature = "pacer-extension")]
                {
                    let backend = self
                        .pacer_server
                        .resolve_proxy_backend_with_hint(*instance_id, Some(&profile.db_type))?;
                    self.insert_active_backend(
                        cache_key,
                        CachedBackend::new(Arc::clone(&backend), 1800),
                    )
                    .await;
                    return Ok((profile, backend));
                }
                #[cfg(not(feature = "pacer-extension"))]
                {
                    let _ = instance_id;
                    return Err(
                        "Connection is marked as an external managed profile; enable pacer-extension to execute."
                            .to_string(),
                    );
                }
            }
        };

        self.validate_direct_config_paths(&direct, Some(profile_id))?;

        if let Some(ref mut ssh_cfg) = direct.ssh {
            if let Ok(pwds) = self.passwords.read() {
                if ssh_cfg.password.is_none() {
                    ssh_cfg.password = pwds.get(&format!("ssh_pwd:{profile_id}")).cloned();
                }
                if ssh_cfg.passphrase.is_none() {
                    ssh_cfg.passphrase = pwds.get(&format!("ssh_pass:{profile_id}")).cloned();
                }
            }
        }

        let effective_pwd = if direct.auth_type.as_deref() == Some("noAuth") {
            None
        } else {
            stored_pwd.as_deref()
        };

        let idle_evict_secs = direct
            .options
            .as_ref()
            .filter(|o| o.auto_disconnect_enabled)
            .map(|o| u64::from(o.auto_disconnect_sec.unwrap_or(300).clamp(30, 86_400)))
            .unwrap_or(1800);

        let backend =
            match connect_direct_with_local_drivers(&direct, effective_pwd, &self.local_drivers)
                .await
            {
            Ok(b) => b,
            Err(CoreError::Unsupported(reason)) => {
                return Err(self.format_unsupported_direct_error(
                    Some(profile_id),
                    hybrid_instance_id,
                    &profile.fingerprint,
                    &reason,
                ));
            }
            Err(err) => return Err(map_err(err)),
        };
        self.insert_active_backend(
            cache_key,
            CachedBackend::new(Arc::clone(&backend), idle_evict_secs),
        )
        .await;

        Ok((profile, backend))
    }

    pub async fn evict_idle_backends(&self) -> Vec<String> {
        let mut evicted_ids = Vec::new();
        let mut evicted_backends = Vec::new();
        {
            let mut guard = self.active_backends.write().await;
            let stale_keys: Vec<String> = guard
                .iter()
                .filter_map(|(id, entry)| {
                    if Arc::strong_count(&entry.backend) > 1 {
                        entry.touch();
                        None
                    } else if entry.idle_secs() >= entry.idle_evict_secs {
                        Some(id.clone())
                    } else {
                        None
                    }
                })
                .collect();
            for key in stale_keys {
                if let Some(removed) = guard.remove(&key) {
                    evicted_ids.push(key);
                    evicted_backends.push(removed);
                }
            }
        }
        if !evicted_ids.is_empty() {
            if let Ok(mut sp) = self.session_search_paths.write() {
                for key in &evicted_ids {
                    sp.remove(key);
                }
            }
        }
        if !evicted_backends.is_empty() {
            let _ = tokio::task::spawn_blocking(move || drop(evicted_backends)).await;
        }
        evicted_ids
    }

    fn push_history(&self, mut entry: QueryHistoryEntry) {
        entry.sql = sanitize_sql_for_history(&entry.sql);
        if let Ok(mut guard) = self.history.write() {
            guard.insert(0, entry);
            while guard.len() > MAX_HISTORY_ENTRIES {
                if let Some(pos) = guard.iter().rposition(|item| !item.pinned) {
                    guard.remove(pos);
                } else {
                    guard.truncate(MAX_HISTORY_ENTRIES);
                    break;
                }
            }
            self.history_dirty.store(true, Ordering::Release);
        }
    }

    pub async fn flush_dirty_history(&self) {
        if !self.history_dirty.swap(false, Ordering::AcqRel) {
            return;
        }
        let snapshot = match self.history.read() {
            Ok(g) => g.clone(),
            Err(_) => return,
        };
        let storage_dir = self.storage_dir.clone();
        let dirty_flag = Arc::clone(&self.history_dirty);
        let _ = tokio::task::spawn_blocking(move || {
            if write_history_snapshot_atomic(&storage_dir, &snapshot).is_err() {
                dirty_flag.store(true, Ordering::Release);
            }
        })
        .await;
    }
}

fn write_history_snapshot_atomic(
    storage_dir: &Path,
    list: &[QueryHistoryEntry],
) -> Result<(), String> {
    std::fs::create_dir_all(storage_dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string(list).map_err(|e| e.to_string())?;
    let target = storage_dir.join("history.json");
    write_atomic_restricted_file(&target, json.as_bytes())?;
    Ok(())
}

fn sanitize_direct_config_in_place(direct: &mut DirectConfig) {
    if !direct.jdbc_url.trim().is_empty() {
        direct.jdbc_url = sanitize_connection_url(&direct.jdbc_url);
    }
    if let Some(ref cs) = direct.odbc_connection_string {
        if !cs.trim().is_empty() {
            let (sanitized, _) = sanitize_odbc_connection_string(cs);
            direct.odbc_connection_string = Some(sanitized);
        }
    }
    strip_sensitive_driver_properties(&mut direct.driver_properties);
    if let Some(ref mut ssh) = direct.ssh {
        if let Some(ref mut p) = ssh.password {
            p.zeroize();
        }
        if let Some(ref mut pp) = ssh.passphrase {
            pp.zeroize();
        }
        ssh.password = None;
        ssh.passphrase = None;
    }
}

fn expand_tilde_path(raw: &str) -> PathBuf {
    let trimmed = raw.trim();
    if let Some(rest) = trimmed
        .strip_prefix("~/")
        .or_else(|| trimmed.strip_prefix("~\\"))
    {
        if let Ok(home) = std::env::var("HOME").or_else(|_| std::env::var("USERPROFILE")) {
            return PathBuf::from(home).join(rest);
        }
    }
    PathBuf::from(trimmed)
}

fn collect_direct_local_paths(direct: &DirectConfig) -> Vec<(&'static str, String)> {
    let mut out = Vec::new();
    if matches!(direct.db_type, DbEngineType::Sqlite) {
        let raw_db = direct
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(ToString::to_string)
            .or_else(|| {
                let u = direct.jdbc_url.trim();
                let stripped = u
                    .strip_prefix("jdbc:sqlite:")
                    .or_else(|| u.strip_prefix("sqlite://"))
                    .or_else(|| u.strip_prefix("sqlite:"))
                    .unwrap_or(u);
                let without_query = stripped.split('?').next().unwrap_or(stripped).trim();
                if without_query.is_empty() {
                    None
                } else {
                    Some(without_query.to_string())
                }
            });
        if let Some(db_path) = raw_db {
            let low = db_path.to_ascii_lowercase();
            if low != ":memory:" && !low.starts_with("file::memory:") {
                out.push(("sqlite.database", db_path));
            }
        }
    }
    if let Some(ref ssl) = direct.ssl {
        if let Some(ca) = ssl
            .ca_cert
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            out.push(("ssl.ca_cert", ca.to_string()));
        }
        if let Some(cert) = ssl
            .client_cert
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            out.push(("ssl.client_cert", cert.to_string()));
        }
        if let Some(key) = ssl
            .client_key
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            out.push(("ssl.client_key", key.to_string()));
        }
    }
    if let Some(sock) = direct
        .socket_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        out.push(("socket_path", sock.to_string()));
    }
    for key in ["socket", "socketPath", "unixSocket"] {
        if let Some(val) = direct
            .driver_properties
            .get(key)
            .map(String::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            out.push(("socket_path", val.to_string()));
        }
    }
    if let Some(ref ssh) = direct.ssh {
        if let Some(kf) = ssh
            .key_file
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            out.push(("ssh.key_file", kf.to_string()));
        }
    }
    out
}

fn standard_ssh_key_roots() -> Vec<PathBuf> {
    let mut roots = Vec::new();
    for env_key in ["HOME", "USERPROFILE"] {
        if let Ok(home) = std::env::var(env_key) {
            if let Ok(c) = canonicalize_existing_path(&PathBuf::from(home).join(".ssh")) {
                roots.push(c);
            }
        }
    }
    roots
}

fn standard_socket_roots() -> Vec<PathBuf> {
    let mut candidates = vec![
        PathBuf::from("/tmp"),
        PathBuf::from("/private/tmp"),
        PathBuf::from("/var/run"),
        PathBuf::from("/run"),
        PathBuf::from("/var/lib/mysql"),
        std::env::temp_dir(),
    ];
    candidates.dedup();
    candidates
        .into_iter()
        .filter_map(|p| canonicalize_existing_path(&p).ok())
        .collect()
}

fn standard_ssl_cert_roots() -> Vec<PathBuf> {
    let candidates = [
        PathBuf::from("/etc/ssl"),
        PathBuf::from("/etc/pki"),
        PathBuf::from("/etc/certs"),
        PathBuf::from("/usr/local/share/ca-certificates"),
        std::env::temp_dir(),
    ];
    candidates
        .into_iter()
        .filter_map(|p| canonicalize_existing_path(&p).ok())
        .collect()
}

fn norm_opt_ci(val: Option<&str>) -> String {
    val.map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("")
        .to_ascii_lowercase()
}

fn norm_path_opt(val: Option<&str>) -> String {
    val.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.replace('\\', "/"))
        .unwrap_or_default()
}

fn canonical_tls_prop_key(raw: &str) -> String {
    raw.trim()
        .chars()
        .filter(|c| *c != '-' && *c != '_')
        .map(|c| c.to_ascii_lowercase())
        .collect()
}

fn is_tls_related_prop_key(canon_key: &str) -> bool {
    matches!(
        canon_key,
        "usessl"
            | "sslmode"
            | "ssl"
            | "tls"
            | "verifyservercertificate"
            | "encrypt"
            | "trustservercertificate"
            | "sslrootcert"
            | "sslca"
            | "sslcert"
            | "sslkey"
            | "requiressl"
            | "enabledtlsprotocols"
            | "tlsprotocol"
    )
}

fn canonical_tls_mode_value(raw: &str) -> String {
    match raw.trim().to_ascii_lowercase().as_str() {
        "" => String::new(),
        "disable" | "disabled" | "false" | "off" | "none" | "0" => "disabled".to_string(),
        "allow" => "allow".to_string(),
        "prefer" | "preferred" => "preferred".to_string(),
        "require" | "required" | "true" | "1" => "required".to_string(),
        "verify-ca" | "verify_ca" | "verifyca" => "verify_ca".to_string(),
        "verify-full" | "verify_full" | "verifyfull" | "verify-identity" | "verify_identity"
        | "verifyidentity" => "verify_identity".to_string(),
        "insecure" | "skip-verify" | "skip_verify" | "no-verify" | "noverify" => {
            "insecure".to_string()
        }
        other => other.to_string(),
    }
}

fn parse_bool_prop(raw: &str) -> Option<bool> {
    match raw.trim().to_ascii_lowercase().as_str() {
        "true" | "1" | "yes" | "on" => Some(true),
        "false" | "0" | "no" | "off" => Some(false),
        _ => None,
    }
}

fn insert_if_tls_prop(out: &mut BTreeMap<String, String>, raw_key: &str, raw_val: &str) {
    let canon = canonical_tls_prop_key(raw_key);
    if !is_tls_related_prop_key(&canon) {
        return;
    }
    let val = if canon == "sslmode" {
        canonical_tls_mode_value(raw_val)
    } else if matches!(
        canon.as_str(),
        "sslrootcert" | "sslca" | "sslcert" | "sslkey"
    ) {
        norm_path_opt(Some(raw_val))
    } else if let Some(b) = parse_bool_prop(raw_val) {
        if b {
            "true".to_string()
        } else {
            "false".to_string()
        }
    } else {
        raw_val.trim().to_ascii_lowercase()
    };
    out.insert(canon, val);
}

fn extract_jdbc_tls_hints(raw_url: &str) -> (bool, BTreeMap<String, String>) {
    let clean = sanitize_connection_url(raw_url);
    let trimmed = clean.trim();
    let after_jdbc = if trimmed.len() >= 5 && trimmed[..5].eq_ignore_ascii_case("jdbc:") {
        &trimmed[5..]
    } else {
        trimmed
    };

    let mut scheme_tls = false;
    let tail = if let Some(sep) = after_jdbc.find("://") {
        let scheme = after_jdbc[..sep].to_ascii_lowercase();
        if scheme == "rediss" || scheme == "https" || scheme.ends_with(":https") {
            scheme_tls = true;
        }
        let after_scheme = &after_jdbc[sep + 3..];
        after_scheme
            .find(['?', ';'])
            .map(|idx| &after_scheme[idx..])
            .unwrap_or("")
    } else {
        after_jdbc
            .find(['?', ';'])
            .map(|idx| &after_jdbc[idx..])
            .unwrap_or("")
    };

    let mut props = BTreeMap::new();
    let (semi_part, query_part) = match tail.find('?') {
        Some(qidx) => (&tail[..qidx], Some(&tail[qidx + 1..])),
        None => (tail, None),
    };
    if let Some(s) = semi_part.strip_prefix(';') {
        for pair in s.split(';') {
            if let Some((k, v)) = pair.split_once('=') {
                insert_if_tls_prop(&mut props, k, v);
            }
        }
    }
    if let Some(q) = query_part {
        for pair in q.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                insert_if_tls_prop(&mut props, k, v);
            }
        }
    }
    (scheme_tls, props)
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct EffectiveTlsPosture {
    enabled: bool,
    mode: String,
    ca_cert: String,
    verify_server_cert: Option<bool>,
    trust_server_cert: Option<bool>,
    tls_props: BTreeMap<String, String>,
}

/// Computes the effective resolved TLS posture combining `config.ssl`, TLS keys in
/// `config.driver_properties`, and TLS schemes/params in `config.jdbc_url` (RC4).
fn effective_tls_posture(config: &DirectConfig) -> EffectiveTlsPosture {
    let (url_scheme_tls, mut tls_props) = extract_jdbc_tls_hints(&config.jdbc_url);
    for (k, v) in &config.driver_properties {
        insert_if_tls_prop(&mut tls_props, k, v);
    }

    let ca_cert = config
        .ssl
        .as_ref()
        .and_then(|s| s.ca_cert.as_deref())
        .map(|s| norm_path_opt(Some(s)))
        .filter(|s| !s.is_empty())
        .or_else(|| tls_props.get("sslrootcert").cloned())
        .or_else(|| tls_props.get("sslca").cloned())
        .unwrap_or_default();

    let verify_server_cert = tls_props
        .get("verifyservercertificate")
        .and_then(|v| parse_bool_prop(v));
    let trust_server_cert = tls_props
        .get("trustservercertificate")
        .and_then(|v| parse_bool_prop(v));

    let prop_mode = tls_props.get("sslmode").cloned().filter(|s| !s.is_empty());
    let prop_bool = tls_props
        .get("usessl")
        .or_else(|| tls_props.get("ssl"))
        .or_else(|| tls_props.get("tls"))
        .or_else(|| tls_props.get("encrypt"))
        .or_else(|| tls_props.get("requiressl"))
        .and_then(|v| parse_bool_prop(v));
    let ch_port_tls =
        matches!(config.db_type, DbEngineType::ClickHouse) && config.port == Some(8443);

    let (enabled, mode) = if let Some(ref ssl) = config.ssl {
        if ssl.enabled {
            let resolved_mode = ssl
                .mode
                .as_deref()
                .map(canonical_tls_mode_value)
                .filter(|s| !s.is_empty())
                .or(prop_mode)
                .unwrap_or_else(|| "verify_identity".to_string());
            (resolved_mode != "disabled", resolved_mode)
        } else if matches!(
            config.db_type,
            DbEngineType::ClickHouse | DbEngineType::Redis
        ) && (url_scheme_tls || ch_port_tls || prop_bool == Some(true))
        {
            let resolved_mode = ssl
                .mode
                .as_deref()
                .map(canonical_tls_mode_value)
                .filter(|s| !s.is_empty())
                .or(prop_mode)
                .unwrap_or_else(|| "verify_identity".to_string());
            (resolved_mode != "disabled", resolved_mode)
        } else {
            (false, "disabled".to_string())
        }
    } else if let Some(pm) = prop_mode {
        (pm != "disabled", pm)
    } else if prop_bool == Some(true) || url_scheme_tls || ch_port_tls {
        (true, "verify_identity".to_string())
    } else {
        (false, "disabled".to_string())
    };

    EffectiveTlsPosture {
        enabled,
        mode,
        ca_cert,
        verify_server_cert,
        trust_server_cert,
        tls_props,
    }
}

fn effective_socket_path(config: &DirectConfig) -> String {
    let direct = norm_path_opt(config.socket_path.as_deref());
    if !direct.is_empty() {
        return direct;
    }
    for key in ["socket", "socketPath", "unixSocket"] {
        if let Some(val) = config.driver_properties.get(key) {
            let n = norm_path_opt(Some(val));
            if !n.is_empty() {
                return n;
            }
        }
    }
    String::new()
}

fn ssh_tunnel_equivalent(
    saved: Option<&SshTunnelConfig>,
    candidate: Option<&SshTunnelConfig>,
) -> bool {
    match (saved.filter(|s| s.enabled), candidate.filter(|s| s.enabled)) {
        (None, None) => true,
        (Some(a), Some(b)) => ssh_endpoint_matches(Some(a), Some(b)),
        _ => false,
    }
}

pub(crate) fn db_endpoint_matches(saved: &DirectConfig, candidate: &DirectConfig) -> bool {
    let saved_port = saved.port.or_else(|| saved.db_type.default_port());
    let cand_port = candidate.port.or_else(|| candidate.db_type.default_port());
    let saved_conn_type = saved
        .connection_type
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("default")
        .to_ascii_lowercase();
    let cand_conn_type = candidate
        .connection_type
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("default")
        .to_ascii_lowercase();

    saved.db_type == candidate.db_type
        && norm_opt_ci(saved.host.as_deref()) == norm_opt_ci(candidate.host.as_deref())
        && saved_port == cand_port
        && saved.username.as_deref().map(str::trim).unwrap_or("")
            == candidate.username.as_deref().map(str::trim).unwrap_or("")
        && effective_tls_posture(saved) == effective_tls_posture(candidate)
        && ssh_tunnel_equivalent(saved.ssh.as_ref(), candidate.ssh.as_ref())
        && effective_socket_path(saved) == effective_socket_path(candidate)
        && saved_conn_type == cand_conn_type
        && norm_opt_ci(saved.odbc_connection_string.as_deref())
            == norm_opt_ci(candidate.odbc_connection_string.as_deref())
}

pub(crate) fn ssh_endpoint_matches(
    saved: Option<&SshTunnelConfig>,
    candidate: Option<&SshTunnelConfig>,
) -> bool {
    match (saved.filter(|s| s.enabled), candidate.filter(|s| s.enabled)) {
        (Some(a), Some(b)) => {
            a.host.trim().eq_ignore_ascii_case(b.host.trim())
                && a.port == b.port
                && a.username.trim() == b.username.trim()
                && a.auth_type.trim().eq_ignore_ascii_case(b.auth_type.trim())
                && norm_path_opt(a.key_file.as_deref()) == norm_path_opt(b.key_file.as_deref())
        }
        _ => false,
    }
}

fn saved_direct_for_id(state: &AppState, profile_id: Option<&str>) -> Option<DirectConfig> {
    let id = profile_id?.trim();
    if id.is_empty() {
        return None;
    }
    let guard = state.connections.read().ok()?;
    guard
        .iter()
        .find(|p| p.id == id)
        .and_then(|p| match &p.mode {
            ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => Some(d.clone()),
            ConnectionMode::PacerManaged { .. } => None,
        })
}

fn redact_uri_passwords(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(scheme_pos) = rest.find("://") {
        let prefix_end = scheme_pos + 3;
        out.push_str(&rest[..prefix_end]);
        rest = &rest[prefix_end..];
        let seg_end = rest
            .find(|c: char| c.is_whitespace() || matches!(c, '\'' | '"' | ')' | ','))
            .unwrap_or(rest.len());
        let segment = &rest[..seg_end];
        let mut sanitized_seg = String::with_capacity(segment.len());
        if let Some(at_pos) = segment.rfind('@') {
            let auth = &segment[..at_pos];
            if let Some(colon_pos) = auth.find(':') {
                sanitized_seg.push_str(&auth[..colon_pos + 1]);
                sanitized_seg.push_str("***");
                sanitized_seg.push_str(&segment[at_pos..]);
            } else {
                sanitized_seg.push_str(segment);
            }
        } else {
            sanitized_seg.push_str(segment);
        }
        // Also redact sensitive query/semicolon parameters inside URLs.
        out.push_str(&redact_uri_query_secrets(&sanitized_seg));
        rest = &rest[seg_end..];
    }
    out.push_str(rest);
    out
}

fn redact_uri_query_secrets(segment: &str) -> String {
    let Some(delim_pos) = segment.find(['?', ';']) else {
        return segment.to_string();
    };
    let delim = segment.as_bytes()[delim_pos] as char;
    let sep = if delim == '?' { '&' } else { ';' };
    let head = &segment[..delim_pos];
    let tail = &segment[delim_pos + 1..];
    let mut parts = Vec::new();
    for pair in tail.split(sep) {
        if let Some((k, _)) = pair.split_once('=') {
            if is_sensitive_property_key(k) {
                parts.push(format!("{k}=***"));
                continue;
            }
        }
        parts.push(pair.to_string());
    }
    format!("{head}{delim}{}", parts.join(&sep.to_string()))
}

fn redact_keyword_secret(sql: &str, keyword: &str, allow_unquoted_after_eq: bool) -> String {
    let upper = sql.to_ascii_uppercase();
    let mut out = String::with_capacity(sql.len());
    let mut cursor = 0usize;
    while let Some(rel) = upper[cursor..].find(keyword) {
        let kw_start = cursor + rel;
        let kw_end = kw_start + keyword.len();
        // Require word boundary before keyword so e.g. `MY_PASSWORD_COL` doesn't corrupt columns unnecessarily.
        let prev_is_ident = kw_start > 0
            && (sql.as_bytes()[kw_start - 1].is_ascii_alphanumeric()
                || sql.as_bytes()[kw_start - 1] == b'_');
        let next_is_ident = kw_end < sql.len()
            && (sql.as_bytes()[kw_end].is_ascii_alphanumeric() || sql.as_bytes()[kw_end] == b'_');
        if prev_is_ident || next_is_ident {
            out.push_str(&sql[cursor..kw_end]);
            cursor = kw_end;
            continue;
        }
        out.push_str(&sql[cursor..kw_end]);
        let mut idx = kw_end;
        let bytes = sql.as_bytes();
        while idx < bytes.len() && bytes[idx].is_ascii_whitespace() {
            out.push(bytes[idx] as char);
            idx += 1;
        }
        let mut saw_eq = false;
        if idx < bytes.len() && bytes[idx] == b'=' {
            saw_eq = true;
            out.push('=');
            idx += 1;
            while idx < bytes.len() && bytes[idx].is_ascii_whitespace() {
                out.push(bytes[idx] as char);
                idx += 1;
            }
        }
        if idx < bytes.len() && (bytes[idx] == b'\'' || bytes[idx] == b'"') {
            let quote = bytes[idx];
            out.push(quote as char);
            out.push_str("***");
            idx += 1;
            while idx < bytes.len() {
                if bytes[idx] == b'\\' && idx + 1 < bytes.len() {
                    idx += 2;
                    continue;
                }
                if bytes[idx] == quote {
                    if bytes.get(idx + 1) == Some(&quote) {
                        idx += 2;
                        continue;
                    }
                    out.push(quote as char);
                    idx += 1;
                    break;
                }
                idx += 1;
            }
        } else if (saw_eq || allow_unquoted_after_eq)
            && idx < bytes.len()
            && !matches!(bytes[idx], b';' | b',' | b')' | b'\r' | b'\n')
        {
            // Redact unquoted secret token (e.g. `PASSWORD = secret123` or `IDENTIFIED BY secret`).
            out.push_str("***");
            while idx < bytes.len()
                && !bytes[idx].is_ascii_whitespace()
                && !matches!(bytes[idx], b';' | b',' | b')')
            {
                idx += 1;
            }
        }
        cursor = idx;
    }
    out.push_str(&sql[cursor..]);
    out
}

fn redact_redis_secret_line(line: &str) -> String {
    let tokens: Vec<&str> = line.split_whitespace().collect();
    if tokens.is_empty() {
        return line.to_string();
    }
    let head = tokens[0].to_ascii_uppercase();
    match head.as_str() {
        "AUTH" => "AUTH ***".to_string(),
        "HELLO" => {
            let mut out = Vec::with_capacity(tokens.len());
            let mut i = 0;
            while i < tokens.len() {
                out.push(tokens[i].to_string());
                if tokens[i].eq_ignore_ascii_case("AUTH") {
                    if i + 1 < tokens.len() {
                        out.push(tokens[i + 1].to_string());
                        i += 1;
                    }
                    if i + 1 < tokens.len() {
                        out.push("***".to_string());
                        i += 1;
                    }
                }
                i += 1;
            }
            out.join(" ")
        }
        "ACL"
            if tokens
                .get(1)
                .is_some_and(|t| t.eq_ignore_ascii_case("SETUSER")) =>
        {
            let out: Vec<String> = tokens
                .iter()
                .enumerate()
                .map(|(idx, tok)| {
                    if idx >= 3 {
                        let stripped = tok.trim_matches(|c| c == '\'' || c == '"');
                        if let Some(prefix) = stripped.chars().next() {
                            if matches!(prefix, '>' | '<' | '#' | '!') && stripped.len() > 1 {
                                return format!("{prefix}***");
                            }
                        }
                    }
                    (*tok).to_string()
                })
                .collect();
            out.join(" ")
        }
        "CONFIG" if tokens.get(1).is_some_and(|t| t.eq_ignore_ascii_case("SET")) => {
            let mut out = Vec::with_capacity(tokens.len());
            let mut i = 0;
            while i < tokens.len() {
                out.push(tokens[i].to_string());
                if i >= 2
                    && (i - 2).is_multiple_of(2)
                    && matches!(
                        tokens[i]
                            .trim_matches(|c| c == '\'' || c == '"')
                            .to_ascii_lowercase()
                            .as_str(),
                        "requirepass" | "masterauth" | "masteruser" | "tls-key-file-pass"
                    )
                    && i + 1 < tokens.len()
                {
                    out.push("***".to_string());
                    i += 2;
                    continue;
                }
                i += 1;
            }
            out.join(" ")
        }
        "MIGRATE" => {
            let mut out = Vec::with_capacity(tokens.len());
            let mut i = 0;
            while i < tokens.len() {
                out.push(tokens[i].to_string());
                if tokens[i].eq_ignore_ascii_case("AUTH") && i + 1 < tokens.len() {
                    out.push("***".to_string());
                    i += 2;
                    continue;
                }
                if tokens[i].eq_ignore_ascii_case("AUTH2") {
                    if i + 1 < tokens.len() {
                        out.push(tokens[i + 1].to_string());
                        i += 1;
                    }
                    if i + 1 < tokens.len() {
                        out.push("***".to_string());
                        i += 1;
                    }
                }
                i += 1;
            }
            out.join(" ")
        }
        _ => line.to_string(),
    }
}

pub(crate) fn sanitize_sql_for_history(sql: &str) -> String {
    let trimmed = sql.trim();
    let redacted_uri = redact_uri_passwords(trimmed);
    let redacted_id = redact_keyword_secret(&redacted_uri, "IDENTIFIED BY", true);
    let redacted_pwd = redact_keyword_secret(&redacted_id, "PASSWORD", false);
    let redacted_secret = redact_keyword_secret(&redacted_pwd, "SECRET", false);
    let redacted_passphrase = redact_keyword_secret(&redacted_secret, "PASSPHRASE", false);

    let mut cleaned = redacted_passphrase
        .lines()
        .map(redact_redis_secret_line)
        .collect::<Vec<_>>()
        .join("\n");
    {
        use pacer_security::OutputRedactor as _;
        cleaned = pacer_security::Redactor::global().redact_text(&cleaned);
    }

    const MAX_HISTORY_SQL_CHARS: usize = 16_384;
    if let Some((byte_idx, _)) = cleaned.char_indices().nth(MAX_HISTORY_SQL_CHARS) {
        cleaned.truncate(byte_idx);
        cleaned.push_str(" ... [truncated]");
    }
    cleaned
}

fn load_history_from_disk(storage_dir: &Path) -> Vec<QueryHistoryEntry> {
    let path = storage_dir.join("history.json");
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<QueryHistoryEntry>>(&raw).unwrap_or_default()
}

fn default_workspace_project() -> WorkspaceProject {
    WorkspaceProject {
        id: DEFAULT_PROJECT_ID.to_string(),
        name: "默认项目".to_string(),
        description: Some("默认多数据源工作区项目".to_string()),
        color: Some("#3574F0".to_string()),
        root_dir: None,
        created_at: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
    }
}

fn load_projects_from_disk(storage_dir: &Path) -> Vec<WorkspaceProject> {
    let path = storage_dir.join("projects.json");
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<WorkspaceProject>>(&raw).unwrap_or_default()
}

fn load_connections_from_disk(storage_dir: &Path) -> Vec<ConnectionProfile> {
    let path = storage_dir.join("connections.json");
    let Ok(raw) = std::fs::read_to_string(path) else {
        return Vec::new();
    };
    serde_json::from_str::<Vec<ConnectionProfile>>(&raw).unwrap_or_default()
}

fn looks_like_broken_transport_error(msg: &str) -> bool {
    let low = msg.to_ascii_lowercase();
    [
        "pool timed out",
        "transport error",
        "connection closed",
        "connection reset",
        "broken pipe",
        "unexpected eof",
        "server has gone away",
        "lost connection",
        "channel closed",
        "eof",
        "ssh",
    ]
    .iter()
    .any(|kw| low.contains(kw))
}

fn map_err(err: CoreError) -> String {
    err.to_string()
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectDraft {
    pub id: Option<String>,
    pub name: String,
    pub description: Option<String>,
    pub color: Option<String>,
    pub root_dir: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectionDraft {
    pub id: Option<String>,
    pub project_id: Option<String>,
    pub name: String,
    pub db_type: DbEngineType,
    pub host: Option<String>,
    pub port: Option<u16>,
    pub database: Option<String>,
    pub jdbc_url: Option<String>,
    pub username: Option<String>,
    pub env: Option<EnvLevel>,
    pub color: Option<String>,
    pub read_only: Option<bool>,
    pub comment: Option<String>,
    pub connection_type: Option<String>,
    pub auth_type: Option<String>,
    pub password_save_mode: Option<String>,
    pub socket_path: Option<String>,
    pub driver_properties: Option<BTreeMap<String, String>>,
    pub ssl_mode: Option<String>,
    pub ssl: Option<SslConfig>,
    pub ssh: Option<SshTunnelConfig>,
    pub schema_pattern: Option<String>,
    pub object_filter: Option<String>,
    pub options: Option<ConnectionOptionsConfig>,
    #[serde(default)]
    pub prefer_server_proxy: Option<bool>,
    #[serde(default)]
    pub pacer_instance_id: Option<i64>,
    #[serde(default)]
    pub driver_override_mode: Option<String>,
    #[serde(default)]
    pub external_driver_jar: Option<String>,
    #[serde(default)]
    pub external_driver_class: Option<String>,
    #[serde(default)]
    pub odbc_driver_name: Option<String>,
    #[serde(default)]
    pub odbc_connection_string: Option<String>,
}

/// Resolves a `DirectConfig` + optional URL-embedded password from a `ConnectionDraft`.
/// Explicit `jdbc_url` takes precedence ("Overrides settings above") while preserving compatible
/// specific drivers (e.g. `TiDB` / `OceanBase` / `MariaDB` over `jdbc:mysql://...`).
fn resolve_direct_from_draft(
    draft: &ConnectionDraft,
) -> (DbEngineType, DirectConfig, Option<String>) {
    let read_only = draft.read_only.unwrap_or(false);
    let mut db_type = draft.db_type.clone();
    let mut host = draft.host.clone().filter(|s| !s.trim().is_empty());
    let mut port = draft.port.or_else(|| db_type.default_port());
    let mut database = draft.database.clone().filter(|s| !s.trim().is_empty());
    let mut username = draft.username.clone().filter(|s| !s.trim().is_empty());
    let mut url_password: Option<String> = None;
    let mut socket_path = draft.socket_path.clone().filter(|s| !s.trim().is_empty());
    let mut driver_properties = draft.driver_properties.clone().unwrap_or_default();
    for (k, v) in &driver_properties {
        if is_sensitive_property_key(k) && url_password.is_none() && !v.is_empty() {
            url_password = Some(v.clone());
        }
    }

    let jdbc_url = match draft.jdbc_url.clone().filter(|s| !s.trim().is_empty()) {
        Some(url) => {
            let driver_hint = db_type.as_pacer_db_type();
            if let Ok(parsed) = parse_connection_url(&url, Some(driver_hint), None) {
                if !matches!(parsed.db_type, DbEngineType::Unknown(_)) {
                    db_type = parsed.db_type;
                }
                // URL overrides settings above (standard URL binding behavior)
                if parsed.host.is_some() {
                    host = parsed.host;
                }
                if parsed.port.is_some() {
                    port = parsed.port;
                }
                // Preserve explicit database in URL (or allow empty DB if URL has none)
                database = parsed.database;
                if username.is_none() {
                    username = parsed.username;
                }
                if parsed.password.is_some() {
                    url_password = parsed.password;
                }
                if socket_path.is_none() {
                    socket_path = parsed.socket_path;
                }
                for (k, v) in parsed.params {
                    if !is_sensitive_property_key(&k) {
                        driver_properties.entry(k).or_insert(v);
                    }
                }
            }
            sanitize_connection_url(&url)
        }
        None => {
            strip_sensitive_driver_properties(&mut driver_properties);
            build_jdbc_url(
                &db_type,
                host.as_deref(),
                port,
                database.as_deref(),
                &driver_properties,
                socket_path.as_deref(),
            )
        }
    };
    strip_sensitive_driver_properties(&mut driver_properties);

    let ssl = if let Some(mut s) = draft.ssl.clone() {
        if s.mode
            .as_deref()
            .map(str::trim)
            .filter(|v| !v.is_empty())
            .is_none()
        {
            s.mode = draft
                .ssl_mode
                .as_deref()
                .map(str::trim)
                .filter(|v| !v.is_empty())
                .map(ToString::to_string);
        }
        Some(s)
    } else {
        draft
            .ssl_mode
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(|mode| SslConfig {
                enabled: !mode.eq_ignore_ascii_case("disabled")
                    && !mode.eq_ignore_ascii_case("disable"),
                mode: Some(mode.to_string()),
                ..Default::default()
            })
    };

    let driver_override_mode = draft
        .driver_override_mode
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);
    let external_driver_jar = draft
        .external_driver_jar
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);
    let external_driver_class = draft
        .external_driver_class
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);
    let odbc_driver_name = draft
        .odbc_driver_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string);
    let odbc_connection_string = draft
        .odbc_connection_string
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|raw_cs| {
            let (sanitized, extracted_pwd) = sanitize_odbc_connection_string(raw_cs);
            if url_password.is_none() {
                if let Some(ep) = extracted_pwd.filter(|s| !s.is_empty()) {
                    url_password = Some(ep);
                }
            }
            sanitized
        });

    let direct = DirectConfig {
        db_type: db_type.clone(),
        host,
        port,
        database,
        jdbc_url,
        driver_ref: None,
        driver_class: None,
        username,
        driver_properties,
        ssh: draft.ssh.clone(),
        ssl,
        read_only,
        schema_pattern: draft
            .schema_pattern
            .clone()
            .filter(|s| !s.trim().is_empty()),
        object_filter: draft.object_filter.clone().filter(|s| !s.trim().is_empty()),
        options: draft.options.clone(),
        connection_type: draft
            .connection_type
            .clone()
            .or_else(|| Some("default".to_string())),
        auth_type: draft
            .auth_type
            .clone()
            .or_else(|| Some("userPassword".to_string())),
        password_save_mode: draft
            .password_save_mode
            .clone()
            .or_else(|| Some("forever".to_string())),
        socket_path,
        has_saved_password: false,
        driver_override_mode,
        external_driver_jar,
        external_driver_class,
        odbc_driver_name,
        odbc_connection_string,
        ssh_jump_hosts: Vec::new(),
        use_ssh_agent: false,
        proxy_url: None,
        cloud_auth_type: None,
        keepalive_secs: None,
        color_tag: None,
    };

    (db_type, direct, url_password)
}

pub fn list_projects_cmd(state: &AppState) -> Result<Vec<WorkspaceProject>, String> {
    state
        .projects
        .read()
        .map(|g| g.clone())
        .map_err(|e| e.to_string())
}

pub fn save_project_cmd(state: &AppState, draft: ProjectDraft) -> Result<WorkspaceProject, String> {
    let name = draft.name.trim().to_string();
    if name.is_empty() {
        return Err("项目名称不能为空".to_string());
    }
    let id = draft
        .id
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| format!("proj-{}", Uuid::new_v4()));

    let validated_root_dir = match draft.root_dir.filter(|s| !s.trim().is_empty()) {
        Some(raw_dir) => {
            let canon = state.validate_dir_path(&raw_dir, false)?;
            state.approve_dir(canon.clone());
            Some(normalize_display_path(&canon))
        }
        None => None,
    };

    let project = WorkspaceProject {
        id: id.clone(),
        name,
        description: draft.description.filter(|s| !s.trim().is_empty()),
        color: draft.color.filter(|s| !s.trim().is_empty()),
        root_dir: validated_root_dir,
        created_at: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
    };

    {
        let mut guard = state.projects.write().map_err(|e| e.to_string())?;
        if let Some(existing) = guard.iter_mut().find(|p| p.id == id) {
            let preserved_created = existing.created_at.clone();
            *existing = project.clone();
            existing.created_at = preserved_created;
        } else {
            guard.push(project.clone());
        }
    }
    state.persist_projects()?;
    Ok(project)
}

fn sanitize_project_dir_segment(project_id: &str) -> String {
    let cleaned: String = project_id
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = cleaned.trim_matches('_');
    if trimmed.is_empty() {
        "default".to_string()
    } else {
        trimmed.chars().take(64).collect()
    }
}

pub fn ensure_project_scripts_dir_cmd(
    state: &AppState,
    project_id: String,
) -> Result<WorkspaceProject, String> {
    let (existing_root, project_name) = {
        let guard = state.projects.read().map_err(|e| e.to_string())?;
        let proj = guard
            .iter()
            .find(|p| p.id == project_id)
            .ok_or_else(|| format!("未找到项目: {project_id}"))?;
        (proj.root_dir.clone(), proj.name.clone())
    };

    if let Some(ref rd) = existing_root {
        let trimmed = rd.trim();
        if !trimmed.is_empty() {
            if let Ok(canon) = canonicalize_existing_path(Path::new(trimmed)) {
                if canon.is_dir() {
                    state.approve_dir(canon.clone());
                    let display = normalize_display_path(&canon);
                    let mut guard = state.projects.write().map_err(|e| e.to_string())?;
                    if let Some(proj) = guard.iter_mut().find(|p| p.id == project_id) {
                        proj.root_dir = Some(display);
                        let cloned = proj.clone();
                        drop(guard);
                        state.persist_projects()?;
                        return Ok(cloned);
                    }
                }
            }
        }
    }

    let seg = sanitize_project_dir_segment(&project_id);
    let scripts_dir = state.storage_dir.join("projects").join(seg).join("scripts");
    let existed = scripts_dir.is_dir();
    std::fs::create_dir_all(&scripts_dir)
        .map_err(|e| format!("无法创建项目默认脚本目录: {e}"))?;
    let canon = canonicalize_existing_path(&scripts_dir).map_err(map_err)?;
    state.approve_dir(canon.clone());

    if !existed {
        let starter_path = canon.join("01_scratch.sql");
        if !starter_path.exists() {
            let starter_sql = format!(
                "-- 项目「{project_name}」默认脚本\n-- 在右侧「项目脚本」面板中可随时新建 SQL / Markdown 脚本与子目录\n\nSELECT 1 AS status;\n"
            );
            let _ = save_text_file(&starter_path, &starter_sql, "UTF-8", "LF", false);
        }
    }

    let display = normalize_display_path(&canon);
    let updated = {
        let mut guard = state.projects.write().map_err(|e| e.to_string())?;
        let proj = guard
            .iter_mut()
            .find(|p| p.id == project_id)
            .ok_or_else(|| format!("未找到项目: {project_id}"))?;
        proj.root_dir = Some(display);
        proj.clone()
    };
    state.persist_projects()?;
    Ok(updated)
}

pub fn bind_project_root_dir_cmd(
    state: &AppState,
    project_id: String,
    dir_path: Option<String>,
) -> Result<WorkspaceProject, String> {
    let normalized = match dir_path.filter(|s| !s.trim().is_empty()) {
        Some(raw_dir) => {
            let canon = state.validate_dir_path(&raw_dir, false)?;
            state.approve_dir(canon.clone());
            Some(normalize_display_path(&canon))
        }
        None => None,
    };

    let updated = {
        let mut guard = state.projects.write().map_err(|e| e.to_string())?;
        let proj = guard
            .iter_mut()
            .find(|p| p.id == project_id)
            .ok_or_else(|| format!("未找到项目: {project_id}"))?;
        proj.root_dir = normalized;
        proj.clone()
    };
    state.persist_projects()?;
    Ok(updated)
}

pub fn delete_project_cmd(
    state: &AppState,
    project_id: String,
) -> Result<Vec<WorkspaceProject>, String> {
    let fallback_id = {
        let mut guard = state.projects.write().map_err(|e| e.to_string())?;
        if guard.len() <= 1 {
            return Err("至少保留一个项目，无法删除最后一个项目".to_string());
        }
        guard.retain(|p| p.id != project_id);
        guard[0].id.clone()
    };

    // Reassign any connections belonging to the deleted project to the remaining default project.
    {
        let mut cguard = state.connections.write().map_err(|e| e.to_string())?;
        for conn in cguard.iter_mut() {
            if conn.project_id.as_deref() == Some(project_id.as_str()) {
                conn.project_id = Some(fallback_id.clone());
            }
        }
    }

    state.persist_projects()?;
    state.persist_connections()?;
    state
        .projects
        .read()
        .map(|g| g.clone())
        .map_err(|e| e.to_string())
}

pub fn assign_connection_project_cmd(
    state: &AppState,
    profile_id: String,
    project_id: String,
) -> Result<ConnectionProfile, String> {
    let updated = {
        let mut guard = state.connections.write().map_err(|e| e.to_string())?;
        let conn = guard
            .iter_mut()
            .find(|p| p.id == profile_id)
            .ok_or_else(|| format!("未找到数据源: {profile_id}"))?;
        conn.project_id = Some(project_id);
        conn.clone()
    };
    state.persist_connections()?;
    Ok(updated)
}

pub fn list_connections(state: &AppState) -> Result<Vec<ConnectionProfile>, String> {
    let mut list = state
        .connections
        .read()
        .map(|g| g.clone())
        .map_err(|e| e.to_string())?;
    let pwds = state.passwords.read().map_err(|e| e.to_string())?;
    for profile in &mut list {
        if let ConnectionMode::Direct(ref mut d)
        | ConnectionMode::Hybrid {
            direct: ref mut d, ..
        } = profile.mode
        {
            sanitize_direct_config_in_place(d);
            d.has_saved_password = pwds.contains_key(&profile.id);
        }
    }
    Ok(list)
}

pub async fn save_connection(
    state: &AppState,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<ConnectionProfile, String> {
    let id = draft
        .id
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| Uuid::new_v4().to_string());

    if let Ok(conns) = state.connections.read() {
        if conns
            .iter()
            .any(|p| p.id == id && matches!(p.mode, ConnectionMode::PacerManaged { .. }))
        {
            return Err(
                "该数据源由 Pacer 企业平台安全托管，凭据与连接参数由服务端统一管理，不能修改为本地直连"
                    .to_string(),
            );
        }
    }

    let read_only = draft.read_only.unwrap_or(false);
    let env = draft.env.unwrap_or(EnvLevel::Dev);
    let (db_type, mut direct, url_password) = resolve_direct_from_draft(&draft);
    state.validate_direct_config_paths(&direct, draft.id.as_deref())?;

    let effective_input_pwd = password
        .filter(|p| !p.is_empty())
        .or_else(|| url_password.filter(|p| !p.is_empty()));
    let save_mode = direct
        .password_save_mode
        .as_deref()
        .unwrap_or("forever")
        .to_string();

    let saved_direct = saved_direct_for_id(state, draft.id.as_deref());
    let db_ep_unchanged = saved_direct
        .as_ref()
        .is_some_and(|saved| db_endpoint_matches(saved, &direct));
    let ssh_ep_unchanged = saved_direct
        .as_ref()
        .is_some_and(|saved| ssh_endpoint_matches(saved.ssh.as_ref(), direct.ssh.as_ref()));

    let existing_hybrid = state.connections.read().ok().and_then(|conns| {
        conns.iter().find(|p| p.id == id).and_then(|p| match &p.mode {
            ConnectionMode::Hybrid {
                pacer_instance_id,
                prefer_server_proxy,
                ..
            } => Some((*pacer_instance_id, *prefer_server_proxy)),
            _ => None,
        })
    });

    let requested_use_proxy = draft.prefer_server_proxy;
    let requested_instance_id = draft.pacer_instance_id.filter(|&iid| iid > 0);
    let resolved_use_proxy = requested_use_proxy.unwrap_or_else(|| {
        existing_hybrid
            .map(|(_, pref)| pref)
            .unwrap_or(false)
    });
    let resolved_instance_id = if requested_instance_id.is_some() {
        requested_instance_id
    } else if requested_use_proxy == Some(false) && draft.pacer_instance_id.is_none() {
        existing_hybrid.map(|(iid, _)| iid)
    } else {
        existing_hybrid.map(|(iid, _)| iid)
    };
    if resolved_use_proxy && resolved_instance_id.is_none() {
        return Err(
            "启用「Pacer 服务端纳管代理」通道前，请先选择要绑定的服务端纳管实例".to_string(),
        );
    }

    let mdm = state.effective_mdm_policy();
    if (!mdm.allow_direct_connections || mdm.enforce_managed_gateway) && !resolved_use_proxy {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止新建或保存本地直连私有数据源，请使用企业受管网关代理模式连接数据库"
                .to_string(),
        );
    }
    state.touch_activity();

    // R3: Refuse silent Vault secret reuse when DB or SSH endpoints changed (for direct local auth).
    if !resolved_use_proxy
        && saved_direct.is_some()
        && !db_ep_unchanged
        && direct.auth_type.as_deref() != Some("noAuth")
        && save_mode != "never"
        && effective_input_pwd.is_none()
    {
        let had_saved_pwd = state
            .passwords
            .read()
            .map_err(|e| e.to_string())?
            .contains_key(&id);
        if had_saved_pwd {
            return Err(
                "安全限制：连接引擎、主机、端口、用户名、SSL、SSH 隧道或 Socket 配置已变更，禁止沿用原已保存密码，请重新输入新连接密码"
                    .to_string(),
            );
        }
    }

    if let Some(ref ssh_cfg) = direct.ssh {
        if ssh_cfg.enabled && saved_direct.is_some() && !ssh_ep_unchanged && save_mode != "never" {
            let pwds = state.passwords.read().map_err(|e| e.to_string())?;
            let had_ssh_pwd = pwds.contains_key(&format!("ssh_pwd:{id}"));
            let had_ssh_pass = pwds.contains_key(&format!("ssh_pass:{id}"));
            if ssh_cfg.auth_type.eq_ignore_ascii_case("password")
                && ssh_cfg.password.as_deref().is_none_or(str::is_empty)
                && had_ssh_pwd
            {
                return Err(
                    "安全限制：SSH 跳板机配置已变更，禁止沿用原已保存 SSH 密码，请重新输入"
                        .to_string(),
                );
            }
            if ssh_cfg.passphrase.as_deref().is_none_or(str::is_empty) && had_ssh_pass {
                return Err(
                    "安全限制：SSH 跳板机配置已变更，禁止沿用原已保存私钥口令，请重新输入"
                        .to_string(),
                );
            }
        }
    }

    // Update password caches / encrypted vault according to `Save: Forever / Until restart / Never`
    let has_saved_password = {
        let mut pwd_guard = state.passwords.write().map_err(|e| e.to_string())?;
        let mut vault_guard = state
            .persisted_passwords
            .write()
            .map_err(|e| e.to_string())?;

        if direct.auth_type.as_deref() == Some("noAuth") || save_mode == "never" {
            if let Some(mut old) = pwd_guard.remove(&id) {
                old.zeroize();
            }
            if let Some(mut old) = vault_guard.remove(&id) {
                old.zeroize();
            }
            false
        } else {
            let final_pwd = effective_input_pwd.or_else(|| {
                if db_ep_unchanged {
                    pwd_guard.get(&id).cloned()
                } else {
                    if let Some(mut old) = pwd_guard.remove(&id) {
                        old.zeroize();
                    }
                    if let Some(mut old) = vault_guard.remove(&id) {
                        old.zeroize();
                    }
                    None
                }
            });
            match final_pwd {
                Some(p) => {
                    pwd_guard.insert(id.clone(), p.clone());
                    if save_mode == "forever" {
                        vault_guard.insert(id.clone(), p);
                    } else if let Some(mut old) = vault_guard.remove(&id) {
                        old.zeroize();
                    }
                    true
                }
                None => false,
            }
        }
    };
    direct.has_saved_password = has_saved_password;

    {
        let mut pwd_guard = state.passwords.write().map_err(|e| e.to_string())?;
        let mut vault_guard = state
            .persisted_passwords
            .write()
            .map_err(|e| e.to_string())?;
        let ssh_pwd_key = format!("ssh_pwd:{id}");
        let ssh_pass_key = format!("ssh_pass:{id}");
        let ssh_enabled = direct.ssh.as_ref().is_some_and(|s| s.enabled);

        if save_mode == "never" || !ssh_enabled {
            if let Some(mut old) = pwd_guard.remove(&ssh_pwd_key) {
                old.zeroize();
            }
            if let Some(mut old) = pwd_guard.remove(&ssh_pass_key) {
                old.zeroize();
            }
            if let Some(mut old) = vault_guard.remove(&ssh_pwd_key) {
                old.zeroize();
            }
            if let Some(mut old) = vault_guard.remove(&ssh_pass_key) {
                old.zeroize();
            }
        } else if let Some(ref ssh_cfg) = direct.ssh {
            if !ssh_ep_unchanged {
                if let Some(mut old) = pwd_guard.remove(&ssh_pwd_key) {
                    old.zeroize();
                }
                if let Some(mut old) = pwd_guard.remove(&ssh_pass_key) {
                    old.zeroize();
                }
                if let Some(mut old) = vault_guard.remove(&ssh_pwd_key) {
                    old.zeroize();
                }
                if let Some(mut old) = vault_guard.remove(&ssh_pass_key) {
                    old.zeroize();
                }
            } else if save_mode != "forever" {
                if let Some(mut old) = vault_guard.remove(&ssh_pwd_key) {
                    old.zeroize();
                }
                if let Some(mut old) = vault_guard.remove(&ssh_pass_key) {
                    old.zeroize();
                }
            }
            if let Some(ref sp) = ssh_cfg.password {
                if !sp.is_empty() {
                    pwd_guard.insert(ssh_pwd_key.clone(), sp.clone());
                    if save_mode == "forever" {
                        vault_guard.insert(ssh_pwd_key, sp.clone());
                    }
                }
            }
            if let Some(ref kp) = ssh_cfg.passphrase {
                if !kp.is_empty() {
                    pwd_guard.insert(ssh_pass_key.clone(), kp.clone());
                    if save_mode == "forever" {
                        vault_guard.insert(ssh_pass_key, kp.clone());
                    }
                }
            }
        }
    }

    // R2: Always strip any embedded secrets before storing in memory/connections.json or returning.
    sanitize_direct_config_in_place(&mut direct);

    let fingerprint = ConnectionFingerprint {
        db_type: db_type.clone(),
        host: direct.host.clone(),
        port: direct.port,
        database: direct.database.clone(),
    };

    let resolved_project_id = draft
        .project_id
        .clone()
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| state.default_project_id());

    let connection_mode = match resolved_instance_id {
        Some(inst_id) => ConnectionMode::Hybrid {
            direct,
            pacer_instance_id: inst_id,
            prefer_server_proxy: resolved_use_proxy,
        },
        None => ConnectionMode::Direct(direct),
    };

    let profile = ConnectionProfile {
        id: id.clone(),
        name: draft.name.trim().to_string(),
        project_id: Some(resolved_project_id),
        source_uuid: None,
        db_type,
        env,
        color: draft.color.filter(|s| !s.trim().is_empty()),
        comment: draft.comment.filter(|s| !s.trim().is_empty()),
        tags: if read_only {
            vec!["READ_ONLY".to_string()]
        } else {
            Vec::new()
        },
        resource_groups: Vec::new(),
        capabilities: CapabilityFlags::direct_full(read_only),
        mode: connection_mode,
        fingerprint,
    };

    {
        let mut guard = state.connections.write().map_err(|e| e.to_string())?;
        if let Some(existing) = guard.iter_mut().find(|p| p.id == id) {
            let preserved_uuid = existing.source_uuid.clone();
            *existing = profile.clone();
            existing.source_uuid = preserved_uuid;
        } else {
            guard.push(profile.clone());
        }
    }

    state.remove_active_backend(&id).await;
    #[cfg(feature = "pacer-extension")]
    if let Some(inst_id) = resolved_instance_id {
        let _ = crate::pacer_server::sync_local_instance_binding(state, &id, Some(inst_id));
    }
    state.persist_connections()?;
    state.persist_vault()?;
    Ok(profile)
}

pub async fn set_profile_proxy_mode_cmd(
    state: &AppState,
    profile_id: String,
    use_server_proxy: bool,
    pacer_instance_id: Option<i64>,
) -> Result<ConnectionProfile, String> {
    if !use_server_proxy && state.effective_mdm_policy().enforce_managed_gateway {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业已开启「强制受管网关代理模式」，禁止将数据源切回本地直连"
                .to_string(),
        );
    }
    let existing = state.get_profile(&profile_id)?;
    let (direct, current_instance_id) = match existing.mode.clone() {
        ConnectionMode::PacerManaged { .. } => {
            if use_server_proxy {
                state.remove_active_backend(&profile_id).await;
                return Ok(existing);
            }
            return Err(
                "该数据源由 Pacer 企业平台统一托管（数据库凭据仅存服务端），不支持切回本地直连"
                    .to_string(),
            );
        }
        ConnectionMode::Direct(d) => (d, None),
        ConnectionMode::Hybrid {
            direct: d,
            pacer_instance_id: iid,
            ..
        } => (d, Some(iid)),
    };

    let explicit_id = pacer_instance_id.filter(|&id| id > 0);
    let target_instance_id = if use_server_proxy {
        #[cfg(feature = "pacer-extension")]
        let resolved = explicit_id
            .or(current_instance_id)
            .or_else(|| {
                state
                    .pacer_server
                    .config
                    .read()
                    .ok()
                    .and_then(|g| {
                        g.as_ref()
                            .and_then(|c| c.prefs.local_instance_bindings.get(&profile_id).copied())
                    })
            })
            .or_else(|| {
                state
                    .pacer_server
                    .find_matching_instance(&existing.fingerprint)
                    .map(|(id, _)| id)
            });
        #[cfg(not(feature = "pacer-extension"))]
        let resolved = explicit_id.or(current_instance_id);

        let inst_id = resolved.ok_or_else(|| {
            "请先选择一个要绑定的 Pacer 服务端纳管实例后再启用服务端代理模式".to_string()
        })?;
        Some(inst_id)
    } else {
        explicit_id.or(current_instance_id)
    };

    let next_mode = match target_instance_id {
        Some(inst_id) => ConnectionMode::Hybrid {
            direct,
            pacer_instance_id: inst_id,
            prefer_server_proxy: use_server_proxy,
        },
        None => ConnectionMode::Direct(direct),
    };

    let updated = {
        let mut guard = state.connections.write().map_err(|e| e.to_string())?;
        let conn = guard
            .iter_mut()
            .find(|p| p.id == profile_id)
            .ok_or_else(|| format!("未找到数据源: {profile_id}"))?;
        conn.mode = next_mode;
        conn.clone()
    };

    state.remove_active_backend(&profile_id).await;
    #[cfg(feature = "pacer-extension")]
    if let Some(inst_id) = target_instance_id {
        let _ = crate::pacer_server::sync_local_instance_binding(state, &profile_id, Some(inst_id));
    }
    state.persist_connections()?;
    Ok(updated)
}

fn resolve_draft_password(
    state: &AppState,
    draft_id: Option<&str>,
    candidate: &DirectConfig,
    input_password: Option<String>,
) -> Result<Option<String>, String> {
    if candidate.auth_type.as_deref() == Some("noAuth") {
        return Ok(None);
    }
    if let Some(pwd) = input_password.filter(|p| !p.is_empty()) {
        return Ok(Some(pwd));
    }
    if let Some(existing_id) = draft_id.map(str::trim).filter(|s| !s.is_empty()) {
        let saved_pwd = state
            .passwords
            .read()
            .map_err(|e| e.to_string())?
            .get(existing_id)
            .cloned();
        if let Some(pwd) = saved_pwd {
            if let Some(saved_direct) = saved_direct_for_id(state, Some(existing_id)) {
                if db_endpoint_matches(&saved_direct, candidate) {
                    return Ok(Some(pwd));
                }
            }
            return Err(
                "安全限制：连接引擎、主机、端口、用户名、SSL、SSH 隧道或 Socket 配置已变更，禁止复用已保存密码，请重新输入密码后再测试"
                    .to_string(),
            );
        }
    }
    Ok(None)
}

fn resolve_draft_ssh_secrets(
    state: &AppState,
    draft_id: Option<&str>,
    direct: &mut DirectConfig,
) -> Result<(), String> {
    let Some(existing_id) = draft_id.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(());
    };
    let Some(ref mut ssh_cfg) = direct.ssh else {
        return Ok(());
    };
    if !ssh_cfg.enabled {
        return Ok(());
    }
    let saved_direct = saved_direct_for_id(state, Some(existing_id));
    let matches_saved = saved_direct
        .as_ref()
        .is_some_and(|saved| ssh_endpoint_matches(saved.ssh.as_ref(), Some(ssh_cfg)));
    let pwds = state.passwords.read().map_err(|e| e.to_string())?;
    let saved_ssh_pwd = pwds.get(&format!("ssh_pwd:{existing_id}")).cloned();
    let saved_ssh_pass = pwds.get(&format!("ssh_pass:{existing_id}")).cloned();

    if ssh_cfg.password.as_deref().is_none_or(str::is_empty) {
        if let Some(sp) = saved_ssh_pwd {
            if matches_saved {
                ssh_cfg.password = Some(sp);
            } else if ssh_cfg.auth_type.eq_ignore_ascii_case("password") {
                return Err(
                    "安全限制：SSH 跳板机主机、端口、用户名或认证方式已变更，禁止复用已保存的 SSH 密码，请重新输入"
                        .to_string(),
                );
            }
        }
    }
    if ssh_cfg.passphrase.as_deref().is_none_or(str::is_empty) {
        if let Some(kp) = saved_ssh_pass {
            if matches_saved {
                ssh_cfg.passphrase = Some(kp);
            } else {
                return Err(
                    "安全限制：SSH 跳板机配置已变更，禁止复用已保存的私钥口令，请重新输入"
                        .to_string(),
                );
            }
        }
    }
    Ok(())
}

pub async fn test_connection_draft_cmd(
    state: &AppState,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<PingMetrics, String> {
    if draft.prefer_server_proxy == Some(true) {
        let inst_id = draft.pacer_instance_id.filter(|&id| id > 0).ok_or_else(|| {
            "启用「Pacer 服务端纳管代理」通道前，请先选择要绑定的服务端纳管实例".to_string()
        })?;
        #[cfg(feature = "pacer-extension")]
        {
            let backend = state
                .pacer_server
                .resolve_proxy_backend_with_hint(inst_id, Some(&draft.db_type))?;
            return backend.test_connection().await.map_err(map_err);
        }
        #[cfg(not(feature = "pacer-extension"))]
        {
            let _ = inst_id;
            return Err("当前版本未启用 Pacer 服务端代理模块".to_string());
        }
    }

    let mdm = state.effective_mdm_policy();
    if !mdm.allow_direct_connections || mdm.enforce_managed_gateway {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止本地直连测试，请选择企业受管代理实例"
                .to_string(),
        );
    }
    let (db_type, mut direct, url_password) = resolve_direct_from_draft(&draft);
    state.validate_direct_config_paths(&direct, draft.id.as_deref())?;
    // R6: Never execute arbitrary startup scripts during an unsaved connection test.
    if let Some(ref mut opts) = direct.options {
        opts.startup_script = None;
    }
    let effective_pwd = resolve_draft_password(
        state,
        draft.id.as_deref(),
        &direct,
        password.filter(|p| !p.is_empty()).or(url_password),
    )?;
    resolve_draft_ssh_secrets(state, draft.id.as_deref(), &mut direct)?;

    let fp = ConnectionFingerprint {
        db_type,
        host: direct.host.clone(),
        port: direct.port,
        database: direct.database.clone(),
    };
    let backend = match connect_direct_with_local_drivers(
        &direct,
        effective_pwd.as_deref(),
        &state.local_drivers,
    )
    .await
    {
        Ok(b) => b,
        Err(CoreError::Unsupported(reason)) => {
            return Err(state.format_unsupported_direct_error(
                draft.id.as_deref(),
                draft.pacer_instance_id,
                &fp,
                &reason,
            ));
        }
        Err(err) => return Err(map_err(err)),
    };
    let res = backend.test_connection().await.map_err(map_err);
    let _ = tokio::task::spawn_blocking(move || drop(backend)).await;
    res
}

pub async fn list_databases_draft_cmd(
    state: &AppState,
    draft: ConnectionDraft,
    password: Option<String>,
) -> Result<Vec<DatabaseMeta>, String> {
    if draft.prefer_server_proxy == Some(true) {
        let inst_id = draft.pacer_instance_id.filter(|&id| id > 0).ok_or_else(|| {
            "启用「Pacer 服务端纳管代理」通道前，请先选择要绑定的服务端纳管实例".to_string()
        })?;
        #[cfg(feature = "pacer-extension")]
        {
            let backend = state
                .pacer_server
                .resolve_proxy_backend_with_hint(inst_id, Some(&draft.db_type))?;
            return backend.list_databases().await.map_err(map_err);
        }
        #[cfg(not(feature = "pacer-extension"))]
        {
            let _ = inst_id;
            return Err("当前版本未启用 Pacer 服务端代理模块".to_string());
        }
    }

    let mdm = state.effective_mdm_policy();
    if !mdm.allow_direct_connections || mdm.enforce_managed_gateway {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止本地直连库探测，请选择企业受管代理实例"
                .to_string(),
        );
    }
    let (db_type, mut direct, url_password) = resolve_direct_from_draft(&draft);
    state.validate_direct_config_paths(&direct, draft.id.as_deref())?;
    // R6: Never execute arbitrary startup scripts during an unsaved draft probe.
    if let Some(ref mut opts) = direct.options {
        opts.startup_script = None;
    }
    let effective_pwd = resolve_draft_password(
        state,
        draft.id.as_deref(),
        &direct,
        password.filter(|p| !p.is_empty()).or(url_password),
    )?;
    resolve_draft_ssh_secrets(state, draft.id.as_deref(), &mut direct)?;

    let fp = ConnectionFingerprint {
        db_type,
        host: direct.host.clone(),
        port: direct.port,
        database: direct.database.clone(),
    };
    let backend = match connect_direct_with_local_drivers(
        &direct,
        effective_pwd.as_deref(),
        &state.local_drivers,
    )
    .await
    {
        Ok(b) => b,
        Err(CoreError::Unsupported(reason)) => {
            return Err(state.format_unsupported_direct_error(
                draft.id.as_deref(),
                draft.pacer_instance_id,
                &fp,
                &reason,
            ));
        }
        Err(err) => return Err(map_err(err)),
    };
    let res = backend.list_databases().await.map_err(map_err);
    let _ = tokio::task::spawn_blocking(move || drop(backend)).await;
    res
}

pub async fn delete_connection(state: &AppState, profile_id: String) -> Result<(), String> {
    {
        let mut guard = state.connections.write().map_err(|e| e.to_string())?;
        guard.retain(|p| p.id != profile_id);
    }
    let ssh_pwd_key = format!("ssh_pwd:{profile_id}");
    let ssh_pass_key = format!("ssh_pass:{profile_id}");
    if let Ok(mut pguard) = state.passwords.write() {
        for key in [&profile_id, &ssh_pwd_key, &ssh_pass_key] {
            if let Some(mut old) = pguard.remove(key) {
                old.zeroize();
            }
        }
    }
    if let Ok(mut vguard) = state.persisted_passwords.write() {
        for key in [&profile_id, &ssh_pwd_key, &ssh_pass_key] {
            if let Some(mut old) = vguard.remove(key) {
                old.zeroize();
            }
        }
    }
    state.remove_active_backend(&profile_id).await;
    state.connect_locks.write().await.remove(&profile_id);
    state.persist_connections()?;
    state.persist_vault()?;
    Ok(())
}

pub async fn test_connection_cmd(
    state: &AppState,
    profile_id: String,
    password: Option<String>,
) -> Result<PingMetrics, String> {
    let (_, backend) = state.resolve_backend(&profile_id, password).await?;
    match backend.test_connection().await {
        Ok(m) => Ok(m),
        Err(err) => {
            let msg = map_err(err);
            state.evict_backend_if_error_msg(&profile_id, &msg).await;
            Err(msg)
        }
    }
}

pub async fn disconnect_connection_cmd(
    state: &AppState,
    profile_id: String,
) -> Result<bool, String> {
    Ok(state.remove_active_backend(&profile_id).await)
}

pub async fn list_active_connections_cmd(state: &AppState) -> Result<Vec<String>, String> {
    Ok(state.active_backends.read().await.keys().cloned().collect())
}

pub async fn create_demo_sqlite_connection(
    state: &AppState,
    project_id: Option<String>,
) -> Result<ConnectionProfile, String> {
    let demo_path = state.storage_dir.join("demo_store.sqlite");
    create_demo_sqlite_db(&demo_path).await.map_err(map_err)?;

    let path_str = normalize_display_path(&demo_path);
    let demo_id = "demo-sqlite-store".to_string();
    let target_project_id = project_id
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| state.default_project_id());

    let direct = DirectConfig {
        db_type: DbEngineType::Sqlite,
        host: None,
        port: None,
        database: Some(path_str.clone()),
        jdbc_url: format!("jdbc:sqlite:{path_str}"),
        driver_ref: Some("sqlite_jdbc".to_string()),
        driver_class: None,
        username: None,
        driver_properties: BTreeMap::new(),
        ssh: None,
        ssl: None,
        read_only: false,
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

    let profile = ConnectionProfile {
        id: demo_id.clone(),
        name: "Demo SQLite Store".to_string(),
        project_id: Some(target_project_id),
        source_uuid: Some(demo_id.clone()),
        db_type: DbEngineType::Sqlite,
        env: EnvLevel::Dev,
        color: Some("#22C55E".to_string()),
        comment: Some("Sample local SQLite e-commerce database".to_string()),
        tags: vec!["DEMO".to_string()],
        resource_groups: Vec::new(),
        capabilities: CapabilityFlags::direct_full(false),
        mode: ConnectionMode::Direct(direct),
        fingerprint: ConnectionFingerprint {
            db_type: DbEngineType::Sqlite,
            host: None,
            port: None,
            database: Some(path_str),
        },
    };

    {
        let mut guard = state.connections.write().map_err(|e| e.to_string())?;
        if let Some(existing) = guard.iter_mut().find(|p| p.id == demo_id) {
            *existing = profile.clone();
        } else {
            guard.push(profile.clone());
        }
    }
    state.remove_active_backend(&demo_id).await;
    state.persist_connections()?;
    Ok(profile)
}

pub async fn discover_dbeaver_cmd() -> Vec<DbeaverDiscoveryItem> {
    if cfg!(feature = "enterprise-managed") {
        return Vec::new();
    }
    tokio::task::spawn_blocking(discover_local_dbeaver_files)
        .await
        .unwrap_or_default()
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DialogFilterDto {
    pub name: String,
    pub extensions: Vec<String>,
}

impl AppState {
    /// Validates and registers a file or directory path selected by a trusted native host dialog
    /// (Tauri file dialog or HarmonyOS DocumentViewPicker staging).
    pub fn approve_dialog_path(&self, kind: &str, pb: &Path) -> Result<String, String> {
        match kind {
            "openDir" => {
                let canon = canonicalize_existing_path(pb).map_err(map_err)?;
                if !canon.is_dir() {
                    return Err(format!("目录不存在: {}", pb.display()));
                }
                if self.is_inside_plugins_dir(&canon) {
                    return Err("安全限制：禁止直接授权本地插件目录作为可写工作区".to_string());
                }
                if self.is_protected_storage_target(&canon) {
                    if canonicalize_existing_path(&self.storage_dir)
                        .is_ok_and(|base| paths_match(&canon, &base))
                    {
                        return Ok(normalize_display_path(&canon));
                    }
                    return Err("安全限制：禁止选择内部凭据或状态路径".to_string());
                }
                self.approve_dir(canon.clone());
                self.persist_approved_dir(&canon);
                Ok(normalize_display_path(&canon))
            }
            "saveFile" => {
                let canon = canonicalize_target_path(pb, false).map_err(map_err)?;
                if self.is_protected_storage_target(&canon) {
                    return Err("安全限制：禁止选择内部凭据或状态文件作为保存目标".to_string());
                }
                if self.is_inside_plugins_dir(&canon) {
                    return Err("安全限制：禁止选择本地插件目录作为保存目标".to_string());
                }
                self.approve_write_path(canon.clone());
                self.approve_config_path(canon.clone());
                self.persist_approved_write(&canon);
                Ok(normalize_display_path(&canon))
            }
            "openTextFile" => {
                let canon = canonicalize_existing_path(pb).map_err(map_err)?;
                if self.is_protected_storage_target(&canon) {
                    return Err("安全限制：禁止直接打开内部凭据或状态文件".to_string());
                }
                let allow_write = !self.is_inside_plugins_dir(&canon);
                self.approve_read_path(canon.clone(), allow_write);
                self.approve_config_path(canon.clone());
                if allow_write {
                    self.persist_approved_read(&canon, true);
                }
                Ok(normalize_display_path(&canon))
            }
            "openFile" => {
                let canon = canonicalize_existing_path(pb).map_err(map_err)?;
                if self.is_protected_storage_target(&canon) {
                    return Err("安全限制：禁止直接打开内部凭据或状态文件".to_string());
                }
                self.approve_read_path(canon.clone(), false);
                self.approve_config_path(canon.clone());
                self.persist_approved_read(&canon, false);
                Ok(normalize_display_path(&canon))
            }
            other => Err(format!("不支持的对话框类型: {other}")),
        }
    }
}

pub async fn import_dbeaver_path_cmd(
    state: &AppState,
    path: String,
    include_passwords: Option<bool>,
    project_id: Option<String>,
) -> Result<Vec<ConnectionProfile>, String> {
    if !state.effective_mdm_policy().allow_dbeaver_import {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导入并解密第三方数据库连接配置".to_string(),
        );
    }
    let canon = state.validate_import_dbeaver_path(&path)?;
    let include_pwds = include_passwords.unwrap_or(true);
    let parsed = tokio::task::spawn_blocking(move || {
        import_dbeaver_from_path(&canon, include_pwds).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())??;
    state.merge_imported_dbeaver(parsed, project_id).await
}

pub async fn import_dbeaver_text_cmd(
    state: &AppState,
    text: String,
    project_id: Option<String>,
) -> Result<Vec<ConnectionProfile>, String> {
    if !state.effective_mdm_policy().allow_dbeaver_import {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导入并解密第三方数据库连接配置".to_string(),
        );
    }
    if text.len() > MAX_DBEAVER_IMPORT_TEXT_BYTES {
        return Err(format!(
            "安全限制：导入文本超过 {}MB 上限",
            MAX_DBEAVER_IMPORT_TEXT_BYTES / (1024 * 1024)
        ));
    }
    let parsed =
        tokio::task::spawn_blocking(move || parse_dbeaver_text(&text, None).map_err(map_err))
            .await
            .map_err(|e| e.to_string())??;
    state.merge_imported_dbeaver(parsed, project_id).await
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportResultDto {
    pub path: String,
    pub count: usize,
    pub included_passwords: bool,
    pub files: Vec<String>,
}

pub async fn export_dbeaver_json_cmd(
    state: &AppState,
    profile_ids: Option<Vec<String>>,
) -> Result<String, String> {
    if !state.effective_mdm_policy().allow_connection_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地数据库连接配置".to_string(),
        );
    }
    let selected = state.filter_profiles(profile_ids)?;
    let folders = state.folder_map_by_profile();
    tokio::task::spawn_blocking(move || {
        export_to_dbeaver_json_with_folders(&selected, &folders).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn export_dbeaver_dbp_cmd(
    state: &AppState,
    path: String,
    include_passwords: bool,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    if !state.effective_mdm_policy().allow_connection_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地数据库连接配置与凭据".to_string(),
        );
    }
    let out_path = state.validate_write_path(&path)?;
    let selected = state.filter_profiles(profile_ids)?;
    let folders = state.folder_map_by_profile();
    let passwords = if include_passwords {
        state.collect_passwords()
    } else {
        HashMap::new()
    };
    tokio::task::spawn_blocking(move || {
        let bytes = export_to_dbeaver_dbp_bytes(
            &selected,
            &passwords,
            &folders,
            include_passwords,
            "PacerExport",
        )
        .map_err(map_err)?;

        if let Some(parent) = out_path.parent() {
            std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
        }
        std::fs::write(&out_path, bytes).map_err(|e| e.to_string())?;

        let display_path = normalize_display_path(&out_path);
        Ok(ExportResultDto {
            path: display_path.clone(),
            count: selected.len(),
            included_passwords: include_passwords,
            files: vec![display_path],
        })
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn export_dbeaver_folder_cmd(
    state: &AppState,
    dir_path: String,
    include_passwords: bool,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    if !state.effective_mdm_policy().allow_connection_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地数据库连接配置与凭据".to_string(),
        );
    }
    let out_dir = state.validate_dir_path(&dir_path, true)?;
    let selected = state.filter_profiles(profile_ids)?;
    let folders = state.folder_map_by_profile();
    let passwords = if include_passwords {
        state.collect_passwords()
    } else {
        HashMap::new()
    };
    tokio::task::spawn_blocking(move || {
        let files =
            export_to_dbeaver_folder(&out_dir, &selected, &passwords, &folders, include_passwords)
                .map_err(map_err)?;

        Ok(ExportResultDto {
            path: normalize_display_path(&out_dir),
            count: selected.len(),
            included_passwords: include_passwords,
            files,
        })
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn export_connections_xlsx_cmd(
    state: &AppState,
    path: String,
    include_passwords: Option<bool>,
    profile_ids: Option<Vec<String>>,
) -> Result<ExportResultDto, String> {
    if !state.effective_mdm_policy().allow_connection_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出本地数据库连接配置清单".to_string(),
        );
    }
    let include_passwords = include_passwords.unwrap_or(false);
    let out_path = state.validate_write_path(&path)?;
    let selected = state.filter_profiles(profile_ids)?;
    let folders = state.folder_map_by_profile();
    let passwords = if include_passwords {
        state.collect_passwords()
    } else {
        HashMap::new()
    };

    tokio::task::spawn_blocking(move || {
        let columns = vec![
            "项目".to_string(),
            "数据源名称".to_string(),
            "引擎类型".to_string(),
            "环境".to_string(),
            "主机".to_string(),
            "端口".to_string(),
            "默认库".to_string(),
            "用户名".to_string(),
            "密码".to_string(),
            "连接 URL".to_string(),
            "只读模式".to_string(),
            "备注".to_string(),
        ];

        let mut rows = Vec::with_capacity(selected.len());
        for p in &selected {
            let mut r = BTreeMap::new();
            let direct = match &p.mode {
                ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => Some(d),
                ConnectionMode::PacerManaged { .. } => None,
            };
            let proj = folders.get(&p.id).cloned().unwrap_or_default();
            let host = direct
                .and_then(|d| d.host.clone())
                .or_else(|| p.fingerprint.host.clone())
                .unwrap_or_default();
            let port = direct
                .and_then(|d| d.port)
                .or(p.fingerprint.port)
                .map(|n| serde_json::Value::from(n as i64))
                .unwrap_or(serde_json::Value::String(String::new()));
            let db = direct
                .and_then(|d| d.database.clone())
                .or_else(|| p.fingerprint.database.clone())
                .unwrap_or_default();
            let username = direct.and_then(|d| d.username.clone()).unwrap_or_default();
            let pwd = if include_passwords {
                passwords.get(&p.id).cloned().unwrap_or_default()
            } else {
                String::new()
            };
            // R2: Never leak embedded URL passwords in the URL column.
            let url = direct
                .map(|d| sanitize_connection_url(&d.jdbc_url))
                .unwrap_or_default();
            let read_only = if direct.is_some_and(|d| d.read_only) {
                "是"
            } else {
                "否"
            };
            let env_str = match p.env {
                EnvLevel::Dev => "DEV",
                EnvLevel::Sit => "SIT",
                EnvLevel::Uat => "UAT",
                EnvLevel::Test => "TEST",
                EnvLevel::Prod => "PROD",
                EnvLevel::Unknown => "UNKNOWN",
            };

            r.insert("项目".to_string(), serde_json::Value::String(proj));
            r.insert(
                "数据源名称".to_string(),
                serde_json::Value::String(p.name.clone()),
            );
            r.insert(
                "引擎类型".to_string(),
                serde_json::Value::String(p.db_type.as_pacer_db_type().to_string()),
            );
            r.insert(
                "环境".to_string(),
                serde_json::Value::String(env_str.to_string()),
            );
            r.insert("主机".to_string(), serde_json::Value::String(host));
            r.insert("端口".to_string(), port);
            r.insert("默认库".to_string(), serde_json::Value::String(db));
            r.insert("用户名".to_string(), serde_json::Value::String(username));
            r.insert("密码".to_string(), serde_json::Value::String(pwd));
            r.insert("连接 URL".to_string(), serde_json::Value::String(url));
            r.insert(
                "只读模式".to_string(),
                serde_json::Value::String(read_only.to_string()),
            );
            r.insert(
                "备注".to_string(),
                serde_json::Value::String(p.comment.clone().unwrap_or_default()),
            );
            rows.push(r);
        }

        let count =
            write_xlsx_file(&out_path, "数据源账号清单", &columns, &rows).map_err(map_err)?;

        let display_path = normalize_display_path(&out_path);
        Ok(ExportResultDto {
            path: display_path.clone(),
            count,
            included_passwords: include_passwords,
            files: vec![display_path],
        })
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn export_rows_xlsx_cmd(
    state: &AppState,
    path: String,
    sheet_name: String,
    columns: Vec<String>,
    rows: Vec<BTreeMap<String, serde_json::Value>>,
) -> Result<usize, String> {
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出无水印本地数据表格，请通过企业治理平台发起带水印导出"
                .to_string(),
        );
    }
    let out_path = state.validate_write_path(&path)?;
    tokio::task::spawn_blocking(move || {
        write_xlsx_file(&out_path, &sheet_name, &columns, &rows).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn list_databases_cmd(
    state: &AppState,
    profile_id: String,
    password: Option<String>,
) -> Result<Vec<DatabaseMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, password).await?;
    match backend.list_databases().await {
        Ok(list) => Ok(list),
        Err(err) => {
            let msg = map_err(err);
            state.evict_backend_if_error_msg(&profile_id, &msg).await;
            Err(msg)
        }
    }
}

pub async fn list_tables_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
) -> Result<Vec<TableMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    match backend.list_tables(&db_name).await {
        Ok(list) => Ok(list),
        Err(err) => {
            let msg = map_err(err);
            state.evict_backend_if_error_msg(&profile_id, &msg).await;
            Err(msg)
        }
    }
}

pub async fn list_columns_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<ColumnMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    match backend.list_columns(&db_name, &table_name).await {
        Ok(list) => Ok(list),
        Err(err) => {
            let msg = map_err(err);
            state.evict_backend_if_error_msg(&profile_id, &msg).await;
            Err(msg)
        }
    }
}

pub async fn get_table_ddl_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<String, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    match backend.get_table_ddl(&db_name, &table_name).await {
        Ok(ddl) => Ok(ddl),
        Err(err) => {
            let msg = map_err(err);
            state.evict_backend_if_error_msg(&profile_id, &msg).await;
            Err(msg)
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub async fn execute_sql_cmd(
    state: &AppState,
    profile_id: String,
    db_name: Option<String>,
    sql: String,
    limit: Option<u32>,
    query_id: Option<String>,
    timeout_sec: Option<u32>,
    skip_history: Option<bool>,
    on_chunk: EventSink<QueryChunk>,
) -> Result<QuerySummary, String> {
    execute_sql_for_session_cmd(
        state,
        profile_id,
        db_name,
        sql,
        limit,
        query_id,
        timeout_sec,
        skip_history,
        on_chunk,
        None,
    )
    .await
}

#[allow(clippy::too_many_arguments)]
pub async fn execute_sql_for_session_cmd(
    state: &AppState,
    profile_id: String,
    db_name: Option<String>,
    sql: String,
    limit: Option<u32>,
    query_id: Option<String>,
    timeout_sec: Option<u32>,
    skip_history: Option<bool>,
    on_chunk: EventSink<QueryChunk>,
    session_id: Option<String>,
) -> Result<QuerySummary, String> {
    let (profile, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await?;
    let cache_key = build_session_cache_key(&profile, session_id.as_deref());

    match state
        .extensions
        .check_before_execute(&profile, db_name.as_deref(), &sql)
        .await
        .map_err(map_err)?
    {
        PreExecuteDecision::Allow => {}
        PreExecuteDecision::RequireApproval { reason } => {
            return Err(format!("EXTENSION_APPROVAL_REQUIRED: {reason}"));
        }
        PreExecuteDecision::Block { reason } => {
            return Err(format!("EXTENSION_BLOCKED: {reason}"));
        }
    }

    let effective_timeout_sec = timeout_sec
        .or_else(|| match &profile.mode {
            ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => {
                d.options.as_ref().and_then(|o| o.query_timeout_sec)
            }
            _ => None,
        })
        .filter(|&s| s > 0);

    let (tx, mut rx) = mpsc::channel::<QueryChunk>(16);
    let forwarder = tokio::spawn(async move {
        while let Some(chunk) = rx.recv().await {
            if on_chunk.send(chunk).is_err() {
                break;
            }
        }
    });

    let effective_qid = if query_id.is_some() || effective_timeout_sec.is_some() {
        Some(query_id.unwrap_or_else(|| format!("q_{}", Uuid::new_v4())))
    } else {
        None
    };

    let cancel_rx_opt = if let Some(ref qid) = effective_qid {
        let (ctx, crx) = oneshot::channel::<()>();
        state.running_queries.write().await.insert(
            qid.clone(),
            RunningQueryHandle {
                cancel_tx: ctx,
                backend: Arc::clone(&backend),
            },
        );
        Some(crx)
    } else {
        None
    };

    let req = QueryReq {
        database: db_name.clone(),
        sql: sql.clone(),
        limit,
        query_id: effective_qid.clone(),
        timeout_sec: effective_timeout_sec,
    };

    let exec_result = match (cancel_rx_opt, effective_timeout_sec) {
        (Some(cancel_rx), Some(secs)) => {
            let sleep_fut = tokio::time::sleep(Duration::from_secs(u64::from(secs)));
            tokio::pin!(sleep_fut);
            tokio::select! {
                res = backend.execute_query(req, tx) => res,
                _ = cancel_rx => Err(CoreError::ExecutionFailed(
                    "QUERY_CANCELLED: 用户已手动中止当前查询".to_string(),
                )),
                _ = &mut sleep_fut => {
                    if let Some(ref qid) = effective_qid {
                        let _ = backend.cancel_running_query(qid).await;
                    }
                    Err(CoreError::ExecutionFailed(format!(
                        "QUERY_TIMEOUT: 查询执行超过 {} 秒超时限制，已自动触发终止",
                        secs
                    )))
                }
            }
        }
        (Some(cancel_rx), None) => {
            tokio::select! {
                res = backend.execute_query(req, tx) => res,
                _ = cancel_rx => Err(CoreError::ExecutionFailed(
                    "QUERY_CANCELLED: 用户已手动中止当前查询".to_string(),
                )),
            }
        }
        (None, _) => backend.execute_query(req, tx).await,
    };

    if let Some(ref qid) = effective_qid {
        state.running_queries.write().await.remove(qid);
    }

    let _ = forwarder.await;
    let timestamp = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();

    let record_history = !skip_history.unwrap_or(false);
    let sanitized_sql = sanitize_sql_for_history(&sql);
    match exec_result {
        Ok(summary) => {
            if !summary.success {
                if let Some(ref err_msg) = summary.error_message {
                    state
                        .evict_backend_key_if_error_msg(&cache_key, err_msg)
                        .await;
                }
            }
            if record_history {
                state.push_history(QueryHistoryEntry {
                    id: Uuid::new_v4().to_string(),
                    timestamp,
                    project_id: profile.project_id.clone(),
                    profile_id: profile.id.clone(),
                    profile_name: profile.name.clone(),
                    database: db_name.clone(),
                    sql: sanitized_sql.clone(),
                    duration_ms: summary.duration_ms,
                    row_count: summary.total_rows,
                    affected_rows: summary.affected_rows,
                    success: summary.success,
                    error_message: summary.error_message.clone(),
                    pinned: false,
                });
            }
            state
                .extensions
                .emit_audit(&AuditEvent {
                    connection_id: profile.id,
                    connection_name: profile.name,
                    database: db_name,
                    sql: sanitized_sql,
                    duration_ms: summary.duration_ms,
                    rows: summary.total_rows,
                    affected_rows: summary.affected_rows,
                    success: summary.success,
                    error_message: summary.error_message.clone(),
                })
                .await;
            Ok(summary)
        }
        Err(err) => {
            let msg = err.to_string();
            state.evict_backend_key_if_error_msg(&cache_key, &msg).await;
            if record_history {
                state.push_history(QueryHistoryEntry {
                    id: Uuid::new_v4().to_string(),
                    timestamp,
                    project_id: profile.project_id.clone(),
                    profile_id: profile.id.clone(),
                    profile_name: profile.name.clone(),
                    database: db_name.clone(),
                    sql: sanitized_sql.clone(),
                    duration_ms: 0,
                    row_count: 0,
                    affected_rows: None,
                    success: false,
                    error_message: Some(msg.clone()),
                    pinned: false,
                });
            }
            state
                .extensions
                .emit_audit(&AuditEvent {
                    connection_id: profile.id,
                    connection_name: profile.name,
                    database: db_name,
                    sql: sanitized_sql,
                    duration_ms: 0,
                    rows: 0,
                    affected_rows: None,
                    success: false,
                    error_message: Some(msg.clone()),
                })
                .await;
            Err(msg)
        }
    }
}

pub async fn explain_sql_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    sql: String,
) -> Result<ExplainResult, String> {
    let (profile, backend) = state.resolve_backend(&profile_id, None).await?;
    let analysis = analyze_sql(&sql, &profile.db_type);
    if analysis.statements.is_empty() {
        return Err("EXPLAIN 需要提供有效的 SQL 语句".to_string());
    }
    if analysis.statements.len() > 1 {
        return Err("安全限制：EXPLAIN 仅允许单条 SQL 语句，禁止拼接多条语句".to_string());
    }
    let stmt = &analysis.statements[0];
    let is_read_only_sql = matches!(analysis.overall_kind, SqlAccessKind::ReadOnly);
    let profile_read_only = matches!(
        &profile.mode,
        ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } if d.read_only
    ) || !profile.capabilities.can_dml;

    if profile_read_only && !is_read_only_sql {
        return Err("安全限制：只读连接禁止对写操作/DDL/DCL 或未知语句执行 EXPLAIN".to_string());
    }
    if !is_read_only_sql
        && (stmt.statement_type.starts_with("EXPLAIN_ANALYZE_")
            || matches!(
                analysis.overall_kind,
                SqlAccessKind::WriteDdl | SqlAccessKind::AdminOrDcl | SqlAccessKind::Unknown
            ))
    {
        return Err(format!(
            "安全限制：禁止通过 EXPLAIN 执行高危或会实际修改数据的语句 ({})",
            stmt.statement_type
        ));
    }

    match state
        .extensions
        .check_before_execute(&profile, Some(db_name.as_str()), &sql)
        .await
        .map_err(map_err)?
    {
        PreExecuteDecision::Allow => {}
        PreExecuteDecision::RequireApproval { reason } => {
            return Err(format!("EXTENSION_APPROVAL_REQUIRED: {reason}"));
        }
        PreExecuteDecision::Block { reason } => {
            return Err(format!("EXTENSION_BLOCKED: {reason}"));
        }
    }

    backend.explain(&db_name, &sql).await.map_err(map_err)
}

pub async fn analyze_sql_cmd(sql: String, db_type: DbEngineType) -> Result<ScriptAnalysis, String> {
    tokio::task::spawn_blocking(move || analyze_sql(&sql, &db_type))
        .await
        .map_err(|e| e.to_string())
}

pub fn list_query_history_cmd(state: &AppState) -> Result<Vec<QueryHistoryEntry>, String> {
    state
        .history
        .read()
        .map(|g| g.clone())
        .map_err(|e| e.to_string())
}

pub fn list_extensions_cmd(state: &AppState) -> Vec<ExtensionMeta> {
    state.extensions.list_extensions()
}

pub async fn list_indexes_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<IndexMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    backend
        .list_indexes(&db_name, &table_name)
        .await
        .map_err(map_err)
}

pub async fn cancel_query_cmd(state: &AppState, query_id: String) -> Result<bool, String> {
    let entry = state.running_queries.write().await.remove(&query_id);
    if let Some(handle) = entry {
        let killed_remote = handle
            .backend
            .cancel_running_query(&query_id)
            .await
            .unwrap_or(false);
        let signaled_local = handle.cancel_tx.send(()).is_ok();
        Ok(killed_remote || signaled_local)
    } else {
        Ok(false)
    }
}

pub async fn list_foreign_keys_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    table_name: String,
) -> Result<Vec<ForeignKeyMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    backend
        .list_foreign_keys(&db_name, &table_name)
        .await
        .map_err(map_err)
}

pub async fn list_routines_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
) -> Result<Vec<RoutineMeta>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    backend.list_routines(&db_name).await.map_err(map_err)
}

pub async fn get_transaction_status_cmd(
    state: &AppState,
    profile_id: String,
) -> Result<TransactionStatus, String> {
    get_transaction_status_for_session_cmd(state, profile_id, None).await
}

pub async fn get_transaction_status_for_session_cmd(
    state: &AppState,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    let (_, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await?;
    backend.transaction_status().await.map_err(map_err)
}

pub async fn set_transaction_mode_cmd(
    state: &AppState,
    profile_id: String,
    manual: bool,
) -> Result<TransactionStatus, String> {
    set_transaction_mode_for_session_cmd(state, profile_id, manual, None).await
}

pub async fn set_transaction_mode_for_session_cmd(
    state: &AppState,
    profile_id: String,
    manual: bool,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    let (_, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await?;
    backend
        .set_manual_transaction(manual)
        .await
        .map_err(map_err)
}

pub async fn commit_transaction_cmd(
    state: &AppState,
    profile_id: String,
) -> Result<TransactionStatus, String> {
    commit_transaction_for_session_cmd(state, profile_id, None).await
}

pub async fn commit_transaction_for_session_cmd(
    state: &AppState,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    let (_, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await?;
    backend.commit_transaction().await.map_err(map_err)
}

pub async fn rollback_transaction_cmd(
    state: &AppState,
    profile_id: String,
) -> Result<TransactionStatus, String> {
    rollback_transaction_for_session_cmd(state, profile_id, None).await
}

pub async fn rollback_transaction_for_session_cmd(
    state: &AppState,
    profile_id: String,
    session_id: Option<String>,
) -> Result<TransactionStatus, String> {
    let (_, backend) = state
        .resolve_backend_for_session(&profile_id, session_id.as_deref(), None)
        .await?;
    backend.rollback_transaction().await.map_err(map_err)
}

pub async fn format_sql_cmd(sql: String) -> Result<String, String> {
    tokio::task::spawn_blocking(move || format_sql(&sql))
        .await
        .map_err(|e| e.to_string())
}

pub async fn extract_statement_at_cursor_cmd(
    sql: String,
    cursor_offset: usize,
) -> Result<Option<String>, String> {
    tokio::task::spawn_blocking(move || extract_statement_at_cursor(&sql, cursor_offset))
        .await
        .map_err(|e| e.to_string())
}

pub async fn extract_markdown_sql_blocks_cmd(
    content: String,
) -> Result<Vec<MarkdownSqlBlock>, String> {
    tokio::task::spawn_blocking(move || extract_markdown_sql_blocks(&content))
        .await
        .map_err(|e| e.to_string())
}

pub async fn open_text_file_cmd(
    state: &AppState,
    path: String,
    encoding_override: Option<String>,
) -> Result<OpenedFileDto, String> {
    let canon = state.validate_read_path(&path)?;
    tokio::task::spawn_blocking(move || {
        open_text_file(&canon, encoding_override.as_deref()).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn save_text_file_cmd(
    state: &AppState,
    path: String,
    content: String,
    encoding: String,
    line_ending: String,
    with_bom: bool,
) -> Result<FileStatsDto, String> {
    let canon = state.validate_write_path(&path)?;
    let canon_for_approve = canon.clone();
    let stats = tokio::task::spawn_blocking(move || {
        save_text_file(&canon, &content, &encoding, &line_ending, with_bom).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())??;
    state.approve_read_path(canon_for_approve.clone(), true);
    state.persist_approved_read(&canon_for_approve, true);
    Ok(stats)
}

pub async fn list_workspace_files_cmd(
    state: &AppState,
    dir_path: String,
) -> Result<Vec<WorkspaceFileEntry>, String> {
    let canon = match state.validate_dir_path(&dir_path, false) {
        Ok(c) => c,
        Err(err) => {
            let candidate =
                canonicalize_existing_path(Path::new(&dir_path)).map_err(|_| err.clone())?;
            let base =
                canonicalize_existing_path(&state.storage_dir).map_err(|_| err.clone())?;
            if candidate.is_dir() && paths_match(&candidate, &base) {
                candidate
            } else {
                return Err(err);
            }
        }
    };
    let state_ref = state.clone();
    tokio::task::spawn_blocking(move || {
        let entries = list_workspace_files(&canon).map_err(map_err)?;
        Ok(entries
            .into_iter()
            .filter(|entry| {
                let p = Path::new(&entry.path);
                match canonicalize_existing_path(p) {
                    Ok(ec) => !state_ref.is_protected_storage_target(&ec),
                    Err(_) => !state_ref.is_protected_storage_target(p),
                }
            })
            .collect())
    })
    .await
    .map_err(|e| e.to_string())?
}

fn sanitize_single_entry_name(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("名称不能为空".to_string());
    }
    if trimmed == "." || trimmed == ".." {
        return Err("非法文件或文件夹名称".to_string());
    }
    if trimmed.chars().count() > 180 {
        return Err("名称过长（上限 180 字符）".to_string());
    }
    if trimmed.ends_with('.') {
        return Err("名称不能以英文句点结尾".to_string());
    }
    if trimmed.chars().any(|c| {
        c.is_control()
            || matches!(
                c,
                '/' | '\\' | '\0' | '<' | '>' | ':' | '"' | '|' | '?' | '*'
            )
    }) {
        return Err("名称不能包含路径分隔符或非法字符 (< > : \" / \\ | ? *)".to_string());
    }
    let stem = trimmed
        .split('.')
        .next()
        .unwrap_or(trimmed)
        .to_ascii_uppercase();
    if matches!(
        stem.as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    ) {
        return Err(format!("名称使用了系统保留字: {trimmed}"));
    }
    Ok(trimmed.to_string())
}

fn build_workspace_entry(path: &Path) -> Result<WorkspaceFileEntry, String> {
    let canon = canonicalize_existing_path(path).map_err(map_err)?;
    let meta = std::fs::metadata(&canon).map_err(|e| format!("读取文件元数据失败: {e}"))?;
    let is_dir = meta.is_dir();
    let name = canon
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("")
        .to_string();
    let extension = if is_dir {
        None
    } else {
        canon
            .extension()
            .and_then(|e| e.to_str())
            .map(|e| e.to_ascii_lowercase())
    };
    Ok(WorkspaceFileEntry {
        path: normalize_display_path(&canon),
        name,
        is_dir,
        size: if is_dir { 0 } else { meta.len() },
        extension,
    })
}

pub async fn create_workspace_file_cmd(
    state: &AppState,
    parent_dir: String,
    file_name: String,
    initial_content: Option<String>,
) -> Result<OpenedFileDto, String> {
    let parent_canon = state.validate_dir_path(&parent_dir, true)?;
    let safe_name = sanitize_single_entry_name(&file_name)?;
    let target = parent_canon.join(&safe_name);
    let canon_target = state.validate_write_path(&target.to_string_lossy())?;
    let content = initial_content.unwrap_or_default();
    let canon_for_approve = canon_target.clone();
    let opened = tokio::task::spawn_blocking(move || {
        if canon_target.exists() {
            return Err(format!("文件已存在: {safe_name}"));
        }
        save_text_file(&canon_target, &content, "UTF-8", "LF", false).map_err(map_err)?;
        open_text_file(&canon_target, None).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())??;
    state.approve_read_path(canon_for_approve, true);
    Ok(opened)
}

pub async fn create_workspace_dir_cmd(
    state: &AppState,
    parent_dir: String,
    dir_name: String,
) -> Result<WorkspaceFileEntry, String> {
    let parent_canon = state.validate_dir_path(&parent_dir, true)?;
    let safe_name = sanitize_single_entry_name(&dir_name)?;
    let target = parent_canon.join(&safe_name);
    let canon_target = state.validate_write_path(&target.to_string_lossy())?;
    tokio::task::spawn_blocking(move || {
        if canon_target.exists() {
            return Err(format!("目录或文件已存在: {safe_name}"));
        }
        std::fs::create_dir(&canon_target).map_err(|e| format!("创建文件夹失败: {e}"))?;
        build_workspace_entry(&canon_target)
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn rename_workspace_entry_cmd(
    state: &AppState,
    old_path: String,
    new_name: String,
) -> Result<WorkspaceFileEntry, String> {
    let old_canon = state.validate_managed_entry_path(&old_path)?;
    let safe_name = sanitize_single_entry_name(&new_name)?;
    let parent = old_canon
        .parent()
        .ok_or_else(|| "无法解析目标父目录".to_string())?;
    let old_name = old_canon
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("")
        .to_string();
    if old_name == safe_name {
        return build_workspace_entry(&old_canon);
    }
    let target = parent.join(&safe_name);
    let is_case_only = old_name.eq_ignore_ascii_case(&safe_name);
    if !is_case_only && target.exists() {
        return Err(format!("目标名称已存在: {safe_name}"));
    }
    let _target_validated = state.validate_write_path(&target.to_string_lossy())?;
    let was_file = old_canon.is_file();
    let renamed = tokio::task::spawn_blocking(move || {
        std::fs::rename(&old_canon, &target).map_err(|e| format!("重命名失败: {e}"))?;
        build_workspace_entry(&target)
    })
    .await
    .map_err(|e| e.to_string())??;
    if was_file {
        if let Ok(new_canon) = canonicalize_existing_path(Path::new(&renamed.path)) {
            state.approve_read_path(new_canon, true);
        }
    }
    Ok(renamed)
}

pub async fn duplicate_workspace_file_cmd(
    state: &AppState,
    source_path: String,
    new_name: Option<String>,
) -> Result<OpenedFileDto, String> {
    let src_canon = state.validate_managed_entry_path(&source_path)?;
    if !src_canon.is_file() {
        return Err("仅支持复制脚本或文本文件，不支持复制文件夹".to_string());
    }
    let parent = src_canon
        .parent()
        .ok_or_else(|| "无法解析文件父目录".to_string())?
        .to_path_buf();
    let target_name = match new_name.filter(|s| !s.trim().is_empty()) {
        Some(custom) => sanitize_single_entry_name(&custom)?,
        None => {
            let stem = src_canon
                .file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("script");
            let ext = src_canon
                .extension()
                .and_then(|s| s.to_str())
                .map(|e| format!(".{e}"))
                .unwrap_or_default();
            let mut chosen = None;
            for idx in 1..=999usize {
                let candidate = if idx == 1 {
                    format!("{stem}_copy{ext}")
                } else {
                    format!("{stem}_copy{idx}{ext}")
                };
                if !parent.join(&candidate).exists() {
                    chosen = Some(candidate);
                    break;
                }
            }
            chosen.ok_or_else(|| "无法生成可用的副本文件名".to_string())?
        }
    };
    let target = parent.join(&target_name);
    let target_validated = state.validate_write_path(&target.to_string_lossy())?;
    let approve_target = target_validated.clone();
    let opened = tokio::task::spawn_blocking(move || {
        if target_validated.exists() {
            return Err(format!("目标文件已存在: {target_name}"));
        }
        std::fs::copy(&src_canon, &target_validated).map_err(|e| format!("复制文件失败: {e}"))?;
        open_text_file(&target_validated, None).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())??;
    state.approve_read_path(approve_target, true);
    Ok(opened)
}

pub async fn delete_workspace_entry_cmd(
    state: &AppState,
    target_path: String,
    recursive: Option<bool>,
) -> Result<(), String> {
    let canon = state.validate_managed_entry_path(&target_path)?;
    let allow_recursive = recursive.unwrap_or(false);
    tokio::task::spawn_blocking(move || {
        if canon.is_dir() {
            if allow_recursive {
                std::fs::remove_dir_all(&canon).map_err(|e| format!("删除文件夹失败: {e}"))?;
            } else {
                std::fs::remove_dir(&canon)
                    .map_err(|e| format!("删除文件夹失败（目录非空或无权限）: {e}"))?;
            }
        } else {
            std::fs::remove_file(&canon).map_err(|e| format!("删除文件失败: {e}"))?;
        }
        Ok(())
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn create_demo_markdown_file_cmd(state: &AppState) -> Result<OpenedFileDto, String> {
    let storage_dir = state.storage_dir.clone();
    let opened =
        tokio::task::spawn_blocking(move || ensure_demo_markdown_file(&storage_dir).map_err(map_err))
            .await
            .map_err(|e| e.to_string())??;
    if let Ok(canon) = canonicalize_existing_path(Path::new(&opened.path)) {
        state.approve_read_path(canon, true);
    }
    Ok(opened)
}

pub async fn reveal_in_explorer_cmd(state: &AppState, path: String) -> Result<(), String> {
    let target = state.validate_reveal_path(&path)?;
    tokio::task::spawn_blocking(move || {
        if !target.exists() {
            return Err(format!("路径不存在: {}", target.display()));
        }

        #[cfg(target_os = "windows")]
        {
            let win_path = normalize_windows_shell_path(&target);
            let mut cmd = std::process::Command::new("explorer");
            if target.is_file() {
                cmd.arg(format!("/select,{win_path}"));
            } else {
                cmd.arg(&win_path);
            }
            cmd.spawn()
                .map_err(|e| format!("无法打开资源管理器: {e}"))?;
        }

        #[cfg(target_os = "macos")]
        {
            let mut cmd = std::process::Command::new("open");
            if target.is_file() {
                cmd.arg("-R");
            }
            cmd.arg(&target);
            cmd.spawn().map_err(|e| format!("无法打开 Finder: {e}"))?;
        }

        #[cfg(target_env = "ohos")]
        {
            return Err(format!(
                "鸿蒙沙箱路径暂不支持直接拉起系统文件管理器，当前文件位置：{}",
                target.display()
            ));
        }

        #[cfg(all(unix, not(target_os = "macos"), not(target_env = "ohos")))]
        {
            let dir = if target.is_file() {
                target.parent().unwrap_or(&target)
            } else {
                target.as_path()
            };
            std::process::Command::new("xdg-open")
                .arg(dir)
                .spawn()
                .map_err(|e| format!("无法打开文件管理器: {e}"))?;
        }

        Ok(())
    })
    .await
    .map_err(|e| e.to_string())?
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceInfoDto {
    pub workspace_dir: String,
    pub consoles_dir: String,
    pub plugins_dir: String,
    pub is_portable: bool,
    pub app_version: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginSnippetItem {
    pub title: String,
    #[serde(default)]
    pub category: Option<String>,
    pub sql: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginSqlRule {
    pub code: String,
    #[serde(default)]
    pub level: String,
    pub pattern: String,
    pub message: String,
}

fn default_governance_kind() -> String {
    "pacer".to_string()
}

fn default_auth_type() -> String {
    "login-token".to_string()
}

fn default_auth_header() -> String {
    "Authorization".to_string()
}

fn default_auth_scheme() -> String {
    "Bearer".to_string()
}

fn default_token_json_path() -> String {
    "data.token".to_string()
}

fn default_submit_content_type() -> String {
    "json".to_string()
}

/// Declarative response extraction rules so any third-party SQL review platform
/// (Archery, Yearning, SQLE, Bytebase, custom enterprise ITSM/HTTP APIs) maps
/// cleanly into PacerGrip's unified preflight, submit, and workflow progress views.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GovernanceResponseMapping {
    #[serde(default)]
    pub ticket_id_path: Option<String>,
    #[serde(default)]
    pub ticket_url_template: Option<String>,
    #[serde(default)]
    pub message_path: Option<String>,
    #[serde(default)]
    pub error_message_path: Option<String>,
    /// Optional business-level status code check for platforms returning HTTP 200 on failure (e.g. SQLE code=0, Yearning code=1200)
    #[serde(default)]
    pub success_code_path: Option<String>,
    #[serde(default)]
    pub success_code_values: Vec<String>,
    #[serde(default)]
    pub list_items_path: Option<String>,
    #[serde(default)]
    pub item_id_path: Option<String>,
    #[serde(default)]
    pub item_title_path: Option<String>,
    #[serde(default)]
    pub item_status_path: Option<String>,
    #[serde(default)]
    pub item_instance_path: Option<String>,
    #[serde(default)]
    pub item_db_path: Option<String>,
    #[serde(default)]
    pub item_env_path: Option<String>,
    #[serde(default)]
    pub item_sql_path: Option<String>,
    #[serde(default)]
    pub item_creator_path: Option<String>,
    #[serde(default)]
    pub item_time_path: Option<String>,
    #[serde(default)]
    pub audit_violations_path: Option<String>,
    #[serde(default)]
    pub violation_level_path: Option<String>,
    #[serde(default)]
    pub violation_rule_path: Option<String>,
    #[serde(default)]
    pub violation_message_path: Option<String>,
    #[serde(default)]
    pub instances_list_path: Option<String>,
    #[serde(default)]
    pub instance_id_path: Option<String>,
    #[serde(default)]
    pub instance_name_path: Option<String>,
    #[serde(default)]
    pub instance_db_type_path: Option<String>,
    #[serde(default)]
    pub groups_list_path: Option<String>,
    #[serde(default)]
    pub group_id_path: Option<String>,
    #[serde(default)]
    pub group_name_path: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GovernanceProviderConfig {
    /// "pacer" (native Pacer server) | "http-webhook" (declarative third-party approval/audit platform)
    #[serde(default = "default_governance_kind")]
    pub kind: String,
    /// Optional platform preset hint: "pacer" | "archery" | "yearning" | "sqle" | "bytebase" | "custom-http"
    #[serde(default)]
    pub preset: Option<String>,
    #[serde(default)]
    pub display_name: String,
    pub server_url: String,
    #[serde(default)]
    pub web_console_url: Option<String>,
    #[serde(default)]
    pub tenant_id: Option<String>,
    #[serde(default)]
    pub allow_insecure_lan_http: bool,
    /// Authentication mode: "login-token" | "static-token" | "api-key" | "basic" | "none"
    #[serde(default = "default_auth_type")]
    pub auth_type: String,
    /// Endpoint paths & optional HTTP methods used by external HTTP platforms
    #[serde(default)]
    pub login_path: Option<String>,
    #[serde(default)]
    pub login_method: Option<String>,
    /// Optional token refresh endpoint (e.g. Archery "/api/auth/token/refresh/")
    #[serde(default)]
    pub refresh_path: Option<String>,
    #[serde(default)]
    pub instances_path: Option<String>,
    #[serde(default)]
    pub groups_path: Option<String>,
    #[serde(default)]
    pub audit_path: Option<String>,
    #[serde(default)]
    pub audit_method: Option<String>,
    #[serde(default)]
    pub submit_path: Option<String>,
    #[serde(default)]
    pub submit_method: Option<String>,
    /// Request body encoding for submit/record_change: "json" (default) | "form"
    #[serde(default = "default_submit_content_type")]
    pub submit_content_type: String,
    #[serde(default)]
    pub list_tickets_path: Option<String>,
    #[serde(default)]
    pub list_tickets_method: Option<String>,
    /// Optional single-ticket detail endpoint (e.g. Archery "/api/v1/workflow/{{ticketId}}/")
    #[serde(default)]
    pub ticket_detail_path: Option<String>,
    #[serde(default)]
    pub record_change_path: Option<String>,
    /// Auth header formatting for external HTTP plugins
    #[serde(default = "default_auth_header")]
    pub auth_header_name: String,
    #[serde(default = "default_auth_scheme")]
    pub auth_scheme: String,
    #[serde(default = "default_token_json_path")]
    pub token_json_path: String,
    #[serde(default)]
    pub refresh_token_json_path: Option<String>,
    /// Optional extra HTTP headers sent on every request (supports {{var}} interpolation)
    #[serde(default)]
    pub extra_headers: HashMap<String, String>,
    /// Declarative request payload templates (supports {{var}}, {{var|fallback}}, {{$int:var}}, {{$bool:var}}, {{$float:var}}, {{$raw:var}}, {{$csv:var}}, {{$opt:var}})
    #[serde(default)]
    pub login_body_template: Option<serde_json::Value>,
    #[serde(default)]
    pub refresh_body_template: Option<serde_json::Value>,
    #[serde(default)]
    pub audit_body_template: Option<serde_json::Value>,
    #[serde(default)]
    pub submit_body_template: Option<serde_json::Value>,
    #[serde(default)]
    pub record_body_template: Option<serde_json::Value>,
    /// Configured default field values for one-click submission (e.g. Archery groupId, instanceId, isBackup, syntaxType, projectName, reviewers)
    #[serde(default)]
    pub default_fields: HashMap<String, serde_json::Value>,
    /// Per-local-connection target overrides keyed by local profileId (e.g. { "prof-1": { "instanceId": 12, "groupId": 7 } })
    #[serde(default)]
    pub connection_bindings: HashMap<String, serde_json::Value>,
    /// Declarative response mapping for ticket IDs, ticket URLs, audit violations, instances, groups & ticket lists
    #[serde(default)]
    pub response_mapping: Option<GovernanceResponseMapping>,
    /// Optional default form templates & non-prod auto-approve overrides
    #[serde(default)]
    pub default_reason_template: Option<String>,
    #[serde(default)]
    pub default_ticket_type: Option<String>,
    #[serde(default)]
    pub auto_approve_envs: Vec<String>,
    #[serde(default)]
    pub auto_record_non_prod_direct: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalPluginManifest {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub version: String,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub description: String,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub snippets: Vec<PluginSnippetItem>,
    #[serde(default)]
    pub sql_rules: Vec<PluginSqlRule>,
    #[serde(default)]
    pub governance_provider: Option<GovernanceProviderConfig>,
    #[serde(default)]
    pub manifest_path: String,
}

fn sanitize_console_filename(raw: &str) -> String {
    let base = raw.rsplit(['/', '\\']).next().unwrap_or("").trim();
    let mut cleaned: String = base
        .chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '_',
            _ if c.is_control() => '_',
            _ => c,
        })
        .collect();
    while cleaned.contains("..") {
        cleaned = cleaned.replace("..", "_");
    }
    let cleaned = cleaned.trim_matches('.').trim();
    if cleaned.is_empty() {
        return "console_1.sql".to_string();
    }
    if cleaned.to_ascii_lowercase().ends_with(".sql") {
        cleaned.to_string()
    } else {
        format!("{cleaned}.sql")
    }
}

pub(crate) fn normalize_display_path(p: &Path) -> String {
    let s = p.to_string_lossy().replace('\\', "/");
    if let Some(rest) = s.strip_prefix("//?/UNC/") {
        format!("//{rest}")
    } else if let Some(rest) = s.strip_prefix("//?/") {
        rest.to_string()
    } else {
        s
    }
}

#[cfg(target_os = "windows")]
fn normalize_windows_shell_path(p: &Path) -> String {
    normalize_display_path(p).replace('/', "\\")
}

pub fn get_workspace_info_cmd(state: &AppState) -> WorkspaceInfoDto {
    let consoles = state.storage_dir.join("consoles");
    let plugins = state.storage_dir.join("plugins");
    WorkspaceInfoDto {
        workspace_dir: normalize_display_path(&state.storage_dir),
        consoles_dir: normalize_display_path(&consoles),
        plugins_dir: normalize_display_path(&plugins),
        is_portable: state.is_portable,
        app_version: env!("CARGO_PKG_VERSION").to_string(),
    }
}

pub async fn save_console_scratch_cmd(
    state: &AppState,
    file_name: String,
    content: String,
) -> Result<String, String> {
    if content.len() > 2 * 1024 * 1024 {
        return Ok(String::new());
    }
    let consoles_dir = state.storage_dir.join("consoles");
    tokio::task::spawn_blocking(move || {
        std::fs::create_dir_all(&consoles_dir).map_err(|e| e.to_string())?;
        let canon_dir = canonicalize_existing_path(&consoles_dir).map_err(map_err)?;
        let safe_name = sanitize_console_filename(&file_name);
        reject_traversal_components(Path::new(&safe_name)).map_err(map_err)?;
        let target =
            canonicalize_target_path(&canon_dir.join(safe_name), false).map_err(map_err)?;
        if !is_path_within_any_root(&target, &[canon_dir]) {
            return Err("安全限制：控制台草稿路径越界".to_string());
        }
        std::fs::write(&target, content.as_bytes()).map_err(|e| e.to_string())?;
        Ok(normalize_display_path(&target))
    })
    .await
    .map_err(|e| e.to_string())?
}

fn scan_plugins_dir(plugins_dir: &Path) -> Vec<LocalPluginManifest> {
    if !plugins_dir.is_dir() {
        return Vec::new();
    }
    let mut manifests = Vec::new();
    let Ok(entries) = std::fs::read_dir(plugins_dir) else {
        return manifests;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        let candidate = if path.is_dir() {
            path.join("pacer-plugin.json")
        } else if path
            .file_name()
            .and_then(|n| n.to_str())
            .is_some_and(|n| n.ends_with(".pacer-plugin.json"))
        {
            path
        } else {
            continue;
        };
        if !candidate.is_file() {
            continue;
        }
        let Ok(raw) = std::fs::read_to_string(&candidate) else {
            continue;
        };
        let Ok(mut parsed) = serde_json::from_str::<LocalPluginManifest>(&raw) else {
            continue;
        };
        parsed.manifest_path = normalize_display_path(&candidate);
        manifests.push(parsed);
    }
    manifests.sort_by_key(|a| a.name.to_ascii_lowercase());
    manifests
}

pub async fn list_local_plugins_cmd(state: &AppState) -> Result<Vec<LocalPluginManifest>, String> {
    let plugins_dir = state.storage_dir.join("plugins");
    tokio::task::spawn_blocking(move || {
        let _ = std::fs::create_dir_all(&plugins_dir);
        Ok(scan_plugins_dir(&plugins_dir))
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn create_sample_plugin_cmd(
    state: &AppState,
) -> Result<Vec<LocalPluginManifest>, String> {
    let plugins_root = state.storage_dir.join("plugins");
    tokio::task::spawn_blocking(move || {
        let plugin_dir = plugins_root.join("team-sql-pack");
        std::fs::create_dir_all(&plugin_dir).map_err(|e| e.to_string())?;
        let manifest_file = plugin_dir.join("pacer-plugin.json");
        if !manifest_file.is_file() {
            let sample = LocalPluginManifest {
                id: "team-sql-pack".to_string(),
                name: "团队规范与高频 SQL 插件包".to_string(),
                version: "1.0.0".to_string(),
                author: Some("Pacer Workspace".to_string()),
                description: "放在 pacer-workspace/plugins 目录下的 JSON 本地插件示例，无需重编译即可热加载 SQL 模板与团队安全审计规则。".to_string(),
                enabled: true,
                snippets: vec![
                    PluginSnippetItem {
                        title: "查看当前库表体积排行".to_string(),
                        category: Some("扩展模板".to_string()),
                        sql: "SELECT table_name, table_rows,\n  ROUND((data_length + index_length) / 1024 / 1024, 2) AS size_mb\nFROM information_schema.tables\nWHERE table_schema = DATABASE()\nORDER BY size_mb DESC\nLIMIT 20;".to_string(),
                    },
                    PluginSnippetItem {
                        title: "按时间范围统计订单汇总".to_string(),
                        category: Some("扩展模板".to_string()),
                        sql: "SELECT DATE(created_at) AS biz_day, COUNT(*) AS cnt, SUM(total_amount) AS total_amt\nFROM orders\nGROUP BY DATE(created_at)\nORDER BY biz_day DESC;".to_string(),
                    },
                ],
                sql_rules: vec![PluginSqlRule {
                    code: "TEAM_NO_TRUNCATE".to_string(),
                    level: "HIGH".to_string(),
                    pattern: "TRUNCATE TABLE".to_string(),
                    message: "团队规范插件拦截：禁止直接执行 TRUNCATE TABLE，请先备份数据或提交变更审批。".to_string(),
                }],
                governance_provider: None,
                manifest_path: String::new(),
            };
            let json = serde_json::to_string_pretty(&sample).map_err(|e| e.to_string())?;
            std::fs::write(&manifest_file, json).map_err(|e| e.to_string())?;
        }
        Ok(scan_plugins_dir(&plugins_root))
    })
    .await
    .map_err(|e| e.to_string())?
}

fn sanitize_plugin_id(raw: &str) -> String {
    let cleaned: String = raw
        .trim()
        .to_ascii_lowercase()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '-'
            }
        })
        .collect();
    let trimmed = cleaned.trim_matches('-').to_string();
    if trimmed.is_empty() {
        format!("custom-governance-{}", chrono::Local::now().timestamp())
    } else {
        trimmed
    }
}

pub async fn toggle_local_plugin_cmd(
    state: &AppState,
    plugin_id: String,
    enabled: bool,
) -> Result<Vec<LocalPluginManifest>, String> {
    let plugins_root = state.storage_dir.join("plugins");
    tokio::task::spawn_blocking(move || {
        let list = scan_plugins_dir(&plugins_root);
        let target = list
            .into_iter()
            .find(|p| p.id == plugin_id)
            .ok_or_else(|| format!("未找到插件: {plugin_id}"))?;
        let manifest_path = PathBuf::from(&target.manifest_path);
        let mut updated = target;
        updated.enabled = enabled;
        let path_copy = updated.manifest_path.clone();
        updated.manifest_path = String::new();
        let json = serde_json::to_string_pretty(&updated).map_err(|e| e.to_string())?;
        write_atomic_restricted_file(&manifest_path, json.as_bytes())
            .map_err(|e| format!("写入插件清单失败 ({path_copy}): {e}"))?;
        Ok(scan_plugins_dir(&plugins_root))
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn save_governance_plugin_cmd(
    state: &AppState,
    mut manifest: LocalPluginManifest,
) -> Result<Vec<LocalPluginManifest>, String> {
    let plugins_root = state.storage_dir.join("plugins");
    tokio::task::spawn_blocking(move || {
        let safe_id = sanitize_plugin_id(&manifest.id);
        manifest.id = safe_id.clone();
        if manifest.name.trim().is_empty() {
            return Err("插件名称不能为空".to_string());
        }
        if manifest.version.trim().is_empty() {
            manifest.version = "1.0.0".to_string();
        }
        let plugin_dir = plugins_root.join(&safe_id);
        std::fs::create_dir_all(&plugin_dir).map_err(|e| e.to_string())?;
        let manifest_file = plugin_dir.join("pacer-plugin.json");
        manifest.manifest_path = String::new();
        let json = serde_json::to_string_pretty(&manifest).map_err(|e| e.to_string())?;
        write_atomic_restricted_file(&manifest_file, json.as_bytes())?;
        Ok(scan_plugins_dir(&plugins_root))
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn delete_local_plugin_cmd(
    state: &AppState,
    plugin_id: String,
) -> Result<Vec<LocalPluginManifest>, String> {
    let plugins_root = state.storage_dir.join("plugins");
    let pid_for_fs = plugin_id.clone();
    let next_list = tokio::task::spawn_blocking(move || {
        let list = scan_plugins_dir(&plugins_root);
        let target = list
            .into_iter()
            .find(|p| p.id == pid_for_fs)
            .ok_or_else(|| format!("未找到插件: {pid_for_fs}"))?;
        let canon_root = canonicalize_existing_path(&plugins_root).map_err(map_err)?;
        let manifest_path =
            canonicalize_existing_path(Path::new(&target.manifest_path)).map_err(map_err)?;
        if !is_path_within_any_root(&manifest_path, std::slice::from_ref(&canon_root)) {
            return Err("安全限制：插件路径越界，拒绝删除".to_string());
        }
        if let Some(parent) = manifest_path.parent() {
            if parent != canon_root
                && is_path_within_any_root(parent, std::slice::from_ref(&canon_root))
            {
                std::fs::remove_dir_all(parent).map_err(|e| format!("删除插件目录失败: {e}"))?;
            } else {
                std::fs::remove_file(&manifest_path)
                    .map_err(|e| format!("删除插件清单失败: {e}"))?;
            }
        }
        Ok::<Vec<LocalPluginManifest>, String>(scan_plugins_dir(&plugins_root))
    })
    .await
    .map_err(|e| e.to_string())??;

    // Scrub any encrypted vault credentials stored for this plugin
    let keys_to_remove = [
        format!("__pacer_plugin_token_{plugin_id}__"),
        format!("__pacer_plugin_refresh_{plugin_id}__"),
        format!("__pacer_plugin_user_{plugin_id}__"),
    ];
    let mut changed = false;
    if let (Ok(mut mem), Ok(mut persisted)) =
        (state.passwords.write(), state.persisted_passwords.write())
    {
        for key in &keys_to_remove {
            if persisted.remove(key).is_some() {
                changed = true;
            }
            mem.remove(key);
        }
    }
    if changed {
        let _ = state.persist_vault();
    }

    Ok(next_list)
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlDumpResultDto {
    pub path: String,
    pub table_count: usize,
    pub row_count: usize,
    pub truncated_tables: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlDumpRequest {
    pub profile_id: String,
    pub db_name: String,
    pub table_names: Option<Vec<String>>,
    pub include_data: bool,
    pub max_rows_per_table: Option<u32>,
    pub path: String,
}

pub async fn search_objects_cmd(
    state: &AppState,
    profile_id: String,
    db_name: String,
    query: String,
) -> Result<Vec<ObjectSearchHit>, String> {
    let (_, backend) = state.resolve_backend(&profile_id, None).await?;
    backend
        .search_objects(&db_name, &query)
        .await
        .map_err(map_err)
}

enum DumpWriteMsg {
    Header {
        table_name: String,
        ddl: String,
    },
    DataBatch {
        table_name: String,
        columns: Vec<String>,
        rows: Vec<BTreeMap<String, serde_json::Value>>,
        include_banner: bool,
    },
    Comment(String),
    Footer,
}

pub async fn export_sql_dump_cmd(
    state: &AppState,
    req: SqlDumpRequest,
) -> Result<SqlDumpResultDto, String> {
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导出无水印本地 SQL 数据转储文件"
                .to_string(),
        );
    }
    let out_path = state.validate_write_path(&req.path)?;
    let (profile, backend) = state.resolve_backend(&req.profile_id, None).await?;
    if matches!(profile.db_type, DbEngineType::Redis) {
        return Err(
            "Redis 数据源不支持导出 SQL 转储文件，请使用结果集导出或 Redis 命令。".to_string(),
        );
    }

    let listed_tables = backend.list_tables(&req.db_name).await.map_err(map_err)?;
    // R7: Strictly intersect requested table names with discovered database tables.
    let target_tables: Vec<TableMeta> = match &req.table_names {
        Some(names) if !names.is_empty() => {
            let requested: HashSet<&str> = names.iter().map(String::as_str).collect();
            listed_tables
                .into_iter()
                .filter(|t| requested.contains(t.name.as_str()))
                .collect()
        }
        _ => listed_tables,
    };

    let row_cap = req.max_rows_per_table.unwrap_or(20_000).clamp(1, 200_000);
    let generated_at = Local::now().format("%Y-%m-%d %H:%M:%S").to_string();
    let header_str = build_sql_dump_header(
        &req.db_name,
        &profile.db_type,
        req.include_data,
        target_tables.len(),
        &generated_at,
    );
    let footer_str = build_sql_dump_footer(&profile.db_type);

    let approved_out = out_path.clone();
    let display_out = normalize_display_path(&out_path);
    let db_name_writer = req.db_name.clone();
    let engine_writer = profile.db_type.clone();
    let (dump_tx, mut dump_rx) = mpsc::channel::<DumpWriteMsg>(8);

    let writer_handle = tokio::task::spawn_blocking(move || -> Result<(), String> {
        use std::io::Write as _;
        if let Some(parent) = out_path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| format!("创建 SQL 转储目录失败: {e}"))?;
            }
        }
        let file =
            std::fs::File::create(&out_path).map_err(|e| format!("创建 SQL 转储文件失败: {e}"))?;
        let mut writer = std::io::BufWriter::with_capacity(64 * 1024, file);
        writer
            .write_all(header_str.as_bytes())
            .map_err(|e| format!("写入 SQL 转储头部失败: {e}"))?;

        let mut active_cols: Vec<String> = Vec::new();
        while let Some(msg) = dump_rx.blocking_recv() {
            match msg {
                DumpWriteMsg::Header { table_name, ddl } => {
                    active_cols.clear();
                    write_sql_dump_table_header(&mut writer, &table_name, &ddl)
                        .map_err(|e| format!("写入表结构失败: {e}"))?;
                }
                DumpWriteMsg::DataBatch {
                    table_name,
                    columns,
                    rows,
                    include_banner,
                } => {
                    if !columns.is_empty() {
                        active_cols = columns;
                    }
                    if !active_cols.is_empty() && !rows.is_empty() {
                        write_sql_dump_insert_batch(
                            &mut writer,
                            &db_name_writer,
                            &table_name,
                            &active_cols,
                            &rows,
                            SqlDumpFormatOptions::new(&engine_writer, true),
                            include_banner,
                        )
                        .map_err(|e| format!("写入表数据批次失败: {e}"))?;
                    }
                }
                DumpWriteMsg::Comment(line) => {
                    writer
                        .write_all(line.as_bytes())
                        .map_err(|e| format!("写入转储注释失败: {e}"))?;
                }
                DumpWriteMsg::Footer => {
                    writer
                        .write_all(footer_str.as_bytes())
                        .map_err(|e| format!("写入 SQL 转储尾部失败: {e}"))?;
                }
            }
        }
        writer
            .flush()
            .map_err(|e| format!("刷新 SQL 转储文件失败: {e}"))?;
        Ok(())
    });

    let mut total_rows: usize = 0;
    let mut truncated_tables = Vec::new();

    for tbl in &target_tables {
        let ddl = match backend.get_table_ddl(&req.db_name, &tbl.name).await {
            Ok(d) => d,
            Err(e) => format!(
                "-- Failed to fetch DDL for {}: {}",
                sanitize_sql_comment_value(&tbl.name),
                sanitize_sql_comment_value(&e.to_string())
            ),
        };
        if dump_tx
            .send(DumpWriteMsg::Header {
                table_name: tbl.name.clone(),
                ddl,
            })
            .await
            .is_err()
        {
            break;
        }

        let is_view = tbl
            .table_type
            .as_deref()
            .is_some_and(|tt| tt.to_ascii_uppercase().contains("VIEW"));

        if req.include_data && !is_view {
            let select_sql =
                build_limited_select_sql(&req.db_name, &tbl.name, &profile.db_type, row_cap);
            let (tx, mut rx) = mpsc::channel::<QueryChunk>(4);
            let table_name_fwd = tbl.name.clone();
            let dump_tx_fwd = dump_tx.clone();
            let forwarder = tokio::spawn(async move {
                let mut wrote_banner = false;
                let mut table_rows = 0usize;
                while let Some(chunk) = rx.recv().await {
                    let chunk_len = chunk.rows.len();
                    if chunk.columns.is_empty() && chunk_len == 0 {
                        continue;
                    }
                    let include_banner = if chunk_len > 0 && !wrote_banner {
                        wrote_banner = true;
                        true
                    } else {
                        false
                    };
                    table_rows += chunk_len;
                    if dump_tx_fwd
                        .send(DumpWriteMsg::DataBatch {
                            table_name: table_name_fwd.clone(),
                            columns: chunk.columns,
                            rows: chunk.rows,
                            include_banner,
                        })
                        .await
                        .is_err()
                    {
                        break;
                    }
                }
                table_rows
            });

            let exec_res = backend
                .execute_query(
                    QueryReq {
                        database: Some(req.db_name.clone()),
                        sql: select_sql,
                        limit: Some(row_cap),
                        query_id: None,
                        timeout_sec: None,
                    },
                    tx,
                )
                .await;

            let table_rows = forwarder.await.unwrap_or(0);
            if exec_res.is_ok() {
                if table_rows >= row_cap as usize {
                    truncated_tables.push(tbl.name.clone());
                }
                total_rows += table_rows;
            } else if let Err(err) = exec_res {
                let _ = dump_tx
                    .send(DumpWriteMsg::Comment(format!(
                        "-- Warning: Failed to export rows for {}: {}\n",
                        sanitize_sql_comment_value(&tbl.name),
                        sanitize_sql_comment_value(&err.to_string())
                    )))
                    .await;
            }
        }
    }

    let _ = dump_tx.send(DumpWriteMsg::Footer).await;
    drop(dump_tx);

    writer_handle
        .await
        .map_err(|e| format!("等待 SQL 转储写入线程失败: {e}"))??;

    state.approve_read_path(approved_out, false);

    Ok(SqlDumpResultDto {
        path: display_out,
        table_count: target_tables.len(),
        row_count: total_rows,
        truncated_tables,
    })
}

pub async fn toggle_history_pin_cmd(state: &AppState, history_id: String) -> Result<bool, String> {
    let mut new_pinned = false;
    let snapshot = {
        let mut guard = state.history.write().map_err(|e| e.to_string())?;
        if let Some(entry) = guard.iter_mut().find(|h| h.id == history_id) {
            entry.pinned = !entry.pinned;
            new_pinned = entry.pinned;
        }
        guard.clone()
    };
    state.history_dirty.store(false, Ordering::Release);
    let storage_dir = state.storage_dir.clone();
    let _ = tokio::task::spawn_blocking(move || {
        let _ = write_history_snapshot_atomic(&storage_dir, &snapshot);
    })
    .await;
    Ok(new_pinned)
}

pub async fn delete_history_entry_cmd(
    state: &AppState,
    history_id: String,
) -> Result<bool, String> {
    let (removed, snapshot) = {
        let mut guard = state.history.write().map_err(|e| e.to_string())?;
        let before = guard.len();
        guard.retain(|h| h.id != history_id);
        (guard.len() != before, guard.clone())
    };
    if removed {
        state.history_dirty.store(false, Ordering::Release);
        let storage_dir = state.storage_dir.clone();
        let _ = tokio::task::spawn_blocking(move || {
            let _ = write_history_snapshot_atomic(&storage_dir, &snapshot);
        })
        .await;
    }
    Ok(removed)
}

pub async fn read_xlsx_sheet_cmd(
    state: &AppState,
    path: String,
    sheet_name: Option<String>,
    max_rows: Option<usize>,
) -> Result<XlsxSheetPreview, String> {
    let canon = state.validate_read_path(&path)?;
    let clamped_rows = max_rows.unwrap_or(1000).clamp(1, MAX_XLSX_PREVIEW_ROWS);
    tokio::task::spawn_blocking(move || {
        read_xlsx_sheet_preview(&canon, sheet_name.as_deref(), clamped_rows).map_err(map_err)
    })
    .await
    .map_err(|e| e.to_string())?
}

#[allow(clippy::too_many_arguments)]
pub async fn run_sql_file_cmd(
    state: &AppState,
    profile_id: String,
    db_name: Option<String>,
    path: String,
    continue_on_error: bool,
    query_id: Option<String>,
    on_progress: EventSink<SqlScriptProgress>,
) -> Result<SqlScriptRunResult, String> {
    let started = Instant::now();
    let file_path = state.validate_read_path(&path)?;
    let (profile, backend) = state.resolve_backend(&profile_id, None).await?;
    let total_bytes = std::fs::metadata(&file_path)
        .map_err(|e| format!("读取 SQL 文件信息失败: {e}"))?
        .len();

    let (stmt_tx, mut stmt_rx) = mpsc::channel::<Result<(String, u64), String>>(8);
    let reader_handle = tokio::task::spawn_blocking(move || {
        let file = match std::fs::File::open(&file_path) {
            Ok(f) => f,
            Err(e) => {
                let _ = stmt_tx.blocking_send(Err(format!("打开 SQL 文件失败: {e}")));
                return;
            }
        };
        let buf = std::io::BufReader::with_capacity(64 * 1024, file);
        let mut reader = SqlScriptStreamReader::new(buf);
        loop {
            match reader.next_statement() {
                Ok(Some(stmt)) => {
                    if stmt_tx
                        .blocking_send(Ok((stmt, reader.bytes_read())))
                        .is_err()
                    {
                        break;
                    }
                }
                Ok(None) => break,
                Err(e) => {
                    let _ = stmt_tx.blocking_send(Err(format!("流式读取 SQL 失败: {e}")));
                    break;
                }
            }
        }
    });

    let effective_qid = query_id.clone();
    let mut cancel_rx_opt = if let Some(ref qid) = effective_qid {
        let (ctx, crx) = oneshot::channel::<()>();
        state.running_queries.write().await.insert(
            qid.clone(),
            RunningQueryHandle {
                cancel_tx: ctx,
                backend: Arc::clone(&backend),
            },
        );
        Some(crx)
    } else {
        None
    };

    // R15: Acquire one persistent script session when supported (MySQL/Postgres/SQLite) to
    // eliminate per-statement pool acquire, USE/search_path, and CONNECTION_ID/pg_backend_pid round-trips.
    let mut script_session = match backend
        .open_script_session(db_name.as_deref(), effective_qid.as_deref())
        .await
    {
        Ok(sess) => sess,
        Err(err) => {
            if let Some(ref qid) = effective_qid {
                state.running_queries.write().await.remove(qid);
            }
            drop(stmt_rx);
            let _ = reader_handle.await;
            return Err(map_err(err));
        }
    };

    // Fallback path reuses ONE shared chunk-drain task across the entire script instead of spawning per statement.
    let (fallback_tx, fallback_drain) = if script_session.is_none() {
        let (tx, mut rx) = mpsc::channel::<QueryChunk>(8);
        let drain = tokio::spawn(async move { while rx.recv().await.is_some() {} });
        (Some(tx), Some(drain))
    } else {
        (None, None)
    };

    let mut total_statements = 0usize;
    let mut succeeded_statements = 0usize;
    let mut failed_statements = 0usize;
    let mut last_bytes_read = 0u64;
    let mut last_error: Option<String> = None;
    let mut errors: Vec<String> = Vec::new();
    let mut cancelled = false;

    while let Some(item) = stmt_rx.recv().await {
        if cancel_rx_opt
            .as_mut()
            .is_some_and(|rx| matches!(rx.try_recv(), Ok(())))
        {
            cancelled = true;
            break;
        }
        let (stmt, bytes_read) = item?;
        last_bytes_read = bytes_read;
        total_statements += 1;

        let ext_res = state
            .extensions
            .check_before_execute(&profile, db_name.as_deref(), &stmt)
            .await;
        match ext_res {
            Ok(PreExecuteDecision::Allow) => {}
            Ok(PreExecuteDecision::RequireApproval { reason }) => {
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                if let Some(ref qid) = effective_qid {
                    state.running_queries.write().await.remove(qid);
                }
                return Err(format!("EXTENSION_APPROVAL_REQUIRED: {reason}"));
            }
            Ok(PreExecuteDecision::Block { reason }) => {
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                if let Some(ref qid) = effective_qid {
                    state.running_queries.write().await.remove(qid);
                }
                return Err(format!("EXTENSION_BLOCKED: {reason}"));
            }
            Err(err) => {
                drop(script_session);
                drop(fallback_tx);
                if let Some(drain) = fallback_drain {
                    let _ = drain.await;
                }
                if let Some(ref qid) = effective_qid {
                    state.running_queries.write().await.remove(qid);
                }
                return Err(map_err(err));
            }
        }

        let res: Result<(), CoreError> = if let Some(ref mut sess) = script_session {
            match cancel_rx_opt.as_mut() {
                Some(crx) => tokio::select! {
                    r = sess.execute_statement(&stmt) => r,
                    _ = crx => {
                        cancelled = true;
                        Err(CoreError::ExecutionFailed("QUERY_CANCELLED".to_string()))
                    }
                },
                None => sess.execute_statement(&stmt).await,
            }
        } else {
            let tx_clone = fallback_tx.as_ref().expect("fallback tx present").clone();
            let req = QueryReq {
                database: db_name.clone(),
                sql: stmt.clone(),
                limit: None,
                query_id: effective_qid.clone(),
                timeout_sec: None,
            };
            match cancel_rx_opt.as_mut() {
                Some(crx) => tokio::select! {
                    r = backend.execute_query(req, tx_clone) => r.map(|_| ()),
                    _ = crx => {
                        cancelled = true;
                        Err(CoreError::ExecutionFailed("QUERY_CANCELLED".to_string()))
                    }
                },
                None => backend.execute_query(req, tx_clone).await.map(|_| ()),
            }
        };

        if cancelled {
            break;
        }

        match res {
            Ok(()) => succeeded_statements += 1,
            Err(err) => {
                failed_statements += 1;
                let msg = format!("#{total_statements}: {err}");
                last_error = Some(msg.clone());
                if errors.len() < 30 {
                    errors.push(msg);
                }
                if !continue_on_error {
                    let preview: String = stmt.chars().take(120).collect();
                    let _ = on_progress.send(SqlScriptProgress {
                        executed_statements: total_statements,
                        failed_statements,
                        bytes_read: last_bytes_read,
                        total_bytes,
                        current_statement_preview: preview,
                        last_error: last_error.clone(),
                        done: true,
                    });
                    drop(script_session);
                    drop(fallback_tx);
                    if let Some(drain) = fallback_drain {
                        let _ = drain.await;
                    }
                    if let Some(ref qid) = effective_qid {
                        state.running_queries.write().await.remove(qid);
                    }
                    drop(stmt_rx);
                    let _ = reader_handle.await;
                    return Ok(SqlScriptRunResult {
                        total_statements,
                        succeeded_statements,
                        failed_statements,
                        duration_ms: started.elapsed().as_millis() as u64,
                        cancelled: false,
                        errors,
                    });
                }
            }
        }

        if total_statements <= 5 || total_statements.is_multiple_of(5) {
            let preview: String = stmt.chars().take(120).collect();
            let _ = on_progress.send(SqlScriptProgress {
                executed_statements: total_statements,
                failed_statements,
                bytes_read: last_bytes_read,
                total_bytes,
                current_statement_preview: preview,
                last_error: last_error.clone(),
                done: false,
            });
        }
    }

    drop(script_session);
    drop(fallback_tx);
    if let Some(drain) = fallback_drain {
        let _ = drain.await;
    }
    if let Some(ref qid) = effective_qid {
        state.running_queries.write().await.remove(qid);
    }
    drop(stmt_rx);
    let _ = reader_handle.await;

    let _ = on_progress.send(SqlScriptProgress {
        executed_statements: total_statements,
        failed_statements,
        bytes_read: if cancelled {
            last_bytes_read
        } else {
            total_bytes
        },
        total_bytes,
        current_statement_preview: String::new(),
        last_error,
        done: true,
    });

    Ok(SqlScriptRunResult {
        total_statements,
        succeeded_statements,
        failed_statements,
        duration_ms: started.elapsed().as_millis() as u64,
        cancelled,
        errors,
    })
}

enum QueryExportWriteMsg {
    Chunk {
        columns: Vec<String>,
        rows: Vec<BTreeMap<String, serde_json::Value>>,
    },
    Finish,
}

#[allow(clippy::too_many_arguments)]
pub async fn export_query_to_file_cmd(
    state: &AppState,
    profile_id: String,
    db_name: Option<String>,
    sql: String,
    format: String,
    path: String,
    sheet_name: Option<String>,
    query_id: Option<String>,
    on_progress: EventSink<QueryExportProgress>,
) -> Result<QueryExportResult, String> {
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止桌面端导出无水印本地结果文件，请通过企业治理平台发起加密带水印导出"
                .to_string(),
        );
    }
    let started = Instant::now();
    let (profile, backend) = state.resolve_backend(&profile_id, None).await?;
    let analysis = analyze_sql(&sql, &profile.db_type);
    if !matches!(analysis.overall_kind, SqlAccessKind::ReadOnly) {
        return Err(
            "安全限制：流式结果导出仅允许只读查询语句（已拦截 DML/DDL 或潜在写操作）".to_string(),
        );
    }
    match state
        .extensions
        .check_before_execute(&profile, db_name.as_deref(), &sql)
        .await
        .map_err(map_err)?
    {
        PreExecuteDecision::Allow => {}
        PreExecuteDecision::RequireApproval { reason } => {
            return Err(format!("EXTENSION_APPROVAL_REQUIRED: {reason}"));
        }
        PreExecuteDecision::Block { reason } => {
            return Err(format!("EXTENSION_BLOCKED: {reason}"));
        }
    }

    let fmt = format.trim().to_ascii_lowercase();
    if !matches!(fmt.as_str(), "csv" | "xlsx" | "json") {
        return Err(format!("不支持的导出格式: {format}"));
    }

    let out_path = state.validate_write_path(&path)?;
    let cleanup_path = out_path.clone();
    let display_out = normalize_display_path(&out_path);
    let sheet_title = sheet_name.unwrap_or_else(|| "QueryResult".to_string());
    let fmt_writer = fmt.clone();
    let (write_tx, mut write_rx) = mpsc::channel::<QueryExportWriteMsg>(8);

    let writer_handle = tokio::task::spawn_blocking(move || -> Result<(usize, u64), String> {
        use std::io::Write as _;
        if let Some(parent) = out_path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent).map_err(|e| format!("创建导出目录失败: {e}"))?;
            }
        }
        let mut total_rows = 0usize;
        let mut active_cols: Vec<String> = Vec::new();

        match fmt_writer.as_str() {
            "xlsx" => {
                let mut writer =
                    StreamingXlsxWriter::create(&out_path, &sheet_title).map_err(map_err)?;
                while let Some(msg) = write_rx.blocking_recv() {
                    match msg {
                        QueryExportWriteMsg::Chunk { columns, rows } => {
                            if !columns.is_empty() {
                                active_cols = columns;
                            }
                            if !active_cols.is_empty() || !rows.is_empty() {
                                let _ = writer.write_chunk(&active_cols, &rows).map_err(map_err)?;
                            }
                        }
                        QueryExportWriteMsg::Finish => break,
                    }
                }
                let count = writer.finish().map_err(map_err)?;
                let sz = std::fs::metadata(&out_path).map(|m| m.len()).unwrap_or(0);
                Ok((count, sz))
            }
            "csv" => {
                let file = std::fs::File::create(&out_path)
                    .map_err(|e| format!("创建 CSV 文件失败: {e}"))?;
                let mut bw = std::io::BufWriter::with_capacity(64 * 1024, file);
                bw.write_all(b"\xEF\xBB\xBF").map_err(|e| e.to_string())?;
                let mut wrote_header = false;
                while let Some(msg) = write_rx.blocking_recv() {
                    match msg {
                        QueryExportWriteMsg::Chunk { columns, rows } => {
                            if !columns.is_empty() {
                                active_cols = columns;
                            }
                            if !wrote_header && !active_cols.is_empty() {
                                let hdr_refs: Vec<&str> =
                                    active_cols.iter().map(String::as_str).collect();
                                write_csv_row(&mut bw, &hdr_refs).map_err(|e| e.to_string())?;
                                wrote_header = true;
                            }
                            let mut cell_bufs: Vec<String> = Vec::with_capacity(active_cols.len());
                            for row in rows {
                                cell_bufs.clear();
                                for col in &active_cols {
                                    let s = match row.get(col) {
                                        None | Some(serde_json::Value::Null) => String::new(),
                                        Some(serde_json::Value::String(s)) => s.clone(),
                                        Some(v) => v.to_string(),
                                    };
                                    cell_bufs.push(s);
                                }
                                let refs: Vec<&str> =
                                    cell_bufs.iter().map(String::as_str).collect();
                                write_csv_row(&mut bw, &refs).map_err(|e| e.to_string())?;
                                total_rows += 1;
                            }
                        }
                        QueryExportWriteMsg::Finish => break,
                    }
                }
                bw.flush().map_err(|e| e.to_string())?;
                let sz = std::fs::metadata(&out_path).map(|m| m.len()).unwrap_or(0);
                Ok((total_rows, sz))
            }
            _ => {
                let file = std::fs::File::create(&out_path)
                    .map_err(|e| format!("创建 JSON 文件失败: {e}"))?;
                let mut bw = std::io::BufWriter::with_capacity(64 * 1024, file);
                bw.write_all(b"[\n").map_err(|e| e.to_string())?;
                let mut first_row = true;
                while let Some(msg) = write_rx.blocking_recv() {
                    match msg {
                        QueryExportWriteMsg::Chunk { rows, .. } => {
                            for row in rows {
                                if !first_row {
                                    bw.write_all(b",\n").map_err(|e| e.to_string())?;
                                }
                                first_row = false;
                                let line =
                                    serde_json::to_string(&row).map_err(|e| e.to_string())?;
                                bw.write_all(b"  ").map_err(|e| e.to_string())?;
                                bw.write_all(line.as_bytes()).map_err(|e| e.to_string())?;
                                total_rows += 1;
                            }
                        }
                        QueryExportWriteMsg::Finish => break,
                    }
                }
                bw.write_all(b"\n]\n").map_err(|e| e.to_string())?;
                bw.flush().map_err(|e| e.to_string())?;
                let sz = std::fs::metadata(&out_path).map(|m| m.len()).unwrap_or(0);
                Ok((total_rows, sz))
            }
        }
    });

    let effective_qid = query_id.clone();
    let cancel_rx_opt = if let Some(ref qid) = effective_qid {
        let (ctx, crx) = oneshot::channel::<()>();
        state.running_queries.write().await.insert(
            qid.clone(),
            RunningQueryHandle {
                cancel_tx: ctx,
                backend: Arc::clone(&backend),
            },
        );
        Some(crx)
    } else {
        None
    };

    let (tx, mut rx) = mpsc::channel::<QueryChunk>(8);
    let write_tx_fwd = write_tx.clone();
    let progress_ch = on_progress.clone();
    let forwarder = tokio::spawn(async move {
        let mut streamed_rows = 0usize;
        let mut last_emit_rows = 0usize;
        let mut last_emit_at = Instant::now();
        while let Some(chunk) = rx.recv().await {
            let chunk_rows = chunk.rows.len();
            if chunk.columns.is_empty() && chunk_rows == 0 {
                continue;
            }
            streamed_rows += chunk_rows;
            if write_tx_fwd
                .send(QueryExportWriteMsg::Chunk {
                    columns: chunk.columns,
                    rows: chunk.rows,
                })
                .await
                .is_err()
            {
                break;
            }
            if streamed_rows.saturating_sub(last_emit_rows) >= 500
                || last_emit_at.elapsed() >= Duration::from_millis(200)
            {
                last_emit_rows = streamed_rows;
                last_emit_at = Instant::now();
                let _ = progress_ch.send(QueryExportProgress {
                    exported_rows: streamed_rows,
                    bytes_written: 0,
                    done: false,
                });
            }
        }
    });

    let req = QueryReq {
        database: db_name.clone(),
        sql: sql.clone(),
        limit: None,
        query_id: effective_qid.clone(),
        timeout_sec: None,
    };
    let exec_res = match cancel_rx_opt {
        Some(cancel_rx) => tokio::select! {
            r = backend.execute_query(req, tx) => r,
            _ = cancel_rx => {
                if let Some(ref qid) = effective_qid {
                    let _ = backend.cancel_running_query(qid).await;
                }
                Err(CoreError::ExecutionFailed("QUERY_CANCELLED: 用户已取消流式导出".to_string()))
            }
        },
        None => backend.execute_query(req, tx).await,
    };

    if let Some(ref qid) = effective_qid {
        state.running_queries.write().await.remove(qid);
    }
    let _ = forwarder.await;
    let _ = write_tx.send(QueryExportWriteMsg::Finish).await;
    drop(write_tx);

    let (exported_rows, bytes_written) = writer_handle
        .await
        .map_err(|e| format!("等待流式导出线程失败: {e}"))??;
    if let Err(err) = exec_res {
        let _ = std::fs::remove_file(&cleanup_path);
        return Err(map_err(err));
    }

    let _ = profile;
    let _ = on_progress.send(QueryExportProgress {
        exported_rows,
        bytes_written,
        done: true,
    });

    Ok(QueryExportResult {
        path: display_out,
        format: fmt,
        exported_rows,
        duration_ms: started.elapsed().as_millis() as u64,
    })
}

pub async fn check_app_update_cmd(
    state: &AppState,
    server_url: Option<String>,
    locale: Option<String>,
    trigger: Option<String>,
) -> Result<crate::updater::UpdateCheckResultDto, String> {
    Ok(crate::updater::check_app_update(&state.storage_dir, server_url, locale, trigger).await)
}

pub async fn open_external_url_cmd(url: String) -> Result<(), String> {
    let resolved = crate::updater::resolve_client_update_download_url(&url).await;
    tokio::task::spawn_blocking(move || crate::updater::open_external_url(&resolved))
        .await
        .map_err(|e| e.to_string())?
}

// ============================================================================
// Local External Drivers Directory (JDBC / ODBC Direct Bridge) Commands
// ============================================================================

pub async fn local_drivers_overview_cmd(
    state: &AppState,
) -> Result<LocalDriverOverviewDto, String> {
    let reg = Arc::clone(&state.local_drivers);
    tokio::task::spawn_blocking(move || reg.overview())
        .await
        .map_err(|e| e.to_string())
}

pub async fn local_drivers_rescan_cmd(state: &AppState) -> Result<LocalDriverOverviewDto, String> {
    let reg = Arc::clone(&state.local_drivers);
    tokio::task::spawn_blocking(move || reg.rescan())
        .await
        .map_err(|e| e.to_string())
}

pub async fn local_drivers_set_config_cmd(
    state: &AppState,
    drivers_dir: Option<String>,
    custom_java_home: Option<String>,
) -> Result<LocalDriverOverviewDto, String> {
    let validated_dir = match drivers_dir {
        None => None,
        Some(raw) if raw.trim().is_empty() => Some(String::new()),
        Some(raw) => {
            let canon = state.validate_dir_path(&raw, false)?;
            if state.is_protected_storage_target(&canon) {
                return Err("安全限制：本地驱动目录不能指向内部凭据或状态路径".to_string());
            }
            if let Ok(plugins_dir) = canonicalize_existing_path(&state.storage_dir.join("plugins")) {
                if is_path_within_any_root(&canon, &[plugins_dir]) {
                    return Err("安全限制：本地驱动目录不能指向本地插件目录".to_string());
                }
            }
            Some(normalize_display_path(&canon))
        }
    };

    let validated_java = match custom_java_home {
        None => None,
        Some(raw) if raw.trim().is_empty() => Some(String::new()),
        Some(raw) => {
            reject_traversal_components(Path::new(&raw)).map_err(map_err)?;
            let canon = canonicalize_existing_path(Path::new(&raw)).map_err(map_err)?;
            if !canon.is_dir() {
                return Err(format!("指定的 Java 目录不存在: {raw}"));
            }
            if state.is_protected_storage_target(&canon) {
                return Err("安全限制：Java 目录不能指向内部存储路径".to_string());
            }
            Some(normalize_display_path(&canon))
        }
    };

    let reg = Arc::clone(&state.local_drivers);
    let overview = tokio::task::spawn_blocking(move || reg.set_config(validated_dir, validated_java))
        .await
        .map_err(|e| e.to_string())?
        .map_err(map_err)?;

    state.evict_local_direct_backends(None).await;
    Ok(overview)
}

pub async fn local_drivers_import_jar_cmd(
    state: &AppState,
    source_path: String,
    db_type: Option<String>,
    driver_class_name: Option<String>,
) -> Result<LocalDriverOverviewDto, String> {
    let canon = state.validate_read_path(&source_path)?;
    let reg = Arc::clone(&state.local_drivers);
    let (overview, affected) = tokio::task::spawn_blocking(move || {
        reg.import_jar(&canon, db_type.as_deref(), driver_class_name.as_deref())
    })
    .await
    .map_err(|e| e.to_string())?
    .map_err(map_err)?;

    if affected.is_empty() {
        state.evict_local_direct_backends(None).await;
    } else {
        for dt in &affected {
            state.evict_local_direct_backends(Some(dt)).await;
        }
    }
    Ok(overview)
}

pub async fn local_drivers_delete_jar_cmd(
    state: &AppState,
    file_name: String,
) -> Result<LocalDriverOverviewDto, String> {
    let reg = Arc::clone(&state.local_drivers);
    let (overview, affected) = tokio::task::spawn_blocking(move || reg.delete_jar(&file_name))
        .await
        .map_err(|e| e.to_string())?
        .map_err(map_err)?;

    if affected.is_empty() {
        state.evict_local_direct_backends(None).await;
    } else {
        for dt in &affected {
            state.evict_local_direct_backends(Some(dt)).await;
        }
    }
    Ok(overview)
}

pub async fn local_drivers_bind_engine_cmd(
    state: &AppState,
    db_type: String,
    mode: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
    odbc_driver_name: Option<String>,
    odbc_connection_string: Option<String>,
) -> Result<LocalDriverOverviewDto, String> {
    let reg = Arc::clone(&state.local_drivers);
    let db_type_for_evict = db_type.clone();
    let overview = tokio::task::spawn_blocking(move || {
        reg.bind_engine(
            &db_type,
            &mode,
            jar_file_name.as_deref(),
            driver_class_name.as_deref(),
            odbc_driver_name.as_deref(),
            odbc_connection_string.as_deref(),
        )
    })
    .await
    .map_err(|e| e.to_string())?
    .map_err(map_err)?;

    state
        .evict_local_direct_backends(Some(&db_type_for_evict))
        .await;
    Ok(overview)
}

#[allow(clippy::too_many_arguments)]
pub async fn local_drivers_test_cmd(
    state: &AppState,
    db_type: String,
    mode: String,
    jar_file_name: Option<String>,
    driver_class_name: Option<String>,
    odbc_driver_name: Option<String>,
    odbc_connection_string: Option<String>,
    jdbc_url: Option<String>,
    username: Option<String>,
    password: Option<String>,
) -> Result<LocalDriverTestResultDto, String> {
    let norm_mode = mode.trim().to_ascii_lowercase();
    match norm_mode.as_str() {
        "jdbc" => Ok(test_local_jdbc_driver(
            &state.local_drivers,
            &db_type,
            jar_file_name.as_deref(),
            driver_class_name.as_deref(),
            jdbc_url.as_deref(),
            username.as_deref(),
            password.as_deref(),
        )
        .await),
        "odbc" => Ok(test_local_odbc_driver(
            &state.local_drivers,
            &db_type,
            odbc_driver_name.as_deref(),
            odbc_connection_string.as_deref(),
            jdbc_url.as_deref(),
            username.as_deref(),
            password.as_deref(),
        )
        .await),
        "builtin" => {
            let engine = DbEngineType::from_str_loose(&db_type);
            let ok = engine.has_native_direct_driver();
            Ok(LocalDriverTestResultDto {
                success: ok,
                mode: "builtin".to_string(),
                db_type: engine.as_pacer_db_type().to_string(),
                driver_info: if ok {
                    Some("内置直连驱动".to_string())
                } else {
                    None
                },
                server_version: None,
                latency_ms: 0,
                message: if ok {
                    "当前引擎已内置客户端直连驱动，可直接创建连接使用".to_string()
                } else {
                    "当前引擎暂未内置客户端直连驱动，请切换为本地 JDBC / ODBC 或使用 Pacer 服务端纳管代理"
                        .to_string()
                },
            })
        }
        other => Err(format!(
            "不支持的驱动测试模式: {other}（仅支持 builtin / jdbc / odbc）"
        )),
    }
}

pub async fn local_drivers_open_dir_cmd(state: &AppState) -> Result<String, String> {
    let dir = state.local_drivers.drivers_dir();
    std::fs::create_dir_all(&dir).map_err(|e| format!("无法创建本地驱动目录: {e}"))?;
    let display = normalize_display_path(&dir);

    let dir_clone = dir.clone();
    tokio::task::spawn_blocking(move || -> Result<(), String> {
        #[cfg(target_os = "windows")]
        {
            let win_path = normalize_windows_shell_path(&dir_clone);
            std::process::Command::new("explorer")
                .arg(&win_path)
                .spawn()
                .map_err(|e| format!("无法打开资源管理器: {e}"))?;
        }

        #[cfg(target_os = "macos")]
        {
            std::process::Command::new("open")
                .arg(&dir_clone)
                .spawn()
                .map_err(|e| format!("无法打开 Finder: {e}"))?;
        }

        #[cfg(target_env = "ohos")]
        {
            let _ = dir_clone;
            return Err(format!(
                "当前沙箱平台暂不支持直接打开系统文件管理器，驱动目录位于：{}",
                dir.display()
            ));
        }

        #[cfg(all(unix, not(target_os = "macos"), not(target_env = "ohos")))]
        {
            std::process::Command::new("xdg-open")
                .arg(&dir_clone)
                .spawn()
                .map_err(|e| format!("无法打开文件管理器: {e}"))?;
        }

        Ok(())
    })
    .await
    .map_err(|e| e.to_string())??;

    Ok(display)
}

pub use crate::mcp_policy::{
    McpAllowedOperationsDto, McpAuditEntryDto, McpHighRiskRulesDto, McpPolicyConfigDto,
    McpPolicyEvalResultDto, McpRuleViolationDto, McpServerConfigDto,
};
pub use crate::mcp_server::{
    mcp_apply_preset_cmd, mcp_clear_audit_logs_cmd, mcp_evaluate_sql_cmd, mcp_get_status_cmd,
    mcp_list_audit_logs_cmd, mcp_regenerate_token_cmd, mcp_save_config_cmd, mcp_start_server_cmd,
    mcp_stop_server_cmd, McpClientSnippetsDto, McpStatusDto,
};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_appstate_path_guards_block_traversal_and_vault_files() {
        let dir = std::env::temp_dir().join(format!("pacergrip_cmd_path_{}", Uuid::new_v4()));
        let outside = std::env::temp_dir().join(format!("pacergrip_cmd_out_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
        std::fs::create_dir_all(&outside).unwrap();

        let state = AppState::new(dir.clone(), false);
        std::fs::write(dir.join("vault_v3.key"), b"fake").unwrap();
        std::fs::write(dir.join("credentials.dat"), b"fake").unwrap();
        let outside_file = outside.join("secret.txt");
        std::fs::write(&outside_file, b"outside").unwrap();

        // Reading or overwriting vault files inside storage_dir must be denied.
        assert!(state
            .validate_read_path(&dir.join("vault_v3.key").to_string_lossy())
            .is_err());
        assert!(state
            .validate_write_path(&dir.join("credentials.dat").to_string_lossy())
            .is_err());

        // Reading/writing outside approved workspace or dialog selection must be denied.
        assert!(state
            .validate_read_path(&outside_file.to_string_lossy())
            .is_err());
        assert!(state
            .validate_write_path(&outside.join("new.sql").to_string_lossy())
            .is_err());

        // Traversal inside consoles must be denied, while valid consoles file works.
        assert!(state
            .validate_write_path(&dir.join("consoles/../vault_v3.key").to_string_lossy())
            .is_err());
        assert!(state
            .validate_write_path(&dir.join("consoles/q1.sql").to_string_lossy())
            .is_ok());

        // Explicit dialog approval allows only that approved path.
        let canon_out = canonicalize_existing_path(&outside_file).unwrap();
        state.approve_read_path(canon_out, false);
        assert!(state
            .validate_read_path(&outside_file.to_string_lossy())
            .is_ok());
        assert!(state
            .validate_write_path(&outside_file.to_string_lossy())
            .is_err());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
    }

    #[test]
    fn test_r2_resolve_direct_from_draft_strips_embedded_passwords() {
        let mut props = BTreeMap::new();
        props.insert("password".to_string(), "prop_secret".to_string());
        props.insert("sslMode".to_string(), "VERIFY_IDENTITY".to_string());

        let draft = ConnectionDraft {
            id: None,
            project_id: None,
            name: "Prod MySQL".to_string(),
            db_type: DbEngineType::MySql,
            host: Some("db.internal".to_string()),
            port: Some(3306),
            database: Some("app".to_string()),
            jdbc_url: Some(
                "jdbc:mysql://admin:url_secret@db.internal:3306/app?password=q_secret&useSSL=true"
                    .to_string(),
            ),
            username: Some("admin".to_string()),
            env: Some(EnvLevel::Prod),
            color: None,
            read_only: Some(true),
            comment: None,
            connection_type: None,
            auth_type: None,
            password_save_mode: None,
            socket_path: None,
            driver_properties: Some(props),
            ssl_mode: None,
            ssl: None,
            ssh: None,
            schema_pattern: None,
            object_filter: None,
            options: None,
            prefer_server_proxy: None,
            pacer_instance_id: None,
            driver_override_mode: None,
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
        };

        let (_, direct, extracted_pwd) = resolve_direct_from_draft(&draft);
        assert_eq!(extracted_pwd.as_deref(), Some("url_secret"));
        assert!(!direct.jdbc_url.contains("url_secret"));
        assert!(!direct.jdbc_url.contains("q_secret"));
        assert!(!direct.driver_properties.contains_key("password"));
        assert_eq!(
            direct.driver_properties.get("sslMode").map(String::as_str),
            Some("VERIFY_IDENTITY")
        );
    }

    #[test]
    fn test_r3_draft_vault_secret_reuse_blocked_when_endpoint_changes() {
        let dir = std::env::temp_dir().join(format!("pacergrip_r3_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let state = AppState::new(dir.clone(), false);

        let saved_direct = DirectConfig {
            db_type: DbEngineType::MySql,
            host: Some("prod-db.internal".to_string()),
            port: Some(3306),
            database: Some("orders".to_string()),
            jdbc_url: "jdbc:mysql://prod-db.internal:3306/orders".to_string(),
            driver_ref: None,
            driver_class: None,
            username: Some("readonly_svc".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: Some(SshTunnelConfig {
                id: None,
                config_name: None,
                host: "bastion.internal".to_string(),
                port: 22,
                username: "ops".to_string(),
                auth_type: "password".to_string(),
                key_file: None,
                local_port: None,
                enabled: true,
                password: None,
                passphrase: None,
                ssh_jump_hosts: Vec::new(),
                use_ssh_agent: false,
                proxy_url: None,
                keepalive_secs: None,
            }),
            ssl: Some(SslConfig {
                enabled: true,
                mode: Some("verify_identity".to_string()),
                ..Default::default()
            }),
            read_only: true,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            has_saved_password: true,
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
        let profile = ConnectionProfile {
            id: "prod-1".to_string(),
            name: "Prod".to_string(),
            project_id: None,
            source_uuid: None,
            db_type: DbEngineType::MySql,
            env: EnvLevel::Prod,
            color: None,
            comment: None,
            tags: Vec::new(),
            resource_groups: Vec::new(),
            capabilities: CapabilityFlags::direct_full(true),
            mode: ConnectionMode::Direct(saved_direct.clone()),
            fingerprint: ConnectionFingerprint {
                db_type: DbEngineType::MySql,
                host: Some("prod-db.internal".to_string()),
                port: Some(3306),
                database: Some("orders".to_string()),
            },
        };
        state.connections.write().unwrap().push(profile);
        state
            .passwords
            .write()
            .unwrap()
            .insert("prod-1".to_string(), "super_secret_db_pwd".to_string());
        state.passwords.write().unwrap().insert(
            "ssh_pwd:prod-1".to_string(),
            "super_secret_ssh_pwd".to_string(),
        );

        // Same endpoint -> allowed to reuse Vault DB & SSH password.
        let mut same = saved_direct.clone();
        assert_eq!(
            resolve_draft_password(&state, Some("prod-1"), &same, None)
                .unwrap()
                .as_deref(),
            Some("super_secret_db_pwd")
        );
        resolve_draft_ssh_secrets(&state, Some("prod-1"), &mut same).unwrap();
        assert_eq!(
            same.ssh.as_ref().and_then(|s| s.password.as_deref()),
            Some("super_secret_ssh_pwd")
        );

        // Attacker changes DB host -> Vault DB password reuse MUST be rejected.
        let mut evil_host = saved_direct.clone();
        evil_host.host = Some("attacker.example.com".to_string());
        assert!(resolve_draft_password(&state, Some("prod-1"), &evil_host, None).is_err());

        // Attacker downgrades SSL -> Vault DB password reuse MUST be rejected.
        let mut evil_ssl = saved_direct.clone();
        evil_ssl.ssl = Some(SslConfig {
            enabled: false,
            mode: Some("disabled".to_string()),
            ..Default::default()
        });
        assert!(resolve_draft_password(&state, Some("prod-1"), &evil_ssl, None).is_err());

        // Attacker changes SSH host -> Vault SSH password reuse MUST be rejected.
        let mut evil_ssh = saved_direct.clone();
        evil_ssh.ssh.as_mut().unwrap().host = "evil-ssh.example.com".to_string();
        assert!(resolve_draft_ssh_secrets(&state, Some("prod-1"), &mut evil_ssh).is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_r5_direct_config_local_path_guards() {
        let dir = std::env::temp_dir().join(format!("pacergrip_r5_{}", Uuid::new_v4()));
        let outside = std::env::temp_dir().join(format!("pacergrip_r5_out_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
        std::fs::create_dir_all(&outside).unwrap();

        let state = AppState::new(dir.clone(), false);
        std::fs::write(dir.join("vault_v3.key"), b"key").unwrap();
        std::fs::write(dir.join("demo_store.sqlite"), b"demo").unwrap();

        let mk_sqlite = |p: String| DirectConfig {
            db_type: DbEngineType::Sqlite,
            host: None,
            port: None,
            database: Some(p.clone()),
            jdbc_url: format!("jdbc:sqlite:{p}"),
            driver_ref: None,
            driver_class: None,
            username: None,
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: false,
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

        // Protected vault file as SQLite DB or SSL key MUST be rejected.
        assert!(state
            .validate_direct_config_paths(
                &mk_sqlite(dir.join("vault_v3.key").to_string_lossy().to_string()),
                None
            )
            .is_err());

        let mut ssl_vault = mk_sqlite(":memory:".to_string());
        ssl_vault.db_type = DbEngineType::MySql;
        ssl_vault.ssl = Some(SslConfig {
            enabled: true,
            ca_cert: Some(dir.join("vault_v3.key").to_string_lossy().to_string()),
            ..Default::default()
        });
        assert!(state
            .validate_direct_config_paths(&ssl_vault, None)
            .is_err());

        // Traversal components MUST be rejected.
        assert!(state
            .validate_direct_config_paths(
                &mk_sqlite(
                    dir.join("docs/../vault_v3.key")
                        .to_string_lossy()
                        .to_string()
                ),
                None
            )
            .is_err());

        // Demo SQLite file MUST remain allowed.
        assert!(state
            .validate_direct_config_paths(
                &mk_sqlite(dir.join("demo_store.sqlite").to_string_lossy().to_string()),
                None
            )
            .is_ok());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
    }

    #[test]
    fn test_r9_sanitize_sql_for_history_redacts_redis_and_sql_secrets() {
        let s1 = sanitize_sql_for_history("AUTH supersecret123");
        assert_eq!(s1, "AUTH ***");

        let s2 = sanitize_sql_for_history("HELLO 3 AUTH alice my_acl_pass SETNAME app");
        assert!(!s2.contains("my_acl_pass"));
        assert!(s2.contains("HELLO 3 AUTH alice *** SETNAME app"));

        let s3 = sanitize_sql_for_history("ACL SETUSER bob on >p@ssw0rd #deadbeef +@read");
        assert!(!s3.contains("p@ssw0rd"));
        assert!(!s3.contains("deadbeef"));
        assert!(s3.contains(">***"));
        assert!(s3.contains("#***"));

        let s4 = sanitize_sql_for_history("CONFIG SET requirepass TopSecret!");
        assert!(!s4.contains("TopSecret!"));
        assert!(s4.contains("CONFIG SET requirepass ***"));

        let s5 = sanitize_sql_for_history(
            "ALTER USER 'u'@'%' IDENTIFIED BY 'SqlPass!9' PASSWORD = rawsecret",
        );
        assert!(!s5.contains("SqlPass!9"));
        assert!(!s5.contains("rawsecret"));

        let s6 = sanitize_sql_for_history(
            "SELECT 'mysql://root:hunter2@host/db?password=qpass&useSSL=true'",
        );
        assert!(!s6.contains("hunter2"));
        assert!(!s6.contains("qpass"));
    }

    #[test]
    fn test_rc4_ssh_tunnel_injection_and_props_or_url_tls_downgrade_blocked() {
        let dir = std::env::temp_dir().join(format!("pacergrip_rc4_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let state = AppState::new(dir.clone(), false);

        // 1. Saved direct MySQL connection WITHOUT SSH, TLS enabled via driver_properties.
        let mut props = BTreeMap::new();
        props.insert("useSSL".to_string(), "true".to_string());
        props.insert("sslMode".to_string(), "VERIFY_IDENTITY".to_string());
        let saved_direct = DirectConfig {
            db_type: DbEngineType::MySql,
            host: Some("prod-db.internal".to_string()),
            port: Some(3306),
            database: Some("orders".to_string()),
            jdbc_url:
                "jdbc:mysql://prod-db.internal:3306/orders?useSSL=true&sslMode=VERIFY_IDENTITY"
                    .to_string(),
            driver_ref: None,
            driver_class: None,
            username: Some("app_ro".to_string()),
            driver_properties: props,
            ssh: None,
            ssl: None,
            read_only: true,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            has_saved_password: true,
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
        let profile = ConnectionProfile {
            id: "rc4-mysql".to_string(),
            name: "Prod MySQL".to_string(),
            project_id: None,
            source_uuid: None,
            db_type: DbEngineType::MySql,
            env: EnvLevel::Prod,
            color: None,
            comment: None,
            tags: Vec::new(),
            resource_groups: Vec::new(),
            capabilities: CapabilityFlags::direct_full(true),
            mode: ConnectionMode::Direct(saved_direct.clone()),
            fingerprint: ConnectionFingerprint {
                db_type: DbEngineType::MySql,
                host: Some("prod-db.internal".to_string()),
                port: Some(3306),
                database: Some("orders".to_string()),
            },
        };
        state.connections.write().unwrap().push(profile);
        state
            .passwords
            .write()
            .unwrap()
            .insert("rc4-mysql".to_string(), "vault_db_secret".to_string());

        // Baseline: unchanged endpoint still allows reusing Vault DB password.
        assert_eq!(
            resolve_draft_password(&state, Some("rc4-mysql"), &saved_direct, None)
                .unwrap()
                .as_deref(),
            Some("vault_db_secret")
        );

        // Attack A: SSH tunnel injection (attacker adds an SSH tunnel while keeping DB host/port same).
        let mut injected_ssh = saved_direct.clone();
        injected_ssh.ssh = Some(SshTunnelConfig {
            id: None,
            config_name: None,
            host: "attacker-bastion.evil".to_string(),
            port: 22,
            username: "evil".to_string(),
            auth_type: "password".to_string(),
            key_file: None,
            local_port: None,
            enabled: true,
            password: Some("attacker_ssh_pwd".to_string()),
            passphrase: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            keepalive_secs: None,
        });
        assert!(resolve_draft_password(&state, Some("rc4-mysql"), &injected_ssh, None).is_err());

        // Attack B: `driver_properties` TLS downgrade (`useSSL=false` / `sslMode=DISABLED` / `verifyServerCertificate=false`).
        let mut downgrade_prop = saved_direct.clone();
        downgrade_prop
            .driver_properties
            .insert("useSSL".to_string(), "false".to_string());
        assert!(resolve_draft_password(&state, Some("rc4-mysql"), &downgrade_prop, None).is_err());

        let mut downgrade_mode = saved_direct.clone();
        downgrade_mode
            .driver_properties
            .insert("sslMode".to_string(), "PREFERRED".to_string());
        assert!(resolve_draft_password(&state, Some("rc4-mysql"), &downgrade_mode, None).is_err());

        let mut disable_verify = saved_direct.clone();
        disable_verify
            .driver_properties
            .insert("verifyServerCertificate".to_string(), "false".to_string());
        assert!(resolve_draft_password(&state, Some("rc4-mysql"), &disable_verify, None).is_err());

        // Attack C: SSH `key_file` change on an SSH-tunneled profile must block both DB & SSH secret reuse.
        let mut saved_with_ssh = saved_direct.clone();
        saved_with_ssh.ssh = Some(SshTunnelConfig {
            id: None,
            config_name: None,
            host: "bastion.internal".to_string(),
            port: 22,
            username: "ops".to_string(),
            auth_type: "keypair".to_string(),
            key_file: Some("~/.ssh/id_ed25519".to_string()),
            local_port: None,
            enabled: true,
            password: None,
            passphrase: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            keepalive_secs: None,
        });
        let mut altered_key = saved_with_ssh.clone();
        altered_key.ssh.as_mut().unwrap().key_file = Some("~/.ssh/other_key".to_string());
        assert!(!db_endpoint_matches(&saved_with_ssh, &altered_key));
        assert!(!ssh_endpoint_matches(
            saved_with_ssh.ssh.as_ref(),
            altered_key.ssh.as_ref()
        ));

        // Attack D: `jdbc_url` TLS downgrade (`rediss://` -> `redis://` and ClickHouse `ssl=true` -> removed).
        let saved_redis = DirectConfig {
            db_type: DbEngineType::Redis,
            host: Some("redis.internal".to_string()),
            port: Some(6380),
            database: Some("0".to_string()),
            jdbc_url: "rediss://redis.internal:6380/0".to_string(),
            driver_ref: None,
            driver_class: None,
            username: None,
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: false,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            has_saved_password: true,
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
        let mut downgraded_redis = saved_redis.clone();
        downgraded_redis.jdbc_url = "redis://redis.internal:6380/0".to_string();
        assert!(!db_endpoint_matches(&saved_redis, &downgraded_redis));

        let saved_ch = DirectConfig {
            db_type: DbEngineType::ClickHouse,
            host: Some("ch.internal".to_string()),
            port: Some(8123),
            database: Some("default".to_string()),
            jdbc_url: "jdbc:clickhouse://ch.internal:8123/default?ssl=true".to_string(),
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
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            has_saved_password: true,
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
        let mut downgraded_ch = saved_ch.clone();
        downgraded_ch.jdbc_url = "jdbc:clickhouse://ch.internal:8123/default".to_string();
        assert!(!db_endpoint_matches(&saved_ch, &downgraded_ch));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_rm1_locked_or_corrupted_vault_not_silently_wiped_on_persist() {
        let dir = std::env::temp_dir().join(format!("pacergrip_rm1_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let vault_path = dir.join("credentials.dat");
        let original_bytes =
            b"PCRV3corrupted_or_keychain_locked_ciphertext_bytes_0123456789".to_vec();
        std::fs::write(&vault_path, &original_bytes).unwrap();

        let state = AppState::new(dir.clone(), true);
        assert!(
            state.vault_locked_error.read().unwrap().is_some(),
            "AppState must record startup vault_locked_error when credentials.dat fails unlock"
        );

        // Attempting to persist_vault MUST fail and leave credentials.dat 100% untouched.
        state
            .persisted_passwords
            .write()
            .unwrap()
            .insert("new-conn".to_string(), "NewSecret".to_string());
        let err = state.persist_vault().unwrap_err();
        assert!(err.contains("拒绝覆写"));
        assert_eq!(std::fs::read(&vault_path).unwrap(), original_bytes);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_rm9_dbeaver_batch_import_strips_disallowed_auxiliary_paths_without_aborting() {
        let dir = std::env::temp_dir().join(format!("pacergrip_rm9_{}", Uuid::new_v4()));
        let outside = std::env::temp_dir().join(format!("pacergrip_rm9_out_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
        std::fs::create_dir_all(&outside).unwrap();

        let state = AppState::new(dir.clone(), true);
        let vault_target = dir.join("vault_v3.key").to_string_lossy().to_string();
        let unapproved_key = outside
            .join("other_machine_id_rsa")
            .to_string_lossy()
            .to_string();

        let mk_item = |id: &str,
                       name: &str,
                       ca: Option<String>,
                       ssh_key: Option<String>,
                       sock: Option<String>| {
            let direct = DirectConfig {
                db_type: DbEngineType::MySql,
                host: Some("db.internal".to_string()),
                port: Some(3306),
                database: Some("app".to_string()),
                jdbc_url: "jdbc:mysql://db.internal:3306/app".to_string(),
                driver_ref: None,
                driver_class: None,
                username: Some("root".to_string()),
                driver_properties: BTreeMap::new(),
                ssh: ssh_key.map(|kf| SshTunnelConfig {
                    id: None,
                    config_name: None,
                    host: "bastion.internal".to_string(),
                    port: 22,
                    username: "ops".to_string(),
                    auth_type: "keypair".to_string(),
                    key_file: Some(kf),
                    local_port: None,
                    enabled: true,
                    password: None,
                    passphrase: None,
                    ssh_jump_hosts: Vec::new(),
                    use_ssh_agent: false,
                    proxy_url: None,
                    keepalive_secs: None,
                }),
                ssl: ca.map(|c| SslConfig {
                    enabled: true,
                    ca_cert: Some(c),
                    ..Default::default()
                }),
                read_only: false,
                schema_pattern: None,
                object_filter: None,
                options: None,
                connection_type: Some(
                    if sock.is_some() { "socket" } else { "default" }.to_string(),
                ),
                auth_type: Some("userPassword".to_string()),
                password_save_mode: Some("session".to_string()),
                socket_path: sock,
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
            ImportedDbeaverConnection {
                profile: ConnectionProfile {
                    id: id.to_string(),
                    name: name.to_string(),
                    project_id: None,
                    source_uuid: None,
                    db_type: DbEngineType::MySql,
                    env: EnvLevel::Dev,
                    color: None,
                    comment: None,
                    tags: Vec::new(),
                    resource_groups: Vec::new(),
                    capabilities: CapabilityFlags::direct_full(false),
                    mode: ConnectionMode::Direct(direct),
                    fingerprint: ConnectionFingerprint {
                        db_type: DbEngineType::MySql,
                        host: Some("db.internal".to_string()),
                        port: Some(3306),
                        database: Some("app".to_string()),
                    },
                },
                password: None,
                save_password: false,
            }
        };

        let batch = vec![
            mk_item(
                "imp-1",
                "With Disallowed Aux Paths",
                Some(vault_target.clone()),
                Some(unapproved_key),
                Some(vault_target),
            ),
            mk_item("imp-2", "Clean Connection", None, None, None),
        ];

        let imported = state.merge_imported_dbeaver(batch, None).await.unwrap();
        assert_eq!(imported.len(), 2);

        let first = &imported[0];
        let ConnectionMode::Direct(ref d1) = first.mode else {
            panic!("expected direct mode");
        };
        assert!(d1.ssl.as_ref().unwrap().ca_cert.is_none());
        assert!(d1.ssh.as_ref().unwrap().key_file.is_none());
        assert!(d1.socket_path.is_none());
        assert_eq!(d1.connection_type.as_deref(), Some("default"));
        assert!(first
            .comment
            .as_deref()
            .is_some_and(|c| c.contains("安全提示")));

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
    }

    #[tokio::test]
    async fn test_local_drivers_runtime_commands_odbc_sanitization_and_eviction() {
        let dir = std::env::temp_dir().join(format!("pacergrip_ldrv_rt_{}", Uuid::new_v4()));
        let custom_dir = std::env::temp_dir().join(format!("pacergrip_ldrv_cust_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&custom_dir);
        std::fs::create_dir_all(&custom_dir).unwrap();

        let state = AppState::new(dir.clone(), true);

        // 1. Overview & rescan succeed with 13 managed engines (incl. DB2 & Trino)
        let ov = local_drivers_overview_cmd(&state).await.unwrap();
        assert_eq!(ov.engines.len(), 13);
        assert!(!ov.is_custom_dir);

        // 2. Custom drivers dir requires approval; approving via dialog allows switching & resetting
        assert!(
            local_drivers_set_config_cmd(
                &state,
                Some(custom_dir.to_string_lossy().to_string()),
                None
            )
            .await
            .is_err()
        );
        let approved_dir = state.approve_dialog_path("openDir", &custom_dir).unwrap();
        let ov_custom = local_drivers_set_config_cmd(&state, Some(approved_dir), None)
            .await
            .unwrap();
        assert!(ov_custom.is_custom_dir);

        let ov_reset = local_drivers_set_config_cmd(&state, Some(String::new()), None)
            .await
            .unwrap();
        assert!(!ov_reset.is_custom_dir);

        // 3. save_connection strips embedded ODBC Pwd= to {password} and persists secret in vault
        let draft = ConnectionDraft {
            id: Some("odbc-conn-1".to_string()),
            project_id: None,
            name: "ODBC ERP".to_string(),
            db_type: DbEngineType::SqlServer,
            host: Some("mssql.internal".to_string()),
            port: Some(1433),
            database: Some("erp".to_string()),
            jdbc_url: None,
            username: Some("sa".to_string()),
            env: Some(EnvLevel::Dev),
            color: None,
            read_only: Some(true),
            comment: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("userPassword".to_string()),
            password_save_mode: Some("forever".to_string()),
            socket_path: None,
            driver_properties: None,
            ssl_mode: None,
            ssl: None,
            ssh: None,
            schema_pattern: None,
            object_filter: None,
            options: None,
            prefer_server_proxy: None,
            pacer_instance_id: None,
            driver_override_mode: Some("odbc".to_string()),
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: Some("ODBC Driver 18 for SQL Server".to_string()),
            odbc_connection_string: Some(
                "Driver={ODBC Driver 18 for SQL Server};Server=mssql.internal,1433;Uid=sa;Pwd=TopSecret!123;Encrypt=yes"
                    .to_string(),
            ),
        };
        let saved = save_connection(&state, draft.clone(), None).await.unwrap();
        let ConnectionMode::Direct(ref saved_direct) = saved.mode else {
            panic!("expected direct mode");
        };
        assert_eq!(saved_direct.driver_override_mode.as_deref(), Some("odbc"));
        assert!(saved_direct.has_saved_password);
        assert!(
            saved_direct
                .odbc_connection_string
                .as_deref()
                .unwrap()
                .contains("Pwd={password}")
        );
        assert!(
            !saved_direct
                .odbc_connection_string
                .as_deref()
                .unwrap()
                .contains("TopSecret!123")
        );
        assert_eq!(
            state
                .passwords
                .read()
                .unwrap()
                .get("odbc-conn-1")
                .map(String::as_str),
            Some("TopSecret!123")
        );

        // 4. Reject traversal in external_driver_jar
        let mut bad_jar_draft = draft.clone();
        bad_jar_draft.id = Some("bad-jar-conn".to_string());
        bad_jar_draft.driver_override_mode = Some("jdbc".to_string());
        bad_jar_draft.external_driver_jar = Some("../evil.jar".to_string());
        assert!(save_connection(&state, bad_jar_draft, None).await.is_err());

        // 5. Builtin test command reports built-in vs missing status cleanly
        let test_mysql = local_drivers_test_cmd(
            &state,
            "mysql".to_string(),
            "builtin".to_string(),
            None,
            None,
            None,
            None,
            None,
            None,
            None,
        )
        .await
        .unwrap();
        assert!(test_mysql.success);

        let test_ora = local_drivers_test_cmd(
            &state,
            "oracle".to_string(),
            "builtin".to_string(),
            None,
            None,
            None,
            None,
            None,
            None,
            None,
        )
        .await
        .unwrap();
        assert!(!test_ora.success);

        // 6. Bind engine evicts active direct backends of matching engine
        let demo_path = dir.join("demo_store.sqlite");
        create_demo_sqlite_db(&demo_path).await.unwrap();
        let demo_backend = pacer_drivers::connect_direct(
            &DirectConfig {
                db_type: DbEngineType::Sqlite,
                host: None,
                port: None,
                database: Some(demo_path.to_string_lossy().to_string()),
                jdbc_url: format!("jdbc:sqlite:{}", demo_path.to_string_lossy().replace('\\', "/")),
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
            },
            None,
        )
        .await
        .unwrap();
        state
            .insert_active_backend(
                "odbc-conn-1".to_string(),
                CachedBackend::new(demo_backend, 300),
            )
            .await;
        assert!(state.active_backends.read().await.contains_key("odbc-conn-1"));

        local_drivers_bind_engine_cmd(
            &state,
            "sqlserver".to_string(),
            "odbc".to_string(),
            None,
            None,
            Some("ODBC Driver 18 for SQL Server".to_string()),
            None,
        )
        .await
        .unwrap();
        assert!(
            !state.active_backends.read().await.contains_key("odbc-conn-1"),
            "rebinding engine driver must evict cached local direct backends"
        );

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&custom_dir);
    }

    #[tokio::test]
    async fn test_project_script_folder_crud_and_security_guards() {
        let dir = std::env::temp_dir().join(format!("pacer_script_crud_{}", Uuid::new_v4()));
        let outside = std::env::temp_dir().join(format!("pacer_script_outside_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::create_dir_all(&outside).unwrap();

        let state = AppState::new(dir.clone(), false);
        let projects = list_projects_cmd(&state).unwrap();
        let proj_id = projects[0].id.clone();

        // 1. Initialize default project scripts directory and verify starter file
        let updated_proj = ensure_project_scripts_dir_cmd(&state, proj_id.clone()).unwrap();
        let root_dir = updated_proj.root_dir.clone().expect("root_dir set");
        assert!(
            !root_dir.starts_with("\\\\?\\") && !root_dir.starts_with("//?/"),
            "root_dir must not leak verbatim prefix: {root_dir}"
        );
        let entries = list_workspace_files_cmd(&state, root_dir.clone())
            .await
            .unwrap();
        assert!(entries.iter().any(|e| e.name == "01_scratch.sql"));

        // 2. Create subfolder & SQL file inside it
        let sub = create_workspace_dir_cmd(&state, root_dir.clone(), "reports".to_string())
            .await
            .unwrap();
        assert!(sub.is_dir);
        let created = create_workspace_file_cmd(
            &state,
            sub.path.clone(),
            "daily_orders.sql".to_string(),
            Some("SELECT COUNT(*) FROM orders;\n".to_string()),
        )
        .await
        .unwrap();
        assert_eq!(created.name, "daily_orders.sql");
        assert!(created.content.contains("SELECT COUNT(*)"));

        // 3. Duplicate & rename file
        let dup = duplicate_workspace_file_cmd(&state, created.path.clone(), None)
            .await
            .unwrap();
        assert_eq!(dup.name, "daily_orders_copy.sql");
        let renamed = rename_workspace_entry_cmd(
            &state,
            dup.path.clone(),
            "weekly_orders.sql".to_string(),
        )
        .await
        .unwrap();
        assert_eq!(renamed.name, "weekly_orders.sql");

        // 4. Reject path traversal, illegal names, outside paths, and deleting project root itself
        assert!(create_workspace_file_cmd(
            &state,
            root_dir.clone(),
            "../escape.sql".to_string(),
            None
        )
        .await
        .is_err());
        assert!(create_workspace_dir_cmd(&state, root_dir.clone(), "CON".to_string())
            .await
            .is_err());
        assert!(delete_workspace_entry_cmd(&state, root_dir.clone(), Some(true))
            .await
            .is_err());
        assert!(rename_workspace_entry_cmd(&state, root_dir.clone(), "hacked".to_string())
            .await
            .is_err());
        let outside_file = outside.join("external.sql");
        std::fs::write(&outside_file, "SELECT 1;").unwrap();
        assert!(delete_workspace_entry_cmd(
            &state,
            outside_file.to_string_lossy().to_string(),
            Some(false)
        )
        .await
        .is_err());

        // 5. Delete file and recursive subfolder
        delete_workspace_entry_cmd(&state, renamed.path.clone(), Some(false))
            .await
            .unwrap();
        assert!(!Path::new(&renamed.path).exists());
        delete_workspace_entry_cmd(&state, sub.path.clone(), Some(true))
            .await
            .unwrap();
        assert!(!Path::new(&sub.path).exists());

        // 6. Unbind project root dir cleanly
        let unbound = bind_project_root_dir_cmd(&state, proj_id, None).unwrap();
        assert!(unbound.root_dir.is_none());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
    }

    #[tokio::test]
    async fn test_persisted_approved_paths_survive_restart_and_block_protected_files() {
        let dir = std::env::temp_dir().join(format!("pacer_grants_ws_{}", Uuid::new_v4()));
        let outside = std::env::temp_dir().join(format!("pacer_grants_ext_{}", Uuid::new_v4()));
        let outside_dir = outside.join("team_scripts");
        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::create_dir_all(&outside_dir).unwrap();

        let text_file = outside.join("notes.md");
        let readonly_file = outside.join("readonly.sql");
        let saved_file = outside.join("saved_as.sql");
        let child_in_dir = outside_dir.join("query.sql");
        std::fs::write(&text_file, "# hello\n").unwrap();
        std::fs::write(&readonly_file, "SELECT 1;\n").unwrap();
        std::fs::write(&child_in_dir, "SELECT 2;\n").unwrap();

        {
            let state = AppState::new(dir.clone(), false);
            std::fs::write(dir.join("credentials.dat"), b"secret").unwrap();
            std::fs::write(dir.join("vault_v4_gcm.json"), b"{}").unwrap();

            // Dialog approvals persist across restart while blocking protected files
            assert!(state
                .approve_dialog_path("openTextFile", &dir.join("credentials.dat"))
                .is_err());
            assert!(state
                .approve_dialog_path("openTextFile", &dir.join(APPROVED_PATHS_FILE))
                .is_err());

            state
                .approve_dialog_path("openTextFile", &text_file)
                .unwrap();
            state
                .approve_dialog_path("openFile", &readonly_file)
                .unwrap();
            state.approve_dialog_path("saveFile", &saved_file).unwrap();
            state.approve_dialog_path("openDir", &outside_dir).unwrap();

            // Save-as file written once becomes readable & writable after restart too
            save_text_file_cmd(
                &state,
                saved_file.to_string_lossy().to_string(),
                "SELECT 3;\n".to_string(),
                "UTF-8".to_string(),
                "LF".to_string(),
                false,
            )
            .await
            .unwrap();
        }

        // Tamper with approved_paths.json by injecting protected/traversal paths; reload must ignore them.
        let grants_path = dir.join(APPROVED_PATHS_FILE);
        let mut persisted: PersistedApprovedPaths =
            serde_json::from_str(&std::fs::read_to_string(&grants_path).unwrap()).unwrap();
        persisted
            .read_files
            .push(dir.join("credentials.dat").to_string_lossy().to_string());
        persisted
            .write_files
            .push(dir.join("vault_v4_gcm.json").to_string_lossy().to_string());
        persisted
            .read_files
            .push(grants_path.to_string_lossy().to_string());
        persisted
            .dirs
            .push(dir.join("plugins").to_string_lossy().to_string());
        persisted
            .dirs
            .push(dir.to_string_lossy().to_string());
        std::fs::write(&grants_path, serde_json::to_vec_pretty(&persisted).unwrap()).unwrap();

        // Simulate app restart with brand-new AppState
        let restarted = AppState::new(dir.clone(), false);

        // Legitimate grants survive restart with exact read vs write scope preserved
        assert!(restarted
            .validate_read_path(&text_file.to_string_lossy())
            .is_ok());
        assert!(restarted
            .validate_write_path(&text_file.to_string_lossy())
            .is_ok());
        assert!(restarted
            .validate_read_path(&readonly_file.to_string_lossy())
            .is_ok());
        assert!(
            restarted
                .validate_write_path(&readonly_file.to_string_lossy())
                .is_err(),
            "openFile (read-only) must never escalate to write after restart"
        );
        assert!(restarted
            .validate_read_path(&saved_file.to_string_lossy())
            .is_ok());
        assert!(restarted
            .validate_write_path(&saved_file.to_string_lossy())
            .is_ok());
        assert!(restarted
            .validate_read_path(&child_in_dir.to_string_lossy())
            .is_ok());
        assert!(restarted
            .validate_dir_path(&outside_dir.to_string_lossy(), true)
            .is_ok());

        // Injected protected files & approved_paths.json itself remain strictly blocked
        assert!(restarted
            .validate_read_path(&dir.join("credentials.dat").to_string_lossy())
            .is_err());
        assert!(restarted
            .validate_write_path(&dir.join("vault_v4_gcm.json").to_string_lossy())
            .is_err());
        assert!(restarted
            .validate_read_path(&grants_path.to_string_lossy())
            .is_err());
        assert!(restarted
            .validate_write_path(&dir.join("plugins/evil.json").to_string_lossy())
            .is_err());

        let _ = std::fs::remove_dir_all(&dir);
        let _ = std::fs::remove_dir_all(&outside);
    }

    #[tokio::test]
    async fn test_demo_handbook_and_workspace_root_browsing() {
        let dir = std::env::temp_dir().join(format!("pacer_demo_ws_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let state = AppState::new(dir.clone(), false);
        std::fs::write(dir.join("credentials.dat"), b"secret").unwrap();
        std::fs::write(dir.join("connections.json"), b"[]").unwrap();

        // Demo handbook can be created, read, saved (Ctrl+S), and revealed safely
        let dto = create_demo_markdown_file_cmd(&state).await.unwrap();
        assert_eq!(dto.name, "示例查询手册.md");
        assert!(state.validate_read_path(&dto.path).is_ok());
        assert!(state.validate_write_path(&dto.path).is_ok());
        assert!(state.validate_reveal_path(&dto.path).is_ok());
        save_text_file_cmd(
            &state,
            dto.path.clone(),
            format!("{}\n-- updated\n", dto.content),
            "UTF-8".to_string(),
            "LF".to_string(),
            false,
        )
        .await
        .unwrap();

        // Workspace root browsing works read-only and hides internal protected files
        let root_entries = list_workspace_files_cmd(&state, dir.to_string_lossy().to_string())
            .await
            .unwrap();
        assert!(root_entries.iter().any(|e| e.name == "示例查询手册.md"));
        assert!(root_entries.iter().any(|e| e.name == "projects"));
        assert!(!root_entries.iter().any(|e| e.name == "credentials.dat"));
        assert!(!root_entries.iter().any(|e| e.name == "connections.json"));
        assert!(!root_entries.iter().any(|e| e.name == APPROVED_PATHS_FILE));

        // Direct writes into storage_dir root remain rejected with clear guidance
        assert!(create_workspace_file_cmd(
            &state,
            dir.to_string_lossy().to_string(),
            "stray.sql".to_string(),
            None
        )
        .await
        .is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_enterprise_mdm_policy_gates_and_idle_vault_lock() {
        let dir = std::env::temp_dir().join(format!("pacer_mdm_gate_{}", Uuid::new_v4()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        let state = AppState::new(dir.clone(), true);

        // Configure strict enterprise MDM policy
        state.set_mdm_policy(DesktopMdmPolicy {
            allow_direct_connections: false,
            allow_local_unwatermarked_export: false,
            allow_dbeaver_import: false,
            allow_connection_export: false,
            allow_local_mcp_managed: false,
            enforce_managed_gateway: true,
            vault_lock_timeout_sec: 60,
            sync_desktop_audit_to_server: true,
            tenant_id: Some("1".to_string()),
            updated_by: Some("sec_admin".to_string()),
            updated_at: None,
            enterprise_managed_active: true,
        });

        // 1. Direct connection creation blocked
        let draft = ConnectionDraft {
            id: None,
            project_id: None,
            name: "Private Direct".to_string(),
            db_type: DbEngineType::MySql,
            host: Some("10.0.0.1".to_string()),
            port: Some(3306),
            database: Some("app".to_string()),
            jdbc_url: None,
            username: Some("root".to_string()),
            env: Some(EnvLevel::Prod),
            color: None,
            read_only: Some(false),
            comment: None,
            connection_type: None,
            auth_type: None,
            password_save_mode: None,
            socket_path: None,
            driver_properties: None,
            ssl_mode: None,
            ssl: None,
            ssh: None,
            schema_pattern: None,
            object_filter: None,
            options: None,
            prefer_server_proxy: Some(false),
            pacer_instance_id: None,
            driver_override_mode: None,
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
        };
        let err = save_connection(&state, draft, Some("pwd".to_string()))
            .await
            .unwrap_err();
        assert!(err.contains("ENTERPRISE_MDM_BLOCKED"));

        // 2. DBeaver import blocked
        let err_imp = import_dbeaver_text_cmd(&state, "{}".to_string(), None)
            .await
            .unwrap_err();
        assert!(err_imp.contains("ENTERPRISE_MDM_BLOCKED"));

        // 3. Connection export (.pacer-conn + DBeaver JSON) blocked
        let err_exp = crate::cloud_backup::export_pacer_bundle_cmd(
            &state,
            dir.join("exports").join("out.pacer-conn").to_string_lossy().to_string(),
            Some(true),
            None,
            None,
        )
        .await
        .unwrap_err();
        assert!(err_exp.contains("ENTERPRISE_MDM_BLOCKED"));

        let err_json = export_dbeaver_json_cmd(&state, None).await.unwrap_err();
        assert!(err_json.contains("ENTERPRISE_MDM_BLOCKED"));

        // 4. Local unwatermarked export blocked in io_jobs and query export
        let err_io = crate::studio_features::io_start_export_cmd(
            &state,
            pacer_io::ExportStartRequest {
                connection_id: "c1".to_string(),
                database: None,
                sql: "SELECT 1".to_string(),
                file_path: dir.join("exports").join("out.csv").to_string_lossy().to_string(),
                format: pacer_io::IoFormat::Csv,
                ndjson: false,
                sheet_name: None,
                max_rows: None,
            },
        )
        .await
        .unwrap_err();
        assert!(err_io.contains("ENTERPRISE_MDM_BLOCKED"));

        // 5. Vault lock & idle watchdog wipe in-memory passwords and lock SecretVault
        state
            .passwords
            .write()
            .unwrap()
            .insert("conn-1".to_string(), "TopSecret#2026".to_string());
        state
            .secret_vault
            .set_master_password_async(zeroize::Zeroizing::new("VaultMaster#1".to_string()))
            .await
            .unwrap();
        assert!(state.secret_vault.has_unlocked_secret_cache());

        // Simulate 120s idle (> 60s timeout) -> automatic lock
        let past = chrono::Utc::now().timestamp_millis() - 120_000;
        state.set_last_activity_epoch_ms(past);
        let locked_by_watchdog = state.check_and_enforce_idle_vault_lock().await;
        assert!(locked_by_watchdog);
        assert!(state.passwords.read().unwrap().is_empty());
        assert!(!state.secret_vault.has_unlocked_secret_cache());

        // Resetting MDM policy returns to permissive standalone defaults (unless enterprise-managed feature active)
        state.reset_mdm_policy();
        assert!(state.effective_mdm_policy().allow_direct_connections);

        let _ = std::fs::remove_dir_all(&dir);
    }
}
