package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.SqlTicket;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工单自动化定时调度与窗口执行服务（S5 多节点分布式锁防重复扫描）
 */
@Slf4j
@Service
public class TicketScheduleService {

    private static final String REDIS_SCAN_LOCK_KEY = "pacer:scheduler:ticket_scan_lock";

    private final SqlTicketMapper sqlTicketMapper;
    private final AsyncTicketExecutor asyncTicketExecutor;
    private final String nodeId = UUID.randomUUID().toString().substring(0, 8);

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    private static final Pattern TIME_PATTERN = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}(?::\\d{2})?)");
    private static final DateTimeFormatter FMT_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FMT_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public TicketScheduleService(SqlTicketMapper sqlTicketMapper, AsyncTicketExecutor asyncTicketExecutor) {
        this.sqlTicketMapper = sqlTicketMapper;
        this.asyncTicketExecutor = asyncTicketExecutor;
    }

    private boolean tryAcquireClusterScanLock() {
        if (stringRedisTemplate == null) {
            return true;
        }
        try {
            Boolean acquired = stringRedisTemplate.opsForValue()
                    .setIfAbsent(REDIS_SCAN_LOCK_KEY, nodeId, Duration.ofSeconds(12));
            return acquired == null || acquired;
        } catch (Exception e) {
            log.debug("[TicketSchedule] Redis 分布式锁不可用，回退单节点扫描（仍有 DB 原子 CAS 兜底）: {}", e.getMessage());
            return true;
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void scanAndExecuteScheduledTickets() {
        if (!tryAcquireClusterScanLock()) {
            return;
        }
        final String previousTenant = TenantContextHolder.peekTenantId();
        try {
            if (previousTenant == null || previousTenant.trim().isEmpty()) {
                TenantContextHolder.setTenantId("1");
            }
            List<SqlTicket> waitingTickets = sqlTicketMapper.selectList(
                    new QueryWrapper<SqlTicket>()
                            .in("status", "WAITING_EXECUTION", "SCHEDULED")
                            .orderByAsc("id")
                            .last("LIMIT 50")
            );
            if (waitingTickets == null || waitingTickets.isEmpty()) {
                return;
            }

            LocalDateTime now = LocalDateTime.now();
            for (SqlTicket ticket : waitingTickets) {
                if (isTimeDue(ticket.getExecutionWindow(), now)) {
                    String ticketTenant = (ticket.getTenantId() != null && !ticket.getTenantId().trim().isEmpty())
                            ? ticket.getTenantId().trim()
                            : "1";
                    log.info("⏰ Scheduled ticket #{} (tenant={}) execution window arrived: [{}]. Dispatching async execution...",
                            ticket.getId(), ticketTenant, ticket.getExecutionWindow());
                    try {
                        TenantContextHolder.setTenantId(ticketTenant);
                        // 异步投递至有界执行池，内部采用 SQL 原子 CAS 抢占防止多轮询/多节点重复执行
                        asyncTicketExecutor.executeTicket(ticket.getId(), ticketTenant);
                    } catch (Exception e) {
                        log.error("Failed to dispatch scheduled ticket #{}: {}", ticket.getId(), e.getMessage());
                    } finally {
                        TenantContextHolder.clear();
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Scheduled ticket scanner encountered an issue: {}", e.getMessage());
        } finally {
            if (previousTenant != null && !previousTenant.isEmpty()) {
                TenantContextHolder.setTenantId(previousTenant);
            } else {
                TenantContextHolder.clear();
            }
        }
    }

    private boolean isTimeDue(String executionWindow, LocalDateTime now) {
        if (executionWindow == null || executionWindow.trim().isEmpty()) {
            return false;
        }
        Matcher matcher = TIME_PATTERN.matcher(executionWindow);
        if (matcher.find()) {
            String timeStr = matcher.group(1).trim();
            try {
                LocalDateTime targetTime = (timeStr.length() == 16)
                        ? LocalDateTime.parse(timeStr, FMT_MIN)
                        : LocalDateTime.parse(timeStr, FMT_SEC);
                return !now.isBefore(targetTime);
            } catch (Exception ignored) {
            }
        }
        return false;
    }
}
