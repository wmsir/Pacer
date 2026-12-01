package com.wmdb.security;

import com.wmdb.utils.BoundedTtlCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

/**
 * 邮箱与手机验证码有界 TTL 统一存储服务（支持内存有界缓存 + Redis 双写校验）
 */
@Slf4j
@Component
public class VerificationCodeStore {

    private static final long CODE_TTL_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final int MAX_ENTRIES = 20_000;

    private final BoundedTtlCache<String, String> smsCache = new BoundedTtlCache<>(MAX_ENTRIES, CODE_TTL_MILLIS);
    private final BoundedTtlCache<String, String> emailCache = new BoundedTtlCache<>(MAX_ENTRIES, CODE_TTL_MILLIS);
    private final RedisTemplate<String, Object> redisTemplate;

    public VerificationCodeStore(@Autowired(required = false) RedisTemplate<String, Object> redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public void storeSmsCode(String phone, String code) {
        if (phone == null || code == null) return;
        String key = phone.trim();
        smsCache.put(key, code, CODE_TTL_MILLIS);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set("sms_code:" + key, code, 5, TimeUnit.MINUTES);
            } catch (Exception e) {
                log.debug("Redis store sms_code failed: {}", e.getMessage());
            }
        }
    }

    public void storeEmailCode(String email, String code) {
        if (email == null || code == null) return;
        String key = email.trim().toLowerCase();
        emailCache.put(key, code, CODE_TTL_MILLIS);
        if (redisTemplate != null) {
            try {
                redisTemplate.opsForValue().set("email_code:" + key, code, 5, TimeUnit.MINUTES);
            } catch (Exception e) {
                log.debug("Redis store email_code failed: {}", e.getMessage());
            }
        }
    }

    public boolean verifyAndConsumeSmsCode(String phone, String inputCode, boolean allowDevMock) {
        if (phone == null || inputCode == null || inputCode.trim().isEmpty()) {
            return false;
        }
        String key = phone.trim();
        String trimmedCode = inputCode.trim();
        if (allowDevMock && "123456".equals(trimmedCode)) {
            return true;
        }
        String cached = smsCache.get(key);
        if (cached != null && constantTimeEquals(cached, trimmedCode)) {
            smsCache.remove(key);
            deleteRedisKey("sms_code:" + key);
            return true;
        }
        if (redisTemplate != null) {
            try {
                Object redisVal = redisTemplate.opsForValue().get("sms_code:" + key);
                if (redisVal != null && constantTimeEquals(redisVal.toString(), trimmedCode)) {
                    smsCache.remove(key);
                    deleteRedisKey("sms_code:" + key);
                    return true;
                }
            } catch (Exception e) {
                log.debug("Redis read sms_code failed: {}", e.getMessage());
            }
        }
        return false;
    }

    public boolean verifyAndConsumeEmailCode(String email, String inputCode, boolean allowDevMock) {
        if (email == null || inputCode == null || inputCode.trim().isEmpty()) {
            return false;
        }
        String key = email.trim().toLowerCase();
        String trimmedCode = inputCode.trim();
        if (allowDevMock && "123456".equals(trimmedCode)) {
            return true;
        }
        String cached = emailCache.get(key);
        if (cached != null && constantTimeEquals(cached, trimmedCode)) {
            emailCache.remove(key);
            deleteRedisKey("email_code:" + key);
            return true;
        }
        if (redisTemplate != null) {
            try {
                Object redisVal = redisTemplate.opsForValue().get("email_code:" + key);
                if (redisVal != null && constantTimeEquals(redisVal.toString(), trimmedCode)) {
                    emailCache.remove(key);
                    deleteRedisKey("email_code:" + key);
                    return true;
                }
            } catch (Exception e) {
                log.debug("Redis read email_code failed: {}", e.getMessage());
            }
        }
        return false;
    }

    public void invalidateSmsCode(String phone) {
        if (phone == null || phone.trim().isEmpty()) return;
        String key = phone.trim();
        smsCache.remove(key);
        deleteRedisKey("sms_code:" + key);
    }

    public void invalidateEmailCode(String email) {
        if (email == null || email.trim().isEmpty()) return;
        String key = email.trim().toLowerCase();
        emailCache.remove(key);
        deleteRedisKey("email_code:" + key);
    }

    private void deleteRedisKey(String key) {
        if (redisTemplate == null) return;
        try {
            redisTemplate.delete(key);
        } catch (Exception ignored) {
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }
}
