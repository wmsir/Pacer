package com.wmdb.security;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.Arrays;

/**
 * 开发配置安全护栏（B18）
 * <p>
 * 1. 当使用 dev/local Profile 启动时，若同时配置了非本机监听地址或显式声明生产环境，拒绝启动以免裸奔；
 * 2. 所有开发便捷后门（固定短信验证码 123456、模拟扫码登录）严格限定仅本机回环请求可用，非本机访问一律拒绝。
 * </p>
 */
@Slf4j
@Component
public class DevProfileSafetyGuard implements ApplicationRunner {

    @Value("${spring.profiles.active:prod}")
    private String activeProfile = "prod";

    @Value("${server.address:}")
    private String serverAddress = "";

    @Value("${wmdb.security.allow-remote-dev:false}")
    private boolean allowRemoteDev = false;

    @Value("${WMDB_ENV:}")
    private String wmdbEnv = "";

    public boolean isDevProfile() {
        if (activeProfile == null) return false;
        return Arrays.stream(activeProfile.split(","))
                .map(String::trim)
                .anyMatch(p -> "dev".equalsIgnoreCase(p) || "local".equalsIgnoreCase(p));
    }

    public boolean isDevShortcutAllowed(HttpServletRequest request) {
        if (!isDevProfile()) {
            return false;
        }
        if (allowRemoteDev) {
            return true;
        }
        return isLoopbackRequest(request);
    }

    public static boolean isLoopbackRequest(HttpServletRequest request) {
        if (request == null) {
            // 仅限内部调用或无 Servlet 上下文的单元测试
            return true;
        }
        String remoteAddr = request.getRemoteAddr();
        if (!isLoopbackIp(remoteAddr)) {
            return false;
        }
        // 若经由反向代理转发自外部客户端 IP，严禁放行开发快捷认证
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String firstHop = xff.split(",")[0].trim();
            if (!isLoopbackIp(firstHop)) {
                return false;
            }
        }
        String xRealIp = request.getHeader("X-Real-IP");
        if (xRealIp != null && !xRealIp.isBlank() && !isLoopbackIp(xRealIp.trim())) {
            return false;
        }
        return true;
    }

    public static boolean isLoopbackIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return false;
        }
        String trimmed = ip.trim();
        if ("localhost".equalsIgnoreCase(trimmed)
                || "127.0.0.1".equals(trimmed)
                || "::1".equals(trimmed)
                || "0:0:0:0:0:0:0:1".equals(trimmed)) {
            return true;
        }
        try {
            InetAddress addr = InetAddress.getByName(trimmed);
            return addr.isLoopbackAddress();
        } catch (Exception ignored) {
            return false;
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!isDevProfile()) {
            return;
        }
        if ("prod".equalsIgnoreCase(wmdbEnv) || "production".equalsIgnoreCase(wmdbEnv)) {
            throw new IllegalStateException(
                    "安全阻断：WMDB_ENV=" + wmdbEnv + " 生产环境下严禁激活 dev/local Spring Profile！");
        }
        if (!allowRemoteDev && serverAddress != null && !serverAddress.isBlank()
                && !"0.0.0.0".equals(serverAddress.trim())
                && !"::".equals(serverAddress.trim())
                && !isLoopbackIp(serverAddress)) {
            throw new IllegalStateException(
                    "安全阻断：dev/local Profile 绑定了非本机地址 (" + serverAddress
                            + ")。如需远程调试请显式设置 wmdb.security.allow-remote-dev=true，生产环境请切换为 prod Profile。");
        }
        log.warn("[DevProfileSafetyGuard] 当前处于 dev/local 模式：开发快捷登录与测试验证码仅允许本机回环请求访问。");
    }
}
