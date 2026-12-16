package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.mapper.ResourceGroupMapper;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SqlTicket;
import com.wmdb.utils.DeployEnv;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Dashboard 服务
 * <p>
 * 全部指标均基于真实数据库记录与当前进程运行态实时聚合计算，不包含任何写死节点 IP 或模拟趋势数据。
 * </p>
 */
@Slf4j
@Service
public class DashboardService {

    private final SqlTicketMapper sqlTicketMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final SysUserMapper sysUserMapper;
    private final ResourceGroupMapper resourceGroupMapper;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final TicketService ticketService;

    public DashboardService(SqlTicketMapper sqlTicketMapper,
                            DbInstanceMapper dbInstanceMapper,
                            SysUserMapper sysUserMapper,
                            ResourceGroupMapper resourceGroupMapper,
                            SqlAuditLogMapper sqlAuditLogMapper,
                            QueryAuditLogMapper queryAuditLogMapper,
                            @Lazy TicketService ticketService) {
        this.sqlTicketMapper = sqlTicketMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.sysUserMapper = sysUserMapper;
        this.resourceGroupMapper = resourceGroupMapper;
        this.sqlAuditLogMapper = sqlAuditLogMapper;
        this.queryAuditLogMapper = queryAuditLogMapper;
        this.ticketService = ticketService;
    }

    /**
     * 获取首页大盘真实汇总统计数据（按当前用户数据范围聚合）
     */
    public Map<String, Object> getDashboardStats(String currentIdCard) {
        long totalTickets = 0L;
        long auditingCount = 0L;
        long pendingApprovalCount = 0L;
        long manualProcessingCount = 0L;
        long executedCount = 0L;
        long approvedCount = 0L;
        long executingCount = 0L;
        long rejectedCount = 0L;
        long failedCount = 0L;
        long terminatedCount = 0L;
        long waitingExecutionCount = 0L;
        long scheduledCount = 0L;
        long riskTickets = 0L;
        long myTicketsCount = 0L;

        LocalDate today = LocalDate.now();
        DateTimeFormatter keyFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd");
        DateTimeFormatter labelFmt = DateTimeFormatter.ofPattern("MM-dd");
        Map<String, Integer> dailyCounts = new LinkedHashMap<>();
        for (int i = 6; i >= 0; i--) {
            dailyCounts.put(today.minusDays(i).format(keyFmt), 0);
        }

        if (currentIdCard != null && !currentIdCard.trim().isEmpty()) {
            // 1. 单次 SQL GROUP BY 按状态聚合当前用户数据范围可见的工单计数
            QueryWrapper<SqlTicket> statusQw = ticketService.buildScopedTicketQuery(currentIdCard, null)
                    .select("status", "COUNT(*) AS cnt")
                    .groupBy("status");
            List<Map<String, Object>> statusRows = sqlTicketMapper.selectMaps(statusQw);
            if (statusRows != null) {
                for (Map<String, Object> row : statusRows) {
                    if (row == null) continue;
                    String status = extractStringIgnoreCase(row, "status").toUpperCase(Locale.ROOT);
                    long cnt = extractLongIgnoreCase(row, "cnt");
                    totalTickets += cnt;
                    switch (status) {
                        case "AUDITING" -> auditingCount += cnt;
                        case "PENDING_APPROVAL" -> pendingApprovalCount += cnt;
                        case "MANUAL_PROCESSING" -> manualProcessingCount += cnt;
                        case "EXECUTED" -> executedCount += cnt;
                        case "APPROVED" -> approvedCount += cnt;
                        case "EXECUTING" -> executingCount += cnt;
                        case "REJECTED" -> rejectedCount += cnt;
                        case "FAILED" -> failedCount += cnt;
                        case "TERMINATED" -> terminatedCount += cnt;
                        case "WAITING_EXECUTION" -> waitingExecutionCount += cnt;
                        case "SCHEDULED" -> scheduledCount += cnt;
                        default -> { }
                    }
                }
            }

            // 2. 高危工单数（真实 SQL COUNT）
            Long riskCnt = sqlTicketMapper.selectCount(
                    ticketService.buildScopedTicketQuery(currentIdCard, null)
                            .in("risk_level", Arrays.asList("HIGH", "high")));
            riskTickets = riskCnt != null ? riskCnt : 0L;

            // 3. 本人创建的工单数（真实 SQL COUNT）
            Long myCnt = sqlTicketMapper.selectCount(
                    ticketService.buildScopedTicketQuery(currentIdCard, "MINE"));
            myTicketsCount = myCnt != null ? myCnt : 0L;

            // 4. 近 7 天工单提交趋势（基于真实 create_time 统计）
            String sevenDaysAgoStart = today.minusDays(6).format(keyFmt) + " 00:00:00";
            QueryWrapper<SqlTicket> recentQw = ticketService.buildScopedTicketQuery(currentIdCard, null)
                    .select("create_time")
                    .ge("create_time", sevenDaysAgoStart);
            List<SqlTicket> recentTickets = sqlTicketMapper.selectList(recentQw);
            if (recentTickets != null) {
                for (SqlTicket t : recentTickets) {
                    if (t != null && t.getCreateTime() != null && t.getCreateTime().length() >= 10) {
                        String dayKey = t.getCreateTime().substring(0, 10);
                        if (dailyCounts.containsKey(dayKey)) {
                            dailyCounts.put(dayKey, dailyCounts.get(dayKey) + 1);
                        }
                    }
                }
            }
        }

        long pendingTickets = auditingCount + pendingApprovalCount + manualProcessingCount;
        long executedTickets = executedCount;
        long rejectedTickets = rejectedCount;

        // 实例数量、平台用户数量、业务资源组数量、真实 SQL 执行审计数
        long totalInstances = safeCount(dbInstanceMapper.selectCount(new QueryWrapper<>()));
        long totalUsers = safeCount(sysUserMapper.selectCount(new QueryWrapper<>()));
        long totalResourceGroups = safeCount(resourceGroupMapper.selectCount(new QueryWrapper<>()));
        long totalSqls = safeCountSqlAudit(null);

        // 工单状态真实分布 (Pie Chart)
        Map<String, Integer> statusDistribution = new LinkedHashMap<>();
        statusDistribution.put("待审批", (int) (auditingCount + pendingApprovalCount));
        statusDistribution.put("已执行归档", (int) executedCount);
        statusDistribution.put("待执行/定时", (int) (approvedCount + waitingExecutionCount + scheduledCount));
        statusDistribution.put("执行中", (int) executingCount);
        statusDistribution.put("待DBA线下反馈", (int) manualProcessingCount);
        statusDistribution.put("执行失败", (int) failedCount);
        statusDistribution.put("已驳回", (int) rejectedCount);
        statusDistribution.put("已终止", (int) terminatedCount);

        List<String> trendDates = new ArrayList<>(7);
        List<Integer> trendCounts = new ArrayList<>(7);
        for (int i = 6; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            trendDates.add(day.format(labelFmt));
            trendCounts.add(dailyCounts.getOrDefault(day.format(keyFmt), 0));
        }

        // 执行成功率（无执行记录时为 null，避免伪造 99 分）
        long finishedExecutions = executedCount + failedCount;
        Integer executionSuccessRate = finishedExecutions > 0
                ? (int) Math.round(executedCount * 100.0 / finishedExecutions)
                : null;

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("healthScore", executionSuccessRate);
        stats.put("executionSuccessRate", executionSuccessRate);
        stats.put("totalSqls", totalSqls);
        stats.put("riskSqls", riskTickets);
        stats.put("totalTickets", totalTickets);
        stats.put("pendingTickets", pendingTickets);
        stats.put("executedTickets", executedTickets);
        stats.put("failedTickets", failedCount);
        stats.put("executingTickets", executingCount);
        stats.put("rejectedTickets", rejectedTickets);
        stats.put("terminatedTickets", terminatedCount);
        stats.put("myTicketsCount", myTicketsCount);
        stats.put("instancesCount", totalInstances);
        stats.put("usersCount", totalUsers);
        stats.put("resourceGroupsCount", totalResourceGroups);
        stats.put("statusDistribution", statusDistribution);
        stats.put("trendDates", trendDates);
        stats.put("trendCounts", trendCounts);
        stats.put("clusterNodes", getClusterNodes());

        return stats;
    }

    /**
     * 获取当前真实运行的后端服务节点信息（不包含任何硬编码外网 IP 或虚构节点）
     */
    public List<Map<String, Object>> getClusterNodes() {
        String hostName = resolveLocalHostName();
        Runtime runtime = Runtime.getRuntime();
        long maxMem = runtime.maxMemory();
        long usedMem = runtime.totalMemory() - runtime.freeMemory();
        int memPct = maxMem > 0 ? (int) Math.min(100, Math.round(usedMem * 100.0 / maxMem)) : 0;
        long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
        long activeInstances = safeCount(dbInstanceMapper.selectCount(
                new QueryWrapper<DbInstance>().eq("status", "APPROVED")));

        Map<String, Object> localNode = new LinkedHashMap<>();
        localNode.put("nodeId", "node-" + hostName);
        localNode.put("name", "当前运行节点 (" + hostName + ")");
        localNode.put("hostName", hostName);
        localNode.put("role", "PRIMARY");
        localNode.put("roleName", "当前服务实例");
        localNode.put("status", "ONLINE");
        localNode.put("memoryUsage", memPct);
        localNode.put("usedMemoryMb", usedMem / (1024 * 1024));
        localNode.put("maxMemoryMb", maxMem / (1024 * 1024));
        localNode.put("availableProcessors", runtime.availableProcessors());
        localNode.put("uptime", formatUptime(uptimeMs));
        localNode.put("uptimeMs", uptimeMs);
        localNode.put("activeInstances", activeInstances);

        return List.of(localNode);
    }

    /**
     * 获取平台真实实例资产分布与后端进程运行状态（移除虚构的 TPS/QPS/BufferPool/阿里云 RDS 地址）
     */
    public Map<String, Object> getDatabaseMonitorStats(String nodeId, String currentIdCard) {
        Map<String, Object> monitor = new LinkedHashMap<>();

        List<DbInstance> allInstances = dbInstanceMapper.selectList(
                new QueryWrapper<DbInstance>().select("id", "db_type", "env", "status", "read_only_jdbc_url"));
        if (allInstances == null) {
            allInstances = Collections.emptyList();
        }

        long activeInstances = 0;
        long disabledInstances = 0;
        long prodInstances = 0;
        long nonProdInstances = 0;
        long readWriteSplitInstances = 0;
        Map<String, Long> dbTypeCounts = new LinkedHashMap<>();

        for (DbInstance inst : allInstances) {
            if ("DISABLED".equalsIgnoreCase(inst.getStatus())) {
                disabledInstances++;
            } else {
                activeInstances++;
            }
            if (DeployEnv.isNonProd(inst.getEnv())) {
                nonProdInstances++;
            } else {
                prodInstances++;
            }
            if (inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().trim().isEmpty()) {
                readWriteSplitInstances++;
            }
            String type = (inst.getDbType() != null && !inst.getDbType().isBlank())
                    ? inst.getDbType().trim().toLowerCase(Locale.ROOT)
                    : "mysql";
            dbTypeCounts.merge(type, 1L, Long::sum);
        }

        Runtime runtime = Runtime.getRuntime();
        long maxMem = runtime.maxMemory();
        long usedMem = runtime.totalMemory() - runtime.freeMemory();
        int jvmMemoryUsage = maxMem > 0 ? (int) Math.min(100, Math.round(usedMem * 100.0 / maxMem)) : 0;
        long uptimeMs = ManagementFactory.getRuntimeMXBean().getUptime();
        String hostName = resolveLocalHostName();

        long executedSqlCount = safeCountSqlAudit(null);
        long failedSqlCount = safeCountSqlAudit("FAILED");
        long queryCount24h = safeCountRecentQueries();

        monitor.put("hostName", hostName);
        monitor.put("status", "ONLINE");
        monitor.put("uptime", formatUptime(uptimeMs));
        monitor.put("availableProcessors", runtime.availableProcessors());
        monitor.put("jvmMemoryUsage", jvmMemoryUsage);
        monitor.put("jvmUsedMb", usedMem / (1024 * 1024));
        monitor.put("jvmMaxMb", maxMem / (1024 * 1024));

        monitor.put("totalInstances", allInstances.size());
        monitor.put("activeInstances", activeInstances);
        monitor.put("disabledInstances", disabledInstances);
        monitor.put("prodInstances", prodInstances);
        monitor.put("nonProdInstances", nonProdInstances);
        monitor.put("readOnlyReplicaInstances", readWriteSplitInstances);
        monitor.put("readWriteSplittingActive", readWriteSplitInstances > 0);
        monitor.put("dbTypeBreakdown", dbTypeCounts);

        monitor.put("executedSqlCount", executedSqlCount);
        monitor.put("failedSqlCount", failedSqlCount);
        monitor.put("queryCount24h", queryCount24h);

        return monitor;
    }

    public Map<String, Object> getDatabaseMonitorStats(String currentIdCard) {
        return getDatabaseMonitorStats(null, currentIdCard);
    }

    private long safeCount(Long val) {
        return val != null ? val : 0L;
    }

    private long safeCountSqlAudit(String status) {
        try {
            QueryWrapper<SqlAuditLog> qw = new QueryWrapper<>();
            if (status != null) {
                qw.eq("status", status);
            }
            return safeCount(sqlAuditLogMapper.selectCount(qw));
        } catch (Exception e) {
            log.debug("统计 sql_audit_log 失败: {}", e.getMessage());
            return 0L;
        }
    }

    private long safeCountRecentQueries() {
        try {
            Date since = new Date(System.currentTimeMillis() - 24L * 60 * 60 * 1000);
            return safeCount(queryAuditLogMapper.selectCount(
                    new QueryWrapper<QueryAuditLog>().ge("create_time", since)));
        } catch (Exception e) {
            log.debug("统计 query_audit_log 失败: {}", e.getMessage());
            return 0L;
        }
    }

    private static String resolveLocalHostName() {
        try {
            String host = InetAddress.getLocalHost().getHostName();
            if (host != null && !host.isBlank()) {
                return host.trim();
            }
        } catch (Exception ignored) {
        }
        return "localhost";
    }

    private static String formatUptime(long uptimeMs) {
        long totalMinutes = Math.max(0L, uptimeMs / 60_000L);
        long days = totalMinutes / (24 * 60);
        long hours = (totalMinutes % (24 * 60)) / 60;
        long minutes = totalMinutes % 60;
        if (days > 0) {
            return days + "天 " + hours + "小时";
        }
        if (hours > 0) {
            return hours + "小时 " + minutes + "分钟";
        }
        return minutes + "分钟";
    }

    private String extractStringIgnoreCase(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                return entry.getValue().toString().trim();
            }
        }
        return "";
    }

    private long extractLongIgnoreCase(Map<String, Object> row, String key) {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(key) && entry.getValue() != null) {
                Object v = entry.getValue();
                if (v instanceof Number) return ((Number) v).longValue();
                try {
                    return Long.parseLong(v.toString().trim());
                } catch (NumberFormatException ignored) {
                    return 0L;
                }
            }
        }
        return 0L;
    }
}
