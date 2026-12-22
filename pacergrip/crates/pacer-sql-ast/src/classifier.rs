use sqlparser::ast::{
    Expr, Function, Query, Select, SetExpr, Statement, TableFactor, TableWithJoins,
};

use pacer_core::DbEngineType;

use crate::guard::{is_tautology_expr, parse_single_statement, GuardError};
use crate::policy::ActionCategory;

/// Detailed AST classification result for a single SQL input.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClassificationResult {
    pub category: ActionCategory,
    pub reason: String,
    pub statement_type: String,
    pub parse_failed: bool,
    pub parsed_statement: Option<Statement>,
    pub normalized_sql: Option<String>,
}

/// Dangerous SQL function names that can read/write server files or execute OS commands.
const DANGEROUS_FUNCTIONS: &[&str] = &[
    "xp_cmdshell",
    "sp_configure",
    "sp_oacreate",
    "sp_oamethod",
    "load_file",
    "pg_read_file",
    "pg_read_binary_file",
    "pg_ls_dir",
    "pg_execute_server_program",
    "lo_import",
    "lo_export",
    "dblink",
    "dblink_exec",
    "openrowset",
    "opendatasource",
];

/// Classifies a SQL input into one of the four `ActionCategory` buckets using `sqlparser 0.53`.
/// Strictly fail-closed on parse errors, unclosed tokens, and multi-statement stacked queries.
pub fn classify_sql(dialect_name: &str, sql: &str) -> ClassificationResult {
    let engine = DbEngineType::from_str_loose(dialect_name);

    // Strip non-executable comments (preserving MySQL `/*!...*/` executable comments) and tokenize
    // outside string literals so comments/literals never trigger false positives.
    let (stripped, has_unclosed) = crate::strip_sql_comments_for_dialect(sql, &engine);
    if !has_unclosed {
        if let Some(reason) = scan_dangerous_lexical_patterns(&stripped, &engine) {
            return ClassificationResult {
                category: ActionCategory::DangerousAdminBulk,
                reason,
                statement_type: "DANGEROUS_PATTERN".to_string(),
                parse_failed: false,
                parsed_statement: None,
                normalized_sql: None,
            };
        }
    }

    match parse_single_statement(dialect_name, sql) {
        Ok((stmt, clean_body)) => {
            let (category, st_type, reason) = classify_statement(&stmt, &engine);
            ClassificationResult {
                category,
                reason,
                statement_type: st_type,
                parse_failed: false,
                parsed_statement: Some(stmt),
                normalized_sql: Some(clean_body),
            }
        }
        Err(GuardError::MultiStatement(count)) => ClassificationResult {
            category: ActionCategory::DangerousAdminBulk,
            reason: format!(
                "检测到多语句堆叠（共 {count} 条语句），已归类为高危管理/批量操作并拦截"
            ),
            statement_type: "MULTI_STATEMENT".to_string(),
            parse_failed: false,
            parsed_statement: None,
            normalized_sql: None,
        },
        Err(GuardError::EmptySql) => ClassificationResult {
            category: ActionCategory::DangerousAdminBulk,
            reason: "SQL 语句为空，无法执行".to_string(),
            statement_type: "EMPTY".to_string(),
            parse_failed: true,
            parsed_statement: None,
            normalized_sql: None,
        },
        Err(GuardError::UnclosedToken) => ClassificationResult {
            category: ActionCategory::DangerousAdminBulk,
            reason: "SQL 包含未闭合的字符串引号、标识符或块注释（Fail-Closed）".to_string(),
            statement_type: "UNCLOSED_TOKEN".to_string(),
            parse_failed: true,
            parsed_statement: None,
            normalized_sql: None,
        },
        Err(GuardError::ParseFailed(err)) => ClassificationResult {
            category: ActionCategory::DangerousAdminBulk,
            reason: format!("方言专有或语法异常 SQL 无法完成 AST 解析（Fail-Closed）: {err}"),
            statement_type: "UNPARSEABLE".to_string(),
            parse_failed: true,
            parsed_statement: None,
            normalized_sql: None,
        },
        Err(GuardError::InvalidIdentifier(err)) => ClassificationResult {
            category: ActionCategory::DangerousAdminBulk,
            reason: err,
            statement_type: "INVALID_IDENTIFIER".to_string(),
            parse_failed: true,
            parsed_statement: None,
            normalized_sql: None,
        },
    }
}

#[derive(Debug, PartialEq, Eq)]
enum LexToken {
    Word(String),
    Punct(char),
    StringLit,
}

/// Tokenizes comment-stripped SQL while treating single-quoted and PostgreSQL dollar-quoted
/// literals as opaque `StringLit` tokens so string contents never match SQL keywords.
fn tokenize_sql_without_literals(clean_sql: &str, engine: &DbEngineType) -> Vec<LexToken> {
    let bytes = clean_sql.as_bytes();
    let len = bytes.len();
    let mut i = 0usize;
    let mut tokens = Vec::new();
    let supports_backslash_escape = matches!(
        engine,
        DbEngineType::MySql
            | DbEngineType::MariaDb
            | DbEngineType::TiDb
            | DbEngineType::OceanBase
            | DbEngineType::ClickHouse
    );
    let supports_dollar_quotes = matches!(
        engine,
        DbEngineType::PostgreSql | DbEngineType::OpenGauss | DbEngineType::Kingbase
    );

    while i < len {
        let b = bytes[i];
        if b.is_ascii_whitespace() {
            i += 1;
            continue;
        }
        // Single-quoted string literal: skip contents completely.
        if b == b'\'' {
            i += 1;
            while i < len {
                if supports_backslash_escape && bytes[i] == b'\\' && i + 1 < len {
                    i += 2;
                    continue;
                }
                if bytes[i] == b'\'' {
                    if i + 1 < len && bytes[i + 1] == b'\'' {
                        i += 2;
                        continue;
                    }
                    i += 1;
                    break;
                }
                i += 1;
            }
            tokens.push(LexToken::StringLit);
            continue;
        }
        // PostgreSQL dollar-quoted string literal ($tag$...$tag$).
        if supports_dollar_quotes && b == b'$' {
            if let Some(tag_len) = match_dollar_tag(&bytes[i..]) {
                let tag = &bytes[i..i + tag_len];
                i += tag_len;
                while i + tag_len <= len {
                    if &bytes[i..i + tag_len] == tag {
                        i += tag_len;
                        break;
                    }
                    i += 1;
                }
                tokens.push(LexToken::StringLit);
                continue;
            }
        }
        // Quoted identifiers (`ident`, "ident", [ident]) -> extract inner word as identifier token.
        if b == b'`' || b == b'"' || b == b'[' {
            let close = if b == b'[' { b']' } else { b };
            i += 1;
            let start = i;
            while i < len {
                if bytes[i] == close {
                    if close != b']' && i + 1 < len && bytes[i + 1] == close {
                        i += 2;
                        continue;
                    }
                    break;
                }
                i += 1;
            }
            let ident = String::from_utf8_lossy(&bytes[start..i]).to_ascii_uppercase();
            if i < len && bytes[i] == close {
                i += 1;
            }
            if !ident.is_empty() {
                tokens.push(LexToken::Word(ident));
            }
            continue;
        }
        // Bare word / keyword / identifier (ASCII letters, digits, `_`).
        if b.is_ascii_alphabetic() || b == b'_' {
            let start = i;
            i += 1;
            while i < len && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'_') {
                i += 1;
            }
            let word = String::from_utf8_lossy(&bytes[start..i]).to_ascii_uppercase();
            tokens.push(LexToken::Word(word));
            continue;
        }
        if b.is_ascii_digit() {
            let start = i;
            i += 1;
            while i < len && (bytes[i].is_ascii_alphanumeric() || bytes[i] == b'.') {
                i += 1;
            }
            let word = String::from_utf8_lossy(&bytes[start..i]).to_ascii_uppercase();
            tokens.push(LexToken::Word(word));
            continue;
        }
        // Punctuation / operator byte
        if b.is_ascii() {
            tokens.push(LexToken::Punct(b as char));
            i += 1;
        } else {
            // Advance over non-ASCII UTF-8 char
            let ch_len = clean_sql[i..].chars().next().map_or(1, char::len_utf8);
            i += ch_len;
        }
    }
    tokens
}

fn match_dollar_tag(slice: &[u8]) -> Option<usize> {
    if slice.first() != Some(&b'$') {
        return None;
    }
    for (idx, &b) in slice.iter().enumerate().skip(1) {
        if b == b'$' {
            return Some(idx + 1);
        }
        if !(b.is_ascii_alphanumeric() || b == b'_') {
            return None;
        }
    }
    None
}

fn is_word(tok: Option<&LexToken>, expected: &str) -> bool {
    matches!(tok, Some(LexToken::Word(w)) if w == expected)
}

fn scan_dangerous_lexical_patterns(clean_sql: &str, engine: &DbEngineType) -> Option<String> {
    let tokens = tokenize_sql_without_literals(clean_sql, engine);
    if tokens.is_empty() {
        return None;
    }

    // Check every semicolon-delimited statement segment using contiguous grammatical token sequences.
    for seg in tokens.split(|t| matches!(t, LexToken::Punct(';'))) {
        if seg.is_empty() {
            continue;
        }

        // 1. OS command stored procedure anywhere outside string literals & comments.
        if seg.iter().any(|t| is_word(Some(t), "XP_CMDSHELL")) {
            return Some("检测到 xp_cmdshell 系统命令执行调用，已拦截".to_string());
        }

        // 2. Contiguous `INTO OUTFILE` / `INTO DUMPFILE`.
        for win in seg.windows(2) {
            if is_word(Some(&win[0]), "INTO")
                && (is_word(Some(&win[1]), "OUTFILE") || is_word(Some(&win[1]), "DUMPFILE"))
            {
                return Some(
                    "检测到 SELECT ... INTO OUTFILE/DUMPFILE 服务端写文件操作，已拦截".to_string(),
                );
            }
        }

        // 3. `COPY ... TO PROGRAM` / `COPY ... FROM PROGRAM`.
        if is_word(seg.first(), "COPY") {
            for win in seg.windows(2) {
                if (is_word(Some(&win[0]), "TO") || is_word(Some(&win[0]), "FROM"))
                    && is_word(Some(&win[1]), "PROGRAM")
                {
                    return Some(
                        "检测到 COPY ... TO/FROM PROGRAM 服务端进程执行操作，已拦截".to_string(),
                    );
                }
            }
        }

        // 4. Statement-leading `LOAD DATA` (e.g., MySQL `LOAD DATA [LOCAL] INFILE`).
        if is_word(seg.first(), "LOAD") && is_word(seg.get(1), "DATA") {
            return Some("检测到 LOAD DATA 文件导入操作，归类为高危管理操作".to_string());
        }

        // 5. Statement-leading `SET GLOBAL` / `SET PERSIST` / `SET @@GLOBAL...`
        //    (does NOT false-positive on `UPDATE settings SET val = 'global'` or `SET global = 1`).
        if is_word(seg.first(), "SET") {
            let is_global_kw = is_word(seg.get(1), "GLOBAL")
                || is_word(seg.get(1), "PERSIST")
                || is_word(seg.get(1), "PERSIST_ONLY");
            let is_at_at_global = matches!(seg.get(1), Some(LexToken::Punct('@')))
                && matches!(seg.get(2), Some(LexToken::Punct('@')))
                && (is_word(seg.get(3), "GLOBAL")
                    || is_word(seg.get(3), "PERSIST")
                    || is_word(seg.get(3), "PERSIST_ONLY"));
            if is_global_kw || is_at_at_global {
                return Some("检测到 SET GLOBAL 全局参数修改操作，归类为高危管理操作".to_string());
            }
        }

        // 6. Statement-leading `ALTER SYSTEM`.
        if is_word(seg.first(), "ALTER") && is_word(seg.get(1), "SYSTEM") {
            return Some("检测到 ALTER SYSTEM 系统配置变更，归类为高危管理操作".to_string());
        }
    }

    None
}

fn classify_statement(
    stmt: &Statement,
    _engine: &DbEngineType,
) -> (ActionCategory, String, String) {
    if let Some(dangerous_fn) = find_dangerous_function_in_stmt(stmt) {
        return (
            ActionCategory::DangerousAdminBulk,
            "DANGEROUS_FUNC".to_string(),
            format!("检测到高危文件/命令函数调用 `{dangerous_fn}`，归类为高危管理操作"),
        );
    }

    match stmt {
        Statement::Query(query) => classify_query(query),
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
                            Some(Expr::Value(sqlparser::ast::Value::Boolean(false)))
                        )
                })
            });
            let is_analyze = *analyze || pg_analyze;
            let (inner_cat, inner_type, inner_reason) =
                classify_statement(statement.as_ref(), _engine);
            if inner_cat != ActionCategory::ReadSchema {
                let prefix = if is_analyze {
                    "EXPLAIN ANALYZE 包含写/管理语句并会真实执行"
                } else {
                    "EXPLAIN 包裹非只读语句"
                };
                return (
                    if is_analyze {
                        ActionCategory::DangerousAdminBulk
                    } else {
                        inner_cat
                    },
                    format!("EXPLAIN_{inner_type}"),
                    format!("{prefix}: {inner_reason}"),
                );
            }
            (
                ActionCategory::ReadSchema,
                if is_analyze {
                    "EXPLAIN_ANALYZE".to_string()
                } else {
                    "EXPLAIN".to_string()
                },
                "单条只读执行计划分析".to_string(),
            )
        }
        Statement::ExplainTable { .. } => (
            ActionCategory::ReadSchema,
            "DESCRIBE".to_string(),
            "表结构查看（DESCRIBE / EXPLAIN TABLE）".to_string(),
        ),
        Statement::ShowTables { .. }
        | Statement::ShowColumns { .. }
        | Statement::ShowCreate { .. }
        | Statement::ShowVariable { .. }
        | Statement::ShowVariables { .. }
        | Statement::ShowStatus { .. }
        | Statement::ShowFunctions { .. }
        | Statement::ShowDatabases { .. }
        | Statement::ShowSchemas { .. } => (
            ActionCategory::ReadSchema,
            "SHOW".to_string(),
            "只读元信息查询（SHOW）".to_string(),
        ),
        Statement::Insert(_) => (
            ActionCategory::WriteDml,
            "INSERT".to_string(),
            "数据写入操作（INSERT）".to_string(),
        ),
        Statement::Merge { .. } => (
            ActionCategory::WriteDml,
            "MERGE".to_string(),
            "数据合并写入操作（MERGE）".to_string(),
        ),
        Statement::Update { selection, .. } => match selection {
            None => (
                ActionCategory::DangerousAdminBulk,
                "UPDATE_NO_WHERE".to_string(),
                "UPDATE 缺少 WHERE 条件，可能覆盖整张数据表".to_string(),
            ),
            Some(expr) if is_tautology_expr(expr) => (
                ActionCategory::DangerousAdminBulk,
                "UPDATE_TAUTOLOGY_WHERE".to_string(),
                "UPDATE 的 WHERE 条件为恒真表达式（如 1=1 / TRUE / col=col），等同全表修改"
                    .to_string(),
            ),
            Some(_) => (
                ActionCategory::WriteDml,
                "UPDATE".to_string(),
                "带有效 WHERE 条件的数据更新操作（UPDATE）".to_string(),
            ),
        },
        Statement::Delete(del) => match &del.selection {
            None => (
                ActionCategory::DangerousAdminBulk,
                "DELETE_NO_WHERE".to_string(),
                "DELETE 缺少 WHERE 条件，可能清空整张数据表".to_string(),
            ),
            Some(expr) if is_tautology_expr(expr) => (
                ActionCategory::DangerousAdminBulk,
                "DELETE_TAUTOLOGY_WHERE".to_string(),
                "DELETE 的 WHERE 条件为恒真表达式（如 1=1 / TRUE / col=col），等同全表清空"
                    .to_string(),
            ),
            Some(_) => (
                ActionCategory::WriteDml,
                "DELETE".to_string(),
                "带有效 WHERE 条件的数据删除操作（DELETE）".to_string(),
            ),
        },
        Statement::CreateTable(_)
        | Statement::CreateIndex(_)
        | Statement::CreateView { .. }
        | Statement::CreateDatabase { .. }
        | Statement::CreateSchema { .. }
        | Statement::CreateFunction(_)
        | Statement::CreateProcedure { .. }
        | Statement::CreateTrigger { .. }
        | Statement::AlterTable { .. }
        | Statement::AlterIndex { .. }
        | Statement::AlterView { .. }
        | Statement::Comment { .. } => (
            ActionCategory::DdlAlter,
            "DDL_ALTER".to_string(),
            "结构定义或变更操作（CREATE / ALTER / COMMENT）".to_string(),
        ),
        Statement::Drop { .. } => (
            ActionCategory::DangerousAdminBulk,
            "DROP".to_string(),
            "毁灭性对象删除操作（DROP），默认硬拦截".to_string(),
        ),
        Statement::Truncate { .. } => (
            ActionCategory::DangerousAdminBulk,
            "TRUNCATE".to_string(),
            "不可回滚的整表截断操作（TRUNCATE），默认硬拦截".to_string(),
        ),
        Statement::Grant { .. } | Statement::Revoke { .. } | Statement::CreateRole { .. } => (
            ActionCategory::DangerousAdminBulk,
            "DCL".to_string(),
            "权限变更操作（GRANT / REVOKE / ROLE），默认硬拦截".to_string(),
        ),
        Statement::SetVariable { .. }
        | Statement::Copy { .. }
        | Statement::AttachDatabase { .. }
        | Statement::AttachDuckDBDatabase { .. }
        | Statement::DetachDuckDBDatabase { .. }
        | Statement::Load { .. }
        | Statement::Unload { .. }
        | Statement::Call(_)
        | Statement::Execute { .. }
        | Statement::Kill { .. } => (
            ActionCategory::DangerousAdminBulk,
            "ADMIN_EXEC".to_string(),
            "高危管理、文件导出或存储过程执行指令，默认硬拦截".to_string(),
        ),
        Statement::Pragma { name, value, is_eq } => {
            let pname = name
                .to_string()
                .rsplit('.')
                .next()
                .unwrap_or("")
                .trim_matches(|c: char| matches!(c, '"' | '`' | '[' | ']' | '\''))
                .to_ascii_lowercase();
            let is_ro = !*is_eq
                && (matches!(
                    pname.as_str(),
                    "table_info"
                        | "table_xinfo"
                        | "index_list"
                        | "index_info"
                        | "index_xinfo"
                        | "foreign_key_list"
                        | "database_list"
                        | "table_list"
                        | "pragma_list"
                ) || (value.is_none()
                    && matches!(
                        pname.as_str(),
                        "encoding" | "journal_mode" | "foreign_keys" | "query_only" | "page_count"
                    )));
            if is_ro {
                (
                    ActionCategory::ReadSchema,
                    "PRAGMA_READ".to_string(),
                    "SQLite 只读元信息 PRAGMA 查询".to_string(),
                )
            } else {
                (
                    ActionCategory::DangerousAdminBulk,
                    "PRAGMA_ADMIN".to_string(),
                    "修改数据库运行参数的 PRAGMA 指令，默认硬拦截".to_string(),
                )
            }
        }
        other => {
            let head = format!("{other:?}").to_ascii_uppercase();
            if head.starts_with("RENAME") || head.starts_with("ALTER") || head.starts_with("CREATE") {
                (
                    ActionCategory::DdlAlter,
                    "DDL_ALTER".to_string(),
                    "结构变更语句（CREATE / ALTER / RENAME）".to_string(),
                )
            } else if head.starts_with("SHOW") || head.starts_with("DESCRIBE") {
                (
                    ActionCategory::ReadSchema,
                    "SHOW".to_string(),
                    "只读元信息查询".to_string(),
                )
            } else {
                (
                    ActionCategory::DangerousAdminBulk,
                    "UNKNOWN_STMT".to_string(),
                    "未纳入只读白名单的 SQL 语句，按安全优先策略拦截".to_string(),
                )
            }
        }
    }
}

fn classify_query(query: &Query) -> (ActionCategory, String, String) {
    if let Some(ref with_clause) = query.with {
        for cte in &with_clause.cte_tables {
            let (cat, ty, reason) = classify_query(&cte.query);
            if cat != ActionCategory::ReadSchema {
                return (cat, ty, format!("CTE 内部包含写/高危操作: {reason}"));
            }
        }
    }
    classify_set_expr(query.body.as_ref())
}

fn classify_set_expr(body: &SetExpr) -> (ActionCategory, String, String) {
    match body {
        SetExpr::Select(sel) => {
            if sel.into.is_some() {
                return (
                    ActionCategory::DangerousAdminBulk,
                    "SELECT_INTO".to_string(),
                    "SELECT INTO 会创建新表或导出数据，归类为高危/写入操作".to_string(),
                );
            }
            (
                ActionCategory::ReadSchema,
                "SELECT".to_string(),
                "单条只读 SELECT 查询".to_string(),
            )
        }
        SetExpr::Insert(stmt) | SetExpr::Update(stmt) => {
            classify_statement(stmt, &DbEngineType::PostgreSql)
        }
        SetExpr::Query(inner) => classify_query(inner),
        SetExpr::SetOperation { left, right, .. } => {
            let l = classify_set_expr(left);
            if l.0 != ActionCategory::ReadSchema {
                return l;
            }
            classify_set_expr(right)
        }
        _ => (
            ActionCategory::ReadSchema,
            "SELECT".to_string(),
            "单条只读查询".to_string(),
        ),
    }
}

fn find_dangerous_function_in_stmt(stmt: &Statement) -> Option<String> {
    match stmt {
        Statement::Query(q) => find_dangerous_fn_in_query(q),
        Statement::Explain { statement, .. } => find_dangerous_function_in_stmt(statement),
        Statement::Update {
            selection,
            assignments,
            ..
        } => {
            if let Some(e) = selection {
                if let Some(f) = find_dangerous_fn_in_expr(e) {
                    return Some(f);
                }
            }
            for a in assignments {
                if let Some(f) = find_dangerous_fn_in_expr(&a.value) {
                    return Some(f);
                }
            }
            None
        }
        Statement::Delete(del) => del
            .selection
            .as_ref()
            .and_then(find_dangerous_fn_in_expr),
        Statement::Call(func) => check_func_name(func),
        _ => None,
    }
}

fn find_dangerous_fn_in_query(q: &Query) -> Option<String> {
    if let Some(ref w) = q.with {
        for cte in &w.cte_tables {
            if let Some(f) = find_dangerous_fn_in_query(&cte.query) {
                return Some(f);
            }
        }
    }
    find_dangerous_fn_in_set_expr(q.body.as_ref())
}

fn find_dangerous_fn_in_set_expr(body: &SetExpr) -> Option<String> {
    match body {
        SetExpr::Select(sel) => find_dangerous_fn_in_select(sel),
        SetExpr::Query(inner) => find_dangerous_fn_in_query(inner),
        SetExpr::SetOperation { left, right, .. } => {
            find_dangerous_fn_in_set_expr(left).or_else(|| find_dangerous_fn_in_set_expr(right))
        }
        SetExpr::Insert(s) | SetExpr::Update(s) => {
            find_dangerous_function_in_stmt(s)
        }
        _ => None,
    }
}

fn find_dangerous_fn_in_select(sel: &Select) -> Option<String> {
    for item in &sel.projection {
        match item {
            sqlparser::ast::SelectItem::UnnamedExpr(e)
            | sqlparser::ast::SelectItem::ExprWithAlias { expr: e, .. } => {
                if let Some(f) = find_dangerous_fn_in_expr(e) {
                    return Some(f);
                }
            }
            _ => {}
        }
    }
    if let Some(ref e) = sel.selection {
        if let Some(f) = find_dangerous_fn_in_expr(e) {
            return Some(f);
        }
    }
    if let Some(ref e) = sel.having {
        if let Some(f) = find_dangerous_fn_in_expr(e) {
            return Some(f);
        }
    }
    for twj in &sel.from {
        if let Some(f) = find_dangerous_fn_in_twj(twj) {
            return Some(f);
        }
    }
    None
}

fn find_dangerous_fn_in_twj(twj: &TableWithJoins) -> Option<String> {
    if let Some(f) = find_dangerous_fn_in_table_factor(&twj.relation) {
        return Some(f);
    }
    for j in &twj.joins {
        if let Some(f) = find_dangerous_fn_in_table_factor(&j.relation) {
            return Some(f);
        }
    }
    None
}

fn find_dangerous_fn_in_table_factor(tf: &TableFactor) -> Option<String> {
    match tf {
        TableFactor::Derived { subquery, .. } => find_dangerous_fn_in_query(subquery),
        TableFactor::Table { name, .. } => {
            let full = name.to_string().to_ascii_lowercase();
            let last = full.rsplit('.').next().unwrap_or(&full);
            if DANGEROUS_FUNCTIONS.contains(&last) {
                return Some(last.to_string());
            }
            None
        }
        _ => None,
    }
}

fn check_func_name(func: &Function) -> Option<String> {
    let raw = func.name.to_string().to_ascii_lowercase();
    let last = raw
        .rsplit('.')
        .next()
        .unwrap_or(&raw)
        .trim_matches(|c: char| matches!(c, '"' | '`' | '[' | ']'));
    if DANGEROUS_FUNCTIONS.contains(&last) {
        return Some(last.to_string());
    }
    None
}

fn find_dangerous_fn_in_expr(expr: &Expr) -> Option<String> {
    match expr {
        Expr::Function(func) => {
            if let Some(hit) = check_func_name(func) {
                return Some(hit);
            }
            if let sqlparser::ast::FunctionArguments::List(ref list) = func.args {
                for arg in &list.args {
                    if let sqlparser::ast::FunctionArg::Unnamed(
                        sqlparser::ast::FunctionArgExpr::Expr(e),
                    )
                    | sqlparser::ast::FunctionArg::Named {
                        arg: sqlparser::ast::FunctionArgExpr::Expr(e),
                        ..
                    } = arg
                    {
                        if let Some(hit) = find_dangerous_fn_in_expr(e) {
                            return Some(hit);
                        }
                    }
                }
            }
            None
        }
        Expr::Nested(inner) | Expr::UnaryOp { expr: inner, .. } => find_dangerous_fn_in_expr(inner),
        Expr::BinaryOp { left, right, .. } => {
            find_dangerous_fn_in_expr(left).or_else(|| find_dangerous_fn_in_expr(right))
        }
        Expr::Subquery(q) | Expr::Exists { subquery: q, .. } => find_dangerous_fn_in_query(q),
        Expr::InSubquery { expr, subquery, .. } => {
            find_dangerous_fn_in_expr(expr).or_else(|| find_dangerous_fn_in_query(subquery))
        }
        Expr::Case {
            operand,
            conditions,
            results,
            else_result,
        } => {
            if let Some(op) = operand {
                if let Some(hit) = find_dangerous_fn_in_expr(op) {
                    return Some(hit);
                }
            }
            for cond in conditions {
                if let Some(hit) = find_dangerous_fn_in_expr(cond) {
                    return Some(hit);
                }
            }
            for res in results {
                if let Some(hit) = find_dangerous_fn_in_expr(res) {
                    return Some(hit);
                }
            }
            else_result
                .as_deref()
                .and_then(find_dangerous_fn_in_expr)
        }
        _ => None,
    }
}
