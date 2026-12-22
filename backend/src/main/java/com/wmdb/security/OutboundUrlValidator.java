package com.wmdb.security;

import com.wmdb.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.Locale;

/**
 * 统一出口 HTTP(S) URL SSRF 防护校验器
 * <p>
 * 默认仅放行 https:// 公网地址，解析 DNS 并拦截回环、RFC1918 私有网段、
 * 链路本地/云元数据 (169.254.0.0/16)、0.0.0.0/8、CGNAT、IPv6 ULA 与多播地址，
 * 同时禁止自动跟随重定向。
 * </p>
 */
@Component
public class OutboundUrlValidator {

    @Value("${wmdb.security.allow-http-outbound:false}")
    private boolean allowHttpOutbound;

    @Value("${wmdb.ai.allow-local-ollama:false}")
    private boolean allowLocalOllama;

    @Value("${wmdb.ai.private-endpoint-only:false}")
    private boolean aiPrivateEndpointOnly;

    @Value("${wmdb.ai.allowed-private-hosts:}")
    private String aiAllowedPrivateHosts;

    public OutboundUrlValidator() {
    }

    public OutboundUrlValidator(boolean allowHttpOutbound, boolean allowLocalOllama) {
        this.allowHttpOutbound = allowHttpOutbound;
        this.allowLocalOllama = allowLocalOllama;
    }

    public OutboundUrlValidator(boolean allowHttpOutbound, boolean allowLocalOllama,
                                boolean aiPrivateEndpointOnly, String aiAllowedPrivateHosts) {
        this.allowHttpOutbound = allowHttpOutbound;
        this.allowLocalOllama = allowLocalOllama;
        this.aiPrivateEndpointOnly = aiPrivateEndpointOnly;
        this.aiAllowedPrivateHosts = aiAllowedPrivateHosts;
    }

    /**
     * 校验普通通知/Webhook 出口 URL，不合法则抛出 BusinessException
     */
    public void validateOrThrow(String rawUrl) {
        String err = validate(rawUrl, false);
        if (err != null) {
            throw new BusinessException("A0403", "出口地址安全校验拦截：" + err);
        }
    }

    /**
     * 校验 AI 大模型端点 URL（支持本地 Ollama 显式白名单及 P1 企业“仅允许内网私有化模型端点”合规锁）
     */
    public String validateLlmEndpoint(String rawUrl, String providerId) {
        boolean ollamaAllowed = allowLocalOllama && "ollama".equalsIgnoreCase(providerId);
        if (aiPrivateEndpointOnly) {
            return validatePrivateLlmEndpointOnly(rawUrl, ollamaAllowed);
        }
        if (isExplicitlyAllowedPrivateHost(rawUrl)) {
            return validateHostAllowlistedEndpoint(rawUrl);
        }
        return validate(rawUrl, ollamaAllowed);
    }

    private String validatePrivateLlmEndpointOnly(String rawUrl, boolean ollamaAllowed) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return "目标 AI 端点 URL 不能为空";
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 2048 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            return "目标 URL 格式非法或长度超限";
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            return "目标 URL 语法非法";
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
            return "仅允许 http/https 协议的内网私有化 AI 端点";
        }
        if ("http".equalsIgnoreCase(scheme) && !allowHttpOutbound && !ollamaAllowed && !isExplicitlyAllowedPrivateHost(trimmed)) {
            return "私有化模型端点请使用 https:// 或将其主机显式加入 wmdb.ai.allowed-private-hosts 白名单";
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
            return "URL 禁止包含内嵌认证信息 (userinfo)";
        }
        String host = extractNormalizedHost(uri);
        if (host == null) {
            return "URL 缺少有效主机名";
        }
        if (isHostInAllowedPrivateList(host)) {
            return null;
        }
        if (ollamaAllowed && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)) && uri.getPort() == 11434) {
            return null;
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses == null || addresses.length == 0) {
                return "无法解析私有模型主机地址";
            }
            for (InetAddress addr : addresses) {
                if (!isEnterprisePrivateIp(addr)) {
                    return "企业合规锁（wmdb.ai.private-endpoint-only=true）已阻断公网大模型出境访问 [" + host + "]，仅允许内网私有化模型端点或白名单主机";
                }
            }
            return null;
        } catch (Exception e) {
            return "无法解析目标私有模型主机域名";
        }
    }

    private String validateHostAllowlistedEndpoint(String rawUrl) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null || (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))) {
                return "仅允许 http/https 协议";
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
                return "URL 禁止包含内嵌认证信息 (userinfo)";
            }
            return null;
        } catch (Exception e) {
            return "目标 URL 语法非法";
        }
    }

    private boolean isExplicitlyAllowedPrivateHost(String rawUrl) {
        if (rawUrl == null || aiAllowedPrivateHosts == null || aiAllowedPrivateHosts.isBlank()) {
            return false;
        }
        try {
            String host = extractNormalizedHost(URI.create(rawUrl.trim()));
            return host != null && isHostInAllowedPrivateList(host);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isHostInAllowedPrivateList(String host) {
        if (host == null || aiAllowedPrivateHosts == null || aiAllowedPrivateHosts.isBlank()) {
            return false;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        for (String item : aiAllowedPrivateHosts.split("[,;\\s]+")) {
            String cand = item.trim().toLowerCase(Locale.ROOT);
            if (cand.isEmpty()) continue;
            if (cand.equals(lowerHost)) {
                return true;
            }
            if (cand.startsWith("*.") && lowerHost.endsWith(cand.substring(1)) && lowerHost.length() > cand.length() - 1) {
                return true;
            }
        }
        return false;
    }

    private static String extractNormalizedHost(URI uri) {
        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) return null;
        host = host.trim();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isEnterprisePrivateIp(InetAddress addr) {
        if (addr == null || addr.isLinkLocalAddress() || addr.isMulticastAddress() || addr.isAnyLocalAddress()) {
            return false;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet4Address && bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // RFC1918 私有网段：10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16（排除 169.254 云元数据与 127 回环）
            if (b0 == 10) return true;
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
            if (b0 == 192 && b1 == 168) return true;
        } else if (addr instanceof Inet6Address && bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            // IPv6 ULA fc00::/7
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    public String validate(String rawUrl, boolean allowExplicitLocalOllama) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            return "目标 URL 不能为空";
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 2048 || trimmed.indexOf('\r') >= 0 || trimmed.indexOf('\n') >= 0) {
            return "目标 URL 格式非法或长度超限";
        }

        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            return "目标 URL 语法非法";
        }

        String scheme = uri.getScheme();
        if (scheme == null) {
            return "缺少协议头";
        }
        String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"https".equals(lowerScheme)) {
            if ("http".equals(lowerScheme) && (allowHttpOutbound || allowExplicitLocalOllama)) {
                // Only allowed when explicitly enabled
            } else {
                return "仅允许 https:// 协议的出口地址";
            }
        }

        if (uri.getUserInfo() != null && !uri.getUserInfo().isEmpty()) {
            return "URL 禁止包含内嵌认证信息 (userinfo)";
        }

        String host = uri.getHost();
        if (host == null || host.trim().isEmpty()) {
            return "URL 缺少有效主机名";
        }
        host = host.trim();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }

        if (allowExplicitLocalOllama
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host))
                && uri.getPort() == 11434) {
            return null;
        }

        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("localhost".equals(lowerHost) || lowerHost.endsWith(".localhost") || lowerHost.endsWith(".local")) {
            return "禁止访问本地或内网保留域名";
        }

        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (Exception e) {
            return "无法解析目标主机域名";
        }
        if (addresses == null || addresses.length == 0) {
            return "目标主机无有效 IP 解析记录";
        }

        for (InetAddress addr : addresses) {
            if (isBlockedAddress(addr)) {
                return "禁止访问回环、内网私有网段、云元数据或保留 IP 地址";
            }
        }
        return null;
    }

    public static boolean isBlockedAddress(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (addr instanceof Inet4Address && bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 0.0.0.0/8
            if (b0 == 0) return true;
            // 10.0.0.0/8
            if (b0 == 10) return true;
            // 100.64.0.0/10 (CGNAT / Shared Address Space)
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) return true;
            // 127.0.0.0/8
            if (b0 == 127) return true;
            // 169.254.0.0/16 (Link-local / Cloud metadata)
            if (b0 == 169 && b1 == 254) return true;
            // 172.16.0.0/12
            if (b0 == 172 && (b1 >= 16 && b1 <= 31)) return true;
            // 192.168.0.0/16
            if (b0 == 192 && b1 == 168) return true;
            // 192.0.0.0/24, 198.18.0.0/15, 224.0.0.0/4, 240.0.0.0/4
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
            if (b0 >= 224) return true;
        } else if (addr instanceof Inet6Address && bytes.length == 16) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // Unique Local Address fc00::/7
            if ((b0 & 0xFE) == 0xFC) return true;
            // Link-local fe80::/10
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return true;
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            boolean ipv4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    ipv4Mapped = false;
                    break;
                }
            }
            if (ipv4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                try {
                    InetAddress v4 = InetAddress.getByAddress(new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]});
                    return isBlockedAddress(v4);
                } catch (Exception ignored) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 禁用重定向的 SimpleClientHttpRequestFactory，供 RestTemplate 复用
     */
    public static SimpleClientHttpRequestFactory createNoRedirectRequestFactory(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(HttpURLConnection connection, String httpMethod) throws IOException {
                super.prepareConnection(connection, httpMethod);
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return factory;
    }
}
