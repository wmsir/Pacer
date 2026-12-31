use std::collections::{BTreeMap, BTreeSet};
use std::pin::Pin;
use std::sync::atomic::{AtomicI32, Ordering};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use chrono::{DateTime, Utc};
#[cfg(feature = "tls-native")]
use native_tls::{Certificate, TlsConnector as NativeTlsConnector};
use serde::{Deserialize, Serialize};
use serde_json::{Map as JsonMap, Value as JsonValue};
use sha2::{Digest, Sha256};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::TcpStream;
use tokio::sync::{mpsc, Mutex};
#[cfg(feature = "tls-native")]
use tokio_native_tls::{TlsConnector, TlsStream};
#[cfg(all(feature = "tls-rustls", not(feature = "tls-native")))]
use tokio_rustls::client::TlsStream as RustlsTlsStream;

use pacer_core::{
    CapabilityFlags, ColumnMeta, CoreError, CoreResult, DatabaseMeta, DbBackend, DirectConfig,
    ExplainResult, IndexMeta, ObjectSearchHit, PingMetrics, QueryChunk, QueryReq, QuerySummary,
    TableMeta,
};

use crate::sqlite::stream_chunks;
use crate::ssh_tunnel::{open_ssh_tunnel, SshTunnelHandle};
use crate::i64_to_json;

const IO_TIMEOUT: Duration = Duration::from_secs(20);
const OP_REPLY: i32 = 1;
const OP_MSG: i32 = 2013;
const MAX_WIRE_MESSAGE_BYTES: usize = 64 * 1024 * 1024;
const MAX_BSON_DEPTH: usize = 64;

static REQUEST_SEQ: AtomicI32 = AtomicI32::new(1);

// ============================================================================
// Pure-Rust BSON Codec (Insertion-Order Preserving for MongoDB Command Docs)
// ============================================================================

/// Insertion-order-preserving BSON document.
/// MongoDB Wire Protocol requires the command name to appear as the **first** field in `OP_MSG`.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct BsonDoc {
    pub fields: Vec<(String, BsonValue)>,
}

impl BsonDoc {
    pub fn new() -> Self {
        Self { fields: Vec::new() }
    }

    pub fn push(&mut self, key: impl Into<String>, value: BsonValue) -> &mut Self {
        self.fields.push((key.into(), value));
        self
    }

    pub fn with(mut self, key: impl Into<String>, value: BsonValue) -> Self {
        self.push(key, value);
        self
    }

    pub fn get(&self, key: &str) -> Option<&BsonValue> {
        self.fields.iter().find(|(k, _)| k == key).map(|(_, v)| v)
    }

    pub fn get_str(&self, key: &str) -> Option<&str> {
        match self.get(key) {
            Some(BsonValue::String(s)) => Some(s.as_str()),
            _ => None,
        }
    }

    pub fn get_i64(&self, key: &str) -> Option<i64> {
        match self.get(key) {
            Some(BsonValue::Int32(n)) => Some(i64::from(*n)),
            Some(BsonValue::Int64(n)) => Some(*n),
            Some(BsonValue::Double(f)) => Some(*f as i64),
            _ => None,
        }
    }

    pub fn get_f64(&self, key: &str) -> Option<f64> {
        match self.get(key) {
            Some(BsonValue::Double(f)) => Some(*f),
            Some(BsonValue::Int32(n)) => Some(f64::from(*n)),
            Some(BsonValue::Int64(n)) => Some(*n as f64),
            _ => None,
        }
    }

    pub fn get_bool(&self, key: &str) -> Option<bool> {
        match self.get(key) {
            Some(BsonValue::Bool(b)) => Some(*b),
            Some(BsonValue::Int32(n)) => Some(*n != 0),
            Some(BsonValue::Int64(n)) => Some(*n != 0),
            _ => None,
        }
    }

    pub fn get_doc(&self, key: &str) -> Option<&BsonDoc> {
        match self.get(key) {
            Some(BsonValue::Doc(d)) => Some(d),
            _ => None,
        }
    }

    pub fn get_array(&self, key: &str) -> Option<&[BsonValue]> {
        match self.get(key) {
            Some(BsonValue::Array(arr)) => Some(arr.as_slice()),
            _ => None,
        }
    }

    pub fn get_binary(&self, key: &str) -> Option<&[u8]> {
        match self.get(key) {
            Some(BsonValue::Binary(_, bytes)) => Some(bytes.as_slice()),
            _ => None,
        }
    }

    pub fn is_ok(&self) -> bool {
        self.get_f64("ok").map(|v| v >= 0.5).unwrap_or(false)
    }

    pub fn error_message(&self) -> Option<String> {
        if self.is_ok() {
            return None;
        }
        let msg = self.get_str("errmsg").unwrap_or("MongoDB command failed");
        let code = self.get_i64("code");
        let code_name = self.get_str("codeName");
        Some(match (code, code_name) {
            (Some(c), Some(cn)) => format!("{msg} (code {c}: {cn})"),
            (Some(c), None) => format!("{msg} (code {c})"),
            _ => msg.to_string(),
        })
    }

    pub fn from_json_object(obj: &JsonMap<String, JsonValue>) -> Self {
        let mut doc = Self::new();
        for (k, v) in obj {
            doc.push(k.clone(), BsonValue::from_json(v));
        }
        doc
    }

    pub fn to_json_object(&self) -> JsonMap<String, JsonValue> {
        let mut map = JsonMap::with_capacity(self.fields.len());
        for (k, v) in &self.fields {
            map.insert(k.clone(), v.to_json());
        }
        map
    }

    pub fn to_json(&self) -> JsonValue {
        JsonValue::Object(self.to_json_object())
    }
}

/// Core BSON value representation covering MongoDB wire protocol data types.
#[derive(Debug, Clone, PartialEq)]
pub enum BsonValue {
    Double(f64),
    String(String),
    Doc(BsonDoc),
    Array(Vec<BsonValue>),
    Binary(u8, Vec<u8>),
    ObjectId([u8; 12]),
    Bool(bool),
    DateTime(i64),
    Null,
    Regex(String, String),
    Int32(i32),
    Timestamp { time: u32, inc: u32 },
    Int64(i64),
    Decimal128([u8; 16]),
    MinKey,
    MaxKey,
}

impl BsonValue {
    pub fn type_name(&self) -> &'static str {
        match self {
            Self::Double(_) => "Double",
            Self::String(_) => "String",
            Self::Doc(_) => "Object",
            Self::Array(_) => "Array",
            Self::Binary(_, _) => "Binary",
            Self::ObjectId(_) => "ObjectId",
            Self::Bool(_) => "Boolean",
            Self::DateTime(_) => "Date",
            Self::Null => "Null",
            Self::Regex(_, _) => "RegExp",
            Self::Int32(_) => "Int32",
            Self::Timestamp { .. } => "Timestamp",
            Self::Int64(_) => "Int64",
            Self::Decimal128(_) => "Decimal128",
            Self::MinKey => "MinKey",
            Self::MaxKey => "MaxKey",
        }
    }

    pub fn from_json(val: &JsonValue) -> Self {
        match val {
            JsonValue::Null => Self::Null,
            JsonValue::Bool(b) => Self::Bool(*b),
            JsonValue::Number(n) => {
                if let Some(i) = n.as_i64() {
                    if let Ok(i32_val) = i32::try_from(i) {
                        Self::Int32(i32_val)
                    } else {
                        Self::Int64(i)
                    }
                } else if let Some(u) = n.as_u64() {
                    if let Ok(i32_val) = i32::try_from(u) {
                        Self::Int32(i32_val)
                    } else if let Ok(i64_val) = i64::try_from(u) {
                        Self::Int64(i64_val)
                    } else {
                        Self::Double(u as f64)
                    }
                } else {
                    Self::Double(n.as_f64().unwrap_or(0.0))
                }
            }
            JsonValue::String(s) => Self::String(s.clone()),
            JsonValue::Array(items) => {
                Self::Array(items.iter().map(Self::from_json).collect())
            }
            JsonValue::Object(obj) => {
                // Extended JSON v2 special wrappers
                if obj.len() == 1 {
                    if let Some(JsonValue::String(hex)) = obj.get("$oid") {
                        if let Some(oid) = decode_hex_12(hex) {
                            return Self::ObjectId(oid);
                        }
                    }
                    if let Some(date_val) = obj.get("$date") {
                        if let Some(ms) = parse_extended_date_ms(date_val) {
                            return Self::DateTime(ms);
                        }
                    }
                    if let Some(JsonValue::String(s)) = obj.get("$numberLong") {
                        if let Ok(n) = s.trim().parse::<i64>() {
                            return Self::Int64(n);
                        }
                    }
                    if let Some(JsonValue::String(s)) = obj.get("$numberInt") {
                        if let Ok(n) = s.trim().parse::<i32>() {
                            return Self::Int32(n);
                        }
                    }
                    if let Some(JsonValue::Object(bin_obj)) = obj.get("$binary") {
                        if let Some(JsonValue::String(b64)) = bin_obj.get("base64") {
                            if let Ok(bytes) = base64_decode(b64) {
                                let sub = bin_obj
                                    .get("subType")
                                    .and_then(JsonValue::as_str)
                                    .and_then(|s| u8::from_str_radix(s, 16).ok())
                                    .unwrap_or(0);
                                return Self::Binary(sub, bytes);
                            }
                        }
                    }
                    if let Some(JsonValue::Object(re_obj)) = obj.get("$regularExpression") {
                        let pat = re_obj
                            .get("pattern")
                            .and_then(JsonValue::as_str)
                            .unwrap_or_default()
                            .to_string();
                        let opts = re_obj
                            .get("options")
                            .and_then(JsonValue::as_str)
                            .unwrap_or_default()
                            .to_string();
                        return Self::Regex(pat, opts);
                    }
                    if obj.contains_key("$minKey") {
                        return Self::MinKey;
                    }
                    if obj.contains_key("$maxKey") {
                        return Self::MaxKey;
                    }
                }
                Self::Doc(BsonDoc::from_json_object(obj))
            }
        }
    }

    pub fn to_json(&self) -> JsonValue {
        match self {
            Self::Double(f) => serde_json::Number::from_f64(*f)
                .map(JsonValue::Number)
                .unwrap_or(JsonValue::Null),
            Self::String(s) => JsonValue::String(s.clone()),
            Self::Doc(d) => d.to_json(),
            Self::Array(items) => {
                JsonValue::Array(items.iter().map(Self::to_json).collect())
            }
            Self::Binary(sub, bytes) => serde_json::json!({
                "$binary": {
                    "base64": base64_encode(bytes),
                    "subType": format!("{sub:02x}")
                }
            }),
            Self::ObjectId(oid) => serde_json::json!({ "$oid": encode_hex(oid) }),
            Self::Bool(b) => JsonValue::Bool(*b),
            Self::DateTime(ms) => {
                let formatted = DateTime::<Utc>::from_timestamp_millis(*ms)
                    .map(|dt| dt.to_rfc3339())
                    .unwrap_or_else(|| ms.to_string());
                serde_json::json!({ "$date": formatted })
            }
            Self::Null => JsonValue::Null,
            Self::Regex(pat, opts) => serde_json::json!({
                "$regularExpression": { "pattern": pat, "options": opts }
            }),
            Self::Int32(n) => JsonValue::from(*n),
            Self::Timestamp { time, inc } => serde_json::json!({
                "$timestamp": { "t": time, "i": inc }
            }),
            Self::Int64(n) => i64_to_json(*n),
            Self::Decimal128(raw) => serde_json::json!({
                "$numberDecimal": format!("0x{}", encode_hex(raw))
            }),
            Self::MinKey => serde_json::json!({ "$minKey": 1 }),
            Self::MaxKey => serde_json::json!({ "$maxKey": 1 }),
        }
    }
}

fn parse_extended_date_ms(val: &JsonValue) -> Option<i64> {
    match val {
        JsonValue::Number(n) => n.as_i64(),
        JsonValue::String(s) => DateTime::parse_from_rfc3339(s.trim())
            .ok()
            .map(|dt| dt.timestamp_millis())
            .or_else(|| s.trim().parse::<i64>().ok()),
        JsonValue::Object(map) => map
            .get("$numberLong")
            .and_then(JsonValue::as_str)
            .and_then(|s| s.trim().parse::<i64>().ok()),
        _ => None,
    }
}

fn encode_hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        use std::fmt::Write as _;
        let _ = write!(&mut out, "{b:02x}");
    }
    out
}

fn decode_hex_12(hex: &str) -> Option<[u8; 12]> {
    let trimmed = hex.trim();
    if trimmed.len() != 24 {
        return None;
    }
    let mut out = [0u8; 12];
    for (idx, slot) in out.iter_mut().enumerate() {
        *slot = u8::from_str_radix(&trimmed[idx * 2..idx * 2 + 2], 16).ok()?;
    }
    Some(out)
}

/// Encodes a `BsonDoc` into standard little-endian BSON bytes.
pub fn encode_bson_doc(doc: &BsonDoc) -> CoreResult<Vec<u8>> {
    let mut buf = Vec::with_capacity(128);
    encode_bson_doc_into(doc, &mut buf, 0)?;
    Ok(buf)
}

fn encode_bson_doc_into(doc: &BsonDoc, out: &mut Vec<u8>, depth: usize) -> CoreResult<()> {
    if depth > MAX_BSON_DEPTH {
        return Err(CoreError::ParseError(
            "BSON nesting depth exceeded maximum limit".to_string(),
        ));
    }
    let start = out.len();
    out.extend_from_slice(&0i32.to_le_bytes());

    for (key, value) in &doc.fields {
        if key.contains('\0') {
            return Err(CoreError::ParseError(
                "BSON field key must not contain NUL byte".to_string(),
            ));
        }
        encode_bson_element(key, value, out, depth)?;
    }

    out.push(0x00);
    let total_len = i32::try_from(out.len() - start).map_err(|_| {
        CoreError::ParseError("BSON document exceeds 2GB protocol limit".to_string())
    })?;
    out[start..start + 4].copy_from_slice(&total_len.to_le_bytes());
    Ok(())
}

fn write_cstring(s: &str, out: &mut Vec<u8>) -> CoreResult<()> {
    if s.contains('\0') {
        return Err(CoreError::ParseError(
            "BSON cstring must not contain NUL byte".to_string(),
        ));
    }
    out.extend_from_slice(s.as_bytes());
    out.push(0x00);
    Ok(())
}

fn encode_bson_element(
    key: &str,
    value: &BsonValue,
    out: &mut Vec<u8>,
    depth: usize,
) -> CoreResult<()> {
    match value {
        BsonValue::Double(f) => {
            out.push(0x01);
            write_cstring(key, out)?;
            out.extend_from_slice(&f.to_le_bytes());
        }
        BsonValue::String(s) => {
            out.push(0x02);
            write_cstring(key, out)?;
            let len = i32::try_from(s.len() + 1).map_err(|_| {
                CoreError::ParseError("BSON string length overflow".to_string())
            })?;
            out.extend_from_slice(&len.to_le_bytes());
            out.extend_from_slice(s.as_bytes());
            out.push(0x00);
        }
        BsonValue::Doc(sub) => {
            out.push(0x03);
            write_cstring(key, out)?;
            encode_bson_doc_into(sub, out, depth + 1)?;
        }
        BsonValue::Array(items) => {
            out.push(0x04);
            write_cstring(key, out)?;
            let mut arr_doc = BsonDoc::new();
            for (idx, item) in items.iter().enumerate() {
                arr_doc.push(idx.to_string(), item.clone());
            }
            encode_bson_doc_into(&arr_doc, out, depth + 1)?;
        }
        BsonValue::Binary(sub, bytes) => {
            out.push(0x05);
            write_cstring(key, out)?;
            let len = i32::try_from(bytes.len()).map_err(|_| {
                CoreError::ParseError("BSON binary length overflow".to_string())
            })?;
            out.extend_from_slice(&len.to_le_bytes());
            out.push(*sub);
            out.extend_from_slice(bytes);
        }
        BsonValue::ObjectId(oid) => {
            out.push(0x07);
            write_cstring(key, out)?;
            out.extend_from_slice(oid);
        }
        BsonValue::Bool(b) => {
            out.push(0x08);
            write_cstring(key, out)?;
            out.push(u8::from(*b));
        }
        BsonValue::DateTime(ms) => {
            out.push(0x09);
            write_cstring(key, out)?;
            out.extend_from_slice(&ms.to_le_bytes());
        }
        BsonValue::Null => {
            out.push(0x0A);
            write_cstring(key, out)?;
        }
        BsonValue::Regex(pat, opts) => {
            out.push(0x0B);
            write_cstring(key, out)?;
            write_cstring(pat, out)?;
            write_cstring(opts, out)?;
        }
        BsonValue::Int32(n) => {
            out.push(0x10);
            write_cstring(key, out)?;
            out.extend_from_slice(&n.to_le_bytes());
        }
        BsonValue::Timestamp { time, inc } => {
            out.push(0x11);
            write_cstring(key, out)?;
            out.extend_from_slice(&inc.to_le_bytes());
            out.extend_from_slice(&time.to_le_bytes());
        }
        BsonValue::Int64(n) => {
            out.push(0x12);
            write_cstring(key, out)?;
            out.extend_from_slice(&n.to_le_bytes());
        }
        BsonValue::Decimal128(raw) => {
            out.push(0x13);
            write_cstring(key, out)?;
            out.extend_from_slice(raw);
        }
        BsonValue::MinKey => {
            out.push(0xFF);
            write_cstring(key, out)?;
        }
        BsonValue::MaxKey => {
            out.push(0x7F);
            write_cstring(key, out)?;
        }
    }
    Ok(())
}

/// Decodes a standard BSON document from `data`, returning `(doc, bytes_consumed)`.
pub fn decode_bson_doc(data: &[u8]) -> CoreResult<(BsonDoc, usize)> {
    decode_bson_doc_inner(data, 0)
}

fn read_i32_le(data: &[u8], pos: &mut usize) -> CoreResult<i32> {
    let end = pos
        .checked_add(4)
        .ok_or_else(|| CoreError::ParseError("BSON offset overflow".to_string()))?;
    if end > data.len() {
        return Err(CoreError::ParseError(
            "Unexpected EOF reading BSON int32".to_string(),
        ));
    }
    let val = i32::from_le_bytes([data[*pos], data[*pos + 1], data[*pos + 2], data[*pos + 3]]);
    *pos = end;
    Ok(val)
}

fn read_u32_le(data: &[u8], pos: &mut usize) -> CoreResult<u32> {
    let end = pos
        .checked_add(4)
        .ok_or_else(|| CoreError::ParseError("BSON offset overflow".to_string()))?;
    if end > data.len() {
        return Err(CoreError::ParseError(
            "Unexpected EOF reading BSON uint32".to_string(),
        ));
    }
    let val = u32::from_le_bytes([data[*pos], data[*pos + 1], data[*pos + 2], data[*pos + 3]]);
    *pos = end;
    Ok(val)
}

fn read_i64_le(data: &[u8], pos: &mut usize) -> CoreResult<i64> {
    let end = pos
        .checked_add(8)
        .ok_or_else(|| CoreError::ParseError("BSON offset overflow".to_string()))?;
    if end > data.len() {
        return Err(CoreError::ParseError(
            "Unexpected EOF reading BSON int64".to_string(),
        ));
    }
    let mut arr = [0u8; 8];
    arr.copy_from_slice(&data[*pos..end]);
    *pos = end;
    Ok(i64::from_le_bytes(arr))
}

fn read_f64_le(data: &[u8], pos: &mut usize) -> CoreResult<f64> {
    let end = pos
        .checked_add(8)
        .ok_or_else(|| CoreError::ParseError("BSON offset overflow".to_string()))?;
    if end > data.len() {
        return Err(CoreError::ParseError(
            "Unexpected EOF reading BSON double".to_string(),
        ));
    }
    let mut arr = [0u8; 8];
    arr.copy_from_slice(&data[*pos..end]);
    *pos = end;
    Ok(f64::from_le_bytes(arr))
}

fn read_cstring(data: &[u8], pos: &mut usize, limit: usize) -> CoreResult<String> {
    let slice = data
        .get(*pos..limit)
        .ok_or_else(|| CoreError::ParseError("Unexpected EOF reading BSON cstring".to_string()))?;
    let nul_offset = slice
        .iter()
        .position(|&b| b == 0)
        .ok_or_else(|| CoreError::ParseError("Unterminated BSON cstring".to_string()))?;
    let s = String::from_utf8_lossy(&slice[..nul_offset]).into_owned();
    *pos += nul_offset + 1;
    Ok(s)
}

fn read_bson_string(data: &[u8], pos: &mut usize, limit: usize) -> CoreResult<String> {
    let len = read_i32_le(data, pos)?;
    if len < 1 {
        return Err(CoreError::ParseError(format!(
            "Invalid BSON string length: {len}"
        )));
    }
    let ulen = len as usize;
    let end = pos
        .checked_add(ulen)
        .ok_or_else(|| CoreError::ParseError("BSON string length overflow".to_string()))?;
    if end > limit {
        return Err(CoreError::ParseError(
            "BSON string extends past document boundary".to_string(),
        ));
    }
    let s = String::from_utf8_lossy(&data[*pos..end - 1]).into_owned();
    *pos = end;
    Ok(s)
}

fn decode_bson_doc_inner(data: &[u8], depth: usize) -> CoreResult<(BsonDoc, usize)> {
    if depth > MAX_BSON_DEPTH {
        return Err(CoreError::ParseError(
            "BSON nesting depth exceeded maximum limit".to_string(),
        ));
    }
    let mut pos = 0usize;
    let doc_len = read_i32_le(data, &mut pos)?;
    if doc_len < 5 {
        return Err(CoreError::ParseError(format!(
            "Invalid BSON document length: {doc_len}"
        )));
    }
    let total = doc_len as usize;
    if total > data.len() {
        return Err(CoreError::ParseError(format!(
            "Truncated BSON document: need {total} bytes, got {}",
            data.len()
        )));
    }
    let body_end = total - 1;
    if data[body_end] != 0x00 {
        return Err(CoreError::ParseError(
            "BSON document missing trailing NUL terminator".to_string(),
        ));
    }

    let mut doc = BsonDoc::new();
    while pos < body_end {
        let elem_type = data[pos];
        pos += 1;
        let key = read_cstring(data, &mut pos, body_end)?;
        let value = match elem_type {
            0x01 => BsonValue::Double(read_f64_le(data, &mut pos)?),
            0x02 | 0x0D | 0x0E => BsonValue::String(read_bson_string(data, &mut pos, body_end)?),
            0x03 => {
                let (sub, consumed) = decode_bson_doc_inner(&data[pos..body_end], depth + 1)?;
                pos += consumed;
                BsonValue::Doc(sub)
            }
            0x04 => {
                let (arr_doc, consumed) = decode_bson_doc_inner(&data[pos..body_end], depth + 1)?;
                pos += consumed;
                BsonValue::Array(arr_doc.fields.into_iter().map(|(_, v)| v).collect())
            }
            0x05 => {
                let len = read_i32_le(data, &mut pos)?;
                if len < 0 || pos + 1 + (len as usize) > body_end {
                    return Err(CoreError::ParseError("Invalid BSON binary length".to_string()));
                }
                let sub = data[pos];
                pos += 1;
                let ulen = len as usize;
                let bytes = data[pos..pos + ulen].to_vec();
                pos += ulen;
                BsonValue::Binary(sub, bytes)
            }
            0x06 | 0x0A => BsonValue::Null,
            0x07 => {
                if pos + 12 > body_end {
                    return Err(CoreError::ParseError("Truncated BSON ObjectId".to_string()));
                }
                let mut oid = [0u8; 12];
                oid.copy_from_slice(&data[pos..pos + 12]);
                pos += 12;
                BsonValue::ObjectId(oid)
            }
            0x08 => {
                if pos >= body_end {
                    return Err(CoreError::ParseError("Truncated BSON boolean".to_string()));
                }
                let b = data[pos] != 0;
                pos += 1;
                BsonValue::Bool(b)
            }
            0x09 => BsonValue::DateTime(read_i64_le(data, &mut pos)?),
            0x0B => {
                let pat = read_cstring(data, &mut pos, body_end)?;
                let opts = read_cstring(data, &mut pos, body_end)?;
                BsonValue::Regex(pat, opts)
            }
            0x0C => {
                let ns = read_bson_string(data, &mut pos, body_end)?;
                if pos + 12 > body_end {
                    return Err(CoreError::ParseError("Truncated BSON DBPointer".to_string()));
                }
                pos += 12;
                BsonValue::String(ns)
            }
            0x0F => {
                let code_w_s_len = read_i32_le(data, &mut pos)?;
                if code_w_s_len < 5 {
                    return Err(CoreError::ParseError("Invalid BSON CodeWScope length".to_string()));
                }
                let rem = (code_w_s_len as usize).saturating_sub(4);
                let end = pos + rem;
                if end > body_end {
                    return Err(CoreError::ParseError("Truncated BSON CodeWScope".to_string()));
                }
                let code = read_bson_string(data, &mut pos, end)?;
                pos = end;
                BsonValue::String(code)
            }
            0x10 => BsonValue::Int32(read_i32_le(data, &mut pos)?),
            0x11 => {
                let inc = read_u32_le(data, &mut pos)?;
                let time = read_u32_le(data, &mut pos)?;
                BsonValue::Timestamp { time, inc }
            }
            0x12 => BsonValue::Int64(read_i64_le(data, &mut pos)?),
            0x13 => {
                if pos + 16 > body_end {
                    return Err(CoreError::ParseError("Truncated BSON Decimal128".to_string()));
                }
                let mut raw = [0u8; 16];
                raw.copy_from_slice(&data[pos..pos + 16]);
                pos += 16;
                BsonValue::Decimal128(raw)
            }
            0xFF => BsonValue::MinKey,
            0x7F => BsonValue::MaxKey,
            other => {
                return Err(CoreError::ParseError(format!(
                    "Unsupported BSON element type 0x{other:02x} for key '{key}'"
                )));
            }
        };
        doc.push(key, value);
    }

    Ok((doc, total))
}

// ============================================================================
// Pure-Rust Crypto Helpers (HMAC-SHA256, PBKDF2-HMAC-SHA256, Base64)
// ============================================================================

fn sha256_bytes(data: &[u8]) -> [u8; 32] {
    let mut hasher = Sha256::new();
    hasher.update(data);
    let out = hasher.finalize();
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&out);
    arr
}

/// RFC 2104 HMAC-SHA256 built directly on `sha2::Sha256` (zero extra dependencies).
pub fn hmac_sha256(key: &[u8], data: &[u8]) -> [u8; 32] {
    const BLOCK_SIZE: usize = 64;
    let mut block_key = [0u8; BLOCK_SIZE];
    if key.len() > BLOCK_SIZE {
        let hashed = sha256_bytes(key);
        block_key[..32].copy_from_slice(&hashed);
    } else {
        block_key[..key.len()].copy_from_slice(key);
    }

    let mut ipad = [0x36u8; BLOCK_SIZE];
    let mut opad = [0x5Cu8; BLOCK_SIZE];
    for i in 0..BLOCK_SIZE {
        ipad[i] ^= block_key[i];
        opad[i] ^= block_key[i];
    }

    let mut inner = Sha256::new();
    inner.update(ipad);
    inner.update(data);
    let inner_digest = inner.finalize();

    let mut outer = Sha256::new();
    outer.update(opad);
    outer.update(inner_digest);
    let out = outer.finalize();
    let mut arr = [0u8; 32];
    arr.copy_from_slice(&out);
    arr
}

/// RFC 2898 PBKDF2-HMAC-SHA256 producing a 32-byte key (single block, sufficient for SCRAM-SHA-256).
pub fn pbkdf2_hmac_sha256(password: &[u8], salt: &[u8], iterations: u32) -> [u8; 32] {
    let mut salt_block = Vec::with_capacity(salt.len() + 4);
    salt_block.extend_from_slice(salt);
    salt_block.extend_from_slice(&1u32.to_be_bytes());

    let mut u = hmac_sha256(password, &salt_block);
    let mut result = u;
    for _ in 1..iterations {
        u = hmac_sha256(password, &u);
        for (dst, src) in result.iter_mut().zip(u.iter()) {
            *dst ^= *src;
        }
    }
    result
}

const B64_TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64_encode(input: &[u8]) -> String {
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    let mut i = 0;
    while i < input.len() {
        let b0 = input[i];
        let b1 = if i + 1 < input.len() { input[i + 1] } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] } else { 0 };

        out.push(B64_TABLE[(b0 >> 2) as usize] as char);
        out.push(B64_TABLE[(((b0 & 0x03) << 4) | (b1 >> 4)) as usize] as char);
        if i + 1 < input.len() {
            out.push(B64_TABLE[(((b1 & 0x0F) << 2) | (b2 >> 6)) as usize] as char);
        } else {
            out.push('=');
        }
        if i + 2 < input.len() {
            out.push(B64_TABLE[(b2 & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
        i += 3;
    }
    out
}

fn base64_decode(input: &str) -> CoreResult<Vec<u8>> {
    let clean: Vec<u8> = input
        .bytes()
        .filter(|b| !b.is_ascii_whitespace())
        .collect();
    if (clean.len() & 3) != 0 {
        return Err(CoreError::ParseError("Invalid base64 length".to_string()));
    }
    let val_of = |c: u8| -> CoreResult<u8> {
        match c {
            b'A'..=b'Z' => Ok(c - b'A'),
            b'a'..=b'z' => Ok(c - b'a' + 26),
            b'0'..=b'9' => Ok(c - b'0' + 52),
            b'+' => Ok(62),
            b'/' => Ok(63),
            _ => Err(CoreError::ParseError(format!(
                "Invalid base64 byte: 0x{c:02x}"
            ))),
        }
    };
    let mut out = Vec::with_capacity((clean.len() / 4) * 3);
    let mut idx = 0usize;
    while idx + 4 <= clean.len() {
        let chunk = &clean[idx..idx + 4];
        idx += 4;
        let c0 = val_of(chunk[0])?;
        let c1 = val_of(chunk[1])?;
        out.push((c0 << 2) | (c1 >> 4));
        if chunk[2] != b'=' {
            let c2 = val_of(chunk[2])?;
            out.push((c1 << 4) | (c2 >> 2));
            if chunk[3] != b'=' {
                let c3 = val_of(chunk[3])?;
                out.push((c2 << 6) | c3);
            }
        }
    }
    Ok(out)
}

fn ct_eq_32(a: &[u8], b: &[u8; 32]) -> bool {
    if a.len() != 32 {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn scram_escape_username(username: &str) -> String {
    username.replace('=', "=3D").replace(',', "=2C")
}

/// Computes SCRAM-SHA-256 client-final message and expected server signature from server-first challenge.
pub fn scram_sha256_client_final(
    client_first_bare: &str,
    client_nonce: &str,
    server_first: &str,
    password: &str,
) -> CoreResult<(String, [u8; 32])> {
    let mut combined_nonce = None;
    let mut salt_b64 = None;
    let mut iterations = None;

    for part in server_first.split(',') {
        if let Some(v) = part.strip_prefix("r=") {
            combined_nonce = Some(v);
        } else if let Some(v) = part.strip_prefix("s=") {
            salt_b64 = Some(v);
        } else if let Some(v) = part.strip_prefix("i=") {
            iterations = v.parse::<u32>().ok();
        }
    }

    let r = combined_nonce
        .ok_or_else(|| CoreError::AuthRequired("SCRAM-SHA-256 响应缺少 nonce (r)".to_string()))?;
    if !r.starts_with(client_nonce) {
        return Err(CoreError::AuthRequired(
            "SCRAM-SHA-256 服务端 nonce 前缀不匹配".to_string(),
        ));
    }
    let salt_raw = salt_b64
        .ok_or_else(|| CoreError::AuthRequired("SCRAM-SHA-256 响应缺少 salt (s)".to_string()))?;
    let salt = base64_decode(salt_raw)?;
    let iters = iterations
        .filter(|&i| (4_096..=1_000_000).contains(&i))
        .ok_or_else(|| CoreError::AuthRequired("SCRAM-SHA-256 迭代次数超出安全范围".to_string()))?;

    let salted_password = pbkdf2_hmac_sha256(password.as_bytes(), &salt, iters);
    let client_key = hmac_sha256(&salted_password, b"Client Key");
    let stored_key = sha256_bytes(&client_key);

    let client_final_no_proof = format!("c=biws,r={r}");
    let auth_msg = format!("{client_first_bare},{server_first},{client_final_no_proof}");
    let client_sig = hmac_sha256(&stored_key, auth_msg.as_bytes());
    let mut proof = [0u8; 32];
    for i in 0..32 {
        proof[i] = client_key[i] ^ client_sig[i];
    }

    let server_key = hmac_sha256(&salted_password, b"Server Key");
    let expected_server_sig = hmac_sha256(&server_key, auth_msg.as_bytes());

    let client_final = format!("{client_final_no_proof},p={}", base64_encode(&proof));
    Ok((client_final, expected_server_sig))
}

// ============================================================================
// Wire Protocol OP_MSG Framing
// ============================================================================

/// Encodes a BSON command document into a MongoDB `OP_MSG` (opcode 2013) frame.
pub fn encode_op_msg(request_id: i32, command_doc: &BsonDoc) -> CoreResult<Vec<u8>> {
    let body = encode_bson_doc(command_doc)?;
    let total_len = 16usize + 4 + 1 + body.len();
    let msg_len = i32::try_from(total_len).map_err(|_| {
        CoreError::ParseError("MongoDB OP_MSG packet length overflow".to_string())
    })?;
    let mut frame = Vec::with_capacity(total_len);
    frame.extend_from_slice(&msg_len.to_le_bytes());
    frame.extend_from_slice(&request_id.to_le_bytes());
    frame.extend_from_slice(&0i32.to_le_bytes()); // responseTo
    frame.extend_from_slice(&OP_MSG.to_le_bytes());
    frame.extend_from_slice(&0u32.to_le_bytes()); // flagBits = 0
    frame.push(0x00); // section kind 0 (Body)
    frame.extend_from_slice(&body);
    Ok(frame)
}

/// Decodes a MongoDB `OP_MSG` (or legacy `OP_REPLY`) frame payload (after the 16-byte header).
pub fn decode_wire_reply(opcode: i32, payload: &[u8]) -> CoreResult<BsonDoc> {
    if opcode == OP_MSG {
        if payload.len() < 5 {
            return Err(CoreError::ParseError(
                "Truncated MongoDB OP_MSG reply".to_string(),
            ));
        }
        let flags = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
        let checksum_present = (flags & 1) != 0;
        let end = if checksum_present {
            payload.len().saturating_sub(4)
        } else {
            payload.len()
        };
        let mut pos = 4usize;
        let mut primary_doc: Option<BsonDoc> = None;

        while pos < end {
            let kind = payload[pos];
            pos += 1;
            match kind {
                0 => {
                    let (doc, consumed) = decode_bson_doc(&payload[pos..end])?;
                    pos += consumed;
                    if primary_doc.is_none() {
                        primary_doc = Some(doc);
                    }
                }
                1 => {
                    let seq_size = read_i32_le(payload, &mut pos)?;
                    if seq_size < 4 {
                        return Err(CoreError::ParseError(
                            "Invalid OP_MSG document sequence size".to_string(),
                        ));
                    }
                    let seq_end = pos + (seq_size as usize - 4);
                    if seq_end > end {
                        return Err(CoreError::ParseError(
                            "Truncated OP_MSG document sequence".to_string(),
                        ));
                    }
                    let _ident = read_cstring(payload, &mut pos, seq_end)?;
                    pos = seq_end;
                }
                other => {
                    return Err(CoreError::ParseError(format!(
                        "Unsupported OP_MSG section kind: {other}"
                    )));
                }
            }
        }
        primary_doc.ok_or_else(|| {
            CoreError::ParseError("MongoDB OP_MSG response contained no body document".to_string())
        })
    } else if opcode == OP_REPLY {
        // Legacy OP_REPLY: responseFlags(4) + cursorID(8) + startingFrom(4) + numberReturned(4) = 20 bytes
        if payload.len() < 20 {
            return Err(CoreError::ParseError("Truncated legacy OP_REPLY".to_string()));
        }
        let (doc, _) = decode_bson_doc(&payload[20..])?;
        Ok(doc)
    } else {
        Err(CoreError::ParseError(format!(
            "Unsupported MongoDB wire response opcode: {opcode}"
        )))
    }
}

// ============================================================================
// Transport Stream (Plain TCP / Native TLS / Rustls)
// ============================================================================

enum RawMongoStream {
    Plain(TcpStream),
    #[cfg(feature = "tls-native")]
    Tls(Box<TlsStream<TcpStream>>),
    #[cfg(all(feature = "tls-rustls", not(feature = "tls-native")))]
    Tls(Box<RustlsTlsStream<TcpStream>>),
}

impl AsyncRead for RawMongoStream {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<std::io::Result<()>> {
        match self.get_mut() {
            Self::Plain(s) => Pin::new(s).poll_read(cx, buf),
            Self::Tls(s) => Pin::new(&mut **s).poll_read(cx, buf),
        }
    }
}

impl AsyncWrite for RawMongoStream {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<std::io::Result<usize>> {
        match self.get_mut() {
            Self::Plain(s) => Pin::new(s).poll_write(cx, buf),
            Self::Tls(s) => Pin::new(&mut **s).poll_write(cx, buf),
        }
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        match self.get_mut() {
            Self::Plain(s) => Pin::new(s).poll_flush(cx),
            Self::Tls(s) => Pin::new(&mut **s).poll_flush(cx),
        }
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<std::io::Result<()>> {
        match self.get_mut() {
            Self::Plain(s) => Pin::new(s).poll_shutdown(cx),
            Self::Tls(s) => Pin::new(&mut **s).poll_shutdown(cx),
        }
    }
}

#[derive(Debug, Clone)]
struct MongoEndpoint {
    host: String,
    port: u16,
    connect_host: String,
    connect_port: u16,
    seeds: Vec<(String, u16)>,
    default_db: String,
    auth_source: String,
    #[allow(dead_code)]
    replica_set: Option<String>,
    username: Option<String>,
    password: Option<String>,
    use_tls: bool,
    #[cfg_attr(not(feature = "tls-native"), allow(dead_code))]
    ssl_mode: Option<String>,
    ca_cert: Option<String>,
    via_ssh_tunnel: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedMongoSeeds {
    pub is_srv: bool,
    pub seeds: Vec<(String, u16)>,
    pub default_db: String,
    pub auth_source: String,
    pub replica_set: Option<String>,
    pub use_tls: bool,
}

fn parse_single_host_port(raw: &str, default_port: u16) -> Option<(String, u16)> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    if let Some(rest) = trimmed.strip_prefix('[') {
        if let Some((ipv6, after)) = rest.split_once(']') {
            let port = after
                .strip_prefix(':')
                .and_then(|p| p.parse::<u16>().ok())
                .unwrap_or(default_port);
            return Some((ipv6.to_string(), port));
        }
    }
    if let Some((h, p)) = trimmed.rsplit_once(':') {
        if !h.is_empty() && !h.contains(':') {
            if let Ok(port) = p.parse::<u16>() {
                return Some((h.trim().to_string(), port));
            }
        }
    }
    Some((trimmed.to_string(), default_port))
}

fn parse_comma_seeds(raw: &str, default_port: u16) -> Vec<(String, u16)> {
    let mut out = Vec::new();
    for item in raw.split(',') {
        if let Some(hp) = parse_single_host_port(item, default_port) {
            if !out.contains(&hp) {
                out.push(hp);
            }
        }
    }
    out
}

/// Parses `mongodb://` / `mongodb+srv://` URIs and multi-seed comma-separated hosts from `DirectConfig`.
pub fn parse_mongo_connection_seeds(config: &DirectConfig) -> ParsedMongoSeeds {
    let default_port = config.port.unwrap_or(27017);
    let mut seeds: Vec<(String, u16)> = config
        .host
        .as_deref()
        .map(|h| parse_comma_seeds(h, default_port))
        .unwrap_or_default();
    let mut default_db = config
        .database
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or("admin")
        .to_string();
    let mut auth_source = config
        .driver_properties
        .get("authSource")
        .or_else(|| config.driver_properties.get("auth_source"))
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| "admin".to_string());
    let mut replica_set = config
        .driver_properties
        .get("replicaSet")
        .or_else(|| config.driver_properties.get("replica_set"))
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());

    let trimmed_url = config.jdbc_url.trim();
    let url_low = trimmed_url.to_ascii_lowercase();
    let is_srv = url_low.starts_with("mongodb+srv://");
    let mut use_tls = config.ssl.as_ref().is_some_and(|s| s.enabled)
        || is_srv
        || url_low.contains("tls=true")
        || url_low.contains("ssl=true")
        || config
            .driver_properties
            .get("tls")
            .or_else(|| config.driver_properties.get("ssl"))
            .is_some_and(|v| v.eq_ignore_ascii_case("true") || v == "1");

    let stripped_uri = if is_srv {
        trimmed_url.get("mongodb+srv://".len()..)
    } else if url_low.starts_with("mongodb://") {
        trimmed_url.get("mongodb://".len()..)
    } else {
        None
    };

    if let Some(uri) = stripped_uri {
        let (before_q, query) = uri.split_once('?').unwrap_or((uri, ""));
        let (authority, path_db) = before_q.split_once('/').unwrap_or((before_q, ""));
        let host_port = authority
            .rsplit_once('@')
            .map(|(_, hp)| hp)
            .unwrap_or(authority);

        let uri_seeds = parse_comma_seeds(host_port, default_port);
        if !uri_seeds.is_empty() && (seeds.is_empty() || uri_seeds.len() > 1 || is_srv) {
            seeds = uri_seeds;
        }
        if !path_db.trim().is_empty()
            && config
                .database
                .as_deref()
                .map(str::trim)
                .unwrap_or("")
                .is_empty()
        {
            default_db = path_db.trim().to_string();
        }
        for pair in query.split('&') {
            if let Some((k, v)) = pair.split_once('=') {
                let val = v.trim();
                if val.is_empty() {
                    continue;
                }
                if k.eq_ignore_ascii_case("authSource") {
                    auth_source = val.to_string();
                } else if k.eq_ignore_ascii_case("replicaSet") {
                    replica_set = Some(val.to_string());
                } else if k.eq_ignore_ascii_case("tls") || k.eq_ignore_ascii_case("ssl") {
                    if val.eq_ignore_ascii_case("false") || val == "0" {
                        use_tls = false;
                    } else if val.eq_ignore_ascii_case("true") || val == "1" {
                        use_tls = true;
                    }
                }
            }
        }
    }

    if seeds.is_empty() {
        seeds.push(("127.0.0.1".to_string(), default_port));
    }

    ParsedMongoSeeds {
        is_srv,
        seeds,
        default_db,
        auth_source,
        replica_set,
        use_tls,
    }
}

/// Parses DNS SRV output from `nslookup -type=SRV` (Windows) or `dig +short SRV` (Unix/macOS)
/// into `(hostname, port)` seed endpoints sorted by SRV priority.
pub fn parse_srv_lookup_output(output: &str) -> Vec<(String, u16)> {
    let mut records: Vec<(u16, String, u16)> = Vec::new();
    let mut cur_prio = 0u16;
    let mut cur_port: Option<u16> = None;

    for raw_line in output.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        let low = line.to_ascii_lowercase();
        // Unix `dig +short SRV`: "<priority> <weight> <port> <target.>"
        let parts: Vec<&str> = line.split_whitespace().collect();
        if parts.len() == 4 {
            if let (Ok(prio), Ok(_weight), Ok(port)) = (
                parts[0].parse::<u16>(),
                parts[1].parse::<u16>(),
                parts[2].parse::<u16>(),
            ) {
                let target = parts[3].trim_end_matches('.').to_string();
                if !target.is_empty() {
                    records.push((prio, target, port));
                    continue;
                }
            }
        }
        // Windows `nslookup -type=SRV` multi-line format:
        //   priority       = 0
        //   weight         = 0
        //   port           = 27017
        //   svr hostname   = cluster-shard-00-00.example.mongodb.net
        if low.starts_with("priority") {
            if let Some((_, v)) = line.split_once('=') {
                cur_prio = v.trim().parse::<u16>().unwrap_or(0);
            }
        } else if low.starts_with("port") {
            if let Some((_, v)) = line.split_once('=') {
                cur_port = v.trim().parse::<u16>().ok();
            }
        } else if low.starts_with("svr hostname") {
            if let Some((_, v)) = line.split_once('=') {
                let target = v.trim().trim_end_matches('.').to_string();
                if !target.is_empty() {
                    records.push((cur_prio, target, cur_port.unwrap_or(27017)));
                    cur_port = None;
                }
            }
        }
    }

    records.sort_by_key(|(prio, _, _)| *prio);
    let mut out = Vec::new();
    for (_, host, port) in records {
        let item = (host, port);
        if !out.contains(&item) {
            out.push(item);
        }
    }
    out
}

fn is_safe_dns_hostname(host: &str) -> bool {
    !host.is_empty()
        && host.len() <= 253
        && !host.starts_with('-')
        && host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
}

async fn resolve_mongo_srv_hosts(srv_host: &str) -> Vec<(String, u16)> {
    #[cfg(target_env = "ohos")]
    {
        let _ = srv_host;
        Vec::new()
    }

    #[cfg(not(target_env = "ohos"))]
    {
        if !is_safe_dns_hostname(srv_host) {
            return Vec::new();
        }
        let query = format!("_mongodb._tcp.{srv_host}");
        let fut = tokio::task::spawn_blocking(move || {
            #[cfg(target_os = "windows")]
            let mut cmd = {
                let mut c = std::process::Command::new("nslookup");
                c.arg("-type=SRV").arg(&query);
                crate::local_driver_registry::configure_hidden_command(&mut c);
                c
            };
            #[cfg(not(target_os = "windows"))]
            let mut cmd = {
                let mut c = std::process::Command::new("dig");
                c.args(["+short", "SRV"]).arg(&query);
                c
            };
            let Ok(out) = cmd.output() else {
                return Vec::new();
            };
            if !out.status.success() {
                return Vec::new();
            }
            let text = String::from_utf8_lossy(&out.stdout);
            parse_srv_lookup_output(&text)
        });
        match tokio::time::timeout(Duration::from_secs(3), fut).await {
            Ok(Ok(hosts)) => hosts,
            _ => Vec::new(),
        }
    }
}

#[cfg(feature = "tls-native")]
async fn connect_mongo_tls(tcp: TcpStream, ep: &MongoEndpoint) -> CoreResult<RawMongoStream> {
    let mut builder = NativeTlsConnector::builder();
    if let Some(ref ca_path) = ep.ca_cert {
        let pem = std::fs::read(ca_path).map_err(|e| {
            CoreError::InvalidConfig(format!("读取 MongoDB SSL CA 证书失败 ({ca_path}): {e}"))
        })?;
        let cert = Certificate::from_pem(&pem).map_err(|e| {
            CoreError::InvalidConfig(format!("解析 MongoDB SSL CA 证书失败: {e}"))
        })?;
        builder.add_root_certificate(cert);
    }
    match ep.ssl_mode.as_deref().map(|s| s.trim().to_ascii_lowercase()).as_deref() {
        Some("insecure" | "skip-verify" | "skip_verify" | "no-verify" | "disable") => {
            builder.danger_accept_invalid_certs(true);
            builder.danger_accept_invalid_hostnames(true);
        }
        Some("verify-ca" | "verify_ca") => {
            builder.danger_accept_invalid_hostnames(true);
        }
        _ => {}
    }
    let connector = builder
        .build()
        .map_err(|e| CoreError::Transport(format!("MongoDB TLS 初始化失败: {e}")))?;
    let tls = tokio::time::timeout(IO_TIMEOUT, TlsConnector::from(connector).connect(&ep.host, tcp))
        .await
        .map_err(|_| CoreError::Transport("MongoDB TLS 握手超时".to_string()))?
        .map_err(|e| CoreError::Transport(format!("MongoDB TLS 握手失败: {e}")))?;
    Ok(RawMongoStream::Tls(Box::new(tls)))
}

#[cfg(all(feature = "tls-rustls", not(feature = "tls-native")))]
async fn connect_mongo_tls(tcp: TcpStream, ep: &MongoEndpoint) -> CoreResult<RawMongoStream> {
    crate::ensure_tls_provider();
    #[allow(deprecated)]
    let provider = std::sync::Arc::new(rustls::crypto::ring::default_provider());
    let mut root_store = rustls::RootCertStore::empty();
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    if let Some(ref ca_path) = ep.ca_cert {
        let pem = std::fs::read(ca_path).map_err(|e| {
            CoreError::InvalidConfig(format!("读取 MongoDB SSL CA 证书失败 ({ca_path}): {e}"))
        })?;
        let mut cursor = std::io::Cursor::new(pem);
        let certs: Vec<_> = rustls_pemfile::certs(&mut cursor)
            .collect::<Result<Vec<_>, _>>()
            .map_err(|e| CoreError::InvalidConfig(format!("解析 MongoDB SSL CA 证书失败: {e}")))?;
        let (added, _) = root_store.add_parsable_certificates(certs);
        if added == 0 {
            return Err(CoreError::InvalidConfig(
                "MongoDB SSL CA 证书中未包含有效根证书".to_string(),
            ));
        }
    }
    let tls_cfg = rustls::ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| CoreError::Transport(format!("MongoDB TLS 初始化失败: {e}")))?
        .with_root_certificates(root_store)
        .with_no_client_auth();
    let server_name = rustls::pki_types::ServerName::try_from(ep.host.clone())
        .map_err(|e| CoreError::InvalidConfig(format!("无效的 MongoDB TLS 主机名: {e}")))?;
    let connector = tokio_rustls::TlsConnector::from(std::sync::Arc::new(tls_cfg));
    let tls = tokio::time::timeout(IO_TIMEOUT, connector.connect(server_name, tcp))
        .await
        .map_err(|_| CoreError::Transport("MongoDB TLS 握手超时".to_string()))?
        .map_err(|e| CoreError::Transport(format!("MongoDB TLS 握手失败: {e}")))?;
    Ok(RawMongoStream::Tls(Box::new(tls)))
}

struct MongoConn {
    stream: RawMongoStream,
}

impl MongoConn {
    async fn connect(ep: &MongoEndpoint) -> CoreResult<Self> {
        if ep.via_ssh_tunnel || ep.seeds.len() <= 1 {
            return Self::connect_single(ep, &ep.host, &ep.connect_host, ep.connect_port).await;
        }
        let mut errors = Vec::new();
        for (seed_host, seed_port) in &ep.seeds {
            match Self::connect_single(ep, seed_host, seed_host, *seed_port).await {
                Ok(conn) => return Ok(conn),
                Err(e) => errors.push(format!("{seed_host}:{seed_port} -> {e}")),
            }
        }
        Err(CoreError::Transport(format!(
            "MongoDB 全部种子节点连接失败: {}",
            errors.join("; ")
        )))
    }

    async fn connect_single(
        ep: &MongoEndpoint,
        tls_sni_host: &str,
        connect_host: &str,
        connect_port: u16,
    ) -> CoreResult<Self> {
        let addr = (connect_host, connect_port);
        let tcp = tokio::time::timeout(IO_TIMEOUT, TcpStream::connect(addr))
            .await
            .map_err(|_| {
                CoreError::Transport(format!(
                    "MongoDB 连接超时 ({tls_sni_host}:{connect_port})"
                ))
            })?
            .map_err(|e| {
                CoreError::Transport(format!(
                    "MongoDB TCP 连接失败 ({tls_sni_host}:{connect_port}): {e}"
                ))
            })?;
        let _ = tcp.set_nodelay(true);

        let stream = if ep.use_tls {
            let mut tls_ep = ep.clone();
            tls_ep.host = tls_sni_host.to_string();
            connect_mongo_tls(tcp, &tls_ep).await?
        } else {
            RawMongoStream::Plain(tcp)
        };

        let mut conn = Self { stream };
        // Handshake (`hello`)
        let hello = BsonDoc::new()
            .with("hello", BsonValue::Int32(1))
            .with("helloOk", BsonValue::Bool(true))
            .with("$db", BsonValue::String("admin".to_string()));
        let _ = conn.run_command_raw(&hello).await?;

        // SCRAM-SHA-256 authentication if credentials provided
        if let (Some(user), Some(pwd)) = (
            ep.username.as_deref().filter(|s| !s.is_empty()),
            ep.password.as_deref().filter(|s| !s.is_empty()),
        ) {
            conn.authenticate_scram_sha256(&ep.auth_source, user, pwd)
                .await?;
        }
        Ok(conn)
    }

    async fn run_command_raw(&mut self, command: &BsonDoc) -> CoreResult<BsonDoc> {
        let req_id = REQUEST_SEQ.fetch_add(1, Ordering::Relaxed);
        let frame = encode_op_msg(req_id, command)?;
        tokio::time::timeout(IO_TIMEOUT, self.stream.write_all(&frame))
            .await
            .map_err(|_| CoreError::Transport("MongoDB 写入超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("MongoDB 写入失败: {e}")))?;
        tokio::time::timeout(IO_TIMEOUT, self.stream.flush())
            .await
            .map_err(|_| CoreError::Transport("MongoDB 刷新写缓冲超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("MongoDB 刷新写缓冲失败: {e}")))?;

        let mut hdr = [0u8; 16];
        tokio::time::timeout(IO_TIMEOUT, self.stream.read_exact(&mut hdr))
            .await
            .map_err(|_| CoreError::Transport("MongoDB 响应超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("MongoDB 读取响应头失败: {e}")))?;

        let msg_len = i32::from_le_bytes([hdr[0], hdr[1], hdr[2], hdr[3]]);
        let opcode = i32::from_le_bytes([hdr[12], hdr[13], hdr[14], hdr[15]]);
        if msg_len < 16 || (msg_len as usize) > MAX_WIRE_MESSAGE_BYTES {
            return Err(CoreError::ParseError(format!(
                "MongoDB 响应报文长度非法或超出 64MB 上限: {msg_len}"
            )));
        }
        let body_len = (msg_len as usize) - 16;
        let mut payload = vec![0u8; body_len];
        tokio::time::timeout(IO_TIMEOUT, self.stream.read_exact(&mut payload))
            .await
            .map_err(|_| CoreError::Transport("MongoDB 读取响应体超时".to_string()))?
            .map_err(|e| CoreError::Transport(format!("MongoDB 读取响应体失败: {e}")))?;

        decode_wire_reply(opcode, &payload)
    }

    async fn run_command_checked(&mut self, command: &BsonDoc) -> CoreResult<BsonDoc> {
        let reply = self.run_command_raw(command).await?;
        if let Some(err) = reply.error_message() {
            return Err(CoreError::ExecutionFailed(format!("MongoDB 错误: {err}")));
        }
        Ok(reply)
    }

    async fn authenticate_scram_sha256(
        &mut self,
        auth_source: &str,
        username: &str,
        password: &str,
    ) -> CoreResult<()> {
        let nonce_bytes = *uuid::Uuid::new_v4().as_bytes();
        let client_nonce = base64_encode(&nonce_bytes);
        let client_first_bare = format!("n={},r={client_nonce}", scram_escape_username(username));
        let client_first = format!("n,,{client_first_bare}");

        let start_cmd = BsonDoc::new()
            .with("saslStart", BsonValue::Int32(1))
            .with(
                "mechanism",
                BsonValue::String("SCRAM-SHA-256".to_string()),
            )
            .with(
                "payload",
                BsonValue::Binary(0, client_first.as_bytes().to_vec()),
            )
            .with("autoAuthorize", BsonValue::Int32(1))
            .with(
                "options",
                BsonValue::Doc(BsonDoc::new().with("skipEmptyExchange", BsonValue::Bool(true))),
            )
            .with("$db", BsonValue::String(auth_source.to_string()));

        let r1 = self.run_command_raw(&start_cmd).await?;
        if let Some(err) = r1.error_message() {
            return Err(CoreError::AuthRequired(format!(
                "MongoDB SCRAM-SHA-256 认证启动失败: {err}"
            )));
        }
        let conv_id = r1.get_i64("conversationId").unwrap_or(1) as i32;
        let server_first_bytes = r1.get_binary("payload").ok_or_else(|| {
            CoreError::AuthRequired("MongoDB saslStart 响应缺少 payload".to_string())
        })?;
        let server_first = std::str::from_utf8(server_first_bytes).map_err(|_| {
            CoreError::AuthRequired("MongoDB saslStart payload 非有效 UTF-8".to_string())
        })?;

        let (client_final, expected_server_sig) =
            scram_sha256_client_final(&client_first_bare, &client_nonce, server_first, password)?;

        let cont_cmd = BsonDoc::new()
            .with("saslContinue", BsonValue::Int32(1))
            .with("conversationId", BsonValue::Int32(conv_id))
            .with(
                "payload",
                BsonValue::Binary(0, client_final.as_bytes().to_vec()),
            )
            .with("$db", BsonValue::String(auth_source.to_string()));

        let r2 = self.run_command_raw(&cont_cmd).await?;
        if let Some(err) = r2.error_message() {
            return Err(CoreError::AuthRequired(format!(
                "MongoDB SCRAM-SHA-256 认证失败: {err}"
            )));
        }
        let server_final_bytes = r2.get_binary("payload").ok_or_else(|| {
            CoreError::AuthRequired("MongoDB saslContinue 响应缺少验证载荷".to_string())
        })?;
        let server_final = std::str::from_utf8(server_final_bytes).map_err(|_| {
            CoreError::AuthRequired("MongoDB saslContinue payload 非有效 UTF-8".to_string())
        })?;
        let verifier_b64 = server_final
            .split(',')
            .find_map(|p| p.strip_prefix("v="))
            .ok_or_else(|| {
                CoreError::AuthRequired("MongoDB 服务端未返回 SCRAM 签名 (v)".to_string())
            })?;
        let server_sig = base64_decode(verifier_b64)?;
        if !ct_eq_32(&server_sig, &expected_server_sig) {
            return Err(CoreError::AuthRequired(
                "MongoDB SCRAM-SHA-256 服务端签名校验失败".to_string(),
            ));
        }

        if !r2.get_bool("done").unwrap_or(false) {
            let final_cmd = BsonDoc::new()
                .with("saslContinue", BsonValue::Int32(1))
                .with("conversationId", BsonValue::Int32(conv_id))
                .with("payload", BsonValue::Binary(0, Vec::new()))
                .with("$db", BsonValue::String(auth_source.to_string()));
            let r3 = self.run_command_raw(&final_cmd).await?;
            if let Some(err) = r3.error_message() {
                return Err(CoreError::AuthRequired(format!(
                    "MongoDB SCRAM-SHA-256 认证终结失败: {err}"
                )));
            }
        }
        Ok(())
    }
}

// ============================================================================
// Public DTOs & Dedicated MongoDB Helpers
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoCollectionInfo {
    pub name: String,
    pub approx_count: Option<u64>,
    pub capped: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoFindOutput {
    pub documents: Vec<JsonValue>,
    pub total_estimated: u64,
    pub duration_ms: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoMutateOutput {
    pub ok: bool,
    pub affected: u64,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoIndexInfo {
    pub name: String,
    pub key: JsonMap<String, JsonValue>,
    pub unique: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MongoGridFsFileDto {
    pub id: String,
    pub filename: String,
    pub length: u64,
    pub chunk_size: u64,
    pub upload_date: String,
    pub content_type: Option<String>,
    pub md5: Option<String>,
}

/// Native MongoDB backend over Wire Protocol `OP_MSG` + SCRAM-SHA-256 + optional TLS/SSH + multi-seed failover.
pub struct MongoBackend {
    endpoint: MongoEndpoint,
    read_only: bool,
    conn: Mutex<Option<MongoConn>>,
    _ssh_tunnel: Option<SshTunnelHandle>,
}

impl MongoBackend {
    pub async fn connect(config: &DirectConfig, password: Option<&str>) -> CoreResult<Self> {
        let parsed = parse_mongo_connection_seeds(config);
        let mut seeds = parsed.seeds;
        if parsed.is_srv {
            if let Some((srv_host, _)) = seeds.first().cloned() {
                let resolved = resolve_mongo_srv_hosts(&srv_host).await;
                if !resolved.is_empty() {
                    seeds = resolved;
                }
            }
        }
        let (host, port) = seeds
            .first()
            .cloned()
            .unwrap_or_else(|| ("127.0.0.1".to_string(), config.port.unwrap_or(27017)));

        let ssh_tunnel = match config.ssh.as_ref().filter(|s| s.enabled) {
            Some(ssh_cfg) => Some(open_ssh_tunnel(ssh_cfg, &host, port).await?),
            None => None,
        };
        let (connect_host, connect_port) = match &ssh_tunnel {
            Some(t) => ("127.0.0.1".to_string(), t.local_port()),
            None => (host.clone(), port),
        };

        let endpoint = MongoEndpoint {
            host,
            port,
            connect_host,
            connect_port,
            seeds,
            default_db: parsed.default_db,
            auth_source: parsed.auth_source,
            replica_set: parsed.replica_set,
            username: config.username.clone().filter(|s| !s.trim().is_empty()),
            password: password.map(ToString::to_string).filter(|s| !s.is_empty()),
            use_tls: parsed.use_tls,
            ssl_mode: config.ssl.as_ref().and_then(|s| s.mode.clone()),
            ca_cert: config
                .ssl
                .as_ref()
                .and_then(|s| s.ca_cert.as_deref())
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string),
            via_ssh_tunnel: ssh_tunnel.is_some(),
        };

        let initial = MongoConn::connect(&endpoint).await?;
        Ok(Self {
            endpoint,
            read_only: config.read_only,
            conn: Mutex::new(Some(initial)),
            _ssh_tunnel: ssh_tunnel,
        })
    }

    pub async fn run_command(&self, command: &BsonDoc) -> CoreResult<BsonDoc> {
        let mut guard = self.conn.lock().await;
        let mut conn = match guard.take() {
            Some(c) => c,
            None => MongoConn::connect(&self.endpoint).await?,
        };
        match conn.run_command_checked(command).await {
            Ok(doc) => {
                *guard = Some(conn);
                Ok(doc)
            }
            Err(CoreError::ExecutionFailed(msg)) => {
                *guard = Some(conn);
                Err(CoreError::ExecutionFailed(msg))
            }
            Err(_) => {
                // Reconnect once on dropped socket
                let mut fresh = MongoConn::connect(&self.endpoint).await?;
                let res = fresh.run_command_checked(command).await;
                if res.is_ok() {
                    *guard = Some(fresh);
                }
                res
            }
        }
    }

    fn effective_db<'a>(&'a self, db: &'a str) -> &'a str {
        let trimmed = db.trim();
        if trimmed.is_empty() {
            &self.endpoint.default_db
        } else {
            trimmed
        }
    }

    pub async fn mongo_list_collections(&self, db_name: &str) -> CoreResult<Vec<MongoCollectionInfo>> {
        let db = self.effective_db(db_name);
        let cmd = BsonDoc::new()
            .with("listCollections", BsonValue::Int32(1))
            .with("$db", BsonValue::String(db.to_string()));
        let reply = self.run_command(&cmd).await?;
        let batch = reply
            .get_doc("cursor")
            .and_then(|c| c.get_array("firstBatch"))
            .unwrap_or(&[]);

        let mut out = Vec::with_capacity(batch.len());
        for item in batch {
            if let BsonValue::Doc(d) = item {
                let Some(name) = d.get_str("name") else {
                    continue;
                };
                if name.starts_with("system.") {
                    continue;
                }
                let capped = d
                    .get_doc("options")
                    .and_then(|o| o.get_bool("capped"))
                    .unwrap_or(false);
                // Best-effort estimated count via collStats/count
                let count_cmd = BsonDoc::new()
                    .with("count", BsonValue::String(name.to_string()))
                    .with("$db", BsonValue::String(db.to_string()));
                let approx_count = self
                    .run_command(&count_cmd)
                    .await
                    .ok()
                    .and_then(|r| r.get_i64("n"))
                    .and_then(|n| u64::try_from(n).ok());
                out.push(MongoCollectionInfo {
                    name: name.to_string(),
                    approx_count,
                    capped,
                });
            }
        }
        out.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(out)
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn mongo_find_documents(
        &self,
        db_name: &str,
        collection: &str,
        filter_json: Option<&str>,
        sort_json: Option<&str>,
        projection_json: Option<&str>,
        skip: Option<u64>,
        limit: Option<u64>,
    ) -> CoreResult<MongoFindOutput> {
        let started = Instant::now();
        let db = self.effective_db(db_name);
        let filter_doc = parse_optional_json_doc(filter_json, "filter")?.unwrap_or_default();
        let sort_doc = parse_optional_json_doc(sort_json, "sort")?;
        let proj_doc = parse_optional_json_doc(projection_json, "projection")?;
        let eff_limit = limit.unwrap_or(50).clamp(1, 2_000) as i32;

        let mut cmd = BsonDoc::new()
            .with("find", BsonValue::String(collection.to_string()))
            .with("filter", BsonValue::Doc(filter_doc.clone()))
            .with("limit", BsonValue::Int32(eff_limit));
        if let Some(s) = sort_doc {
            if !s.fields.is_empty() {
                cmd.push("sort", BsonValue::Doc(s));
            }
        }
        if let Some(p) = proj_doc {
            if !p.fields.is_empty() {
                cmd.push("projection", BsonValue::Doc(p));
            }
        }
        if let Some(sk) = skip.filter(|&v| v > 0) {
            cmd.push("skip", BsonValue::Int64(sk as i64));
        }
        cmd.push("$db", BsonValue::String(db.to_string()));

        let reply = self.run_command(&cmd).await?;
        let docs = extract_cursor_docs(&reply);

        let count_cmd = BsonDoc::new()
            .with("count", BsonValue::String(collection.to_string()))
            .with("query", BsonValue::Doc(filter_doc))
            .with("$db", BsonValue::String(db.to_string()));
        let total_estimated = self
            .run_command(&count_cmd)
            .await
            .ok()
            .and_then(|r| r.get_i64("n"))
            .and_then(|n| u64::try_from(n).ok())
            .unwrap_or(docs.len() as u64);

        Ok(MongoFindOutput {
            documents: docs,
            total_estimated,
            duration_ms: started.elapsed().as_millis() as u64,
        })
    }

    #[allow(clippy::too_many_arguments)]
    pub async fn mongo_mutate_document(
        &self,
        db_name: &str,
        collection: &str,
        action: &str,
        filter_json: Option<&str>,
        document_json: Option<&str>,
        index_spec_json: Option<&str>,
        index_name: Option<&str>,
    ) -> CoreResult<MongoMutateOutput> {
        if self.read_only {
            return Err(CoreError::PermissionDenied(
                "连接处于只读模式，禁止执行 MongoDB 写入或索引变更操作".to_string(),
            ));
        }
        let db = self.effective_db(db_name);
        match action.trim() {
            "insert_one" => {
                let doc = parse_required_json_doc(document_json, "documentJson")?;
                let cmd = BsonDoc::new()
                    .with("insert", BsonValue::String(collection.to_string()))
                    .with("documents", BsonValue::Array(vec![BsonValue::Doc(doc)]))
                    .with("$db", BsonValue::String(db.to_string()));
                let reply = self.run_command(&cmd).await?;
                let n = reply.get_i64("n").unwrap_or(1).max(0) as u64;
                Ok(MongoMutateOutput {
                    ok: true,
                    affected: n,
                    message: format!("已插入 {n} 条文档"),
                })
            }
            "update_one" => {
                let q = parse_required_json_doc(filter_json, "filterJson")?;
                let mut u = parse_required_json_doc(document_json, "documentJson")?;
                // Wrap plain field updates in `$set` unless caller passed explicit update operators (`$...`)
                let has_operator = u.fields.iter().any(|(k, _)| k.starts_with('$'));
                if !has_operator {
                    u.fields.retain(|(k, _)| k != "_id");
                    u = BsonDoc::new().with("$set", BsonValue::Doc(u));
                }
                let update_spec = BsonDoc::new()
                    .with("q", BsonValue::Doc(q))
                    .with("u", BsonValue::Doc(u))
                    .with("multi", BsonValue::Bool(false));
                let cmd = BsonDoc::new()
                    .with("update", BsonValue::String(collection.to_string()))
                    .with("updates", BsonValue::Array(vec![BsonValue::Doc(update_spec)]))
                    .with("$db", BsonValue::String(db.to_string()));
                let reply = self.run_command(&cmd).await?;
                let modified = reply
                    .get_i64("nModified")
                    .or_else(|| reply.get_i64("n"))
                    .unwrap_or(0)
                    .max(0) as u64;
                Ok(MongoMutateOutput {
                    ok: true,
                    affected: modified,
                    message: format!("已更新 {modified} 条文档"),
                })
            }
            "delete_one" => {
                let q = parse_required_json_doc(filter_json, "filterJson")?;
                if q.fields.is_empty() {
                    return Err(CoreError::PermissionDenied(
                        "安全限制：delete_one 必须提供非空 filterJson 条件".to_string(),
                    ));
                }
                let del_spec = BsonDoc::new()
                    .with("q", BsonValue::Doc(q))
                    .with("limit", BsonValue::Int32(1));
                let cmd = BsonDoc::new()
                    .with("delete", BsonValue::String(collection.to_string()))
                    .with("deletes", BsonValue::Array(vec![BsonValue::Doc(del_spec)]))
                    .with("$db", BsonValue::String(db.to_string()));
                let reply = self.run_command(&cmd).await?;
                let n = reply.get_i64("n").unwrap_or(0).max(0) as u64;
                Ok(MongoMutateOutput {
                    ok: true,
                    affected: n,
                    message: format!("已删除 {n} 条文档"),
                })
            }
            "create_index" => {
                let key_doc = parse_required_json_doc(index_spec_json, "indexSpecJson")?;
                let idx_name = index_name
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(ToString::to_string)
                    .unwrap_or_else(|| {
                        key_doc
                            .fields
                            .iter()
                            .map(|(k, v)| format!("{k}_{}", v.to_json()))
                            .collect::<Vec<_>>()
                            .join("_")
                    });
                let spec = BsonDoc::new()
                    .with("key", BsonValue::Doc(key_doc))
                    .with("name", BsonValue::String(idx_name.clone()));
                let cmd = BsonDoc::new()
                    .with("createIndexes", BsonValue::String(collection.to_string()))
                    .with("indexes", BsonValue::Array(vec![BsonValue::Doc(spec)]))
                    .with("$db", BsonValue::String(db.to_string()));
                let _ = self.run_command(&cmd).await?;
                Ok(MongoMutateOutput {
                    ok: true,
                    affected: 1,
                    message: format!("索引 {idx_name} 创建成功"),
                })
            }
            "drop_index" => {
                let name = index_name
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .ok_or_else(|| {
                        CoreError::InvalidConfig("删除索引需要提供 indexName".to_string())
                    })?;
                let cmd = BsonDoc::new()
                    .with("dropIndexes", BsonValue::String(collection.to_string()))
                    .with("index", BsonValue::String(name.to_string()))
                    .with("$db", BsonValue::String(db.to_string()));
                let _ = self.run_command(&cmd).await?;
                Ok(MongoMutateOutput {
                    ok: true,
                    affected: 1,
                    message: format!("索引 {name} 已删除"),
                })
            }
            other => Err(CoreError::InvalidConfig(format!(
                "不支持的 MongoDB 变更操作类型: {other}"
            ))),
        }
    }

    pub async fn mongo_aggregate(
        &self,
        db_name: &str,
        collection: &str,
        pipeline_json: &str,
    ) -> CoreResult<MongoFindOutput> {
        let started = Instant::now();
        let db = self.effective_db(db_name);
        let parsed: JsonValue = serde_json::from_str(pipeline_json).map_err(|e| {
            CoreError::ParseError(format!("聚合管道 pipelineJson 解析失败: {e}"))
        })?;
        let arr = parsed.as_array().ok_or_else(|| {
            CoreError::InvalidConfig("聚合管道必须是 JSON 数组 ([...])".to_string())
        })?;
        if self.read_only {
            for stage in arr {
                if let Some(obj) = stage.as_object() {
                    if obj.contains_key("$out") || obj.contains_key("$merge") {
                        return Err(CoreError::PermissionDenied(
                            "只读模式下禁止包含 $out / $merge 写入阶段的聚合管道".to_string(),
                        ));
                    }
                }
            }
        }
        let bson_stages: Vec<BsonValue> = arr.iter().map(BsonValue::from_json).collect();
        let cmd = BsonDoc::new()
            .with("aggregate", BsonValue::String(collection.to_string()))
            .with("pipeline", BsonValue::Array(bson_stages))
            .with("cursor", BsonValue::Doc(BsonDoc::new()))
            .with("$db", BsonValue::String(db.to_string()));
        let reply = self.run_command(&cmd).await?;
        let docs = extract_cursor_docs(&reply);
        let count = docs.len() as u64;
        Ok(MongoFindOutput {
            documents: docs,
            total_estimated: count,
            duration_ms: started.elapsed().as_millis() as u64,
        })
    }

    pub async fn mongo_list_indexes(
        &self,
        db_name: &str,
        collection: &str,
    ) -> CoreResult<Vec<MongoIndexInfo>> {
        let db = self.effective_db(db_name);
        let cmd = BsonDoc::new()
            .with("listIndexes", BsonValue::String(collection.to_string()))
            .with("$db", BsonValue::String(db.to_string()));
        let reply = self.run_command(&cmd).await?;
        let batch = reply
            .get_doc("cursor")
            .and_then(|c| c.get_array("firstBatch"))
            .unwrap_or(&[]);
        let mut out = Vec::with_capacity(batch.len());
        for item in batch {
            if let BsonValue::Doc(d) = item {
                let name = d.get_str("name").unwrap_or_default().to_string();
                let key = d
                    .get_doc("key")
                    .map(BsonDoc::to_json_object)
                    .unwrap_or_default();
                let unique = d.get_bool("unique").unwrap_or(false) || name == "_id_";
                out.push(MongoIndexInfo { name, key, unique });
            }
        }
        Ok(out)
    }

    /// Lists GridFS file metadata from `<bucket>.files` ordered by `uploadDate` descending.
    pub async fn mongo_gridfs_list(
        &self,
        db_name: &str,
        bucket: Option<&str>,
        limit: Option<u32>,
    ) -> CoreResult<Vec<MongoGridFsFileDto>> {
        let db = self.effective_db(db_name);
        let bucket_name = bucket
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("fs");
        if bucket_name.contains('\0') || bucket_name.chars().any(char::is_control) {
            return Err(CoreError::InvalidConfig(
                "GridFS bucket 名称包含非法控制字符".to_string(),
            ));
        }
        let files_col = format!("{bucket_name}.files");
        let eff_limit = limit.unwrap_or(100).clamp(1, 1_000) as i32;

        let cmd = BsonDoc::new()
            .with("find", BsonValue::String(files_col))
            .with("filter", BsonValue::Doc(BsonDoc::new()))
            .with(
                "sort",
                BsonValue::Doc(BsonDoc::new().with("uploadDate", BsonValue::Int32(-1))),
            )
            .with("limit", BsonValue::Int32(eff_limit))
            .with("$db", BsonValue::String(db.to_string()));

        let reply = self.run_command(&cmd).await?;
        let batch = reply
            .get_doc("cursor")
            .and_then(|c| c.get_array("firstBatch"))
            .unwrap_or(&[]);

        let mut out = Vec::with_capacity(batch.len());
        for item in batch {
            if let BsonValue::Doc(d) = item {
                let id = match d.get("_id") {
                    Some(BsonValue::ObjectId(oid)) => encode_hex(oid),
                    Some(BsonValue::String(s)) => s.clone(),
                    Some(other) => other.to_json().to_string(),
                    None => String::new(),
                };
                let filename = d.get_str("filename").unwrap_or_default().to_string();
                let length = d.get_i64("length").unwrap_or(0).max(0) as u64;
                let chunk_size = d.get_i64("chunkSize").unwrap_or(261_120).max(0) as u64;
                let upload_date = match d.get("uploadDate") {
                    Some(BsonValue::DateTime(ms)) => DateTime::<Utc>::from_timestamp_millis(*ms)
                        .map(|dt| dt.to_rfc3339())
                        .unwrap_or_else(|| ms.to_string()),
                    Some(BsonValue::String(s)) => s.clone(),
                    _ => String::new(),
                };
                let content_type = d
                    .get_str("contentType")
                    .or_else(|| d.get_doc("metadata").and_then(|m| m.get_str("contentType")))
                    .map(ToString::to_string);
                let md5 = d.get_str("md5").map(ToString::to_string);

                out.push(MongoGridFsFileDto {
                    id,
                    filename,
                    length,
                    chunk_size,
                    upload_date,
                    content_type,
                    md5,
                });
            }
        }
        Ok(out)
    }

    /// Polls recent database/collection changes from `local.oplog.rs` (replica sets), falling back
    /// to latest documents sorted by `_id: -1` on standalone deployments.
    pub async fn mongo_watch_changes_poll(
        &self,
        db_name: &str,
        collection: Option<&str>,
        limit: Option<u32>,
    ) -> CoreResult<Vec<JsonValue>> {
        let db = self.effective_db(db_name);
        let eff_limit = limit.unwrap_or(50).clamp(1, 500) as i32;
        let col_clean = collection.map(str::trim).filter(|s| !s.is_empty());

        // 1. Try replica set oplog (`local.oplog.rs`)
        let mut oplog_filter = BsonDoc::new();
        if let Some(col) = col_clean {
            oplog_filter.push("ns", BsonValue::String(format!("{db}.{col}")));
        } else {
            let escaped_db = escape_mongo_regex_literal(db);
            oplog_filter.push(
                "ns",
                BsonValue::Regex(format!("^{escaped_db}\\."), String::new()),
            );
        }
        let oplog_cmd = BsonDoc::new()
            .with("find", BsonValue::String("oplog.rs".to_string()))
            .with("filter", BsonValue::Doc(oplog_filter))
            .with(
                "sort",
                BsonValue::Doc(BsonDoc::new().with("$natural", BsonValue::Int32(-1))),
            )
            .with("limit", BsonValue::Int32(eff_limit))
            .with("$db", BsonValue::String("local".to_string()));

        if let Ok(reply) = self.run_command(&oplog_cmd).await {
            let raw_docs = extract_cursor_docs(&reply);
            if !raw_docs.is_empty() {
                let events = raw_docs
                    .into_iter()
                    .map(|doc| {
                        let op_code = doc.get("op").and_then(JsonValue::as_str).unwrap_or("");
                        let op_type = match op_code {
                            "i" => "insert",
                            "u" => "update",
                            "d" => "delete",
                            "c" => "command",
                            _ => "other",
                        };
                        serde_json::json!({
                            "source": "oplog.rs",
                            "opType": op_type,
                            "op": op_code,
                            "ns": doc.get("ns").cloned().unwrap_or(JsonValue::Null),
                            "ts": doc.get("ts").cloned().unwrap_or(JsonValue::Null),
                            "documentKey": doc.get("o2").cloned().unwrap_or(JsonValue::Null),
                            "fullDocument": doc.get("o").cloned().unwrap_or(JsonValue::Null),
                        })
                    })
                    .collect();
                return Ok(events);
            }
        }

        // 2. Fallback: latest documents ordered by `_id: -1`
        if let Some(col) = col_clean {
            let found = self
                .mongo_find_documents(db, col, None, Some(r#"{"_id": -1}"#), None, None, Some(eff_limit as u64))
                .await?;
            return Ok(found
                .documents
                .into_iter()
                .map(|doc| {
                    let doc_id = doc.get("_id").cloned().unwrap_or(JsonValue::Null);
                    serde_json::json!({
                        "source": "collection_poll",
                        "opType": "snapshot",
                        "ns": format!("{db}.{col}"),
                        "documentKey": { "_id": doc_id },
                        "fullDocument": doc,
                    })
                })
                .collect());
        }

        let collections = self.mongo_list_collections(db).await.unwrap_or_default();
        let mut combined = Vec::new();
        let per_col_limit = (eff_limit as u64 / 3).max(5);
        for info in collections.into_iter().take(3) {
            if let Ok(found) = self
                .mongo_find_documents(
                    db,
                    &info.name,
                    None,
                    Some(r#"{"_id": -1}"#),
                    None,
                    None,
                    Some(per_col_limit),
                )
                .await
            {
                for doc in found.documents {
                    let doc_id = doc.get("_id").cloned().unwrap_or(JsonValue::Null);
                    combined.push(serde_json::json!({
                        "source": "collection_poll",
                        "opType": "snapshot",
                        "ns": format!("{db}.{}", info.name),
                        "documentKey": { "_id": doc_id },
                        "fullDocument": doc,
                    }));
                    if combined.len() >= eff_limit as usize {
                        return Ok(combined);
                    }
                }
            }
        }
        Ok(combined)
    }
}

fn escape_mongo_regex_literal(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() + 4);
    for ch in raw.chars() {
        if matches!(
            ch,
            '.' | '^' | '$' | '*' | '+' | '?' | '(' | ')' | '[' | ']' | '{' | '}' | '\\' | '|'
        ) {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

fn parse_optional_json_doc(raw: Option<&str>, label: &str) -> CoreResult<Option<BsonDoc>> {
    let Some(s) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    let val: JsonValue = serde_json::from_str(s)
        .map_err(|e| CoreError::ParseError(format!("MongoDB {label} JSON 解析失败: {e}")))?;
    let obj = val
        .as_object()
        .ok_or_else(|| CoreError::InvalidConfig(format!("MongoDB {label} 必须是 JSON 对象")))?;
    Ok(Some(BsonDoc::from_json_object(obj)))
}

fn parse_required_json_doc(raw: Option<&str>, label: &str) -> CoreResult<BsonDoc> {
    parse_optional_json_doc(raw, label)?.ok_or_else(|| {
        CoreError::InvalidConfig(format!("缺少必需的 MongoDB JSON 参数: {label}"))
    })
}

fn extract_cursor_docs(reply: &BsonDoc) -> Vec<JsonValue> {
    reply
        .get_doc("cursor")
        .and_then(|c| c.get_array("firstBatch"))
        .map(|arr| arr.iter().map(BsonValue::to_json).collect())
        .unwrap_or_default()
}

fn docs_to_table_rows(docs: &[JsonValue]) -> (Vec<String>, Vec<BTreeMap<String, JsonValue>>) {
    let mut key_set = BTreeSet::new();
    let mut has_id = false;
    for d in docs {
        if let Some(obj) = d.as_object() {
            for k in obj.keys() {
                if k == "_id" {
                    has_id = true;
                } else {
                    key_set.insert(k.clone());
                }
            }
        }
    }
    let mut columns = Vec::new();
    if has_id {
        columns.push("_id".to_string());
    }
    columns.extend(key_set);
    if columns.is_empty() && !docs.is_empty() {
        columns.push("document".to_string());
    }

    let mut rows = Vec::with_capacity(docs.len());
    for d in docs {
        let mut row = BTreeMap::new();
        if let Some(obj) = d.as_object() {
            for col in &columns {
                let cell = obj.get(col).cloned().unwrap_or(JsonValue::Null);
                let normalized = match cell {
                    JsonValue::Object(_) | JsonValue::Array(_) => {
                        JsonValue::String(cell.to_string())
                    }
                    scalar => scalar,
                };
                row.insert(col.clone(), normalized);
            }
        } else {
            row.insert("document".to_string(), d.clone());
        }
        rows.push(row);
    }
    (columns, rows)
}

fn is_mutating_mongo_command(cmd_name: &str) -> bool {
    matches!(
        cmd_name,
        "insert"
            | "update"
            | "delete"
            | "findAndModify"
            | "drop"
            | "dropDatabase"
            | "create"
            | "createIndexes"
            | "dropIndexes"
            | "renameCollection"
            | "createUser"
            | "dropUser"
            | "grantRolesToUser"
            | "revokeRolesFromUser"
    )
}

/// Parses a user query string (JSON command, `db.<col>.find(...)`, or simple `SELECT * FROM <col>`)
/// into an executable MongoDB `BsonDoc` command.
pub fn parse_mongo_query_to_command(
    raw_sql: &str,
    db: &str,
    limit: Option<u32>,
) -> CoreResult<(String, BsonDoc)> {
    let trimmed = raw_sql.trim().trim_end_matches(';').trim();
    if trimmed.is_empty() {
        return Err(CoreError::InvalidConfig("MongoDB 查询语句不能为空".to_string()));
    }

    // 1. Raw JSON command document
    if trimmed.starts_with('{') {
        let val: JsonValue = serde_json::from_str(trimmed)
            .map_err(|e| CoreError::ParseError(format!("MongoDB JSON 命令解析失败: {e}")))?;
        let obj = val
            .as_object()
            .ok_or_else(|| CoreError::InvalidConfig("MongoDB 命令必须是 JSON 对象".to_string()))?;
        let cmd_key = obj
            .keys()
            .find(|k| !k.starts_with('$'))
            .cloned()
            .ok_or_else(|| CoreError::InvalidConfig("MongoDB 命令缺少主键".to_string()))?;
        let mut doc = BsonDoc::new();
        if let Some(v) = obj.get(&cmd_key) {
            doc.push(cmd_key.clone(), BsonValue::from_json(v));
        }
        for (k, v) in obj {
            if k != &cmd_key && k != "$db" {
                doc.push(k.clone(), BsonValue::from_json(v));
            }
        }
        let target_db = obj
            .get("$db")
            .and_then(JsonValue::as_str)
            .unwrap_or(db)
            .to_string();
        doc.push("$db", BsonValue::String(target_db));
        return Ok((cmd_key, doc));
    }

    // 2. Shell shortcuts: `show dbs` / `show collections`
    let low = trimmed.to_ascii_lowercase();
    if low == "show dbs" || low == "show databases" {
        let doc = BsonDoc::new()
            .with("listDatabases", BsonValue::Int32(1))
            .with("$db", BsonValue::String("admin".to_string()));
        return Ok(("listDatabases".to_string(), doc));
    }
    if low == "show collections" || low == "show tables" {
        let doc = BsonDoc::new()
            .with("listCollections", BsonValue::Int32(1))
            .with("$db", BsonValue::String(db.to_string()));
        return Ok(("listCollections".to_string(), doc));
    }

    // 3. `db.<collection>.<method>(...)`
    if let Some(rest) = trimmed.strip_prefix("db.") {
        if let Some(dot_idx) = rest.find('.') {
            let collection = rest[..dot_idx].trim();
            let call = rest[dot_idx + 1..].trim();
            if let Some(paren_start) = call.find('(') {
                let method = call[..paren_start].trim();
                let arg_inner = call[paren_start + 1..]
                    .trim()
                    .strip_suffix(')')
                    .unwrap_or(&call[paren_start + 1..])
                    .trim();
                let eff_limit = limit.unwrap_or(100).clamp(1, 2_000) as i32;
                match method {
                    "find" | "findOne" => {
                        let filter = if arg_inner.is_empty() {
                            BsonDoc::new()
                        } else {
                            parse_required_json_doc(Some(arg_inner), "find filter")?
                        };
                        let lim = if method == "findOne" { 1 } else { eff_limit };
                        let doc = BsonDoc::new()
                            .with("find", BsonValue::String(collection.to_string()))
                            .with("filter", BsonValue::Doc(filter))
                            .with("limit", BsonValue::Int32(lim))
                            .with("$db", BsonValue::String(db.to_string()));
                        return Ok(("find".to_string(), doc));
                    }
                    "countDocuments" | "count" => {
                        let query = if arg_inner.is_empty() {
                            BsonDoc::new()
                        } else {
                            parse_required_json_doc(Some(arg_inner), "count query")?
                        };
                        let doc = BsonDoc::new()
                            .with("count", BsonValue::String(collection.to_string()))
                            .with("query", BsonValue::Doc(query))
                            .with("$db", BsonValue::String(db.to_string()));
                        return Ok(("count".to_string(), doc));
                    }
                    "aggregate" => {
                        let val: JsonValue = serde_json::from_str(arg_inner).map_err(|e| {
                            CoreError::ParseError(format!("aggregate 管道解析失败: {e}"))
                        })?;
                        let stages = val
                            .as_array()
                            .ok_or_else(|| {
                                CoreError::InvalidConfig("aggregate 参数必须是数组".to_string())
                            })?
                            .iter()
                            .map(BsonValue::from_json)
                            .collect();
                        let doc = BsonDoc::new()
                            .with("aggregate", BsonValue::String(collection.to_string()))
                            .with("pipeline", BsonValue::Array(stages))
                            .with("cursor", BsonValue::Doc(BsonDoc::new()))
                            .with("$db", BsonValue::String(db.to_string()));
                        return Ok(("aggregate".to_string(), doc));
                    }
                    _ => {}
                }
            }
        }
    }

    // 4. Lightweight `SELECT * FROM <collection> [LIMIT N]`
    let tokens: Vec<&str> = trimmed.split_whitespace().collect();
    if tokens.len() >= 4 && tokens[0].eq_ignore_ascii_case("SELECT") {
        if let Some(from_pos) = tokens.iter().position(|t| t.eq_ignore_ascii_case("FROM")) {
            if let Some(raw_col) = tokens.get(from_pos + 1) {
                let col_clean = raw_col
                    .trim_matches(|c| c == '"' || c == '`' || c == ';')
                    .rsplit('.')
                    .next()
                    .unwrap_or(raw_col);
                let lim = tokens
                    .iter()
                    .position(|t| t.eq_ignore_ascii_case("LIMIT"))
                    .and_then(|idx| tokens.get(idx + 1))
                    .and_then(|s| s.parse::<i32>().ok())
                    .or_else(|| limit.map(|l| l as i32))
                    .unwrap_or(100)
                    .clamp(1, 2_000);
                let doc = BsonDoc::new()
                    .with("find", BsonValue::String(col_clean.to_string()))
                    .with("filter", BsonValue::Doc(BsonDoc::new()))
                    .with("limit", BsonValue::Int32(lim))
                    .with("$db", BsonValue::String(db.to_string()));
                return Ok(("find".to_string(), doc));
            }
        }
    }

    Err(CoreError::InvalidConfig(
        "请输入 MongoDB JSON 命令、db.<collection>.find({...}) 或 SELECT * FROM <collection>"
            .to_string(),
    ))
}

#[async_trait]
impl DbBackend for MongoBackend {
    async fn test_connection(&self) -> CoreResult<PingMetrics> {
        let started = Instant::now();
        let ping = BsonDoc::new()
            .with("ping", BsonValue::Int32(1))
            .with("$db", BsonValue::String("admin".to_string()));
        let _ = self.run_command(&ping).await?;

        let build = BsonDoc::new()
            .with("buildInfo", BsonValue::Int32(1))
            .with("$db", BsonValue::String("admin".to_string()));
        let version = self
            .run_command(&build)
            .await
            .ok()
            .and_then(|d| d.get_str("version").map(ToString::to_string))
            .unwrap_or_else(|| "unknown".to_string());
        Ok(PingMetrics {
            success: true,
            latency_ms: started.elapsed().as_millis() as u64,
            server_version: Some(format!("MongoDB {version}")),
            message: format!("Connected to MongoDB {version}"),
        })
    }

    async fn list_databases(&self) -> CoreResult<Vec<DatabaseMeta>> {
        let cmd = BsonDoc::new()
            .with("listDatabases", BsonValue::Int32(1))
            .with("$db", BsonValue::String("admin".to_string()));
        match self.run_command(&cmd).await {
            Ok(reply) => {
                let dbs = reply.get_array("databases").unwrap_or(&[]);
                let mut out = Vec::with_capacity(dbs.len());
                for item in dbs {
                    if let BsonValue::Doc(d) = item {
                        let Some(name) = d.get_str("name") else {
                            continue;
                        };
                        let size_mb = d
                            .get_f64("sizeOnDisk")
                            .map(|b| (b / (1024.0 * 1024.0) * 100.0).round() / 100.0);
                        let is_system = matches!(name, "admin" | "local" | "config");
                        out.push(DatabaseMeta {
                            name: name.to_string(),
                            charset: Some("UTF-8".to_string()),
                            collation: None,
                            table_count: None,
                            data_size_mb: size_mb,
                            is_system,
                            comment: None,
                        });
                    }
                }
                Ok(out)
            }
            Err(_) => Ok(vec![DatabaseMeta {
                name: self.endpoint.default_db.clone(),
                charset: Some("UTF-8".to_string()),
                collation: None,
                table_count: None,
                data_size_mb: None,
                is_system: false,
                comment: Some("Default database".to_string()),
            }]),
        }
    }

    async fn list_tables(&self, db: &str) -> CoreResult<Vec<TableMeta>> {
        let cols = self.mongo_list_collections(db).await?;
        Ok(cols
            .into_iter()
            .map(|c| TableMeta {
                name: c.name,
                table_type: Some("COLLECTION".to_string()),
                engine: Some(if c.capped { "Capped" } else { "WiredTiger" }.to_string()),
                estimated_rows: c.approx_count,
                data_size_kb: None,
                comment: None,
            })
            .collect())
    }

    async fn list_columns(&self, db: &str, table: &str) -> CoreResult<Vec<ColumnMeta>> {
        let res = self
            .mongo_find_documents(db, table, None, None, None, None, Some(20))
            .await?;
        let mut field_types: BTreeMap<String, String> = BTreeMap::new();
        for doc in &res.documents {
            if let Some(obj) = doc.as_object() {
                for (k, v) in obj {
                    let ty = BsonValue::from_json(v).type_name().to_string();
                    field_types.entry(k.clone()).or_insert(ty);
                }
            }
        }
        let mut cols = Vec::new();
        if let Some(id_ty) = field_types.remove("_id") {
            cols.push(ColumnMeta {
                name: "_id".to_string(),
                data_type: id_ty,
                nullable: false,
                is_primary_key: true,
                default_value: None,
                comment: Some("Document primary key".to_string()),
                masking_rule: None,
            });
        }
        for (name, data_type) in field_types {
            cols.push(ColumnMeta {
                name,
                data_type,
                nullable: true,
                is_primary_key: false,
                default_value: None,
                comment: None,
                masking_rule: None,
            });
        }
        Ok(cols)
    }

    async fn list_indexes(&self, db: &str, table: &str) -> CoreResult<Vec<IndexMeta>> {
        let idxs = self.mongo_list_indexes(db, table).await?;
        Ok(idxs
            .into_iter()
            .map(|i| IndexMeta {
                name: i.name,
                unique: i.unique,
                columns: i.key.keys().cloned().collect(),
                index_type: Some("B-Tree".to_string()),
            })
            .collect())
    }

    async fn search_objects(&self, db: &str, query: &str) -> CoreResult<Vec<ObjectSearchHit>> {
        let needle = query.trim().to_ascii_lowercase();
        if needle.is_empty() {
            return Ok(Vec::new());
        }
        let cols = self.mongo_list_collections(db).await?;
        Ok(cols
            .into_iter()
            .filter(|c| c.name.to_ascii_lowercase().contains(&needle))
            .map(|c| ObjectSearchHit {
                kind: "collection".to_string(),
                database: self.effective_db(db).to_string(),
                table_name: c.name,
                column_name: None,
                data_type: Some("COLLECTION".to_string()),
                comment: None,
            })
            .collect())
    }

    async fn get_table_ddl(&self, db: &str, table: &str) -> CoreResult<String> {
        let indexes = self.mongo_list_indexes(db, table).await.unwrap_or_default();
        let mut lines = vec![format!("db.createCollection(\"{table}\");")];
        for idx in indexes {
            if idx.name == "_id_" {
                continue;
            }
            let key_json = JsonValue::Object(idx.key).to_string();
            let opts = if idx.unique {
                format!(", {{ name: \"{}\", unique: true }}", idx.name)
            } else {
                format!(", {{ name: \"{}\" }}", idx.name)
            };
            lines.push(format!(
                "db.getCollection(\"{table}\").createIndex({key_json}{opts});"
            ));
        }
        Ok(lines.join("\n"))
    }

    async fn execute_query(
        &self,
        req: QueryReq,
        tx: mpsc::Sender<QueryChunk>,
    ) -> CoreResult<QuerySummary> {
        let started = Instant::now();
        let target_db = req
            .database
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&self.endpoint.default_db)
            .to_string();

        let (cmd_name, cmd_doc) = parse_mongo_query_to_command(&req.sql, &target_db, req.limit)?;
        let mutating = is_mutating_mongo_command(&cmd_name);
        if self.read_only && mutating {
            return Err(CoreError::PermissionDenied(format!(
                "连接处于只读模式，已拦截 MongoDB 写入命令 ({cmd_name})"
            )));
        }

        let reply = self.run_command(&cmd_doc).await?;
        let docs = if reply.get_doc("cursor").is_some() {
            extract_cursor_docs(&reply)
        } else if let Some(dbs) = reply.get_array("databases") {
            dbs.iter().map(BsonValue::to_json).collect()
        } else {
            vec![reply.to_json()]
        };

        let (columns, rows) = docs_to_table_rows(&docs);
        let total_rows = rows.len();
        stream_chunks(&columns, rows, &tx).await;

        Ok(QuerySummary {
            success: true,
            database: target_db,
            total_rows,
            affected_rows: if mutating {
                reply
                    .get_i64("nModified")
                    .or_else(|| reply.get_i64("n"))
                    .and_then(|n| u64::try_from(n).ok())
            } else {
                None
            },
            is_dml_or_ddl: mutating,
            duration_ms: started.elapsed().as_millis() as u64,
            route_node: Some("direct-mongodb".to_string()),
            route_description: Some(format!(
                "MongoDB {}:{}",
                self.endpoint.host, self.endpoint.port
            )),
            masked_columns: BTreeMap::new(),
            error_message: None,
        })
    }

    async fn explain(&self, db: &str, sql: &str) -> CoreResult<ExplainResult> {
        let started = Instant::now();
        let target_db = self.effective_db(db);
        let (cmd_name, mut inner) = parse_mongo_query_to_command(sql, target_db, Some(50))?;
        if self.read_only && is_mutating_mongo_command(&cmd_name) {
            return Err(CoreError::PermissionDenied(
                "只读连接禁止对写命令执行 EXPLAIN".to_string(),
            ));
        }
        inner.fields.retain(|(k, _)| k != "$db");
        let explain_cmd = BsonDoc::new()
            .with("explain", BsonValue::Doc(inner))
            .with("verbosity", BsonValue::String("queryPlanner".to_string()))
            .with("$db", BsonValue::String(target_db.to_string()));
        let reply = self.run_command(&explain_cmd).await?;
        let mut row = BTreeMap::new();
        row.insert(
            "explain".to_string(),
            JsonValue::String(
                serde_json::to_string_pretty(&reply.to_json())
                    .unwrap_or_else(|_| reply.to_json().to_string()),
            ),
        );
        Ok(ExplainResult {
            success: true,
            columns: vec!["explain".to_string()],
            rows: vec![row],
            duration_ms: started.elapsed().as_millis() as u64,
            error_message: None,
        })
    }

    fn capabilities(&self) -> CapabilityFlags {
        CapabilityFlags::direct_full(self.read_only)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn test_bson_roundtrip_all_core_types() {
        let oid = [0x65, 0xA1, 0xB2, 0xC3, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08];
        let mut doc = BsonDoc::new();
        doc.push("_id", BsonValue::ObjectId(oid))
            .push("name", BsonValue::String("张三".to_string()))
            .push("age", BsonValue::Int32(31))
            .push("snowflake", BsonValue::Int64(9_007_199_254_740_999))
            .push("score", BsonValue::Double(98.5))
            .push("active", BsonValue::Bool(true))
            .push("createdAt", BsonValue::DateTime(1_700_000_000_000))
            .push("payload", BsonValue::Binary(0, vec![0xDE, 0xAD, 0xBE, 0xEF]))
            .push("pattern", BsonValue::Regex("^ord_\\d+".to_string(), "i".to_string()))
            .push("nothing", BsonValue::Null)
            .push(
                "tags",
                BsonValue::Array(vec![
                    BsonValue::String("vip".to_string()),
                    BsonValue::Int32(2),
                ]),
            )
            .push(
                "nested",
                BsonValue::Doc(BsonDoc::new().with("city", BsonValue::String("Shanghai".to_string()))),
            )
            .push("ts", BsonValue::Timestamp { time: 1700000000, inc: 3 });

        let encoded = encode_bson_doc(&doc).expect("encode bson");
        let (decoded, consumed) = decode_bson_doc(&encoded).expect("decode bson");
        assert_eq!(consumed, encoded.len());
        assert_eq!(decoded, doc);

        // Extended JSON conversion roundtrip for $oid and $date
        let ext = decoded.to_json();
        assert_eq!(ext["_id"]["$oid"], "65a1b2c30102030405060708");
        assert_eq!(ext["snowflake"], json!("9007199254740999"));
        let rebuilt = BsonValue::from_json(&json!({
            "_id": { "$oid": "65a1b2c30102030405060708" },
            "createdAt": { "$date": "2023-11-14T22:13:20+00:00" }
        }));
        match rebuilt {
            BsonValue::Doc(d) => {
                assert_eq!(d.get("_id"), Some(&BsonValue::ObjectId(oid)));
                assert_eq!(d.get("createdAt"), Some(&BsonValue::DateTime(1_700_000_000_000)));
            }
            other => panic!("expected Doc, got {other:?}"),
        }
    }

    #[test]
    fn test_op_msg_encode_and_decode_roundtrip() {
        let cmd = BsonDoc::new()
            .with("ping", BsonValue::Int32(1))
            .with("$db", BsonValue::String("admin".to_string()));
        let frame = encode_op_msg(42, &cmd).expect("encode op_msg");
        let msg_len = i32::from_le_bytes([frame[0], frame[1], frame[2], frame[3]]) as usize;
        let req_id = i32::from_le_bytes([frame[4], frame[5], frame[6], frame[7]]);
        let opcode = i32::from_le_bytes([frame[12], frame[13], frame[14], frame[15]]);
        assert_eq!(msg_len, frame.len());
        assert_eq!(req_id, 42);
        assert_eq!(opcode, OP_MSG);

        let decoded = decode_wire_reply(opcode, &frame[16..]).expect("decode op_msg");
        assert_eq!(decoded.fields[0].0, "ping");
        assert_eq!(decoded.get_i64("ping"), Some(1));
        assert_eq!(decoded.get_str("$db"), Some("admin"));
    }

    #[test]
    fn test_hmac_pbkdf2_and_scram_sha256_vectors() {
        // RFC 4231 Test Case 2: HMAC-SHA-256("Jefe", "what do ya want for nothing?")
        let mac = hmac_sha256(b"Jefe", b"what do ya want for nothing?");
        assert_eq!(
            encode_hex(&mac),
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843"
        );

        // RFC 7677 SCRAM-SHA-256 flow sanity check
        let salt_b64 = base64_encode(b"0123456789abcdef");
        let server_first = format!("r=clientnonce_servernonce,s={salt_b64},i=4096");
        let (client_final, server_sig) = scram_sha256_client_final(
            "n=alice,r=clientnonce",
            "clientnonce",
            &server_first,
            "s3cr3t!",
        )
        .expect("scram client final");
        assert!(client_final.starts_with("c=biws,r=clientnonce_servernonce,p="));
        assert_eq!(server_sig.len(), 32);

        // Reject mismatched nonce prefix
        let bad = scram_sha256_client_final(
            "n=alice,r=clientnonce",
            "clientnonce",
            &format!("r=evil_nonce,s={salt_b64},i=4096"),
            "s3cr3t!",
        );
        assert!(bad.is_err());
    }

    #[test]
    fn test_parse_mongo_query_modes() {
        let (k1, d1) =
            parse_mongo_query_to_command("db.orders.find({\"status\": \"PAID\"})", "shop", Some(20))
                .unwrap();
        assert_eq!(k1, "find");
        assert_eq!(d1.fields[0].0, "find");
        assert_eq!(d1.get_str("find"), Some("orders"));
        assert_eq!(d1.get_i64("limit"), Some(20));

        let (k2, d2) =
            parse_mongo_query_to_command("SELECT * FROM users LIMIT 15;", "app", None).unwrap();
        assert_eq!(k2, "find");
        assert_eq!(d2.get_str("find"), Some("users"));
        assert_eq!(d2.get_i64("limit"), Some(15));

        let (k3, d3) =
            parse_mongo_query_to_command(r#"{"$db":"test","ping":1}"#, "admin", None).unwrap();
        assert_eq!(k3, "ping");
        // Command key MUST be placed first regardless of alphabetical JSON key order
        assert_eq!(d3.fields[0].0, "ping");
        assert_eq!(d3.get_str("$db"), Some("test"));
    }

    #[test]
    fn test_parse_mongo_srv_and_multi_seed_failover_parsing() {
        let mut base = DirectConfig {
            db_type: pacer_core::DbEngineType::MongoDb,
            host: None,
            port: None,
            database: None,
            jdbc_url: "mongodb+srv://app:secret@cluster0.demo.mongodb.net/analytics?authSource=admin&replicaSet=atlas-rs0".to_string(),
            driver_ref: None,
            driver_class: None,
            username: Some("app".to_string()),
            driver_properties: BTreeMap::new(),
            ssh: None,
            ssl: None,
            read_only: false,
            schema_pattern: None,
            object_filter: None,
            options: None,
            connection_type: None,
            auth_type: None,
            password_save_mode: None,
            socket_path: None,
            has_saved_password: false,
            driver_override_mode: None,
            external_driver_jar: None,
            external_driver_class: None,
            odbc_driver_name: None,
            odbc_connection_string: None,
            ssh_jump_hosts: Vec::new(),
            use_ssh_agent: false,
            proxy_url: None,
            cloud_auth_type: None,
            keepalive_secs: None,
            color_tag: None,
        };

        let srv = parse_mongo_connection_seeds(&base);
        assert!(srv.is_srv);
        assert!(srv.use_tls);
        assert_eq!(srv.default_db, "analytics");
        assert_eq!(srv.auth_source, "admin");
        assert_eq!(srv.replica_set.as_deref(), Some("atlas-rs0"));
        assert_eq!(srv.seeds, vec![("cluster0.demo.mongodb.net".to_string(), 27017)]);

        // Multi-seed comma-separated hosts with tls=false
        base.jdbc_url =
            "mongodb://node1.internal:27017,node2.internal:27018,node3.internal/orders?replicaSet=rs1&tls=false"
                .to_string();
        let multi = parse_mongo_connection_seeds(&base);
        assert!(!multi.is_srv);
        assert!(!multi.use_tls);
        assert_eq!(multi.default_db, "orders");
        assert_eq!(multi.replica_set.as_deref(), Some("rs1"));
        assert_eq!(
            multi.seeds,
            vec![
                ("node1.internal".to_string(), 27017),
                ("node2.internal".to_string(), 27018),
                ("node3.internal".to_string(), 27017),
            ]
        );

        // Parse both dig and Windows nslookup SRV output formats
        let dig_out = "10 5 27017 shard-b.demo.net.\n0 0 27017 shard-a.demo.net.\n";
        let dig_hosts = parse_srv_lookup_output(dig_out);
        assert_eq!(
            dig_hosts,
            vec![
                ("shard-a.demo.net".to_string(), 27017),
                ("shard-b.demo.net".to_string(), 27017),
            ]
        );

        let nslookup_out = "priority = 5\nweight = 0\nport = 27017\nsvr hostname = m2.demo.net\npriority = 1\nweight = 0\nport = 27018\nsvr hostname = m1.demo.net\n";
        let win_hosts = parse_srv_lookup_output(nslookup_out);
        assert_eq!(
            win_hosts,
            vec![
                ("m1.demo.net".to_string(), 27018),
                ("m2.demo.net".to_string(), 27017),
            ]
        );
    }
}
