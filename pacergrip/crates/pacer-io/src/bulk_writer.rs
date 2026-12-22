use std::fs::File;
use std::io::BufWriter;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::Value;

pub const PROGRESS_THROTTLE_MS: u64 = 100;

/// Error handling mode for chunked bulk imports.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "PascalCase")]
pub enum ImportErrorStrategy {
    /// Roll back current batch and immediately abort on the first failure (default).
    #[default]
    AbortOnError,
    /// Isolate failing rows when a batch fails, export them to `_errors.csv`, and keep going.
    SkipAndCollect,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum IoDirection {
    Import,
    Export,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum IoJobState {
    Running,
    Completed,
    Failed,
    Cancelled,
}

/// Throttled (`100ms`) progress event payload emitted on `io:progress`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct IoProgressEvent {
    pub job_id: String,
    pub direction: IoDirection,
    pub rows_processed: usize,
    pub bytes_processed: u64,
    pub rows_per_sec: f64,
    pub error_count: usize,
    pub state: IoJobState,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub message: Option<String>,
}

/// Final outcome of a streaming bulk import job.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BulkImportOutcome {
    pub job_id: String,
    pub rows_processed: usize,
    pub rows_inserted: usize,
    pub error_count: usize,
    pub errors_csv_path: Option<String>,
    pub state: IoJobState,
    pub duration_ms: u64,
    pub message: String,
}

/// Target sink abstraction for chunked transactional database inserts.
#[async_trait]
pub trait BulkBatchSink: Send + Sync {
    /// Inserts an entire batch atomically (wrapping in a transaction where supported).
    async fn insert_batch(&self, columns: &[String], rows: &[Vec<Value>]) -> Result<usize, String>;

    /// Inserts a single row (used by `SkipAndCollect` to isolate failing rows after a batch error).
    async fn insert_single(&self, columns: &[String], row: &[Value]) -> Result<(), String>;
}

/// Executes a chunked bulk import with batch transaction boundaries, cooperative cancellation,
/// `100ms` throttled progress reporting, and `SkipAndCollect` bad-row `_errors.csv` export.
#[allow(clippy::too_many_arguments)]
pub async fn execute_bulk_import<F>(
    job_id: String,
    columns: Vec<String>,
    rows: Vec<(usize, Vec<Value>)>,
    total_bytes: u64,
    batch_size: usize,
    strategy: ImportErrorStrategy,
    errors_csv_target: Option<PathBuf>,
    cancel_flag: Arc<AtomicBool>,
    sink: &dyn BulkBatchSink,
    mut on_progress: F,
) -> BulkImportOutcome
where
    F: FnMut(IoProgressEvent),
{
    let started = Instant::now();
    let mut last_emit = Instant::now() - Duration::from_millis(PROGRESS_THROTTLE_MS * 2);
    let eff_batch = batch_size.clamp(1, 2_000);
    let total_rows = rows.len().max(1);

    let mut rows_processed = 0usize;
    let mut rows_inserted = 0usize;
    let mut error_count = 0usize;
    let mut error_writer: Option<csv::Writer<BufWriter<File>>> = None;
    let mut created_errors_path: Option<String> = None;

    for chunk in rows.chunks(eff_batch) {
        if cancel_flag.load(Ordering::Acquire) {
            if let Some(mut w) = error_writer.take() {
                let _ = w.flush();
            }
            let elapsed = started.elapsed().as_secs_f64().max(0.001);
            let ev = IoProgressEvent {
                job_id: job_id.clone(),
                direction: IoDirection::Import,
                rows_processed,
                bytes_processed: (total_bytes * rows_processed as u64) / total_rows as u64,
                rows_per_sec: (rows_processed as f64) / elapsed,
                error_count,
                state: IoJobState::Cancelled,
                message: Some("导入任务已由用户取消".to_string()),
            };
            on_progress(ev);
            return BulkImportOutcome {
                job_id,
                rows_processed,
                rows_inserted,
                error_count,
                errors_csv_path: created_errors_path,
                state: IoJobState::Cancelled,
                duration_ms: started.elapsed().as_millis() as u64,
                message: "导入任务已取消".to_string(),
            };
        }

        let batch_values: Vec<Vec<Value>> = chunk.iter().map(|(_, v)| v.clone()).collect();
        match sink.insert_batch(&columns, &batch_values).await {
            Ok(inserted) => {
                rows_inserted += inserted;
                rows_processed += chunk.len();
            }
            Err(batch_err) => match strategy {
                ImportErrorStrategy::AbortOnError => {
                    let elapsed = started.elapsed().as_secs_f64().max(0.001);
                    let msg = format!("批量写入失败并已回滚当前批次: {batch_err}");
                    on_progress(IoProgressEvent {
                        job_id: job_id.clone(),
                        direction: IoDirection::Import,
                        rows_processed,
                        bytes_processed: (total_bytes * rows_processed as u64) / total_rows as u64,
                        rows_per_sec: (rows_processed as f64) / elapsed,
                        error_count: error_count + 1,
                        state: IoJobState::Failed,
                        message: Some(msg.clone()),
                    });
                    return BulkImportOutcome {
                        job_id,
                        rows_processed,
                        rows_inserted,
                        error_count: error_count + 1,
                        errors_csv_path: None,
                        state: IoJobState::Failed,
                        duration_ms: started.elapsed().as_millis() as u64,
                        message: msg,
                    };
                }
                ImportErrorStrategy::SkipAndCollect => {
                    for (orig_row_no, row_vals) in chunk {
                        if cancel_flag.load(Ordering::Acquire) {
                            break;
                        }
                        rows_processed += 1;
                        match sink.insert_single(&columns, row_vals).await {
                            Ok(()) => {
                                rows_inserted += 1;
                            }
                            Err(row_err) => {
                                error_count += 1;
                                if let Some(ref target_path) = errors_csv_target {
                                    if error_writer.is_none() {
                                        if let Ok(w) = open_error_csv_writer(target_path, &columns)
                                        {
                                            error_writer = Some(w);
                                            created_errors_path =
                                                Some(target_path.to_string_lossy().into_owned());
                                        }
                                    }
                                    if let Some(ref mut w) = error_writer {
                                        let mut rec = Vec::with_capacity(columns.len() + 2);
                                        rec.push(orig_row_no.to_string());
                                        rec.push(row_err);
                                        for val in row_vals {
                                            rec.push(crate::csv_io::json_val_to_csv_cell(val));
                                        }
                                        let _ = w.write_record(&rec);
                                    }
                                }
                            }
                        }
                    }
                }
            },
        }

        if last_emit.elapsed() >= Duration::from_millis(PROGRESS_THROTTLE_MS) {
            last_emit = Instant::now();
            let elapsed = started.elapsed().as_secs_f64().max(0.001);
            on_progress(IoProgressEvent {
                job_id: job_id.clone(),
                direction: IoDirection::Import,
                rows_processed,
                bytes_processed: (total_bytes * rows_processed as u64) / total_rows as u64,
                rows_per_sec: (rows_processed as f64) / elapsed,
                error_count,
                state: IoJobState::Running,
                message: None,
            });
        }
    }

    if let Some(mut w) = error_writer.take() {
        let _ = w.flush();
    }

    let elapsed = started.elapsed().as_secs_f64().max(0.001);
    let summary = if error_count > 0 {
        format!("导入完成：成功 {rows_inserted} 行，跳过错误 {error_count} 行")
    } else {
        format!("导入完成：成功写入 {rows_inserted} 行")
    };
    on_progress(IoProgressEvent {
        job_id: job_id.clone(),
        direction: IoDirection::Import,
        rows_processed,
        bytes_processed: total_bytes,
        rows_per_sec: (rows_processed as f64) / elapsed,
        error_count,
        state: IoJobState::Completed,
        message: Some(summary.clone()),
    });

    BulkImportOutcome {
        job_id,
        rows_processed,
        rows_inserted,
        error_count,
        errors_csv_path: created_errors_path,
        state: IoJobState::Completed,
        duration_ms: started.elapsed().as_millis() as u64,
        message: summary,
    }
}

fn open_error_csv_writer(
    path: &Path,
    columns: &[String],
) -> anyhow::Result<csv::Writer<BufWriter<File>>> {
    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent)?;
        }
    }
    let file = File::create(path)?;
    let mut bw = BufWriter::with_capacity(32 * 1024, file);
    use std::io::Write as _;
    bw.write_all(&[0xEF, 0xBB, 0xBF])?;
    let mut w = csv::WriterBuilder::new().from_writer(bw);
    let mut header = Vec::with_capacity(columns.len() + 2);
    header.push("_row_number".to_string());
    header.push("_error_reason".to_string());
    header.extend(columns.iter().cloned());
    w.write_record(&header)?;
    Ok(w)
}

/// Computes the `_errors.csv` sibling path for a given import source path.
pub fn derive_errors_csv_path(source_path: &Path, fallback_dir: &Path) -> PathBuf {
    let stem = source_path
        .file_stem()
        .and_then(|s| s.to_str())
        .filter(|s| !s.is_empty())
        .unwrap_or("import");
    let fname = format!("{stem}_errors.csv");
    fallback_dir.join(fname)
}
