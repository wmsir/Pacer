package com.wmdb.security;

import com.wmdb.model.SysUser;
import com.wmdb.utils.BoundedTtlCache;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * JWT 黑名单与会话吊销服务（有界 TTL 缓存 + Redis 持久化）
 * <p>
 * 支持单个已验签 Token / jti 按剩余过期时间入黑名单，以及按用户维度记录全局吊销时间戳，
 * 使用 BoundedTtlCache 防止内存无限增长 (OOM)。
 * </p>
 */
@Slf4j
@Service
public class JwtBlacklistService {

    private static final long MIN_MAX_BLACKLIST_TTL_MILLIS = 7L * 24 * 3600 * 1000;
    private static final long MIN_BLACKLIST_TTL_MILLIS = 60L * 1000;
    private static final int MAX_BLACKLIST_ENTRIES = 50_000;
    private static final int MAX_USER_REVOCATION_ENTRIES = 20_000;

    private static final String REDIS_BLACKLIST_PREFIX = "jwt_blacklist:";
    private static final String REDIS_USER_REVOKED_PREFIX = "jwt_revoked_before:";
    private static final String REDIS_LOGIN_TOKEN_PREFIX = "login_token:";
    private static final String REDIS_AUTH_SSO_PREFIX = "auth:sso:";

    private final long maxBlacklistTtlMillis;
    private final BoundedTtlCache<String, Long> blacklist;
    private final BoundedTtlCache<String, Long> userRevokedBefore;
    private final StringRedisTemplate stringRedisTemplate;

    public JwtBlacklistService() {
        this(null, MIN_MAX_BLACKLIST_TTL_MILLIS);
    }

    public JwtBlacklistService(StringRedisTemplate stringRedisTemplate) {
        this(stringRedisTemplate, MIN_MAX_BLACKLIST_TTL_MILLIS);
    }

    @Autowired
    public JwtBlacklistService(
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate,
            @Value("${wmdb.jwt.expiration:7200000}") long configuredExpirationMillis) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.maxBlacklistTtlMillis = Math.max(configuredExpirationMillis, MIN_MAX_BLACKLIST_TTL_MILLIS);
        this.blacklist = new BoundedTtlCache<>(MAX_BLACKLIST_ENTRIES, this.maxBlacklistTtlMillis);
        this.userRevokedBefore = new BoundedTtlCache<>(MAX_USER_REVOCATION_ENTRIES, this.maxBlacklistTtlMillis);
    }

    public long getMaxBlacklistTtlMillis() {
        return maxBlacklistTtlMillis;
    }

    public void addToBlacklist(String token) {
        addToBlacklist(token, null);
    }

    public void addToBlacklist(String token, Date expiresAt) {
        if (token == null || token.trim().isEmpty()) {
            return;
        }
        addRawKeyToBlacklist(sha256Hex(token.trim()), expiresAt);
    }

    public void blacklistJti(String jti, Date expiresAt) {
        if (jti == null || jti.trim().isEmpty()) {
            return;
        }
        addRawKeyToBlacklist(sha256Hex("jti:" + jti.trim()), expiresAt);
    }

    public boolean isBlacklisted(String token) {
        if (token == null || token.trim().isEmpty()) {
            return false;
        }
        return isKeyBlacklisted(sha256Hex(token.trim()));
    }

    public boolean isJtiBlacklisted(String jti) {
        if (jti == null || jti.trim().isEmpty()) {
            return false;
        }
        return isKeyBlacklisted(sha256Hex("jti:" + jti.trim()));
    }

    public void revokeUserTokens(SysUser user) {
        if (user == null) {
            return;
        }
        Set<String> identifiers = collectUserIdentifiers(user);
        revokeUserTokens(identifiers);
        for (String id : identifiers) {
            revokeLoginTokenRedis(id);
        }
    }

    public void revokeUserTokens(Collection<String> identifiers) {
        if (identifiers == null || identifiers.isEmpty()) {
            return;
        }
        long revokedAtMillis = System.currentTimeMillis();
        for (String raw : identifiers) {
            if (raw == null) continue;
            String normalized = raw.trim();
            if (normalized.isEmpty()) continue;
            String keyHash = sha256Hex("uid:" + normalized);
            userRevokedBefore.merge(keyHash, revokedAtMillis, maxBlacklistTtlMillis, Math::max);
            if (stringRedisTemplate != null) {
                try {
                    stringRedisTemplate.opsForValue().set(
                            REDIS_USER_REVOKED_PREFIX + keyHash,
                            String.valueOf(revokedAtMillis),
                            maxBlacklistTtlMillis,
                            TimeUnit.MILLISECONDS
                    );
                } catch (Exception ex) {
                    log.debug("Failed to persist user token revocation in Redis: {}", ex.getMessage());
                }
            }
        }
    }

    public boolean isUserTokenRevoked(Collection<String> identifiers, Date issuedAt, Long issuedAtMillisClaim) {
        if (identifiers == null || identifiers.isEmpty()) {
            return false;
        }
        Long tokenIssuedAtMs = null;
        if (issuedAtMillisClaim != null && issuedAtMillisClaim > 0L) {
            tokenIssuedAtMs = issuedAtMillisClaim;
        } else if (issuedAt != null) {
            tokenIssuedAtMs = issuedAt.getTime();
        }

        for (String raw : identifiers) {
            if (raw == null) continue;
            String normalized = raw.trim();
            if (normalized.isEmpty()) continue;
            String keyHash = sha256Hex("uid:" + normalized);
            Long revokedAtMs = userRevokedBefore.get(keyHash);
            if (stringRedisTemplate != null) {
                try {
                    String redisVal = stringRedisTemplate.opsForValue().get(REDIS_USER_REVOKED_PREFIX + keyHash);
                    if (redisVal != null && !redisVal.isEmpty()) {
                        long redisTs = Long.parseLong(redisVal);
                        revokedAtMs = (revokedAtMs == null) ? redisTs : Math.max(revokedAtMs, redisTs);
                        userRevokedBefore.merge(keyHash, redisTs, maxBlacklistTtlMillis, Math::max);
                    }
                } catch (Exception ex) {
                    log.debug("Failed to read user token revocation from Redis: {}", ex.getMessage());
                }
            }
            if (revokedAtMs != null) {
                if (tokenIssuedAtMs == null || tokenIssuedAtMs <= revokedAtMs) {
                    return true;
                }
            }
        }
        return false;
    }

    public void revokeSsoSessionRedis(String sid) {
        if (stringRedisTemplate == null || sid == null || sid.trim().isEmpty()) {
            return;
        }
        try {
            stringRedisTemplate.delete(REDIS_AUTH_SSO_PREFIX + sid.trim());
        } catch (Exception ex) {
            log.debug("Failed to delete auth:sso session from Redis: {}", ex.getMessage());
        }
    }

    public void revokeLoginTokenRedis(String identifier) {
        if (stringRedisTemplate == null || identifier == null || identifier.trim().isEmpty()) {
            return;
        }
        try {
            stringRedisTemplate.delete(REDIS_LOGIN_TOKEN_PREFIX + identifier.trim());
        } catch (Exception ex) {
            log.debug("Failed to delete login_token from Redis: {}", ex.getMessage());
        }
    }

    public static Set<String> collectUserIdentifiers(SysUser user) {
        Set<String> ids = new LinkedHashSet<>();
        if (user == null) {
            return ids;
        }
        if (user.getId() != null) {
            ids.add(String.valueOf(user.getId()));
        }
        addIfNonBlank(ids, user.getUsername());
        if (user.getIdCard() != null && !user.getIdCard().trim().isEmpty() && !"0".equals(user.getIdCard().trim())) {
            ids.add(user.getIdCard().trim());
        }
        addIfNonBlank(ids, user.getPhone());
        addIfNonBlank(ids, user.getEmail());
        return ids;
    }

    private static void addIfNonBlank(Set<String> target, String value) {
        if (value != null && !value.trim().isEmpty()) {
            target.add(value.trim());
        }
    }

    private void addRawKeyToBlacklist(String keyHash, Date expiresAt) {
        long now = System.currentTimeMillis();
        long ttlMillis = maxBlacklistTtlMillis;
        if (expiresAt != null) {
            long remaining = expiresAt.getTime() - now;
            if (remaining <= 0) {
                return; // 已过期令牌无需入黑名单
            }
            ttlMillis = Math.min(Math.max(remaining, MIN_BLACKLIST_TTL_MILLIS), maxBlacklistTtlMillis);
        }
        long expireAtMillis = now + ttlMillis;
        blacklist.merge(keyHash, expireAtMillis, ttlMillis, Math::max);

        if (stringRedisTemplate != null) {
            try {
                stringRedisTemplate.opsForValue().set(
                        REDIS_BLACKLIST_PREFIX + keyHash,
                        "1",
                        ttlMillis,
                        TimeUnit.MILLISECONDS
                );
            } catch (Exception ex) {
                log.debug("Failed to store token blacklist entry in Redis: {}", ex.getMessage());
            }
        }
    }

    private boolean isKeyBlacklisted(String keyHash) {
        Long expireAt = blacklist.get(keyHash);
        if (expireAt != null && System.currentTimeMillis() <= expireAt) {
            return true;
        }
        if (stringRedisTemplate != null) {
            try {
                Boolean exists = stringRedisTemplate.hasKey(REDIS_BLACKLIST_PREFIX + keyHash);
                if (Boolean.TRUE.equals(exists)) {
                    return true;
                }
            } catch (Exception ex) {
                log.debug("Failed to check token blacklist entry in Redis: {}", ex.getMessage());
            }
        }
        return false;
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
