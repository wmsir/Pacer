package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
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
}
