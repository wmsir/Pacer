package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLBooleanExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.statement.*;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlPrimaryKey;
import com.alibaba.druid.sql.dialect.mysql.ast.MySqlUnique;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.wmdb.model.SqlAuditRule;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 可配置 SQL 审核规则引擎（F1）
 * <p>
 * 基于 Alibaba Druid AST 抽象语法树与精准规则检测，逐条评估当前实例/环境下已启用的内置及自定义规则，
 * 返回结构化的中文违规报告与明确修改建议（U6）。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlAuditRuleEngine {

    private static final Pattern PAT_SELECT_STAR = Pattern.compile("(?i)\\bSELECT\\s+(?:DISTINCT\\s+)?(?:[\\w`\"$]+\\.)?\\*");
    private static final Pattern PAT_GRANT_REVOKE = Pattern.compile("(?i)^\\s*(?:GRANT|REVOKE|CREATE\\s+USER|ALTER\\s+USER|DROP\\s+USER|SET\\s+PASSWORD)\\b");
    private static final Pattern PAT_TRIGGER_PROC = Pattern.compile("(?i)^\\s*CREATE\\s+(?:DEFINER\\s*=\\s*\\S+\\s+)?(?:OR\\s+REPLACE\\s+)?(?:TRIGGER|PROCEDURE|FUNCTION)\\b");
    private static final Pattern PAT_VIEW = Pattern.compile("(?i)^\\s*CREATE\\s+(?:OR\\s+REPLACE\\s+)?(?:ALGORITHM\\s*=\\s*\\w+\\s+)?VIEW\\b");
    private static final Pattern PAT_OUTFILE_LOAD = Pattern.compile("(?i)\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b|\\bLOAD\\s+DATA\\b");
    private static final Pattern PAT_LEADING_LIKE = Pattern.compile("(?i)\\bLIKE\\s+'%");
    private static final Pattern PAT_ORDER_BY_RAND = Pattern.compile("(?i)\\bORDER\\s+BY\\s+RAND\\s*\\(");
    private static final Pattern PAT_NOT_IN = Pattern.compile("(?i)\\bNOT\\s+IN\\s*\\(");
    private static final Pattern PAT_OR_WHERE = Pattern.compile("(?i)\\bWHERE\\b[^;]*\\bOR\\b");
    private static final Pattern PAT_ALTER_DROP_COL = Pattern.compile("(?i)\\bALTER\\s+TABLE\\b[^;]*\\bDROP\\s+(?:COLUMN\\s+)?[`\"\\w]+");
    private static final Pattern PAT_ALTER_MODIFY_COL = Pattern.compile("(?i)\\bALTER\\s+TABLE\\b[^;]*\\b(?:MODIFY|CHANGE)\\s+(?:COLUMN\\s+)?");
    private static final Pattern PAT_ALTER_ADD_INDEX = Pattern.compile("(?i)(?:\\bALTER\\s+TABLE\\b[^;]*\\bADD\\s+(?:UNIQUE\\s+|FULLTEXT\\s+)?(?:INDEX|KEY)\\b|\\bCREATE\\s+(?:UNIQUE\\s+)?INDEX\\b)");
    private static final Pattern PAT_VARCHAR_LEN = Pattern.compile("(?i)\\bVARCHAR2?\\s*\\(\\s*(\\d+)\\s*\\)");
    private static final Pattern PAT_WHERE_TRUE_REGEX = Pattern.compile("(?i)\\b(?:WHERE|OR)\\s+(?:1\\s*=\\s*1|TRUE|'1'\\s*=\\s*'1')");

    private final SqlAuditRuleService ruleService;

    /**
     * 使用当前租户配置的有效规则评估 SQL 脚本。
     */
    public AuditReport evaluate(String sqlText, String dbType, String env) {
        List<SqlAuditRule> rules = ruleService.listEffectiveRules(dbType, env);
        return evaluateWithRules(sqlText, dbType, rules);
    }

    /**
     * 纯函数式评估入口（便于单测与离线预检）。
     */
    public AuditReport evaluateWithRules(String sqlText, String dbType, List<SqlAuditRule> activeRules) {
        if (sqlText == null || sqlText.trim().isEmpty()) {
            return AuditReport.builder()
                    .passed(true)
                    .totalStatements(0)
                    .evaluatedRules(activeRules != null ? activeRules.size() : 0)
                    .blockCount(0)
                    .warnCount(0)
                    .infoCount(0)
                    .violations(Collections.emptyList())
                    .build();
        }
        List<SqlAuditRule> rules = activeRules != null ? activeRules : Collections.emptyList();
        Map<String, SqlAuditRule> builtInMap = new LinkedHashMap<>();
        List<SqlAuditRule> customRules = new ArrayList<>();
        for (SqlAuditRule r : rules) {
            if (r == null || (r.getEnabled() != null && r.getEnabled() == 0)) continue;
            if ("CUSTOM".equalsIgnoreCase(r.getCategory()) || Integer.valueOf(0).equals(r.getBuiltIn())) {
                customRules.add(r);
            } else if (r.getRuleCode() != null) {
                builtInMap.put(r.getRuleCode().toUpperCase(Locale.ROOT), r);
            }
        }

        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(sqlText, druidType);
        } catch (Exception e) {
            RuleViolation syntaxErr = RuleViolation.builder()
                    .ruleCode("SQL_SYNTAX_ERROR")
                    .ruleName("SQL 语法解析失败")
                    .category("DDL")
                    .severity("BLOCK")
                    .statementIndex(1)
                    .sqlSnippet(snippet(sqlText))
                    .message("SQL 语法存在错误，无法通过审核解析：" + (e.getMessage() != null ? e.getMessage() : "未知语法错误"))
                    .fixSuggestion("请检查关键字拼写、括号配对、引号闭合及目标数据库方言语法。")
                    .build();
            return AuditReport.builder()
                    .passed(false)
                    .totalStatements(1)
                    .evaluatedRules(rules.size())
                    .blockCount(1)
                    .warnCount(0)
                    .infoCount(0)
                    .violations(List.of(syntaxErr))
                    .build();
        }

        List<RuleViolation> violations = new ArrayList<>();
        int idx = 0;
        for (SQLStatement stmt : statements) {
            idx++;
            String stmtSql = SQLUtils.toSQLString(stmt, druidType).trim();
            evaluateStatement(stmt, stmtSql, idx, builtInMap, customRules, violations);
        }

        int blockCount = 0;
        int warnCount = 0;
        int infoCount = 0;
        for (RuleViolation v : violations) {
            if ("BLOCK".equalsIgnoreCase(v.getSeverity())) blockCount++;
            else if ("WARN".equalsIgnoreCase(v.getSeverity())) warnCount++;
            else infoCount++;
        }

        return AuditReport.builder()
                .passed(blockCount == 0)
                .totalStatements(statements.size())
                .evaluatedRules(rules.size())
                .blockCount(blockCount)
                .warnCount(warnCount)
                .infoCount(infoCount)
                .violations(violations)
                .build();
    }

    /**
     * 生成阻断报错时的清晰中文说明文本。
     */
    public static String formatBlockingMessage(AuditReport report) {
        if (report == null || report.getViolations() == null || report.getViolations().isEmpty()) {
            return "SQL 未通过审核规则校验";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("SQL 未通过审核规则校验（共拦截 ").append(report.getBlockCount()).append(" 项）：");
        int shown = 0;
        for (RuleViolation v : report.getViolations()) {
            if (!"BLOCK".equalsIgnoreCase(v.getSeverity())) continue;
            shown++;
            if (shown > 5) {
                sb.append(" ... 其余 ").append(report.getBlockCount() - 5).append(" 项请点击【SQL 规则库预检】查看完整报告。");
                break;
            }
            sb.append("\n[").append(shown).append("] 第 ").append(v.getStatementIndex()).append(" 条语句触发【")
                    .append(v.getRuleName()).append("】(").append(v.getRuleCode()).append(")：")
                    .append(v.getMessage());
            if (v.getFixSuggestion() != null && !v.getFixSuggestion().isBlank()) {
                sb.append(" 建议：").append(v.getFixSuggestion());
            }
        }
        return sb.toString();
    }

    private void evaluateStatement(SQLStatement stmt, String stmtSql, int stmtIndex,
                                   Map<String, SqlAuditRule> rules, List<SqlAuditRule> customRules,
                                   List<RuleViolation> out) {
        // 1. Security / global regex rules
        if (rules.containsKey("SEC_FORBID_GRANT_REVOKE") && PAT_GRANT_REVOKE.matcher(stmtSql).find()) {
            addViolation(out, rules.get("SEC_FORBID_GRANT_REVOKE"), stmtIndex, stmtSql,
                    "检测到权限变更或账号管理语句（GRANT/REVOKE/USER），不允许通过变更工单直接执行。");
        }
        if (rules.containsKey("SEC_FORBID_OUTFILE_LOAD") && PAT_OUTFILE_LOAD.matcher(stmtSql).find()) {
            addViolation(out, rules.get("SEC_FORBID_OUTFILE_LOAD"), stmtIndex, stmtSql,
                    "检测到 INTO OUTFILE / DUMPFILE / LOAD DATA 文件读写语句，存在安全风险。");
        }
        if (rules.containsKey("DDL_FORBID_TRIGGER_PROC") && PAT_TRIGGER_PROC.matcher(stmtSql).find()) {
            addViolation(out, rules.get("DDL_FORBID_TRIGGER_PROC"), stmtIndex, stmtSql,
                    "检测到创建触发器、存储过程或自定义函数语句。");
        }
        if (rules.containsKey("DDL_FORBID_VIEW") && PAT_VIEW.matcher(stmtSql).find()) {
            addViolation(out, rules.get("DDL_FORBID_VIEW"), stmtIndex, stmtSql,
                    "检测到 CREATE VIEW 语句，核心业务库不建议使用视图封装复杂查询。");
        }

        // 2. DROP / TRUNCATE
        if (stmt instanceof SQLDropDatabaseStatement) {
            if (rules.containsKey("DDL_FORBID_DROP_DATABASE")) {
                addViolation(out, rules.get("DDL_FORBID_DROP_DATABASE"), stmtIndex, stmtSql,
                        "严禁执行 DROP DATABASE / DROP SCHEMA 删除整个数据库。");
            }
        }
        if (stmt instanceof SQLDropTableStatement) {
            if (rules.containsKey("DDL_FORBID_DROP_TABLE")) {
                addViolation(out, rules.get("DDL_FORBID_DROP_TABLE"), stmtIndex, stmtSql,
                        "生产环境禁止直接 DROP TABLE，请改用 RENAME TABLE 归档或联系 DBA。");
            }
        }
        if (stmt instanceof SQLTruncateStatement) {
            if (rules.containsKey("DDL_FORBID_TRUNCATE")) {
                addViolation(out, rules.get("DDL_FORBID_TRUNCATE"), stmtIndex, stmtSql,
                        "生产环境禁止 TRUNCATE TABLE，清空表无法生成行级回滚脚本。");
            }
        }

        // 3. UPDATE
        if (stmt instanceof SQLUpdateStatement upd) {
            if (upd.getWhere() == null) {
                if (rules.containsKey("DML_NO_WHERE")) {
                    addViolation(out, rules.get("DML_NO_WHERE"), stmtIndex, stmtSql,
                            "UPDATE 语句缺少 WHERE 条件，将更新整张表的所有记录。");
                }
            } else {
                if (rules.containsKey("DML_WHERE_ALWAYS_TRUE") && isAlwaysTrueWhere(upd.getWhere(), stmtSql)) {
                    addViolation(out, rules.get("DML_WHERE_ALWAYS_TRUE"), stmtIndex, stmtSql,
                            "UPDATE 的 WHERE 条件为恒真表达式（如 1=1 / OR 1=1），等效于全表更新。");
                }
                checkWherePerformance(stmtSql, stmtIndex, rules, out);
            }
            if (rules.containsKey("DML_FORBID_UPDATE_ORDER_LIMIT") && upd instanceof MySqlUpdateStatement myUpd) {
                if (myUpd.getLimit() != null && myUpd.getOrderBy() == null) {
                    addViolation(out, rules.get("DML_FORBID_UPDATE_ORDER_LIMIT"), stmtIndex, stmtSql,
                            "UPDATE 使用了 LIMIT 但未指定 ORDER BY，可能导致主从数据不一致。");
                }
            }
            if (rules.containsKey("DML_DELETE_MULTI_TABLE") && upd.getTableSource() instanceof SQLJoinTableSource) {
                addViolation(out, rules.get("DML_DELETE_MULTI_TABLE"), stmtIndex, stmtSql,
                        "检测到多表 JOIN 关联 UPDATE 语句，高并发场景易引发锁表或死锁。");
            }
        }

        // 4. DELETE
        if (stmt instanceof SQLDeleteStatement del) {
            if (del.getWhere() == null) {
                if (rules.containsKey("DML_NO_WHERE")) {
                    addViolation(out, rules.get("DML_NO_WHERE"), stmtIndex, stmtSql,
                            "DELETE 语句缺少 WHERE 条件，将删除整张表的所有数据。");
                }
            } else {
                if (rules.containsKey("DML_WHERE_ALWAYS_TRUE") && isAlwaysTrueWhere(del.getWhere(), stmtSql)) {
                    addViolation(out, rules.get("DML_WHERE_ALWAYS_TRUE"), stmtIndex, stmtSql,
                            "DELETE 的 WHERE 条件为恒真表达式（如 1=1 / OR 1=1），等效于清空整表。");
                }
                checkWherePerformance(stmtSql, stmtIndex, rules, out);
            }
            if (rules.containsKey("DML_FORBID_UPDATE_ORDER_LIMIT") && del instanceof MySqlDeleteStatement myDel) {
                if (myDel.getLimit() != null && myDel.getOrderBy() == null) {
                    addViolation(out, rules.get("DML_FORBID_UPDATE_ORDER_LIMIT"), stmtIndex, stmtSql,
                            "DELETE 使用了 LIMIT 但未指定 ORDER BY，可能导致主从数据不一致。");
                }
            }
            if (rules.containsKey("DML_DELETE_MULTI_TABLE")
                    && (del.getTableSource() instanceof SQLJoinTableSource
                    || del.getFrom() instanceof SQLJoinTableSource
                    || Pattern.compile("(?i)\\bDELETE\\b[^;]*\\b(?:JOIN|USING)\\b").matcher(stmtSql).find())) {
                addViolation(out, rules.get("DML_DELETE_MULTI_TABLE"), stmtIndex, stmtSql,
                        "检测到多表关联 DELETE 语句，建议拆分为单表按主键分批删除。");
            }
        }

        // 5. INSERT
        if (stmt instanceof SQLInsertStatement ins) {
            if (rules.containsKey("DML_INSERT_REQUIRE_COLUMNS")
                    && (ins.getColumns() == null || ins.getColumns().isEmpty())) {
                addViolation(out, rules.get("DML_INSERT_REQUIRE_COLUMNS"), stmtIndex, stmtSql,
                        "INSERT 语句未显式列出字段列表，表结构变更后极易写错列。");
            }
        }

        // 6. SELECT
        if (stmt instanceof SQLSelectStatement) {
            if (rules.containsKey("DQL_FORBID_SELECT_STAR") && PAT_SELECT_STAR.matcher(stmtSql).find()) {
                addViolation(out, rules.get("DQL_FORBID_SELECT_STAR"), stmtIndex, stmtSql,
                        "查询语句使用了 SELECT *，建议改为显式指定业务所需字段。");
            }
            checkWherePerformance(stmtSql, stmtIndex, rules, out);
            if (rules.containsKey("PERF_FORBID_ORDER_BY_RAND") && PAT_ORDER_BY_RAND.matcher(stmtSql).find()) {
                addViolation(out, rules.get("PERF_FORBID_ORDER_BY_RAND"), stmtIndex, stmtSql,
                        "检测到 ORDER BY RAND()，会在全表生成随机值并触发临时表排序。");
            }
        }

        // 7. CREATE TABLE
        if (stmt instanceof SQLCreateTableStatement ct) {
            evaluateCreateTable(ct, stmtSql, stmtIndex, rules, out);
        }

        // 8. ALTER TABLE / CREATE INDEX
        if (stmt instanceof SQLAlterTableStatement || stmt instanceof SQLCreateIndexStatement) {
            evaluateAlterOrIndex(stmt, stmtSql, stmtIndex, rules, out);
        }

        // 9. Custom regex rules
        for (SqlAuditRule custom : customRules) {
            String patternStr = custom.getParamValue();
            if (patternStr == null || patternStr.isBlank()) continue;
            try {
                if (Pattern.compile(patternStr, Pattern.CASE_INSENSITIVE).matcher(stmtSql).find()) {
                    addViolation(out, custom, stmtIndex, stmtSql,
                            "语句命中自定义审核规则【" + custom.getRuleName() + "】（正则: " + patternStr + "）。");
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void checkWherePerformance(String stmtSql, int stmtIndex, Map<String, SqlAuditRule> rules, List<RuleViolation> out) {
        if (rules.containsKey("PERF_FORBID_LEADING_WILDCARD") && PAT_LEADING_LIKE.matcher(stmtSql).find()) {
            addViolation(out, rules.get("PERF_FORBID_LEADING_WILDCARD"), stmtIndex, stmtSql,
                    "检测到左模糊匹配 LIKE '%...'，无法命中 B-Tree 索引。");
        }
        if (rules.containsKey("PERF_FORBID_NOT_IN") && PAT_NOT_IN.matcher(stmtSql).find()) {
            addViolation(out, rules.get("PERF_FORBID_NOT_IN"), stmtIndex, stmtSql,
                    "检测到 NOT IN 条件，注意 NULL 值陷阱与索引利用效率。");
        }
        if (rules.containsKey("PERF_OR_IN_WHERE") && PAT_OR_WHERE.matcher(stmtSql).find()) {
            addViolation(out, rules.get("PERF_OR_IN_WHERE"), stmtIndex, stmtSql,
                    "WHERE 子句包含 OR 条件，可能导致索引失效或回表代价增大。");
        }
    }

    private void evaluateCreateTable(SQLCreateTableStatement ct, String stmtSql, int stmtIndex,
                                     Map<String, SqlAuditRule> rules, List<RuleViolation> out) {
        String tableName = stripQuotes(ct.getTableName());
        if (rules.containsKey("DDL_TABLE_NAMING") && tableName != null && !tableName.isBlank()) {
            String regex = nonBlankOr(rules.get("DDL_TABLE_NAMING").getParamValue(), "^[a-z][a-z0-9_]{1,62}$");
            if (!Pattern.matches(regex, tableName)) {
                addViolation(out, rules.get("DDL_TABLE_NAMING"), stmtIndex, stmtSql,
                        "表名 `" + tableName + "` 不符合小写蛇形命名规范（期望匹配 `" + regex + "`）。");
            }
        }

        boolean hasPrimaryKey = false;
        Set<String> pkCols = new HashSet<>();
        int columnCount = 0;
        int indexCount = 0;
        List<String> missingCommentCols = new ArrayList<>();
        List<String> badNamedCols = new ArrayList<>();
        List<String> nullableCols = new ArrayList<>();
        List<String> floatCols = new ArrayList<>();
        List<String> blobDefaultCols = new ArrayList<>();
        List<String> nonPkAutoIncCols = new ArrayList<>();
        List<String> badIndexes = new ArrayList<>();
        boolean hasForeignKey = false;

        String colNameRegex = rules.containsKey("DDL_COLUMN_NAMING")
                ? nonBlankOr(rules.get("DDL_COLUMN_NAMING").getParamValue(), "^[a-z][a-z0-9_]{0,62}$")
                : "^[a-z][a-z0-9_]{0,62}$";
        String[] idxPrefixes = parseIndexPrefixes(rules.get("DDL_INDEX_NAMING"));
        int maxVarcharLen = parseIntParam(rules.get("DDL_VARCHAR_MAX_LENGTH"), 2048);

        List<SQLTableElement> elements = ct.getTableElementList();
        if (elements != null) {
            // 第一遍收集表级主键列
            for (SQLTableElement el : elements) {
                if (el instanceof SQLPrimaryKey pk) {
                    hasPrimaryKey = true;
                    for (SQLSelectOrderByItem item : pk.getColumns()) {
                        pkCols.add(stripQuotes(item.getExpr().toString()).toLowerCase(Locale.ROOT));
                    }
                } else if (el instanceof MySqlPrimaryKey pk) {
                    hasPrimaryKey = true;
                    for (SQLSelectOrderByItem item : pk.getColumns()) {
                        pkCols.add(stripQuotes(item.getExpr().toString()).toLowerCase(Locale.ROOT));
                    }
                }
            }

            // 第二遍检查列、索引与外键
            for (SQLTableElement el : elements) {
                if (el instanceof SQLColumnDefinition col) {
                    columnCount++;
                    String colName = stripQuotes(col.getColumnName());
                    boolean isColPk = colName != null && pkCols.contains(colName.toLowerCase(Locale.ROOT));
                    boolean isNotNull = false;
                    for (SQLColumnConstraint c : col.getConstraints()) {
                        if (c instanceof SQLColumnPrimaryKey) {
                            hasPrimaryKey = true;
                            isColPk = true;
                            isNotNull = true;
                            if (colName != null) pkCols.add(colName.toLowerCase(Locale.ROOT));
                        } else if (c instanceof SQLNotNullConstraint) {
                            isNotNull = true;
                        }
                    }

                    if (colName != null && !colName.isBlank() && !Pattern.matches(colNameRegex, colName)) {
                        badNamedCols.add(colName);
                    }
                    if (col.getComment() == null || stripQuotes(col.getComment().toString()).isBlank()) {
                        if (colName != null) missingCommentCols.add(colName);
                    }
                    String dataTypeName = col.getDataType() != null && col.getDataType().getName() != null
                            ? col.getDataType().getName().toUpperCase(Locale.ROOT) : "";
                    if (dataTypeName.equals("FLOAT") || dataTypeName.equals("DOUBLE") || dataTypeName.equals("REAL")) {
                        floatCols.add(colName + "(" + dataTypeName + ")");
                    }
                    boolean isTextBlobJson = dataTypeName.contains("TEXT") || dataTypeName.contains("BLOB") || dataTypeName.equals("JSON");
                    if (isTextBlobJson && col.getDefaultExpr() != null) {
                        blobDefaultCols.add(colName + "(" + dataTypeName + ")");
                    }
                    if (!isColPk && !isNotNull && !isTextBlobJson
                            && !dataTypeName.contains("TIMESTAMP") && !dataTypeName.contains("DATETIME")) {
                        nullableCols.add(colName);
                    }
                    if (col.isAutoIncrement() && !isColPk) {
                        nonPkAutoIncCols.add(colName);
                    }
                    if (rules.containsKey("DDL_VARCHAR_MAX_LENGTH") && col.getDataType() != null) {
                        String dtSql = col.getDataType().toString();
                        Matcher m = PAT_VARCHAR_LEN.matcher(dtSql);
                        if (m.find()) {
                            int len = Integer.parseInt(m.group(1));
                            if (len > maxVarcharLen) {
                                addViolation(out, rules.get("DDL_VARCHAR_MAX_LENGTH"), stmtIndex, stmtSql,
                                        "字段 `" + colName + "` 定义的 VARCHAR(" + len + ") 超过规范上限 " + maxVarcharLen + "。");
                            }
                        }
                    }
                } else if (el instanceof SQLForeignKeyConstraint) {
                    hasForeignKey = true;
                } else if (el instanceof MySqlUnique uk) {
                    indexCount++;
                    String idxName = uk.getName() != null ? stripQuotes(uk.getName().getSimpleName()) : "";
                    if (!idxName.isEmpty() && !idxName.toLowerCase(Locale.ROOT).startsWith(idxPrefixes[1])) {
                        badIndexes.add(idxName + " (唯一索引应以 " + idxPrefixes[1] + " 开头)");
                    }
                } else if (el instanceof MySqlKey key && !(el instanceof MySqlPrimaryKey)) {
                    indexCount++;
                    String idxName = key.getName() != null ? stripQuotes(key.getName().getSimpleName()) : "";
                    if (!idxName.isEmpty() && !idxName.toLowerCase(Locale.ROOT).startsWith(idxPrefixes[0])) {
                        badIndexes.add(idxName + " (普通索引应以 " + idxPrefixes[0] + " 开头)");
                    }
                } else if (el instanceof SQLUnique uk && !(el instanceof SQLPrimaryKey)) {
                    indexCount++;
                    String idxName = uk.getName() != null ? stripQuotes(uk.getName().getSimpleName()) : "";
                    if (!idxName.isEmpty() && !idxName.toLowerCase(Locale.ROOT).startsWith(idxPrefixes[1])) {
                        badIndexes.add(idxName + " (唯一索引应以 " + idxPrefixes[1] + " 开头)");
                    }
                }
            }
        }

        if (rules.containsKey("DDL_REQUIRE_PRIMARY_KEY") && !hasPrimaryKey) {
            addViolation(out, rules.get("DDL_REQUIRE_PRIMARY_KEY"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 未定义主键（PRIMARY KEY）。");
        }
        if (rules.containsKey("DDL_REQUIRE_TABLE_COMMENT") && (ct.getComment() == null || stripQuotes(ct.getComment().toString()).isBlank())) {
            addViolation(out, rules.get("DDL_REQUIRE_TABLE_COMMENT"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 缺少表级注释（COMMENT）。");
        }
        if (rules.containsKey("DDL_REQUIRE_COLUMN_COMMENT") && !missingCommentCols.isEmpty()) {
            addViolation(out, rules.get("DDL_REQUIRE_COLUMN_COMMENT"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 以下字段缺少 COMMENT 注释：" + joinPreview(missingCommentCols, 5) + "。");
        }
        if (rules.containsKey("DDL_COLUMN_NAMING") && !badNamedCols.isEmpty()) {
            addViolation(out, rules.get("DDL_COLUMN_NAMING"), stmtIndex, stmtSql,
                    "以下字段名不符合小写蛇形命名规范：" + joinPreview(badNamedCols, 5) + "。");
        }
        if (rules.containsKey("DDL_FORBID_FOREIGN_KEY") && hasForeignKey) {
            addViolation(out, rules.get("DDL_FORBID_FOREIGN_KEY"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 定义了物理外键（FOREIGN KEY）。");
        }
        if (rules.containsKey("DDL_INDEX_NAMING") && !badIndexes.isEmpty()) {
            addViolation(out, rules.get("DDL_INDEX_NAMING"), stmtIndex, stmtSql,
                    "以下索引命名不符合规范：" + joinPreview(badIndexes, 5) + "。");
        }
        int maxCols = parseIntParam(rules.get("DDL_MAX_COLUMNS"), 60);
        if (rules.containsKey("DDL_MAX_COLUMNS") && columnCount > maxCols) {
            addViolation(out, rules.get("DDL_MAX_COLUMNS"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 包含 " + columnCount + " 个字段，超过阈值 " + maxCols + "。");
        }
        int maxIdxs = parseIntParam(rules.get("DDL_MAX_INDEXES"), 6);
        if (rules.containsKey("DDL_MAX_INDEXES") && indexCount > maxIdxs) {
            addViolation(out, rules.get("DDL_MAX_INDEXES"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 包含 " + indexCount + " 个二级索引，超过阈值 " + maxIdxs + "。");
        }
        if (rules.containsKey("DDL_FORBID_FLOAT_DOUBLE") && !floatCols.isEmpty()) {
            addViolation(out, rules.get("DDL_FORBID_FLOAT_DOUBLE"), stmtIndex, stmtSql,
                    "检测到浮点类型字段：" + joinPreview(floatCols, 5) + "，精确业务数值应改用 DECIMAL。");
        }
        if (rules.containsKey("DDL_FORBID_BLOB_TEXT_DEFAULT") && !blobDefaultCols.isEmpty()) {
            addViolation(out, rules.get("DDL_FORBID_BLOB_TEXT_DEFAULT"), stmtIndex, stmtSql,
                    "TEXT/BLOB/JSON 字段不得声明常量 DEFAULT：" + joinPreview(blobDefaultCols, 5) + "。");
        }
        if (rules.containsKey("DDL_FORBID_AUTO_INCREMENT_NON_PK") && !nonPkAutoIncCols.isEmpty()) {
            addViolation(out, rules.get("DDL_FORBID_AUTO_INCREMENT_NON_PK"), stmtIndex, stmtSql,
                    "自增列未定义为主键：" + joinPreview(nonPkAutoIncCols, 3) + "。");
        }
        if (rules.containsKey("DDL_PREFER_NOT_NULL") && !nullableCols.isEmpty()) {
            addViolation(out, rules.get("DDL_PREFER_NOT_NULL"), stmtIndex, stmtSql,
                    "表 `" + tableName + "` 以下字段未声明 NOT NULL：" + joinPreview(nullableCols, 5) + "。");
        }

        // Table options (CHARSET / ENGINE) via standard SQLAssignItem list + regex fallback for MySQL dialect variants
        String actualCs = "";
        String actualEng = "";
        if (ct.getTableOptions() != null) {
            for (SQLAssignItem opt : ct.getTableOptions()) {
                if (opt == null || opt.getTarget() == null || opt.getValue() == null) continue;
                String optName = stripQuotes(opt.getTarget().toString()).toUpperCase(Locale.ROOT);
                String optVal = stripQuotes(opt.getValue().toString());
                if ("CHARSET".equals(optName) || "CHARACTER SET".equals(optName) || "DEFAULT CHARSET".equals(optName)) {
                    actualCs = optVal;
                } else if ("ENGINE".equals(optName)) {
                    actualEng = optVal;
                }
            }
        }
        if (actualCs.isEmpty()) {
            Matcher mCs = Pattern.compile("(?i)\\b(?:DEFAULT\\s+)?(?:CHARSET|CHARACTER\\s+SET)\\s*=?\\s*['`\"]?([a-zA-Z0-9_]+)").matcher(stmtSql);
            if (mCs.find()) actualCs = mCs.group(1);
        }
        if (actualEng.isEmpty()) {
            Matcher mEng = Pattern.compile("(?i)\\bENGINE\\s*=?\\s*['`\"]?([a-zA-Z0-9_]+)").matcher(stmtSql);
            if (mEng.find()) actualEng = mEng.group(1);
        }
        if (rules.containsKey("DDL_REQUIRE_UTF8MB4")) {
            String expectedCs = nonBlankOr(rules.get("DDL_REQUIRE_UTF8MB4").getParamValue(), "utf8mb4");
            if (actualCs.isEmpty() || !actualCs.equalsIgnoreCase(expectedCs)) {
                addViolation(out, rules.get("DDL_REQUIRE_UTF8MB4"), stmtIndex, stmtSql,
                        "表 `" + tableName + "` 字符集为 `" + (actualCs.isEmpty() ? "未指定" : actualCs) + "`，规范要求 `" + expectedCs + "`。");
            }
        }
        if (rules.containsKey("DDL_REQUIRE_INNODB")) {
            String expectedEng = nonBlankOr(rules.get("DDL_REQUIRE_INNODB").getParamValue(), "InnoDB");
            if (!actualEng.isEmpty() && !actualEng.equalsIgnoreCase(expectedEng)) {
                addViolation(out, rules.get("DDL_REQUIRE_INNODB"), stmtIndex, stmtSql,
                        "表 `" + tableName + "` 存储引擎为 `" + actualEng + "`，规范要求 `" + expectedEng + "`。");
            }
        }
    }

    private void evaluateAlterOrIndex(SQLStatement stmt, String stmtSql, int stmtIndex,
                                      Map<String, SqlAuditRule> rules, List<RuleViolation> out) {
        if (rules.containsKey("DDL_ALTER_DROP_COLUMN") && PAT_ALTER_DROP_COL.matcher(stmtSql).find()) {
            addViolation(out, rules.get("DDL_ALTER_DROP_COLUMN"), stmtIndex, stmtSql,
                    "检测到生产环境 ALTER TABLE DROP COLUMN 删除列操作，请确保线上代码已完全解除依赖。");
        }
        if (rules.containsKey("DDL_ALTER_MODIFY_COLUMN") && PAT_ALTER_MODIFY_COL.matcher(stmtSql).find()) {
            addViolation(out, rules.get("DDL_ALTER_MODIFY_COLUMN"), stmtIndex, stmtSql,
                    "检测到生产环境 MODIFY/CHANGE COLUMN，可能触发锁表重建，请评估数据量。");
        }
        if (rules.containsKey("DDL_ALTER_ADD_INDEX_LOCK") && PAT_ALTER_ADD_INDEX.matcher(stmtSql).find()) {
            if (!stmtSql.toUpperCase(Locale.ROOT).contains("ALGORITHM=INPLACE")) {
                addViolation(out, rules.get("DDL_ALTER_ADD_INDEX_LOCK"), stmtIndex, stmtSql,
                        "检测到生产环境新增索引，大表建议确认使用 ALGORITHM=INPLACE 或在线无锁变更工具。");
            }
        }
        if (rules.containsKey("DDL_FORBID_FOREIGN_KEY") && stmtSql.toUpperCase(Locale.ROOT).contains("FOREIGN KEY")) {
            addViolation(out, rules.get("DDL_FORBID_FOREIGN_KEY"), stmtIndex, stmtSql,
                    "禁止通过 ALTER TABLE 添加物理外键（FOREIGN KEY）。");
        }
        if (rules.containsKey("DDL_INDEX_NAMING") && stmt instanceof SQLCreateIndexStatement ci) {
            String[] prefixes = parseIndexPrefixes(rules.get("DDL_INDEX_NAMING"));
            String idxName = ci.getName() != null ? stripQuotes(ci.getName().getSimpleName()) : "";
            boolean isUnique = ci.getType() != null && ci.getType().toUpperCase(Locale.ROOT).contains("UNIQUE");
            String required = isUnique ? prefixes[1] : prefixes[0];
            if (!idxName.isEmpty() && !idxName.toLowerCase(Locale.ROOT).startsWith(required)) {
                addViolation(out, rules.get("DDL_INDEX_NAMING"), stmtIndex, stmtSql,
                        "索引 `" + idxName + "` 不符合命名规范，应以 `" + required + "` 开头。");
            }
        }
        if (rules.containsKey("DDL_VARCHAR_MAX_LENGTH")) {
            int maxLen = parseIntParam(rules.get("DDL_VARCHAR_MAX_LENGTH"), 2048);
            Matcher m = PAT_VARCHAR_LEN.matcher(stmtSql);
            if (m.find()) {
                int len = Integer.parseInt(m.group(1));
                if (len > maxLen) {
                    addViolation(out, rules.get("DDL_VARCHAR_MAX_LENGTH"), stmtIndex, stmtSql,
                            "ALTER TABLE 中 VARCHAR(" + len + ") 超过规范上限 " + maxLen + "。");
                }
            }
        }
    }

    private boolean isAlwaysTrueWhere(SQLExpr where, String stmtSql) {
        if (where instanceof SQLBooleanExpr boolExpr && Boolean.TRUE.equals(boolExpr.getBooleanValue())) {
            return true;
        }
        if (where instanceof SQLBinaryOpExpr bin) {
            if (bin.getOperator() == SQLBinaryOperator.Equality
                    && bin.getLeft() instanceof SQLIntegerExpr l
                    && bin.getRight() instanceof SQLIntegerExpr r
                    && Objects.equals(l.getNumber(), r.getNumber())) {
                return true;
            }
            if (bin.getOperator() == SQLBinaryOperator.BooleanOr) {
                if (isAlwaysTrueWhere(bin.getLeft(), "") || isAlwaysTrueWhere(bin.getRight(), "")) {
                    return true;
                }
            }
        }
        return !stmtSql.isEmpty() && PAT_WHERE_TRUE_REGEX.matcher(stmtSql).find();
    }

    private void addViolation(List<RuleViolation> out, SqlAuditRule rule, int stmtIndex, String stmtSql, String message) {
        out.add(RuleViolation.builder()
                .ruleCode(rule.getRuleCode())
                .ruleName(rule.getRuleName())
                .category(rule.getCategory())
                .severity(rule.getSeverity())
                .statementIndex(stmtIndex)
                .sqlSnippet(snippet(stmtSql))
                .message(message)
                .fixSuggestion(rule.getFixSuggestion())
                .build());
    }

    private static String[] parseIndexPrefixes(SqlAuditRule rule) {
        String raw = rule != null && rule.getParamValue() != null ? rule.getParamValue().trim() : "";
        if (raw.isEmpty()) return new String[]{"idx_", "uk_"};
        String[] parts = raw.split("[,;\\s]+");
        String normal = parts.length > 0 && !parts[0].isEmpty() ? parts[0].toLowerCase(Locale.ROOT) : "idx_";
        String unique = parts.length > 1 && !parts[1].isEmpty() ? parts[1].toLowerCase(Locale.ROOT) : "uk_";
        return new String[]{normal, unique};
    }

    private static int parseIntParam(SqlAuditRule rule, int defaultVal) {
        if (rule == null || rule.getParamValue() == null || rule.getParamValue().isBlank()) return defaultVal;
        try {
            int v = Integer.parseInt(rule.getParamValue().trim());
            return v > 0 ? v : defaultVal;
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    private static String nonBlankOr(String val, String def) {
        return (val != null && !val.isBlank()) ? val.trim() : def;
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.length() >= 2 && ((s.startsWith("`") && s.endsWith("`"))
                || (s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static String joinPreview(List<String> items, int limit) {
        if (items.size() <= limit) return String.join("、", items);
        return String.join("、", items.subList(0, limit)) + " 等 " + items.size() + " 项";
    }

    private static String snippet(String sql) {
        if (sql == null) return "";
        String singleLine = sql.replaceAll("\\s+", " ").trim();
        return singleLine.length() > 140 ? singleLine.substring(0, 137) + "..." : singleLine;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AuditReport {
        private boolean passed;
        private int totalStatements;
        private int evaluatedRules;
        private int blockCount;
        private int warnCount;
        private int infoCount;
        private List<RuleViolation> violations;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RuleViolation {
        private String ruleCode;
        private String ruleName;
        private String category;
        private String severity;
        private int statementIndex;
        private String sqlSnippet;
        private String message;
        private String fixSuggestion;
    }
}
