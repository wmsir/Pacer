use std::collections::{BTreeMap, BTreeSet, HashMap, HashSet, VecDeque};
use std::net::TcpListener as StdTcpListener;
use std::path::{Path, PathBuf};
use std::process::{Child as StdChild, Command as StdCommand, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use chrono::Local;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use sqlparser::ast::{
    AlterTableOperation, Expr, FunctionArg, FunctionArgExpr, FunctionArguments, Query, Select,
    SelectItem, SetExpr, Statement, TableFactor, TableWithJoins,
};
use sqlparser::dialect::{
    Dialect, GenericDialect, MsSqlDialect, MySqlDialect, PostgreSqlDialect, SQLiteDialect,
};
use sqlparser::parser::Parser;
use tokio::sync::{mpsc, Mutex as AsyncMutex, Semaphore};
use tokio::task::JoinSet;
use uuid::Uuid;
use zeroize::Zeroizing;

use pacer_core::files::reject_traversal_components;
use pacer_core::{DbBackend, DbEngineType, QueryChunk, QueryReq};
use pacer_drivers::{zip_compress_single_entry, zip_decompress_single_entry};
use pacer_security::{
    InProcessSshTunnel, OutputRedactor, Redactor, SshAuthMethod, SshForwardConfig, SshJumpHopConfig,
};

use crate::commands::AppState;
use crate::competitor_power::{
    is_profile_read_only, quote_ident, quote_table, run_collect_rows_capped, sql_literal,
    validate_remote_lakehouse_url, validate_single_readonly_sql, value_to_display,
    verify_dns_public_addrs,
};
use crate::studio_power::gzip_decompress;
use crate::ultimate_parity::{
    parse_routine_statements, ParallelBackupTableDigestDto, RoutineDebugFrameDto,
};

const MAX_VOLUME_CHUNK_BYTES: usize = 64 * 1024 * 1024;
const MAX_DEBUG_SESSIONS: usize = 32;
const MAX_DEBUG_CONTINUE_STEPS: usize = 500;
const MAX_SSH_JUMP_HOPS: usize = 8;
const TRAY_POLICY_FILE: &str = "tray_policy.json";

type RowMap = BTreeMap<String, Value>;
type RawVectorPoint = (String, String, Vec<f32>, Option<f64>);
type ExternalVectorRestParsed = (Vec<String>, Vec<RowMap>, Vec<RawVectorPoint>);
type VolumeWorkerOutput = (usize, Vec<StreamingVolumePartDto>, u64);
type ParsedVolumeNdjson = (Vec<String>, Option<String>, Vec<RowMap>);

// ============================================================================
// System Tray Global Residency Policy Flags
// ============================================================================

pub static TRAY_INITIALIZED: AtomicBool = AtomicBool::new(false);
pub static KEEP_IN_TRAY: AtomicBool = AtomicBool::new(false);
pub static TRAY_PLATFORM_SUPPORTED: AtomicBool = AtomicBool::new(false);

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PersistedTrayPolicy {
    keep_in_tray: bool,
}

/// Called by the desktop host during startup once system tray initialization completes.
pub fn sync_tray_runtime_flags(tray_initialized: bool, platform_supported: bool) {
    TRAY_INITIALIZED.store(tray_initialized, Ordering::Release);
    TRAY_PLATFORM_SUPPORTED.store(platform_supported, Ordering::Release);
}

/// Loads persisted tray residency preference from `<workspace_dir>/tray_policy.json`.
pub fn load_persisted_tray_policy(workspace_dir: &Path) -> bool {
    let path = workspace_dir.join(TRAY_POLICY_FILE);
    let enabled = std::fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str::<PersistedTrayPolicy>(&s).ok())
        .is_some_and(|p| p.keep_in_tray);
    KEEP_IN_TRAY.store(enabled, Ordering::Release);
    enabled
}

// ============================================================================
// v0.10.27 Next-Gen Competitor Parity DTOs (100% camelCase aligned with ipc.ts)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VectorSampleInputDto {
    pub id: String,
    #[serde(default)]
    pub label: Option<String>,
    pub values: Vec<f32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VectorSemanticExploreRequestDto {
    pub mode: String,
    #[serde(default)]
    pub profile_id: Option<String>,
    #[serde(default)]
    pub db_name: Option<String>,
    #[serde(default)]
    pub table_name: Option<String>,
    #[serde(default)]
    pub vector_column: Option<String>,
    #[serde(default)]
    pub id_column: Option<String>,
    #[serde(default)]
    pub label_column: Option<String>,
    #[serde(default)]
    pub metric: Option<String>,
    #[serde(default)]
    pub index_type: Option<String>,
    #[serde(default)]
    pub hnsw_m: Option<u32>,
    #[serde(default)]
    pub hnsw_ef_construction: Option<u32>,
    #[serde(default)]
    pub ivf_lists: Option<u32>,
    #[serde(default)]
    pub query_vector: Option<Vec<f32>>,
    #[serde(default)]
    pub sample_vectors: Option<Vec<VectorSampleInputDto>>,
    #[serde(default)]
    pub top_k: Option<usize>,
    #[serde(default)]
    pub endpoint_url: Option<String>,
    #[serde(default)]
    pub auth_header: Option<String>,
    #[serde(default)]
    pub collection_name: Option<String>,
    #[serde(default)]
    pub vendor: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VectorPointProjectionDto {
    pub id: String,
    pub label: String,
    pub x: f64,
    pub y: f64,
    pub norm: f64,
    pub dimension: usize,
    #[serde(default)]
    pub distance: Option<f64>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct VectorSemanticExploreResultDto {
    pub mode: String,
    pub vendor: String,
    pub dimension: usize,
    pub avg_norm: f64,
    pub sparsity_ratio: f64,
    pub generated_ddl: String,
    pub executed_sql: String,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub projections: Vec<VectorPointProjectionDto>,
    pub summary: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SshJumpHopSpecDto {
    pub host: String,
    pub port: u16,
    pub username: String,
    pub auth_kind: String,
    #[serde(default)]
    pub secret: Option<String>,
    #[serde(default)]
    pub private_key_path: Option<String>,
    #[serde(default)]
    pub passphrase: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudTunnelRequestDto {
    pub action: String,
    #[serde(default)]
    pub kubeconfig_path: Option<String>,
    #[serde(default)]
    pub kube_context: Option<String>,
    #[serde(default)]
    pub namespace: Option<String>,
    #[serde(default)]
    pub resource_target: Option<String>,
    #[serde(default)]
    pub remote_port: Option<u16>,
    #[serde(default)]
    pub local_port: Option<u16>,
    #[serde(default)]
    pub hops: Option<Vec<SshJumpHopSpecDto>>,
    #[serde(default)]
    pub target_host: Option<String>,
    #[serde(default)]
    pub target_port: Option<u16>,
    #[serde(default)]
    pub tunnel_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct KubeContextInfoDto {
    pub name: String,
    pub cluster: String,
    pub namespace: String,
    pub server: String,
    pub is_current: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ActiveCloudTunnelDto {
    pub tunnel_id: String,
    pub kind: String,
    pub label: String,
    pub local_host: String,
    pub local_port: u16,
    pub remote_target: String,
    pub hop_count: usize,
    pub status: String,
    pub created_at_ms: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CloudTunnelResultDto {
    pub action: String,
    pub kube_contexts: Vec<KubeContextInfoDto>,
    pub active_tunnels: Vec<ActiveCloudTunnelDto>,
    pub tunnel: Option<ActiveCloudTunnelDto>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutineDebugSessionActionRequestDto {
    pub action: String,
    #[serde(default)]
    pub session_id: Option<String>,
    #[serde(default)]
    pub profile_id: Option<String>,
    #[serde(default)]
    pub db_name: Option<String>,
    #[serde(default)]
    pub routine_name: Option<String>,
    #[serde(default)]
    pub routine_body: Option<String>,
    #[serde(default)]
    pub parameters: Option<BTreeMap<String, String>>,
    #[serde(default)]
    pub breakpoints: Option<Vec<usize>>,
    #[serde(default)]
    pub dry_run_rollback: Option<bool>,
    #[serde(default)]
    pub variable_name: Option<String>,
    #[serde(default)]
    pub variable_value: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RoutineDebugSessionStateDto {
    pub session_id: String,
    pub routine_name: String,
    pub dialect: String,
    pub engine_mode: String,
    pub status: String,
    pub current_step_index: usize,
    pub total_steps: usize,
    pub current_line_number: usize,
    pub current_statement: String,
    pub dry_run_rolled_back: bool,
    pub call_stack: Vec<String>,
    pub variables: BTreeMap<String, String>,
    pub history_frames: Vec<RoutineDebugFrameDto>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingVolumeBackupRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub tables: Vec<String>,
    pub output_dir: String,
    #[serde(default)]
    pub rows_per_volume: Option<usize>,
    #[serde(default)]
    pub concurrency: Option<usize>,
    #[serde(default)]
    pub compress_zip: Option<bool>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingVolumePartDto {
    pub table_name: String,
    pub part_index: usize,
    pub file_name: String,
    pub row_count: usize,
    pub bytes_written: u64,
    pub sha256: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingVolumeBackupResultDto {
    pub manifest_version: u32,
    pub archive_dir: String,
    pub manifest_path: String,
    pub total_tables: usize,
    pub total_volumes: usize,
    pub total_rows: usize,
    pub total_bytes: u64,
    pub estimated_peak_mem_mb: f64,
    pub volumes: Vec<StreamingVolumePartDto>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingVolumeRestoreRequestDto {
    pub profile_id: String,
    pub db_name: String,
    pub manifest_path: String,
    pub tables: Vec<String>,
    #[serde(default)]
    pub truncate_before_restore: Option<bool>,
    #[serde(default)]
    pub dry_run: Option<bool>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StreamingVolumeRestoreResultDto {
    pub restored_tables: Vec<String>,
    pub volumes_processed: usize,
    pub total_rows_restored: usize,
    pub verified_checksums: bool,
    pub dry_run: bool,
    pub warnings: Vec<String>,
    pub duration_ms: u64,
    pub summary: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GraphAndClickhouseRequestDto {
    pub mode: String,
    #[serde(default)]
    pub profile_id: Option<String>,
    #[serde(default)]
    pub db_name: Option<String>,
    #[serde(default)]
    pub endpoint_url: Option<String>,
    #[serde(default)]
    pub username: Option<String>,
    #[serde(default)]
    pub password: Option<String>,
    #[serde(default)]
    pub query_text: Option<String>,
    #[serde(default)]
    pub limit: Option<usize>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GraphVisualNodeDto {
    pub id: String,
    pub labels: Vec<String>,
    pub display_label: String,
    pub properties: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GraphVisualEdgeDto {
    pub id: String,
    pub source: String,
    pub target: String,
    pub relation_type: String,
    pub properties: BTreeMap<String, Value>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClickhouseMvPipelineEdgeDto {
    pub source_table: String,
    pub view_name: String,
    pub target_table: String,
    pub engine: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct GraphAndClickhouseResultDto {
    pub mode: String,
    pub nodes: Vec<GraphVisualNodeDto>,
    pub edges: Vec<GraphVisualEdgeDto>,
    pub parts_stats: Vec<BTreeMap<String, Value>>,
    pub replication_queue: Vec<BTreeMap<String, Value>>,
    pub mv_pipeline_edges: Vec<ClickhouseMvPipelineEdgeDto>,
    pub columns: Vec<String>,
    pub rows: Vec<BTreeMap<String, Value>>,
    pub summary: String,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalColumnLineageEdgeDto {
    pub source_table: String,
    pub source_column: String,
    pub target_name: String,
    pub target_column: String,
    pub transform_expr: String,
    pub relation_kind: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalColumnLineageRequestDto {
    pub sql: String,
    #[serde(default)]
    pub dialect: Option<String>,
    #[serde(default)]
    pub target_object_name: Option<String>,
    #[serde(default)]
    pub dropped_or_altered_column: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalColumnLineageResultDto {
    pub edges: Vec<LocalColumnLineageEdgeDto>,
    pub impacted_outputs: Vec<String>,
    pub referenced_tables: Vec<String>,
    pub warnings: Vec<String>,
    pub summary: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrayResidentStatusDto {
    pub tray_initialized: bool,
    pub keep_in_tray_enabled: bool,
    pub platform_supported: bool,
    pub summary: String,
}

// ============================================================================
// Shared Internal Helpers
// ============================================================================

fn sha256_hex(data: &[u8]) -> String {
    use std::fmt::Write as _;
    let digest = Sha256::digest(data);
    let mut out = String::with_capacity(64);
    for b in digest {
        let _ = write!(out, "{b:02x}");
    }
    out
}

fn display_clean_path(path: &Path) -> String {
    let s = path.to_string_lossy().replace('\\', "/");
    if let Some(rest) = s.strip_prefix("//?/UNC/") {
        format!("//{rest}")
    } else if let Some(rest) = s.strip_prefix("//?/") {
        rest.to_string()
    } else {
        s
    }
}

fn sanitize_filename_stem(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    for ch in raw.chars() {
        if ch.is_ascii_alphanumeric() || ch == '_' || ch == '-' {
            out.push(ch);
        } else {
            out.push('_');
        }
    }
    let trimmed = out.trim_matches('_');
    if trimmed.is_empty() {
        "table".to_string()
    } else {
        trimmed.chars().take(80).collect()
    }
}

fn validate_safe_sql_ident(raw: &str, label: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err(format!("{label} 不能为空且长度不得超过 128 字符"));
    }
    let valid = trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '.' | '$'));
    if !valid
        || trimmed.starts_with('.')
        || trimmed.ends_with('.')
        || trimmed.contains("..")
    {
        return Err(format!("安全限制：{label} 包含非法字符 '{trimmed}'"));
    }
    Ok(trimmed.to_string())
}

fn attach_optional_auth(
    builder: reqwest::RequestBuilder,
    auth_header: Option<&str>,
) -> reqwest::RequestBuilder {
    if let Some(raw) = auth_header.map(str::trim).filter(|s| !s.is_empty()) {
        if let Some((hdr_name, hdr_val)) = raw.split_once(':') {
            let name = hdr_name.trim();
            let val = hdr_val.trim();
            if !name.is_empty() && !val.is_empty() && !name.contains(' ') {
                return builder.header(name, val);
            }
        }
        builder.header("Authorization", raw)
    } else {
        builder
    }
}

fn round6(v: f64) -> f64 {
    if !v.is_finite() {
        0.0
    } else {
        (v * 1_000_000.0).round() / 1_000_000.0
    }
}

// ============================================================================
// Command 1: Vector Semantic Exploration, Index DDL & Deterministic 2D PCA
// ============================================================================

/// Parses a vector from a JSON array `[f32; N]` or string format `"[0.1, 0.2]"` / `"{0.1,0.2}"`.
pub fn parse_vector_value(val: &Value) -> Option<Vec<f32>> {
    match val {
        Value::Array(arr) => {
            if arr.is_empty() {
                return None;
            }
            let mut out = Vec::with_capacity(arr.len());
            for item in arr {
                let f = item
                    .as_f64()
                    .or_else(|| item.as_str().and_then(|s| s.trim().parse::<f64>().ok()))?;
                if !f.is_finite() {
                    return None;
                }
                out.push(f as f32);
            }
            Some(out)
        }
        Value::String(s) => {
            let trimmed = s
                .trim()
                .trim_start_matches(['[', '{', '('])
                .trim_end_matches([']', '}', ')'])
                .trim();
            if trimmed.is_empty() {
                return None;
            }
            let mut out = Vec::new();
            for part in trimmed.split(',') {
                let p = part.trim();
                if p.is_empty() {
                    continue;
                }
                let f = p.parse::<f32>().ok()?;
                if !f.is_finite() {
                    return None;
                }
                out.push(f);
            }
            if out.is_empty() {
                None
            } else {
                Some(out)
            }
        }
        _ => None,
    }
}

/// Computes `(dimension, average_l2_norm, sparsity_ratio)` over a slice of vectors.
pub fn compute_vector_stats(vectors: &[Vec<f32>]) -> (usize, f64, f64) {
    if vectors.is_empty() {
        return (0, 0.0, 0.0);
    }
    let mut dim = 0usize;
    let mut norm_sum = 0.0f64;
    let mut total_elems = 0usize;
    let mut zero_elems = 0usize;
    for v in vectors {
        if v.len() > dim {
            dim = v.len();
        }
        let mut sq = 0.0f64;
        for &val in v {
            let f = f64::from(val);
            sq += f * f;
            total_elems += 1;
            if f.abs() <= 1e-7 {
                zero_elems += 1;
            }
        }
        norm_sum += sq.sqrt();
    }
    let avg_norm = round6(norm_sum / vectors.len() as f64);
    let sparsity = if total_elems == 0 {
        0.0
    } else {
        round6(zero_elems as f64 / total_elems as f64)
    };
    (dim, avg_norm, sparsity)
}

fn vector_l2_norm(v: &[f32]) -> f64 {
    let sq: f64 = v.iter().map(|&x| f64::from(x) * f64::from(x)).sum();
    sq.sqrt()
}

fn compute_vector_distance(a: &[f32], b: &[f32], metric: &str) -> f64 {
    let len = a.len().min(b.len());
    if len == 0 {
        return f64::INFINITY;
    }
    match metric {
        "l2" => {
            let sq: f64 = (0..len)
                .map(|i| {
                    let d = f64::from(a[i]) - f64::from(b[i]);
                    d * d
                })
                .sum();
            sq.sqrt()
        }
        "ip" => {
            let dot: f64 = (0..len).map(|i| f64::from(a[i]) * f64::from(b[i])).sum();
            -dot
        }
        _ => {
            // Cosine distance: 1 - cos(theta)
            let mut dot = 0.0f64;
            let mut na = 0.0f64;
            let mut nb = 0.0f64;
            for i in 0..len {
                let x = f64::from(a[i]);
                let y = f64::from(b[i]);
                dot += x * y;
                na += x * x;
                nb += y * y;
            }
            let denom = na.sqrt() * nb.sqrt();
            if denom <= 1e-12 {
                1.0
            } else {
                1.0 - (dot / denom).clamp(-1.0, 1.0)
            }
        }
    }
}

/// Deterministic 2D PCA projection via power iteration on the mean-centered covariance matrix.
/// Uses implicit `X^T (X u)` multiplication so both low-dim and 1536+ dim embeddings execute in O(n*d).
pub fn compute_pca_2d(
    points: &[(String, String, Vec<f32>, Option<f64>)],
) -> Vec<VectorPointProjectionDto> {
    if points.is_empty() {
        return Vec::new();
    }
    let n = points.len();
    let dim = points
        .iter()
        .map(|(_, _, v, _)| v.len())
        .max()
        .unwrap_or(0);
    if dim == 0 {
        return points
            .iter()
            .map(|(id, label, _, dist)| VectorPointProjectionDto {
                id: id.clone(),
                label: label.clone(),
                x: 0.0,
                y: 0.0,
                norm: 0.0,
                dimension: 0,
                distance: *dist,
            })
            .collect();
    }

    // Build mean vector
    let mut mean = vec![0.0f64; dim];
    for (_, _, v, _) in points {
        for (j, &val) in v.iter().enumerate() {
            mean[j] += f64::from(val);
        }
    }
    for m in &mut mean {
        *m /= n as f64;
    }

    // Centered matrix X (n x dim)
    let mut centered: Vec<Vec<f64>> = Vec::with_capacity(n);
    for (_, _, v, _) in points {
        let mut row = vec![0.0f64; dim];
        for j in 0..dim {
            let val = v.get(j).copied().map(f64::from).unwrap_or(0.0);
            row[j] = val - mean[j];
        }
        centered.push(row);
    }

    if n == 1 {
        let (id, label, v, dist) = &points[0];
        return vec![VectorPointProjectionDto {
            id: id.clone(),
            label: label.clone(),
            x: 0.0,
            y: 0.0,
            norm: round6(vector_l2_norm(v)),
            dimension: v.len(),
            distance: *dist,
        }];
    }

    if dim == 1 {
        return points
            .iter()
            .enumerate()
            .map(|(i, (id, label, v, dist))| VectorPointProjectionDto {
                id: id.clone(),
                label: label.clone(),
                x: round6(centered[i][0]),
                y: 0.0,
                norm: round6(vector_l2_norm(v)),
                dimension: v.len(),
                distance: *dist,
            })
            .collect();
    }

    let normalize_with_canonical_sign = |vec_in: &mut [f64]| -> bool {
        let norm = vec_in.iter().map(|x| x * x).sum::<f64>().sqrt();
        if norm <= 1e-12 || !norm.is_finite() {
            return false;
        }
        for x in vec_in.iter_mut() {
            *x /= norm;
        }
        // Fix sign deterministically: largest-magnitude coordinate becomes positive
        let mut pivot_idx = 0usize;
        let mut pivot_abs = 0.0f64;
        for (idx, &v) in vec_in.iter().enumerate() {
            if v.abs() > pivot_abs + 1e-12 {
                pivot_abs = v.abs();
                pivot_idx = idx;
            }
        }
        if vec_in[pivot_idx] < 0.0 {
            for x in vec_in.iter_mut() {
                *x = -*x;
            }
        }
        true
    };

    let cov_mul = |x_mat: &[Vec<f64>], u: &[f64]| -> Vec<f64> {
        let mut xu = vec![0.0f64; x_mat.len()];
        for (i, row) in x_mat.iter().enumerate() {
            let mut acc = 0.0f64;
            for (r, &uj) in row.iter().zip(u.iter()) {
                acc += r * uj;
            }
            xu[i] = acc;
        }
        let mut out = vec![0.0f64; u.len()];
        for (i, row) in x_mat.iter().enumerate() {
            let scale = xu[i];
            if scale.abs() <= 1e-15 {
                continue;
            }
            for (o, &rij) in out.iter_mut().zip(row.iter()) {
                *o += rij * scale;
            }
        }
        out
    };

    // First principal component u1
    let mut u1: Vec<f64> = (0..dim)
        .map(|j| ((j as f64 + 1.0) * 1.732_050_807_57).sin() + 1.1)
        .collect();
    let _ = normalize_with_canonical_sign(&mut u1);
    for _ in 0..48 {
        let mut next = cov_mul(&centered, &u1);
        if !normalize_with_canonical_sign(&mut next) {
            break;
        }
        let diff: f64 = u1
            .iter()
            .zip(next.iter())
            .map(|(a, b)| (a - b) * (a - b))
            .sum::<f64>()
            .sqrt();
        u1 = next;
        if diff < 1e-10 {
            break;
        }
    }

    // Second principal component u2 (orthogonalized against u1 at every step)
    let mut u2: Vec<f64> = (0..dim)
        .map(|j| ((j as f64 + 1.0) * 2.236_067_977_5).cos() + 0.7)
        .collect();
    let proj0: f64 = u2.iter().zip(u1.iter()).map(|(a, b)| a * b).sum();
    for (a, &b) in u2.iter_mut().zip(u1.iter()) {
        *a -= proj0 * b;
    }
    if !normalize_with_canonical_sign(&mut u2) {
        u2.fill(0.0);
        if dim >= 2 {
            u2[1] = 1.0;
            let p: f64 = u2.iter().zip(u1.iter()).map(|(a, b)| a * b).sum();
            for (a, &b) in u2.iter_mut().zip(u1.iter()) {
                *a -= p * b;
            }
            let _ = normalize_with_canonical_sign(&mut u2);
        }
    }
    for _ in 0..48 {
        let mut next = cov_mul(&centered, &u2);
        let proj: f64 = next.iter().zip(u1.iter()).map(|(a, b)| a * b).sum();
        for (a, &b) in next.iter_mut().zip(u1.iter()) {
            *a -= proj * b;
        }
        if !normalize_with_canonical_sign(&mut next) {
            u2.fill(0.0);
            break;
        }
        let diff: f64 = u2
            .iter()
            .zip(next.iter())
            .map(|(a, b)| (a - b) * (a - b))
            .sum::<f64>()
            .sqrt();
        u2 = next;
        if diff < 1e-10 {
            break;
        }
    }

    points
        .iter()
        .enumerate()
        .map(|(i, (id, label, v, dist))| {
            let x: f64 = centered[i].iter().zip(u1.iter()).map(|(a, b)| a * b).sum();
            let y: f64 = centered[i].iter().zip(u2.iter()).map(|(a, b)| a * b).sum();
            VectorPointProjectionDto {
                id: id.clone(),
                label: label.clone(),
                x: round6(x),
                y: round6(y),
                norm: round6(vector_l2_norm(v)),
                dimension: v.len(),
                distance: dist.map(round6),
            }
        })
        .collect()
}

/// Generates safe HNSW / IVFFlat vector index DDL for pgvector, OceanBase, TiDB, Milvus, or Qdrant.
#[allow(clippy::too_many_arguments)]
pub fn build_vector_index_ddl(
    vendor: &str,
    table_name: &str,
    vector_column: &str,
    metric: &str,
    index_type: &str,
    hnsw_m: u32,
    hnsw_ef: u32,
    ivf_lists: u32,
) -> Result<String, String> {
    let safe_tbl = validate_safe_sql_ident(table_name, "向量目标表名")?;
    let safe_col = validate_safe_sql_ident(vector_column, "向量列名")?;
    let idx_stem = sanitize_filename_stem(&format!("{safe_tbl}_{safe_col}"));
    let m = hnsw_m.clamp(4, 128);
    let ef = hnsw_ef.clamp(16, 2000);
    let lists = ivf_lists.clamp(1, 65535);
    let metric_low = metric.trim().to_ascii_lowercase();
    let idx_low = index_type.trim().to_ascii_lowercase();

    let ddl = match vendor.trim().to_ascii_lowercase().as_str() {
        "oceanbase" => {
            let ob_dist = match metric_low.as_str() {
                "l2" => "l2",
                "ip" => "inner_product",
                _ => "cosine",
            };
            if idx_low == "ivfflat" {
                format!(
                    "CREATE VECTOR INDEX idx_{idx_stem}_ivf ON `{safe_tbl}` (`{safe_col}`) \
                     WITH (distance={ob_dist}, type=ivf_flat, nlist={lists});"
                )
            } else {
                format!(
                    "CREATE VECTOR INDEX idx_{idx_stem}_hnsw ON `{safe_tbl}` (`{safe_col}`) \
                     WITH (distance={ob_dist}, type=hnsw, lib=vsag, m={m}, ef_construction={ef});"
                )
            }
        }
        "tidb" => {
            let dist_fn = match metric_low.as_str() {
                "l2" => "VEC_L2_DISTANCE",
                _ => "VEC_COSINE_DISTANCE",
            };
            format!(
                "ALTER TABLE `{safe_tbl}` ADD VECTOR INDEX idx_{idx_stem}_hnsw (({dist_fn}(`{safe_col}`))) USING HNSW;"
            )
        }
        "milvus" => {
            let milvus_metric = match metric_low.as_str() {
                "l2" => "L2",
                "ip" => "IP",
                _ => "COSINE",
            };
            if idx_low == "ivfflat" {
                serde_json::to_string_pretty(&json!({
                    "collectionName": safe_tbl,
                    "fieldName": safe_col,
                    "indexName": format!("idx_{idx_stem}_ivfflat"),
                    "indexType": "IVF_FLAT",
                    "metricType": milvus_metric,
                    "params": { "nlist": lists }
                }))
                .unwrap_or_default()
            } else {
                serde_json::to_string_pretty(&json!({
                    "collectionName": safe_tbl,
                    "fieldName": safe_col,
                    "indexName": format!("idx_{idx_stem}_hnsw"),
                    "indexType": "HNSW",
                    "metricType": milvus_metric,
                    "params": { "M": m, "efConstruction": ef }
                }))
                .unwrap_or_default()
            }
        }
        "qdrant" => {
            let qdrant_dist = match metric_low.as_str() {
                "l2" => "Euclid",
                "ip" => "Dot",
                _ => "Cosine",
            };
            serde_json::to_string_pretty(&json!({
                "collection": safe_tbl,
                "vectors": {
                    "distance": qdrant_dist
                },
                "hnsw_config": {
                    "m": m,
                    "ef_construct": ef
                }
            }))
            .unwrap_or_default()
        }
        _ => {
            // pgvector (PostgreSQL / OpenGauss / Kingbase)
            let ops = match metric_low.as_str() {
                "l2" => "vector_l2_ops",
                "ip" => "vector_ip_ops",
                _ => "vector_cosine_ops",
            };
            let quoted_tbl = safe_tbl
                .split('.')
                .map(|seg| format!("\"{}\"", seg.replace('"', "\"\"")))
                .collect::<Vec<_>>()
                .join(".");
            let quoted_col = format!("\"{}\"", safe_col.replace('"', "\"\""));
            if idx_low == "ivfflat" {
                format!(
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_{idx_stem}_ivfflat \
                     ON {quoted_tbl} USING ivfflat ({quoted_col} {ops}) WITH (lists = {lists});"
                )
            } else {
                format!(
                    "CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_{idx_stem}_hnsw \
                     ON {quoted_tbl} USING hnsw ({quoted_col} {ops}) WITH (m = {m}, ef_construction = {ef});"
                )
            }
        }
    };
    Ok(ddl)
}

/// Parses Qdrant or Milvus REST search responses into `(columns, rows, raw_points)`.
pub fn parse_external_vector_rest_response(
    vendor: &str,
    body: &Value,
) -> Result<ExternalVectorRestParsed, String> {
    let mut rows = Vec::new();
    let mut points = Vec::new();
    let vendor_low = vendor.trim().to_ascii_lowercase();

    if vendor_low == "qdrant" {
        let hits = body
            .get("result")
            .and_then(Value::as_array)
            .ok_or_else(|| "Qdrant 响应缺少 result 数组".to_string())?;
        for (idx, item) in hits.iter().enumerate() {
            let id = item
                .get("id")
                .map(value_to_display)
                .unwrap_or_else(|| format!("pt_{idx}"));
            let score = item.get("score").and_then(Value::as_f64);
            let payload = item.get("payload").cloned().unwrap_or(Value::Null);
            let label = payload
                .get("title")
                .or_else(|| payload.get("name"))
                .or_else(|| payload.get("label"))
                .and_then(Value::as_str)
                .map(ToString::to_string)
                .unwrap_or_else(|| id.clone());
            let mut row = BTreeMap::new();
            row.insert("id".to_string(), json!(id));
            row.insert("label".to_string(), json!(label));
            row.insert("score".to_string(), score.map(|s| json!(round6(s))).unwrap_or(Value::Null));
            row.insert("payload".to_string(), payload);
            rows.push(row);

            if let Some(vec_vals) = item.get("vector").and_then(parse_vector_value) {
                points.push((id, label, vec_vals, score));
            }
        }
        let cols = vec![
            "id".to_string(),
            "label".to_string(),
            "score".to_string(),
            "payload".to_string(),
        ];
        return Ok((cols, rows, points));
    }

    // Milvus v2 REST response: `{ "code": 0, "data": [ { "id": ..., "distance": ..., ... } ] }`
    if let Some(code) = body.get("code").and_then(Value::as_i64) {
        if code != 0 && code != 200 {
            let msg = body
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("Milvus 检索失败");
            return Err(format!("Milvus 返回错误码 {code}: {msg}"));
        }
    }
    let data = body
        .get("data")
        .and_then(Value::as_array)
        .ok_or_else(|| "Milvus 响应缺少 data 数组".to_string())?;
    let mut col_set: BTreeSet<String> = BTreeSet::new();
    for (idx, item) in data.iter().enumerate() {
        let Some(obj) = item.as_object() else {
            continue;
        };
        let mut row = BTreeMap::new();
        for (k, v) in obj {
            col_set.insert(k.clone());
            row.insert(k.clone(), v.clone());
        }
        let id = obj
            .get("id")
            .map(value_to_display)
            .unwrap_or_else(|| format!("entity_{idx}"));
        let label = obj
            .get("label")
            .or_else(|| obj.get("title"))
            .or_else(|| obj.get("name"))
            .and_then(Value::as_str)
            .map(ToString::to_string)
            .unwrap_or_else(|| id.clone());
        let dist = obj.get("distance").or_else(|| obj.get("score")).and_then(Value::as_f64);
        let vec_opt = obj
            .get("vector")
            .or_else(|| obj.get("embedding"))
            .and_then(parse_vector_value);
        if let Some(vec_vals) = vec_opt {
            points.push((id, label, vec_vals, dist));
        }
        rows.push(row);
    }
    let cols: Vec<String> = if col_set.is_empty() {
        vec!["id".to_string(), "distance".to_string()]
    } else {
        col_set.into_iter().collect()
    };
    Ok((cols, rows, points))
}

fn format_vector_sql_literal(vec: &[f32]) -> Result<String, String> {
    if vec.is_empty() {
        return Err("查询向量不能为空".to_string());
    }
    if vec.len() > 8192 {
        return Err("查询向量维度超过 8192 安全上限".to_string());
    }
    let mut parts = Vec::with_capacity(vec.len());
    for &v in vec {
        if !v.is_finite() {
            return Err("查询向量包含非法 NaN 或 Infinity 数值".to_string());
        }
        parts.push(format!("{v}"));
    }
    Ok(format!("[{}]", parts.join(",")))
}

pub async fn vector_semantic_explore(
    state: &AppState,
    request: VectorSemanticExploreRequestDto,
) -> Result<VectorSemanticExploreResultDto, String> {
    let started = Instant::now();
    let mode = request.mode.trim().to_ascii_lowercase();
    let vendor = request
        .vendor
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("pgvector")
        .to_ascii_lowercase();
    let metric = request
        .metric
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("cosine")
        .to_ascii_lowercase();
    let index_type = request
        .index_type
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("hnsw")
        .to_ascii_lowercase();
    let top_k = request.top_k.unwrap_or(20).clamp(1, 500);

    if let Some(ref auth) = request.auth_header {
        if !auth.trim().is_empty() {
            state.redactor.register_secret(auth);
        }
    }

    match mode.as_str() {
        "build_index_ddl" => {
            let tbl = request
                .table_name
                .as_deref()
                .or(request.collection_name.as_deref())
                .unwrap_or("embeddings");
            let col = request.vector_column.as_deref().unwrap_or("embedding");
            let ddl = build_vector_index_ddl(
                &vendor,
                tbl,
                col,
                &metric,
                &index_type,
                request.hnsw_m.unwrap_or(16),
                request.hnsw_ef_construction.unwrap_or(128),
                request.ivf_lists.unwrap_or(100),
            )?;
            let mut vecs = Vec::new();
            if let Some(ref qv) = request.query_vector {
                if !qv.is_empty() {
                    vecs.push(qv.clone());
                }
            }
            if let Some(ref samples) = request.sample_vectors {
                for s in samples {
                    if !s.values.is_empty() {
                        vecs.push(s.values.clone());
                    }
                }
            }
            let (dim, avg_norm, sparsity) = compute_vector_stats(&vecs);
            let duration_ms = started.elapsed().as_millis() as u64;
            Ok(VectorSemanticExploreResultDto {
                mode,
                vendor: vendor.clone(),
                dimension: dim,
                avg_norm,
                sparsity_ratio: sparsity,
                generated_ddl: ddl,
                executed_sql: String::new(),
                columns: Vec::new(),
                rows: Vec::new(),
                projections: Vec::new(),
                summary: format!(
                    "已生成 {vendor} ({index_type}/{metric}) 向量索引 DDL（耗时 {duration_ms}ms）"
                ),
                duration_ms,
            })
        }
        "external_rest_search" => {
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "外部向量引擎检索需要提供 endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;

            let qv = request
                .query_vector
                .as_ref()
                .filter(|v| !v.is_empty())
                .ok_or_else(|| "外部向量引擎检索需要提供非空 queryVector".to_string())?;
            let collection = validate_safe_sql_ident(
                request
                    .collection_name
                    .as_deref()
                    .or(request.table_name.as_deref())
                    .unwrap_or("default"),
                "向量集合名",
            )?;
            let base = parsed.as_str().trim_end_matches('/');
            let client = reqwest::Client::builder()
                .timeout(Duration::from_secs(20))
                .connect_timeout(Duration::from_secs(8))
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .map_err(|e| format!("初始化向量引擎 HTTP 客户端失败: {e}"))?;

            let target_vendor = if vendor == "qdrant" || vendor == "milvus" {
                vendor.clone()
            } else {
                "qdrant".to_string()
            };
            let (req_url, payload) = if target_vendor == "qdrant" {
                (
                    format!("{base}/collections/{collection}/points/search"),
                    json!({
                        "vector": qv,
                        "limit": top_k,
                        "with_payload": true,
                        "with_vector": true
                    }),
                )
            } else {
                (
                    format!("{base}/v2/vectordb/entities/search"),
                    json!({
                        "collectionName": collection,
                        "data": [qv],
                        "limit": top_k,
                        "outputFields": ["*"]
                    }),
                )
            };

            let resp = attach_optional_auth(
                client.post(&req_url).json(&payload),
                request.auth_header.as_deref(),
            )
            .send()
            .await
            .map_err(|e| state.redactor.redact_text(&format!("请求向量引擎失败: {e}")))?;
            if !resp.status().is_success() {
                let st = resp.status();
                let txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "向量引擎 ({target_vendor}) 返回 HTTP {st}: {}",
                    txt.chars().take(240).collect::<String>()
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析向量引擎响应 JSON 失败: {e}"))?;
            let (columns, rows, mut raw_points) =
                parse_external_vector_rest_response(&target_vendor, &body)?;
            if raw_points.is_empty() {
                raw_points.push(("query".to_string(), "Query".to_string(), qv.clone(), Some(0.0)));
            }
            let vecs: Vec<Vec<f32>> = raw_points.iter().map(|(_, _, v, _)| v.clone()).collect();
            let (dim, avg_norm, sparsity) = compute_vector_stats(&vecs);
            let projections = compute_pca_2d(&raw_points);
            let duration_ms = started.elapsed().as_millis() as u64;

            Ok(VectorSemanticExploreResultDto {
                mode,
                vendor: target_vendor.clone(),
                dimension: dim.max(qv.len()),
                avg_norm,
                sparsity_ratio: sparsity,
                generated_ddl: String::new(),
                executed_sql: format!("POST {req_url}"),
                columns,
                rows,
                projections,
                summary: format!(
                    "{target_vendor} 向量检索完成，命中 {} 条相似记录（维度={}，耗时 {}ms）",
                    vecs.len(),
                    dim.max(qv.len()),
                    duration_ms
                ),
                duration_ms,
            })
        }
        "inspect_stats" | "pca_projection" | "knn_search" => {
            let mut raw_points: Vec<(String, String, Vec<f32>, Option<f64>)> = Vec::new();
            let mut columns: Vec<String> = Vec::new();
            let mut rows: Vec<RowMap> = Vec::new();
            let mut executed_sql = String::new();
            let mut generated_ddl = String::new();

            if let Some(tbl) = request
                .table_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                let col = request.vector_column.as_deref().unwrap_or("embedding");
                if let Ok(ddl) = build_vector_index_ddl(
                    &vendor,
                    tbl,
                    col,
                    &metric,
                    &index_type,
                    request.hnsw_m.unwrap_or(16),
                    request.hnsw_ef_construction.unwrap_or(128),
                    request.ivf_lists.unwrap_or(100),
                ) {
                    generated_ddl = ddl;
                }
            }

            // Priority 1: Live database execution when profileId + tableName + vectorColumn provided
            if let (Some(pid), Some(tbl), Some(vcol)) = (
                request.profile_id.as_deref().map(str::trim).filter(|s| !s.is_empty()),
                request.table_name.as_deref().map(str::trim).filter(|s| !s.is_empty()),
                request.vector_column.as_deref().map(str::trim).filter(|s| !s.is_empty()),
            ) {
                let (profile, backend) = state
                    .resolve_backend_pub(pid, None)
                    .await
                    .map_err(|e| state.redactor.redact_text(&e))?;
                let engine = &profile.db_type;
                let db_name = request.db_name.as_deref().unwrap_or("");
                let db_opt = if db_name.trim().is_empty() {
                    None
                } else {
                    Some(db_name)
                };
                let safe_tbl = validate_safe_sql_ident(tbl, "向量目标表名")?;
                let safe_vcol = validate_safe_sql_ident(vcol, "向量列名")?;
                let safe_id = request
                    .id_column
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|s| validate_safe_sql_ident(s, "主键列名"))
                    .transpose()?;
                let safe_label = request
                    .label_column
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|s| validate_safe_sql_ident(s, "标签列名"))
                    .transpose()?;

                let q_tbl = quote_table(db_name, &safe_tbl, engine);
                let q_vcol = quote_ident(&safe_vcol, engine);
                let mut select_list = Vec::new();
                if let Some(ref ic) = safe_id {
                    select_list.push(quote_ident(ic, engine));
                }
                if let Some(ref lc) = safe_label {
                    select_list.push(quote_ident(lc, engine));
                }
                select_list.push(q_vcol.clone());

                let sql = if mode == "knn_search" {
                    let qv = request
                        .query_vector
                        .as_ref()
                        .filter(|v| !v.is_empty())
                        .ok_or_else(|| "KNN 向量检索需要提供非空 queryVector".to_string())?;
                    let vec_lit = format_vector_sql_literal(qv)?;
                    let dist_expr = match vendor.as_str() {
                        "tidb" => match metric.as_str() {
                            "l2" => format!("VEC_L2_DISTANCE({q_vcol}, '{vec_lit}')"),
                            _ => format!("VEC_COSINE_DISTANCE({q_vcol}, '{vec_lit}')"),
                        },
                        "oceanbase" => match metric.as_str() {
                            "l2" => format!("l2_distance({q_vcol}, '{vec_lit}')"),
                            "ip" => format!("negative_inner_product({q_vcol}, '{vec_lit}')"),
                            _ => format!("cosine_distance({q_vcol}, '{vec_lit}')"),
                        },
                        _ => {
                            let op = match metric.as_str() {
                                "l2" => "<->",
                                "ip" => "<#>",
                                _ => "<=>",
                            };
                            format!("({q_vcol} {op} '{vec_lit}'::vector)")
                        }
                    };
                    format!(
                        "SELECT {}, {dist_expr} AS distance FROM {q_tbl} WHERE {q_vcol} IS NOT NULL ORDER BY {dist_expr} ASC LIMIT {top_k}",
                        select_list.join(", ")
                    )
                } else {
                    format!(
                        "SELECT {} FROM {q_tbl} WHERE {q_vcol} IS NOT NULL LIMIT {top_k}",
                        select_list.join(", ")
                    )
                };

                executed_sql = sql.clone();
                let (cols, fetched_rows) =
                    run_collect_rows_capped(&backend, db_opt, &sql, top_k, 30)
                        .await
                        .map_err(|e| state.redactor.redact_text(&e))?;
                columns = cols;
                for (idx, row) in fetched_rows.iter().enumerate() {
                    if let Some(vec_val) = row.get(&safe_vcol).and_then(parse_vector_value) {
                        let id_s = safe_id
                            .as_ref()
                            .and_then(|c| row.get(c))
                            .map(value_to_display)
                            .unwrap_or_else(|| format!("row_{}", idx + 1));
                        let lbl_s = safe_label
                            .as_ref()
                            .and_then(|c| row.get(c))
                            .map(value_to_display)
                            .unwrap_or_else(|| id_s.clone());
                        let dist = row
                            .get("distance")
                            .and_then(|v| {
                                v.as_f64().or_else(|| v.as_str().and_then(|s| s.parse::<f64>().ok()))
                            });
                        raw_points.push((id_s, lbl_s, vec_val, dist));
                    }
                }
                rows = fetched_rows;
            } else if let Some(ref samples) = request.sample_vectors {
                // Offline / in-memory exploration on provided sampleVectors
                for s in samples {
                    if s.values.is_empty() || s.values.iter().any(|v| !v.is_finite()) {
                        continue;
                    }
                    let dist = request
                        .query_vector
                        .as_ref()
                        .filter(|qv| !qv.is_empty())
                        .map(|qv| compute_vector_distance(qv, &s.values, &metric));
                    let lbl = s
                        .label
                        .clone()
                        .filter(|l| !l.trim().is_empty())
                        .unwrap_or_else(|| s.id.clone());
                    raw_points.push((s.id.clone(), lbl, s.values.clone(), dist));
                }

                if mode == "knn_search" {
                    raw_points.sort_by(|a, b| {
                        a.3.unwrap_or(f64::INFINITY)
                            .total_cmp(&b.3.unwrap_or(f64::INFINITY))
                    });
                    raw_points.truncate(top_k);
                }

                columns = vec![
                    "id".to_string(),
                    "label".to_string(),
                    "dimension".to_string(),
                    "norm".to_string(),
                    "distance".to_string(),
                ];
                for (id, label, v, dist) in &raw_points {
                    let mut m = BTreeMap::new();
                    m.insert("id".to_string(), json!(id));
                    m.insert("label".to_string(), json!(label));
                    m.insert("dimension".to_string(), json!(v.len()));
                    m.insert("norm".to_string(), json!(round6(vector_l2_norm(v))));
                    m.insert(
                        "distance".to_string(),
                        dist.map(|d| json!(round6(d))).unwrap_or(Value::Null),
                    );
                    rows.push(m);
                }
            } else if let Some(ref qv) = request.query_vector {
                if !qv.is_empty() {
                    raw_points.push(("query".to_string(), "query".to_string(), qv.clone(), Some(0.0)));
                }
            }

            let vecs: Vec<Vec<f32>> = raw_points.iter().map(|(_, _, v, _)| v.clone()).collect();
            let (dim, avg_norm, sparsity) = compute_vector_stats(&vecs);
            let projections = compute_pca_2d(&raw_points);
            let duration_ms = started.elapsed().as_millis() as u64;
            let summary = format!(
                "向量探索 ({mode}/{vendor}) 完成：样本 {} 条、维度 {}、平均范数 {:.4}、稀疏率 {:.2}%（耗时 {}ms）",
                raw_points.len(),
                dim,
                avg_norm,
                sparsity * 100.0,
                duration_ms
            );

            Ok(VectorSemanticExploreResultDto {
                mode,
                vendor,
                dimension: dim,
                avg_norm,
                sparsity_ratio: sparsity,
                generated_ddl,
                executed_sql,
                columns,
                rows,
                projections,
                summary,
                duration_ms,
            })
        }
        other => Err(format!("不支持的向量探索模式: {other}")),
    }
}

// ============================================================================
// Command 2: Cloud-Native K8s port-forward & Multi-Hop SSH ProxyJump Registry
// ============================================================================

struct K8sChildGuard(StdChild);

impl Drop for K8sChildGuard {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

enum ManagedTunnelHandle {
    K8sProcess(K8sChildGuard),
    SshChain(InProcessSshTunnel),
}

struct ManagedCloudTunnel {
    info: ActiveCloudTunnelDto,
    handle: ManagedTunnelHandle,
}

static ACTIVE_CLOUD_TUNNELS: OnceLock<AsyncMutex<HashMap<String, ManagedCloudTunnel>>> =
    OnceLock::new();

fn cloud_tunnel_registry() -> &'static AsyncMutex<HashMap<String, ManagedCloudTunnel>> {
    ACTIVE_CLOUD_TUNNELS.get_or_init(|| AsyncMutex::new(HashMap::new()))
}

/// Gracefully stops and removes every active K8s port-forward and SSH ProxyJump tunnel.
pub async fn shutdown_all_cloud_tunnels() {
    let drained: Vec<ManagedCloudTunnel> = {
        let mut guard = cloud_tunnel_registry().lock().await;
        guard.drain().map(|(_, v)| v).collect()
    };
    for item in drained {
        match item.handle {
            ManagedTunnelHandle::K8sProcess(mut guard) => {
                let _ = guard.0.kill();
                let _ = guard.0.wait();
            }
            ManagedTunnelHandle::SshChain(tunnel) => {
                tunnel.stop().await;
            }
        }
    }
}

#[cfg(target_os = "windows")]
fn configure_hidden_child_cmd(cmd: &mut StdCommand) {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    cmd.creation_flags(CREATE_NO_WINDOW);
}

#[cfg(not(target_os = "windows"))]
fn configure_hidden_child_cmd(_cmd: &mut StdCommand) {}

fn validate_safe_kube_arg(raw: &str, label: &str) -> Result<String, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > 256 {
        return Err(format!("{label} 不能为空且长度不得超过 256 字符"));
    }
    if trimmed.starts_with('-') {
        return Err(format!("安全限制：{label} 禁止以 '-' 开头（防参数注入）"));
    }
    if trimmed.chars().any(char::is_control) {
        return Err(format!("安全限制：{label} 包含非法控制字符"));
    }
    let valid = trimmed
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-' | '/' | ':' | '@'));
    if !valid || trimmed.contains("..") {
        return Err(format!("安全限制：{label} 包含非法字符 '{trimmed}'"));
    }
    Ok(trimmed.to_string())
}

fn unquote_yaml_scalar(raw: &str) -> String {
    let trimmed = raw.trim();
    if trimmed.len() >= 2
        && ((trimmed.starts_with('"') && trimmed.ends_with('"'))
            || (trimmed.starts_with('\'') && trimmed.ends_with('\'')))
    {
        return trimmed[1..trimmed.len() - 1].to_string();
    }
    // Strip trailing unquoted `# comment`
    if let Some(pos) = trimmed.find(" #") {
        trimmed[..pos].trim().to_string()
    } else {
        trimmed.to_string()
    }
}

fn register_kubeconfig_secrets_from_text(content: &str, redactor: &Redactor) {
    const SENSITIVE_KEYS: &[&str] = &[
        "token",
        "password",
        "client-key-data",
        "client-certificate-data",
        "certificate-authority-data",
        "id-token",
        "refresh-token",
        "access-token",
    ];
    for line in content.lines() {
        let trimmed = line.trim().trim_start_matches('-').trim();
        if let Some((k, v)) = trimmed.split_once(':') {
            let key_clean = k.trim().trim_matches(['"', '\'']).to_ascii_lowercase();
            if SENSITIVE_KEYS.contains(&key_clean.as_str()) {
                let val_clean = unquote_yaml_scalar(v.trim_end_matches(','));
                if val_clean.len() >= 4 {
                    redactor.register_secret(&val_clean);
                }
            }
        }
    }
}

fn register_kubeconfig_secrets_from_json(val: &Value, redactor: &Redactor) {
    const SENSITIVE_KEYS: &[&str] = &[
        "token",
        "password",
        "client-key-data",
        "client-certificate-data",
        "certificate-authority-data",
        "id-token",
        "refresh-token",
        "access-token",
    ];
    match val {
        Value::Object(map) => {
            for (k, v) in map {
                if SENSITIVE_KEYS.contains(&k.to_ascii_lowercase().as_str()) {
                    if let Some(s) = v.as_str() {
                        let s = s.trim();
                        if s.len() >= 4 {
                            redactor.register_secret(s);
                        }
                    }
                }
                register_kubeconfig_secrets_from_json(v, redactor);
            }
        }
        Value::Array(arr) => {
            for item in arr {
                register_kubeconfig_secrets_from_json(item, redactor);
            }
        }
        _ => {}
    }
}

/// Parses a Kubernetes `~/.kube/config` document (YAML or JSON), registering sensitive credentials
/// into `redactor` so tokens/keys are never leaked into UI output or logs.
pub fn parse_kubeconfig_content(
    content: &str,
    redactor: Option<&Redactor>,
) -> Result<Vec<KubeContextInfoDto>, String> {
    if let Some(red) = redactor {
        register_kubeconfig_secrets_from_text(content, red);
    }
    let trimmed = content.trim();
    if trimmed.is_empty() {
        return Ok(Vec::new());
    }

    // JSON kubeconfig fast path
    if trimmed.starts_with('{') {
        let doc: Value = serde_json::from_str(trimmed)
            .map_err(|e| format!("解析 JSON 格式 kubeconfig 失败: {e}"))?;
        if let Some(red) = redactor {
            register_kubeconfig_secrets_from_json(&doc, red);
        }
        let current_ctx = doc
            .get("current-context")
            .and_then(Value::as_str)
            .unwrap_or("")
            .trim()
            .to_string();

        let mut cluster_servers: HashMap<String, String> = HashMap::new();
        if let Some(clusters) = doc.get("clusters").and_then(Value::as_array) {
            for item in clusters {
                let name = item.get("name").and_then(Value::as_str).unwrap_or("").trim();
                let server = item
                    .get("cluster")
                    .and_then(|c| c.get("server"))
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim();
                if !name.is_empty() {
                    let safe_srv = redactor
                        .map(|r| r.redact_text(server))
                        .unwrap_or_else(|| server.to_string());
                    cluster_servers.insert(name.to_string(), safe_srv);
                }
            }
        }

        let mut out = Vec::new();
        if let Some(contexts) = doc.get("contexts").and_then(Value::as_array) {
            for item in contexts {
                let name = item
                    .get("name")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim()
                    .to_string();
                if name.is_empty() {
                    continue;
                }
                let ctx_obj = item.get("context");
                let cluster = ctx_obj
                    .and_then(|c| c.get("cluster"))
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let namespace = ctx_obj
                    .and_then(|c| c.get("namespace"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("default")
                    .to_string();
                let server = cluster_servers.get(&cluster).cloned().unwrap_or_default();
                out.push(KubeContextInfoDto {
                    is_current: !current_ctx.is_empty() && name == current_ctx,
                    name,
                    cluster,
                    namespace,
                    server,
                });
            }
        }
        return Ok(out);
    }

    // YAML kubeconfig indentation-aware parser
    #[derive(Clone, Copy, PartialEq, Eq)]
    enum TopSection {
        None,
        Clusters,
        Contexts,
        Other,
    }

    let mut section = TopSection::None;
    let mut current_ctx = String::new();
    let mut cluster_servers: HashMap<String, String> = HashMap::new();
    let mut cur_cluster_name = String::new();
    let mut cur_cluster_server = String::new();

    #[derive(Default)]
    struct RawCtxEntry {
        name: String,
        cluster: String,
        namespace: String,
    }
    let mut raw_contexts: Vec<RawCtxEntry> = Vec::new();
    let mut cur_ctx = RawCtxEntry::default();
    let mut in_ctx_item = false;
    let mut in_cluster_item = false;

    let flush_cluster = |name: &mut String,
                         server: &mut String,
                         active: &mut bool,
                         map: &mut HashMap<String, String>| {
        if *active && !name.is_empty() {
            let safe_srv = redactor
                .map(|r| r.redact_text(server))
                .unwrap_or_else(|| server.clone());
            map.insert(std::mem::take(name), safe_srv);
        }
        name.clear();
        server.clear();
        *active = false;
    };

    let flush_context = |entry: &mut RawCtxEntry,
                         active: &mut bool,
                         list: &mut Vec<RawCtxEntry>| {
        if *active && !entry.name.is_empty() {
            list.push(std::mem::take(entry));
        }
        *entry = RawCtxEntry::default();
        *active = false;
    };

    for raw_line in content.lines() {
        let stripped_right = raw_line.trim_end();
        let trimmed = stripped_right.trim_start();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        let indent = stripped_right.len() - trimmed.len();

        // Top-level YAML key (indent == 0)
        if indent == 0 && !trimmed.starts_with('-') {
            flush_cluster(
                &mut cur_cluster_name,
                &mut cur_cluster_server,
                &mut in_cluster_item,
                &mut cluster_servers,
            );
            flush_context(&mut cur_ctx, &mut in_ctx_item, &mut raw_contexts);

            if let Some((k, v)) = trimmed.split_once(':') {
                let key = k.trim();
                let val = unquote_yaml_scalar(v);
                match key {
                    "current-context" => {
                        current_ctx = val;
                        section = TopSection::None;
                    }
                    "clusters" => section = TopSection::Clusters,
                    "contexts" => section = TopSection::Contexts,
                    _ => section = TopSection::Other,
                }
            }
            continue;
        }

        match section {
            TopSection::Clusters => {
                let is_list_start = trimmed.starts_with("- ") || trimmed == "-";
                let body = if let Some(rest) = trimmed.strip_prefix('-') {
                    flush_cluster(
                        &mut cur_cluster_name,
                        &mut cur_cluster_server,
                        &mut in_cluster_item,
                        &mut cluster_servers,
                    );
                    in_cluster_item = true;
                    rest.trim()
                } else {
                    trimmed
                };
                if is_list_start && body.is_empty() {
                    continue;
                }
                if let Some((k, v)) = body.split_once(':') {
                    let key = k.trim();
                    let val = unquote_yaml_scalar(v);
                    if key == "name" && !val.is_empty() {
                        cur_cluster_name = val;
                    } else if key == "server" && !val.is_empty() {
                        cur_cluster_server = val;
                    }
                }
            }
            TopSection::Contexts => {
                let is_list_start = trimmed.starts_with("- ") || trimmed == "-";
                let body = if let Some(rest) = trimmed.strip_prefix('-') {
                    flush_context(&mut cur_ctx, &mut in_ctx_item, &mut raw_contexts);
                    in_ctx_item = true;
                    rest.trim()
                } else {
                    trimmed
                };
                if is_list_start && body.is_empty() {
                    continue;
                }
                if let Some((k, v)) = body.split_once(':') {
                    let key = k.trim();
                    let val = unquote_yaml_scalar(v);
                    match key {
                        "name" if !val.is_empty() => cur_ctx.name = val,
                        "cluster" if !val.is_empty() => cur_ctx.cluster = val,
                        "namespace" if !val.is_empty() => cur_ctx.namespace = val,
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }

    flush_cluster(
        &mut cur_cluster_name,
        &mut cur_cluster_server,
        &mut in_cluster_item,
        &mut cluster_servers,
    );
    flush_context(&mut cur_ctx, &mut in_ctx_item, &mut raw_contexts);

    let out = raw_contexts
        .into_iter()
        .map(|entry| {
            let server = cluster_servers
                .get(&entry.cluster)
                .cloned()
                .unwrap_or_default();
            let ns = if entry.namespace.trim().is_empty() {
                "default".to_string()
            } else {
                entry.namespace
            };
            KubeContextInfoDto {
                is_current: !current_ctx.is_empty() && entry.name == current_ctx,
                name: entry.name,
                cluster: entry.cluster,
                namespace: ns,
                server,
            }
        })
        .collect();
    Ok(out)
}

fn resolve_kubeconfig_path(explicit: Option<&str>) -> Result<PathBuf, String> {
    if let Some(raw) = explicit.map(str::trim).filter(|s| !s.is_empty()) {
        let p = Path::new(raw);
        reject_traversal_components(p).map_err(|e| e.to_string())?;
        return Ok(p.to_path_buf());
    }
    if let Ok(env_kc) = std::env::var("KUBECONFIG") {
        let sep = if cfg!(target_os = "windows") { ';' } else { ':' };
        if let Some(first) = env_kc.split(sep).map(str::trim).find(|s| !s.is_empty()) {
            return Ok(PathBuf::from(first));
        }
    }
    let home = std::env::var("USERPROFILE")
        .or_else(|_| std::env::var("HOME"))
        .map_err(|_| "无法定位当前用户主目录以读取 ~/.kube/config".to_string())?;
    Ok(PathBuf::from(home).join(".kube").join("config"))
}

fn allocate_loopback_port(preferred: Option<u16>) -> Result<u16, String> {
    if let Some(p) = preferred.filter(|&v| v > 0) {
        return Ok(p);
    }
    let listener = StdTcpListener::bind("127.0.0.1:0")
        .map_err(|e| format!("分配本地回环转发端口失败: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("获取本地回环端口失败: {e}"))?
        .port();
    drop(listener);
    Ok(port)
}

fn snapshot_active_tunnels(map: &mut HashMap<String, ManagedCloudTunnel>) -> Vec<ActiveCloudTunnelDto> {
    for item in map.values_mut() {
        if let ManagedTunnelHandle::K8sProcess(ref mut guard) = item.handle {
            match guard.0.try_wait() {
                Ok(Some(status)) => {
                    item.info.status = if status.success() {
                        "stopped".to_string()
                    } else {
                        "error".to_string()
                    };
                }
                Ok(None) => {
                    item.info.status = "running".to_string();
                }
                Err(_) => {
                    item.info.status = "error".to_string();
                }
            }
        }
    }
    let mut list: Vec<ActiveCloudTunnelDto> = map.values().map(|m| m.info.clone()).collect();
    list.sort_by_key(|t| t.created_at_ms);
    list
}

fn build_ssh_auth_from_hop(hop: &SshJumpHopSpecDto, redactor: &Redactor) -> Result<SshAuthMethod, String> {
    if let Some(ref s) = hop.secret {
        if !s.trim().is_empty() {
            redactor.register_secret(s);
        }
    }
    if let Some(ref p) = hop.passphrase {
        if !p.trim().is_empty() {
            redactor.register_secret(p);
        }
    }
    let kind = hop.auth_kind.trim().to_ascii_lowercase();
    match kind.as_str() {
        "private_key" => {
            let passphrase = hop
                .passphrase
                .as_ref()
                .filter(|p| !p.is_empty())
                .map(|p| Zeroizing::new(p.clone()));
            if let Some(path) = hop
                .private_key_path
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                reject_traversal_components(Path::new(path)).map_err(|e| e.to_string())?;
                Ok(SshAuthMethod::PrivateKeyFile {
                    path: path.to_string(),
                    passphrase,
                })
            } else if let Some(pem) = hop
                .secret
                .as_deref()
                .filter(|s| s.contains("PRIVATE KEY"))
            {
                Ok(SshAuthMethod::PrivateKeyPem {
                    pem: Zeroizing::new(pem.to_string()),
                    passphrase,
                })
            } else {
                Err(format!(
                    "SSH 节点 {} 使用私钥认证时必须提供 privateKeyPath 或 PEM 私钥内容",
                    hop.host
                ))
            }
        }
        _ => {
            let pwd = hop
                .secret
                .as_deref()
                .filter(|s| !s.is_empty())
                .ok_or_else(|| format!("SSH 节点 {} 使用密码认证时密码不能为空", hop.host))?;
            Ok(SshAuthMethod::Password(Zeroizing::new(pwd.to_string())))
        }
    }
}

pub async fn cloud_tunnel_manage(
    state: &AppState,
    request: CloudTunnelRequestDto,
) -> Result<CloudTunnelResultDto, String> {
    let action = request.action.trim().to_ascii_lowercase();
    match action.as_str() {
        "list_kube_contexts" => {
            let kc_path = resolve_kubeconfig_path(request.kubeconfig_path.as_deref())?;
            let kube_contexts = if kc_path.is_file() {
                let raw = std::fs::read_to_string(&kc_path)
                    .map_err(|e| format!("读取 kubeconfig ({}) 失败: {e}", display_clean_path(&kc_path)))?;
                parse_kubeconfig_content(&raw, Some(&state.redactor))?
            } else {
                Vec::new()
            };
            let active_tunnels = {
                let mut guard = cloud_tunnel_registry().lock().await;
                snapshot_active_tunnels(&mut guard)
            };
            let summary = if kube_contexts.is_empty() {
                format!(
                    "未在 {} 发现可用 Kubernetes 上下文",
                    display_clean_path(&kc_path)
                )
            } else {
                format!("已解析 {} 个 Kubernetes 集群上下文", kube_contexts.len())
            };
            Ok(CloudTunnelResultDto {
                action,
                kube_contexts,
                active_tunnels,
                tunnel: None,
                summary,
            })
        }
        "list_active_tunnels" => {
            let active_tunnels = {
                let mut guard = cloud_tunnel_registry().lock().await;
                snapshot_active_tunnels(&mut guard)
            };
            let running = active_tunnels.iter().filter(|t| t.status == "running").count();
            Ok(CloudTunnelResultDto {
                action,
                kube_contexts: Vec::new(),
                active_tunnels,
                tunnel: None,
                summary: format!("当前共有 {running} 条活跃云原生/SSH 隧道"),
            })
        }
        "stop_tunnel" => {
            let tid = request
                .tunnel_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "停止隧道需要提供 tunnelId".to_string())?;
            let removed = {
                let mut guard = cloud_tunnel_registry().lock().await;
                guard.remove(tid)
            };
            let mut stopped_info = match removed {
                Some(ManagedCloudTunnel { mut info, handle }) => {
                    match handle {
                        ManagedTunnelHandle::K8sProcess(mut guard) => {
                            let _ = guard.0.kill();
                            let _ = guard.0.wait();
                        }
                        ManagedTunnelHandle::SshChain(tunnel) => {
                            tunnel.stop().await;
                        }
                    }
                    info.status = "stopped".to_string();
                    Some(info)
                }
                None => return Err(format!("未找到隧道 ID: {tid}")),
            };
            let active_tunnels = {
                let mut guard = cloud_tunnel_registry().lock().await;
                snapshot_active_tunnels(&mut guard)
            };
            let label = stopped_info
                .as_ref()
                .map(|t| t.label.clone())
                .unwrap_or_else(|| tid.to_string());
            Ok(CloudTunnelResultDto {
                action,
                kube_contexts: Vec::new(),
                active_tunnels,
                tunnel: stopped_info.take(),
                summary: format!("已安全停止隧道：{label}"),
            })
        }
        "start_k8s_forward" => {
            let resource = validate_safe_kube_arg(
                request.resource_target.as_deref().unwrap_or(""),
                "Kubernetes 目标资源（如 svc/postgres 或 pod/mysql-0）",
            )?;
            let remote_port = request
                .remote_port
                .filter(|&p| p > 0)
                .ok_or_else(|| "必须提供有效的目标远程端口 remotePort (1~65535)".to_string())?;
            let local_port = allocate_loopback_port(request.local_port)?;
            let ns = match request
                .namespace
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                Some(v) => Some(validate_safe_kube_arg(v, "Kubernetes 命名空间")?),
                None => None,
            };
            let ctx = match request
                .kube_context
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                Some(v) => Some(validate_safe_kube_arg(v, "Kubernetes 上下文")?),
                None => None,
            };
            let kc_path_opt = match request
                .kubeconfig_path
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                Some(raw) => {
                    reject_traversal_components(Path::new(raw)).map_err(|e| e.to_string())?;
                    Some(raw.to_string())
                }
                None => None,
            };

            let mut cmd = StdCommand::new("kubectl");
            configure_hidden_child_cmd(&mut cmd);
            cmd.arg("port-forward")
                .arg("--address")
                .arg("127.0.0.1");
            if let Some(ref kc) = kc_path_opt {
                cmd.arg("--kubeconfig").arg(kc);
            }
            if let Some(ref c) = ctx {
                cmd.arg("--context").arg(c);
            }
            if let Some(ref n) = ns {
                cmd.arg("-n").arg(n);
            }
            cmd.arg(&resource)
                .arg(format!("{local_port}:{remote_port}"))
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::piped());

            let mut child = cmd.spawn().map_err(|e| {
                format!("启动 kubectl port-forward 失败（请确认本机已安装 kubectl 且在 PATH 中）: {e}")
            })?;

            // Brief liveness probe so immediate kubectl auth/not-found errors surface right away
            tokio::time::sleep(Duration::from_millis(250)).await;
            if let Ok(Some(exit_status)) = child.try_wait() {
                let mut err_buf = String::new();
                if let Some(mut stderr) = child.stderr.take() {
                    use std::io::Read as _;
                    let _ = stderr.read_to_string(&mut err_buf);
                }
                let clean_err = state.redactor.redact_text(err_buf.trim());
                return Err(format!(
                    "kubectl port-forward 启动后立即退出 ({exit_status}): {}",
                    if clean_err.is_empty() {
                        "请检查上下文权限与资源名称".to_string()
                    } else {
                        clean_err.chars().take(400).collect::<String>()
                    }
                ));
            }

            let tunnel_id = format!("k8s-{}", Uuid::new_v4().simple());
            let ns_disp = ns.as_deref().unwrap_or("default");
            let label = format!("K8s {ns_disp}/{resource}:{remote_port}");
            let info = ActiveCloudTunnelDto {
                tunnel_id: tunnel_id.clone(),
                kind: "k8s_port_forward".to_string(),
                label: label.clone(),
                local_host: "127.0.0.1".to_string(),
                local_port,
                remote_target: format!("{ns_disp}/{resource}:{remote_port}"),
                hop_count: 1,
                status: "running".to_string(),
                created_at_ms: Local::now().timestamp_millis(),
            };

            let active_tunnels = {
                let mut guard = cloud_tunnel_registry().lock().await;
                guard.insert(
                    tunnel_id,
                    ManagedCloudTunnel {
                        info: info.clone(),
                        handle: ManagedTunnelHandle::K8sProcess(K8sChildGuard(child)),
                    },
                );
                snapshot_active_tunnels(&mut guard)
            };

            Ok(CloudTunnelResultDto {
                action,
                kube_contexts: Vec::new(),
                active_tunnels,
                tunnel: Some(info.clone()),
                summary: format!(
                    "Kubernetes 端口转发已启动：{label} -> 127.0.0.1:{local_port}"
                ),
            })
        }
        "start_ssh_jump_chain" => {
            let hops = request.hops.unwrap_or_default();
            if hops.is_empty() {
                return Err("启动多跳 SSH ProxyJump 隧道至少需要配置 1 个跳板机节点".to_string());
            }
            if hops.len() > MAX_SSH_JUMP_HOPS {
                return Err(format!("多跳 SSH ProxyJump 最多支持 {MAX_SSH_JUMP_HOPS} 跳"));
            }
            let target_host = request
                .target_host
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "多跳 SSH 隧道必须指定最终目标数据库主机 targetHost".to_string())?
                .to_string();
            let target_port = request
                .target_port
                .filter(|&p| p > 0)
                .ok_or_else(|| "多跳 SSH 隧道必须指定有效目标端口 targetPort (1~65535)".to_string())?;

            let mut intermediate_jumps: Vec<SshJumpHopConfig> =
                Vec::with_capacity(hops.len().saturating_sub(1));
            let mut chain_labels: Vec<String> = Vec::with_capacity(hops.len() + 1);
            for hop in &hops[..hops.len() - 1] {
                let host = hop.host.trim().to_string();
                let user = hop.username.trim().to_string();
                if host.is_empty() || user.is_empty() {
                    return Err("多跳 SSH 中间节点主机名与用户名不能为空".to_string());
                }
                let port = if hop.port == 0 { 22 } else { hop.port };
                let auth = build_ssh_auth_from_hop(hop, &state.redactor)?;
                chain_labels.push(format!("{user}@{host}:{port}"));
                intermediate_jumps.push(SshJumpHopConfig {
                    ssh_host: host,
                    ssh_port: port,
                    username: user,
                    auth,
                    expected_host_fingerprint: None,
                    strict_host_key_checking: false,
                });
            }

            let last_hop = &hops[hops.len() - 1];
            let last_host = last_hop.host.trim().to_string();
            let last_user = last_hop.username.trim().to_string();
            if last_host.is_empty() || last_user.is_empty() {
                return Err("最终 SSH 跳板机节点主机名与用户名不能为空".to_string());
            }
            let last_port = if last_hop.port == 0 { 22 } else { last_hop.port };
            let last_auth = build_ssh_auth_from_hop(last_hop, &state.redactor)?;
            chain_labels.push(format!("{last_user}@{last_host}:{last_port}"));
            chain_labels.push(format!("{target_host}:{target_port}"));

            let forward_cfg = SshForwardConfig {
                ssh_host: last_host,
                ssh_port: last_port,
                username: last_user,
                auth: last_auth,
                remote_db_host: target_host.clone(),
                remote_db_port: target_port,
                expected_host_fingerprint: None,
                strict_host_key_checking: false,
                jump_hosts: intermediate_jumps,
                proxy: None,
                keepalive_secs: Some(30),
                use_ssh_agent: false,
            };

            let preferred_port = request.local_port.unwrap_or(0);
            let ssh_tunnel = InProcessSshTunnel::start_on_local_port(forward_cfg, preferred_port)
                .await
                .map_err(|e| state.redactor.redact_text(&format!("建立多跳 SSH ProxyJump 隧道失败: {e}")))?;

            let local_port = ssh_tunnel.local_port();
            let tunnel_id = format!("ssh-{}", Uuid::new_v4().simple());
            let label = format!("SSH {}跳: {}", hops.len(), chain_labels.join(" -> "));
            let info = ActiveCloudTunnelDto {
                tunnel_id: tunnel_id.clone(),
                kind: "ssh_proxy_jump".to_string(),
                label: label.clone(),
                local_host: "127.0.0.1".to_string(),
                local_port,
                remote_target: format!("{target_host}:{target_port}"),
                hop_count: hops.len(),
                status: "running".to_string(),
                created_at_ms: Local::now().timestamp_millis(),
            };

            let active_tunnels = {
                let mut guard = cloud_tunnel_registry().lock().await;
                guard.insert(
                    tunnel_id,
                    ManagedCloudTunnel {
                        info: info.clone(),
                        handle: ManagedTunnelHandle::SshChain(ssh_tunnel),
                    },
                );
                snapshot_active_tunnels(&mut guard)
            };

            Ok(CloudTunnelResultDto {
                action,
                kube_contexts: Vec::new(),
                active_tunnels,
                tunnel: Some(info),
                summary: format!(
                    "多跳 SSH 隧道已建立（{} 跳）：127.0.0.1:{local_port} -> {target_host}:{target_port}",
                    hops.len()
                ),
            })
        }
        other => Err(format!("不支持的云隧道操作: {other}")),
    }
}

// ============================================================================
// Command 3: Stateful Interactive Stored Routine Debugger Session Registry
// ============================================================================

struct ActiveRoutineDebugSession {
    session_id: String,
    db_name: Option<String>,
    routine_name: String,
    dialect: String,
    engine_mode: String,
    status: String,
    statements: Vec<(usize, String)>,
    breakpoints: HashSet<usize>,
    current_index: usize,
    dry_run_rollback: bool,
    dry_run_rolled_back: bool,
    tx_opened_by_us: bool,
    prev_manual_mode: bool,
    call_stack: Vec<String>,
    variables: BTreeMap<String, String>,
    history_frames: Vec<RoutineDebugFrameDto>,
    warnings: Vec<String>,
    backend: Option<Arc<dyn DbBackend>>,
    db_engine: Option<DbEngineType>,
    created_at_ms: i64,
}

impl ActiveRoutineDebugSession {
    fn to_dto(&self, summary: String) -> RoutineDebugSessionStateDto {
        let (cur_line, cur_stmt) = self
            .statements
            .get(self.current_index)
            .cloned()
            .or_else(|| {
                self.history_frames
                    .last()
                    .map(|f| (f.line_number, f.statement.clone()))
            })
            .unwrap_or_else(|| (1, String::new()));
        RoutineDebugSessionStateDto {
            session_id: self.session_id.clone(),
            routine_name: self.routine_name.clone(),
            dialect: self.dialect.clone(),
            engine_mode: self.engine_mode.clone(),
            status: self.status.clone(),
            current_step_index: self.current_index,
            total_steps: self.statements.len(),
            current_line_number: cur_line,
            current_statement: cur_stmt,
            dry_run_rolled_back: self.dry_run_rolled_back,
            call_stack: self.call_stack.clone(),
            variables: self.variables.clone(),
            history_frames: self.history_frames.clone(),
            warnings: self.warnings.clone(),
            summary,
        }
    }

    async fn rollback_live_tx_if_needed(&mut self) {
        if !self.dry_run_rollback || self.dry_run_rolled_back {
            return;
        }
        if let Some(ref backend) = self.backend {
            let (rtx, _rrx) = mpsc::channel::<QueryChunk>(2);
            let _ = backend
                .execute_query(
                    QueryReq {
                        database: self.db_name.clone(),
                        sql: "ROLLBACK TO SAVEPOINT pacer_dbg_session".to_string(),
                        limit: None,
                        query_id: None,
                        timeout_sec: Some(5),
                    },
                    rtx,
                )
                .await;
            if self.tx_opened_by_us {
                let _ = backend.rollback_transaction().await;
                let _ = backend.set_manual_transaction(self.prev_manual_mode).await;
                self.tx_opened_by_us = false;
            }
        }
        self.dry_run_rolled_back = true;
    }
}

static DEBUG_SESSION_REGISTRY: OnceLock<AsyncMutex<HashMap<String, ActiveRoutineDebugSession>>> =
    OnceLock::new();

fn debug_session_registry() -> &'static AsyncMutex<HashMap<String, ActiveRoutineDebugSession>> {
    DEBUG_SESSION_REGISTRY.get_or_init(|| AsyncMutex::new(HashMap::new()))
}

/// Rolls back and closes all active interactive routine debugging sessions cleanly on shutdown.
pub async fn shutdown_all_debug_sessions() {
    let sessions: Vec<ActiveRoutineDebugSession> = {
        let mut guard = debug_session_registry().lock().await;
        guard.drain().map(|(_, s)| s).collect()
    };
    for mut s in sessions {
        s.rollback_live_tx_if_needed().await;
    }
}

fn eval_debug_expr(expr: &str, vars: &BTreeMap<String, String>) -> String {
    let trimmed = expr.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    if (trimmed.starts_with('\'') && trimmed.ends_with('\'') && trimmed.len() >= 2)
        || (trimmed.starts_with('"') && trimmed.ends_with('"') && trimmed.len() >= 2)
    {
        return trimmed[1..trimmed.len() - 1].to_string();
    }
    let lookup = |tok: &str| -> Option<String> {
        let key = tok.trim().trim_start_matches(['@', ':']);
        if let Some(v) = vars.get(key) {
            return Some(v.clone());
        }
        vars.iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(key))
            .map(|(_, v)| v.clone())
    };
    if let Some(v) = lookup(trimmed) {
        return v;
    }
    for op in [" + ", " - ", " * ", " / "] {
        if let Some((lhs, rhs)) = trimmed.split_once(op) {
            let lv = eval_debug_expr(lhs, vars).parse::<f64>().ok();
            let rv = eval_debug_expr(rhs, vars).parse::<f64>().ok();
            if let (Some(a), Some(b)) = (lv, rv) {
                let res = match op.trim() {
                    "+" => a + b,
                    "-" => a - b,
                    "*" => a * b,
                    "/" if b.abs() > f64::EPSILON => a / b,
                    _ => return trimmed.to_string(),
                };
                if (res - res.round()).abs() < 1e-9 && res.abs() < 1e15 {
                    return format!("{}", res.round() as i64);
                }
                return format!("{res:.6}")
                    .trim_end_matches('0')
                    .trim_end_matches('.')
                    .to_string();
            }
        }
    }
    if trimmed.contains("||") {
        return trimmed
            .split("||")
            .map(|part| eval_debug_expr(part, vars))
            .collect();
    }
    trimmed.to_string()
}

fn substitute_debug_vars(sql: &str, vars: &BTreeMap<String, String>) -> String {
    let mut out = sql.to_string();
    for (k, v) in vars {
        let quoted = if v.parse::<f64>().is_ok() {
            v.clone()
        } else {
            format!("'{}'", v.replace('\'', "''"))
        };
        for prefix in [":", "@", "$"] {
            let tok = format!("{prefix}{k}");
            if out.contains(&tok) {
                out = out.replace(&tok, &quoted);
            }
        }
    }
    out
}

async fn execute_single_debug_step(
    session: &mut ActiveRoutineDebugSession,
    redactor: &Redactor,
    step_into: bool,
) -> RoutineDebugFrameDto {
    let (line_no, stmt) = session.statements[session.current_index].clone();
    let step_started = Instant::now();
    let upper = stmt.to_ascii_uppercase();
    let hit_bp = session.breakpoints.contains(&line_no);
    let mut status = if hit_bp { "breakpoint" } else { "ok" }.to_string();
    let mut note: Option<String> = None;

    if upper.starts_with("BEGIN") {
        session.call_stack.push(format!("block@L{line_no}"));
    } else if upper.starts_with("IF ") || upper.starts_with("IF\n") {
        session.call_stack.push(format!("if@L{line_no}"));
    } else if step_into
        && (upper.starts_with("CALL ")
            || upper.starts_with("PERFORM ")
            || upper.starts_with("EXEC "))
    {
        let callee = stmt
            .split_whitespace()
            .nth(1)
            .unwrap_or("sub_routine")
            .split('(')
            .next()
            .unwrap_or("sub_routine")
            .to_string();
        session.call_stack.push(format!("{callee}@L{line_no}"));
        note = Some(format!("步入子过程调用: {callee}"));
    } else if (upper.starts_with("END IF") || upper == "END" || upper.starts_with("END "))
        && session.call_stack.len() > 1
    {
        session.call_stack.pop();
    }

    if upper.starts_with("DECLARE ") {
        let rest = stmt[8..].trim();
        if let Some(var_name) = rest.split_whitespace().next() {
            let clean_var = var_name.trim_start_matches(['@', ':']).to_string();
            let init_val = if let Some(pos) = upper.find("DEFAULT ") {
                eval_debug_expr(&stmt[pos + 8..], &session.variables)
            } else if let Some((_, rhs)) = rest.split_once(":=") {
                eval_debug_expr(rhs, &session.variables)
            } else {
                "NULL".to_string()
            };
            session.variables.insert(clean_var.clone(), init_val.clone());
            note = Some(format!("声明变量 {clean_var} = {init_val}"));
        }
    } else if upper.starts_with("SET ") {
        let rest = stmt[4..].trim();
        if let Some((lhs, rhs)) = rest.split_once('=') {
            let var_name = lhs.trim().trim_start_matches(['@', ':']).to_string();
            let val = eval_debug_expr(rhs, &session.variables);
            session.variables.insert(var_name.clone(), val.clone());
            note = Some(format!("变量赋值 {var_name} = {val}"));
        }
    } else if let Some((lhs, rhs)) = stmt.split_once(":=") {
        let var_name = lhs
            .split_whitespace()
            .last()
            .unwrap_or("")
            .trim_start_matches(['@', ':'])
            .to_string();
        if !var_name.is_empty()
            && var_name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '_')
        {
            let val = eval_debug_expr(rhs, &session.variables);
            session.variables.insert(var_name.clone(), val.clone());
            note = Some(format!("变量赋值 {var_name} := {val}"));
        }
    } else if upper.starts_with("RETURN") {
        let expr = stmt[6..].trim();
        if !expr.is_empty() {
            let ret_val = eval_debug_expr(expr, &session.variables);
            session.variables.insert("$return".to_string(), ret_val.clone());
            note = Some(format!("返回值: {ret_val}"));
        }
        status = "returned".to_string();
    } else if upper.starts_with("RAISE NOTICE") || upper.starts_with("DBMS_OUTPUT") {
        note = Some(format!(
            "调试输出: {}",
            stmt.chars().take(120).collect::<String>()
        ));
    } else if upper.starts_with("SELECT ") {
        if let (Some(ref backend), Some(ref eng)) = (&session.backend, &session.db_engine) {
            let bound = substitute_debug_vars(&stmt, &session.variables);
            if validate_single_readonly_sql(&bound, eng).is_ok() {
                match run_collect_rows_capped(backend, session.db_name.as_deref(), &bound, 5, 10)
                    .await
                {
                    Ok((cols, rows)) => {
                        if let Some(first) = rows.first() {
                            for col in cols.iter().take(8) {
                                if let Some(v) = first.get(col) {
                                    session.variables.insert(col.clone(), value_to_display(v));
                                }
                            }
                        }
                        note = Some(format!("实时查询返回 {} 行并更新观测变量", rows.len()));
                    }
                    Err(err) => {
                        note = Some(format!(
                            "查询探针跳过: {}",
                            redactor.redact_text(&err)
                        ));
                    }
                }
            }
        }
    } else if upper.starts_with("INSERT ")
        || upper.starts_with("UPDATE ")
        || upper.starts_with("DELETE ")
    {
        if let Some(ref backend) = session.backend {
            let bound = substitute_debug_vars(&stmt, &session.variables);
            let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
            match backend
                .execute_query(
                    QueryReq {
                        database: session.db_name.clone(),
                        sql: bound,
                        limit: None,
                        query_id: None,
                        timeout_sec: Some(10),
                    },
                    tx,
                )
                .await
            {
                Ok(sum) if sum.success => {
                    let affected = sum.affected_rows.unwrap_or(0);
                    session
                        .variables
                        .insert("$affected_rows".to_string(), affected.to_string());
                    note = Some(if session.dry_run_rollback {
                        format!("已在回滚隔离事务内试跑 DML（影响 {affected} 行，停止或完成时将自动回滚）")
                    } else {
                        format!("已执行 DML（影响 {affected} 行）")
                    });
                }
                Ok(sum) => {
                    note = Some(format!(
                        "DML 执行返回错误: {}",
                        redactor.redact_text(sum.error_message.as_deref().unwrap_or("未知错误"))
                    ));
                }
                Err(err) => {
                    note = Some(format!(
                        "DML 执行失败: {}",
                        redactor.redact_text(&err.to_string())
                    ));
                }
            }
        } else if session.dry_run_rollback {
            note = Some("静态步进干跑模式：已记录 DML 步骤".to_string());
        }
    }

    let step_idx = session.current_index + 1;
    let frame = RoutineDebugFrameDto {
        step_index: step_idx,
        line_number: line_no,
        statement: stmt,
        hit_breakpoint: hit_bp,
        call_stack: session.call_stack.clone(),
        variables: session.variables.clone(),
        elapsed_ms: step_started.elapsed().as_millis() as u64,
        status: status.clone(),
        output_note: note,
    };
    session.history_frames.push(frame.clone());
    session.current_index += 1;

    if status == "returned" || session.current_index >= session.statements.len() {
        session.status = "completed".to_string();
        session.rollback_live_tx_if_needed().await;
    } else {
        session.status = "paused".to_string();
    }
    frame
}

pub async fn routine_debug_session_action(
    state: &AppState,
    request: RoutineDebugSessionActionRequestDto,
) -> Result<RoutineDebugSessionStateDto, String> {
    let action = request.action.trim().to_ascii_lowercase();
    match action.as_str() {
        "start" => {
            let routine_name = request
                .routine_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("anonymous_routine")
                .to_string();
            let body = request.routine_body.unwrap_or_default();
            let statements = parse_routine_statements(&body);
            let dry_run = request.dry_run_rollback.unwrap_or(true);
            let breakpoints: HashSet<usize> =
                request.breakpoints.unwrap_or_default().into_iter().collect();
            let session_id = format!("dbg-{}", Uuid::new_v4().simple());

            let mut dialect = "sql".to_string();
            let mut engine_mode = "static_step".to_string();
            let mut warnings = Vec::new();
            let mut backend_opt: Option<Arc<dyn DbBackend>> = None;
            let mut db_engine_opt: Option<DbEngineType> = None;
            let mut tx_opened_by_us = false;
            let mut prev_manual_mode = false;
            let db_name = request
                .db_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string);

            if let Some(pid) = request
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                match state
                    .resolve_backend_for_session(pid, Some(&session_id), None)
                    .await
                {
                    Ok((profile, backend)) => {
                        if !dry_run && is_profile_read_only(&profile) {
                            return Err(
                                "只读连接禁止关闭回滚保护，请保持 dryRunRollback=true 启动交互调试"
                                    .to_string(),
                            );
                        }
                        dialect = profile.db_type.as_pacer_db_type().to_string();
                        db_engine_opt = Some(profile.db_type.clone());

                        // Probe real PostgreSQL pldbgapi listener extension when available
                        if matches!(
                            profile.db_type,
                            DbEngineType::PostgreSql
                                | DbEngineType::OpenGauss
                                | DbEngineType::Kingbase
                        ) {
                            if let Ok((_, rows)) = run_collect_rows_capped(
                                &backend,
                                db_name.as_deref(),
                                "SELECT extname, extversion FROM pg_extension WHERE extname = 'pldbgapi'",
                                1,
                                5,
                            )
                            .await
                            {
                                if let Some(r) = rows.first() {
                                    let ver = r
                                        .get("extversion")
                                        .map(value_to_display)
                                        .unwrap_or_else(|| "1.x".to_string());
                                    engine_mode = "pldbgapi_live".to_string();
                                    warnings.push(format!(
                                        "已连接 PostgreSQL pldbgapi ({ver}) 实时调试接口"
                                    ));
                                }
                            }
                        }

                        // Open rollback-guarded savepoint transaction when supported
                        if let Ok(tx_st) = backend.transaction_status().await {
                            if tx_st.supported && dry_run {
                                prev_manual_mode = tx_st.manual_mode;
                                if !tx_st.in_transaction
                                    && backend.set_manual_transaction(true).await.is_ok()
                                {
                                    tx_opened_by_us = true;
                                }
                                let (stx, _srx) = mpsc::channel::<QueryChunk>(2);
                                let _ = backend
                                    .execute_query(
                                        QueryReq {
                                            database: db_name.clone(),
                                            sql: "SAVEPOINT pacer_dbg_session".to_string(),
                                            limit: None,
                                            query_id: None,
                                            timeout_sec: Some(5),
                                        },
                                        stx,
                                    )
                                    .await;
                                if engine_mode == "static_step" {
                                    engine_mode = "live_tx_step".to_string();
                                }
                            }
                        }
                        backend_opt = Some(backend);
                    }
                    Err(err) => {
                        warnings.push(format!(
                            "连接目标实例失败，已降级为本地静态交互单步模式: {}",
                            state.redactor.redact_text(&err)
                        ));
                    }
                }
            }

            let initial_status = if statements.is_empty() {
                "completed".to_string()
            } else {
                "paused".to_string()
            };
            let total_steps = statements.len();
            let mut session = ActiveRoutineDebugSession {
                session_id: session_id.clone(),
                db_name,
                routine_name: routine_name.clone(),
                dialect,
                engine_mode: engine_mode.clone(),
                status: initial_status,
                statements,
                breakpoints,
                current_index: 0,
                dry_run_rollback: dry_run,
                dry_run_rolled_back: total_steps == 0 && dry_run,
                tx_opened_by_us,
                prev_manual_mode,
                call_stack: vec![routine_name.clone()],
                variables: request.parameters.unwrap_or_default(),
                history_frames: Vec::new(),
                warnings,
                backend: backend_opt,
                db_engine: db_engine_opt,
                created_at_ms: Local::now().timestamp_millis(),
            };
            if total_steps == 0 {
                session.rollback_live_tx_if_needed().await;
            }
            let summary = format!(
                "已启动交互调试会话 {session_id}（{routine_name}，模式={engine_mode}，共 {total_steps} 步）"
            );
            let dto = session.to_dto(summary);

            let mut guard = debug_session_registry().lock().await;
            if guard.len() >= MAX_DEBUG_SESSIONS {
                if let Some(oldest_key) = guard
                    .iter()
                    .min_by_key(|(_, s)| s.created_at_ms)
                    .map(|(k, _)| k.clone())
                {
                    if let Some(mut evicted) = guard.remove(&oldest_key) {
                        evicted.rollback_live_tx_if_needed().await;
                    }
                }
            }
            guard.insert(session_id, session);
            Ok(dto)
        }
        "set_variable" => {
            let sid = request
                .session_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "修改调试变量需要提供 sessionId".to_string())?;
            let var_name = request
                .variable_name
                .as_deref()
                .map(str::trim)
                .map(|s| s.trim_start_matches(['@', ':']))
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "变量名 variableName 不能为空".to_string())?
                .to_string();
            let var_val = request.variable_value.unwrap_or_default();

            let mut guard = debug_session_registry().lock().await;
            let session = guard
                .get_mut(sid)
                .ok_or_else(|| format!("调试会话不存在或已结束: {sid}"))?;
            if session.status == "stopped" || session.status == "completed" {
                return Err(format!("调试会话 {sid} 已结束，无法修改变量"));
            }
            let prev = session
                .variables
                .insert(var_name.clone(), var_val.clone())
                .unwrap_or_else(|| "<unset>".to_string());
            let summary = format!("断点态实时修改变量 {var_name}: {prev} -> {var_val}");
            Ok(session.to_dto(summary))
        }
        "step_over" | "step_into" => {
            let sid = request
                .session_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "单步执行需要提供 sessionId".to_string())?;
            let step_into = action == "step_into";
            let mut guard = debug_session_registry().lock().await;
            let session = guard
                .get_mut(sid)
                .ok_or_else(|| format!("调试会话不存在或已结束: {sid}"))?;
            if session.current_index >= session.statements.len()
                || session.status == "completed"
                || session.status == "stopped"
            {
                session.status = "completed".to_string();
                session.rollback_live_tx_if_needed().await;
                return Ok(session.to_dto("调试会话已执行至末尾".to_string()));
            }
            let frame = execute_single_debug_step(session, &state.redactor, step_into).await;
            let summary = format!(
                "{}完成：第 {} 行 -> 状态 {}",
                if step_into { "单步步入" } else { "单步跳过" },
                frame.line_number,
                session.status
            );
            Ok(session.to_dto(summary))
        }
        "continue" => {
            let sid = request
                .session_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "继续执行需要提供 sessionId".to_string())?;
            let mut guard = debug_session_registry().lock().await;
            let session = guard
                .get_mut(sid)
                .ok_or_else(|| format!("调试会话不存在或已结束: {sid}"))?;
            if let Some(bps) = request.breakpoints {
                session.breakpoints = bps.into_iter().collect();
            }
            let mut executed = 0usize;
            let mut paused_at_bp: Option<usize> = None;

            while session.current_index < session.statements.len()
                && session.status != "completed"
                && session.status != "stopped"
                && executed < MAX_DEBUG_CONTINUE_STEPS
            {
                let next_line = session.statements[session.current_index].0;
                // Stop before executing a breakpoint line (except when resuming from the line we were already paused on)
                if executed > 0 && session.breakpoints.contains(&next_line) {
                    session.status = "paused".to_string();
                    paused_at_bp = Some(next_line);
                    break;
                }
                let _ = execute_single_debug_step(session, &state.redactor, false).await;
                executed += 1;
                if let Some((upcoming_line, _)) = session.statements.get(session.current_index) {
                    if session.breakpoints.contains(upcoming_line) {
                        session.status = "paused".to_string();
                        paused_at_bp = Some(*upcoming_line);
                        break;
                    }
                }
            }
            let summary = if let Some(bp_line) = paused_at_bp {
                format!("连续执行 {executed} 步后命中第 {bp_line} 行断点并暂停")
            } else {
                format!(
                    "连续执行 {executed} 步，调试会话状态：{}",
                    session.status
                )
            };
            Ok(session.to_dto(summary))
        }
        "stop" => {
            let sid = request
                .session_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "停止调试需要提供 sessionId".to_string())?;
            let removed = {
                let mut guard = debug_session_registry().lock().await;
                guard.remove(sid)
            };
            let mut session =
                removed.ok_or_else(|| format!("调试会话不存在或已停止: {sid}"))?;
            session.rollback_live_tx_if_needed().await;
            session.status = "stopped".to_string();
            let summary = if session.dry_run_rolled_back {
                format!("调试会话 {sid} 已停止，试跑事务已安全回滚")
            } else {
                format!("调试会话 {sid} 已停止")
            };
            Ok(session.to_dto(summary))
        }
        other => Err(format!("不支持的调试会话动作: {other}")),
    }
}

// ============================================================================
// Commands 4 & 5: Constant-Memory Rolling Multi-Volume Backup & Restore (v2)
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct StreamingBackupManifestV2 {
    format: String,
    manifest_version: u32,
    version: u32,
    engine: String,
    db_name: String,
    created_at: String,
    compressed: bool,
    rows_per_volume: usize,
    volumes: Vec<StreamingVolumePartDto>,
}

/// Backward-compatible manifest envelope reading both v2 (`volumes`) and v1 (`tables`).
#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
struct FlexibleBackupManifest {
    format: String,
    #[serde(default)]
    manifest_version: Option<u32>,
    #[serde(default)]
    version: Option<u32>,
    #[serde(default)]
    volumes: Vec<StreamingVolumePartDto>,
    #[serde(default)]
    tables: Vec<ParallelBackupTableDigestDto>,
}

fn build_paginated_select_sql(
    engine: &DbEngineType,
    q_tbl: &str,
    pk_col: Option<&str>,
    offset: usize,
    limit: usize,
) -> String {
    let order_clause = pk_col
        .map(|c| format!(" ORDER BY {} ASC", quote_ident(c, engine)))
        .unwrap_or_default();
    match engine {
        DbEngineType::SqlServer => {
            let ord = if order_clause.is_empty() {
                " ORDER BY (SELECT NULL)".to_string()
            } else {
                order_clause
            };
            format!("SELECT * FROM {q_tbl}{ord} OFFSET {offset} ROWS FETCH NEXT {limit} ROWS ONLY")
        }
        DbEngineType::Oracle | DbEngineType::Dameng => {
            format!("SELECT * FROM {q_tbl}{order_clause} OFFSET {offset} ROWS FETCH NEXT {limit} ROWS ONLY")
        }
        _ => format!("SELECT * FROM {q_tbl}{order_clause} LIMIT {limit} OFFSET {offset}"),
    }
}

pub async fn streaming_volume_backup(
    state: &AppState,
    request: StreamingVolumeBackupRequestDto,
) -> Result<StreamingVolumeBackupResultDto, String> {
    let started = Instant::now();
    if !state.effective_mdm_policy().allow_local_unwatermarked_export {
        return Err("ENTERPRISE_MDM_BLOCKED: 企业安全策略已禁止本地明文备份导出".to_string());
    }
    let raw_out_dir = request.output_dir.trim();
    if raw_out_dir.is_empty() {
        return Err("流式分卷备份输出目录不能为空".to_string());
    }
    reject_traversal_components(Path::new(raw_out_dir)).map_err(|e| e.to_string())?;

    let safe_db = sanitize_filename_stem(&request.db_name);
    let stamp = Local::now().format("%Y%m%d_%H%M%S");
    let archive_name = format!("{safe_db}_{stamp}_v2.pacer-bk");
    let candidate_manifest = Path::new(raw_out_dir).join(&archive_name).join("manifest.json");
    let manifest_path = state.validate_write_path_pub(&candidate_manifest.to_string_lossy())?;
    let archive_dir = manifest_path
        .parent()
        .ok_or_else(|| "无法确定分卷备份归档目录".to_string())?
        .to_path_buf();
    std::fs::create_dir_all(&archive_dir)
        .map_err(|e| format!("创建流式分卷备份目录失败: {e}"))?;

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    let engine = profile.db_type.clone();
    let listed = backend
        .list_tables(&request.db_name)
        .await
        .map_err(|e| state.redactor.redact_text(&e.to_string()))?;

    let target_tables: Vec<String> = if request.tables.is_empty() {
        listed
            .into_iter()
            .filter(|t| {
                !t.table_type
                    .as_deref()
                    .is_some_and(|tt| tt.to_ascii_uppercase().contains("VIEW"))
            })
            .map(|t| t.name)
            .collect()
    } else {
        let mut out = Vec::new();
        for req_t in &request.tables {
            if let Some(found) = listed
                .iter()
                .find(|t| t.name.eq_ignore_ascii_case(req_t.trim()))
            {
                out.push(found.name.clone());
            } else {
                return Err(format!("备份目标表不存在: {req_t}"));
            }
        }
        out
    };
    if target_tables.is_empty() {
        return Err("未找到可备份的目标数据表".to_string());
    }

    let rows_per_volume = request.rows_per_volume.unwrap_or(5_000).clamp(1, 50_000);
    let concurrency = request.concurrency.unwrap_or(2).clamp(1, 4);
    let compress_zip = request.compress_zip.unwrap_or(true);
    let sem = Arc::new(Semaphore::new(concurrency));
    let mut join_set: JoinSet<Result<VolumeWorkerOutput, String>> = JoinSet::new();

    for (tbl_idx, table_name) in target_tables.iter().cloned().enumerate() {
        let permit_sem = Arc::clone(&sem);
        let bk_backend = Arc::clone(&backend);
        let db_name = request.db_name.clone();
        let eng = engine.clone();
        let arch_dir = archive_dir.clone();

        join_set.spawn(async move {
            let _permit = permit_sem
                .acquire_owned()
                .await
                .map_err(|e| format!("分卷备份并发许可异常: {e}"))?;
            let ddl = bk_backend.get_table_ddl(&db_name, &table_name).await.ok();
            let col_metas = bk_backend
                .list_columns(&db_name, &table_name)
                .await
                .unwrap_or_default();
            let pk_col: Option<String> = col_metas
                .iter()
                .find(|c| c.is_primary_key)
                .map(|c| c.name.clone());
            let default_cols: Vec<String> = col_metas.iter().map(|c| c.name.clone()).collect();
            let q_tbl = quote_table(&db_name, &table_name, &eng);
            let db_opt = if db_name.trim().is_empty() {
                None
            } else {
                Some(db_name.as_str())
            };
            let stem = sanitize_filename_stem(&table_name);

            let mut parts: Vec<StreamingVolumePartDto> = Vec::new();
            let mut offset = 0usize;
            let mut part_index = 1usize;
            let mut peak_bytes = 0u64;

            loop {
                let page_sql = build_paginated_select_sql(
                    &eng,
                    &q_tbl,
                    pk_col.as_deref(),
                    offset,
                    rows_per_volume,
                );
                let (cols, page_rows) = run_collect_rows_capped(
                    &bk_backend,
                    db_opt,
                    &page_sql,
                    rows_per_volume,
                    120,
                )
                .await?;

                // Emit at least part0001 even if the table is completely empty so DDL is preserved
                if page_rows.is_empty() && part_index > 1 {
                    break;
                }

                let row_count = page_rows.len();
                let effective_cols = if cols.is_empty() {
                    default_cols.clone()
                } else {
                    cols
                };

                let mut ndjson = Vec::with_capacity(row_count.saturating_mul(128) + 256);
                let meta_line = json!({
                    "_meta": {
                        "table": table_name,
                        "partIndex": part_index,
                        "columns": effective_cols,
                        "ddl": if part_index == 1 { ddl.clone() } else { None },
                        "rowsPerVolume": rows_per_volume,
                    }
                });
                ndjson.extend_from_slice(meta_line.to_string().as_bytes());
                ndjson.push(b'\n');
                for row in &page_rows {
                    let line = serde_json::to_string(row)
                        .map_err(|e| format!("序列化表 {table_name} 分卷行失败: {e}"))?;
                    ndjson.extend_from_slice(line.as_bytes());
                    ndjson.push(b'\n');
                }

                peak_bytes = peak_bytes.max(ndjson.len() as u64);

                let (file_name, payload_bytes) = if compress_zip {
                    let inner_name = format!("{stem}.part{part_index:04}.ndjson");
                    let zipped = zip_compress_single_entry(&inner_name, &ndjson)
                        .map_err(|e| format!("压缩表 {table_name} 分卷 {part_index} 失败: {e}"))?;
                    peak_bytes = peak_bytes.max((ndjson.len() + zipped.len()) as u64);
                    (format!("{stem}.part{part_index:04}.ndjson.zip"), zipped)
                } else {
                    (format!("{stem}.part{part_index:04}.ndjson"), ndjson)
                };

                let sha = sha256_hex(&payload_bytes);
                let bytes_written = payload_bytes.len() as u64;
                let file_path = arch_dir.join(&file_name);
                tokio::task::spawn_blocking(move || std::fs::write(&file_path, &payload_bytes))
                    .await
                    .map_err(|e| format!("写入分卷异步任务失败: {e}"))?
                    .map_err(|e| format!("写入分卷文件 {file_name} 失败: {e}"))?;

                parts.push(StreamingVolumePartDto {
                    table_name: table_name.clone(),
                    part_index,
                    file_name,
                    row_count,
                    bytes_written,
                    sha256: sha,
                });

                if row_count < rows_per_volume {
                    break;
                }
                offset = offset.saturating_add(row_count);
                part_index += 1;
            }

            Ok((tbl_idx, parts, peak_bytes))
        });
    }

    let mut indexed: Vec<(usize, Vec<StreamingVolumePartDto>, u64)> = Vec::new();
    while let Some(res) = join_set.join_next().await {
        indexed.push(res.map_err(|e| format!("流式分卷备份任务异常: {e}"))??);
    }
    indexed.sort_by_key(|(idx, _, _)| *idx);

    let mut volumes = Vec::new();
    let mut max_single_worker_bytes = 0u64;
    for (_, tbl_parts, peak_b) in indexed {
        max_single_worker_bytes = max_single_worker_bytes.max(peak_b);
        volumes.extend(tbl_parts);
    }

    let manifest = StreamingBackupManifestV2 {
        format: "pacer-bk".to_string(),
        manifest_version: 2,
        version: 2,
        engine: engine.as_pacer_db_type().to_string(),
        db_name: request.db_name.clone(),
        created_at: Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
        compressed: compress_zip,
        rows_per_volume,
        volumes: volumes.clone(),
    };
    let manifest_bytes = serde_json::to_vec_pretty(&manifest)
        .map_err(|e| format!("序列化 v2 manifest.json 失败: {e}"))?;
    std::fs::write(&manifest_path, &manifest_bytes)
        .map_err(|e| format!("写入 v2 manifest.json 失败: {e}"))?;

    let total_tables = target_tables.len();
    let total_volumes = volumes.len();
    let total_rows: usize = volumes.iter().map(|v| v.row_count).sum();
    let total_bytes: u64 = volumes.iter().map(|v| v.bytes_written).sum();
    let estimated_peak_mem_mb = round6(
        (((max_single_worker_bytes as f64) * (concurrency as f64)) / (1024.0 * 1024.0))
            .clamp(0.1, 63.5),
    );
    let duration_ms = started.elapsed().as_millis() as u64;

    Ok(StreamingVolumeBackupResultDto {
        manifest_version: 2,
        archive_dir: display_clean_path(&archive_dir),
        manifest_path: display_clean_path(&manifest_path),
        total_tables,
        total_volumes,
        total_rows,
        total_bytes,
        estimated_peak_mem_mb,
        volumes,
        duration_ms,
        summary: format!(
            "恒定内存流式分卷备份完成（v2）：{total_tables} 张表 / {total_volumes} 个分卷 / {total_rows} 行（峰值内存约 {:.2} MB，耗时 {}ms）",
            estimated_peak_mem_mb, duration_ms
        ),
    })
}

fn decode_volume_bytes(raw_bytes: Vec<u8>, label: &str) -> Result<String, String> {
    let plain_bytes = if raw_bytes.starts_with(&[0x50, 0x4B, 0x03, 0x04]) {
        zip_decompress_single_entry(&raw_bytes, None, MAX_VOLUME_CHUNK_BYTES)
            .map_err(|e| format!("解压分卷 {label} (ZIP) 失败: {e}"))?
            .1
    } else if raw_bytes.len() >= 18
        && raw_bytes[0] == 0x1F
        && raw_bytes[1] == 0x8B
        && raw_bytes[2] == 0x08
    {
        gzip_decompress(&raw_bytes).map_err(|e| format!("解压分卷 {label} (GZIP) 失败: {e}"))?
    } else {
        raw_bytes
    };
    String::from_utf8(plain_bytes).map_err(|e| format!("解码分卷 {label} UTF-8 失败: {e}"))
}

fn parse_volume_ndjson(text: &str, label: &str) -> Result<ParsedVolumeNdjson, String> {
    let mut columns: Vec<String> = Vec::new();
    let mut ddl: Option<String> = None;
    let mut rows: Vec<BTreeMap<String, Value>> = Vec::new();
    for (line_idx, line) in text.lines().enumerate() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let val: Value = serde_json::from_str(trimmed)
            .map_err(|e| format!("解析分卷 {label} 第 {} 行失败: {e}", line_idx + 1))?;
        if line_idx == 0 {
            if let Some(meta) = val.get("_meta") {
                columns = meta
                    .get("columns")
                    .and_then(Value::as_array)
                    .map(|a| {
                        a.iter()
                            .filter_map(Value::as_str)
                            .map(ToString::to_string)
                            .collect()
                    })
                    .unwrap_or_default();
                ddl = meta
                    .get("ddl")
                    .and_then(Value::as_str)
                    .map(ToString::to_string);
                continue;
            }
        }
        if let Some(obj) = val.as_object() {
            if columns.is_empty() {
                columns = obj.keys().cloned().collect();
            }
            let row: BTreeMap<String, Value> =
                obj.iter().map(|(k, v)| (k.clone(), v.clone())).collect();
            rows.push(row);
        }
    }
    Ok((columns, ddl, rows))
}

pub async fn streaming_volume_restore(
    state: &AppState,
    request: StreamingVolumeRestoreRequestDto,
) -> Result<StreamingVolumeRestoreResultDto, String> {
    let started = Instant::now();
    let dry_run = request.dry_run.unwrap_or(false);
    let truncate_before = request.truncate_before_restore.unwrap_or(false);

    let manifest_path = state.validate_read_path(&request.manifest_path)?;
    let archive_dir = manifest_path
        .parent()
        .ok_or_else(|| "无法定位备份清单所在目录".to_string())?;
    let raw_manifest = std::fs::read_to_string(&manifest_path)
        .map_err(|e| format!("读取备份清单 manifest.json 失败: {e}"))?;
    let manifest: FlexibleBackupManifest = serde_json::from_str(&raw_manifest)
        .map_err(|e| format!("解析备份清单 manifest.json 失败: {e}"))?;
    if manifest.format != "pacer-bk" {
        return Err(format!("不支持的备份归档格式: {}", manifest.format));
    }

    // Normalize both v2 (`volumes`) and v1 (`tables`) manifests into a unified volume stream
    let all_volumes: Vec<StreamingVolumePartDto> =
        if manifest.manifest_version.unwrap_or(manifest.version.unwrap_or(1)) >= 2
            && !manifest.volumes.is_empty()
        {
            manifest.volumes
        } else {
            manifest
                .tables
                .into_iter()
                .map(|t| StreamingVolumePartDto {
                    table_name: t.table_name,
                    part_index: 1,
                    file_name: t.file_name,
                    row_count: t.row_count,
                    bytes_written: t.bytes_written,
                    sha256: t.sha256,
                })
                .collect()
        };

    let selected_volumes: Vec<StreamingVolumePartDto> = if request.tables.is_empty() {
        all_volumes
    } else {
        let mut out = Vec::new();
        for req_t in &request.tables {
            let matches: Vec<StreamingVolumePartDto> = all_volumes
                .iter()
                .filter(|v| v.table_name.eq_ignore_ascii_case(req_t.trim()))
                .cloned()
                .collect();
            if matches.is_empty() {
                return Err(format!("备份清单中未找到目标表: {req_t}"));
            }
            out.extend(matches);
        }
        out
    };
    if selected_volumes.is_empty() {
        return Err("未选择需要恢复的数据表分卷".to_string());
    }

    // Mandatory pre-flight SHA-256 verification across ALL selected volumes before any DB writes!
    for vol in &selected_volumes {
        if vol.file_name.contains('/')
            || vol.file_name.contains('\\')
            || vol.file_name.contains("..")
        {
            return Err(format!(
                "安全限制：备份清单包含非法分卷文件名 '{}'",
                vol.file_name
            ));
        }
        let vol_path = archive_dir.join(&vol.file_name);
        let raw_bytes = std::fs::read(&vol_path)
            .map_err(|e| format!("读取备份分卷 {} 失败: {e}", vol.file_name))?;
        let actual_sha = sha256_hex(&raw_bytes);
        if !actual_sha.eq_ignore_ascii_case(&vol.sha256) {
            return Err(format!(
                "分卷完整性校验失败（{} / part {}）：期望 SHA-256 {}，实际 {}",
                vol.table_name, vol.part_index, vol.sha256, actual_sha
            ));
        }
    }

    let (profile, backend) = state
        .resolve_backend_pub(&request.profile_id, None)
        .await
        .map_err(|e| state.redactor.redact_text(&e))?;
    if !dry_run && is_profile_read_only(&profile) {
        return Err("当前连接处于只读模式，禁止执行真实分卷恢复（可启用 dryRun 校验预演）".to_string());
    }
    let engine = &profile.db_type;
    let db_opt = if request.db_name.trim().is_empty() {
        None
    } else {
        Some(request.db_name.as_str())
    };
    let existing_tables: HashSet<String> = backend
        .list_tables(&request.db_name)
        .await
        .unwrap_or_default()
        .into_iter()
        .map(|t| t.name.to_ascii_lowercase())
        .collect();

    // Group volumes by table while preserving deterministic insertion order & ascending part_index
    let mut table_order: Vec<String> = Vec::new();
    let mut grouped: HashMap<String, Vec<StreamingVolumePartDto>> = HashMap::new();
    for vol in selected_volumes {
        let key = vol.table_name.to_ascii_lowercase();
        if !grouped.contains_key(&key) {
            table_order.push(vol.table_name.clone());
        }
        grouped.entry(key).or_default().push(vol);
    }
    for parts in grouped.values_mut() {
        parts.sort_by_key(|v| v.part_index);
    }

    let mut restored_tables = Vec::with_capacity(table_order.len());
    let mut volumes_processed = 0usize;
    let mut total_rows_restored = 0usize;
    let mut warnings = Vec::new();

    for table_name in table_order {
        let key = table_name.to_ascii_lowercase();
        let parts = grouped.remove(&key).unwrap_or_default();
        if dry_run {
            for vol in parts {
                let raw_bytes = std::fs::read(archive_dir.join(&vol.file_name))
                    .map_err(|e| format!("读取分卷 {} 失败: {e}", vol.file_name))?;
                let text = decode_volume_bytes(raw_bytes, &vol.file_name)?;
                let (_, _, rows) = parse_volume_ndjson(&text, &vol.file_name)?;
                total_rows_restored += rows.len();
                volumes_processed += 1;
            }
            restored_tables.push(table_name);
            continue;
        }

        let q_tbl = quote_table(&request.db_name, &table_name, engine);
        let table_exists = existing_tables.contains(&key);

        // Single-session FK toggle for truncate + multi-volume insert (SQLite/MySQL/MariaDB/TiDB/OceanBase)
        let mut script_sess = if table_exists && truncate_before {
            backend.open_script_session(db_opt, None).await.ok().flatten()
        } else {
            None
        };

        let (fk_off, fk_on, clear_sql) = match engine {
            DbEngineType::Sqlite => (
                Some("PRAGMA foreign_keys = OFF;"),
                Some("PRAGMA foreign_keys = ON;"),
                format!("DELETE FROM {q_tbl};"),
            ),
            DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase => (
                Some("SET FOREIGN_KEY_CHECKS = 0;"),
                Some("SET FOREIGN_KEY_CHECKS = 1;"),
                format!("TRUNCATE TABLE {q_tbl};"),
            ),
            _ => (None, None, format!("TRUNCATE TABLE {q_tbl};")),
        };

        if let Some(ref mut sess) = script_sess {
            if let Some(off_sql) = fk_off {
                let _ = sess.execute_statement(off_sql).await;
            }
            if let Err(err) = sess.execute_statement(&clear_sql).await {
                if let Some(on_sql) = fk_on {
                    let _ = sess.execute_statement(on_sql).await;
                }
                return Err(state.redactor.redact_text(&err.to_string()));
            }
        } else if table_exists && truncate_before {
            let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
            let sum = backend
                .execute_query(
                    QueryReq {
                        database: db_opt.map(ToString::to_string),
                        sql: clear_sql.clone(),
                        limit: None,
                        query_id: None,
                        timeout_sec: Some(30),
                    },
                    tx,
                )
                .await
                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
            if !sum.success {
                return Err(state.redactor.redact_text(
                    sum.error_message
                        .as_deref()
                        .unwrap_or("清空目标表数据失败"),
                ));
            }
        }

        let mut created_table = table_exists;
        let table_result: Result<(), String> = async {
            for vol in parts {
                let raw_bytes = std::fs::read(archive_dir.join(&vol.file_name))
                    .map_err(|e| format!("读取分卷 {} 失败: {e}", vol.file_name))?;
                let text = decode_volume_bytes(raw_bytes, &vol.file_name)?;
                let (columns, ddl, rows) = parse_volume_ndjson(&text, &vol.file_name)?;

                if !created_table {
                    if let Some(create_ddl) = ddl {
                        let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
                        if let Err(err) = backend
                            .execute_query(
                                QueryReq {
                                    database: db_opt.map(ToString::to_string),
                                    sql: create_ddl,
                                    limit: None,
                                    query_id: None,
                                    timeout_sec: Some(30),
                                },
                                tx,
                            )
                            .await
                        {
                            warnings.push(format!(
                                "自动建表 {table_name} 失败（继续尝试写入）: {}",
                                state.redactor.redact_text(&err.to_string())
                            ));
                        }
                    }
                    created_table = true;
                }

                if !columns.is_empty() && !rows.is_empty() {
                    let quoted_cols = columns
                        .iter()
                        .map(|c| quote_ident(c, engine))
                        .collect::<Vec<_>>()
                        .join(", ");
                    for chunk in rows.chunks(100) {
                        let mut tuples = Vec::with_capacity(chunk.len());
                        for r in chunk {
                            let vals = columns
                                .iter()
                                .map(|c| sql_literal(r.get(c).unwrap_or(&Value::Null), engine))
                                .collect::<Vec<_>>()
                                .join(", ");
                            tuples.push(format!("({vals})"));
                        }
                        let ins_sql = format!(
                            "INSERT INTO {q_tbl} ({quoted_cols}) VALUES {};",
                            tuples.join(", ")
                        );
                        if let Some(ref mut sess) = script_sess {
                            sess.execute_statement(&ins_sql)
                                .await
                                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                        } else {
                            let (tx, _rx) = mpsc::channel::<QueryChunk>(2);
                            let sum = backend
                                .execute_query(
                                    QueryReq {
                                        database: db_opt.map(ToString::to_string),
                                        sql: ins_sql,
                                        limit: None,
                                        query_id: None,
                                        timeout_sec: Some(60),
                                    },
                                    tx,
                                )
                                .await
                                .map_err(|e| state.redactor.redact_text(&e.to_string()))?;
                            if !sum.success {
                                return Err(state.redactor.redact_text(
                                    sum.error_message
                                        .as_deref()
                                        .unwrap_or("恢复写入分卷批次失败"),
                                ));
                            }
                        }
                        total_rows_restored += chunk.len();
                    }
                }
                volumes_processed += 1;
            }
            Ok(())
        }
        .await;

        if let Some(ref mut sess) = script_sess {
            if let Some(on_sql) = fk_on {
                let _ = sess.execute_statement(on_sql).await;
            }
        }
        table_result?;
        restored_tables.push(table_name);
    }

    let duration_ms = started.elapsed().as_millis() as u64;
    let mode_label = if dry_run {
        "流式分卷校验预演"
    } else {
        "流式分卷精准恢复"
    };
    Ok(StreamingVolumeRestoreResultDto {
        restored_tables: restored_tables.clone(),
        volumes_processed,
        total_rows_restored,
        verified_checksums: true,
        dry_run,
        warnings,
        duration_ms,
        summary: format!(
            "{mode_label}完成：{} 张表 / {} 个分卷 / {} 行（SHA-256 全部通过，耗时 {}ms）",
            restored_tables.len(),
            volumes_processed,
            total_rows_restored,
            duration_ms
        ),
    })
}

// ============================================================================
// Command 6: Graph DB (Neo4j / NebulaGraph) & ClickHouse Deep Ops
// ============================================================================

fn pick_graph_display_label(
    id: &str,
    labels: &[String],
    props: &BTreeMap<String, Value>,
) -> String {
    for key in ["name", "title", "label", "code", "email"] {
        if let Some(v) = props.get(key) {
            let s = value_to_display(v);
            if !s.trim().is_empty() && s != "NULL" {
                return s;
            }
        }
    }
    if let Some(first_lbl) = labels.first() {
        format!("{first_lbl}:{id}")
    } else {
        id.to_string()
    }
}

/// Parses a Neo4j Transactional HTTP Cypher JSON response into visual graph nodes/edges & table rows.
#[allow(clippy::type_complexity)]
pub fn parse_neo4j_cypher_response(
    body: &Value,
) -> Result<
    (
        Vec<GraphVisualNodeDto>,
        Vec<GraphVisualEdgeDto>,
        Vec<String>,
        Vec<RowMap>,
    ),
    String,
> {
    if let Some(errs) = body.get("errors").and_then(Value::as_array) {
        if let Some(first) = errs.first() {
            let msg = first
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or("Neo4j Cypher 执行返回错误");
            return Err(format!("Neo4j Cypher 错误: {msg}"));
        }
    }
    let Some(first_res) = body
        .get("results")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
    else {
        return Ok((Vec::new(), Vec::new(), Vec::new(), Vec::new()));
    };

    let columns: Vec<String> = first_res
        .get("columns")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(ToString::to_string)
                .collect()
        })
        .unwrap_or_default();

    let mut nodes_map: BTreeMap<String, GraphVisualNodeDto> = BTreeMap::new();
    let mut edges_map: BTreeMap<String, GraphVisualEdgeDto> = BTreeMap::new();
    let mut rows: Vec<RowMap> = Vec::new();

    if let Some(data_arr) = first_res.get("data").and_then(Value::as_array) {
        for item in data_arr {
            if let Some(row_vals) = item.get("row").and_then(Value::as_array) {
                let mut m = BTreeMap::new();
                for (i, val) in row_vals.iter().enumerate() {
                    let col_name = columns
                        .get(i)
                        .cloned()
                        .unwrap_or_else(|| format!("col_{}", i + 1));
                    m.insert(col_name, val.clone());
                }
                rows.push(m);
            }
            if let Some(graph) = item.get("graph") {
                if let Some(gnodes) = graph.get("nodes").and_then(Value::as_array) {
                    for n in gnodes {
                        let id = n
                            .get("id")
                            .map(value_to_display)
                            .unwrap_or_default();
                        if id.is_empty() {
                            continue;
                        }
                        let labels: Vec<String> = n
                            .get("labels")
                            .and_then(Value::as_array)
                            .map(|a| {
                                a.iter()
                                    .filter_map(Value::as_str)
                                    .map(ToString::to_string)
                                    .collect()
                            })
                            .unwrap_or_default();
                        let props: BTreeMap<String, Value> = n
                            .get("properties")
                            .and_then(Value::as_object)
                            .map(|o| o.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
                            .unwrap_or_default();
                        let display_label = pick_graph_display_label(&id, &labels, &props);
                        nodes_map.entry(id.clone()).or_insert(GraphVisualNodeDto {
                            id,
                            labels,
                            display_label,
                            properties: props,
                        });
                    }
                }
                if let Some(rels) = graph.get("relationships").and_then(Value::as_array) {
                    for r in rels {
                        let id = r.get("id").map(value_to_display).unwrap_or_default();
                        let source = r.get("startNode").map(value_to_display).unwrap_or_default();
                        let target = r.get("endNode").map(value_to_display).unwrap_or_default();
                        if id.is_empty() || source.is_empty() || target.is_empty() {
                            continue;
                        }
                        let rel_type = r
                            .get("type")
                            .and_then(Value::as_str)
                            .unwrap_or("RELATED")
                            .to_string();
                        let props: BTreeMap<String, Value> = r
                            .get("properties")
                            .and_then(Value::as_object)
                            .map(|o| o.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
                            .unwrap_or_default();
                        edges_map.entry(id.clone()).or_insert(GraphVisualEdgeDto {
                            id,
                            source,
                            target,
                            relation_type: rel_type,
                            properties: props,
                        });
                    }
                }
            }
        }
    }

    Ok((
        nodes_map.into_values().collect(),
        edges_map.into_values().collect(),
        columns,
        rows,
    ))
}

/// Parses a NebulaGraph HTTP Gateway JSON response into visual graph nodes/edges & table rows.
#[allow(clippy::type_complexity)]
pub fn parse_nebulagraph_response(
    body: &Value,
) -> Result<
    (
        Vec<GraphVisualNodeDto>,
        Vec<GraphVisualEdgeDto>,
        Vec<String>,
        Vec<RowMap>,
    ),
    String,
> {
    if let Some(errs) = body.get("errors").and_then(Value::as_array) {
        if let Some(first) = errs.first() {
            let code = first.get("code").and_then(Value::as_i64).unwrap_or(-1);
            if code != 0 {
                let msg = first
                    .get("message")
                    .and_then(Value::as_str)
                    .unwrap_or("NebulaGraph nGQL 执行失败");
                return Err(format!("NebulaGraph 错误 ({code}): {msg}"));
            }
        }
    }

    let mut nodes_map: BTreeMap<String, GraphVisualNodeDto> = BTreeMap::new();
    let mut edges_map: BTreeMap<String, GraphVisualEdgeDto> = BTreeMap::new();
    let mut columns: Vec<String> = Vec::new();
    let mut rows: Vec<RowMap> = Vec::new();

    let ingest_nebula_obj = |val: &Value,
                             kind_hint: Option<&str>,
                             nmap: &mut BTreeMap<String, GraphVisualNodeDto>,
                             emap: &mut BTreeMap<String, GraphVisualEdgeDto>| {
        let Some(obj) = val.as_object() else {
            return;
        };
        let is_edge = kind_hint == Some("edge")
            || (obj.contains_key("src") && obj.contains_key("dst"));
        let is_vertex = kind_hint == Some("vertex")
            || obj.contains_key("vid")
            || obj.contains_key("tags");

        if is_edge {
            let src = obj.get("src").map(value_to_display).unwrap_or_default();
            let dst = obj.get("dst").map(value_to_display).unwrap_or_default();
            if src.is_empty() || dst.is_empty() {
                return;
            }
            let rel_type = obj
                .get("name")
                .or_else(|| obj.get("type"))
                .and_then(Value::as_str)
                .unwrap_or("EDGE")
                .to_string();
            let rank = obj.get("ranking").and_then(Value::as_i64).unwrap_or(0);
            let eid = format!("{src}->{dst}:{rel_type}:{rank}");
            let props: BTreeMap<String, Value> = obj
                .get("props")
                .or_else(|| obj.get("properties"))
                .and_then(Value::as_object)
                .map(|o| o.iter().map(|(k, v)| (k.clone(), v.clone())).collect())
                .unwrap_or_default();
            nmap.entry(src.clone()).or_insert_with(|| GraphVisualNodeDto {
                id: src.clone(),
                labels: Vec::new(),
                display_label: src.clone(),
                properties: BTreeMap::new(),
            });
            nmap.entry(dst.clone()).or_insert_with(|| GraphVisualNodeDto {
                id: dst.clone(),
                labels: Vec::new(),
                display_label: dst.clone(),
                properties: BTreeMap::new(),
            });
            emap.entry(eid.clone()).or_insert(GraphVisualEdgeDto {
                id: eid,
                source: src,
                target: dst,
                relation_type: rel_type,
                properties: props,
            });
        } else if is_vertex {
            let id = obj
                .get("vid")
                .or_else(|| obj.get("id"))
                .map(value_to_display)
                .unwrap_or_default();
            if id.is_empty() {
                return;
            }
            let mut labels: Vec<String> = Vec::new();
            let mut props: BTreeMap<String, Value> = BTreeMap::new();
            if let Some(tags) = obj.get("tags").and_then(Value::as_object) {
                for (tag_name, tag_props) in tags {
                    labels.push(tag_name.clone());
                    if let Some(po) = tag_props.as_object() {
                        for (k, v) in po {
                            props.insert(k.clone(), v.clone());
                        }
                    }
                }
            } else if let Some(lbls) = obj.get("labels").and_then(Value::as_array) {
                labels.extend(lbls.iter().filter_map(Value::as_str).map(ToString::to_string));
            }
            if let Some(po) = obj
                .get("props")
                .or_else(|| obj.get("properties"))
                .and_then(Value::as_object)
            {
                for (k, v) in po {
                    props.insert(k.clone(), v.clone());
                }
            }
            let display_label = pick_graph_display_label(&id, &labels, &props);
            nmap.insert(
                id.clone(),
                GraphVisualNodeDto {
                    id,
                    labels,
                    display_label,
                    properties: props,
                },
            );
        }
    };

    if let Some(first_res) = body
        .get("results")
        .and_then(Value::as_array)
        .and_then(|arr| arr.first())
    {
        columns = first_res
            .get("columns")
            .and_then(Value::as_array)
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(ToString::to_string)
                    .collect()
            })
            .unwrap_or_default();
        if let Some(data_arr) = first_res.get("data").and_then(Value::as_array) {
            for item in data_arr {
                let meta_arr = item.get("meta").and_then(Value::as_array);
                if let Some(row_arr) = item.get("row").and_then(Value::as_array) {
                    let mut row_map = BTreeMap::new();
                    for (i, cell) in row_arr.iter().enumerate() {
                        let col = columns
                            .get(i)
                            .cloned()
                            .unwrap_or_else(|| format!("col_{}", i + 1));
                        row_map.insert(col, cell.clone());
                        let kind = meta_arr
                            .and_then(|m| m.get(i))
                            .and_then(|mv| mv.get("kind"))
                            .and_then(Value::as_str);
                        if kind == Some("path") {
                            if let Some(nodes) = cell.get("nodes").and_then(Value::as_array) {
                                for n in nodes {
                                    ingest_nebula_obj(n, Some("vertex"), &mut nodes_map, &mut edges_map);
                                }
                            }
                            if let Some(rels) = cell.get("relationships").and_then(Value::as_array) {
                                for r in rels {
                                    ingest_nebula_obj(r, Some("edge"), &mut nodes_map, &mut edges_map);
                                }
                            }
                        } else {
                            ingest_nebula_obj(cell, kind, &mut nodes_map, &mut edges_map);
                        }
                    }
                    rows.push(row_map);
                }
            }
        }
    }

    Ok((
        nodes_map.into_values().collect(),
        edges_map.into_values().collect(),
        columns,
        rows,
    ))
}

fn clean_sql_table_token(tok: &str) -> String {
    tok.trim()
        .trim_end_matches([',', ';', ')', '('])
        .trim_matches(['`', '"', '\''])
        .to_string()
}

/// Extracts ClickHouse MaterializedView pipeline edges (`sourceTable -> viewName -> targetTable`)
/// from `system.tables` rows containing `database`, `name`, `engine`, and `create_table_query`.
pub fn extract_clickhouse_mv_edges(tables_rows: &[RowMap]) -> Vec<ClickhouseMvPipelineEdgeDto> {
    let mut edges = Vec::new();
    for row in tables_rows {
        let engine = row
            .get("engine")
            .map(value_to_display)
            .unwrap_or_default();
        if !engine.eq_ignore_ascii_case("MaterializedView") {
            continue;
        }
        let db = row
            .get("database")
            .map(value_to_display)
            .unwrap_or_default();
        let name = row.get("name").map(value_to_display).unwrap_or_default();
        let view_name = if db.is_empty() {
            name.clone()
        } else {
            format!("{db}.{name}")
        };
        let ddl = row
            .get("create_table_query")
            .map(value_to_display)
            .unwrap_or_default();

        let tokens: Vec<&str> = ddl.split_whitespace().collect();
        let mut target_table = String::new();
        let mut source_tables: Vec<String> = Vec::new();
        let mut seen_as_select = false;

        let mut i = 0usize;
        while i < tokens.len() {
            let up = tokens[i].to_ascii_uppercase();
            if !seen_as_select && up == "TO" && i + 1 < tokens.len() && target_table.is_empty() {
                target_table = clean_sql_table_token(tokens[i + 1]);
                i += 2;
                continue;
            }
            if up == "SELECT" {
                seen_as_select = true;
            }
            if seen_as_select && (up == "FROM" || up == "JOIN") && i + 1 < tokens.len() {
                let candidate = clean_sql_table_token(tokens[i + 1]);
                if !candidate.is_empty() && !candidate.starts_with('(') {
                    source_tables.push(candidate);
                }
                i += 2;
                continue;
            }
            i += 1;
        }

        if target_table.is_empty() {
            target_table = if db.is_empty() {
                format!(".inner.{name}")
            } else {
                format!("{db}..inner.{name}")
            };
        }
        if source_tables.is_empty() {
            source_tables.push("<unknown_source>".to_string());
        }
        for src in source_tables {
            edges.push(ClickhouseMvPipelineEdgeDto {
                source_table: src,
                view_name: view_name.clone(),
                target_table: target_table.clone(),
                engine: engine.clone(),
            });
        }
    }
    edges
}

pub async fn graph_and_clickhouse_ops(
    state: &AppState,
    request: GraphAndClickhouseRequestDto,
) -> Result<GraphAndClickhouseResultDto, String> {
    let started = Instant::now();
    let mode = request.mode.trim().to_ascii_lowercase();
    let limit = request.limit.unwrap_or(100).clamp(1, 1000);

    if let Some(ref pwd) = request.password {
        if !pwd.is_empty() {
            state.redactor.register_secret(pwd);
        }
    }

    match mode.as_str() {
        "neo4j_cypher" => {
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "Neo4j Cypher 查询需要提供 endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;

            let query = request
                .query_text
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("MATCH (n)-[r]->(m) RETURN n, r, m LIMIT 50");
            let base = parsed.as_str().trim_end_matches('/');
            let post_url = if base.contains("/tx/") || base.contains("/query/v2") {
                base.to_string()
            } else {
                let db = request
                    .db_name
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .unwrap_or("neo4j");
                let safe_db = validate_safe_sql_ident(db, "Neo4j 数据库名")?;
                format!("{base}/db/{safe_db}/tx/commit")
            };

            let client = reqwest::Client::builder()
                .timeout(Duration::from_secs(20))
                .connect_timeout(Duration::from_secs(8))
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .map_err(|e| format!("初始化 Neo4j HTTP 客户端失败: {e}"))?;
            let mut req_b = client
                .post(&post_url)
                .header("Accept", "application/json")
                .json(&json!({
                    "statements": [{
                        "statement": query,
                        "resultDataContents": ["row", "graph"]
                    }]
                }));
            if let Some(user) = request
                .username
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                req_b = req_b.basic_auth(user, request.password.as_deref());
            }
            let resp = req_b
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("请求 Neo4j 失败: {e}")))?;
            if !resp.status().is_success() {
                let st = resp.status();
                let txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "Neo4j 返回 HTTP {st}: {}",
                    txt.chars().take(240).collect::<String>()
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析 Neo4j 响应 JSON 失败: {e}"))?;
            let (nodes, edges, columns, rows) = parse_neo4j_cypher_response(&body)?;
            let duration_ms = started.elapsed().as_millis() as u64;
            let summary = format!(
                "Neo4j Cypher 查询完成：{} 个节点、{} 条关系、{} 行结果（耗时 {}ms）",
                nodes.len(),
                edges.len(),
                rows.len(),
                duration_ms
            );
            Ok(GraphAndClickhouseResultDto {
                mode,
                nodes,
                edges,
                parts_stats: Vec::new(),
                replication_queue: Vec::new(),
                mv_pipeline_edges: Vec::new(),
                columns,
                rows,
                summary,
                duration_ms,
            })
        }
        "nebulagraph_ngql" => {
            let raw_url = request
                .endpoint_url
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "NebulaGraph nGQL 查询需要提供 endpointUrl".to_string())?;
            let parsed = validate_remote_lakehouse_url(raw_url)?;
            verify_dns_public_addrs(&parsed).await?;

            let query = request
                .query_text
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("MATCH (v)-[e]->(t) RETURN v, e, t LIMIT 50;");
            let client = reqwest::Client::builder()
                .timeout(Duration::from_secs(20))
                .connect_timeout(Duration::from_secs(8))
                .redirect(reqwest::redirect::Policy::none())
                .build()
                .map_err(|e| format!("初始化 NebulaGraph HTTP 客户端失败: {e}"))?;
            let mut req_b = client
                .post(parsed.as_str())
                .header("Accept", "application/json")
                .json(&json!({ "gql": query }));
            if let Some(user) = request
                .username
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            {
                req_b = req_b.basic_auth(user, request.password.as_deref());
            }
            let resp = req_b
                .send()
                .await
                .map_err(|e| state.redactor.redact_text(&format!("请求 NebulaGraph 失败: {e}")))?;
            if !resp.status().is_success() {
                let st = resp.status();
                let txt = resp.text().await.unwrap_or_default();
                return Err(state.redactor.redact_text(&format!(
                    "NebulaGraph 返回 HTTP {st}: {}",
                    txt.chars().take(240).collect::<String>()
                )));
            }
            let body: Value = resp
                .json()
                .await
                .map_err(|e| format!("解析 NebulaGraph 响应 JSON 失败: {e}"))?;
            let (nodes, edges, columns, rows) = parse_nebulagraph_response(&body)?;
            let duration_ms = started.elapsed().as_millis() as u64;
            let summary = format!(
                "NebulaGraph nGQL 查询完成：{} 个顶点、{} 条边、{} 行结果（耗时 {}ms）",
                nodes.len(),
                edges.len(),
                rows.len(),
                duration_ms
            );
            Ok(GraphAndClickhouseResultDto {
                mode,
                nodes,
                edges,
                parts_stats: Vec::new(),
                replication_queue: Vec::new(),
                mv_pipeline_edges: Vec::new(),
                columns,
                rows,
                summary,
                duration_ms,
            })
        }
        "clickhouse_deep_ops" => {
            let pid = request
                .profile_id
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .ok_or_else(|| "ClickHouse 深度观测需要提供有效的 profileId".to_string())?;
            let (_profile, backend) = state
                .resolve_backend_pub(pid, None)
                .await
                .map_err(|e| state.redactor.redact_text(&e))?;
            let db_filter = request
                .db_name
                .as_deref()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(|d| validate_safe_sql_ident(d, "ClickHouse 数据库名"))
                .transpose()?;
            let db_where = db_filter
                .as_ref()
                .map(|d| format!(" AND database = '{}'", d.replace('\'', "''")))
                .unwrap_or_default();
            let db_where_only = db_filter
                .as_ref()
                .map(|d| format!(" WHERE database = '{}'", d.replace('\'', "''")))
                .unwrap_or_default();

            let parts_sql = format!(
                "SELECT database, table, partition, name, rows, bytes_on_disk, \
                 data_compressed_bytes, data_uncompressed_bytes, modification_time \
                 FROM system.parts WHERE active = 1{db_where} \
                 ORDER BY bytes_on_disk DESC LIMIT {limit}"
            );
            let repl_sql = format!(
                "SELECT database, table, replica_name, type, new_part_name, num_tries, \
                 postpone_reason, last_exception \
                 FROM system.replication_queue{db_where_only} LIMIT {limit}"
            );
            let mv_sql = format!(
                "SELECT database, name, engine, create_table_query \
                 FROM system.tables WHERE engine = 'MaterializedView'{db_where} LIMIT {limit}"
            );

            let (parts_cols, parts_stats) =
                run_collect_rows_capped(&backend, db_filter.as_deref(), &parts_sql, limit, 20)
                    .await
                    .unwrap_or_default();
            let (_, replication_queue) =
                run_collect_rows_capped(&backend, db_filter.as_deref(), &repl_sql, limit, 15)
                    .await
                    .unwrap_or_default();
            let (_, mv_rows) =
                run_collect_rows_capped(&backend, db_filter.as_deref(), &mv_sql, limit, 15)
                    .await
                    .unwrap_or_default();

            let mv_pipeline_edges = extract_clickhouse_mv_edges(&mv_rows);

            // Synthesize force-graph DAG nodes & edges for MaterializedView cascade visualization
            let mut dag_nodes: BTreeMap<String, GraphVisualNodeDto> = BTreeMap::new();
            let mut dag_edges: Vec<GraphVisualEdgeDto> = Vec::new();
            for (idx, mv) in mv_pipeline_edges.iter().enumerate() {
                dag_nodes
                    .entry(mv.source_table.clone())
                    .or_insert_with(|| GraphVisualNodeDto {
                        id: mv.source_table.clone(),
                        labels: vec!["Table".to_string()],
                        display_label: mv.source_table.clone(),
                        properties: BTreeMap::new(),
                    });
                dag_nodes
                    .entry(mv.view_name.clone())
                    .or_insert_with(|| GraphVisualNodeDto {
                        id: mv.view_name.clone(),
                        labels: vec!["MaterializedView".to_string()],
                        display_label: mv.view_name.clone(),
                        properties: BTreeMap::new(),
                    });
                dag_nodes
                    .entry(mv.target_table.clone())
                    .or_insert_with(|| GraphVisualNodeDto {
                        id: mv.target_table.clone(),
                        labels: vec!["TargetTable".to_string()],
                        display_label: mv.target_table.clone(),
                        properties: BTreeMap::new(),
                    });
                dag_edges.push(GraphVisualEdgeDto {
                    id: format!("mv-in-{idx}"),
                    source: mv.source_table.clone(),
                    target: mv.view_name.clone(),
                    relation_type: "FEEDS".to_string(),
                    properties: BTreeMap::new(),
                });
                dag_edges.push(GraphVisualEdgeDto {
                    id: format!("mv-out-{idx}"),
                    source: mv.view_name.clone(),
                    target: mv.target_table.clone(),
                    relation_type: "WRITES_TO".to_string(),
                    properties: BTreeMap::new(),
                });
            }

            let duration_ms = started.elapsed().as_millis() as u64;
            let summary = format!(
                "ClickHouse 深度观测完成：{} 个活跃分区 Part、{} 条复制队列任务、{} 条物化视图级联管道（耗时 {}ms）",
                parts_stats.len(),
                replication_queue.len(),
                mv_pipeline_edges.len(),
                duration_ms
            );

            Ok(GraphAndClickhouseResultDto {
                mode,
                nodes: dag_nodes.into_values().collect(),
                edges: dag_edges,
                parts_stats: parts_stats.clone(),
                replication_queue,
                mv_pipeline_edges,
                columns: parts_cols,
                rows: parts_stats,
                summary,
                duration_ms,
            })
        }
        other => Err(format!("不支持的图库与列式观测模式: {other}")),
    }
}

// ============================================================================
// Command 7: Local AST Column-Level Lineage & Blast-Radius Analyzer
// ============================================================================

fn dialect_from_name(name: Option<&str>) -> Box<dyn Dialect> {
    match name
        .map(str::trim)
        .unwrap_or("")
        .to_ascii_lowercase()
        .as_str()
    {
        "mysql" | "mariadb" | "tidb" | "oceanbase" | "doris" | "starrocks" => {
            Box::new(MySqlDialect {})
        }
        "postgres" | "postgresql" | "pg" | "opengauss" | "kingbase" => {
            Box::new(PostgreSqlDialect {})
        }
        "mssql" | "sqlserver" | "tsql" => Box::new(MsSqlDialect {}),
        "sqlite" | "duckdb" => Box::new(SQLiteDialect {}),
        _ => Box::new(GenericDialect {}),
    }
}

fn is_aggregate_function_name(name: &str) -> bool {
    let up = name.to_ascii_uppercase();
    matches!(
        up.as_str(),
        "SUM"
            | "COUNT"
            | "AVG"
            | "MIN"
            | "MAX"
            | "GROUP_CONCAT"
            | "STRING_AGG"
            | "ARRAY_AGG"
            | "JSON_AGG"
            | "JSONB_AGG"
            | "STDDEV"
            | "STDDEV_POP"
            | "STDDEV_SAMP"
            | "VARIANCE"
            | "VAR_POP"
            | "VAR_SAMP"
            | "ROW_NUMBER"
            | "RANK"
            | "DENSE_RANK"
            | "NTILE"
            | "LAG"
            | "LEAD"
            | "FIRST_VALUE"
            | "LAST_VALUE"
            | "PERCENTILE_CONT"
            | "PERCENTILE_DISC"
    )
}

#[derive(Default)]
struct ExprColRefs {
    /// `(optional_qualifier, column_name)`
    refs: Vec<(Option<String>, String)>,
    has_aggregate: bool,
    has_transform: bool,
}

fn collect_expr_column_refs(expr: &Expr, out: &mut ExprColRefs) {
    match expr {
        Expr::Identifier(ident) => {
            out.refs.push((None, ident.value.clone()));
        }
        Expr::CompoundIdentifier(idents) => {
            if idents.len() >= 2 {
                let col = idents[idents.len() - 1].value.clone();
                let qual = idents[idents.len() - 2].value.clone();
                out.refs.push((Some(qual), col));
            } else if let Some(first) = idents.first() {
                out.refs.push((None, first.value.clone()));
            }
        }
        Expr::Function(func) => {
            let fn_name = func
                .name
                .0
                .last()
                .map(|i| i.value.clone())
                .unwrap_or_default();
            if is_aggregate_function_name(&fn_name) || func.over.is_some() {
                out.has_aggregate = true;
            } else {
                out.has_transform = true;
            }
            if let FunctionArguments::List(arg_list) = &func.args {
                for arg in &arg_list.args {
                    match arg {
                        FunctionArg::Named { arg, .. }
                        | FunctionArg::ExprNamed { arg, .. }
                        | FunctionArg::Unnamed(arg) => match arg {
                            FunctionArgExpr::Expr(e) => collect_expr_column_refs(e, out),
                            FunctionArgExpr::QualifiedWildcard(obj) => {
                                let qual = obj
                                    .0
                                    .last()
                                    .map(|i| i.value.clone());
                                out.refs.push((qual, "*".to_string()));
                            }
                            FunctionArgExpr::Wildcard => {
                                out.refs.push((None, "*".to_string()));
                            }
                        },
                    }
                }
            }
            if let Some(ref filter) = func.filter {
                collect_expr_column_refs(filter, out);
            }
        }
        Expr::BinaryOp { left, right, .. } => {
            out.has_transform = true;
            collect_expr_column_refs(left, out);
            collect_expr_column_refs(right, out);
        }
        Expr::UnaryOp { expr: inner, .. }
        | Expr::Nested(inner)
        | Expr::Cast { expr: inner, .. }
        | Expr::IsNull(inner)
        | Expr::IsNotNull(inner)
        | Expr::Extract { expr: inner, .. }
        | Expr::Collate { expr: inner, .. } => {
            out.has_transform = true;
            collect_expr_column_refs(inner, out);
        }
        Expr::Case {
            operand,
            conditions,
            results,
            else_result,
        } => {
            out.has_transform = true;
            if let Some(op) = operand {
                collect_expr_column_refs(op, out);
            }
            for c in conditions {
                collect_expr_column_refs(c, out);
            }
            for r in results {
                collect_expr_column_refs(r, out);
            }
            if let Some(er) = else_result {
                collect_expr_column_refs(er, out);
            }
        }
        Expr::Between {
            expr: e, low, high, ..
        } => {
            out.has_transform = true;
            collect_expr_column_refs(e, out);
            collect_expr_column_refs(low, out);
            collect_expr_column_refs(high, out);
        }
        Expr::InList { expr: e, list, .. } => {
            out.has_transform = true;
            collect_expr_column_refs(e, out);
            for item in list {
                collect_expr_column_refs(item, out);
            }
        }
        Expr::Tuple(elems) => {
            out.has_transform = true;
            for e in elems {
                collect_expr_column_refs(e, out);
            }
        }
        Expr::Subquery(subq) => {
            out.has_transform = true;
            if let SetExpr::Select(sel) = subq.body.as_ref() {
                for proj in &sel.projection {
                    if let SelectItem::UnnamedExpr(e) | SelectItem::ExprWithAlias { expr: e, .. } =
                        proj
                    {
                        collect_expr_column_refs(e, out);
                    }
                }
            }
        }
        _ => {}
    }
}

fn infer_default_output_col_name(expr: &Expr, idx: usize) -> String {
    match expr {
        Expr::Identifier(ident) => ident.value.clone(),
        Expr::CompoundIdentifier(idents) => idents
            .last()
            .map(|i| i.value.clone())
            .unwrap_or_else(|| format!("col_{}", idx + 1)),
        _ => format!("col_{}", idx + 1),
    }
}

struct LineageContext {
    edges: Vec<LocalColumnLineageEdgeDto>,
    referenced_tables: BTreeSet<String>,
    cte_names: HashSet<String>,
    warnings: Vec<String>,
}

impl LineageContext {
    fn new() -> Self {
        Self {
            edges: Vec::new(),
            referenced_tables: BTreeSet::new(),
            cte_names: HashSet::new(),
            warnings: Vec::new(),
        }
    }

    fn collect_table_factor(
        &mut self,
        factor: &TableFactor,
        alias_map: &mut HashMap<String, String>,
        tables_in_scope: &mut Vec<String>,
    ) {
        match factor {
            TableFactor::Table { name, alias, .. } => {
                let raw_name = name.to_string().replace(['`', '"'], "");
                let short_name = name
                    .0
                    .last()
                    .map(|i| i.value.clone())
                    .unwrap_or_else(|| raw_name.clone());
                let is_cte = self.cte_names.contains(&raw_name.to_ascii_lowercase())
                    || self.cte_names.contains(&short_name.to_ascii_lowercase());
                if !is_cte {
                    self.referenced_tables.insert(raw_name.clone());
                }
                tables_in_scope.push(raw_name.clone());
                alias_map.insert(raw_name.to_ascii_lowercase(), raw_name.clone());
                alias_map.insert(short_name.to_ascii_lowercase(), raw_name.clone());
                if let Some(a) = alias {
                    alias_map.insert(a.name.value.to_ascii_lowercase(), raw_name);
                }
            }
            TableFactor::Derived {
                subquery, alias, ..
            } => {
                let sub_name = alias
                    .as_ref()
                    .map(|a| a.name.value.clone())
                    .unwrap_or_else(|| format!("subquery_{}", tables_in_scope.len() + 1));
                self.cte_names.insert(sub_name.to_ascii_lowercase());
                self.analyze_query(subquery, &sub_name, None);
                tables_in_scope.push(sub_name.clone());
                alias_map.insert(sub_name.to_ascii_lowercase(), sub_name);
            }
            TableFactor::NestedJoin {
                table_with_joins, ..
            } => {
                self.collect_table_with_joins(table_with_joins, alias_map, tables_in_scope);
            }
            _ => {}
        }
    }

    fn collect_table_with_joins(
        &mut self,
        twj: &TableWithJoins,
        alias_map: &mut HashMap<String, String>,
        tables_in_scope: &mut Vec<String>,
    ) {
        self.collect_table_factor(&twj.relation, alias_map, tables_in_scope);
        for join in &twj.joins {
            self.collect_table_factor(&join.relation, alias_map, tables_in_scope);
        }
    }

    fn analyze_select(
        &mut self,
        select: &Select,
        target_name: &str,
        explicit_target_cols: Option<&[String]>,
    ) {
        let mut alias_map: HashMap<String, String> = HashMap::new();
        let mut tables_in_scope: Vec<String> = Vec::new();
        for twj in &select.from {
            self.collect_table_with_joins(twj, &mut alias_map, &mut tables_in_scope);
        }

        let default_source = if tables_in_scope.len() == 1 {
            tables_in_scope[0].clone()
        } else {
            "<unqualified>".to_string()
        };

        for (idx, item) in select.projection.iter().enumerate() {
            match item {
                SelectItem::UnnamedExpr(expr) => {
                    let target_col = explicit_target_cols
                        .and_then(|c| c.get(idx).cloned())
                        .unwrap_or_else(|| infer_default_output_col_name(expr, idx));
                    self.emit_expr_edges(
                        expr,
                        target_name,
                        &target_col,
                        &alias_map,
                        &default_source,
                    );
                }
                SelectItem::ExprWithAlias { expr, alias } => {
                    let target_col = explicit_target_cols
                        .and_then(|c| c.get(idx).cloned())
                        .unwrap_or_else(|| alias.value.clone());
                    self.emit_expr_edges(
                        expr,
                        target_name,
                        &target_col,
                        &alias_map,
                        &default_source,
                    );
                }
                SelectItem::QualifiedWildcard(obj, _) => {
                    let qual = obj.to_string().replace(['`', '"'], "");
                    let resolved = alias_map
                        .get(&qual.to_ascii_lowercase())
                        .cloned()
                        .unwrap_or(qual);
                    let kind = if self.cte_names.contains(&resolved.to_ascii_lowercase()) {
                        "cte"
                    } else {
                        "direct"
                    };
                    self.edges.push(LocalColumnLineageEdgeDto {
                        source_table: resolved.clone(),
                        source_column: "*".to_string(),
                        target_name: target_name.to_string(),
                        target_column: "*".to_string(),
                        transform_expr: format!("{resolved}.*"),
                        relation_kind: kind.to_string(),
                    });
                    self.warnings.push(format!(
                        "检测到通配符投影 {resolved}.*，字段删改可能隐式波及下游视图或查询"
                    ));
                }
                SelectItem::Wildcard(_) => {
                    let sources = if tables_in_scope.is_empty() {
                        vec!["<unknown>".to_string()]
                    } else {
                        tables_in_scope.clone()
                    };
                    for src in sources {
                        let kind = if self.cte_names.contains(&src.to_ascii_lowercase()) {
                            "cte"
                        } else {
                            "direct"
                        };
                        self.edges.push(LocalColumnLineageEdgeDto {
                            source_table: src,
                            source_column: "*".to_string(),
                            target_name: target_name.to_string(),
                            target_column: "*".to_string(),
                            transform_expr: "*".to_string(),
                            relation_kind: kind.to_string(),
                        });
                    }
                    self.warnings.push(
                        "检测到 SELECT * 通配符投影，建议显式列出字段以收敛字段变更影响面".to_string(),
                    );
                }
            }
        }
    }

    fn emit_expr_edges(
        &mut self,
        expr: &Expr,
        target_name: &str,
        target_col: &str,
        alias_map: &HashMap<String, String>,
        default_source: &str,
    ) {
        let mut collected = ExprColRefs::default();
        collect_expr_column_refs(expr, &mut collected);
        if collected.refs.is_empty() {
            return;
        }
        let transform_expr = expr.to_string();
        let mut seen: HashSet<(String, String)> = HashSet::new();
        for (qual_opt, col_name) in collected.refs {
            let source_table = match qual_opt {
                Some(q) => alias_map
                    .get(&q.to_ascii_lowercase())
                    .cloned()
                    .unwrap_or(q),
                None => default_source.to_string(),
            };
            let dedup_key = (
                source_table.to_ascii_lowercase(),
                col_name.to_ascii_lowercase(),
            );
            if !seen.insert(dedup_key) {
                continue;
            }
            let relation_kind = if collected.has_aggregate {
                "aggregate"
            } else if self.cte_names.contains(&source_table.to_ascii_lowercase()) {
                "cte"
            } else if collected.has_transform {
                "expression"
            } else {
                "direct"
            };
            self.edges.push(LocalColumnLineageEdgeDto {
                source_table,
                source_column: col_name,
                target_name: target_name.to_string(),
                target_column: target_col.to_string(),
                transform_expr: transform_expr.clone(),
                relation_kind: relation_kind.to_string(),
            });
        }
    }

    fn analyze_set_expr(
        &mut self,
        body: &SetExpr,
        target_name: &str,
        explicit_target_cols: Option<&[String]>,
    ) {
        match body {
            SetExpr::Select(sel) => self.analyze_select(sel, target_name, explicit_target_cols),
            SetExpr::Query(inner) => self.analyze_query(inner, target_name, explicit_target_cols),
            SetExpr::SetOperation { left, right, .. } => {
                self.analyze_set_expr(left, target_name, explicit_target_cols);
                self.analyze_set_expr(right, target_name, explicit_target_cols);
            }
            _ => {}
        }
    }

    fn analyze_query(
        &mut self,
        query: &Query,
        target_name: &str,
        explicit_target_cols: Option<&[String]>,
    ) {
        if let Some(ref with) = query.with {
            for cte in &with.cte_tables {
                let cte_name = cte.alias.name.value.clone();
                let cte_cols: Option<Vec<String>> = if cte.alias.columns.is_empty() {
                    None
                } else {
                    Some(
                        cte.alias
                            .columns
                            .iter()
                            .map(|c| c.name.value.clone())
                            .collect(),
                    )
                };
                self.analyze_query(&cte.query, &cte_name, cte_cols.as_deref());
                self.cte_names.insert(cte_name.to_ascii_lowercase());
            }
        }
        self.analyze_set_expr(&query.body, target_name, explicit_target_cols);
    }
}

/// Computes transitive downstream blast radius for a dropped/altered column (`"col"` or `"table.col"`).
fn compute_blast_radius(
    edges: &[LocalColumnLineageEdgeDto],
    dropped_or_altered: &str,
) -> Vec<String> {
    let raw = dropped_or_altered.trim().replace(['`', '"'], "");
    if raw.is_empty() {
        return Vec::new();
    }
    let (target_tbl_opt, target_col_low) = match raw.rsplit_once('.') {
        Some((t, c)) => (Some(t.to_ascii_lowercase()), c.to_ascii_lowercase()),
        None => (None, raw.to_ascii_lowercase()),
    };

    let mut queue: VecDeque<(String, String)> = VecDeque::new();
    let mut visited: HashSet<(String, String)> = HashSet::new();
    let mut impacted: BTreeSet<String> = BTreeSet::new();

    // Seed direct matches from lineage edges
    for edge in edges {
        let src_tbl_low = edge.source_table.to_ascii_lowercase();
        let src_short_low = src_tbl_low
            .rsplit('.')
            .next()
            .unwrap_or(&src_tbl_low)
            .to_string();
        let src_col_low = edge.source_column.to_ascii_lowercase();

        let table_matches = match target_tbl_opt.as_deref() {
            Some(req_t) => src_tbl_low == req_t || src_short_low == req_t,
            None => true,
        };
        let col_matches = src_col_low == target_col_low || src_col_low == "*";
        if table_matches && col_matches {
            let next_node = (
                edge.target_name.to_ascii_lowercase(),
                edge.target_column.to_ascii_lowercase(),
            );
            impacted.insert(format!("{}.{}", edge.target_name, edge.target_column));
            if visited.insert(next_node.clone()) {
                queue.push_back(next_node);
            }
        }
    }

    // Transitive propagation through CTEs / subqueries / views
    while let Some((cur_tbl_low, cur_col_low)) = queue.pop_front() {
        for edge in edges {
            let src_tbl_low = edge.source_table.to_ascii_lowercase();
            let src_col_low = edge.source_column.to_ascii_lowercase();
            if src_tbl_low == cur_tbl_low
                && (src_col_low == cur_col_low || src_col_low == "*" || cur_col_low == "*")
            {
                let next_node = (
                    edge.target_name.to_ascii_lowercase(),
                    edge.target_column.to_ascii_lowercase(),
                );
                impacted.insert(format!("{}.{}", edge.target_name, edge.target_column));
                if visited.insert(next_node.clone()) {
                    queue.push_back(next_node);
                }
            }
        }
    }

    impacted.into_iter().collect()
}

pub fn analyze_column_lineage_local(
    request: LocalColumnLineageRequestDto,
) -> Result<LocalColumnLineageResultDto, String> {
    let sql = request.sql.trim();
    if sql.is_empty() {
        return Err("待分析 SQL 不能为空".to_string());
    }
    let primary_dialect = dialect_from_name(request.dialect.as_deref());
    let statements = Parser::parse_sql(primary_dialect.as_ref(), sql)
        .or_else(|_| Parser::parse_sql(&GenericDialect {}, sql))
        .map_err(|e| format!("SQL 语法解析失败（无法构建字段血缘图）: {e}"))?;

    let default_target = request
        .target_object_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("<query_output>");

    let mut ctx = LineageContext::new();
    let mut detected_alter_col: Option<String> = None;

    for stmt in &statements {
        match stmt {
            Statement::Query(query) => {
                ctx.analyze_query(query, default_target, None);
            }
            Statement::CreateView {
                name,
                query,
                columns,
                ..
            } => {
                let view_name = name.to_string().replace(['`', '"'], "");
                let explicit_cols: Option<Vec<String>> = if columns.is_empty() {
                    None
                } else {
                    Some(columns.iter().map(|c| c.name.value.clone()).collect())
                };
                ctx.analyze_query(query, &view_name, explicit_cols.as_deref());
                ctx.cte_names.insert(view_name.to_ascii_lowercase());
            }
            Statement::CreateTable(ct) => {
                let tbl_name = ct.name.to_string().replace(['`', '"'], "");
                if let Some(ref q) = ct.query {
                    ctx.analyze_query(q, &tbl_name, None);
                    ctx.cte_names.insert(tbl_name.to_ascii_lowercase());
                }
            }
            Statement::Insert(ins) => {
                let tbl_name = ins.table_name.to_string().replace(['`', '"'], "");
                let explicit_cols: Option<Vec<String>> = if ins.columns.is_empty() {
                    None
                } else {
                    Some(ins.columns.iter().map(|c| c.value.clone()).collect())
                };
                if let Some(ref source) = ins.source {
                    ctx.analyze_query(source, &tbl_name, explicit_cols.as_deref());
                }
            }
            Statement::Update {
                table,
                assignments,
                from,
                ..
            } => {
                let mut alias_map = HashMap::new();
                let mut scope = Vec::new();
                ctx.collect_table_with_joins(table, &mut alias_map, &mut scope);
                if let Some(ref twj) = from {
                    ctx.collect_table_with_joins(twj, &mut alias_map, &mut scope);
                }
                let target_tbl = scope
                    .first()
                    .cloned()
                    .unwrap_or_else(|| default_target.to_string());
                for assign in assignments {
                    let tgt_col = assign.target.to_string().replace(['`', '"'], "");
                    ctx.emit_expr_edges(
                        &assign.value,
                        &target_tbl,
                        &tgt_col,
                        &alias_map,
                        &target_tbl,
                    );
                }
            }
            Statement::AlterTable {
                name, operations, ..
            } => {
                let tbl_name = name.to_string().replace(['`', '"'], "");
                ctx.referenced_tables.insert(tbl_name.clone());
                for op in operations {
                    match op {
                        AlterTableOperation::DropColumn { column_name, .. } => {
                            let col = column_name.value.clone();
                            ctx.warnings.push(format!(
                                "检测到高危 DDL：ALTER TABLE {tbl_name} DROP COLUMN {col}"
                            ));
                            if detected_alter_col.is_none() {
                                detected_alter_col = Some(format!("{tbl_name}.{col}"));
                            }
                        }
                        AlterTableOperation::AlterColumn { column_name, .. } => {
                            let col = column_name.value.clone();
                            ctx.warnings.push(format!(
                                "检测到结构变更 DDL：ALTER TABLE {tbl_name} ALTER COLUMN {col}"
                            ));
                            if detected_alter_col.is_none() {
                                detected_alter_col = Some(format!("{tbl_name}.{col}"));
                            }
                        }
                        AlterTableOperation::RenameColumn {
                            old_column_name,
                            new_column_name,
                        } => {
                            let old_c = old_column_name.value.clone();
                            ctx.warnings.push(format!(
                                "检测到字段重命名：{tbl_name}.{old_c} -> {}",
                                new_column_name.value
                            ));
                            if detected_alter_col.is_none() {
                                detected_alter_col = Some(format!("{tbl_name}.{old_c}"));
                            }
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }

    let blast_target = request
        .dropped_or_altered_column
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(ToString::to_string)
        .or(detected_alter_col);
    let impacted_outputs = match blast_target.as_deref() {
        Some(col_spec) => compute_blast_radius(&ctx.edges, col_spec),
        None => Vec::new(),
    };
    let referenced_tables: Vec<String> = ctx.referenced_tables.into_iter().collect();
    let summary = if let Some(ref bt) = blast_target {
        format!(
            "字段血缘解析完成：提取 {} 条列级依赖、涉及 {} 张基础表，变更字段 `{bt}` 影响 {} 个下游输出列",
            ctx.edges.len(),
            referenced_tables.len(),
            impacted_outputs.len()
        )
    } else {
        format!(
            "字段血缘解析完成：提取 {} 条列级依赖、涉及 {} 张基础表",
            ctx.edges.len(),
            referenced_tables.len()
        )
    };

    Ok(LocalColumnLineageResultDto {
        edges: ctx.edges,
        impacted_outputs,
        referenced_tables,
        warnings: ctx.warnings,
        summary,
    })
}

// ============================================================================
// Commands 8 & 9: System Tray Resident Policy Status & Persistence
// ============================================================================

fn build_tray_status_dto() -> TrayResidentStatusDto {
    let tray_initialized = TRAY_INITIALIZED.load(Ordering::Acquire);
    let keep_in_tray_enabled = KEEP_IN_TRAY.load(Ordering::Acquire);
    let platform_supported = TRAY_PLATFORM_SUPPORTED.load(Ordering::Acquire);
    let summary = if !platform_supported {
        "当前运行平台不支持桌面系统托盘常驻".to_string()
    } else if !tray_initialized {
        "系统托盘图标未就绪，关闭主窗口将直接退出应用".to_string()
    } else if keep_in_tray_enabled {
        "系统托盘常驻已开启：关闭主窗口将隐藏至托盘继续执行后台计划任务".to_string()
    } else {
        "系统托盘已就绪，常驻隐藏已关闭：关闭主窗口将直接退出应用".to_string()
    };
    TrayResidentStatusDto {
        tray_initialized,
        keep_in_tray_enabled,
        platform_supported,
        summary,
    }
}

pub async fn set_tray_resident_policy(
    state: &AppState,
    keep_in_tray: bool,
) -> Result<TrayResidentStatusDto, String> {
    KEEP_IN_TRAY.store(keep_in_tray, Ordering::Release);
    let path = state.storage_dir.join(TRAY_POLICY_FILE);
    let payload = serde_json::to_vec_pretty(&PersistedTrayPolicy { keep_in_tray })
        .map_err(|e| format!("序列化托盘常驻策略失败: {e}"))?;
    std::fs::write(&path, payload).map_err(|e| format!("保存托盘常驻策略失败: {e}"))?;
    Ok(build_tray_status_dto())
}

pub async fn get_tray_resident_status(
    state: &AppState,
) -> Result<TrayResidentStatusDto, String> {
    let path = state.storage_dir.join(TRAY_POLICY_FILE);
    if path.is_file() {
        let _ = load_persisted_tray_policy(&state.storage_dir);
    }
    Ok(build_tray_status_dto())
}

// ============================================================================
// Comprehensive Unit Tests (26 tests covering all 9 commands & edge cases)
// ============================================================================

#[cfg(test)]
mod tests {
    use super::*;
    use crate::commands;
    use pacer_core::ConnectionMode;

    #[test]
    fn test_vector_parse_and_stats_norm_sparsity() {
        let v1 = parse_vector_value(&json!([3.0, 4.0, 0.0, 0.0])).unwrap();
        let v2 = parse_vector_value(&json!("[0.0, 0.0, 0.0, 5.0]")).unwrap();
        let v3 = parse_vector_value(&json!("{1.0, 0.0, 0.0, 0.0}")).unwrap();
        assert!(parse_vector_value(&json!("[]")).is_none());
        assert!(parse_vector_value(&json!("[1.0, NaN]")).is_none());

        let (dim, avg_norm, sparsity) = compute_vector_stats(&[v1, v2, v3]);
        assert_eq!(dim, 4);
        // Norms: 5.0, 5.0, 1.0 -> avg = 11/3 = 3.666667
        assert!((avg_norm - 3.666667).abs() < 1e-4);
        // Zeros: 2 + 3 + 3 = 8 out of 12 -> 0.666667
        assert!((sparsity - 0.666667).abs() < 1e-4);
    }

    #[test]
    fn test_build_vector_index_ddl_across_vendors_and_injection_guard() {
        let pg_hnsw =
            build_vector_index_ddl("pgvector", "public.docs", "emb", "cosine", "hnsw", 16, 128, 100)
                .unwrap();
        assert!(pg_hnsw.contains("USING hnsw"));
        assert!(pg_hnsw.contains("vector_cosine_ops"));
        assert!(pg_hnsw.contains("m = 16, ef_construction = 128"));

        let pg_ivf =
            build_vector_index_ddl("pgvector", "docs", "emb", "l2", "ivfflat", 16, 128, 256)
                .unwrap();
        assert!(pg_ivf.contains("USING ivfflat"));
        assert!(pg_ivf.contains("vector_l2_ops"));
        assert!(pg_ivf.contains("lists = 256"));

        let ob = build_vector_index_ddl("oceanbase", "docs", "emb", "ip", "hnsw", 24, 200, 100)
            .unwrap();
        assert!(ob.contains("CREATE VECTOR INDEX"));
        assert!(ob.contains("distance=inner_product"));

        let tidb = build_vector_index_ddl("tidb", "docs", "emb", "cosine", "hnsw", 16, 128, 100)
            .unwrap();
        assert!(tidb.contains("VEC_COSINE_DISTANCE"));

        assert!(
            build_vector_index_ddl("pgvector", "docs; DROP TABLE users;--", "emb", "cosine", "hnsw", 16, 128, 100)
                .is_err()
        );
    }

    #[test]
    fn test_deterministic_2d_pca_projection_and_cluster_separation() {
        let pts = vec![
            ("a1".to_string(), "clusterA".to_string(), vec![10.0, 1.0, 0.0, 0.0], None),
            ("a2".to_string(), "clusterA".to_string(), vec![11.0, 2.0, 0.1, 0.0], None),
            ("b1".to_string(), "clusterB".to_string(), vec![-10.0, 1.0, 0.0, 0.0], None),
            ("b2".to_string(), "clusterB".to_string(), vec![-11.0, -2.0, -0.1, 0.0], None),
        ];
        let run1 = compute_pca_2d(&pts);
        let run2 = compute_pca_2d(&pts);
        assert_eq!(run1, run2, "PCA projection must be 100% deterministic");
        assert_eq!(run1.len(), 4);
        // Cluster A and Cluster B must lie on opposite sides along PC1 (x)
        assert!(run1[0].x * run1[2].x < 0.0);
        assert!(run1[1].x * run1[3].x < 0.0);
    }

    #[test]
    fn test_pca_edge_cases_single_and_1d() {
        let single = compute_pca_2d(&[("only".to_string(), "only".to_string(), vec![3.0, 4.0], None)]);
        assert_eq!(single.len(), 1);
        assert_eq!(single[0].x, 0.0);
        assert_eq!(single[0].norm, 5.0);

        let one_d = compute_pca_2d(&[
            ("p1".to_string(), "p1".to_string(), vec![2.0], None),
            ("p2".to_string(), "p2".to_string(), vec![6.0], None),
        ]);
        assert_eq!(one_d[0].x, -2.0);
        assert_eq!(one_d[1].x, 2.0);
        assert_eq!(one_d[0].y, 0.0);
    }

    #[tokio::test]
    async fn test_vector_semantic_explore_in_memory_knn_and_ssrf_block() {
        let dir = std::env::temp_dir().join(format!("pacer_vec_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        let res = vector_semantic_explore(
            &state,
            VectorSemanticExploreRequestDto {
                mode: "knn_search".to_string(),
                profile_id: None,
                db_name: None,
                table_name: Some("docs".to_string()),
                vector_column: Some("embedding".to_string()),
                id_column: None,
                label_column: None,
                metric: Some("cosine".to_string()),
                index_type: Some("hnsw".to_string()),
                hnsw_m: Some(16),
                hnsw_ef_construction: Some(128),
                ivf_lists: None,
                query_vector: Some(vec![1.0, 0.0, 0.0]),
                sample_vectors: Some(vec![
                    VectorSampleInputDto {
                        id: "far".to_string(),
                        label: Some("orthogonal".to_string()),
                        values: vec![0.0, 1.0, 0.0],
                    },
                    VectorSampleInputDto {
                        id: "near".to_string(),
                        label: Some("exact".to_string()),
                        values: vec![0.99, 0.01, 0.0],
                    },
                    VectorSampleInputDto {
                        id: "mid".to_string(),
                        label: Some("mid".to_string()),
                        values: vec![0.7, 0.7, 0.0],
                    },
                ]),
                top_k: Some(2),
                endpoint_url: None,
                auth_header: None,
                collection_name: None,
                vendor: Some("pgvector".to_string()),
            },
        )
        .await
        .unwrap();

        assert_eq!(res.dimension, 3);
        assert_eq!(res.rows.len(), 2);
        assert_eq!(res.rows[0]["id"], json!("near"));
        assert_eq!(res.rows[1]["id"], json!("mid"));
        assert_eq!(res.projections.len(), 2);
        assert!(res.generated_ddl.contains("USING hnsw"));

        // SSRF check on external_rest_search
        let ssrf_err = vector_semantic_explore(
            &state,
            VectorSemanticExploreRequestDto {
                mode: "external_rest_search".to_string(),
                profile_id: None,
                db_name: None,
                table_name: None,
                vector_column: None,
                id_column: None,
                label_column: None,
                metric: None,
                index_type: None,
                hnsw_m: None,
                hnsw_ef_construction: None,
                ivf_lists: None,
                query_vector: Some(vec![0.1, 0.2]),
                sample_vectors: None,
                top_k: Some(5),
                endpoint_url: Some("http://169.254.169.254/collections".to_string()),
                auth_header: Some("Bearer super-secret-vector-token".to_string()),
                collection_name: Some("docs".to_string()),
                vendor: Some("qdrant".to_string()),
            },
        )
        .await
        .expect_err("SSRF vector endpoint must be blocked");
        assert!(ssrf_err.contains("SSRF") || ssrf_err.contains("禁止"));
        assert!(!ssrf_err.contains("super-secret-vector-token"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_parse_external_vector_rest_responses_qdrant_and_milvus() {
        let qdrant_body = json!({
            "result": [
                { "id": 101, "score": 0.985, "payload": { "title": "alpha" }, "vector": [1.0, 0.0] },
                { "id": 102, "score": 0.812, "payload": { "title": "beta" }, "vector": [0.5, 0.5] }
            ]
        });
        let (cols, rows, pts) = parse_external_vector_rest_response("qdrant", &qdrant_body).unwrap();
        assert_eq!(cols[0], "id");
        assert_eq!(rows.len(), 2);
        assert_eq!(pts.len(), 2);
        assert_eq!(pts[0].1, "alpha");

        let milvus_body = json!({
            "code": 0,
            "data": [
                { "id": "m1", "distance": 0.04, "label": "doc1", "embedding": [0.2, 0.8] }
            ]
        });
        let (_, mrows, mpts) = parse_external_vector_rest_response("milvus", &milvus_body).unwrap();
        assert_eq!(mrows.len(), 1);
        assert_eq!(mpts.len(), 1);
        assert_eq!(mpts[0].0, "m1");
    }

    #[test]
    fn test_parse_kubeconfig_yaml_and_redacts_tokens() {
        let yaml = r#"
apiVersion: v1
kind: Config
current-context: prod-cluster
clusters:
- cluster:
    certificate-authority-data: LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0t
    server: https://10.0.0.10:6443
  name: prod-k8s
- name: staging-k8s
  cluster:
    server: "https://staging.example.com:6443"
contexts:
- context:
    cluster: prod-k8s
    namespace: db-prod
    user: admin-prod
  name: prod-cluster
- name: staging-cluster
  context:
    cluster: staging-k8s
    user: dev-user
users:
- name: admin-prod
  user:
    token: eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.TOP_SECRET_K8S_TOKEN
"#;
        let redactor = Redactor::new();
        let contexts = parse_kubeconfig_content(yaml, Some(&redactor)).unwrap();
        assert_eq!(contexts.len(), 2);
        assert_eq!(contexts[0].name, "prod-cluster");
        assert_eq!(contexts[0].cluster, "prod-k8s");
        assert_eq!(contexts[0].namespace, "db-prod");
        assert_eq!(contexts[0].server, "https://10.0.0.10:6443");
        assert!(contexts[0].is_current);

        assert_eq!(contexts[1].name, "staging-cluster");
        assert_eq!(contexts[1].namespace, "default");
        assert!(!contexts[1].is_current);

        // Verify token was registered in Redactor and is redacted!
        let leaked = redactor.redact_text(
            "failed auth with eyJhbGciOiJSUzI1NiIsInR5cCI6IkpXVCJ9.TOP_SECRET_K8S_TOKEN",
        );
        assert!(!leaked.contains("TOP_SECRET_K8S_TOKEN"));
    }

    #[test]
    fn test_parse_kubeconfig_json_format() {
        let doc = json!({
            "current-context": "ctx-json",
            "clusters": [{ "name": "c1", "cluster": { "server": "https://k8s.internal:6443" } }],
            "contexts": [{ "name": "ctx-json", "context": { "cluster": "c1", "namespace": "analytics" } }],
            "users": [{ "name": "u1", "user": { "token": "secret-json-kube-token-999" } }]
        })
        .to_string();
        let redactor = Redactor::new();
        let ctxs = parse_kubeconfig_content(&doc, Some(&redactor)).unwrap();
        assert_eq!(ctxs.len(), 1);
        assert!(ctxs[0].is_current);
        assert_eq!(ctxs[0].namespace, "analytics");
        assert!(!redactor
            .redact_text("secret-json-kube-token-999")
            .contains("secret-json-kube-token-999"));
    }

    #[tokio::test]
    async fn test_cloud_tunnel_validation_and_injection_guards() {
        let dir = std::env::temp_dir().join(format!("pacer_tun_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        // Reject option injection in K8s resourceTarget
        let err = cloud_tunnel_manage(
            &state,
            CloudTunnelRequestDto {
                action: "start_k8s_forward".to_string(),
                kubeconfig_path: None,
                kube_context: None,
                namespace: Some("default".to_string()),
                resource_target: Some("--kubeconfig=/etc/shadow".to_string()),
                remote_port: Some(5432),
                local_port: None,
                hops: None,
                target_host: None,
                target_port: None,
                tunnel_id: None,
            },
        )
        .await
        .expect_err("leading dash in resourceTarget must be rejected");
        assert!(err.contains("禁止以 '-' 开头"));

        // Reject empty SSH jump chain
        let ssh_err = cloud_tunnel_manage(
            &state,
            CloudTunnelRequestDto {
                action: "start_ssh_jump_chain".to_string(),
                kubeconfig_path: None,
                kube_context: None,
                namespace: None,
                resource_target: None,
                remote_port: None,
                local_port: None,
                hops: Some(Vec::new()),
                target_host: Some("10.0.0.5".to_string()),
                target_port: Some(5432),
                tunnel_id: None,
            },
        )
        .await
        .expect_err("empty SSH hops must fail");
        assert!(ssh_err.contains("至少需要配置 1 个跳板机"));

        // List active tunnels works cleanly
        let listed = cloud_tunnel_manage(
            &state,
            CloudTunnelRequestDto {
                action: "list_active_tunnels".to_string(),
                kubeconfig_path: None,
                kube_context: None,
                namespace: None,
                resource_target: None,
                remote_port: None,
                local_port: None,
                hops: None,
                target_host: None,
                target_port: None,
                tunnel_id: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(listed.action, "list_active_tunnels");

        // Stop non-existent tunnel returns error
        assert!(cloud_tunnel_manage(
            &state,
            CloudTunnelRequestDto {
                action: "stop_tunnel".to_string(),
                kubeconfig_path: None,
                kube_context: None,
                namespace: None,
                resource_target: None,
                remote_port: None,
                local_port: None,
                hops: None,
                target_host: None,
                target_port: None,
                tunnel_id: Some("non-existent-id".to_string()),
            },
        )
        .await
        .is_err());

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_ssh_jump_chain_registers_secrets_in_redactor_on_failure() {
        let dir = std::env::temp_dir().join(format!("pacer_ssh_red_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        let err = cloud_tunnel_manage(
            &state,
            CloudTunnelRequestDto {
                action: "start_ssh_jump_chain".to_string(),
                kubeconfig_path: None,
                kube_context: None,
                namespace: None,
                resource_target: None,
                remote_port: None,
                local_port: None,
                hops: Some(vec![
                    SshJumpHopSpecDto {
                        host: "127.0.0.1".to_string(),
                        port: 1, // closed port for deterministic fast failure
                        username: "jump1".to_string(),
                        auth_kind: "password".to_string(),
                        secret: Some("MY_HOP1_SECRET_VALUE".to_string()),
                        private_key_path: None,
                        passphrase: None,
                    },
                    SshJumpHopSpecDto {
                        host: "10.0.0.2".to_string(),
                        port: 22,
                        username: "jump2".to_string(),
                        auth_kind: "password".to_string(),
                        secret: Some("MY_HOP2_SECRET_VALUE".to_string()),
                        private_key_path: None,
                        passphrase: None,
                    },
                ]),
                target_host: Some("10.0.0.9".to_string()),
                target_port: Some(5432),
                tunnel_id: None,
            },
        )
        .await
        .expect_err("unreachable bastion must fail cleanly");
        assert!(!err.contains("MY_HOP1_SECRET_VALUE"));
        assert!(!err.contains("MY_HOP2_SECRET_VALUE"));
        assert!(!state
            .redactor
            .redact_text("leak MY_HOP1_SECRET_VALUE and MY_HOP2_SECRET_VALUE")
            .contains("MY_HOP1_SECRET_VALUE"));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_routine_debug_stateful_session_breakpoint_set_variable_and_step_into() {
        let dir = std::env::temp_dir().join(format!("pacer_dbg_sess_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        let body = "\
DECLARE v_rate INT DEFAULT 10;
SET @v_total = base_amt * v_rate;
CALL audit_sub_proc(v_total);
SET @v_final = v_total + 5;
RETURN v_final;";
        let mut params = BTreeMap::new();
        params.insert("base_amt".to_string(), "3".to_string());

        // 1. Start session with breakpoint at line 2 (`SET @v_total = base_amt * v_rate;`)
        let started = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "start".to_string(),
                session_id: None,
                profile_id: None,
                db_name: None,
                routine_name: Some("calc_order_bonus".to_string()),
                routine_body: Some(body.to_string()),
                parameters: Some(params),
                breakpoints: Some(vec![2]),
                dry_run_rollback: Some(true),
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(started.status, "paused");
        assert_eq!(started.total_steps, 5);
        assert_eq!(started.current_line_number, 1);

        // 2. Continue -> executes line 1 (`v_rate = 10`) and pauses BEFORE line 2 breakpoint!
        let at_bp = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "continue".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(at_bp.status, "paused");
        assert_eq!(at_bp.current_line_number, 2);
        assert_eq!(at_bp.variables.get("v_rate").map(String::as_str), Some("10"));

        // 3. Mutate `v_rate` from 10 to 100 MID-BREAKPOINT via `set_variable`!
        let mutated = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "set_variable".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: Some("v_rate".to_string()),
                variable_value: Some("100".to_string()),
            },
        )
        .await
        .unwrap();
        assert_eq!(mutated.variables.get("v_rate").map(String::as_str), Some("100"));

        // 4. Step over line 2 -> `v_total` MUST compute `3 * 100 = 300` (proving live mutation took effect!)
        let after_step = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "step_over".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(after_step.variables.get("v_total").map(String::as_str), Some("300"));
        assert_eq!(after_step.current_line_number, 3);

        // 5. Step into line 3 (`CALL audit_sub_proc`) -> pushes nested frame onto callStack!
        let stepped_in = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "step_into".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert!(stepped_in
            .call_stack
            .iter()
            .any(|f| f.starts_with("audit_sub_proc")));

        // 6. Continue to completion -> `$return` must equal 305!
        let finished = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "continue".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(finished.status, "completed");
        assert_eq!(finished.variables.get("$return").map(String::as_str), Some("305"));
        assert!(finished.dry_run_rolled_back);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_routine_debug_live_sqlite_session_rollback_on_stop() {
        let dir = std::env::temp_dir().join(format!("pacer_dbg_live_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let started = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "start".to_string(),
                session_id: None,
                profile_id: Some(demo.id.clone()),
                db_name: Some("main".to_string()),
                routine_name: Some("live_probe".to_string()),
                routine_body: Some(
                    "SELECT COUNT(*) AS customer_cnt FROM customers;\nSET @doubled = customer_cnt * 2;"
                        .to_string(),
                ),
                parameters: None,
                breakpoints: None,
                dry_run_rollback: Some(true),
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(started.engine_mode, "live_tx_step");
        assert_eq!(started.status, "paused");

        let step1 = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "step_over".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert!(step1
            .variables
            .get("customer_cnt")
            .and_then(|s| s.parse::<i64>().ok())
            .is_some_and(|n| n > 0));

        // Stop early -> rolls back cleanly
        let stopped = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "stop".to_string(),
                session_id: Some(started.session_id.clone()),
                profile_id: None,
                db_name: None,
                routine_name: None,
                routine_body: None,
                parameters: None,
                breakpoints: None,
                dry_run_rollback: None,
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .unwrap();
        assert_eq!(stopped.status, "stopped");
        assert!(stopped.dry_run_rolled_back);

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_routine_debug_rejects_no_rollback_on_readonly_profile() {
        let dir = std::env::temp_dir().join(format!("pacer_dbg_ro_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();
        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == demo.id) {
                if let ConnectionMode::Direct(ref mut d) = p.mode {
                    d.read_only = true;
                }
            }
        }
        let err = routine_debug_session_action(
            &state,
            RoutineDebugSessionActionRequestDto {
                action: "start".to_string(),
                session_id: None,
                profile_id: Some(demo.id.clone()),
                db_name: Some("main".to_string()),
                routine_name: Some("ro_guard".to_string()),
                routine_body: Some("SELECT 1;".to_string()),
                parameters: None,
                breakpoints: None,
                dry_run_rollback: Some(false),
                variable_name: None,
                variable_value: None,
            },
        )
        .await
        .expect_err("read-only profile must block dryRunRollback=false");
        assert!(err.contains("只读连接"));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_streaming_volume_backup_multi_part_v2_and_restore_and_tamper_check() {
        let dir = std::env::temp_dir().join(format!("pacer_vol_bk_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        if let Ok(mut conns) = state.connections.write() {
            if let Some(p) = conns.iter_mut().find(|c| c.id == demo.id) {
                if let ConnectionMode::Direct(ref mut d) = p.mode {
                    d.read_only = false;
                }
            }
        }
        let _ = commands::disconnect_connection_cmd(&state, demo.id.clone()).await;

        let out_dir = dir.join("exports");

        // Use rowsPerVolume = 2 to guarantee multi-volume rolling splits (part0001, part0002, ...)
        let bk = streaming_volume_backup(
            &state,
            StreamingVolumeBackupRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                tables: vec!["customers".to_string(), "orders".to_string()],
                output_dir: out_dir.to_string_lossy().into_owned(),
                rows_per_volume: Some(2),
                concurrency: Some(2),
                compress_zip: Some(true),
            },
        )
        .await
        .expect("streaming volume backup should succeed");

        assert_eq!(bk.manifest_version, 2);
        assert_eq!(bk.total_tables, 2);
        assert!(
            bk.total_volumes >= 4,
            "expected multi-volume splits with rows_per_volume=2, got {}",
            bk.total_volumes
        );
        assert!(bk.estimated_peak_mem_mb < 64.0);
        assert!(bk
            .volumes
            .iter()
            .any(|v| v.file_name == "customers.part0001.ndjson.zip"));
        assert!(bk
            .volumes
            .iter()
            .any(|v| v.file_name == "customers.part0002.ndjson.zip"));
        assert!(bk.volumes.iter().all(|v| v.sha256.len() == 64));

        // 1. Dry-run streaming restore
        let dry = streaming_volume_restore(
            &state,
            StreamingVolumeRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(true),
                dry_run: Some(true),
            },
        )
        .await
        .unwrap();
        assert!(dry.dry_run);
        assert!(dry.verified_checksums);
        assert_eq!(dry.restored_tables, vec!["orders"]);
        assert!(dry.volumes_processed >= 2);
        assert!(dry.total_rows_restored > 0);

        // 2. Live streaming volume-by-volume restore with single-session SQLite FK toggle
        let live = streaming_volume_restore(
            &state,
            StreamingVolumeRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(true),
                dry_run: Some(false),
            },
        )
        .await
        .unwrap();
        assert!(!live.dry_run);
        assert!(live.verified_checksums);
        assert_eq!(live.total_rows_restored, dry.total_rows_restored);
        assert_eq!(live.volumes_processed, dry.volumes_processed);

        // 3. Tamper part0002 and confirm SHA-256 verification fails closed BEFORE writing
        let part2 = bk
            .volumes
            .iter()
            .find(|v| v.table_name == "orders" && v.part_index == 2)
            .unwrap();
        let part2_path = Path::new(&bk.archive_dir).join(&part2.file_name);
        let mut raw = std::fs::read(&part2_path).unwrap();
        raw[0] ^= 0xFF;
        std::fs::write(&part2_path, &raw).unwrap();

        let err = streaming_volume_restore(
            &state,
            StreamingVolumeRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: bk.manifest_path.clone(),
                tables: vec!["orders".to_string()],
                truncate_before_restore: Some(false),
                dry_run: Some(true),
            },
        )
        .await
        .expect_err("tampered volume part must fail SHA-256 check");
        assert!(err.contains("SHA-256"));

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[tokio::test]
    async fn test_streaming_volume_restore_backward_compat_with_v1_manifest() {
        let dir = std::env::temp_dir().join(format!("pacer_vol_v1_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);
        let demo = commands::create_demo_sqlite_connection(&state, None)
            .await
            .unwrap();

        let arch = dir.join("exports").join("legacy_v1.pacer-bk");
        std::fs::create_dir_all(&arch).unwrap();
        let ndjson = "{\"_meta\":{\"table\":\"customers\",\"columns\":[\"id\",\"full_name\"]}}\n{\"id\":1,\"full_name\":\"Alice\"}\n";
        let zipped = zip_compress_single_entry("customers.ndjson", ndjson.as_bytes()).unwrap();
        let sha = sha256_hex(&zipped);
        let fname = "000_customers.ndjson.zip";
        std::fs::write(arch.join(fname), &zipped).unwrap();
        let v1_manifest = json!({
            "format": "pacer-bk",
            "version": 1,
            "engine": "sqlite",
            "dbName": "main",
            "createdAt": "2026-01-01 00:00:00",
            "compressed": true,
            "tables": [{
                "tableName": "customers",
                "fileName": fname,
                "rowCount": 1,
                "bytesWritten": zipped.len(),
                "sha256": sha,
                "durationMs": 1
            }]
        });
        let mf_path = arch.join("manifest.json");
        std::fs::write(&mf_path, serde_json::to_vec_pretty(&v1_manifest).unwrap()).unwrap();

        let dry = streaming_volume_restore(
            &state,
            StreamingVolumeRestoreRequestDto {
                profile_id: demo.id.clone(),
                db_name: "main".to_string(),
                manifest_path: mf_path.to_string_lossy().into_owned(),
                tables: vec!["customers".to_string()],
                truncate_before_restore: Some(false),
                dry_run: Some(true),
            },
        )
        .await
        .expect("v1 manifest must remain compatible with streaming volume restore");
        assert!(dry.verified_checksums);
        assert_eq!(dry.volumes_processed, 1);
        assert_eq!(dry.total_rows_restored, 1);

        let _ = commands::disconnect_connection_cmd(&state, demo.id).await;
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_parse_neo4j_cypher_response_extracts_nodes_edges_and_errors() {
        let ok_body = json!({
            "results": [{
                "columns": ["a", "r", "b"],
                "data": [{
                    "row": [{"name": "Alice"}, {"since": 2024}, {"name": "Pacer"}],
                    "graph": {
                        "nodes": [
                            { "id": "1", "labels": ["Person"], "properties": { "name": "Alice" } },
                            { "id": "2", "labels": ["Product"], "properties": { "name": "Pacer" } }
                        ],
                        "relationships": [
                            { "id": "10", "type": "USES", "startNode": "1", "endNode": "2", "properties": { "since": 2024 } }
                        ]
                    }
                }]
            }],
            "errors": []
        });
        let (nodes, edges, cols, rows) = parse_neo4j_cypher_response(&ok_body).unwrap();
        assert_eq!(nodes.len(), 2);
        assert_eq!(nodes[0].display_label, "Alice");
        assert_eq!(edges.len(), 1);
        assert_eq!(edges[0].relation_type, "USES");
        assert_eq!(cols, vec!["a", "r", "b"]);
        assert_eq!(rows.len(), 1);

        let err_body = json!({
            "results": [],
            "errors": [{ "code": "Neo.ClientError.Statement.SyntaxError", "message": "Invalid input" }]
        });
        assert!(parse_neo4j_cypher_response(&err_body).is_err());
    }

    #[test]
    fn test_parse_nebulagraph_response_vertex_edge_and_path() {
        let body = json!({
            "errors": [{ "code": 0 }],
            "results": [{
                "columns": ["v", "e"],
                "data": [{
                    "meta": [{ "kind": "vertex" }, { "kind": "edge" }],
                    "row": [
                        { "vid": "player100", "tags": { "player": { "name": "Tim Duncan", "age": 42 } } },
                        { "src": "player100", "dst": "team204", "name": "serve", "ranking": 0, "props": { "start_year": 1997 } }
                    ]
                }]
            }]
        });
        let (nodes, edges, cols, rows) = parse_nebulagraph_response(&body).unwrap();
        assert_eq!(cols, vec!["v", "e"]);
        assert_eq!(rows.len(), 1);
        assert_eq!(nodes.len(), 2);
        assert_eq!(edges.len(), 1);
        assert_eq!(edges[0].relation_type, "serve");
        assert!(nodes.iter().any(|n| n.display_label == "Tim Duncan"));
    }

    #[tokio::test]
    async fn test_graph_ops_ssrf_blocks_private_endpoints() {
        let dir = std::env::temp_dir().join(format!("pacer_graph_ssrf_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        for (mode, url) in [
            ("neo4j_cypher", "http://127.0.0.1:7474"),
            ("nebulagraph_ngql", "http://10.0.0.8:8080/api/db/exec"),
        ] {
            let err = graph_and_clickhouse_ops(
                &state,
                GraphAndClickhouseRequestDto {
                    mode: mode.to_string(),
                    profile_id: None,
                    db_name: None,
                    endpoint_url: Some(url.to_string()),
                    username: Some("neo4j".to_string()),
                    password: Some("SUPER_GRAPH_SECRET".to_string()),
                    query_text: Some("MATCH (n) RETURN n".to_string()),
                    limit: Some(10),
                },
            )
            .await
            .expect_err("private graph endpoint must be blocked by SSRF policy");
            assert!(err.contains("SSRF") || err.contains("禁止"));
            assert!(!err.contains("SUPER_GRAPH_SECRET"));
        }

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_extract_clickhouse_mv_edges_explicit_and_inner_targets() {
        let mut r1 = BTreeMap::new();
        r1.insert("database".to_string(), json!("analytics"));
        r1.insert("name".to_string(), json!("mv_orders_hourly"));
        r1.insert("engine".to_string(), json!("MaterializedView"));
        r1.insert(
            "create_table_query".to_string(),
            json!("CREATE MATERIALIZED VIEW analytics.mv_orders_hourly TO analytics.orders_hourly_agg AS SELECT toStartOfHour(ts), sum(amount) FROM analytics.raw_orders GROUP BY 1"),
        );

        let mut r2 = BTreeMap::new();
        r2.insert("database".to_string(), json!("analytics"));
        r2.insert("name".to_string(), json!("mv_inner_rollup"));
        r2.insert("engine".to_string(), json!("MaterializedView"));
        r2.insert(
            "create_table_query".to_string(),
            json!("CREATE MATERIALIZED VIEW analytics.mv_inner_rollup ENGINE = SummingMergeTree() AS SELECT user_id, count() FROM analytics.orders_hourly_agg GROUP BY 1"),
        );

        let edges = extract_clickhouse_mv_edges(&[r1, r2]);
        assert_eq!(edges.len(), 2);
        assert_eq!(edges[0].source_table, "analytics.raw_orders");
        assert_eq!(edges[0].view_name, "analytics.mv_orders_hourly");
        assert_eq!(edges[0].target_table, "analytics.orders_hourly_agg");
        assert_eq!(edges[1].source_table, "analytics.orders_hourly_agg");
        assert_eq!(edges[1].target_table, "analytics..inner.mv_inner_rollup");
    }

    #[test]
    fn test_column_lineage_join_expressions_and_aggregates() {
        let res = analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: "SELECT c.full_name AS customer_name, \
                         SUM(o.unit_price * o.qty) AS gross_revenue, \
                         o.unit_price + o.tax_amount AS line_total \
                  FROM orders o \
                  JOIN customers c ON o.customer_id = c.id \
                  GROUP BY c.full_name, o.unit_price, o.tax_amount"
                .to_string(),
            dialect: Some("postgres".to_string()),
            target_object_name: Some("sales_report".to_string()),
            dropped_or_altered_column: Some("orders.unit_price".to_string()),
        })
        .unwrap();

        assert!(res.referenced_tables.contains(&"orders".to_string()));
        assert!(res.referenced_tables.contains(&"customers".to_string()));
        assert!(res.edges.iter().any(|e| e.source_table == "customers"
            && e.source_column == "full_name"
            && e.target_column == "customer_name"
            && e.relation_kind == "direct"));
        assert!(res.edges.iter().any(|e| e.source_table == "orders"
            && e.source_column == "unit_price"
            && e.target_column == "gross_revenue"
            && e.relation_kind == "aggregate"));
        assert!(res.edges.iter().any(|e| e.source_table == "orders"
            && e.source_column == "tax_amount"
            && e.target_column == "line_total"
            && e.relation_kind == "expression"));
        assert!(res
            .impacted_outputs
            .contains(&"sales_report.gross_revenue".to_string()));
        assert!(res
            .impacted_outputs
            .contains(&"sales_report.line_total".to_string()));
        assert!(!res
            .impacted_outputs
            .contains(&"sales_report.customer_name".to_string()));
    }

    #[test]
    fn test_column_lineage_multi_cte_transitive_blast_radius() {
        let sql = "\
            WITH base_orders AS (
                SELECT o.id, o.customer_id, o.discount_rate * o.amount AS net_amount
                FROM raw_orders o
            ),
            customer_totals AS (
                SELECT b.customer_id, SUM(b.net_amount) AS lifetime_value
                FROM base_orders b
                GROUP BY b.customer_id
            )
            SELECT ct.customer_id, ct.lifetime_value AS ltv_usd
            FROM customer_totals ct;";
        let res = analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: sql.to_string(),
            dialect: Some("mysql".to_string()),
            target_object_name: Some("vip_dashboard".to_string()),
            dropped_or_altered_column: Some("raw_orders.discount_rate".to_string()),
        })
        .unwrap();

        assert_eq!(res.referenced_tables, vec!["raw_orders"]);
        assert!(res
            .impacted_outputs
            .contains(&"base_orders.net_amount".to_string()));
        assert!(res
            .impacted_outputs
            .contains(&"customer_totals.lifetime_value".to_string()));
        assert!(res
            .impacted_outputs
            .contains(&"vip_dashboard.ltv_usd".to_string()));
    }

    #[test]
    fn test_column_lineage_create_view_insert_select_and_ctas() {
        let sql = "\
            CREATE VIEW v_active_users AS
            SELECT u.id AS user_id, LOWER(u.email) AS norm_email
            FROM users u;
            INSERT INTO audit_emails (uid, email_copy)
            SELECT user_id, norm_email FROM v_active_users;";
        let res = analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: sql.to_string(),
            dialect: Some("postgres".to_string()),
            target_object_name: None,
            dropped_or_altered_column: Some("users.email".to_string()),
        })
        .unwrap();

        assert!(res
            .impacted_outputs
            .contains(&"v_active_users.norm_email".to_string()));
        assert!(res
            .impacted_outputs
            .contains(&"audit_emails.email_copy".to_string()));
        assert!(!res
            .impacted_outputs
            .contains(&"audit_emails.uid".to_string()));
    }

    #[test]
    fn test_column_lineage_wildcard_union_and_alter_table_drop_column() {
        let sql = "\
            CREATE VIEW v_all_items AS
            SELECT a.* FROM items_a a
            UNION ALL
            SELECT b.* FROM items_b b;
            ALTER TABLE items_a DROP COLUMN legacy_sku;";
        let res = analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: sql.to_string(),
            dialect: Some("postgres".to_string()),
            target_object_name: None,
            dropped_or_altered_column: None,
        })
        .unwrap();

        assert!(res.warnings.iter().any(|w| w.contains("通配符")));
        assert!(res.warnings.iter().any(|w| w.contains("DROP COLUMN legacy_sku")));
        assert!(res
            .impacted_outputs
            .contains(&"v_all_items.*".to_string()));
    }

    #[test]
    fn test_column_lineage_empty_and_invalid_sql_error() {
        assert!(analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: "   ".to_string(),
            dialect: None,
            target_object_name: None,
            dropped_or_altered_column: None,
        })
        .is_err());

        assert!(analyze_column_lineage_local(LocalColumnLineageRequestDto {
            sql: "SELECT FROM WHERE ???".to_string(),
            dialect: None,
            target_object_name: None,
            dropped_or_altered_column: None,
        })
        .is_err());
    }

    #[tokio::test]
    async fn test_tray_resident_policy_persistence_and_status() {
        let dir = std::env::temp_dir().join(format!("pacer_tray_pol_{}", Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();
        let state = AppState::new(dir.clone(), true);

        sync_tray_runtime_flags(true, true);
        let enabled = set_tray_resident_policy(&state, true).await.unwrap();
        assert!(enabled.tray_initialized);
        assert!(enabled.keep_in_tray_enabled);
        assert!(enabled.platform_supported);
        assert!(dir.join(TRAY_POLICY_FILE).is_file());

        // Reset atomic and verify reload from persisted tray_policy.json
        KEEP_IN_TRAY.store(false, Ordering::Release);
        let loaded = get_tray_resident_status(&state).await.unwrap();
        assert!(loaded.keep_in_tray_enabled);

        let disabled = set_tray_resident_policy(&state, false).await.unwrap();
        assert!(!disabled.keep_in_tray_enabled);
        sync_tray_runtime_flags(false, false);

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn test_nextgen_dto_camelcase_wire_contracts_match_ipc_ts() {
        let vec_req: VectorSemanticExploreRequestDto = serde_json::from_value(json!({
            "mode": "pca_projection",
            "profileId": "p1",
            "dbName": "main",
            "tableName": "docs",
            "vectorColumn": "emb",
            "hnswM": 16,
            "hnswEfConstruction": 128,
            "ivfLists": 64,
            "topK": 10
        }))
        .unwrap();
        assert_eq!(vec_req.hnsw_m, Some(16));
        assert_eq!(vec_req.top_k, Some(10));

        let tun_req: CloudTunnelRequestDto = serde_json::from_value(json!({
            "action": "start_ssh_jump_chain",
            "targetHost": "10.1.1.5",
            "targetPort": 5432,
            "hops": [{
                "host": "bastion.corp",
                "port": 22,
                "username": "ops",
                "authKind": "private_key",
                "privateKeyPath": "/keys/id_ed25519"
            }]
        }))
        .unwrap();
        assert_eq!(tun_req.target_port, Some(5432));
        assert_eq!(tun_req.hops.unwrap()[0].auth_kind, "private_key");

        let dbg_req: RoutineDebugSessionActionRequestDto = serde_json::from_value(json!({
            "action": "set_variable",
            "sessionId": "dbg-1",
            "dryRunRollback": true,
            "variableName": "v_cnt",
            "variableValue": "42"
        }))
        .unwrap();
        assert_eq!(dbg_req.variable_name.as_deref(), Some("v_cnt"));

        let tray_dto = TrayResidentStatusDto {
            tray_initialized: true,
            keep_in_tray_enabled: true,
            platform_supported: true,
            summary: "ok".to_string(),
        };
        let tray_json = serde_json::to_value(&tray_dto).unwrap();
        assert_eq!(tray_json["trayInitialized"], json!(true));
        assert_eq!(tray_json["keepInTrayEnabled"], json!(true));
        assert_eq!(tray_json["platformSupported"], json!(true));
    }

    #[test]
    fn test_vector_distance_metrics_cosine_l2_and_ip() {
        let a = [1.0f32, 0.0];
        let b = [0.0f32, 1.0];
        let c = [2.0f32, 0.0];
        assert!((compute_vector_distance(&a, &c, "cosine") - 0.0).abs() < 1e-6);
        assert!((compute_vector_distance(&a, &b, "cosine") - 1.0).abs() < 1e-6);
        assert!((compute_vector_distance(&a, &b, "l2") - 2.0f64.sqrt()).abs() < 1e-6);
        assert!((compute_vector_distance(&a, &c, "ip") - (-2.0)).abs() < 1e-6);
    }

    #[test]
    fn test_build_paginated_select_sql_dialects() {
        let pg = build_paginated_select_sql(&DbEngineType::PostgreSql, "\"orders\"", Some("id"), 20, 10);
        assert!(pg.contains("ORDER BY \"id\" ASC LIMIT 10 OFFSET 20"));

        let mssql = build_paginated_select_sql(&DbEngineType::SqlServer, "[orders]", None, 50, 25);
        assert!(mssql.contains("OFFSET 50 ROWS FETCH NEXT 25 ROWS ONLY"));
    }
}
