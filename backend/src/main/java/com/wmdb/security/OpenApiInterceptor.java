package com.wmdb.security;

import com.wmdb.config.TenantContextHolder;
import com.wmdb.utils.BoundedTtlCache;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * OpenAPI 强签名鉴权拦截器
 * <p>
 * 1. 从配置映射 (wmdb.openapi.clients.*) 查找已授权客户端 AK -> SK 与租户，未知 Key 一律拒绝；
 * 2. 对规范载荷 (METHOD\nPATH\nQUERY\nTIMESTAMP\nNONCE) 计算 HMAC-SHA256；
 *    带请求体的接口另需 X-Content-SHA256（请求体的 SHA-256 十六进制），此时规范载荷末尾追加 "\n" + 该值，
 *    控制器再核对它与实际请求体一致，保证请求体不能被篡改；
 * 3. 校验 5 分钟时间窗口 + 有界 TTL Nonce 防重放缓存；
 * 4. 使用 MessageDigest.isEqual 恒定时间比对签名，并将客户端租户与主体绑定至请求上下文。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class OpenApiInterceptor implements HandlerInterceptor {

    public static final String ATTR_CLIENT_KEY = "OPENAPI_CLIENT_KEY";
    public static final String ATTR_TENANT_ID = "OPENAPI_TENANT_ID";
    public static final String ATTR_PRINCIPAL = "OPENAPI_PRINCIPAL";
    /** 已纳入签名的请求体 SHA-256（小写十六进制）；请求未带 X-Content-SHA256 时为空 */
    public static final String ATTR_BODY_SHA256 = "OPENAPI_BODY_SHA256";

    private static final long MAX_CLOCK_SKEW_MILLIS = 5L * 60 * 1000;
    private static final long NONCE_TTL_MILLIS = 6L * 60 * 1000;
    private static final int MAX_NONCE_CACHE_SIZE = 50_000;

    private final OpenApiProperties openApiProperties;
    private final BoundedTtlCache<String, Boolean> nonceReplayCache =
            new BoundedTtlCache<>(MAX_NONCE_CACHE_SIZE, NONCE_TTL_MILLIS);

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String accessKey = request.getHeader("X-Access-Key");
        String signature = request.getHeader("X-Signature");
        String timestamp = request.getHeader("X-Timestamp");
        String nonce = request.getHeader("X-Nonce");
        String bodyHash = request.getHeader("X-Content-SHA256");

        if (isBlank(accessKey) || isBlank(signature) || isBlank(timestamp) || isBlank(nonce)) {
            writeUnauthorized(response, "OpenAPI 缺少认证信息（需提供 X-Access-Key、X-Signature、X-Timestamp、X-Nonce）");
            return false;
        }

        String trimmedAk = accessKey.trim();
        String trimmedNonce = nonce.trim();
        if (trimmedNonce.length() < 8 || trimmedNonce.length() > 128) {
            writeUnauthorized(response, "OpenAPI Nonce 格式非法");
            return false;
        }

        String normalizedBodyHash = null;
        if (!isBlank(bodyHash)) {
            normalizedBodyHash = bodyHash.trim().toLowerCase(Locale.ROOT);
            if (!normalizedBodyHash.matches("[0-9a-f]{64}")) {
                writeUnauthorized(response, "OpenAPI X-Content-SHA256 格式非法（需 64 位十六进制）");
                return false;
            }
        }

        long reqTime;
        try {
            reqTime = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            writeUnauthorized(response, "OpenAPI 时间戳格式非法");
            return false;
        }

        if (Math.abs(System.currentTimeMillis() - reqTime) > MAX_CLOCK_SKEW_MILLIS) {
            writeUnauthorized(response, "OpenAPI 请求已过期（超过 5 分钟时间窗）");
            return false;
        }

        OpenApiProperties.ClientConfig client = openApiProperties != null && openApiProperties.getClients() != null
                ? openApiProperties.getClients().get(trimmedAk)
                : null;
        if (client == null || !client.isEnabled() || isBlank(client.getSecretKey())) {
            writeUnauthorized(response, "无效或未授权的 OpenAPI AccessKey");
            return false;
        }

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
            writeUnauthorized(response, "OpenAPI 签名验证失败");
            return false;
        }

        // 防重放校验（仅在签名合法后登记 Nonce，防止未认证刷满缓存）
        String replayKey = trimmedAk + ":" + trimmedNonce;
        if (!nonceReplayCache.putIfAbsent(replayKey, Boolean.TRUE, NONCE_TTL_MILLIS)) {
            writeUnauthorized(response, "OpenAPI 检测到重放请求 (Nonce 已使用)");
            return false;
        }

        String tenantId = !isBlank(client.getTenantId()) ? client.getTenantId().trim() : "1";
        String principal = !isBlank(client.getPrincipal()) ? client.getPrincipal().trim() : trimmedAk;

        request.setAttribute(ATTR_CLIENT_KEY, trimmedAk);
        request.setAttribute(ATTR_TENANT_ID, tenantId);
        request.setAttribute(ATTR_PRINCIPAL, principal);
        if (normalizedBodyHash != null) {
            request.setAttribute(ATTR_BODY_SHA256, normalizedBodyHash);
        }
        TenantContextHolder.setTenantId(tenantId);
        return true;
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

    private static void writeUnauthorized(HttpServletResponse response, String message) throws Exception {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"A0220\", \"message\":\"" + message + "\"}");
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
