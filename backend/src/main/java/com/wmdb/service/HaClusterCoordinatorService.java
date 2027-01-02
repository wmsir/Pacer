package com.wmdb.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 企业级多副本高可用集群协调服务（分布式定时任务互斥锁与节点身份管理）
 * <p>
 * 1. 多节点部署且 Redis 可用时，基于原子 {@code SET key token NX PX ttlMs} 获取租约，
 *    并通过原子 Lua 脚本校验持有令牌后释放，杜绝节点误删其他副本租约；
 * 2. 单机部署、测试环境或 Redis 暂时不可达时，自动降级至本机进程内 {@link ConcurrentHashMap} 互斥租约表，
 *    保证定时任务与关键协调逻辑零中断运行。
 * </p>
 */
@Slf4j
@Service
public class HaClusterCoordinatorService {

    public static final String LOCK_KEY_PREFIX = "pacer:ha:lock:";
    public static final String UNLOCK_LUA_SCRIPT =
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end";

    private static final Duration DEFAULT_TTL = Duration.ofSeconds(30);
    private static final long MIN_TTL_MS = 100L;
    private static final long MAX_TTL_MS = Duration.ofHours(24).toMillis();

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;

    static {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setScriptText(UNLOCK_LUA_SCRIPT);
        script.setResultType(Long.class);
        UNLOCK_SCRIPT = script;
    }

    private record LocalLease(String token, long expiresAtMillis, boolean redisBacked) {
    }

    private final StringRedisTemplate stringRedisTemplate;
    private final String nodeId;
    private final Instant startedAt = Instant.now();
    private final ConcurrentHashMap<String, LocalLease> localFallbackLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LocalLease> activeHeldLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean redisDegraded = new AtomicBoolean(false);
    private volatile String lastRedisError = "";

    @Autowired
    public HaClusterCoordinatorService(@Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this(stringRedisTemplate, generateDefaultNodeId());
    }

    public HaClusterCoordinatorService(StringRedisTemplate stringRedisTemplate, String nodeId) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.nodeId = (nodeId != null && !nodeId.isBlank()) ? nodeId.trim() : generateDefaultNodeId();
    }

    public String getNodeId() {
        return nodeId;
    }

    /**
     * 尝试获取集群级互斥锁并在租约保护下执行无返回值任务；若锁已被其他副本持有则直接返回 {@code false}。
     */
    public boolean tryRunWithClusterLock(String lockKey, Duration ttl, Runnable task) {
        if (task == null) {
            return false;
        }
        String token = tryAcquireLock(lockKey, ttl);
        if (token == null) {
            return false;
        }
        try {
            task.run();
            return true;
        } finally {
            releaseLock(lockKey, token);
        }
    }

    /**
     * 尝试获取集群级互斥锁并在租约保护下执行有返回值任务；若锁已被其他副本持有则返回 {@link Optional#empty()}。
     */
    public <T> Optional<T> tryCallWithClusterLock(String lockKey, Duration ttl, Supplier<T> task) {
        if (task == null) {
            return Optional.empty();
        }
        String token = tryAcquireLock(lockKey, ttl);
        if (token == null) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(task.get());
        } finally {
            releaseLock(lockKey, token);
        }
    }

    /**
     * 获取集群级互斥租约，成功时返回唯一持有令牌（释放时必须原样传回），冲突时返回 {@code null}。
     */
    public String tryAcquireLock(String lockKey, Duration ttl) {
        String normalizedKey = normalizeLockKey(lockKey);
        if (normalizedKey.isEmpty()) {
            throw new IllegalArgumentException("集群锁键名不能为空");
        }
        Duration effectiveTtl = clampTtl(ttl);
        String fullKey = LOCK_KEY_PREFIX + normalizedKey;
        String token = nodeId + ":" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        long expiresAt = now + effectiveTtl.toMillis();

        if (stringRedisTemplate != null) {
            try {
                Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(fullKey, token, effectiveTtl);
                redisDegraded.set(false);
                lastRedisError = "";
                if (Boolean.TRUE.equals(acquired)) {
                    activeHeldLocks.put(normalizedKey, new LocalLease(token, expiresAt, true));
                    return token;
                }
                return null;
            } catch (RuntimeException ex) {
                redisDegraded.set(true);
                lastRedisError = sanitizeError(ex);
                log.warn("[HaClusterCoordinator] 分布式锁存储通道暂不可达，已切换本机互斥降级 lockKey={}: {}",
                        normalizedKey, lastRedisError);
            }
        }

        AtomicBoolean localAcquired = new AtomicBoolean(false);
        localFallbackLocks.compute(fullKey, (k, existing) -> {
            if (existing == null || existing.expiresAtMillis() <= now) {
                localAcquired.set(true);
                return new LocalLease(token, expiresAt, false);
            }
            return existing;
        });
        if (localAcquired.get()) {
            activeHeldLocks.put(normalizedKey, new LocalLease(token, expiresAt, false));
            return token;
        }
        return null;
    }

    /**
     * 原子释放集群级互斥租约：仅当当前存储中的令牌与 {@code lockToken} 完全匹配时才删除，防止跨副本误解锁。
     */
    public boolean releaseLock(String lockKey, String lockToken) {
        String normalizedKey = normalizeLockKey(lockKey);
        if (normalizedKey.isEmpty() || lockToken == null || lockToken.isBlank()) {
            return false;
        }
        String fullKey = LOCK_KEY_PREFIX + normalizedKey;
        boolean released = false;

        AtomicBoolean localReleased = new AtomicBoolean(false);
        localFallbackLocks.computeIfPresent(fullKey, (k, existing) -> {
            if (existing.token().equals(lockToken)) {
                localReleased.set(true);
                return null;
            }
            return existing;
        });
        if (localReleased.get()) {
            released = true;
        } else if (stringRedisTemplate != null) {
            try {
                Long res = stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(fullKey), lockToken);
                redisDegraded.set(false);
                lastRedisError = "";
                released = res != null && res > 0L;
            } catch (RuntimeException ex) {
                redisDegraded.set(true);
                lastRedisError = sanitizeError(ex);
                log.warn("[HaClusterCoordinator] 分布式锁释放通道异常 lockKey={}: {}",
                        normalizedKey, lastRedisError);
            }
        }

        if (released) {
            activeHeldLocks.computeIfPresent(normalizedKey, (k, v) -> v.token().equals(lockToken) ? null : v);
        }
        return released;
    }

    /**
     * 查询当前副本的集群协调状态，供运维健康巡检与前端状态诊断展示。
     */
    public Map<String, Object> getClusterStatus() {
        long now = System.currentTimeMillis();
        localFallbackLocks.entrySet().removeIf(e -> e.getValue().expiresAtMillis() <= now);
        activeHeldLocks.entrySet().removeIf(e -> e.getValue().expiresAtMillis() <= now);

        List<String> activeKeys = new ArrayList<>(activeHeldLocks.keySet());
        Collections.sort(activeKeys);

        String mode;
        if (stringRedisTemplate == null) {
            mode = "LOCAL_JVM_FALLBACK";
        } else if (redisDegraded.get()) {
            mode = "LOCAL_JVM_FALLBACK_DEGRADED";
        } else {
            mode = "REDIS_DISTRIBUTED";
        }

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("nodeId", nodeId);
        status.put("distributedLockMode", mode);
        status.put("redisConfigured", stringRedisTemplate != null);
        status.put("activeLocalLocks", activeKeys);
        status.put("activeLocalLockCount", activeKeys.size());
        status.put("startedAt", startedAt.toString());
        if (!lastRedisError.isEmpty()) {
            status.put("lastFallbackReason", lastRedisError);
        }
        return status;
    }

    private static Duration clampTtl(Duration ttl) {
        if (ttl == null || ttl.isZero() || ttl.isNegative()) {
            return DEFAULT_TTL;
        }
        long ms = Math.max(MIN_TTL_MS, Math.min(ttl.toMillis(), MAX_TTL_MS));
        return Duration.ofMillis(ms);
    }

    private static String normalizeLockKey(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().replaceAll("[^A-Za-z0-9:._-]", "_");
    }

    private static String sanitizeError(Throwable ex) {
        String msg = ex != null ? ex.getMessage() : null;
        if (msg == null || msg.isBlank()) {
            return ex != null ? ex.getClass().getSimpleName() : "unknown";
        }
        return msg.length() > 200 ? msg.substring(0, 200) : msg;
    }

    public static String generateDefaultNodeId() {
        String host = "node";
        try {
            String h = InetAddress.getLocalHost().getHostName();
            if (h != null && !h.isBlank()) {
                host = h.trim().replaceAll("[^A-Za-z0-9._-]", "");
            }
        } catch (Exception ignored) {
        }
        String pid = "";
        try {
            String jvmName = ManagementFactory.getRuntimeMXBean().getName();
            int at = jvmName.indexOf('@');
            if (at > 0) {
                pid = jvmName.substring(0, at);
            }
        } catch (Exception ignored) {
        }
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return pid.isEmpty() ? (host + "-" + suffix) : (host + "-" + pid + "-" + suffix);
    }
}
