package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时事件推送总线（基于有界 SSE 连接注册表）
 * <p>
 * 1. 按用户名维护全局通道注册表（待办审批变更、安全告警广播）；
 * 2. 按工单 ID 维护工单实时通道注册表（执行进度、逐条语句日志与评审动态）；
 * 3. 严格限制单用户、单工单与全局并发连接上限，并在连接完成、超时或写入失败时立即回收，杜绝连接或线程泄漏。
 * </p>
 */
@Slf4j
@Service
public class RealtimeEventBus {

    public static final long DEFAULT_EMITTER_TIMEOUT_MS = 30L * 60L * 1000L;
    public static final int MAX_EMITTERS_PER_USER = 8;
    public static final int MAX_EMITTERS_PER_TICKET = 32;
    public static final int MAX_TOTAL_EMITTERS = 2000;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> userEmitters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> ticketEmitters = new ConcurrentHashMap<>();
    private final AtomicInteger totalEmitterCount = new AtomicInteger(0);
    private final AtomicLong eventSequence = new AtomicLong(0);

    private final int maxPerUser;
    private final int maxPerTicket;
    private final int maxTotal;
    private final long emitterTimeoutMs;

    @Autowired
    public RealtimeEventBus() {
        this(MAX_EMITTERS_PER_USER, MAX_EMITTERS_PER_TICKET, MAX_TOTAL_EMITTERS, DEFAULT_EMITTER_TIMEOUT_MS);
    }

    public RealtimeEventBus(int maxPerUser, int maxPerTicket, int maxTotal, long emitterTimeoutMs) {
        this.maxPerUser = Math.max(1, maxPerUser);
        this.maxPerTicket = Math.max(1, maxPerTicket);
        this.maxTotal = Math.max(1, maxTotal);
        this.emitterTimeoutMs = emitterTimeoutMs > 0 ? emitterTimeoutMs : DEFAULT_EMITTER_TIMEOUT_MS;
    }

    /**
     * 订阅用户级全局实时事件流（/api/v1/stream/events）
     */
    public SseEmitter subscribeUser(String username) {
        return registerUserEmitter(username, new SseEmitter(emitterTimeoutMs));
    }

    /**
     * 订阅指定工单的实时执行进度与日志流（/api/v1/stream/tickets/{ticketId}）
     */
    public SseEmitter subscribeTicket(Long ticketId, String username) {
        return registerTicketEmitter(ticketId, username, new SseEmitter(emitterTimeoutMs));
    }

    /**
     * 注册用户级 SSE 连接（包级/子类可见，便于单元测试注入受控 SseEmitter）
     */
    public SseEmitter registerUserEmitter(String username, SseEmitter emitter) {
        String key = normalizeUsername(username);
        if (key.isEmpty()) {
            throw new BusinessException("A0220", "未登录或用户标识为空，无法建立实时推送连接");
        }
        if (emitter == null) {
            throw new BusinessException("A0400", "推送通道句柄不能为空");
        }

        CopyOnWriteArrayList<SseEmitter> list = userEmitters.computeIfAbsent(key, k -> new CopyOnWriteArrayList<>());
        evictIfUserBucketFull(key, list);
        ensureGlobalCapacity();

        list.add(emitter);
        totalEmitterCount.incrementAndGet();

        emitter.onCompletion(() -> removeUserEmitter(key, emitter));
        emitter.onTimeout(() -> {
            removeUserEmitter(key, emitter);
            safeComplete(emitter);
        });
        emitter.onError(ex -> {
            removeUserEmitter(key, emitter);
            safeComplete(emitter);
        });

        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("channel", "user");
        welcome.put("username", key);
        welcome.put("timestamp", System.currentTimeMillis());
        sendToUserEmitter(key, emitter, "connected", welcome);
        return emitter;
    }

    /**
     * 注册工单级 SSE 连接
     */
    public SseEmitter registerTicketEmitter(Long ticketId, String username, SseEmitter emitter) {
        if (ticketId == null) {
            throw new BusinessException("A0400", "工单 ID 不能为空");
        }
        if (emitter == null) {
            throw new BusinessException("A0400", "推送通道句柄不能为空");
        }

        CopyOnWriteArrayList<SseEmitter> list = ticketEmitters.computeIfAbsent(ticketId, k -> new CopyOnWriteArrayList<>());
        evictIfTicketBucketFull(ticketId, list);
        ensureGlobalCapacity();

        list.add(emitter);
        totalEmitterCount.incrementAndGet();

        emitter.onCompletion(() -> removeTicketEmitter(ticketId, emitter));
        emitter.onTimeout(() -> {
            removeTicketEmitter(ticketId, emitter);
            safeComplete(emitter);
        });
        emitter.onError(ex -> {
            removeTicketEmitter(ticketId, emitter);
            safeComplete(emitter);
        });

        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("channel", "ticket");
        welcome.put("ticketId", String.valueOf(ticketId));
        welcome.put("username", normalizeUsername(username));
        welcome.put("timestamp", System.currentTimeMillis());
        sendToTicketEmitter(ticketId, emitter, "connected", welcome);
        return emitter;
    }

    /**
     * 推送待审批工单变更提醒；参数为 null 时广播给所有在线用户，否则仅定向推送给目标用户集合
     */
    public void publishPendingApprovalsChanged(Collection<String> usernamesOrNullForBroadcast) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "pending_approvals_changed");
        payload.put("timestamp", System.currentTimeMillis());

        if (usernamesOrNullForBroadcast == null) {
            for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : userEmitters.entrySet()) {
                String key = entry.getKey();
                for (SseEmitter emitter : entry.getValue()) {
                    sendToUserEmitter(key, emitter, "pending_approvals_changed", payload);
                }
            }
            return;
        }

        Set<String> targets = new LinkedHashSet<>();
        for (String u : usernamesOrNullForBroadcast) {
            String norm = normalizeUsername(u);
            if (!norm.isEmpty()) {
                targets.add(norm);
            }
        }
        for (String target : targets) {
            CopyOnWriteArrayList<SseEmitter> emitters = userEmitters.get(target);
            if (emitters == null || emitters.isEmpty()) continue;
            for (SseEmitter emitter : emitters) {
                sendToUserEmitter(target, emitter, "pending_approvals_changed", payload);
            }
        }
    }

    /**
     * 推送工单执行进度事件
     */
    public void publishTicketProgress(Long ticketId, Map<String, Object> progress) {
        if (ticketId == null) return;
        CopyOnWriteArrayList<SseEmitter> emitters = ticketEmitters.get(ticketId);
        if (emitters == null || emitters.isEmpty()) return;

        Map<String, Object> payload = new LinkedHashMap<>();
        if (progress != null) {
            payload.putAll(progress);
        }
        payload.putIfAbsent("ticketId", String.valueOf(ticketId));
        payload.putIfAbsent("timestamp", System.currentTimeMillis());

        for (SseEmitter emitter : emitters) {
            sendToTicketEmitter(ticketId, emitter, "ticket_progress", payload);
        }
    }

    /**
     * 推送工单实时操作日志 / 评审动态事件
     */
    public void publishTicketLog(Long ticketId, Map<String, Object> logEntry) {
        if (ticketId == null) return;
        CopyOnWriteArrayList<SseEmitter> emitters = ticketEmitters.get(ticketId);
        if (emitters == null || emitters.isEmpty()) return;

        Map<String, Object> payload = new LinkedHashMap<>();
        if (logEntry != null) {
            payload.putAll(logEntry);
        }
        payload.putIfAbsent("ticketId", String.valueOf(ticketId));
        payload.putIfAbsent("timestamp", System.currentTimeMillis());

        for (SseEmitter emitter : emitters) {
            sendToTicketEmitter(ticketId, emitter, "ticket_log", payload);
        }
    }

    /**
     * 广播高优先级安全告警事件（如双人破窗激活、事后补审逾期、敏感行配额熔断等）
     */
    public void publishSecurityAlert(String title, String detail) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "security_alert");
        payload.put("title", title != null ? title : "安全告警通知");
        payload.put("detail", detail != null ? detail : "");
        payload.put("timestamp", System.currentTimeMillis());

        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : userEmitters.entrySet()) {
            String key = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                sendToUserEmitter(key, emitter, "security_alert", payload);
            }
        }
    }

    /**
     * 定期向所有活跃连接发送轻量级心跳，保持反向代理长连接活跃并及时清理失活连接
     */
    @Scheduled(fixedDelay = 25000)
    public void sendHeartbeats() {
        Map<String, Object> ping = Map.of("ts", System.currentTimeMillis());
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : userEmitters.entrySet()) {
            String key = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                sendToUserEmitter(key, emitter, "heartbeat", ping);
            }
        }
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : ticketEmitters.entrySet()) {
            Long ticketId = entry.getKey();
            for (SseEmitter emitter : entry.getValue()) {
                sendToTicketEmitter(ticketId, emitter, "heartbeat", ping);
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : userEmitters.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                safeComplete(emitter);
            }
        }
        for (Map.Entry<Long, CopyOnWriteArrayList<SseEmitter>> entry : ticketEmitters.entrySet()) {
            for (SseEmitter emitter : entry.getValue()) {
                safeComplete(emitter);
            }
        }
        userEmitters.clear();
        ticketEmitters.clear();
        totalEmitterCount.set(0);
    }

    public int getActiveUserEmitterCount(String username) {
        String key = normalizeUsername(username);
        CopyOnWriteArrayList<SseEmitter> list = userEmitters.get(key);
        return list != null ? list.size() : 0;
    }

    public int getActiveTicketEmitterCount(Long ticketId) {
        if (ticketId == null) return 0;
        CopyOnWriteArrayList<SseEmitter> list = ticketEmitters.get(ticketId);
        return list != null ? list.size() : 0;
    }

    public int getTotalActiveEmitterCount() {
        int count = 0;
        for (CopyOnWriteArrayList<SseEmitter> list : userEmitters.values()) {
            count += list.size();
        }
        for (CopyOnWriteArrayList<SseEmitter> list : ticketEmitters.values()) {
            count += list.size();
        }
        return count;
    }

    private void sendToUserEmitter(String key, SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .id(String.valueOf(eventSequence.incrementAndGet()))
                    .name(eventName)
                    .data(data));
        } catch (Exception ex) {
            log.debug("[RealtimeEventBus] 清理失效用户推送连接 user={}, event={}: {}", key, eventName, ex.getMessage());
            removeUserEmitter(key, emitter);
            safeComplete(emitter);
        }
    }

    private void sendToTicketEmitter(Long ticketId, SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event()
                    .id(String.valueOf(eventSequence.incrementAndGet()))
                    .name(eventName)
                    .data(data));
        } catch (Exception ex) {
            log.debug("[RealtimeEventBus] 清理失效工单推送连接 ticketId={}, event={}: {}", ticketId, eventName, ex.getMessage());
            removeTicketEmitter(ticketId, emitter);
            safeComplete(emitter);
        }
    }

    private void evictIfUserBucketFull(String key, CopyOnWriteArrayList<SseEmitter> list) {
        while (list.size() >= maxPerUser) {
            SseEmitter oldest;
            try {
                oldest = list.remove(0);
            } catch (IndexOutOfBoundsException ignored) {
                break;
            }
            if (oldest != null) {
                decrementTotalSafe();
                safeComplete(oldest);
            }
        }
    }

    private void evictIfTicketBucketFull(Long ticketId, CopyOnWriteArrayList<SseEmitter> list) {
        while (list.size() >= maxPerTicket) {
            SseEmitter oldest;
            try {
                oldest = list.remove(0);
            } catch (IndexOutOfBoundsException ignored) {
                break;
            }
            if (oldest != null) {
                decrementTotalSafe();
                safeComplete(oldest);
            }
        }
    }

    private void ensureGlobalCapacity() {
        if (totalEmitterCount.get() >= maxTotal) {
            throw new BusinessException("A0429", "实时推送连接数已达上限，请稍后再试");
        }
    }

    private void removeUserEmitter(String key, SseEmitter emitter) {
        userEmitters.computeIfPresent(key, (k, list) -> {
            if (list.remove(emitter)) {
                decrementTotalSafe();
            }
            return list.isEmpty() ? null : list;
        });
    }

    private void removeTicketEmitter(Long ticketId, SseEmitter emitter) {
        ticketEmitters.computeIfPresent(ticketId, (k, list) -> {
            if (list.remove(emitter)) {
                decrementTotalSafe();
            }
            return list.isEmpty() ? null : list;
        });
    }

    private void decrementTotalSafe() {
        totalEmitterCount.updateAndGet(v -> Math.max(0, v - 1));
    }

    private static void safeComplete(SseEmitter emitter) {
        if (emitter == null) return;
        try {
            emitter.complete();
        } catch (Exception ignored) {
        }
    }

    private static String normalizeUsername(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }
}
