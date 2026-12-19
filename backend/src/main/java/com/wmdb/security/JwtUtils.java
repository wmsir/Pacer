package com.wmdb.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Set;

/**
 * JWT 工具类
 * <p>
 * 负责基于 HMAC 算法签发、解析和校验 JWT Token。
 * 强制启动校验密钥长度与非生产硬编码禁止策略。
 * </p>
 */
@Component
public class JwtUtils {

    private static final Set<String> FORBIDDEN_PROD_SECRETS = Set.of(
            "PacerDefaultDevJwtSecretKeyMustBeAtLeast32BytesLong2026",
            "DevOnlyLocalJwtSecretKeyDoNotUseInProduction2026!!",
            "TestOnlyJwtSecretKeyAtLeast32BytesLongForUnitTests2026!"
    );

    private final Environment environment;

    @Value("${wmdb.jwt.secret:}")
    private String secretString;

    @Value("${wmdb.jwt.expiration:7200000}")
    private long expirationTime;

    @Value("${wmdb.jwt.refresh-expiration:604800000}")
    private long refreshExpirationTime = 604800000L;

    @Value("${wmdb.security.allow-dev-defaults:false}")
    private boolean allowDevDefaults;

    private SecretKey cachedSigningKey;

    public JwtUtils(Environment environment) {
        this.environment = environment;
    }

    private boolean isDevOrTestProfile() {
        if (allowDevDefaults) {
            return true;
        }
        if (environment == null) {
            return false;
        }
        for (String p : environment.getActiveProfiles()) {
            if ("dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p) || "test".equalsIgnoreCase(p)) {
                return true;
            }
        }
        return false;
    }

    @PostConstruct
    public void validateSecret() {
        String trimmed = secretString != null ? secretString.trim() : "";
        if (trimmed.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException(
                    "CRITICAL SECURITY VIOLATION: wmdb.jwt.secret (WMDB_JWT_SECRET) must be provided via environment variable and must be at least 32 bytes in length!");
        }
        if (!isDevOrTestProfile() && FORBIDDEN_PROD_SECRETS.contains(trimmed)) {
            throw new IllegalStateException(
                    "CRITICAL SECURITY VIOLATION: wmdb.jwt.secret must not use a known default/dev key in production!");
        }
        this.cachedSigningKey = Keys.hmacShaKeyFor(trimmed.getBytes(StandardCharsets.UTF_8));
    }

    private SecretKey getSigningKey() {
        if (cachedSigningKey == null) {
            validateSecret();
        }
        return cachedSigningKey;
    }

    /**
     * 生成 JWT Token（sub 必须绑定规范唯一 username）
     *
     * @param username 规范唯一用户名（作为 Subject）
     * @param realName 真实姓名
     * @return 签发的 JWT 字符串
     */
    public String generateToken(String username, String realName) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("JWT subject (username) must not be empty");
        }
        long nowMillis = System.currentTimeMillis();
        return Jwts.builder()
                .id(java.util.UUID.randomUUID().toString())
                .subject(username.trim())
                .claim("realName", realName)
                .claim("typ", "access")
                .claim("iat_ms", nowMillis)
                .issuedAt(new Date(nowMillis))
                .expiration(new Date(nowMillis + expirationTime))
                .signWith(getSigningKey())
                .compact();
    }

    /**
     * 生成刷新令牌（仅可用于 /api/v1/auth/refresh 换取新访问令牌，严禁直接访问业务接口）
     */
    public String generateRefreshToken(String username, String realName) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("JWT subject (username) must not be empty");
        }
        long nowMillis = System.currentTimeMillis();
        long ttl = refreshExpirationTime > 0 ? refreshExpirationTime : 604800000L;
        return Jwts.builder()
                .id(java.util.UUID.randomUUID().toString())
                .subject(username.trim())
                .claim("realName", realName)
                .claim("typ", "refresh")
                .claim("iat_ms", nowMillis)
                .issuedAt(new Date(nowMillis))
                .expiration(new Date(nowMillis + ttl))
                .signWith(getSigningKey())
                .compact();
    }

    public long getExpirationTime() {
        return expirationTime;
    }

    public long getRefreshExpirationTime() {
        return refreshExpirationTime > 0 ? refreshExpirationTime : 604800000L;
    }

    public Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public String extractIdCard(String token) {
        return extractAllClaims(token).getSubject();
    }

    public String extractRealName(String token) {
        return extractAllClaims(token).get("realName", String.class);
    }

    public Claims parseClaimsIfValid(String token) {
        try {
            return extractAllClaims(token);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isTokenValid(String token) {
        return parseClaimsIfValid(token) != null;
    }
}
