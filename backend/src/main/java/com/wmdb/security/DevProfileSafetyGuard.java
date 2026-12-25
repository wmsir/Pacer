package com.wmdb.security;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 启动期配置与开发模式安全护栏（B18 / P0）
 * <p>
 * 1. 启动时自检已知废弃/易错 {@code WMDB_*} 环境变量映射，杜绝 CORS 白名单或监控开关静默失效；
 * 2. 当使用 dev/local Profile 启动时，若同时配置了非本机监听地址或显式声明生产环境，拒绝启动以免裸奔；
 * 3. 所有开发便捷后门（固定短信验证码、模拟扫码登录）严格限定仅本机回环请求可用，非本机访问一律拒绝。
 * </p>
 */
@Slf4j
@Component
public class DevProfileSafetyGuard implements ApplicationRunner {

    /**
     * 已知废弃或易写错的环境变量映射 -> 标准生效变量名
     */
    static final Map<String, String> DEPRECATED_ENV_ALIASES;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("WMDB_SECURITY_CORS_ALLOWED_ORIGINS", "WMDB_CORS_ALLOWED_ORIGINS");
        m.put("WMDB_METRICS_PROMETHEUS_PUBLIC", "WMDB_PROMETHEUS_PUBLIC");
        m.put("WMDB_DRIVERS_UPLOAD_ENABLED", "WMDB_DRIVERS_ALLOW_WEB_UPLOAD");
        m.put("WMDB_AUTH_ALLOW_SELF_REGISTER", "WMDB_ALLOW_SELF_REGISTER");
        m.put("WMDB_AUTH_ALLOW_SELF_DELETE", "WMDB_ALLOW_SELF_DELETE_ACCOUNT");
        DEPRECATED_ENV_ALIASES = Collections.unmodifiableMap(m);
    }

    /**
     * 已知合法 WMDB_* 环境变量前缀/名称，用于检测明显拼写错误
     */
    private static final Set<String> KNOWN_WMDB_ENV_PREFIXES = Set.of(
            "WMDB_DB_", "WMDB_JWT_", "WMDB_ALLOW_", "WMDB_CORS_", "WMDB_BRANDING_", "WMDB_BRAND_",
            "WMDB_FRONTEND_", "WMDB_FWPT_", "WMDB_SMS_", "WMDB_SM2_", "WMDB_SEED_",
            "WMDB_AUTH_CENTER_", "WMDB_RSA_", "WMDB_DRIVERS_", "WMDB_EXEC_", "WMDB_QUERY_",
            "WMDB_PROMETHEUS_", "WMDB_LINT_", "WMDB_DRY_RUN_", "WMDB_MAIL_", "WMDB_CLIENT_",
            "WMDB_CLIENT_BACKUP_", "WMDB_SWAGGER_", "WMDB_FLYWAY_", "WMDB_MYBATIS_", "WMDB_FORWARD_",
            "WMDB_AI_", "WMDB_ENV", "WMDB_SETUP_", "WMDB_LICENSE_", "WMDB_ONLINE_LICENSE_",
            "WMDB_TRUST_PROXY_", "WMDB_AIR_GAPPED_", "WMDB_LOCAL_WORKBENCH_", "WMDB_DATA_"
    );

    @Value("${spring.profiles.active:prod}")
    private String activeProfile = "prod";

    @Value("${server.address:}")
    private String serverAddress = "";

    @Value("${wmdb.security.allow-remote-dev:false}")
    private boolean allowRemoteDev = false;

    @Value("${WMDB_ENV:}")
    private String wmdbEnv = "";

    private Supplier<Map<String, String>> envSupplier = System::getenv;

    public void setEnvSupplier(Supplier<Map<String, String>> envSupplier) {
        this.envSupplier = envSupplier != null ? envSupplier : System::getenv;
    }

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
            return true;
        }
        String remoteAddr = request.getRemoteAddr();
        if (!isLoopbackIp(remoteAddr)) {
            return false;
        }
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

    /**
     * 扫描当前进程 WMDB_* 环境变量，返回所有废弃、错位或未知变量的告警信息（供启动日志与单元测试校验）。
     */
    public List<String> auditEnvironmentVariables(Map<String, String> envMap) {
        if (envMap == null || envMap.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> warnings = new ArrayList<>();
        for (Map.Entry<String, String> entry : envMap.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith("WMDB_")) {
                continue;
            }
            String canonical = DEPRECATED_ENV_ALIASES.get(key);
            if (canonical != null) {
                boolean canonicalPresent = envMap.containsKey(canonical)
                        && envMap.get(canonical) != null
                        && !envMap.get(canonical).isBlank();
                warnings.add("检测到废弃/错位环境变量 [" + key + "]，实际生效变量名为 [" + canonical + "]"
                        + (canonicalPresent ? "（标准变量已同时配置，建议清理旧变量）" : "（当前配置可能静默失效，请立即更正！）"));
                continue;
            }
            if (!isKnownWmdbEnvKey(key)) {
                warnings.add("检测到未登记的环境变量 [" + key + "]，请核对是否与 application.yml 绑定名称拼写一致");
            }
        }
        return warnings;
    }

    private static boolean isKnownWmdbEnvKey(String key) {
        String upper = key.toUpperCase(Locale.ROOT);
        for (String prefix : KNOWN_WMDB_ENV_PREFIXES) {
            if (upper.equals(prefix) || upper.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> envWarnings = auditEnvironmentVariables(envSupplier.get());
        for (String warning : envWarnings) {
            log.warn("[ConfigSafetyGuard] {}", warning);
        }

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
