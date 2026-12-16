package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SqlTicket;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;

/**
 * SQL 审计日志中心与合规报表服务（B13 / F10）
 * <p>
 * 1. 所有指标与 24 小时趋势、操作分布全部基于真实审计记录计算，彻底消除虚构底数与随机数；
 * 2. 提供全量 SM3 防篡改哈希链完整性校验与等保合规统计报表；
 * 3. 支持导出 RFC-4180 防公式注入 CSV 与含哈希链验真证书的 HTML/PDF 打印级合规报告。
 * </p>
 */
@Slf4j
@Service
public class AuditService {

    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final QueryAuditConfigService queryAuditConfigService;

    @Autowired(required = false)
    private AuditChainService auditChainService;

    @Autowired(required = false)
    private DbInstanceMapper dbInstanceMapper;

    @Autowired(required = false)
    private BrandingService brandingService;

    public AuditService(SqlAuditLogMapper sqlAuditLogMapper,
                        SqlTicketMapper sqlTicketMapper,
                        QueryAuditLogMapper queryAuditLogMapper,
                        QueryAuditConfigService queryAuditConfigService) {
        this.sqlAuditLogMapper = sqlAuditLogMapper;
        this.sqlTicketMapper = sqlTicketMapper;
        this.queryAuditLogMapper = queryAuditLogMapper;
        this.queryAuditConfigService = queryAuditConfigService;
    }

    public AuditChainService.VerificationReport verifyHashChain() {
        if (auditChainService != null) {
            return auditChainService.verifyChain();
        }
        List<SqlAuditLog> logs = sqlAuditLogMapper.selectList(new QueryWrapper<SqlAuditLog>().orderByAsc("id"));
        return AuditChainService.verifyRecords(logs);
    }

    public Map<String, Object> listAuditLogs(String keyword, String status, Long ticketId, Long minDuration, Long maxDuration, Integer page, Integer size) {
        int currentPage = (page != null && page > 0) ? page : 1;
        int pageSize = (size != null && size > 0) ? Math.min(size, 100) : 20;

        QueryWrapper<SqlAuditLog> qw = new QueryWrapper<>();
        if (ticketId != null) {
            qw.eq("ticket_id", ticketId);
        }
        if (status != null && !status.trim().isEmpty() && !"ALL".equalsIgnoreCase(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        if (minDuration != null && minDuration >= 0) {
            qw.ge("cost_time_ms", minDuration);
        }
        if (maxDuration != null && maxDuration > 0) {
            qw.le("cost_time_ms", maxDuration);
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(wrapper -> wrapper.like("execute_sql", kw)
                    .or().like("error_trace", kw)
                    .or().like("executor", kw)
                    .or().like("current_hash", kw));
        }

        Long total = sqlAuditLogMapper.selectCount(qw);
        qw.orderByDesc("id");
        qw.last("LIMIT " + pageSize + " OFFSET " + ((currentPage - 1) * pageSize));

        List<SqlAuditLog> records = sqlAuditLogMapper.selectList(qw);

        Map<String, Object> result = new HashMap<>();
        result.put("total", total != null ? total : 0);
        result.put("page", currentPage);
        result.put("size", pageSize);
        result.put("records", records != null ? records : Collections.emptyList());
        return result;
    }

    /**
     * 聚合真实的企业数据安全与 SQL 合规分析大屏指标（彻底移除写死底数与伪随机趋势）
     */
    public Map<String, Object> getDashboardStats() {
        Long totalSql = sqlAuditLogMapper.selectCount(new QueryWrapper<>());
        Long successSql = sqlAuditLogMapper.selectCount(new QueryWrapper<SqlAuditLog>().eq("status", "SUCCESS"));
        Long failedSql = sqlAuditLogMapper.selectCount(new QueryWrapper<SqlAuditLog>().eq("status", "FAILED"));
        Long slowSql = sqlAuditLogMapper.selectCount(new QueryWrapper<SqlAuditLog>().ge("cost_time_ms", 300));

        long total = (totalSql != null && totalSql > 0) ? totalSql : 0;
        long success = (successSql != null) ? successSql : 0;
        long failed = (failedSql != null) ? failedSql : 0;
        long slow = (slowSql != null) ? slowSql : 0;

        double successRate = total > 0 ? ((double) success / total) * 100 : 100.0;
        int complianceScore = total == 0
                ? 100
                : Math.max(0, Math.min(100, (int) Math.round(100.0 - ((double) failed / total) * 40.0 - ((double) slow / total) * 15.0)));

        List<SqlAuditLog> slowSqlTop10 = sqlAuditLogMapper.selectList(
                new QueryWrapper<SqlAuditLog>()
                        .orderByDesc("cost_time_ms")
                        .last("LIMIT 10")
        );

        List<SqlAuditLog> sampleLogs = sqlAuditLogMapper.selectList(
                new QueryWrapper<SqlAuditLog>().orderByDesc("id").last("LIMIT 1000")
        );

        int updateCount = 0, insertCount = 0, deleteCount = 0, ddlCount = 0, selectCount = 0, otherCount = 0;
        int[] hourExecuted = new int[24];
        int[] hourFailed = new int[24];
        ZoneId zone = ZoneId.systemDefault();

        if (sampleLogs != null) {
            for (SqlAuditLog logItem : sampleLogs) {
                String sql = logItem.getExecuteSql() != null ? logItem.getExecuteSql().trim().toUpperCase(Locale.ROOT) : "";
                if (sql.startsWith("UPDATE")) updateCount++;
                else if (sql.startsWith("INSERT")) insertCount++;
                else if (sql.startsWith("DELETE")) deleteCount++;
                else if (sql.startsWith("ALTER") || sql.startsWith("CREATE") || sql.startsWith("DROP") || sql.startsWith("TRUNCATE")) ddlCount++;
                else if (sql.startsWith("SELECT") || sql.startsWith("SHOW") || sql.startsWith("DESC") || sql.startsWith("EXPLAIN")) selectCount++;
                else otherCount++;

                int hour = extractHour(logItem, zone);
                if (hour >= 0 && hour < 24) {
                    hourExecuted[hour]++;
                    if ("FAILED".equalsIgnoreCase(logItem.getStatus())) {
                        hourFailed[hour]++;
                    }
                }
            }
        }

        // 合并真实在线查询日志的 SELECT 计数与 24 小时分布
        List<QueryAuditLog> recentQueries = Collections.emptyList();
        try {
            recentQueries = queryAuditLogMapper.selectList(
                    new QueryWrapper<QueryAuditLog>().orderByDesc("id").last("LIMIT 1000"));
        } catch (Exception ignored) {
        }
        if (recentQueries != null) {
            for (QueryAuditLog q : recentQueries) {
                selectCount++;
                if (q.getCreateTime() != null) {
                    int h = ZonedDateTime.ofInstant(q.getCreateTime().toInstant(), zone).getHour();
                    hourExecuted[h]++;
                    if ("FAILED".equalsIgnoreCase(q.getStatus())) {
                        hourFailed[h]++;
                    }
                }
            }
        }

        List<Map<String, Object>> operationDistribution = List.of(
                Map.of("name", "UPDATE 变更", "value", updateCount),
                Map.of("name", "INSERT 插入", "value", insertCount),
                Map.of("name", "DELETE 删除", "value", deleteCount),
                Map.of("name", "DDL 结构变更", "value", ddlCount),
                Map.of("name", "SELECT 检索", "value", selectCount),
                Map.of("name", "其他管理指令", "value", otherCount)
        );

        List<Map<String, Object>> hourlyTrend = new ArrayList<>(24);
        for (int h = 0; h < 24; h++) {
            String hourStr = String.format("%02d:00", h);
            hourlyTrend.add(Map.of(
                    "hour", hourStr,
                    "executedCount", hourExecuted[h],
                    "blockedCount", hourFailed[h]
            ));
        }

        Map<String, Object> stats = new HashMap<>();
        stats.put("totalCount", total);
        stats.put("successCount", success);
        stats.put("failedCount", failed);
        stats.put("slowSqlCount", slow);
        stats.put("successRate", String.format("%.1f", successRate));
        stats.put("complianceScore", complianceScore);
        stats.put("slowSqlTop10", slowSqlTop10 != null ? slowSqlTop10 : Collections.emptyList());
        stats.put("operationDistribution", operationDistribution);
        stats.put("hourlyTrend", hourlyTrend);
        return stats;
    }

    /**
     * F10: 多维度等保合规审计统计报表（按人、按实例、按时间段聚合，附带实时 SM3 哈希链验真证书）
     */
    public Map<String, Object> getComplianceReport(String startDate, String endDate, String executor, Long instanceId) {
        QueryWrapper<SqlAuditLog> qw = new QueryWrapper<>();
        if (executor != null && !executor.isBlank()) {
            qw.like("executor", executor.trim());
        }
        if (startDate != null && !startDate.isBlank()) {
            qw.ge("created_at", startDate.trim() + (startDate.trim().length() <= 10 ? " 00:00:00" : ""));
        }
        if (endDate != null && !endDate.isBlank()) {
            qw.le("created_at", endDate.trim() + (endDate.trim().length() <= 10 ? " 23:59:59" : ""));
        }
        qw.orderByDesc("id").last("LIMIT 5000");
        List<SqlAuditLog> logs = sqlAuditLogMapper.selectList(qw);
        if (logs == null) logs = Collections.emptyList();

        // 关联工单与实例名称
        Set<Long> ticketIds = new HashSet<>();
        for (SqlAuditLog l : logs) {
            if (l.getTicketId() != null) ticketIds.add(l.getTicketId());
        }
        Map<Long, SqlTicket> ticketMap = new HashMap<>();
        if (!ticketIds.isEmpty()) {
            List<SqlTicket> tickets = sqlTicketMapper.selectBatchIds(ticketIds);
            if (tickets != null) {
                for (SqlTicket t : tickets) {
                    ticketMap.put(t.getId(), t);
                }
            }
        }
        Map<Long, String> instanceNames = new HashMap<>();
        if (dbInstanceMapper != null) {
            try {
                List<DbInstance> allInst = dbInstanceMapper.selectList(new QueryWrapper<>());
                if (allInst != null) {
                    for (DbInstance inst : allInst) {
                        instanceNames.put(inst.getId(), inst.getName() != null ? inst.getName() : ("实例 #" + inst.getId()));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        List<SqlAuditLog> filtered = new ArrayList<>();
        Map<String, Long> byExecutor = new LinkedHashMap<>();
        Map<String, Long> byInstance = new LinkedHashMap<>();
        Map<String, Long> byStatus = new LinkedHashMap<>();
        long totalDurationMs = 0L;

        for (SqlAuditLog l : logs) {
            SqlTicket t = l.getTicketId() != null ? ticketMap.get(l.getTicketId()) : null;
            if (instanceId != null && (t == null || !instanceId.equals(t.getInstanceId()))) {
                continue;
            }
            filtered.add(l);
            String execUser = (l.getExecutor() != null && !l.getExecutor().isBlank()) ? l.getExecutor() : "system_engine";
            byExecutor.merge(execUser, 1L, Long::sum);
            String instName = (t != null && t.getInstanceId() != null)
                    ? instanceNames.getOrDefault(t.getInstanceId(), "实例 #" + t.getInstanceId())
                    : "未关联实例";
            byInstance.merge(instName, 1L, Long::sum);
            String st = l.getStatus() != null ? l.getStatus().toUpperCase(Locale.ROOT) : "UNKNOWN";
            byStatus.merge(st, 1L, Long::sum);
            if (l.getCostTimeMs() != null) totalDurationMs += l.getCostTimeMs();
        }

        AuditChainService.VerificationReport chainReport = verifyHashChain();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("generatedAt", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        report.put("filters", Map.of(
                "startDate", startDate != null ? startDate : "",
                "endDate", endDate != null ? endDate : "",
                "executor", executor != null ? executor : "",
                "instanceId", instanceId != null ? instanceId : ""
        ));
        report.put("totalRecords", filtered.size());
        report.put("successCount", byStatus.getOrDefault("SUCCESS", 0L));
        report.put("failedCount", byStatus.getOrDefault("FAILED", 0L));
        report.put("avgCostTimeMs", filtered.isEmpty() ? 0 : Math.round((double) totalDurationMs / filtered.size()));
        report.put("byExecutor", byExecutor);
        report.put("byInstance", byInstance);
        report.put("byStatus", byStatus);
        report.put("hashChainVerification", chainReport);
        return report;
    }

    /**
     * 导出 SQL 审计日志：支持标准 CSV（防公式注入）与合规打印报告 HTML（附 SM3 哈希链校验结果，浏览器可直接另存 PDF）
     */
    public void exportAuditLogs(String keyword, String status, Long ticketId, String format, HttpServletResponse response) {
        if ("html".equalsIgnoreCase(format)) {
            exportComplianceHtmlReport(keyword, status, ticketId, response);
            return;
        }
        exportAuditLogsCsv(keyword, status, ticketId, response);
    }

    public void exportAuditLogs(String keyword, String status, Long ticketId, HttpServletResponse response) {
        exportAuditLogsCsv(keyword, status, ticketId, response);
    }

    private void exportAuditLogsCsv(String keyword, String status, Long ticketId, HttpServletResponse response) {
        try {
            List<SqlAuditLog> logs = queryExportLogs(keyword, status, ticketId);
            AuditChainService.VerificationReport chainReport = verifyHashChain();

            String filename = "pacer_sql_audit_report_" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()) + ".csv";
            response.setContentType("text/csv; charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");

            try (OutputStream out = response.getOutputStream()) {
                out.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});

                String header = "审计日志ID,关联工单ID,执行人,执行时间(UTC),执行SQL明细,执行状态,耗时(ms),签名版本,前序防篡改哈希,当前存证哈希(SM3),报错跟踪\n";
                out.write(header.getBytes(StandardCharsets.UTF_8));

                if (logs != null) {
                    for (SqlAuditLog l : logs) {
                        StringBuilder row = new StringBuilder();
                        row.append(sanitizeCsvCell(l.getId())).append(",");
                        row.append(sanitizeCsvCell(l.getTicketId())).append(",");
                        row.append(sanitizeCsvCell(l.getExecutor() != null ? l.getExecutor() : "system_engine")).append(",");
                        row.append(sanitizeCsvCell(l.getExecuteTime() != null ? l.getExecuteTime() : "")).append(",");
                        row.append(sanitizeCsvCell(l.getExecuteSql())).append(",");
                        row.append(sanitizeCsvCell(l.getStatus())).append(",");
                        row.append(sanitizeCsvCell(l.getCostTimeMs() != null ? l.getCostTimeMs() : 0)).append(",");
                        row.append(sanitizeCsvCell(l.getHashVersion() != null ? "v" + l.getHashVersion() : "v1")).append(",");
                        row.append(sanitizeCsvCell(l.getPreviousHash())).append(",");
                        row.append(sanitizeCsvCell(l.getCurrentHash())).append(",");
                        row.append(sanitizeCsvCell(l.getErrorTrace())).append("\n");
                        out.write(row.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
                // 尾部附带哈希链完整性验真摘要行
                String footer = "\n" + sanitizeCsvCell("SM3哈希链验真结论") + ","
                        + sanitizeCsvCell(chainReport.isValid() ? "PASS（完整无篡改）" : "ALERT（检测到异常记录）") + ","
                        + sanitizeCsvCell("校验总数=" + chainReport.getTotalChecked()) + ","
                        + sanitizeCsvCell("校验时间=" + chainReport.getVerifiedAt()) + ","
                        + sanitizeCsvCell(chainReport.getSummary()) + "\n";
                out.write(footer.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception e) {
            log.error("Failed to export audit logs CSV: {}", e.getMessage(), e);
        }
    }

    private void exportComplianceHtmlReport(String keyword, String status, Long ticketId, HttpServletResponse response) {
        try {
            List<SqlAuditLog> logs = queryExportLogs(keyword, status, ticketId);
            AuditChainService.VerificationReport chain = verifyHashChain();
            String product = brandingService != null ? brandingService.getProductName() : "稳骥 Pacer";
            String nowStr = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

            String filename = "pacer_compliance_report_" + new SimpleDateFormat("yyyyMMddHHmmss").format(new Date()) + ".html";
            response.setContentType("text/html; charset=UTF-8");
            response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");

            long successCount = logs.stream().filter(l -> "SUCCESS".equalsIgnoreCase(l.getStatus())).count();
            long failedCount = logs.size() - successCount;

            StringBuilder html = new StringBuilder();
            html.append("<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'><title>")
                    .append(escHtml(product)).append(" 合规审计报告</title>")
                    .append("<style>body{font-family:-apple-system,BlinkMacSystemFont,'PingFang SC',sans-serif;margin:28px;color:#0f172a;}")
                    .append(".card{border:1px solid #cbd5e1;border-radius:10px;padding:16px 20px;margin-bottom:18px;background:#f8fafc;}")
                    .append(".ok{border-left:5px solid #16a34a;background:#f0fdf4;}.bad{border-left:5px solid #dc2626;background:#fef2f2;}")
                    .append("table{width:100%;border-collapse:collapse;font-size:12px;}th,td{border:1px solid #cbd5e1;padding:6px 8px;text-align:left;vertical-align:top;}")
                    .append("th{background:#e2e8f0;}code{font-family:Consolas,monospace;word-break:break-all;}</style></head><body>");
            html.append("<h1>").append(escHtml(product)).append(" · 数据库变更安全合规审计报告</h1>");
            html.append("<p>导出时间：").append(escHtml(nowStr)).append(" ｜ 记录总数：").append(logs.size())
                    .append(" ｜ 成功：").append(successCount).append(" ｜ 失败：").append(failedCount).append("</p>");
            html.append("<div class='card ").append(chain.isValid() ? "ok" : "bad").append("'>")
                    .append("<h3>SM3 防篡改哈希链完整性校验结果：")
                    .append(chain.isValid() ? "✅ 通过（完整无篡改）" : "❌ 告警（检测到异常记录）").append("</h3>")
                    .append("<p>").append(escHtml(chain.getSummary())).append("</p>")
                    .append("<p>校验时间：<code>").append(escHtml(chain.getVerifiedAt())).append("</code> ｜ 末条存证哈希：<code>")
                    .append(escHtml(chain.getLatestHash())).append("</code></p></div>");

            html.append("<table><thead><tr><th>ID</th><th>工单</th><th>执行人</th><th>执行时间(UTC)</th><th>状态</th><th>耗时(ms)</th><th>执行SQL</th><th>SM3哈希</th></tr></thead><tbody>");
            for (SqlAuditLog l : logs) {
                html.append("<tr><td>").append(l.getId()).append("</td><td>")
                        .append(l.getTicketId() != null ? "#" + l.getTicketId() : "-").append("</td><td>")
                        .append(escHtml(l.getExecutor() != null ? l.getExecutor() : "system_engine")).append("</td><td>")
                        .append(escHtml(l.getExecuteTime() != null ? l.getExecuteTime() : "")).append("</td><td>")
                        .append(escHtml(l.getStatus())).append("</td><td>")
                        .append(l.getCostTimeMs() != null ? l.getCostTimeMs() : 0).append("</td><td><code>")
                        .append(escHtml(l.getExecuteSql())).append("</code></td><td><code>")
                        .append(escHtml(l.getCurrentHash())).append("</code></td></tr>");
            }
            html.append("</tbody></table></body></html>");

            try (OutputStream out = response.getOutputStream()) {
                out.write(html.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception e) {
            log.error("Failed to export HTML compliance report: {}", e.getMessage(), e);
        }
    }

    private List<SqlAuditLog> queryExportLogs(String keyword, String status, Long ticketId) {
        QueryWrapper<SqlAuditLog> qw = new QueryWrapper<>();
        if (ticketId != null) {
            qw.eq("ticket_id", ticketId);
        }
        if (status != null && !status.trim().isEmpty() && !"ALL".equalsIgnoreCase(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(wrapper -> wrapper.like("execute_sql", kw)
                    .or().like("error_trace", kw)
                    .or().like("executor", kw));
        }
        qw.orderByDesc("id").last("LIMIT 5000");
        List<SqlAuditLog> list = sqlAuditLogMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    private static int extractHour(SqlAuditLog item, ZoneId zone) {
        if (item.getExecuteTime() != null && !item.getExecuteTime().isBlank()) {
            try {
                return ZonedDateTime.ofInstant(Instant.parse(item.getExecuteTime().trim()), zone).getHour();
            } catch (Exception ignored) {
            }
        }
        if (item.getCreatedAt() != null) {
            return ZonedDateTime.ofInstant(item.getCreatedAt().toInstant(), zone).getHour();
        }
        return -1;
    }

    private static String escHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    public static String sanitizeCsvCell(Object rawValue) {
        if (rawValue == null) {
            return "\"\"";
        }
        String raw = String.valueOf(rawValue);
        String singleLine = raw.replace("\r\n", " ").replace("\n", " ");
        boolean dangerous = false;
        if (!singleLine.isEmpty()) {
            char first = singleLine.charAt(0);
            if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
                dangerous = true;
            } else {
                String ltrimmed = singleLine.replaceFirst("^[\\t\\r ]+", "");
                if (!ltrimmed.isEmpty()) {
                    char firstNonWs = ltrimmed.charAt(0);
                    if (firstNonWs == '=' || firstNonWs == '+' || firstNonWs == '-' || firstNonWs == '@') {
                        dangerous = true;
                    }
                }
            }
        }
        String cleaned = singleLine.replace("\r", " ");
        if (dangerous) {
            cleaned = "'" + cleaned;
        }
        String escaped = cleaned.replace("\"", "\"\"");
        return "\"" + escaped + "\"";
    }

    public Map<String, Object> listQueryAuditLogs(String keyword, String opType, String dbName, String status,
                                                  String username, Long minDuration, Long maxDuration,
                                                  Integer page, Integer size) {
        int currentPage = (page != null && page > 0) ? page : 1;
        int pageSize = (size != null && size > 0) ? Math.min(size, 100) : 20;

        QueryWrapper<QueryAuditLog> qw = new QueryWrapper<>();
        if (opType != null && !opType.trim().isEmpty() && !"ALL".equalsIgnoreCase(opType)) {
            qw.eq("op_type", opType.trim().toUpperCase(Locale.ROOT));
        }
        if (dbName != null && !dbName.trim().isEmpty()) {
            qw.eq("db_name", dbName.trim());
        }
        if (status != null && !status.trim().isEmpty() && !"ALL".equalsIgnoreCase(status)) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        if (username != null && !username.trim().isEmpty()) {
            qw.and(w -> w.like("username", username.trim()).or().like("real_name", username.trim()));
        }
        if (minDuration != null && minDuration >= 0) {
            qw.ge("cost_ms", minDuration);
        }
        if (maxDuration != null && maxDuration > 0) {
            qw.le("cost_ms", maxDuration);
        }
        if (keyword != null && !keyword.trim().isEmpty()) {
            qw.and(w -> w.like("sql_text", keyword.trim())
                    .or().like("error_msg", keyword.trim())
                    .or().like("instance_name", keyword.trim()));
        }

        Long total = queryAuditLogMapper.selectCount(qw);
        qw.orderByDesc("id");
        qw.last("LIMIT " + pageSize + " OFFSET " + ((currentPage - 1) * pageSize));

        List<QueryAuditLog> records = queryAuditLogMapper.selectList(qw);

        Map<String, Object> result = new HashMap<>();
        result.put("records", records != null ? records : new ArrayList<>());
        result.put("total", total != null ? total : 0);
        result.put("page", currentPage);
        result.put("size", pageSize);
        return result;
    }

    public QueryAuditConfigService.AuditPolicyConfig getQueryAuditConfig() {
        return queryAuditConfigService.getConfig();
    }

    public void updateQueryAuditConfig(QueryAuditConfigService.AuditPolicyConfig config) {
        queryAuditConfigService.updateConfig(config);
    }
}
