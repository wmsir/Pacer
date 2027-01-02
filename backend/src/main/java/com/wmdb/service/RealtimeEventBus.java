package com.wmdb.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时事件推送总线（基于有界 SSE 连接注册表 + Redis Pub/Sub 跨副本广播通道）
 * <p>
 * 1. 按用户名维护全局通道注册表（待办审批变更、安全告警、协作房间与自定义用户事件）；
 * 2. 按工单 ID 维护工单实时通道注册表（执行进度、逐条语句日志与评审动态）；
 * 3. 多节点高可用部署且 Redis 可用时，自动注册 {@code pacer:sse:clusterbus} 订阅通道并透传 JSON 广播信封，
 *    收到其他 {@code nodeId} 的消息时仅分发给本机活跃连接，并通过 {@code nodeId} 防回声避免重复投递；
 * 4. 严格限制单用户、单工单与全局并发连接上限，Redis 离线时优雅降级为本机推送绝不影响启动。
 * </p>
 */
@Slf4j
@Service
public class RealtimeEventBus {

    public static final String CLUSTER_BUS_CHANNEL = "pacer:sse:clusterbus";
    public static final long DEFAULT_EMITTER_TIMEOUT_MS = 30L * 60L * 1000L;
    public static final int MAX_EMITTERS_PER_USER = 8;
    public static final int MAX_EMITTERS_PER_TICKET = 32;
    public static final int MAX_TOTAL_EMITTERS = 2000;

    private static final ObjectMapper DEFAULT_OBJECT_MAPPER = new ObjectMapper();

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> userEmitters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, CopyOnWriteArrayList<SseEmitter>> ticketEmitters = new ConcurrentHashMap<>();
    private final AtomicInteger totalEmitterCount = new AtomicInteger(0);
    private final AtomicLong eventSequence = new AtomicLong(0);
    private final AtomicLong clusterPublishedCount = new AtomicLong(0);
    private final AtomicLong clusterRelayedCount = new AtomicLong(0);
    private final AtomicLong clusterEchoIgnoredCount = new AtomicLong(0);
    private final AtomicBoolean clusterListenerActive = new AtomicBoolean(false);

    private final int maxPerUser;
    private final int maxPerTicket;
    private final int maxTotal;
    private final long emitterTimeoutMs;

    private volatile String nodeId;
    private StringRedisTemplate stringRedisTemplate;
    private RedisConnectionFactory redisConnectionFactory;
    private ObjectMapper objectMapper = DEFAULT_OBJECT_MAPPER;
    private RedisMessageListenerContainer listenerContainer;

    @Autowired
    public RealtimeEventBus() {
        this(MAX_EMITTERS_PER_USER, MAX_EMITTERS_PER_TICKET, MAX_TOTAL_EMITTERS, DEFAULT_EMITTER_TIMEOUT_MS);
    }

    public RealtimeEventBus(int maxPerUser, int maxPerTicket, int maxTotal, long emitterTimeoutMs) {
        this.maxPerUser = Math.max(1, maxPerUser);
        this.maxPerTicket = Math.max(1, maxPerTicket);
        this.maxTotal = Math.max(1, maxTotal);
        this.emitterTimeoutMs = emitterTimeoutMs > 0 ? emitterTimeoutMs : DEFAULT_EMITTER_TIMEOUT_MS;
        this.nodeId = HaClusterCoordinatorService.generateDefaultNodeId();
    }

    public RealtimeEventBus(String nodeId,
                            StringRedisTemplate stringRedisTemplate,
                            RedisConnectionFactory redisConnectionFactory) {
        this();
        if (nodeId != null && !nodeId.isBlank()) {
            this.nodeId = nodeId.trim();
        }
        this.stringRedisTemplate = stringRedisTemplate;
        this.redisConnectionFactory = redisConnectionFactory;
    }

    @Autowired(required = false)
    public void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Autowired(required = false)
    public void setRedisConnectionFactory(RedisConnectionFactory redisConnectionFactory) {
        this.redisConnectionFactory = redisConnectionFactory;
    }

    @Autowired(required = false)
    public void setObjectMapper(ObjectMapper objectMapper) {
        if (objectMapper != null) {
            this.objectMapper = objectMapper;
        }
    }

    @Autowired(required = false)
    public void setHaClusterCoordinatorService(HaClusterCoordinatorService haClusterCoordinatorService) {
        if (haClusterCoordinatorService != null && haClusterCoordinatorService.getNodeId() != null) {
            this.nodeId = haClusterCoordinatorService.getNodeId();
        }
    }

    public String getNodeId() {
        return nodeId;
    }

    public boolean isClusterBusSubscribed() {
        return clusterListenerActive.get();
    }

    public Map<String, Object> getClusterBusStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("nodeId", nodeId);
        stats.put("channel", CLUSTER_BUS_CHANNEL);
        stats.put("redisPublisherConfigured", stringRedisTemplate != null);
        stats.put("clusterSubscribed", clusterListenerActive.get());
        stats.put("publishedCount", clusterPublishedCount.get());
        stats.put("relayedFromPeersCount", clusterRelayedCount.get());
        stats.put("echoIgnoredCount", clusterEchoIgnoredCount.get());
        stats.put("localActiveEmitters", getTotalActiveEmitterCount());
        return stats;
    }

    @PostConstruct
    public void initClusterBusSubscription() {
        if (redisConnectionFactory == null) {
            return;
        }
        RedisMessageListenerContainer container = null;
        try {
            container = new RedisMessageListenerContainer();
            container.setConnectionFactory(redisConnectionFactory);
            container.setRecoveryInterval(30_000L);
            container.setErrorHandler(ex -> log.debug("[RealtimeEventBus] 集群广播通道暂不可用，稍后自动重连: {}",
                    ex != null ? ex.getMessage() : "unknown"));
            container.addMessageListener(this::onClusterRedisMessage, new ChannelTopic(CLUSTER_BUS_CHANNEL));
            container.afterPropertiesSet();
            container.start();
            this.listenerContainer = container;
            this.clusterListenerActive.set(true);
            log.info("[RealtimeEventBus] 已启用跨节点 SSE 集群事件通道 channel={}, nodeId={}", CLUSTER_BUS_CHANNEL, nodeId);
        } catch (Throwable ex) {
            this.clusterListenerActive.set(false);
            log.warn("[RealtimeEventBus] 集群广播通道启动降级，保持单节点实时推送模式: {}", ex.getMessage());
            safeDestroyContainer(container);
        }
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
     * 注册用户级 SSE 连接（便于单元测试注入受控 SseEmitter）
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
        welcome.put("nodeId", nodeId);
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
        welcome.put("nodeId", nodeId);
        welcome.put("timestamp", System.currentTimeMillis());
        sendToTicketEmitter(ticketId, emitter, "connected", welcome);
        return emitter;
    }

    /**
     * 推送待审批工单变更提醒；参数为 null 时广播给所有在线用户，否则仅定向推送给目标用户集合（同步跨副本广播）
     */
    public void publishPendingApprovalsChanged(Collection<String> usernamesOrNullForBroadcast) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event", "pending_approvals_changed");
        payload.put("timestamp", System.currentTimeMillis());

        List<String> normalizedTargets = normalizeTargetUsers(usernamesOrNullForBroadcast);
        dispatchLocalUserEvent(normalizedTargets, "pending_approvals_changed", payload);
        publishClusterEnvelope("USER", normalizedTargets, null, "pending_approvals_changed", payload);
    }

    /**
     * 推送自定义用户级实时事件（如审批提醒、协同编辑状态变更等），同步跨副本广播。
     */
    public void publishCustomUserEvent(Collection<String> usernamesOrNullForBroadcast,
                                       String eventName,
                                       Map<String, Object> payload) {
        String safeEventName = (eventName != null && !eventName.isBlank()) ? eventName.trim() : "custom_event";
        Map<String, Object> data = new LinkedHashMap<>();
        if (payload != null) {
            data.putAll(payload);
        }
        data.putIfAbsent("event", safeEventName);
        data.putIfAbsent("timestamp", System.currentTimeMillis());

        List<String> normalizedTargets = normalizeTargetUsers(usernamesOrNullForBroadcast);
        dispatchLocalUserEvent(normalizedTargets, safeEventName, data);
        publishClusterEnvelope("USER", normalizedTargets, null, safeEventName, data);
    }

    /**
     * 推送多人实时协作查询房间事件（供治理协作模块直接调用），支持定向成员与全员广播并自动跨副本中继。
     */
    public void publishCollabRoomEvent(String roomCode,
                                       Collection<String> usernamesOrNull,
                                       Map<String, Object> payload) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (payload != null) {
            data.putAll(payload);
        }
        data.put("event", "collab_room_event");
        if (roomCode != null && !roomCode.isBlank()) {
            data.put("roomCode", roomCode.trim());
        }
        data.putIfAbsent("timestamp", System.currentTimeMillis());
        publishCustomUserEvent(usernamesOrNull, "collab_room_event", data);
    }

    /**
     * 推送工单执行进度事件（即使本节点无该工单订阅，也会广播至集群其他副本）
     */
    public void publishTicketProgress(Long ticketId, Map<String, Object> progress) {
        if (ticketId == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        if (progress != null) {
            payload.putAll(progress);
        }
        payload.putIfAbsent("ticketId", String.valueOf(ticketId));
        payload.putIfAbsent("timestamp", System.currentTimeMillis());

        dispatchLocalTicketEvent(ticketId, "ticket_progress", payload);
        publishClusterEnvelope("TICKET", null, ticketId, "ticket_progress", payload);
    }

    /**
     * 推送工单实时操作日志 / 评审动态事件（同步跨副本广播）
     */
    public void publishTicketLog(Long ticketId, Map<String, Object> logEntry) {
        if (ticketId == null) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        if (logEntry != null) {
            payload.putAll(logEntry);
        }
        payload.putIfAbsent("ticketId", String.valueOf(ticketId));
        payload.putIfAbsent("timestamp", System.currentTimeMillis());

        dispatchLocalTicketEvent(ticketId, "ticket_log", payload);
        publishClusterEnvelope("TICKET", null, ticketId, "ticket_log", payload);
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

        dispatchLocalUserEvent(null, "security_alert", payload);
        publishClusterEnvelope("USER", null, null, "security_alert", payload);
    }

    /**
     * Redis Pub/Sub 消息监听回调入口。
     */
    public void onClusterRedisMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody() == null || message.getBody().length == 0) {
            return;
        }
        handleClusterBusMessage(new String(message.getBody(), StandardCharsets.UTF_8));
    }

    /**
     * 解析并中继来自集群其他副本的 JSON 广播信封（严格防本机回声，绝不二次回写 Pub/Sub）。
     */
    @SuppressWarnings("unchecked")
    public boolean handleClusterBusMessage(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return false;
        }
        try {
            Map<String, Object> envelope = objectMapper.readValue(rawJson, new TypeReference<>() {
            });
            if (envelope == null) {
                return false;
            }
            Object senderObj = envelope.get("nodeId");
            String senderNodeId = senderObj != null ? String.valueOf(senderObj).trim() : "";
            if (!senderNodeId.isEmpty() && senderNodeId.equals(this.nodeId)) {
                clusterEchoIgnoredCount.incrementAndGet();
                return false;
            }

            String kind = envelope.get("kind") != null
                    ? String.valueOf(envelope.get("kind")).trim().toUpperCase(Locale.ROOT)
                    : "USER";
            String eventName = envelope.get("eventName") != null
                    ? String.valueOf(envelope.get("eventName")).trim()
                    : "custom_event";
            Map<String, Object> payload = envelope.get("payload") instanceof Map<?, ?> m
                    ? (Map<String, Object>) m
                    : Collections.emptyMap();

            if ("TICKET".equals(kind) || kind.startsWith("TICKET_")) {
                Long ticketId = parseLongSafe(envelope.get("ticketId"));
                if (ticketId == null) {
                    return false;
                }
                dispatchLocalTicketEvent(ticketId, eventName, payload);
                clusterRelayedCount.incrementAndGet();
                return true;
            }

            List<String> targetUsers = null;
            Object rawTargets = envelope.get("targetUsers");
            if (rawTargets instanceof Collection<?> col) {
                targetUsers = new ArrayList<>();
                for (Object item : col) {
                    if (item != null) {
                        String norm = normalizeUsername(String.valueOf(item));
                        if (!norm.isEmpty()) {
                            targetUsers.add(norm);
                        }
                    }
                }
            }
            dispatchLocalUserEvent(targetUsers, eventName, payload);
            clusterRelayedCount.incrementAndGet();
            return true;
        } catch (Exception ex) {
            log.debug("[RealtimeEventBus] 忽略格式异常的集群事件信封: {}", ex.getMessage());
            return false;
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
        clusterListenerActive.set(false);
        safeDestroyContainer(listenerContainer);
        listenerContainer = null;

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

    private void dispatchLocalUserEvent(Collection<String> normalizedTargetsOrNull,
                                        String eventName,
                                        Map<String, Object> payload) {
        if (normalizedTargetsOrNull == null) {
            for (Map.Entry<String, CopyOnWriteArrayList<SseEmitter>> entry : userEmitters.entrySet()) {
                String key = entry.getKey();
                for (SseEmitter emitter : entry.getValue()) {
                    sendToUserEmitter(key, emitter, eventName, payload);
                }
            }
            return;
        }
        for (String target : normalizedTargetsOrNull) {
            CopyOnWriteArrayList<SseEmitter> emitters = userEmitters.get(target);
            if (emitters == null || emitters.isEmpty()) continue;
            for (SseEmitter emitter : emitters) {
                sendToUserEmitter(target, emitter, eventName, payload);
            }
        }
    }

    private void dispatchLocalTicketEvent(Long ticketId, String eventName, Map<String, Object> payload) {
        if (ticketId == null) return;
        CopyOnWriteArrayList<SseEmitter> emitters = ticketEmitters.get(ticketId);
        if (emitters == null || emitters.isEmpty()) return;
        for (SseEmitter emitter : emitters) {
            sendToTicketEmitter(ticketId, emitter, eventName, payload);
        }
    }

    private void publishClusterEnvelope(String kind,
                                        List<String> targetUsers,
                                        Long ticketId,
                                        String eventName,
                                        Map<String, Object> payload) {
        if (stringRedisTemplate == null) {
            return;
        }
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("nodeId", nodeId);
            envelope.put("kind", kind);
            envelope.put("targetUsers", targetUsers);
            envelope.put("ticketId", ticketId);
            envelope.put("eventName", eventName);
            envelope.put("payload", payload);
            String json = objectMapper.writeValueAsString(envelope);
            stringRedisTemplate.convertAndSend(CLUSTER_BUS_CHANNEL, json);
            clusterPublishedCount.incrementAndGet();
        } catch (Exception ex) {
            log.debug("[RealtimeEventBus] 发布集群广播信封降级（本机投递已生效）: {}", ex.getMessage());
        }
    }

    private static List<String> normalizeTargetUsers(Collection<String> usernamesOrNull) {
        if (usernamesOrNull == null) {
            return null;
        }
        Set<String> targets = new LinkedHashSet<>();
        for (String u : usernamesOrNull) {
            String norm = normalizeUsername(u);
            if (!norm.isEmpty()) {
                targets.add(norm);
            }
        }
        return new ArrayList<>(targets);
    }

    private static Long parseLongSafe(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (Exception ignored) {
            return null;
        }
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

    private static void safeDestroyContainer(RedisMessageListenerContainer container) {
        if (container == null) return;
        try {
            container.stop();
        } catch (Exception ignored) {
        }
        try {
            container.destroy();
        } catch (Exception ignored) {
        }
    }

    private static String normalizeUsername(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }
}
