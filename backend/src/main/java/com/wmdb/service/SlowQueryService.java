package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBetweenExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLCharExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQuery;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLSubqueryTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 慢查询采集、排行汇总与 AI 索引优化建议服务（F16）
 * <p>
 * 优先采集目标数据库原生慢查询指纹统计（MySQL/TiDB/OceanBase 读取 performance_schema.events_statements_summary_by_digest；
 * PostgreSQL/openGauss 读取 pg_stat_statements），若目标库未开启统计表或无权限，则自动平滑降级并聚合 Pacer 自身
 * query_audit_log 慢查询记录；同时支持结合 F9 表结构上下文与 AI 模型生成可执行索引优化 DDL 建议。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SlowQueryService {

    private static final Pattern NUMBER_LITERAL = Pattern.compile("\\b\\d+\\b");
    private static final Pattern STRING_LITERAL = Pattern.compile("'[^']*'");
    private static final Pattern MULTISPACE = Pattern.compile("\\s+");

    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final QueryAuditLogMapper queryAuditLogMapper;

    @Autowired(required = false)
    private AiService aiService;

    @Autowired(required = false)
    private AiSchemaContextService aiSchemaContextService;

    @Autowired(required = false)
    private AiQuotaService aiQuotaService;

    public Map<String, Object> analyzeSlowQueries(SysUser user, Long instanceId, String dbName, int limit, long minAvgMs) {
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        int safeLimit = Math.max(5, Math.min(limit > 0 ? limit : 30, 100));
        long safeMinMs = Math.max(0, minAvgMs);

        List<Map<String, Object>> digests = Collections.emptyList();
        String source = "QUERY_AUDIT_LOG";
        String notice = null;

        if (!NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType)) {
            try {
                if ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                    digests = fetchMysqlPerformanceSchema(instance, dbName, safeLimit, safeMinMs);
                    source = "PERFORMANCE_SCHEMA";
                } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType)) {
                    digests = fetchPgStatStatements(instance, safeLimit, safeMinMs);
                    source = "PG_STAT_STATEMENTS";
                }
            } catch (Exception e) {
                notice = "目标实例未开启原生慢日志统计视图或账号缺少查询权限（" + e.getMessage() + "），已自动切换为 Pacer 平台查询审计日志统计。";
                log.debug("SlowQuery native fetch fallback for instance {}: {}", instance.getName(), e.getMessage());
            }
        }

        if (digests.isEmpty() && !"PERFORMANCE_SCHEMA".equals(source) && !"PG_STAT_STATEMENTS".equals(source)) {
            digests = aggregateFromQueryAuditLog(instanceId, dbName, safeLimit, safeMinMs);
            source = "QUERY_AUDIT_LOG";
        } else if (digests.isEmpty()) {
            // 原生视图为空时再尝试补充平台查询日志
            List<Map<String, Object>> auditFallback = aggregateFromQueryAuditLog(instanceId, dbName, safeLimit, safeMinMs);
            if (!auditFallback.isEmpty()) {
                digests = auditFallback;
                source = "QUERY_AUDIT_LOG";
            }
        }

        long totalCalls = 0;
        double totalTimeMs = 0;
        long fullScanCount = 0;
        for (Map<String, Object> d : digests) {
            totalCalls += ((Number) d.getOrDefault("execCount", 0L)).longValue();
            totalTimeMs += ((Number) d.getOrDefault("totalMs", 0.0)).doubleValue();
            if (Boolean.TRUE.equals(d.get("fullScan"))) {
                fullScanCount++;
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instanceId", instance.getId());
        result.put("instanceName", instance.getName());
        result.put("dbType", dbType);
        result.put("source", source);
        result.put("notice", notice);
        result.put("digestCount", digests.size());
        result.put("totalCalls", totalCalls);
        result.put("totalTimeMs", Math.round(totalTimeMs * 100.0) / 100.0);
        result.put("fullScanCount", fullScanCount);
        result.put("items", digests);
        return result;
    }

    public Map<String, Object> adviseSlowSql(SysUser user, Long instanceId, String dbName, String sqlText, Map<String, Object> metrics) {
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "请提供需要分析优化的慢查询 SQL");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        List<String> heuristicSuggestions = buildHeuristicAdvice(sqlText, metrics);

        String aiAdvice = null;
        if (aiService != null) {
            try {
                if (aiQuotaService != null && user != null) {
                    aiQuotaService.consumeOrThrow(user);
                }
                String schemaContext = "";
                if (aiSchemaContextService != null && dbName != null && !dbName.isBlank()) {
                    schemaContext = aiSchemaContextService.loadPermittedSchemaContext(user, instanceId, dbName, null);
                }
                String systemPrompt = "你是资深数据库性能调优专家（DBA）。请针对给定的慢查询 SQL 和统计指标，给出：\n"
                        + "1. 性能瓶颈根因（是否全表扫描、隐式转换、排序/临时表、深分页等）；\n"
                        + "2. 可直接提交工单执行的精准索引创建 DDL（ALTER TABLE ... ADD INDEX ...）；\n"
                        + "3. SQL 改写建议与注意事项。请用简洁清晰的中文 Markdown 输出。";
                StringBuilder prompt = new StringBuilder();
                prompt.append("引擎类型：").append(instance.getDbType()).append("\n");
                if (dbName != null && !dbName.isBlank()) prompt.append("数据库：").append(dbName).append("\n");
                if (metrics != null && !metrics.isEmpty()) prompt.append("执行统计指标：").append(metrics).append("\n");
                if (!schemaContext.isBlank()) prompt.append("\n").append(schemaContext).append("\n");
                prompt.append("\n慢查询 SQL：\n").append(sqlText);
                aiAdvice = aiService.callLlm(systemPrompt, prompt.toString());
            } catch (Exception e) {
                log.debug("Slow query AI advisor fallback: {}", e.getMessage());
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("sqlText", sqlText);
        res.put("heuristicAdvice", heuristicSuggestions);
        res.put("aiAdvice", aiAdvice);
        return res;
    }

    public static String normalizeFingerprint(String sql) {
        if (sql == null) return "";
        String s = STRING_LITERAL.matcher(sql.trim()).replaceAll("?");
        s = NUMBER_LITERAL.matcher(s).replaceAll("?");
        s = MULTISPACE.matcher(s).replaceAll(" ");
        return s.length() > 400 ? s.substring(0, 400) + "..." : s;
    }

    public static List<String> buildHeuristicAdvice(String sql, Map<String, Object> metrics) {
        List<String> tips = new ArrayList<>();
        String upper = sql != null ? sql.toUpperCase(Locale.ROOT) : "";
        if (upper.contains("SELECT *")) {
            tips.add("避免使用 SELECT *，改为只查询业务必需字段，可利用覆盖索引减少回表 I/O。");
        }
        if (upper.contains("LIKE '%") || upper.contains("LIKE \"%" )) {
            tips.add("检测到前导通配符 LIKE '%...'，会导致 B+Tree 索引失效，建议改用前缀匹配或全文索引/ES。");
        }
        if (upper.contains(" ORDER BY ") && !upper.contains(" LIMIT ")) {
            tips.add("检测到无 LIMIT 的 ORDER BY 排序，易触发 Using filesort，建议补充索引覆盖排序列并加分页限制。");
        }
        if (upper.contains(" OR ")) {
            tips.add("WHERE 条件包含 OR，若两侧字段未分别建索引易退化为全表扫描，建议拆分为 UNION ALL 或建立联合索引。");
        }
        if (upper.contains(" LIMIT ") && upper.contains(",")) {
            tips.add("若存在大偏移量深分页（LIMIT offset, N），建议改用主键游标分页（WHERE id > last_id LIMIT N）。");
        }
        if (metrics != null && Boolean.TRUE.equals(metrics.get("fullScan"))) {
            tips.add("统计视图显示该 SQL 存在未使用索引的全表扫描，请优先为 WHERE 高选择性等值过滤列建立联合索引。");
        }
        if (tips.isEmpty()) {
            tips.add("建议结合 EXPLAIN 查看访问类型（type）与预估扫描行数（rows），确保 WHERE 过滤与 JOIN 关联列命中高区分度索引。");
        }
        return tips;
    }

    private List<Map<String, Object>> fetchMysqlPerformanceSchema(DbInstance instance, String dbName, int limit, long minAvgMs) throws Exception {
        String pwd = dbInstanceService.resolvePassword(instance);
        String url = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        StringBuilder sql = new StringBuilder(
                "SELECT SCHEMA_NAME, DIGEST_TEXT, COUNT_STAR, "
                        + "ROUND(SUM_TIMER_WAIT / 1000000000, 2) AS TOTAL_MS, "
                        + "ROUND(AVG_TIMER_WAIT / 1000000000, 2) AS AVG_MS, "
                        + "ROUND(MAX_TIMER_WAIT / 1000000000, 2) AS MAX_MS, "
                        + "SUM_ROWS_EXAMINED, SUM_ROWS_SENT, SUM_NO_INDEX_USED "
                        + "FROM performance_schema.events_statements_summary_by_digest "
                        + "WHERE DIGEST_TEXT IS NOT NULL ");
        if (dbName != null && !dbName.isBlank()) {
            sql.append("AND SCHEMA_NAME = ? ");
        }
        if (minAvgMs > 0) {
            sql.append("AND (AVG_TIMER_WAIT / 1000000000) >= ? ");
        }
        sql.append("ORDER BY SUM_TIMER_WAIT DESC LIMIT ?");

        List<Map<String, Object>> list = new ArrayList<>();
        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), pwd, 10);
             PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            ps.setQueryTimeout(10);
            int idx = 1;
            if (dbName != null && !dbName.isBlank()) {
                ps.setString(idx++, dbName.trim());
            }
            if (minAvgMs > 0) {
                ps.setLong(idx++, minAvgMs);
            }
            ps.setInt(idx, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("schemaName", rs.getString("SCHEMA_NAME"));
                    m.put("digestText", rs.getString("DIGEST_TEXT"));
                    m.put("execCount", rs.getLong("COUNT_STAR"));
                    m.put("totalMs", rs.getDouble("TOTAL_MS"));
                    m.put("avgMs", rs.getDouble("AVG_MS"));
                    m.put("maxMs", rs.getDouble("MAX_MS"));
                    m.put("rowsExamined", rs.getLong("SUM_ROWS_EXAMINED"));
                    m.put("rowsSent", rs.getLong("SUM_ROWS_SENT"));
                    m.put("fullScan", rs.getLong("SUM_NO_INDEX_USED") > 0);
                    list.add(m);
                }
            }
        }
        return list;
    }

    private List<Map<String, Object>> fetchPgStatStatements(DbInstance instance, int limit, long minAvgMs) throws Exception {
        String pwd = dbInstanceService.resolvePassword(instance);
        String url = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String sql = "SELECT query, calls, ROUND(total_exec_time::numeric, 2) AS total_ms, "
                + "ROUND(mean_exec_time::numeric, 2) AS avg_ms, ROUND(max_exec_time::numeric, 2) AS max_ms, rows "
                + "FROM pg_stat_statements WHERE mean_exec_time >= ? ORDER BY total_exec_time DESC LIMIT ?";
        List<Map<String, Object>> list = new ArrayList<>();
        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), pwd, 10);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(10);
            ps.setDouble(1, minAvgMs);
            ps.setInt(2, limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("schemaName", instance.getDatabaseName());
                    m.put("digestText", rs.getString("query"));
                    m.put("execCount", rs.getLong("calls"));
                    m.put("totalMs", rs.getDouble("total_ms"));
                    m.put("avgMs", rs.getDouble("avg_ms"));
                    m.put("maxMs", rs.getDouble("max_ms"));
                    m.put("rowsExamined", rs.getLong("rows"));
                    m.put("rowsSent", rs.getLong("rows"));
                    m.put("fullScan", false);
                    list.add(m);
                }
            }
        }
        return list;
    }

    private List<Map<String, Object>> aggregateFromQueryAuditLog(Long instanceId, String dbName, int limit, long minAvgMs) {
        QueryWrapper<QueryAuditLog> qw = new QueryWrapper<QueryAuditLog>()
                .eq("instance_id", instanceId)
                .orderByDesc("cost_ms")
                .last("LIMIT 500");
        String tid = TenantContextHolder.getTenantId();
        if (tid != null && !tid.isBlank()) {
            qw.eq("tenant_id", tid.trim());
        }
        if (dbName != null && !dbName.isBlank()) {
            qw.eq("db_name", dbName.trim());
        }
        List<QueryAuditLog> logs = queryAuditLogMapper.selectList(qw);
        Map<String, List<QueryAuditLog>> grouped = new LinkedHashMap<>();
        for (QueryAuditLog l : logs) {
            if (l.getSqlText() == null || l.getSqlText().isBlank()) continue;
            String fp = normalizeFingerprint(l.getSqlText());
            grouped.computeIfAbsent(fp, k -> new ArrayList<>()).add(l);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<QueryAuditLog>> e : grouped.entrySet()) {
            List<QueryAuditLog> items = e.getValue();
            long count = items.size();
            long totalMs = 0;
            long maxMs = 0;
            long totalRows = 0;
            for (QueryAuditLog it : items) {
                long c = it.getCostMs() != null ? it.getCostMs() : 0L;
                totalMs += c;
                if (c > maxMs) maxMs = c;
                totalRows += it.getResultRows() != null ? it.getResultRows() : 0;
            }
            double avgMs = count > 0 ? Math.round((totalMs * 100.0) / count) / 100.0 : 0.0;
            if (avgMs < minAvgMs) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("schemaName", items.get(0).getDbName());
            m.put("digestText", e.getKey());
            m.put("sampleSql", items.get(0).getSqlText());
            m.put("execCount", count);
            m.put("totalMs", (double) totalMs);
            m.put("avgMs", avgMs);
            m.put("maxMs", (double) maxMs);
            m.put("rowsExamined", totalRows);
            m.put("rowsSent", totalRows);
            m.put("fullScan", e.getKey().toUpperCase(Locale.ROOT).contains("SELECT *"));
            out.add(m);
        }
        out.sort((a, b) -> Double.compare(((Number) b.get("totalMs")).doubleValue(), ((Number) a.get("totalMs")).doubleValue()));
        return out.size() > limit ? out.subList(0, limit) : out;
    }

    // =========================================================================
    // 智能基数感知索引建议引擎（P5 Smart Cardinality Index Advisor）
    // =========================================================================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExistingIndexMeta {
        private String indexName;
        private boolean unique;
        private List<String> columns;
        private Map<String, Long> columnCardinalities;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TableSchemaMetadata {
        private String tableName;
        private long tableRows;
        private Set<String> columns;
        private Map<String, Long> columnCardinalities;
        private List<ExistingIndexMeta> existingIndexes;
    }

    private static final class TableClauseSignals {
        final String tableName;
        final LinkedHashSet<String> equalityCols = new LinkedHashSet<>();
        final LinkedHashSet<String> joinCols = new LinkedHashSet<>();
        final LinkedHashSet<String> rangeCols = new LinkedHashSet<>();
        final LinkedHashSet<String> groupByCols = new LinkedHashSet<>();
        final LinkedHashSet<String> orderByCols = new LinkedHashSet<>();

        TableClauseSignals(String tableName) {
            this.tableName = tableName;
        }
    }

    /**
     * 基于 SQL 语法树解析 + 目标实例实时索引/基数元数据（不可达时自动降级静态语法树分析）
     * 生成符合最左前缀法则的联合索引建议与冗余前缀索引清理方案。
     */
    public Map<String, Object> recommendIndexes(SysUser user, Long instanceId, String dbName, String sqlText) {
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "请提供需要诊断的 SQL 语句");
        }
        DbInstance instance = null;
        String dbType = "mysql";
        String effectiveDb = (dbName != null && !dbName.isBlank()) ? dbName.trim() : null;
        if (instanceId != null) {
            instance = dbInstanceService.requireInstanceAccess(instanceId, user);
            dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            if ((effectiveDb == null || effectiveDb.isBlank()) && instance.getDatabaseName() != null && !instance.getDatabaseName().isBlank()) {
                effectiveDb = instance.getDatabaseName().trim();
            }
        }

        // 先通过语法树提取涉及的表清单，再按需探测目标库元数据
        ParsedSqlContext parsed = parseSqlForIndexAdvisor(sqlText, dbType);
        Map<String, TableSchemaMetadata> liveMetadata = Collections.emptyMap();
        String metadataSource = "STATIC_AST";
        if (instance != null && !parsed.tables.isEmpty() && !NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType)) {
            Map<String, TableSchemaMetadata> fetched = fetchLiveTableMetadata(instance, dbType, effectiveDb, parsed.tables);
            if (!fetched.isEmpty()) {
                liveMetadata = fetched;
                metadataSource = "LIVE_SCHEMA";
            }
        }

        Map<String, Object> report = buildIndexAdvisorReport(parsed, dbType, effectiveDb, liveMetadata, metadataSource);
        report.put("instanceId", instanceId);
        report.put("instanceName", instance != null ? instance.getName() : null);
        return report;
    }

    /**
     * 纯函数式智能索引分析入口（支持注入表基数与现有索引元数据，便于离线分析与单元测试）。
     */
    public static Map<String, Object> analyzeIndexRecommendations(
            String sqlText,
            String dbType,
            String dbName,
            Map<String, TableSchemaMetadata> metadataMap) {
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "请提供需要诊断的 SQL 语句");
        }
        String safeDbType = (dbType == null || dbType.isBlank()) ? "mysql" : dbType.trim().toLowerCase(Locale.ROOT);
        ParsedSqlContext parsed = parseSqlForIndexAdvisor(sqlText, safeDbType);
        Map<String, TableSchemaMetadata> safeMeta = metadataMap != null ? metadataMap : Collections.emptyMap();
        String source = safeMeta.isEmpty() ? "STATIC_AST" : "LIVE_SCHEMA";
        return buildIndexAdvisorReport(parsed, safeDbType, dbName, safeMeta, source);
    }

    private static final class ParsedSqlContext {
        final LinkedHashSet<String> tables = new LinkedHashSet<>();
        final Map<String, String> aliasToTable = new LinkedHashMap<>();
        final Map<String, TableClauseSignals> tableSignals = new LinkedHashMap<>();
        final List<String> warnings = new ArrayList<>();
        boolean hasLimit = false;
        String detectedSchema = null;

        TableClauseSignals signalOf(String tableName) {
            return tableSignals.computeIfAbsent(tableName, TableClauseSignals::new);
        }
    }

    private static ParsedSqlContext parseSqlForIndexAdvisor(String sqlText, String dbType) {
        DbType dialect = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(sqlText, dialect);
        } catch (Exception e) {
            throw new BusinessException("A0400", "SQL 语法解析失败，无法生成索引建议：" + (e.getMessage() != null ? e.getMessage() : "语法无效"));
        }
        if (statements == null || statements.isEmpty()) {
            throw new BusinessException("A0400", "未解析到有效的 SQL 语句");
        }

        ParsedSqlContext ctx = new ParsedSqlContext();
        for (SQLStatement stmt : statements) {
            if (stmt instanceof SQLSelectStatement selectStmt) {
                inspectSelect(selectStmt.getSelect(), ctx);
            } else if (stmt instanceof SQLUpdateStatement updateStmt) {
                collectTableSources(updateStmt.getTableSource(), ctx);
                if (updateStmt.getWhere() != null) {
                    extractWherePredicates(updateStmt.getWhere(), ctx, false);
                }
                if (updateStmt.getOrderBy() != null) {
                    extractOrderBy(updateStmt.getOrderBy(), ctx);
                }
            } else if (stmt instanceof SQLDeleteStatement deleteStmt) {
                collectTableSources(deleteStmt.getTableSource(), ctx);
                if (deleteStmt.getWhere() != null) {
                    extractWherePredicates(deleteStmt.getWhere(), ctx, false);
                }
                if (deleteStmt instanceof com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement mySqlDelete
                        && mySqlDelete.getOrderBy() != null) {
                    extractOrderBy(mySqlDelete.getOrderBy(), ctx);
                }
            }
        }
        return ctx;
    }

    private static void inspectSelect(SQLSelect select, ParsedSqlContext ctx) {
        if (select == null) return;
        inspectSelectQuery(select.getQuery(), ctx);
        if (select.getOrderBy() != null) {
            extractOrderBy(select.getOrderBy(), ctx);
        }
    }

    private static void inspectSelectQuery(SQLSelectQuery query, ParsedSqlContext ctx) {
        if (query instanceof SQLSelectQueryBlock qb) {
            if (qb.getLimit() != null) {
                ctx.hasLimit = true;
            }
            collectTableSources(qb.getFrom(), ctx);
            if (qb.getWhere() != null) {
                extractWherePredicates(qb.getWhere(), ctx, false);
            }
            SQLSelectGroupByClause groupBy = qb.getGroupBy();
            if (groupBy != null && groupBy.getItems() != null) {
                for (SQLExpr item : groupBy.getItems()) {
                    ColumnRef ref = extractColumnRef(item);
                    if (ref != null) {
                        String tbl = resolveTableForColumn(ref, ctx, null);
                        if (tbl != null) {
                            ctx.signalOf(tbl).groupByCols.add(ref.column);
                        }
                    }
                }
            }
            if (qb.getOrderBy() != null) {
                extractOrderBy(qb.getOrderBy(), ctx);
            }
        } else if (query instanceof SQLUnionQuery uq) {
            inspectSelectQuery(uq.getLeft(), ctx);
            inspectSelectQuery(uq.getRight(), ctx);
        }
    }

    private static void collectTableSources(SQLTableSource ts, ParsedSqlContext ctx) {
        if (ts == null) return;
        if (ts instanceof SQLExprTableSource ets) {
            String rawTable = stripQuotes(ets.getTableName());
            if (rawTable != null && !rawTable.isBlank()) {
                String normTable = rawTable.toLowerCase(Locale.ROOT);
                ctx.tables.add(normTable);
                ctx.aliasToTable.put(normTable, normTable);
                if (ets.getSchema() != null && !ets.getSchema().isBlank() && ctx.detectedSchema == null) {
                    ctx.detectedSchema = stripQuotes(ets.getSchema());
                }
                if (ets.getAlias() != null && !ets.getAlias().isBlank()) {
                    ctx.aliasToTable.put(stripQuotes(ets.getAlias()).toLowerCase(Locale.ROOT), normTable);
                }
                ctx.signalOf(normTable);
            }
        } else if (ts instanceof SQLJoinTableSource jts) {
            collectTableSources(jts.getLeft(), ctx);
            collectTableSources(jts.getRight(), ctx);
            if (jts.getCondition() != null) {
                extractWherePredicates(jts.getCondition(), ctx, true);
            }
        } else if (ts instanceof SQLSubqueryTableSource sub) {
            inspectSelect(sub.getSelect(), ctx);
        }
    }

    private static void extractOrderBy(SQLOrderBy orderBy, ParsedSqlContext ctx) {
        if (orderBy == null || orderBy.getItems() == null) return;
        for (SQLSelectOrderByItem item : orderBy.getItems()) {
            if (item == null || item.getExpr() == null) continue;
            if (item.getExpr() instanceof SQLMethodInvokeExpr fn) {
                String fnName = fn.getMethodName() != null ? fn.getMethodName().toLowerCase(Locale.ROOT) : "";
                if ("rand".equals(fnName) || "random".equals(fnName)) {
                    ctx.warnings.add("检测到 ORDER BY RAND() 随机排序，无法利用 B+Tree 索引且会触发全量临时表排序。");
                }
                continue;
            }
            ColumnRef ref = extractColumnRef(item.getExpr());
            if (ref != null) {
                String tbl = resolveTableForColumn(ref, ctx, null);
                if (tbl != null) {
                    ctx.signalOf(tbl).orderByCols.add(ref.column);
                }
            }
        }
    }

    private static void extractWherePredicates(SQLExpr expr, ParsedSqlContext ctx, boolean isJoinCondition) {
        if (expr == null) return;
        if (expr instanceof SQLBinaryOpExpr bin) {
            SQLBinaryOperator op = bin.getOperator();
            if (op == SQLBinaryOperator.BooleanAnd) {
                extractWherePredicates(bin.getLeft(), ctx, isJoinCondition);
                extractWherePredicates(bin.getRight(), ctx, isJoinCondition);
                return;
            }
            if (op == SQLBinaryOperator.BooleanOr) {
                if (!ctx.warnings.contains("WHERE 条件包含 OR，可能触发索引合并或退化为全表扫描，建议评估改写为 UNION ALL 或 IN。")) {
                    ctx.warnings.add("WHERE 条件包含 OR，可能触发索引合并或退化为全表扫描，建议评估改写为 UNION ALL 或 IN。");
                }
                extractWherePredicates(bin.getLeft(), ctx, isJoinCondition);
                extractWherePredicates(bin.getRight(), ctx, isJoinCondition);
                return;
            }

            // 检测索引列被函数包裹的反模式
            if (bin.getLeft() instanceof SQLMethodInvokeExpr fnLeft && containsColumnExpr(fnLeft)) {
                String fnName = fnLeft.getMethodName();
                ctx.warnings.add("检测到过滤列被函数 " + fnName + "(...) 包裹，可能导致 B+Tree 索引失效，建议改写为范围比较。");
                return;
            }

            ColumnRef leftCol = extractColumnRef(bin.getLeft());
            ColumnRef rightCol = extractColumnRef(bin.getRight());

            // 两个列相比较（JOIN ON a.uid = b.id 或 WHERE 隐式关联）
            if (leftCol != null && rightCol != null) {
                if (op == SQLBinaryOperator.Equality || op == SQLBinaryOperator.LessThanOrEqualOrGreaterThan) {
                    String leftTbl = resolveTableForColumn(leftCol, ctx, null);
                    String rightTbl = resolveTableForColumn(rightCol, ctx, null);
                    if (leftTbl != null) {
                        if (isJoinCondition || !leftTbl.equals(rightTbl)) {
                            ctx.signalOf(leftTbl).joinCols.add(leftCol.column);
                        } else {
                            ctx.signalOf(leftTbl).equalityCols.add(leftCol.column);
                        }
                    }
                    if (rightTbl != null) {
                        if (isJoinCondition || !rightTbl.equals(leftTbl)) {
                            ctx.signalOf(rightTbl).joinCols.add(rightCol.column);
                        } else {
                            ctx.signalOf(rightTbl).equalityCols.add(rightCol.column);
                        }
                    }
                }
                return;
            }

            ColumnRef targetCol = leftCol != null ? leftCol : rightCol;
            SQLExpr valueSide = leftCol != null ? bin.getRight() : bin.getLeft();
            if (targetCol == null) {
                return;
            }
            String tbl = resolveTableForColumn(targetCol, ctx, null);
            if (tbl == null) return;
            TableClauseSignals sig = ctx.signalOf(tbl);

            if (op == SQLBinaryOperator.Equality
                    || op == SQLBinaryOperator.LessThanOrEqualOrGreaterThan
                    || op == SQLBinaryOperator.Is) {
                if (isJoinCondition) {
                    sig.joinCols.add(targetCol.column);
                } else {
                    sig.equalityCols.add(targetCol.column);
                }
            } else if (op == SQLBinaryOperator.GreaterThan
                    || op == SQLBinaryOperator.GreaterThanOrEqual
                    || op == SQLBinaryOperator.LessThan
                    || op == SQLBinaryOperator.LessThanOrEqual) {
                sig.rangeCols.add(targetCol.column);
            } else if (op == SQLBinaryOperator.Like || op == SQLBinaryOperator.ILike) {
                String patternText = (valueSide instanceof SQLCharExpr ce) ? ce.getText() : null;
                if (patternText != null && patternText.startsWith("%")) {
                    ctx.warnings.add("字段 `" + targetCol.column + "` 使用前导通配符 LIKE '" + patternText + "'，无法命中 B+Tree 索引。");
                } else {
                    sig.rangeCols.add(targetCol.column);
                }
            } else if (op == SQLBinaryOperator.NotEqual || op == SQLBinaryOperator.LessThanOrGreater) {
                ctx.warnings.add("字段 `" + targetCol.column + "` 使用不等值判断（!= / <>），索引过滤效率偏低。");
            }
            return;
        }
        if (expr instanceof SQLInListExpr inExpr) {
            ColumnRef col = extractColumnRef(inExpr.getExpr());
            if (col != null) {
                if (inExpr.isNot()) {
                    ctx.warnings.add("字段 `" + col.column + "` 使用 NOT IN，可能导致索引退化，建议改写为 NOT EXISTS 或关联过滤。");
                } else {
                    String tbl = resolveTableForColumn(col, ctx, null);
                    if (tbl != null) {
                        ctx.signalOf(tbl).equalityCols.add(col.column);
                    }
                }
            }
            return;
        }
        if (expr instanceof SQLBetweenExpr betweenExpr) {
            ColumnRef col = extractColumnRef(betweenExpr.getTestExpr());
            if (col != null && !betweenExpr.isNot()) {
                String tbl = resolveTableForColumn(col, ctx, null);
                if (tbl != null) {
                    ctx.signalOf(tbl).rangeCols.add(col.column);
                }
            }
        }
    }

    private static boolean containsColumnExpr(SQLMethodInvokeExpr fn) {
        if (fn == null || fn.getArguments() == null) return false;
        for (SQLExpr arg : fn.getArguments()) {
            if (extractColumnRef(arg) != null) return true;
            if (arg instanceof SQLMethodInvokeExpr nested && containsColumnExpr(nested)) return true;
        }
        return false;
    }

    private record ColumnRef(String qualifier, String column) {}

    private static ColumnRef extractColumnRef(SQLExpr expr) {
        if (expr instanceof SQLPropertyExpr prop) {
            String owner = prop.getOwnerName() != null ? stripQuotes(prop.getOwnerName()).toLowerCase(Locale.ROOT) : null;
            String col = stripQuotes(prop.getName());
            if (col != null && !col.isBlank() && !"*".equals(col)) {
                return new ColumnRef(owner, col.toLowerCase(Locale.ROOT));
            }
        } else if (expr instanceof SQLIdentifierExpr id) {
            String col = stripQuotes(id.getName());
            if (col != null && !col.isBlank() && !"*".equals(col)) {
                String upper = col.toUpperCase(Locale.ROOT);
                if (!"NULL".equals(upper) && !"TRUE".equals(upper) && !"FALSE".equals(upper)) {
                    return new ColumnRef(null, col.toLowerCase(Locale.ROOT));
                }
            }
        }
        return null;
    }

    private static String resolveTableForColumn(ColumnRef ref, ParsedSqlContext ctx, Map<String, TableSchemaMetadata> metaMap) {
        if (ref == null) return null;
        if (ref.qualifier != null && ctx.aliasToTable.containsKey(ref.qualifier)) {
            return ctx.aliasToTable.get(ref.qualifier);
        }
        if (ctx.tables.size() == 1) {
            return ctx.tables.iterator().next();
        }
        if (metaMap != null && !metaMap.isEmpty()) {
            for (String tbl : ctx.tables) {
                TableSchemaMetadata meta = metaMap.get(tbl);
                if (meta != null && meta.getColumns() != null && meta.getColumns().contains(ref.column)) {
                    return tbl;
                }
            }
        }
        return ctx.tables.isEmpty() ? null : ctx.tables.iterator().next();
    }

    private static Map<String, Object> buildIndexAdvisorReport(
            ParsedSqlContext ctx,
            String dbType,
            String dbName,
            Map<String, TableSchemaMetadata> metadataMap,
            String metadataSource) {

        String targetDb = (dbName != null && !dbName.isBlank()) ? dbName.trim() : ctx.detectedSchema;
        List<Map<String, Object>> recommendations = new ArrayList<>();
        List<Map<String, Object>> redundantIndexes = new ArrayList<>();
        Map<String, Object> existingIndexesView = new LinkedHashMap<>();

        for (String table : ctx.tables) {
            TableClauseSignals sig = ctx.tableSignals.get(table);
            TableSchemaMetadata meta = findTableMeta(metadataMap, table);
            List<ExistingIndexMeta> existing = (meta != null && meta.getExistingIndexes() != null)
                    ? meta.getExistingIndexes() : Collections.emptyList();

            List<Map<String, Object>> existingList = new ArrayList<>();
            for (ExistingIndexMeta idx : existing) {
                Map<String, Object> im = new LinkedHashMap<>();
                im.put("indexName", idx.getIndexName());
                im.put("unique", idx.isUnique());
                im.put("columns", idx.getColumns());
                existingList.add(im);
            }
            existingIndexesView.put(table, existingList);

            // 1. 检测现有索引之间的冗余前缀关系
            Set<String> alreadyFlaggedRedundant = detectExistingRedundantIndexes(table, targetDb, dbType, existing, redundantIndexes);

            if (sig == null) continue;

            // 2. 合并等值过滤与 JOIN 关联列，按基数/选择性降序排布（最左前缀原则核心）
            LinkedHashSet<String> eqAndJoin = new LinkedHashSet<>();
            eqAndJoin.addAll(sig.equalityCols);
            eqAndJoin.addAll(sig.joinCols);

            List<String> sortedEq = new ArrayList<>(eqAndJoin);
            sortedEq.sort((c1, c2) -> Long.compare(
                    resolveSelectivityScore(c2, meta),
                    resolveSelectivityScore(c1, meta)));

            // 3. 依次追加范围列或排序/分组列（范围查询阻断后续列的 B+Tree 有序性）
            LinkedHashSet<String> orderedCols = new LinkedHashSet<>(sortedEq);
            List<String> sortedRange = new ArrayList<>(sig.rangeCols);
            sortedRange.sort((c1, c2) -> Long.compare(
                    resolveSelectivityScore(c2, meta),
                    resolveSelectivityScore(c1, meta)));

            boolean hasRange = !sortedRange.isEmpty();
            if (!hasRange) {
                orderedCols.addAll(sig.groupByCols);
                orderedCols.addAll(sig.orderByCols);
            } else {
                orderedCols.addAll(sortedRange);
            }

            List<String> candidateCols = new ArrayList<>(orderedCols);
            if (candidateCols.size() > 5) {
                candidateCols = new ArrayList<>(candidateCols.subList(0, 5));
            }
            if (candidateCols.isEmpty()) {
                continue;
            }

            // 4. 若已有索引最左前缀完整覆盖本次推荐列，则跳过重复建索引
            ExistingIndexMeta coveringExisting = findCoveringPrefixIndex(existing, candidateCols);
            if (coveringExisting != null) {
                ctx.warnings.add(String.format("表 `%s` 已有索引 `%s`(%s) 满足最左前缀覆盖，无需重复创建索引。",
                        table, coveringExisting.getIndexName(), String.join(", ", coveringExisting.getColumns())));
                continue;
            }

            // 5. 计算推荐星级（1..3）、预计扫描行数降幅与可执行 DDL
            int stars = computeStars(sortedEq, sortedRange, sig.groupByCols, sig.orderByCols, meta);
            int reductionPct = computeEstimatedReductionPct(stars, sortedEq, sortedRange, sig.orderByCols, meta);
            String indexName = buildSafeIndexName(table, candidateCols);
            String ddl = buildCreateIndexDdl(dbType, targetDb, table, indexName, candidateCols);
            String reason = buildRecommendationReason(table, sortedEq, sortedRange, sig.groupByCols, sig.orderByCols, meta, metadataSource);

            Map<String, Long> colCardMap = new LinkedHashMap<>();
            for (String col : candidateCols) {
                if (meta != null && meta.getColumnCardinalities() != null && meta.getColumnCardinalities().containsKey(col)) {
                    colCardMap.put(col, meta.getColumnCardinalities().get(col));
                }
            }

            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("tableName", table);
            rec.put("indexName", indexName);
            rec.put("columns", candidateCols);
            rec.put("stars", stars);
            rec.put("estimatedReductionPct", reductionPct);
            rec.put("ddl", ddl);
            rec.put("reason", reason);
            rec.put("equalityColumns", sortedEq);
            rec.put("rangeColumns", sortedRange);
            rec.put("groupByColumns", new ArrayList<>(sig.groupByCols));
            rec.put("orderByColumns", new ArrayList<>(sig.orderByCols));
            rec.put("cardinalityMap", colCardMap);
            recommendations.add(rec);

            // 6. 检测新推荐索引创建后会被完全覆盖（前缀冗余）的既有普通索引
            for (ExistingIndexMeta idx : existing) {
                if (idx.isUnique() || "PRIMARY".equalsIgnoreCase(idx.getIndexName())) continue;
                String key = idx.getIndexName().toLowerCase(Locale.ROOT);
                if (alreadyFlaggedRedundant.contains(key)) continue;
                if (isStrictPrefix(idx.getColumns(), candidateCols)) {
                    alreadyFlaggedRedundant.add(key);
                    Map<String, Object> sup = new LinkedHashMap<>();
                    sup.put("tableName", table);
                    sup.put("redundantIndex", idx.getIndexName());
                    sup.put("redundantColumns", idx.getColumns());
                    sup.put("coveredByIndex", indexName);
                    sup.put("coveredByColumns", candidateCols);
                    sup.put("type", "SUPERSEDED_BY_RECOMMENDATION");
                    sup.put("dropDdl", buildDropIndexDdl(dbType, targetDb, table, idx.getIndexName()));
                    sup.put("reason", String.format("创建推荐联合索引 `%s`(%s) 后，既有索引 `%s`(%s) 将成为冗余左前缀，建议评估合并清理以降低写入开销。",
                            indexName, String.join(", ", candidateCols),
                            idx.getIndexName(), String.join(", ", idx.getColumns())));
                    redundantIndexes.add(sup);
                }
            }
        }

        // 按推荐星级与预计降幅排序，最高价值建议置顶
        recommendations.sort((a, b) -> {
            int cmpStars = Integer.compare(((Number) b.get("stars")).intValue(), ((Number) a.get("stars")).intValue());
            if (cmpStars != 0) return cmpStars;
            return Integer.compare(((Number) b.get("estimatedReductionPct")).intValue(), ((Number) a.get("estimatedReductionPct")).intValue());
        });

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dbName", targetDb);
        report.put("dbType", dbType);
        report.put("metadataSource", metadataSource);
        report.put("tables", new ArrayList<>(ctx.tables));
        report.put("recommendations", recommendations);
        report.put("redundantIndexes", redundantIndexes);
        report.put("warnings", ctx.warnings);
        report.put("existingIndexes", existingIndexesView);
        return report;
    }

    private static Set<String> detectExistingRedundantIndexes(
            String table,
            String dbName,
            String dbType,
            List<ExistingIndexMeta> existing,
            List<Map<String, Object>> out) {
        Set<String> reported = new HashSet<>();
        if (existing == null || existing.size() < 2) return reported;
        for (ExistingIndexMeta a : existing) {
            if (a == null || a.getColumns() == null || a.getColumns().isEmpty()) continue;
            if ("PRIMARY".equalsIgnoreCase(a.getIndexName()) || a.isUnique()) continue;
            for (ExistingIndexMeta b : existing) {
                if (b == null || a == b || b.getColumns() == null || b.getColumns().isEmpty()) continue;
                if (a.getIndexName().equalsIgnoreCase(b.getIndexName())) continue;
                boolean redundant = isStrictPrefix(a.getColumns(), b.getColumns())
                        || (sameColumnList(a.getColumns(), b.getColumns())
                        && (b.isUnique() || "PRIMARY".equalsIgnoreCase(b.getIndexName()) || a.getIndexName().compareTo(b.getIndexName()) > 0));
                if (redundant && reported.add(a.getIndexName().toLowerCase(Locale.ROOT))) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("tableName", table);
                    item.put("redundantIndex", a.getIndexName());
                    item.put("redundantColumns", a.getColumns());
                    item.put("coveredByIndex", b.getIndexName());
                    item.put("coveredByColumns", b.getColumns());
                    item.put("type", "EXISTING_REDUNDANT");
                    item.put("dropDdl", buildDropIndexDdl(dbType, dbName, table, a.getIndexName()));
                    item.put("reason", String.format("索引 `%s`(%s) 是既有索引 `%s`(%s) 的左前缀（或重复索引），可直接由后者替代，清理后可减少写入维护成本与空间占用。",
                            a.getIndexName(), String.join(", ", a.getColumns()),
                            b.getIndexName(), String.join(", ", b.getColumns())));
                    out.add(item);
                    break;
                }
            }
        }
        return reported;
    }

    private static ExistingIndexMeta findCoveringPrefixIndex(List<ExistingIndexMeta> existing, List<String> recommendedCols) {
        if (existing == null || recommendedCols.isEmpty()) return null;
        for (ExistingIndexMeta idx : existing) {
            if (idx == null || idx.getColumns() == null || idx.getColumns().size() < recommendedCols.size()) continue;
            boolean match = true;
            for (int i = 0; i < recommendedCols.size(); i++) {
                if (!idx.getColumns().get(i).equalsIgnoreCase(recommendedCols.get(i))) {
                    match = false;
                    break;
                }
            }
            if (match) return idx;
        }
        return null;
    }

    private static boolean isStrictPrefix(List<String> shorter, List<String> longer) {
        if (shorter == null || longer == null || shorter.isEmpty() || shorter.size() >= longer.size()) {
            return false;
        }
        for (int i = 0; i < shorter.size(); i++) {
            if (!shorter.get(i).equalsIgnoreCase(longer.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameColumnList(List<String> a, List<String> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }

    private static long resolveSelectivityScore(String column, TableSchemaMetadata meta) {
        if (meta != null && meta.getColumnCardinalities() != null) {
            Long card = meta.getColumnCardinalities().get(column);
            if (card != null && card > 0) {
                return card;
            }
            for (Map.Entry<String, Long> e : meta.getColumnCardinalities().entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(column) && e.getValue() != null && e.getValue() > 0) {
                    return e.getValue();
                }
            }
        }
        // 静态启发式区分度估算（无实时库元数据时）
        String c = column != null ? column.toLowerCase(Locale.ROOT) : "";
        if (c.equals("id") || c.endsWith("_id") || c.endsWith("_uid") || c.contains("uuid")
                || c.endsWith("_no") || c.endsWith("_code") || c.contains("order_sn")
                || c.contains("email") || c.contains("phone") || c.contains("mobile") || c.contains("trace")) {
            return 100_000L;
        }
        if (c.contains("tenant") || c.contains("org") || c.contains("merchant") || c.contains("shop")
                || c.contains("biz") || c.contains("user") || c.contains("account")) {
            return 20_000L;
        }
        if (c.contains("status") || c.contains("state") || c.contains("type") || c.contains("flag")
                || c.contains("deleted") || c.contains("enabled") || c.contains("gender") || c.startsWith("is_")) {
            return 10L;
        }
        return 1_000L;
    }

    private static int computeStars(List<String> eqCols, List<String> rangeCols,
                                    Set<String> groupCols, Set<String> orderCols,
                                    TableSchemaMetadata meta) {
        if (!eqCols.isEmpty()) {
            long topCard = resolveSelectivityScore(eqCols.get(0), meta);
            if (topCard >= 500L || eqCols.size() >= 2 || !rangeCols.isEmpty() || !orderCols.isEmpty() || !groupCols.isEmpty()) {
                return 3;
            }
            return 2;
        }
        if (!rangeCols.isEmpty() || !groupCols.isEmpty()) {
            return 2;
        }
        return 1;
    }

    private static int computeEstimatedReductionPct(int stars, List<String> eqCols, List<String> rangeCols,
                                                    Set<String> orderCols, TableSchemaMetadata meta) {
        if (stars >= 3) {
            int base = 85;
            if (eqCols.size() >= 2) base += 5;
            if (!rangeCols.isEmpty() || !orderCols.isEmpty()) base += 4;
            if (meta != null && meta.getTableRows() > 100_000) base += 2;
            return Math.min(96, base);
        }
        if (stars == 2) {
            return !rangeCols.isEmpty() ? 65 : 58;
        }
        return 35;
    }

    private static String buildSafeIndexName(String table, List<String> cols) {
        StringBuilder sb = new StringBuilder("idx_").append(sanitizeIndexToken(table));
        for (String col : cols) {
            sb.append('_').append(sanitizeIndexToken(col));
        }
        String raw = sb.toString();
        if (raw.length() <= 60) {
            return raw;
        }
        return raw.substring(0, 51) + "_" + Integer.toHexString(raw.hashCode() & 0xfffffff);
    }

    private static String sanitizeIndexToken(String token) {
        if (token == null) return "col";
        return token.replaceAll("[^A-Za-z0-9_]", "");
    }

    private static String buildCreateIndexDdl(String dbType, String dbName, String table, String indexName, List<String> cols) {
        String qTable = quoteAdvisorIdent(dbType, table);
        String qualifiedTable = (dbName != null && !dbName.isBlank())
                ? quoteAdvisorIdent(dbType, dbName) + "." + qTable
                : qTable;
        StringBuilder colExpr = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) colExpr.append(", ");
            colExpr.append(quoteAdvisorIdent(dbType, cols.get(i)));
        }
        return "CREATE INDEX " + quoteAdvisorIdent(dbType, indexName) + " ON " + qualifiedTable + " (" + colExpr + ");";
    }

    private static String buildDropIndexDdl(String dbType, String dbName, String table, String indexName) {
        String norm = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        if ("postgresql".equals(norm) || "postgres".equals(norm) || "opengauss".equals(norm) || "kingbase".equals(norm)) {
            return "DROP INDEX IF EXISTS " + quoteAdvisorIdent(dbType, indexName) + ";";
        }
        String qTable = quoteAdvisorIdent(dbType, table);
        String qualifiedTable = (dbName != null && !dbName.isBlank())
                ? quoteAdvisorIdent(dbType, dbName) + "." + qTable
                : qTable;
        return "ALTER TABLE " + qualifiedTable + " DROP INDEX " + quoteAdvisorIdent(dbType, indexName) + ";";
    }

    private static String quoteAdvisorIdent(String dbType, String ident) {
        String clean = sanitizeIndexToken(ident);
        String norm = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        return switch (norm) {
            case "postgresql", "postgres", "opengauss", "kingbase", "oracle", "dameng" -> "\"" + clean + "\"";
            case "sqlserver" -> "[" + clean + "]";
            default -> "`" + clean + "`";
        };
    }

    private static String buildRecommendationReason(
            String table,
            List<String> sortedEq,
            List<String> sortedRange,
            Set<String> groupCols,
            Set<String> orderCols,
            TableSchemaMetadata meta,
            String metadataSource) {
        StringBuilder sb = new StringBuilder();
        sb.append("遵循最左前缀原则为表 `").append(table).append("` 设计联合索引：");
        if (!sortedEq.isEmpty()) {
            sb.append("将等值/关联列 (").append(String.join(", ", sortedEq)).append(") 置前并按区分度降序排列");
        }
        if (!sortedRange.isEmpty()) {
            if (!sortedEq.isEmpty()) sb.append("，");
            sb.append("范围过滤列 (").append(String.join(", ", sortedRange)).append(") 紧随其后");
            if (!orderCols.isEmpty()) {
                sb.append("（因存在范围条件，ORDER BY 列未追加在范围列后）");
            }
        } else if (!groupCols.isEmpty() || !orderCols.isEmpty()) {
            if (!sortedEq.isEmpty()) sb.append("，");
            List<String> sortPart = new ArrayList<>();
            sortPart.addAll(groupCols);
            sortPart.addAll(orderCols);
            sb.append("尾随分组/排序列 (").append(String.join(", ", sortPart)).append(") 以消除 Using filesort");
        }
        sb.append("LIVE_SCHEMA".equals(metadataSource) ? "（基于目标实例实时基数统计）" : "（基于静态语法树与字段选择性启发式估算）");
        sb.append("。");
        if (meta != null && meta.getTableRows() > 0) {
            sb.append("当前估算表行数约 ").append(meta.getTableRows()).append(" 行。");
        }
        return sb.toString();
    }

    private static TableSchemaMetadata findTableMeta(Map<String, TableSchemaMetadata> map, String table) {
        if (map == null || table == null) return null;
        if (map.containsKey(table)) return map.get(table);
        for (Map.Entry<String, TableSchemaMetadata> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(table)) {
                return e.getValue();
            }
        }
        return null;
    }

    private Map<String, TableSchemaMetadata> fetchLiveTableMetadata(
            DbInstance instance, String dbType, String dbName, Set<String> tables) {
        Map<String, TableSchemaMetadata> result = new LinkedHashMap<>();
        String pwd = dbInstanceService.resolvePassword(instance);
        String rawUrl = (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().isBlank())
                ? instance.getReadOnlyJdbcUrl().trim() : instance.getJdbcUrl();
        String url = (dbName != null && !dbName.isBlank())
                ? JdbcUrlSecurityValidator.withDatabase(dbType, rawUrl, dbName) : rawUrl;
        String norm = dbType.toLowerCase(Locale.ROOT);

        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), pwd, 8)) {
            if ("mysql".equals(norm) || "mariadb".equals(norm) || "tidb".equals(norm) || "oceanbase".equals(norm)) {
                String schema = (dbName != null && !dbName.isBlank()) ? dbName : conn.getCatalog();
                if (schema == null || schema.isBlank()) return result;
                for (String table : tables) {
                    TableSchemaMetadata meta = loadMysqlTableMeta(conn, schema, table);
                    if (meta != null) {
                        result.put(table.toLowerCase(Locale.ROOT), meta);
                    }
                }
            } else if ("postgresql".equals(norm) || "postgres".equals(norm) || "opengauss".equals(norm) || "kingbase".equals(norm)) {
                for (String table : tables) {
                    TableSchemaMetadata meta = loadPgTableMeta(conn, table);
                    if (meta != null) {
                        result.put(table.toLowerCase(Locale.ROOT), meta);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Index advisor live metadata lookup fallback to static AST for instance {}: {}",
                    instance.getName(), e.getMessage());
            return Collections.emptyMap();
        }
        return result;
    }

    private TableSchemaMetadata loadMysqlTableMeta(Connection conn, String schema, String table) throws Exception {
        Set<String> cols = new LinkedHashSet<>();
        Map<String, Long> cardinalities = new LinkedHashMap<>();
        long tableRows = 0L;

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_ROWS FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ? AND LOWER(TABLE_NAME) = LOWER(?) LIMIT 1")) {
            ps.setQueryTimeout(5);
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    tableRows = Math.max(0L, rs.getLong(1));
                }
            }
        }

        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_SCHEMA = ? AND LOWER(TABLE_NAME) = LOWER(?) ORDER BY ORDINAL_POSITION")) {
            ps.setQueryTimeout(5);
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String c = rs.getString(1);
                    if (c != null) cols.add(c.toLowerCase(Locale.ROOT));
                }
            }
        }

        Map<String, ExistingIndexMeta> idxMap = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME, CARDINALITY "
                        + "FROM INFORMATION_SCHEMA.STATISTICS "
                        + "WHERE TABLE_SCHEMA = ? AND LOWER(TABLE_NAME) = LOWER(?) "
                        + "ORDER BY INDEX_NAME, SEQ_IN_INDEX")) {
            ps.setQueryTimeout(5);
            ps.setString(1, schema);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String idxName = rs.getString("INDEX_NAME");
                    boolean unique = rs.getInt("NON_UNIQUE") == 0;
                    String colName = rs.getString("COLUMN_NAME");
                    long card = rs.getLong("CARDINALITY");
                    if (idxName == null || colName == null) continue;
                    String normCol = colName.toLowerCase(Locale.ROOT);
                    ExistingIndexMeta meta = idxMap.computeIfAbsent(idxName, k -> ExistingIndexMeta.builder()
                            .indexName(k)
                            .unique(unique)
                            .columns(new ArrayList<>())
                            .columnCardinalities(new LinkedHashMap<>())
                            .build());
                    meta.getColumns().add(normCol);
                    meta.getColumnCardinalities().put(normCol, card);
                    if (card > 0) {
                        cardinalities.merge(normCol, card, Math::max);
                    }
                }
            }
        }

        if (cols.isEmpty() && idxMap.isEmpty()) {
            return null;
        }
        return TableSchemaMetadata.builder()
                .tableName(table.toLowerCase(Locale.ROOT))
                .tableRows(tableRows)
                .columns(cols)
                .columnCardinalities(cardinalities)
                .existingIndexes(new ArrayList<>(idxMap.values()))
                .build();
    }

    private TableSchemaMetadata loadPgTableMeta(Connection conn, String table) throws Exception {
        Set<String> cols = new LinkedHashSet<>();
        Map<String, Long> cardinalities = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT attname, n_distinct FROM pg_stats WHERE LOWER(tablename) = LOWER(?)")) {
            ps.setQueryTimeout(5);
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString(1);
                    double nd = rs.getDouble(2);
                    if (col != null) {
                        String normCol = col.toLowerCase(Locale.ROOT);
                        cols.add(normCol);
                        long est = nd < 0 ? Math.round(Math.abs(nd) * 100_000.0) : Math.round(nd);
                        if (est > 0) cardinalities.put(normCol, est);
                    }
                }
            }
        }
        if (cols.isEmpty()) return null;
        return TableSchemaMetadata.builder()
                .tableName(table.toLowerCase(Locale.ROOT))
                .tableRows(0L)
                .columns(cols)
                .columnCardinalities(cardinalities)
                .existingIndexes(Collections.emptyList())
                .build();
    }

    private static String stripQuotes(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if ((s.startsWith("`") && s.endsWith("`"))
                || (s.startsWith("\"") && s.endsWith("\""))
                || (s.startsWith("[") && s.endsWith("]"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
