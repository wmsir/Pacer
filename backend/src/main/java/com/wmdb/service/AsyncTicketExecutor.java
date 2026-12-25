package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.event.TicketNotificationEvent;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.DmlBackupService;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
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
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 异步与同步工单执行引擎（B2 / B3 / B13 / B14 / B19 / S2 / S6 / S9 / F8）
 * <p>
 * 1. 数据库原子 CAS 抢占执行权，杜绝并发/多节点重复执行；
 * 2. 支持实时取消（JDBC Statement.cancel()）、逐条语句进度落库、从失败语句续跑或跳过失败语句继续执行；
 * 3. 灰度分批模式采用 CanaryBatchExecutor 真单主键 Keyset 拆批执行，不可拆批语句如实标注；
 * 4. 全程接入防篡改哈希链 AuditChainService、滞留恢复追踪 TicketRecoveryService 与 Prometheus 指标。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AsyncTicketExecutor {

    @Value("${wmdb.execution.dml-timeout-sec:300}")
    private int defaultDmlTimeoutSec = 300;

    @Value("${wmdb.execution.ddl-timeout-sec:0}")
    private int defaultDdlTimeoutSec = 0;

    @Value("${wmdb.execution.ddl-lock-wait-timeout-sec:10}")
    private int ddlLockWaitTimeoutSec = 10;

    @Value("${wmdb.execution.ddl-max-waiting-sessions:20}")
    private int ddlMaxWaitingSessions = 20;

    @Value("${wmdb.execution.ddl-lock-wait-fail-closed:false}")
    private boolean ddlLockWaitFailClosed = false;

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

    @Autowired(required = false)
    private TicketExecutionRegistry executionRegistry;

    @Autowired(required = false)
    private TicketStatementResultMapper statementResultMapper;

    @Lazy
    @Autowired(required = false)
    private PacerMetricsService pacerMetricsService;

    @Autowired(required = false)
    private OnlineDdlExecutorService onlineDdlExecutorService;

    @Autowired(required = false)
    private TimeWindowService timeWindowService;

    @Autowired(required = false)
    private RealtimeEventBus realtimeEventBus;

    @Lazy
    @Autowired(required = false)
    private BreakGlassService breakGlassService;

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

    @Async("ticketExecutionExecutor")
    public void executeTicketFromIndexAsync(Long ticketId, int startFromIndex, boolean skipStartIndex,
                                            Integer batchSize, Integer intervalMs, String tenantId) {
        executeTicketInternal(ticketId, startFromIndex, skipStartIndex, batchSize, intervalMs, tenantId, true);
    }

    public ExecutionResult executeTicketSync(Long ticketId) {
        return executeTicketSync(ticketId, null, null, TenantContextHolder.peekTenantId());
    }

    public ExecutionResult executeTicketSync(Long ticketId, Integer batchSize, Integer intervalMs) {
        return executeTicketSync(ticketId, batchSize, intervalMs, TenantContextHolder.peekTenantId());
    }

    public ExecutionResult executeTicketSync(Long ticketId, Integer batchSize, Integer intervalMs, String explicitTenantId) {
        return executeTicketInternal(ticketId, 1, false, batchSize, intervalMs, explicitTenantId, false);
    }

    /**
     * 核心执行逻辑：支持首次执行及失败/取消后的断点续跑与跳过失败语句继续执行。
     */
    public ExecutionResult executeTicketInternal(Long ticketId, int startFromIndex, boolean skipStartIndex,
                                                 Integer batchSize, Integer intervalMs,
                                                 String explicitTenantId, boolean allowResumeStates) {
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

        TicketExecutionRegistry.ExecutionHandle execHandle = null;
        try {
            List<String> claimableStatuses = allowResumeStates
                    ? List.of("APPROVED", "SCHEDULED", "WAITING_EXECUTION", "FAILED", "CANCELLED")
                    : List.of("APPROVED", "SCHEDULED", "WAITING_EXECUTION");

            int claimed = sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                    .eq("id", ticketId)
                    .in("status", claimableStatuses)
                    .set("status", "EXECUTING"));
            if (claimed != 1) {
                log.info("Ticket #{} skipped execution: atomic CAS did not claim row.", ticketId);
                return ExecutionResult.builder()
                        .success(false)
                        .message("工单 #" + ticketId + " 当前非可执行状态或正在执行中，已跳过重复执行")
                        .build();
            }
            if (ticketRecoveryService != null) {
                ticketRecoveryService.markExecutionStarted(ticketId);
            }
            if (executionRegistry != null) {
                execHandle = executionRegistry.registerExecution(ticketId);
            }
            final TicketExecutionRegistry.ExecutionHandle activeHandle = execHandle;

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
            if (timeWindowService != null) {
                boolean hasBreakGlass = breakGlassService != null
                        && ticket.getApplicantIdCard() != null
                        && breakGlassService.hasActiveBreakGlass(ticket.getApplicantIdCard(), instance.getId());
                if (!hasBreakGlass) {
                    TimeWindowService.WindowCheckResult win = timeWindowService.evaluateAccess(instance, "CHANGE", java.time.LocalDateTime.now());
                    if (!win.isAllowed()) {
                        // 处于封网或非允许时间窗，退回 WAITING_EXECUTION 并在日志中留痕
                        sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                                .eq("id", ticketId)
                                .set("status", "WAITING_EXECUTION")
                                .set("execution_window", "时间窗口保护等待中：" + win.getBlockingPolicyName()));
                        appendLog(ticketId, auditExecutor, "时间窗口管控引擎", "TIME_WINDOW_HOLD", "SQL 变更执行节点", win.getReason());
                        return ExecutionResult.builder().success(false).message(win.getReason()).build();
                    }
                } else {
                    appendLog(ticketId, auditExecutor, "应急破窗通道", "BREAK_GLASS_BYPASS", "SQL 变更执行节点",
                            "检测到有效双人确认应急破窗授权，已放行封网窗口限制并记录强制 24h 事后补审台账");
                }
            }

            boolean isBatch = batchSize != null && batchSize > 0;
            int effectiveInterval = intervalMs != null && intervalMs > 0 ? Math.min(intervalMs, 5000) : 0;
            log.info("Starting execution for ticket #{} on instance #{} (Mode: {}, startFromIndex={}, skipStart={})",
                    ticketId, instance.getId(), isBatch ? "CANARY_BATCH" : "IMMEDIATE", startFromIndex, skipStartIndex);

            long totalStartTime = System.currentTimeMillis();
            DmlBackupService.Session backupSession = null;
            int totalActualRows = 0;
            int realChunkedCount = 0;
            int nonChunkedBatchFallbackCount = 0;
            boolean executionSuccess = true;
            boolean wasCancelled = false;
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

                String sqlContent = resolveExecutableSqlContent(ticketId, detail);
                List<String> rawStatements = SqlSplitUtils.split(sqlContent, instance.getDbType());
                List<String> executableStatements = new ArrayList<>();
                for (String raw : rawStatements) {
                    String single = SqlQueryService.stripLeadingComments(raw);
                    if (!single.isEmpty()) {
                        executableStatements.add(single);
                    }
                }
                if (executableStatements.isEmpty()) {
                    throw new IllegalStateException("工单未包含任何可执行的 SQL 语句，已拒绝标记为执行成功");
                }

                // 首次执行清空旧进度并预置全部 PENDING 行；续跑模式保留已成功语句记录
                if (!allowResumeStates) {
                    resetStatementResults(ticketId, executableStatements);
                }

                int socketTimeoutSec = InstanceExecConfig.resolveSocketTimeoutSec(
                        executableStatements, instance, detail, defaultDmlTimeoutSec, defaultDdlTimeoutSec);

                backupSession = dmlBackupService.openSession(instance.getDbType());
                try (Connection conn = targetDataSourceManager.getConnection(
                        instance, finalJdbcUrl, instance.getUsername(), pwd, socketTimeoutSec)) {
                    if (!safeTargetDb.isEmpty()) {
                        try {
                            conn.setCatalog(safeTargetDb);
                        } catch (Exception ignored) {}
                    }

                    int effectiveStart = Math.max(1, startFromIndex);
                    for (int idx = 1; idx <= executableStatements.size(); idx++) {
                        String singleSql = executableStatements.get(idx - 1);

                        if (idx < effectiveStart) {
                            continue;
                        }
                        if (idx == effectiveStart && skipStartIndex) {
                            upsertStatementResult(ticketId, idx, singleSql, "SKIPPED", "SKIPPED", 0L, 0L, "由操作人显式跳过该失败语句");
                            appendLog(ticketId, auditExecutor, "断点续跑引擎", "SKIP_STATEMENT", "SQL 变更执行节点",
                                    "已跳过第 " + idx + " 条语句并继续执行后续语句");
                            continue;
                        }

                        if (activeHandle != null && activeHandle.isCancelRequested()) {
                            wasCancelled = true;
                            executionSuccess = false;
                            failureReason = "工单在第 " + idx + " 条语句开始前已被管理员手动取消";
                            upsertStatementResult(ticketId, idx, singleSql, "CANCELLED", "CANCELLED", 0L, 0L, failureReason);
                            break;
                        }

                        int stmtTimeoutSec = InstanceExecConfig.resolveStatementTimeoutSec(
                                singleSql, instance, detail, defaultDmlTimeoutSec, defaultDdlTimeoutSec);
                        long stmtStart = System.currentTimeMillis();
                        upsertStatementResult(ticketId, idx, singleSql, isBatch ? "CANARY_BATCH" : "SINGLE_STATEMENT", "RUNNING", 0L, 0L, null);

                        try {
                            long affectedRows;
                            String modeLabel;

                            String onlineDdlTool = onlineDdlExecutorService != null
                                    ? onlineDdlExecutorService.resolveToolForInstance(instance) : "NONE";
                            boolean tryOnlineDdl = !"NONE".equals(onlineDdlTool)
                                    && OnlineDdlExecutorService.parseAlterTable(singleSql, safeTargetDb) != null;

                            if (tryOnlineDdl) {
                                OnlineDdlExecutorService.OnlineDdlResult ddlRes = onlineDdlExecutorService.executeOnlineAlter(
                                        onlineDdlTool, instance, pwd, safeTargetDb, singleSql, stmtTimeoutSec,
                                        activeHandle != null ? activeHandle::isCancelRequested : () -> false);
                                if (ddlRes.isCancelled()) {
                                    throw new InterruptedException(ddlRes.getMessage());
                                }
                                if (!ddlRes.isSuccess()) {
                                    throw new RuntimeException(ddlRes.getMessage());
                                }
                                affectedRows = 0L;
                                modeLabel = "ONLINE_DDL_" + onlineDdlTool;
                            } else if (isDdlStatement(singleSql)) {
                                affectedRows = executeDdlWithLockCircuitBreaker(
                                        conn, instance, finalJdbcUrl, pwd, singleSql, stmtTimeoutSec, activeHandle);
                                modeLabel = "NATIVE_DDL_LOCK_GUARDED";
                            } else if (isBatch) {
                                CanaryBatchExecutor.BatchExecOutcome batchRes = CanaryBatchExecutor.tryExecuteChunked(
                                        conn,
                                        safeTargetDb,
                                        singleSql,
                                        instance.getDbType(),
                                        batchSize,
                                        effectiveInterval,
                                        stmtTimeoutSec,
                                        activeHandle != null ? activeHandle::isCancelRequested : () -> false,
                                        stmt -> {
                                            if (activeHandle != null) activeHandle.setActiveStatement(stmt);
                                        }
                                );
                                if (batchRes.isChunked()) {
                                    realChunkedCount++;
                                    affectedRows = batchRes.getTotalAffectedRows();
                                    modeLabel = "PK_CHUNKED_BATCH (" + batchRes.getChunksExecuted() + "批×" + batchSize + "行)";
                                } else {
                                    nonChunkedBatchFallbackCount++;
                                    affectedRows = executeSingleStatement(conn, backupSession, singleSql, stmtTimeoutSec, activeHandle);
                                    modeLabel = "SINGLE_STATEMENT (不支持按单主键拆批，已顺序执行)";
                                    if (effectiveInterval > 0) {
                                        Thread.sleep(effectiveInterval);
                                    }
                                }
                            } else {
                                affectedRows = executeSingleStatement(conn, backupSession, singleSql, stmtTimeoutSec, activeHandle);
                                modeLabel = "SINGLE_STATEMENT";
                            }

                            if (affectedRows > 0) {
                                totalActualRows += (int) Math.min(affectedRows, Integer.MAX_VALUE - totalActualRows);
                            } else if (affectedRows == 0) {
                                totalActualRows += 1;
                            }
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            upsertStatementResult(ticketId, idx, singleSql, modeLabel, "SUCCESS", Math.max(0L, affectedRows), stmtCost, null);
                            saveAuditLog(ticketId, auditExecutor, singleSql, stmtCost, "SUCCESS", null);
                        } catch (Exception ex) {
                            long stmtCost = System.currentTimeMillis() - stmtStart;
                            String exMsg = ex.getMessage() != null ? ex.getMessage() : ex.toString();
                            boolean cancelledNow = (activeHandle != null && activeHandle.isCancelRequested())
                                    || ex instanceof InterruptedException;
                            if (cancelledNow) {
                                wasCancelled = true;
                                executionSuccess = false;
                                failureReason = "第 " + idx + " 条 SQL 执行已被取消: " + exMsg;
                                upsertStatementResult(ticketId, idx, singleSql, "CANCELLED", "CANCELLED", 0L, stmtCost, failureReason);
                                saveAuditLog(ticketId, auditExecutor, singleSql, stmtCost, "CANCELLED", failureReason);
                            } else {
                                executionSuccess = false;
                                failureReason = "第 " + idx + " 条 SQL 执行错误 [" + singleSql.substring(0, Math.min(singleSql.length(), 60)) + "...]: " + exMsg;
                                upsertStatementResult(ticketId, idx, singleSql, isBatch ? "CANARY_BATCH" : "SINGLE_STATEMENT", "FAILED", 0L, stmtCost, exMsg);
                                saveAuditLog(ticketId, auditExecutor, singleSql, stmtCost, "FAILED", exMsg);
                            }
                            break;
                        }
                    }
                }

                long totalDuration = System.currentTimeMillis() - totalStartTime;
                saveAutoRollback(ticketId, detail, backupSession);

                if (executionSuccess) {
                    ticket.setStatus("EXECUTED");
                    String windowMsg;
                    if (isBatch) {
                        if (realChunkedCount > 0 && nonChunkedBatchFallbackCount == 0) {
                            windowMsg = "按主键分批执行成功 (每批上限 " + batchSize + " 行, 间隔 " + effectiveInterval + "ms)";
                        } else if (realChunkedCount > 0) {
                            windowMsg = "混合分批执行成功 (" + realChunkedCount + " 条按主键每批 " + batchSize + " 行, " + nonChunkedBatchFallbackCount + " 条单语句顺序执行)";
                        } else {
                            windowMsg = "单语句顺序执行成功 (所含语句无单数值主键，未按行拆批)";
                        }
                    } else {
                        windowMsg = allowResumeStates ? "断点续跑执行成功" : "立即流式执行 (已成功)";
                    }
                    ticket.setExecutionWindow(windowMsg);
                    detail.setAffectRowsEstimate(totalActualRows > 0 ? totalActualRows : (detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 1));
                    sqlTicketMapper.updateById(ticket);
                    sqlTicketDetailMapper.updateById(detail);
                    if (pacerMetricsService != null) pacerMetricsService.recordTicketExecuted();

                    log.info("Ticket #{} executed successfully in {}ms! Total affected rows: {}", ticketId, totalDuration, totalActualRows);
                    eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "EXECUTED"));
                    if (realtimeEventBus != null) {
                        Map<String, Object> doneEvt = new LinkedHashMap<>();
                        doneEvt.put("ticketId", String.valueOf(ticketId));
                        doneEvt.put("status", "EXECUTED");
                        doneEvt.put("totalActualRows", totalActualRows);
                        doneEvt.put("durationMs", totalDuration);
                        realtimeEventBus.publishTicketProgress(ticketId, doneEvt);
                        realtimeEventBus.publishPendingApprovalsChanged(null);
                    }

                    appendLog(ticketId, "system_engine", "安全流式调度引擎", "ENGINE_EXECUTE", "SQL 变更执行节点",
                            "安全流式调度引擎执行完成（" + windowMsg + "），实际影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms");
                    appendLog(ticketId, "system_archive", "系统自动化归档中心", "ARCHIVE", "变更归档完成节点",
                            "工单全流程执行完毕，已生成审计存证并完成合规归档");

                    return ExecutionResult.builder()
                            .success(true)
                            .totalActualRows(totalActualRows)
                            .durationMs(totalDuration)
                            .message(windowMsg + "，实际影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms")
                            .build();
                } else if (wasCancelled) {
                    markTicketCancelled(ticket, failureReason, totalDuration, totalActualRows);
                    return ExecutionResult.builder()
                            .success(false)
                            .totalActualRows(totalActualRows)
                            .durationMs(totalDuration)
                            .message("工单执行已取消: " + failureReason)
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
            if (executionRegistry != null) {
                executionRegistry.unregisterExecution(ticketId);
            }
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

    private long executeSingleStatement(Connection conn, DmlBackupService.Session backupSession,
                                        String singleSql, int stmtTimeoutSec,
                                        TicketExecutionRegistry.ExecutionHandle activeHandle) throws Exception {
        if (backupSession != null) {
            return backupSession.execute(conn, singleSql, stmtTimeoutSec);
        }
        try (Statement stmt = conn.createStatement()) {
            if (activeHandle != null) activeHandle.setActiveStatement(stmt);
            try {
                stmt.setQueryTimeout(stmtTimeoutSec);
                boolean isResultSet = stmt.execute(singleSql);
                return isResultSet ? -1L : stmt.getUpdateCount();
            } finally {
                if (activeHandle != null) activeHandle.setActiveStatement(null);
            }
        }
    }

    /**
     * P1: 判断单条语句是否为原生 DDL（需要施加会话级锁等待超时与旁路锁等待水位熔断保护）。
     */
    public static boolean isDdlStatement(String sql) {
        if (sql == null || sql.isBlank()) return false;
        String clean = SqlQueryService.stripLeadingComments(sql.trim()).toUpperCase(Locale.ROOT);
        return clean.startsWith("ALTER ") || clean.startsWith("CREATE ") || clean.startsWith("DROP ")
                || clean.startsWith("TRUNCATE ") || clean.startsWith("RENAME ")
                || clean.startsWith("OPTIMIZE ") || clean.startsWith("REPAIR ")
                || clean.startsWith("COMMENT ");
    }

    /**
     * P1: 按目标数据库方言生成会话级 DDL 锁等待超时指令，防止无超时 MDL 队列雪崩。
     */
    public static String buildDdlLockWaitTimeoutSql(String dbType, int timeoutSec) {
        if (timeoutSec <= 0 || dbType == null) return null;
        int safeSec = Math.min(Math.max(timeoutSec, 1), 600);
        String dt = dbType.trim().toLowerCase(Locale.ROOT);
        return switch (dt) {
            case "mysql", "mariadb", "tidb", "oceanbase", "polardb" ->
                    "SET SESSION lock_wait_timeout = " + safeSec;
            case "postgresql", "postgres", "opengauss", "kingbase", "greenplum" ->
                    "SET lock_timeout = '" + (safeSec * 1000L) + "ms'";
            case "oracle", "dm", "dameng" ->
                    "ALTER SESSION SET DDL_LOCK_TIMEOUT = " + safeSec;
            case "sqlserver", "mssql" ->
                    "SET LOCK_TIMEOUT " + (safeSec * 1000L);
            default -> null;
        };
    }

    /**
     * P1: 按方言生成旁路锁等待会话水位探测 SQL（覆盖 MySQL 系、PostgreSQL/信创系、Oracle、达梦 DM8 与 SQL Server）。
     */
    public static String buildWaitingSessionsProbeSql(String dbType) {
        if (dbType == null) return null;
        String dt = dbType.trim().toLowerCase(Locale.ROOT);
        return switch (dt) {
            case "mysql", "mariadb", "tidb", "polardb", "oceanbase" ->
                    "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE LOWER(STATE) LIKE '%metadata lock%' OR LOWER(STATE) LIKE '%waiting for%lock%'";
            case "postgresql", "postgres", "opengauss", "kingbase", "greenplum" ->
                    "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND state = 'active'";
            case "oracle" ->
                    "SELECT COUNT(*) FROM v$session WHERE blocking_session IS NOT NULL AND wait_class != 'Idle'";
            case "dm", "dameng" ->
                    "SELECT COUNT(*) FROM v$sessions WHERE state = 'ACTIVE' AND trx_id IN (SELECT trx_id FROM v$lock WHERE blocked = 1)";
            case "sqlserver", "mssql" ->
                    "SELECT COUNT(*) FROM sys.dm_exec_requests WHERE blocking_session_id > 0";
            default -> null;
        };
    }

    /**
     * P1: 带会话级 lock_wait_timeout 注入与独立旁路锁等待水位熔断的原生 DDL 执行器。
     */
    private long executeDdlWithLockCircuitBreaker(Connection conn,
                                                  DbInstance instance,
                                                  String finalJdbcUrl,
                                                  String password,
                                                  String singleSql,
                                                  int stmtTimeoutSec,
                                                  TicketExecutionRegistry.ExecutionHandle activeHandle) throws Exception {
        String dbType = instance != null ? instance.getDbType() : null;
        String lockWaitSql = buildDdlLockWaitTimeoutSql(dbType, ddlLockWaitTimeoutSec);
        if (lockWaitSql != null) {
            try (Statement lockStmt = conn.createStatement()) {
                lockStmt.execute(lockWaitSql);
            } catch (Exception e) {
                log.warn("[DDLGuard] Failed to apply session lock_wait_timeout [{}] on instance={} ({}): {}",
                        lockWaitSql,
                        instance != null ? instance.getName() : "unknown",
                        dbType,
                        e.getMessage());
                boolean isProd = instance != null && instance.getEnv() != null
                        && "PROD".equalsIgnoreCase(instance.getEnv().trim());
                if (ddlLockWaitFailClosed && isProd) {
                    throw new com.wmdb.exception.BusinessException("A0500",
                            "生产库 DDL 会话级锁等待超时注入失败（Fail-Closed 已启用），为防止 MDL 队列雪崩已中止执行：" + e.getMessage());
                }
            }
        }

        final AtomicReference<String> circuitBrokenReason = new AtomicReference<>(null);
        ScheduledExecutorService sidecarMonitor = null;
        try (Statement stmt = conn.createStatement()) {
            if (activeHandle != null) activeHandle.setActiveStatement(stmt);
            stmt.setQueryTimeout(stmtTimeoutSec);

            String probeSql = (ddlMaxWaitingSessions > 0) ? buildWaitingSessionsProbeSql(dbType) : null;
            if (probeSql != null && instance != null && finalJdbcUrl != null && targetDataSourceManager != null) {
                sidecarMonitor = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "ddl-lock-monitor-" + instance.getId());
                    t.setDaemon(true);
                    return t;
                });
                sidecarMonitor.scheduleWithFixedDelay(() -> {
                    if (circuitBrokenReason.get() != null) return;
                    try (Connection probeConn = targetDataSourceManager.getConnection(instance, finalJdbcUrl, instance.getUsername(), password, 3);
                         Statement probeStmt = probeConn.createStatement()) {
                        probeStmt.setQueryTimeout(3);
                        try (ResultSet rs = probeStmt.executeQuery(probeSql)) {
                            if (rs.next()) {
                                int waiting = rs.getInt(1);
                                if (waiting >= ddlMaxWaitingSessions) {
                                    String msg = "DDL 锁等待水位熔断：检测到目标实例活跃锁等待会话达到 " + waiting
                                            + " 个（阈值 " + ddlMaxWaitingSessions + "），已自动中止 DDL 以防止 MDL 雪崩";
                                    if (circuitBrokenReason.compareAndSet(null, msg)) {
                                        log.warn(msg);
                                        try {
                                            stmt.cancel();
                                        } catch (Exception cancelEx) {
                                            log.warn("DDL circuit breaker Statement.cancel() warning: {}", cancelEx.getMessage());
                                        }
                                    }
                                }
                            }
                        }
                    } catch (Exception probeEx) {
                        log.debug("DDL sidecar lock probe skipped: {}", probeEx.getMessage());
                    }
                }, 1500, 1500, TimeUnit.MILLISECONDS);
            }

            try {
                boolean isResultSet = stmt.execute(singleSql);
                if (circuitBrokenReason.get() != null) {
                    throw new IllegalStateException(circuitBrokenReason.get());
                }
                return isResultSet ? -1L : stmt.getUpdateCount();
            } catch (Exception ex) {
                String broken = circuitBrokenReason.get();
                if (broken != null) {
                    throw new IllegalStateException(broken, ex);
                }
                throw ex;
            } finally {
                if (activeHandle != null) activeHandle.setActiveStatement(null);
            }
        } finally {
            if (sidecarMonitor != null) {
                sidecarMonitor.shutdownNow();
            }
        }
    }

    private void resetStatementResults(Long ticketId, List<String> statements) {
        if (statementResultMapper == null) return;
        try {
            statementResultMapper.delete(new QueryWrapper<TicketStatementResult>().eq("ticket_id", ticketId));
            String tenantId = TenantContextHolder.getTenantId();
            for (int i = 0; i < statements.size(); i++) {
                TicketStatementResult row = TicketStatementResult.builder()
                        .tenantId(tenantId)
                        .ticketId(ticketId)
                        .stmtIndex(i + 1)
                        .sqlText(statements.get(i))
                        .execMode("PENDING")
                        .status("PENDING")
                        .affectedRows(0L)
                        .costTimeMs(0L)
                        .build();
                statementResultMapper.insert(row);
            }
        } catch (Exception e) {
            log.debug("Init ticket_statement_result skipped: {}", e.getMessage());
        }
    }

    private void upsertStatementResult(Long ticketId, int stmtIndex, String sql, String execMode,
                                       String status, long affectedRows, long costMs, String errorMsg) {
        if (statementResultMapper == null) return;
        try {
            TicketStatementResult existing = statementResultMapper.selectOne(
                    new QueryWrapper<TicketStatementResult>()
                            .eq("ticket_id", ticketId)
                            .eq("stmt_index", stmtIndex)
                            .last("LIMIT 1"));
            if (existing == null) {
                TicketStatementResult row = TicketStatementResult.builder()
                        .tenantId(TenantContextHolder.getTenantId())
                        .ticketId(ticketId)
                        .stmtIndex(stmtIndex)
                        .sqlText(sql)
                        .execMode(execMode)
                        .status(status)
                        .affectedRows(affectedRows)
                        .costTimeMs(costMs)
                        .errorMessage(errorMsg)
                        .executedAt(new Date())
                        .build();
                statementResultMapper.insert(row);
            } else {
                existing.setExecMode(execMode);
                existing.setStatus(status);
                existing.setAffectedRows(affectedRows);
                existing.setCostTimeMs(costMs);
                existing.setErrorMessage(errorMsg);
                existing.setExecutedAt(new Date());
                statementResultMapper.updateById(existing);
            }
            if (realtimeEventBus != null) {
                Map<String, Object> prog = new LinkedHashMap<>();
                prog.put("ticketId", String.valueOf(ticketId));
                prog.put("stmtIndex", stmtIndex);
                prog.put("status", status);
                prog.put("execMode", execMode);
                prog.put("affectedRows", affectedRows);
                prog.put("costTimeMs", costMs);
                if (errorMsg != null) prog.put("errorMessage", errorMsg);
                realtimeEventBus.publishTicketProgress(ticketId, prog);
            }
        } catch (Exception e) {
            log.debug("Upsert ticket_statement_result skipped: {}", e.getMessage());
        }
    }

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
        if (text == null) return "";
        if (text.length() <= maxLen) return text;
        if (maxLen <= 3) return text.substring(0, Math.max(0, maxLen));
        return text.substring(0, maxLen - 3) + "...";
    }

    private void markTicketCancelled(SqlTicket ticket, String reason, long totalDuration, int totalActualRows) {
        ticket.setStatus("CANCELLED");
        String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "管理员手动取消执行";
        ticket.setExecutionWindow(truncateToMaxLen("执行已取消: " + safeReason, 250));
        try {
            sqlTicketMapper.updateById(ticket);
        } catch (Exception e) {
            sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>().eq("id", ticket.getId()).set("status", "CANCELLED"));
        }
        if (pacerMetricsService != null) pacerMetricsService.recordTicketCancelled();
        if (realtimeEventBus != null) {
            realtimeEventBus.publishTicketProgress(ticket.getId(), Map.of(
                    "ticketId", String.valueOf(ticket.getId()),
                    "status", "CANCELLED",
                    "totalActualRows", totalActualRows,
                    "durationMs", totalDuration));
        }
        try {
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "FAILED"));
        } catch (Exception ignored) {
        }
        appendLog(ticket.getId(), "system_engine", "安全流式调度引擎", "CANCEL_EXECUTION", "SQL 变更执行节点",
                "执行已实时取消（累计已影响 " + totalActualRows + " 行，耗时 " + totalDuration + "ms）：" + truncateToMaxLen(safeReason, 200));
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
        if (pacerMetricsService != null) pacerMetricsService.recordTicketFailed();
        if (realtimeEventBus != null) {
            realtimeEventBus.publishTicketProgress(ticket.getId(), Map.of(
                    "ticketId", String.valueOf(ticket.getId()),
                    "status", "FAILED",
                    "totalActualRows", totalActualRows,
                    "durationMs", totalDuration));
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
                "工单执行异常终止，已流转至 FAILED 状态并归档记录（支持从失败语句断点续跑或跳过继续）");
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
