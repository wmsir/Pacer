package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.SqlTicket;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工单自动化定时调度与窗口执行服务
 * <p>
 * 定时轮询到期工单并异步派发至有界执行线程池，由 AsyncTicketExecutor 的数据库原子 CAS 抢占保证单次精确执行。
 * </p>
 */
@Slf4j
@Service
public class TicketScheduleService {

    private final SqlTicketMapper sqlTicketMapper;
    private final AsyncTicketExecutor asyncTicketExecutor;

    private static final Pattern TIME_PATTERN = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}\\s+\\d{2}:\\d{2}(?::\\d{2})?)");
    private static final DateTimeFormatter FMT_SEC = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FMT_MIN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public TicketScheduleService(SqlTicketMapper sqlTicketMapper, AsyncTicketExecutor asyncTicketExecutor) {
        this.sqlTicketMapper = sqlTicketMapper;
        this.asyncTicketExecutor = asyncTicketExecutor;
    }

    @Scheduled(fixedDelay = 15000)
    public void scanAndExecuteScheduledTickets() {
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
