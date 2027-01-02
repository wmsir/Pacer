package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLCreateTableStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.stat.TableStat;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ColumnLineageEdgeMapper;
import com.wmdb.mapper.DataMaskingRuleMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.model.ColumnLineageEdge;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 数据资产与表级血缘图谱服务
 * <p>
 * 基于当前真实纳管的数据库实例、脱敏规则、目标库外键关系、视图定义引用及最近审计 SQL
 * 实时汇总资产总览并聚合节点与关系边血缘图谱。
 * </p>
 */
@Slf4j
@Service
public class DataAssetService {

    private static final int PROBE_TIMEOUT_SEC = 10;
    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    private static final Pattern FALLBACK_FROM_JOIN_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN)\\s+[`\"]?(?:[A-Za-z0-9_$]+\\.)?([A-Za-z0-9_$]{1,64})[`\"]?");

    private final DbInstanceMapper dbInstanceMapper;
    private final DataMaskingRuleMapper dataMaskingRuleMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final ColumnLineageEdgeMapper columnLineageEdgeMapper;

    /**
     * 兼容既有 2 参构造（供离线单元测试直接实例化）
     */
    public DataAssetService(DbInstanceMapper dbInstanceMapper,
                            DataMaskingRuleMapper dataMaskingRuleMapper) {
        this(dbInstanceMapper, dataMaskingRuleMapper, null, null, null, null, null);
    }

    /**
     * 兼容既有 6 参构造
     */
    public DataAssetService(DbInstanceMapper dbInstanceMapper,
                            DataMaskingRuleMapper dataMaskingRuleMapper,
                            DbInstanceService dbInstanceService,
                            TargetDataSourceManager targetDataSourceManager,
                            QueryAuditLogMapper queryAuditLogMapper,
                            SqlAuditLogMapper sqlAuditLogMapper) {
        this(dbInstanceMapper, dataMaskingRuleMapper, dbInstanceService,
                targetDataSourceManager, queryAuditLogMapper, sqlAuditLogMapper, null);
    }

    @Autowired
    public DataAssetService(DbInstanceMapper dbInstanceMapper,
                            DataMaskingRuleMapper dataMaskingRuleMapper,
                            @Autowired(required = false) DbInstanceService dbInstanceService,
                            @Autowired(required = false) TargetDataSourceManager targetDataSourceManager,
                            @Autowired(required = false) QueryAuditLogMapper queryAuditLogMapper,
                            @Autowired(required = false) SqlAuditLogMapper sqlAuditLogMapper,
                            @Autowired(required = false) ColumnLineageEdgeMapper columnLineageEdgeMapper) {
        this.dbInstanceMapper = dbInstanceMapper;
        this.dataMaskingRuleMapper = dataMaskingRuleMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.queryAuditLogMapper = queryAuditLogMapper;
        this.sqlAuditLogMapper = sqlAuditLogMapper;
        this.columnLineageEdgeMapper = columnLineageEdgeMapper;
    }

    /**
     * 获取数据库资产真实总览（按已纳管实例与脱敏规则实时统计）
     */
    public Map<String, Object> getAssetOverview() {
        return getAssetOverview(null);
    }

    /**
     * 按当前用户可见范围与租户隔离统计资产真实总览
     */
    public Map<String, Object> getAssetOverview(SysUser user) {
        List<DbInstance> instances;
        if (user != null && dbInstanceService != null) {
            instances = dbInstanceService.listInstancesForUser(user);
        } else {
            instances = dbInstanceMapper.selectList(
                    new QueryWrapper<DbInstance>().select("id", "db_type", "env", "status", "database_name"));
        }
        if (instances == null) {
            instances = Collections.emptyList();
        }

        long activeInstances = 0L;
        Set<String> configuredDatabases = new HashSet<>();
        Map<String, Long> dbTypeDistribution = new LinkedHashMap<>();
        Map<String, Long> envDistribution = new LinkedHashMap<>();
        Set<Long> visibleInstanceIds = new HashSet<>();

        for (DbInstance inst : instances) {
            if (inst == null) continue;
            if (inst.getId() != null) {
                visibleInstanceIds.add(inst.getId());
            }
            if (!"DISABLED".equalsIgnoreCase(inst.getStatus())) {
                activeInstances++;
            }
            if (inst.getDatabaseName() != null && !inst.getDatabaseName().isBlank()) {
                configuredDatabases.add(inst.getId() + ":" + inst.getDatabaseName().trim().toLowerCase(Locale.ROOT));
            }
            String dbType = (inst.getDbType() != null && !inst.getDbType().isBlank())
                    ? inst.getDbType().trim().toLowerCase(Locale.ROOT)
                    : "mysql";
            dbTypeDistribution.merge(dbType, 1L, Long::sum);
            String env = (inst.getEnv() != null && !inst.getEnv().isBlank())
                    ? inst.getEnv().trim().toUpperCase(Locale.ROOT)
                    : "UNKNOWN";
            envDistribution.merge(env, 1L, Long::sum);
        }

        long maskingRuleCount = 0L;
        try {
            QueryWrapper<DataMaskingRule> ruleQw = new QueryWrapper<DataMaskingRule>().eq("status", 1);
            if (user != null) {
                ruleQw.eq("tenant_id", resolveTenantId(user));
                if (!visibleInstanceIds.isEmpty()) {
                    ruleQw.in("instance_id", visibleInstanceIds);
                } else {
                    ruleQw.eq("instance_id", -1L);
                }
            }
            Long cnt = dataMaskingRuleMapper.selectCount(ruleQw);
            maskingRuleCount = cnt != null ? cnt : 0L;
        } catch (Exception e) {
            log.debug("统计生效脱敏规则失败: {}", e.getMessage());
        }

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("instanceCount", instances.size());
        overview.put("activeInstanceCount", activeInstances);
        overview.put("databaseCount", configuredDatabases.size());
        overview.put("maskingRuleCount", maskingRuleCount);
        overview.put("dbTypeDistribution", dbTypeDistribution);
        overview.put("envDistribution", envDistribution);
        overview.put("metadataHarvested", activeInstances > 0);
        return overview;
    }

    /**
     * 兼容历史仅按表名调用的血缘接口（未指定实例时不编造关系）
     */
    public List<Map<String, String>> analyzeDataLineage(String tableName) {
        log.debug("Data lineage requested for table [{}] without target instance", tableName);
        return Collections.emptyList();
    }

    /**
     * 真实聚合目标库外键关系、视图定义引用与最近审计 SQL 关联边，返回 nodes + edges 血缘图谱
     */
    public Map<String, Object> getLineage(Long instanceId, String dbName) {
        return getLineage(null, instanceId, dbName, null);
    }

    public Map<String, Object> getLineage(SysUser user, Long instanceId, String dbName, String focusTable) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = (user != null && dbInstanceService != null)
                ? dbInstanceService.requireInstanceAccess(instanceId, user)
                : dbInstanceMapper.selectById(instanceId);
        if (instance == null) {
            throw new BusinessException("A0404", "目标数据库实例不存在或无权访问");
        }

        String targetDb = (dbName != null && !dbName.isBlank())
                ? dbName.trim()
                : (instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        if (!targetDb.isEmpty() && !SAFE_IDENTIFIER.matcher(targetDb).matches()) {
            throw new BusinessException("A0400", "非法数据库名称标识符：" + targetDb);
        }
        String focus = (focusTable != null && !focusTable.isBlank()) ? focusTable.trim().toLowerCase(Locale.ROOT) : "";
        if (!focus.isEmpty() && !SAFE_IDENTIFIER.matcher(focus).matches()) {
            throw new BusinessException("A0400", "非法表名标识符：" + focusTable);
        }

        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String tenantId = resolveTenantId(user);

        List<LineageEdgeSpec> fkEdges = new ArrayList<>();
        List<LineageEdgeSpec> viewEdges = new ArrayList<>();
        Set<String> viewNodeNames = new LinkedHashSet<>();
        Set<String> discoveredTableNames = new LinkedHashSet<>();
        String probeStatus = "LIVE_PROBED";
        String probeMessage = "已实时采集外键约束、视图引用与近期审计 SQL 关联血缘";

        // 1 & 2. 目标库真实采集外键关系 + 视图定义引用
        if (targetDataSourceManager != null && dbInstanceService != null && !targetDb.isEmpty()
                && !isNoSqlEngine(dbType)) {
            String password = dbInstanceService.resolvePassword(instance);
            String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), targetDb);
            try (Connection conn = targetDataSourceManager.getConnection(
                    instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
                if (isMysqlFamily(dbType)) {
                    harvestMysqlMetadataLineage(conn, targetDb, dbType, discoveredTableNames, viewNodeNames, fkEdges, viewEdges);
                } else if (isPostgresFamily(dbType)) {
                    harvestPostgresMetadataLineage(conn, targetDb, dbType, discoveredTableNames, viewNodeNames, fkEdges, viewEdges);
                } else {
                    probeStatus = "AUDIT_ONLY_DEGRADED";
                    probeMessage = "当前数据库引擎仅聚合审计日志血缘关系";
                }
            } catch (Exception ex) {
                log.warn("实时采集实例 {} ({}) 血缘元数据失败，降级使用审计 SQL 血缘: {}", instance.getId(), targetDb, ex.getMessage());
                probeStatus = "AUDIT_ONLY_DEGRADED";
                probeMessage = "目标库元数据暂不可达，已展示基于历史审计 SQL 聚合的血缘关系";
            }
        } else {
            probeStatus = "AUDIT_ONLY_DEGRADED";
            probeMessage = targetDb.isEmpty()
                    ? "未指定具体库名，仅聚合实例级历史审计 SQL 血缘关系"
                    : "已聚合历史审计 SQL 血缘关系";
        }

        // 3. 聚合最近审计 SQL 关联边（query_audit_log + sql_audit_log）
        List<LineageEdgeSpec> auditEdges = collectAuditSqlLineageEdges(tenantId, instanceId, targetDb, dbType);

        // 4. 标记脱敏敏感表
        Set<String> sensitiveTables = loadSensitiveTables(tenantId, instanceId, targetDb);

        Map<String, Object> graph = buildLineageGraph(
                instance, targetDb, focus, discoveredTableNames, viewNodeNames,
                sensitiveTables, fkEdges, viewEdges, auditEdges, probeStatus, probeMessage
        );
        Map<String, Object> colSummary = buildColumnLineageSummaryInternal(tenantId, instanceId, targetDb, focus);
        graph.put("columnLineageSummary", colSummary);
        graph.put("columnLineageEdges", colSummary.get("edges"));
        return graph;
    }

    /**
     * 查询当前实例/库/表关联的字段级血缘统计摘要（与 V16 column_lineage_edge 台账联动）
     */
    public Map<String, Object> getColumnLineageSummary(SysUser user, Long instanceId, String dbName, String tableName) {
        if (instanceId != null && user != null && dbInstanceService != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        String targetDb = dbName != null ? dbName.trim() : "";
        if (!targetDb.isEmpty() && !SAFE_IDENTIFIER.matcher(targetDb).matches()) {
            throw new BusinessException("A0400", "非法数据库名称标识符：" + targetDb);
        }
        String targetTable = tableName != null ? tableName.trim().toLowerCase(Locale.ROOT) : "";
        if (!targetTable.isEmpty() && !SAFE_IDENTIFIER.matcher(targetTable).matches()) {
            throw new BusinessException("A0400", "非法表名标识符：" + tableName);
        }
        return buildColumnLineageSummaryInternal(resolveTenantId(user), instanceId, targetDb, targetTable);
    }

    private Map<String, Object> buildColumnLineageSummaryInternal(String tenantId, Long instanceId,
                                                                  String targetDb, String targetTable) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("instanceId", instanceId);
        summary.put("dbName", targetDb);
        summary.put("tableName", targetTable);
        if (columnLineageEdgeMapper == null) {
            summary.put("totalColumnEdges", 0);
            summary.put("sensitiveColumnEdges", 0);
            summary.put("downstreamTargetTypes", Collections.emptyMap());
            summary.put("edges", Collections.emptyList());
            return summary;
        }
        try {
            QueryWrapper<ColumnLineageEdge> qw = new QueryWrapper<ColumnLineageEdge>()
                    .eq("tenant_id", tenantId)
                    .orderByDesc("updated_at")
                    .orderByDesc("id")
                    .last("LIMIT 200");
            if (instanceId != null) qw.eq("source_instance_id", instanceId);
            if (targetDb != null && !targetDb.isBlank()) qw.eq("source_db", targetDb);
            if (targetTable != null && !targetTable.isBlank()) qw.eq("source_table", targetTable);

            List<ColumnLineageEdge> rows = columnLineageEdgeMapper.selectList(qw);
            if (rows == null) rows = Collections.emptyList();

            int sensitiveCount = 0;
            Map<String, Integer> byTargetType = new LinkedHashMap<>();
            List<Map<String, Object>> edgeMaps = new ArrayList<>(rows.size());
            for (ColumnLineageEdge e : rows) {
                if (e.getInheritedMaskLevel() != null && !e.getInheritedMaskLevel().isBlank()) {
                    sensitiveCount++;
                }
                String tType = e.getTargetType() != null && !e.getTargetType().isBlank() ? e.getTargetType() : "SQL_QUERY";
                byTargetType.merge(tType, 1, Integer::sum);

                Map<String, Object> em = new LinkedHashMap<>();
                em.put("id", e.getId());
                em.put("sourceTable", e.getSourceTable());
                em.put("sourceColumn", e.getSourceColumn());
                em.put("targetType", tType);
                em.put("targetName", e.getTargetName());
                em.put("targetColumn", e.getTargetColumn());
                em.put("transformExpr", e.getTransformExpr());
                em.put("inheritedMaskLevel", e.getInheritedMaskLevel());
                edgeMaps.add(em);
            }
            summary.put("totalColumnEdges", edgeMaps.size());
            summary.put("sensitiveColumnEdges", sensitiveCount);
            summary.put("downstreamTargetTypes", byTargetType);
            summary.put("edges", edgeMaps);
        } catch (Exception ex) {
            log.debug("汇总字段级血缘摘要失败: {}", ex.getMessage());
            summary.put("totalColumnEdges", 0);
            summary.put("sensitiveColumnEdges", 0);
            summary.put("downstreamTargetTypes", Collections.emptyMap());
            summary.put("edges", Collections.emptyList());
        }
        return summary;
    }

    private void harvestMysqlMetadataLineage(Connection conn,
                                             String targetDb,
                                             String dbType,
                                             Set<String> tableNames,
                                             Set<String> viewNames,
                                             List<LineageEdgeSpec> fkEdges,
                                             List<LineageEdgeSpec> viewEdges) throws Exception {
        // 外键关系：REFERENCED_TABLE_NAME -> TABLE_NAME
        String fkSql = "SELECT TABLE_NAME, COLUMN_NAME, REFERENCED_TABLE_NAME, REFERENCED_COLUMN_NAME " +
                "FROM information_schema.KEY_COLUMN_USAGE " +
                "WHERE TABLE_SCHEMA = ? AND REFERENCED_TABLE_NAME IS NOT NULL LIMIT 500";
        try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, targetDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String child = normalizeObjName(rs.getString(1));
                    String childCol = safeStr(rs.getString(2));
                    String parent = normalizeObjName(rs.getString(3));
                    String parentCol = safeStr(rs.getString(4));
                    if (!child.isEmpty() && !parent.isEmpty() && !child.equals(parent)) {
                        tableNames.add(child);
                        tableNames.add(parent);
                        fkEdges.add(new LineageEdgeSpec(parent, child, "FOREIGN_KEY", parentCol + " → " + childCol, 1));
                    }
                }
            }
        }

        // 视图定义引用：sourceTable -> viewName
        String viewSql = "SELECT TABLE_NAME, VIEW_DEFINITION FROM information_schema.VIEWS WHERE TABLE_SCHEMA = ? LIMIT 200";
        try (PreparedStatement ps = conn.prepareStatement(viewSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, targetDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String viewName = normalizeObjName(rs.getString(1));
                    String def = rs.getString(2);
                    if (viewName.isEmpty()) continue;
                    viewNames.add(viewName);
                    for (String src : extractReferencedTablesFromSql(def, dbType)) {
                        if (!src.equals(viewName)) {
                            tableNames.add(src);
                            viewEdges.add(new LineageEdgeSpec(src, viewName, "VIEW_REF", "视图引用", 1));
                        }
                    }
                }
            }
        }
    }

    private void harvestPostgresMetadataLineage(Connection conn,
                                                String targetDb,
                                                String dbType,
                                                Set<String> tableNames,
                                                Set<String> viewNames,
                                                List<LineageEdgeSpec> fkEdges,
                                                List<LineageEdgeSpec> viewEdges) throws Exception {
        String fkSql = "SELECT tc.table_name, kcu.column_name, ccu.table_name AS foreign_table_name, ccu.column_name AS foreign_column_name " +
                "FROM information_schema.table_constraints tc " +
                "JOIN information_schema.key_column_usage kcu ON tc.constraint_name = kcu.constraint_name AND tc.table_schema = kcu.table_schema " +
                "JOIN information_schema.constraint_column_usage ccu ON ccu.constraint_name = tc.constraint_name AND ccu.table_schema = tc.table_schema " +
                "WHERE tc.constraint_type = 'FOREIGN KEY' AND tc.table_schema IN (?, 'public') LIMIT 500";
        try (PreparedStatement ps = conn.prepareStatement(fkSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, targetDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String child = normalizeObjName(rs.getString(1));
                    String childCol = safeStr(rs.getString(2));
                    String parent = normalizeObjName(rs.getString(3));
                    String parentCol = safeStr(rs.getString(4));
                    if (!child.isEmpty() && !parent.isEmpty() && !child.equals(parent)) {
                        tableNames.add(child);
                        tableNames.add(parent);
                        fkEdges.add(new LineageEdgeSpec(parent, child, "FOREIGN_KEY", parentCol + " → " + childCol, 1));
                    }
                }
            }
        }

        String viewSql = "SELECT table_name, view_definition FROM information_schema.views WHERE table_schema IN (?, 'public') LIMIT 200";
        try (PreparedStatement ps = conn.prepareStatement(viewSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            ps.setString(1, targetDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String viewName = normalizeObjName(rs.getString(1));
                    String def = rs.getString(2);
                    if (viewName.isEmpty()) continue;
                    viewNames.add(viewName);
                    for (String src : extractReferencedTablesFromSql(def, dbType)) {
                        if (!src.equals(viewName)) {
                            tableNames.add(src);
                            viewEdges.add(new LineageEdgeSpec(src, viewName, "VIEW_REF", "视图引用", 1));
                        }
                    }
                }
            }
        }
    }

    private List<LineageEdgeSpec> collectAuditSqlLineageEdges(String tenantId, Long instanceId, String targetDb, String dbType) {
        List<LineageEdgeSpec> edges = new ArrayList<>();
        if (queryAuditLogMapper != null) {
            try {
                QueryWrapper<QueryAuditLog> qw = new QueryWrapper<QueryAuditLog>()
                        .eq("tenant_id", tenantId)
                        .eq("instance_id", instanceId)
                        .orderByDesc("id")
                        .last("LIMIT 200");
                if (targetDb != null && !targetDb.isBlank()) {
                    qw.eq("db_name", targetDb);
                }
                List<QueryAuditLog> logs = queryAuditLogMapper.selectList(qw);
                if (logs != null) {
                    for (QueryAuditLog q : logs) {
                        if (q != null && q.getSqlText() != null) {
                            edges.addAll(extractAuditSqlLineageEdges(q.getSqlText(), dbType));
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取查询审计日志构建血缘边失败: {}", e.getMessage());
            }
        }
        if (sqlAuditLogMapper != null) {
            try {
                List<SqlAuditLog> sqlLogs = sqlAuditLogMapper.selectList(
                        new QueryWrapper<SqlAuditLog>()
                                .eq("tenant_id", tenantId)
                                .orderByDesc("id")
                                .last("LIMIT 100"));
                if (sqlLogs != null) {
                    for (SqlAuditLog sl : sqlLogs) {
                        if (sl != null && sl.getExecuteSql() != null) {
                            edges.addAll(extractAuditSqlLineageEdges(sl.getExecuteSql(), dbType));
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取执行审计日志构建血缘边失败: {}", e.getMessage());
            }
        }
        return edges;
    }

    private Set<String> loadSensitiveTables(String tenantId, Long instanceId, String targetDb) {
        Set<String> set = new HashSet<>();
        if (dataMaskingRuleMapper == null) return set;
        try {
            QueryWrapper<DataMaskingRule> qw = new QueryWrapper<DataMaskingRule>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", instanceId)
                    .eq("status", 1);
            if (targetDb != null && !targetDb.isBlank()) {
                qw.eq("db_name", targetDb);
            }
            List<DataMaskingRule> rules = dataMaskingRuleMapper.selectList(qw);
            if (rules != null) {
                for (DataMaskingRule r : rules) {
                    String tbl = normalizeObjName(r.getTableName());
                    if (!tbl.isEmpty()) set.add(tbl);
                }
            }
        } catch (Exception ignored) {
        }
        return set;
    }

    // =========================================================================
    // 纯函数血缘 SQL 解析与图谱组装
    // =========================================================================

    public record LineageEdgeSpec(String source, String target, String relationType, String label, int weight) {
    }

    /**
     * 从任意 SQL 文本中提取引用的来源表集合
     */
    public static Set<String> extractReferencedTablesFromSql(String sql, String dbType) {
        Set<String> tables = new LinkedHashSet<>();
        if (sql == null || sql.isBlank()) {
            return tables;
        }
        try {
            DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, druidType);
            if (stmts != null) {
                for (SQLStatement s : stmts) {
                    SchemaStatVisitor v = SQLUtils.createSchemaStatVisitor(druidType);
                    s.accept(v);
                    for (TableStat.Name name : v.getTables().keySet()) {
                        String norm = normalizeObjName(name.getName());
                        if (!norm.isEmpty()) tables.add(norm);
                    }
                }
            }
        } catch (Exception ignored) {
            Matcher m = FALLBACK_FROM_JOIN_PATTERN.matcher(sql);
            while (m.find()) {
                String norm = normalizeObjName(m.group(1));
                if (!norm.isEmpty()) tables.add(norm);
            }
        }
        return tables;
    }

    /**
     * 从审计 SQL 提取数据流向边（INSERT...SELECT / CTAS）与关联查询边（JOIN）
     */
    public static List<LineageEdgeSpec> extractAuditSqlLineageEdges(String sql, String dbType) {
        if (sql == null || sql.isBlank()) {
            return Collections.emptyList();
        }
        List<LineageEdgeSpec> out = new ArrayList<>();
        try {
            DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, druidType);
            if (stmts == null) return out;
            for (SQLStatement stmt : stmts) {
                SchemaStatVisitor v = SQLUtils.createSchemaStatVisitor(druidType);
                stmt.accept(v);
                if (stmt instanceof SQLInsertStatement insertStmt && insertStmt.getQuery() != null) {
                    String dst = insertStmt.getTableName() != null
                            ? normalizeObjName(insertStmt.getTableName().getSimpleName())
                            : "";
                    for (Map.Entry<TableStat.Name, TableStat> e : v.getTables().entrySet()) {
                        String tbl = normalizeObjName(e.getKey().getName());
                        if (!dst.isEmpty() && !tbl.isEmpty() && !tbl.equals(dst) && e.getValue().getSelectCount() > 0) {
                            out.add(new LineageEdgeSpec(tbl, dst, "DATA_FLOW", "写入流转", 1));
                        }
                    }
                } else if (stmt instanceof SQLCreateTableStatement createStmt && createStmt.getSelect() != null) {
                    String dst = createStmt.getTableName() != null ? normalizeObjName(createStmt.getTableName()) : "";
                    for (Map.Entry<TableStat.Name, TableStat> e : v.getTables().entrySet()) {
                        String tbl = normalizeObjName(e.getKey().getName());
                        if (!dst.isEmpty() && !tbl.isEmpty() && !tbl.equals(dst) && e.getValue().getSelectCount() > 0) {
                            out.add(new LineageEdgeSpec(tbl, dst, "DATA_FLOW", "建表派生", 1));
                        }
                    }
                } else if (stmt instanceof SQLSelectStatement) {
                    List<String> selected = new ArrayList<>();
                    for (Map.Entry<TableStat.Name, TableStat> e : v.getTables().entrySet()) {
                        if (e.getValue().getSelectCount() > 0) {
                            String tbl = normalizeObjName(e.getKey().getName());
                            if (!tbl.isEmpty() && !selected.contains(tbl)) {
                                selected.add(tbl);
                            }
                        }
                    }
                    if (selected.size() >= 2 && selected.size() <= 8) {
                        for (int i = 0; i < selected.size() - 1; i++) {
                            out.add(new LineageEdgeSpec(selected.get(i), selected.get(i + 1), "SQL_JOIN", "审计关联查询", 1));
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /**
     * 汇总去重节点与关系边，生成可视化血缘图谱结构
     */
    public static Map<String, Object> buildLineageGraph(DbInstance instance,
                                                        String dbName,
                                                        String focusTable,
                                                        Set<String> tableNames,
                                                        Set<String> viewNames,
                                                        Set<String> sensitiveTables,
                                                        List<LineageEdgeSpec> fkEdges,
                                                        List<LineageEdgeSpec> viewEdges,
                                                        List<LineageEdgeSpec> auditEdges,
                                                        String probeStatus,
                                                        String probeMessage) {
        Map<String, LineageEdgeSpec> mergedEdges = new LinkedHashMap<>();
        List<LineageEdgeSpec> allRaw = new ArrayList<>();
        if (fkEdges != null) allRaw.addAll(fkEdges);
        if (viewEdges != null) allRaw.addAll(viewEdges);
        if (auditEdges != null) allRaw.addAll(auditEdges);

        for (LineageEdgeSpec edge : allRaw) {
            if (edge == null || edge.source().isEmpty() || edge.target().isEmpty() || edge.source().equals(edge.target())) {
                continue;
            }
            String key = edge.source() + "->" + edge.target() + "|" + edge.relationType();
            LineageEdgeSpec prev = mergedEdges.get(key);
            if (prev == null) {
                mergedEdges.put(key, edge);
            } else {
                mergedEdges.put(key, new LineageEdgeSpec(prev.source(), prev.target(), prev.relationType(), prev.label(), prev.weight() + edge.weight()));
            }
        }

        // 若指定聚焦表，仅保留与其直接/二度连通的子图
        Collection<LineageEdgeSpec> activeEdges = mergedEdges.values();
        if (focusTable != null && !focusTable.isBlank()) {
            Set<String> hop1 = new HashSet<>();
            hop1.add(focusTable);
            for (LineageEdgeSpec e : activeEdges) {
                if (e.source().equals(focusTable)) hop1.add(e.target());
                if (e.target().equals(focusTable)) hop1.add(e.source());
            }
            List<LineageEdgeSpec> filtered = new ArrayList<>();
            for (LineageEdgeSpec e : activeEdges) {
                if (hop1.contains(e.source()) || hop1.contains(e.target())) {
                    filtered.add(e);
                }
            }
            activeEdges = filtered;
        }

        Set<String> allNodeIds = new LinkedHashSet<>();
        if (focusTable == null || focusTable.isBlank()) {
            if (tableNames != null) allNodeIds.addAll(tableNames);
            if (viewNames != null) allNodeIds.addAll(viewNames);
        } else {
            allNodeIds.add(focusTable);
        }
        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, Integer> outDegree = new HashMap<>();
        int fkCount = 0;
        int viewCount = 0;
        int auditCount = 0;

        List<Map<String, Object>> edgeMaps = new ArrayList<>();
        int edgeSeq = 1;
        for (LineageEdgeSpec e : activeEdges) {
            allNodeIds.add(e.source());
            allNodeIds.add(e.target());
            outDegree.merge(e.source(), 1, Integer::sum);
            inDegree.merge(e.target(), 1, Integer::sum);
            switch (e.relationType()) {
                case "FOREIGN_KEY" -> fkCount++;
                case "VIEW_REF" -> viewCount++;
                default -> auditCount++;
            }
            Map<String, Object> em = new LinkedHashMap<>();
            em.put("id", "e" + (edgeSeq++));
            em.put("source", e.source());
            em.put("target", e.target());
            em.put("relationType", e.relationType());
            em.put("label", e.label());
            em.put("weight", e.weight());
            edgeMaps.add(em);
        }

        List<Map<String, Object>> nodeMaps = new ArrayList<>();
        for (String id : allNodeIds) {
            boolean isView = viewNames != null && viewNames.contains(id);
            Map<String, Object> nm = new LinkedHashMap<>();
            nm.put("id", id);
            nm.put("name", id);
            nm.put("type", isView ? "VIEW" : "TABLE");
            nm.put("schema", dbName != null ? dbName : "");
            nm.put("inDegree", inDegree.getOrDefault(id, 0));
            nm.put("outDegree", outDegree.getOrDefault(id, 0));
            nm.put("sensitive", sensitiveTables != null && sensitiveTables.contains(id));
            nm.put("focused", focusTable != null && !focusTable.isBlank() && focusTable.equals(id));
            nodeMaps.add(nm);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalNodes", nodeMaps.size());
        stats.put("totalEdges", edgeMaps.size());
        stats.put("fkEdges", fkCount);
        stats.put("viewEdges", viewCount);
        stats.put("auditSqlEdges", auditCount);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("instanceId", instance != null ? instance.getId() : null);
        result.put("instanceName", instance != null ? instance.getName() : "");
        result.put("dbName", dbName != null ? dbName : "");
        result.put("focusTable", focusTable != null ? focusTable : "");
        result.put("nodes", nodeMaps);
        result.put("edges", edgeMaps);
        result.put("stats", stats);
        result.put("probeStatus", probeStatus);
        result.put("probeMessage", probeMessage);
        return result;
    }

    private String resolveTenantId(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return TenantContextHolder.getTenantId();
    }

    private static String normalizeObjName(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim().replace("`", "").replace("\"", "");
        int dot = s.lastIndexOf('.');
        if (dot >= 0 && dot < s.length() - 1) {
            s = s.substring(dot + 1);
        }
        s = s.trim().toLowerCase(Locale.ROOT);
        if (!SAFE_IDENTIFIER.matcher(s).matches()) {
            return "";
        }
        return s;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static boolean isMysqlFamily(String dbType) {
        return "mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType);
    }

    private static boolean isPostgresFamily(String dbType) {
        return "postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType);
    }

    private static boolean isNoSqlEngine(String dbType) {
        return "mongodb".equals(dbType) || "redis".equals(dbType) || "clickhouse".equals(dbType);
    }
}
