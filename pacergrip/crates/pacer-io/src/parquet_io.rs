use std::fs::File;
use std::path::Path;
use std::sync::Arc;

use arrow::array::{
    Array, ArrayRef, BooleanArray, BooleanBuilder, Float32Array, Float64Array, Float64Builder,
    Int16Array, Int32Array, Int64Array, Int64Builder, Int8Array, LargeStringArray, StringArray,
    StringBuilder, UInt16Array, UInt32Array, UInt64Array, UInt8Array,
};
use arrow::datatypes::{DataType, Field, Schema};
use arrow::record_batch::RecordBatch;
use parquet::arrow::arrow_reader::ParquetRecordBatchReaderBuilder;
use parquet::arrow::ArrowWriter;
use parquet::basic::Compression;
use parquet::file::properties::WriterProperties;
use serde_json::{Number, Value};

/// Standard Arrow RecordBatch size for Parquet streaming read/write.
pub const PARQUET_BATCH_SIZE: usize = 4_096;

/// Streams a Parquet file in `4,096`-row Arrow `RecordBatch` chunks.
pub fn stream_read_parquet<F>(
    path: &Path,
    max_rows: Option<usize>,
    mut on_row: F,
) -> anyhow::Result<(Vec<String>, usize, u64)>
where
    F: FnMut(usize, Vec<Value>) -> anyhow::Result<bool>,
{
    let file_len = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let file = File::open(path)?;
    let builder = ParquetRecordBatchReaderBuilder::try_new(file)?;
    let schema = builder.schema().clone();
    let columns: Vec<String> = schema.fields().iter().map(|f| f.name().clone()).collect();
    let reader = builder.with_batch_size(PARQUET_BATCH_SIZE).build()?;

    let mut count = 0usize;
    'batches: for batch_res in reader {
        let batch = batch_res?;
        let num_rows = batch.num_rows();
        let num_cols = batch.num_columns();
        for row_idx in 0..num_rows {
            let mut row = Vec::with_capacity(num_cols);
            for col_idx in 0..num_cols {
                let col_arr = batch.column(col_idx);
                row.push(arrow_value_to_json(col_arr.as_ref(), row_idx));
            }
            count += 1;
            let keep_going = on_row(count, row)?;
            if !keep_going {
                break 'batches;
            }
            if let Some(limit) = max_rows {
                if count >= limit {
                    break 'batches;
                }
            }
        }
    }

    Ok((columns, count, file_len))
}

fn arrow_value_to_json(array: &dyn Array, row: usize) -> Value {
    if array.is_null(row) {
        return Value::Null;
    }
    match array.data_type() {
        DataType::Boolean => array
            .as_any()
            .downcast_ref::<BooleanArray>()
            .map(|a| Value::Bool(a.value(row)))
            .unwrap_or(Value::Null),
        DataType::Int8 => array
            .as_any()
            .downcast_ref::<Int8Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::Int16 => array
            .as_any()
            .downcast_ref::<Int16Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::Int32 => array
            .as_any()
            .downcast_ref::<Int32Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::Int64 => array
            .as_any()
            .downcast_ref::<Int64Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::UInt8 => array
            .as_any()
            .downcast_ref::<UInt8Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::UInt16 => array
            .as_any()
            .downcast_ref::<UInt16Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::UInt32 => array
            .as_any()
            .downcast_ref::<UInt32Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::UInt64 => array
            .as_any()
            .downcast_ref::<UInt64Array>()
            .map(|a| Value::Number(Number::from(a.value(row))))
            .unwrap_or(Value::Null),
        DataType::Float32 => array
            .as_any()
            .downcast_ref::<Float32Array>()
            .and_then(|a| Number::from_f64(f64::from(a.value(row))).map(Value::Number))
            .unwrap_or(Value::Null),
        DataType::Float64 => array
            .as_any()
            .downcast_ref::<Float64Array>()
            .and_then(|a| Number::from_f64(a.value(row)).map(Value::Number))
            .unwrap_or(Value::Null),
        DataType::Utf8 => array
            .as_any()
            .downcast_ref::<StringArray>()
            .map(|a| Value::String(a.value(row).to_string()))
            .unwrap_or(Value::Null),
        DataType::LargeUtf8 => array
            .as_any()
            .downcast_ref::<LargeStringArray>()
            .map(|a| Value::String(a.value(row).to_string()))
            .unwrap_or(Value::Null),
        _ => arrow::util::display::array_value_to_string(array, row)
            .map(Value::String)
            .unwrap_or(Value::Null),
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ColKind {
    Bool,
    Int64,
    Float64,
    Utf8,
}

/// Chunked Arrow/Parquet writer flushing `4,096`-row `RecordBatch`es with Snappy compression.
pub struct StreamingParquetWriter {
    path: std::path::PathBuf,
    columns: Vec<String>,
    col_kinds: Vec<ColKind>,
    schema: Option<Arc<Schema>>,
    writer: Option<ArrowWriter<File>>,
    buffer: Vec<Vec<Value>>,
    rows_written: usize,
}

impl StreamingParquetWriter {
    pub fn create(path: &Path) -> anyhow::Result<Self> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        Ok(Self {
            path: path.to_path_buf(),
            columns: Vec::new(),
            col_kinds: Vec::new(),
            schema: None,
            writer: None,
            buffer: Vec::with_capacity(PARQUET_BATCH_SIZE),
            rows_written: 0,
        })
    }

    pub fn set_columns(&mut self, columns: &[String]) {
        if self.columns.is_empty() && !columns.is_empty() {
            self.columns = columns.to_vec();
        }
    }

    pub fn write_row(&mut self, row: Vec<Value>) -> anyhow::Result<()> {
        if self.columns.is_empty() {
            self.columns = (0..row.len()).map(|i| format!("col_{}", i + 1)).collect();
        }
        self.buffer.push(row);
        if self.buffer.len() >= PARQUET_BATCH_SIZE {
            self.flush_batch()?;
        }
        Ok(())
    }

    fn ensure_writer_initialized(&mut self) -> anyhow::Result<()> {
        if self.writer.is_some() {
            return Ok(());
        }
        let col_count = self.columns.len();
        let mut kinds = vec![None::<ColKind>; col_count];
        for row in &self.buffer {
            for (i, val) in row.iter().enumerate().take(col_count) {
                let k = match val {
                    Value::Null => continue,
                    Value::Bool(_) => ColKind::Bool,
                    Value::Number(n) if n.is_i64() => ColKind::Int64,
                    Value::Number(_) => ColKind::Float64,
                    _ => ColKind::Utf8,
                };
                kinds[i] = Some(match kinds[i] {
                    None => k,
                    Some(prev) if prev == k => prev,
                    Some(ColKind::Int64) if k == ColKind::Float64 => ColKind::Float64,
                    Some(ColKind::Float64) if k == ColKind::Int64 => ColKind::Float64,
                    _ => ColKind::Utf8,
                });
            }
        }
        self.col_kinds = kinds.into_iter().map(|k| k.unwrap_or(ColKind::Utf8)).collect();

        let fields: Vec<Field> = self
            .columns
            .iter()
            .zip(self.col_kinds.iter())
            .map(|(name, kind)| {
                let dt = match kind {
                    ColKind::Bool => DataType::Boolean,
                    ColKind::Int64 => DataType::Int64,
                    ColKind::Float64 => DataType::Float64,
                    ColKind::Utf8 => DataType::Utf8,
                };
                Field::new(name, dt, true)
            })
            .collect();
        let schema = Arc::new(Schema::new(fields));
        let file = File::create(&self.path)?;
        let props = WriterProperties::builder()
            .set_compression(Compression::SNAPPY)
            .build();
        let writer = ArrowWriter::try_new(file, Arc::clone(&schema), Some(props))?;
        self.schema = Some(schema);
        self.writer = Some(writer);
        Ok(())
    }

    fn flush_batch(&mut self) -> anyhow::Result<()> {
        if self.buffer.is_empty() {
            return Ok(());
        }
        self.ensure_writer_initialized()?;
        let schema = Arc::clone(self.schema.as_ref().expect("schema initialized"));
        let rows = std::mem::take(&mut self.buffer);
        let row_cnt = rows.len();

        let mut arrays: Vec<ArrayRef> = Vec::with_capacity(self.columns.len());
        for (c_idx, kind) in self.col_kinds.iter().enumerate() {
            let arr: ArrayRef = match kind {
                ColKind::Bool => {
                    let mut b = BooleanBuilder::with_capacity(row_cnt);
                    for r in &rows {
                        match r.get(c_idx) {
                            Some(Value::Bool(v)) => b.append_value(*v),
                            _ => b.append_null(),
                        }
                    }
                    Arc::new(b.finish())
                }
                ColKind::Int64 => {
                    let mut b = Int64Builder::with_capacity(row_cnt);
                    for r in &rows {
                        match r.get(c_idx) {
                            Some(Value::Number(n)) if n.is_i64() => {
                                b.append_value(n.as_i64().unwrap_or(0))
                            }
                            _ => b.append_null(),
                        }
                    }
                    Arc::new(b.finish())
                }
                ColKind::Float64 => {
                    let mut b = Float64Builder::with_capacity(row_cnt);
                    for r in &rows {
                        match r.get(c_idx) {
                            Some(Value::Number(n)) => {
                                if let Some(f) = n.as_f64() {
                                    b.append_value(f);
                                } else {
                                    b.append_null();
                                }
                            }
                            _ => b.append_null(),
                        }
                    }
                    Arc::new(b.finish())
                }
                ColKind::Utf8 => {
                    let mut b = StringBuilder::with_capacity(row_cnt, row_cnt * 16);
                    for r in &rows {
                        match r.get(c_idx) {
                            None | Some(Value::Null) => b.append_null(),
                            Some(Value::String(s)) => b.append_value(s),
                            Some(other) => b.append_value(other.to_string()),
                        }
                    }
                    Arc::new(b.finish())
                }
            };
            arrays.push(arr);
        }

        let batch = RecordBatch::try_new(schema, arrays)?;
        if let Some(ref mut writer) = self.writer {
            writer.write(&batch)?;
        }
        self.rows_written += row_cnt;
        Ok(())
    }

    pub fn finish(mut self) -> anyhow::Result<usize> {
        if !self.buffer.is_empty() {
            self.flush_batch()?;
        } else if self.writer.is_none() && !self.columns.is_empty() {
            self.ensure_writer_initialized()?;
        }
        if let Some(writer) = self.writer.take() {
            writer.close()?;
        }
        Ok(self.rows_written)
    }
}
