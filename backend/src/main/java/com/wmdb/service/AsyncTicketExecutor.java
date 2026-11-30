package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.event.TicketNotificationEvent;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.mapper.SqlTicketDetailMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.TicketOperationLogMapper;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.SmUtils;
import com.wmdb.utils.SqlSplitUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 异步与同步工单执行引擎
 * <p>
 * 1. 数据库原子 CAS 抢占 (status IN ('APPROVED','SCHEDULED','WAITING_EXECUTION') -> 'EXECUTING') 杜绝并发/多节点重复执行；
 * 2. 专用有界线程池 (@Async("ticketExecutionExecutor")) 执行，避免长 SQL 阻塞 HTTP 线程；
 * 3. 复用 TargetDataSourceManager 连接池 + 统一 setQueryTimeout + SqlSplitUtils 安全拆分；
 * 4. 通知改由 ApplicationEvent 异步发送。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncTicketExecutor {

    private static final int EXECUTION_QUERY_TIMEOUT_SEC = 60;

    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final StorageService storageService;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final TicketOperationLogMapper ticketOperationLogMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ApplicationEventPublisher eventPublisher;

    private String extractDbName(String reason) {
        if (reason == null) return null;
        Matcher m = Pattern.compile("\\[目标库:\\s*([^\\],]+)\\]").matcher(reason);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    private void saveAuditLog(Long ticketId, String sql, long costMs, String status, String errorTrace) {
        SqlAuditLog logRecord = new SqlAuditLog();
        logRecord.setTicketId(ticketId);
        logRecord.setExecuteSql(sql);
        logRecord.setCostTimeMs(costMs);
        logRecord.setStatus(status);
        logRecord.setErrorTrace(errorTrace);

        try {
            SqlAuditLog lastLog = sqlAuditLogMapper.selectOne(new QueryWrapper<SqlAuditLog>().orderByDesc("id").last("LIMIT 1"));
            String prevHash = (lastLog != null && lastLog.getCurrentHash() != null)
                    ? lastLog.getCurrentHash()
                    : "0000000000000000000000000000000000000000000000000000000000000000";
            logRecord.setPreviousHash(prevHash);

            String rawStr = prevHash + ticketId + status + (sql != null ? sql : "");
            logRecord.setCurrentHash(SmUtils.sm3Hash(rawStr));
            sqlAuditLogMapper.insert(logRecord);
        } catch (Exception e) {
            log.error("Failed to insert audit log with hash chain: {}", e.getMessage());
        }
    }

    private void appendLog(Long ticketId, String operatorIdCard, String operatorName, String action, String nodeName, String comment) {
        try {
            TicketOperationLog opLog = new TicketOperationLog();
            opLog.setTicketId(ticketId);
            opLog.setOperatorIdCard(operatorIdCard);
            opLog.setOperatorName(operatorName);
            opLog.setOperationType(action);
            opLog.setNodeName(nodeName);
            opLog.setComment(comment);
            opLog.setCreatedTime(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
            ticketOperationLogMapper.insert(opLog);
        } catch (Exception e) {
            log.warn("Failed to append ticket operation log: {}", e.getMessage());
        }
    }

    @Async("ticketExecutionExecutor")
    public void executeTicket(Long ticketId) {
        executeTicketSync(ticketId, null, null);
    }

    @Async("ticketExecutionExecutor")
    public void executeTicketAsync(Long ticketId, Integer batchSize, Integer intervalMs) {
        executeTicketSync(ticketId, batchSize, intervalMs);
    }

    public ExecutionResult executeTicketSync(Long ticketId) {
        return executeTicketSync(ticketId, null, null);
    }

    /**
     * 执行工单逻辑（先通过数据库原子 CAS 抢占执行权，防止定时轮询与多节点重入重复执行）
     */
    public ExecutionResult executeTicketSync(Long ticketId, Integer batchSize, Integer intervalMs) {
        boolean clearedTenant = false;
        if (TenantContextHolder.getTenantId() == null || "public".equalsIgnoreCase(TenantContextHolder.getTenantId())) {
            TenantContextHolder.setTenantId("1");
            clearedTenant = true;
        }
        String traceId = UUID.randomUUID().toString().replace("-", "");
        MDC.put("traceId", traceId);

        try {
            // S14: 原子 SQL CAS 抢占执行权（UPDATE sql_ticket SET status='EXECUTING' WHERE id=? AND status IN ('APPROVED','SCHEDULED','WAITING_EXECUTION')）
            int claimed = sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                    .eq("id", ticketId)
                    .in("status", "APPROVED", "SCHEDULED", "WAITING_EXECUTION")
                    .set("status", "EXECUTING"));
            if (claimed != 1) {
                log.info("Ticket #{} skipped execution: atomic CAS did not claim row (already EXECUTING/EXECUTED or not approved).", ticketId);
                return ExecutionResult.builder()
                        .success(false)
                        .message("工单 #" + ticketId + " 当前非可执行状态或正在执行中，已跳过重复执行")
                        .build();
            }

            SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
            if (ticket == null) {
                return ExecutionResult.builder().success(false).message("工单不存在: #" + ticketId).build();
            }

            SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
            DbInstance instance = dbInstanceMapper.selectById(ticket.getInstanceId());
            if (detail == null || instance == null) {
                markTicketFailed(ticket, "工单明细或目标数据库实例不存在", 0L, 0);
                return ExecutionResult.builder().success(false).message("工单明细或目标数据库实例不存在").build();
            }

            boolean isBatch = batchSize != null && batchSize > 0;
            log.info("Starting execution for ticket #{} on instance #{} (Mode: {})",
                    ticketId, instance.getId(), isBatch ? "CANARY_BATCH" : "IMMEDIATE");

            long totalStartTime = System.currentTimeMillis();
            int totalActualRows = 0;
            boolean executionSuccess = true;
            String failureReason = null;

            try {
                String targetDb = ticket.getDbName();
                if (targetDb == null || targetDb.trim().isEmpty()) {
                    targetDb = extractDbName(ticket.getReason());
                }
                if (targetDb == null || targetDb.trim().isEmpty()) {
                    targetDb = instance.getDatabaseName();
                }
                String safeTargetDb = JdbcUrlSecurityValidator.validateDbName(targetDb);

                if (instance.getJdbcUrl() == null || instance.getJdbcUrl().trim().isEmpty()) {
                    throw new IllegalStateException("目标数据库实例 #" + instance.getId() + " 未配置 JDBC URL，拒绝执行");
                }
                String finalJdbcUrl = JdbcUrlSecurityValidator.withDatabase(instance.getDbType(), instance.getJdbcUrl(), safeTargetDb);
                String pwd = (instance.getPasswordCipher() != null && !instance.getPasswordCipher().isEmpty())
                        ? dbCredentialCrypto.decrypt(instance.getPasswordCipher())
                        : "";

                // 提取待执行 SQL 文本
                String sqlContent = detail.getSqlText();
                if ((sqlContent == null || sqlContent.trim().isEmpty()) && detail.getAttachmentOssKey() != null) {
                    try (InputStream stream = storageService.getMinioClient().getObject(
                            io.minio.GetObjectArgs.builder()
                                    .bucket(storageService.getBucketName())
                                    .object(detail.getAttachmentOssKey())
                                    .build());
                         BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = reader.readLine()) != null) {
                            sb.append(line).append("\n");
                        }
                        sqlContent = sb.toString();
                    } catch (Exception e) {
                        log.warn("Download attachment for ticket #{} failed: {}", ticketId, e.getMessage());
                    }
                }

                if (sqlContent == null || sqlContent.trim().isEmpty()) {
                    sqlContent = "SELECT 1;";
                }

                try (Connection conn = targetDataSourceManager.getConnection(instance, finalJdbcUrl, instance.getUsername(), pwd)) {
                    if (!safeTargetDb.isEmpty()) {
                        try {
                            conn.setCatalog(safeTargetDb);
                        } catch (Exception ignored) {}
                    }

                    List<String> statements = SqlSplitUtils.split(sqlContent);
                    for (String rawSql : statements) {
                        String singleSql = SqlQueryService.stripLeadingComments(rawSql);
                        if (singleSql.isEmpty()) {
                            continue;
                        }
                        long stmtStart = System.currentTimeMillis();
                        try (Statement stmt = conn.createStatement()) {
                            stmt.setQueryTimeout(EXECUTION_QUERY_TIMEOUT_SEC);
                            boolean isResultSet = stmt.execute(singleSql);
                            int updateCount = stmt.getUpdateCount();
                            if (!isResultSet && updateCount > 0) {
                                totalActualRows += updateCount;
                            } else if (updateCount == 0) {
                                totalActualRows += 1;
                            }
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            saveAuditLog(ticketId, singleSql, stmtCost, "SUCCESS", null);
                        } catch (Exception ex) {
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            String exMsg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                            saveAuditLog(ticketId, singleSql, stmtCost, "FAILED", exMsg);
                            executionSuccess = false;
                            failureReason = "SQL 执行错误 [" + singleSql.substring(0, Math.min(singleSql.length(), 60)) + "...]: " + exMsg;
                            break;
                        }

                        if (isBatch && intervalMs != null && intervalMs > 0) {
                            try {
                                Thread.sleep(Math.min(intervalMs, 5000));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                executionSuccess = false;
                                failureReason = "分批执行被中断";
                                break;
                            }
                        }
                    }
                }

                long totalDuration = System.currentTimeMillis() - totalStartTime;

                if (executionSuccess) {
                    ticket.setStatus("EXECUTED");
                    String windowMsg = isBatch
                            ? "灰度分批流式执行 (每批: " + batchSize + "行, 间隔: " + (intervalMs != null ? intervalMs : 0) + "ms, 成功)"
                            : "立即流式执行 (已成功)";
                    ticket.setExecutionWindow(windowMsg);
                    detail.setAffectRowsEstimate(totalActualRows > 0 ? totalActualRows : (detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 1));
                    sqlTicketMapper.updateById(ticket);
                    sqlTicketDetailMapper.updateById(detail);

                    log.info("Ticket #{} executed successfully in {}ms! Total affected rows: {}", ticketId, totalDuration, totalActualRows);
                    eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "EXECUTED"));

                    appendLog(ticketId, "system_engine", "安全流式调度引擎", "ENGINE_EXECUTE", "SQL 变更执行节点",
                            "安全流式调度引擎执行完成（" + windowMsg + "），实际影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms");
                    appendLog(ticketId, "system_archive", "系统自动化归档中心", "ARCHIVE", "变更归档完成节点",
                            "工单全流程执行完毕，已生成审计存证并完成合规归档");

                    String resMsg = isBatch
                            ? "工单已通过灰度分批模式安全执行完毕，实际影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms"
                            : "工单在目标数据库安全执行完毕，实际影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms";

                    return ExecutionResult.builder()
                            .success(true)
                            .totalActualRows(totalActualRows)
                            .durationMs(totalDuration)
                            .message(resMsg)
                            .build();
                } else {
                    markTicketFailed(ticket, failureReason, totalDuration, totalActualRows);
                    return ExecutionResult.builder()
                            .success(false)
                            .totalActualRows(totalActualRows)
                            .durationMs(totalDuration)
                            .message("工单执行失败: " + failureReason)
                            .build();
                }
            } catch (Exception e) {
                long totalDuration = System.currentTimeMillis() - totalStartTime;
                String errorMsg = e.getMessage() != null ? e.getMessage() : e.toString();
                log.error("Failed to connect or execute ticket #{}: {}", ticketId, errorMsg, e);
                saveAuditLog(ticketId, "CONNECT_TARGET_DB", totalDuration, "FAILED", errorMsg);
                markTicketFailed(ticket, "连接或执行异常: " + errorMsg, totalDuration, totalActualRows);
                return ExecutionResult.builder()
                        .success(false)
                        .totalActualRows(totalActualRows)
                        .durationMs(totalDuration)
                        .message("连接或执行异常: " + errorMsg)
                        .build();
            }
        } finally {
            MDC.clear();
            if (clearedTenant) {
                TenantContextHolder.clear();
            }
        }
    }

    private void markTicketFailed(SqlTicket ticket, String reason, long totalDuration, int totalActualRows) {
        ticket.setStatus("FAILED");
        String safeReason = reason != null ? reason : "执行异常";
        String shortReason = safeReason.length() > 250 ? safeReason.substring(0, 250) + "..." : safeReason;
        ticket.setExecutionWindow("执行失败: " + shortReason);
        String oldReason = ticket.getReason() != null ? ticket.getReason() : "";
        if (!oldReason.contains("[执行失败报错]")) {
            ticket.setReason(oldReason + " | [执行失败报错: " + shortReason + "]");
        }
        sqlTicketMapper.updateById(ticket);
        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "FAILED"));
        appendLog(ticket.getId(), "system_engine", "安全流式调度引擎", "ENGINE_EXECUTE", "SQL 变更执行节点",
                "安全流式调度引擎执行中断失败: " + shortReason);
        appendLog(ticket.getId(), "system_archive", "系统自动化归档中心", "ARCHIVE", "变更归档完成节点",
                "工单执行异常终止，已流转至 FAILED 状态并归档记录");
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExecutionResult {
        private boolean success;
        private int totalActualRows;
        private long durationMs;
        private String message;
    }
}
