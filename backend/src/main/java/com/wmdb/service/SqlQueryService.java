package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDescribeStatement;
import com.alibaba.druid.sql.ast.statement.SQLExplainStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlExplainStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlSelectQueryBlock;
import com.alibaba.druid.sql.dialect.mysql.visitor.MySqlASTVisitorAdapter;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.stat.TableStat;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SqlQueryResult;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.utils.SqlSplitUtils;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.*;

/**
 * SQL 在线安全只读查询与执行计划服务（集成 Druid 严格 AST fail-closed 拦截、实例权限校验、连接池复用与动态脱敏）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlQueryService {

    private final DataSource dataSource;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final QueryAuditConfigService queryAuditConfigService;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final PrivilegeGuard privilegeGuard;

    @PostConstruct
    public void initAuditTable() {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE IF NOT EXISTS query_audit_log (" +
                    "id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY, " +
                    "tenant_id varchar(50) DEFAULT '1', " +
                    "instance_id bigint, " +
                    "instance_name varchar(100), " +
                    "db_name varchar(100), " +
                    "user_id bigint, " +
                    "username varchar(100), " +
                    "real_name varchar(100), " +
                    "op_type varchar(50), " +
                    "sql_text text, " +
                    "cost_ms bigint, " +
                    "result_rows int, " +
                    "status varchar(20), " +
                    "error_msg text, " +
                    "client_ip varchar(50), " +
                    "create_time datetime" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;");
        } catch (Exception e) {
            log.warn("初始化 query_audit_log 表提示：{}", e.getMessage());
        }
    }

    public SqlQueryResult executeQuery(Long instanceId, String dbName, String sql, Integer limit) {
        return executeQueryInternal(instanceId, dbName, sql, limit, false);
    }

    public SqlQueryResult executeExplain(Long instanceId, String dbName, String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入待分析执行计划的 SQL 语句");
        }
        String stripped = stripLeadingComments(sql.trim());
        String explainSql = stripped;
        if (!explainSql.toUpperCase(Locale.ROOT).startsWith("EXPLAIN")) {
            validateReadOnlySql(stripped, false);
            explainSql = "EXPLAIN " + stripped;
        } else {
            validateReadOnlySql(stripped, true);
        }
        return executeQueryInternal(instanceId, dbName, explainSql, 100, true);
    }

    private SqlQueryResult executeQueryInternal(Long instanceId, String dbName, String sql, Integer limit, boolean isExplain) {
        SysUser currentUser = privilegeGuard.requireAuthenticatedUser();
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, currentUser);

        if (instance.getSupportedOps() != null && !instance.getSupportedOps().trim().isEmpty()) {
            if (!instance.getSupportedOps().contains("支持查询")) {
                throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前已禁用【支持查询】操作权限，严禁在线执行数据检索");
            }
        }

        if (sql == null || sql.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入待执行的 SQL 查询语句");
        }

        String trimmedSql = stripLeadingComments(sql.trim());
        validateReadOnlySql(trimmedSql, isExplain);

        int maxLimit = limit != null && limit > 0 && limit <= 1000 ? limit : 200;
        long startTime = System.currentTimeMillis();

        String password = dbInstanceService.resolvePassword(instance);
        String targetDb = JdbcUrlSecurityValidator.validateDbName(dbName);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        boolean hasSlave = instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty();
        boolean isRoutedToSlave = hasSlave;
        String selectedRawUrl = hasSlave ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, selectedRawUrl, targetDb);

        Map<String, DataMaskingRule> activeRules = dataMaskingRuleService.getActiveRulesMap(instanceId, targetDb);

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumnsMap = new LinkedHashMap<>();
        String opType = isExplain ? "EXPLAIN" : resolveOpType(trimmedSql);

        try {
            Connection conn;
            try {
                conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password);
            } catch (Exception connEx) {
                if (hasSlave) {
                    log.warn("只读从库连接异常，触发自动降级至主库: {}", connEx.getMessage());
                    isRoutedToSlave = false;
                    jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
                    conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password);
                } else {
                    throw connEx;
                }
            }

            try (Connection activeConn = conn) {
                boolean readOnlySet = false;
                try {
                    activeConn.setReadOnly(true);
                    readOnlySet = true;
                } catch (Exception ignored) {}

                try (Statement stmt = activeConn.createStatement()) {
                    if (!targetDb.isEmpty()) {
                        try {
                            activeConn.setCatalog(targetDb);
                        } catch (Exception ignored) {}
                    }

                    stmt.setMaxRows(maxLimit);
                    stmt.setQueryTimeout(15);

                    try (ResultSet rs = stmt.executeQuery(trimmedSql)) {
                        ResultSetMetaData metaData = rs.getMetaData();
                        int columnCount = metaData.getColumnCount();

                        for (int i = 1; i <= columnCount; i++) {
                            String colName = metaData.getColumnLabel(i);
                            if (colName == null || colName.isEmpty()) {
                                colName = metaData.getColumnName(i);
                            }
                            columns.add(colName);
                        }

                        while (rs.next()) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= columnCount; i++) {
                                String colName = columns.get(i - 1);
                                Object val = rs.getObject(i);
                                String rawStr = val != null ? String.valueOf(val) : "NULL";

                                if (!isExplain) {
                                    String colKey = colName.toLowerCase();
                                    if (activeRules.containsKey(colKey) && !"NULL".equals(rawStr)) {
                                        DataMaskingRule rule = activeRules.get(colKey);
                                        String masked = maskingEngine.mask(rawStr, rule.getRuleType(), rule.getCustomRegex(), rule.getCustomReplacement());
                                        row.put(colName, masked);
                                        maskedColumnsMap.put(colName, getFriendlyMaskRuleName(rule.getRuleType()));
                                    } else {
                                        row.put(colName, rawStr);
                                    }
                                } else {
                                    row.put(colName, rawStr);
                                }
                            }
                            rows.add(row);
                        }
                    }

                    long duration = System.currentTimeMillis() - startTime;
                    String routeNode = isRoutedToSlave ? "SLAVE" : "MASTER";
                    String routeDesc = isRoutedToSlave ? "已智能路由至只读从库 (Slave) 执行，分流主库负载" : "已路由至核心主库 (Master) 执行";

                    SqlQueryResult result = SqlQueryResult.builder()
                            .success(true)
                            .databaseName(targetDb.isEmpty() ? "default" : targetDb)
                            .sql(trimmedSql)
                            .columns(columns)
                            .rows(rows)
                            .maskedColumns(maskedColumnsMap)
                            .totalRows(rows.size())
                            .durationMs(duration)
                            .routeNode(routeNode)
                            .routeDescription(routeDesc)
                            .build();

                    recordAuditLog(currentUser, instance, targetDb, opType, trimmedSql, duration, rows.size(), "SUCCESS", null);
                    return result;
                } finally {
                    if (readOnlySet) {
                        try { activeConn.setReadOnly(false); } catch (Exception ignored) {}
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            log.warn("SQL 查询失败 (instance: {}, db: {}): {}", instance.getName(), targetDb, e.getMessage());
            recordAuditLog(currentUser, instance, targetDb, opType, trimmedSql, duration, 0, "FAILED", e.getMessage());

            return SqlQueryResult.builder()
                    .success(false)
                    .databaseName(!targetDb.isEmpty() ? targetDb : "default")
                    .sql(trimmedSql)
                    .columns(new ArrayList<>())
                    .rows(new ArrayList<>())
                    .totalRows(0)
                    .durationMs(duration)
                    .errorMessage("查询执行失败，请检查 SQL 语法与表权限")
                    .routeNode(isRoutedToSlave ? "SLAVE" : "MASTER")
                    .build();
        }
    }

    private String resolveOpType(String sql) {
        if (sql == null) return "SELECT";
        String upper = sql.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("EXPLAIN")) return "EXPLAIN";
        if (upper.startsWith("SHOW")) return "SHOW";
        if (upper.startsWith("DESC")) return "DESC";
        return "SELECT";
    }

    private void recordAuditLog(SysUser currentUser, DbInstance instance, String dbName, String opType, String sqlText,
                                long costMs, int resultRows, String status, String errorMsg) {
        try {
            if (!queryAuditConfigService.shouldAuditQuery(instance.getName(), dbName)) {
                return;
            }
            QueryAuditLog logEntity = new QueryAuditLog();
            logEntity.setTenantId(instance.getTenantId() != null ? instance.getTenantId() : "1");
            logEntity.setInstanceId(instance.getId());
            logEntity.setInstanceName(instance.getName());
            logEntity.setDbName(dbName != null && !dbName.isEmpty() ? dbName : "default");
            logEntity.setOpType(opType);
            logEntity.setSqlText(sqlText);
            logEntity.setCostMs(costMs);
            logEntity.setResultRows(resultRows);
            logEntity.setStatus(status);
            logEntity.setErrorMsg(errorMsg);
            logEntity.setClientIp("127.0.0.1");
            logEntity.setCreateTime(new Date());
            if (currentUser != null) {
                logEntity.setUserId(currentUser.getId());
                logEntity.setUsername(currentUser.getUsername());
                logEntity.setRealName(currentUser.getRealName() != null ? currentUser.getRealName() : currentUser.getUsername());
            }
            queryAuditLogMapper.insert(logEntity);
        } catch (Exception e) {
            log.error("写入在线查询审计日志失败：{}", e.getMessage());
        }
    }

    public static String stripLeadingComments(String sql) {
        if (sql == null) return "";
        String s = sql.trim();
        while (!s.isEmpty()) {
            if (s.startsWith("--") || s.startsWith("#")) {
                int nl = s.indexOf('\n');
                if (nl < 0) return "";
                s = s.substring(nl + 1).trim();
            } else if (s.startsWith("/*") && !s.startsWith("/*!")) {
                int end = s.indexOf("*/", 2);
                if (end < 0) return "";
                s = s.substring(end + 2).trim();
            } else {
                break;
            }
        }
        return s;
    }

    /**
     * S5: 严格 Fail-Closed 只读 SQL 校验（词法拆分单语句 + Druid AST 全覆盖校验）
     */
    public static void validateReadOnlySql(String sql, boolean allowExplain) {
        String clean = stripLeadingComments(sql);
        if (clean.isEmpty()) {
            throw new BusinessException("A0400", "SQL 查询语句不能为空");
        }

        // 1. 使用词法完整的 SqlSplitUtils 切分，防止 /* ' */ 注释脱同步隐藏多语句
        List<String> splitStmts = SqlSplitUtils.split(clean);
        if (splitStmts.size() != 1) {
            throw new BusinessException("A0403", "安全管控拦截：只读查询控制台仅允许单条只读语句，禁止多语句拼接执行！");
        }

        String single = stripLeadingComments(splitStmts.get(0));
        if (single.isEmpty()) {
            throw new BusinessException("A0400", "SQL 查询语句不能为空");
        }

        // 禁止 MySQL 条件可执行注释 /*! ... */ 藏匿写语句
        if (single.contains("/*!")) {
            throw new BusinessException("A0403", "安全管控拦截：只读查询禁止使用 MySQL 可执行条件注释 /*! ... */！");
        }

        String upper = single.toUpperCase(Locale.ROOT);
        if (upper.matches("(?is).*\\bINTO\\s+(OUTFILE|DUMPFILE)\\b.*")) {
            throw new BusinessException("A0403", "安全管控拦截：禁止使用 INTO OUTFILE / DUMPFILE！");
        }
        if (upper.matches("(?is)^EXPLAIN\\s+(?:FORMAT\\s*=\\s*\\w+\\s+)?ANALYZE\\b.*")) {
            throw new BusinessException("A0403", "安全管控拦截：禁止在只读查询中执行 EXPLAIN ANALYZE！");
        }

        // 2. 强制 Druid AST 解析（解析失败或非单条语句一律 fail-closed 拦截）
        List<SQLStatement> parsed;
        try {
            parsed = SQLUtils.parseStatements(single, DbType.mysql);
        } catch (Exception parseEx) {
            throw new BusinessException("A0403", "安全管控拦截：SQL 语法无法通过只读 AST 校验，已拒绝执行！");
        }
        if (parsed == null || parsed.size() != 1) {
            throw new BusinessException("A0403", "安全管控拦截：仅允许单条合法只读 SQL 语句！");
        }

        validateReadOnlyAstStatement(parsed.get(0));
    }

    private static void validateReadOnlyAstStatement(SQLStatement stmt) {
        if (stmt instanceof SQLSelectStatement selectStmt) {
            selectStmt.accept(new MySqlASTVisitorAdapter() {
                @Override
                public boolean visit(MySqlSelectQueryBlock qb) {
                    checkQueryBlockReadOnly(qb);
                    return true;
                }

                @Override
                public boolean visit(SQLSelectQueryBlock qb) {
                    checkQueryBlockReadOnly(qb);
                    return true;
                }
            });
            SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(DbType.mysql);
            selectStmt.accept(visitor);
            for (TableStat stat : visitor.getTables().values()) {
                if (stat.getInsertCount() > 0 || stat.getUpdateCount() > 0 || stat.getDeleteCount() > 0
                        || stat.getCreateCount() > 0 || stat.getDropCount() > 0 || stat.getAlterCount() > 0
                        || stat.getMergeCount() > 0) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含写入或 DDL 操作！");
                }
            }
            return;
        }
        if (stmt instanceof SQLShowStatement || stmt instanceof SQLDescribeStatement) {
            return;
        }
        if (stmt instanceof SQLExplainStatement explainStmt) {
            // MySQL 中 DESC table / DESCRIBE table / EXPLAIN table 在 Druid 解析为 MySqlExplainStatement (tableName 非空且 inner statement 为空)
            if (explainStmt instanceof MySqlExplainStatement mysqlExplain
                    && mysqlExplain.getStatement() == null
                    && mysqlExplain.getTableName() != null) {
                return;
            }
            SQLStatement inner = explainStmt.getStatement();
            if (!(inner instanceof SQLSelectStatement)) {
                throw new BusinessException("A0403", "安全管控拦截：EXPLAIN 仅允许分析只读 SELECT 查询语句！");
            }
            validateReadOnlyAstStatement(inner);
            return;
        }

        throw new BusinessException("A0403", "安全管控拦截：仅支持只读 SELECT / SHOW / DESC / EXPLAIN 查询，已拦截非只读指令！");
    }

    private static void checkQueryBlockReadOnly(SQLSelectQueryBlock qb) {
        if (qb == null) return;
        if (qb.getInto() != null) {
            throw new BusinessException("A0403", "安全管控拦截：禁止 SELECT ... INTO 写入操作！");
        }
        if (qb.isForUpdate()) {
            throw new BusinessException("A0403", "安全管控拦截：只读查询禁止使用 FOR UPDATE 加写锁！");
        }
    }

    private String getFriendlyMaskRuleName(String ruleType) {
        if (ruleType == null) return "动态脱敏";
        return switch (ruleType.toUpperCase(Locale.ROOT)) {
            case "PHONE" -> "手机号掩码";
            case "ID_CARD" -> "身份证掩码";
            case "NAME" -> "姓名掩码";
            case "EMAIL" -> "邮箱掩码";
            case "BANK_CARD" -> "银行卡掩码";
            case "ADDRESS" -> "地址掩码";
            case "PASSWORD", "FULL" -> "密码/全掩码";
            case "HASH_SHA256", "HASH" -> "Hash哈希掩码";
            case "CUSTOM_REGEX" -> "自定义正则脱敏";
            default -> ruleType + " 脱敏";
        };
    }
}
