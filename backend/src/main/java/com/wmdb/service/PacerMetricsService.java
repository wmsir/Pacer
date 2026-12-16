package com.wmdb.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Prometheus / Micrometer 核心业务监控指标服务（S9）
 * <p>
 * 暴露工单执行成功/失败/取消计数、滞留恢复告警计数、当前活跃执行数与执行队列深度，
 * 便于客户运维直接接入 Prometheus + Alertmanager 告警体系。
 * </p>
 */
@Slf4j
@Service
public class PacerMetricsService {

    private final MeterRegistry meterRegistry;
    private final TicketExecutionRegistry executionRegistry;
    private final TicketRecoveryService recoveryService;

    private Counter executedCounter;
    private Counter failedCounter;
    private Counter cancelledCounter;
    private Counter stuckRecoveredCounter;

    public PacerMetricsService(@Autowired(required = false) MeterRegistry meterRegistry,
                               @Autowired(required = false) TicketExecutionRegistry executionRegistry,
                               @Autowired(required = false) TicketRecoveryService recoveryService) {
        this.meterRegistry = meterRegistry;
        this.executionRegistry = executionRegistry;
        this.recoveryService = recoveryService;
    }

    @PostConstruct
    public void registerMeters() {
        if (meterRegistry == null) return;
        this.executedCounter = Counter.builder("pacer_tickets_executed_total")
                .description("Total number of SQL change tickets executed successfully")
                .register(meterRegistry);
        this.failedCounter = Counter.builder("pacer_tickets_failed_total")
                .description("Total number of SQL change tickets that failed execution")
                .register(meterRegistry);
        this.cancelledCounter = Counter.builder("pacer_tickets_cancelled_total")
                .description("Total number of SQL change tickets cancelled during execution")
                .register(meterRegistry);
        this.stuckRecoveredCounter = Counter.builder("pacer_tickets_stuck_recovered_total")
                .description("Total number of stuck EXECUTING tickets automatically recovered")
                .register(meterRegistry);

        if (executionRegistry != null) {
            Gauge.builder("pacer_execution_queue_size", executionRegistry, TicketExecutionRegistry::getQueueSize)
                    .description("Current number of tickets waiting in execution thread pool queue")
                    .register(meterRegistry);
            Gauge.builder("pacer_active_executions", executionRegistry, TicketExecutionRegistry::getActiveCount)
                    .description("Current number of actively executing SQL tickets")
                    .register(meterRegistry);
        }
        if (recoveryService != null) {
            Gauge.builder("pacer_stuck_recovered_cumulative", recoveryService, TicketRecoveryService::getTotalRecoveredCount)
                    .description("Cumulative stuck tickets recovered since process start")
                    .register(meterRegistry);
        }
    }

    public void recordTicketExecuted() {
        if (executedCounter != null) executedCounter.increment();
    }

    public void recordTicketFailed() {
        if (failedCounter != null) failedCounter.increment();
    }

    public void recordTicketCancelled() {
        if (cancelledCounter != null) cancelledCounter.increment();
    }

    public void recordStuckRecovered(int count) {
        if (stuckRecoveredCounter != null && count > 0) {
            stuckRecoveredCounter.increment(count);
        }
    }
}
