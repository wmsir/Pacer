use std::net::IpAddr;

use chrono::{DateTime, Datelike, Local, NaiveDate, Timelike, Utc};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use pacer_core::ColumnMeta;
use pacer_drivers::mongodb::hmac_sha256;

use crate::studio_power::MockDataColumnRuleDto;

// ============================================================================
// 1. Mock Data Generator Pure PRNG & Cell Builders
// ============================================================================

pub(crate) struct FastRng(pub(crate) u64);

impl FastRng {
    pub(crate) fn seeded() -> Self {
        let b = *Uuid::new_v4().as_bytes();
        let seed = u64::from_le_bytes([b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7]]) | 1;
        Self(seed)
    }

    pub(crate) fn next_u64(&mut self) -> u64 {
        let mut x = self.0;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.0 = x;
        x.wrapping_mul(0x2545_F491_4F6C_DD1D)
    }

    pub(crate) fn next_f64(&mut self) -> f64 {
        (self.next_u64() >> 11) as f64 / ((1u64 << 53) as f64)
    }

    pub(crate) fn range_u64(&mut self, lo: u64, hi_inclusive: u64) -> u64 {
        if hi_inclusive <= lo {
            return lo;
        }
        let span = hi_inclusive - lo + 1;
        lo + (self.next_u64() % span)
    }

    pub(crate) fn pick<'a, T>(&mut self, items: &'a [T]) -> &'a T {
        let idx = (self.next_u64() as usize) % items.len();
        &items[idx]
    }
}

const CN_SURNAMES: &[&str] = &[
    "王", "李", "张", "刘", "陈", "杨", "赵", "黄", "周", "吴", "徐", "孙", "胡", "朱", "高",
    "林", "何", "郭", "马", "罗", "梁", "宋", "郑", "谢", "韩", "唐", "冯", "于", "董", "萧",
];
const CN_GIVEN: &[&str] = &[
    "伟", "芳", "娜", "秀英", "敏", "静", "强", "磊", "洋", "艳", "勇", "军", "杰", "娟", "涛",
    "明", "超", "秀兰", "霞", "平", "刚", "桂英", "浩然", "子轩", "梓涵", "一诺", "欣怡", "宇轩",
    "思远", "嘉豪",
];
const CN_PHONE_PREFIXES: &[&str] = &[
    "130", "131", "135", "136", "138", "139", "150", "151", "158", "159", "176", "177", "180",
    "186", "188", "189", "198", "199",
];
const CN_AREA_CODES: &[&str] = &[
    "110101", "310101", "440103", "440304", "330102", "320102", "510104", "420102", "610102",
];
const EMAIL_DOMAINS: &[&str] = &["example.com", "corp.cn", "mail.test", "demo.org", "cloud.net"];

/// Generates a valid 18-digit Chinese ID card number with GB 11643-1999 ISO 7064 MOD 11-2 checksum.
pub fn generate_valid_cn_id_card_with_seed(seed: u64) -> String {
    let mut rng = FastRng(seed | 1);
    generate_cn_id_card(&mut rng)
}

pub(crate) fn generate_cn_id_card(rng: &mut FastRng) -> String {
    const WEIGHTS: [u32; 17] = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2];
    const CHECK_CHARS: [char; 11] = ['1', '0', 'X', '9', '8', '7', '6', '5', '4', '3', '2'];
    let area = *rng.pick(CN_AREA_CODES);
    let year = rng.range_u64(1970, 2005);
    let month = rng.range_u64(1, 12);
    let day = rng.range_u64(1, 28);
    let seq = rng.range_u64(100, 999);
    let body = format!("{area}{year:04}{month:02}{day:02}{seq:03}");
    let sum: u32 = body
        .bytes()
        .zip(WEIGHTS.iter())
        .map(|(b, &w)| u32::from(b - b'0') * w)
        .sum();
    let check = CHECK_CHARS[(sum % 11) as usize];
    format!("{body}{check}")
}

pub(crate) fn generate_simple_regex(pattern: &str, rng: &mut FastRng) -> String {
    let chars: Vec<char> = pattern.chars().collect();
    let mut i = 0usize;
    let mut out = String::new();
    while i < chars.len() {
        let emit_unit = |unit: &str, count: usize, buf: &mut String, r: &mut FastRng| {
            for _ in 0..count {
                match unit {
                    "DIGIT" => buf.push((b'0' + (r.next_u64() % 10) as u8) as char),
                    "UPPER" => buf.push((b'A' + (r.next_u64() % 26) as u8) as char),
                    "LOWER" => buf.push((b'a' + (r.next_u64() % 26) as u8) as char),
                    "ALNUM" => {
                        const SET: &[u8] =
                            b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
                        buf.push(SET[(r.next_u64() as usize) % SET.len()] as char);
                    }
                    lit => buf.push_str(lit),
                }
            }
        };

        let unit = if chars[i] == '\\' && i + 1 < chars.len() {
            let next = chars[i + 1];
            i += 2;
            match next {
                'd' => "DIGIT".to_string(),
                'w' => "ALNUM".to_string(),
                other => other.to_string(),
            }
        } else if chars[i] == '[' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == ']') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                i += close + 2;
                match inner.as_str() {
                    "0-9" => "DIGIT".to_string(),
                    "A-Z" => "UPPER".to_string(),
                    "a-z" => "LOWER".to_string(),
                    "A-Za-z0-9" | "a-zA-Z0-9" => "ALNUM".to_string(),
                    _ => {
                        let pool: Vec<char> = inner.chars().collect();
                        if pool.is_empty() {
                            "X".to_string()
                        } else {
                            pool[(rng.next_u64() as usize) % pool.len()].to_string()
                        }
                    }
                }
            } else {
                i += 1;
                "[".to_string()
            }
        } else if chars[i] == '(' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == ')') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                i += close + 2;
                let opts: Vec<&str> = inner.split('|').collect();
                (*rng.pick(&opts)).to_string()
            } else {
                i += 1;
                "(".to_string()
            }
        } else {
            let c = chars[i];
            i += 1;
            c.to_string()
        };

        // Check quantifier `{n}`
        let mut repeat = 1usize;
        if i < chars.len() && chars[i] == '{' {
            if let Some(close) = chars[i + 1..].iter().position(|&c| c == '}') {
                let inner: String = chars[i + 1..i + 1 + close].iter().collect();
                if let Ok(n) = inner.trim().parse::<usize>() {
                    repeat = n.clamp(1, 64);
                    i += close + 2;
                }
            }
        }
        emit_unit(&unit, repeat, &mut out, rng);
    }
    out
}

pub(crate) fn infer_auto_generator(col_name: &str, col_meta: Option<&ColumnMeta>) -> &'static str {
    let low = col_name.to_ascii_lowercase();
    if low.contains("phone") || low.contains("mobile") || low.contains("tel") {
        return "phone_cn";
    }
    if low.contains("email") || low.contains("mail") {
        return "email";
    }
    if low.contains("id_card") || low.contains("idcard") || low.contains("identity") {
        return "id_card_cn";
    }
    if low.contains("uuid") || low.contains("guid") {
        return "uuid";
    }
    if low.contains("name") || low.contains("user") || low.contains("author") {
        return "chinese_name";
    }
    if let Some(meta) = col_meta {
        let ty = meta.data_type.to_ascii_lowercase();
        if ty.contains("datetime") || ty.contains("timestamp") {
            return "datetime_range";
        }
        if ty.contains("date") {
            return "date_range";
        }
        if ty.contains("decimal")
            || ty.contains("numeric")
            || ty.contains("float")
            || ty.contains("double")
        {
            return "decimal_range";
        }
        if ty.contains("int") || ty.contains("serial") {
            return "int_range";
        }
    }
    "chinese_name"
}

pub(crate) fn generate_mock_cell(
    rule: &MockDataColumnRuleDto,
    col_meta: Option<&ColumnMeta>,
    row_idx: usize,
    fk_pool: Option<&[Value]>,
    rng: &mut FastRng,
) -> Value {
    let null_rate = rule.null_rate.unwrap_or(0.0).clamp(0.0, 1.0);
    if null_rate > 0.0 && rng.next_f64() < null_rate {
        return Value::Null;
    }

    let gen = if rule.generator == "auto" {
        infer_auto_generator(&rule.column_name, col_meta)
    } else {
        rule.generator.as_str()
    };

    match gen {
        "null" => Value::Null,
        "fixed" => Value::String(
            rule.pattern
                .clone()
                .or_else(|| rule.options.as_ref().and_then(|o| o.first().cloned()))
                .unwrap_or_default(),
        ),
        "sequence" => {
            let start = rule.min.unwrap_or(1.0) as i64;
            json!(start + row_idx as i64)
        }
        "chinese_name" => Value::String(format!("{}{}", rng.pick(CN_SURNAMES), rng.pick(CN_GIVEN))),
        "phone_cn" => {
            let pref = *rng.pick(CN_PHONE_PREFIXES);
            let tail = rng.range_u64(10_000_000, 99_999_999);
            Value::String(format!("{pref}{tail}"))
        }
        "id_card_cn" => Value::String(generate_cn_id_card(rng)),
        "email" => {
            let n = rng.range_u64(1000, 999_999);
            let dom = *rng.pick(EMAIL_DOMAINS);
            Value::String(format!("user{n}@{dom}"))
        }
        "uuid" => Value::String(Uuid::new_v4().to_string()),
        "int_range" => {
            let lo = rule.min.unwrap_or(1.0) as i64;
            let hi = rule.max.unwrap_or(10_000.0) as i64;
            let (a, b) = if lo <= hi { (lo, hi) } else { (hi, lo) };
            let span = (b.saturating_sub(a) as u64).saturating_add(1).max(1);
            json!(a.saturating_add((rng.next_u64() % span) as i64))
        }
        "decimal_range" => {
            let lo = rule.min.unwrap_or(1.0);
            let hi = rule.max.unwrap_or(9_999.99);
            let val = lo + (hi - lo) * rng.next_f64();
            let rounded = (val * 100.0).round() / 100.0;
            json!(rounded)
        }
        "date_range" => {
            let base = NaiveDate::from_ymd_opt(2024, 1, 1).unwrap_or_default();
            let days = rng.range_u64(0, 730) as i64;
            let d = base + chrono::Duration::days(days);
            Value::String(d.format("%Y-%m-%d").to_string())
        }
        "datetime_range" => {
            let base = NaiveDate::from_ymd_opt(2024, 1, 1)
                .and_then(|d| d.and_hms_opt(0, 0, 0))
                .unwrap_or_else(|| DateTime::UNIX_EPOCH.naive_utc());
            let secs = rng.range_u64(0, 730 * 86_400) as i64;
            let dt = base + chrono::Duration::seconds(secs);
            Value::String(dt.format("%Y-%m-%d %H:%M:%S").to_string())
        }
        "enum_list" => {
            if let Some(opts) = rule.options.as_ref().filter(|o| !o.is_empty()) {
                Value::String((*rng.pick(opts)).clone())
            } else {
                Value::String("ACTIVE".to_string())
            }
        }
        "regex_simple" => {
            let pat = rule.pattern.as_deref().unwrap_or("CODE-[0-9]{6}");
            Value::String(generate_simple_regex(pat, rng))
        }
        "fk_sample" => {
            if let Some(pool) = fk_pool.filter(|p| !p.is_empty()) {
                (*rng.pick(pool)).clone()
            } else {
                json!(rng.range_u64(1, 100))
            }
        }
        _ => Value::String(format!("sample_{}", row_idx + 1)),
    }
}

// ============================================================================
// 2. Automation Webhook SSRF Validation & 5-Field Cron Matcher
// ============================================================================

pub(crate) fn validate_webhook_url(raw: &str) -> Result<url::Url, String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err("Webhook URL 不能为空".to_string());
    }
    let parsed = url::Url::parse(trimmed).map_err(|e| format!("Webhook URL 格式非法: {e}"))?;
    let scheme = parsed.scheme().to_ascii_lowercase();
    if scheme != "https" && scheme != "http" {
        return Err("Webhook URL 仅支持 http:// 或 https:// 协议".to_string());
    }
    let host = parsed
        .host_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| "Webhook URL 缺少主机名".to_string())?;
    let host_low = host
        .trim_matches(|c| c == '[' || c == ']')
        .to_ascii_lowercase();
    if matches!(
        host_low.as_str(),
        "169.254.169.254"
            | "100.100.100.200"
            | "metadata.google.internal"
            | "metadata.goog"
            | "instance-data"
            | "fd00:ec2::254"
            | "0.0.0.0"
            | "::"
    ) {
        return Err(format!(
            "安全限制：禁止向云元数据或保留地址发送 Webhook 请求 ({host})"
        ));
    }
    if let Ok(ip) = host_low.parse::<IpAddr>() {
        let blocked = match ip {
            IpAddr::V4(v4) => v4.is_link_local() || v4.is_unspecified() || v4.is_multicast(),
            IpAddr::V6(v6) => {
                v6.is_unspecified()
                    || v6.is_multicast()
                    || (v6.segments()[0] & 0xffc0) == 0xfe80
            }
        };
        if blocked {
            return Err(format!(
                "安全限制：禁止向链路本地或未指定网段地址发送 Webhook 请求 ({host})"
            ));
        }
    }
    Ok(parsed)
}

pub(crate) fn build_webhook_payload(
    webhook_kind: &str,
    title: &str,
    text: &str,
    details: Value,
) -> Value {
    match webhook_kind.trim().to_ascii_lowercase().as_str() {
        "feishu" | "lark" => json!({
            "msg_type": "text",
            "content": { "text": text }
        }),
        "dingtalk" => json!({
            "msgtype": "text",
            "text": { "content": text }
        }),
        "wecom" | "wxwork" | "wechat" => json!({
            "msgtype": "text",
            "text": { "content": text }
        }),
        _ => json!({
            "event": "pacer_automation",
            "title": title,
            "text": text,
            "timestamp": Utc::now().to_rfc3339(),
            "details": details,
        }),
    }
}

fn parse_cron_atom(raw: &str, min: u32, max: u32, is_dow: bool, is_month: bool) -> Option<u32> {
    let trimmed = raw.trim();
    if let Ok(n) = trimmed.parse::<u32>() {
        if is_dow && n == 7 {
            return Some(7);
        }
        if n >= min && n <= max {
            return Some(n);
        }
        return None;
    }
    let up = trimmed.to_ascii_uppercase();
    if is_month {
        return match up.as_str() {
            "JAN" => Some(1),
            "FEB" => Some(2),
            "MAR" => Some(3),
            "APR" => Some(4),
            "MAY" => Some(5),
            "JUN" => Some(6),
            "JUL" => Some(7),
            "AUG" => Some(8),
            "SEP" => Some(9),
            "OCT" => Some(10),
            "NOV" => Some(11),
            "DEC" => Some(12),
            _ => None,
        };
    }
    if is_dow {
        return match up.as_str() {
            "SUN" => Some(0),
            "MON" => Some(1),
            "TUE" => Some(2),
            "WED" => Some(3),
            "THU" => Some(4),
            "FRI" => Some(5),
            "SAT" => Some(6),
            _ => None,
        };
    }
    None
}

fn matches_cron_field(
    field: &str,
    val: u32,
    min: u32,
    max: u32,
    is_dow: bool,
    is_month: bool,
) -> bool {
    let trimmed = field.trim();
    if trimmed.is_empty() {
        return false;
    }
    for part in trimmed.split(',') {
        let item = part.trim();
        if item.is_empty() {
            return false;
        }
        let (base, step) = match item.split_once('/') {
            Some((b, s)) => {
                let Ok(step_n) = s.trim().parse::<u32>() else {
                    return false;
                };
                if step_n == 0 {
                    return false;
                }
                (b.trim(), Some(step_n))
            }
            None => (item, None),
        };

        let matched = if base == "*" {
            match step {
                Some(st) => (val >= min && val <= max) && (val - min).is_multiple_of(st),
                None => val >= min && val <= max,
            }
        } else if let Some((lo_s, hi_s)) = base.split_once('-') {
            let Some(lo) = parse_cron_atom(lo_s, min, max, is_dow, is_month) else {
                return false;
            };
            let Some(hi) = parse_cron_atom(hi_s, min, max, is_dow, is_month) else {
                return false;
            };
            let eff_max = if is_dow { 7 } else { max };
            if lo > hi || hi > eff_max {
                return false;
            }
            let st = step.unwrap_or(1);
            let check_val = |v: u32| v >= lo && v <= hi && (v - lo).is_multiple_of(st);
            check_val(val) || (is_dow && val == 0 && check_val(7))
        } else {
            let Some(single) = parse_cron_atom(base, min, max, is_dow, is_month) else {
                return false;
            };
            let norm_single = if is_dow && single == 7 { 0 } else { single };
            match step {
                Some(st) => {
                    val >= norm_single && val <= max && (val - norm_single).is_multiple_of(st)
                }
                None => val == norm_single,
            }
        };

        if matched {
            return true;
        }
    }
    false
}

/// Evaluates a standard 5-field Cron expression (`minute hour day_of_month month day_of_week`)
/// supporting `*`, `*/n`, `a-b`, `a-b/n`, and comma-separated lists `a,b,c`.
pub fn matches_cron_5_field(expr: &str, dt: &DateTime<Local>) -> bool {
    let parts: Vec<&str> = expr.split_whitespace().collect();
    if parts.len() != 5 {
        return false;
    }
    let minute = dt.minute();
    let hour = dt.hour();
    let dom = dt.day();
    let month = dt.month();
    let dow = dt.weekday().num_days_from_sunday(); // 0 = Sunday .. 6 = Saturday

    if !matches_cron_field(parts[0], minute, 0, 59, false, false) {
        return false;
    }
    if !matches_cron_field(parts[1], hour, 0, 23, false, false) {
        return false;
    }
    if !matches_cron_field(parts[3], month, 1, 12, false, true) {
        return false;
    }

    let dom_wild = parts[2].trim() == "*";
    let dow_wild = parts[4].trim() == "*";
    let dom_ok = matches_cron_field(parts[2], dom, 1, 31, false, false);
    let dow_ok = matches_cron_field(parts[4], dow, 0, 6, true, false);

    if !dom_wild && !dow_wild {
        dom_ok || dow_ok
    } else {
        dom_ok && dow_ok
    }
}

// ============================================================================
// 3. RFC 1952 GZIP / RFC 1951 DEFLATE Codec
// ============================================================================

fn crc32_ieee(data: &[u8]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for &b in data {
        crc ^= u32::from(b);
        for _ in 0..8 {
            if (crc & 1) != 0 {
                crc = (crc >> 1) ^ 0xEDB8_8320;
            } else {
                crc >>= 1;
            }
        }
    }
    !crc
}

fn reverse_bits(mut val: u32, len: u8) -> u32 {
    let mut res = 0u32;
    for _ in 0..len {
        res = (res << 1) | (val & 1);
        val >>= 1;
    }
    res
}

struct BitWriter {
    buf: Vec<u8>,
    bit_buf: u64,
    bit_cnt: u8,
}

impl BitWriter {
    fn new(cap: usize) -> Self {
        Self {
            buf: Vec::with_capacity(cap),
            bit_buf: 0,
            bit_cnt: 0,
        }
    }

    fn write_bits(&mut self, value: u32, count: u8) {
        self.bit_buf |= u64::from(value) << self.bit_cnt;
        self.bit_cnt += count;
        while self.bit_cnt >= 8 {
            self.buf.push((self.bit_buf & 0xFF) as u8);
            self.bit_buf >>= 8;
            self.bit_cnt -= 8;
        }
    }

    fn write_huffman_fixed_lit(&mut self, sym: u16) {
        let (code, len) = match sym {
            0..=143 => (0x30u32 + u32::from(sym), 8u8),
            144..=255 => (0x190u32 + u32::from(sym - 144), 9u8),
            256..=279 => (u32::from(sym - 256), 7u8),
            280..=287 => (0xC0u32 + u32::from(sym - 280), 8u8),
            _ => (0, 7),
        };
        self.write_bits(reverse_bits(code, len), len);
    }

    fn write_huffman_fixed_dist(&mut self, sym: u16) {
        self.write_bits(reverse_bits(u32::from(sym), 5), 5);
    }

    fn finish(mut self) -> Vec<u8> {
        if self.bit_cnt > 0 {
            self.buf.push((self.bit_buf & 0xFF) as u8);
        }
        self.buf
    }
}

const LEN_BASE: [u16; 29] = [
    3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
    131, 163, 195, 227, 258,
];
const LEN_EXTRA: [u8; 29] = [
    0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
];
const DIST_BASE: [u16; 30] = [
    1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
    2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
];
const DIST_EXTRA: [u8; 30] = [
    0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
    13, 13,
];

fn encode_length_code(len: usize) -> (u16, u8, u32) {
    for i in (0..LEN_BASE.len()).rev() {
        let base = usize::from(LEN_BASE[i]);
        if len >= base {
            return (257 + i as u16, LEN_EXTRA[i], (len - base) as u32);
        }
    }
    (257, 0, 0)
}

fn encode_dist_code(dist: usize) -> (u16, u8, u32) {
    for i in (0..DIST_BASE.len()).rev() {
        let base = usize::from(DIST_BASE[i]);
        if dist >= base {
            return (i as u16, DIST_EXTRA[i], (dist - base) as u32);
        }
    }
    (0, 0, 0)
}

/// RFC 1952 GZIP compressor using RFC 1951 Fixed-Huffman LZ77 DEFLATE.
pub fn gzip_compress(input: &[u8]) -> Vec<u8> {
    let mut bw = BitWriter::new(input.len() / 2 + 32);
    // BFINAL=1, BTYPE=01 (Fixed Huffman)
    bw.write_bits(1, 1);
    bw.write_bits(1, 2);

    const HASH_BITS: usize = 15;
    const HASH_SIZE: usize = 1 << HASH_BITS;
    let mut head = vec![u32::MAX; HASH_SIZE];
    let hash3 = |b: &[u8]| -> usize {
        let v = (u32::from(b[0]) << 16) ^ (u32::from(b[1]) << 8) ^ u32::from(b[2]);
        ((v.wrapping_mul(2_654_435_761)) >> (32 - HASH_BITS)) as usize
    };

    let mut pos = 0usize;
    while pos < input.len() {
        let mut best_len = 0usize;
        let mut best_dist = 0usize;
        if pos + 3 <= input.len() {
            let h = hash3(&input[pos..pos + 3]);
            let prev = head[h];
            head[h] = pos as u32;
            if prev != u32::MAX {
                let p = prev as usize;
                let dist = pos - p;
                if dist > 0 && dist <= 32_768 {
                    let max_len = (input.len() - pos).min(258);
                    let mut m = 0usize;
                    while m < max_len && input[p + m] == input[pos + m] {
                        m += 1;
                    }
                    if m >= 3 {
                        best_len = m;
                        best_dist = dist;
                    }
                }
            }
        }
        if best_len >= 3 {
            let (lsym, lextra, lval) = encode_length_code(best_len);
            bw.write_huffman_fixed_lit(lsym);
            if lextra > 0 {
                bw.write_bits(lval, lextra);
            }
            let (dsym, dextra, dval) = encode_dist_code(best_dist);
            bw.write_huffman_fixed_dist(dsym);
            if dextra > 0 {
                bw.write_bits(dval, dextra);
            }
            let end_pos = pos + best_len;
            pos += 1;
            while pos < end_pos && pos + 3 <= input.len() {
                head[hash3(&input[pos..pos + 3])] = pos as u32;
                pos += 1;
            }
            pos = end_pos;
        } else {
            bw.write_huffman_fixed_lit(u16::from(input[pos]));
            pos += 1;
        }
    }
    // End-of-block symbol 256
    bw.write_huffman_fixed_lit(256);
    let deflated = bw.finish();

    let mut out = Vec::with_capacity(18 + deflated.len());
    out.extend_from_slice(&[0x1f, 0x8b, 0x08, 0x00, 0, 0, 0, 0, 0x00, 0xff]);
    out.extend_from_slice(&deflated);
    out.extend_from_slice(&crc32_ieee(input).to_le_bytes());
    out.extend_from_slice(&(input.len() as u32).to_le_bytes());
    out
}

struct BitReader<'a> {
    data: &'a [u8],
    byte_pos: usize,
    bit_buf: u64,
    bit_cnt: u8,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            byte_pos: 0,
            bit_buf: 0,
            bit_cnt: 0,
        }
    }

    fn ensure(&mut self, n: u8) -> Result<(), String> {
        while self.bit_cnt < n {
            if self.byte_pos >= self.data.len() {
                return Err("GZIP/DEFLATE 数据流提前结束".to_string());
            }
            self.bit_buf |= u64::from(self.data[self.byte_pos]) << self.bit_cnt;
            self.byte_pos += 1;
            self.bit_cnt += 8;
        }
        Ok(())
    }

    fn read_bits(&mut self, n: u8) -> Result<u32, String> {
        if n == 0 {
            return Ok(0);
        }
        self.ensure(n)?;
        let val = (self.bit_buf & ((1u64 << n) - 1)) as u32;
        self.bit_buf >>= n;
        self.bit_cnt -= n;
        Ok(val)
    }

    fn align_byte(&mut self) {
        let drop = self.bit_cnt % 8;
        self.bit_buf >>= drop;
        self.bit_cnt -= drop;
    }

    fn read_exact_bytes(&mut self, n: usize) -> Result<Vec<u8>, String> {
        self.align_byte();
        let mut out = Vec::with_capacity(n);
        while out.len() < n && self.bit_cnt >= 8 {
            out.push((self.bit_buf & 0xFF) as u8);
            self.bit_buf >>= 8;
            self.bit_cnt -= 8;
        }
        let rem = n - out.len();
        if self.byte_pos + rem > self.data.len() {
            return Err("DEFLATE 未压缩块长度越界".to_string());
        }
        out.extend_from_slice(&self.data[self.byte_pos..self.byte_pos + rem]);
        self.byte_pos += rem;
        Ok(out)
    }
}

struct HuffmanTree {
    max_bits: u8,
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl HuffmanTree {
    fn from_lengths(lengths: &[u8]) -> Result<Self, String> {
        let mut counts = [0u16; 16];
        let mut max_bits = 0u8;
        for &l in lengths {
            if l > 15 {
                return Err("DEFLATE Huffman 码长超过 15 bit".to_string());
            }
            if l > 0 {
                counts[l as usize] += 1;
                max_bits = max_bits.max(l);
            }
        }
        let mut offsets = [0u16; 16];
        let mut total = 0u16;
        for bits in 1..=15 {
            offsets[bits] = total;
            total = total.saturating_add(counts[bits]);
        }
        let mut symbols = vec![0u16; total as usize];
        for (sym, &l) in lengths.iter().enumerate() {
            if l > 0 {
                let pos = offsets[l as usize] as usize;
                symbols[pos] = sym as u16;
                offsets[l as usize] += 1;
            }
        }
        Ok(Self {
            max_bits,
            counts,
            symbols,
        })
    }

    fn decode(&self, br: &mut BitReader<'_>) -> Result<u16, String> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0i32;
        for len in 1..=self.max_bits {
            code |= br.read_bits(1)? as i32;
            let count = i32::from(self.counts[len as usize]);
            if code - count < first {
                return Ok(self.symbols[(index + (code - first)) as usize]);
            }
            index += count;
            first += count;
            first <<= 1;
            code <<= 1;
        }
        Err("无效的 DEFLATE Huffman 编码".to_string())
    }
}

/// RFC 1951 raw DEFLATE inflater supporting block types 0 (stored), 1 (fixed), 2 (dynamic).
pub(crate) fn inflate_raw_deflate(
    deflate_slice: &[u8],
    max_decompress_bytes: usize,
) -> Result<Vec<u8>, String> {
    let mut br = BitReader::new(deflate_slice);
    let mut out =
        Vec::with_capacity(deflate_slice.len().saturating_mul(3).min(max_decompress_bytes));

    loop {
        let bfinal = br.read_bits(1)?;
        let btype = br.read_bits(2)?;
        match btype {
            0 => {
                let hdr = br.read_exact_bytes(4)?;
                let len = u16::from_le_bytes([hdr[0], hdr[1]]) as usize;
                let nlen = u16::from_le_bytes([hdr[2], hdr[3]]);
                if (len as u16) != !nlen {
                    return Err("DEFLATE 未压缩块长度校验失败".to_string());
                }
                let raw = br.read_exact_bytes(len)?;
                if out.len().saturating_add(raw.len()) > max_decompress_bytes {
                    return Err("DEFLATE 解压后体积超过安全上限".to_string());
                }
                out.extend_from_slice(&raw);
            }
            1 | 2 => {
                let (lit_tree, dist_tree) = if btype == 1 {
                    let mut lit_lens = [0u8; 288];
                    lit_lens[0..=143].fill(8);
                    lit_lens[144..=255].fill(9);
                    lit_lens[256..=279].fill(7);
                    lit_lens[280..=287].fill(8);
                    let dist_lens = [5u8; 32];
                    (
                        HuffmanTree::from_lengths(&lit_lens)?,
                        HuffmanTree::from_lengths(&dist_lens)?,
                    )
                } else {
                    const CL_ORDER: [usize; 19] = [
                        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                    ];
                    let hlit = br.read_bits(5)? as usize + 257;
                    let hdist = br.read_bits(5)? as usize + 1;
                    let hclen = br.read_bits(4)? as usize + 4;
                    let mut cl_lens = [0u8; 19];
                    for &idx in &CL_ORDER[..hclen] {
                        cl_lens[idx] = br.read_bits(3)? as u8;
                    }
                    let cl_tree = HuffmanTree::from_lengths(&cl_lens)?;
                    let total_lens = hlit + hdist;
                    let mut all_lens = Vec::with_capacity(total_lens);
                    while all_lens.len() < total_lens {
                        let sym = cl_tree.decode(&mut br)?;
                        match sym {
                            0..=15 => all_lens.push(sym as u8),
                            16 => {
                                let prev = *all_lens
                                    .last()
                                    .ok_or_else(|| "DEFLATE 动态码表非法重复".to_string())?;
                                let rep = br.read_bits(2)? as usize + 3;
                                for _ in 0..rep {
                                    all_lens.push(prev);
                                }
                            }
                            17 => {
                                let rep = br.read_bits(3)? as usize + 3;
                                all_lens.resize(all_lens.len() + rep, 0);
                            }
                            18 => {
                                let rep = br.read_bits(7)? as usize + 11;
                                all_lens.resize(all_lens.len() + rep, 0);
                            }
                            _ => return Err("DEFLATE 动态码表符号越界".to_string()),
                        }
                    }
                    if all_lens.len() < total_lens {
                        return Err("DEFLATE 动态码表长度不足".to_string());
                    }
                    (
                        HuffmanTree::from_lengths(&all_lens[..hlit])?,
                        HuffmanTree::from_lengths(&all_lens[hlit..total_lens])?,
                    )
                };

                loop {
                    let sym = lit_tree.decode(&mut br)?;
                    if sym < 256 {
                        if out.len() >= max_decompress_bytes {
                            return Err("DEFLATE 解压后体积超过安全上限".to_string());
                        }
                        out.push(sym as u8);
                    } else if sym == 256 {
                        break;
                    } else {
                        let l_idx = (sym - 257) as usize;
                        if l_idx >= LEN_BASE.len() {
                            return Err("DEFLATE 长度符号越界".to_string());
                        }
                        let length = usize::from(LEN_BASE[l_idx])
                            + br.read_bits(LEN_EXTRA[l_idx])? as usize;
                        let d_sym = dist_tree.decode(&mut br)? as usize;
                        if d_sym >= DIST_BASE.len() {
                            return Err("DEFLATE 距离符号越界".to_string());
                        }
                        let dist = usize::from(DIST_BASE[d_sym])
                            + br.read_bits(DIST_EXTRA[d_sym])? as usize;
                        if dist == 0 || dist > out.len() {
                            return Err("DEFLATE 回溯距离越界".to_string());
                        }
                        if out.len().saturating_add(length) > max_decompress_bytes {
                            return Err("DEFLATE 解压后体积超过安全上限".to_string());
                        }
                        for _ in 0..length {
                            let b = out[out.len() - dist];
                            out.push(b);
                        }
                    }
                }
            }
            _ => return Err("无效的 DEFLATE 压缩块类型 (3)".to_string()),
        }
        if bfinal != 0 {
            break;
        }
    }
    Ok(out)
}

/// RFC 1952 GZIP decompressor supporting all RFC 1951 DEFLATE block types (0/1/2).
pub fn gzip_decompress(data: &[u8]) -> Result<Vec<u8>, String> {
    if data.len() < 18 || data[0] != 0x1f || data[1] != 0x8b || data[2] != 0x08 {
        return Err("不是有效的 GZIP 文件头".to_string());
    }
    let flg = data[3];
    let mut pos = 10usize;
    if (flg & 0x04) != 0 {
        if pos + 2 > data.len() {
            return Err("GZIP FEXTRA 头部截断".to_string());
        }
        let xlen = u16::from_le_bytes([data[pos], data[pos + 1]]) as usize;
        pos += 2 + xlen;
    }
    if (flg & 0x08) != 0 {
        while pos < data.len() && data[pos] != 0 {
            pos += 1;
        }
        pos += 1;
    }
    if (flg & 0x10) != 0 {
        while pos < data.len() && data[pos] != 0 {
            pos += 1;
        }
        pos += 1;
    }
    if (flg & 0x02) != 0 {
        pos += 2;
    }
    if pos + 8 > data.len() {
        return Err("GZIP 数据体长度不足".to_string());
    }

    let deflate_slice = &data[pos..data.len() - 8];
    const MAX_DECOMPRESS_BYTES: usize = 256 * 1024 * 1024;
    let out = inflate_raw_deflate(deflate_slice, MAX_DECOMPRESS_BYTES)?;

    let trailer = &data[data.len() - 8..];
    let expected_crc = u32::from_le_bytes([trailer[0], trailer[1], trailer[2], trailer[3]]);
    let expected_size = u32::from_le_bytes([trailer[4], trailer[5], trailer[6], trailer[7]]);
    if crc32_ieee(&out) != expected_crc {
        return Err("GZIP CRC-32 完整性校验失败".to_string());
    }
    if (out.len() as u32) != expected_size {
        return Err("GZIP 解压长度校验失败".to_string());
    }
    Ok(out)
}

// ============================================================================
// 4. Cloud IAM SigV4 & Encoding Pure Helpers
// ============================================================================

pub(crate) fn sha256_hex_lower(data: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(data);
    bytes_to_hex_lower(&hasher.finalize())
}

pub(crate) fn bytes_to_hex_lower(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        let _ = write!(out, "{b:02x}");
    }
    out
}

pub(crate) fn aws_sigv4_percent_encode(input: &str) -> String {
    let mut out = String::with_capacity(input.len() + 16);
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            use std::fmt::Write as _;
            let _ = write!(out, "%{b:02X}");
        }
    }
    out
}

pub(crate) fn base64url_encode_nopad(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    let mut i = 0usize;
    while i < input.len() {
        let b0 = input[i];
        let b1 = if i + 1 < input.len() { input[i + 1] } else { 0 };
        let b2 = if i + 2 < input.len() { input[i + 2] } else { 0 };
        out.push(TABLE[(b0 >> 2) as usize] as char);
        out.push(TABLE[(((b0 & 0x03) << 4) | (b1 >> 4)) as usize] as char);
        if i + 1 < input.len() {
            out.push(TABLE[(((b1 & 0x0F) << 2) | (b2 >> 6)) as usize] as char);
        }
        if i + 2 < input.len() {
            out.push(TABLE[(b2 & 0x3F) as usize] as char);
        }
        i += 3;
    }
    out
}

/// Generates a deterministic AWS RDS IAM SigV4 presigned authentication token (`rds-db:connect`)
/// at the given UTC timestamp (valid for 900 seconds).
#[allow(clippy::too_many_arguments)]
pub fn build_aws_rds_iam_token_at(
    host: &str,
    port: u16,
    username: &str,
    region: &str,
    access_key_id: &str,
    secret_access_key: &str,
    session_token: Option<&str>,
    now_utc: DateTime<Utc>,
) -> Result<String, String> {
    let clean_host = host.trim();
    let clean_user = username.trim();
    let clean_region = region.trim();
    let clean_ak = access_key_id.trim();
    if clean_host.is_empty() || port == 0 {
        return Err("数据库主机名和端口不能为空".to_string());
    }
    if clean_user.is_empty() {
        return Err("数据库用户名不能为空".to_string());
    }
    if clean_region.is_empty() {
        return Err("AWS Region 不能为空".to_string());
    }
    if clean_ak.is_empty() || secret_access_key.is_empty() {
        return Err("缺少 AWS AccessKeyId 或 SecretAccessKey".to_string());
    }

    let amz_date = now_utc.format("%Y%m%dT%H%M%SZ").to_string();
    let date_stamp = now_utc.format("%Y%m%d").to_string();
    let credential_scope = format!("{date_stamp}/{clean_region}/rds-db/aws4_request");
    let credential = format!("{clean_ak}/{credential_scope}");

    let mut params: Vec<(&str, String)> = vec![
        ("Action", "connect".to_string()),
        ("DBUser", aws_sigv4_percent_encode(clean_user)),
        ("X-Amz-Algorithm", "AWS4-HMAC-SHA256".to_string()),
        ("X-Amz-Credential", aws_sigv4_percent_encode(&credential)),
        ("X-Amz-Date", amz_date.clone()),
        ("X-Amz-Expires", "900".to_string()),
        ("X-Amz-SignedHeaders", "host".to_string()),
    ];
    if let Some(st) = session_token.map(str::trim).filter(|s| !s.is_empty()) {
        params.push(("X-Amz-Security-Token", aws_sigv4_percent_encode(st)));
    }
    params.sort_by(|a, b| a.0.cmp(b.0));

    let canonical_query = params
        .iter()
        .map(|(k, v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join("&");

    let host_header = format!("{clean_host}:{port}");
    let empty_payload_hash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    let canonical_request = format!(
        "GET\n/\n{canonical_query}\nhost:{host_header}\n\nhost\n{empty_payload_hash}"
    );
    let hashed_canonical = sha256_hex_lower(canonical_request.as_bytes());
    let string_to_sign =
        format!("AWS4-HMAC-SHA256\n{amz_date}\n{credential_scope}\n{hashed_canonical}");

    let k_secret = format!("AWS4{secret_access_key}");
    let k_date = hmac_sha256(k_secret.as_bytes(), date_stamp.as_bytes());
    let k_region = hmac_sha256(&k_date, clean_region.as_bytes());
    let k_service = hmac_sha256(&k_region, b"rds-db");
    let k_signing = hmac_sha256(&k_service, b"aws4_request");
    let signature = bytes_to_hex_lower(&hmac_sha256(&k_signing, string_to_sign.as_bytes()));

    Ok(format!(
        "{host_header}/?{canonical_query}&X-Amz-Signature={signature}"
    ))
}
