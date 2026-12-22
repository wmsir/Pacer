pub mod bulk_writer;
pub mod csv_io;
pub mod infer;
pub mod json_io;
pub mod parquet_io;
pub mod xlsx_io;

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, RwLock};

use serde::{Deserialize, Serialize};
use serde_json::Value;

pub use bulk_writer::{
    derive_errors_csv_path, execute_bulk_import, BulkBatchSink, BulkImportOutcome,
    ImportErrorStrategy, IoDirection, IoJobState, IoProgressEvent, PROGRESS_THROTTLE_MS,
};
pub use csv_io::{detect_csv_encoding, stream_read_csv, StreamingCsvWriter};
pub use infer::{
    infer_schema, map_logical_type_to_dialect, ImportWarning, InferredColumn, LogicalType,
    INFER_SAMPLE_ROWS, PREVIEW_SAMPLE_ROWS,
};
pub use json_io::{stream_read_json, StreamingJsonWriter};
pub use parquet_io::{stream_read_parquet, StreamingParquetWriter, PARQUET_BATCH_SIZE};
pub use xlsx_io::{list_xlsx_sheets, stream_read_xlsx, StreamingXlsxFileWriter, XlsxReadSummary};

/// Indexed streaming row tuple `(1-based row_number, cell values)`.
pub type IndexedRow = (usize, Vec<Value>);
/// Result of reading all rows from a supported import file: `(headers, rows, file_bytes)`.
pub type ReadRowsOutcome = (Vec<String>, Vec<IndexedRow>, u64);

/// Supported streaming import/export formats.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum IoFormat {
    Csv,
    Xlsx,
    Json,
    Parquet,
}

impl IoFormat {
    pub fn from_extension(path: &Path) -> Option<Self> {
        let ext = path.extension()?.to_str()?.to_ascii_lowercase();
        match ext.as_str() {
            "csv" | "tsv" => Some(Self::Csv),
            "xlsx" | "xls" | "ods" => Some(Self::Xlsx),
            "json" | "ndjson" | "jsonl" => Some(Self::Json),
            "parquet" | "pq" => Some(Self::Parquet),
            _ => None,
        }
    }

    pub fn extension(self) -> &'static str {
        match self {
            Self::Csv => "csv",
            Self::Xlsx => "xlsx",
            Self::Json => "json",
            Self::Parquet => "parquet",
        }
    }
}

/// Pre-import inspection payload returned to the UI wizard (up to 50 preview rows + 1,000-row inference).
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportPreview {
    pub file_path: String,
    pub format: IoFormat,
    pub detected_encoding: String,
    pub available_sheets: Vec<String>,
    pub active_sheet: Option<String>,
    pub total_sampled_rows: usize,
    pub file_bytes: u64,
    pub columns: Vec<InferredColumn>,
    pub preview_rows: Vec<Vec<Value>>,
    pub warnings: Vec<ImportWarning>,
}

/// Column mapping rule supplied when launching an import job.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportColumnMapping {
    pub source_column: String,
    pub target_column: String,
    pub target_sql_type: Option<String>,
}

/// Request payload for `io_start_import`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportStartRequest {
    pub connection_id: String,
    pub database: Option<String>,
    pub table: String,
    pub file_path: String,
    pub format: IoFormat,
    pub sheet_name: Option<String>,
    #[serde(default = "default_true")]
    pub has_headers: bool,
    pub delimiter: Option<String>,
    #[serde(default)]
    pub mappings: Vec<ImportColumnMapping>,
    #[serde(default = "default_batch_size")]
    pub batch_size: usize,
    #[serde(default)]
    pub error_strategy: ImportErrorStrategy,
}

/// Request payload for `io_start_export`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ExportStartRequest {
    pub connection_id: String,
    pub database: Option<String>,
    pub sql: String,
    pub file_path: String,
    pub format: IoFormat,
    #[serde(default)]
    pub ndjson: bool,
    pub sheet_name: Option<String>,
    pub max_rows: Option<u32>,
}

fn default_true() -> bool {
    true
}

fn default_batch_size() -> usize {
    500
}

/// Reads up to 1,000 rows from `file_path`, runs logical type inference & target dialect mapping,
/// and returns the first 50 rows plus any data-quality warnings.
pub fn preview_import_file(
    file_path: &Path,
    format: IoFormat,
    dialect: &str,
    sheet_name: Option<&str>,
    has_headers: bool,
) -> anyhow::Result<ImportPreview> {
    let mut sampled_rows: Vec<Vec<Value>> = Vec::with_capacity(INFER_SAMPLE_ROWS);
    let mut detected_encoding = "UTF-8".to_string();
    let mut available_sheets = Vec::new();
    let mut active_sheet = None;

    let (headers, file_bytes) = match format {
        IoFormat::Csv => {
            let (cols, enc, _cnt, bytes) =
                stream_read_csv(file_path, None, has_headers, Some(INFER_SAMPLE_ROWS), |_n, row| {
                    sampled_rows.push(row);
                    Ok(true)
                })?;
            detected_encoding = enc;
            (cols, bytes)
        }
        IoFormat::Xlsx => {
            let summary = stream_read_xlsx(
                file_path,
                sheet_name,
                has_headers,
                Some(INFER_SAMPLE_ROWS),
                |_n, row| {
                    sampled_rows.push(row);
                    Ok(true)
                },
            )?;
            available_sheets = summary.sheets;
            active_sheet = Some(summary.active_sheet);
            (summary.headers, summary.file_bytes)
        }
        IoFormat::Json => {
            let (cols, _cnt, bytes) =
                stream_read_json(file_path, Some(INFER_SAMPLE_ROWS), |_n, row| {
                    sampled_rows.push(row);
                    Ok(true)
                })?;
            (cols, bytes)
        }
        IoFormat::Parquet => {
            let (cols, _cnt, bytes) =
                stream_read_parquet(file_path, Some(INFER_SAMPLE_ROWS), |_n, row| {
                    sampled_rows.push(row);
                    Ok(true)
                })?;
            detected_encoding = "BINARY/PARQUET".to_string();
            (cols, bytes)
        }
    };

    let (columns, warnings) = infer_schema(&headers, &sampled_rows, dialect);
    let total_sampled_rows = sampled_rows.len();
    let preview_rows: Vec<Vec<Value>> = sampled_rows.into_iter().take(PREVIEW_SAMPLE_ROWS).collect();

    Ok(ImportPreview {
        file_path: file_path.to_string_lossy().into_owned(),
        format,
        detected_encoding,
        available_sheets,
        active_sheet,
        total_sampled_rows,
        file_bytes,
        columns,
        preview_rows,
        warnings,
    })
}

/// Reads all rows from a supported import file (with cooperative cancellation).
pub fn read_all_rows_cancellable(
    file_path: &Path,
    format: IoFormat,
    sheet_name: Option<&str>,
    has_headers: bool,
    delimiter: Option<u8>,
    cancel_flag: &AtomicBool,
) -> anyhow::Result<ReadRowsOutcome> {
    let mut rows = Vec::new();
    let (headers, file_bytes) = match format {
        IoFormat::Csv => {
            let (cols, _enc, _cnt, bytes) =
                stream_read_csv(file_path, delimiter, has_headers, None, |row_no, row| {
                    if cancel_flag.load(Ordering::Acquire) {
                        return Ok(false);
                    }
                    rows.push((row_no, row));
                    Ok(true)
                })?;
            (cols, bytes)
        }
        IoFormat::Xlsx => {
            let summary =
                stream_read_xlsx(file_path, sheet_name, has_headers, None, |row_no, row| {
                    if cancel_flag.load(Ordering::Acquire) {
                        return Ok(false);
                    }
                    rows.push((row_no, row));
                    Ok(true)
                })?;
            (summary.headers, summary.file_bytes)
        }
        IoFormat::Json => {
            let (cols, _cnt, bytes) = stream_read_json(file_path, None, |row_no, row| {
                if cancel_flag.load(Ordering::Acquire) {
                    return Ok(false);
                }
                rows.push((row_no, row));
                Ok(true)
            })?;
            (cols, bytes)
        }
        IoFormat::Parquet => {
            let (cols, _cnt, bytes) = stream_read_parquet(file_path, None, |row_no, row| {
                if cancel_flag.load(Ordering::Acquire) {
                    return Ok(false);
                }
                rows.push((row_no, row));
                Ok(true)
            })?;
            (cols, bytes)
        }
    };
    Ok((headers, rows, file_bytes))
}

/// Format-polymorphic streaming writer for CSV / XLSX / JSON(NDJSON) / Parquet exports.
pub enum StreamingExportWriter {
    Csv(StreamingCsvWriter),
    Xlsx(Box<StreamingXlsxFileWriter>),
    Json(StreamingJsonWriter),
    Parquet(StreamingParquetWriter),
}

impl StreamingExportWriter {
    pub fn create(
        path: &Path,
        format: IoFormat,
        sheet_name: Option<&str>,
        ndjson: bool,
    ) -> anyhow::Result<Self> {
        match format {
            IoFormat::Csv => Ok(Self::Csv(StreamingCsvWriter::create(path, true)?)),
            IoFormat::Xlsx => Ok(Self::Xlsx(Box::new(StreamingXlsxFileWriter::create(
                path,
                sheet_name.unwrap_or("Export"),
            )?))),
            IoFormat::Json => Ok(Self::Json(StreamingJsonWriter::create(path, ndjson)?)),
            IoFormat::Parquet => Ok(Self::Parquet(StreamingParquetWriter::create(path)?)),
        }
    }

    pub fn write_header(&mut self, columns: &[String]) -> anyhow::Result<()> {
        match self {
            Self::Csv(w) => w.write_header(columns),
            Self::Xlsx(w) => w.write_header(columns),
            Self::Json(w) => {
                w.set_columns(columns);
                Ok(())
            }
            Self::Parquet(w) => {
                w.set_columns(columns);
                Ok(())
            }
        }
    }

    pub fn write_row(&mut self, row: Vec<Value>) -> anyhow::Result<()> {
        match self {
            Self::Csv(w) => w.write_row(&row),
            Self::Xlsx(w) => w.write_row(&row),
            Self::Json(w) => w.write_row(&row),
            Self::Parquet(w) => w.write_row(row),
        }
    }

    pub fn finish(self) -> anyhow::Result<usize> {
        match self {
            Self::Csv(w) => w.finish(),
            Self::Xlsx(w) => w.finish(),
            Self::Json(w) => w.finish(),
            Self::Parquet(w) => w.finish(),
        }
    }
}

/// Tracks active streaming import/export jobs and allows immediate cooperative cancellation.
#[derive(Default)]
pub struct IoJobManager {
    jobs: RwLock<HashMap<String, Arc<AtomicBool>>>,
}

impl IoJobManager {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register_job(&self, job_id: &str) -> Arc<AtomicBool> {
        let flag = Arc::new(AtomicBool::new(false));
        if let Ok(mut guard) = self.jobs.write() {
            guard.insert(job_id.to_string(), Arc::clone(&flag));
        }
        flag
    }

    pub fn cancel_job(&self, job_id: &str) -> bool {
        if let Ok(guard) = self.jobs.read() {
            if let Some(flag) = guard.get(job_id) {
                flag.store(true, Ordering::Release);
                return true;
            }
        }
        false
    }

    pub fn finish_job(&self, job_id: &str) {
        if let Ok(mut guard) = self.jobs.write() {
            guard.remove(job_id);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use encoding_rs::GBK;
    use serde_json::json;

    struct FailingRowSink {
        bad_id: i64,
    }

    #[async_trait::async_trait]
    impl BulkBatchSink for FailingRowSink {
        async fn insert_batch(
            &self,
            _columns: &[String],
            rows: &[Vec<Value>],
        ) -> Result<usize, String> {
            for r in rows {
                if r.first().and_then(Value::as_i64) == Some(self.bad_id) {
                    return Err("duplicate key constraint".to_string());
                }
            }
            Ok(rows.len())
        }

        async fn insert_single(&self, _columns: &[String], row: &[Value]) -> Result<(), String> {
            if row.first().and_then(Value::as_i64) == Some(self.bad_id) {
                return Err(format!("row id={} violated unique constraint", self.bad_id));
            }
            Ok(())
        }
    }

    #[tokio::test]
    async fn test_four_formats_roundtrip_gbk_csv_xlsx_ndjson_parquet_and_skip_collect() {
        let dir = std::env::temp_dir().join(format!("pacer_io_test_{}", uuid::Uuid::new_v4()));
        std::fs::create_dir_all(&dir).unwrap();

        // 1. GBK CSV encoding detection & preview inference
        let gbk_csv = dir.join("gbk_orders.csv");
        let (encoded, _, _) = GBK.encode("id,姓名,金额,创建时间\n1,张三,99.50,2026-01-02 10:00:00\n2,李四,120.00,2026-01-03 11:30:00\n");
        std::fs::write(&gbk_csv, encoded).unwrap();
        let pv = preview_import_file(&gbk_csv, IoFormat::Csv, "mysql", None, true).unwrap();
        assert_eq!(pv.total_sampled_rows, 2);
        assert_eq!(pv.columns[0].dialect_sql_type, "BIGINT");
        assert!(pv.columns[2].dialect_sql_type.starts_with("DECIMAL"));
        assert_eq!(pv.columns[3].dialect_sql_type, "DATETIME(6)");

        // 2. XLSX constant-memory write + calamine read
        let xlsx_path = dir.join("out.xlsx");
        let cols = vec!["id".to_string(), "name".to_string(), "active".to_string()];
        let mut xw = StreamingExportWriter::create(&xlsx_path, IoFormat::Xlsx, Some("Orders"), false).unwrap();
        xw.write_header(&cols).unwrap();
        xw.write_row(vec![json!(1), json!("Alice"), json!(true)]).unwrap();
        xw.write_row(vec![json!(2), json!("Bob"), json!(false)]).unwrap();
        assert_eq!(xw.finish().unwrap(), 2);
        let xpv = preview_import_file(&xlsx_path, IoFormat::Xlsx, "postgres", Some("Orders"), true).unwrap();
        assert_eq!(xpv.available_sheets, vec!["Orders".to_string()]);
        assert_eq!(xpv.total_sampled_rows, 2);
        assert_eq!(xpv.columns[2].dialect_sql_type, "BOOLEAN");

        // 3. NDJSON write + streaming read
        let ndjson_path = dir.join("out.ndjson");
        let mut jw = StreamingExportWriter::create(&ndjson_path, IoFormat::Json, None, true).unwrap();
        jw.write_header(&cols).unwrap();
        jw.write_row(vec![json!(10), json!("Carol"), json!(true)]).unwrap();
        jw.write_row(vec![json!(11), json!("Dave"), json!(false)]).unwrap();
        assert_eq!(jw.finish().unwrap(), 2);
        let jpv = preview_import_file(&ndjson_path, IoFormat::Json, "sqlite", None, true).unwrap();
        assert_eq!(jpv.total_sampled_rows, 2);

        // 4. Parquet (4,096 batch size, Snappy) write + read
        let pq_path = dir.join("out.parquet");
        let mut pw = StreamingExportWriter::create(&pq_path, IoFormat::Parquet, None, false).unwrap();
        pw.write_header(&cols).unwrap();
        for i in 0..5_000i64 {
            pw.write_row(vec![json!(i), json!(format!("u{i}")), json!(i % 2 == 0)]).unwrap();
        }
        assert_eq!(pw.finish().unwrap(), 5_000);
        let (pq_cols, pq_rows, _) =
            read_all_rows_cancellable(&pq_path, IoFormat::Parquet, None, true, None, &AtomicBool::new(false)).unwrap();
        assert_eq!(pq_cols, cols);
        assert_eq!(pq_rows.len(), 5_000);

        // 5. Bulk writer SkipAndCollect bad row CSV export
        let err_csv = dir.join("bulk_errors.csv");
        let sink = FailingRowSink { bad_id: 2 };
        let input_rows = vec![
            (1, vec![json!(1), json!("ok1")]),
            (2, vec![json!(2), json!("bad2")]),
            (3, vec![json!(3), json!("ok3")]),
        ];
        let mut events = Vec::new();
        let outcome = execute_bulk_import(
            "job-1".to_string(),
            vec!["id".to_string(), "name".to_string()],
            input_rows,
            100,
            10,
            ImportErrorStrategy::SkipAndCollect,
            Some(err_csv.clone()),
            Arc::new(AtomicBool::new(false)),
            &sink,
            |ev| events.push(ev),
        )
        .await;
        assert_eq!(outcome.rows_inserted, 2);
        assert_eq!(outcome.error_count, 1);
        assert!(err_csv.is_file());
        let err_text = std::fs::read_to_string(&err_csv).unwrap();
        assert!(err_text.contains("bad2"));
        assert!(events.last().is_some_and(|e| e.state == IoJobState::Completed));

        let _ = std::fs::remove_dir_all(&dir);
    }
}
