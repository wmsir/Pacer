pub mod commands;
pub use pacer_runtime::{files, updater};

use std::path::Path;
use std::sync::atomic::Ordering;
use tauri::{Emitter, Manager};

use commands::AppState;
use pacer_runtime::nextgen_parity::{KEEP_IN_TRAY, TRAY_INITIALIZED};

/// Copies saved projects, connections, credentials, history, and demo assets into the active
/// workspace directory on first run when migrating from %APPDATA% or legacy identifier folders.
fn migrate_legacy_storage(target_dir: &Path, fallback_app_data: &Path) {
    if target_dir.join("connections.json").is_file() || target_dir.join("projects.json").is_file() {
        return;
    }
    let mut candidates = Vec::new();
    if fallback_app_data != target_dir {
        candidates.push(fallback_app_data.to_path_buf());
    }
    if let Some(parent) = fallback_app_data.parent() {
        candidates.push(parent.join("cn.fwpt.pacergrip"));
    }

    let files = [
        "projects.json",
        "connections.json",
        "credentials.dat",
        "vault.dpapi",
        "vault_v3.dpapi",
        "vault_v4_gcm.json",
        "vault_v4.dpapi",
        "connection_policies.json",
        "audit.db",
        "approved_paths.json",
        "history.json",
        "mcp_config.json",
        "mcp_audit.json",
        "demo_store.sqlite",
        "示例查询手册.md",
    ];
    for src_dir in candidates {
        if !src_dir.is_dir() {
            continue;
        }
        let has_any = files.iter().any(|f| src_dir.join(f).is_file());
        if !has_any {
            continue;
        }
        let _ = std::fs::create_dir_all(target_dir);
        for file in files {
            let src = src_dir.join(file);
            let dst = target_dir.join(file);
            if src.is_file() && !dst.is_file() {
                let _ = std::fs::copy(&src, &dst);
            }
        }
        break;
    }
}

fn is_dir_writable(dir: &Path) -> bool {
    if std::fs::create_dir_all(dir).is_err() {
        return false;
    }
    let probe = dir.join(".pacer_write_probe");
    if std::fs::write(&probe, b"ok").is_ok() {
        let _ = std::fs::remove_file(&probe);
        true
    } else {
        false
    }
}

#[cfg(target_os = "macos")]
fn is_restricted_macos_bundle_parent(bundle_parent: &Path) -> bool {
    let norm = bundle_parent.to_string_lossy().replace('\\', "/");
    norm == "/Applications"
        || norm.starts_with("/Applications/")
        || norm == "/System"
        || norm.starts_with("/System/")
        || norm == "/Library"
        || norm.starts_with("/Library/")
        || norm == "/usr"
        || norm.starts_with("/usr/")
        || norm == "/Volumes"
        || norm.starts_with("/Volumes/")
        || norm.contains("/AppTranslocation/")
}

#[cfg(target_os = "macos")]
fn resolve_macos_bundle_parent(exe_dir: &Path) -> Option<std::path::PathBuf> {
    let is_macos_dir = exe_dir
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| n.eq_ignore_ascii_case("MacOS"));
    if !is_macos_dir {
        return None;
    }
    let contents_dir = exe_dir.parent()?;
    let is_contents_dir = contents_dir
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| n.eq_ignore_ascii_case("Contents"));
    if !is_contents_dir {
        return None;
    }
    let app_bundle = contents_dir.parent()?;
    let is_app_bundle = app_bundle
        .file_name()
        .and_then(|n| n.to_str())
        .is_some_and(|n| n.to_ascii_lowercase().ends_with(".app"));
    if !is_app_bundle {
        return None;
    }
    app_bundle.parent().map(|p| p.to_path_buf())
}

#[cfg(target_os = "macos")]
fn build_macos_menu<R: tauri::Runtime>(
    app_handle: &tauri::AppHandle<R>,
) -> tauri::Result<tauri::menu::Menu<R>> {
    use tauri::menu::{AboutMetadata, Menu, PredefinedMenuItem, Submenu, WINDOW_SUBMENU_ID};

    let pkg_info = app_handle.package_info();
    let config = app_handle.config();
    let about_metadata = AboutMetadata {
        name: Some(pkg_info.name.clone()),
        version: Some(pkg_info.version.to_string()),
        copyright: config.bundle.copyright.clone(),
        authors: config.bundle.publisher.clone().map(|p| vec![p]),
        ..Default::default()
    };

    let app_menu = Submenu::with_items(
        app_handle,
        pkg_info.name.clone(),
        true,
        &[
            &PredefinedMenuItem::about(app_handle, None, Some(about_metadata))?,
            &PredefinedMenuItem::separator(app_handle)?,
            &PredefinedMenuItem::services(app_handle, None)?,
            &PredefinedMenuItem::separator(app_handle)?,
            &PredefinedMenuItem::hide(app_handle, None)?,
            &PredefinedMenuItem::hide_others(app_handle, None)?,
            &PredefinedMenuItem::separator(app_handle)?,
            &PredefinedMenuItem::quit(app_handle, None)?,
        ],
    )?;

    // Keep standard Edit menu items so Cmd+C / Cmd+V / Cmd+X / Cmd+A / Cmd+Z work natively in WKWebView.
    let edit_menu = Submenu::with_items(
        app_handle,
        "Edit",
        true,
        &[
            &PredefinedMenuItem::undo(app_handle, None)?,
            &PredefinedMenuItem::redo(app_handle, None)?,
            &PredefinedMenuItem::separator(app_handle)?,
            &PredefinedMenuItem::cut(app_handle, None)?,
            &PredefinedMenuItem::copy(app_handle, None)?,
            &PredefinedMenuItem::paste(app_handle, None)?,
            &PredefinedMenuItem::select_all(app_handle, None)?,
        ],
    )?;

    let view_menu = Submenu::with_items(
        app_handle,
        "View",
        true,
        &[&PredefinedMenuItem::fullscreen(app_handle, None)?],
    )?;

    // Omit PredefinedMenuItem::close_window so Cmd+W routes to Pacer's editor tab close action.
    let window_menu = Submenu::with_id_and_items(
        app_handle,
        WINDOW_SUBMENU_ID,
        "Window",
        true,
        &[
            &PredefinedMenuItem::minimize(app_handle, None)?,
            &PredefinedMenuItem::maximize(app_handle, None)?,
        ],
    )?;

    Menu::with_items(
        app_handle,
        &[&app_menu, &edit_menu, &view_menu, &window_menu],
    )
}

fn has_portable_marker(exe_dir: Option<&Path>, workspace_dir: &Path) -> bool {
    if std::env::var("PACER_PORTABLE")
        .is_ok_and(|v| v.trim() == "1" || v.trim().eq_ignore_ascii_case("true"))
    {
        return true;
    }
    let markers = [".pacer-portable", "pacer.portable"];
    if markers.iter().any(|m| workspace_dir.join(m).is_file()) {
        return true;
    }
    if let Some(dir) = exe_dir {
        if markers.iter().any(|m| dir.join(m).is_file()) {
            return true;
        }
    }
    false
}

/// Prefers `<exe_dir>/pacer-workspace` on Windows/Linux (or next to `Pacer.app` in custom writable
/// folders on macOS); falls back to OS AppData / Application Support when inside `/Applications`,
/// DMG volumes, Gatekeeper AppTranslocation, or read-only locations.
/// Plaintext portable master-key storage (`is_portable = true`) is ONLY enabled when an explicit
/// portable marker file (`.pacer-portable` / `pacer.portable`) or `PACER_PORTABLE=1` is present,
/// so installed Windows `currentUser` builds always protect vault keys with OS DPAPI.
fn resolve_workspace_dir(fallback_app_data: &Path) -> (std::path::PathBuf, bool) {
    let exe_dir = std::env::current_exe()
        .ok()
        .and_then(|p| p.parent().map(Path::to_path_buf));

    if let Some(ref exe_dir_path) = exe_dir {
        #[cfg(target_os = "macos")]
        {
            if let Some(bundle_parent) = resolve_macos_bundle_parent(exe_dir_path) {
                if !is_restricted_macos_bundle_parent(&bundle_parent) {
                    let portable_dir = bundle_parent.join("pacer-workspace");
                    if is_dir_writable(&portable_dir) {
                        let is_portable = has_portable_marker(Some(&bundle_parent), &portable_dir);
                        return (portable_dir, is_portable);
                    }
                }
                let _ = std::fs::create_dir_all(fallback_app_data);
                let is_portable = has_portable_marker(Some(exe_dir_path), fallback_app_data);
                return (fallback_app_data.to_path_buf(), is_portable);
            }
        }
        let candidate_dir = exe_dir_path.join("pacer-workspace");
        if is_dir_writable(&candidate_dir) {
            let is_portable = has_portable_marker(Some(exe_dir_path), &candidate_dir);
            return (candidate_dir, is_portable);
        }
    }
    let _ = std::fs::create_dir_all(fallback_app_data);
    let is_portable = has_portable_marker(exe_dir.as_deref(), fallback_app_data);
    (fallback_app_data.to_path_buf(), is_portable)
}

fn default_fallback_app_data_dir() -> std::path::PathBuf {
    #[cfg(target_os = "windows")]
    {
        if let Ok(appdata) = std::env::var("APPDATA") {
            let trimmed = appdata.trim();
            if !trimmed.is_empty() {
                return std::path::PathBuf::from(trimmed).join("cn.fwpt.pacer");
            }
        }
    }
    #[cfg(target_os = "macos")]
    {
        if let Ok(home) = std::env::var("HOME") {
            let trimmed = home.trim();
            if !trimmed.is_empty() {
                return std::path::PathBuf::from(trimmed)
                    .join("Library")
                    .join("Application Support")
                    .join("cn.fwpt.pacer");
            }
        }
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        if let Ok(xdg) = std::env::var("XDG_DATA_HOME") {
            let trimmed = xdg.trim();
            if !trimmed.is_empty() {
                return std::path::PathBuf::from(trimmed).join("cn.fwpt.pacer");
            }
        }
        if let Ok(home) = std::env::var("HOME") {
            let trimmed = home.trim();
            if !trimmed.is_empty() {
                return std::path::PathBuf::from(trimmed)
                    .join(".local")
                    .join("share")
                    .join("cn.fwpt.pacer");
            }
        }
    }
    std::env::temp_dir().join("pacer")
}

/// Runs headless MCP JSON-RPC 2.0 server over stdin/stdout (`--mcp-stdio`) without opening a GUI window.
pub fn run_mcp_stdio_cli() -> Result<(), String> {
    let (rt, state) = init_headless_runtime()?;
    if std::env::args().any(|arg| arg == "--mcp-legacy") {
        rt.block_on(pacer_runtime::mcp_server::run_mcp_stdio(state))
    } else {
        rt.block_on(pacer_mcp::run_stdio_transport(state))
            .map_err(|e| e.to_string())
    }
}

fn init_headless_runtime() -> Result<(tokio::runtime::Runtime, std::sync::Arc<AppState>), String> {
    let fallback_app_data = default_fallback_app_data_dir();
    let (workspace_dir, is_portable) = resolve_workspace_dir(&fallback_app_data);
    migrate_legacy_storage(&workspace_dir, &fallback_app_data);
    for sub in ["consoles", "plugins", "docs", "projects", "exports"] {
        let _ = std::fs::create_dir_all(workspace_dir.join(sub));
    }

    let rt = tokio::runtime::Builder::new_multi_thread()
        .enable_all()
        .build()
        .map_err(|e| format!("初始化异步运行环境失败: {e}"))?;
    let state = std::sync::Arc::new(AppState::new(workspace_dir, is_portable));
    Ok((rt, state))
}

fn extract_cli_flag_value(args: &[String], flag: &str) -> Option<Result<String, String>> {
    for (idx, arg) in args.iter().enumerate() {
        if arg == flag {
            return match args.get(idx + 1) {
                Some(val) if !val.trim().is_empty() && !val.starts_with("--") => {
                    Some(Ok(val.clone()))
                }
                _ => Some(Err(format!("参数 {flag} 缺少必需的文件路径"))),
            };
        }
        if let Some(rest) = arg.strip_prefix(&format!("{flag}=")) {
            if rest.trim().is_empty() {
                return Some(Err(format!("参数 {flag} 缺少必需的文件路径")));
            }
            return Some(Ok(rest.to_string()));
        }
    }
    None
}

fn emit_headless_json_ok(command: &str, result: serde_json::Value) -> i32 {
    let payload = serde_json::json!({
        "ok": true,
        "command": command,
        "result": result,
    });
    println!(
        "{}",
        serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string())
    );
    0
}

fn emit_headless_json_err(command: &str, err: &str) -> i32 {
    let payload = serde_json::json!({
        "ok": false,
        "command": command,
        "error": err,
    });
    println!(
        "{}",
        serde_json::to_string_pretty(&payload).unwrap_or_else(|_| payload.to_string())
    );
    1
}

/// Executes headless CLI subcommands (`--headless-help`, `--run-notebook <path>`,
/// `--schema-diff <plan.json>`, `--run-backup <plan.json>`), printing clean JSON to stdout
/// and returning an OS exit code (`0` or `1`). Returns `None` for normal GUI launch.
pub fn try_run_headless_cli(args: &[String]) -> Option<i32> {
    if args.iter().any(|a| a == "--headless-help") {
        let help = serde_json::json!({
            "name": "Pacer Studio Headless CLI",
            "version": env!("CARGO_PKG_VERSION"),
            "commands": [
                {
                    "flag": "--headless-help",
                    "description": "输出无界面命令行使用说明 (JSON)"
                },
                {
                    "flag": "--mcp-stdio",
                    "description": "启动标准输入输出 MCP 服务模式"
                },
                {
                    "flag": "--run-notebook <path>",
                    "description": "执行 SQL Notebook 流水线 JSON 计划并输出各单元结果"
                },
                {
                    "flag": "--schema-diff <plan.json>",
                    "description": "执行跨实例整库结构比对计划并输出差异与迁移脚本"
                },
                {
                    "flag": "--run-backup <plan.json>",
                    "description": "执行恒定内存流式分卷备份（或并行分片备份）计划并输出归档清单"
                },
                {
                    "flag": "--export-doc <plan.json>",
                    "description": "生成数据库离线 HTML (含 SVG ER 图) 或 Markdown 数据字典文档"
                },
                {
                    "flag": "--lint-sarif <plan.json|script.sql>",
                    "description": "执行 SQL 静态质量与风险审计并输出标准 SARIF 2.1.0 报告"
                },
                {
                    "flag": "--run-sql-tests <suite.json>",
                    "description": "在事务回滚沙盒中执行 SQL 单元测试套件并输出 JUnit XML 报告"
                },
                {
                    "flag": "--data-sync <plan.json>",
                    "description": "执行跨库表级数据比对与可选脱敏同步计划 (preview / apply)"
                },
                {
                    "flag": "--check-policy-dsl <plan.json>",
                    "description": "执行自定义策略即代码 (Policy-as-Code) SQL 审计规则集与测试矩阵，可选输出 SARIF 2.1.0"
                },
                {
                    "flag": "--diag-bundle [output.pacer-diag.json]",
                    "description": "生成严格脱敏的本地支持诊断包 (.pacer-diag.json)"
                }
            ]
        });
        return Some(emit_headless_json_ok("headless-help", help));
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--run-notebook") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("run-notebook", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "run-notebook",
                    &format!("读取 Notebook 文件失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::ultimate_parity::NotebookPipelineRequestDto =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "run-notebook",
                        &format!("解析 Notebook JSON 计划失败: {e}"),
                    ))
                }
            };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("run-notebook", &e)),
        };
        return match rt.block_on(pacer_runtime::ultimate_parity::notebook_execute_pipeline(
            &state, req,
        )) {
            Ok(res) => {
                let any_err = res.results.iter().any(|c| c.error.is_some());
                let val = serde_json::to_value(&res).unwrap_or(serde_json::Value::Null);
                if any_err {
                    let payload = serde_json::json!({
                        "ok": false,
                        "command": "run-notebook",
                        "error": "部分 Notebook 单元执行失败",
                        "result": val,
                    });
                    println!(
                        "{}",
                        serde_json::to_string_pretty(&payload)
                            .unwrap_or_else(|_| payload.to_string())
                    );
                    Some(1)
                } else {
                    Some(emit_headless_json_ok("run-notebook", val))
                }
            }
            Err(e) => Some(emit_headless_json_err("run-notebook", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--schema-diff") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("schema-diff", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "schema-diff",
                    &format!("读取结构对比计划失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::studio_power::WholeDbSchemaDiffRequest =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "schema-diff",
                        &format!("解析结构对比 JSON 计划失败: {e}"),
                    ))
                }
            };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("schema-diff", &e)),
        };
        return match rt.block_on(pacer_runtime::studio_power::whole_db_schema_diff(
            &state, req,
        )) {
            Ok(res) => Some(emit_headless_json_ok(
                "schema-diff",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("schema-diff", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--run-backup") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("run-backup", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "run-backup",
                    &format!("读取备份计划失败 ({path}): {e}"),
                ))
            }
        };
        let plan_json: serde_json::Value = match serde_json::from_str(&raw) {
            Ok(v) => v,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "run-backup",
                    &format!("解析备份 JSON 计划失败: {e}"),
                ))
            }
        };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("run-backup", &e)),
        };
        // Authorize explicit CLI outputDir safely
        if let Some(out_dir) = plan_json.get("outputDir").and_then(serde_json::Value::as_str) {
            let trimmed = out_dir.trim();
            if !trimmed.is_empty() {
                let p = Path::new(trimmed);
                if pacer_core::files::reject_traversal_components(p).is_ok() {
                    let _ = std::fs::create_dir_all(p);
                    if let Ok(canon) = pacer_core::files::canonicalize_existing_path(p) {
                        if let Ok(mut guard) = state.approved_dirs.write() {
                            guard.insert(canon);
                        }
                    }
                }
            }
        }
        let use_legacy_parallel = (plan_json.get("chunkRows").is_some()
            || plan_json.get("presignedUploadUrl").is_some()
            || plan_json.get("compressGzip").is_some())
            && plan_json.get("rowsPerVolume").is_none()
            && plan_json.get("compressZip").is_none();

        if use_legacy_parallel {
            let req: pacer_runtime::ultimate_parity::ParallelBackupRequestDto =
                match serde_json::from_value(plan_json) {
                    Ok(r) => r,
                    Err(e) => {
                        return Some(emit_headless_json_err(
                            "run-backup",
                            &format!("解析并行备份计划字段失败: {e}"),
                        ))
                    }
                };
            return match rt.block_on(pacer_runtime::ultimate_parity::parallel_chunked_backup(
                &state, req,
            )) {
                Ok(res) => Some(emit_headless_json_ok(
                    "run-backup",
                    serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
                )),
                Err(e) => Some(emit_headless_json_err("run-backup", &e)),
            };
        }

        let req: pacer_runtime::nextgen_parity::StreamingVolumeBackupRequestDto =
            match serde_json::from_value(plan_json) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "run-backup",
                        &format!("解析流式分卷备份计划字段失败: {e}"),
                    ))
                }
            };
        return match rt.block_on(pacer_runtime::nextgen_parity::streaming_volume_backup(
            &state, req,
        )) {
            Ok(res) => Some(emit_headless_json_ok(
                "run-backup",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("run-backup", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--export-doc") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("export-doc", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "export-doc",
                    &format!("读取数据字典计划失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::omni_flagship::DataDictionaryExportRequestDto =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "export-doc",
                        &format!("解析数据字典 JSON 计划失败: {e}"),
                    ))
                }
            };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("export-doc", &e)),
        };
        authorize_cli_output_file_parent(&state, req.output_path.as_deref());
        return match rt.block_on(
            pacer_runtime::omni_flagship::generate_database_dictionary_doc(&state, req),
        ) {
            Ok(res) => Some(emit_headless_json_ok(
                "export-doc",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("export-doc", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--lint-sarif") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("lint-sarif", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "lint-sarif",
                    &format!("读取 SQL / SARIF 计划文件失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::omni_flagship::StudioSarifExportRequestDto =
            if raw.trim_start().starts_with('{') {
                match serde_json::from_str(&raw) {
                    Ok(r) => r,
                    Err(e) => {
                        return Some(emit_headless_json_err(
                            "lint-sarif",
                            &format!("解析 SARIF JSON 计划失败: {e}"),
                        ))
                    }
                }
            } else {
                pacer_runtime::omni_flagship::StudioSarifExportRequestDto {
                    sql: raw,
                    dialect: None,
                    source_uri: Some(path.clone()),
                    output_path: None,
                }
            };
        let (_rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("lint-sarif", &e)),
        };
        authorize_cli_output_file_parent(&state, req.output_path.as_deref());
        return match pacer_runtime::omni_flagship::export_sql_lint_sarif(&state, req) {
            Ok(res) => Some(emit_headless_json_ok(
                "lint-sarif",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("lint-sarif", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--run-sql-tests") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("run-sql-tests", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "run-sql-tests",
                    &format!("读取单元测试套件文件失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::omni_flagship::StudioSqlUnitTestSuiteRequestDto =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "run-sql-tests",
                        &format!("解析 SQL 单元测试 JSON 失败: {e}"),
                    ))
                }
            };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("run-sql-tests", &e)),
        };
        authorize_cli_output_file_parent(&state, req.junit_output_path.as_deref());
        return match rt.block_on(pacer_runtime::omni_flagship::run_sql_unit_test_suite(
            &state, req,
        )) {
            Ok(res) => {
                let failed = res.failed;
                let val = serde_json::to_value(&res).unwrap_or(serde_json::Value::Null);
                if failed > 0 {
                    let payload = serde_json::json!({
                        "ok": false,
                        "command": "run-sql-tests",
                        "error": format!("{failed} 个 SQL 单元测试断言未通过"),
                        "result": val,
                    });
                    println!(
                        "{}",
                        serde_json::to_string_pretty(&payload)
                            .unwrap_or_else(|_| payload.to_string())
                    );
                    Some(1)
                } else {
                    Some(emit_headless_json_ok("run-sql-tests", val))
                }
            }
            Err(e) => Some(emit_headless_json_err("run-sql-tests", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--data-sync") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("data-sync", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "data-sync",
                    &format!("读取跨库同步计划文件失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::omni_flagship::CrossDbTableSyncRequestDto =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "data-sync",
                        &format!("解析跨库同步 JSON 计划失败: {e}"),
                    ))
                }
            };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("data-sync", &e)),
        };
        return match rt.block_on(pacer_runtime::omni_flagship::cross_db_table_data_sync(
            &state, req,
        )) {
            Ok(res) => Some(emit_headless_json_ok(
                "data-sync",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("data-sync", &e)),
        };
    }

    if let Some(path_res) = extract_cli_flag_value(args, "--check-policy-dsl") {
        let path = match path_res {
            Ok(p) => p,
            Err(e) => return Some(emit_headless_json_err("check-policy-dsl", &e)),
        };
        let raw = match std::fs::read_to_string(&path) {
            Ok(s) => s,
            Err(e) => {
                return Some(emit_headless_json_err(
                    "check-policy-dsl",
                    &format!("读取策略 DSL 计划文件失败 ({path}): {e}"),
                ))
            }
        };
        let req: pacer_runtime::zenith_excellence::StudioPolicyDslEvalRequestDto =
            match serde_json::from_str(&raw) {
                Ok(r) => r,
                Err(e) => {
                    return Some(emit_headless_json_err(
                        "check-policy-dsl",
                        &format!("解析策略 DSL JSON 计划失败: {e}"),
                    ))
                }
            };
        return match pacer_runtime::zenith_excellence::evaluate_custom_policy_dsl_studio(req) {
            Ok(res) => {
                let passed = res.passed;
                let val = serde_json::to_value(&res).unwrap_or(serde_json::Value::Null);
                if passed {
                    Some(emit_headless_json_ok("check-policy-dsl", val))
                } else {
                    let payload = serde_json::json!({
                        "ok": false,
                        "command": "check-policy-dsl",
                        "error": res.summary,
                        "result": val,
                    });
                    println!(
                        "{}",
                        serde_json::to_string_pretty(&payload)
                            .unwrap_or_else(|_| payload.to_string())
                    );
                    Some(1)
                }
            }
            Err(e) => Some(emit_headless_json_err("check-policy-dsl", &e)),
        };
    }

    let has_diag_flag = args
        .iter()
        .any(|a| a == "--diag-bundle" || a.starts_with("--diag-bundle="));
    if has_diag_flag {
        let output_path = match extract_cli_flag_value(args, "--diag-bundle") {
            Some(Ok(p)) => Some(p),
            Some(Err(_)) | None => None,
        };
        let (rt, state) = match init_headless_runtime() {
            Ok(v) => v,
            Err(e) => return Some(emit_headless_json_err("diag-bundle", &e)),
        };
        authorize_cli_output_file_parent(&state, output_path.as_deref());
        let req = pacer_runtime::zenith_excellence::DiagnosticBundleExportRequestDto {
            output_path,
            include_recent_errors: Some(true),
            include_driver_status: Some(true),
        };
        return match rt.block_on(
            pacer_runtime::zenith_excellence::export_redacted_diagnostic_bundle(&state, req),
        ) {
            Ok(res) => Some(emit_headless_json_ok(
                "diag-bundle",
                serde_json::to_value(res).unwrap_or(serde_json::Value::Null),
            )),
            Err(e) => Some(emit_headless_json_err("diag-bundle", &e)),
        };
    }

    None
}

fn authorize_cli_output_file_parent(state: &AppState, raw_out: Option<&str>) {
    let Some(trimmed) = raw_out.map(str::trim).filter(|s| !s.is_empty()) else {
        return;
    };
    let p = Path::new(trimmed);
    if pacer_core::files::reject_traversal_components(p).is_err() {
        return;
    }
    if let Some(parent) = p.parent().filter(|d| !d.as_os_str().is_empty()) {
        let _ = std::fs::create_dir_all(parent);
        if let Ok(canon_dir) = pacer_core::files::canonicalize_existing_path(parent) {
            if let Ok(mut guard) = state.approved_dirs.write() {
                guard.insert(canon_dir);
            }
        }
    }
}

fn reveal_main_window<R: tauri::Runtime>(app: &tauri::AppHandle<R>) {
    if let Some(win) = app.get_webview_window("main") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
    }
}

/// Immediately hides all visible windows, arms an independent hard-exit watchdog BEFORE
/// acquiring any cleanup locks, flushes dirty state, tears down active cloud tunnels & debug
/// sessions, and exits cleanly.
pub fn request_graceful_app_exit<R: tauri::Runtime>(app: &tauri::AppHandle<R>) {
    for (_, win) in app.webview_windows() {
        let _ = win.hide();
    }
    // Hard-exit watchdog MUST be armed strictly BEFORE any lock/cleanup work!
    std::thread::spawn(|| {
        std::thread::sleep(std::time::Duration::from_millis(1200));
        std::process::exit(0);
    });

    let app_handle = app.clone();
    tauri::async_runtime::spawn(async move {
        if let Some(st) = app_handle.try_state::<AppState>() {
            st.flush_dirty_history().await;
        }
        pacer_runtime::nextgen_parity::shutdown_all_cloud_tunnels().await;
        pacer_runtime::nextgen_parity::shutdown_all_debug_sessions().await;
        app_handle.exit(0);
    });
}

fn setup_system_tray<R: tauri::Runtime>(app: &tauri::App<R>) -> bool {
    use tauri::menu::{MenuBuilder, MenuItemBuilder};
    use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};

    let Some(icon) = app.default_window_icon().cloned() else {
        return false;
    };

    let Ok(item_open) = MenuItemBuilder::with_id("tray_open_studio", "打开工作台").build(app)
    else {
        return false;
    };
    let Ok(item_check_tasks) =
        MenuItemBuilder::with_id("tray_check_tasks", "立即检查计划任务").build(app)
    else {
        return false;
    };
    let Ok(item_quit) = MenuItemBuilder::with_id("tray_quit_app", "退出软件").build(app) else {
        return false;
    };

    let Ok(menu) = MenuBuilder::new(app)
        .item(&item_open)
        .item(&item_check_tasks)
        .separator()
        .item(&item_quit)
        .build()
    else {
        return false;
    };

    let tray_result = TrayIconBuilder::with_id("pacer-main-tray")
        .icon(icon)
        .tooltip("Pacer Studio")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app_handle, event| match event.id.as_ref() {
            "tray_open_studio" => {
                reveal_main_window(app_handle);
            }
            "tray_check_tasks" => {
                let handle = app_handle.clone();
                tauri::async_runtime::spawn(async move {
                    let st = handle.state::<AppState>();
                    let ran = pacer_runtime::studio_power::automation_tick_due_tasks(&st).await;
                    let _ = handle.emit(
                        "tray-tasks-checked",
                        serde_json::json!({ "executedCount": ran }),
                    );
                });
            }
            "tray_quit_app" => {
                request_graceful_app_exit(app_handle);
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| match event {
            TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            }
            | TrayIconEvent::DoubleClick {
                button: MouseButton::Left,
                ..
            } => {
                reveal_main_window(tray.app_handle());
            }
            _ => {}
        })
        .build(app);

    match tray_result {
        Ok(_) => true,
        Err(err) => {
            eprintln!("[pacer-tray] system tray initialization failed: {err}");
            false
        }
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .enable_macos_default_menu(false)
        .plugin(tauri_plugin_dialog::init())
        .setup(|app| {
            #[cfg(target_os = "macos")]
            {
                if let Ok(menu) = build_macos_menu(app.handle()) {
                    let _ = app.set_menu(menu);
                }
            }
            let fallback_app_data = app
                .path()
                .app_data_dir()
                .unwrap_or_else(|_| std::env::temp_dir().join("pacer"));
            let (workspace_dir, is_portable) = resolve_workspace_dir(&fallback_app_data);
            migrate_legacy_storage(&workspace_dir, &fallback_app_data);
            for sub in ["consoles", "plugins", "docs"] {
                let _ = std::fs::create_dir_all(workspace_dir.join(sub));
            }
            let app_state = AppState::new(workspace_dir.clone(), is_portable);
            let event_handle = app.handle().clone();
            app_state.set_host_event_emitter(std::sync::Arc::new(move |event, payload| {
                let _ = event_handle.emit(event, payload);
            }));
            let auto_start_mcp = app_state.mcp_server.current_config().enabled;
            app.manage(app_state);
            let _ = pacer_runtime::nextgen_parity::load_persisted_tray_policy(&workspace_dir);
            let tray_ok = setup_system_tray(app);
            TRAY_INITIALIZED.store(tray_ok, Ordering::Release);
            pacer_runtime::nextgen_parity::sync_tray_runtime_flags(tray_ok, true);
            if auto_start_mcp {
                let mcp_handle = app.handle().clone();
                tauri::async_runtime::spawn(async move {
                    let st = mcp_handle.state::<AppState>();
                    if let Err(err) = pacer_runtime::mcp_server::mcp_start_server_cmd(&st).await {
                        eprintln!("[pacer-mcp] auto-start local MCP server failed: {err}");
                    }
                });
            }
            let reveal_handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                tokio::time::sleep(std::time::Duration::from_millis(2200)).await;
                if let Some(win) = reveal_handle.get_webview_window("main") {
                    if !win.is_visible().unwrap_or(true) {
                        let _ = win.show();
                    }
                }
            });
            let handle = app.handle().clone();
            tauri::async_runtime::spawn(async move {
                let mut interval = tokio::time::interval(std::time::Duration::from_secs(2));
                interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
                let mut ticks: u32 = 0;
                loop {
                    interval.tick().await;
                    ticks = ticks.wrapping_add(1);
                    let st = handle.state::<AppState>();
                    st.flush_dirty_history().await;
                    if ticks.is_multiple_of(5) {
                        let _ = st.check_and_enforce_idle_vault_lock().await;
                    }
                    if ticks.is_multiple_of(10) {
                        let _ = pacer_runtime::studio_power::automation_tick_due_tasks(&st).await;
                    }
                    if ticks.is_multiple_of(30) {
                        let _ = st.evict_idle_backends().await;
                    }
                }
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if window.label() == "main"
                    && TRAY_INITIALIZED.load(Ordering::Acquire)
                    && KEEP_IN_TRAY.load(Ordering::Acquire)
                {
                    api.prevent_close();
                    let _ = window.hide();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            commands::pick_dialog_path_cmd,
            commands::get_workspace_info_cmd,
            commands::save_console_scratch_cmd,
            commands::list_local_plugins_cmd,
            commands::create_sample_plugin_cmd,
            commands::list_projects_cmd,
            commands::save_project_cmd,
            commands::delete_project_cmd,
            commands::ensure_project_scripts_dir_cmd,
            commands::bind_project_root_dir_cmd,
            commands::assign_connection_project_cmd,
            commands::list_connections,
            commands::save_connection,
            commands::set_profile_proxy_mode,
            commands::delete_connection,
            commands::test_connection_cmd,
            commands::disconnect_connection_cmd,
            commands::list_active_connections_cmd,
            commands::test_connection_draft_cmd,
            commands::create_demo_sqlite_connection,
            commands::discover_dbeaver_cmd,
            commands::import_dbeaver_path_cmd,
            commands::import_dbeaver_text_cmd,
            commands::export_dbeaver_json_cmd,
            commands::export_dbeaver_dbp_cmd,
            commands::export_dbeaver_folder_cmd,
            commands::export_connections_xlsx_cmd,
            commands::export_rows_xlsx_cmd,
            commands::read_xlsx_sheet_cmd,
            commands::list_databases_cmd,
            commands::list_databases_draft_cmd,
            commands::list_tables_cmd,
            commands::list_columns_cmd,
            commands::list_indexes_cmd,
            commands::list_foreign_keys_cmd,
            commands::list_routines_cmd,
            commands::get_table_ddl_cmd,
            commands::execute_sql_cmd,
            commands::run_sql_file_cmd,
            commands::export_query_to_file_cmd,
            commands::cancel_query_cmd,
            commands::get_transaction_status_cmd,
            commands::set_transaction_mode_cmd,
            commands::commit_transaction_cmd,
            commands::rollback_transaction_cmd,
            commands::explain_sql_cmd,
            commands::analyze_sql_cmd,
            commands::format_sql_cmd,
            commands::extract_statement_at_cursor_cmd,
            commands::extract_markdown_sql_blocks_cmd,
            commands::open_text_file_cmd,
            commands::save_text_file_cmd,
            commands::list_workspace_files_cmd,
            commands::create_workspace_file_cmd,
            commands::create_workspace_dir_cmd,
            commands::rename_workspace_entry_cmd,
            commands::duplicate_workspace_file_cmd,
            commands::delete_workspace_entry_cmd,
            commands::create_demo_markdown_file_cmd,
            commands::reveal_in_explorer_cmd,
            commands::list_query_history_cmd,
            commands::toggle_history_pin_cmd,
            commands::delete_history_entry_cmd,
            commands::list_extensions_cmd,
            commands::search_objects_cmd,
            commands::export_sql_dump_cmd,
            commands::check_app_update_cmd,
            commands::open_external_url_cmd,
            commands::get_initial_locale_cmd,
            commands::pacer_probe_server_cmd,
            commands::pacer_get_session_cmd,
            commands::pacer_send_sms_code_cmd,
            commands::pacer_login_cmd,
            commands::pacer_qr_generate_cmd,
            commands::pacer_qr_poll_cmd,
            commands::pacer_logout_cmd,
            commands::pacer_sync_instances_cmd,
            commands::pacer_audit_check_cmd,
            commands::pacer_dry_run_cmd,
            commands::pacer_preview_workflow_cmd,
            commands::pacer_submit_ticket_cmd,
            commands::pacer_ticket_workbench_cmd,
            commands::pacer_pending_approvals_cmd,
            commands::pacer_ticket_detail_cmd,
            commands::pacer_ticket_progress_cmd,
            commands::pacer_ticket_action_cmd,
            commands::pacer_list_sessions_cmd,
            commands::pacer_kill_session_cmd,
            commands::toggle_local_plugin_cmd,
            commands::save_governance_plugin_cmd,
            commands::delete_local_plugin_cmd,
            commands::pacer_get_client_prefs_cmd,
            commands::pacer_save_client_prefs_cmd,
            commands::pacer_get_non_prod_policy_cmd,
            commands::pacer_update_non_prod_policy_cmd,
            commands::pacer_record_change_cmd,
            commands::pacer_custom_plugin_invoke_cmd,
            commands::pacer_list_server_drivers,
            commands::pacer_reload_server_drivers,
            commands::pacer_upload_server_driver,
            commands::pacer_bind_server_driver,
            commands::pacer_delete_server_driver,
            commands::pacer_test_server_driver,
            commands::pick_jdbc_driver_jar,
            commands::local_drivers_overview,
            commands::local_drivers_rescan,
            commands::local_drivers_set_config,
            commands::local_drivers_import_jar,
            commands::local_drivers_delete_jar,
            commands::local_drivers_bind_engine,
            commands::local_drivers_test,
            commands::local_drivers_open_dir,
            commands::pick_local_drivers_dir,
            commands::mcp_get_status,
            commands::mcp_save_config,
            commands::mcp_start_server,
            commands::mcp_stop_server,
            commands::mcp_regenerate_token,
            commands::mcp_evaluate_sql,
            commands::mcp_list_audit_logs,
            commands::mcp_clear_audit_logs,
            commands::mcp_apply_preset,
            commands::query_stream::query_stream_start,
            commands::query_stream::query_stream_cancel,
            commands::grid_edit::grid_commit_edits,
            commands::io_jobs::io_preview_import,
            commands::io_jobs::io_start_import,
            commands::io_jobs::io_start_export,
            commands::io_jobs::io_cancel_job,
            commands::vault::vault_set_secret,
            commands::vault::vault_has_secret,
            commands::vault::vault_delete_secret,
            commands::vault::vault_get_status,
            commands::vault::vault_set_master_password,
            commands::vault::vault_change_master_password,
            commands::vault::vault_lock_now,
            commands::pacer_server::pacer_get_mdm_policy,
            commands::pacer_server::pacer_managed_list_instances,
            commands::pacer_server::pacer_managed_list_databases,
            commands::pacer_server::pacer_managed_list_tables,
            commands::pacer_server::pacer_managed_get_columns,
            commands::pacer_server::pacer_managed_execute_query,
            commands::pacer_server::pacer_sync_audit_to_server,
            commands::pacer_server::pacer_forward_prod_ticket,
            commands::approval::permission_respond_approval,
            commands::approval::permission_get_connection_policy,
            commands::approval::permission_save_connection_policy,
            commands::audit::audit_search_history,
            commands::audit::audit_generate_least_privilege_sql,
            commands::export_pacer_bundle_cmd,
            commands::inspect_pacer_bundle_cmd,
            commands::import_pacer_bundle_cmd,
            commands::pacer_cloud_backup_meta_cmd,
            commands::pacer_cloud_backup_upload_cmd,
            commands::pacer_cloud_backup_restore_cmd,
            commands::pacer_cloud_backup_delete_cmd,
            commands::find_in_database_cmd,
            commands::whole_db_schema_diff_cmd,
            commands::streaming_data_diff_cmd,
            commands::mock_data_insert_cmd,
            commands::list_db_users_cmd,
            commands::execute_db_privilege_sql_cmd,
            commands::list_db_objects_extra_cmd,
            commands::git_workspace_status_cmd,
            commands::git_workspace_diff_cmd,
            commands::git_workspace_commit_cmd,
            commands::automation_list_tasks_cmd,
            commands::automation_save_task_cmd,
            commands::automation_delete_task_cmd,
            commands::automation_run_task_cmd,
            commands::enhanced_sql_dump_cmd,
            commands::enhanced_sql_restore_cmd,
            commands::server_monitor_snapshot_cmd,
            commands::mongo_list_collections_cmd,
            commands::mongo_find_documents_cmd,
            commands::mongo_mutate_document_cmd,
            commands::mongo_aggregate_cmd,
            commands::mongo_list_indexes_cmd,
            commands::duckdb_query_local_file_cmd,
            commands::es_query_endpoint_cmd,
            commands::parse_local_ssh_config_cmd,
            commands::read_large_file_slice_cmd,
            commands::ai_sql_assist_cmd,
            commands::open_detached_editor_window_cmd,
            commands::automation_list_logs_cmd,
            commands::automation_test_webhook_cmd,
            commands::list_downloadable_jdbc_drivers_cmd,
            commands::download_official_jdbc_driver_cmd,
            commands::duckdb_query_multi_files_cmd,
            commands::mongo_gridfs_list_cmd,
            commands::mongo_watch_changes_poll_cmd,
            commands::generate_cloud_auth_token_cmd,
            commands::profile_sql_execution_cmd,
            commands::advise_sql_indexes_cmd,
            commands::inspect_olap_cluster_metadata_cmd,
            commands::list_console_sessions_cmd,
            commands::close_console_session_cmd,
            commands::set_session_search_path_cmd,
            commands::explain_visual_plan_cmd,
            commands::find_database_object_usages_cmd,
            commands::preview_safe_rename_refactor_cmd,
            commands::load_schema_cache_snapshot_cmd,
            commands::save_schema_cache_snapshot_cmd,
            commands::run_large_sql_script_stream_cmd,
            commands::profile_table_data_cmd,
            commands::analyze_lock_blocking_tree_cmd,
            commands::execute_cross_instance_federated_sql_cmd,
            commands::assess_sql_migration_compatibility_cmd,
            commands::seed_multi_table_fk_data_cmd,
            commands::query_serverless_or_remote_lakehouse_cmd,
            commands::redis_inspect_cluster_and_memory_cmd,
            commands::related_rows_drill_down_cmd,
            commands::decode_binary_payload_cmd,
            commands::routine_debug_step_run_cmd,
            commands::workspace_git_exec_cmd,
            commands::mpp_lake_stream_inspect_cmd,
            commands::parallel_chunked_backup_cmd,
            commands::selective_table_restore_cmd,
            commands::notebook_execute_pipeline_cmd,
            commands::automation_catch_up_missed_runs_cmd,
            commands::vector_semantic_explore_cmd,
            commands::cloud_tunnel_manage_cmd,
            commands::routine_debug_session_action_cmd,
            commands::streaming_volume_backup_cmd,
            commands::streaming_volume_restore_cmd,
            commands::graph_and_clickhouse_ops_cmd,
            commands::analyze_column_lineage_local_cmd,
            commands::set_tray_resident_policy_cmd,
            commands::get_tray_resident_status_cmd,
            commands::discover_competitor_configs_cmd,
            commands::import_competitor_connections_cmd,
            commands::generate_modify_table_alter_ddl_cmd,
            commands::generate_database_dictionary_doc_cmd,
            commands::cross_db_table_data_sync_cmd,
            commands::run_sql_unit_test_suite_cmd,
            commands::export_sql_lint_sarif_cmd,
            commands::lookup_fk_candidate_rows_cmd,
            commands::logical_shard_query_studio_cmd,
            commands::inspect_object_quick_doc_cmd,
            commands::parse_sql_structure_outline_cmd,
            commands::build_surgical_json_path_update_cmd,
            commands::tail_table_live_changes_cmd,
            commands::clean_and_preview_import_data_cmd,
            commands::simulate_pg_rls_policy_cmd,
            commands::detect_plan_regression_studio_cmd,
            commands::evaluate_custom_policy_dsl_studio_cmd,
            commands::export_redacted_diagnostic_bundle_cmd,
        ])
        .run(tauri::generate_context!())
        .expect("error while running Pacer application");
}
