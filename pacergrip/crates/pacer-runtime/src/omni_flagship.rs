use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Instant;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio::sync::{mpsc, Semaphore};
use tokio::task::JoinSet;
use uuid::Uuid;

use pacer_core::files::{
    canonicalize_existing_path, is_path_within_any_root, reject_traversal_components,
};
use pacer_core::{
    ColumnMeta, ConnectionMode, DbBackend, DbEngineType, EnvLevel, ForeignKeyMeta, IndexMeta,
    QueryChunk, QueryReq, TableMeta,
};
pub use pacer_dbeaver_io::{CompetitorConfigCandidateDto, CompetitorSourceType};
use pacer_dbeaver_io::{
    competitor_discovery_roots, discover_competitor_config_files, parse_competitor_connections,
};
use pacer_security::{secret_kinds, OutputRedactor, SecretVault};
use pacer_sql_ast::{
    analyze_sql, split_sql_statements_for_dialect, ActionCategory, CallerType,
    DefaultSqlPolicyEngine, RiskLevel, SqlAccessKind, SqlPolicyEngine,
};

use crate::commands::{build_session_cache_key, normalize_display_path, AppState};
use crate::competitor_power::{
    is_profile_read_only, quote_ident, quote_table, run_collect_rows_capped, sql_literal,
    validate_single_readonly_sql, value_to_display,
};

const MAX_COMPETITOR_TEXT_BYTES: usize = 50 * 1024 * 1024;

// ============================================================================
// v0.10.28 Omni Flagship Competitor Parity DTOs (100% aligned with ipc.ts)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CompetitorImportRequestDto {
    pub source_type: CompetitorSourceType,
    #[serde(default)]
    pub content: Option<String>,
    #[serde(default)]
    pub file_path: Option<String>,
    #[serde(default)]
    pub save_to_workspace: Option<bool>,
    #[serde(default)]
    pub target_project_id: Option<String>,
    #[serde(default)]
    pub default_env: Option<EnvLevel>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportedCompetitorProfileSummaryDto {
    pub id: String,
    pub name: String,
    pub engine: String,
    pub host: String,
    pub port: u16,
    pub database: String,
    pub username: String,
    pub has_password_stored_in_vault: bool,
    pub source_type: CompetitorSourceType,
    pub warnings: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CompetitorImportResultDto {
    pub source_type: CompetitorSourceType,
    pub parsed_count: usize,
    pub saved_count: usize,
    pub skipped_count: usize,
    pub profiles: Vec<ImportedCompetitorProfileSummaryDto>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualColumnSpecDto {
    #[serde(default)]
    pub original_name: Option<String>,
    pub name: String,
    pub data_type: String,
    pub nullable: bool,
    #[serde(default)]
    pub default_value: Option<String>,
    #[serde(default)]
    pub comment: Option<String>,
    #[serde(default)]
    pub primary_key: Option<bool>,
    #[serde(default)]
    pub auto_increment: Option<bool>,
    #[serde(default)]
    pub drop: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualIndexSpecDto {
    #[serde(default)]
    pub original_name: Option<String>,
    pub name: String,
    pub columns: Vec<String>,
    pub unique: bool,
    #[serde(default)]
    pub drop: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualForeignKeySpecDto {
    #[serde(default)]
    pub original_name: Option<String>,
    pub name: String,
    pub columns: Vec<String>,
    pub ref_table: String,
    pub ref_columns: Vec<String>,
    #[serde(default)]
    pub on_delete: Option<String>,
    #[serde(default)]
    pub on_update: Option<String>,
    #[serde(default)]
    pub drop: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualCheckSpecDto {
    #[serde(default)]
    pub original_name: Option<String>,
    pub name: String,
    pub expression: String,
    #[serde(default)]
    pub drop: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualModifyTableRequestDto {
    #[serde(default)]
    pub profile_id: Option<String>,
    pub dialect: String,
    #[serde(default)]
    pub database: Option<String>,
    pub table_name: String,
    #[serde(default)]
    pub new_table_name: Option<String>,
    #[serde(default)]
    pub table_comment: Option<String>,
    #[serde(default)]
    pub original_table_comment: Option<String>,
    #[serde(default)]
    pub partition_clause: Option<String>,
    pub original_columns: Vec<VisualColumnSpecDto>,
    pub desired_columns: Vec<VisualColumnSpecDto>,
    #[serde(default)]
    pub original_indexes: Option<Vec<VisualIndexSpecDto>>,
    #[serde(default)]
    pub desired_indexes: Option<Vec<VisualIndexSpecDto>>,
    #[serde(default)]
    pub original_foreign_keys: Option<Vec<VisualForeignKeySpecDto>>,
    #[serde(default)]
    pub desired_foreign_keys: Option<Vec<VisualForeignKeySpecDto>>,
    #[serde(default)]
    pub original_checks: Option<Vec<VisualCheckSpecDto>>,
    #[serde(default)]
    pub desired_checks: Option<Vec<VisualCheckSpecDto>>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualAlterRiskItemDto {
    pub code: String,
    pub severity: String,
    pub target: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VisualModifyTablePlanDto {
    pub dialect: String,
    pub table_name: String,
    pub statements: Vec<String>,
    pub full_sql: String,
    pub destructive_count: usize,
    pub risks: Vec<VisualAlterRiskItemDto>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DataDictionaryExportRequestDto {
    pub profile_id: String,
    pub database: String,
    pub format: String,
    #[serde(default)]
    pub table_filter: Option<String>,
    #[serde(default)]
    pub include_indexes: Option<bool>,
    #[serde(default)]
    pub include_foreign_keys: Option<bool>,
    #[serde(default)]
    pub include_pii_badges: Option<bool>,
    #[serde(default)]
    pub output_path: Option<String>,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DataDictionaryExportResultDto {
    pub database: String,
    pub format: String,
    pub table_count: usize,
    pub column_count: usize,
    pub pii_column_count: usize,
    pub relation_count: usize,
    #[serde(default)]
    pub saved_path: Option<String>,
    pub content: String,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CrossDbColumnMappingDto {
    pub source_column: String,
    pub target_column: String,
    #[serde(default)]
    pub mask_transform: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CrossDbTableSyncRequestDto {
    pub mode: String,
    pub source_profile_id: String,
    pub source_db: String,
    pub source_table: String,
    pub target_profile_id: String,
    pub target_db: String,
    pub target_table: String,
    pub key_columns: Vec<String>,
    #[serde(default)]
    pub column_mappings: Option<Vec<CrossDbColumnMappingDto>>,
    #[serde(default)]
    pub include_inserts: Option<bool>,
    #[serde(default)]
    pub include_updates: Option<bool>,
    #[serde(default)]
    pub include_deletes: Option<bool>,
    #[serde(default)]
    pub max_rows: Option<usize>,
    #[serde(default)]
    pub batch_size: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CrossDbSyncRowSampleDto {
    pub action: String,
    pub key_display: String,
    pub changed_columns: Vec<String>,
    #[serde(default)]
    pub before_preview: Option<String>,
    #[serde(default)]
    pub after_preview: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CrossDbTableSyncResultDto {
    pub mode: String,
    pub source_count: usize,
    pub target_count: usize,
    pub to_insert: usize,
    pub to_update: usize,
    pub to_delete: usize,
    pub unchanged: usize,
    pub applied_rows: usize,
    pub masked_columns: Vec<String>,
    pub samples: Vec<CrossDbSyncRowSampleDto>,
    pub preview_sql: String,
    pub warnings: Vec<String>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSqlUnitTestCaseDto {
    pub name: String,
    #[serde(default)]
    pub setup_sql: Option<String>,
    pub act_sql: String,
    pub assertion_mode: String,
    #[serde(default)]
    pub expected_value: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSqlUnitTestSuiteRequestDto {
    pub profile_id: String,
    #[serde(default)]
    pub database: Option<String>,
    pub suite_name: String,
    pub cases: Vec<StudioSqlUnitTestCaseDto>,
    #[serde(default)]
    pub junit_output_path: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSqlUnitTestCaseOutcomeDto {
    pub name: String,
    pub passed: bool,
    pub duration_ms: u64,
    pub actual_summary: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSqlUnitTestSuiteResultDto {
    pub suite_name: String,
    pub total: usize,
    pub passed: usize,
    pub failed: usize,
    pub rolled_back_cleanly: bool,
    pub duration_ms: u64,
    pub outcomes: Vec<StudioSqlUnitTestCaseOutcomeDto>,
    pub junit_xml: String,
    #[serde(default)]
    pub saved_junit_path: Option<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSarifExportRequestDto {
    pub sql: String,
    #[serde(default)]
    pub dialect: Option<String>,
    #[serde(default)]
    pub source_uri: Option<String>,
    #[serde(default)]
    pub output_path: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioSarifExportResultDto {
    pub issue_count: usize,
    pub error_count: usize,
    pub warning_count: usize,
    pub sarif_json: String,
    #[serde(default)]
    pub saved_path: Option<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FkLookupRequestDto {
    pub profile_id: String,
    pub database: String,
    pub parent_table: String,
    pub parent_column: String,
    #[serde(default)]
    pub label_column: Option<String>,
    #[serde(default)]
    pub keyword: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FkLookupCandidateDto {
    pub value: String,
    pub label: String,
    #[serde(default)]
    pub extra_preview: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioLogicalShardTargetDto {
    pub shard_id: String,
    pub profile_id: String,
    pub database: String,
    #[serde(default)]
    pub physical_table: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioLogicalShardQueryRequestDto {
    pub logical_table: String,
    pub sql: String,
    pub shards: Vec<StudioLogicalShardTargetDto>,
    #[serde(default)]
    pub max_rows_per_shard: Option<usize>,
    #[serde(default)]
    pub max_total_rows: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioShardExecutionStatDto {
    pub shard_id: String,
    pub profile_id: String,
    pub database: String,
    pub row_count: usize,
    pub duration_ms: u64,
    #[serde(default)]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StudioLogicalShardQueryResultDto {
    pub columns: Vec<String>,
    pub rows: Vec<Vec<Value>>,
    pub total_rows: usize,
    pub shard_stats: Vec<StudioShardExecutionStatDto>,
    #[serde(default)]
    pub aggregated_summary: Option<BTreeMap<String, Value>>,
    pub duration_ms: u64,
    pub summary: String,
}

// ============================================================================
// 1 & 2. Competitor Auto-Discovery & Zero-Leak Vault Credential Import
// ============================================================================

fn validate_competitor_import_path(state: &AppState, raw: &str) -> Result<PathBuf, String> {
    let p = Path::new(raw);
    reject_traversal_components(p).map_err(|e| e.to_string())?;
    let canon = canonicalize_existing_path(p).map_err(|e| e.to_string())?;
    if state.is_protected_storage_target(&canon) {
        return Err("安全限制：禁止从内部凭据或状态存储路径导入".to_string());
    }
    if state
        .approved_read_paths
        .read()
        .is_ok_and(|g| g.contains(&canon))
    {
        return Ok(canon);
    }
    let mut allowed_roots = state.canonical_readable_dirs();
    for root in competitor_discovery_roots() {
        if let Ok(c) = canonicalize_existing_path(&root) {
            allowed_roots.push(c);
        }
    }
    let storage_base =
        canonicalize_existing_path(&state.storage_dir).unwrap_or_else(|_| state.storage_dir.clone());
    if canon.starts_with(&storage_base) {
        let safe_subs = [
            storage_base.join("exports"),
            storage_base.join("projects"),
            storage_base.join("docs"),
            storage_base.join("consoles"),
        ];
        if !is_path_within_any_root(&canon, &safe_subs) {
            return Err("安全限制：禁止从工作台内部受保护状态目录读取导入文件".to_string());
        }
    }
    if is_path_within_any_root(&canon, &allowed_roots) {
        return Ok(canon);
    }
    Err(format!(
        "安全限制：仅允许从已授权或标准用户配置目录导入 ({raw})"
    ))
}

pub async fn discover_competitor_configs(
    state: &AppState,
) -> Result<Vec<CompetitorConfigCandidateDto>, String> {
    if !state.effective_mdm_policy().allow_dbeaver_import {
        return Ok(Vec::new());
    }
    let discovered = tokio::task::spawn_blocking(discover_competitor_config_files)
        .await
        .map_err(|e| format!("扫描本地数据库工具配置失败: {e}"))?;

    if let Ok(mut guard) = state.approved_read_paths.write() {
        for item in &discovered {
            if let Ok(canon) = canonicalize_existing_path(Path::new(&item.file_path)) {
                if !state.is_protected_storage_target(&canon) {
                    guard.insert(canon);
                }
            }
        }
    }
    Ok(discovered)
}

pub async fn import_competitor_connections(
    state: &AppState,
    request: CompetitorImportRequestDto,
) -> Result<CompetitorImportResultDto, String> {
    if !state.effective_mdm_policy().allow_dbeaver_import {
        return Err(
            "ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止导入并解密第三方数据库连接配置".to_string(),
        );
    }

    let save_to_workspace = request.save_to_workspace.unwrap_or(true);
    let mut sibling_local_xml: Option<String> = None;

    let raw_content = if let Some(inline) = request
        .content
        .as_deref()
        .filter(|s| !s.trim().is_empty())
    {
        if inline.len() > MAX_COMPETITOR_TEXT_BYTES {
            return Err("安全限制：导入配置文本超过 50MB 上限".to_string());
        }
        inline.to_string()
    } else if let Some(fp) = request
        .file_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let canon = validate_competitor_import_path(state, fp)?;
        let target_file = if canon.is_dir() && request.source_type == CompetitorSourceType::DatagripXml {
            let ds = canon.join("dataSources.xml");
            let idea_ds = canon.join(".idea").join("dataSources.xml");
            if ds.is_file() {
                ds
            } else if idea_ds.is_file() {
                idea_ds
            } else {
                return Err("指定目录中未找到 dataSources.xml".to_string());
            }
        } else {
            canon
        };
        let meta = std::fs::metadata(&target_file)
            .map_err(|e| format!("读取导入文件元信息失败: {e}"))?;
        if meta.len() as usize > MAX_COMPETITOR_TEXT_BYTES {
            return Err("安全限制：导入配置文件超过 50MB 上限".to_string());
        }
        if request.source_type == CompetitorSourceType::DatagripXml {
            if let Some(parent) = target_file.parent() {
                let loc = parent.join("dataSources.local.xml");
                if loc.is_file() && !state.is_protected_storage_target(&loc) {
                    sibling_local_xml = std::fs::read_to_string(&loc).ok();
                }
            }
        }
        std::fs::read_to_string(&target_file)
            .map_err(|e| format!("读取导入配置文件失败: {e}"))?
    } else {
        return Err("请提供待导入的配置文件路径或配置文本内容".to_string());
    };

    let src_type = request.source_type;
    let def_env = request.default_env;
    let parsed_batch = tokio::task::spawn_blocking(move || {
        parse_competitor_connections(src_type, &raw_content, sibling_local_xml.as_deref(), def_env)
    })
    .await
    .map_err(|e| format!("导入解析任务异常: {e}"))?
    .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let fallback_pid = request
        .target_project_id
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| state.default_project_id_pub());

    let parsed_count = parsed_batch.connections.len();
    let mut warnings = parsed_batch.warnings;
    let mut summaries = Vec::with_capacity(parsed_count);
    let mut saved_count = 0usize;
    let mut evicted_ids = Vec::new();
    let mut changed_vault = false;

    for mut item in parsed_batch.connections {
        // Immediately register any decrypted password in Redactor so it can never leak
        if let Some(ref pwd) = item.password {
            if !pwd.is_empty() {
                state.redactor.register_secret(pwd.as_str());
            }
        }

        if let ConnectionMode::Direct(ref mut d)
        | ConnectionMode::Hybrid {
            direct: ref mut d, ..
        } = item.profile.mode
        {
            state.sanitize_direct_config_pub(d);
            let stripped =
                state.strip_disallowed_imported_auxiliary_paths_pub(d, Some(&item.profile.id));
            if !stripped.is_empty() {
                item.warnings.push(format!(
                    "已自动剥离未授权本地辅助路径: {}",
                    stripped.join("、")
                ));
            }
        }

        let target_id = if save_to_workspace {
            let guard = state.connections.read().map_err(|e| e.to_string())?;
            guard
                .iter()
                .find(|p| {
                    p.id == item.profile.id
                        || (p.source_uuid.is_some() && p.source_uuid == item.profile.source_uuid)
                })
                .map(|p| p.id.clone())
                .unwrap_or_else(|| item.profile.id.clone())
        } else {
            item.profile.id.clone()
        };
        item.profile.id = target_id.clone();
        item.profile.project_id = Some(fallback_pid.clone());
        if let Some(env_override) = request.default_env {
            if item.profile.env == EnvLevel::Unknown {
                item.profile.env = env_override;
            }
        }

        let mut stored_in_vault = false;
        if let Some(pwd) = item.password.take().filter(|z| !z.is_empty()) {
            if save_to_workspace {
                // Store into LayeredSecretVault (OS Keychain / DPAPI / AES-GCM) + runtime vault map
                let _ = state
                    .secret_vault
                    .set_secret(&target_id, secret_kinds::DB_PASSWORD, pwd.clone())
                    .await;
                if let Ok(mut session_pwds) = state.passwords.write() {
                    session_pwds.insert(target_id.clone(), pwd.as_str().to_string());
                }
                if let Ok(mut persisted_pwds) = state.persisted_passwords.write() {
                    persisted_pwds.insert(target_id.clone(), pwd.as_str().to_string());
                    changed_vault = true;
                }
                stored_in_vault = true;
            }
        }

        if let ConnectionMode::Direct(ref mut d)
        | ConnectionMode::Hybrid {
            direct: ref mut d, ..
        } = item.profile.mode
        {
            d.has_saved_password = stored_in_vault;
        }

        let (host, port, database, username) = match &item.profile.mode {
            ConnectionMode::Direct(d) | ConnectionMode::Hybrid { direct: d, .. } => (
                d.host.clone().unwrap_or_default(),
                d.port.unwrap_or_else(|| item.profile.db_type.default_port().unwrap_or(0)),
                d.database.clone().unwrap_or_default(),
                d.username.clone().unwrap_or_default(),
            ),
            ConnectionMode::PacerManaged { instance_id, .. } => (
                format!("managed-{instance_id}"),
                0,
                String::new(),
                String::new(),
            ),
        };

        if save_to_workspace {
            let mut guard = state.connections.write().map_err(|e| e.to_string())?;
            if let Some(existing) = guard.iter_mut().find(|p| p.id == target_id) {
                *existing = item.profile.clone();
            } else {
                guard.push(item.profile.clone());
            }
            saved_count += 1;
            evicted_ids.push(target_id.clone());
        }

        let redacted_warnings: Vec<String> = item
            .warnings
            .into_iter()
            .map(|w| state.redactor.redact_text(&w))
            .collect();

        summaries.push(ImportedCompetitorProfileSummaryDto {
            id: target_id,
            name: item.profile.name,
            engine: item.profile.db_type.as_pacer_db_type().to_string(),
            host,
            port,
            database,
            username,
            has_password_stored_in_vault: stored_in_vault,
            source_type: item.source_type,
            warnings: redacted_warnings,
        });
    }

    if save_to_workspace && saved_count > 0 {
        state.remove_active_backends_pub(&evicted_ids).await;
        state.persist_connections_pub()?;
        if changed_vault {
            if let Err(e) = state.persist_vault_pub() {
                warnings.push(state.redactor.redact_text(&e));
            }
        }
    }

    let summary = if save_to_workspace {
        format!(
            "已从 {} 解析 {} 个连接，成功导入工作区 {} 个（跳过 {} 个）",
            request.source_type.as_str(),
            parsed_count,
            saved_count,
            parsed_batch.skipped_count
        )
    } else {
        format!(
            "已预解析 {} 个连接（预览模式，未写入工作区）",
            parsed_count
        )
    };

    Ok(CompetitorImportResultDto {
        source_type: request.source_type,
        parsed_count,
        saved_count,
        skipped_count: parsed_batch.skipped_count,
        profiles: summaries,
        warnings,
        summary,
    })
}

// ============================================================================
// 3. Multi-Dialect Visual `ALTER TABLE` Designer & Risk Analyzer
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum AlterDialectFamily {
    MySql,
    Postgres,
    OracleDm,
    SqlServer,
    Sqlite,
}

impl AlterDialectFamily {
    fn from_dialect_str(raw: &str) -> (Self, DbEngineType) {
        let eng = DbEngineType::from_str_loose(raw);
        let fam = match eng {
            DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase => Self::MySql,
            DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
                Self::Postgres
            }
            DbEngineType::Oracle | DbEngineType::Dameng => Self::OracleDm,
            DbEngineType::SqlServer => Self::SqlServer,
            DbEngineType::Sqlite | DbEngineType::DuckDb => Self::Sqlite,
            _ => {
                let low = raw.trim().to_ascii_lowercase();
                if low.contains("ora") || low.contains("dm") || low.contains("dameng") {
                    return (Self::OracleDm, DbEngineType::Oracle);
                } else if low.contains("pg") || low.contains("post") {
                    return (Self::Postgres, DbEngineType::PostgreSql);
                } else if low.contains("mssql") || low.contains("sqlserver") {
                    return (Self::SqlServer, DbEngineType::SqlServer);
                } else if low.contains("sqlite") {
                    return (Self::Sqlite, DbEngineType::Sqlite);
                } else {
                    Self::MySql
                }
            }
        };
        (fam, eng)
    }
}

fn extract_type_base_and_len(dt: &str) -> (String, Option<u64>) {
    let trimmed = dt.trim().to_ascii_uppercase();
    if let Some((base, rest)) = trimmed.split_once('(') {
        let first_num = rest
            .trim_end_matches(')')
            .split(',')
            .next()
            .and_then(|n| n.trim().parse::<u64>().ok());
        (base.trim().to_string(), first_num)
    } else {
        (trimmed, None)
    }
}

fn type_rank_width(base: &str) -> Option<u8> {
    match base {
        "TINYINT" | "INT1" => Some(1),
        "SMALLINT" | "INT2" => Some(2),
        "MEDIUMINT" => Some(3),
        "INT" | "INTEGER" | "INT4" => Some(4),
        "BIGINT" | "INT8" => Some(8),
        "FLOAT" | "REAL" | "FLOAT4" => Some(5),
        "DOUBLE" | "DOUBLE PRECISION" | "FLOAT8" => Some(9),
        _ => None,
    }
}

fn is_type_narrowing(old_dt: &str, new_dt: &str) -> bool {
    let (old_base, old_len) = extract_type_base_and_len(old_dt);
    let (new_base, new_len) = extract_type_base_and_len(new_dt);

    if old_base == new_base {
        if let (Some(ol), Some(nl)) = (old_len, new_len) {
            return nl < ol;
        }
        return false;
    }
    if (old_base.contains("TEXT") || old_base == "CLOB" || old_base == "JSON" || old_base == "JSONB")
        && (new_base.contains("CHAR") || new_base.contains("INT"))
    {
        return true;
    }
    if let (Some(ow), Some(nw)) = (type_rank_width(&old_base), type_rank_width(&new_base)) {
        return nw < ow;
    }
    false
}

fn normalize_opt_str(opt: &Option<String>) -> Option<&str> {
    opt.as_deref().map(str::trim).filter(|s| !s.is_empty())
}

fn validate_sql_type_token(raw_type: &str) -> Result<String, String> {
    let t = raw_type.trim();
    if t.is_empty() || t.len() > 128 {
        return Err("字段数据类型不能为空或超长".to_string());
    }
    if t.contains(';') || t.contains("--") || t.contains("/*") {
        return Err(format!("字段数据类型包含非法字符: {t}"));
    }
    Ok(t.to_string())
}

fn format_default_clause(raw_def: &str, engine: &DbEngineType) -> String {
    let t = raw_def.trim();
    let up = t.to_ascii_uppercase();
    if up == "NULL"
        || up == "CURRENT_TIMESTAMP"
        || up == "CURRENT_TIMESTAMP()"
        || up == "NOW()"
        || up == "GETDATE()"
        || up == "SYSDATE"
        || up == "TRUE"
        || up == "FALSE"
        || t.parse::<f64>().is_ok()
        || (t.starts_with('\'') && t.ends_with('\'') && t.len() >= 2 && !t[1..t.len() - 1].contains('\''))
        || (t.starts_with('(') && t.ends_with(')'))
    {
        t.to_string()
    } else {
        sql_literal(&Value::String(t.to_string()), engine)
    }
}

fn format_mysql_column_def(col: &VisualColumnSpecDto, engine: &DbEngineType, include_pk_inline: bool) -> Result<String, String> {
    let q_name = quote_ident(&col.name, engine);
    let dtype = validate_sql_type_token(&col.data_type)?;
    let mut parts = vec![q_name, dtype];
    parts.push(if col.nullable && !col.primary_key.unwrap_or(false) {
        "NULL".to_string()
    } else {
        "NOT NULL".to_string()
    });
    if col.auto_increment.unwrap_or(false) {
        parts.push("AUTO_INCREMENT".to_string());
    }
    if let Some(def) = normalize_opt_str(&col.default_value) {
        parts.push(format!("DEFAULT {}", format_default_clause(def, engine)));
    }
    if include_pk_inline && col.primary_key.unwrap_or(false) {
        parts.push("PRIMARY KEY".to_string());
    }
    if let Some(cmt) = normalize_opt_str(&col.comment) {
        parts.push(format!(
            "COMMENT {}",
            sql_literal(&Value::String(cmt.to_string()), engine)
        ));
    }
    Ok(parts.join(" "))
}

pub fn generate_modify_table_alter_ddl(
    request: VisualModifyTableRequestDto,
) -> Result<VisualModifyTablePlanDto, String> {
    let table_raw = request.table_name.trim();
    if table_raw.is_empty() {
        return Err("目标表名不能为空".to_string());
    }
    let (family, engine) = AlterDialectFamily::from_dialect_str(&request.dialect);
    let db_prefix = request.database.as_deref().unwrap_or("");
    let q_table = quote_table(db_prefix, table_raw, &engine);

    let mut statements: Vec<String> = Vec::new();
    let mut risks: Vec<VisualAlterRiskItemDto> = Vec::new();

    // Index original items by name (case-insensitive fallback)
    let find_orig_col = |orig_key: &str| -> Option<&VisualColumnSpecDto> {
        request
            .original_columns
            .iter()
            .find(|c| c.name == orig_key || c.name.eq_ignore_ascii_case(orig_key))
    };

    let orig_fks = request.original_foreign_keys.as_deref().unwrap_or(&[]);
    let desired_fks = request.desired_foreign_keys.as_deref().unwrap_or(&[]);
    let orig_checks = request.original_checks.as_deref().unwrap_or(&[]);
    let desired_checks = request.desired_checks.as_deref().unwrap_or(&[]);
    let orig_indexes = request.original_indexes.as_deref().unwrap_or(&[]);
    let desired_indexes = request.desired_indexes.as_deref().unwrap_or(&[]);

    // 1. Foreign Keys to drop (explicit `drop == true`, missing from desired, or modified)
    let mut fks_to_add: Vec<&VisualForeignKeySpecDto> = Vec::new();
    let mut handled_orig_fks: HashSet<String> = HashSet::new();
    for dfk in desired_fks {
        let lookup = normalize_opt_str(&dfk.original_name).unwrap_or(&dfk.name);
        let orig_opt = orig_fks
            .iter()
            .find(|o| o.name.eq_ignore_ascii_case(lookup));
        if let Some(ofk) = orig_opt {
            handled_orig_fks.insert(ofk.name.to_ascii_lowercase());
            if dfk.drop.unwrap_or(false) {
                emit_drop_fk(&mut statements, family, &engine, &q_table, &ofk.name);
            } else if ofk.name != dfk.name
                || ofk.columns != dfk.columns
                || ofk.ref_table != dfk.ref_table
                || ofk.ref_columns != dfk.ref_columns
                || normalize_opt_str(&ofk.on_delete) != normalize_opt_str(&dfk.on_delete)
                || normalize_opt_str(&ofk.on_update) != normalize_opt_str(&dfk.on_update)
            {
                emit_drop_fk(&mut statements, family, &engine, &q_table, &ofk.name);
                fks_to_add.push(dfk);
            }
        } else if !dfk.drop.unwrap_or(false) {
            fks_to_add.push(dfk);
        }
    }
    if request.desired_foreign_keys.is_some() {
        for ofk in orig_fks {
            if !handled_orig_fks.contains(&ofk.name.to_ascii_lowercase()) {
                emit_drop_fk(&mut statements, family, &engine, &q_table, &ofk.name);
            }
        }
    }

    // 2. Check constraints to drop / add
    let mut checks_to_add: Vec<&VisualCheckSpecDto> = Vec::new();
    let mut handled_orig_checks: HashSet<String> = HashSet::new();
    for dchk in desired_checks {
        let lookup = normalize_opt_str(&dchk.original_name).unwrap_or(&dchk.name);
        let orig_opt = orig_checks
            .iter()
            .find(|o| o.name.eq_ignore_ascii_case(lookup));
        if let Some(ochk) = orig_opt {
            handled_orig_checks.insert(ochk.name.to_ascii_lowercase());
            if dchk.drop.unwrap_or(false) {
                emit_drop_check(&mut statements, family, &engine, &q_table, &ochk.name);
            } else if ochk.name != dchk.name
                || ochk.expression.trim() != dchk.expression.trim()
            {
                emit_drop_check(&mut statements, family, &engine, &q_table, &ochk.name);
                checks_to_add.push(dchk);
            }
        } else if !dchk.drop.unwrap_or(false) {
            checks_to_add.push(dchk);
        }
    }
    if request.desired_checks.is_some() {
        for ochk in orig_checks {
            if !handled_orig_checks.contains(&ochk.name.to_ascii_lowercase()) {
                emit_drop_check(&mut statements, family, &engine, &q_table, &ochk.name);
            }
        }
    }

    // 3. Indexes to drop / add
    let mut indexes_to_add: Vec<&VisualIndexSpecDto> = Vec::new();
    let mut handled_orig_indexes: HashSet<String> = HashSet::new();
    for didx in desired_indexes {
        let lookup = normalize_opt_str(&didx.original_name).unwrap_or(&didx.name);
        let orig_opt = orig_indexes
            .iter()
            .find(|o| o.name.eq_ignore_ascii_case(lookup));
        if let Some(oidx) = orig_opt {
            handled_orig_indexes.insert(oidx.name.to_ascii_lowercase());
            if didx.drop.unwrap_or(false) {
                emit_drop_index(&mut statements, family, &engine, &q_table, &oidx.name);
            } else if oidx.name != didx.name
                || oidx.columns != didx.columns
                || oidx.unique != didx.unique
            {
                emit_drop_index(&mut statements, family, &engine, &q_table, &oidx.name);
                indexes_to_add.push(didx);
            }
        } else if !didx.drop.unwrap_or(false) {
            indexes_to_add.push(didx);
        }
    }
    if request.desired_indexes.is_some() {
        for oidx in orig_indexes {
            if !handled_orig_indexes.contains(&oidx.name.to_ascii_lowercase()) {
                emit_drop_index(&mut statements, family, &engine, &q_table, &oidx.name);
            }
        }
    }

    // 4. Column Drops, Renames, Modifications, and Additions
    let mut handled_orig_cols: HashSet<String> = HashSet::new();
    let mut cols_to_drop: Vec<String> = Vec::new();
    let mut sqlite_needs_shadow_rebuild = false;

    for dcol in &request.desired_columns {
        let lookup_key = normalize_opt_str(&dcol.original_name).unwrap_or(&dcol.name);
        if let Some(ocol) = find_orig_col(lookup_key) {
            handled_orig_cols.insert(ocol.name.to_ascii_lowercase());
            if dcol.drop.unwrap_or(false) {
                cols_to_drop.push(ocol.name.clone());
                continue;
            }
        }
    }
    for ocol in &request.original_columns {
        if !handled_orig_cols.contains(&ocol.name.to_ascii_lowercase()) {
            cols_to_drop.push(ocol.name.clone());
        }
    }

    for drop_col_name in &cols_to_drop {
        risks.push(VisualAlterRiskItemDto {
            code: "DATA_LOSS_RISK".to_string(),
            severity: "HIGH".to_string(),
            target: format!("{table_raw}.{drop_col_name}"),
            message: format!("删除字段 `{drop_col_name}` 将永久丢失该列全部历史数据"),
        });
        let q_col = quote_ident(drop_col_name, &engine);
        statements.push(format!("ALTER TABLE {q_table} DROP COLUMN {q_col};"));
    }

    for dcol in &request.desired_columns {
        if dcol.drop.unwrap_or(false) {
            continue;
        }
        let dtype = validate_sql_type_token(&dcol.data_type)?;
        let lookup_key = normalize_opt_str(&dcol.original_name).unwrap_or(&dcol.name);

        if let Some(ocol) = find_orig_col(lookup_key) {
            let renamed = ocol.name != dcol.name;
            let type_changed = !ocol.data_type.trim().eq_ignore_ascii_case(dtype.trim());
            let null_changed = ocol.nullable != dcol.nullable;
            let def_changed =
                normalize_opt_str(&ocol.default_value) != normalize_opt_str(&dcol.default_value);
            let cmt_changed = normalize_opt_str(&ocol.comment) != normalize_opt_str(&dcol.comment);
            let auto_changed =
                ocol.auto_increment.unwrap_or(false) != dcol.auto_increment.unwrap_or(false);

            if type_changed {
                if is_type_narrowing(&ocol.data_type, &dtype) {
                    risks.push(VisualAlterRiskItemDto {
                        code: "DATA_LOSS_RISK".to_string(),
                        severity: "HIGH".to_string(),
                        target: format!("{table_raw}.{}", dcol.name),
                        message: format!(
                            "字段 `{}` 类型从 `{}` 收窄为 `{}`，可能导致截断或转换失败",
                            dcol.name, ocol.data_type, dtype
                        ),
                    });
                }
                risks.push(VisualAlterRiskItemDto {
                    code: "TABLE_REBUILD_LOCK".to_string(),
                    severity: "MEDIUM".to_string(),
                    target: format!("{table_raw}.{}", dcol.name),
                    message: format!(
                        "修改字段 `{}` 数据类型 (`{}` -> `{}`) 可能触发全表重组与元数据排他锁",
                        dcol.name, ocol.data_type, dtype
                    ),
                });
            }

            if ocol.nullable && !dcol.nullable && normalize_opt_str(&dcol.default_value).is_none() {
                risks.push(VisualAlterRiskItemDto {
                    code: "DATA_LOSS_RISK".to_string(),
                    severity: "HIGH".to_string(),
                    target: format!("{table_raw}.{}", dcol.name),
                    message: format!(
                        "字段 `{}` 变更为 NOT NULL 但未设置默认值，若存量数据含 NULL 将执行失败",
                        dcol.name
                    ),
                });
            }

            if !renamed && !type_changed && !null_changed && !def_changed && !cmt_changed && !auto_changed {
                continue;
            }

            match family {
                AlterDialectFamily::MySql => {
                    let col_def = format_mysql_column_def(dcol, &engine, false)?;
                    if renamed {
                        let q_old = quote_ident(&ocol.name, &engine);
                        statements.push(format!(
                            "ALTER TABLE {q_table} CHANGE COLUMN {q_old} {col_def};"
                        ));
                    } else {
                        statements.push(format!("ALTER TABLE {q_table} MODIFY COLUMN {col_def};"));
                    }
                }
                AlterDialectFamily::Postgres => {
                    let q_new = quote_ident(&dcol.name, &engine);
                    if renamed {
                        let q_old = quote_ident(&ocol.name, &engine);
                        statements.push(format!(
                            "ALTER TABLE {q_table} RENAME COLUMN {q_old} TO {q_new};"
                        ));
                    }
                    if type_changed {
                        statements.push(format!(
                            "ALTER TABLE {q_table} ALTER COLUMN {q_new} TYPE {dtype};"
                        ));
                    }
                    if null_changed {
                        let act = if dcol.nullable {
                            "DROP NOT NULL"
                        } else {
                            "SET NOT NULL"
                        };
                        statements.push(format!(
                            "ALTER TABLE {q_table} ALTER COLUMN {q_new} {act};"
                        ));
                    }
                    if def_changed {
                        if let Some(def) = normalize_opt_str(&dcol.default_value) {
                            statements.push(format!(
                                "ALTER TABLE {q_table} ALTER COLUMN {q_new} SET DEFAULT {};",
                                format_default_clause(def, &engine)
                            ));
                        } else {
                            statements.push(format!(
                                "ALTER TABLE {q_table} ALTER COLUMN {q_new} DROP DEFAULT;"
                            ));
                        }
                    }
                    if cmt_changed {
                        let cmt_lit = match normalize_opt_str(&dcol.comment) {
                            Some(c) => sql_literal(&Value::String(c.to_string()), &engine),
                            None => "NULL".to_string(),
                        };
                        statements.push(format!(
                            "COMMENT ON COLUMN {q_table}.{q_new} IS {cmt_lit};"
                        ));
                    }
                }
                AlterDialectFamily::OracleDm => {
                    let q_new = quote_ident(&dcol.name, &engine);
                    if renamed {
                        let q_old = quote_ident(&ocol.name, &engine);
                        statements.push(format!(
                            "ALTER TABLE {q_table} RENAME COLUMN {q_old} TO {q_new};"
                        ));
                    }
                    if type_changed || null_changed || def_changed {
                        let mut spec = format!("{q_new} {dtype}");
                        if def_changed {
                            if let Some(def) = normalize_opt_str(&dcol.default_value) {
                                spec.push_str(&format!(
                                    " DEFAULT {}",
                                    format_default_clause(def, &engine)
                                ));
                            } else {
                                spec.push_str(" DEFAULT NULL");
                            }
                        }
                        if null_changed {
                            spec.push_str(if dcol.nullable { " NULL" } else { " NOT NULL" });
                        }
                        statements.push(format!("ALTER TABLE {q_table} MODIFY ({spec});"));
                    }
                    if cmt_changed {
                        let cmt_str = normalize_opt_str(&dcol.comment).unwrap_or("");
                        let cmt_lit = sql_literal(&Value::String(cmt_str.to_string()), &engine);
                        statements.push(format!(
                            "COMMENT ON COLUMN {q_table}.{q_new} IS {cmt_lit};"
                        ));
                    }
                }
                AlterDialectFamily::SqlServer => {
                    let q_new = quote_ident(&dcol.name, &engine);
                    if renamed {
                        let old_target = format!("{}.{}", table_raw.replace('\'', "''"), ocol.name.replace('\'', "''"));
                        let new_col_escaped = dcol.name.replace('\'', "''");
                        statements.push(format!(
                            "EXEC sp_rename '{old_target}', '{new_col_escaped}', 'COLUMN';"
                        ));
                    }
                    if type_changed || null_changed {
                        let null_sql = if dcol.nullable { "NULL" } else { "NOT NULL" };
                        statements.push(format!(
                            "ALTER TABLE {q_table} ALTER COLUMN {q_new} {dtype} {null_sql};"
                        ));
                    }
                    if def_changed {
                        if let Some(def) = normalize_opt_str(&dcol.default_value) {
                            let df_name = quote_ident(&format!("DF_{}_{}", table_raw, dcol.name), &engine);
                            statements.push(format!(
                                "ALTER TABLE {q_table} ADD CONSTRAINT {df_name} DEFAULT {} FOR {q_new};",
                                format_default_clause(def, &engine)
                            ));
                        }
                    }
                }
                AlterDialectFamily::Sqlite => {
                    if renamed && !type_changed && !null_changed && !def_changed {
                        let q_old = quote_ident(&ocol.name, &engine);
                        let q_new = quote_ident(&dcol.name, &engine);
                        statements.push(format!(
                            "ALTER TABLE {q_table} RENAME COLUMN {q_old} TO {q_new};"
                        ));
                    } else if type_changed || null_changed || def_changed {
                        sqlite_needs_shadow_rebuild = true;
                    }
                }
            }
        } else {
            // Added column
            if !dcol.nullable && normalize_opt_str(&dcol.default_value).is_none() && !dcol.auto_increment.unwrap_or(false) {
                risks.push(VisualAlterRiskItemDto {
                    code: "DATA_LOSS_RISK".to_string(),
                    severity: "HIGH".to_string(),
                    target: format!("{table_raw}.{}", dcol.name),
                    message: format!(
                        "新增非空字段 `{}` 未配置默认值，非空存量表执行将报错阻断",
                        dcol.name
                    ),
                });
            }

            let q_col = quote_ident(&dcol.name, &engine);
            match family {
                AlterDialectFamily::MySql => {
                    let col_def = format_mysql_column_def(dcol, &engine, true)?;
                    statements.push(format!("ALTER TABLE {q_table} ADD COLUMN {col_def};"));
                }
                AlterDialectFamily::Postgres | AlterDialectFamily::Sqlite => {
                    let mut def_parts = vec![q_col.clone(), dtype];
                    if !dcol.nullable {
                        def_parts.push("NOT NULL".to_string());
                    }
                    if let Some(def) = normalize_opt_str(&dcol.default_value) {
                        def_parts.push(format!("DEFAULT {}", format_default_clause(def, &engine)));
                    }
                    if dcol.primary_key.unwrap_or(false) && family == AlterDialectFamily::Sqlite {
                        def_parts.push("PRIMARY KEY".to_string());
                    }
                    statements.push(format!(
                        "ALTER TABLE {q_table} ADD COLUMN {};",
                        def_parts.join(" ")
                    ));
                    if family == AlterDialectFamily::Postgres {
                        if let Some(cmt) = normalize_opt_str(&dcol.comment) {
                            statements.push(format!(
                                "COMMENT ON COLUMN {q_table}.{q_col} IS {};",
                                sql_literal(&Value::String(cmt.to_string()), &engine)
                            ));
                        }
                    }
                }
                AlterDialectFamily::OracleDm => {
                    let mut def_parts = vec![q_col.clone(), dtype];
                    if let Some(def) = normalize_opt_str(&dcol.default_value) {
                        def_parts.push(format!("DEFAULT {}", format_default_clause(def, &engine)));
                    }
                    if !dcol.nullable {
                        def_parts.push("NOT NULL".to_string());
                    }
                    statements.push(format!(
                        "ALTER TABLE {q_table} ADD ({});",
                        def_parts.join(" ")
                    ));
                    if let Some(cmt) = normalize_opt_str(&dcol.comment) {
                        statements.push(format!(
                            "COMMENT ON COLUMN {q_table}.{q_col} IS {};",
                            sql_literal(&Value::String(cmt.to_string()), &engine)
                        ));
                    }
                }
                AlterDialectFamily::SqlServer => {
                    let mut def_parts = vec![q_col, dtype];
                    if dcol.auto_increment.unwrap_or(false) {
                        def_parts.push("IDENTITY(1,1)".to_string());
                    }
                    def_parts.push(if dcol.nullable {
                        "NULL".to_string()
                    } else {
                        "NOT NULL".to_string()
                    });
                    if let Some(def) = normalize_opt_str(&dcol.default_value) {
                        def_parts.push(format!("DEFAULT {}", format_default_clause(def, &engine)));
                    }
                    statements.push(format!(
                        "ALTER TABLE {q_table} ADD {};",
                        def_parts.join(" ")
                    ));
                }
            }
        }
    }

    // SQLite shadow-table rebuild script when column types/nullability/defaults were modified
    if family == AlterDialectFamily::Sqlite && sqlite_needs_shadow_rebuild {
        risks.push(VisualAlterRiskItemDto {
            code: "TABLE_REBUILD_LOCK".to_string(),
            severity: "HIGH".to_string(),
            target: table_raw.to_string(),
            message: "SQLite 不支持原地修改列类型或非空约束，已生成影子表重建迁移脚本".to_string(),
        });
        let shadow_name = format!("{table_raw}__rebuild_tmp");
        let q_shadow = quote_table(db_prefix, &shadow_name, &engine);
        let mut shadow_cols = Vec::new();
        let mut copy_new_cols = Vec::new();
        let mut copy_old_cols = Vec::new();
        for dcol in request.desired_columns.iter().filter(|c| !c.drop.unwrap_or(false)) {
            let dtype = validate_sql_type_token(&dcol.data_type)?;
            let mut cdef = format!("{} {dtype}", quote_ident(&dcol.name, &engine));
            if dcol.primary_key.unwrap_or(false) {
                cdef.push_str(" PRIMARY KEY");
            }
            if !dcol.nullable {
                cdef.push_str(" NOT NULL");
            }
            if let Some(def) = normalize_opt_str(&dcol.default_value) {
                cdef.push_str(&format!(" DEFAULT {}", format_default_clause(def, &engine)));
            }
            shadow_cols.push(cdef);

            let lookup = normalize_opt_str(&dcol.original_name).unwrap_or(&dcol.name);
            if let Some(ocol) = find_orig_col(lookup) {
                copy_new_cols.push(quote_ident(&dcol.name, &engine));
                copy_old_cols.push(quote_ident(&ocol.name, &engine));
            }
        }
        statements.clear();
        statements.push(format!(
            "CREATE TABLE {q_shadow} ({});",
            shadow_cols.join(", ")
        ));
        if !copy_new_cols.is_empty() {
            statements.push(format!(
                "INSERT INTO {q_shadow} ({}) SELECT {} FROM {q_table};",
                copy_new_cols.join(", "),
                copy_old_cols.join(", ")
            ));
        }
        statements.push(format!("DROP TABLE {q_table};"));
        statements.push(format!(
            "ALTER TABLE {q_shadow} RENAME TO {};",
            quote_ident(table_raw, &engine)
        ));
    }

    // 5. Recreate / Add Indexes, Checks, and Foreign Keys
    for idx in indexes_to_add {
        if idx.columns.is_empty() {
            continue;
        }
        let q_idx = quote_ident(&idx.name, &engine);
        let q_cols = idx
            .columns
            .iter()
            .map(|c| quote_ident(c, &engine))
            .collect::<Vec<_>>()
            .join(", ");
        let uniq = if idx.unique { "UNIQUE " } else { "" };
        statements.push(format!("CREATE {uniq}INDEX {q_idx} ON {q_table} ({q_cols});"));
    }

    for chk in checks_to_add {
        if family == AlterDialectFamily::Sqlite {
            continue;
        }
        let expr = chk.expression.trim();
        if expr.is_empty() || expr.contains(';') {
            return Err(format!("CHECK 约束表达式非法: {}", chk.name));
        }
        let q_chk = quote_ident(&chk.name, &engine);
        statements.push(format!(
            "ALTER TABLE {q_table} ADD CONSTRAINT {q_chk} CHECK ({expr});"
        ));
    }

    for fk in fks_to_add {
        if family == AlterDialectFamily::Sqlite || fk.columns.is_empty() || fk.ref_columns.is_empty() {
            continue;
        }
        let q_fk = quote_ident(&fk.name, &engine);
        let q_cols = fk
            .columns
            .iter()
            .map(|c| quote_ident(c, &engine))
            .collect::<Vec<_>>()
            .join(", ");
        let q_ref_tbl = quote_table(db_prefix, &fk.ref_table, &engine);
        let q_ref_cols = fk
            .ref_columns
            .iter()
            .map(|c| quote_ident(c, &engine))
            .collect::<Vec<_>>()
            .join(", ");
        let mut clause = format!(
            "ALTER TABLE {q_table} ADD CONSTRAINT {q_fk} FOREIGN KEY ({q_cols}) REFERENCES {q_ref_tbl} ({q_ref_cols})"
        );
        if let Some(od) = normalize_opt_str(&fk.on_delete) {
            let up = od.to_ascii_uppercase();
            if matches!(up.as_str(), "CASCADE" | "SET NULL" | "RESTRICT" | "NO ACTION" | "SET DEFAULT") {
                clause.push_str(&format!(" ON DELETE {up}"));
            }
        }
        if let Some(ou) = normalize_opt_str(&fk.on_update) {
            let up = ou.to_ascii_uppercase();
            if matches!(up.as_str(), "CASCADE" | "SET NULL" | "RESTRICT" | "NO ACTION" | "SET DEFAULT") {
                clause.push_str(&format!(" ON UPDATE {up}"));
            }
        }
        clause.push(';');
        statements.push(clause);
    }

    // 6. Table Comment & Partition Clause
    if request.table_comment.is_some()
        && normalize_opt_str(&request.table_comment)
            != normalize_opt_str(&request.original_table_comment)
    {
        let cmt = normalize_opt_str(&request.table_comment).unwrap_or("");
        let cmt_lit = sql_literal(&Value::String(cmt.to_string()), &engine);
        match family {
            AlterDialectFamily::MySql => {
                statements.push(format!("ALTER TABLE {q_table} COMMENT = {cmt_lit};"));
            }
            AlterDialectFamily::Postgres | AlterDialectFamily::OracleDm => {
                statements.push(format!("COMMENT ON TABLE {q_table} IS {cmt_lit};"));
            }
            AlterDialectFamily::SqlServer | AlterDialectFamily::Sqlite => {}
        }
    }

    if let Some(part) = normalize_opt_str(&request.partition_clause) {
        if part.contains(';') {
            return Err("分区子句不能包含分号".to_string());
        }
        risks.push(VisualAlterRiskItemDto {
            code: "TABLE_REBUILD_LOCK".to_string(),
            severity: "HIGH".to_string(),
            target: table_raw.to_string(),
            message: "变更表分区策略将触发全表物理重分布与表级锁定".to_string(),
        });
        let clean_part = part
            .strip_prefix("PARTITION BY ")
            .or_else(|| part.strip_prefix("partition by "))
            .unwrap_or(part);
        if family == AlterDialectFamily::MySql {
            statements.push(format!("ALTER TABLE {q_table} PARTITION BY {clean_part};"));
        } else {
            statements.push(format!("-- 分区变更计划 ({}): PARTITION BY {clean_part}", request.dialect));
        }
    }

    // 7. Table Rename (last)
    if let Some(new_tbl) = normalize_opt_str(&request.new_table_name) {
        if new_tbl != table_raw {
            risks.push(VisualAlterRiskItemDto {
                code: "TABLE_RENAME_IMPACT".to_string(),
                severity: "MEDIUM".to_string(),
                target: table_raw.to_string(),
                message: format!("表重命名 (`{table_raw}` -> `{new_tbl}`) 可能导致视图、存储过程或应用 SQL 失效"),
            });
            match family {
                AlterDialectFamily::SqlServer => {
                    statements.push(format!(
                        "EXEC sp_rename '{}', '{}';",
                        table_raw.replace('\'', "''"),
                        new_tbl.replace('\'', "''")
                    ));
                }
                _ => {
                    let q_new_tbl = quote_ident(new_tbl, &engine);
                    statements.push(format!("ALTER TABLE {q_table} RENAME TO {q_new_tbl};"));
                }
            }
        }
    }

    let destructive_count = risks
        .iter()
        .filter(|r| r.severity == "HIGH" || r.code == "DATA_LOSS_RISK")
        .count();
    let full_sql = if statements.is_empty() {
        "-- 未检测到表结构差异，无需生成 ALTER 语句".to_string()
    } else {
        statements.join("\n")
    };
    let summary = format!(
        "已针对 {} 生成 {} 条 ALTER 语句（高危变更 {} 项，风险提示 {} 项）",
        request.dialect,
        statements.len(),
        destructive_count,
        risks.len()
    );

    Ok(VisualModifyTablePlanDto {
        dialect: request.dialect,
        table_name: table_raw.to_string(),
        statements,
        full_sql,
        destructive_count,
        risks,
        summary,
    })
}

fn emit_drop_fk(
    stmts: &mut Vec<String>,
    family: AlterDialectFamily,
    engine: &DbEngineType,
    q_table: &str,
    fk_name: &str,
) {
    if family == AlterDialectFamily::Sqlite {
        return;
    }
    let q_fk = quote_ident(fk_name, engine);
    match family {
        AlterDialectFamily::MySql => {
            stmts.push(format!("ALTER TABLE {q_table} DROP FOREIGN KEY {q_fk};"));
        }
        _ => {
            stmts.push(format!("ALTER TABLE {q_table} DROP CONSTRAINT {q_fk};"));
        }
    }
}

fn emit_drop_check(
    stmts: &mut Vec<String>,
    family: AlterDialectFamily,
    engine: &DbEngineType,
    q_table: &str,
    chk_name: &str,
) {
    if family == AlterDialectFamily::Sqlite {
        return;
    }
    let q_chk = quote_ident(chk_name, engine);
    match family {
        AlterDialectFamily::MySql => {
            stmts.push(format!("ALTER TABLE {q_table} DROP CHECK {q_chk};"));
        }
        _ => {
            stmts.push(format!("ALTER TABLE {q_table} DROP CONSTRAINT {q_chk};"));
        }
    }
}

fn emit_drop_index(
    stmts: &mut Vec<String>,
    family: AlterDialectFamily,
    engine: &DbEngineType,
    q_table: &str,
    idx_name: &str,
) {
    let q_idx = quote_ident(idx_name, engine);
    match family {
        AlterDialectFamily::MySql | AlterDialectFamily::SqlServer => {
            stmts.push(format!("DROP INDEX {q_idx} ON {q_table};"));
        }
        AlterDialectFamily::Postgres | AlterDialectFamily::Sqlite => {
            stmts.push(format!("DROP INDEX IF EXISTS {q_idx};"));
        }
        AlterDialectFamily::OracleDm => {
            stmts.push(format!("DROP INDEX {q_idx};"));
        }
    }
}

// ============================================================================
// 4. Interactive Offline HTML (with Embedded SVG ER Diagram) & Markdown Dictionary
// ============================================================================

struct DictTableEntry {
    meta: TableMeta,
    columns: Vec<(ColumnMeta, Option<&'static str>)>,
    indexes: Vec<IndexMeta>,
    foreign_keys: Vec<ForeignKeyMeta>,
}

/// Classifies PII sensitivity category (`phone`, `id_card`, `bank_card`, `email`, `secret`).
pub fn classify_column_pii_badge(col: &ColumnMeta) -> Option<&'static str> {
    let combined = format!(
        "{} {} {}",
        col.name.to_ascii_lowercase(),
        col.comment.as_deref().unwrap_or("").to_ascii_lowercase(),
        col.masking_rule.as_deref().unwrap_or("").to_ascii_lowercase()
    );
    if combined.contains("password")
        || combined.contains("passwd")
        || combined.contains("secret")
        || combined.contains("api_key")
        || combined.contains("private_key")
        || combined.contains("access_token")
        || combined.contains("refresh_token")
        || combined.contains("密码")
        || combined.contains("密钥")
    {
        Some("secret")
    } else if combined.contains("id_card")
        || combined.contains("idcard")
        || combined.contains("cert_no")
        || combined.contains("ssn")
        || combined.contains("passport")
        || combined.contains("身份证")
        || combined.contains("证件号")
    {
        Some("id_card")
    } else if combined.contains("bank_card")
        || combined.contains("card_no")
        || combined.contains("credit_card")
        || combined.contains("iban")
        || combined.contains("银行卡")
    {
        Some("bank_card")
    } else if combined.contains("phone")
        || combined.contains("mobile")
        || combined.contains("cellphone")
        || combined == "tel"
        || combined.contains("_tel")
        || combined.contains("手机号")
        || combined.contains("联系电话")
    {
        Some("phone")
    } else if combined.contains("email")
        || combined.contains("e_mail")
        || combined.contains("邮箱")
    {
        Some("email")
    } else {
        None
    }
}

fn html_escape(raw: &str) -> String {
    raw.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#39;")
}

fn md_escape_cell(raw: &str) -> String {
    raw.replace('|', "\\|").replace(['\r', '\n'], " ")
}

fn render_dictionary_svg_er(entries: &[DictTableEntry]) -> String {
    if entries.is_empty() {
        return String::new();
    }
    let cols_per_row = 3usize;
    let box_w = 240i32;
    let gap_x = 70i32;
    let gap_y = 48i32;
    let pad = 24i32;

    let mut positions: HashMap<String, (i32, i32, i32)> = HashMap::new();
    let mut row_y = pad;
    let mut row_max_h = 0i32;

    for (idx, entry) in entries.iter().take(24).enumerate() {
        let col_idx = idx % cols_per_row;
        if idx > 0 && col_idx == 0 {
            row_y += row_max_h + gap_y;
            row_max_h = 0;
        }
        let shown_cols = entry.columns.len().min(7) as i32;
        let box_h = 38 + shown_cols * 20 + 12;
        row_max_h = row_max_h.max(box_h);
        let x = pad + (col_idx as i32) * (box_w + gap_x);
        positions.insert(entry.meta.name.clone(), (x, row_y, box_h));
    }

    let svg_w = pad * 2 + (entries.len().min(cols_per_row) as i32) * box_w
        + ((entries.len().min(cols_per_row).saturating_sub(1)) as i32) * gap_x;
    let svg_h = (row_y + row_max_h + pad).max(160);

    let mut svg = format!(
        r##"<svg class="er-svg" viewBox="0 0 {svg_w} {svg_h}" width="{svg_w}" height="{svg_h}" xmlns="http://www.w3.org/2000/svg" role="img" aria-label="ER Diagram">
  <defs>
    <marker id="er-arrow" markerWidth="8" markerHeight="8" refX="7" refY="4" orient="auto">
      <path d="M0,1 L7,4 L0,7 Z" fill="#3b82f6" />
    </marker>
  </defs>"##
    );

    // Draw FK relation curves first (behind table cards)
    for entry in entries.iter().take(24) {
        let Some(&(sx, sy, sh)) = positions.get(&entry.meta.name) else {
            continue;
        };
        for fk in &entry.foreign_keys {
            if let Some(&(tx, ty, th)) = positions.get(&fk.referenced_table) {
                if entry.meta.name == fk.referenced_table {
                    continue;
                }
                let (x1, x2) = if sx <= tx {
                    (sx + box_w, tx)
                } else {
                    (sx, tx + box_w)
                };
                let y1 = sy + sh / 2;
                let y2 = ty + th / 2;
                let cx = (x1 + x2) / 2;
                svg.push_str(&format!(
                    "\n  <path d=\"M{x1},{y1} C{cx},{y1} {cx},{y2} {x2},{y2}\" fill=\"none\" stroke=\"#3b82f6\" stroke-width=\"1.6\" stroke-dasharray=\"4,2\" marker-end=\"url(#er-arrow)\" />"
                ));
            }
        }
    }

    // Draw table nodes
    for entry in entries.iter().take(24) {
        let Some(&(x, y, h)) = positions.get(&entry.meta.name) else {
            continue;
        };
        let tname = html_escape(&entry.meta.name);
        svg.push_str(&format!(
            "\n  <g transform=\"translate({x},{y})\">\
             \n    <rect width=\"{box_w}\" height=\"{h}\" rx=\"8\" fill=\"#ffffff\" stroke=\"#cbd5e1\" stroke-width=\"1.4\" />\
             \n    <rect width=\"{box_w}\" height=\"32\" rx=\"8\" fill=\"#eff6ff\" />\
             \n    <text x=\"12\" y=\"21\" font-size=\"13\" font-weight=\"700\" fill=\"#1e3a8a\">{tname}</text>"
        ));
        for (cidx, (col, pii)) in entry.columns.iter().take(7).enumerate() {
            let cy = 50 + (cidx as i32) * 20;
            let pk_tag = if col.is_primary_key { "[PK] " } else { "" };
            let pii_tag = pii.map(|p| format!(" [{p}]")).unwrap_or_default();
            let label = html_escape(&format!("{pk_tag}{}{pii_tag}", col.name));
            let dtype = html_escape(&col.data_type);
            svg.push_str(&format!(
                "\n    <text x=\"12\" y=\"{cy}\" font-size=\"11.5\" fill=\"#334155\">{label}</text>\
                 \n    <text x=\"{}\" y=\"{cy}\" font-size=\"10.5\" fill=\"#64748b\" text-anchor=\"end\">{dtype}</text>",
                box_w - 12
            ));
        }
        svg.push_str("\n  </g>");
    }

    svg.push_str("\n</svg>");
    svg
}

fn render_dictionary_markdown(
    database: &str,
    entries: &[DictTableEntry],
    column_count: usize,
    pii_count: usize,
    relation_count: usize,
    include_indexes: bool,
    include_fks: bool,
) -> String {
    let mut md = String::with_capacity(entries.len() * 600 + 512);
    md.push_str(&format!("# 数据库字典文档 — `{database}`\n\n"));
    md.push_str(&format!(
        "- **数据表总数**: {}\n- **字段总数**: {}\n- **敏感字段识别 (PII)**: {}\n- **外键关联数**: {}\n\n",
        entries.len(),
        column_count,
        pii_count,
        relation_count
    ));

    md.push_str("## 目录\n\n");
    for e in entries {
        let cmt = e
            .meta
            .comment
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .map(|s| format!(" — {}", md_escape_cell(s)))
            .unwrap_or_default();
        md.push_str(&format!("- [`{}`](#table-{})\n", e.meta.name, e.meta.name));
        if !cmt.is_empty() {
            let _ = cmt;
        }
    }
    md.push('\n');

    for e in entries {
        md.push_str(&format!("## `{}` <a id=\"table-{}\"></a>\n\n", e.meta.name, e.meta.name));
        if let Some(cmt) = e.meta.comment.as_deref().filter(|s| !s.trim().is_empty()) {
            md.push_str(&format!("> 说明：{}\n\n", md_escape_cell(cmt)));
        }
        md.push_str("| 字段名 | 数据类型 | 主键 | 可空 | 默认值 | 敏感等级 | 注释 |\n");
        md.push_str("| --- | --- | --- | --- | --- | --- | --- |\n");
        for (col, pii) in &e.columns {
            md.push_str(&format!(
                "| `{}` | `{}` | {} | {} | {} | {} | {} |\n",
                md_escape_cell(&col.name),
                md_escape_cell(&col.data_type),
                if col.is_primary_key { "PK" } else { "-" },
                if col.nullable { "YES" } else { "NO" },
                col.default_value
                    .as_deref()
                    .map(md_escape_cell)
                    .unwrap_or_else(|| "-".to_string()),
                pii.map(|p| format!("`PII:{p}`"))
                    .unwrap_or_else(|| "-".to_string()),
                col.comment
                    .as_deref()
                    .map(md_escape_cell)
                    .unwrap_or_else(|| "-".to_string())
            ));
        }
        md.push('\n');

        if include_indexes && !e.indexes.is_empty() {
            md.push_str("**索引清单**\n\n| 索引名 | 唯一 | 包含字段 |\n| --- | --- | --- |\n");
            for idx in &e.indexes {
                md.push_str(&format!(
                    "| `{}` | {} | `{}` |\n",
                    md_escape_cell(&idx.name),
                    if idx.unique { "UNIQUE" } else { "NON_UNIQUE" },
                    md_escape_cell(&idx.columns.join(", "))
                ));
            }
            md.push('\n');
        }

        if include_fks && !e.foreign_keys.is_empty() {
            md.push_str("**外键约束**\n\n| 约束名 | 本表字段 | 引用父表 | 引用字段 |\n| --- | --- | --- | --- |\n");
            for fk in &e.foreign_keys {
                md.push_str(&format!(
                    "| `{}` | `{}` | `{}` | `{}` |\n",
                    md_escape_cell(&fk.name),
                    md_escape_cell(&fk.column_name),
                    md_escape_cell(&fk.referenced_table),
                    md_escape_cell(&fk.referenced_column)
                ));
            }
            md.push('\n');
        }
    }

    md
}

fn render_dictionary_html(
    database: &str,
    entries: &[DictTableEntry],
    column_count: usize,
    pii_count: usize,
    relation_count: usize,
    include_indexes: bool,
    include_fks: bool,
) -> String {
    let db_esc = html_escape(database);
    let svg_er = render_dictionary_svg_er(entries);
    let mut html = format!(
        r#"<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0" />
<title>数据字典 — {db_esc}</title>
<style>
  body {{ font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; margin: 0; background: #f8fafc; color: #0f172a; }}
  header {{ background: #1e293b; color: #f8fafc; padding: 20px 28px; display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; }}
  .stats {{ display: flex; gap: 16px; font-size: 13px; color: #cbd5e1; }}
  .search-box {{ padding: 8px 14px; border-radius: 6px; border: 1px solid #475569; background: #0f172a; color: #f8fafc; min-width: 260px; }}
  main {{ max-width: 1240px; margin: 20px auto; padding: 0 20px 40px; }}
  .er-panel {{ background: #ffffff; border: 1px solid #e2e8f0; border-radius: 10px; padding: 16px; margin-bottom: 24px; overflow-x: auto; }}
  .table-card {{ background: #ffffff; border: 1px solid #e2e8f0; border-radius: 10px; padding: 18px; margin-bottom: 18px; }}
  .table-card h2 {{ margin: 0 0 6px; font-size: 17px; color: #1e3a8a; }}
  .table-comment {{ margin: 0 0 12px; font-size: 13px; color: #64748b; }}
  table {{ width: 100%; border-collapse: collapse; font-size: 13px; margin-bottom: 10px; }}
  th, td {{ border-bottom: 1px solid #e2e8f0; padding: 8px 10px; text-align: left; }}
  th {{ background: #f1f5f9; color: #334155; font-weight: 600; }}
  .badge-pk {{ background: #dbeafe; color: #1d4ed8; padding: 2px 6px; border-radius: 4px; font-size: 11px; font-weight: 600; }}
  .badge-pii {{ background: #fee2e2; color: #b91c1c; padding: 2px 6px; border-radius: 4px; font-size: 11px; font-weight: 600; }}
</style>
</head>
<body>
<header>
  <div>
    <h1 style="margin:0;font-size:20px;">交互式离线数据字典 — {db_esc}</h1>
    <div class="stats">
      <span>数据表: {table_cnt}</span>
      <span>字段: {column_count}</span>
      <span>敏感字段(PII): {pii_count}</span>
      <span>外键关系: {relation_count}</span>
    </div>
  </div>
  <input id="dictSearch" class="search-box" type="search" placeholder="搜索表名、字段名、类型、注释或 PII 标签..." oninput="filterDict(this.value)" />
</header>
<main>
  <section class="er-panel">
    <h3 style="margin:0 0 12px;font-size:15px;">表关系拓扑图 (SVG ER)</h3>
    {svg_er}
  </section>
"#,
        table_cnt = entries.len()
    );

    for e in entries {
        let tname = html_escape(&e.meta.name);
        let tcmt = html_escape(e.meta.comment.as_deref().unwrap_or(""));
        html.push_str(&format!(
            "  <section class=\"table-card\" data-search=\"{}\">\n    <h2>{tname}</h2>\n",
            html_escape(&format!("{} {}", e.meta.name, e.meta.comment.as_deref().unwrap_or(""))).to_ascii_lowercase()
        ));
        if !tcmt.is_empty() {
            html.push_str(&format!("    <p class=\"table-comment\">{tcmt}</p>\n"));
        }
        html.push_str("    <table><thead><tr><th>字段名</th><th>类型</th><th>主键</th><th>可空</th><th>默认值</th><th>敏感标识</th><th>注释</th></tr></thead><tbody>\n");
        for (col, pii) in &e.columns {
            let pk_html = if col.is_primary_key {
                "<span class=\"badge-pk\">PK</span>"
            } else {
                "-"
            };
            let pii_html = match pii {
                Some(tag) => format!("<span class=\"badge-pii\">PII:{tag}</span>"),
                None => "-".to_string(),
            };
            html.push_str(&format!(
                "      <tr><td><strong>{}</strong></td><td><code>{}</code></td><td>{pk_html}</td><td>{}</td><td>{}</td><td>{pii_html}</td><td>{}</td></tr>\n",
                html_escape(&col.name),
                html_escape(&col.data_type),
                if col.nullable { "YES" } else { "NO" },
                html_escape(col.default_value.as_deref().unwrap_or("-")),
                html_escape(col.comment.as_deref().unwrap_or("-"))
            ));
        }
        html.push_str("    </tbody></table>\n");

        if include_indexes && !e.indexes.is_empty() {
            html.push_str("    <table><thead><tr><th>索引名称</th><th>唯一性</th><th>索引列</th></tr></thead><tbody>\n");
            for idx in &e.indexes {
                html.push_str(&format!(
                    "      <tr><td>{}</td><td>{}</td><td>{}</td></tr>\n",
                    html_escape(&idx.name),
                    if idx.unique { "UNIQUE" } else { "INDEX" },
                    html_escape(&idx.columns.join(", "))
                ));
            }
            html.push_str("    </tbody></table>\n");
        }

        if include_fks && !e.foreign_keys.is_empty() {
            html.push_str("    <table><thead><tr><th>外键名称</th><th>本表列</th><th>引用表</th><th>引用列</th></tr></thead><tbody>\n");
            for fk in &e.foreign_keys {
                html.push_str(&format!(
                    "      <tr><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>\n",
                    html_escape(&fk.name),
                    html_escape(&fk.column_name),
                    html_escape(&fk.referenced_table),
                    html_escape(&fk.referenced_column)
                ));
            }
            html.push_str("    </tbody></table>\n");
        }
        html.push_str("  </section>\n");
    }

    html.push_str(
        r#"</main>
<script>
function filterDict(q) {
  var kw = (q || '').trim().toLowerCase();
  var cards = document.querySelectorAll('.table-card');
  for (var i = 0; i < cards.length; i++) {
    var text = cards[i].textContent.toLowerCase();
    cards[i].style.display = (!kw || text.indexOf(kw) !== -1) ? '' : 'none';
  }
}
</script>
</body>
</html>"#,
    );
    html
}

pub async fn generate_database_dictionary_doc(
    state: &AppState,
    request: DataDictionaryExportRequestDto,
) -> Result<DataDictionaryExportResultDto, String> {
    let fmt = request.format.trim().to_ascii_lowercase();
    if fmt != "html" && fmt != "markdown" {
        return Err("数据字典导出格式仅支持 html 或 markdown".to_string());
    }

    let valid_out_path = match request
        .output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => Some(state.validate_write_path_pub(p)?),
        None => None,
    };

    let (_profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let db_name = request.database.trim().to_string();
    let all_tables = backend
        .list_tables(&db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let filter_kw = request
        .table_filter
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_ascii_lowercase);

    let filtered_tables: Vec<TableMeta> = all_tables
        .into_iter()
        .filter(|t| match &filter_kw {
            Some(kw) => t.name.to_ascii_lowercase().contains(kw),
            None => true,
        })
        .collect();

    let include_indexes = request.include_indexes.unwrap_or(true);
    let include_fks = request.include_foreign_keys.unwrap_or(true);
    let include_pii = request.include_pii_badges.unwrap_or(true);

    let mut entries = Vec::with_capacity(filtered_tables.len());
    let mut column_count = 0usize;
    let mut pii_column_count = 0usize;
    let mut relation_count = 0usize;

    for tbl in filtered_tables {
        let cols = backend
            .list_columns(&db_name, &tbl.name)
            .await
            .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
        let idxs = if include_indexes {
            backend.list_indexes(&db_name, &tbl.name).await.unwrap_or_default()
        } else {
            Vec::new()
        };
        let fks = if include_fks {
            backend
                .list_foreign_keys(&db_name, &tbl.name)
                .await
                .unwrap_or_default()
        } else {
            Vec::new()
        };

        relation_count += fks.len();
        column_count += cols.len();
        let tagged_cols: Vec<(ColumnMeta, Option<&'static str>)> = cols
            .into_iter()
            .map(|c| {
                let badge = if include_pii {
                    classify_column_pii_badge(&c)
                } else {
                    None
                };
                if badge.is_some() {
                    pii_column_count += 1;
                }
                (c, badge)
            })
            .collect();

        entries.push(DictTableEntry {
            meta: tbl,
            columns: tagged_cols,
            indexes: idxs,
            foreign_keys: fks,
        });
    }

    let content = if fmt == "html" {
        render_dictionary_html(
            &db_name,
            &entries,
            column_count,
            pii_column_count,
            relation_count,
            include_indexes,
            include_fks,
        )
    } else {
        render_dictionary_markdown(
            &db_name,
            &entries,
            column_count,
            pii_column_count,
            relation_count,
            include_indexes,
            include_fks,
        )
    };

    let saved_path = if let Some(ref p) = valid_out_path {
        if let Some(parent) = p.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        std::fs::write(p, content.as_bytes())
            .map_err(|e| format!("写入数据字典文件失败: {e}"))?;
        Some(normalize_display_path(p))
    } else {
        None
    };

    let summary = format!(
        "已生成 {} 数据字典（{} 张表，{} 个字段，识别 {} 个敏感字段，{} 条外键关系）",
        fmt.to_ascii_uppercase(),
        entries.len(),
        column_count,
        pii_column_count,
        relation_count
    );

    Ok(DataDictionaryExportResultDto {
        database: db_name,
        format: fmt,
        table_count: entries.len(),
        column_count,
        pii_column_count,
        relation_count,
        saved_path,
        content,
        summary,
    })
}

// ============================================================================
// 5. Cross-DB Live Table Data Sync & PII-Masking Reconciler
// ============================================================================

/// Applies optional PII masking transform (`phone`, `email`, `id_card`, `hash`) to a JSON cell value.
pub fn apply_pii_mask_transform(val: &Value, transform: Option<&str>) -> Value {
    let Some(mode) = transform.map(str::trim).filter(|m| !m.is_empty() && *m != "none") else {
        return val.clone();
    };
    if val.is_null() {
        return Value::Null;
    }
    let raw = value_to_display(val);
    let chars: Vec<char> = raw.chars().collect();
    let masked = match mode {
        "phone" => {
            if chars.len() >= 7 {
                let prefix: String = chars[..3].iter().collect();
                let suffix: String = chars[chars.len() - 4..].iter().collect();
                format!("{prefix}****{suffix}")
            } else {
                "***".to_string()
            }
        }
        "email" => {
            if let Some((local, domain)) = raw.split_once('@') {
                let first = local.chars().next().unwrap_or('*');
                format!("{first}***@{domain}")
            } else {
                "***@masked.local".to_string()
            }
        }
        "id_card" => {
            if chars.len() >= 8 {
                let prefix: String = chars[..4].iter().collect();
                let suffix: String = chars[chars.len() - 4..].iter().collect();
                let stars = "*".repeat(chars.len() - 8);
                format!("{prefix}{stars}{suffix}")
            } else {
                "********".to_string()
            }
        }
        "hash" => {
            let digest = Sha256::digest(raw.as_bytes());
            let mut hex = String::with_capacity(18);
            hex.push_str("h_");
            for b in &digest[..8] {
                use std::fmt::Write as _;
                let _ = write!(hex, "{b:02x}");
            }
            hex
        }
        _ => return val.clone(),
    };
    Value::String(masked)
}

fn build_paged_ordered_select(
    q_table: &str,
    q_cols: &str,
    q_order_keys: &str,
    engine: &DbEngineType,
    chunk_size: usize,
    offset: usize,
) -> String {
    match engine {
        DbEngineType::SqlServer => {
            format!(
                "SELECT {q_cols} FROM {q_table} ORDER BY {q_order_keys} OFFSET {offset} ROWS FETCH NEXT {chunk_size} ROWS ONLY"
            )
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!(
                "SELECT {q_cols} FROM {q_table} ORDER BY {q_order_keys} OFFSET {offset} ROWS FETCH NEXT {chunk_size} ROWS ONLY"
            )
        }
        _ => {
            format!(
                "SELECT {q_cols} FROM {q_table} ORDER BY {q_order_keys} LIMIT {chunk_size} OFFSET {offset}"
            )
        }
    }
}

#[allow(clippy::too_many_arguments)]
async fn stream_ordered_table_chunks(
    backend: &Arc<dyn DbBackend>,
    db: &str,
    table: &str,
    select_cols: &[String],
    order_keys: &[String],
    engine: &DbEngineType,
    chunk_size: usize,
    max_rows: usize,
) -> Result<(Vec<BTreeMap<String, Value>>, bool), String> {
    let q_tbl = quote_table(db, table, engine);
    let q_cols = select_cols
        .iter()
        .map(|c| quote_ident(c, engine))
        .collect::<Vec<_>>()
        .join(", ");
    let q_order = order_keys
        .iter()
        .map(|k| format!("{} ASC", quote_ident(k, engine)))
        .collect::<Vec<_>>()
        .join(", ");

    let db_opt = if db.trim().is_empty() { None } else { Some(db) };
    let mut all_rows = Vec::new();
    let mut offset = 0usize;
    let mut truncated = false;

    while all_rows.len() < max_rows {
        let fetch_len = chunk_size.min(max_rows - all_rows.len());
        let sql = build_paged_ordered_select(&q_tbl, &q_cols, &q_order, engine, fetch_len, offset);
        let (_, batch) = run_collect_rows_capped(backend, db_opt, &sql, fetch_len + 1, 30).await?;
        let batch_len = batch.len();
        if batch_len == 0 {
            break;
        }
        all_rows.extend(batch);
        offset += batch_len;
        if batch_len < fetch_len {
            break;
        }
        if all_rows.len() >= max_rows {
            truncated = true;
            break;
        }
    }

    Ok((all_rows, truncated))
}

fn values_semantically_equal(a: &Value, b: &Value) -> bool {
    if a == b {
        return true;
    }
    match (a, b) {
        (Value::Number(na), Value::Number(nb)) => {
            na.as_f64()
                .zip(nb.as_f64())
                .is_some_and(|(fa, fb)| (fa - fb).abs() < 1e-9)
        }
        (Value::Bool(ba), Value::Number(nb)) | (Value::Number(nb), Value::Bool(ba)) => {
            nb.as_i64() == Some(if *ba { 1 } else { 0 })
        }
        _ => value_to_display(a) == value_to_display(b),
    }
}

async fn exec_write_sql(
    backend: &Arc<dyn DbBackend>,
    db: Option<&str>,
    sql: &str,
) -> Result<(), String> {
    let (tx, _rx) = mpsc::channel::<QueryChunk>(4);
    let summary = backend
        .execute_query(
            QueryReq {
                database: db.map(ToString::to_string),
                sql: sql.to_string(),
                limit: None,
                query_id: None,
                timeout_sec: Some(30),
            },
            tx,
        )
        .await
        .map_err(|e| e.to_string())?;
    if !summary.success {
        return Err(summary
            .error_message
            .unwrap_or_else(|| "数据同步写入语句执行失败".to_string()));
    }
    Ok(())
}

pub async fn cross_db_table_data_sync(
    state: &AppState,
    request: CrossDbTableSyncRequestDto,
) -> Result<CrossDbTableSyncResultDto, String> {
    let started = Instant::now();
    let mode = request.mode.trim().to_ascii_lowercase();
    if mode != "preview" && mode != "apply" {
        return Err("同步模式仅支持 preview 或 apply".to_string());
    }

    let (src_profile, src_backend) = state
        .resolve_backend_pub(&request.source_profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let apply_sid = format!("__sync_apply_{}", Uuid::new_v4());
    let (tgt_profile, tgt_backend) = if mode == "apply" {
        state
            .resolve_backend_for_session(&request.target_profile_id, Some(&apply_sid), None)
            .await
            .map_err(|e| state.redactor.redact_text(&e))?
    } else {
        state
            .resolve_backend_pub(&request.target_profile_id, None)
            .await
            .map_err(|e| state.redactor.redact_text(&e))?
    };
    let apply_cache_key = build_session_cache_key(&tgt_profile, Some(&apply_sid));

    // Strict write policy gate on `apply` mode
    if mode == "apply" {
        if is_profile_read_only(&tgt_profile) || !tgt_profile.capabilities.can_dml {
            let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
            return Err("安全拦截：目标连接处于只读保护模式，禁止执行 apply 数据写入同步".to_string());
        }
        let policy_deny_msg: Option<String> = state
            .connection_policies
            .read()
            .ok()
            .and_then(|policies| {
                let pol = policies.get(&tgt_profile.id)?;
                if pol.readonly_default {
                    return Some(
                        "安全拦截：目标连接安全策略已锁定为只读，禁止写入同步".to_string(),
                    );
                }
                let eval = DefaultSqlPolicyEngine.evaluate(
                    tgt_profile.db_type.as_pacer_db_type(),
                    "INSERT INTO target VALUES (1)",
                    CallerType::User,
                    pol,
                );
                if matches!(eval.decision, pacer_sql_ast::Decision::Deny)
                    && matches!(eval.category, ActionCategory::WriteDml)
                {
                    Some(format!("安全策略拦截目标库写入: {}", eval.reason))
                } else {
                    None
                }
            });
        if let Some(deny_err) = policy_deny_msg {
            let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
            return Err(deny_err);
        }
    }

    let src_cols_meta = src_backend
        .list_columns(request.source_db.trim(), request.source_table.trim())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    let tgt_cols_meta = tgt_backend
        .list_columns(request.target_db.trim(), request.target_table.trim())
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    if src_cols_meta.is_empty() || tgt_cols_meta.is_empty() {
        let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
        return Err("未能读取源表或目标表字段元数据，请确认库名和表名有效".to_string());
    }

    let resolve_col = |list: &[ColumnMeta], name: &str| -> Option<String> {
        list.iter()
            .find(|c| c.name == name)
            .or_else(|| list.iter().find(|c| c.name.eq_ignore_ascii_case(name)))
            .map(|c| c.name.clone())
    };

    // Build validated column mappings
    let mappings: Vec<CrossDbColumnMappingDto> = match &request.column_mappings {
        Some(custom) if !custom.is_empty() => {
            let mut out = Vec::with_capacity(custom.len());
            for m in custom {
                let sc = resolve_col(&src_cols_meta, m.source_column.trim())
                    .ok_or_else(|| format!("源表不存在字段 `{}`", m.source_column))?;
                let tc = resolve_col(&tgt_cols_meta, m.target_column.trim())
                    .ok_or_else(|| format!("目标表不存在字段 `{}`", m.target_column))?;
                out.push(CrossDbColumnMappingDto {
                    source_column: sc,
                    target_column: tc,
                    mask_transform: m.mask_transform.clone(),
                });
            }
            out
        }
        _ => {
            let mut auto = Vec::new();
            for sc in &src_cols_meta {
                if let Some(tc) = resolve_col(&tgt_cols_meta, &sc.name) {
                    auto.push(CrossDbColumnMappingDto {
                        source_column: sc.name.clone(),
                        target_column: tc,
                        mask_transform: None,
                    });
                }
            }
            auto
        }
    };

    if mappings.is_empty() {
        let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
        return Err("源表与目标表无任何匹配字段可供同步".to_string());
    }

    // Validate `keyColumns` against target & mapped source columns
    let raw_keys: Vec<String> = if !request.key_columns.is_empty() {
        request.key_columns.clone()
    } else {
        tgt_cols_meta
            .iter()
            .filter(|c| c.is_primary_key)
            .map(|c| c.name.clone())
            .collect()
    };
    if raw_keys.is_empty() {
        let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
        return Err("请指定至少一个主键或唯一比对键字段 (keyColumns)".to_string());
    }

    let mut tgt_keys = Vec::with_capacity(raw_keys.len());
    let mut src_keys = Vec::with_capacity(raw_keys.len());
    for rk in &raw_keys {
        let tk = resolve_col(&tgt_cols_meta, rk.trim())
            .ok_or_else(|| format!("目标表不存在主键比对列 `{rk}`"))?;
        let sk = mappings
            .iter()
            .find(|m| m.target_column == tk)
            .map(|m| m.source_column.clone())
            .or_else(|| resolve_col(&src_cols_meta, rk.trim()))
            .ok_or_else(|| format!("源表缺少对应主键比对列 `{rk}`"))?;
        tgt_keys.push(tk);
        src_keys.push(sk);
    }

    let masked_columns: Vec<String> = mappings
        .iter()
        .filter(|m| {
            m.mask_transform
                .as_deref()
                .map(str::trim)
                .is_some_and(|t| !t.is_empty() && t != "none")
        })
        .map(|m| m.target_column.clone())
        .collect();

    let src_select_cols: Vec<String> = mappings.iter().map(|m| m.source_column.clone()).collect();
    let tgt_select_cols: Vec<String> = mappings.iter().map(|m| m.target_column.clone()).collect();
    let batch_size = request.batch_size.unwrap_or(200).clamp(1, 2_000);
    let chunk_fetch = batch_size.max(200);
    let max_rows = request.max_rows.unwrap_or(20_000).clamp(1, 200_000);

    let (src_rows, src_trunc) = stream_ordered_table_chunks(
        &src_backend,
        request.source_db.trim(),
        request.source_table.trim(),
        &src_select_cols,
        &src_keys,
        &src_profile.db_type,
        chunk_fetch,
        max_rows,
    )
    .await
    .map_err(|e| state.redactor.redact_text(&e))?;

    let (tgt_rows, tgt_trunc) = stream_ordered_table_chunks(
        &tgt_backend,
        request.target_db.trim(),
        request.target_table.trim(),
        &tgt_select_cols,
        &tgt_keys,
        &tgt_profile.db_type,
        chunk_fetch,
        max_rows,
    )
    .await
    .map_err(|e| state.redactor.redact_text(&e))?;

    let mut warnings = Vec::new();
    if src_trunc || tgt_trunc {
        warnings.push(format!(
            "数据量超过单次同步上限 ({max_rows} 行)，已按主键排序截取前 {max_rows} 行比对"
        ));
    }

    // Transform source rows into target column space (with PII masking applied!)
    let build_key = |row: &BTreeMap<String, Value>, keys: &[String]| -> (Vec<String>, String) {
        let parts: Vec<String> = keys
            .iter()
            .map(|k| row.get(k).map(value_to_display).unwrap_or_default())
            .collect();
        let disp = keys
            .iter()
            .zip(parts.iter())
            .map(|(k, v)| format!("{k}={v}"))
            .collect::<Vec<_>>()
            .join(", ");
        (parts, disp)
    };

    let mut src_by_key: BTreeMap<Vec<String>, (String, BTreeMap<String, Value>)> = BTreeMap::new();
    for srow in &src_rows {
        let mut mapped_row = BTreeMap::new();
        for m in &mappings {
            let raw_val = srow.get(&m.source_column).unwrap_or(&Value::Null);
            let final_val = apply_pii_mask_transform(raw_val, m.mask_transform.as_deref());
            mapped_row.insert(m.target_column.clone(), final_val);
        }
        let (kvec, kdisp) = build_key(&mapped_row, &tgt_keys);
        src_by_key.insert(kvec, (kdisp, mapped_row));
    }

    let mut tgt_by_key: BTreeMap<Vec<String>, (String, BTreeMap<String, Value>)> = BTreeMap::new();
    for trow in &tgt_rows {
        let (kvec, kdisp) = build_key(trow, &tgt_keys);
        tgt_by_key.insert(kvec, (kdisp, trow.clone()));
    }

    let include_inserts = request.include_inserts.unwrap_or(true);
    let include_updates = request.include_updates.unwrap_or(true);
    let include_deletes = request.include_deletes.unwrap_or(true);

    let mut insert_rows: Vec<BTreeMap<String, Value>> = Vec::new();
    let mut update_pairs: Vec<(BTreeMap<String, Value>, Vec<String>)> = Vec::new();
    let mut delete_rows: Vec<BTreeMap<String, Value>> = Vec::new();
    let mut unchanged = 0usize;
    let mut samples: Vec<CrossDbSyncRowSampleDto> = Vec::new();

    for (kvec, (kdisp, s_mapped)) in &src_by_key {
        match tgt_by_key.get(kvec) {
            None => {
                if include_inserts {
                    if samples.len() < 50 {
                        samples.push(CrossDbSyncRowSampleDto {
                            action: "INSERT".to_string(),
                            key_display: kdisp.clone(),
                            changed_columns: tgt_select_cols.clone(),
                            before_preview: None,
                            after_preview: Some(
                                serde_json::to_string(s_mapped).unwrap_or_default(),
                            ),
                        });
                    }
                    insert_rows.push(s_mapped.clone());
                }
            }
            Some((_, t_existing)) => {
                let mut changed = Vec::new();
                for col in &tgt_select_cols {
                    if tgt_keys.contains(col) {
                        continue;
                    }
                    let sv = s_mapped.get(col).unwrap_or(&Value::Null);
                    let tv = t_existing.get(col).unwrap_or(&Value::Null);
                    if !values_semantically_equal(sv, tv) {
                        changed.push(col.clone());
                    }
                }
                if changed.is_empty() {
                    unchanged += 1;
                } else if include_updates {
                    if samples.len() < 50 {
                        samples.push(CrossDbSyncRowSampleDto {
                            action: "UPDATE".to_string(),
                            key_display: kdisp.clone(),
                            changed_columns: changed.clone(),
                            before_preview: Some(
                                serde_json::to_string(t_existing).unwrap_or_default(),
                            ),
                            after_preview: Some(
                                serde_json::to_string(s_mapped).unwrap_or_default(),
                            ),
                        });
                    }
                    update_pairs.push((s_mapped.clone(), changed));
                }
            }
        }
    }

    if include_deletes {
        for (kvec, (kdisp, t_existing)) in &tgt_by_key {
            if !src_by_key.contains_key(kvec) {
                if samples.len() < 50 {
                    samples.push(CrossDbSyncRowSampleDto {
                        action: "DELETE".to_string(),
                        key_display: kdisp.clone(),
                        changed_columns: Vec::new(),
                        before_preview: Some(serde_json::to_string(t_existing).unwrap_or_default()),
                        after_preview: None,
                    });
                }
                delete_rows.push(t_existing.clone());
            }
        }
    }

    let tgt_engine = &tgt_profile.db_type;
    let q_tgt_table = quote_table(
        request.target_db.trim(),
        request.target_table.trim(),
        tgt_engine,
    );
    let q_tgt_col_list = tgt_select_cols
        .iter()
        .map(|c| quote_ident(c, tgt_engine))
        .collect::<Vec<_>>()
        .join(", ");

    let build_pk_where = |row: &BTreeMap<String, Value>| -> String {
        tgt_keys
            .iter()
            .map(|k| {
                let qk = quote_ident(k, tgt_engine);
                let val = row.get(k).unwrap_or(&Value::Null);
                if val.is_null() {
                    format!("{qk} IS NULL")
                } else {
                    format!("{qk} = {}", sql_literal(val, tgt_engine))
                }
            })
            .collect::<Vec<_>>()
            .join(" AND ")
    };

    // Build batched SQL statements (used for both `previewSql` and transactional `apply`)
    let mut exec_statements: Vec<(String, usize)> = Vec::new();
    let multi_row_batch = if matches!(tgt_engine, DbEngineType::Oracle | DbEngineType::Dameng) {
        1
    } else {
        batch_size.min(200)
    };

    for chunk in insert_rows.chunks(multi_row_batch) {
        let tuples: Vec<String> = chunk
            .iter()
            .map(|row| {
                let vals = tgt_select_cols
                    .iter()
                    .map(|c| sql_literal(row.get(c).unwrap_or(&Value::Null), tgt_engine))
                    .collect::<Vec<_>>()
                    .join(", ");
                format!("({vals})")
            })
            .collect();
        exec_statements.push((
            format!(
                "INSERT INTO {q_tgt_table} ({q_tgt_col_list}) VALUES {};",
                tuples.join(", ")
            ),
            chunk.len(),
        ));
    }

    for (s_mapped, changed_cols) in &update_pairs {
        let set_clause = changed_cols
            .iter()
            .map(|c| {
                format!(
                    "{} = {}",
                    quote_ident(c, tgt_engine),
                    sql_literal(s_mapped.get(c).unwrap_or(&Value::Null), tgt_engine)
                )
            })
            .collect::<Vec<_>>()
            .join(", ");
        let where_clause = build_pk_where(s_mapped);
        exec_statements.push((
            format!("UPDATE {q_tgt_table} SET {set_clause} WHERE {where_clause};"),
            1,
        ));
    }

    for drow in &delete_rows {
        let where_clause = build_pk_where(drow);
        exec_statements.push((
            format!("DELETE FROM {q_tgt_table} WHERE {where_clause};"),
            1,
        ));
    }

    let preview_sql = if exec_statements.is_empty() {
        "-- 源表与目标表数据完全一致，无需执行变更 SQL".to_string()
    } else {
        let mut lines: Vec<String> = exec_statements
            .iter()
            .take(100)
            .map(|(s, _)| s.clone())
            .collect();
        if exec_statements.len() > 100 {
            lines.push(format!(
                "-- ... 其余 {} 条批次语句已折叠 ...",
                exec_statements.len() - 100
            ));
        }
        lines.join("\n")
    };

    let mut applied_rows = 0usize;
    if mode == "apply" && !exec_statements.is_empty() {
        let tgt_db_opt = if request.target_db.trim().is_empty() {
            None
        } else {
            Some(request.target_db.trim())
        };
        let tx_supported = tgt_backend
            .transaction_status()
            .await
            .map(|s| s.supported)
            .unwrap_or(false);
        if tx_supported {
            let _ = tgt_backend.set_manual_transaction(true).await;
        }
        let mut apply_err: Option<String> = None;
        for (stmt, row_cnt) in &exec_statements {
            if let Err(e) = exec_write_sql(&tgt_backend, tgt_db_opt, stmt).await {
                apply_err = Some(e);
                break;
            }
            applied_rows += *row_cnt;
        }
        if let Some(err) = apply_err {
            if tx_supported {
                let _ = tgt_backend.rollback_transaction().await;
                let _ = tgt_backend.set_manual_transaction(false).await;
            }
            let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
            return Err(format!(
                "跨库同步事务执行失败，已自动回滚全部变更: {}",
                state.redactor.redact_text(&err)
            ));
        }
        if tx_supported {
            if let Err(e) = tgt_backend.commit_transaction().await {
                let _ = tgt_backend.rollback_transaction().await;
                let _ = tgt_backend.set_manual_transaction(false).await;
                let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
                return Err(format!(
                    "提交跨库同步事务失败: {}",
                    state.redactor.redact_text(&e.to_string())
                ));
            }
            let _ = tgt_backend.set_manual_transaction(false).await;
        }
    }
    if mode == "apply" {
        let _ = state.remove_exact_active_backend_key(&apply_cache_key).await;
    }

    let to_insert = insert_rows.len();
    let to_update = update_pairs.len();
    let to_delete = delete_rows.len();
    let duration_ms = started.elapsed().as_millis() as u64;
    let summary = if mode == "apply" {
        format!(
            "跨库同步事务已提交：源表 {} 行，目标表 {} 行，实际写入 {} 行（新增 {} / 更新 {} / 删除 {} / 一致 {}）",
            src_rows.len(),
            tgt_rows.len(),
            applied_rows,
            to_insert,
            to_update,
            to_delete,
            unchanged
        )
    } else {
        format!(
            "跨库差异预检完成：待新增 {} 行，待更新 {} 行，待删除 {} 行，一致 {} 行",
            to_insert, to_update, to_delete, unchanged
        )
    };

    Ok(CrossDbTableSyncResultDto {
        mode,
        source_count: src_rows.len(),
        target_count: tgt_rows.len(),
        to_insert,
        to_update,
        to_delete,
        unchanged,
        applied_rows,
        masked_columns,
        samples,
        preview_sql,
        warnings,
        duration_ms,
        summary,
    })
}

// ============================================================================
// 6 & 7. Transactional SQL Unit Test Runner (`JUnit XML`) & `SARIF 2.1.0` Exporter
// ============================================================================

fn xml_escape(raw: &str) -> String {
    raw.replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn render_junit_xml(
    suite_name: &str,
    outcomes: &[StudioSqlUnitTestCaseOutcomeDto],
    total_duration_ms: u64,
) -> String {
    let failures = outcomes.iter().filter(|o| !o.passed).count();
    let suite_secs = (total_duration_ms as f64) / 1000.0;
    let suite_esc = xml_escape(suite_name);
    let mut xml = format!(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n\
         <testsuites name=\"{suite_esc}\" tests=\"{}\" failures=\"{failures}\" time=\"{suite_secs:.3}\">\n\
         \x20 <testsuite name=\"{suite_esc}\" tests=\"{}\" failures=\"{failures}\" time=\"{suite_secs:.3}\">\n",
        outcomes.len(),
        outcomes.len()
    );
    for o in outcomes {
        let case_esc = xml_escape(&o.name);
        let case_secs = (o.duration_ms as f64) / 1000.0;
        if o.passed {
            xml.push_str(&format!(
                "    <testcase name=\"{case_esc}\" classname=\"{suite_esc}\" time=\"{case_secs:.3}\" />\n"
            ));
        } else {
            let msg_esc = xml_escape(&o.message);
            let actual_esc = xml_escape(&o.actual_summary);
            xml.push_str(&format!(
                "    <testcase name=\"{case_esc}\" classname=\"{suite_esc}\" time=\"{case_secs:.3}\">\n\
                 \x20     <failure message=\"{msg_esc}\">{actual_esc}</failure>\n\
                 \x20   </testcase>\n"
            ));
        }
    }
    xml.push_str("  </testsuite>\n</testsuites>\n");
    xml
}

fn scalars_match(actual: &str, expected: &str) -> bool {
    let a = actual.trim();
    let e = expected.trim();
    if a == e || a.eq_ignore_ascii_case(e) {
        return true;
    }
    if let (Ok(fa), Ok(fe)) = (a.parse::<f64>(), e.parse::<f64>()) {
        return (fa - fe).abs() < 1e-9;
    }
    false
}

pub async fn run_sql_unit_test_suite(
    state: &AppState,
    request: StudioSqlUnitTestSuiteRequestDto,
) -> Result<StudioSqlUnitTestSuiteResultDto, String> {
    let started = Instant::now();
    let suite_name = if request.suite_name.trim().is_empty() {
        "sql_unit_tests".to_string()
    } else {
        request.suite_name.trim().to_string()
    };

    let valid_junit_path = match request
        .junit_output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => Some(state.validate_write_path_pub(p)?),
        None => None,
    };

    let sandbox_sid = format!("__ut_sandbox_{}", Uuid::new_v4());
    let (profile, backend) = state
        .resolve_backend_for_session(&request.profile_id, Some(&sandbox_sid), None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let sandbox_cache_key = build_session_cache_key(&profile, Some(&sandbox_sid));

    let db_opt = request
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let tx_init = backend.transaction_status().await.unwrap_or_default();
    if !tx_init.supported {
        let _ = state
            .remove_exact_active_backend_key(&sandbox_cache_key)
            .await;
        return Err("当前数据源驱动不支持事务沙盒回滚 (BEGIN ... ROLLBACK)，已拒绝运行单元测试".to_string());
    }
    let prev_manual = tx_init.manual_mode;

    let mut outcomes = Vec::with_capacity(request.cases.len());
    let mut rolled_back_cleanly = true;

    for case in &request.cases {
        let case_started = Instant::now();
        if let Err(e) = backend.set_manual_transaction(true).await {
            rolled_back_cleanly = false;
            outcomes.push(StudioSqlUnitTestCaseOutcomeDto {
                name: case.name.clone(),
                passed: false,
                duration_ms: case_started.elapsed().as_millis() as u64,
                actual_summary: "TRANSACTION_OPEN_FAILED".to_string(),
                message: state.redactor.redact_text(&e.to_string()),
            });
            continue;
        }

        let mut setup_err: Option<String> = None;
        if let Some(setup) = case.setup_sql.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            for stmt in split_sql_statements_for_dialect(setup, &profile.db_type) {
                let s_trim = stmt.trim();
                if s_trim.is_empty() {
                    continue;
                }
                if let Err(e) = exec_write_sql(&backend, db_opt, s_trim).await {
                    setup_err = Some(format!("setupSql 执行失败: {}", state.redactor.redact_text(&e)));
                    break;
                }
            }
        }

        let (passed, actual_summary, message) = if let Some(err) = setup_err {
            (false, "SETUP_ERROR".to_string(), err)
        } else {
            let act_res =
                run_collect_rows_capped(&backend, db_opt, case.act_sql.trim(), 5_000, 30).await;
            match act_res {
                Err(err) => (
                    false,
                    "ACT_SQL_ERROR".to_string(),
                    state.redactor.redact_text(&err),
                ),
                Ok((cols, rows)) => {
                    let mode = case.assertion_mode.trim().to_ascii_uppercase();
                    let expected = case.expected_value.as_deref().unwrap_or("").trim();
                    match mode.as_str() {
                        "EXPECTED_SCALAR" => {
                            let actual_val = rows
                                .first()
                                .and_then(|r| {
                                    cols.first()
                                        .and_then(|c| r.get(c))
                                        .or_else(|| r.values().next())
                                })
                                .map(value_to_display)
                                .unwrap_or_else(|| "NULL".to_string());
                            let ok = scalars_match(&actual_val, expected);
                            let msg = if ok {
                                format!("标量断言通过: {actual_val}")
                            } else {
                                format!("期望标量值 `{expected}`，实际返回 `{actual_val}`")
                            };
                            (ok, actual_val, msg)
                        }
                        "EXPECTED_ROW_COUNT" => {
                            let exp_cnt = expected.parse::<usize>().unwrap_or(0);
                            let actual_cnt = rows.len();
                            let ok = actual_cnt == exp_cnt;
                            let msg = if ok {
                                format!("行数断言通过: {actual_cnt} 行")
                            } else {
                                format!("期望行数 {exp_cnt}，实际返回 {actual_cnt} 行")
                            };
                            (ok, format!("{actual_cnt} rows"), msg)
                        }
                        "ZERO_ROWS" => {
                            let ok = rows.is_empty();
                            let msg = if ok {
                                "零行断言通过 (0 rows)".to_string()
                            } else {
                                format!("期望返回 0 行，实际返回 {} 行", rows.len())
                            };
                            (ok, format!("{} rows", rows.len()), msg)
                        }
                        "NOT_EMPTY" => {
                            let ok = !rows.is_empty();
                            let msg = if ok {
                                format!("非空断言通过 ({} rows)", rows.len())
                            } else {
                                "期望至少返回 1 行，实际返回 0 行".to_string()
                            };
                            (ok, format!("{} rows", rows.len()), msg)
                        }
                        _ => (
                            true,
                            format!("OK ({} rows)", rows.len()),
                            "SQL 无报错执行通过".to_string(),
                        ),
                    }
                }
            }
        };

        if backend.rollback_transaction().await.is_err() {
            rolled_back_cleanly = false;
        }

        outcomes.push(StudioSqlUnitTestCaseOutcomeDto {
            name: case.name.clone(),
            passed,
            duration_ms: case_started.elapsed().as_millis() as u64,
            actual_summary,
            message,
        });
    }

    if backend.set_manual_transaction(prev_manual).await.is_err() {
        rolled_back_cleanly = false;
    }
    let _ = state
        .remove_exact_active_backend_key(&sandbox_cache_key)
        .await;

    let total = outcomes.len();
    let passed = outcomes.iter().filter(|o| o.passed).count();
    let failed = total.saturating_sub(passed);
    let duration_ms = started.elapsed().as_millis() as u64;
    let junit_xml = render_junit_xml(&suite_name, &outcomes, duration_ms);

    let saved_junit_path = if let Some(ref p) = valid_junit_path {
        if let Some(parent) = p.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        std::fs::write(p, junit_xml.as_bytes())
            .map_err(|e| format!("写入 JUnit XML 报告失败: {e}"))?;
        Some(normalize_display_path(p))
    } else {
        None
    };

    let summary = format!(
        "事务沙盒测试套件 `{suite_name}` 执行完成：共 {total} 例，通过 {passed} 例，失败 {failed} 例（沙盒回滚: {}）",
        if rolled_back_cleanly { "已完整回滚" } else { "存在回滚告警" }
    );

    Ok(StudioSqlUnitTestSuiteResultDto {
        suite_name,
        total,
        passed,
        failed,
        rolled_back_cleanly,
        duration_ms,
        outcomes,
        junit_xml,
        saved_junit_path,
        summary,
    })
}

fn find_statement_line_col(full_sql: &str, stmt_sql: &str, search_from: &mut usize) -> (usize, usize) {
    let needle = stmt_sql.trim();
    let byte_pos = if !needle.is_empty() && *search_from <= full_sql.len() {
        full_sql[*search_from..]
            .find(needle)
            .map(|rel| {
                let abs = *search_from + rel;
                *search_from = abs + needle.len();
                abs
            })
            .unwrap_or(*search_from)
    } else {
        0
    };

    let prefix = &full_sql[..byte_pos.min(full_sql.len())];
    let line = prefix.bytes().filter(|&b| b == b'\n').count() + 1;
    let last_nl = prefix.rfind('\n').map(|idx| idx + 1).unwrap_or(0);
    let col = prefix[last_nl..].chars().count() + 1;
    (line, col)
}

pub fn export_sql_lint_sarif(
    state: &AppState,
    request: StudioSarifExportRequestDto,
) -> Result<StudioSarifExportResultDto, String> {
    let valid_out = match request
        .output_path
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        Some(p) => Some(state.validate_write_path_pub(p)?),
        None => None,
    };

    let engine = request
        .dialect
        .as_deref()
        .map(DbEngineType::from_str_loose)
        .unwrap_or(DbEngineType::MySql);
    let source_uri = request
        .source_uri
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("query.sql");

    let analysis = analyze_sql(&request.sql, &engine);
    let mut rules_map: BTreeMap<String, Value> = BTreeMap::new();
    let mut results: Vec<Value> = Vec::new();
    let mut error_count = 0usize;
    let mut warning_count = 0usize;
    let mut search_cursor = 0usize;

    let mut push_issue = |code: &str, level: &str, msg: &str, line: usize, col: usize| {
        if level == "error" {
            error_count += 1;
        } else if level == "warning" {
            warning_count += 1;
        }
        rules_map.entry(code.to_string()).or_insert_with(|| {
            json!({
                "id": code,
                "shortDescription": { "text": code },
                "defaultConfiguration": { "level": level }
            })
        });
        results.push(json!({
            "ruleId": code,
            "level": level,
            "message": { "text": msg },
            "locations": [{
                "physicalLocation": {
                    "artifactLocation": { "uri": source_uri },
                    "region": {
                        "startLine": line,
                        "startColumn": col
                    }
                }
            }]
        }));
    };

    for stmt in &analysis.statements {
        let (line, col) = find_statement_line_col(&request.sql, &stmt.sql, &mut search_cursor);

        for w in &stmt.warnings {
            let sarif_level = match w.level {
                RiskLevel::Critical | RiskLevel::High => "error",
                RiskLevel::Medium => "warning",
                RiskLevel::Info => "note",
            };
            push_issue(&w.code, sarif_level, &w.message, line, col);
        }

        // Additional static performance & maintainability lint rules
        let upper = stmt.sql.to_ascii_uppercase();
        if matches!(stmt.access_kind, SqlAccessKind::ReadOnly) && upper.contains("SELECT *") {
            push_issue(
                "SELECT_STAR",
                "warning",
                "生产查询建议显式列出所需列名，避免 SELECT * 引发回表及宽表带宽放大",
                line,
                col,
            );
        }
        if upper.contains("LIKE '%") {
            push_issue(
                "LEADING_WILDCARD_LIKE",
                "warning",
                "前导通配符 LIKE '%...' 会导致 B-Tree 索引失效并退化为全表扫描",
                line,
                col,
            );
        }
    }

    let rules: Vec<Value> = rules_map.into_values().collect();
    let sarif_doc = json!({
        "$schema": "https://json.schemastore.org/sarif-2.1.0.json",
        "version": "2.1.0",
        "runs": [{
            "tool": {
                "driver": {
                    "name": "Pacer Studio SQL Analyzer",
                    "version": env!("CARGO_PKG_VERSION"),
                    "informationUri": "https://fwpt.cn/pacer.html",
                    "rules": rules
                }
            },
            "results": results
        }]
    });

    let sarif_json = serde_json::to_string_pretty(&sarif_doc)
        .map_err(|e| format!("序列化 SARIF JSON 失败: {e}"))?;
    let issue_count = error_count + warning_count + (sarif_doc["runs"][0]["results"].as_array().map_or(0, Vec::len)).saturating_sub(error_count + warning_count);

    let saved_path = if let Some(ref p) = valid_out {
        if let Some(parent) = p.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        std::fs::write(p, sarif_json.as_bytes())
            .map_err(|e| format!("写入 SARIF 报告文件失败: {e}"))?;
        Some(normalize_display_path(p))
    } else {
        None
    };

    let summary = format!(
        "SARIF 2.1.0 静态审计完成：检出 {} 项问题（错误 {} 项，警告 {} 项）",
        issue_count, error_count, warning_count
    );

    Ok(StudioSarifExportResultDto {
        issue_count,
        error_count,
        warning_count,
        sarif_json,
        saved_path,
        summary,
    })
}

// ============================================================================
// 8. Whitelist-Validated Live Foreign-Key Candidate Lookup (Zero SQL Injection)
// ============================================================================

fn escape_like_literal_inner(raw: &str) -> String {
    raw.replace('\\', "\\\\")
        .replace('%', "\\%")
        .replace('_', "\\_")
}

pub async fn lookup_fk_candidate_rows(
    state: &AppState,
    request: FkLookupRequestDto,
) -> Result<Vec<FkLookupCandidateDto>, String> {
    let parent_table_req = request.parent_table.trim();
    let parent_col_req = request.parent_column.trim();
    if parent_table_req.is_empty() || parent_col_req.is_empty() {
        return Err("父表名称和父表关联列不能为空".to_string());
    }
    if parent_table_req
        .chars()
        .any(|c| c.is_control() || matches!(c, ';' | '\'' | '"' | '`' | '[' | ']'))
    {
        return Err("安全拦截：父表标识符包含非法字符".to_string());
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = &profile.db_type;
    let db_name = request.database.trim();

    // Verify parentTable against live table catalog if catalog is non-empty
    let canonical_table = match backend.list_tables(db_name).await {
        Ok(tables) if !tables.is_empty() => tables
            .iter()
            .find(|t| t.name == parent_table_req)
            .or_else(|| {
                tables
                    .iter()
                    .find(|t| t.name.eq_ignore_ascii_case(parent_table_req))
            })
            .map(|t| t.name.clone())
            .ok_or_else(|| format!("安全拦截：父表 `{parent_table_req}` 不在目标库表清单中"))?,
        _ => parent_table_req.to_string(),
    };

    // Mandatory live `list_columns` whitelist verification
    let cols = backend
        .list_columns(db_name, &canonical_table)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
    if cols.is_empty() {
        return Err(format!(
            "安全拦截：无法获取父表 `{canonical_table}` 的字段元数据白名单"
        ));
    }

    let find_whitelisted_col = |target: &str| -> Option<&ColumnMeta> {
        cols.iter()
            .find(|c| c.name == target)
            .or_else(|| cols.iter().find(|c| c.name.eq_ignore_ascii_case(target)))
    };

    let val_col = find_whitelisted_col(parent_col_req)
        .ok_or_else(|| {
            format!(
                "安全拦截：关联列 `{parent_col_req}` 不在父表 `{canonical_table}` 字段白名单中"
            )
        })?
        .name
        .clone();

    let label_col = if let Some(req_lbl) = request
        .label_column
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        find_whitelisted_col(req_lbl)
            .ok_or_else(|| {
                format!(
                    "安全拦截：显示标签列 `{req_lbl}` 不在父表 `{canonical_table}` 字段白名单中"
                )
            })?
            .name
            .clone()
    } else {
        // Pick human-friendly display column automatically from whitelisted columns
        let preferred = ["name", "title", "label", "username", "full_name", "display_name", "code", "email"];
        cols.iter()
            .find(|c| {
                c.name != val_col
                    && preferred
                        .iter()
                        .any(|p| c.name.eq_ignore_ascii_case(p) || c.name.to_ascii_lowercase().ends_with(p))
            })
            .or_else(|| {
                cols.iter().find(|c| {
                    c.name != val_col
                        && classify_column_pii_badge(c) != Some("secret")
                        && (c.data_type.to_ascii_lowercase().contains("char")
                            || c.data_type.to_ascii_lowercase().contains("text"))
                })
            })
            .map(|c| c.name.clone())
            .unwrap_or_else(|| val_col.clone())
    };

    let extra_cols: Vec<String> = cols
        .iter()
        .filter(|c| {
            c.name != val_col
                && c.name != label_col
                && classify_column_pii_badge(c) != Some("secret")
        })
        .take(2)
        .map(|c| c.name.clone())
        .collect();

    let mut select_names = vec![val_col.clone()];
    if label_col != val_col {
        select_names.push(label_col.clone());
    }
    select_names.extend(extra_cols.iter().cloned());

    let q_select = select_names
        .iter()
        .map(|c| quote_ident(c, engine))
        .collect::<Vec<_>>()
        .join(", ");
    let q_tbl = quote_table(db_name, &canonical_table, engine);
    let q_val = quote_ident(&val_col, engine);
    let q_lbl = quote_ident(&label_col, engine);

    let where_sql = if let Some(kw) = request
        .keyword
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        let pattern = format!("%{}%", escape_like_literal_inner(kw));
        let pat_lit = sql_literal(&Value::String(pattern), engine);
        let cast_ty = match engine {
            DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase => "CHAR",
            DbEngineType::SqlServer => "NVARCHAR(255)",
            DbEngineType::Oracle | DbEngineType::Dameng => "VARCHAR2(255)",
            _ => "TEXT",
        };
        if label_col == val_col {
            format!(" WHERE CAST({q_val} AS {cast_ty}) LIKE {pat_lit}")
        } else {
            format!(
                " WHERE (CAST({q_val} AS {cast_ty}) LIKE {pat_lit} OR CAST({q_lbl} AS {cast_ty}) LIKE {pat_lit})"
            )
        }
    } else {
        String::new()
    };

    let limit = request.limit.unwrap_or(50).clamp(1, 50);
    let sql = match engine {
        DbEngineType::SqlServer => {
            format!("SELECT TOP {limit} {q_select} FROM {q_tbl}{where_sql} ORDER BY {q_val} ASC")
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!(
                "SELECT {q_select} FROM {q_tbl}{where_sql} ORDER BY {q_val} ASC FETCH FIRST {limit} ROWS ONLY"
            )
        }
        _ => format!("SELECT {q_select} FROM {q_tbl}{where_sql} ORDER BY {q_val} ASC LIMIT {limit}"),
    };

    let db_opt = if db_name.is_empty() { None } else { Some(db_name) };
    let (_, rows) = run_collect_rows_capped(&backend, db_opt, &sql, limit, 15)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;

    let mut out = Vec::with_capacity(rows.len());
    for row in rows {
        let v = row
            .get(&val_col)
            .map(value_to_display)
            .unwrap_or_default();
        let l = row
            .get(&label_col)
            .map(value_to_display)
            .unwrap_or_else(|| v.clone());
        let extra = if extra_cols.is_empty() {
            None
        } else {
            let parts: Vec<String> = extra_cols
                .iter()
                .filter_map(|ec| {
                    row.get(ec)
                        .filter(|val| !val.is_null())
                        .map(|val| format!("{ec}: {}", value_to_display(val)))
                })
                .collect();
            if parts.is_empty() {
                None
            } else {
                Some(parts.join(" | "))
            }
        };
        out.push(FkLookupCandidateDto {
            value: v,
            label: l,
            extra_preview: extra,
        });
    }

    Ok(out)
}

// ============================================================================
// 9. Desktop Logical Shard Broadcast Query Studio (Parallel + Cross-Shard Summary)
// ============================================================================

fn validate_simple_table_identifier(raw: &str, role: &str) -> Result<String, String> {
    let t = raw.trim();
    if t.is_empty() || t.len() > 128 {
        return Err(format!("{role}名称不能为空或超过 128 字符"));
    }
    if !t
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'$' | b'.'))
    {
        return Err(format!("安全拦截：{role} `{t}` 包含非法标识符字符"));
    }
    Ok(t.to_string())
}

/// Safely rewrites standalone identifier occurrences of `logical_table` (including quoted forms
/// `` `logical_table` `` / `"logical_table"` / `[logical_table]`) outside SQL string literals and comments.
pub fn rewrite_logical_table_in_sql(
    sql: &str,
    logical_table: &str,
    physical_table: &str,
    engine: &DbEngineType,
) -> String {
    if logical_table.eq_ignore_ascii_case(physical_table) {
        return sql.to_string();
    }
    let quoted_phys = if let Some((schema, tbl)) = physical_table.split_once('.') {
        format!("{}.{}", quote_ident(schema, engine), quote_ident(tbl, engine))
    } else {
        quote_ident(physical_table, engine)
    };

    let bytes = sql.as_bytes();
    let mut out = String::with_capacity(sql.len() + 32);
    let mut i = 0usize;

    while i < bytes.len() {
        let b = bytes[i];
        // Line comment `-- ...`
        if b == b'-' && bytes.get(i + 1) == Some(&b'-') {
            let start = i;
            i += 2;
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
            out.push_str(&sql[start..i]);
            continue;
        }
        // Block comment `/* ... */`
        if b == b'/' && bytes.get(i + 1) == Some(&b'*') {
            let start = i;
            i += 2;
            while i + 1 < bytes.len() && !(bytes[i] == b'*' && bytes[i + 1] == b'/') {
                i += 1;
            }
            i = (i + 2).min(bytes.len());
            out.push_str(&sql[start..i]);
            continue;
        }
        // Single-quoted string literal `'...'`
        if b == b'\'' {
            let start = i;
            i += 1;
            while i < bytes.len() {
                if bytes[i] == b'\'' {
                    if bytes.get(i + 1) == Some(&b'\'') {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                if bytes[i] == b'\\' && i + 1 < bytes.len() {
                    i += 2;
                    continue;
                }
                i += 1;
            }
            out.push_str(&sql[start..i]);
            continue;
        }
        // Quoted identifiers: `` `...` ``, `"..."`, `[...]`
        if matches!(b, b'`' | b'"' | b'[') {
            let close = if b == b'[' { b']' } else { b };
            let start = i;
            i += 1;
            let inner_start = i;
            while i < bytes.len() && bytes[i] != close {
                i += 1;
            }
            let inner = &sql[inner_start..i];
            if i < bytes.len() {
                i += 1;
            }
            if inner.eq_ignore_ascii_case(logical_table) {
                out.push_str(&quoted_phys);
            } else {
                out.push_str(&sql[start..i]);
            }
            continue;
        }
        // Unquoted identifier token
        if b.is_ascii_alphabetic() || b == b'_' {
            let start = i;
            i += 1;
            while i < bytes.len()
                && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_' || bytes[i] == b'$')
            {
                i += 1;
            }
            let tok = &sql[start..i];
            let prev_is_dot = start > 0 && bytes[start - 1] == b'.';
            let next_is_dot = i < bytes.len() && bytes[i] == b'.';
            // Rewrite table token (`FROM logical_table`, `logical_table.col`, `db.logical_table`)
            if tok.eq_ignore_ascii_case(logical_table) {
                if prev_is_dot || next_is_dot {
                    out.push_str(quote_ident(physical_table.rsplit('.').next().unwrap_or(physical_table), engine).as_str());
                } else {
                    out.push_str(&quoted_phys);
                }
            } else {
                out.push_str(tok);
            }
            continue;
        }

        let ch = sql[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }

    out
}

fn normalize_cell_primitive(v: &Value) -> Value {
    match v {
        Value::Null | Value::Bool(_) | Value::Number(_) | Value::String(_) => v.clone(),
        other => Value::String(other.to_string()),
    }
}

pub async fn logical_shard_query_studio(
    state: &AppState,
    request: StudioLogicalShardQueryRequestDto,
) -> Result<StudioLogicalShardQueryResultDto, String> {
    let started = Instant::now();
    if request.shards.is_empty() {
        return Err("请至少配置 1 个逻辑分片目标节点".to_string());
    }
    if request.shards.len() > 64 {
        return Err("单次桌面逻辑分片广播查询最多支持 64 个分片".to_string());
    }

    let logical_table = validate_simple_table_identifier(&request.logical_table, "逻辑表")?;
    let clean_sql = validate_single_readonly_sql(&request.sql, &DbEngineType::MySql)?;
    let ast_check = analyze_sql(&clean_sql, &DbEngineType::MySql);
    if ast_check.statements.len() != 1 || !matches!(ast_check.overall_kind, SqlAccessKind::ReadOnly) {
        return Err("安全限制：逻辑分片广播查询仅允许执行单条只读 SELECT 语句".to_string());
    }

    let max_per_shard = request.max_rows_per_shard.unwrap_or(500).clamp(1, 10_000);
    let max_total = request.max_total_rows.unwrap_or(5_000).clamp(1, 50_000);

    let mut validated_shards = Vec::with_capacity(request.shards.len());
    for sh in &request.shards {
        let phys = match sh
            .physical_table
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            Some(p) => validate_simple_table_identifier(p, "物理分片表")?,
            None => logical_table.clone(),
        };
        validated_shards.push((sh.clone(), phys));
    }

    let sem = Arc::new(Semaphore::new(8));
    let mut join_set = JoinSet::new();

    for (idx, (shard, phys_tbl)) in validated_shards.into_iter().enumerate() {
        let st = state.clone();
        let sem_cl = Arc::clone(&sem);
        let base_sql = clean_sql.clone();
        let log_tbl = logical_table.clone();

        join_set.spawn(async move {
            let _permit = sem_cl.acquire_owned().await;
            let sh_started = Instant::now();
            let resolved = st.resolve_backend_pub(&shard.profile_id, None).await;
            match resolved {
                Err(e) => (
                    idx,
                    StudioShardExecutionStatDto {
                        shard_id: shard.shard_id,
                        profile_id: shard.profile_id,
                        database: shard.database,
                        row_count: 0,
                        duration_ms: sh_started.elapsed().as_millis() as u64,
                        error: Some(st.redactor.redact_text(&e)),
                    },
                    Vec::new(),
                    Vec::new(),
                ),
                Ok((profile, backend)) => {
                    let rewritten = rewrite_logical_table_in_sql(
                        &base_sql,
                        &log_tbl,
                        &phys_tbl,
                        &profile.db_type,
                    );
                    let db_opt = if shard.database.trim().is_empty() {
                        None
                    } else {
                        Some(shard.database.trim())
                    };
                    match run_collect_rows_capped(&backend, db_opt, &rewritten, max_per_shard, 30)
                        .await
                    {
                        Ok((cols, rows)) => {
                            let rcnt = rows.len();
                            (
                                idx,
                                StudioShardExecutionStatDto {
                                    shard_id: shard.shard_id,
                                    profile_id: shard.profile_id,
                                    database: shard.database,
                                    row_count: rcnt,
                                    duration_ms: sh_started.elapsed().as_millis() as u64,
                                    error: None,
                                },
                                cols,
                                rows,
                            )
                        }
                        Err(e) => (
                            idx,
                            StudioShardExecutionStatDto {
                                shard_id: shard.shard_id,
                                profile_id: shard.profile_id,
                                database: shard.database,
                                row_count: 0,
                                duration_ms: sh_started.elapsed().as_millis() as u64,
                                error: Some(st.redactor.redact_text(&e)),
                            },
                            Vec::new(),
                            Vec::new(),
                        ),
                    }
                }
            }
        });
    }

    let mut shard_outputs = Vec::new();
    while let Some(joined) = join_set.join_next().await {
        if let Ok(item) = joined {
            shard_outputs.push(item);
        }
    }
    shard_outputs.sort_by_key(|(idx, _, _, _)| *idx);

    let mut data_columns: Vec<String> = Vec::new();
    let mut seen_cols: BTreeSet<String> = BTreeSet::new();
    for (_, _, cols, rows) in &shard_outputs {
        for c in cols {
            if c != "_shard" && seen_cols.insert(c.clone()) {
                data_columns.push(c.clone());
            }
        }
        if cols.is_empty() {
            if let Some(first_row) = rows.first() {
                for c in first_row.keys() {
                    if c != "_shard" && seen_cols.insert(c.clone()) {
                        data_columns.push(c.clone());
                    }
                }
            }
        }
    }

    let mut columns = Vec::with_capacity(data_columns.len() + 1);
    columns.push("_shard".to_string());
    columns.extend(data_columns.iter().cloned());

    let mut merged_rows: Vec<Vec<Value>> = Vec::new();
    let mut shard_stats: Vec<StudioShardExecutionStatDto> = Vec::with_capacity(shard_outputs.len());

    // Per-column numeric aggregation accumulators: (count, sum, min, max)
    let mut num_acc: BTreeMap<String, (usize, f64, f64, f64)> = BTreeMap::new();

    for (_, stat, _, rows) in shard_outputs {
        let sid = stat.shard_id.clone();
        shard_stats.push(stat);
        for rmap in rows {
            if merged_rows.len() >= max_total {
                break;
            }
            let mut row_vec = Vec::with_capacity(columns.len());
            row_vec.push(Value::String(sid.clone()));
            for col in &data_columns {
                let val = rmap.get(col).unwrap_or(&Value::Null);
                if let Some(num) = val
                    .as_f64()
                    .or_else(|| val.as_str().and_then(|s| s.trim().parse::<f64>().ok()))
                {
                    if num.is_finite() {
                        let entry =
                            num_acc
                                .entry(col.clone())
                                .or_insert((0, 0.0, f64::INFINITY, f64::NEG_INFINITY));
                        entry.0 += 1;
                        entry.1 += num;
                        if num < entry.2 {
                            entry.2 = num;
                        }
                        if num > entry.3 {
                            entry.3 = num;
                        }
                    }
                }
                row_vec.push(normalize_cell_primitive(val));
            }
            merged_rows.push(row_vec);
        }
    }

    let succeeded = shard_stats.iter().filter(|s| s.error.is_none()).count();
    let failed = shard_stats.len().saturating_sub(succeeded);
    let total_rows = merged_rows.len();

    let mut agg_map: BTreeMap<String, Value> = BTreeMap::new();
    agg_map.insert("COUNT".to_string(), json!(total_rows));
    agg_map.insert("succeededShards".to_string(), json!(succeeded));
    agg_map.insert("failedShards".to_string(), json!(failed));

    for (col, (cnt, sum, min, max)) in num_acc {
        if cnt > 0 {
            let avg = sum / (cnt as f64);
            let round2 = |v: f64| ((v * 10000.0).round()) / 10000.0;
            agg_map.insert(format!("{col}.COUNT"), json!(cnt));
            agg_map.insert(format!("{col}.SUM"), json!(round2(sum)));
            agg_map.insert(format!("{col}.MIN"), json!(round2(min)));
            agg_map.insert(format!("{col}.MAX"), json!(round2(max)));
            agg_map.insert(format!("{col}.AVG"), json!(round2(avg)));
        }
    }

    let duration_ms = started.elapsed().as_millis() as u64;
    let summary = format!(
        "逻辑分片广播查询完成：{}/{} 个分片成功，合并返回 {} 行（耗时 {} ms）",
        succeeded,
        shard_stats.len(),
        total_rows,
        duration_ms
    );

    Ok(StudioLogicalShardQueryResultDto {
        columns,
        rows: merged_rows,
        total_rows,
        shard_stats,
        aggregated_summary: Some(agg_map),
        duration_ms,
        summary,
    })
}

// ============================================================================
// Unit Tests (>= 19 tests in omni_flagship::tests + 8 in competitor_importers)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands::{save_connection, ConnectionDraft};
    use pacer_dbeaver_io::{encrypt_navicat_v11_password, encrypt_navicat_v12_password};

    fn make_temp_state() -> (PathBuf, AppState) {
        let dir = std::env::temp_dir().join(format!("pacer_omni_flagship_{}", Uuid::new_v4()));
        std::fs::create_dir_all(dir.join("exports")).unwrap();
        let state = AppState::new(dir.clone(), true);
        (dir, state)
    }

    async fn create_sqlite_profile(
        state: &AppState,
        _dir: &Path,
        file_name: &str,
        name: &str,
        read_only: bool,
    ) -> String {
        let ext_dir = std::env::temp_dir().join("pacer_omni_test_dbs");
        std::fs::create_dir_all(&ext_dir).unwrap();
        let db_path = ext_dir.join(format!("{}_{file_name}", Uuid::new_v4()));
        std::fs::File::create(&db_path).unwrap();
        let canon = canonicalize_existing_path(&db_path).unwrap_or_else(|_| db_path.clone());
        let norm_db = normalize_display_path(&canon);
        if let Ok(mut g) = state.approved_config_paths.write() {
            g.insert(canon);
        }
        let draft = ConnectionDraft {
            id: None,
            project_id: None,
            name: name.to_string(),
            db_type: DbEngineType::Sqlite,
            host: None,
            port: None,
            database: Some(norm_db.clone()),
            jdbc_url: Some(format!("jdbc:sqlite:{norm_db}")),
            username: None,
            env: Some(EnvLevel::Dev),
            color: None,
            read_only: Some(read_only),
            comment: None,
            connection_type: Some("default".to_string()),
            auth_type: Some("noAuth".to_string()),
            password_save_mode: Some("never".to_string()),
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
            driver_override_mode: None,
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
        };
        let saved = save_connection(state, draft, None).await.unwrap();
        saved.id
    }

    #[tokio::test]
    async fn test_import_competitor_connections_vault_and_redactor_isolation() {
        let (dir, state) = make_temp_state();
        let secret_v11 = "TopSecret#Navicat11!";
        let secret_v12 = "UltraVault#Navicat12!";
        let ncx = format!(
            r#"<Connections Ver="1.2">
                <Connection ConnectionName="Nav11-DB" ConnType="MYSQL" Host="10.1.1.10" Port="3306" Database="billing" UserName="fin_rw" Password="{}" />
                <Connection ConnectionName="Nav12-PG" ConnType="PGSQL" Host="10.1.1.11" Port="5432" Database="ledger" UserName="pg_rw" Password="{}" />
            </Connections>"#,
            encrypt_navicat_v11_password(secret_v11),
            encrypt_navicat_v12_password(secret_v12)
        );

        let res = import_competitor_connections(
            &state,
            CompetitorImportRequestDto {
                source_type: CompetitorSourceType::NavicatNcx,
                content: Some(ncx),
                file_path: None,
                save_to_workspace: Some(true),
                target_project_id: None,
                default_env: Some(EnvLevel::Prod),
            },
        )
        .await
        .unwrap();

        assert_eq!(res.parsed_count, 2);
        assert_eq!(res.saved_count, 2);
        assert!(res.profiles[0].has_password_stored_in_vault);
        assert!(res.profiles[1].has_password_stored_in_vault);

        // DTO JSON must NEVER contain plaintext secrets
        let dto_json = serde_json::to_string(&res).unwrap();
        assert!(!dto_json.contains(secret_v11));
        assert!(!dto_json.contains(secret_v12));

        // Redactor MUST mask both secrets if an error string ever includes them
        let redacted = state
            .redactor
            .redact_text(&format!("auth failed for {secret_v11} and {secret_v12}"));
        assert!(!redacted.contains(secret_v11));
        assert!(!redacted.contains(secret_v12));

        // Saved passwords map has credentials while connections.json does NOT
        let saved_pwds = state.collect_passwords_pub();
        assert_eq!(
            saved_pwds.get(&res.profiles[0].id).map(String::as_str),
            Some(secret_v11)
        );
        let conn_disk = std::fs::read_to_string(dir.join("connections.json")).unwrap();
        assert!(!conn_disk.contains(secret_v11));
        assert!(!conn_disk.contains(secret_v12));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_import_competitor_preview_mode_does_not_mutate_workspace() {
        let (dir, state) = make_temp_state();
        let before_cnt = state.connections.read().unwrap().len();
        let res = import_competitor_connections(
            &state,
            CompetitorImportRequestDto {
                source_type: CompetitorSourceType::EnvOrDsn,
                content: Some("DATABASE_URL=postgres://app:PreviewSecret#88@127.0.0.1:5432/shop".to_string()),
                file_path: None,
                save_to_workspace: Some(false),
                target_project_id: None,
                default_env: None,
            },
        )
        .await
        .unwrap();

        assert_eq!(res.parsed_count, 1);
        assert_eq!(res.saved_count, 0);
        assert_eq!(state.connections.read().unwrap().len(), before_cnt);
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_import_competitor_mdm_policy_block() {
        let (dir, state) = make_temp_state();
        let mut policy = state.effective_mdm_policy();
        policy.allow_dbeaver_import = false;
        state.set_mdm_policy(policy);

        let err = import_competitor_connections(
            &state,
            CompetitorImportRequestDto {
                source_type: CompetitorSourceType::EnvOrDsn,
                content: Some("redis://127.0.0.1:6379/0".to_string()),
                file_path: None,
                save_to_workspace: Some(true),
                target_project_id: None,
                default_env: None,
            },
        )
        .await
        .unwrap_err();
        assert!(err.contains("ENTERPRISE_MDM_BLOCKED"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_visual_alter_ddl_mysql_and_risk_detection() {
        let plan = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "mysql".to_string(),
            database: Some("shop".to_string()),
            table_name: "orders".to_string(),
            new_table_name: None,
            table_comment: Some("订单主表 v2".to_string()),
            original_table_comment: Some("订单主表".to_string()),
            partition_clause: None,
            original_columns: vec![
                VisualColumnSpecDto {
                    original_name: None,
                    name: "id".to_string(),
                    data_type: "BIGINT".to_string(),
                    nullable: false,
                    default_value: None,
                    comment: None,
                    primary_key: Some(true),
                    auto_increment: Some(true),
                    drop: None,
                },
                VisualColumnSpecDto {
                    original_name: None,
                    name: "legacy_note".to_string(),
                    data_type: "VARCHAR(255)".to_string(),
                    nullable: true,
                    default_value: None,
                    comment: None,
                    primary_key: None,
                    auto_increment: None,
                    drop: None,
                },
                VisualColumnSpecDto {
                    original_name: None,
                    name: "title".to_string(),
                    data_type: "VARCHAR(200)".to_string(),
                    nullable: true,
                    default_value: None,
                    comment: None,
                    primary_key: None,
                    auto_increment: None,
                    drop: None,
                },
            ],
            desired_columns: vec![
                VisualColumnSpecDto {
                    original_name: Some("id".to_string()),
                    name: "id".to_string(),
                    data_type: "BIGINT".to_string(),
                    nullable: false,
                    default_value: None,
                    comment: None,
                    primary_key: Some(true),
                    auto_increment: Some(true),
                    drop: None,
                },
                VisualColumnSpecDto {
                    original_name: Some("title".to_string()),
                    name: "order_title".to_string(),
                    data_type: "VARCHAR(64)".to_string(), // narrowed + not-null without default!
                    nullable: false,
                    default_value: None,
                    comment: Some("订单标题".to_string()),
                    primary_key: None,
                    auto_increment: None,
                    drop: None,
                },
                VisualColumnSpecDto {
                    original_name: None,
                    name: "tenant_id".to_string(),
                    data_type: "BIGINT".to_string(),
                    nullable: false,
                    default_value: Some("1".to_string()),
                    comment: Some("租户ID".to_string()),
                    primary_key: None,
                    auto_increment: None,
                    drop: None,
                },
            ],
            original_indexes: Some(vec![]),
            desired_indexes: Some(vec![VisualIndexSpecDto {
                original_name: None,
                name: "idx_orders_tenant".to_string(),
                columns: vec!["tenant_id".to_string()],
                unique: false,
                drop: None,
            }]),
            original_foreign_keys: None,
            desired_foreign_keys: None,
            original_checks: None,
            desired_checks: None,
        })
        .unwrap();

        assert!(plan.full_sql.contains("DROP COLUMN `legacy_note`"));
        assert!(plan.full_sql.contains("CHANGE COLUMN `title` `order_title` VARCHAR(64) NOT NULL"));
        assert!(plan.full_sql.contains("ADD COLUMN `tenant_id` BIGINT NOT NULL DEFAULT 1"));
        assert!(plan.full_sql.contains("CREATE INDEX `idx_orders_tenant`"));
        assert!(plan.full_sql.contains("COMMENT = '订单主表 v2'"));
        assert!(plan.risks.iter().any(|r| r.code == "DATA_LOSS_RISK"));
        assert!(plan.risks.iter().any(|r| r.code == "TABLE_REBUILD_LOCK"));
        assert!(plan.destructive_count >= 2);
    }

    #[test]
    fn test_visual_alter_ddl_postgresql_dialect() {
        let plan = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "postgresql".to_string(),
            database: Some("public".to_string()),
            table_name: "users".to_string(),
            new_table_name: Some("app_users".to_string()),
            table_comment: Some("应用用户表".to_string()),
            original_table_comment: None,
            partition_clause: None,
            original_columns: vec![VisualColumnSpecDto {
                original_name: None,
                name: "nick".to_string(),
                data_type: "VARCHAR(32)".to_string(),
                nullable: true,
                default_value: None,
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            desired_columns: vec![VisualColumnSpecDto {
                original_name: Some("nick".to_string()),
                name: "nickname".to_string(),
                data_type: "VARCHAR(128)".to_string(),
                nullable: false,
                default_value: Some("'guest'".to_string()),
                comment: Some("用户昵称".to_string()),
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            original_indexes: None,
            desired_indexes: None,
            original_foreign_keys: None,
            desired_foreign_keys: None,
            original_checks: None,
            desired_checks: Some(vec![VisualCheckSpecDto {
                original_name: None,
                name: "chk_nick_len".to_string(),
                expression: "length(nickname) > 0".to_string(),
                drop: None,
            }]),
        })
        .unwrap();

        assert!(plan.full_sql.contains("RENAME COLUMN \"nick\" TO \"nickname\""));
        assert!(plan.full_sql.contains("ALTER COLUMN \"nickname\" TYPE VARCHAR(128)"));
        assert!(plan.full_sql.contains("ALTER COLUMN \"nickname\" SET NOT NULL"));
        assert!(plan.full_sql.contains("COMMENT ON COLUMN \"public\".\"users\".\"nickname\""));
        assert!(plan.full_sql.contains("ADD CONSTRAINT \"chk_nick_len\" CHECK"));
        assert!(plan.full_sql.contains("RENAME TO \"app_users\""));
    }

    #[test]
    fn test_visual_alter_ddl_oracle_sqlserver_and_sqlite_shadow_rebuild() {
        // Oracle / DM
        let ora = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "oracle".to_string(),
            database: None,
            table_name: "EMP".to_string(),
            new_table_name: None,
            table_comment: None,
            original_table_comment: None,
            partition_clause: None,
            original_columns: vec![],
            desired_columns: vec![VisualColumnSpecDto {
                original_name: None,
                name: "DEPT_CODE".to_string(),
                data_type: "VARCHAR2(32)".to_string(),
                nullable: false,
                default_value: Some("'HQ'".to_string()),
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            original_indexes: None,
            desired_indexes: None,
            original_foreign_keys: None,
            desired_foreign_keys: None,
            original_checks: None,
            desired_checks: None,
        })
        .unwrap();
        assert!(ora.full_sql.contains("ALTER TABLE \"EMP\" ADD (\"DEPT_CODE\" VARCHAR2(32) DEFAULT 'HQ' NOT NULL);"));

        // SQL Server sp_rename + ALTER COLUMN
        let mssql = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "sqlserver".to_string(),
            database: Some("dbo".to_string()),
            table_name: "Invoices".to_string(),
            new_table_name: None,
            table_comment: None,
            original_table_comment: None,
            partition_clause: None,
            original_columns: vec![VisualColumnSpecDto {
                original_name: None,
                name: "Amt".to_string(),
                data_type: "INT".to_string(),
                nullable: true,
                default_value: None,
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            desired_columns: vec![VisualColumnSpecDto {
                original_name: Some("Amt".to_string()),
                name: "TotalAmount".to_string(),
                data_type: "BIGINT".to_string(),
                nullable: false,
                default_value: Some("0".to_string()),
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            original_indexes: None,
            desired_indexes: None,
            original_foreign_keys: None,
            desired_foreign_keys: None,
            original_checks: None,
            desired_checks: None,
        })
        .unwrap();
        assert!(mssql.full_sql.contains("EXEC sp_rename 'Invoices.Amt', 'TotalAmount', 'COLUMN';"));
        assert!(mssql.full_sql.contains("ALTER COLUMN [TotalAmount] BIGINT NOT NULL;"));

        // SQLite shadow-table rebuild when altering column type
        let sqlite_plan = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "sqlite".to_string(),
            database: None,
            table_name: "items".to_string(),
            new_table_name: None,
            table_comment: None,
            original_table_comment: None,
            partition_clause: None,
            original_columns: vec![VisualColumnSpecDto {
                original_name: None,
                name: "price".to_string(),
                data_type: "INTEGER".to_string(),
                nullable: true,
                default_value: None,
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            desired_columns: vec![VisualColumnSpecDto {
                original_name: Some("price".to_string()),
                name: "price".to_string(),
                data_type: "REAL".to_string(),
                nullable: false,
                default_value: Some("0.0".to_string()),
                comment: None,
                primary_key: None,
                auto_increment: None,
                drop: None,
            }],
            original_indexes: None,
            desired_indexes: None,
            original_foreign_keys: None,
            desired_foreign_keys: None,
            original_checks: None,
            desired_checks: None,
        })
        .unwrap();
        assert!(sqlite_plan.full_sql.contains("items__rebuild_tmp"));
        assert!(sqlite_plan.risks.iter().any(|r| r.code == "TABLE_REBUILD_LOCK"));
    }

    #[tokio::test]
    async fn test_generate_database_dictionary_html_and_markdown_with_pii_and_svg() {
        let (dir, state) = make_temp_state();
        let pid = create_sqlite_profile(&state, &dir, "dict.sqlite", "DictDB", false).await;
        let (_, backend) = state.resolve_backend_pub(&pid, None).await.unwrap();
        exec_write_sql(
            &backend,
            None,
            "CREATE TABLE customers (id INTEGER PRIMARY KEY, full_name TEXT, mobile_phone TEXT, email TEXT, password_hash TEXT);",
        )
        .await
        .unwrap();
        exec_write_sql(
            &backend,
            None,
            "CREATE TABLE orders (id INTEGER PRIMARY KEY, customer_id INTEGER REFERENCES customers(id), total_cents INTEGER);",
        )
        .await
        .unwrap();

        let html_path = dir.join("exports").join("dictionary.html");
        let html_res = generate_database_dictionary_doc(
            &state,
            DataDictionaryExportRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                format: "html".to_string(),
                table_filter: None,
                include_indexes: Some(true),
                include_foreign_keys: Some(true),
                include_pii_badges: Some(true),
                output_path: Some(html_path.to_string_lossy().to_string()),
            },
        )
        .await
        .unwrap();

        assert_eq!(html_res.table_count, 2);
        assert_eq!(html_res.column_count, 8);
        assert!(html_res.pii_column_count >= 3);
        assert_eq!(html_res.relation_count, 1);
        assert!(html_res.content.contains("<svg class=\"er-svg\""));
        assert!(html_res.content.contains("PII:phone"));
        assert!(html_res.content.contains("PII:email"));
        assert!(html_res.content.contains("PII:secret"));
        assert!(html_path.is_file());

        let md_res = generate_database_dictionary_doc(
            &state,
            DataDictionaryExportRequestDto {
                profile_id: pid,
                database: "main".to_string(),
                format: "markdown".to_string(),
                table_filter: Some("customer".to_string()),
                include_indexes: Some(true),
                include_foreign_keys: Some(true),
                include_pii_badges: Some(true),
                output_path: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(md_res.table_count, 1);
        assert!(md_res.content.contains("`PII:phone`"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_cross_db_table_data_sync_preview_masking_readonly_block_and_apply() {
        let (dir, state) = make_temp_state();
        let src_id = create_sqlite_profile(&state, &dir, "sync_src.sqlite", "SyncSrc", false).await;
        let tgt_id = create_sqlite_profile(&state, &dir, "sync_tgt.sqlite", "SyncTgt", false).await;
        let ro_id = create_sqlite_profile(&state, &dir, "sync_ro.sqlite", "SyncRO", false).await;

        let (_, src_b) = state.resolve_backend_pub(&src_id, None).await.unwrap();
        let (_, tgt_b) = state.resolve_backend_pub(&tgt_id, None).await.unwrap();
        let (_, ro_b) = state.resolve_backend_pub(&ro_id, None).await.unwrap();

        let ddl = "CREATE TABLE members (id INTEGER PRIMARY KEY, name TEXT, phone TEXT, email TEXT);";
        for b in [&src_b, &tgt_b, &ro_b] {
            exec_write_sql(b, None, ddl).await.unwrap();
        }
        // Flip `ro_id` to read-only after seeding its schema
        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == ro_id) {
                p.capabilities.can_dml = false;
                if let ConnectionMode::Direct(ref mut d) = p.mode {
                    d.read_only = true;
                }
            }
        }
        state.remove_active_backends_pub(std::slice::from_ref(&ro_id)).await;
        exec_write_sql(
            &src_b,
            None,
            "INSERT INTO members VALUES (1, 'Alice', '13812345678', 'alice@corp.cn'), (2, 'Bob-Updated', '13987654321', 'bob@corp.cn'), (3, 'Carol-New', '13700001111', 'carol@corp.cn');",
        )
        .await
        .unwrap();
        exec_write_sql(
            &tgt_b,
            None,
            "INSERT INTO members VALUES (1, 'Alice', '138****5678', 'a***@corp.cn'), (2, 'Bob-Old', '13900000000', 'b***@corp.cn'), (9, 'Obsolete', '13000000000', 'o@corp.cn');",
        )
        .await
        .unwrap();

        let mappings = vec![
            CrossDbColumnMappingDto {
                source_column: "id".to_string(),
                target_column: "id".to_string(),
                mask_transform: None,
            },
            CrossDbColumnMappingDto {
                source_column: "name".to_string(),
                target_column: "name".to_string(),
                mask_transform: None,
            },
            CrossDbColumnMappingDto {
                source_column: "phone".to_string(),
                target_column: "phone".to_string(),
                mask_transform: Some("phone".to_string()),
            },
            CrossDbColumnMappingDto {
                source_column: "email".to_string(),
                target_column: "email".to_string(),
                mask_transform: Some("email".to_string()),
            },
        ];

        // 1. Readonly target MUST block `apply` mode
        let ro_err = cross_db_table_data_sync(
            &state,
            CrossDbTableSyncRequestDto {
                mode: "apply".to_string(),
                source_profile_id: src_id.clone(),
                source_db: "main".to_string(),
                source_table: "members".to_string(),
                target_profile_id: ro_id,
                target_db: "main".to_string(),
                target_table: "members".to_string(),
                key_columns: vec!["id".to_string()],
                column_mappings: Some(mappings.clone()),
                include_inserts: Some(true),
                include_updates: Some(true),
                include_deletes: Some(true),
                max_rows: None,
                batch_size: Some(50),
            },
        )
        .await
        .unwrap_err();
        assert!(ro_err.contains("只读"));

        // 2. Preview diff + PII masking check
        let preview = cross_db_table_data_sync(
            &state,
            CrossDbTableSyncRequestDto {
                mode: "preview".to_string(),
                source_profile_id: src_id.clone(),
                source_db: "main".to_string(),
                source_table: "members".to_string(),
                target_profile_id: tgt_id.clone(),
                target_db: "main".to_string(),
                target_table: "members".to_string(),
                key_columns: vec!["id".to_string()],
                column_mappings: Some(mappings.clone()),
                include_inserts: Some(true),
                include_updates: Some(true),
                include_deletes: Some(true),
                max_rows: None,
                batch_size: Some(50),
            },
        )
        .await
        .unwrap();
        assert_eq!(preview.unchanged, 1); // id=1 matches masked target!
        assert_eq!(preview.to_insert, 1); // id=3
        assert_eq!(preview.to_update, 1); // id=2
        assert_eq!(preview.to_delete, 1); // id=9
        assert_eq!(preview.applied_rows, 0);
        assert!(preview.preview_sql.contains("137****1111"));
        assert!(!preview.preview_sql.contains("13700001111"));

        // 3. Apply transactional sync and verify target rows reconciled
        let applied = cross_db_table_data_sync(
            &state,
            CrossDbTableSyncRequestDto {
                mode: "apply".to_string(),
                source_profile_id: src_id,
                source_db: "main".to_string(),
                source_table: "members".to_string(),
                target_profile_id: tgt_id,
                target_db: "main".to_string(),
                target_table: "members".to_string(),
                key_columns: vec!["id".to_string()],
                column_mappings: Some(mappings),
                include_inserts: Some(true),
                include_updates: Some(true),
                include_deletes: Some(true),
                max_rows: None,
                batch_size: Some(50),
            },
        )
        .await
        .unwrap();
        assert_eq!(applied.applied_rows, 3);

        let (_, final_rows) = run_collect_rows_capped(
            &tgt_b,
            None,
            "SELECT id, name, phone, email FROM members ORDER BY id",
            20,
            10,
        )
        .await
        .unwrap();
        assert_eq!(final_rows.len(), 3);
        assert_eq!(final_rows[2]["phone"], json!("137****1111"));
        assert_eq!(final_rows[2]["email"], json!("c***@corp.cn"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_run_sql_unit_test_suite_rollback_isolation_and_junit_xml() {
        let (dir, state) = make_temp_state();
        let pid = create_sqlite_profile(&state, &dir, "ut.sqlite", "UnitTestDB", false).await;
        let (_, backend) = state.resolve_backend_pub(&pid, None).await.unwrap();
        exec_write_sql(
            &backend,
            None,
            "CREATE TABLE wallet (id INTEGER PRIMARY KEY, balance INTEGER); INSERT INTO wallet VALUES (1, 100);",
        )
        .await
        .unwrap();

        let junit_file = dir.join("exports").join("junit-report.xml");
        let suite = run_sql_unit_test_suite(
            &state,
            StudioSqlUnitTestSuiteRequestDto {
                profile_id: pid,
                database: Some("main".to_string()),
                suite_name: "WalletSandboxSuite".to_string(),
                cases: vec![
                    StudioSqlUnitTestCaseDto {
                        name: "debit_updates_balance_in_tx".to_string(),
                        setup_sql: Some("UPDATE wallet SET balance = balance - 40 WHERE id = 1;".to_string()),
                        act_sql: "SELECT balance FROM wallet WHERE id = 1;".to_string(),
                        assertion_mode: "EXPECTED_SCALAR".to_string(),
                        expected_value: Some("60".to_string()),
                    },
                    StudioSqlUnitTestCaseDto {
                        name: "previous_case_was_rolled_back".to_string(),
                        setup_sql: Some("INSERT INTO wallet VALUES (2, 500);".to_string()),
                        act_sql: "SELECT id, balance FROM wallet ORDER BY id;".to_string(),
                        assertion_mode: "EXPECTED_ROW_COUNT".to_string(),
                        expected_value: Some("2".to_string()),
                    },
                    StudioSqlUnitTestCaseDto {
                        name: "no_negative_balances".to_string(),
                        setup_sql: None,
                        act_sql: "SELECT id FROM wallet WHERE balance < 0;".to_string(),
                        assertion_mode: "ZERO_ROWS".to_string(),
                        expected_value: None,
                    },
                ],
                junit_output_path: Some(junit_file.to_string_lossy().to_string()),
            },
        )
        .await
        .unwrap();

        assert_eq!(suite.total, 3);
        assert_eq!(suite.passed, 3);
        assert_eq!(suite.failed, 0);
        assert!(suite.rolled_back_cleanly);
        assert!(suite.junit_xml.contains("<testsuites"));
        assert!(junit_file.is_file());

        // Confirm database still has ONLY row (1, 100) after all test cases rolled back!
        let (_, rows) = run_collect_rows_capped(
            &backend,
            None,
            "SELECT id, balance FROM wallet",
            10,
            5,
        )
        .await
        .unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0]["balance"], json!(100));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_export_sql_lint_sarif_210_schema_and_counts() {
        let (dir, state) = make_temp_state();
        let sarif_path = dir.join("exports").join("audit.sarif.json");
        let res = export_sql_lint_sarif(
            &state,
            StudioSarifExportRequestDto {
                sql: "SELECT * FROM orders WHERE name LIKE '%vip';\nDELETE FROM orders;\nDROP TABLE legacy_logs;"
                    .to_string(),
                dialect: Some("mysql".to_string()),
                source_uri: Some("migrations/V2__cleanup.sql".to_string()),
                output_path: Some(sarif_path.to_string_lossy().to_string()),
            },
        )
        .unwrap();

        assert!(res.issue_count >= 3);
        assert!(res.error_count >= 1);
        assert!(sarif_path.is_file());

        let parsed: Value = serde_json::from_str(&res.sarif_json).unwrap();
        assert_eq!(parsed["version"], json!("2.1.0"));
        assert!(parsed["$schema"].as_str().unwrap().contains("sarif-2.1.0"));
        assert!(!parsed["runs"].as_array().unwrap().is_empty());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_lookup_fk_candidate_rows_whitelist_blocks_injection() {
        let (dir, state) = make_temp_state();
        let pid = create_sqlite_profile(&state, &dir, "fk.sqlite", "FkDB", false).await;
        let (_, backend) = state.resolve_backend_pub(&pid, None).await.unwrap();
        exec_write_sql(
            &backend,
            None,
            "CREATE TABLE departments (dept_id INTEGER PRIMARY KEY, dept_name TEXT, region TEXT); \
             INSERT INTO departments VALUES (10, 'Platform Engineering', 'CN-East'), (20, 'Data Governance', 'CN-North');",
        )
        .await
        .unwrap();

        let candidates = lookup_fk_candidate_rows(
            &state,
            FkLookupRequestDto {
                profile_id: pid.clone(),
                database: "main".to_string(),
                parent_table: "departments".to_string(),
                parent_column: "dept_id".to_string(),
                label_column: None,
                keyword: Some("Governance".to_string()),
                limit: Some(20),
            },
        )
        .await
        .unwrap();
        assert_eq!(candidates.len(), 1);
        assert_eq!(candidates[0].value, "20");
        assert_eq!(candidates[0].label, "Data Governance");

        // SQL injection attempt on column name MUST be rejected by metadata whitelist
        let inj_err = lookup_fk_candidate_rows(
            &state,
            FkLookupRequestDto {
                profile_id: pid,
                database: "main".to_string(),
                parent_table: "departments".to_string(),
                parent_column: "dept_id FROM departments UNION SELECT sql".to_string(),
                label_column: None,
                keyword: None,
                limit: None,
            },
        )
        .await
        .unwrap_err();
        assert!(inj_err.contains("白名单"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_logical_shard_query_studio_parallel_rewrite_and_aggregates() {
        let (dir, state) = make_temp_state();
        let s0 = create_sqlite_profile(&state, &dir, "shard0.sqlite", "Shard0", false).await;
        let s1 = create_sqlite_profile(&state, &dir, "shard1.sqlite", "Shard1", false).await;
        let (_, b0) = state.resolve_backend_pub(&s0, None).await.unwrap();
        let (_, b1) = state.resolve_backend_pub(&s1, None).await.unwrap();

        exec_write_sql(
            &b0,
            None,
            "CREATE TABLE t_order_00 (order_id INTEGER PRIMARY KEY, amount INTEGER, note TEXT); \
             INSERT INTO t_order_00 VALUES (101, 200, 't_order literal stays intact'), (102, 300, 'ok');",
        )
        .await
        .unwrap();
        exec_write_sql(
            &b1,
            None,
            "CREATE TABLE t_order_01 (order_id INTEGER PRIMARY KEY, amount INTEGER, note TEXT); \
             INSERT INTO t_order_01 VALUES (201, 500, 'ok');",
        )
        .await
        .unwrap();

        let res = logical_shard_query_studio(
            &state,
            StudioLogicalShardQueryRequestDto {
                logical_table: "t_order".to_string(),
                sql: "SELECT order_id, amount, note FROM t_order WHERE note != 'skip_t_order' ORDER BY order_id".to_string(),
                shards: vec![
                    StudioLogicalShardTargetDto {
                        shard_id: "shard_00".to_string(),
                        profile_id: s0.clone(),
                        database: "main".to_string(),
                        physical_table: Some("t_order_00".to_string()),
                    },
                    StudioLogicalShardTargetDto {
                        shard_id: "shard_01".to_string(),
                        profile_id: s1,
                        database: "main".to_string(),
                        physical_table: Some("t_order_01".to_string()),
                    },
                ],
                max_rows_per_shard: Some(100),
                max_total_rows: Some(500),
            },
        )
        .await
        .unwrap();

        assert_eq!(res.columns, vec!["_shard", "order_id", "amount", "note"]);
        assert_eq!(res.total_rows, 3);
        assert_eq!(res.rows[0][0], json!("shard_00"));
        assert_eq!(res.rows[2][0], json!("shard_01"));
        let agg = res.aggregated_summary.unwrap();
        assert_eq!(agg["amount.SUM"], json!(1000.0));
        assert_eq!(agg["amount.MIN"], json!(200.0));
        assert_eq!(agg["amount.MAX"], json!(500.0));

        // DML on logical shard studio MUST be rejected
        let dml_err = logical_shard_query_studio(
            &state,
            StudioLogicalShardQueryRequestDto {
                logical_table: "t_order".to_string(),
                sql: "DELETE FROM t_order".to_string(),
                shards: vec![StudioLogicalShardTargetDto {
                    shard_id: "shard_00".to_string(),
                    profile_id: s0,
                    database: "main".to_string(),
                    physical_table: Some("t_order_00".to_string()),
                }],
                max_rows_per_shard: None,
                max_total_rows: None,
            },
        )
        .await
        .unwrap_err();
        assert!(dml_err.contains("只读"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_pii_mask_transforms_phone_email_idcard_and_hash() {
        assert_eq!(
            apply_pii_mask_transform(&json!("13812345678"), Some("phone")),
            json!("138****5678")
        );
        assert_eq!(
            apply_pii_mask_transform(&json!("zhangsan@fwpt.cn"), Some("email")),
            json!("z***@fwpt.cn")
        );
        assert_eq!(
            apply_pii_mask_transform(&json!("110101199003078812"), Some("id_card")),
            json!("1101**********8812")
        );
        let h = apply_pii_mask_transform(&json!("sensitive"), Some("hash"));
        assert!(h.as_str().unwrap().starts_with("h_"));
        assert_eq!(h.as_str().unwrap().len(), 18);
    }

    #[test]
    fn test_visual_alter_ddl_fk_index_and_partition_lifecycle() {
        let plan = generate_modify_table_alter_ddl(VisualModifyTableRequestDto {
            profile_id: None,
            dialect: "mysql".to_string(),
            database: None,
            table_name: "order_items".to_string(),
            new_table_name: None,
            table_comment: None,
            original_table_comment: None,
            partition_clause: Some("HASH(order_id) PARTITIONS 4".to_string()),
            original_columns: vec![VisualColumnSpecDto {
                original_name: None,
                name: "order_id".to_string(),
                data_type: "BIGINT".to_string(),
                nullable: false,
                default_value: None,
                comment: None,
                primary_key: Some(true),
                auto_increment: None,
                drop: None,
            }],
            desired_columns: vec![VisualColumnSpecDto {
                original_name: Some("order_id".to_string()),
                name: "order_id".to_string(),
                data_type: "BIGINT".to_string(),
                nullable: false,
                default_value: None,
                comment: None,
                primary_key: Some(true),
                auto_increment: None,
                drop: None,
            }],
            original_indexes: Some(vec![VisualIndexSpecDto {
                original_name: None,
                name: "idx_old".to_string(),
                columns: vec!["order_id".to_string()],
                unique: false,
                drop: None,
            }]),
            desired_indexes: Some(vec![]),
            original_foreign_keys: Some(vec![]),
            desired_foreign_keys: Some(vec![VisualForeignKeySpecDto {
                original_name: None,
                name: "fk_item_order".to_string(),
                columns: vec!["order_id".to_string()],
                ref_table: "orders".to_string(),
                ref_columns: vec!["id".to_string()],
                on_delete: Some("CASCADE".to_string()),
                on_update: None,
                drop: None,
            }]),
            original_checks: None,
            desired_checks: None,
        })
        .unwrap();

        assert!(plan.full_sql.contains("DROP INDEX `idx_old`"));
        assert!(plan.full_sql.contains("ADD CONSTRAINT `fk_item_order` FOREIGN KEY"));
        assert!(plan.full_sql.contains("ON DELETE CASCADE"));
        assert!(plan.full_sql.contains("PARTITION BY HASH(order_id) PARTITIONS 4"));
    }

    #[tokio::test]
    async fn test_sql_unit_test_suite_failing_case_reports_junit_failure_tag() {
        let (dir, state) = make_temp_state();
        let pid = create_sqlite_profile(&state, &dir, "ut_fail.sqlite", "UtFailDB", false).await;
        let res = run_sql_unit_test_suite(
            &state,
            StudioSqlUnitTestSuiteRequestDto {
                profile_id: pid,
                database: Some("main".to_string()),
                suite_name: "FailCheckSuite".to_string(),
                cases: vec![StudioSqlUnitTestCaseDto {
                    name: "intentional_mismatch".to_string(),
                    setup_sql: None,
                    act_sql: "SELECT 42 AS v;".to_string(),
                    assertion_mode: "EXPECTED_SCALAR".to_string(),
                    expected_value: Some("99".to_string()),
                }],
                junit_output_path: None,
            },
        )
        .await
        .unwrap();

        assert_eq!(res.failed, 1);
        assert!(res.junit_xml.contains("<failure message="));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_duckdb_multi_files_f1_f2_aliases_types_and_pacer_io_export() {
        let (dir, state) = make_temp_state();
        let f_csv = dir.join("exports").join("orders_q1.csv");
        let f_tsv = dir.join("exports").join("customers_q1.tsv");
        let f_out = dir.join("exports").join("joined_result.json");

        std::fs::write(
            &f_csv,
            "order_id,cust_id,amount,zip_code\n10,1,99.75,01001\n11,2,,02115\n",
        )
        .unwrap();
        std::fs::write(&f_tsv, "id\tcust_name\n1\tAlice\n2\tBob\n").unwrap();

        let out = crate::studio_power::duckdb_query_multi_files_with_export(
            &state,
            vec![
                f_csv.to_string_lossy().to_string(),
                f_tsv.to_string_lossy().to_string(),
            ],
            "SELECT f2.cust_name, f1.amount, orders_q1.zip_code \
             FROM f1 JOIN f2 ON f1.cust_id = f2.id \
             JOIN orders_q1 ON orders_q1.order_id = f1.order_id \
             ORDER BY f1.order_id ASC"
                .to_string(),
            Some(50),
            Some(f_out.to_string_lossy().to_string()),
        )
        .await
        .unwrap();

        assert_eq!(out.rows.len(), 2);
        assert_eq!(out.rows[0]["cust_name"], json!("Alice"));
        assert_eq!(out.rows[0]["amount"], json!(99.75));
        // Leading-zero zip_code preserved as string!
        assert_eq!(out.rows[0]["zip_code"], json!("01001"));
        // Empty numeric cell preserved as NULL!
        assert_eq!(out.rows[1]["amount"], Value::Null);
        assert!(f_out.is_file());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_ai_sql_assist_top_k_schema_rag_and_literal_sanitization() {
        let mut big_ddl = String::new();
        for idx in 1..=20 {
            big_ddl.push_str(&format!(
                "CREATE TABLE unrelated_tbl_{idx} (id INT PRIMARY KEY, payload TEXT);\n"
            ));
        }
        big_ddl.push_str(
            "CREATE TABLE billing_invoices (invoice_id BIGINT PRIMARY KEY, customer_id BIGINT, amount_cents BIGINT);\n\
             CREATE TABLE billing_customers (customer_id BIGINT PRIMARY KEY, company_name VARCHAR(128));\n",
        );

        let selected = crate::studio_power::select_top_k_relevant_ddl_tables(
            &big_ddl,
            "统计每个 company_name 的 billing_invoices 总金额 amount_cents",
            3,
        );
        assert!(selected.contains("billing_invoices"));
        assert!(selected.contains("billing_customers"));
        assert!(!selected.contains("unrelated_tbl_15"));

        let sanitized = crate::studio_power::sanitize_sql_literals_for_ai(
            "SELECT * FROM users WHERE phone = '13812345678' AND id_no = 110101199001011234 AND status = 1",
        );
        assert!(!sanitized.contains("13812345678"));
        assert!(!sanitized.contains("110101199001011234"));
        assert!(sanitized.contains("status = 1"));
    }

    #[tokio::test]
    async fn test_discover_competitor_configs_respects_mdm_policy() {
        let (dir, state) = make_temp_state();
        let mut pol = state.effective_mdm_policy();
        pol.allow_dbeaver_import = false;
        state.set_mdm_policy(pol);
        let list = discover_competitor_configs(&state).await.unwrap();
        assert!(list.is_empty());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
