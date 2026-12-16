package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.event.TicketNotificationEvent;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.TicketOperationLogMapper;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.TicketOperationLog;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 滞留 EXECUTING 工单自动巡检、恢复与告警服务（B14）
 * <p>
 * 1. 应用启动完成时立即扫描滞留在 EXECUTING 状态的遗留工单（服务意外重启/宕机导致），自动置为 FAILED 并发出告警；
 * 2. 运行期定期巡检超过阈值仍停留在 EXECUTING 且未在本机活跃执行表中的僵尸工单，自动恢复并记录审计流水。
 * </p>
 */
@Slf4j
@Service
public class TicketRecoveryService {

    private final SqlTicketMapper sqlTicketMapper;
    private final TicketOperationLogMapper ticketOperationLogMapper;
    private final ApplicationEventPublisher eventPublisher;
    private final AuditChainService auditChainService;

    @Lazy
    @Autowired(required = false)
    private PacerMetricsService pacerMetricsService;

    /** 本 JVM 当前正在真实执行的工单集合：ticketId -> 开始时间戳 */
    private final ConcurrentHashMap<Long, Long> activeExecutions = new ConcurrentHashMap<>();
    private final AtomicLong totalRecoveredCount = new AtomicLong(0);

    @Value("${wmdb.execution.stuck-timeout-minutes:60}")
    private long stuckTimeoutMinutes = 60L;

    @Value("${wmdb.execution.recovery-enabled:true}")
    private boolean recoveryEnabled = true;

    public TicketRecoveryService(SqlTicketMapper sqlTicketMapper,
                                 TicketOperationLogMapper ticketOperationLogMapper,
                                 ApplicationEventPublisher eventPublisher,
                                 @Autowired(required = false) AuditChainService auditChainService) {
        this.sqlTicketMapper = sqlTicketMapper;
        this.ticketOperationLogMapper = ticketOperationLogMapper;
        this.eventPublisher = eventPublisher;
        this.auditChainService = auditChainService;
    }

    public void markExecutionStarted(Long ticketId) {
        if (ticketId != null) {
            activeExecutions.put(ticketId, System.currentTimeMillis());
        }
    }

    public void markExecutionFinished(Long ticketId) {
        if (ticketId != null) {
            activeExecutions.remove(ticketId);
        }
    }

    public boolean isLocallyExecuting(Long ticketId) {
        return ticketId != null && activeExecutions.containsKey(ticketId);
    }

    public int getActiveExecutionCount() {
        return activeExecutions.size();
    }

    public long getTotalRecoveredCount() {
        return totalRecoveredCount.get();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!recoveryEnabled) return;
        try {
            int recovered = recoverStuckTickets(true);
            if (recovered > 0) {
                log.warn("[TicketRecovery] 启动自检发现并自动恢复了 {} 条滞留在 EXECUTING 状态的工单！", recovered);
            }
        } catch (Exception e) {
            log.warn("[TicketRecovery] 启动滞留工单巡检跳过: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${wmdb.execution.recovery-interval-ms:120000}", initialDelayString = "120000")
    public void scheduledSweep() {
        if (!recoveryEnabled) return;
        try {
            recoverStuckTickets(false);
        } catch (Exception e) {
            log.warn("[TicketRecovery] 定时巡检滞留工单异常: {}", e.getMessage());
        }
    }

    /**
     * 扫描并恢复滞留的 EXECUTING 工单。
     *
     * @param startupSweep true=应用刚启动（所有非本机活跃的 EXECUTING 工单视为上次宕机遗留）；false=运行期定时巡检（按超时阈值判定）
     * @return 成功恢复的工单数量
     */
    public int recoverStuckTickets(boolean startupSweep) {
        List<SqlTicket> executingTickets = sqlTicketMapper.selectList(
                new QueryWrapper<SqlTicket>().eq("status", "EXECUTING"));
        if (executingTickets == null || executingTickets.isEmpty()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        long timeoutMs = Math.max(5L, stuckTimeoutMinutes) * 60_000L;
        int recovered = 0;

        for (SqlTicket ticket : executingTickets) {
            if (ticket == null || ticket.getId() == null) continue;
            if (isLocallyExecuting(ticket.getId())) {
                continue;
            }
            if (!startupSweep) {
                Long refEpochMs = parseCreateTimeMillis(ticket.getCreateTime());
                if (refEpochMs != null && (now - refEpochMs) < timeoutMs) {
                    continue;
                }
            }

            String prevTenant = TenantContextHolder.peekTenantId();
            try {
                if (ticket.getTenantId() != null && !ticket.getTenantId().isBlank()) {
                    TenantContextHolder.setTenantId(ticket.getTenantId());
                }
                String recoveryNote = startupSweep
                        ? "服务重启自检：检测到工单滞留于 EXECUTING 状态，已自动标记为 FAILED 并触发告警，请核对目标库变更状态后再决定是否重新提交"
                        : "执行超时巡检：工单滞留 EXECUTING 超过 " + stuckTimeoutMinutes + " 分钟且无活跃执行线程，已自动标记为 FAILED 并告警";

                int updated = sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                        .eq("id", ticket.getId())
                        .eq("status", "EXECUTING")
                        .set("status", "FAILED")
                        .set("execution_window", recoveryNote.length() > 250 ? recoveryNote.substring(0, 247) + "..." : recoveryNote));
                if (updated == 1) {
                    recovered++;
                    totalRecoveredCount.incrementAndGet();
                    if (pacerMetricsService != null) {
                        pacerMetricsService.recordStuckRecovered(1);
                    }
                    ticket.setStatus("FAILED");
                    ticket.setExecutionWindow(recoveryNote);
                    appendRecoveryLog(ticket, recoveryNote);
                    if (auditChainService != null) {
                        try {
                            auditChainService.appendAuditLog(
                                    ticket.getId(), "system_recovery", "STUCK_EXECUTING_RECOVERY", 0L, "FAILED", recoveryNote);
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "FAILED"));
                    } catch (Exception ignored) {
                    }
                    log.warn("[TicketRecovery] 工单 #{} 已从滞留 EXECUTING 自动恢复为 FAILED: {}", ticket.getId(), recoveryNote);
                }
            } finally {
                if (prevTenant != null) {
                    TenantContextHolder.setTenantId(prevTenant);
                } else {
                    TenantContextHolder.clear();
                }
            }
        }
        return recovered;
    }

    private static Long parseCreateTimeMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        for (String fmt : List.of("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm")) {
            try {
                return new SimpleDateFormat(fmt).parse(s).getTime();
            } catch (Exception ignored) {
            }
        }
        try {
            return java.time.Instant.parse(s).toEpochMilli();
        } catch (Exception ignored) {
        }
        return null;
    }

    private void appendRecoveryLog(SqlTicket ticket, String note) {
        try {
            TicketOperationLog opLog = new TicketOperationLog();
            opLog.setTicketId(ticket.getId());
            opLog.setOperatorIdCard("system_recovery");
            opLog.setOperatorName("工单健康巡检引擎");
            opLog.setOperationType("STUCK_RECOVERY");
            opLog.setNodeName("异常恢复与告警节点");
            opLog.setComment(note);
            opLog.setTenantId(ticket.getTenantId() != null ? ticket.getTenantId() : "1");
            opLog.setCreatedTime(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
            ticketOperationLogMapper.insert(opLog);
        } catch (Exception e) {
            log.warn("[TicketRecovery] 写入恢复操作流水失败: {}", e.getMessage());
        }
    }
}
