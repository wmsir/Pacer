package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 桌面端启动版本检测与使用者 IP 终端上报服务
 * <p>
 * 1. 对外提供最新版本信息，支持本地配置与 GitHub Releases 元数据缓存同步；
 * 2. 在客户端启动或手动检查更新时，安全提取真实出口 IP（X-Real-IP / X-Forwarded-For / RemoteAddr），
 *    写入 client_startup_log 及 sys_audit_log（兼容现有全平台审计轨迹大屏）。
 * </p>
 */
@Slf4j
@Service
public class ClientVersionService {

    private static final Pattern SAFE_IP_PATTERN = Pattern.compile("^[0-9a-fA-F.:%-]{1,64}$");
    private static final Pattern SAFE_GITHUB_REPO_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");
    private static final int MAX_GITHUB_RESPONSE_BYTES = 512 * 1024;
    private static final String DEFAULT_DOWNLOAD_URL = "https://github.com/wmsir/Pacer/releases/tag/pacer-v0.10.6";
    private static final String DEFAULT_RELEASE_NOTES =
            "Pacer v0.10.6 桌面端更新：新增启动自动检测最新版本与服务器状态/IP 上报能力。";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final AtomicBoolean tableEnsured = new AtomicBoolean(false);
    private final HttpClient httpClient = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private volatile CachedRelease cachedRelease;
    private final Object refreshLock = new Object();

    @Value("${wmdb.client.latest-version:0.10.6}")
    private String configuredLatestVersion = "0.10.6";

    @Value("${wmdb.client.min-version:0.0.0}")
    private String configuredMinVersion = "0.0.0";

    @Value("${wmdb.client.download-url:" + DEFAULT_DOWNLOAD_URL + "}")
    private String configuredDownloadUrl = DEFAULT_DOWNLOAD_URL;

    @Value("${wmdb.client.release-notes:" + DEFAULT_RELEASE_NOTES + "}")
    private String configuredReleaseNotes = DEFAULT_RELEASE_NOTES;

    @Value("${wmdb.client.github-repo:wmsir/Pacer}")
    private String githubRepo = "wmsir/Pacer";

    @Value("${wmdb.client.github-tag-prefix:pacer-v}")
    private String githubTagPrefix = "pacer-v";

    @Value("${wmdb.client.github-sync-enabled:true}")
    private boolean githubSyncEnabled = true;

    @Value("${wmdb.client.github-cache-seconds:600}")
    private long githubCacheSeconds = 600L;

    @Autowired
    public ClientVersionService(@Autowired(required = false) JdbcTemplate jdbcTemplate,
                                @Autowired(required = false) ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /**
     * 用于离线单元测试或显式配置覆盖
     */
    public void configureForTest(String latestVersion, String minVersion, String downloadUrl, boolean githubSyncEnabled) {
        this.configuredLatestVersion = sanitizeVersionOrDefault(latestVersion, "0.10.6");
        this.configuredMinVersion = sanitizeVersionOrDefault(minVersion, "0.0.0");
        this.configuredDownloadUrl = sanitizeToken(downloadUrl, 512, DEFAULT_DOWNLOAD_URL);
        this.githubSyncEnabled = githubSyncEnabled;
        this.cachedRelease = null;
    }

    /**
     * 执行版本检测并记录客户端启动 IP 与终端信息
     */
    public ClientCheckResponse checkAndRecordStartup(ClientCheckRequest req, HttpServletRequest httpRequest) {
        ClientCheckRequest safeReq = req != null ? req : new ClientCheckRequest();
        String clientIp = extractClientIp(httpRequest);
        String userAgent = httpRequest != null ? sanitizeToken(httpRequest.getHeader("User-Agent"), 240, "") : "";

        String appName = sanitizeToken(safeReq.getApp(), 64, "pacer-desktop");
        String currentVersion = sanitizeVersionOrDefault(safeReq.getVersion(), "0.0.0");
        String osName = sanitizeToken(safeReq.getOs(), 32, "unknown");
        String arch = sanitizeToken(safeReq.getArch(), 32, "unknown");
        String installId = sanitizeToken(safeReq.getInstallId(), 64, "anonymous");
        String localIp = sanitizeIpField(safeReq.getLocalIp());
        String locale = sanitizeToken(safeReq.getLocale(), 24, "zh-CN");
        String triggerType = sanitizeToken(safeReq.getTrigger(), 24, "startup");

        LatestVersionInfo latestInfo = resolveLatestVersion();
        boolean hasUpdate = !"0.0.0".equals(currentVersion)
                && compareSemver(currentVersion, latestInfo.getLatestVersion()) < 0;
        boolean forceUpdate = !"0.0.0".equals(currentVersion)
                && !"0.0.0".equals(latestInfo.getMinVersion())
                && compareSemver(currentVersion, latestInfo.getMinVersion()) < 0;

        boolean recorded = persistStartupRecord(
                installId,
                appName,
                currentVersion,
                osName,
                arch,
                clientIp,
                localIp,
                locale,
                triggerType,
                latestInfo.getLatestVersion(),
                hasUpdate,
                userAgent
        );

        ClientCheckResponse resp = new ClientCheckResponse();
        resp.setCurrentVersion(currentVersion);
        resp.setLatestVersion(latestInfo.getLatestVersion());
        resp.setMinVersion(latestInfo.getMinVersion());
        resp.setHasUpdate(hasUpdate);
        resp.setForceUpdate(forceUpdate);
        resp.setDownloadUrl(latestInfo.getDownloadUrl());
        resp.setReleaseNotes(latestInfo.getReleaseNotes());
        resp.setPublishedAt(latestInfo.getPublishedAt());
        resp.setClientIp(clientIp);
        resp.setLocalIp(localIp);
        resp.setRecorded(recorded);
        resp.setServerTime(Instant.now().toString());
        return resp;
    }

    /**
     * 仅返回最新版本与识别到的请求 IP，不落库（用于只读查询）
     */
    public ClientCheckResponse peekLatestVersion(String currentVersionRaw, HttpServletRequest httpRequest) {
        String currentVersion = sanitizeVersionOrDefault(currentVersionRaw, "0.0.0");
        String clientIp = extractClientIp(httpRequest);
        LatestVersionInfo latestInfo = resolveLatestVersion();
        boolean hasUpdate = !"0.0.0".equals(currentVersion)
                && compareSemver(currentVersion, latestInfo.getLatestVersion()) < 0;
        boolean forceUpdate = !"0.0.0".equals(currentVersion)
                && !"0.0.0".equals(latestInfo.getMinVersion())
                && compareSemver(currentVersion, latestInfo.getMinVersion()) < 0;

        ClientCheckResponse resp = new ClientCheckResponse();
        resp.setCurrentVersion(currentVersion);
        resp.setLatestVersion(latestInfo.getLatestVersion());
        resp.setMinVersion(latestInfo.getMinVersion());
        resp.setHasUpdate(hasUpdate);
        resp.setForceUpdate(forceUpdate);
        resp.setDownloadUrl(latestInfo.getDownloadUrl());
        resp.setReleaseNotes(latestInfo.getReleaseNotes());
        resp.setPublishedAt(latestInfo.getPublishedAt());
        resp.setClientIp(clientIp);
        resp.setLocalIp("");
        resp.setRecorded(false);
        resp.setServerTime(Instant.now().toString());
        return resp;
    }

    /**
     * 管理员分页查询桌面端启动与 IP 上报明细
     */
    public Map<String, Object> listRecentStartups(int page, int size, String ipFilter, String versionFilter) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("page", safePage);
        result.put("size", safeSize);
        result.put("list", Collections.emptyList());
        result.put("totalCheckins", 0L);
        result.put("uniqueIps", 0L);
        result.put("uniqueDevices", 0L);

        if (jdbcTemplate == null) {
            return result;
        }
        ensureStartupTableExists();

        try {
            StringBuilder sql = new StringBuilder(
                    "SELECT id, install_id, app_name, app_version, os_name, arch, client_ip, local_ip, locale, trigger_type, latest_version, has_update, user_agent, created_at " +
                    "FROM client_startup_log WHERE 1=1"
            );
            List<Object> params = new ArrayList<>();
            if (ipFilter != null && !ipFilter.trim().isEmpty()) {
                sql.append(" AND client_ip = ?");
                params.add(sanitizeIpField(ipFilter));
            }
            if (versionFilter != null && !versionFilter.trim().isEmpty()) {
                sql.append(" AND app_version = ?");
                params.add(sanitizeVersionOrDefault(versionFilter, ""));
            }
            sql.append(" ORDER BY id DESC LIMIT ? OFFSET ?");
            params.add(safeSize);
            params.add((safePage - 1) * safeSize);

            List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
            result.put("list", rows);

            Long total = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM client_startup_log", Long.class);
            Long uniqueIps = jdbcTemplate.queryForObject("SELECT COUNT(DISTINCT client_ip) FROM client_startup_log", Long.class);
            Long uniqueDevices = jdbcTemplate.queryForObject("SELECT COUNT(DISTINCT install_id) FROM client_startup_log", Long.class);
            result.put("totalCheckins", total != null ? total : 0L);
            result.put("uniqueIps", uniqueIps != null ? uniqueIps : 0L);
            result.put("uniqueDevices", uniqueDevices != null ? uniqueDevices : 0L);
        } catch (Exception e) {
            log.warn("[ClientVersionService] 查询客户端启动记录失败: {}", e.getMessage());
        }
        return result;
    }

    /**
     * 安全提取 HTTP 请求端真实 IP（依次检查 X-Real-IP、X-Forwarded-For 首跳、RemoteAddr），
     * 并剥离控制字符/异常注入字符串。
     */
    public static String extractClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        String candidate = firstNonEmpty(
                request.getHeader("X-Real-IP"),
                firstForwardedHop(request.getHeader("X-Forwarded-For")),
                request.getRemoteAddr()
        );
        if (candidate == null || candidate.isEmpty()) {
            return "unknown";
        }
        String trimmed = candidate.trim();
        if (SAFE_IP_PATTERN.matcher(trimmed).matches()) {
            return trimmed;
        }
        String stripped = trimmed.replaceAll("[^0-9a-fA-F.:%-]", "");
        if (stripped.isEmpty()) {
            return "unknown";
        }
        return stripped.length() > 64 ? stripped.substring(0, 64) : stripped;
    }

    /**
     * 语义化版本号比较（支持 `v0.10.6` / `pacer-v0.10.6` / `0.10.6-rc1`）
     */
    public static int compareSemver(String currentRaw, String latestRaw) {
        int[] a = parseSemverParts(currentRaw);
        int[] b = parseSemverParts(latestRaw);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return Integer.compare(a[i], b[i]);
            }
        }
        return 0;
    }

    public static String normalizeVersionString(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("pacer-v")) {
            s = s.substring("pacer-v".length());
        } else if (lower.startsWith("v")) {
            s = s.substring(1);
        }
        int dash = s.indexOf('-');
        if (dash >= 0) {
            s = s.substring(0, dash);
        }
        int plus = s.indexOf('+');
        if (plus >= 0) {
            s = s.substring(0, plus);
        }
        s = s.trim();
        if (!s.matches("^[0-9]+(\\.[0-9]+){0,2}$")) {
            return "";
        }
        return s;
    }

    private static int[] parseSemverParts(String raw) {
        String normalized = normalizeVersionString(raw);
        if (normalized.isEmpty()) {
            return new int[]{0, 0, 0};
        }
        String[] segments = normalized.split("\\.");
        int[] parts = new int[]{0, 0, 0};
        for (int i = 0; i < Math.min(3, segments.length); i++) {
            try {
                parts[i] = Math.max(0, Integer.parseInt(segments[i]));
            } catch (NumberFormatException ignored) {
                parts[i] = 0;
            }
        }
        return parts;
    }

    private static String firstForwardedHop(String xff) {
        if (xff == null || xff.trim().isEmpty()) {
            return null;
        }
        int comma = xff.indexOf(',');
        return (comma >= 0 ? xff.substring(0, comma) : xff).trim();
    }

    private static String firstNonEmpty(String... candidates) {
        if (candidates == null) {
            return null;
        }
        for (String c : candidates) {
            if (c != null && !c.trim().isEmpty() && !"unknown".equalsIgnoreCase(c.trim())) {
                return c.trim();
            }
        }
        return null;
    }

    public static String sanitizeToken(String raw, int maxLen, String fallback) {
        if (raw == null) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char ch = raw.charAt(i);
            if (!Character.isISOControl(ch)) {
                sb.append(ch);
            }
        }
        String trimmed = sb.toString().trim();
        return trimmed.isEmpty() ? fallback : trimmed;
    }

    public static String sanitizeIpField(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw.replaceAll("[^0-9a-fA-F.:%-]", "");
        if (cleaned.length() > 64) {
            cleaned = cleaned.substring(0, 64);
        }
        return cleaned;
    }

    private static String sanitizeVersionOrDefault(String raw, String fallback) {
        String norm = normalizeVersionString(raw);
        if (!norm.isEmpty()) {
            return norm;
        }
        String safe = sanitizeToken(raw, 32, "");
        return safe.isEmpty() ? fallback : safe;
    }

    private void ensureStartupTableExists() {
        if (jdbcTemplate == null || tableEnsured.get()) {
            return;
        }
        try {
            jdbcTemplate.execute(
                    "CREATE TABLE IF NOT EXISTS client_startup_log (" +
                    "id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY," +
                    "install_id varchar(64) NOT NULL," +
                    "app_name varchar(64) NOT NULL," +
                    "app_version varchar(32) NOT NULL," +
                    "os_name varchar(32)," +
                    "arch varchar(32)," +
                    "client_ip varchar(64) NOT NULL," +
                    "local_ip varchar(64)," +
                    "locale varchar(24)," +
                    "trigger_type varchar(24)," +
                    "latest_version varchar(32)," +
                    "has_update tinyint DEFAULT 0," +
                    "user_agent varchar(255)," +
                    "created_at datetime DEFAULT CURRENT_TIMESTAMP," +
                    "KEY idx_client_startup_ip (client_ip)," +
                    "KEY idx_client_startup_install (install_id)," +
                    "KEY idx_client_startup_created (created_at)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"
            );
            tableEnsured.set(true);
        } catch (Exception e) {
            log.debug("[ClientVersionService] 自动建表跳过: {}", e.getMessage());
        }
    }

    private boolean persistStartupRecord(
            String installId,
            String appName,
            String appVersion,
            String osName,
            String arch,
            String clientIp,
            String localIp,
            String locale,
            String triggerType,
            String latestVersion,
            boolean hasUpdate,
            String userAgent
    ) {
        if (jdbcTemplate == null) {
            return false;
        }
        ensureStartupTableExists();
        Timestamp now = new Timestamp(System.currentTimeMillis());
        boolean saved = false;
        try {
            jdbcTemplate.update(
                    "INSERT INTO client_startup_log (install_id, app_name, app_version, os_name, arch, client_ip, local_ip, locale, trigger_type, latest_version, has_update, user_agent, created_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    installId, appName, appVersion, osName, arch, clientIp, localIp, locale, triggerType,
                    latestVersion, hasUpdate ? 1 : 0, userAgent, now
            );
            saved = true;
        } catch (Exception e) {
            log.warn("[ClientVersionService] 写入 client_startup_log 失败: {}", e.getMessage());
        }

        // 同步写入 sys_audit_log，便于在全平台超级管理中心轨迹界面统一检索客户端来源 IP
        try {
            String shortId = installId.length() > 12 ? installId.substring(0, 12) : installId;
            String details = String.format(
                    "客户端启动检测: app=%s, version=%s, latest=%s, os=%s/%s, localIp=%s, trigger=%s",
                    appName, appVersion, latestVersion, osName, arch,
                    localIp.isEmpty() ? "-" : localIp, triggerType
            );
            if (details.length() > 480) {
                details = details.substring(0, 480);
            }
            jdbcTemplate.update(
                    "INSERT INTO sys_audit_log (tenant_id, username, resource_type, operation, details, ip_address, result, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    1L, "client:" + shortId, "稳骥 PacerSQL 桌面端", "CLIENT_STARTUP_CHECK", details, clientIp, "SUCCESS", now
            );
        } catch (Exception e) {
            log.debug("[ClientVersionService] 写入 sys_audit_log 跳过: {}", e.getMessage());
        }
        return saved;
    }

    private LatestVersionInfo resolveLatestVersion() {
        String baseLatest = sanitizeVersionOrDefault(configuredLatestVersion, "0.10.6");
        String baseMin = sanitizeVersionOrDefault(configuredMinVersion, "0.0.0");
        String baseUrl = sanitizeToken(configuredDownloadUrl, 512, DEFAULT_DOWNLOAD_URL);
        String baseNotes = sanitizeToken(configuredReleaseNotes, 1200, DEFAULT_RELEASE_NOTES);

        if (!githubSyncEnabled || !SAFE_GITHUB_REPO_PATTERN.matcher(githubRepo.trim()).matches()) {
            return new LatestVersionInfo(baseLatest, baseMin, baseUrl, baseNotes, "");
        }

        long nowEpoch = Instant.now().getEpochSecond();
        CachedRelease snapshot = this.cachedRelease;
        if (snapshot != null && (nowEpoch - snapshot.fetchedAtEpochSec) < Math.max(30L, githubCacheSeconds)) {
            return snapshot.info;
        }

        synchronized (refreshLock) {
            snapshot = this.cachedRelease;
            if (snapshot != null && (nowEpoch - snapshot.fetchedAtEpochSec) < Math.max(30L, githubCacheSeconds)) {
                return snapshot.info;
            }
            LatestVersionInfo resolved = fetchGitHubReleaseOrFallback(baseLatest, baseMin, baseUrl, baseNotes);
            this.cachedRelease = new CachedRelease(nowEpoch, resolved);
            return resolved;
        }
    }

    private LatestVersionInfo fetchGitHubReleaseOrFallback(
            String baseLatest,
            String baseMin,
            String baseUrl,
            String baseNotes
    ) {
        try {
            String apiUrl = "https://api.github.com/repos/" + githubRepo.trim() + "/releases?per_page=10";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .timeout(Duration.ofSeconds(4))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Pacer-Server-UpdateSync")
                    .GET()
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() < 200 || response.statusCode() >= 300 || response.body() == null) {
                return new LatestVersionInfo(baseLatest, baseMin, baseUrl, baseNotes, "");
            }
            byte[] rawBytes = response.body();
            if (rawBytes.length > MAX_GITHUB_RESPONSE_BYTES) {
                return new LatestVersionInfo(baseLatest, baseMin, baseUrl, baseNotes, "");
            }
            String json = new String(rawBytes, StandardCharsets.UTF_8);
            JsonNode root = objectMapper.readTree(json);
            if (!root.isArray()) {
                return new LatestVersionInfo(baseLatest, baseMin, baseUrl, baseNotes, "");
            }
            String prefix = githubTagPrefix != null ? githubTagPrefix.trim().toLowerCase(Locale.ROOT) : "pacer-v";
            for (JsonNode item : root) {
                if (item.path("draft").asBoolean(false) || item.path("prerelease").asBoolean(false)) {
                    continue;
                }
                String tag = item.path("tag_name").asText("");
                if (tag.isEmpty() || (!prefix.isEmpty() && !tag.toLowerCase(Locale.ROOT).startsWith(prefix))) {
                    continue;
                }
                String ghVersion = normalizeVersionString(tag);
                if (ghVersion.isEmpty()) {
                    continue;
                }
                // 仅当 GitHub 版本不低于本地配置版本时采用 GitHub 结果
                if (compareSemver(ghVersion, baseLatest) >= 0) {
                    String htmlUrl = sanitizeToken(item.path("html_url").asText(baseUrl), 512, baseUrl);
                    String body = sanitizeReleaseBody(item.path("body").asText(baseNotes));
                    String publishedAt = sanitizeToken(item.path("published_at").asText(""), 64, "");
                    return new LatestVersionInfo(ghVersion, baseMin, htmlUrl, body.isEmpty() ? baseNotes : body, publishedAt);
                }
                break;
            }
        } catch (Exception e) {
            log.debug("[ClientVersionService] GitHub Release 同步回退到本地配置: {}", e.getMessage());
        }
        return new LatestVersionInfo(baseLatest, baseMin, baseUrl, baseNotes, "");
    }

    private static String sanitizeReleaseBody(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.length() > 1200) {
            return trimmed.substring(0, 1200) + "...";
        }
        return trimmed;
    }

    private record CachedRelease(long fetchedAtEpochSec, LatestVersionInfo info) {
    }

    @Data
    public static class LatestVersionInfo {
        private final String latestVersion;
        private final String minVersion;
        private final String downloadUrl;
        private final String releaseNotes;
        private final String publishedAt;
    }

    @Data
    public static class ClientCheckRequest {
        private String app;
        private String version;
        private String os;
        private String arch;
        private String installId;
        private String localIp;
        private String locale;
        private String trigger;
    }

    @Data
    public static class ClientCheckResponse {
        private String currentVersion;
        private String latestVersion;
        private String minVersion;
        private boolean hasUpdate;
        private boolean forceUpdate;
        private String downloadUrl;
        private String releaseNotes;
        private String publishedAt;
        private String clientIp;
        private String localIp;
        private boolean recorded;
        private String serverTime;
    }
}
