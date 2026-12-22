use std::collections::BTreeMap;
use std::fs::File;
use std::io::{BufRead, BufReader, BufWriter, Read, Write};
use std::path::Path;

use serde_json::Value;

/// Streams either NDJSON (line-delimited JSON objects) or a standard JSON Array (`[ {...}, ... ]`)
/// element-by-element without materializing the entire file in memory.
pub fn stream_read_json<F>(
    path: &Path,
    max_rows: Option<usize>,
    mut on_row: F,
) -> anyhow::Result<(Vec<String>, usize, u64)>
where
    F: FnMut(usize, Vec<Value>) -> anyhow::Result<bool>,
{
    let file_len = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let file = File::open(path)?;
    let mut reader = BufReader::with_capacity(64 * 1024, file);

    // Peek first non-whitespace (skipping optional UTF-8 BOM) byte to distinguish Array vs NDJSON.
    let mut first_non_ws = None;
    let mut prefix_buf = Vec::new();
    let mut tmp = [0u8; 1];
    while reader.read(&mut tmp)? == 1 {
        let b = tmp[0];
        if prefix_buf.is_empty() && b == 0xEF {
            let mut bom_rest = [0u8; 2];
            if reader.read_exact(&mut bom_rest).is_ok() && bom_rest == [0xBB, 0xBF] {
                continue;
            }
            prefix_buf.push(b);
            prefix_buf.extend_from_slice(&bom_rest);
            first_non_ws = Some(b);
            break;
        }
        if b.is_ascii_whitespace() {
            continue;
        }
        first_non_ws = Some(b);
        prefix_buf.push(b);
        break;
    }

    let Some(first_byte) = first_non_ws else {
        return Ok((Vec::new(), 0, file_len));
    };

    let mut columns: Vec<String> = Vec::new();
    let mut count = 0usize;

    if first_byte == b'[' {
        // Streaming JSON Array parser: read one JSON element at a time without loading the full array.
        loop {
            skip_ws_and_comma(&mut reader)?;
            let buf = reader.fill_buf()?;
            if buf.is_empty() || buf[0] == b']' {
                break;
            }
            let mut de = serde_json::Deserializer::from_reader(&mut reader);
            let elem: Value = serde::Deserialize::deserialize(&mut de)?;
            let row_vals = extract_row_values(&elem, &mut columns);
            count += 1;
            let keep_going = on_row(count, row_vals)?;
            if !keep_going {
                break;
            }
            if let Some(limit) = max_rows {
                if count >= limit {
                    break;
                }
            }
        }
    } else {
        // NDJSON line-by-line streaming reader.
        let mut first_line = String::from_utf8_lossy(&prefix_buf).into_owned();
        reader.read_line(&mut first_line)?;
        let mut next_line = Some(first_line);

        while let Some(raw_line) = next_line.take() {
            let trimmed = raw_line.trim();
            if !trimmed.is_empty() {
                let elem: Value = serde_json::from_str(trimmed)?;
                let row_vals = extract_row_values(&elem, &mut columns);
                count += 1;
                let keep_going = on_row(count, row_vals)?;
                if !keep_going {
                    break;
                }
                if let Some(limit) = max_rows {
                    if count >= limit {
                        break;
                    }
                }
            }
            let mut buf = String::new();
            let n = reader.read_line(&mut buf)?;
            if n > 0 {
                next_line = Some(buf);
            }
        }
    }

    Ok((columns, count, file_len))
}

fn skip_ws_and_comma<R: BufRead>(reader: &mut R) -> anyhow::Result<()> {
    loop {
        let consume_len = {
            let buf = reader.fill_buf()?;
            if buf.is_empty() {
                return Ok(());
            }
            let mut idx = 0;
            while idx < buf.len() && (buf[idx].is_ascii_whitespace() || buf[idx] == b',') {
                idx += 1;
            }
            idx
        };
        if consume_len == 0 {
            return Ok(());
        }
        reader.consume(consume_len);
    }
}

fn extract_row_values(val: &Value, columns: &mut Vec<String>) -> Vec<Value> {
    match val {
        Value::Object(map) => {
            for key in map.keys() {
                if !columns.iter().any(|c| c == key) {
                    columns.push(key.clone());
                }
            }
            columns
                .iter()
                .map(|c| map.get(c).cloned().unwrap_or(Value::Null))
                .collect()
        }
        Value::Array(arr) => {
            if columns.len() < arr.len() {
                for i in columns.len()..arr.len() {
                    columns.push(format!("col_{}", i + 1));
                }
            }
            arr.clone()
        }
        other => {
            if columns.is_empty() {
                columns.push("value".to_string());
            }
            vec![other.clone()]
        }
    }
}

/// Streaming JSON writer supporting both standard JSON Array and NDJSON output.
pub struct StreamingJsonWriter {
    writer: BufWriter<File>,
    ndjson: bool,
    columns: Vec<String>,
    rows_written: usize,
}

impl StreamingJsonWriter {
    pub fn create(path: &Path, ndjson: bool) -> anyhow::Result<Self> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let file = File::create(path)?;
        let mut writer = BufWriter::with_capacity(64 * 1024, file);
        if !ndjson {
            writer.write_all(b"[\n")?;
        }
        Ok(Self {
            writer,
            ndjson,
            columns: Vec::new(),
            rows_written: 0,
        })
    }

    pub fn set_columns(&mut self, columns: &[String]) {
        if self.columns.is_empty() && !columns.is_empty() {
            self.columns = columns.to_vec();
        }
    }

    pub fn write_row(&mut self, row: &[Value]) -> anyhow::Result<()> {
        let mut obj = BTreeMap::new();
        for (i, val) in row.iter().enumerate() {
            let key = self
                .columns
                .get(i)
                .cloned()
                .unwrap_or_else(|| format!("col_{}", i + 1));
            obj.insert(key, val.clone());
        }
        if self.ndjson {
            serde_json::to_writer(&mut self.writer, &obj)?;
            self.writer.write_all(b"\n")?;
        } else {
            if self.rows_written > 0 {
                self.writer.write_all(b",\n")?;
            }
            self.writer.write_all(b"  ")?;
            serde_json::to_writer(&mut self.writer, &obj)?;
        }
        self.rows_written += 1;
        Ok(())
    }

    pub fn finish(mut self) -> anyhow::Result<usize> {
        if !self.ndjson {
            self.writer.write_all(b"\n]\n")?;
        }
        self.writer.flush()?;
        Ok(self.rows_written)
    }
}
