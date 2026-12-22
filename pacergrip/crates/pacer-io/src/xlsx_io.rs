use std::path::Path;

use calamine::{open_workbook_auto, Data, Reader};
use rust_xlsxwriter::{Format, Workbook};
use serde_json::{Number, Value};

/// Lists available worksheet names inside an `.xlsx` / `.xls` / `.ods` workbook.
pub fn list_xlsx_sheets(path: &Path) -> anyhow::Result<Vec<String>> {
    let workbook = open_workbook_auto(path)?;
    Ok(workbook.sheet_names().to_vec())
}

/// Summary returned after streaming rows from an Excel worksheet.
#[derive(Debug, Clone)]
pub struct XlsxReadSummary {
    pub headers: Vec<String>,
    pub sheets: Vec<String>,
    pub active_sheet: String,
    pub rows_read: usize,
    pub file_bytes: u64,
}

/// Streams rows from a chosen worksheet via `calamine` without duplicating the full grid.
pub fn stream_read_xlsx<F>(
    path: &Path,
    sheet_name: Option<&str>,
    has_headers: bool,
    max_rows: Option<usize>,
    mut on_row: F,
) -> anyhow::Result<XlsxReadSummary>
where
    F: FnMut(usize, Vec<Value>) -> anyhow::Result<bool>,
{
    let file_len = std::fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let mut workbook = open_workbook_auto(path)?;
    let sheets = workbook.sheet_names().to_vec();
    if sheets.is_empty() {
        anyhow::bail!("Excel 工作簿不包含任何工作表");
    }
    let chosen_sheet = sheet_name
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .and_then(|s| sheets.iter().find(|cand| cand.eq_ignore_ascii_case(s)).cloned())
        .unwrap_or_else(|| sheets[0].clone());

    let range = workbook.worksheet_range(&chosen_sheet)?;
    let mut rows_iter = range.rows();
    let mut headers: Vec<String> = Vec::new();
    let mut count = 0usize;

    if has_headers {
        if let Some(first) = rows_iter.next() {
            headers = first
                .iter()
                .enumerate()
                .map(|(i, cell)| {
                    let s = calamine_cell_to_header(cell);
                    if s.is_empty() {
                        format!("col_{}", i + 1)
                    } else {
                        s
                    }
                })
                .collect();
        }
    }

    for raw_row in rows_iter {
        if headers.is_empty() {
            headers = (0..raw_row.len()).map(|i| format!("col_{}", i + 1)).collect();
        }
        let values: Vec<Value> = raw_row.iter().map(calamine_cell_to_json).collect();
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

    Ok(XlsxReadSummary {
        headers,
        sheets,
        active_sheet: chosen_sheet,
        rows_read: count,
        file_bytes: file_len,
    })
}

fn calamine_cell_to_header(cell: &Data) -> String {
    match cell {
        Data::Empty => String::new(),
        Data::String(s) => s.trim().to_string(),
        Data::Int(i) => i.to_string(),
        Data::Float(f) => {
            if f.fract() == 0.0 {
                format!("{:.0}", f)
            } else {
                f.to_string()
            }
        }
        Data::Bool(b) => b.to_string(),
        other => other.to_string().trim().to_string(),
    }
}

fn calamine_cell_to_json(cell: &Data) -> Value {
    match cell {
        Data::Empty => Value::Null,
        Data::String(s) => {
            if s.is_empty() {
                Value::Null
            } else {
                Value::String(s.clone())
            }
        }
        Data::Int(i) => Value::Number(Number::from(*i)),
        Data::Float(f) => {
            if f.is_finite() {
                if f.fract() == 0.0 && *f >= (i64::MIN as f64) && *f <= (i64::MAX as f64) {
                    Value::Number(Number::from(*f as i64))
                } else {
                    Number::from_f64(*f)
                        .map(Value::Number)
                        .unwrap_or_else(|| Value::String(f.to_string()))
                }
            } else {
                Value::Null
            }
        }
        Data::Bool(b) => Value::Bool(*b),
        Data::DateTime(dt) => Value::String(dt.to_string()),
        Data::DateTimeIso(s) | Data::DurationIso(s) => Value::String(s.clone()),
        Data::Error(e) => Value::String(format!("#ERR:{e:?}")),
    }
}

/// Constant-memory streaming `.xlsx` writer powered by `rust_xlsxwriter`.
pub struct StreamingXlsxFileWriter {
    workbook: Workbook,
    sheet_name: String,
    path: std::path::PathBuf,
    header_written: bool,
    row_idx: u32,
    header_format: Format,
    text_format: Format,
}

impl StreamingXlsxFileWriter {
    pub fn create(path: &Path, sheet_name: &str) -> anyhow::Result<Self> {
        if let Some(parent) = path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let mut workbook = Workbook::new();
        let safe_name = sanitize_sheet_name(sheet_name);
        let ws = workbook.add_worksheet_with_constant_memory();
        ws.set_name(&safe_name)?;

        let header_format = Format::new().set_bold();
        let text_format = Format::new().set_num_format("@");

        Ok(Self {
            workbook,
            sheet_name: safe_name,
            path: path.to_path_buf(),
            header_written: false,
            row_idx: 0,
            header_format,
            text_format,
        })
    }

    pub fn write_header(&mut self, columns: &[String]) -> anyhow::Result<()> {
        if self.header_written || columns.is_empty() {
            return Ok(());
        }
        let ws = self.workbook.worksheet_from_name(&self.sheet_name)?;
        for (c_idx, col) in columns.iter().enumerate() {
            ws.write_string_with_format(0, c_idx as u16, col, &self.header_format)?;
        }
        self.header_written = true;
        self.row_idx = 1;
        Ok(())
    }

    pub fn write_row(&mut self, row: &[Value]) -> anyhow::Result<()> {
        let ws = self.workbook.worksheet_from_name(&self.sheet_name)?;
        let r = self.row_idx;
        for (c_idx, val) in row.iter().enumerate() {
            let c = c_idx as u16;
            match val {
                Value::Null => {}
                Value::Bool(b) => {
                    ws.write_boolean(r, c, *b)?;
                }
                Value::Number(n) => {
                    let s = n.to_string();
                    // Preserve 11+ digit numbers (phone numbers, Snowflake IDs) as text to prevent Excel scientific notation.
                    let digit_len = s.trim_start_matches('-').len();
                    if n.is_i64() && digit_len >= 11 {
                        ws.write_string_with_format(r, c, &s, &self.text_format)?;
                    } else if let Some(f) = n.as_f64() {
                        ws.write_number(r, c, f)?;
                    } else {
                        ws.write_string_with_format(r, c, &s, &self.text_format)?;
                    }
                }
                Value::String(s) => {
                    ws.write_string_with_format(r, c, s, &self.text_format)?;
                }
                other => {
                    ws.write_string_with_format(r, c, other.to_string(), &self.text_format)?;
                }
            }
        }
        self.row_idx += 1;
        Ok(())
    }

    pub fn finish(mut self) -> anyhow::Result<usize> {
        let data_rows = if self.header_written {
            self.row_idx.saturating_sub(1) as usize
        } else {
            self.row_idx as usize
        };
        self.workbook.save(&self.path)?;
        Ok(data_rows)
    }
}

fn sanitize_sheet_name(raw: &str) -> String {
    let cleaned: String = raw
        .trim()
        .chars()
        .map(|c| match c {
            '\\' | '/' | '?' | '*' | '[' | ']' | ':' => '_',
            _ => c,
        })
        .take(31)
        .collect();
    if cleaned.is_empty() {
        "Sheet1".to_string()
    } else {
        cleaned
    }
}
