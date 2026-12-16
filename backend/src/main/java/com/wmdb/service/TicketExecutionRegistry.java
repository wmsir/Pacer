package com.wmdb.service;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

import java.sql.Statement;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工单执行句柄、实时取消与执行队列可观测性注册中心（S2 / S6 / F8）
 */
@Slf4j
@Service
public class TicketExecutionRegistry {

    private final ThreadPoolTaskExecutor ticketPool;
    private final ConcurrentHashMap<Long, ExecutionHandle> activeHandles = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> pendingQueueOrder = new ConcurrentLinkedQueue<>();

    public TicketExecutionRegistry(@Qualifier("ticketExecutionExecutor") Executor ticketExecutionExecutor) {
        this.ticketPool = (ticketExecutionExecutor instanceof ThreadPoolTaskExecutor tpe) ? tpe : null;
    }

    public void markQueued(Long ticketId) {
        if (ticketId != null && !pendingQueueOrder.contains(ticketId)) {
            pendingQueueOrder.offer(ticketId);
        }
    }

    public void markDequeued(Long ticketId) {
        if (ticketId != null) {
            pendingQueueOrder.remove(ticketId);
        }
    }

    public ExecutionHandle registerExecution(Long ticketId) {
        markDequeued(ticketId);
        ExecutionHandle handle = new ExecutionHandle(ticketId);
        activeHandles.put(ticketId, handle);
        return handle;
    }

    public void unregisterExecution(Long ticketId) {
        if (ticketId != null) {
            activeHandles.remove(ticketId);
            pendingQueueOrder.remove(ticketId);
        }
    }

    public boolean isCancelRequested(Long ticketId) {
        ExecutionHandle handle = ticketId != null ? activeHandles.get(ticketId) : null;
        return handle != null && handle.cancelRequested.get();
    }

    /**
     * 取消正在执行中的工单：标记取消标志并调用 JDBC Statement.cancel() 实时终止数据库正在跑的 SQL。
     */
    public boolean cancelExecution(Long ticketId) {
        ExecutionHandle handle = ticketId != null ? activeHandles.get(ticketId) : null;
        if (handle == null) {
            return false;
        }
        handle.cancelRequested.set(true);
        Statement activeStmt = handle.activeStatement;
        if (activeStmt != null) {
            try {
                activeStmt.cancel();
                log.warn("[TicketExecutionRegistry] 已向工单 #{} 活跃 JDBC Statement 发送 cancel() 中止信号", ticketId);
            } catch (Exception e) {
                log.warn("[TicketExecutionRegistry] 调用 Statement.cancel() 产生警告 (ticket #{}): {}", ticketId, e.getMessage());
            }
        }
        return true;
    }

    public int getActiveCount() {
        int poolActive = ticketPool != null ? ticketPool.getActiveCount() : 0;
        return Math.max(poolActive, activeHandles.size());
    }

    public int getQueueSize() {
        if (ticketPool != null && ticketPool.getThreadPoolExecutor() != null) {
            return ticketPool.getThreadPoolExecutor().getQueue().size();
        }
        return pendingQueueOrder.size();
    }

    public int getQueuePosition(Long ticketId) {
        if (ticketId == null) return 0;
        if (activeHandles.containsKey(ticketId)) return 0;
        int pos = 1;
        for (Long id : pendingQueueOrder) {
            if (ticketId.equals(id)) {
                return pos;
            }
            pos++;
        }
        return -1;
    }

    public QueueSnapshot getQueueSnapshot() {
        int core = ticketPool != null ? ticketPool.getCorePoolSize() : 0;
        int max = ticketPool != null ? ticketPool.getMaxPoolSize() : 0;
        int queueCap = ticketPool != null ? ticketPool.getQueueCapacity() : 0;
        int queueSize = getQueueSize();
        int active = getActiveCount();
        return QueueSnapshot.builder()
                .activeCount(active)
                .corePoolSize(core)
                .maxPoolSize(max)
                .queueSize(queueSize)
                .queueCapacity(queueCap)
                .activeTicketIds(new ArrayList<>(activeHandles.keySet()))
                .queuedTicketIds(new ArrayList<>(pendingQueueOrder))
                .build();
    }

    public static final class ExecutionHandle {
        private final Long ticketId;
        private final AtomicBoolean cancelRequested = new AtomicBoolean(false);
        private volatile Statement activeStatement;

        public ExecutionHandle(Long ticketId) {
            this.ticketId = ticketId;
        }

        public Long getTicketId() {
            return ticketId;
        }

        public boolean isCancelRequested() {
            return cancelRequested.get();
        }

        public void setActiveStatement(Statement stmt) {
            this.activeStatement = stmt;
            if (stmt != null && cancelRequested.get()) {
                try {
                    stmt.cancel();
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QueueSnapshot {
        private int activeCount;
        private int corePoolSize;
        private int maxPoolSize;
        private int queueSize;
        private int queueCapacity;
        private List<Long> activeTicketIds;
        private List<Long> queuedTicketIds;
    }
}
