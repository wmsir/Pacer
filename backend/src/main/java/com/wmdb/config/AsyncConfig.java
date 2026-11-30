package com.wmdb.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步任务与专用有界线程池配置类
 * <p>
 * 1. notificationExecutor: 独立有界线程池处理企微/钉钉/飞书异步推送，彻底与 DB 事务和 HTTP 线程解耦；
 * 2. ticketExecutionExecutor: 独立有界线程池执行 SQL 变更工单，防止长耗时 SQL 阻塞 Tomcat 线程。
 * </p>
 */
@Slf4j
@Configuration
@EnableAsync
public class AsyncConfig {

    @Bean(name = "notificationExecutor")
    public Executor notificationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("wmdb-notify-");
        executor.setRejectedExecutionHandler((r, pool) ->
                log.warn("[AsyncNotification] Notification thread pool queue full; dropping task to protect HTTP/DB pools"));
        executor.initialize();
        return executor;
    }

    @Bean(name = "ticketExecutionExecutor")
    public Executor ticketExecutionExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(100);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("wmdb-ticket-exec-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.initialize();
        return executor;
    }
}
