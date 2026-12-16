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
import com.wmdb.rollback.DmlBackupService;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.SmUtils;
import com.wmdb.utils.InstanceExecConfig;
import com.wmdb.utils.SqlSplitUtils;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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

    /** 默认 DML 变更超时时间（秒，0 表示不限时；可按实例 instanceConfig 或工单 customFieldValues 覆盖） */
    @Value("${wmdb.execution.dml-timeout-sec:300}")
    private int defaultDmlTimeoutSec = 300;

    /** 默认 DDL 结构变更超时时间（秒，0 表示不限时，避免大表加索引/改字段被中途掐断） */
    @Value("${wmdb.execution.ddl-timeout-sec:0}")
    private int defaultDdlTimeoutSec = 0;

    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final StorageService storageService;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final TicketOperationLogMapper ticketOperationLogMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ApplicationEventPublisher eventPublisher;
    private final DmlBackupService dmlBackupService;

    @Autowired(required = false)
    private AuditChainService auditChainService;

    @Autowired(required = false)
    private TicketRecoveryService ticketRecoveryService;

    private String extractDbName(String reason) {
        if (reason == null) return null;
        Matcher m = Pattern.compile("\\[目标库:\\s*([^\\],]+)\\]").matcher(reason);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    private void saveAuditLog(Long ticketId, String executor, String sql, long costMs, String status, String errorTrace) {
        if (auditChainService != null) {
            try {
                auditChainService.appendAuditLog(ticketId, executor, sql, costMs, status, errorTrace);
                return;
            } catch (Exception e) {
                log.error("Failed to append audit log via AuditChainService: {}", e.getMessage());
            }
        }
        SqlAuditLog logRecord = new SqlAuditLog();
        logRecord.setTicketId(ticketId);
        logRecord.setExecutor(executor != null && !executor.isBlank() ? executor : "system_engine");
        logRecord.setExecuteTime(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
                .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now()));
        logRecord.setExecuteSql(sql);
        logRecord.setCostTimeMs(costMs);
        logRecord.setStatus(status);
        logRecord.setErrorTrace(errorTrace);
        logRecord.setHashVersion(AuditChainService.HASH_VERSION_V2);
        logRecord.setCreatedAt(new Date());

        try {
            SqlAuditLog lastLog = sqlAuditLogMapper.selectOne(new QueryWrapper<SqlAuditLog>().orderByDesc("id").last("LIMIT 1"));
            String prevHash = (lastLog != null && lastLog.getCurrentHash() != null)
                    ? lastLog.getCurrentHash()
                    : AuditChainService.GENESIS_HASH;
            logRecord.setPreviousHash(prevHash);
            logRecord.setCurrentHash(AuditChainService.computeHashV2(
                    prevHash, ticketId, logRecord.getExecutor(), logRecord.getExecuteTime(), status, costMs, sql));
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
            opLog.setTenantId(TenantContextHolder.getTenantId());
            opLog.setCreatedTime(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
            ticketOperationLogMapper.insert(opLog);
        } catch (Exception e) {
            log.warn("Failed to append ticket operation log: {}", e.getMessage());
        }
    }

    @Async("ticketExecutionExecutor")
    public void executeTicket(Long ticketId) {
        executeTicketSync(ticketId, null, null, TenantContextHolder.peekTenantId());
    }

    @Async("ticketExecutionExecutor")
    public void executeTicket(Long ticketId, String tenantId) {
        executeTicketSync(ticketId, null, null, tenantId);
    }

    @Async("ticketExecutionExecutor")
    public void executeTicketAsync(Long ticketId, Integer batchSize, Integer intervalMs) {
        executeTicketSync(ticketId, batchSize, intervalMs, TenantContextHolder.peekTenantId());
    }

    @Async("ticketExecutionExecutor")
    public void executeTicketAsync(Long ticketId, Integer batchSize, Integer intervalMs, String tenantId) {
        executeTicketSync(ticketId, batchSize, intervalMs, tenantId);
    }

    public ExecutionResult executeTicketSync(Long ticketId) {
        return executeTicketSync(ticketId, null, null, TenantContextHolder.peekTenantId());
    }

    public ExecutionResult executeTicketSync(Long ticketId, Integer batchSize, Integer intervalMs) {
        return executeTicketSync(ticketId, batchSize, intervalMs, TenantContextHolder.peekTenantId());
    }

    /**
     * 执行工单逻辑（先通过数据库原子 CAS 抢占执行权，防止定时轮询与多节点重入重复执行；显式维护与恢复租户上下文）
     */
    public ExecutionResult executeTicketSync(Long ticketId, Integer batchSize, Integer intervalMs, String explicitTenantId) {
        final String previousTenant = TenantContextHolder.peekTenantId();
        String effectiveTenant = explicitTenantId;
        if (effectiveTenant == null || effectiveTenant.trim().isEmpty() || "public".equalsIgnoreCase(effectiveTenant.trim())) {
            effectiveTenant = previousTenant;
        }
        if (effectiveTenant == null || effectiveTenant.trim().isEmpty() || "public".equalsIgnoreCase(effectiveTenant.trim())) {
            effectiveTenant = "1";
        }
        TenantContextHolder.setTenantId(effectiveTenant.trim());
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
            if (ticketRecoveryService != null) {
                ticketRecoveryService.markExecutionStarted(ticketId);
            }

            SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
            if (ticket == null) {
                return ExecutionResult.builder().success(false).message("工单不存在: #" + ticketId).build();
            }
            String auditExecutor = (ticket.getApplicantName() != null && !ticket.getApplicantName().isBlank())
                    ? ticket.getApplicantName()
                    : (ticket.getApplicantIdCard() != null && !ticket.getApplicantIdCard().isBlank() ? ticket.getApplicantIdCard() : "system_engine");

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
            DmlBackupService.Session backupSession = null;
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

                // 提取待执行 SQL 文本（若存在 MinIO 附件则强制读取完整附件，绝不回退截断摘要或 SELECT 1）
                String sqlContent = resolveExecutableSqlContent(ticketId, detail);
                List<String> statements = SqlSplitUtils.split(sqlContent, instance.getDbType());
                int socketTimeoutSec = InstanceExecConfig.resolveSocketTimeoutSec(
                        statements, instance, detail, defaultDmlTimeoutSec, defaultDdlTimeoutSec);

                backupSession = dmlBackupService.openSession(instance.getDbType());
                try (Connection conn = targetDataSourceManager.getConnection(
                        instance, finalJdbcUrl, instance.getUsername(), pwd, socketTimeoutSec)) {
                    if (!safeTargetDb.isEmpty()) {
                        try {
                            conn.setCatalog(safeTargetDb);
                        } catch (Exception ignored) {}
                    }

                    int executedStatements = 0;
                    for (String rawSql : statements) {
                        String singleSql = SqlQueryService.stripLeadingComments(rawSql);
                        if (singleSql.isEmpty()) {
                            continue;
                        }
                        executedStatements++;
                        int stmtTimeoutSec = InstanceExecConfig.resolveStatementTimeoutSec(
                                singleSql, instance, detail, defaultDmlTimeoutSec, defaultDdlTimeoutSec);
                        long stmtStart = System.currentTimeMillis();
                        try {
                            int updateCount;
                            if (backupSession != null) {
                                updateCount = backupSession.execute(conn, singleSql, stmtTimeoutSec);
                            } else {
                                try (Statement stmt = conn.createStatement()) {
                                    stmt.setQueryTimeout(stmtTimeoutSec);
                                    boolean isResultSet = stmt.execute(singleSql);
                                    updateCount = isResultSet ? -1 : stmt.getUpdateCount();
                                }
                            }
                            if (updateCount > 0) {
                                totalActualRows += updateCount;
                            } else if (updateCount == 0) {
                                totalActualRows += 1;
                            }
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            saveAuditLog(ticketId, auditExecutor, singleSql, stmtCost, "SUCCESS", null);
                        } catch (Exception ex) {
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            String exMsg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                            saveAuditLog(ticketId, auditExecutor, singleSql, stmtCost, "FAILED", exMsg);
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
                    if (executionSuccess && executedStatements == 0) {
                        executionSuccess = false;
                        failureReason = "工单未包含任何可执行的 SQL 语句，已拒绝标记为执行成功";
                    }
                }

                long totalDuration = System.currentTimeMillis() - totalStartTime;
                saveAutoRollback(ticketId, detail, backupSession);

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
                saveAuditLog(ticketId, auditExecutor, "CONNECT_TARGET_DB", totalDuration, "FAILED", errorMsg);
                saveAutoRollback(ticketId, detail, backupSession);
                markTicketFailed(ticket, "连接或执行异常: " + errorMsg, totalDuration, totalActualRows);
                return ExecutionResult.builder()
                        .success(false)
                        .totalActualRows(totalActualRows)
                        .durationMs(totalDuration)
                        .message("连接或执行异常: " + errorMsg)
                        .build();
            }
        } finally {
            if (ticketRecoveryService != null) {
                ticketRecoveryService.markExecutionFinished(ticketId);
            }
            MDC.clear();
            if (previousTenant != null && !previousTenant.isEmpty()) {
                TenantContextHolder.setTenantId(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    /**
     * 解析工单待执行的完整 SQL 文本。
     * <p>
     * 1. 若工单关联了 MinIO SQL 附件（如 >1MB 大脚本，此时 sqlText 仅存截断摘要），必须从对象存储读取完整附件；读取失败直接抛异常中止执行；
     * 2. 若无附件且 sqlText 为空、仅空白或含截断标记，直接抛异常拒绝执行，严禁回退 SELECT 1 误标成功。
     * </p>
     */
    String resolveExecutableSqlContent(Long ticketId, SqlTicketDetail detail) {
        if (detail == null) {
            throw new IllegalStateException("工单 #" + ticketId + " 缺少 SQL 明细记录，拒绝执行");
        }
        String attachmentKey = detail.getAttachmentOssKey() != null ? detail.getAttachmentOssKey().trim() : "";
        if (!attachmentKey.isEmpty()) {
            if (storageService == null || storageService.getMinioClient() == null) {
                throw new IllegalStateException("对象存储客户端未初始化，无法读取 SQL 附件 [" + attachmentKey + "]，已中止执行");
            }
            try (InputStream stream = storageService.getMinioClient().getObject(
                    io.minio.GetObjectArgs.builder()
                            .bucket(storageService.getBucketName())
                            .object(attachmentKey)
                            .build());
                 BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append("\n");
                }
                String downloaded = sb.toString();
                if (downloaded.trim().isEmpty()) {
                    throw new IllegalStateException("SQL 附件 [" + attachmentKey + "] 内容为空，拒绝执行");
                }
                return downloaded;
            } catch (IllegalStateException ise) {
                throw ise;
            } catch (Exception e) {
                log.error("Download SQL attachment [{}] for ticket #{} failed: {}", attachmentKey, ticketId, e.getMessage());
                throw new IllegalStateException("无法从对象存储读取 SQL 附件 [" + attachmentKey + "]，已中止执行：" + e.getMessage(), e);
            }
        }

        String sqlText = detail.getSqlText();
        if (sqlText == null || sqlText.trim().isEmpty()) {
            throw new IllegalStateException("工单 #" + ticketId + " 的 SQL 文本为空且无附件，拒绝执行");
        }
        if (sqlText.contains("...[内容过长已截断]")) {
            throw new IllegalStateException("工单 #" + ticketId + " 的 SQL 文本为截断摘要且缺失附件索引，拒绝执行不完整脚本");
        }
        return sqlText;
    }

    /**
     * 保存自动生成的回滚脚本。执行中途失败时，已提交语句的回滚同样有用，所以成功和失败都保存。
     */
    private void saveAutoRollback(Long ticketId, SqlTicketDetail detail, DmlBackupService.Session session) {
        if (session == null || !session.hasContent() || detail == null) {
            return;
        }
        try {
            String script = session.buildScript(ticketId);
            detail.setAutoRollbackSql(script);
            sqlTicketDetailMapper.update(null, new UpdateWrapper<SqlTicketDetail>()
                    .eq("id", detail.getId())
                    .set("auto_rollback_sql", script));
            appendLog(ticketId, "system_engine", "自动备份引擎", "AUTO_BACKUP", "SQL 变更执行节点",
                    "执行前自动备份 " + session.getBackedUpStatements() + " 条语句共 " + session.getTotalRows()
                            + " 行，已生成回滚脚本" + (session.getSkippedStatements() > 0
                            ? "（" + session.getSkippedStatements() + " 条语句未备份）" : ""));
        } catch (Exception e) {
            log.warn("Save auto rollback script for ticket #{} failed: {}", ticketId, e.getMessage());
        }
    }

    private static String truncateToMaxLen(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        if (text.length() <= maxLen) {
            return text;
        }
        if (maxLen <= 3) {
            return text.substring(0, Math.max(0, maxLen));
        }
        return text.substring(0, maxLen - 3) + "...";
    }

    private void markTicketFailed(SqlTicket ticket, String reason, long totalDuration, int totalActualRows) {
        ticket.setStatus("FAILED");
        String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "执行异常";
        String execWindow = truncateToMaxLen("执行失败: " + safeReason, 250);
        ticket.setExecutionWindow(execWindow);

        String oldReason = ticket.getReason() != null ? ticket.getReason() : "";
        String combinedReason = oldReason.contains("[执行失败报错")
                ? oldReason
                : (oldReason.isEmpty()
                        ? "[执行失败报错: " + safeReason + "]"
                        : oldReason + " | [执行失败报错: " + safeReason + "]");
        ticket.setReason(truncateToMaxLen(combinedReason, 250));

        try {
            sqlTicketMapper.updateById(ticket);
        } catch (Exception updateEx) {
            log.error("Full FAILED metadata update failed for ticket #{}, executing minimal status-only FAILED update: {}",
                    ticket.getId(), updateEx.getMessage());
            try {
                sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                        .eq("id", ticket.getId())
                        .set("status", "FAILED"));
            } catch (Exception fallbackEx) {
                log.error("Minimal status-only FAILED update failed for ticket #{}: {}", ticket.getId(), fallbackEx.getMessage());
            }
        }
        try {
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "FAILED"));
        } catch (Exception notifyEx) {
            log.warn("Publish FAILED notification event error for ticket #{}: {}", ticket.getId(), notifyEx.getMessage());
        }
        String shortLogReason = truncateToMaxLen(safeReason, 250);
        appendLog(ticket.getId(), "system_engine", "安全流式调度引擎", "ENGINE_EXECUTE", "SQL 变更执行节点",
                "安全流式调度引擎执行中断失败: " + shortLogReason);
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
