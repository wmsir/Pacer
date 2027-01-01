use sqlparser::ast::{BinaryOperator, Expr, SetExpr, Statement, UnaryOperator, Value};
use sqlparser::parser::Parser;

use pacer_core::DbEngineType;

use crate::{dialect_for_engine, split_sql_statements_for_dialect, strip_sql_comments_for_dialect};

/// Errors produced by single-statement or identifier safety guards.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum GuardError {
    EmptySql,
    UnclosedToken,
    MultiStatement(usize),
    ParseFailed(String),
    InvalidIdentifier(String),
}

impl std::fmt::Display for GuardError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::EmptySql => write!(f, "SQL 语句为空"),
            Self::UnclosedToken => write!(f, "SQL 包含未闭合的字符串、标识符引号或块注释"),
            Self::MultiStatement(n) => {
                write!(f, "检测到多语句堆叠（共 {n} 条语句），安全策略仅允许单条 SQL 执行")
            }
            Self::ParseFailed(msg) => write!(f, "SQL AST 解析失败（Fail-Closed）: {msg}"),
            Self::InvalidIdentifier(msg) => write!(f, "非法 SQL 标识符: {msg}"),
        }
    }
}

impl std::error::Error for GuardError {}

/// Parses SQL under the target dialect and strictly guarantees `stmts.len() == 1`.
/// Rejects empty scripts, unclosed quotes/comments, and comment-obfuscated stacked queries.
pub fn parse_single_statement(
    dialect_name: &str,
    sql: &str,
) -> Result<(Statement, String), GuardError> {
    let engine = DbEngineType::from_str_loose(dialect_name);
    let trimmed = sql.trim();
    if trimmed.is_empty() {
        return Err(GuardError::EmptySql);
    }

    let (whole_clean, whole_unclosed) = strip_sql_comments_for_dialect(trimmed, &engine);
    if whole_unclosed {
        return Err(GuardError::UnclosedToken);
    }

    let raw_chunks = split_sql_statements_for_dialect(trimmed, &engine);
    let mut executable_chunks = Vec::new();
    for chunk in raw_chunks {
        let c = chunk.trim();
        if c.is_empty() {
            continue;
        }
        let (clean, has_unclosed) = strip_sql_comments_for_dialect(c, &engine);
        if has_unclosed {
            return Err(GuardError::UnclosedToken);
        }
        if !clean.trim().is_empty() {
            executable_chunks.push(clean);
        }
    }

    if executable_chunks.is_empty() {
        if !whole_clean.trim().is_empty() {
            executable_chunks.push(whole_clean);
        } else {
            return Err(GuardError::EmptySql);
        }
    }

    if executable_chunks.len() > 1 {
        return Err(GuardError::MultiStatement(executable_chunks.len()));
    }

    // Re-split the unwrapped clean body to catch semicolons smuggled inside MySQL executable comments `/*!50000 ; ... */`.
    let clean_body = executable_chunks.remove(0);
    let sub_chunks: Vec<String> = split_sql_statements_for_dialect(&clean_body, &engine)
        .into_iter()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    if sub_chunks.len() > 1 {
        return Err(GuardError::MultiStatement(sub_chunks.len()));
    }

    let dialect = dialect_for_engine(&engine);
    let mut stmts = Parser::parse_sql(dialect.as_ref(), &clean_body)
        .map_err(|e| GuardError::ParseFailed(e.to_string()))?;

    if stmts.is_empty() {
        return Err(GuardError::EmptySql);
    }
    if stmts.len() > 1 {
        return Err(GuardError::MultiStatement(stmts.len()));
    }

    let stmt = stmts.remove(0);
    Ok((stmt, clean_body))
}

/// Evaluates whether a `WHERE` expression is statically tautological (always true),
/// such as `1 = 1`, `TRUE`, `'a' = 'a'`, `col = col`, `NOT FALSE`, `cond OR 1 = 1`, `2 > 1`.
pub fn is_tautology_expr(expr: &Expr) -> bool {
    match expr {
        Expr::Nested(inner) => is_tautology_expr(inner),
        Expr::Value(val) => is_truthy_value(val),
        Expr::UnaryOp {
            op: UnaryOperator::Not,
            expr: inner,
        } => is_contradiction_expr(inner),
        Expr::BinaryOp { left, op, right } => match op {
            BinaryOperator::Or => is_tautology_expr(left) || is_tautology_expr(right),
            BinaryOperator::And => is_tautology_expr(left) && is_tautology_expr(right),
            BinaryOperator::Eq => {
                expr_syntactically_equal(left, right)
                    || compare_numeric_literals(left, right).is_some_and(|ord| ord.is_eq())
                    || compare_string_literals(left, right).is_some_and(|ord| ord.is_eq())
            }
            BinaryOperator::NotEq => {
                compare_numeric_literals(left, right).is_some_and(|ord| ord.is_ne())
                    || compare_string_literals(left, right).is_some_and(|ord| ord.is_ne())
            }
            BinaryOperator::Gt => {
                compare_numeric_literals(left, right).is_some_and(|ord| ord.is_gt())
            }
            BinaryOperator::GtEq => {
                expr_syntactically_equal(left, right)
                    || compare_numeric_literals(left, right)
                        .is_some_and(|ord| ord.is_gt() || ord.is_eq())
            }
            BinaryOperator::Lt => {
                compare_numeric_literals(left, right).is_some_and(|ord| ord.is_lt())
            }
            BinaryOperator::LtEq => {
                expr_syntactically_equal(left, right)
                    || compare_numeric_literals(left, right)
                        .is_some_and(|ord| ord.is_lt() || ord.is_eq())
            }
            _ => false,
        },
        Expr::IsTrue(inner) | Expr::IsNotFalse(inner) => is_tautology_expr(inner),
        Expr::IsFalse(inner) | Expr::IsNotTrue(inner) => is_contradiction_expr(inner),
        Expr::IsNotNull(inner) => is_non_null_literal(inner),
        Expr::Between {
            expr: target,
            negated,
            low,
            high,
        } => {
            if !*negated {
                if let (Some(t), Some(lo), Some(hi)) = (
                    extract_numeric_literal(target),
                    extract_numeric_literal(low),
                    extract_numeric_literal(high),
                ) {
                    return t >= lo && t <= hi;
                }
            }
            false
        }
        Expr::Like {
            negated: false,
            expr: target,
            pattern,
            ..
        }
        | Expr::ILike {
            negated: false,
            expr: target,
            pattern,
            ..
        } => {
            if let Some(pat) = extract_string_literal(pattern) {
                if pat == "%" || pat == "%%" {
                    return is_non_null_literal(target) || matches!(target.as_ref(), Expr::Identifier(_) | Expr::CompoundIdentifier(_));
                }
            }
            false
        }
        _ => false,
    }
}

fn is_contradiction_expr(expr: &Expr) -> bool {
    match expr {
        Expr::Nested(inner) => is_contradiction_expr(inner),
        Expr::Value(val) => is_falsy_value(val),
        Expr::UnaryOp {
            op: UnaryOperator::Not,
            expr: inner,
        } => is_tautology_expr(inner),
        Expr::BinaryOp { left, op, right } => match op {
            BinaryOperator::Eq => {
                compare_numeric_literals(left, right).is_some_and(|ord| ord.is_ne())
                    || compare_string_literals(left, right).is_some_and(|ord| ord.is_ne())
            }
            BinaryOperator::NotEq => {
                expr_syntactically_equal(left, right)
                    || compare_numeric_literals(left, right).is_some_and(|ord| ord.is_eq())
            }
            BinaryOperator::And => is_contradiction_expr(left) || is_contradiction_expr(right),
            BinaryOperator::Or => is_contradiction_expr(left) && is_contradiction_expr(right),
            _ => false,
        },
        _ => false,
    }
}

fn is_truthy_value(v: &Value) -> bool {
    match v {
        Value::Boolean(true) => true,
        Value::Number(n, _) => n.parse::<f64>().is_ok_and(|x| x != 0.0),
        _ => false,
    }
}

fn is_falsy_value(v: &Value) -> bool {
    match v {
        Value::Boolean(false) => true,
        Value::Number(n, _) => n.parse::<f64>().is_ok_and(|x| x == 0.0),
        _ => false,
    }
}

fn is_non_null_literal(expr: &Expr) -> bool {
    match expr {
        Expr::Nested(inner) => is_non_null_literal(inner),
        Expr::Value(v) => !matches!(v, Value::Null),
        _ => false,
    }
}

fn extract_numeric_literal(expr: &Expr) -> Option<f64> {
    match expr {
        Expr::Nested(inner) => extract_numeric_literal(inner),
        Expr::Value(Value::Number(s, _)) => s.parse::<f64>().ok(),
        Expr::UnaryOp {
            op: UnaryOperator::Minus,
            expr: inner,
        } => extract_numeric_literal(inner).map(|v| -v),
        Expr::UnaryOp {
            op: UnaryOperator::Plus,
            expr: inner,
        } => extract_numeric_literal(inner),
        _ => None,
    }
}

fn extract_string_literal(expr: &Expr) -> Option<String> {
    match expr {
        Expr::Nested(inner) => extract_string_literal(inner),
        Expr::Value(Value::SingleQuotedString(s) | Value::DoubleQuotedString(s)) => Some(s.clone()),
        _ => None,
    }
}

fn compare_numeric_literals(left: &Expr, right: &Expr) -> Option<std::cmp::Ordering> {
    let a = extract_numeric_literal(left)?;
    let b = extract_numeric_literal(right)?;
    a.partial_cmp(&b)
}

fn compare_string_literals(left: &Expr, right: &Expr) -> Option<std::cmp::Ordering> {
    let a = extract_string_literal(left)?;
    let b = extract_string_literal(right)?;
    Some(a.cmp(&b))
}

fn strip_nested(expr: &Expr) -> &Expr {
    let mut cur = expr;
    while let Expr::Nested(inner) = cur {
        cur = inner;
    }
    cur
}

fn expr_syntactically_equal(left: &Expr, right: &Expr) -> bool {
    let l = strip_nested(left);
    let r = strip_nested(right);
    match (l, r) {
        (Expr::Identifier(a), Expr::Identifier(b)) => a.value.eq_ignore_ascii_case(&b.value),
        (Expr::CompoundIdentifier(a), Expr::CompoundIdentifier(b)) => {
            a.len() == b.len()
                && a.iter()
                    .zip(b.iter())
                    .all(|(x, y)| x.value.eq_ignore_ascii_case(&y.value))
        }
        (Expr::Value(a), Expr::Value(b)) => !matches!(a, Value::Null) && a == b,
        _ => false,
    }
}

/// Injects or clamps a row limit on a parsed read-only `SELECT` / `WITH ... SELECT` statement.
/// Returns `Some((rewritten_sql, applied_limit))` if a limit was injected or clamped.
pub fn enforce_select_limit(
    stmt: &Statement,
    dialect_name: &str,
    max_rows: usize,
) -> Option<(String, usize)> {
    if max_rows == 0 {
        return None;
    }
    let Statement::Query(query) = stmt else {
        return None;
    };
    let engine = DbEngineType::from_str_loose(dialect_name);
    let mut cloned = query.clone();

    let existing_limit: Option<usize> = cloned
        .limit
        .as_ref()
        .and_then(extract_numeric_literal)
        .and_then(|v| if v >= 0.0 { Some(v as usize) } else { None })
        .or_else(|| {
            cloned
                .fetch
                .as_ref()
                .and_then(|f| f.quantity.as_ref())
                .and_then(extract_numeric_literal)
                .and_then(|v| if v >= 0.0 { Some(v as usize) } else { None })
        });

    if let Some(cur) = existing_limit {
        if cur <= max_rows {
            return None;
        }
    }

    // For SQL Server without ORDER BY, wrap in `SELECT TOP (N) * FROM (...) AS _pacer_sub` or mutate TOP.
    if matches!(engine, DbEngineType::SqlServer) {
        if let SetExpr::Select(ref mut sel) = *cloned.body {
            if sel.top.is_none() && cloned.order_by.is_none() {
                let raw_sql = format!("{stmt}");
                let trimmed = raw_sql.trim().trim_end_matches(';');
                if trimmed.len() >= 6 && trimmed[..6].eq_ignore_ascii_case("SELECT") {
                    let rest = &trimmed[6..];
                    return Some((format!("SELECT TOP ({max_rows}){rest}"), max_rows));
                }
            }
        }
        let raw_sql = format!("{stmt}");
        let trimmed = raw_sql.trim().trim_end_matches(';');
        return Some((
            format!("SELECT TOP ({max_rows}) * FROM ({trimmed}) AS _pacer_sub"),
            max_rows,
        ));
    }

    // For Oracle (works across Oracle 10g/11g/12c/19c/23ai) wrap with ROWNUM predicate.
    if matches!(engine, DbEngineType::Oracle) {
        let raw_sql = format!("{stmt}");
        let trimmed = raw_sql.trim().trim_end_matches(';');
        return Some((
            format!("SELECT * FROM ({trimmed}) _pacer_sub WHERE ROWNUM <= {max_rows}"),
            max_rows,
        ));
    }

    // For DB2 use ANSI `FETCH FIRST N ROWS ONLY`.
    if matches!(&engine, DbEngineType::Unknown(s) if s.to_ascii_lowercase().contains("db2")) {
        let raw_sql = format!("{stmt}");
        let trimmed = raw_sql.trim().trim_end_matches(';');
        return Some((
            format!("{trimmed} FETCH FIRST {max_rows} ROWS ONLY"),
            max_rows,
        ));
    }

    let limit_expr = Expr::Value(Value::Number(max_rows.to_string(), false));
    cloned.limit = Some(limit_expr);
    cloned.fetch = None;

    Some((format!("{cloned}"), max_rows))
}

/// Validates an identifier against a strict safety rule and optional whitelist, then quotes it
/// using the proper quote style for the target SQL dialect.
pub fn quote_safe_identifier(
    dialect_name: &str,
    ident: &str,
    whitelist: Option<&[String]>,
) -> Result<String, GuardError> {
    let trimmed = ident.trim();
    if trimmed.is_empty() || trimmed.len() > 128 {
        return Err(GuardError::InvalidIdentifier(
            "标识符长度必须在 1~128 字符之间".to_string(),
        ));
    }
    if trimmed.chars().any(|c| {
        c.is_control()
            || matches!(
                c,
                ';' | '\'' | '"' | '`' | '\\' | '(' | ')' | '[' | ']' | '-' | '/' | '*'
            )
    }) {
        return Err(GuardError::InvalidIdentifier(format!(
            "标识符包含高危控制或注入字符: {trimmed}"
        )));
    }
    if let Some(allowed) = whitelist {
        let matched = allowed
            .iter()
            .find(|cand| cand.eq_ignore_ascii_case(trimmed));
        if matched.is_none() {
            return Err(GuardError::InvalidIdentifier(format!(
                "表或列 '{trimmed}' 不在当前库元数据白名单中"
            )));
        }
    }

    let engine = DbEngineType::from_str_loose(dialect_name);
    let quoted = match &engine {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase
        | DbEngineType::ClickHouse => format!("`{}`", trimmed.replace('`', "``")),
        other if other.is_mpp_olap_engine() => format!("`{}`", trimmed.replace('`', "``")),
        DbEngineType::SqlServer => format!("[{}]", trimmed.replace(']', "]]")),
        _ => format!("\"{}\"", trimmed.replace('"', "\"\"")),
    };
    Ok(quoted)
}

/// Quotes a possibly schema-qualified table reference (`schema.table` or `table`), validating
/// the table part against `whitelist` when supplied.
pub fn quote_safe_table_ref(
    dialect_name: &str,
    database: Option<&str>,
    table: &str,
    whitelist: Option<&[String]>,
) -> Result<String, GuardError> {
    let quoted_table = quote_safe_identifier(dialect_name, table, whitelist)?;
    if let Some(db) = database.map(str::trim).filter(|s| !s.is_empty()) {
        let engine = DbEngineType::from_str_loose(dialect_name);
        if matches!(engine, DbEngineType::Sqlite) && db.eq_ignore_ascii_case("main") {
            return Ok(quoted_table);
        }
        let quoted_db = quote_safe_identifier(dialect_name, db, None)?;
        Ok(format!("{quoted_db}.{quoted_table}"))
    } else {
        Ok(quoted_table)
    }
}
