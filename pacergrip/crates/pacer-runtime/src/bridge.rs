use std::collections::{BTreeMap, HashMap, VecDeque};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex as StdMutex, OnceLock};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::runtime::Runtime;

use pacer_core::DbEngineType;

use crate::commands::{
    self, AppState, ConnectionDraft, EventSink, ProjectDraft, SqlDumpRequest,
};

const MAX_STREAM_QUEUE: usize = 8192;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BridgeEvent {
    #[serde(rename = "type")]
    pub event_type: String,
    pub payload: Value,
}

#[derive(Default)]
struct ClientQueue {
    /// Stream chunks & progress events (bounded to avoid unbounded memory growth if UI stalls).
    stream: VecDeque<BridgeEvent>,
    /// Control events (`cmd-result`, `ohos-dialog-result`, `open-file`, etc.) — never dropped.
    control: VecDeque<BridgeEvent>,
}

impl ClientQueue {
    fn push_stream(&mut self, event: BridgeEvent) {
        if self.stream.len() >= MAX_STREAM_QUEUE {
            self.stream.pop_front();
        }
        self.stream.push_back(event);
    }

    fn push_control(&mut self, event: BridgeEvent) {
        self.control.push_back(event);
    }

    fn drain(&mut self) -> Vec<BridgeEvent> {
        let mut out = Vec::with_capacity(self.stream.len() + self.control.len());
        // Always drain stream chunks before control results so final `cmd-result` arrives strictly
        // after all `stream-event` chunks for the same request.
        while let Some(ev) = self.stream.pop_front() {
            out.push(ev);
        }
        while let Some(ev) = self.control.pop_front() {
            out.push(ev);
        }
        out
    }
}

pub struct BridgeRuntime {
    pub rt: Runtime,
    pub state: Arc<AppState>,
    pub data_dir: PathBuf,
    pub exports_dir: PathBuf,
    pub cache_dir: PathBuf,
    clients: Arc<StdMutex<HashMap<String, ClientQueue>>>,
}

static GLOBAL_BRIDGE_RUNTIME: OnceLock<Result<BridgeRuntime, String>> = OnceLock::new();

fn push_event_to_clients(
    clients: &Arc<StdMutex<HashMap<String, ClientQueue>>>,
    target_client: Option<&str>,
    event_type: &str,
    payload: Value,
    is_stream: bool,
) {
    let ev = BridgeEvent {
        event_type: event_type.to_string(),
        payload,
    };
    if let Ok(mut map) = clients.lock() {
        let push = |q: &mut ClientQueue, item: BridgeEvent| {
            if is_stream {
                q.push_stream(item);
            } else {
                q.push_control(item);
            }
        };
        if let Some(cid) = target_client {
            if let Some(q) = map.get_mut(cid) {
                push(q, ev);
            } else if let Some(main_q) = map.get_mut("main") {
                push(main_q, ev);
            } else {
                let mut q = ClientQueue::default();
                push(&mut q, ev);
                map.insert("main".to_string(), q);
            }
        } else {
            if map.is_empty() {
                map.insert("main".to_string(), ClientQueue::default());
            }
            for q in map.values_mut() {
                push(q, ev.clone());
            }
        }
    }
}

impl BridgeRuntime {
    pub fn new(
        data_dir: PathBuf,
        exports_dir: PathBuf,
        cache_dir: PathBuf,
    ) -> Result<Self, String> {
        pacer_drivers::ensure_tls_provider();
        let rt = tokio::runtime::Builder::new_multi_thread()
            .thread_stack_size(8 * 1024 * 1024)
            .enable_all()
            .build()
            .map_err(|e| format!("初始化异步运行环境失败: {e}"))?;
        let _ = std::fs::create_dir_all(&data_dir);
        for sub in ["consoles", "plugins", "docs", "exports", "projects"] {
            let _ = std::fs::create_dir_all(data_dir.join(sub));
        }
        let _ = std::fs::create_dir_all(&exports_dir);
        let _ = std::fs::create_dir_all(&cache_dir);

        let state = Arc::new(AppState::new(data_dir.clone(), false));
        let clients: Arc<StdMutex<HashMap<String, ClientQueue>>> =
            Arc::new(StdMutex::new(HashMap::new()));
        if let Ok(mut map) = clients.lock() {
            map.insert("main".to_string(), ClientQueue::default());
        }

        // Background maintenance loop: flush dirty query history & evict idle DB pools.
        let bg_state = Arc::clone(&state);
        rt.spawn(async move {
            let mut interval = tokio::time::interval(Duration::from_secs(2));
            interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
            let mut ticks: u32 = 0;
            loop {
                interval.tick().await;
                ticks = ticks.wrapping_add(1);
                bg_state.flush_dirty_history().await;
                if ticks.is_multiple_of(30) {
                    let _ = bg_state.evict_idle_backends().await;
                }
            }
        });

        Ok(Self {
            rt,
            state,
            data_dir,
            exports_dir,
            cache_dir,
            clients,
        })
    }

    pub fn register_client(&self, client_id: &str) {
        let cid = if client_id.trim().is_empty() {
            "main"
        } else {
            client_id.trim()
        };
        if let Ok(mut map) = self.clients.lock() {
            map.entry(cid.to_string()).or_default();
        }
    }

    pub fn unregister_client(&self, client_id: &str) {
        let cid = client_id.trim();
        if cid.is_empty() || cid == "main" {
            return;
        }
        if let Ok(mut map) = self.clients.lock() {
            map.remove(cid);
        }
    }

    pub fn emit_event(&self, target_client: Option<&str>, event_type: &str, payload: Value) {
        push_event_to_clients(&self.clients, target_client, event_type, payload, false);
    }

    pub fn approve_external_path(&self, kind: &str, raw_path: &str) -> Result<String, String> {
        self.state.approve_dialog_path(kind, Path::new(raw_path))
    }

    pub fn poll_events_for(&self, client_id: &str) -> String {
        let cid = if client_id.trim().is_empty() {
            "main"
        } else {
            client_id.trim()
        };
        let events = if let Ok(mut map) = self.clients.lock() {
            map.get_mut(cid).map(ClientQueue::drain).unwrap_or_default()
        } else {
            Vec::new()
        };
        serde_json::to_string(&events).unwrap_or_else(|_| "[]".to_string())
    }

    pub fn start_command(
        &self,
        client_id: &str,
        request_id: &str,
        cmd: &str,
        payload_json: &str,
    ) {
        let cid = if client_id.trim().is_empty() {
            "main".to_string()
        } else {
            client_id.trim().to_string()
        };
        let req_id = request_id.to_string();
        let cmd_name = cmd.to_string();
        let payload_str = payload_json.to_string();
        let state = Arc::clone(&self.state);
        let clients = Arc::clone(&self.clients);

        self.rt.spawn(async move {
            let result = Box::pin(dispatch_command(
                &state,
                &clients,
                &cid,
                &req_id,
                &cmd_name,
                &payload_str,
            ))
            .await;

            let payload = match result {
                Ok(data) => json!({ "id": req_id, "ok": true, "data": data }),
                Err(error) => json!({ "id": req_id, "ok": false, "error": error }),
            };
            push_event_to_clients(&clients, Some(&cid), "cmd-result", payload, false);
        });
    }

    pub fn invoke_command_sync(&self, client_id: &str, cmd: &str, payload_json: &str) -> String {
        let cid = if client_id.trim().is_empty() {
            "main".to_string()
        } else {
            client_id.trim().to_string()
        };
        let cmd_name = cmd.to_string();
        let payload_str = payload_json.to_string();
        let state = Arc::clone(&self.state);
        let clients = Arc::clone(&self.clients);
        // Dispatch on the runtime's 8 MiB worker thread stack so callers with smaller default
        // OS stacks (e.g. Windows test / FFI threads) never hit stack overflow in debug builds.
        let handle = self.rt.spawn(async move {
            Box::pin(dispatch_command(
                &state,
                &clients,
                &cid,
                "sync",
                &cmd_name,
                &payload_str,
            ))
            .await
        });
        let res = match self.rt.block_on(handle) {
            Ok(inner) => inner,
            Err(join_err) => Err(format!("命令执行任务异常终止: {join_err}")),
        };
        match res {
            Ok(data) => json!({ "ok": true, "data": data }).to_string(),
            Err(error) => json!({ "ok": false, "error": error }).to_string(),
        }
    }
}

pub fn init_global_runtime(
    data_dir: Option<String>,
    exports_dir: Option<String>,
    cache_dir: Option<String>,
) -> Result<(), String> {
    let res = GLOBAL_BRIDGE_RUNTIME.get_or_init(|| {
        let base_data = data_dir
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| std::env::temp_dir().join("pacer-ohos"));
        let base_exports = exports_dir
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| base_data.join("exports"));
        let base_cache = cache_dir
            .filter(|s| !s.trim().is_empty())
            .map(PathBuf::from)
            .unwrap_or_else(|| base_data.join("cache"));
        BridgeRuntime::new(base_data, base_exports, base_cache)
    });
    match res {
        Ok(_) => Ok(()),
        Err(e) => Err(e.clone()),
    }
}

pub fn get_global_runtime() -> Result<&'static BridgeRuntime, String> {
    match GLOBAL_BRIDGE_RUNTIME.get() {
        Some(Ok(rt)) => Ok(rt),
        Some(Err(e)) => Err(e.clone()),
        None => Err("Pacer native runtime is not initialized".to_string()),
    }
}

fn parse_args<T: for<'de> Deserialize<'de>>(payload_json: &str) -> Result<T, String> {
    let trimmed = payload_json.trim();
    let json_src = if trimmed.is_empty() { "{}" } else { trimmed };
    serde_json::from_str::<T>(json_src).map_err(|e| format!("参数解析失败: {e}"))
}

fn to_value<T: Serialize>(v: T) -> Result<Value, String> {
    serde_json::to_value(v).map_err(|e| format!("结果序列化失败: {e}"))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SaveProjectArgs {
    draft: ProjectDraft,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProjectIdArgs {
    project_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AssignConnProjectArgs {
    profile_id: String,
    project_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SaveConnectionArgs {
    draft: ConnectionDraft,
    #[serde(default)]
    password: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfileIdArgs {
    profile_id: String,
    #[serde(default)]
    session_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfilePasswordArgs {
    profile_id: String,
    #[serde(default)]
    password: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DemoSqliteArgs {
    #[serde(default)]
    project_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ImportDbeaverPathArgs {
    path: String,
    #[serde(default)]
    include_passwords: Option<bool>,
    #[serde(default)]
    project_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ImportDbeaverTextArgs {
    text: String,
    #[serde(default)]
    project_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportDbeaverJsonArgs {
    #[serde(default)]
    profile_ids: Option<Vec<String>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportDbeaverDbpArgs {
    path: String,
    #[serde(default = "default_true")]
    include_passwords: bool,
    #[serde(default)]
    profile_ids: Option<Vec<String>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportDbeaverFolderArgs {
    dir_path: String,
    #[serde(default = "default_true")]
    include_passwords: bool,
    #[serde(default)]
    profile_ids: Option<Vec<String>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportConnectionsXlsxArgs {
    path: String,
    #[serde(default)]
    include_passwords: Option<bool>,
    #[serde(default)]
    profile_ids: Option<Vec<String>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportRowsXlsxArgs {
    path: String,
    sheet_name: String,
    columns: Vec<String>,
    rows: Vec<BTreeMap<String, Value>>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfileDbArgs {
    profile_id: String,
    db_name: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ProfileDbTableArgs {
    profile_id: String,
    db_name: String,
    table_name: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExecuteSqlArgs {
    profile_id: String,
    #[serde(default)]
    db_name: Option<String>,
    sql: String,
    #[serde(default)]
    limit: Option<u32>,
    #[serde(default)]
    query_id: Option<String>,
    #[serde(default)]
    timeout_sec: Option<u32>,
    #[serde(default)]
    skip_history: Option<bool>,
    #[serde(default)]
    session_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExplainSqlArgs {
    profile_id: String,
    db_name: String,
    sql: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AnalyzeSqlArgs {
    sql: String,
    db_type: DbEngineType,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct QueryIdArgs {
    query_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SetTxModeArgs {
    profile_id: String,
    manual: bool,
    #[serde(default)]
    session_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct FormatSqlArgs {
    sql: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExtractCursorArgs {
    sql: String,
    cursor_offset: usize,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExtractMarkdownArgs {
    content: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct OpenTextFileArgs {
    path: String,
    #[serde(default)]
    encoding_override: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SaveTextFileArgs {
    path: String,
    content: String,
    encoding: String,
    line_ending: String,
    with_bom: bool,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct DirPathArgs {
    dir_path: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct PathArgs {
    path: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SaveConsoleScratchArgs {
    file_name: String,
    content: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SearchObjectsArgs {
    profile_id: String,
    db_name: String,
    query: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportSqlDumpArgs {
    req: SqlDumpRequest,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct HistoryIdArgs {
    history_id: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ReadXlsxSheetArgs {
    path: String,
    #[serde(default)]
    sheet_name: Option<String>,
    #[serde(default)]
    max_rows: Option<usize>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct RunSqlFileArgs {
    profile_id: String,
    #[serde(default)]
    db_name: Option<String>,
    path: String,
    continue_on_error: bool,
    #[serde(default)]
    query_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct ExportQueryToFileArgs {
    profile_id: String,
    #[serde(default)]
    db_name: Option<String>,
    sql: String,
    format: String,
    path: String,
    #[serde(default)]
    sheet_name: Option<String>,
    #[serde(default)]
    query_id: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct CheckAppUpdateArgs {
    #[serde(default)]
    server_url: Option<String>,
    #[serde(default)]
    locale: Option<String>,
    #[serde(default)]
    trigger: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct OpenExternalUrlArgs {
    url: String,
}

fn default_true() -> bool {
    true
}

async fn dispatch_command(
    state: &Arc<AppState>,
    clients: &Arc<StdMutex<HashMap<String, ClientQueue>>>,
    client_id: &str,
    request_id: &str,
    cmd: &str,
    payload_json: &str,
) -> Result<Value, String> {
    match cmd {
        "get_workspace_info_cmd" => to_value(commands::get_workspace_info_cmd(state)),
        "save_console_scratch_cmd" => {
            let a: SaveConsoleScratchArgs = parse_args(payload_json)?;
            to_value(commands::save_console_scratch_cmd(state, a.file_name, a.content).await?)
        }
        "list_local_plugins_cmd" => to_value(commands::list_local_plugins_cmd(state).await?),
        "create_sample_plugin_cmd" => to_value(commands::create_sample_plugin_cmd(state).await?),
        "list_projects_cmd" => to_value(commands::list_projects_cmd(state)?),
        "save_project_cmd" => {
            let a: SaveProjectArgs = parse_args(payload_json)?;
            to_value(commands::save_project_cmd(state, a.draft)?)
        }
        "delete_project_cmd" => {
            let a: ProjectIdArgs = parse_args(payload_json)?;
            to_value(commands::delete_project_cmd(state, a.project_id)?)
        }
        "ensure_project_scripts_dir_cmd" => {
            let a: ProjectIdArgs = parse_args(payload_json)?;
            to_value(commands::ensure_project_scripts_dir_cmd(state, a.project_id)?)
        }
        "bind_project_root_dir_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                project_id: String,
                #[serde(default)]
                dir_path: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::bind_project_root_dir_cmd(
                state,
                a.project_id,
                a.dir_path,
            )?)
        }
        "assign_connection_project_cmd" => {
            let a: AssignConnProjectArgs = parse_args(payload_json)?;
            to_value(commands::assign_connection_project_cmd(
                state,
                a.profile_id,
                a.project_id,
            )?)
        }
        "list_connections" => to_value(commands::list_connections(state)?),
        "save_connection" => {
            let a: SaveConnectionArgs = parse_args(payload_json)?;
            to_value(commands::save_connection(state, a.draft, a.password).await?)
        }
        "set_profile_proxy_mode" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                use_server_proxy: bool,
                #[serde(default)]
                pacer_instance_id: Option<i64>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::set_profile_proxy_mode_cmd(
                    state,
                    a.profile_id,
                    a.use_server_proxy,
                    a.pacer_instance_id,
                )
                .await?,
            )
        }
        "delete_connection" => {
            let a: ProfileIdArgs = parse_args(payload_json)?;
            commands::delete_connection(state, a.profile_id).await?;
            Ok(Value::Null)
        }
        "test_connection_cmd" => {
            let a: ProfilePasswordArgs = parse_args(payload_json)?;
            to_value(commands::test_connection_cmd(state, a.profile_id, a.password).await?)
        }
        "disconnect_connection_cmd" => {
            let a: ProfileIdArgs = parse_args(payload_json)?;
            to_value(commands::disconnect_connection_cmd(state, a.profile_id).await?)
        }
        "list_active_connections_cmd" => {
            to_value(commands::list_active_connections_cmd(state).await?)
        }
        "test_connection_draft_cmd" => {
            let a: SaveConnectionArgs = parse_args(payload_json)?;
            to_value(commands::test_connection_draft_cmd(state, a.draft, a.password).await?)
        }
        "create_demo_sqlite_connection" => {
            let a: DemoSqliteArgs = parse_args(payload_json)?;
            to_value(commands::create_demo_sqlite_connection(state, a.project_id).await?)
        }
        "discover_dbeaver_cmd" => to_value(commands::discover_dbeaver_cmd().await),
        "import_dbeaver_path_cmd" => {
            let a: ImportDbeaverPathArgs = parse_args(payload_json)?;
            to_value(
                commands::import_dbeaver_path_cmd(state, a.path, a.include_passwords, a.project_id)
                    .await?,
            )
        }
        "import_dbeaver_text_cmd" => {
            let a: ImportDbeaverTextArgs = parse_args(payload_json)?;
            to_value(commands::import_dbeaver_text_cmd(state, a.text, a.project_id).await?)
        }
        "export_dbeaver_json_cmd" => {
            let a: ExportDbeaverJsonArgs = parse_args(payload_json)?;
            to_value(commands::export_dbeaver_json_cmd(state, a.profile_ids).await?)
        }
        "export_dbeaver_dbp_cmd" => {
            let a: ExportDbeaverDbpArgs = parse_args(payload_json)?;
            to_value(
                commands::export_dbeaver_dbp_cmd(state, a.path, a.include_passwords, a.profile_ids)
                    .await?,
            )
        }
        "export_dbeaver_folder_cmd" => {
            let a: ExportDbeaverFolderArgs = parse_args(payload_json)?;
            to_value(
                commands::export_dbeaver_folder_cmd(
                    state,
                    a.dir_path,
                    a.include_passwords,
                    a.profile_ids,
                )
                .await?,
            )
        }
        "export_connections_xlsx_cmd" => {
            let a: ExportConnectionsXlsxArgs = parse_args(payload_json)?;
            to_value(
                commands::export_connections_xlsx_cmd(
                    state,
                    a.path,
                    a.include_passwords,
                    a.profile_ids,
                )
                .await?,
            )
        }
        "export_rows_xlsx_cmd" => {
            let a: ExportRowsXlsxArgs = parse_args(payload_json)?;
            to_value(
                commands::export_rows_xlsx_cmd(state, a.path, a.sheet_name, a.columns, a.rows)
                    .await?,
            )
        }
        "list_databases_cmd" => {
            let a: ProfilePasswordArgs = parse_args(payload_json)?;
            to_value(commands::list_databases_cmd(state, a.profile_id, a.password).await?)
        }
        "list_databases_draft_cmd" => {
            let a: SaveConnectionArgs = parse_args(payload_json)?;
            to_value(commands::list_databases_draft_cmd(state, a.draft, a.password).await?)
        }
        "list_tables_cmd" => {
            let a: ProfileDbArgs = parse_args(payload_json)?;
            to_value(commands::list_tables_cmd(state, a.profile_id, a.db_name).await?)
        }
        "list_columns_cmd" => {
            let a: ProfileDbTableArgs = parse_args(payload_json)?;
            to_value(
                commands::list_columns_cmd(state, a.profile_id, a.db_name, a.table_name).await?,
            )
        }
        "list_indexes_cmd" => {
            let a: ProfileDbTableArgs = parse_args(payload_json)?;
            to_value(
                commands::list_indexes_cmd(state, a.profile_id, a.db_name, a.table_name).await?,
            )
        }
        "list_foreign_keys_cmd" => {
            let a: ProfileDbTableArgs = parse_args(payload_json)?;
            to_value(
                commands::list_foreign_keys_cmd(state, a.profile_id, a.db_name, a.table_name)
                    .await?,
            )
        }
        "list_routines_cmd" => {
            let a: ProfileDbArgs = parse_args(payload_json)?;
            to_value(commands::list_routines_cmd(state, a.profile_id, a.db_name).await?)
        }
        "get_table_ddl_cmd" => {
            let a: ProfileDbTableArgs = parse_args(payload_json)?;
            to_value(
                commands::get_table_ddl_cmd(state, a.profile_id, a.db_name, a.table_name).await?,
            )
        }
        "execute_sql_cmd" => {
            let a: ExecuteSqlArgs = parse_args(payload_json)?;
            let clients_c = Arc::clone(clients);
            let cid = client_id.to_string();
            let rid = request_id.to_string();
            let sink = EventSink::new(move |chunk| {
                let data = serde_json::to_value(chunk).map_err(|e| e.to_string())?;
                push_event_to_clients(
                    &clients_c,
                    Some(&cid),
                    "stream-event",
                    json!({ "id": rid, "channel": "query-chunk", "data": data }),
                    true,
                );
                Ok(())
            });
            to_value(
                commands::execute_sql_for_session_cmd(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.sql,
                    a.limit,
                    a.query_id,
                    a.timeout_sec,
                    a.skip_history,
                    sink,
                    a.session_id,
                )
                .await?,
            )
        }
        "run_sql_file_cmd" => {
            let a: RunSqlFileArgs = parse_args(payload_json)?;
            let clients_c = Arc::clone(clients);
            let cid = client_id.to_string();
            let rid = request_id.to_string();
            let sink = EventSink::new(move |progress| {
                let data = serde_json::to_value(progress).map_err(|e| e.to_string())?;
                push_event_to_clients(
                    &clients_c,
                    Some(&cid),
                    "stream-event",
                    json!({ "id": rid, "channel": "sql-file-progress", "data": data }),
                    true,
                );
                Ok(())
            });
            to_value(
                commands::run_sql_file_cmd(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.path,
                    a.continue_on_error,
                    a.query_id,
                    sink,
                )
                .await?,
            )
        }
        "export_query_to_file_cmd" => {
            let a: ExportQueryToFileArgs = parse_args(payload_json)?;
            let clients_c = Arc::clone(clients);
            let cid = client_id.to_string();
            let rid = request_id.to_string();
            let sink = EventSink::new(move |progress| {
                let data = serde_json::to_value(progress).map_err(|e| e.to_string())?;
                push_event_to_clients(
                    &clients_c,
                    Some(&cid),
                    "stream-event",
                    json!({ "id": rid, "channel": "query-export-progress", "data": data }),
                    true,
                );
                Ok(())
            });
            to_value(
                commands::export_query_to_file_cmd(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.sql,
                    a.format,
                    a.path,
                    a.sheet_name,
                    a.query_id,
                    sink,
                )
                .await?,
            )
        }
        "cancel_query_cmd" => {
            let a: QueryIdArgs = parse_args(payload_json)?;
            to_value(commands::cancel_query_cmd(state, a.query_id).await?)
        }
        "get_transaction_status_cmd" => {
            let a: ProfileIdArgs = parse_args(payload_json)?;
            to_value(
                commands::get_transaction_status_for_session_cmd(state, a.profile_id, a.session_id)
                    .await?,
            )
        }
        "set_transaction_mode_cmd" => {
            let a: SetTxModeArgs = parse_args(payload_json)?;
            to_value(
                commands::set_transaction_mode_for_session_cmd(
                    state,
                    a.profile_id,
                    a.manual,
                    a.session_id,
                )
                .await?,
            )
        }
        "commit_transaction_cmd" => {
            let a: ProfileIdArgs = parse_args(payload_json)?;
            to_value(
                commands::commit_transaction_for_session_cmd(state, a.profile_id, a.session_id)
                    .await?,
            )
        }
        "rollback_transaction_cmd" => {
            let a: ProfileIdArgs = parse_args(payload_json)?;
            to_value(
                commands::rollback_transaction_for_session_cmd(state, a.profile_id, a.session_id)
                    .await?,
            )
        }
        "explain_sql_cmd" => {
            let a: ExplainSqlArgs = parse_args(payload_json)?;
            to_value(commands::explain_sql_cmd(state, a.profile_id, a.db_name, a.sql).await?)
        }
        "analyze_sql_cmd" => {
            let a: AnalyzeSqlArgs = parse_args(payload_json)?;
            to_value(commands::analyze_sql_cmd(a.sql, a.db_type).await?)
        }
        "format_sql_cmd" => {
            let a: FormatSqlArgs = parse_args(payload_json)?;
            to_value(commands::format_sql_cmd(a.sql).await?)
        }
        "extract_statement_at_cursor_cmd" => {
            let a: ExtractCursorArgs = parse_args(payload_json)?;
            to_value(commands::extract_statement_at_cursor_cmd(a.sql, a.cursor_offset).await?)
        }
        "extract_markdown_sql_blocks_cmd" => {
            let a: ExtractMarkdownArgs = parse_args(payload_json)?;
            to_value(commands::extract_markdown_sql_blocks_cmd(a.content).await?)
        }
        "open_text_file_cmd" => {
            let a: OpenTextFileArgs = parse_args(payload_json)?;
            to_value(commands::open_text_file_cmd(state, a.path, a.encoding_override).await?)
        }
        "save_text_file_cmd" => {
            let a: SaveTextFileArgs = parse_args(payload_json)?;
            to_value(
                commands::save_text_file_cmd(
                    state,
                    a.path,
                    a.content,
                    a.encoding,
                    a.line_ending,
                    a.with_bom,
                )
                .await?,
            )
        }
        "list_workspace_files_cmd" => {
            let a: DirPathArgs = parse_args(payload_json)?;
            to_value(commands::list_workspace_files_cmd(state, a.dir_path).await?)
        }
        "create_workspace_file_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                parent_dir: String,
                file_name: String,
                #[serde(default)]
                initial_content: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::create_workspace_file_cmd(
                    state,
                    a.parent_dir,
                    a.file_name,
                    a.initial_content,
                )
                .await?,
            )
        }
        "create_workspace_dir_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                parent_dir: String,
                dir_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::create_workspace_dir_cmd(state, a.parent_dir, a.dir_name).await?)
        }
        "rename_workspace_entry_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                old_path: String,
                new_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::rename_workspace_entry_cmd(state, a.old_path, a.new_name).await?)
        }
        "duplicate_workspace_file_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                source_path: String,
                #[serde(default)]
                new_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::duplicate_workspace_file_cmd(state, a.source_path, a.new_name).await?,
            )
        }
        "delete_workspace_entry_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                target_path: String,
                #[serde(default)]
                recursive: Option<bool>,
            }
            let a: A = parse_args(payload_json)?;
            commands::delete_workspace_entry_cmd(state, a.target_path, a.recursive).await?;
            Ok(Value::Null)
        }
        "create_demo_markdown_file_cmd" => {
            to_value(commands::create_demo_markdown_file_cmd(state).await?)
        }
        "reveal_in_explorer_cmd" => {
            let a: PathArgs = parse_args(payload_json)?;
            commands::reveal_in_explorer_cmd(state, a.path).await?;
            Ok(Value::Null)
        }
        "list_query_history_cmd" => to_value(commands::list_query_history_cmd(state)?),
        "toggle_history_pin_cmd" => {
            let a: HistoryIdArgs = parse_args(payload_json)?;
            to_value(commands::toggle_history_pin_cmd(state, a.history_id).await?)
        }
        "delete_history_entry_cmd" => {
            let a: HistoryIdArgs = parse_args(payload_json)?;
            to_value(commands::delete_history_entry_cmd(state, a.history_id).await?)
        }
        "list_extensions_cmd" => to_value(commands::list_extensions_cmd(state)),
        "search_objects_cmd" => {
            let a: SearchObjectsArgs = parse_args(payload_json)?;
            to_value(
                commands::search_objects_cmd(state, a.profile_id, a.db_name, a.query).await?,
            )
        }
        "export_sql_dump_cmd" => {
            let a: ExportSqlDumpArgs = parse_args(payload_json)?;
            to_value(commands::export_sql_dump_cmd(state, a.req).await?)
        }
        "read_xlsx_sheet_cmd" => {
            let a: ReadXlsxSheetArgs = parse_args(payload_json)?;
            to_value(
                commands::read_xlsx_sheet_cmd(state, a.path, a.sheet_name, a.max_rows).await?,
            )
        }
        "check_app_update_cmd" => {
            let a: CheckAppUpdateArgs = parse_args(payload_json)?;
            to_value(
                commands::check_app_update_cmd(state, a.server_url, a.locale, a.trigger).await?,
            )
        }
        "open_external_url_cmd" => {
            let a: OpenExternalUrlArgs = parse_args(payload_json)?;
            commands::open_external_url_cmd(a.url).await?;
            Ok(Value::Null)
        }
        "local_drivers_overview" => {
            to_value(commands::local_drivers_overview_cmd(state).await?)
        }
        "local_drivers_rescan" => to_value(commands::local_drivers_rescan_cmd(state).await?),
        "local_drivers_set_config" => {
            #[derive(Deserialize, Default)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                drivers_dir: Option<String>,
                #[serde(default)]
                custom_java_home: Option<String>,
            }
            let a: A = parse_args(payload_json).unwrap_or_default();
            to_value(
                commands::local_drivers_set_config_cmd(state, a.drivers_dir, a.custom_java_home)
                    .await?,
            )
        }
        "local_drivers_import_jar" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                source_path: String,
                #[serde(default)]
                db_type: Option<String>,
                #[serde(default)]
                driver_class_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::local_drivers_import_jar_cmd(
                    state,
                    a.source_path,
                    a.db_type,
                    a.driver_class_name,
                )
                .await?,
            )
        }
        "local_drivers_delete_jar" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                file_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::local_drivers_delete_jar_cmd(state, a.file_name).await?)
        }
        "local_drivers_bind_engine" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                db_type: String,
                mode: String,
                #[serde(default)]
                jar_file_name: Option<String>,
                #[serde(default)]
                driver_class_name: Option<String>,
                #[serde(default)]
                odbc_driver_name: Option<String>,
                #[serde(default)]
                odbc_connection_string: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::local_drivers_bind_engine_cmd(
                    state,
                    a.db_type,
                    a.mode,
                    a.jar_file_name,
                    a.driver_class_name,
                    a.odbc_driver_name,
                    a.odbc_connection_string,
                )
                .await?,
            )
        }
        "local_drivers_test" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                db_type: String,
                mode: String,
                #[serde(default)]
                jar_file_name: Option<String>,
                #[serde(default)]
                driver_class_name: Option<String>,
                #[serde(default)]
                odbc_driver_name: Option<String>,
                #[serde(default)]
                odbc_connection_string: Option<String>,
                #[serde(default)]
                jdbc_url: Option<String>,
                #[serde(default)]
                username: Option<String>,
                #[serde(default)]
                password: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                commands::local_drivers_test_cmd(
                    state,
                    a.db_type,
                    a.mode,
                    a.jar_file_name,
                    a.driver_class_name,
                    a.odbc_driver_name,
                    a.odbc_connection_string,
                    a.jdbc_url,
                    a.username,
                    a.password,
                )
                .await?,
            )
        }
        "local_drivers_open_dir" => to_value(commands::local_drivers_open_dir_cmd(state).await?),
        "pick_local_drivers_dir" => Err(
            "当前运行环境不支持直接拉起桌面目录选择框，请通过平台文件选择器选取目录".to_string(),
        ),
        #[cfg(feature = "pacer-extension")]
        "pacer_probe_server_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                server_url: String,
                #[serde(default)]
                allow_insecure_lan_http: bool,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_probe_server_cmd(
                    a.server_url,
                    a.allow_insecure_lan_http,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_get_session_cmd" => {
            #[derive(Deserialize, Default)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                verify_remote: bool,
            }
            let a: A = parse_args(payload_json).unwrap_or_default();
            to_value(crate::pacer_server::pacer_get_session_cmd(state, a.verify_remote).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_send_sms_code_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                server_url: String,
                #[serde(default)]
                allow_insecure_lan_http: bool,
                #[serde(default)]
                tenant_id: Option<String>,
                phone: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_send_sms_code_cmd(
                    a.server_url,
                    a.allow_insecure_lan_http,
                    a.tenant_id,
                    a.phone,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_login_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: crate::pacer_server::PacerLoginInput,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_login_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_qr_generate_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                server_url: String,
                #[serde(default)]
                allow_insecure_lan_http: bool,
                #[serde(default)]
                tenant_id: Option<String>,
                channel: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_qr_generate_cmd(
                    a.server_url,
                    a.allow_insecure_lan_http,
                    a.tenant_id,
                    a.channel,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_qr_poll_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                server_url: String,
                #[serde(default)]
                allow_insecure_lan_http: bool,
                #[serde(default)]
                tenant_id: Option<String>,
                qr_key: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_qr_poll_cmd(
                    state,
                    a.server_url,
                    a.allow_insecure_lan_http,
                    a.tenant_id,
                    a.qr_key,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_logout_cmd" => to_value(crate::pacer_server::pacer_logout_cmd(state).await?),
        #[cfg(feature = "pacer-extension")]
        "pacer_sync_instances_cmd" => {
            to_value(crate::pacer_server::pacer_sync_instances_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_audit_check_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                sql: String,
                #[serde(default)]
                db_type: Option<String>,
                #[serde(default)]
                env: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_audit_check_cmd(state, a.sql, a.db_type, a.env).await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_dry_run_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
                #[serde(default)]
                db_name: Option<String>,
                sql_text: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_dry_run_cmd(state, a.instance_id, a.db_name, a.sql_text)
                    .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_preview_workflow_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
                #[serde(default)]
                ticket_type: Option<String>,
                #[serde(default)]
                expected_rows: Option<i64>,
                #[serde(default)]
                sql_snippet: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_preview_workflow_cmd(
                    state,
                    a.instance_id,
                    a.ticket_type,
                    a.expected_rows,
                    a.sql_snippet,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_submit_ticket_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: pacer_client::SubmitTicketRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_submit_ticket_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_ticket_workbench_cmd" => {
            #[derive(Deserialize, Default)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                page: Option<u32>,
                #[serde(default)]
                size: Option<u32>,
                #[serde(default)]
                scope: Option<String>,
                #[serde(default)]
                status: Option<String>,
                #[serde(default)]
                instance_id: Option<i64>,
                #[serde(default)]
                keyword: Option<String>,
            }
            let a: A = parse_args(payload_json).unwrap_or_default();
            to_value(
                crate::pacer_server::pacer_ticket_workbench_cmd(
                    state,
                    a.page,
                    a.size,
                    a.scope,
                    a.status,
                    a.instance_id,
                    a.keyword,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_pending_approvals_cmd" => {
            to_value(crate::pacer_server::pacer_pending_approvals_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_ticket_detail_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                ticket_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_ticket_detail_cmd(state, a.ticket_id).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_ticket_progress_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                ticket_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_ticket_progress_cmd(state, a.ticket_id).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_ticket_action_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: crate::pacer_server::PacerTicketActionInput,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_ticket_action_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_list_sessions_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_list_sessions_cmd(state, a.instance_id).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_kill_session_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
                process_id: i64,
            }
            let a: A = parse_args(payload_json)?;
            crate::pacer_server::pacer_kill_session_cmd(state, a.instance_id, a.process_id).await?;
            Ok(Value::Null)
        }
        "toggle_local_plugin_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                plugin_id: String,
                enabled: bool,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::toggle_local_plugin_cmd(state, a.plugin_id, a.enabled).await?)
        }
        "save_governance_plugin_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                manifest: commands::LocalPluginManifest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::save_governance_plugin_cmd(state, a.manifest).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_get_client_prefs_cmd" => {
            to_value(crate::pacer_server::pacer_get_client_prefs_cmd(state)?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_save_client_prefs_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                prefs: crate::pacer_server::PacerClientPrefsDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_save_client_prefs_cmd(state, a.prefs)?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_get_non_prod_policy_cmd" => {
            to_value(crate::pacer_server::pacer_get_non_prod_policy_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_update_non_prod_policy_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                policy: pacer_client::NonProdGovernancePolicyDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_update_non_prod_policy_cmd(state, a.policy).await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_record_change_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: pacer_client::ClientChangeRecordRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_record_change_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_custom_plugin_invoke_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: crate::pacer_server::CustomPluginInvokeInput,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_custom_plugin_invoke_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_list_server_drivers" => {
            to_value(crate::pacer_server::pacer_list_server_drivers_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_reload_server_drivers" => {
            to_value(crate::pacer_server::pacer_reload_server_drivers_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_upload_server_driver" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                file_path: String,
                #[serde(default)]
                db_type: Option<String>,
                #[serde(default)]
                driver_class_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_upload_server_driver_cmd(
                    state,
                    a.file_path,
                    a.db_type,
                    a.driver_class_name,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_bind_server_driver" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                db_type: String,
                #[serde(default)]
                jar_file_name: Option<String>,
                #[serde(default)]
                driver_class_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_bind_server_driver_cmd(
                    state,
                    a.db_type,
                    a.jar_file_name,
                    a.driver_class_name,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_delete_server_driver" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                file_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_delete_server_driver_cmd(state, a.file_name).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_test_server_driver" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                db_type: String,
                #[serde(default)]
                jdbc_url: Option<String>,
                #[serde(default)]
                username: Option<String>,
                #[serde(default)]
                password: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_test_server_driver_cmd(
                    state,
                    a.db_type,
                    a.jdbc_url,
                    a.username,
                    a.password,
                )
                .await?,
            )
        }
        "mcp_get_status" => to_value(commands::mcp_get_status_cmd(state).await?),
        "mcp_save_config" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                config: commands::McpServerConfigDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::mcp_save_config_cmd(state, a.config).await?)
        }
        "mcp_start_server" => to_value(commands::mcp_start_server_cmd(state).await?),
        "mcp_stop_server" => to_value(commands::mcp_stop_server_cmd(state).await?),
        "mcp_regenerate_token" => to_value(commands::mcp_regenerate_token_cmd(state).await?),
        "mcp_evaluate_sql" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                sql: String,
                db_type: String,
                #[serde(default)]
                env: Option<String>,
                #[serde(default)]
                read_only: Option<bool>,
                #[serde(default)]
                policy: Option<commands::McpPolicyConfigDto>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::mcp_evaluate_sql_cmd(
                state,
                a.sql,
                a.db_type,
                a.env,
                a.read_only,
                a.policy,
            )?)
        }
        "mcp_list_audit_logs" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                limit: Option<usize>,
                #[serde(default)]
                decision: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::mcp_list_audit_logs_cmd(state, a.limit, a.decision)?)
        }
        "mcp_clear_audit_logs" => to_value(commands::mcp_clear_audit_logs_cmd(state)?),
        "mcp_apply_preset" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                preset: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(commands::mcp_apply_preset_cmd(state, a.preset).await?)
        }
        "export_pacer_bundle_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                path: String,
                #[serde(default)]
                include_passwords: Option<bool>,
                #[serde(default)]
                passphrase: Option<String>,
                #[serde(default)]
                profile_ids: Option<Vec<String>>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::cloud_backup::export_pacer_bundle_cmd(
                    state,
                    a.path,
                    a.include_passwords,
                    a.passphrase,
                    a.profile_ids,
                )
                .await?,
            )
        }
        "inspect_pacer_bundle_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                path: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::cloud_backup::inspect_pacer_bundle_cmd(state, a.path).await?)
        }
        "import_pacer_bundle_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                path: String,
                #[serde(default)]
                passphrase: Option<String>,
                #[serde(default)]
                merge_mode: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::cloud_backup::import_pacer_bundle_cmd(
                    state,
                    a.path,
                    a.passphrase,
                    a.merge_mode,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_cloud_backup_meta_cmd" => {
            to_value(crate::cloud_backup::pacer_cloud_backup_meta_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_cloud_backup_upload_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                passphrase: Option<String>,
                #[serde(default)]
                include_passwords: Option<bool>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::cloud_backup::pacer_cloud_backup_upload_cmd(
                    state,
                    a.passphrase,
                    a.include_passwords,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_cloud_backup_restore_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                passphrase: Option<String>,
                #[serde(default)]
                merge_mode: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::cloud_backup::pacer_cloud_backup_restore_cmd(
                    state,
                    a.passphrase,
                    a.merge_mode,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_cloud_backup_delete_cmd" => {
            to_value(crate::cloud_backup::pacer_cloud_backup_delete_cmd(state).await?)
        }
        "vault_lock_now" => to_value(crate::studio_features::vault_lock_now_cmd(state).await),
        #[cfg(feature = "pacer-extension")]
        "pacer_get_mdm_policy" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                refresh_remote: Option<bool>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_get_mdm_policy_cmd(
                    state,
                    a.refresh_remote.unwrap_or(false),
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_managed_list_instances" => {
            to_value(crate::pacer_server::pacer_managed_list_instances_cmd(state).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_managed_list_databases" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_managed_list_databases_cmd(state, a.instance_id)
                    .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_managed_list_tables" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
                db_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_managed_list_tables_cmd(
                    state,
                    a.instance_id,
                    a.db_name,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_managed_get_columns" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                instance_id: i64,
                db_name: String,
                table_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::pacer_server::pacer_managed_get_columns_cmd(
                    state,
                    a.instance_id,
                    a.db_name,
                    a.table_name,
                )
                .await?,
            )
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_managed_execute_query" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: pacer_client::ManagedQueryRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_managed_execute_query_cmd(state, a.req).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_sync_audit_to_server" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                limit: Option<u32>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_sync_audit_to_server_cmd(state, a.limit).await?)
        }
        #[cfg(feature = "pacer-extension")]
        "pacer_forward_prod_ticket" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                req: crate::pacer_server::ForwardProdTicketInput,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::pacer_server::pacer_forward_prod_ticket_cmd(state, a.req).await?)
        }
        "find_in_database_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::FindInDatabaseRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::find_in_database(state, a.request).await?)
        }
        "whole_db_schema_diff_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::WholeDbSchemaDiffRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::whole_db_schema_diff(state, a.request).await?)
        }
        "streaming_data_diff_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::StreamingDataDiffRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::streaming_data_diff(state, a.request).await?)
        }
        "mock_data_insert_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::MockDataInsertRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::mock_data_insert(state, a.request).await?)
        }
        "list_db_users_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::list_db_users(state, a.profile_id).await?)
        }
        "execute_db_privilege_sql_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                statements: Vec<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::execute_db_privilege_sql(state, a.profile_id, a.statements)
                    .await?,
            )
        }
        "list_db_objects_extra_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::list_db_objects_extra(state, a.profile_id, a.db_name).await?)
        }
        "git_workspace_status_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                dir_path: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::git_workspace_status(state, a.dir_path).await?)
        }
        "git_workspace_diff_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                dir_path: String,
                #[serde(default)]
                file_path: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::git_workspace_diff(state, a.dir_path, a.file_path).await?)
        }
        "git_workspace_commit_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                dir_path: String,
                message: String,
                #[serde(default)]
                files: Option<Vec<String>>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::git_workspace_commit(state, a.dir_path, a.message, a.files)
                    .await?,
            )
        }
        "automation_list_tasks_cmd" => {
            to_value(crate::studio_power::automation_list_tasks(state).await?)
        }
        "automation_save_task_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                task: crate::studio_power::AutomationTaskDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::automation_save_task(state, a.task).await?)
        }
        "automation_delete_task_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                task_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::automation_delete_task(state, a.task_id).await?)
        }
        "automation_run_task_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                task_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::automation_run_task(state, a.task_id).await?)
        }
        "enhanced_sql_dump_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::EnhancedSqlDumpRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::enhanced_sql_dump(state, a.request).await?)
        }
        "enhanced_sql_restore_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::EnhancedSqlRestoreRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::enhanced_sql_restore(state, a.request).await?)
        }
        "server_monitor_snapshot_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::server_monitor_snapshot(state, a.profile_id).await?)
        }
        "mongo_list_collections_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::mongo_list_collections(state, a.profile_id, a.db_name).await?)
        }
        "mongo_find_documents_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::MongoFindRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::mongo_find_documents(state, a.request).await?)
        }
        "mongo_mutate_document_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::MongoMutateRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::mongo_mutate_document(state, a.request).await?)
        }
        "mongo_aggregate_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                collection: String,
                pipeline_json: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::mongo_aggregate(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.collection,
                    a.pipeline_json,
                )
                .await?,
            )
        }
        "mongo_list_indexes_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                collection: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::mongo_list_indexes(state, a.profile_id, a.db_name, a.collection)
                    .await?,
            )
        }
        "duckdb_query_local_file_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                file_path: String,
                sql: String,
                #[serde(default)]
                limit: Option<usize>,
                #[serde(default)]
                export_path: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::duckdb_query_local_file_with_export(
                    state,
                    a.file_path,
                    a.sql,
                    a.limit,
                    a.export_path,
                )
                .await?,
            )
        }
        "es_query_endpoint_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                method: String,
                path: String,
                #[serde(default)]
                body_json: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::es_query_endpoint(
                    state,
                    a.profile_id,
                    a.method,
                    a.path,
                    a.body_json,
                )
                .await?,
            )
        }
        "parse_local_ssh_config_cmd" => {
            to_value(crate::studio_power::parse_local_ssh_config().await?)
        }
        "read_large_file_slice_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                path: String,
                offset_bytes: u64,
                #[serde(default)]
                max_bytes: Option<usize>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::read_large_file_slice(state, a.path, a.offset_bytes, a.max_bytes)
                    .await?,
            )
        }
        "ai_sql_assist_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::AiSqlAssistRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::ai_sql_assist(a.request).await?)
        }
        "open_detached_editor_window_cmd" => Ok(serde_json::json!(false)),
        "automation_list_logs_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                task_id: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::automation_list_logs(state, a.task_id).await?)
        }
        "automation_test_webhook_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                webhook_url: String,
                webhook_kind: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::automation_test_webhook(a.webhook_url, a.webhook_kind).await?,
            )
        }
        "list_downloadable_jdbc_drivers_cmd" => {
            to_value(crate::studio_power::list_downloadable_jdbc_drivers(state).await?)
        }
        "download_official_jdbc_driver_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                driver_key: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::download_official_jdbc_driver(state, a.driver_key).await?,
            )
        }
        "duckdb_query_multi_files_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                file_paths: Vec<String>,
                sql: String,
                #[serde(default)]
                limit: Option<usize>,
                #[serde(default)]
                export_path: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::duckdb_query_multi_files_with_export(
                    state,
                    a.file_paths,
                    a.sql,
                    a.limit,
                    a.export_path,
                )
                .await?,
            )
        }
        "mongo_gridfs_list_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                #[serde(default)]
                bucket: Option<String>,
                #[serde(default)]
                limit: Option<u32>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::mongo_gridfs_list(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.bucket,
                    a.limit,
                )
                .await?,
            )
        }
        "mongo_watch_changes_poll_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                #[serde(default)]
                collection: Option<String>,
                #[serde(default)]
                limit: Option<u32>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::mongo_watch_changes_poll(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.collection,
                    a.limit,
                )
                .await?,
            )
        }
        "generate_cloud_auth_token_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::studio_power::CloudAuthTokenRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::studio_power::generate_cloud_auth_token(a.request).await?)
        }
        "profile_sql_execution_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                sql: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::profile_sql_execution(state, a.profile_id, a.db_name, a.sql)
                    .await?,
            )
        }
        "advise_sql_indexes_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                sql: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::advise_sql_indexes(state, a.profile_id, a.db_name, a.sql)
                    .await?,
            )
        }
        "inspect_olap_cluster_metadata_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                #[serde(default)]
                db_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::studio_power::inspect_olap_cluster_metadata(state, a.profile_id, a.db_name)
                    .await?,
            )
        }
        "list_console_sessions_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                #[serde(default)]
                profile_id: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::datagrip_power::list_console_sessions(state, a.profile_id).await?)
        }
        "close_console_session_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                session_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::close_console_session(state, a.profile_id, a.session_id)
                    .await?,
            )
        }
        "set_session_search_path_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                schemas: Vec<String>,
                #[serde(default)]
                session_id: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::set_session_search_path(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.schemas,
                    a.session_id,
                )
                .await?,
            )
        }
        "explain_visual_plan_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                sql: String,
                #[serde(default)]
                analyze: bool,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::explain_visual_plan(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.sql,
                    a.analyze,
                )
                .await?,
            )
        }
        "find_database_object_usages_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                target_name: String,
                #[serde(default)]
                parent_table: Option<String>,
                #[serde(default)]
                workspace_dir: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::find_database_object_usages(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.target_name,
                    a.parent_table,
                    a.workspace_dir,
                )
                .await?,
            )
        }
        "preview_safe_rename_refactor_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                target_kind: String,
                table_name: String,
                old_name: String,
                new_name: String,
                #[serde(default)]
                workspace_dir: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::preview_safe_rename_refactor(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.target_kind,
                    a.table_name,
                    a.old_name,
                    a.new_name,
                    a.workspace_dir,
                )
                .await?,
            )
        }
        "load_schema_cache_snapshot_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::load_schema_cache_snapshot(state, a.profile_id).await?,
            )
        }
        "save_schema_cache_snapshot_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                snapshot: crate::datagrip_power::SchemaCacheSnapshotDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::datagrip_power::save_schema_cache_snapshot(state, a.snapshot).await?)
        }
        "run_large_sql_script_stream_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                file_path: String,
                #[serde(default)]
                continue_on_error: bool,
                #[serde(default)]
                session_id: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::datagrip_power::run_large_sql_script_stream(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.file_path,
                    a.continue_on_error,
                    a.session_id,
                )
                .await?,
            )
        }
        "profile_table_data_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                sql_or_table: String,
                #[serde(default)]
                is_table: Option<bool>,
                #[serde(default)]
                sample_limit: Option<usize>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::profile_table_data(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.sql_or_table,
                    a.is_table.unwrap_or(true),
                    a.sample_limit.unwrap_or(5000),
                )
                .await?,
            )
        }
        "analyze_lock_blocking_tree_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::analyze_lock_blocking_tree(state, a.profile_id).await?,
            )
        }
        "execute_cross_instance_federated_sql_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                sources: Vec<crate::competitor_power::FederationSourceSpecDto>,
                federated_sql: String,
                #[serde(default)]
                limit: Option<usize>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::execute_cross_instance_federated_sql(
                    state,
                    a.sources,
                    a.federated_sql,
                    a.limit.unwrap_or(1000),
                )
                .await?,
            )
        }
        "assess_sql_migration_compatibility_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                source_dialect: String,
                target_dialect: String,
                sql_or_ddl_batch: String,
                #[serde(default)]
                profile_id: Option<String>,
                #[serde(default)]
                db_name: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::assess_sql_migration_compatibility(
                    state,
                    a.source_dialect,
                    a.target_dialect,
                    a.sql_or_ddl_batch,
                    a.profile_id,
                    a.db_name,
                )
                .await?,
            )
        }
        "seed_multi_table_fk_data_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                db_name: String,
                tables: Vec<crate::competitor_power::MultiTableSeedTableSpecDto>,
                #[serde(default)]
                rows_per_root: Option<usize>,
                #[serde(default)]
                distribution: Option<String>,
                #[serde(default)]
                dry_run: Option<bool>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::seed_multi_table_fk_data(
                    state,
                    a.profile_id,
                    a.db_name,
                    a.tables,
                    a.rows_per_root.unwrap_or(50),
                    a.distribution.unwrap_or_else(|| "pareto".to_string()),
                    a.dry_run.unwrap_or(false),
                )
                .await?,
            )
        }
        "query_serverless_or_remote_lakehouse_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::competitor_power::ServerlessOrRemoteParquetRequest,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::query_serverless_or_remote_lakehouse(state, a.request)
                    .await?,
            )
        }
        "redis_inspect_cluster_and_memory_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                profile_id: String,
                #[serde(default)]
                db_index: Option<u32>,
                #[serde(default)]
                sample_keys: Option<usize>,
                #[serde(default)]
                publish_channel: Option<String>,
                #[serde(default)]
                publish_message: Option<String>,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::competitor_power::redis_inspect_cluster_and_memory(
                    state,
                    a.profile_id,
                    a.db_index.unwrap_or(0),
                    a.sample_keys.unwrap_or(300),
                    a.publish_channel,
                    a.publish_message,
                )
                .await?,
            )
        }
        other => Box::pin(dispatch_flagship_tier_command(state, other, payload_json)).await,
    }
}

async fn dispatch_flagship_tier_command(
    state: &AppState,
    cmd: &str,
    payload_json: &str,
) -> Result<Value, String> {
    match cmd {
        "related_rows_drill_down_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::RelatedRowsDrillRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::related_rows_drill_down(state, a.request).await?)
        }
        "decode_binary_payload_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::BinaryPayloadDecodeRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::decode_binary_payload(a.request))
        }
        "routine_debug_step_run_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::RoutineDebugRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::routine_debug_step_run(state, a.request).await?)
        }
        "workspace_git_exec_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::WorkspaceGitRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::workspace_git_exec(state, a.request).await?)
        }
        "mpp_lake_stream_inspect_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::MppLakeStreamRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::mpp_lake_stream_inspect(state, a.request).await?)
        }
        "parallel_chunked_backup_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::ParallelBackupRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::parallel_chunked_backup(state, a.request).await?)
        }
        "selective_table_restore_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::SelectiveRestoreRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::selective_table_restore(state, a.request).await?)
        }
        "notebook_execute_pipeline_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::NotebookPipelineRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::ultimate_parity::notebook_execute_pipeline(state, a.request).await?)
        }
        "automation_catch_up_missed_runs_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::ultimate_parity::AutomationCatchUpRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::ultimate_parity::automation_catch_up_missed_runs(state, a.request).await?,
            )
        }
        "vector_semantic_explore_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::VectorSemanticExploreRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::vector_semantic_explore(state, a.request).await?)
        }
        "cloud_tunnel_manage_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::CloudTunnelRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::cloud_tunnel_manage(state, a.request).await?)
        }
        "routine_debug_session_action_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::RoutineDebugSessionActionRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::routine_debug_session_action(state, a.request).await?)
        }
        "streaming_volume_backup_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::StreamingVolumeBackupRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::streaming_volume_backup(state, a.request).await?)
        }
        "streaming_volume_restore_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::StreamingVolumeRestoreRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::streaming_volume_restore(state, a.request).await?)
        }
        "graph_and_clickhouse_ops_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::GraphAndClickhouseRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::graph_and_clickhouse_ops(state, a.request).await?)
        }
        "analyze_column_lineage_local_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::nextgen_parity::LocalColumnLineageRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::analyze_column_lineage_local(a.request)?)
        }
        "set_tray_resident_policy_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                keep_in_tray: bool,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::nextgen_parity::set_tray_resident_policy(state, a.keep_in_tray).await?)
        }
        "get_tray_resident_status_cmd" => {
            to_value(crate::nextgen_parity::get_tray_resident_status(state).await?)
        }
        "discover_competitor_configs_cmd" => {
            to_value(crate::omni_flagship::discover_competitor_configs(state).await?)
        }
        "import_competitor_connections_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::CompetitorImportRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::import_competitor_connections(state, a.request).await?)
        }
        "generate_modify_table_alter_ddl_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::VisualModifyTableRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::generate_modify_table_alter_ddl(a.request)?)
        }
        "generate_database_dictionary_doc_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::DataDictionaryExportRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                crate::omni_flagship::generate_database_dictionary_doc(state, a.request).await?,
            )
        }
        "cross_db_table_data_sync_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::CrossDbTableSyncRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::cross_db_table_data_sync(state, a.request).await?)
        }
        "run_sql_unit_test_suite_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::StudioSqlUnitTestSuiteRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::run_sql_unit_test_suite(state, a.request).await?)
        }
        "export_sql_lint_sarif_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::StudioSarifExportRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::export_sql_lint_sarif(state, a.request)?)
        }
        "lookup_fk_candidate_rows_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::FkLookupRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::lookup_fk_candidate_rows(state, a.request).await?)
        }
        "logical_shard_query_studio_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::omni_flagship::StudioLogicalShardQueryRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::omni_flagship::logical_shard_query_studio(state, a.request).await?)
        }
        other => Box::pin(dispatch_zenith_tier_command(state, other, payload_json)).await,
    }
}

async fn dispatch_zenith_tier_command(
    state: &AppState,
    cmd: &str,
    payload_json: &str,
) -> Result<Value, String> {
    match cmd {
        "inspect_object_quick_doc_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::ObjectQuickDocRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::inspect_object_quick_doc(
                    state, a.request,
                ))
                .await?,
            )
        }
        "parse_sql_structure_outline_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::SqlStructureOutlineRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::zenith_excellence::parse_sql_structure_outline(a.request)?)
        }
        "build_surgical_json_path_update_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::SurgicalJsonPathUpdateRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::zenith_excellence::build_surgical_json_path_update(
                a.request,
            )?)
        }
        "tail_table_live_changes_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::LiveTableTailRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::tail_table_live_changes(
                    state, a.request,
                ))
                .await?,
            )
        }
        "clean_and_preview_import_data_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::DirtyImportCleanRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::clean_and_preview_import_data(
                    state, a.request,
                ))
                .await?,
            )
        }
        "simulate_pg_rls_policy_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::PgRlsPolicySimRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::simulate_pg_rls_policy(
                    state, a.request,
                ))
                .await?,
            )
        }
        "detect_plan_regression_studio_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::StudioPlanRegressionRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::detect_plan_regression_studio(
                    state, a.request,
                ))
                .await?,
            )
        }
        "evaluate_custom_policy_dsl_studio_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::StudioPolicyDslEvalRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(crate::zenith_excellence::evaluate_custom_policy_dsl_studio(
                a.request,
            )?)
        }
        "export_redacted_diagnostic_bundle_cmd" => {
            #[derive(Deserialize)]
            #[serde(rename_all = "camelCase")]
            struct A {
                request: crate::zenith_excellence::DiagnosticBundleExportRequestDto,
            }
            let a: A = parse_args(payload_json)?;
            to_value(
                Box::pin(crate::zenith_excellence::export_redacted_diagnostic_bundle(
                    state, a.request,
                ))
                .await?,
            )
        }
        other => Err(format!("未知原生命令: {other}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use uuid::Uuid;

    #[test]
    fn test_bridge_runtime_demo_sqlite_async_streaming_and_approvals() {
        let base = std::env::temp_dir().join(format!("pacer_ohos_bridge_{}", Uuid::new_v4()));
        let exports = base.join("exports");
        let cache = base.join("cache");
        let _ = std::fs::remove_dir_all(&base);

        let rt = BridgeRuntime::new(base.clone(), exports, cache).expect("bridge runtime init");
        rt.register_client("main");

        // 1. Create Demo SQLite connection via sync invocation
        let demo_raw = rt.invoke_command_sync("main", "create_demo_sqlite_connection", "{}");
        let demo_val: Value = serde_json::from_str(&demo_raw).unwrap();
        assert_eq!(demo_val["ok"], json!(true), "demo create failed: {demo_raw}");
        let profile_id = demo_val["data"]["id"].as_str().unwrap().to_string();

        // 2. Execute SQL via non-blocking start_command and verify chunk + cmd-result order
        let req_id = "req-sql-1";
        let args = json!({
            "profileId": profile_id,
            "dbName": "main",
            "sql": "SELECT id, full_name FROM customers ORDER BY id LIMIT 5;",
            "limit": 100
        })
        .to_string();
        rt.start_command("main", req_id, "execute_sql_cmd", &args);

        let mut all_events = Vec::new();
        for _ in 0..100 {
            let polled: Vec<BridgeEvent> =
                serde_json::from_str(&rt.poll_events_for("main")).unwrap();
            let got_done = polled.iter().any(|e| {
                e.event_type == "cmd-result" && e.payload["id"].as_str() == Some(req_id)
            });
            all_events.extend(polled);
            if got_done {
                break;
            }
            std::thread::sleep(Duration::from_millis(20));
        }

        let stream_pos = all_events
            .iter()
            .position(|e| {
                e.event_type == "stream-event"
                    && e.payload["id"].as_str() == Some(req_id)
                    && e.payload["channel"].as_str() == Some("query-chunk")
            })
            .expect("expected at least one query-chunk stream event");
        let done_pos = all_events
            .iter()
            .position(|e| {
                e.event_type == "cmd-result" && e.payload["id"].as_str() == Some(req_id)
            })
            .expect("expected cmd-result event");
        assert!(
            stream_pos < done_pos,
            "stream chunks must arrive strictly before cmd-result"
        );
        assert_eq!(all_events[done_pos].payload["ok"], json!(true));
        assert!(
            all_events[done_pos].payload["data"]["totalRows"]
                .as_u64()
                .unwrap_or(0)
                > 0
        );

        // 3. Approve an external staged file and read/save via runtime commands
        let staged = base.join("cache").join("sample.sql");
        std::fs::write(&staged, "SELECT 42 AS answer;\n").unwrap();
        let approved = rt
            .approve_external_path("openTextFile", &staged.to_string_lossy())
            .expect("approve staged file");
        let opened_raw = rt.invoke_command_sync(
            "main",
            "open_text_file_cmd",
            &json!({ "path": approved }).to_string(),
        );
        let opened: Value = serde_json::from_str(&opened_raw).unwrap();
        assert_eq!(opened["ok"], json!(true));
        assert!(opened["data"]["content"]
            .as_str()
            .unwrap()
            .contains("SELECT 42"));

        // 4. Reject protected storage files in approve_external_path
        let cred = base.join("credentials.dat");
        std::fs::write(&cred, b"secret").unwrap();
        assert!(rt
            .approve_external_path("openTextFile", &cred.to_string_lossy())
            .is_err());

        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn test_bridge_runtime_zenith_tier_dispatch() {
        let base = std::env::temp_dir().join(format!("pacer_zenith_bridge_{}", Uuid::new_v4()));
        let exports = base.join("exports");
        let cache = base.join("cache");
        let _ = std::fs::remove_dir_all(&base);

        let rt = BridgeRuntime::new(base.clone(), exports, cache).expect("bridge runtime init");
        rt.register_client("main");

        let outline_raw = rt.invoke_command_sync(
            "main",
            "parse_sql_structure_outline_cmd",
            &json!({
                "request": {
                    "sql": "WITH a AS (SELECT id FROM orders) SELECT * FROM a;",
                    "dialect": "mysql"
                }
            })
            .to_string(),
        );
        let outline: Value = serde_json::from_str(&outline_raw).unwrap();
        assert_eq!(outline["ok"], json!(true), "outline failed: {outline_raw}");
        assert_eq!(outline["data"]["ctes"].as_array().unwrap().len(), 1);

        let patch_raw = rt.invoke_command_sync(
            "main",
            "build_surgical_json_path_update_cmd",
            &json!({
                "request": {
                    "dialect": "postgresql",
                    "tableName": "users",
                    "jsonColumn": "profile",
                    "jsonPath": "$.tier",
                    "operation": "set",
                    "newValueJson": "\"PRO\"",
                    "pkColumns": ["id"],
                    "pkValues": [1]
                }
            })
            .to_string(),
        );
        let patch: Value = serde_json::from_str(&patch_raw).unwrap();
        assert_eq!(patch["ok"], json!(true), "patch failed: {patch_raw}");
        assert!(patch["data"]["sql"].as_str().unwrap().contains("jsonb_set"));

        let diag_raw = rt.invoke_command_sync(
            "main",
            "export_redacted_diagnostic_bundle_cmd",
            &json!({ "request": {} }).to_string(),
        );
        let diag: Value = serde_json::from_str(&diag_raw).unwrap();
        assert_eq!(diag["ok"], json!(true), "diag failed: {diag_raw}");

        let _ = std::fs::remove_dir_all(&base);
    }
}
