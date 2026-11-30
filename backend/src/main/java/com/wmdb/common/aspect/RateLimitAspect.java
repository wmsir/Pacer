package com.wmdb.common.aspect;

import com.wmdb.common.annotation.RateLimit;
import com.wmdb.exception.BusinessException;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * API 速率限制切面
 * <p>
 * 优先使用 Redis Lua 原子计数限流；当 Redis 不可用时自动降级为有界 TTL 内存计数器，
 * 避免纯 fail-open 放行导致暴力破解与 DoS 风险。
 * </p>
 */
@Slf4j
@Aspect
@Component
public class RateLimitAspect {

    private static final String LUA_SCRIPT =
            "local key = KEYS[1] " +
            "local limit = tonumber(ARGV[1]) " +
            "local expire_time = tonumber(ARGV[2]) " +
            "local current = tonumber(redis.call('get', key) or '0') " +
            "if current + 1 > limit then " +
            "  return 0 " +
            "else " +
            "  redis.call('incr', key) " +
            "  if current == 0 then " +
            "    redis.call('expire', key, expire_time) " +
            "  end " +
            "  return 1 " +
            "end";

    private static final DefaultRedisScript<Long> REDIS_SCRIPT = new DefaultRedisScript<>(LUA_SCRIPT, Long.class);

    private static final class WindowCounter {
        final long windowEndMillis;
        final AtomicInteger count = new AtomicInteger(0);

        WindowCounter(long windowEndMillis) {
            this.windowEndMillis = windowEndMillis;
        }
    }

    private final RedisTemplate<String, Object> redisTemplate;
    private final BoundedTtlCache<String, WindowCounter> localFallbackCache =
            new BoundedTtlCache<>(50_000, 120_000L);

    public RateLimitAspect(@Autowired(required = false) RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Around("@annotation(rateLimit)")
    public Object around(ProceedingJoinPoint joinPoint, RateLimit rateLimit) throws Throwable {
        ServletRequestAttributes attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        String ip = (attrs != null && attrs.getRequest() != null) ? attrs.getRequest().getRemoteAddr() : "unknown";

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String subject = (auth != null && auth.isAuthenticated() && auth.getPrincipal() != null
                && !"anonymousUser".equals(auth.getPrincipal()))
                ? String.valueOf(auth.getPrincipal()).trim()
                : "";

        MethodSignature signature = (MethodSignature) joinPoint.getSignature();
        String methodName = signature.getDeclaringTypeName() + "." + signature.getName();
        String key = "rate_limit:" + methodName + ":" + ip + (subject.isEmpty() ? "" : (":" + subject));

        long limitTimeSec = Math.max(1L, rateLimit.time());
        int limitCount = Math.max(1, rateLimit.count());

        boolean checkedByRedis = false;
        if (redisTemplate != null) {
            try {
                Long result = redisTemplate.execute(REDIS_SCRIPT, Collections.singletonList(key), limitCount, limitTimeSec);
                checkedByRedis = true;
                if (result == null || result == 0L) {
                    throw new BusinessException("A0429", "操作过于频繁，请稍后再试！");
                }
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                log.debug("Redis rate limit unavailable, degrading safely to bounded in-memory limiter: {}", e.getMessage());
            }
        }

        if (!checkedByRedis) {
            checkLocalRateLimit(key, limitCount, limitTimeSec * 1000L);
        }

        return joinPoint.proceed();
    }

    private void checkLocalRateLimit(String key, int limitCount, long windowMillis) {
        long now = System.currentTimeMillis();
        WindowCounter counter;
        synchronized (localFallbackCache) {
            counter = localFallbackCache.get(key);
            if (counter == null || now > counter.windowEndMillis) {
                counter = new WindowCounter(now + windowMillis);
                localFallbackCache.put(key, counter, windowMillis);
            }
        }
        if (counter.count.incrementAndGet() > limitCount) {
            throw new BusinessException("A0429", "操作过于频繁，请稍后再试！");
        }
    }
}
