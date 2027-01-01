package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DatabaseInspectionReportMapper;
import com.wmdb.model.DatabaseInspectionReport;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 数据库真实健康巡检服务
 * <p>
 * 通过目标实例连接真实采集连接水位、无主键表、冗余前缀索引、表碎片膨胀率、自增主键耗尽预警、
 * 长事务与主从复制状态，计算 0~100 综合健康评分并持久化巡检报告，支持可打印 HTML 报告导出。
 * </p>
 */
@Slf4j
@Service
public class DatabaseInspectionService {

    private static final int PROBE_TIMEOUT_SEC = 10;
    private static final int DEFAULT_REPORT_LIMIT = 30;
    private static final int MAX_REPORT_LIMIT = 100;
    private static final double AUTO_INC_WARN_PCT = 75.0;
    private static final double AUTO_INC_CRIT_PCT = 90.0;
    private static final double FRAGMENTATION_WARN_PCT = 25.0;
    private static final long FRAGMENTATION_MIN_FREE_BYTES = 10L * 1024L * 1024L;
    private static final int LONG_TRX_WARN_SEC = 30;

    private static final Set<String> SYSTEM_SCHEMAS = Set.of(
            "information_schema", "performance_schema", "mysql", "sys", "pg_catalog", "pg_toast"
    );

    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DatabaseInspectionReportMapper reportMapper;
    private final ObjectMapper objectMapper;

    @Autowired
    public DatabaseInspectionService(DbInstanceService dbInstanceService,
                                     TargetDataSourceManager targetDataSourceManager,
                                     DatabaseInspectionReportMapper reportMapper,
                                     ObjectMapper objectMapper) {
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.reportMapper = reportMapper;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 针对目标实例执行实时健康巡检并持久化报告（目标库离线或权限受限时优雅降级，不抛 500）
     */
    public Map<String, Object> generateInspectionReport(SysUser user, Long instanceId) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String tenantId = resolveTenantId(user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String reportCode = "INSP-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(Locale.ROOT);

        List<Map<String, Object>> findings = new ArrayList<>();
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("dbType", dbType);
        metrics.put("instanceId", instance.getId());
        metrics.put("instanceName", instance.getName());
        metrics.put("connectionCurrent", 0L);
        metrics.put("connectionMax", 0L);
        metrics.put("connectionUsagePct", 0.0);
        metrics.put("tablesWithoutPrimaryKey", 0);
        metrics.put("redundantIndexCount", 0);
        metrics.put("fragmentedTableCount", 0);
        metrics.put("autoIncRiskCount", 0);
        metrics.put("longTransactionCount", 0);
        metrics.put("replicationStatus", "UNKNOWN");
        metrics.put("replicationLagSeconds", null);

        String probeStatus = "LIVE_PROBED";
        String password = dbInstanceService.resolvePassword(instance);

        if (isNoSqlEngine(dbType)) {
            probeStatus = "DEGRADED";
            findings.add(finding("CONNECTIVITY", "LOW",
                    "当前引擎暂不支持关系型深度巡检项",
                    "实例「" + instance.getName() + "」属于非关系型存储引擎，本次仅记录基础纳管状态。",
                    "建议使用对应引擎专属监控与空间分析视图进行排查。",
                    instance.getName()));
        } else {
            try (Connection conn = targetDataSourceManager.getConnection(
                    instance, instance.getJdbcUrl(), instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
                if (isMysqlFamily(dbType)) {
                    inspectMysqlInstance(conn, findings, metrics);
                } else if (isPostgresFamily(dbType)) {
                    inspectPostgresInstance(conn, findings, metrics);
                } else {
                    inspectGenericJdbcInstance(conn, findings, metrics);
                }
            } catch (Exception ex) {
                log.warn("巡检目标实例 {} ({}) 连通性受限，进入降级报告模式: {}", instance.getId(), instance.getName(), ex.getMessage());
                probeStatus = "DEGRADED";
                findings.add(finding("CONNECTIVITY", "HIGH",
                        "目标数据库实例当前不可达或采集权限不足",
                        "巡检采集连接未能完成全量指标读取，已自动生成降级诊断报告。",
                        "请检查目标实例网络连通性、运行状态及巡检账号的只读元数据查询权限。",
                        instance.getName()));
            }
        }

        metrics.put("probeStatus", probeStatus);
        int healthScore = calculateHealthScore(findings, metrics);
        String summaryText = buildSummaryText(instance.getName(), healthScore, probeStatus, findings, metrics);

        DatabaseInspectionReport entity = DatabaseInspectionReport.builder()
                .tenantId(tenantId)
                .reportCode(reportCode)
                .instanceId(instance.getId())
                .instanceName(instance.getName() != null ? instance.getName() : ("实例 #" + instance.getId()))
                .healthScore(healthScore)
                .summaryText(summaryText)
                .findingsJson(writeJsonQuietly(findings, "[]"))
                .metricsJson(writeJsonQuietly(metrics, "{}"))
                .createdBy(user != null ? user.getId() : null)
                .createdAt(new Date())
                .build();

        try {
            reportMapper.insert(entity);
        } catch (Exception e) {
            log.warn("持久化巡检报告失败（仍返回本次巡检结果）: {}", e.getMessage());
        }

        return toReportResponse(entity, findings, metrics, probeStatus);
    }

    /**
     * 查询当前租户及有权限实例的历史巡检报告列表
     */
    public List<Map<String, Object>> listInspectionReports(SysUser user, Long instanceId, int limit) {
        String tenantId = resolveTenantId(user);
        int safeLimit = Math.max(1, Math.min(limit > 0 ? limit : DEFAULT_REPORT_LIMIT, MAX_REPORT_LIMIT));

        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }

        QueryWrapper<DatabaseInspectionReport> qw = new QueryWrapper<DatabaseInspectionReport>()
                .eq("tenant_id", tenantId)
                .orderByDesc("id")
                .last("LIMIT " + safeLimit);
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }

        List<DatabaseInspectionReport> rows = reportMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }

        Set<Long> allowedIds = null;
        if (instanceId == null) {
            List<DbInstance> visibleInstances = dbInstanceService.listInstancesForUser(user);
            allowedIds = new HashSet<>();
            if (visibleInstances != null) {
                for (DbInstance inst : visibleInstances) {
                    if (inst != null && inst.getId() != null) {
                        allowedIds.add(inst.getId());
                    }
                }
            }
        }

        List<Map<String, Object>> result = new ArrayList<>();
        for (DatabaseInspectionReport r : rows) {
            if (r == null) continue;
            if (allowedIds != null && r.getInstanceId() != null && !allowedIds.contains(r.getInstanceId())) {
                continue;
            }
            List<Map<String, Object>> findings = parseJsonList(r.getFindingsJson());
            Map<String, Object> metrics = parseJsonMap(r.getMetricsJson());
            String probeStatus = String.valueOf(metrics.getOrDefault("probeStatus", "LIVE_PROBED"));
            result.add(toReportResponse(r, findings, metrics, probeStatus));
        }
        return result;
    }

    /**
     * 导出指定巡检报告为可打印 HTML 文档（带完整租户与实例权限校验）
     */
    public String exportReportHtml(SysUser user, Long reportId) {
        if (reportId == null) {
            throw new BusinessException("A0400", "巡检报告 ID 不能为空");
        }
        String tenantId = resolveTenantId(user);
        DatabaseInspectionReport report = reportMapper.selectOne(new QueryWrapper<DatabaseInspectionReport>()
                .eq("id", reportId)
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));
        if (report == null) {
            throw new BusinessException("A0404", "巡检报告不存在或无权访问");
        }
        if (report.getInstanceId() != null) {
            dbInstanceService.requireInstanceAccess(report.getInstanceId(), user);
        }
        List<Map<String, Object>> findings = parseJsonList(report.getFindingsJson());
        Map<String, Object> metrics = parseJsonMap(report.getMetricsJson());
        return renderPrintableHtml(report, findings, metrics);
    }

    // =========================================================================
    // MySQL / TiDB / OceanBase / MariaDB 真实采集
    // =========================================================================

    private void inspectMysqlInstance(Connection conn,
                                      List<Map<String, Object>> findings,
                                      Map<String, Object> metrics) {
        // 1. 连接池 / 活跃连接水位
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            long threadsConnected = 0L;
            long maxConnections = 0L;
            try (ResultSet rs = stmt.executeQuery("SHOW GLOBAL STATUS LIKE 'Threads_connected'")) {
                if (rs.next()) {
                    threadsConnected = parseLongSafe(rs.getString(2));
                }
            }
            try (ResultSet rs = stmt.executeQuery("SHOW VARIABLES LIKE 'max_connections'")) {
                if (rs.next()) {
                    maxConnections = parseLongSafe(rs.getString(2));
                }
            }
            double usagePct = maxConnections > 0 ? round2((threadsConnected * 100.0) / maxConnections) : 0.0;
            metrics.put("connectionCurrent", threadsConnected);
            metrics.put("connectionMax", maxConnections);
            metrics.put("connectionUsagePct", usagePct);
            if (usagePct >= 90.0) {
                findings.add(finding("CONNECTIONS", "CRITICAL",
                        "数据库连接水位严重告急 (" + usagePct + "%)",
                        "当前已建立连接 " + threadsConnected + " / 上限 " + maxConnections + "，随时可能触发连接拒绝。",
                        "立即核查是否存在连接泄漏或突发慢查询堆积，并评估提升最大连接数配额。",
                        "global.connections"));
            } else if (usagePct >= 75.0) {
                findings.add(finding("CONNECTIONS", "HIGH",
                        "数据库连接水位偏高 (" + usagePct + "%)",
                        "当前已建立连接 " + threadsConnected + " / 上限 " + maxConnections + "，建议关注高峰期连接余量。",
                        "排查长连接空置会话并适当调优应用连接池大小。",
                        "global.connections"));
            }
        } catch (Exception e) {
            log.debug("采集 MySQL 连接水位跳过: {}", e.getMessage());
        }

        // 2. 无主键表检测
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT t.TABLE_SCHEMA, t.TABLE_NAME FROM information_schema.TABLES t " +
                    "LEFT JOIN information_schema.TABLE_CONSTRAINTS tc " +
                    "ON t.TABLE_SCHEMA = tc.TABLE_SCHEMA AND t.TABLE_NAME = tc.TABLE_NAME AND tc.CONSTRAINT_TYPE = 'PRIMARY KEY' " +
                    "WHERE t.TABLE_TYPE = 'BASE TABLE' AND tc.CONSTRAINT_NAME IS NULL " +
                    "AND t.TABLE_SCHEMA NOT IN ('information_schema','performance_schema','mysql','sys') " +
                    "LIMIT 50";
            List<String> noPkTables = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    noPkTables.add(rs.getString(1) + "." + rs.getString(2));
                }
            }
            metrics.put("tablesWithoutPrimaryKey", noPkTables.size());
            metrics.put("noPrimaryKeyTables", noPkTables);
            if (!noPkTables.isEmpty()) {
                findings.add(finding("PRIMARY_KEY", "HIGH",
                        "发现 " + noPkTables.size() + " 张业务表缺少显式主键",
                        "无主键表会引起主从行级复制放大与全表扫描锁冲突，涉及表：" + joinPreview(noPkTables, 8),
                        "建议为每张业务表补充自增或分布式有序主键。",
                        noPkTables.get(0)));
            }
        } catch (Exception e) {
            log.debug("采集无主键表跳过: {}", e.getMessage());
        }

        // 3. 冗余前缀索引检测
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME " +
                    "FROM information_schema.STATISTICS " +
                    "WHERE TABLE_SCHEMA NOT IN ('information_schema','performance_schema','mysql','sys') " +
                    "ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX";
            Map<String, Map<String, IndexDef>> byTable = new LinkedHashMap<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                int count = 0;
                while (rs.next() && count < 5000) {
                    count++;
                    String tbl = rs.getString(1) + "." + rs.getString(2);
                    String idxName = rs.getString(3);
                    boolean unique = rs.getInt(4) == 0;
                    String colName = rs.getString(5);
                    if (idxName == null || colName == null) continue;
                    byTable.computeIfAbsent(tbl, k -> new LinkedHashMap<>())
                            .computeIfAbsent(idxName, k -> new IndexDef(idxName, unique, new ArrayList<>()))
                            .columns.add(colName.toLowerCase(Locale.ROOT));
                }
            }
            List<Map<String, Object>> redundantList = detectRedundantPrefixIndexes(byTable);
            metrics.put("redundantIndexCount", redundantList.size());
            metrics.put("redundantIndexes", redundantList.size() > 20 ? redundantList.subList(0, 20) : redundantList);
            if (!redundantList.isEmpty()) {
                List<String> preview = new ArrayList<>();
                for (int i = 0; i < Math.min(5, redundantList.size()); i++) {
                    Map<String, Object> item = redundantList.get(i);
                    preview.add(item.get("table") + "." + item.get("redundantIndex") + " (被 " + item.get("coveredBy") + " 覆盖)");
                }
                findings.add(finding("REDUNDANT_INDEX", "MEDIUM",
                        "检测到 " + redundantList.size() + " 个冗余前缀索引",
                        "冗余索引会拖慢写入性能并额外占用磁盘与内存缓冲空间：" + String.join("；", preview),
                        "核对业务查询确认无显式索引提示后，可通过标准变更工单逐步下线冗余前缀索引。",
                        String.valueOf(redundantList.get(0).get("table"))));
            }
        } catch (Exception e) {
            log.debug("采集冗余前缀索引跳过: {}", e.getMessage());
        }

        // 4. 表碎片膨胀率检测
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT TABLE_SCHEMA, TABLE_NAME, COALESCE(DATA_LENGTH,0), COALESCE(INDEX_LENGTH,0), COALESCE(DATA_FREE,0) " +
                    "FROM information_schema.TABLES " +
                    "WHERE TABLE_TYPE = 'BASE TABLE' " +
                    "AND TABLE_SCHEMA NOT IN ('information_schema','performance_schema','mysql','sys') " +
                    "AND COALESCE(DATA_FREE, 0) > " + FRAGMENTATION_MIN_FREE_BYTES + " " +
                    "ORDER BY DATA_FREE DESC LIMIT 30";
            List<Map<String, Object>> fragmented = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    String tbl = rs.getString(1) + "." + rs.getString(2);
                    long dataLen = rs.getLong(3);
                    long idxLen = rs.getLong(4);
                    long dataFree = rs.getLong(5);
                    long total = dataLen + idxLen + dataFree;
                    double fragPct = total > 0 ? round2((dataFree * 100.0) / total) : 0.0;
                    if (fragPct >= FRAGMENTATION_WARN_PCT) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("table", tbl);
                        item.put("fragmentationPct", fragPct);
                        item.put("freeMb", round2(dataFree / 1048576.0));
                        fragmented.add(item);
                    }
                }
            }
            metrics.put("fragmentedTableCount", fragmented.size());
            metrics.put("fragmentedTables", fragmented);
            if (!fragmented.isEmpty()) {
                Map<String, Object> worst = fragmented.get(0);
                double worstPct = ((Number) worst.get("fragmentationPct")).doubleValue();
                String severity = worstPct >= 45.0 ? "HIGH" : "MEDIUM";
                findings.add(finding("FRAGMENTATION", severity,
                        "发现 " + fragmented.size() + " 张高碎片膨胀表（最高 " + worstPct + "%）",
                        "表 " + worst.get("table") + " 可回收空洞空间约 " + worst.get("freeMb") + " MB，频繁删除更新易引发空间碎片膨胀。",
                        "建议在低峰维护窗口安排在线表空间整理或开启分区归档清理。",
                        String.valueOf(worst.get("table"))));
            }
        } catch (Exception e) {
            log.debug("采集表碎片膨胀率跳过: {}", e.getMessage());
        }

        // 5. 自增 ID 耗尽预警 (> 75%)
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT t.TABLE_SCHEMA, t.TABLE_NAME, c.COLUMN_NAME, c.DATA_TYPE, c.COLUMN_TYPE, t.AUTO_INCREMENT " +
                    "FROM information_schema.TABLES t " +
                    "JOIN information_schema.COLUMNS c ON t.TABLE_SCHEMA = c.TABLE_SCHEMA AND t.TABLE_NAME = c.TABLE_NAME " +
                    "WHERE c.EXTRA LIKE '%auto_increment%' AND t.AUTO_INCREMENT IS NOT NULL " +
                    "AND t.TABLE_SCHEMA NOT IN ('information_schema','performance_schema','mysql','sys') LIMIT 100";
            List<Map<String, Object>> autoIncRisks = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    String tbl = rs.getString(1) + "." + rs.getString(2);
                    String col = rs.getString(3);
                    String dataType = rs.getString(4);
                    String colType = rs.getString(5);
                    long nextVal = rs.getLong(6);
                    double pct = computeAutoIncrementUsagePct(dataType, colType, nextVal);
                    if (pct >= AUTO_INC_WARN_PCT) {
                        Map<String, Object> risk = new LinkedHashMap<>();
                        risk.put("table", tbl);
                        risk.put("column", col);
                        risk.put("columnType", colType);
                        risk.put("currentAutoIncrement", nextVal);
                        risk.put("usagePct", pct);
                        autoIncRisks.add(risk);
                    }
                }
            }
            metrics.put("autoIncRiskCount", autoIncRisks.size());
            metrics.put("autoIncRisks", autoIncRisks);
            if (!autoIncRisks.isEmpty()) {
                Map<String, Object> top = autoIncRisks.get(0);
                double topPct = ((Number) top.get("usagePct")).doubleValue();
                findings.add(finding("AUTO_INCREMENT", topPct >= AUTO_INC_CRIT_PCT ? "CRITICAL" : "HIGH",
                        "自增主键水位耗尽预警（" + autoIncRisks.size() + " 张表超过 75%）",
                        "表 " + top.get("table") + "." + top.get("column") + " (" + top.get("columnType")
                                + ") 当前自增值已使用 " + topPct + "%，耗尽后将导致业务写入全面报错。",
                        "请尽快通过在线变更流程将自增列扩容为 BIGINT 或 BIGINT UNSIGNED。",
                        String.valueOf(top.get("table"))));
            }
        } catch (Exception e) {
            log.debug("采集自增 ID 水位跳过: {}", e.getMessage());
        }

        // 6. 长事务检测
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT trx_id, trx_mysql_thread_id, TIMESTAMPDIFF(SECOND, trx_started, NOW()) AS duration_sec, trx_state " +
                    "FROM information_schema.INNODB_TRX " +
                    "WHERE TIMESTAMPDIFF(SECOND, trx_started, NOW()) >= " + LONG_TRX_WARN_SEC + " " +
                    "ORDER BY duration_sec DESC LIMIT 20";
            List<Map<String, Object>> longTrxs = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    Map<String, Object> trx = new LinkedHashMap<>();
                    trx.put("trxId", rs.getString(1));
                    trx.put("threadId", rs.getLong(2));
                    trx.put("durationSec", rs.getLong(3));
                    trx.put("state", rs.getString(4));
                    longTrxs.add(trx);
                }
            }
            metrics.put("longTransactionCount", longTrxs.size());
            metrics.put("longTransactions", longTrxs);
            if (!longTrxs.isEmpty()) {
                long maxSec = ((Number) longTrxs.get(0).get("durationSec")).longValue();
                findings.add(finding("LONG_TRANSACTION", maxSec >= 300 ? "CRITICAL" : "HIGH",
                        "检测到 " + longTrxs.size() + " 个长事务（最长持续 " + maxSec + " 秒）",
                        "长事务会持续持有行锁并阻碍历史版本清理，极易导致锁等待雪崩与存储空间飙升。",
                        "前往会话阻塞树定位对应事务线程，核实业务后及时提交或安全终止异常会话。",
                        "trx#" + longTrxs.get(0).get("threadId")));
            }
        } catch (Exception e) {
            log.debug("采集长事务跳过: {}", e.getMessage());
        }

        // 7. 主从复制状态检测
        probeMysqlReplicationForInspection(conn, findings, metrics);
    }

    private void probeMysqlReplicationForInspection(Connection conn,
                                                    List<Map<String, Object>> findings,
                                                    Map<String, Object> metrics) {
        String[] cmds = {"SHOW REPLICA STATUS", "SHOW SLAVE STATUS"};
        for (String cmd : cmds) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = stmt.executeQuery(cmd)) {
                    if (rs.next()) {
                        String ioRunning = getColumnIgnoreCase(rs, "Replica_IO_Running", "Slave_IO_Running");
                        String sqlRunning = getColumnIgnoreCase(rs, "Replica_SQL_Running", "Slave_SQL_Running");
                        String lagStr = getColumnIgnoreCase(rs, "Seconds_Behind_Source", "Seconds_Behind_Master");
                        Long lag = lagStr != null && !lagStr.isBlank() ? parseLongSafe(lagStr) : null;
                        metrics.put("replicationStatus", ("Yes".equalsIgnoreCase(ioRunning) && "Yes".equalsIgnoreCase(sqlRunning)) ? "RUNNING" : "BROKEN");
                        metrics.put("replicationLagSeconds", lag);
                        metrics.put("ioThreadRunning", ioRunning);
                        metrics.put("sqlThreadRunning", sqlRunning);
                        if (!"Yes".equalsIgnoreCase(ioRunning) || !"Yes".equalsIgnoreCase(sqlRunning)) {
                            findings.add(finding("REPLICATION", "CRITICAL",
                                    "主从复制线程异常中断",
                                    "IO 线程状态=" + ioRunning + "，SQL 回放线程状态=" + sqlRunning + "，从库数据已停止同步。",
                                    "立即登录主从拓扑排查复制报错日志，避免读流量读取过期数据。",
                                    "replication"));
                        } else if (lag != null && lag >= 10L) {
                            findings.add(finding("REPLICATION", lag >= 60L ? "CRITICAL" : "HIGH",
                                    "主从复制存在明显延迟 (" + lag + " 秒)",
                                    "当前从库回放落后主库 " + lag + " 秒，可能导致读写分离查询结果不一致。",
                                    "排查是否存在无主键大事务或大表变更，并调优并行回放工作线程。",
                                    "replication"));
                        }
                        return;
                    } else {
                        metrics.put("replicationStatus", "STANDALONE_OR_PRIMARY");
                        return;
                    }
                }
            } catch (Exception ignored) {
                // 尝试回退下一条兼容指令
            }
        }
        metrics.put("replicationStatus", "NOT_PROBED");
    }

    // =========================================================================
    // PostgreSQL / openGauss / Kingbase 真实采集
    // =========================================================================

    private void inspectPostgresInstance(Connection conn,
                                         List<Map<String, Object>> findings,
                                         Map<String, Object> metrics) {
        // 1. 连接水位
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            long current = 0L;
            long max = 0L;
            try (ResultSet rs = stmt.executeQuery("SELECT count(*) FROM pg_stat_activity")) {
                if (rs.next()) current = rs.getLong(1);
            }
            try (ResultSet rs = stmt.executeQuery("SHOW max_connections")) {
                if (rs.next()) max = parseLongSafe(rs.getString(1));
            }
            double pct = max > 0 ? round2((current * 100.0) / max) : 0.0;
            metrics.put("connectionCurrent", current);
            metrics.put("connectionMax", max);
            metrics.put("connectionUsagePct", pct);
            if (pct >= 75.0) {
                findings.add(finding("CONNECTIONS", pct >= 90.0 ? "CRITICAL" : "HIGH",
                        "数据库连接水位偏高 (" + pct + "%)",
                        "活跃连接 " + current + " / 上限 " + max + "。",
                        "建议排查闲置事务连接并配置连接池上限。",
                        "pg.connections"));
            }
        } catch (Exception e) {
            log.debug("采集 PG 连接水位跳过: {}", e.getMessage());
        }

        // 2. 无主键表
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT n.nspname, c.relname FROM pg_class c " +
                    "JOIN pg_namespace n ON n.oid = c.relnamespace " +
                    "WHERE c.relkind = 'r' AND n.nspname NOT IN ('pg_catalog','information_schema','pg_toast') " +
                    "AND NOT EXISTS (SELECT 1 FROM pg_index i WHERE i.indrelid = c.oid AND i.indisprimary) LIMIT 50";
            List<String> noPk = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) noPk.add(rs.getString(1) + "." + rs.getString(2));
            }
            metrics.put("tablesWithoutPrimaryKey", noPk.size());
            if (!noPk.isEmpty()) {
                findings.add(finding("PRIMARY_KEY", "HIGH",
                        "发现 " + noPk.size() + " 张业务表缺少主键",
                        "涉及表：" + joinPreview(noPk, 8),
                        "建议为每张业务表建立显式主键以支撑逻辑复制与高效更新。",
                        noPk.get(0)));
            }
        } catch (Exception e) {
            log.debug("采集 PG 无主键表跳过: {}", e.getMessage());
        }

        // 3. 死元组膨胀率
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT schemaname, relname, n_live_tup, n_dead_tup FROM pg_stat_user_tables " +
                    "WHERE n_dead_tup > 10000 ORDER BY n_dead_tup DESC LIMIT 20";
            List<Map<String, Object>> bloated = new ArrayList<>();
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    long live = rs.getLong(3);
                    long dead = rs.getLong(4);
                    long total = live + dead;
                    double pct = total > 0 ? round2((dead * 100.0) / total) : 0.0;
                    if (pct >= FRAGMENTATION_WARN_PCT) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("table", rs.getString(1) + "." + rs.getString(2));
                        item.put("fragmentationPct", pct);
                        item.put("deadTuples", dead);
                        bloated.add(item);
                    }
                }
            }
            metrics.put("fragmentedTableCount", bloated.size());
            if (!bloated.isEmpty()) {
                findings.add(finding("FRAGMENTATION", "MEDIUM",
                        "发现 " + bloated.size() + " 张表死元组膨胀偏高",
                        "最高膨胀表 " + bloated.get(0).get("table") + " 死元组占比达 " + bloated.get(0).get("fragmentationPct") + "%。",
                        "建议核查自动回收阈值配置并在低峰执行表空间清理。",
                        String.valueOf(bloated.get(0).get("table"))));
            }
        } catch (Exception e) {
            log.debug("采集 PG 表膨胀跳过: {}", e.getMessage());
        }

        // 4. 长事务
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT pid, EXTRACT(EPOCH FROM (now() - xact_start))::bigint AS dur, state " +
                    "FROM pg_stat_activity WHERE xact_start IS NOT NULL " +
                    "AND EXTRACT(EPOCH FROM (now() - xact_start)) >= " + LONG_TRX_WARN_SEC + " LIMIT 20";
            int longCount = 0;
            long maxSec = 0L;
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    longCount++;
                    maxSec = Math.max(maxSec, rs.getLong(2));
                }
            }
            metrics.put("longTransactionCount", longCount);
            if (longCount > 0) {
                findings.add(finding("LONG_TRANSACTION", maxSec >= 300 ? "CRITICAL" : "HIGH",
                        "检测到 " + longCount + " 个长事务（最长 " + maxSec + " 秒）",
                        "长事务会阻碍死元组回收并持有行锁。",
                        "请检查应用是否存在未提交闲置事务。",
                        "pg.transactions"));
            }
        } catch (Exception e) {
            log.debug("采集 PG 长事务跳过: {}", e.getMessage());
        }

        // 5. 主从复制
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            String sql = "SELECT client_addr::text, state, COALESCE(EXTRACT(EPOCH FROM replay_lag), 0) AS lag_sec FROM pg_stat_replication";
            int replicaCount = 0;
            long maxLag = 0L;
            try (ResultSet rs = stmt.executeQuery(sql)) {
                while (rs.next()) {
                    replicaCount++;
                    maxLag = Math.max(maxLag, Math.round(rs.getDouble(3)));
                }
            }
            metrics.put("replicationStatus", replicaCount > 0 ? "STREAMING (" + replicaCount + ")" : "STANDALONE");
            metrics.put("replicationLagSeconds", replicaCount > 0 ? maxLag : null);
            if (replicaCount > 0 && maxLag >= 10L) {
                findings.add(finding("REPLICATION", maxLag >= 60L ? "CRITICAL" : "HIGH",
                        "流复制回放延迟偏高 (" + maxLag + " 秒)",
                        "共有 " + replicaCount + " 个从节点在线，最大回放延迟 " + maxLag + " 秒。",
                        "请检查网络带宽与从库重放负载。",
                        "pg.replication"));
            }
        } catch (Exception e) {
            metrics.put("replicationStatus", "NOT_PROBED");
        }
    }

    private void inspectGenericJdbcInstance(Connection conn,
                                            List<Map<String, Object>> findings,
                                            Map<String, Object> metrics) {
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
            stmt.execute("SELECT 1 FROM DUAL");
            metrics.put("replicationStatus", "ONLINE");
        } catch (Exception e) {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                stmt.execute("SELECT 1");
                metrics.put("replicationStatus", "ONLINE");
            } catch (Exception ex) {
                findings.add(finding("CONNECTIVITY", "MEDIUM",
                        "基础连通探针未返回标准结果",
                        "当前数据库方言仅执行了基础连通校验。",
                        "请确认账号具备系统视图查询权限。",
                        "instance"));
            }
        }
    }

    // =========================================================================
    // 纯函数评估引擎（可确定性单元测试）
    // =========================================================================

    public static final class IndexDef {
        public final String indexName;
        public final boolean unique;
        public final List<String> columns;

        public IndexDef(String indexName, boolean unique, List<String> columns) {
            this.indexName = indexName;
            this.unique = unique;
            this.columns = columns;
        }
    }

    /**
     * 检测每张表中的冗余前缀索引（若非唯一索引 A 的列序是同表索引 B 的前缀，则 A 冗余）
     */
    public static List<Map<String, Object>> detectRedundantPrefixIndexes(Map<String, Map<String, IndexDef>> byTable) {
        if (byTable == null || byTable.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (Map.Entry<String, Map<String, IndexDef>> tableEntry : byTable.entrySet()) {
            String table = tableEntry.getKey();
            List<IndexDef> defs = new ArrayList<>(tableEntry.getValue().values());
            for (IndexDef candidate : defs) {
                if (candidate == null || candidate.columns.isEmpty() || "PRIMARY".equalsIgnoreCase(candidate.indexName)) {
                    continue;
                }
                if (candidate.unique) {
                    continue;
                }
                for (IndexDef other : defs) {
                    if (other == candidate || other.columns.size() < candidate.columns.size()) {
                        continue;
                    }
                    if (other.columns.size() == candidate.columns.size()
                            && !other.unique
                            && candidate.indexName.compareTo(other.indexName) <= 0) {
                        continue;
                    }
                    boolean isPrefix = true;
                    for (int i = 0; i < candidate.columns.size(); i++) {
                        if (!candidate.columns.get(i).equalsIgnoreCase(other.columns.get(i))) {
                            isPrefix = false;
                            break;
                        }
                    }
                    if (isPrefix) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("table", table);
                        row.put("redundantIndex", candidate.indexName);
                        row.put("redundantColumns", candidate.columns);
                        row.put("coveredBy", other.indexName);
                        row.put("coveredByColumns", other.columns);
                        results.add(row);
                        break;
                    }
                }
            }
        }
        return results;
    }

    /**
     * 计算自增整数列已使用占比（0~100%）
     */
    public static double computeAutoIncrementUsagePct(String dataType, String columnType, long currentValue) {
        if (currentValue <= 0) {
            return 0.0;
        }
        String dt = dataType != null ? dataType.trim().toLowerCase(Locale.ROOT) : "";
        String ct = columnType != null ? columnType.trim().toLowerCase(Locale.ROOT) : "";
        boolean unsigned = ct.contains("unsigned");

        BigDecimal maxCap = switch (dt) {
            case "tinyint" -> unsigned ? BigDecimal.valueOf(255L) : BigDecimal.valueOf(127L);
            case "smallint" -> unsigned ? BigDecimal.valueOf(65_535L) : BigDecimal.valueOf(32_767L);
            case "mediumint" -> unsigned ? BigDecimal.valueOf(16_777_215L) : BigDecimal.valueOf(8_388_607L);
            case "int", "integer" -> unsigned ? BigDecimal.valueOf(4_294_967_295L) : BigDecimal.valueOf(2_147_483_647L);
            case "bigint" -> unsigned
                    ? new BigDecimal("18446744073709551615")
                    : BigDecimal.valueOf(Long.MAX_VALUE);
            default -> null;
        };
        if (maxCap == null || maxCap.signum() <= 0) {
            return 0.0;
        }
        BigDecimal pct = BigDecimal.valueOf(currentValue)
                .multiply(BigDecimal.valueOf(100))
                .divide(maxCap, 2, RoundingMode.HALF_UP);
        return Math.min(100.0, pct.doubleValue());
    }

    /**
     * 基于风险项严重级别计算 0~100 综合健康评分
     */
    public static int calculateHealthScore(List<Map<String, Object>> findings, Map<String, Object> metrics) {
        int score = 100;
        if (findings != null) {
            for (Map<String, Object> f : findings) {
                String sev = f != null && f.get("severity") != null
                        ? String.valueOf(f.get("severity")).toUpperCase(Locale.ROOT)
                        : "LOW";
                score -= switch (sev) {
                    case "CRITICAL" -> 22;
                    case "HIGH" -> 12;
                    case "MEDIUM" -> 6;
                    default -> 2;
                };
            }
        }
        return Math.max(0, Math.min(100, score));
    }

    /**
     * 生成可打印 HTML 巡检报告（对全部动态文本执行严格 HTML 转义防止 XSS）
     */
    public static String renderPrintableHtml(DatabaseInspectionReport report,
                                             List<Map<String, Object>> findings,
                                             Map<String, Object> metrics) {
        String code = escapeHtml(report.getReportCode());
        String instName = escapeHtml(report.getInstanceName());
        int score = report.getHealthScore() != null ? report.getHealthScore() : 0;
        String scoreColor = score >= 85 ? "#15803d" : (score >= 65 ? "#b45309" : "#b91c1c");
        String createdStr = report.getCreatedAt() != null
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(report.getCreatedAt())
                : "-";

        StringBuilder sb = new StringBuilder(2048);
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">")
                .append("<title>数据库健康巡检报告 - ").append(code).append("</title>")
                .append("<style>")
                .append("body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI','PingFang SC','Microsoft YaHei',sans-serif;color:#1f2937;background:#f8fafc;margin:0;padding:24px;}")
                .append(".sheet{max-width:960px;margin:0 auto;background:#fff;border:1px solid #e2e8f0;border-radius:12px;padding:28px;}")
                .append(".header{display:flex;justify-content:space-between;align-items:center;border-bottom:2px solid #e2e8f0;padding-bottom:16px;margin-bottom:20px;}")
                .append(".score{font-size:40px;font-weight:700;color:").append(scoreColor).append(";}")
                .append(".grid{display:grid;grid-template-columns:repeat(4,1fr);gap:12px;margin-bottom:20px;}")
                .append(".card{background:#f8fafc;border:1px solid #e2e8f0;border-radius:8px;padding:12px;}")
                .append(".card-label{font-size:12px;color:#64748b;}.card-val{font-size:20px;font-weight:600;margin-top:4px;}")
                .append("table{width:100%;border-collapse:collapse;font-size:13px;}th,td{border:1px solid #e2e8f0;padding:10px;text-align:left;vertical-align:top;}")
                .append("th{background:#f1f5f9;font-weight:600;}.sev{display:inline-block;padding:2px 8px;border-radius:999px;font-size:11px;font-weight:600;}")
                .append(".CRITICAL{background:#fee2e2;color:#b91c1c;}.HIGH{background:#ffedd5;color:#c2410c;}.MEDIUM{background:#fef3c7;color:#92400e;}.LOW{background:#e0f2fe;color:#0369a1;}")
                .append("@media print{body{background:#fff;padding:0;}.sheet{border:none;}}")
                .append("</style></head><body><div class=\"sheet\">")
                .append("<div class=\"header\"><div><h1 style=\"margin:0 0 6px 0;font-size:22px;\">数据库健康巡检报告</h1>")
                .append("<div style=\"font-size:13px;color:#64748b;\">报告编号：").append(code)
                .append(" ｜ 实例名称：").append(instName)
                .append(" ｜ 生成时间：").append(escapeHtml(createdStr)).append("</div></div>")
                .append("<div style=\"text-align:right;\"><div style=\"font-size:12px;color:#64748b;\">综合健康评分</div>")
                .append("<div class=\"score\">").append(score).append(" / 100</div></div></div>")
                .append("<p style=\"margin:0 0 18px 0;line-height:1.6;\">").append(escapeHtml(report.getSummaryText())).append("</p>");

        Map<String, Object> safeMetrics = metrics != null ? metrics : Collections.emptyMap();
        sb.append("<div class=\"grid\">")
                .append(metricCard("连接水位", safeMetrics.getOrDefault("connectionUsagePct", 0) + "%"))
                .append(metricCard("无主键表", String.valueOf(safeMetrics.getOrDefault("tablesWithoutPrimaryKey", 0))))
                .append(metricCard("冗余索引", String.valueOf(safeMetrics.getOrDefault("redundantIndexCount", 0))))
                .append(metricCard("长事务 / 碎片表", safeMetrics.getOrDefault("longTransactionCount", 0) + " / " + safeMetrics.getOrDefault("fragmentedTableCount", 0)))
                .append("</div>");

        sb.append("<h2 style=\"font-size:16px;margin:0 0 12px 0;\">巡检风险与优化建议</h2>");
        if (findings == null || findings.isEmpty()) {
            sb.append("<div style=\"padding:16px;background:#f0fdf4;border:1px solid #bbf7d0;border-radius:8px;color:#166534;\">")
                    .append("本次巡检未发现异常风险项，数据库各项核心健康指标均处于良好区间。")
                    .append("</div>");
        } else {
            sb.append("<table><thead><tr><th style=\"width:90px;\">级别</th><th style=\"width:120px;\">类别</th><th>风险详情</th><th>优化建议</th></tr></thead><tbody>");
            for (Map<String, Object> f : findings) {
                String sev = escapeHtml(String.valueOf(f.getOrDefault("severity", "LOW")));
                sb.append("<tr>")
                        .append("<td><span class=\"sev ").append(sev).append("\">").append(sev).append("</span></td>")
                        .append("<td>").append(escapeHtml(String.valueOf(f.getOrDefault("category", "-")))).append("</td>")
                        .append("<td><strong>").append(escapeHtml(String.valueOf(f.getOrDefault("title", ""))))
                        .append("</strong><div style=\"margin-top:4px;color:#475569;\">")
                        .append(escapeHtml(String.valueOf(f.getOrDefault("detail", "")))).append("</div></td>")
                        .append("<td>").append(escapeHtml(String.valueOf(f.getOrDefault("suggestion", "")))).append("</td>")
                        .append("</tr>");
            }
            sb.append("</tbody></table>");
        }
        sb.append("</div></body></html>");
        return sb.toString();
    }

    private static String metricCard(String label, String val) {
        return "<div class=\"card\"><div class=\"card-label\">" + escapeHtml(label)
                + "</div><div class=\"card-val\">" + escapeHtml(val) + "</div></div>";
    }

    private Map<String, Object> toReportResponse(DatabaseInspectionReport entity,
                                                 List<Map<String, Object>> findings,
                                                 Map<String, Object> metrics,
                                                 String probeStatus) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", entity.getId());
        map.put("reportId", entity.getReportCode());
        map.put("reportCode", entity.getReportCode());
        map.put("instanceId", entity.getInstanceId());
        map.put("instanceName", entity.getInstanceName());
        map.put("healthScore", entity.getHealthScore());
        map.put("status", "DEGRADED".equalsIgnoreCase(probeStatus) ? "DEGRADED" : "COMPLETED");
        map.put("probeStatus", probeStatus);
        map.put("summaryText", entity.getSummaryText());
        map.put("findings", findings);
        map.put("metrics", metrics);
        map.put("findingsCount", findings != null ? findings.size() : 0);
        map.put("exportHtmlUrl", entity.getId() != null
                ? ("/api/v1/inspection/reports/" + entity.getId() + "/export-html")
                : null);
        map.put("createdAt", entity.getCreatedAt());
        return map;
    }

    private static Map<String, Object> finding(String category, String severity, String title,
                                               String detail, String suggestion, String objectName) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("category", category);
        f.put("severity", severity);
        f.put("title", title);
        f.put("detail", detail);
        f.put("suggestion", suggestion);
        f.put("objectName", objectName);
        return f;
    }

    private static String buildSummaryText(String instanceName, int healthScore, String probeStatus,
                                           List<Map<String, Object>> findings, Map<String, Object> metrics) {
        if ("DEGRADED".equalsIgnoreCase(probeStatus)) {
            return "实例「" + instanceName + "」本次巡检处于降级模式，综合评分 " + healthScore + " 分，请核查目标实例连接与只读采集权限。";
        }
        int riskCount = findings != null ? findings.size() : 0;
        if (riskCount == 0) {
            return "实例「" + instanceName + "」实时巡检通过，综合健康评分 " + healthScore + " 分，连接水位 "
                    + metrics.getOrDefault("connectionUsagePct", 0) + "%，未发现明显结构或运行风险。";
        }
        return "实例「" + instanceName + "」完成实时巡检，综合健康评分 " + healthScore + " 分，共检出 " + riskCount
                + " 项待关注风险（连接水位 " + metrics.getOrDefault("connectionUsagePct", 0) + "%）。";
    }

    private String resolveTenantId(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return TenantContextHolder.getTenantId();
    }

    private String writeJsonQuietly(Object obj, String fallback) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return fallback;
        }
    }

    private List<Map<String, Object>> parseJsonList(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private static String getColumnIgnoreCase(ResultSet rs, String... candidates) {
        try {
            int colCount = rs.getMetaData().getColumnCount();
            for (String cand : candidates) {
                for (int i = 1; i <= colCount; i++) {
                    String label = rs.getMetaData().getColumnLabel(i);
                    if (cand.equalsIgnoreCase(label)) {
                        Object v = rs.getObject(i);
                        return v != null ? String.valueOf(v) : null;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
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

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.isBlank()) return 0L;
        try {
            return Long.parseLong(raw.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static double round2(double val) {
        return Math.round(val * 100.0) / 100.0;
    }

    private static String joinPreview(List<String> items, int max) {
        if (items.size() <= max) return String.join("、", items);
        return String.join("、", items.subList(0, max)) + " 等共 " + items.size() + " 项";
    }

    public static String escapeHtml(String raw) {
        if (raw == null) return "";
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }
}
