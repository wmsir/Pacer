package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLCallStatement;
import com.alibaba.druid.sql.ast.statement.SQLDDLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLDescribeStatement;
import com.alibaba.druid.sql.ast.statement.SQLExplainAnalyzeStatement;
import com.alibaba.druid.sql.ast.statement.SQLExplainStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLReplaceStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlExplainStatement;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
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
import com.wmdb.utils.InstanceExecConfig;
import com.wmdb.utils.SqlSplitUtils;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.Reader;
import java.sql.Blob;
import java.sql.Clob;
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

    @Autowired(required = false)
    private SystemConfigService systemConfigService;

    @Autowired(required = false)
    private QueryAccessService queryAccessService;

    @Autowired(required = false)
    private TimeWindowService timeWindowService;

    @Autowired(required = false)
    private NoSqlReadOnlyQueryService noSqlReadOnlyQueryService;

    @Autowired(required = false)
    private NoSqlMaskingSanitizer noSqlMaskingSanitizer;

    @Autowired(required = false)
    private SensitiveRowBudgetService sensitiveRowBudgetService;

    @Autowired(required = false)
    private TriadComplianceService triadComplianceService;

    @Value("${wmdb.query.block-masking-side-channel:true}")
    private boolean blockMaskingSideChannel = true;

    @Value("${wmdb.query.default-timeout-sec:15}")
    private int defaultQueryTimeoutSec = 15;

    @Value("${wmdb.query.max-rows:1000}")
    private int defaultMaxQueryRows = 1000;

    @Value("${wmdb.query.max-cell-chars:4096}")
    private int maxCellChars = 4096;

    @Value("${spring.flyway.enabled:true}")
    private boolean flywayEnabled = true;

    @PostConstruct
    public void initAuditTable() {
        if (flywayEnabled) {
            return;
        }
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
        return executeQuery(instanceId, dbName, sql, limit, null, null);
    }

    public SqlQueryResult executeQuery(Long instanceId, String dbName, String sql, Integer limit, Integer page, Integer pageSize) {
        return executeQueryInternal(instanceId, dbName, sql, limit, page, pageSize, false);
    }

    public SqlQueryResult executeExplain(Long instanceId, String dbName, String sql) {
        if (sql == null || sql.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入待分析执行计划的 SQL 语句");
        }
        SysUser currentUser = privilegeGuard.requireAuthenticatedUser();
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, currentUser);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        String stripped = stripLeadingComments(sql.trim());
        String explainSql = stripped;
        if (!explainSql.toUpperCase(Locale.ROOT).startsWith("EXPLAIN")) {
            validateReadOnlySql(stripped, false, dbType);
            explainSql = "EXPLAIN " + stripped;
        } else {
            validateReadOnlySql(stripped, true, dbType);
        }
        return executeQueryInternal(instanceId, dbName, explainSql, 100, null, null, true);
    }

    /**
     * S3: 解析按实例与角色可配置的查询超时与最大行数上限。
     */
    int resolveEffectiveMaxRows(DbInstance instance, SysUser user) {
        int base = defaultMaxQueryRows > 0 ? defaultMaxQueryRows : 1000;
        if (systemConfigService != null && systemConfigService.getMaxQueryRows() > 0) {
            base = systemConfigService.getMaxQueryRows();
        }
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        if (cfg.getMaxQueryRows() != null && cfg.getMaxQueryRows() > 0) {
            base = cfg.getMaxQueryRows();
        }
        boolean privileged = privilegeGuard != null && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA");
        if (!privileged) {
            return Math.min(base, 5000);
        }
        return Math.min(base, 10000);
    }

    int resolveEffectiveQueryTimeout(DbInstance instance, SysUser user) {
        int base = defaultQueryTimeoutSec > 0 ? defaultQueryTimeoutSec : 15;
        InstanceExecConfig cfg = InstanceExecConfig.parse(instance);
        if (cfg.getReadQueryTimeoutSec() != null && cfg.getReadQueryTimeoutSec() > 0) {
            base = cfg.getReadQueryTimeoutSec();
        }
        boolean privileged = privilegeGuard != null && privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA");
        int cap = privileged ? 300 : 60;
        return Math.max(3, Math.min(base, cap));
    }

    /**
     * S4: 安全格式化单元格值（二进制/Blob 转为大小摘要，大文本/Clob 截断防止响应与浏览器内存飙升）。
     */
    public static FormattedCell formatCellValue(Object val, int maxChars) {
        if (val == null) {
            return new FormattedCell("NULL", false);
        }
        int limit = maxChars > 64 ? maxChars : 4096;
        if (val instanceof byte[] bytes) {
            return new FormattedCell("<BINARY " + bytes.length + " bytes>", true);
        }
        if (val instanceof Blob blob) {
            try {
                return new FormattedCell("<BLOB " + blob.length() + " bytes>", true);
            } catch (Exception e) {
                return new FormattedCell("<BLOB>", true);
            }
        }
        if (val instanceof Clob clob) {
            try {
                long len = clob.length();
                if (len <= limit) {
                    return new FormattedCell(clob.getSubString(1, (int) len), false);
                }
                String prefix = clob.getSubString(1, limit);
                return new FormattedCell(prefix + "...[已截断，总长 " + len + " 字符]", true);
            } catch (Exception e) {
                try (Reader reader = clob.getCharacterStream()) {
                    char[] buf = new char[limit];
                    int read = reader != null ? reader.read(buf) : 0;
                    String s = read > 0 ? new String(buf, 0, read) : "";
                    return new FormattedCell(s + "...[已截断]", true);
                } catch (Exception ignored) {
                    return new FormattedCell("<CLOB>", true);
                }
            }
        }
        String raw = String.valueOf(val);
        if (raw.length() > limit) {
            return new FormattedCell(raw.substring(0, limit) + "...[已截断，总长 " + raw.length() + " 字符]", true);
        }
        return new FormattedCell(raw, false);
    }

    public record FormattedCell(String text, boolean truncated) {
    }

    private SqlQueryResult executeQueryInternal(Long instanceId, String dbName, String sql, Integer limit,
                                                Integer page, Integer pageSize, boolean isExplain) {
        SysUser currentUser = privilegeGuard.requireAuthenticatedUser();
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, currentUser);
        if (!isExplain && triadComplianceService != null) {
            triadComplianceService.enforceDomainBoundary(currentUser, TriadComplianceService.DOMAIN_DATA_QUERY);
        }

        if (instance.getSupportedOps() != null && !instance.getSupportedOps().trim().isEmpty()) {
            if (!instance.getSupportedOps().contains("支持查询")) {
                throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前已禁用【支持查询】操作权限，严禁在线执行数据检索");
            }
        }

        if (sql == null || sql.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入待执行的 SQL 查询语句");
        }

        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        // F18: 时间窗口与节假日封网校验
        if (timeWindowService != null) {
            timeWindowService.assertAllowed(instance, "QUERY");
        }
        // F17: ClickHouse / MongoDB / Redis 专用安全只读引擎路由
        if (NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType) && noSqlReadOnlyQueryService != null) {
            if (isExplain) {
                throw new BusinessException("A0400", "引擎 [" + dbType + "] 暂不支持 SQL 执行计划 EXPLAIN 视图，请直接执行只读查询");
            }
            int effMaxRows = resolveEffectiveMaxRows(instance, currentUser);
            int effTimeoutSec = resolveEffectiveQueryTimeout(instance, currentUser);
            String pwd = dbInstanceService.resolvePassword(instance);
            SqlQueryResult nosqlRes = noSqlReadOnlyQueryService.executeReadOnly(instance, dbName, sql.trim(), pwd, effTimeoutSec, effMaxRows);
            // P1: ClickHouse / MongoDB / Redis 统一字段 + JSONPath + 高敏正则脱敏兜底
            List<DataMaskingRule> nosqlRules = Collections.emptyList();
            if (noSqlMaskingSanitizer != null) {
                try {
                    nosqlRules = dataMaskingRuleService.listActiveRulesForInstance(instanceId);
                    noSqlMaskingSanitizer.sanitizeResult(nosqlRes, nosqlRules);
                } catch (Exception maskEx) {
                    log.warn("NoSQL masking sanitizer warning on instance {}: {}", instanceId, maskEx.getMessage());
                }
            }
            if (sensitiveRowBudgetService != null && nosqlRes != null && nosqlRes.getTotalRows() > 0) {
                String nosqlLevel = SensitiveRowBudgetService.classifySensitivityLevel(nosqlRules);
                sensitiveRowBudgetService.checkAndConsume(currentUser, nosqlLevel, nosqlRes.getTotalRows(),
                        instance.getId(), nosqlRes.getDatabaseName());
            }
            try {
                QueryAuditLog auditLog = new QueryAuditLog();
                auditLog.setTenantId(com.wmdb.config.TenantContextHolder.getTenantId());
                auditLog.setInstanceId(instance.getId());
                auditLog.setInstanceName(instance.getName());
                auditLog.setDbName(nosqlRes.getDatabaseName());
                auditLog.setUserId(currentUser.getId());
                auditLog.setUsername(currentUser.getUsername());
                auditLog.setRealName(currentUser.getRealName());
                auditLog.setOpType(dbType.toUpperCase(Locale.ROOT) + "_RO");
                auditLog.setSqlText(sql.trim());
                auditLog.setCostMs(nosqlRes.getDurationMs());
                auditLog.setResultRows(nosqlRes.getTotalRows());
                auditLog.setStatus("SUCCESS");
                auditLog.setCreateTime(new Date());
                queryAuditLogMapper.insert(auditLog);
            } catch (Exception ignored) {}
            return nosqlRes;
        }
        String trimmedSql = stripLeadingComments(sql.trim());
        validateReadOnlySql(trimmedSql, isExplain, dbType);
        if (!isExplain && queryAccessService != null) {
            queryAccessService.enforceTableQueryAccess(currentUser, instance, dbName, trimmedSql, dbType);
        }

        int effectiveMaxRows = resolveEffectiveMaxRows(instance, currentUser);
        int effectiveTimeoutSec = resolveEffectiveQueryTimeout(instance, currentUser);
        boolean paged = !isExplain && page != null && page > 0 && pageSize != null && pageSize > 0;
        int safePage = paged ? page : 1;
        int safePageSize = paged ? Math.min(pageSize, Math.min(500, effectiveMaxRows)) : 0;
        int offset = paged ? (safePage - 1) * safePageSize : 0;
        int requestedLimit = (limit != null && limit > 0) ? Math.min(limit, effectiveMaxRows) : Math.min(200, effectiveMaxRows);
        int jdbcMaxRows = paged ? Math.min(offset + safePageSize + 1, effectiveMaxRows + 1) : requestedLimit;
        long startTime = System.currentTimeMillis();

        String password = dbInstanceService.resolvePassword(instance);
        String targetDb = JdbcUrlSecurityValidator.validateDbName(dbName);

        boolean hasSlave = instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty();
        boolean isRoutedToSlave = hasSlave;
        String selectedRawUrl = hasSlave ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, selectedRawUrl, targetDb);

        List<DataMaskingRule> activeRuleList = isExplain
                ? Collections.emptyList()
                : dataMaskingRuleService.listActiveRulesForInstance(instanceId);

        // P1: 拦截针对脱敏敏感列的 WHERE/HAVING/JOIN ON/ORDER BY/CASE 侧信道猜解（如 LIKE 前缀、范围二分、函数拆解、排序泄露）
        if (!isExplain && blockMaskingSideChannel && !activeRuleList.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(trimmedSql, dbType, targetDb, activeRuleList);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：检测到针对脱敏敏感列 [" + first.column() + "] 的侧信道猜解风险（"
                                + first.clause() + " - " + first.reason()
                                + "）。敏感列仅允许精确等值(=)、安全哈希匹配、IN 或空值判断检索。");
            }
        }

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumnsMap = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();
        String opType = isExplain ? "EXPLAIN" : resolveOpType(trimmedSql);
        int truncatedCellsCount = 0;
        boolean hasMore = false;

        try {
            Connection conn;
            try {
                conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, effectiveTimeoutSec);
            } catch (Exception connEx) {
                if (hasSlave) {
                    log.warn("只读从库连接异常，触发自动降级至主库: {}", connEx.getMessage());
                    isRoutedToSlave = false;
                    jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
                    conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, effectiveTimeoutSec);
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

                    stmt.setMaxRows(jdbcMaxRows);
                    stmt.setQueryTimeout(effectiveTimeoutSec);

                    try (ResultSet rs = stmt.executeQuery(trimmedSql)) {
                        ResultSetMetaData metaData = rs.getMetaData();
                        int columnCount = metaData.getColumnCount();
                        List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>(columnCount);

                        for (int i = 1; i <= columnCount; i++) {
                            final int colIdx = i;
                            String colLabel = metaData.getColumnLabel(colIdx);
                            String origColName = safeMeta(() -> metaData.getColumnName(colIdx));
                            String origTableName = safeMeta(() -> metaData.getTableName(colIdx));
                            String origSchemaName = safeMeta(() -> {
                                String sch = metaData.getSchemaName(colIdx);
                                return (sch != null && !sch.isEmpty()) ? sch : metaData.getCatalogName(colIdx);
                            });
                            String displayColName = (colLabel != null && !colLabel.isEmpty()) ? colLabel : origColName;
                            if (displayColName == null || displayColName.isEmpty()) {
                                displayColName = "col_" + i;
                            }
                            columns.add(displayColName);
                            colMetas.add(new SqlMaskingResolver.ResultColumnMeta(displayColName, origColName, origTableName, origSchemaName));
                        }

                        Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks = isExplain
                                ? Collections.emptyMap()
                                : SqlMaskingResolver.resolveColumnMasks(trimmedSql, dbType, targetDb, activeRuleList, colMetas);
                        if (!resolvedMasks.isEmpty()) {
                            appliedMasks.addAll(resolvedMasks.values());
                        }

                        int seenRows = 0;
                        while (rs.next()) {
                            seenRows++;
                            if (paged) {
                                if (seenRows <= offset) {
                                    continue;
                                }
                                if (rows.size() >= safePageSize) {
                                    hasMore = true;
                                    break;
                                }
                            }
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= columnCount; i++) {
                                String colName = columns.get(i - 1);
                                Object val = rs.getObject(i);
                                FormattedCell cell = formatCellValue(val, maxCellChars);
                                if (cell.truncated()) {
                                    truncatedCellsCount++;
                                }
                                String rawStr = cell.text();

                                SqlMaskingResolver.ResolvedMask resolvedMask = resolvedMasks.get(i - 1);
                                if (!isExplain && resolvedMask != null && !"NULL".equals(rawStr)) {
                                    String masked;
                                    if (resolvedMask.forceFullMask()) {
                                        masked = maskingEngine.mask(rawStr, "FULL", null, null);
                                    } else {
                                        DataMaskingRule rule = resolvedMask.rule();
                                        masked = maskingEngine.mask(rawStr, rule.getRuleType(), rule.getCustomRegex(), rule.getCustomReplacement());
                                    }
                                    row.put(colName, masked);
                                    maskedColumnsMap.put(colName, resolvedMask.displayRuleName());
                                } else {
                                    row.put(colName, rawStr);
                                }
                            }
                            rows.add(row);
                        }
                    }

                    if (!isExplain && sensitiveRowBudgetService != null && !rows.isEmpty()) {
                        String sensitivityLevel = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
                        sensitiveRowBudgetService.checkAndConsume(currentUser, sensitivityLevel, rows.size(),
                                instance.getId(), targetDb);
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
                            .page(paged ? safePage : 1)
                            .pageSize(paged ? safePageSize : requestedLimit)
                            .hasMore(hasMore)
                            .truncatedCellsCount(truncatedCellsCount)
                            .effectiveMaxRows(effectiveMaxRows)
                            .effectiveTimeoutSec(effectiveTimeoutSec)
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
                    .errorMessage(sanitizeDbError(e))
                    .routeNode(isRoutedToSlave ? "SLAVE" : "MASTER")
                    .build();
        }
    }

    /**
     * U1: 将底层数据库异常脱敏（去除 JDBC URL、密码、内网 IP/端口与 Java 堆栈）后返回可读的真实错误与修复提示。
     */
    public static String sanitizeDbError(Throwable e) {
        if (e == null) {
            return "查询执行失败，请检查 SQL 语法与表权限";
        }
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            if (root instanceof java.sql.SQLException) {
                break;
            }
            root = root.getCause();
        }
        String raw = root.getMessage();
        if (raw == null || raw.isBlank()) {
            raw = e.getMessage();
        }
        if (raw == null || raw.isBlank()) {
            return "查询执行失败，请检查 SQL 语法、表名与实例连通性";
        }
        // 脱敏敏感连接串、密码、IP:端口
        String cleaned = raw.replaceAll("jdbc:[a-zA-Z0-9:_\\-/.@?=&%]+", "[jdbc-url]")
                .replaceAll("(?i)(password|pwd|secret)\\s*=\\s*[^\\s,;'\"]+", "$1=***")
                .replaceAll("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d+)?\\b", "[db-host]")
                .replaceAll("[\\r\\n]+", " ")
                .trim();
        if (cleaned.length() > 220) {
            cleaned = cleaned.substring(0, 220) + "...";
        }

        String lower = cleaned.toLowerCase(Locale.ROOT);
        String hint;
        if (lower.contains("doesn't exist") || lower.contains("does not exist") || lower.contains("ora-00942")) {
            hint = "目标表或视图不存在，请确认已选中正确数据库并检查表名拼写";
        } else if (lower.contains("unknown column") || lower.contains("column") && lower.contains("does not exist") || lower.contains("ora-00904")) {
            hint = "查询字段不存在，请检查列名拼写或表别名";
        } else if (lower.contains("command denied") || lower.contains("permission denied") || lower.contains("access denied")) {
            hint = "数据库账号权限不足，请联系 DBA 核查只读权限";
        } else if (lower.contains("syntax") || lower.contains("ora-00933") || lower.contains("ora-00936")) {
            hint = "SQL 语法错误，请对照报错位置检查关键字与括号";
        } else if (lower.contains("timeout") || lower.contains("cancelled") || lower.contains("canceled") || lower.contains("max_execution_time")) {
            hint = "查询执行超时，请缩小查询范围、补充索引条件或调小 LIMIT";
        } else if (lower.contains("communications link failure") || lower.contains("connection refused") || lower.contains("could not connect")) {
            hint = "目标数据库连接中断或不可达，请检查实例状态";
        } else {
            hint = "数据库返回错误";
        }
        return hint + "：" + cleaned;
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

    public static DbType resolveDruidDbType(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return DbType.mysql;
        }
        return switch (dbType.trim().toLowerCase(Locale.ROOT)) {
            case "postgresql", "postgres", "pg", "opengauss", "kingbase" -> DbType.postgresql;
            case "oracle" -> DbType.oracle;
            case "dameng", "dm" -> DbType.dm;
            case "sqlite" -> DbType.sqlite;
            case "mssql", "sqlserver" -> DbType.sqlserver;
            default -> DbType.mysql;
        };
    }

    /**
     * S5/BH2: 严格 Fail-Closed 只读 SQL 校验（默认 MySQL 模式，保持向后兼容）
     */
    public static void validateReadOnlySql(String sql, boolean allowExplain) {
        validateReadOnlySql(sql, allowExplain, "mysql");
    }

    /**
     * S5/BH2: 方言感知严格 Fail-Closed 只读 SQL 校验（方言词法拆分 + 去注释防 EXPLAIN ANALYZE 绕过 + 对应方言 Druid AST 全覆盖校验）
     */
    public static void validateReadOnlySql(String sql, boolean allowExplain, String dbType) {
        String clean = stripLeadingComments(sql);
        if (clean.isEmpty()) {
            throw new BusinessException("A0400", "SQL 查询语句不能为空");
        }

        // 1. 使用方言感知的 SqlSplitUtils 切分，防止注释引号脱同步或 PostgreSQL \' 逃逸隐藏多语句
        List<String> splitStmts = SqlSplitUtils.split(clean, dbType);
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

        // 剥离所有 SQL 注释（保留字面量内部文本），彻底杜绝 EXPLAIN /*x*/ ANALYZE / EXPLAIN (/*x*/ ANALYZE) 绕过
        String noComments = SqlSplitUtils.stripComments(single, dbType).trim();
        String upperNoComments = noComments.toUpperCase(Locale.ROOT);
        if (upperNoComments.matches("(?is).*\\bINTO\\s+(OUTFILE|DUMPFILE)\\b.*")) {
            throw new BusinessException("A0403", "安全管控拦截：禁止使用 INTO OUTFILE / DUMPFILE！");
        }
        if (upperNoComments.matches("(?is)^EXPLAIN\\b.*")) {
            if (!allowExplain) {
                throw new BusinessException("A0403", "安全管控拦截：当前查询入口禁止直接执行 EXPLAIN 语句，请使用执行计划分析入口！");
            }
            if (containsExplainAnalyzeHeader(upperNoComments)) {
                throw new BusinessException("A0403", "安全管控拦截：禁止在只读查询中执行 EXPLAIN ANALYZE！");
            }
        }

        // 2. 强制按目标方言执行 Druid AST 解析（解析失败或非单条语句一律 fail-closed 拦截）
        DbType druidDbType = resolveDruidDbType(dbType);
        List<SQLStatement> parsed;
        try {
            parsed = SQLUtils.parseStatements(single, druidDbType);
        } catch (Exception parseEx) {
            throw new BusinessException("A0403", "安全管控拦截：SQL 语法无法通过只读 AST 校验，已拒绝执行！");
        }
        if (parsed == null || parsed.size() != 1) {
            throw new BusinessException("A0403", "安全管控拦截：仅允许单条合法只读 SQL 语句！");
        }

        validateReadOnlyAstStatement(parsed.get(0), allowExplain, druidDbType, upperNoComments);
    }

    private static boolean containsExplainAnalyzeHeader(String upperNoComments) {
        if (upperNoComments.matches("(?is)^EXPLAIN\\s+(?:FORMAT\\s*=\\s*\\w+\\s+)?ANALYZE\\b.*")) {
            return true;
        }
        if (upperNoComments.matches("(?is)^EXPLAIN\\s*\\([^)]*\\bANALYZE\\b[^)]*\\).*")) {
            return true;
        }
        // 提取 EXPLAIN 与首个内层查询关键词 (SELECT / WITH / TABLE / VALUES) 之间的头部选项
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b(SELECT|WITH|TABLE|VALUES)\\b")
                .matcher(upperNoComments);
        String header = m.find() ? upperNoComments.substring(0, m.start()) : upperNoComments;
        return header.matches("(?is)^EXPLAIN\\b.*\\bANALYZE\\b.*");
    }

    private static boolean isExplainAnalyzeAst(SQLExplainStatement explainStmt) {
        if (explainStmt == null) {
            return false;
        }
        if ("ANALYZE".equalsIgnoreCase(explainStmt.getType())) {
            return true;
        }
        if (explainStmt.getFormat() != null && explainStmt.getFormat().toUpperCase(Locale.ROOT).contains("ANALYZE")) {
            return true;
        }
        // 兼容可能携带 isAnalyze() 方法的方言子类
        try {
            java.lang.reflect.Method m = explainStmt.getClass().getMethod("isAnalyze");
            Object res = m.invoke(explainStmt);
            if (Boolean.TRUE.equals(res)) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private static void validateReadOnlyAstStatement(SQLStatement stmt, boolean allowExplain, DbType druidDbType, String upperNoComments) {
        if (stmt instanceof SQLExplainAnalyzeStatement) {
            throw new BusinessException("A0403", "安全管控拦截：禁止在只读查询中执行 EXPLAIN ANALYZE！");
        }
        if (stmt instanceof SQLSelectStatement selectStmt) {
            selectStmt.accept(new SQLASTVisitorAdapter() {
                @Override
                public boolean visit(SQLSelectQueryBlock qb) {
                    checkQueryBlockReadOnly(qb);
                    return true;
                }

                @Override
                public boolean visit(SQLInsertStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含 INSERT 写入操作！");
                }

                @Override
                public boolean visit(SQLUpdateStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含 UPDATE 写入操作！");
                }

                @Override
                public boolean visit(SQLDeleteStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含 DELETE 写入操作！");
                }

                @Override
                public boolean visit(SQLReplaceStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含 REPLACE 写入操作！");
                }

                @Override
                public boolean visit(SQLMergeStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到 SELECT/CTE 子查询包含 MERGE 写入操作！");
                }

                @Override
                public boolean visit(SQLCallStatement x) {
                    throw new BusinessException("A0403", "安全管控拦截：检测到只读查询包含存储过程调用！");
                }
            });
            SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(druidDbType);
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
            if (isExplainAnalyzeAst(explainStmt) || containsExplainAnalyzeHeader(upperNoComments)) {
                throw new BusinessException("A0403", "安全管控拦截：禁止在只读查询中执行 EXPLAIN ANALYZE！");
            }
            // MySQL 中 DESC table / DESCRIBE table 在 Druid 解析为 MySqlExplainStatement (isDescribe=true, tableName 非空且 inner 为空)
            if (explainStmt instanceof MySqlExplainStatement mysqlExplain
                    && mysqlExplain.getStatement() == null
                    && mysqlExplain.getTableName() != null) {
                if (mysqlExplain.isDescribe() || upperNoComments.startsWith("DESC ") || upperNoComments.startsWith("DESCRIBE ")) {
                    return;
                }
                if (!allowExplain) {
                    throw new BusinessException("A0403", "安全管控拦截：当前查询入口禁止直接执行 EXPLAIN 语句！");
                }
                return;
            }
            if (!allowExplain) {
                throw new BusinessException("A0403", "安全管控拦截：当前查询入口禁止直接执行 EXPLAIN 语句，请使用执行计划分析入口！");
            }
            SQLStatement inner = explainStmt.getStatement();
            if (!(inner instanceof SQLSelectStatement) || inner instanceof SQLDDLStatement) {
                throw new BusinessException("A0403", "安全管控拦截：EXPLAIN 仅允许分析只读 SELECT 查询语句！");
            }
            validateReadOnlyAstStatement(inner, false, druidDbType, upperNoComments);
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

    @FunctionalInterface
    private interface MetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(MetaSupplier supplier) {
        try {
            String v = supplier.get();
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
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
