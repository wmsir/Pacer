package com.wmdb.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步任务与专用有界线程池配置类
 * <p>
 * 1. notificationExecutor: 独立有界线程池处理企微/钉钉/飞书异步推送，彻底与 DB 事务和 HTTP 线程解耦；
 * 2. ticketExecutionExecutor: 独立有界线程池执行 SQL 变更工单，防止长耗时 SQL 阻塞 Tomcat 线程；
 * 3. BH4: 两个线程池统一挂载租户上下文 TaskDecorator，提交线程捕获 peekTenantId()，工作线程执行后在 finally 中无条件 clear()。
 * </p>
 */
@Slf4j
@Configuration
@EnableAsync
public class AsyncConfig {

    private TaskDecorator tenantContextTaskDecorator() {
        return runnable -> {
            final String capturedTenantId = TenantContextHolder.peekTenantId();
            return () -> {
                try {
                    if (capturedTenantId != null && !capturedTenantId.isEmpty()) {
                        TenantContextHolder.setTenantId(capturedTenantId);
                    } else {
                        TenantContextHolder.clear();
                    }
                    runnable.run();
                } finally {
                    TenantContextHolder.clear();
                }
            };
        };
    }

    @Bean(name = "notificationExecutor")
    public Executor notificationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("wmdb-notify-");
        executor.setTaskDecorator(tenantContextTaskDecorator());
        executor.setRejectedExecutionHandler((r, pool) ->
                log.warn("[AsyncNotification] Notification thread pool queue full; dropping task to protect HTTP/DB pools"));
        executor.initialize();
        return executor;
    }

    @Value("${wmdb.execution.pool-core:4}")
    private int execCorePoolSize = 4;

    @Value("${wmdb.execution.pool-max:16}")
    private int execMaxPoolSize = 16;

    @Value("${wmdb.execution.queue-capacity:100}")
    private int execQueueCapacity = 100;

    @Bean(name = "ticketExecutionExecutor")
    public Executor ticketExecutionExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(Math.max(1, execCorePoolSize));
        executor.setMaxPoolSize(Math.max(execCorePoolSize, execMaxPoolSize));
        executor.setQueueCapacity(Math.max(10, execQueueCapacity));
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("wmdb-ticket-exec-");
        executor.setTaskDecorator(tenantContextTaskDecorator());
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
