pub mod classifier;
pub mod guard;
pub mod policy;

pub use classifier::{classify_sql, ClassificationResult};
pub use guard::{
    enforce_select_limit, is_tautology_expr, parse_single_statement, quote_safe_identifier,
    quote_safe_table_ref, GuardError,
};
pub use policy::{
    mask_sensitive_column_value, readonly_session_init_sql, session_timeout_sql, ActionCategory,
    CallerType, ConnectionPolicy, Decision, DefaultSqlPolicyEngine, PolicyEvaluation,
    SqlPolicyEngine,
};

use serde::{Deserialize, Serialize};
use sqlparser::ast::{SelectItem, SetExpr, Statement};
use sqlparser::dialect::{
    Dialect, GenericDialect, MsSqlDialect, MySqlDialect, PostgreSqlDialect, SQLiteDialect,
};
use sqlparser::parser::Parser;

use pacer_core::{DbEngineType, MarkdownSqlBlock};

/// High-level access category for routing between direct/read-only query and Pacer ticket flow.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum SqlAccessKind {
    ReadOnly,
    WriteDml,
    WriteDdl,
    AdminOrDcl,
    Unknown,
}

/// Risk severity attached to static AST/lexical inspections.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum RiskLevel {
    Info,
    Medium,
    High,
    Critical,
}

/// Static risk warning emitted for a SQL statement.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SqlRiskWarning {
    pub code: String,
    pub level: RiskLevel,
    pub message: String,
    pub statement_index: usize,
}

/// Per-statement analysis summary.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StatementAnalysis {
    pub index: usize,
    pub sql: String,
    pub access_kind: SqlAccessKind,
    pub statement_type: String,
    pub expected_rows_hint: Option<i64>,
    pub warnings: Vec<SqlRiskWarning>,
}

/// Whole-script analysis returned to the editor ribbon and execution router.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScriptAnalysis {
    pub overall_kind: SqlAccessKind,
    pub requires_ticket: bool,
    pub statements: Vec<StatementAnalysis>,
    pub total_expected_rows_hint: Option<i64>,
}

/// Splits and analyzes a SQL script using `sqlparser` (with fail-closed lexical inspection).
pub fn analyze_sql(sql: &str, db_type: &DbEngineType) -> ScriptAnalysis {
    if matches!(db_type, DbEngineType::Redis) {
        return analyze_redis_script(sql);
    }

    let rules = DialectLexRules::for_engine(db_type);
    let raw_chunks = split_sql_statements_with_rules(sql, rules);
    let dialect = dialect_for_engine(db_type);

    let mut statements = Vec::new();
    for raw_chunk in raw_chunks {
        let trimmed = raw_chunk.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (body, has_unclosed) = strip_sql_comments_with_rules(trimmed, rules);
        if body.trim().is_empty() && !has_unclosed {
            continue;
        }

        let stmt_index = statements.len();
        let expected_rows_hint = extract_expected_rows_hint(trimmed);
        let analysis = analyze_single_statement(
            stmt_index,
            trimmed.to_string(),
            &body,
            has_unclosed,
            expected_rows_hint,
            dialect.as_ref(),
            db_type,
        );
        statements.push(analysis);
    }

    // Fail-closed: if the whole input still has non-empty executable tokens after stripping real
    // comments/whitespace (or an unclosed comment/quote) yet produced zero statements, emit an
    // explicit `Unknown` entry so read-only / governance guards never treat it as `ReadOnly`.
    if statements.is_empty() {
        let (whole_clean, whole_unclosed) = strip_sql_comments_with_rules(sql, rules);
        if !whole_clean.trim().is_empty() || whole_unclosed {
            statements.push(StatementAnalysis {
                index: 0,
                sql: sql.trim().to_string(),
                access_kind: SqlAccessKind::Unknown,
                statement_type: "UNPARSED".to_string(),
                expected_rows_hint: extract_expected_rows_hint(sql),
                warnings: vec![SqlRiskWarning {
                    code: "UNPARSED_SQL".to_string(),
                    level: RiskLevel::High,
                    message: "SQL 包含未闭合注释/引号或无法切分的非空内容，按安全优先策略归类为 UNKNOWN"
                        .to_string(),
                    statement_index: 0,
                }],
            });
        }
    }

    let overall_kind = aggregate_access_kind(&statements);
    let requires_ticket = !statements.is_empty() && !matches!(overall_kind, SqlAccessKind::ReadOnly);

    let sum_hints: Vec<i64> = statements
        .iter()
        .filter_map(|s| s.expected_rows_hint)
        .collect();
    let total_expected_rows_hint = if sum_hints.is_empty() {
        None
    } else {
        Some(sum_hints.into_iter().sum())
    };

    ScriptAnalysis {
        overall_kind,
        requires_ticket,
        statements,
        total_expected_rows_hint,
    }
}

pub fn dialect_for_engine(db_type: &DbEngineType) -> Box<dyn Dialect> {
    match db_type {
        DbEngineType::MySql
        | DbEngineType::MariaDb
        | DbEngineType::TiDb
        | DbEngineType::OceanBase => Box::new(MySqlDialect {}),
        other if other.is_mpp_olap_engine() => Box::new(MySqlDialect {}),
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => {
            Box::new(PostgreSqlDialect {})
        }
        DbEngineType::SqlServer => Box::new(MsSqlDialect {}),
        DbEngineType::Sqlite | DbEngineType::DuckDb => Box::new(SQLiteDialect {}),
        DbEngineType::Oracle
        | DbEngineType::Dameng
        | DbEngineType::ClickHouse
        | DbEngineType::MongoDb
        | DbEngineType::Redis
        | DbEngineType::Elasticsearch
        | DbEngineType::Unknown(_) => Box::new(GenericDialect {}),
    }
}

#[derive(Debug, Clone, Copy)]
struct DialectLexRules {
    backslash_escapes_in_single_quote: bool,
    allow_e_string: bool,
    dollar_quoting: bool,
    mysql_hash_comment: bool,
    mysql_executable_comment: bool,
    nested_block_comments: bool,
    bracket_identifiers: bool,
}

impl DialectLexRules {
    fn for_engine(db_type: &DbEngineType) -> Self {
        match db_type {
            DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase => Self {
                backslash_escapes_in_single_quote: true,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: true,
                mysql_executable_comment: true,
                nested_block_comments: false,
                bracket_identifiers: false,
            },
            other if other.is_mpp_olap_engine() => Self {
                backslash_escapes_in_single_quote: true,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: true,
                mysql_executable_comment: true,
                nested_block_comments: false,
                bracket_identifiers: false,
            },
            DbEngineType::ClickHouse => Self {
                backslash_escapes_in_single_quote: true,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: false,
                mysql_executable_comment: false,
                nested_block_comments: false,
                bracket_identifiers: false,
            },
            DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase => Self {
                backslash_escapes_in_single_quote: false,
                allow_e_string: true,
                dollar_quoting: true,
                mysql_hash_comment: false,
                mysql_executable_comment: false,
                nested_block_comments: true,
                bracket_identifiers: false,
            },
            DbEngineType::SqlServer => Self {
                backslash_escapes_in_single_quote: false,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: false,
                mysql_executable_comment: false,
                nested_block_comments: true,
                bracket_identifiers: true,
            },
            DbEngineType::Sqlite | DbEngineType::DuckDb => Self {
                backslash_escapes_in_single_quote: false,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: false,
                mysql_executable_comment: false,
                nested_block_comments: false,
                bracket_identifiers: true,
            },
            DbEngineType::Oracle
            | DbEngineType::Dameng
            | DbEngineType::MongoDb
            | DbEngineType::Redis
            | DbEngineType::Elasticsearch
            | DbEngineType::Unknown(_) => Self {
                backslash_escapes_in_single_quote: false,
                allow_e_string: false,
                dollar_quoting: false,
                mysql_hash_comment: false,
                mysql_executable_comment: false,
                nested_block_comments: false,
                bracket_identifiers: false,
            },
        }
    }
}

/// Detects MySQL (`/*!...*/`, `/*!50000 ...*/`) and MariaDB (`/*M!...*/`, `/*M!100300 ...*/`)
/// executable comment opening prefixes and returns the prefix length to skip so inner SQL is analyzed.
fn mysql_exec_comment_prefix_len(bytes: &[u8], pos: usize) -> Option<usize> {
    if bytes.get(pos) != Some(&b'/') || bytes.get(pos + 1) != Some(&b'*') {
        return None;
    }
    let mut j = if bytes.get(pos + 2) == Some(&b'!') {
        pos + 3
    } else if bytes.get(pos + 2) == Some(&b'M') && bytes.get(pos + 3) == Some(&b'!') {
        pos + 4
    } else {
        return None;
    };
    while j < bytes.len() && bytes[j].is_ascii_digit() {
        j += 1;
    }
    Some(j - pos)
}

/// Checks whether `--` at `pos` begins a line comment in the active dialect.
/// MySQL requires whitespace, a control character, or EOF immediately after `--`.
fn is_dash_line_comment(bytes: &[u8], pos: usize, rules: DialectLexRules) -> bool {
    if bytes.get(pos) != Some(&b'-') || bytes.get(pos + 1) != Some(&b'-') {
        return false;
    }
    if !rules.mysql_hash_comment {
        return true;
    }
    match bytes.get(pos + 2) {
        None => true,
        Some(&b) => b.is_ascii_whitespace() || b.is_ascii_control(),
    }
}

fn parse_dollar_tag(bytes: &[u8], pos: usize) -> Option<&[u8]> {
    if bytes.get(pos) != Some(&b'$') {
        return None;
    }
    if pos > 0 {
        let prev = bytes[pos - 1];
        if prev.is_ascii_alphanumeric() || prev == b'_' || prev == b'$' {
            return None;
        }
    }
    let mut j = pos + 1;
    if bytes.get(j) == Some(&b'$') {
        return Some(&bytes[pos..=j]);
    }
    let first = *bytes.get(j)?;
    if !(first.is_ascii_alphabetic() || first == b'_') {
        return None;
    }
    j += 1;
    while j < bytes.len() {
        let b = bytes[j];
        if b == b'$' {
            return Some(&bytes[pos..=j]);
        }
        if !(b.is_ascii_alphanumeric() || b == b'_') {
            return None;
        }
        j += 1;
    }
    None
}

fn is_e_string_start(bytes: &[u8], pos: usize, rules: DialectLexRules) -> bool {
    if !rules.allow_e_string {
        return false;
    }
    if !matches!(bytes.get(pos), Some(b'E' | b'e')) || bytes.get(pos + 1) != Some(&b'\'') {
        return false;
    }
    if pos == 0 {
        return true;
    }
    let prev = bytes[pos - 1];
    !(prev.is_ascii_alphanumeric() || prev == b'_' || prev == b'$')
}

fn analyze_single_statement(
    index: usize,
    raw_sql: String,
    clean_body: &str,
    has_unclosed: bool,
    expected_rows_hint: Option<i64>,
    dialect: &dyn Dialect,
    db_type: &DbEngineType,
) -> StatementAnalysis {
    let mut warnings = Vec::new();
    let rules = DialectLexRules::for_engine(db_type);

    if has_unclosed {
        warnings.push(SqlRiskWarning {
            code: "UNCLOSED_SQL_TOKEN".to_string(),
            level: RiskLevel::High,
            message: "SQL 包含未闭合的字符串、引号标识符或块注释，按安全优先策略拦截只读放行"
                .to_string(),
            statement_index: index,
        });
    }

    match Parser::parse_sql(dialect, clean_body) {
        Ok(parsed) if !parsed.is_empty() => {
            let mut overall_kind = SqlAccessKind::ReadOnly;
            let mut overall_type = String::new();
            for (stmt_pos, stmt) in parsed.iter().enumerate() {
                let (k, st_type) = classify_ast_statement(index, stmt, &mut warnings);
                if stmt_pos == 0 || kind_rank(k) > kind_rank(overall_kind) {
                    overall_kind = k;
                    overall_type = st_type;
                }
            }
            if parsed.len() > 1 && !matches!(overall_kind, SqlAccessKind::ReadOnly) {
                warnings.push(SqlRiskWarning {
                    code: "MULTI_STATEMENT_CHUNK".to_string(),
                    level: RiskLevel::Critical,
                    message: format!(
                        "单条语句块中解析出 {} 条 SQL 语句且包含写操作/管理指令 ({overall_type})",
                        parsed.len()
                    ),
                    statement_index: index,
                });
            }
            if has_unclosed && matches!(overall_kind, SqlAccessKind::ReadOnly) {
                overall_kind = SqlAccessKind::Unknown;
                overall_type = "UNPARSED".to_string();
            }
            StatementAnalysis {
                index,
                sql: raw_sql,
                access_kind: overall_kind,
                statement_type: overall_type,
                expected_rows_hint,
                warnings,
            }
        }
        _ => {
            // Re-split `clean_body` (which may have unwrapped MySQL `/*!...*/` containing `;`)
            // so any embedded write/DDL/admin statement is caught with accurate severity, while
            // strictly fail-closing unparsed SQL to `Unknown` (NEVER `ReadOnly`).
            let sub_chunks = split_sql_statements_with_rules(clean_body, rules);
            let mut best_kind = SqlAccessKind::Unknown;
            let mut best_type = "UNPARSED".to_string();
            let mut saw_any = false;

            let candidates: Vec<&str> = if sub_chunks.len() > 1 {
                sub_chunks.iter().map(String::as_str).collect()
            } else {
                vec![clean_body]
            };

            for sub in candidates {
                let sub_trimmed = sub.trim();
                if sub_trimmed.is_empty() {
                    continue;
                }
                saw_any = true;
                let sub_analysis = classify_lexically_with_rules(
                    index,
                    raw_sql.clone(),
                    sub_trimmed,
                    expected_rows_hint,
                    dialect,
                    rules,
                );
                let safe_kind = if matches!(sub_analysis.access_kind, SqlAccessKind::ReadOnly) {
                    SqlAccessKind::Unknown
                } else {
                    sub_analysis.access_kind
                };
                if kind_rank(safe_kind) >= kind_rank(best_kind)
                    && (kind_rank(safe_kind) > kind_rank(best_kind) || best_type == "UNPARSED")
                {
                    best_kind = safe_kind;
                    best_type = sub_analysis.statement_type;
                }
                warnings.extend(sub_analysis.warnings);
            }

            if !saw_any {
                best_kind = SqlAccessKind::Unknown;
                best_type = "UNPARSED".to_string();
            }
            if matches!(best_kind, SqlAccessKind::Unknown)
                && !warnings.iter().any(|w| w.code == "UNPARSED_SQL")
            {
                warnings.push(SqlRiskWarning {
                    code: "UNPARSED_SQL".to_string(),
                    level: RiskLevel::Medium,
                    message: "SQL 未能通过完整 AST 解析，按安全优先策略归类为 UNKNOWN（只读模式禁止执行）"
                        .to_string(),
                    statement_index: index,
                });
            }

            StatementAnalysis {
                index,
                sql: raw_sql,
                access_kind: best_kind,
                statement_type: best_type,
                expected_rows_hint,
                warnings,
            }
        }
    }
}

fn check_query_write_kind(
    index: usize,
    query: &sqlparser::ast::Query,
    warnings: &mut Vec<SqlRiskWarning>,
) -> Option<(SqlAccessKind, String)> {
    if let Some(ref with_clause) = query.with {
        for cte in &with_clause.cte_tables {
            if let Some(found) = check_query_write_kind(index, &cte.query, warnings) {
                return Some(found);
            }
        }
    }
    check_set_expr_write_kind(index, query.body.as_ref(), warnings)
}

fn check_set_expr_write_kind(
    index: usize,
    body: &SetExpr,
    warnings: &mut Vec<SqlRiskWarning>,
) -> Option<(SqlAccessKind, String)> {
    match body {
        SetExpr::Insert(stmt) | SetExpr::Update(stmt) => {
            Some(classify_ast_statement(index, stmt, warnings))
        }
        SetExpr::Select(select) => {
            if select.into.is_some() {
                Some((SqlAccessKind::WriteDml, "SELECT_INTO".to_string()))
            } else {
                None
            }
        }
        SetExpr::Query(inner) => check_query_write_kind(index, inner, warnings),
        SetExpr::SetOperation { left, right, .. } => {
            check_set_expr_write_kind(index, left.as_ref(), warnings)
                .or_else(|| check_set_expr_write_kind(index, right.as_ref(), warnings))
        }
        _ => None,
    }
}

fn classify_ast_statement(
    index: usize,
    stmt: &Statement,
    warnings: &mut Vec<SqlRiskWarning>,
) -> (SqlAccessKind, String) {
    match stmt {
        Statement::Query(query) => {
            if let Some(found) = check_query_write_kind(index, query, warnings) {
                return found;
            }
            let has_limit = query.limit.is_some() || query.fetch.is_some();
            if !has_limit && query_has_wildcard(query.body.as_ref()) {
                warnings.push(SqlRiskWarning {
                    code: "SELECT_NO_LIMIT".to_string(),
                    level: RiskLevel::Info,
                    message: "SELECT * without LIMIT clause; Pacer proxy will cap rows by MaxRows".to_string(),
                    statement_index: index,
                });
            }
            (SqlAccessKind::ReadOnly, "SELECT".to_string())
        }
        Statement::Explain {
            analyze,
            statement,
            options,
            ..
        } => {
            let pg_analyze = options.as_deref().is_some_and(|opts| {
                opts.iter().any(|opt| {
                    opt.name.value.eq_ignore_ascii_case("ANALYZE")
                        && !matches!(
                            opt.arg,
                            Some(sqlparser::ast::Expr::Value(sqlparser::ast::Value::Boolean(false)))
                        )
                })
            });
            let is_analyze = *analyze || pg_analyze;
            let (inner_kind, inner_type) =
                classify_ast_statement(index, statement.as_ref(), warnings);
            if !matches!(inner_kind, SqlAccessKind::ReadOnly) {
                if is_analyze {
                    warnings.push(SqlRiskWarning {
                        code: "EXPLAIN_ANALYZE_MUTATION".to_string(),
                        level: RiskLevel::Critical,
                        message: format!(
                            "EXPLAIN ANALYZE 会实际执行内部的 {inner_type} 语句，禁止用于写操作或只读连接"
                        ),
                        statement_index: index,
                    });
                }
                let st_type = if is_analyze {
                    format!("EXPLAIN_ANALYZE_{inner_type}")
                } else {
                    format!("EXPLAIN_{inner_type}")
                };
                return (inner_kind, st_type);
            }
            (
                SqlAccessKind::ReadOnly,
                if is_analyze {
                    "EXPLAIN_ANALYZE".to_string()
                } else {
                    "EXPLAIN".to_string()
                },
            )
        }
        Statement::ExplainTable { .. } => (SqlAccessKind::ReadOnly, "EXPLAIN".to_string()),
        Statement::ShowTables { .. }
        | Statement::ShowColumns { .. }
        | Statement::ShowCreate { .. }
        | Statement::ShowVariable { .. }
        | Statement::ShowVariables { .. }
        | Statement::ShowStatus { .. }
        | Statement::ShowFunctions { .. } => (SqlAccessKind::ReadOnly, "SHOW".to_string()),
        Statement::Insert(_) => (SqlAccessKind::WriteDml, "INSERT".to_string()),
        Statement::Update { selection, .. } => {
            if selection.is_none() {
                warnings.push(SqlRiskWarning {
                    code: "DML_NO_WHERE".to_string(),
                    level: RiskLevel::High,
                    message: "UPDATE statement lacks a WHERE clause and may modify the entire table".to_string(),
                    statement_index: index,
                });
            }
            (SqlAccessKind::WriteDml, "UPDATE".to_string())
        }
        Statement::Delete(del) => {
            if del.selection.is_none() {
                warnings.push(SqlRiskWarning {
                    code: "DML_NO_WHERE".to_string(),
                    level: RiskLevel::High,
                    message: "DELETE statement lacks a WHERE clause and may wipe the entire table".to_string(),
                    statement_index: index,
                });
            }
            (SqlAccessKind::WriteDml, "DELETE".to_string())
        }
        Statement::Merge { .. } => (SqlAccessKind::WriteDml, "MERGE".to_string()),
        Statement::Drop { .. } => {
            warnings.push(SqlRiskWarning {
                code: "DESTRUCTIVE_DDL".to_string(),
                level: RiskLevel::Critical,
                message: "DROP is destructive and must go through dual-review Pacer approval".to_string(),
                statement_index: index,
            });
            (SqlAccessKind::WriteDdl, "DROP".to_string())
        }
        Statement::Truncate { .. } => {
            warnings.push(SqlRiskWarning {
                code: "DESTRUCTIVE_DDL".to_string(),
                level: RiskLevel::Critical,
                message: "TRUNCATE removes all table rows without transactional undo".to_string(),
                statement_index: index,
            });
            (SqlAccessKind::WriteDdl, "TRUNCATE".to_string())
        }
        Statement::AlterTable { .. } | Statement::AlterIndex { .. } | Statement::AlterView { .. } => {
            (SqlAccessKind::WriteDdl, "ALTER".to_string())
        }
        Statement::CreateTable(_)
        | Statement::CreateIndex(_)
        | Statement::CreateView { .. }
        | Statement::CreateDatabase { .. }
        | Statement::CreateSchema { .. } => (SqlAccessKind::WriteDdl, "CREATE".to_string()),
        Statement::Grant { .. } | Statement::Revoke { .. } | Statement::CreateRole { .. } => {
            (SqlAccessKind::AdminOrDcl, "DCL".to_string())
        }
        Statement::Pragma { name, value, is_eq } => {
            let pname = normalize_pragma_name(&name.to_string());
            let is_readonly_introspection_pragma = matches!(
                pname.as_str(),
                "table_info"
                    | "table_xinfo"
                    | "index_list"
                    | "index_info"
                    | "index_xinfo"
                    | "foreign_key_list"
                    | "database_list"
                    | "compile_options"
                    | "collation_list"
                    | "function_list"
                    | "module_list"
                    | "pragma_list"
                    | "table_list"
            );
            let is_readonly_zero_arg_pragma = matches!(
                pname.as_str(),
                "encoding"
                    | "journal_mode"
                    | "foreign_keys"
                    | "user_version"
                    | "schema_version"
                    | "application_id"
                    | "page_size"
                    | "page_count"
                    | "freelist_count"
                    | "cache_size"
                    | "synchronous"
                    | "busy_timeout"
                    | "query_only"
            );
            let is_readonly_query_pragma = !*is_eq
                && (is_readonly_introspection_pragma
                    || (value.is_none() && is_readonly_zero_arg_pragma));
            if is_readonly_query_pragma {
                (SqlAccessKind::ReadOnly, "PRAGMA".to_string())
            } else {
                (SqlAccessKind::AdminOrDcl, "PRAGMA_SET".to_string())
            }
        }
        Statement::Copy { .. }
        | Statement::AttachDatabase { .. }
        | Statement::AttachDuckDBDatabase { .. }
        | Statement::DetachDuckDBDatabase { .. }
        | Statement::Load { .. }
        | Statement::Unload { .. }
        | Statement::Call(_)
        | Statement::Execute { .. }
        | Statement::SetVariable { .. } => (SqlAccessKind::AdminOrDcl, "ADMIN_EXEC".to_string()),
        other => {
            let debug_head = format!("{other:?}");
            let upper = debug_head.to_ascii_uppercase();
            if upper.starts_with("SHOW") || upper.starts_with("USE") {
                (SqlAccessKind::ReadOnly, "SHOW".to_string())
            } else if upper.starts_with("CREATE") || upper.starts_with("ALTER") {
                (SqlAccessKind::WriteDdl, "DDL".to_string())
            } else {
                (SqlAccessKind::Unknown, "UNKNOWN".to_string())
            }
        }
    }
}

fn normalize_pragma_name(raw: &str) -> String {
    let last_part = raw.rsplit('.').next().unwrap_or(raw).trim();
    last_part
        .trim_matches(|c: char| matches!(c, '"' | '`' | '[' | ']' | '\''))
        .to_ascii_lowercase()
}

fn query_has_wildcard(body: &SetExpr) -> bool {
    match body {
        SetExpr::Select(select) => select.projection.iter().any(|item| {
            matches!(
                item,
                SelectItem::Wildcard(_) | SelectItem::QualifiedWildcard(_, _)
            )
        }),
        SetExpr::Query(inner) => query_has_wildcard(inner.body.as_ref()),
        _ => false,
    }
}

fn classify_lexically_with_rules(
    index: usize,
    raw_sql: String,
    clean_body: &str,
    expected_rows_hint: Option<i64>,
    dialect: &dyn Dialect,
    rules: DialectLexRules,
) -> StatementAnalysis {
    let tokens: Vec<String> = clean_body
        .split_whitespace()
        .take(4)
        .map(|t| t.trim_matches(|c: char| c == '(' || c == ';').to_ascii_uppercase())
        .collect();

    let first = tokens.first().map(String::as_str).unwrap_or("");
    let upper_body = clean_body.to_ascii_uppercase();
    let mut warnings = Vec::new();

    let (access_kind, statement_type) = match first {
        "WITH" => classify_cte_lexically(index, clean_body, &mut warnings, rules),
        "SELECT" => {
            if contains_word_ci(&upper_body, "INTO")
                && (contains_word_ci(&upper_body, "OUTFILE")
                    || contains_word_ci(&upper_body, "DUMPFILE"))
            {
                warnings.push(SqlRiskWarning {
                    code: "SELECT_INTO_FILE".to_string(),
                    level: RiskLevel::Critical,
                    message: "SELECT INTO OUTFILE/DUMPFILE may write server files and is blocked in read-only mode".to_string(),
                    statement_index: index,
                });
                (SqlAccessKind::AdminOrDcl, "SELECT_INTO_FILE".to_string())
            } else {
                // Fail-closed: `sqlparser` failed to parse this SELECT cleanly -> never classify as ReadOnly.
                (SqlAccessKind::Unknown, "SELECT_UNPARSED".to_string())
            }
        }
        "EXPLAIN" => {
            return classify_explain_lexically(
                index,
                raw_sql,
                clean_body,
                expected_rows_hint,
                dialect,
                rules,
            );
        }
        "ANALYZE" => {
            let (executes_query, inner) = strip_leading_analyze_prefix(clean_body);
            if executes_query && !inner.is_empty() {
                if let Ok(parsed) = Parser::parse_sql(dialect, inner) {
                    if !parsed.is_empty() {
                        let mut k_worst = SqlAccessKind::ReadOnly;
                        let mut t_worst = String::new();
                        for (pos, stmt) in parsed.iter().enumerate() {
                            let (k, st_type) = classify_ast_statement(index, stmt, &mut warnings);
                            if pos == 0 || kind_rank(k) > kind_rank(k_worst) {
                                k_worst = k;
                                t_worst = st_type;
                            }
                        }
                        let st_type = if matches!(k_worst, SqlAccessKind::ReadOnly) {
                            "ANALYZE_SELECT".to_string()
                        } else {
                            format!("EXPLAIN_ANALYZE_{t_worst}")
                        };
                        let safe_kind = if matches!(k_worst, SqlAccessKind::ReadOnly) {
                            SqlAccessKind::Unknown
                        } else {
                            k_worst
                        };
                        return StatementAnalysis {
                            index,
                            sql: raw_sql,
                            access_kind: safe_kind,
                            statement_type: st_type,
                            expected_rows_hint,
                            warnings,
                        };
                    }
                }
                let inner_res = classify_lexically_with_rules(
                    index,
                    raw_sql,
                    inner,
                    expected_rows_hint,
                    dialect,
                    rules,
                );
                let safe_kind = if matches!(inner_res.access_kind, SqlAccessKind::ReadOnly) {
                    SqlAccessKind::Unknown
                } else {
                    inner_res.access_kind
                };
                let st_type = if matches!(safe_kind, SqlAccessKind::Unknown) {
                    "ANALYZE_UNPARSED".to_string()
                } else {
                    format!("EXPLAIN_ANALYZE_{}", inner_res.statement_type)
                };
                return StatementAnalysis {
                    access_kind: safe_kind,
                    statement_type: st_type,
                    ..inner_res
                };
            }
            (SqlAccessKind::AdminOrDcl, "ANALYZE".to_string())
        }
        "SHOW" | "DESC" | "DESCRIBE" => (SqlAccessKind::Unknown, format!("{first}_UNPARSED")),
        "PRAGMA" => {
            if clean_body.contains('=') {
                (SqlAccessKind::AdminOrDcl, "PRAGMA_SET".to_string())
            } else {
                let raw_name = clean_body
                    .split_whitespace()
                    .nth(1)
                    .unwrap_or("")
                    .split('(')
                    .next()
                    .unwrap_or("")
                    .trim_end_matches(';');
                let pname = normalize_pragma_name(raw_name);
                if matches!(
                    pname.as_str(),
                    "table_info"
                        | "table_xinfo"
                        | "index_list"
                        | "index_info"
                        | "index_xinfo"
                        | "foreign_key_list"
                        | "database_list"
                        | "compile_options"
                        | "collation_list"
                        | "function_list"
                        | "module_list"
                        | "pragma_list"
                        | "table_list"
                        | "encoding"
                        | "journal_mode"
                        | "foreign_keys"
                        | "user_version"
                        | "schema_version"
                        | "application_id"
                        | "page_size"
                        | "page_count"
                        | "freelist_count"
                        | "cache_size"
                        | "synchronous"
                        | "busy_timeout"
                        | "query_only"
                ) {
                    (SqlAccessKind::Unknown, "PRAGMA_UNPARSED".to_string())
                } else {
                    (SqlAccessKind::AdminOrDcl, "PRAGMA_SET".to_string())
                }
            }
        }
        "INSERT" | "REPLACE" | "MERGE" => (SqlAccessKind::WriteDml, first.to_string()),
        "UPDATE" | "DELETE" => {
            if !contains_word_ci(&upper_body, "WHERE") {
                warnings.push(SqlRiskWarning {
                    code: "DML_NO_WHERE".to_string(),
                    level: RiskLevel::High,
                    message: format!("{first} statement lacks a WHERE clause"),
                    statement_index: index,
                });
            }
            (SqlAccessKind::WriteDml, first.to_string())
        }
        "DROP" | "TRUNCATE" => {
            warnings.push(SqlRiskWarning {
                code: "DESTRUCTIVE_DDL".to_string(),
                level: RiskLevel::Critical,
                message: format!("{first} is a high-risk destructive DDL operation"),
                statement_index: index,
            });
            (SqlAccessKind::WriteDdl, first.to_string())
        }
        "CREATE" | "ALTER" | "RENAME" | "COMMENT" => (SqlAccessKind::WriteDdl, first.to_string()),
        "GRANT" | "REVOKE" | "ATTACH" | "DETACH" | "COPY" | "CALL" | "EXEC" | "EXECUTE"
        | "LOAD" | "IMPORT" | "VACUUM" => (SqlAccessKind::AdminOrDcl, first.to_string()),
        _ => (
            SqlAccessKind::Unknown,
            if first.is_empty() {
                "UNKNOWN".to_string()
            } else {
                first.to_string()
            },
        ),
    };

    StatementAnalysis {
        index,
        sql: raw_sql,
        access_kind,
        statement_type,
        expected_rows_hint,
        warnings,
    }
}

fn strip_leading_analyze_prefix(sql: &str) -> (bool, &str) {
    let trimmed = sql.trim_start();
    let Some(rest) = trimmed
        .get(.."ANALYZE".len())
        .filter(|h| h.eq_ignore_ascii_case("ANALYZE"))
        .map(|_| trimmed["ANALYZE".len()..].trim_start())
    else {
        return (false, trimmed);
    };
    let upper = rest.to_ascii_uppercase();
    if upper.starts_with("SELECT")
        || upper.starts_with("WITH")
        || upper.starts_with("INSERT")
        || upper.starts_with("UPDATE")
        || upper.starts_with("DELETE")
        || upper.starts_with("MERGE")
        || upper.starts_with("REPLACE")
        || upper.starts_with('(')
    {
        return (true, rest);
    }
    (false, rest)
}

fn classify_explain_lexically(
    index: usize,
    raw_sql: String,
    clean_body: &str,
    expected_rows_hint: Option<i64>,
    dialect: &dyn Dialect,
    rules: DialectLexRules,
) -> StatementAnalysis {
    let mut rest = clean_body.trim_start();
    if let Some(after) = rest
        .get(.."EXPLAIN".len())
        .filter(|h| h.eq_ignore_ascii_case("EXPLAIN"))
        .map(|_| rest["EXPLAIN".len()..].trim_start())
    {
        rest = after;
    }

    let mut is_analyze = false;
    loop {
        let trimmed = rest.trim_start();
        if trimmed.starts_with('(') {
            if let Some(close_idx) = find_matching_paren(trimmed) {
                let opt_content = trimmed[1..close_idx].to_ascii_uppercase();
                if contains_word_ci(&opt_content, "ANALYZE") {
                    is_analyze = true;
                }
                rest = trimmed[close_idx + 1..].trim_start();
                continue;
            }
        }
        let next_tok_end = trimmed
            .find(|c: char| c.is_whitespace() || c == '(' || c == '=')
            .unwrap_or(trimmed.len());
        let tok_upper = trimmed[..next_tok_end].to_ascii_uppercase();
        if matches!(
            tok_upper.as_str(),
            "ANALYZE"
                | "VERBOSE"
                | "QUERY"
                | "PLAN"
                | "EXTENDED"
                | "OUTLINE"
                | "PIPELINE"
                | "AST"
                | "ESTIMATE"
                | "SYNTAX"
                | "FOR"
                | "PARTITIONS"
        ) {
            if tok_upper == "ANALYZE" {
                is_analyze = true;
            }
            rest = trimmed[next_tok_end..].trim_start();
            continue;
        }
        if tok_upper == "FORMAT" {
            let after_fmt = trimmed[next_tok_end..].trim_start();
            let after_eq = after_fmt.strip_prefix('=').unwrap_or(after_fmt).trim_start();
            let val_end = after_eq
                .find(|c: char| c.is_whitespace())
                .unwrap_or(after_eq.len());
            rest = after_eq[val_end..].trim_start();
            continue;
        }
        rest = trimmed;
        break;
    }

    if rest.is_empty() {
        return StatementAnalysis {
            index,
            sql: raw_sql,
            access_kind: SqlAccessKind::Unknown,
            statement_type: "EXPLAIN".to_string(),
            expected_rows_hint,
            warnings: Vec::new(),
        };
    }

    let mut warnings = Vec::new();
    let inner_res = match Parser::parse_sql(dialect, rest) {
        Ok(parsed) if !parsed.is_empty() => {
            let mut k_worst = SqlAccessKind::ReadOnly;
            let mut t_worst = String::new();
            for (pos, stmt) in parsed.iter().enumerate() {
                let (k, st_type) = classify_ast_statement(index, stmt, &mut warnings);
                if pos == 0 || kind_rank(k) > kind_rank(k_worst) {
                    k_worst = k;
                    t_worst = st_type;
                }
            }
            (k_worst, t_worst, warnings)
        }
        _ => {
            let lex = classify_lexically_with_rules(
                index,
                raw_sql.clone(),
                rest,
                expected_rows_hint,
                dialect,
                rules,
            );
            (lex.access_kind, lex.statement_type, lex.warnings)
        }
    };

    let (inner_kind, inner_type, mut out_warnings) = inner_res;
    if !matches!(inner_kind, SqlAccessKind::ReadOnly) {
        if is_analyze {
            out_warnings.push(SqlRiskWarning {
                code: "EXPLAIN_ANALYZE_MUTATION".to_string(),
                level: RiskLevel::Critical,
                message: format!(
                    "EXPLAIN ANALYZE 会实际执行内部的 {inner_type} 语句，禁止用于写操作或只读连接"
                ),
                statement_index: index,
            });
        }
        let st_type = if is_analyze {
            format!("EXPLAIN_ANALYZE_{inner_type}")
        } else {
            format!("EXPLAIN_{inner_type}")
        };
        StatementAnalysis {
            index,
            sql: raw_sql,
            access_kind: inner_kind,
            statement_type: st_type,
            expected_rows_hint,
            warnings: out_warnings,
        }
    } else {
        // Fail-closed: outer EXPLAIN failed AST parsing, so never classify as ReadOnly.
        StatementAnalysis {
            index,
            sql: raw_sql,
            access_kind: SqlAccessKind::Unknown,
            statement_type: if is_analyze {
                "EXPLAIN_ANALYZE_UNPARSED".to_string()
            } else {
                "EXPLAIN_UNPARSED".to_string()
            },
            expected_rows_hint,
            warnings: out_warnings,
        }
    }
}

fn find_matching_paren(s: &str) -> Option<usize> {
    let bytes = s.as_bytes();
    if bytes.first() != Some(&b'(') {
        return None;
    }
    let mut depth = 0usize;
    let mut in_single = false;
    let mut i = 0usize;
    while i < bytes.len() {
        let b = bytes[i];
        if in_single {
            if b == b'\'' {
                if bytes.get(i + 1) == Some(&b'\'') {
                    i += 2;
                    continue;
                }
                in_single = false;
            }
            i += 1;
            continue;
        }
        match b {
            b'\'' => in_single = true,
            b'(' => depth += 1,
            b')' => {
                depth = depth.saturating_sub(1);
                if depth == 0 {
                    return Some(i);
                }
            }
            _ => {}
        }
        i += 1;
    }
    None
}

fn contains_word_ci(upper_haystack: &str, word: &str) -> bool {
    upper_haystack
        .split(|c: char| !c.is_ascii_alphanumeric() && c != '_')
        .any(|tok| tok == word)
}

fn classify_cte_lexically(
    index: usize,
    clean_body: &str,
    warnings: &mut Vec<SqlRiskWarning>,
    rules: DialectLexRules,
) -> (SqlAccessKind, String) {
    // Scan tokens at parenthesis depth 0 (outside string literals) to find the main DML/admin verb after CTE definitions.
    let bytes = clean_body.as_bytes();
    let mut depth = 0usize;
    let mut in_single = false;
    let mut e_escaped = false;
    let mut in_double = false;
    let mut in_backtick = false;
    let mut in_bracket = false;
    let mut dollar_tag: Option<&[u8]> = None;
    let mut i = 0usize;
    let mut all_words = Vec::new();

    while i < bytes.len() {
        let b = bytes[i];
        if let Some(tag) = dollar_tag {
            if bytes[i..].starts_with(tag) {
                i += tag.len();
                dollar_tag = None;
            } else {
                i += 1;
            }
            continue;
        }
        if in_single {
            if (rules.backslash_escapes_in_single_quote || e_escaped) && b == b'\\' {
                i += if i + 1 < bytes.len() { 2 } else { 1 };
                continue;
            }
            if b == b'\'' {
                if bytes.get(i + 1) == Some(&b'\'') {
                    i += 2;
                    continue;
                }
                in_single = false;
                e_escaped = false;
            }
            i += 1;
            continue;
        }
        if in_double {
            if b == b'"' {
                if bytes.get(i + 1) == Some(&b'"') {
                    i += 2;
                    continue;
                }
                in_double = false;
            }
            i += 1;
            continue;
        }
        if in_backtick {
            if b == b'`' {
                if bytes.get(i + 1) == Some(&b'`') {
                    i += 2;
                    continue;
                }
                in_backtick = false;
            }
            i += 1;
            continue;
        }
        if in_bracket {
            if b == b']' {
                if bytes.get(i + 1) == Some(&b']') {
                    i += 2;
                    continue;
                }
                in_bracket = false;
            }
            i += 1;
            continue;
        }
        if rules.dollar_quoting {
            if let Some(tag) = parse_dollar_tag(bytes, i) {
                dollar_tag = Some(tag);
                i += tag.len();
                continue;
            }
        }
        if is_e_string_start(bytes, i, rules) {
            in_single = true;
            e_escaped = true;
            i += 2;
            continue;
        }
        if b == b'\'' {
            in_single = true;
            e_escaped = false;
            i += 1;
            continue;
        }
        if b == b'"' {
            in_double = true;
            i += 1;
            continue;
        }
        if b == b'`' {
            in_backtick = true;
            i += 1;
            continue;
        }
        if rules.bracket_identifiers && b == b'[' {
            in_bracket = true;
            i += 1;
            continue;
        }
        if b == b'(' {
            depth += 1;
            i += 1;
            continue;
        }
        if b == b')' {
            depth = depth.saturating_sub(1);
            i += 1;
            continue;
        }
        if b.is_ascii_alphabetic() || b == b'_' {
            let start = i;
            while i < bytes.len() && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                i += 1;
            }
            let w = clean_body[start..i].to_ascii_uppercase();
            all_words.push(w);
            continue;
        }
        i += 1;
    }

    let _ = depth;
    for word in all_words.iter().skip(1) {
        match word.as_str() {
            "INSERT" | "REPLACE" | "MERGE" => return (SqlAccessKind::WriteDml, word.clone()),
            "UPDATE" | "DELETE" => {
                if !all_words.iter().any(|w| w == "WHERE") {
                    warnings.push(SqlRiskWarning {
                        code: "DML_NO_WHERE".to_string(),
                        level: RiskLevel::High,
                        message: format!("{word} CTE statement lacks a WHERE clause"),
                        statement_index: index,
                    });
                }
                return (SqlAccessKind::WriteDml, word.clone());
            }
            "DROP" | "TRUNCATE" | "CREATE" | "ALTER" => {
                return (SqlAccessKind::WriteDdl, word.clone());
            }
            "CALL" | "EXEC" | "EXECUTE" | "COPY" | "GRANT" | "REVOKE" | "ATTACH"
            | "DETACH" | "LOAD" | "IMPORT" | "VACUUM" => {
                return (SqlAccessKind::AdminOrDcl, word.clone());
            }
            _ => {}
        }
    }

    // Fail-closed: `sqlparser` failed to parse this WITH statement -> never return ReadOnly.
    (SqlAccessKind::Unknown, "WITH".to_string())
}

fn aggregate_access_kind(statements: &[StatementAnalysis]) -> SqlAccessKind {
    if statements.is_empty() {
        return SqlAccessKind::ReadOnly;
    }
    let mut best = SqlAccessKind::ReadOnly;
    for stmt in statements {
        let rank = kind_rank(stmt.access_kind);
        if rank > kind_rank(best) {
            best = stmt.access_kind;
        }
    }
    best
}

fn kind_rank(kind: SqlAccessKind) -> u8 {
    match kind {
        SqlAccessKind::ReadOnly => 0,
        SqlAccessKind::Unknown => 1,
        SqlAccessKind::WriteDml => 2,
        SqlAccessKind::AdminOrDcl => 3,
        SqlAccessKind::WriteDdl => 4,
    }
}

/// Splits SQL text on top-level `;` while respecting string literals, quoted identifiers, and comments.
pub fn split_sql_statements(sql: &str) -> Vec<String> {
    split_sql_statements_with_rules(
        sql,
        DialectLexRules {
            backslash_escapes_in_single_quote: true,
            allow_e_string: true,
            dollar_quoting: true,
            mysql_hash_comment: false,
            mysql_executable_comment: true,
            nested_block_comments: true,
            bracket_identifiers: true,
        },
    )
}

/// Splits SQL text on top-level `;` using the given database engine's string-escaping and
/// dollar-quoting rules.
pub fn split_sql_statements_for_dialect(sql: &str, db_type: &DbEngineType) -> Vec<String> {
    split_sql_statements_with_rules(sql, DialectLexRules::for_engine(db_type))
}

/// Strips SQL comments using the given database engine's lexical rules while unwrapping
/// MySQL/MariaDB executable comments (`/*!...*/` / `/*M!...*/`) into active SQL tokens.
/// Returns `(cleaned_sql, has_unclosed_construct)`.
pub fn strip_sql_comments_for_dialect(sql: &str, db_type: &DbEngineType) -> (String, bool) {
    strip_sql_comments_with_rules(sql, DialectLexRules::for_engine(db_type))
}

fn split_sql_statements_with_rules(sql: &str, rules: DialectLexRules) -> Vec<String> {
    split_sql_statement_spans_with_rules(sql, rules)
        .into_iter()
        .map(|(s, e)| sql[s..e].trim().to_string())
        .filter(|s| !s.is_empty())
        .collect()
}

/// Strips real SQL comments while unwrapping MySQL executable comments (`/*!...*/` / `/*M!...*/`)
/// into active SQL tokens. Returns `(cleaned_sql, has_unclosed_construct)`.
fn strip_sql_comments_with_rules(sql: &str, rules: DialectLexRules) -> (String, bool) {
    let bytes = sql.as_bytes();
    let mut out = String::with_capacity(sql.len());
    let mut i = 0usize;
    let mut in_single = false;
    let mut e_escaped = false;
    let mut in_double = false;
    let mut in_backtick = false;
    let mut in_bracket = false;
    let mut block_comment_depth = 0usize;
    let mut exec_comment_depth = 0usize;
    let mut dollar_tag: Option<&[u8]> = None;

    while i < bytes.len() {
        let b = bytes[i];
        let next = bytes.get(i + 1).copied();

        if block_comment_depth > 0 {
            if rules.nested_block_comments && b == b'/' && next == Some(b'*') {
                block_comment_depth += 1;
                i += 2;
                continue;
            }
            if b == b'*' && next == Some(b'/') {
                block_comment_depth -= 1;
                i += 2;
                if block_comment_depth == 0 {
                    out.push(' ');
                }
                continue;
            }
            i += 1;
            continue;
        }

        if let Some(tag) = dollar_tag {
            if bytes[i..].starts_with(tag) {
                let end = i + tag.len();
                out.push_str(&sql[i..end]);
                i = end;
                dollar_tag = None;
                continue;
            }
            let ch = sql[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
            continue;
        }

        if in_single {
            if (rules.backslash_escapes_in_single_quote || e_escaped) && b == b'\\' {
                out.push('\\');
                i += 1;
                if i < bytes.len() {
                    let ch = sql[i..].chars().next().unwrap();
                    out.push(ch);
                    i += ch.len_utf8();
                }
                continue;
            }
            if b == b'\'' {
                if next == Some(b'\'') {
                    out.push_str("''");
                    i += 2;
                    continue;
                }
                in_single = false;
                e_escaped = false;
                out.push('\'');
                i += 1;
                continue;
            }
            let ch = sql[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
            continue;
        }

        if in_double {
            if b == b'"' {
                if next == Some(b'"') {
                    out.push_str("\"\"");
                    i += 2;
                    continue;
                }
                in_double = false;
                out.push('"');
                i += 1;
                continue;
            }
            let ch = sql[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
            continue;
        }

        if in_backtick {
            if b == b'`' {
                if next == Some(b'`') {
                    out.push_str("``");
                    i += 2;
                    continue;
                }
                in_backtick = false;
                out.push('`');
                i += 1;
                continue;
            }
            let ch = sql[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
            continue;
        }

        if in_bracket {
            if b == b']' {
                if next == Some(b']') {
                    out.push_str("]]");
                    i += 2;
                    continue;
                }
                in_bracket = false;
                out.push(']');
                i += 1;
                continue;
            }
            let ch = sql[i..].chars().next().unwrap();
            out.push(ch);
            i += ch.len_utf8();
            continue;
        }

        if is_dash_line_comment(bytes, i, rules) {
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
            continue;
        }
        if rules.mysql_hash_comment && b == b'#' {
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
            continue;
        }
        if b == b'/' && next == Some(b'*') {
            if rules.mysql_executable_comment {
                if let Some(plen) = mysql_exec_comment_prefix_len(bytes, i) {
                    i += plen;
                    exec_comment_depth += 1;
                    out.push(' ');
                    continue;
                }
            }
            block_comment_depth = 1;
            i += 2;
            continue;
        }
        if exec_comment_depth > 0 && b == b'*' && next == Some(b'/') {
            exec_comment_depth -= 1;
            i += 2;
            out.push(' ');
            continue;
        }
        if rules.dollar_quoting {
            if let Some(tag) = parse_dollar_tag(bytes, i) {
                let end = i + tag.len();
                out.push_str(&sql[i..end]);
                i = end;
                dollar_tag = Some(tag);
                continue;
            }
        }
        if is_e_string_start(bytes, i, rules) {
            out.push(b as char);
            out.push('\'');
            i += 2;
            in_single = true;
            e_escaped = true;
            continue;
        }
        if b == b'\'' {
            in_single = true;
            e_escaped = false;
            out.push('\'');
            i += 1;
            continue;
        }
        if b == b'"' {
            in_double = true;
            out.push('"');
            i += 1;
            continue;
        }
        if b == b'`' {
            in_backtick = true;
            out.push('`');
            i += 1;
            continue;
        }
        if rules.bracket_identifiers && b == b'[' {
            in_bracket = true;
            out.push('[');
            i += 1;
            continue;
        }

        let ch = sql[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }

    let has_unclosed = in_single
        || in_double
        || in_backtick
        || in_bracket
        || dollar_tag.is_some()
        || block_comment_depth > 0
        || exec_comment_depth > 0;
    (out, has_unclosed)
}

/// Extracts Pacer-compatible expected affected rows hints from SQL `--` comments:
/// `-- 12`, `-- 影响行数: 12`, `-- 影响行数：12`, `-- expected_rows=12`.
pub fn extract_expected_rows_hint(sql: &str) -> Option<i64> {
    for line in sql.lines() {
        if let Some((_, comment_part)) = line.split_once("--") {
            let trimmed = comment_part.trim();
            if trimmed.is_empty() {
                continue;
            }
            if let Ok(n) = trimmed.parse::<i64>() {
                return Some(n);
            }
            for prefix in ["影响行数:", "影响行数：", "expected_rows=", "expected_rows:"] {
                let lower = trimmed.to_ascii_lowercase();
                if let Some(rest) = trimmed
                    .strip_prefix(prefix)
                    .or_else(|| lower.strip_prefix(prefix))
                {
                    let digits: String = rest
                        .trim()
                        .chars()
                        .take_while(|c| c.is_ascii_digit())
                        .collect();
                    if let Ok(n) = digits.parse::<i64>() {
                        return Some(n);
                    }
                }
            }
        }
    }
    None
}

/// Returns the individual SQL statement span containing `cursor_char_offset` (0-based UTF-8 char index).
pub fn extract_statement_at_cursor(sql: &str, cursor_char_offset: usize) -> Option<String> {
    let cursor_byte = sql
        .char_indices()
        .nth(cursor_char_offset)
        .map(|(idx, _)| idx)
        .unwrap_or(sql.len());

    let spans = split_sql_statement_spans(sql);
    if spans.is_empty() {
        return None;
    }

    // Prefer the span directly containing cursor_byte; otherwise pick the nearest preceding non-empty span.
    for (start, end) in &spans {
        if cursor_byte >= *start && cursor_byte <= *end {
            let candidate = sql[*start..*end].trim();
            if !candidate.is_empty() {
                return Some(candidate.to_string());
            }
        }
    }

    for (start, end) in spans.iter().rev() {
        if *start <= cursor_byte {
            let candidate = sql[*start..*end].trim();
            if !candidate.is_empty() {
                return Some(candidate.to_string());
            }
        }
    }

    spans
        .first()
        .map(|(s, e)| sql[*s..*e].trim().to_string())
        .filter(|s| !s.is_empty())
}

fn split_sql_statement_spans(sql: &str) -> Vec<(usize, usize)> {
    split_sql_statement_spans_with_rules(
        sql,
        DialectLexRules {
            backslash_escapes_in_single_quote: true,
            allow_e_string: true,
            dollar_quoting: true,
            mysql_hash_comment: false,
            mysql_executable_comment: true,
            nested_block_comments: true,
            bracket_identifiers: true,
        },
    )
}

fn split_sql_statement_spans_with_rules(sql: &str, rules: DialectLexRules) -> Vec<(usize, usize)> {
    let bytes = sql.as_bytes();
    let mut out = Vec::new();
    let mut start = 0usize;
    let mut i = 0usize;

    let mut in_single = false;
    let mut e_escaped = false;
    let mut in_double = false;
    let mut in_backtick = false;
    let mut in_bracket = false;
    let mut in_line_comment = false;
    let mut block_comment_depth = 0usize;
    let mut exec_comment_depth = 0usize;
    let mut dollar_tag: Option<&[u8]> = None;

    while i < bytes.len() {
        let b = bytes[i];
        let next = bytes.get(i + 1).copied();

        if in_line_comment {
            if b == b'\n' {
                in_line_comment = false;
            }
            i += 1;
            continue;
        }
        if block_comment_depth > 0 {
            if rules.nested_block_comments && b == b'/' && next == Some(b'*') {
                block_comment_depth += 1;
                i += 2;
            } else if b == b'*' && next == Some(b'/') {
                block_comment_depth -= 1;
                i += 2;
            } else {
                i += 1;
            }
            continue;
        }
        if let Some(tag) = dollar_tag {
            if bytes[i..].starts_with(tag) {
                i += tag.len();
                dollar_tag = None;
            } else {
                i += 1;
            }
            continue;
        }
        if in_single {
            if (rules.backslash_escapes_in_single_quote || e_escaped) && b == b'\\' {
                i += if i + 1 < bytes.len() { 2 } else { 1 };
                continue;
            }
            if b == b'\'' {
                if next == Some(b'\'') {
                    i += 2;
                    continue;
                }
                in_single = false;
                e_escaped = false;
            }
            i += 1;
            continue;
        }
        if in_double {
            if b == b'"' {
                if next == Some(b'"') {
                    i += 2;
                    continue;
                }
                in_double = false;
            }
            i += 1;
            continue;
        }
        if in_backtick {
            if b == b'`' {
                if next == Some(b'`') {
                    i += 2;
                    continue;
                }
                in_backtick = false;
            }
            i += 1;
            continue;
        }
        if in_bracket {
            if b == b']' {
                if next == Some(b']') {
                    i += 2;
                    continue;
                }
                in_bracket = false;
            }
            i += 1;
            continue;
        }

        if is_dash_line_comment(bytes, i, rules) {
            in_line_comment = true;
            i += 2;
            continue;
        }
        if rules.mysql_hash_comment && b == b'#' {
            in_line_comment = true;
            i += 1;
            continue;
        }
        if b == b'/' && next == Some(b'*') {
            if rules.mysql_executable_comment {
                if let Some(plen) = mysql_exec_comment_prefix_len(bytes, i) {
                    exec_comment_depth += 1;
                    i += plen;
                    continue;
                }
            }
            block_comment_depth = 1;
            i += 2;
            continue;
        }
        if exec_comment_depth > 0 && b == b'*' && next == Some(b'/') {
            exec_comment_depth -= 1;
            i += 2;
            continue;
        }
        if rules.dollar_quoting {
            if let Some(tag) = parse_dollar_tag(bytes, i) {
                dollar_tag = Some(tag);
                i += tag.len();
                continue;
            }
        }
        if is_e_string_start(bytes, i, rules) {
            in_single = true;
            e_escaped = true;
            i += 2;
            continue;
        }
        if b == b'\'' {
            in_single = true;
            e_escaped = false;
            i += 1;
            continue;
        }
        if b == b'"' {
            in_double = true;
            i += 1;
            continue;
        }
        if b == b'`' {
            in_backtick = true;
            i += 1;
            continue;
        }
        if rules.bracket_identifiers && b == b'[' {
            in_bracket = true;
            i += 1;
            continue;
        }

        if b == b';' && exec_comment_depth == 0 {
            if !sql[start..i].trim().is_empty() {
                out.push((start, i));
            }
            start = i + 1;
        }
        i += 1;
    }

    if start < sql.len() && !sql[start..].trim().is_empty() {
        out.push((start, sql.len()));
    }
    out
}

/// Extracts all fenced SQL code blocks from a Markdown document with 1-based line numbers.
pub fn extract_markdown_sql_blocks(markdown: &str) -> Vec<MarkdownSqlBlock> {
    let lines: Vec<&str> = markdown.lines().collect();
    let mut blocks = Vec::new();
    let mut last_heading: Option<String> = None;

    let mut i = 0usize;
    while i < lines.len() {
        let trimmed = lines[i].trim_start();
        if let Some(heading_rest) = trimmed.strip_prefix('#') {
            let title = heading_rest.trim_start_matches('#').trim();
            if !title.is_empty() {
                last_heading = Some(title.to_string());
            }
            i += 1;
            continue;
        }

        let fence_char = if trimmed.starts_with("```") {
            Some('`')
        } else if trimmed.starts_with("~~~") {
            Some('~')
        } else {
            None
        };

        if let Some(fc) = fence_char {
            let fence_len = trimmed.chars().take_while(|&c| c == fc).count();
            let info = trimmed[fence_len..].trim();
            let lang_token = info
                .split(|c: char| c.is_whitespace() || c == ',' || c == '{')
                .next()
                .unwrap_or("")
                .to_ascii_lowercase();

            let start_line = i + 1;
            let content_start_line = i + 2;
            let mut j = i + 1;
            let mut body_lines = Vec::new();

            while j < lines.len() {
                let close_trimmed = lines[j].trim();
                let close_len = close_trimmed.chars().take_while(|&c| c == fc).count();
                if close_len >= fence_len && close_trimmed[close_len..].trim().is_empty() {
                    break;
                }
                body_lines.push(lines[j]);
                j += 1;
            }

            let end_line = (j + 1).min(lines.len());
            let content_end_line = if body_lines.is_empty() {
                content_start_line
            } else {
                content_start_line + body_lines.len() - 1
            };

            if is_sql_fence_lang(&lang_token) {
                let sql = body_lines.join("\n").trim().to_string();
                if !sql.is_empty() {
                    blocks.push(MarkdownSqlBlock {
                        index: blocks.len(),
                        language: lang_token,
                        start_line,
                        end_line,
                        content_start_line,
                        content_end_line,
                        sql,
                        title: last_heading.clone(),
                    });
                }
            }

            i = j + 1;
            continue;
        }

        i += 1;
    }

    blocks
}

fn is_sql_fence_lang(lang: &str) -> bool {
    matches!(
        lang,
        "sql"
            | "mysql"
            | "mariadb"
            | "postgresql"
            | "postgres"
            | "pgsql"
            | "plpgsql"
            | "sqlite"
            | "sqlite3"
            | "oracle"
            | "plsql"
            | "tsql"
            | "mssql"
            | "sqlserver"
            | "dm"
            | "dameng"
            | "kingbase"
            | "opengauss"
            | "tidb"
            | "oceanbase"
            | "clickhouse"
            | "ddl"
            | "dml"
    )
}

/// Lightweight, comment- and string-safe SQL formatter inspired by DataGrip's Reformat Code (`Ctrl+Alt+L`).
pub fn format_sql(sql: &str) -> String {
    let stmts = split_sql_statements(sql);
    if stmts.is_empty() {
        return sql.trim().to_string();
    }

    let formatted: Vec<String> = stmts.iter().map(|s| format_single_sql(s)).collect();
    let has_trailing_semi = sql.trim_end().ends_with(';');
    let mut joined = formatted.join(";\n\n");
    if has_trailing_semi || stmts.len() > 1 {
        joined.push(';');
    }
    joined
}

fn format_single_sql(raw: &str) -> String {
    #[derive(Debug)]
    enum Tok {
        Word(String),
        Quoted(String),
        Comment(String),
        Punct(char),
    }

    let chars: Vec<char> = raw.chars().collect();
    let mut toks = Vec::new();
    let mut i = 0usize;

    while i < chars.len() {
        let c = chars[i];
        if c.is_whitespace() {
            i += 1;
            continue;
        }
        if c == '-' && chars.get(i + 1) == Some(&'-') {
            let start = i;
            while i < chars.len() && chars[i] != '\n' {
                i += 1;
            }
            toks.push(Tok::Comment(chars[start..i].iter().collect()));
            continue;
        }
        if c == '/' && chars.get(i + 1) == Some(&'*') {
            let start = i;
            i += 2;
            while i + 1 < chars.len() && !(chars[i] == '*' && chars[i + 1] == '/') {
                i += 1;
            }
            i = (i + 2).min(chars.len());
            toks.push(Tok::Comment(chars[start..i].iter().collect()));
            continue;
        }
        if c == '\'' || c == '"' || c == '`' {
            let quote = c;
            let start = i;
            i += 1;
            while i < chars.len() {
                if chars[i] == '\\' && quote == '\'' {
                    i += 2;
                    continue;
                }
                if chars[i] == quote {
                    i += 1;
                    if chars.get(i) == Some(&quote) {
                        i += 1;
                        continue;
                    }
                    break;
                }
                i += 1;
            }
            toks.push(Tok::Quoted(chars[start..i].iter().collect()));
            continue;
        }
        if c.is_alphanumeric() || c == '_' || c == '$' {
            let start = i;
            while i < chars.len()
                && (chars[i].is_alphanumeric() || chars[i] == '_' || chars[i] == '$')
            {
                i += 1;
            }
            toks.push(Tok::Word(chars[start..i].iter().collect()));
            continue;
        }
        toks.push(Tok::Punct(c));
        i += 1;
    }

    let keywords = [
        "SELECT", "DISTINCT", "FROM", "WHERE", "AND", "OR", "NOT", "IN", "IS", "NULL", "AS",
        "ON", "JOIN", "INNER", "LEFT", "RIGHT", "FULL", "OUTER", "CROSS", "GROUP", "BY",
        "HAVING", "ORDER", "ASC", "DESC", "LIMIT", "OFFSET", "UNION", "ALL", "INSERT", "INTO",
        "VALUES", "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "INDEX", "VIEW", "IF", "EXISTS",
        "PRIMARY", "KEY", "FOREIGN", "REFERENCES", "DEFAULT", "UNIQUE", "ALTER", "ADD", "COLUMN",
        "DROP", "TRUNCATE", "CASE", "WHEN", "THEN", "ELSE", "END", "BETWEEN", "LIKE", "WITH",
        "RECURSIVE", "EXPLAIN", "SHOW", "PRAGMA",
    ];

    let mut out = String::new();
    let mut depth = 0usize;
    let mut idx = 0usize;

    while idx < toks.len() {
        match &toks[idx] {
            Tok::Comment(c) => {
                if !out.is_empty() && !out.ends_with('\n') {
                    out.push('\n');
                }
                out.push_str(c);
                out.push('\n');
                idx += 1;
            }
            Tok::Quoted(q) => {
                push_space_if_needed(&mut out);
                out.push_str(q);
                idx += 1;
            }
            Tok::Punct(p) => {
                match p {
                    '(' => {
                        if out.ends_with(' ')
                            || out.is_empty()
                            || out.ends_with(|ch: char| ch.is_alphanumeric() || ch == '_')
                        {
                            out.push('(');
                        } else {
                            out.push(' ');
                            out.push('(');
                        }
                        depth += 1;
                    }
                    ')' => {
                        depth = depth.saturating_sub(1);
                        out.push(')');
                    }
                    ',' => {
                        out.push(',');
                        out.push(' ');
                    }
                    '.' => {
                        out.push('.');
                    }
                    _ => {
                        push_space_if_needed(&mut out);
                        out.push(*p);
                    }
                }
                idx += 1;
            }
            Tok::Word(w) => {
                let upper = w.to_ascii_uppercase();
                let next_upper = match toks.get(idx + 1) {
                    Some(Tok::Word(nw)) => Some(nw.to_ascii_uppercase()),
                    _ => None,
                };

                if depth == 0 {
                    // Two-word clause headers.
                    if let Some(ref nu) = next_upper {
                        let two = format!("{upper} {nu}");
                        if matches!(
                            two.as_str(),
                            "LEFT JOIN"
                                | "RIGHT JOIN"
                                | "INNER JOIN"
                                | "FULL JOIN"
                                | "CROSS JOIN"
                                | "GROUP BY"
                                | "ORDER BY"
                                | "UNION ALL"
                                | "INSERT INTO"
                                | "DELETE FROM"
                        ) {
                            if !out.is_empty() && !out.ends_with('\n') {
                                out.push('\n');
                            }
                            out.push_str(&two);
                            idx += 2;
                            continue;
                        }
                    }

                    if matches!(
                        upper.as_str(),
                        "SELECT" | "FROM" | "WHERE" | "JOIN" | "HAVING" | "LIMIT" | "OFFSET"
                            | "SET" | "VALUES" | "UNION" | "UPDATE"
                    ) {
                        if !out.is_empty() && !out.ends_with('\n') {
                            out.push('\n');
                        }
                        out.push_str(&upper);
                        idx += 1;
                        continue;
                    }

                    if matches!(upper.as_str(), "AND" | "OR") {
                        if !out.is_empty() && !out.ends_with('\n') {
                            out.push('\n');
                        }
                        out.push_str("  ");
                        out.push_str(&upper);
                        idx += 1;
                        continue;
                    }
                }

                push_space_if_needed(&mut out);
                if keywords.contains(&upper.as_str()) {
                    out.push_str(&upper);
                } else {
                    out.push_str(w);
                }
                idx += 1;
            }
        }
    }

    out.trim().to_string()
}

fn push_space_if_needed(out: &mut String) {
    if out.is_empty()
        || out.ends_with('\n')
        || out.ends_with(' ')
        || out.ends_with('(')
        || out.ends_with('.')
    {
        return;
    }
    out.push(' ');
}

/// Splits a Redis script into non-empty executable command lines, stripping `--`, `#`, and `//` comment lines
/// as well as optional trailing semicolons outside quotes.
pub fn split_redis_commands(script: &str) -> Vec<String> {
    let mut out = Vec::new();
    for raw_line in script.lines() {
        let trimmed = raw_line.trim();
        if trimmed.is_empty()
            || trimmed.starts_with("--")
            || trimmed.starts_with('#')
            || trimmed.starts_with("//")
        {
            continue;
        }
        let cleaned = strip_trailing_semicolon_outside_quotes(trimmed).trim();
        if !cleaned.is_empty() {
            out.push(cleaned.to_string());
        }
    }
    out
}

fn strip_trailing_semicolon_outside_quotes(input: &str) -> &str {
    let mut in_single = false;
    let mut in_double = false;
    let mut escaped = false;
    let mut last_outside = false;
    for ch in input.chars() {
        if escaped {
            escaped = false;
            last_outside = false;
            continue;
        }
        if (in_single || in_double) && ch == '\\' {
            escaped = true;
            last_outside = false;
            continue;
        }
        if ch == '"' && !in_single {
            in_double = !in_double;
            last_outside = false;
            continue;
        }
        if ch == '\'' && !in_double {
            in_single = !in_single;
            last_outside = false;
            continue;
        }
        last_outside = !in_single && !in_double && ch == ';';
    }
    if last_outside {
        input.strip_suffix(';').unwrap_or(input)
    } else {
        input
    }
}

/// Tokenizes a single Redis command line into arguments, supporting double quotes (`"..."`),
/// single quotes (`'...'`), and backslash escapes inside double/single quotes.
pub fn tokenize_redis_command(line: &str) -> Vec<String> {
    let mut tokens = Vec::new();
    let mut current = String::new();
    let mut has_token = false;
    let mut quote: Option<char> = None;
    let mut chars = line.trim().chars().peekable();

    while let Some(ch) = chars.next() {
        if let Some(q) = quote {
            if ch == '\\' {
                if let Some(next_ch) = chars.next() {
                    match next_ch {
                        'n' => current.push('\n'),
                        'r' => current.push('\r'),
                        't' => current.push('\t'),
                        '\\' => current.push('\\'),
                        other if other == q => current.push(other),
                        other => {
                            current.push('\\');
                            current.push(other);
                        }
                    }
                }
                continue;
            }
            if ch == q {
                quote = None;
                has_token = true;
                continue;
            }
            current.push(ch);
            continue;
        }

        if ch.is_whitespace() {
            if has_token {
                tokens.push(std::mem::take(&mut current));
                has_token = false;
            }
            continue;
        }
        if ch == '"' || ch == '\'' {
            quote = Some(ch);
            has_token = true;
            continue;
        }
        current.push(ch);
        has_token = true;
    }

    if has_token || !current.is_empty() {
        tokens.push(current);
    }
    tokens
}

/// Analyzes a Redis command script for read-only vs write/admin safety and blocking/destructive risks.
pub fn analyze_redis_script(sql: &str) -> ScriptAnalysis {
    let commands = split_redis_commands(sql);
    let mut statements = Vec::with_capacity(commands.len());

    for (idx, cmd_text) in commands.into_iter().enumerate() {
        let tokens = tokenize_redis_command(&cmd_text);
        let (access_kind, statement_type, warnings) = classify_redis_command(idx, &tokens);
        statements.push(StatementAnalysis {
            index: idx,
            sql: cmd_text,
            access_kind,
            statement_type,
            expected_rows_hint: None,
            warnings,
        });
    }

    let overall_kind = aggregate_access_kind(&statements);
    let requires_ticket = !statements.is_empty() && !matches!(overall_kind, SqlAccessKind::ReadOnly);

    ScriptAnalysis {
        overall_kind,
        requires_ticket,
        statements,
        total_expected_rows_hint: None,
    }
}

fn classify_redis_command(
    statement_index: usize,
    tokens: &[String],
) -> (SqlAccessKind, String, Vec<SqlRiskWarning>) {
    let mut warnings = Vec::new();
    let Some(first) = tokens.first() else {
        return (SqlAccessKind::Unknown, "UNKNOWN".to_string(), warnings);
    };

    let cmd = first.to_ascii_uppercase();
    let sub = tokens
        .get(1)
        .map(|s| s.to_ascii_uppercase())
        .unwrap_or_default();

    // Two-word command disambiguation first.
    match (cmd.as_str(), sub.as_str()) {
        ("CONFIG", "GET") => return (SqlAccessKind::ReadOnly, "CONFIG GET".to_string(), warnings),
        ("CONFIG", "SET" | "REWRITE" | "RESETSTAT") => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_ADMIN_CONFIG".to_string(),
                level: RiskLevel::High,
                message: format!("CONFIG {sub} 会修改 Redis 服务端运行时配置，请谨慎执行。"),
                statement_index,
            });
            return (SqlAccessKind::AdminOrDcl, format!("CONFIG {sub}"), warnings);
        }
        ("ACL", "LIST" | "WHOAMI" | "USERS" | "GETUSER" | "CAT" | "LOG") => {
            return (SqlAccessKind::ReadOnly, format!("ACL {sub}"), warnings)
        }
        ("ACL", _) => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_ACL_MUTATION".to_string(),
                level: RiskLevel::Critical,
                message: "ACL 权限变更命令将修改 Redis 用户权限规则。".to_string(),
                statement_index,
            });
            return (SqlAccessKind::AdminOrDcl, format!("ACL {sub}"), warnings);
        }
        ("CLIENT", "LIST" | "ID" | "GETNAME" | "INFO") => {
            return (SqlAccessKind::ReadOnly, format!("CLIENT {sub}"), warnings)
        }
        ("CLIENT", _) => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_CLIENT_ADMIN".to_string(),
                level: RiskLevel::High,
                message: format!("CLIENT {sub} 可能中断或变更客户端连接状态。"),
                statement_index,
            });
            return (SqlAccessKind::AdminOrDcl, format!("CLIENT {sub}"), warnings);
        }
        ("MEMORY", "USAGE" | "STATS" | "DOCTOR" | "MALLOC-STATS") => {
            return (SqlAccessKind::ReadOnly, format!("MEMORY {sub}"), warnings)
        }
        ("OBJECT", "ENCODING" | "REFCOUNT" | "IDLETIME" | "FREQ") => {
            return (SqlAccessKind::ReadOnly, format!("OBJECT {sub}"), warnings)
        }
        ("SLOWLOG", "GET" | "LEN") => {
            return (SqlAccessKind::ReadOnly, format!("SLOWLOG {sub}"), warnings)
        }
        ("CLUSTER", "INFO" | "NODES" | "SLOTS" | "SHARDS" | "KEYSLOT" | "COUNTKEYSINSLOT") => {
            return (SqlAccessKind::ReadOnly, format!("CLUSTER {sub}"), warnings)
        }
        ("XINFO", _) => return (SqlAccessKind::ReadOnly, "XINFO".to_string(), warnings),
        ("SCRIPT", "EXISTS") => return (SqlAccessKind::ReadOnly, "SCRIPT EXISTS".to_string(), warnings),
        ("SCRIPT", _) => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_ADMIN_SCRIPT".to_string(),
                level: RiskLevel::High,
                message: format!("SCRIPT {sub} 会修改服务端脚本缓存或中止脚本。"),
                statement_index,
            });
            return (SqlAccessKind::AdminOrDcl, format!("SCRIPT {sub}"), warnings);
        }
        _ => {}
    }

    match cmd.as_str() {
        "PING" | "ECHO" | "INFO" | "DBSIZE" | "TIME" | "SCAN" | "TYPE" | "TTL" | "PTTL"
        | "EXPIRETIME" | "PEXPIRETIME" | "EXISTS" | "GET" | "MGET" | "STRLEN" | "GETRANGE"
        | "SUBSTR" | "GETBIT" | "BITCOUNT" | "BITPOS" | "HGET" | "HMGET" | "HGETALL"
        | "HKEYS" | "HVALS" | "HLEN" | "HEXISTS" | "HSCAN" | "HSTRLEN" | "LRANGE" | "LLEN"
        | "LINDEX" | "LPOS" | "SMEMBERS" | "SCARD" | "SISMEMBER" | "SMISMEMBER" | "SSCAN"
        | "SDIFF" | "SINTER" | "SUNION" | "ZRANGE" | "ZREVRANGE" | "ZRANGEBYSCORE"
        | "ZREVRANGEBYSCORE" | "ZRANGEBYLEX" | "ZREVRANGEBYLEX" | "ZCARD" | "ZSCORE"
        | "ZMSCORE" | "ZRANK" | "ZREVRANK" | "ZCOUNT" | "ZLEXCOUNT" | "ZSCAN" | "XLEN"
        | "XRANGE" | "XREVRANGE" | "SELECT" | "ROLE" | "COMMAND" | "LOLWUT" | "PFCOUNT"
        | "GEOPOS" | "GEODIST" | "GEOHASH" | "GEORADIUS_RO" | "GEOSEARCH" | "JSON.GET"
        | "JSON.MGET" | "JSON.TYPE" | "JSON.STRLEN" | "JSON.OBJKEYS" | "JSON.OBJLEN"
        | "JSON.ARRLEN" | "AUTH" | "HELLO" => (SqlAccessKind::ReadOnly, cmd, warnings),

        "KEYS" => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_BLOCKING_KEYS".to_string(),
                level: RiskLevel::High,
                message: "KEYS 命令会阻塞 Redis 主线程，生产环境建议改用非阻塞 SCAN 0 MATCH pattern COUNT 100。".to_string(),
                statement_index,
            });
            (SqlAccessKind::ReadOnly, cmd, warnings)
        }

        "SET" | "MSET" | "MSETNX" | "SETEX" | "PSETEX" | "SETNX" | "GETSET" | "GETDEL"
        | "GETEX" | "APPEND" | "SETRANGE" | "SETBIT" | "INCR" | "INCRBY" | "INCRBYFLOAT"
        | "DECR" | "DECRBY" | "HSET" | "HMSET" | "HSETNX" | "HINCRBY" | "HINCRBYFLOAT"
        | "HDEL" | "LPUSH" | "RPUSH" | "LPUSHX" | "RPUSHX" | "LPOP" | "RPOP" | "LSET"
        | "LREM" | "LTRIM" | "LINSERT" | "SADD" | "SREM" | "SPOP" | "SMOVE" | "ZADD" | "ZREM"
        | "ZINCRBY" | "ZPOPMIN" | "ZPOPMAX" | "ZREMRANGEBYRANK" | "ZREMRANGEBYSCORE"
        | "EXPIRE" | "PEXPIRE" | "EXPIREAT" | "PEXPIREAT" | "PERSIST" | "RENAME" | "RENAMENX"
        | "COPY" | "MOVE" | "XADD" | "XDEL" | "XTRIM" | "PFADD" | "GEOADD" | "JSON.SET"
        | "JSON.DEL" => (SqlAccessKind::WriteDml, cmd, warnings),

        "DEL" | "UNLINK" => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_DELETE_KEY".to_string(),
                level: RiskLevel::High,
                message: format!("{cmd} 将永久删除指定的 Redis Key 及其全部数据。"),
                statement_index,
            });
            (SqlAccessKind::WriteDml, cmd, warnings)
        }

        "FLUSHDB" | "FLUSHALL" | "SWAPDB" => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_FLUSH_ALL".to_string(),
                level: RiskLevel::Critical,
                message: format!("{cmd} 将不可逆清空 Redis 数据库中的所有键值！"),
                statement_index,
            });
            (SqlAccessKind::WriteDdl, cmd, warnings)
        }

        "SHUTDOWN" | "DEBUG" | "SLAVEOF" | "REPLICAOF" | "FAILOVER" | "MODULE" | "MIGRATE"
        | "BGREWRITEAOF" | "BGSAVE" | "SAVE" | "EVAL" | "EVALSHA" => {
            warnings.push(SqlRiskWarning {
                code: "REDIS_ADMIN_COMMAND".to_string(),
                level: RiskLevel::Critical,
                message: format!("{cmd} 属于高危管理或服务端脚本命令，可能影响实例稳定性。"),
                statement_index,
            });
            (SqlAccessKind::AdminOrDcl, cmd, warnings)
        }

        _ => (SqlAccessKind::Unknown, cmd, warnings),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_read_only_select_with_and_without_limit() {
        let res = analyze_sql(
            "SELECT * FROM orders; SELECT id, name FROM users LIMIT 20;",
            &DbEngineType::MySql,
        );
        assert_eq!(res.overall_kind, SqlAccessKind::ReadOnly);
        assert!(!res.requires_ticket);
        assert_eq!(res.statements.len(), 2);
        assert_eq!(res.statements[0].warnings.len(), 1);
        assert_eq!(res.statements[0].warnings[0].code, "SELECT_NO_LIMIT");
        assert!(res.statements[1].warnings.is_empty());
    }

    #[test]
    fn test_dml_missing_where_emits_high_risk() {
        let res = analyze_sql(
            "UPDATE orders SET status = 'CLOSED'; DELETE FROM audit_temp;",
            &DbEngineType::MySql,
        );
        assert_eq!(res.overall_kind, SqlAccessKind::WriteDml);
        assert!(res.requires_ticket);
        assert_eq!(res.statements.len(), 2);
        assert_eq!(res.statements[0].warnings[0].level, RiskLevel::High);
        assert_eq!(res.statements[0].warnings[0].code, "DML_NO_WHERE");
        assert_eq!(res.statements[1].warnings[0].level, RiskLevel::High);
    }

    #[test]
    fn test_expected_rows_annotations_summed() {
        let sql = r#"
        -- 3
        UPDATE users SET active = 1 WHERE dept = 'ops';
        -- 影响行数：5
        DELETE FROM temp_logs WHERE id < 10;
        -- expected_rows=2
        INSERT INTO archive(id) VALUES (1), (2);
        "#;
        let res = analyze_sql(sql, &DbEngineType::PostgreSql);
        assert_eq!(res.overall_kind, SqlAccessKind::WriteDml);
        assert_eq!(res.statements.len(), 3);
        assert_eq!(res.statements[0].expected_rows_hint, Some(3));
        assert_eq!(res.statements[1].expected_rows_hint, Some(5));
        assert_eq!(res.statements[2].expected_rows_hint, Some(2));
        assert_eq!(res.total_expected_rows_hint, Some(10));
    }

    #[test]
    fn test_destructive_ddl_overrides_read_only() {
        let sql = "SELECT COUNT(*) FROM t_order; DROP TABLE t_order;";
        let res = analyze_sql(sql, &DbEngineType::MySql);
        assert_eq!(res.overall_kind, SqlAccessKind::WriteDdl);
        assert!(res.requires_ticket);
        assert_eq!(res.statements[1].warnings[0].code, "DESTRUCTIVE_DDL");
        assert_eq!(res.statements[1].warnings[0].level, RiskLevel::Critical);
    }

    #[test]
    fn test_semicolon_inside_string_literal_not_split() {
        let sql = "SELECT 'a;b;c' AS txt; SHOW TABLES;";
        let res = analyze_sql(sql, &DbEngineType::MySql);
        assert_eq!(res.statements.len(), 2);
        assert_eq!(res.overall_kind, SqlAccessKind::ReadOnly);
    }

    #[test]
    fn test_lexical_fallback_for_proprietary_syntax() {
        let sql = "ALTER TABLE \"SYSDBA\".\"ORDERS\" ADD COLUMN (\"REMARK\" VARCHAR2(100)) /* dameng */;";
        let res = analyze_sql(sql, &DbEngineType::Dameng);
        assert_eq!(res.statements.len(), 1);
        assert_eq!(res.overall_kind, SqlAccessKind::WriteDdl);
        assert!(res.requires_ticket);
    }

    #[test]
    fn test_cte_with_insert_classified_as_dml_and_cte_select_as_readonly() {
        let cte_insert = "WITH RECURSIVE cnt(x) AS (SELECT 1 UNION ALL SELECT x+1 FROM cnt WHERE x < 5) INSERT INTO items_big SELECT x FROM cnt;";
        let res_ins = analyze_sql(cte_insert, &DbEngineType::Sqlite);
        assert_eq!(res_ins.overall_kind, SqlAccessKind::WriteDml);
        assert!(res_ins.requires_ticket);

        let cte_select = "WITH recent AS (SELECT id FROM orders) SELECT * FROM recent LIMIT 5;";
        let res_sel = analyze_sql(cte_select, &DbEngineType::Sqlite);
        assert_eq!(res_sel.overall_kind, SqlAccessKind::ReadOnly);
        assert!(!res_sel.requires_ticket);
    }

    #[test]
    fn test_extract_markdown_sql_blocks() {
        let md = r#"# 订单排查手册

## 1. 查询今日VIP订单

```sql
SELECT id, order_no
FROM orders
WHERE status = 'PAID';
```

普通文本说明：

```json
{"ignore": true}
```

### 2. PostgreSQL 聚合统计

```postgresql
SELECT customer_id, SUM(total_amount)
FROM orders
GROUP BY customer_id;
```
"#;
        let blocks = extract_markdown_sql_blocks(md);
        assert_eq!(blocks.len(), 2);
        assert_eq!(blocks[0].language, "sql");
        assert_eq!(blocks[0].title.as_deref(), Some("1. 查询今日VIP订单"));
        assert!(blocks[0].sql.contains("SELECT id, order_no"));
        assert_eq!(blocks[1].language, "postgresql");
        assert_eq!(blocks[1].title.as_deref(), Some("2. PostgreSQL 聚合统计"));
        assert!(blocks[1].sql.contains("GROUP BY customer_id"));
    }

    #[test]
    fn test_extract_statement_at_cursor_picks_containing_statement() {
        let sql = "SELECT 1;\nSELECT id, name FROM customers WHERE id = 2;\nSELECT 3;";
        let cursor_in_second = sql.find("customers").unwrap();
        let stmt = extract_statement_at_cursor(sql, cursor_in_second).unwrap();
        assert_eq!(stmt, "SELECT id, name FROM customers WHERE id = 2");
    }

    #[test]
    fn test_format_sql_pretty_clauses_and_preserves_strings() {
        let formatted = format_sql(
            "select id, name, 'where from' as lbl from customers left join orders on customers.id = orders.customer_id where status = 'PAID' and total_amount > 100 order by id desc limit 20;",
        );
        assert!(formatted.contains("SELECT"));
        assert!(formatted.contains("\nFROM customers"));
        assert!(formatted.contains("\nLEFT JOIN orders"));
        assert!(formatted.contains("\nWHERE status = 'PAID'"));
        assert!(formatted.contains("\n  AND total_amount > 100"));
        assert!(formatted.contains("'where from'"));
        assert!(formatted.contains("\nLIMIT 20;"));
    }

    #[test]
    fn test_redis_command_analysis_and_risk_classification() {
        let script = r#"
        -- inspect keys
        # comment line
        GET user:1001
        HGETALL "session:a b"
        KEYS *
        SET temp:flag "hello \"world\"" EX 60;
        FLUSHALL
        "#;
        let res = analyze_sql(script, &DbEngineType::Redis);
        assert_eq!(res.statements.len(), 5);
        assert_eq!(res.statements[0].access_kind, SqlAccessKind::ReadOnly);
        assert!(res.statements[0].warnings.is_empty());
        assert_eq!(res.statements[1].access_kind, SqlAccessKind::ReadOnly);
        assert_eq!(res.statements[2].access_kind, SqlAccessKind::ReadOnly);
        assert_eq!(res.statements[2].warnings[0].code, "REDIS_BLOCKING_KEYS");
        assert_eq!(res.statements[2].warnings[0].level, RiskLevel::High);
        assert_eq!(res.statements[3].access_kind, SqlAccessKind::WriteDml);
        assert_eq!(res.statements[4].access_kind, SqlAccessKind::WriteDdl);
        assert_eq!(res.statements[4].warnings[0].code, "REDIS_FLUSH_ALL");
        assert_eq!(res.statements[4].warnings[0].level, RiskLevel::Critical);
        assert_eq!(res.overall_kind, SqlAccessKind::WriteDdl);
        assert!(res.requires_ticket);

        let toks = tokenize_redis_command(r#"SET my:key "hello \"redis\"" EX 60"#);
        assert_eq!(
            toks,
            vec!["SET", "my:key", "hello \"redis\"", "EX", "60"]
        );
    }

    #[test]
    fn test_read_only_guard_blocks_writable_cte_pragma_set_attach_and_outfile() {
        let wcte = "WITH d AS (DELETE FROM orders WHERE id = 1 RETURNING *) SELECT * FROM d;";
        let r1 = analyze_sql(wcte, &DbEngineType::PostgreSql);
        assert_ne!(r1.overall_kind, SqlAccessKind::ReadOnly);
        assert!(r1.requires_ticket);

        let pragma_set = analyze_sql("PRAGMA writable_schema = ON;", &DbEngineType::Sqlite);
        assert_eq!(pragma_set.overall_kind, SqlAccessKind::AdminOrDcl);
        assert!(pragma_set.requires_ticket);

        let pragma_get = analyze_sql("PRAGMA table_info('orders');", &DbEngineType::Sqlite);
        assert_eq!(pragma_get.overall_kind, SqlAccessKind::ReadOnly);

        let attach = analyze_sql("ATTACH DATABASE '/tmp/x.db' AS x;", &DbEngineType::Sqlite);
        assert_eq!(attach.overall_kind, SqlAccessKind::AdminOrDcl);

        let outfile = analyze_sql(
            "SELECT * FROM users INTO OUTFILE '/tmp/dump.txt';",
            &DbEngineType::MySql,
        );
        assert_ne!(outfile.overall_kind, SqlAccessKind::ReadOnly);

        let sel_into = analyze_sql("SELECT * INTO backup_users FROM users;", &DbEngineType::SqlServer);
        assert_ne!(sel_into.overall_kind, SqlAccessKind::ReadOnly);
    }

    #[test]
    fn test_multi_statement_dialect_escape_and_dollar_quote_bypass_blocked() {
        // 1. PostgreSQL / SQLite / SQL Server treat `\'` as literal backslash + closing quote (`''` escapes quotes).
        let pg_bypass = "SELECT '\\'; DROP TABLE users; --';";
        for engine in [
            DbEngineType::PostgreSql,
            DbEngineType::Sqlite,
            DbEngineType::SqlServer,
        ] {
            let res = analyze_sql(pg_bypass, &engine);
            assert_eq!(res.overall_kind, SqlAccessKind::WriteDdl, "engine={engine:?}");
            assert!(res.requires_ticket, "engine={engine:?}");
        }

        // 2. PostgreSQL `$tag$...$tag$` hides `;` safely inside the literal, while `/*` inside `$tag$`
        // must NOT swallow a trailing `DROP TABLE` outside the dollar quote.
        let pg_safe = "SELECT $tag$a;b/*c$tag$; SELECT 1;";
        let res_safe = analyze_sql(pg_safe, &DbEngineType::PostgreSql);
        assert_eq!(res_safe.overall_kind, SqlAccessKind::ReadOnly);
        assert!(!res_safe.requires_ticket);
        assert_eq!(res_safe.statements.len(), 2);

        let pg_comment_trap = "SELECT $tag$/*$tag$; DROP TABLE users; -- */";
        let res_trap = analyze_sql(pg_comment_trap, &DbEngineType::PostgreSql);
        assert_eq!(res_trap.overall_kind, SqlAccessKind::WriteDdl);
        assert!(res_trap.requires_ticket);

        // 3. Even if multiple AST statements arrive inside a single chunk, all statements are inspected.
        let multi_chunk = analyze_single_statement(
            0,
            "SELECT 1; DELETE FROM users WHERE id = 1;".to_string(),
            "SELECT 1; DELETE FROM users WHERE id = 1;",
            false,
            None,
            &PostgreSqlDialect {},
            &DbEngineType::PostgreSql,
        );
        assert_eq!(multi_chunk.access_kind, SqlAccessKind::WriteDml);
        assert!(multi_chunk
            .warnings
            .iter()
            .any(|w| w.code == "MULTI_STATEMENT_CHUNK"));
    }

    #[test]
    fn test_explain_analyze_and_explain_wrapping_dml_classified_as_mutating() {
        let mysql_ea_del = analyze_sql(
            "EXPLAIN ANALYZE DELETE FROM orders WHERE id = 1;",
            &DbEngineType::MySql,
        );
        assert_eq!(mysql_ea_del.overall_kind, SqlAccessKind::WriteDml);
        assert!(mysql_ea_del.requires_ticket);
        assert!(mysql_ea_del.statements[0]
            .warnings
            .iter()
            .any(|w| w.code == "EXPLAIN_ANALYZE_MUTATION"));

        let pg_ea_upd = analyze_sql(
            "EXPLAIN (ANALYZE, BUFFERS) UPDATE orders SET status = 'X' WHERE id = 1;",
            &DbEngineType::PostgreSql,
        );
        assert_eq!(pg_ea_upd.overall_kind, SqlAccessKind::WriteDml);
        assert!(pg_ea_upd.requires_ticket);

        let explain_drop = analyze_sql("EXPLAIN DROP TABLE orders;", &DbEngineType::MySql);
        assert_eq!(explain_drop.overall_kind, SqlAccessKind::WriteDdl);
        assert!(explain_drop.requires_ticket);

        let lexical_ea = analyze_sql(
            "EXPLAIN (CUSTOM_OPT) DELETE FROM orders;",
            &DbEngineType::PostgreSql,
        );
        assert_eq!(lexical_ea.overall_kind, SqlAccessKind::WriteDml);
        assert!(lexical_ea.requires_ticket);

        let explain_sel = analyze_sql(
            "EXPLAIN ANALYZE SELECT * FROM orders WHERE id = 1;",
            &DbEngineType::PostgreSql,
        );
        assert_eq!(explain_sel.overall_kind, SqlAccessKind::ReadOnly);
        assert!(!explain_sel.requires_ticket);
    }

    #[test]
    fn test_r1_mysql_executable_comment_and_hash_comment_blocked() {
        // MySQL versioned executable comment must NOT be stripped as a regular comment.
        let exec_drop = analyze_sql("/*!50000 DROP TABLE users */", &DbEngineType::MySql);
        assert_eq!(exec_drop.overall_kind, SqlAccessKind::WriteDdl);
        assert!(exec_drop.requires_ticket);

        // Multi-statement hidden inside MySQL executable comment after SELECT.
        let exec_smuggled = analyze_sql(
            "SELECT 1 /*!50000 ; DELETE FROM users WHERE id = 1 */",
            &DbEngineType::MySql,
        );
        assert_eq!(exec_smuggled.overall_kind, SqlAccessKind::WriteDml);
        assert!(exec_smuggled.requires_ticket);

        // MariaDB executable comment `/*M!...*/`
        let maria_exec = analyze_sql("/*M!100300 TRUNCATE TABLE audit_log */", &DbEngineType::MariaDb);
        assert_eq!(maria_exec.overall_kind, SqlAccessKind::WriteDdl);
        assert!(maria_exec.requires_ticket);

        // MySQL `#` line comment (including quote trap `# '`) must not hide trailing DELETE.
        let hash_delete = analyze_sql("# leading comment\nDELETE FROM users WHERE id = 1;", &DbEngineType::MySql);
        assert_eq!(hash_delete.overall_kind, SqlAccessKind::WriteDml);
        assert!(hash_delete.requires_ticket);

        let hash_quote_trap = analyze_sql(
            "SELECT 1 # '\n; DELETE FROM users WHERE id = 1; # '",
            &DbEngineType::MySql,
        );
        assert_eq!(hash_quote_trap.overall_kind, SqlAccessKind::WriteDml);
        assert!(hash_quote_trap.requires_ticket);
    }

    #[test]
    fn test_r1_nested_block_comments_and_mssql_brackets_and_fail_closed() {
        // PostgreSQL & SQL Server support nested `/* /* */ */` block comments;
        // an inner `SELECT 1` inside the still-open outer comment must not mask trailing UPDATE/DELETE.
        let nested_pg = analyze_sql(
            "/* outer /* inner */ SELECT 1 */ UPDATE users SET role = 'admin' WHERE id = 1;",
            &DbEngineType::PostgreSql,
        );
        assert_eq!(nested_pg.overall_kind, SqlAccessKind::WriteDml);
        assert!(nested_pg.requires_ticket);

        let nested_mssql = analyze_sql(
            "/* outer /* inner */ SELECT 1 */ DELETE FROM [orders] WHERE id = 1;",
            &DbEngineType::SqlServer,
        );
        assert_eq!(nested_mssql.overall_kind, SqlAccessKind::WriteDml);
        assert!(nested_mssql.requires_ticket);

        // MSSQL `[...]` bracketed identifiers containing `'` or `;` must not desync splitter.
        let mssql_bracket_safe = analyze_sql(
            "SELECT [a;b], [c'd] FROM [my]]table];",
            &DbEngineType::SqlServer,
        );
        assert_eq!(mssql_bracket_safe.statements.len(), 1);
        assert_eq!(mssql_bracket_safe.overall_kind, SqlAccessKind::ReadOnly);

        let mssql_bracket_attack = analyze_sql(
            "SELECT [col'name] FROM [t]; DROP TABLE [users];",
            &DbEngineType::SqlServer,
        );
        assert_eq!(mssql_bracket_attack.overall_kind, SqlAccessKind::WriteDdl);
        assert!(mssql_bracket_attack.requires_ticket);

        // Fail-closed: unparseable SQL (even starting with SELECT) and unclosed comments must be Unknown, NEVER ReadOnly.
        let unparseable_select = analyze_sql(
            "SELECT FROM WHERE ??? INVALID_SYNTAX",
            &DbEngineType::MySql,
        );
        assert_eq!(unparseable_select.overall_kind, SqlAccessKind::Unknown);
        assert!(unparseable_select.requires_ticket);

        let unclosed_block = analyze_sql("/* never closed comment", &DbEngineType::PostgreSql);
        assert_eq!(unclosed_block.overall_kind, SqlAccessKind::Unknown);
        assert!(unclosed_block.requires_ticket);

        let unclosed_after_select = analyze_sql("SELECT 1 /* unclosed", &DbEngineType::MySql);
        assert_eq!(unclosed_after_select.overall_kind, SqlAccessKind::Unknown);
        assert!(unclosed_after_select.requires_ticket);
    }

    #[test]
    fn test_rm3_sqlite_mutating_zero_arg_pragmas_classified_admin_and_readonly_allowlist() {
        for mutating in [
            "PRAGMA wal_checkpoint;",
            "PRAGMA main.wal_checkpoint;",
            "PRAGMA main.optimize;",
            "PRAGMA optimize;",
            "PRAGMA incremental_vacuum;",
            "PRAGMA shrink_memory;",
            "PRAGMA query_only(0);",
            "PRAGMA foreign_keys(0);",
        ] {
            let res = analyze_sql(mutating, &DbEngineType::Sqlite);
            assert_eq!(
                res.overall_kind,
                SqlAccessKind::AdminOrDcl,
                "expected AdminOrDcl for {mutating}"
            );
            assert!(res.requires_ticket, "expected requires_ticket for {mutating}");
        }

        for readonly in [
            "PRAGMA table_info('users');",
            "PRAGMA main.table_info('users');",
            "PRAGMA database_list;",
            "PRAGMA compile_options;",
            "PRAGMA table_list;",
            "PRAGMA query_only;",
            "PRAGMA journal_mode;",
            "PRAGMA page_count;",
        ] {
            let res = analyze_sql(readonly, &DbEngineType::Sqlite);
            assert_eq!(
                res.overall_kind,
                SqlAccessKind::ReadOnly,
                "expected ReadOnly for {readonly}"
            );
            assert!(!res.requires_ticket, "expected no ticket for {readonly}");
        }
    }

    #[test]
    fn test_four_category_policy_engine_matrix_and_guards() {
        let engine = DefaultSqlPolicyEngine;
        let mut dev_policy = ConnectionPolicy::default_for_env("conn-dev", "DEV");
        dev_policy.readonly_default = false;
        let mut prod_policy = ConnectionPolicy::default_for_env("conn-prod", "PROD");
        prod_policy.readonly_default = false;

        // 1. ReadSchema allowed & agent gets LIMIT injected
        let sel = engine.evaluate(
            "mysql",
            "SELECT id, name FROM users WHERE status = 1",
            CallerType::McpAgent,
            &dev_policy,
        );
        assert_eq!(sel.category, ActionCategory::ReadSchema);
        assert_eq!(sel.decision, Decision::Allow);
        assert_eq!(sel.rewritten_limit, Some(500));
        assert!(sel
            .normalized_sql
            .as_deref()
            .unwrap_or("")
            .to_ascii_uppercase()
            .contains("LIMIT 500"));

        // Existing LIMIT > max_rows is clamped
        let sel_big = engine.evaluate(
            "postgres",
            "SELECT * FROM orders LIMIT 5000",
            CallerType::McpAgent,
            &dev_policy,
        );
        assert_eq!(sel_big.rewritten_limit, Some(500));

        // 2. WriteDml with valid WHERE -> Ask
        let upd = engine.evaluate(
            "mysql",
            "UPDATE users SET name = 'bob' WHERE id = 42",
            CallerType::User,
            &dev_policy,
        );
        assert_eq!(upd.category, ActionCategory::WriteDml);
        assert_eq!(upd.decision, Decision::Ask);

        // 3. DdlAlter -> DEV Ask, PROD Deny
        let ddl_dev = engine.evaluate(
            "postgres",
            "ALTER TABLE users ADD COLUMN nickname TEXT",
            CallerType::User,
            &dev_policy,
        );
        assert_eq!(ddl_dev.category, ActionCategory::DdlAlter);
        assert_eq!(ddl_dev.decision, Decision::Ask);

        let ddl_prod = engine.evaluate(
            "postgres",
            "ALTER TABLE users ADD COLUMN nickname TEXT",
            CallerType::User,
            &prod_policy,
        );
        assert_eq!(ddl_prod.category, ActionCategory::DdlAlter);
        assert_eq!(ddl_prod.decision, Decision::Deny);

        // 4. DangerousAdminBulk: no WHERE, WHERE 1=1, col=col, DROP, TRUNCATE, INTO OUTFILE, COPY TO PROGRAM, stacked query
        for bad_sql in [
            "DELETE FROM users",
            "UPDATE users SET role = 'admin'",
            "UPDATE users SET role = 'admin' WHERE 1=1",
            "DELETE FROM users WHERE id = 5 OR TRUE",
            "DELETE FROM users WHERE id = id",
            "DROP TABLE users",
            "TRUNCATE TABLE audit_logs",
            "SELECT * FROM users INTO OUTFILE '/tmp/x.csv'",
            "COPY users TO PROGRAM 'sh -c id'",
            "SELECT 1; DELETE FROM users WHERE id = 1;",
            "SELECT 1 /*!50000 ; DROP TABLE users */",
            "EXEC xp_cmdshell 'whoami'",
        ] {
            let eval = engine.evaluate("mysql", bad_sql, CallerType::McpAgent, &dev_policy);
            assert_eq!(
                eval.category,
                ActionCategory::DangerousAdminBulk,
                "expected DangerousAdminBulk for: {bad_sql}"
            );
            assert_eq!(
                eval.decision,
                Decision::Deny,
                "expected Deny for: {bad_sql}"
            );
        }

        // 5. Hard invariant: even if someone sets agent_rules[3] = Allow on PROD, engine forces Deny
        let mut tampered_prod = prod_policy.clone();
        tampered_prod.agent_rules[ActionCategory::DangerousAdminBulk.as_index()] = Decision::Allow;
        let forced = engine.evaluate("postgres", "DROP TABLE orders", CallerType::McpAgent, &tampered_prod);
        assert_eq!(forced.decision, Decision::Deny);

        // 6. Fail-closed on unparseable SQL: McpAgent -> Deny, User -> Ask
        let unparseable = "SELECT ??? FROM %%% INVALID SYNTAX";
        let agent_fail = engine.evaluate("mysql", unparseable, CallerType::McpAgent, &dev_policy);
        assert_eq!(agent_fail.decision, Decision::Deny);
        let user_fail = engine.evaluate("mysql", unparseable, CallerType::User, &dev_policy);
        assert_eq!(user_fail.decision, Decision::Ask);

        // 7. Default readonly connection blocks agent DML even if agent_rules allows WriteDml
        let mut ro_policy = ConnectionPolicy::default_for_env("conn-ro", "DEV");
        assert!(ro_policy.readonly_default);
        ro_policy.agent_rules[ActionCategory::WriteDml.as_index()] = Decision::Allow;
        let ro_eval = engine.evaluate(
            "mysql",
            "INSERT INTO logs (msg) VALUES ('hi')",
            CallerType::McpAgent,
            &ro_policy,
        );
        assert_eq!(ro_eval.decision, Decision::Deny);

        // 8. Safe identifier quoting & whitelist enforcement
        let wl = vec!["users".to_string(), "orders".to_string()];
        assert_eq!(
            quote_safe_identifier("mysql", "users", Some(&wl)).unwrap(),
            "`users`"
        );
        assert!(quote_safe_identifier("mysql", "users; DROP TABLE users;--", Some(&wl)).is_err());
        assert!(quote_safe_identifier("mysql", "secret_table", Some(&wl)).is_err());

        // 9. Local column masking
        assert_eq!(
            mask_sensitive_column_value("mobile_phone", "13812345678").as_deref(),
            Some("138****5678")
        );
        assert_eq!(
            mask_sensitive_column_value("user_email", "alice@example.com").as_deref(),
            Some("al***@example.com")
        );

        // 10. Lexical scanner MUST NOT false-positive on string literals, comments, or non-adjacent words
        let safe_dml_literal = engine.evaluate(
            "mysql",
            "UPDATE settings SET val = 'global' WHERE id = 1",
            CallerType::User,
            &dev_policy,
        );
        assert_eq!(safe_dml_literal.category, ActionCategory::WriteDml);

        let safe_dml_col = engine.evaluate(
            "mysql",
            "UPDATE settings SET global = 1 WHERE id = 1",
            CallerType::User,
            &dev_policy,
        );
        assert_eq!(safe_dml_col.category, ActionCategory::WriteDml);

        for benign_select in [
            "SELECT 1 /* load data into outfile alter system */",
            "SELECT 'into outfile' AS note, 'xp_cmdshell' AS tag FROM users -- set global",
            "SELECT 'copy to program' AS msg FROM docs WHERE status = 'global'",
        ] {
            let res = engine.evaluate("mysql", benign_select, CallerType::McpAgent, &dev_policy);
            assert_eq!(
                res.category,
                ActionCategory::ReadSchema,
                "benign query must not false-positive: {benign_select}"
            );
            assert_eq!(res.decision, Decision::Allow);
        }

        // Real SET GLOBAL / ALTER SYSTEM / LOAD DATA still blocked as DangerousAdminBulk
        for real_admin in [
            "SET GLOBAL max_connections = 500",
            "SET @@GLOBAL.read_only = 0",
            "ALTER SYSTEM SET work_mem = '1GB'",
            "LOAD DATA INFILE '/etc/passwd' INTO TABLE users",
            "SELECT /*!50000 INTO OUTFILE '/tmp/pwn' */ 1",
        ] {
            let res = engine.evaluate("mysql", real_admin, CallerType::McpAgent, &dev_policy);
            assert_eq!(
                res.category,
                ActionCategory::DangerousAdminBulk,
                "real admin statement must be blocked: {real_admin}"
            );
            assert_eq!(res.decision, Decision::Deny);
        }

        // Oracle & DB2 limit rewrite support
        let ora_eval = engine.evaluate(
            "oracle",
            "SELECT id, name FROM users",
            CallerType::McpAgent,
            &dev_policy,
        );
        assert!(ora_eval
            .normalized_sql
            .as_deref()
            .unwrap()
            .contains("ROWNUM <= 500"));
    }
}
