use serde::{Deserialize, Serialize};
use serde_json::Value;

use pacer_core::DbEngineType;

pub const INFER_SAMPLE_ROWS: usize = 1_000;
pub const PREVIEW_SAMPLE_ROWS: usize = 50;

/// Logical column type inferred from up to 1,000 sampled rows prior to dialect SQL mapping.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "camelCase")]
pub enum LogicalType {
    Null,
    Bool,
    Int64,
    Float64,
    Decimal { precision: u8, scale: u8 },
    Date,
    Timestamp,
    Utf8 { max_len: usize },
    Json,
    Binary,
}

impl LogicalType {
    pub fn display_name(&self) -> String {
        match self {
            Self::Null => "Null".to_string(),
            Self::Bool => "Bool".to_string(),
            Self::Int64 => "Int64".to_string(),
            Self::Float64 => "Float64".to_string(),
            Self::Decimal { precision, scale } => format!("Decimal({precision}, {scale})"),
            Self::Date => "Date".to_string(),
            Self::Timestamp => "Timestamp".to_string(),
            Self::Utf8 { max_len } => format!("Utf8({max_len})"),
            Self::Json => "Json".to_string(),
            Self::Binary => "Binary".to_string(),
        }
    }
}

/// Per-column inference summary presented in the Import Wizard before committing writes.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InferredColumn {
    pub name: String,
    pub logical_type: LogicalType,
    pub logical_type_label: String,
    pub dialect_sql_type: String,
    pub nullable: bool,
    pub null_count: usize,
    pub null_ratio: f64,
    pub sample_values: Vec<String>,
}

/// Anomaly warning surfaced during pre-import inspection.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ImportWarning {
    pub code: String,
    pub column: Option<String>,
    pub row_index: Option<usize>,
    pub message: String,
}

/// Maps an inferred `LogicalType` to the target database dialect's native SQL type.
pub fn map_logical_type_to_dialect(logical: &LogicalType, dialect: &str) -> String {
    let engine = DbEngineType::from_str_loose(dialect);
    match engine {
        DbEngineType::MySql | DbEngineType::MariaDb | DbEngineType::TiDb | DbEngineType::OceanBase => {
            match logical {
                LogicalType::Null => "VARCHAR(255)".to_string(),
                LogicalType::Bool => "TINYINT(1)".to_string(),
                LogicalType::Int64 => "BIGINT".to_string(),
                LogicalType::Float64 => "DOUBLE".to_string(),
                LogicalType::Decimal { precision, scale } => {
                    format!("DECIMAL({}, {})", (*precision).clamp(1, 38), (*scale).min(*precision))
                }
                LogicalType::Date => "DATE".to_string(),
                LogicalType::Timestamp => "DATETIME(6)".to_string(),
                LogicalType::Utf8 { max_len } => {
                    if *max_len > 1024 {
                        "LONGTEXT".to_string()
                    } else {
                        let cap = (*max_len).max(64).next_power_of_two().min(1024);
                        format!("VARCHAR({cap})")
                    }
                }
                LogicalType::Json => "JSON".to_string(),
                LogicalType::Binary => "LONGBLOB".to_string(),
            }
        }
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            match logical {
                LogicalType::Null => "TEXT".to_string(),
                LogicalType::Bool => "BOOLEAN".to_string(),
                LogicalType::Int64 => "BIGINT".to_string(),
                LogicalType::Float64 => "DOUBLE PRECISION".to_string(),
                LogicalType::Decimal { precision, scale } => {
                    format!("NUMERIC({}, {})", (*precision).clamp(1, 38), (*scale).min(*precision))
                }
                LogicalType::Date => "DATE".to_string(),
                LogicalType::Timestamp => "TIMESTAMPTZ".to_string(),
                LogicalType::Utf8 { .. } => "TEXT".to_string(),
                LogicalType::Json => "JSONB".to_string(),
                LogicalType::Binary => "BYTEA".to_string(),
            }
        }
        DbEngineType::SqlServer => match logical {
            LogicalType::Null => "NVARCHAR(255)".to_string(),
            LogicalType::Bool => "BIT".to_string(),
            LogicalType::Int64 => "BIGINT".to_string(),
            LogicalType::Float64 => "FLOAT".to_string(),
            LogicalType::Decimal { precision, scale } => {
                format!("DECIMAL({}, {})", (*precision).clamp(1, 38), (*scale).min(*precision))
            }
            LogicalType::Date => "DATE".to_string(),
            LogicalType::Timestamp => "DATETIME2".to_string(),
            LogicalType::Utf8 { max_len } => {
                if *max_len > 2000 {
                    "NVARCHAR(MAX)".to_string()
                } else {
                    let cap = (*max_len).max(64).next_power_of_two().min(2000);
                    format!("NVARCHAR({cap})")
                }
            }
            LogicalType::Json => "NVARCHAR(MAX)".to_string(),
            LogicalType::Binary => "VARBINARY(MAX)".to_string(),
        },
        _ => match logical {
            // SQLite and generic fallback
            LogicalType::Null => "TEXT".to_string(),
            LogicalType::Bool | LogicalType::Int64 => "INTEGER".to_string(),
            LogicalType::Float64 => "REAL".to_string(),
            LogicalType::Decimal { .. } => "REAL".to_string(),
            LogicalType::Date | LogicalType::Timestamp | LogicalType::Utf8 { .. } | LogicalType::Json => {
                "TEXT".to_string()
            }
            LogicalType::Binary => "BLOB".to_string(),
        },
    }
}

/// Infers column logical types, null ratios, dialect SQL mappings, and anomalies from up to 1,000 rows.
pub fn infer_schema(
    columns: &[String],
    rows: &[Vec<Value>],
    dialect: &str,
) -> (Vec<InferredColumn>, Vec<ImportWarning>) {
    let sample = &rows[..rows.len().min(INFER_SAMPLE_ROWS)];
    let total_rows = sample.len();
    let mut warnings = Vec::new();
    let mut inferred = Vec::with_capacity(columns.len());

    // Detect ragged column counts
    let mut ragged_count = 0usize;
    let mut first_ragged_row = None;
    for (r_idx, row) in sample.iter().enumerate() {
        if row.len() != columns.len() {
            ragged_count += 1;
            if first_ragged_row.is_none() {
                first_ragged_row = Some(r_idx + 1);
            }
        }
    }
    if ragged_count > 0 {
        warnings.push(ImportWarning {
            code: "COLUMN_COUNT_MISMATCH".to_string(),
            column: None,
            row_index: first_ragged_row,
            message: format!(
                "采样数据中存在 {ragged_count} 行的列数与表头 ({} 列) 不一致（首次出现在第 {} 行）",
                columns.len(),
                first_ragged_row.unwrap_or(1)
            ),
        });
    }

    for (c_idx, col_name) in columns.iter().enumerate() {
        let mut null_count = 0usize;
        let mut acc: Option<LogicalType> = None;
        let mut sample_values = Vec::new();
        let mut saw_date_styles: u8 = 0; // bit 0: YYYY-MM-DD, bit 1: YYYY/MM/DD or MM/DD/YYYY
        let mut saw_numeric_overflow = false;
        let mut max_utf8_len = 0usize;

        for row in sample {
            let val = row.get(c_idx).unwrap_or(&Value::Null);
            if is_effectively_null(val) {
                null_count += 1;
                continue;
            }
            let as_text = value_as_compact_str(val);
            if sample_values.len() < 3 {
                sample_values.push(as_text.clone());
            }
            max_utf8_len = max_utf8_len.max(as_text.chars().count());

            let detected = detect_single_value_type(
                val,
                &mut saw_date_styles,
                &mut saw_numeric_overflow,
            );
            acc = Some(match acc {
                None => detected,
                Some(prev) => widen_logical_type(prev, detected, max_utf8_len),
            });
        }

        if saw_date_styles == 0b11 {
            warnings.push(ImportWarning {
                code: "DATE_FORMAT_INCONSISTENT".to_string(),
                column: Some(col_name.clone()),
                row_index: None,
                message: format!("列「{col_name}」同时出现连字符与斜杠日期格式，请确认目标日期解析规则"),
            });
        }
        if saw_numeric_overflow {
            warnings.push(ImportWarning {
                code: "NUMERIC_OVERFLOW".to_string(),
                column: Some(col_name.clone()),
                row_index: None,
                message: format!("列「{col_name}」包含超出 64 位有符号整数范围的数字，已自动升级为 Decimal/Text 防止精度丢失"),
            });
        }

        let mut logical = acc.unwrap_or(LogicalType::Null);
        if let LogicalType::Utf8 { ref mut max_len } = logical {
            *max_len = (*max_len).max(max_utf8_len);
        }
        let null_ratio = if total_rows == 0 {
            0.0
        } else {
            (null_count as f64) / (total_rows as f64)
        };
        let dialect_sql_type = map_logical_type_to_dialect(&logical, dialect);
        let logical_type_label = logical.display_name();

        inferred.push(InferredColumn {
            name: col_name.clone(),
            logical_type: logical,
            logical_type_label,
            dialect_sql_type,
            nullable: null_count > 0 || total_rows == 0,
            null_count,
            null_ratio,
            sample_values,
        });
    }

    (inferred, warnings)
}

fn is_effectively_null(v: &Value) -> bool {
    match v {
        Value::Null => true,
        Value::String(s) => {
            let t = s.trim();
            t.is_empty() || t.eq_ignore_ascii_case("null") || t == "\\N"
        }
        _ => false,
    }
}

fn value_as_compact_str(v: &Value) -> String {
    match v {
        Value::Null => String::new(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => s.clone(),
        other => other.to_string(),
    }
}

fn detect_single_value_type(
    val: &Value,
    date_styles: &mut u8,
    numeric_overflow: &mut bool,
) -> LogicalType {
    match val {
        Value::Null => LogicalType::Null,
        Value::Bool(_) => LogicalType::Bool,
        Value::Number(n) => {
            if n.is_i64() {
                LogicalType::Int64
            } else if n.is_u64() {
                *numeric_overflow = true;
                LogicalType::Decimal {
                    precision: 20,
                    scale: 0,
                }
            } else {
                let s = n.to_string();
                if let Some((int_p, frac_p)) = parse_decimal_shape(&s) {
                    LogicalType::Decimal {
                        precision: (int_p + frac_p).clamp(1, 38) as u8,
                        scale: frac_p.min(18) as u8,
                    }
                } else {
                    LogicalType::Float64
                }
            }
        }
        Value::Object(_) | Value::Array(_) => LogicalType::Json,
        Value::String(s) => {
            let t = s.trim();
            if t.eq_ignore_ascii_case("true") || t.eq_ignore_ascii_case("false") {
                return LogicalType::Bool;
            }
            if is_integer_text(t) {
                if t.parse::<i64>().is_ok() {
                    return LogicalType::Int64;
                }
                *numeric_overflow = true;
                let digits = t.trim_start_matches(['+', '-']).len();
                if digits <= 38 {
                    return LogicalType::Decimal {
                        precision: digits as u8,
                        scale: 0,
                    };
                }
                return LogicalType::Utf8 { max_len: t.len() };
            }
            if let Some((int_p, frac_p)) = parse_decimal_shape(t) {
                if int_p + frac_p <= 38 {
                    return LogicalType::Decimal {
                        precision: (int_p + frac_p) as u8,
                        scale: frac_p as u8,
                    };
                }
                return LogicalType::Float64;
            }
            if t.parse::<f64>().is_ok() && (t.contains('e') || t.contains('E')) {
                return LogicalType::Float64;
            }
            if is_iso_timestamp(t) {
                if t.contains('/') {
                    *date_styles |= 0b10;
                } else {
                    *date_styles |= 0b01;
                }
                return LogicalType::Timestamp;
            }
            if is_iso_date(t) {
                if t.contains('/') {
                    *date_styles |= 0b10;
                } else {
                    *date_styles |= 0b01;
                }
                return LogicalType::Date;
            }
            if ((t.starts_with('{') && t.ends_with('}'))
                || (t.starts_with('[') && t.ends_with(']')))
                && serde_json::from_str::<Value>(t).is_ok()
            {
                return LogicalType::Json;
            }
            LogicalType::Utf8 {
                max_len: t.chars().count(),
            }
        }
    }
}

fn widen_logical_type(a: LogicalType, b: LogicalType, max_utf8_len: usize) -> LogicalType {
    if a == b {
        return a;
    }
    match (a, b) {
        (LogicalType::Null, other) | (other, LogicalType::Null) => other,
        (LogicalType::Int64, LogicalType::Float64) | (LogicalType::Float64, LogicalType::Int64) => {
            LogicalType::Float64
        }
        (LogicalType::Int64, LogicalType::Decimal { precision, scale })
        | (LogicalType::Decimal { precision, scale }, LogicalType::Int64) => LogicalType::Decimal {
            precision: precision.clamp(19, 38),
            scale,
        },
        (
            LogicalType::Decimal {
                precision: p1,
                scale: s1,
            },
            LogicalType::Decimal {
                precision: p2,
                scale: s2,
            },
        ) => {
            let scale = s1.max(s2);
            let int_digits = p1.saturating_sub(s1).max(p2.saturating_sub(s2));
            LogicalType::Decimal {
                precision: (int_digits + scale).clamp(1, 38),
                scale,
            }
        }
        (LogicalType::Decimal { .. }, LogicalType::Float64)
        | (LogicalType::Float64, LogicalType::Decimal { .. }) => LogicalType::Float64,
        (LogicalType::Date, LogicalType::Timestamp)
        | (LogicalType::Timestamp, LogicalType::Date) => LogicalType::Timestamp,
        (LogicalType::Utf8 { max_len: l1 }, LogicalType::Utf8 { max_len: l2 }) => {
            LogicalType::Utf8 {
                max_len: l1.max(l2).max(max_utf8_len),
            }
        }
        _ => LogicalType::Utf8 {
            max_len: max_utf8_len.max(16),
        },
    }
}

fn is_integer_text(s: &str) -> bool {
    let rest = s.strip_prefix(['+', '-']).unwrap_or(s);
    if rest.is_empty() {
        return false;
    }
    // Preserve leading-zero identifiers like "00123" or phone-like zero-prefixed codes as strings.
    if rest.len() > 1 && rest.starts_with('0') {
        return false;
    }
    rest.bytes().all(|b| b.is_ascii_digit())
}

fn parse_decimal_shape(s: &str) -> Option<(usize, usize)> {
    let rest = s.strip_prefix(['+', '-']).unwrap_or(s);
    let (int_part, frac_part) = rest.split_once('.')?;
    if int_part.is_empty() || frac_part.is_empty() {
        return None;
    }
    if int_part.bytes().all(|b| b.is_ascii_digit())
        && frac_part.bytes().all(|b| b.is_ascii_digit())
    {
        Some((int_part.len(), frac_part.len()))
    } else {
        None
    }
}

fn is_iso_date(s: &str) -> bool {
    if s.len() != 10 {
        return false;
    }
    let b = s.as_bytes();
    let sep = b[4];
    (sep == b'-' || sep == b'/')
        && b[7] == sep
        && b[0..4].iter().all(u8::is_ascii_digit)
        && b[5..7].iter().all(u8::is_ascii_digit)
        && b[8..10].iter().all(u8::is_ascii_digit)
}

fn is_iso_timestamp(s: &str) -> bool {
    if s.len() < 16 {
        return false;
    }
    if !is_iso_date(&s[..10]) {
        return false;
    }
    let sep = s.as_bytes()[10];
    if sep != b' ' && sep != b'T' {
        return false;
    }
    let time_part = &s[11..];
    time_part.len() >= 5
        && time_part.as_bytes()[0..2].iter().all(u8::is_ascii_digit)
        && time_part.as_bytes()[2] == b':'
        && time_part.as_bytes()[3..5].iter().all(u8::is_ascii_digit)
}
