package com.wmdb.security;

import com.wmdb.config.TenantContextHolder;
import com.wmdb.service.OpenApiKeyService;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/**
 * OpenAPI 强签名鉴权拦截器（B17 / S5）
 * <p>
 * 1. 优先从数据库管理的 OpenApiKeyService 查找（支持在线创建、轮换、吊销、权限范围、IP/CIDR 白名单与有效期），
 *    同时向后兼容配置文件 wmdb.openapi.clients.*；
 * 2. 对规范载荷 (METHOD\nPATH\nQUERY\nTIMESTAMP\nNONCE[\nBODY_SHA256]) 计算 HMAC-SHA256；
 *    带请求体的写接口强制要求 X-Content-SHA256 并纳入签名；
 * 3. 校验 5 分钟时间窗 + Redis 分布式 Nonce 防重放（无 Redis 时自动降级有界本地 TTL 缓存）；
 * 4. 校验端点所需 Scope 与来源 IP 白名单，通过后绑定租户与主体至请求上下文。
 * </p>
 */
@Slf4j
@Component
public class OpenApiInterceptor implements HandlerInterceptor {

    public static final String ATTR_CLIENT_KEY = "OPENAPI_CLIENT_KEY";
    public static final String ATTR_TENANT_ID = "OPENAPI_TENANT_ID";
    public static final String ATTR_PRINCIPAL = "OPENAPI_PRINCIPAL";
    public static final String ATTR_SCOPES = "OPENAPI_SCOPES";
    /** 已纳入签名的请求体 SHA-256（小写十六进制）；请求未带 X-Content-SHA256 时为空 */
    public static final String ATTR_BODY_SHA256 = "OPENAPI_BODY_SHA256";

    private static final long MAX_CLOCK_SKEW_MILLIS = 5L * 60 * 1000;
    private static final long NONCE_TTL_MILLIS = 6L * 60 * 1000;
    private static final int MAX_NONCE_CACHE_SIZE = 50_000;

    private final OpenApiProperties openApiProperties;
    private final OpenApiKeyService openApiKeyService;
    private final StringRedisTemplate stringRedisTemplate;
    private final BoundedTtlCache<String, Boolean> nonceReplayCache =
            new BoundedTtlCache<>(MAX_NONCE_CACHE_SIZE, NONCE_TTL_MILLIS);

    public OpenApiInterceptor(OpenApiProperties openApiProperties) {
        this(openApiProperties, null, null);
    }

    @Autowired
    public OpenApiInterceptor(OpenApiProperties openApiProperties,
                              @Autowired(required = false) OpenApiKeyService openApiKeyService,
                              @Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this.openApiProperties = openApiProperties;
        this.openApiKeyService = openApiKeyService;
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String accessKey = request.getHeader("X-Access-Key");
        String signature = request.getHeader("X-Signature");
        String timestamp = request.getHeader("X-Timestamp");
        String nonce = request.getHeader("X-Nonce");
        String bodyHash = request.getHeader("X-Content-SHA256");

        if (isBlank(accessKey) || isBlank(signature) || isBlank(timestamp) || isBlank(nonce)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220",
                    "OpenAPI 缺少认证信息（需提供 X-Access-Key、X-Signature、X-Timestamp、X-Nonce）");
            return false;
        }

        String trimmedAk = accessKey.trim();
        String trimmedNonce = nonce.trim();
        if (trimmedNonce.length() < 8 || trimmedNonce.length() > 128) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "OpenAPI Nonce 格式非法");
            return false;
        }

        String normalizedBodyHash = null;
        if (!isBlank(bodyHash)) {
            normalizedBodyHash = bodyHash.trim().toLowerCase(Locale.ROOT);
            if (!normalizedBodyHash.matches("[0-9a-f]{64}")) {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220",
                        "OpenAPI X-Content-SHA256 格式非法（需 64 位十六进制）");
                return false;
            }
        }

        long reqTime;
        try {
            reqTime = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "OpenAPI 时间戳格式非法");
            return false;
        }

        if (Math.abs(System.currentTimeMillis() - reqTime) > MAX_CLOCK_SKEW_MILLIS) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "OpenAPI 请求已过期（超过 5 分钟时间窗）");
            return false;
        }

        OpenApiKeyService.ResolvedClient client = resolveClient(trimmedAk);
        if (client == null || isBlank(client.getSecretKey())) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "无效、已吊销或已过期的 OpenAPI AccessKey");
            return false;
        }

        // 1. 来源 IP 白名单校验
        String clientIp = request.getRemoteAddr();
        if (!OpenApiKeyService.isIpAllowed(clientIp, client.getIpWhitelist())) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "A0301",
                    "OpenAPI 来源 IP（" + clientIp + "）不在该密钥允许的白名单范围内");
            return false;
        }

        // 2. 写请求体摘要强制校验（数据库托管密钥或携带非空请求体的写请求必须传 X-Content-SHA256）
        String methodUpper = request.getMethod() != null ? request.getMethod().toUpperCase(Locale.ROOT) : "GET";
        boolean isWriteMethod = "POST".equals(methodUpper) || "PUT".equals(methodUpper) || "PATCH".equals(methodUpper);
        if (isWriteMethod && normalizedBodyHash == null
                && (client.isDbManaged() || request.getContentLengthLong() > 0)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220",
                    "OpenAPI 写接口必须提供 X-Content-SHA256 请求体摘要并纳入签名");
            return false;
        }

        // 3. 端点权限范围 Scope 校验
        String requiredScope = resolveRequiredScope(methodUpper, request.getRequestURI());
        if (requiredScope != null && client.getScopes() != null && !client.getScopes().contains(requiredScope)) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "A0301",
                    "当前 OpenAPI 密钥缺少所需权限范围: " + requiredScope);
            return false;
        }

        // 4. HMAC-SHA256 签名核验
        String canonicalPayload = buildCanonicalPayload(
                request.getMethod(),
                request.getRequestURI(),
                request.getQueryString(),
                timestamp.trim(),
                trimmedNonce,
                normalizedBodyHash
        );
        String expectedSign = hmacSha256Hex(client.getSecretKey().trim(), canonicalPayload);

        byte[] expectedBytes = expectedSign.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = signature.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "OpenAPI 签名验证失败");
            return false;
        }

        // 5. 防重放校验（优先使用 Redis 分布式 SETNX 实现多节点防重放，降级到本地有界 TTL 缓存）
        String replayKey = trimmedAk + ":" + trimmedNonce;
        if (!registerNonceIfAbsent(replayKey)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "A0220", "OpenAPI 检测到重放请求 (Nonce 已使用)");
            return false;
        }

        String tenantId = !isBlank(client.getTenantId()) ? client.getTenantId().trim() : "1";
        String principal = !isBlank(client.getPrincipal()) ? client.getPrincipal().trim() : trimmedAk;

        request.setAttribute(ATTR_CLIENT_KEY, trimmedAk);
        request.setAttribute(ATTR_TENANT_ID, tenantId);
        request.setAttribute(ATTR_PRINCIPAL, principal);
        request.setAttribute(ATTR_SCOPES, client.getScopes());
        if (normalizedBodyHash != null) {
            request.setAttribute(ATTR_BODY_SHA256, normalizedBodyHash);
        }
        TenantContextHolder.setTenantId(tenantId);

        if (client.isDbManaged() && openApiKeyService != null && client.getId() != null) {
            openApiKeyService.touchLastUsed(client.getId());
        }
        return true;
    }

    private OpenApiKeyService.ResolvedClient resolveClient(String accessKey) {
        if (openApiKeyService != null) {
            OpenApiKeyService.ResolvedClient dbClient = openApiKeyService.findActiveClient(accessKey);
            if (dbClient != null) {
                return dbClient;
            }
        }
        OpenApiProperties.ClientConfig cfg = openApiProperties != null && openApiProperties.getClients() != null
                ? openApiProperties.getClients().get(accessKey)
                : null;
        if (cfg == null || !cfg.isEnabled() || isBlank(cfg.getSecretKey())) {
            return null;
        }
        return OpenApiKeyService.ResolvedClient.builder()
                .accessKey(accessKey)
                .secretKey(cfg.getSecretKey())
                .tenantId(cfg.getTenantId())
                .principal(cfg.getPrincipal())
                .scopes(OpenApiKeyService.parseScopes(cfg.getScopes()))
                .ipWhitelist(cfg.getIpWhitelist())
                .dbManaged(false)
                .build();
    }

    private boolean registerNonceIfAbsent(String replayKey) {
        if (stringRedisTemplate != null) {
            try {
                Boolean ok = stringRedisTemplate.opsForValue()
                        .setIfAbsent("pacer:openapi:nonce:" + replayKey, "1", Duration.ofMillis(NONCE_TTL_MILLIS));
                if (ok != null) {
                    return ok;
                }
            } catch (Exception e) {
                log.debug("[OpenAPI] Redis 防重放写入不可用，回退本地缓存: {}", e.getMessage());
            }
        }
        return nonceReplayCache.putIfAbsent(replayKey, Boolean.TRUE, NONCE_TTL_MILLIS);
    }

    public static String resolveRequiredScope(String method, String uri) {
        if (uri == null) return null;
        String lower = uri.toLowerCase(Locale.ROOT);
        if (lower.startsWith("/api/v1/openapi/instances")) {
            return "instances:read";
        }
        if (lower.startsWith("/api/v1/openapi/tickets") || lower.startsWith("/api/v1/openapi/ticket/")) {
            return "GET".equalsIgnoreCase(method) ? "tickets:read" : "tickets:write";
        }
        return null;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        TenantContextHolder.clear();
    }

    public static String buildCanonicalPayload(String method, String path, String query, String timestamp, String nonce) {
        return buildCanonicalPayload(method, path, query, timestamp, nonce, null);
    }

    public static String buildCanonicalPayload(String method, String path, String query, String timestamp, String nonce,
                                               String bodySha256) {
        String m = method != null ? method.trim().toUpperCase(Locale.ROOT) : "GET";
        String p = path != null ? path.trim() : "";
        String q = query != null ? query : "";
        String base = m + "\n" + p + "\n" + q + "\n" + timestamp + "\n" + nonce;
        return bodySha256 == null || bodySha256.isEmpty() ? base : base + "\n" + bodySha256;
    }

    public static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data != null ? data : new byte[0]);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 computation failed", e);
        }
    }

    public static String hmacSha256Hex(String secretKey, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", e);
        }
    }

    private static void writeError(HttpServletResponse response, int httpStatus, String code, String message) throws Exception {
        response.setStatus(httpStatus);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\", \"message\":\"" + message.replace("\"", "'") + "\"}");
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
