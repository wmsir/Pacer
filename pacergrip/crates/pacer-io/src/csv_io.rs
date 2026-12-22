use std::fs::File;
use std::io::{BufReader, BufWriter, Cursor, Read, Write};
use std::path::Path;

use chardetng::EncodingDetector;
use encoding_rs::{Encoding, UTF_16BE, UTF_16LE, UTF_8};
use serde_json::Value;

/// Detects file character encoding (UTF-8 / UTF-8 BOM / GBK / GB18030 / UTF-16 LE/BE).
pub fn detect_csv_encoding(path: &Path) -> anyhow::Result<(&'static Encoding, bool, &'static str)> {
    let mut f = File::open(path)?;
    let mut sample = vec![0u8; 64 * 1024];
    let n = f.read(&mut sample)?;
    sample.truncate(n);

    if sample.starts_with(&[0xEF, 0xBB, 0xBF]) {
        return Ok((UTF_8, true, "UTF-8-BOM"));
    }
    if sample.starts_with(&[0xFF, 0xFE]) {
        return Ok((UTF_16LE, true, "UTF-16LE"));
    }
    if sample.starts_with(&[0xFE, 0xFF]) {
        return Ok((UTF_16BE, true, "UTF-16BE"));
    }
    if std::str::from_utf8(&sample).is_ok() {
        return Ok((UTF_8, false, "UTF-8"));
    }

    let mut detector = EncodingDetector::new();
    detector.feed(&sample, n < 64 * 1024);
    let enc = detector.guess(None, true);
    Ok((enc, false, enc.name()))
}

/// Streaming transcoder turning any `encoding_rs` encoded `Read` into UTF-8 bytes on the fly.
pub struct TranscodingReader<R: Read> {
    inner: R,
    decoder: encoding_rs::Decoder,
    in_buf: Vec<u8>,
    out_buf: Vec<u8>,
    out_pos: usize,
    eof: bool,
}

impl<R: Read> TranscodingReader<R> {
    pub fn new(mut inner: R, encoding: &'static Encoding, skip_bom_bytes: usize) -> std::io::Result<Self> {
        if skip_bom_bytes > 0 {
            let mut discard = vec![0u8; skip_bom_bytes];
            let _ = inner.read_exact(&mut discard);
        }
        Ok(Self {
            inner,
            decoder: encoding.new_decoder_without_bom_handling(),
            in_buf: vec![0u8; 16 * 1024],
            out_buf: Vec::with_capacity(32 * 1024),
            out_pos: 0,
            eof: false,
        })
    }
}

impl<R: Read> Read for TranscodingReader<R> {
    fn read(&mut self, dst: &mut [u8]) -> std::io::Result<usize> {
        if dst.is_empty() {
            return Ok(0);
        }
        loop {
            if self.out_pos < self.out_buf.len() {
                let avail = &self.out_buf[self.out_pos..];
                let to_copy = avail.len().min(dst.len());
                dst[..to_copy].copy_from_slice(&avail[..to_copy]);
                self.out_pos += to_copy;
                if self.out_pos >= self.out_buf.len() {
                    self.out_buf.clear();
                    self.out_pos = 0;
                }
                return Ok(to_copy);
            }
            if self.eof {
                return Ok(0);
            }
            let n = self.inner.read(&mut self.in_buf)?;
            let last = n == 0;
            self.eof = last;
            let needed = self
                .decoder
                .max_utf8_buffer_length(n)
                .unwrap_or(n * 4 + 16)
                .max(64);
            let mut chunk = vec![0u8; needed];
            let (_res, _read_cnt, written, _had_errors) =
                self.decoder.decode_to_utf8(&self.in_buf[..n], &mut chunk, last);
            chunk.truncate(written);
            self.out_buf = chunk;
            self.out_pos = 0;
        }
    }
}

/// Streams rows from a CSV file (auto-detecting UTF-8 / UTF-8 BOM / GBK / GB18030 / UTF-16)
/// invoking `on_row(row_number, row_values)` without loading the whole file in memory.
pub fn stream_read_csv<F>(
    path: &Path,
    delimiter: Option<u8>,
    has_headers: bool,
    max_rows: Option<usize>,
    mut on_row: F,
) -> anyhow::Result<(Vec<String>, String, usize, u64)>
where
    F: FnMut(usize, Vec<Value>) -> anyhow::Result<bool>,
{
    let (enc, has_bom, enc_label) = detect_csv_encoding(path)?;
    let bom_skip = if has_bom {
        if enc == UTF_8 {
            3
        } else {
            2
        }
    } else {
        0
    };
    let file_len = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let file = File::open(path)?;
    let buffered = BufReader::with_capacity(64 * 1024, file);
    let transcoded = TranscodingReader::new(buffered, enc, bom_skip)?;

    let delim = delimiter.unwrap_or_else(|| sniff_delimiter(path, enc, bom_skip));
    let mut reader = csv::ReaderBuilder::new()
        .delimiter(delim)
        .has_headers(has_headers)
        .flexible(true)
        .from_reader(transcoded);

    let mut headers: Vec<String> = if has_headers {
        reader
            .headers()?
            .iter()
            .enumerate()
            .map(|(i, h)| {
                let t = h.trim().trim_start_matches('\u{feff}');
                if t.is_empty() {
                    format!("col_{}", i + 1)
                } else {
                    t.to_string()
                }
            })
            .collect()
    } else {
        Vec::new()
    };

    let mut count = 0usize;
    let mut record = csv::StringRecord::new();
    while reader.read_record(&mut record)? {
        if headers.is_empty() {
            headers = (0..record.len()).map(|i| format!("col_{}", i + 1)).collect();
        }
        let values: Vec<Value> = record
            .iter()
            .map(|field| {
                let t = field.trim();
                if t.is_empty() || t == "\\N" {
                    Value::Null
                } else {
                    Value::String(field.to_string())
                }
            })
            .collect();
        count += 1;
        let keep_going = on_row(count, values)?;
        if !keep_going {
            break;
        }
        if let Some(limit) = max_rows {
            if count >= limit {
                break;
            }
        }
    }

    Ok((headers, enc_label.to_string(), count, file_len))
}

fn sniff_delimiter(path: &Path, enc: &'static Encoding, bom_skip: usize) -> u8 {
    let Ok(f) = File::open(path) else {
        return b',';
    };
    let Ok(mut tr) = TranscodingReader::new(f, enc, bom_skip) else {
        return b',';
    };
    let mut buf = [0u8; 4096];
    let n = tr.read(&mut buf).unwrap_or(0);
    let text = String::from_utf8_lossy(&buf[..n]);
    let first_line = text.lines().next().unwrap_or("");
    let commas = first_line.matches(',').count();
    let tabs = first_line.matches('\t').count();
    let semis = first_line.matches(';').count();
    if tabs > commas && tabs >= semis {
        b'\t'
    } else if semis > commas && semis > tabs {
        b';'
    } else {
        b','
    }
}

/// Streaming CSV writer supporting UTF-8 BOM for seamless Excel compatibility.
pub struct StreamingCsvWriter {
    writer: csv::Writer<BufWriter<File>>,
    header_written: bool,
    rows_written: usize,
}

impl StreamingCsvWriter {
    pub fn create(path: &Path, write_bom: bool) -> anyhow::Result<Self> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let file = File::create(path)?;
        let mut bw = BufWriter::with_capacity(64 * 1024, file);
        if write_bom {
            bw.write_all(&[0xEF, 0xBB, 0xBF])?;
        }
        let writer = csv::WriterBuilder::new().from_writer(bw);
        Ok(Self {
            writer,
            header_written: false,
            rows_written: 0,
        })
    }

    pub fn write_header(&mut self, columns: &[String]) -> anyhow::Result<()> {
        if !self.header_written && !columns.is_empty() {
            self.writer.write_record(columns)?;
            self.header_written = true;
        }
        Ok(())
    }

    pub fn write_row(&mut self, row: &[Value]) -> anyhow::Result<()> {
        let cells: Vec<String> = row.iter().map(json_val_to_csv_cell).collect();
        self.writer.write_record(&cells)?;
        self.rows_written += 1;
        Ok(())
    }

    pub fn finish(mut self) -> anyhow::Result<usize> {
        self.writer.flush()?;
        Ok(self.rows_written)
    }
}

pub fn json_val_to_csv_cell(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

/// Helper used in unit tests to transcode in-memory bytes via `TranscodingReader`.
pub fn transcode_bytes_to_utf8(bytes: &[u8], enc: &'static Encoding) -> anyhow::Result<String> {
    let mut tr = TranscodingReader::new(Cursor::new(bytes), enc, 0)?;
    let mut out = String::new();
    tr.read_to_string(&mut out)?;
    Ok(out)
}
