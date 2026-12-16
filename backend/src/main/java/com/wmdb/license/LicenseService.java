package com.wmdb.license;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.HexFormat;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 商业授权服务。
 * <p>
 * 1. 没有授权码时以社区版运行（免费、仅限非商业使用，带实例 / 用户配额；商业使用须持有专业版或企业版授权）；
 * 2. 授权码为厂商用 Ed25519 私钥离线签发，服务端只内置公钥（classpath:license/pacer-license-public.key）；
 * 3. 授权到期后给 {@value #GRACE_DAYS} 天宽限期，宽限期后回落到社区版，任何情况下都不会让服务退出；
 * 4. 降级只限制"新增"（新实例、新用户、新配置），已有数据和已生效的脱敏规则保持不变。
 * </p>
 */
@Slf4j
@Service
public class LicenseService {

    public static final int GRACE_DAYS = 14;
    static final String LICENSE_FILE = "license.lic";
    static final String CLOCK_WATERMARK_FILE = "license-clock.dat";
    static final long CLOCK_ROLLBACK_TOLERANCE_MS = 3_600_000L; // 容忍 1 小时 NTP 校时漂移
    static final String PUBLIC_KEY_RESOURCE = "license/pacer-license-public.key";

    public enum State {
        /** 未导入授权，按社区版运行 */
        COMMUNITY,
        /** 授权有效 */
        ACTIVE,
        /** 已过期但仍在宽限期内，功能不变 */
        GRACE,
        /** 已过期且超过宽限期，回落到社区版 */
        EXPIRED,
        /** 授权码无效（签名错误、绑定了别的安装等），回落到社区版 */
        INVALID
    }

    private final DataSource dataSource;
    private final Path dataDir;
    private final String configuredKey;
    private final Clock clock;
    private final LicenseVerifier verifier;
    private final boolean publicKeyPresent;
    private final String installationId;
    private final String hardwareFingerprint;

    @Value("${wmdb.license.server-url:}")
    private String licenseServerUrl = "";

    @Autowired(required = false)
    private OutboundUrlValidator outboundUrlValidator;

    private volatile Effective effective;

    @Autowired
    public LicenseService(DataSource dataSource,
                          @Value("${wmdb.data-dir:./data}") String dataDir,
                          @Value("${wmdb.license.key:}") String configuredKey) {
        this(dataSource, Paths.get(dataDir), configuredKey, Clock.systemDefaultZone(), loadBundledPublicKey());
    }

    LicenseService(DataSource dataSource, Path dataDir, String configuredKey, Clock clock, PublicKey publicKey) {
        this.dataSource = dataSource;
        this.dataDir = dataDir;
        this.configuredKey = configuredKey == null ? "" : configuredKey.trim();
        this.clock = clock;
        this.verifier = new LicenseVerifier(publicKey);
        this.publicKeyPresent = publicKey != null;
        this.installationId = InstallationIdentity.loadOrCreate(dataDir);
        this.hardwareFingerprint = InstallationIdentity.computeHardwareFingerprint();
        reload();
    }

    private static PublicKey loadBundledPublicKey() {
        ClassPathResource resource = new ClassPathResource(PUBLIC_KEY_RESOURCE);
        if (!resource.exists()) {
            log.warn("未找到授权公钥 {}，本构建只能以社区版运行。签发授权前请先按 docs/LICENSING.md 生成密钥对", PUBLIC_KEY_RESOURCE);
            return null;
        }
        try (InputStream in = resource.getInputStream()) {
            return LicenseVerifier.parsePublicKey(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | LicenseException e) {
            log.error("授权公钥 {} 无法读取，本构建只能以社区版运行：{}", PUBLIC_KEY_RESOURCE, e.getMessage());
            return null;
        }
    }

    // ------------------------------------------------------------------ 状态

    /**
     * 重新读取授权（环境变量 WMDB_LICENSE_KEY 优先，其次是数据目录中的 license.lic）。
     */
    public synchronized void reload() {
        String key = configuredKey;
        String source = "env";
        if (key.isEmpty()) {
            key = readStoredKey();
            source = "file";
        }
        if (key == null || key.isEmpty()) {
            effective = Effective.community(State.COMMUNITY, null, null, null);
            return;
        }
        try {
            LicensePayload payload = verifier.verify(key);
            effective = evaluate(payload, source);
        } catch (LicenseException e) {
            log.warn("授权码校验失败，按社区版运行：{}", e.getMessage());
            effective = Effective.community(State.INVALID, null, e.getMessage(), source);
        }
        log.info("当前授权：{}（{}）", effective.edition.getDisplayName(), effective.state);
    }

    private Effective evaluate(LicensePayload payload, String source) {
        if (checkAndRecordClockRollback()) {
            return Effective.community(State.INVALID, payload,
                    "检测到服务器系统时间大幅回拨（可能被人为调回以延长授权），请校准系统时钟后重新校验授权", source);
        }
        String bound = payload.getInstallationId();
        if (bound != null && !bound.isBlank() && !bound.trim().equalsIgnoreCase(installationId)) {
            return Effective.community(State.INVALID, payload,
                    "该授权码绑定的安装标识为 " + bound.trim() + "，与本机 " + installationId + " 不一致", source);
        }
        LocalDate today = LocalDate.now(clock);
        State state = State.ACTIVE;
        String message = null;
        if (payload.getExpiresAt() != null && !payload.getExpiresAt().isBlank()) {
            LocalDate expires = LicenseVerifier.parseDate(payload.getExpiresAt(), "到期日期");
            if (today.isAfter(expires.plusDays(GRACE_DAYS))) {
                return Effective.community(State.EXPIRED, payload,
                        "授权已于 " + expires + " 到期，宽限期已结束，当前按社区版运行，请续费后导入新授权码", source);
            }
            if (today.isAfter(expires)) {
                state = State.GRACE;
                long left = ChronoUnit.DAYS.between(today, expires.plusDays(GRACE_DAYS));
                message = "授权已于 " + expires + " 到期，宽限期还剩 " + left + " 天，请尽快续费";
            }
        }
        Edition edition = Edition.parse(payload.getEdition());
        int maxInstances = payload.getMaxInstances() != null ? payload.getMaxInstances() : edition.getDefaultMaxInstances();
        int maxUsers = payload.getMaxUsers() != null ? payload.getMaxUsers() : edition.getDefaultMaxUsers();
        Set<LicenseFeature> features = payload.getFeatures() == null
                ? copyOf(edition.getDefaultFeatures())
                : parseFeatures(payload.getFeatures());
        return new Effective(state, edition, maxInstances, maxUsers, features, payload, message, source);
    }

    private static Set<LicenseFeature> copyOf(Set<LicenseFeature> s) {
        return s.isEmpty() ? EnumSet.noneOf(LicenseFeature.class) : EnumSet.copyOf(s);
    }

    private static Set<LicenseFeature> parseFeatures(List<String> raw) {
        Set<LicenseFeature> set = EnumSet.noneOf(LicenseFeature.class);
        for (String f : raw) {
            if (f == null) continue;
            try {
                set.add(LicenseFeature.valueOf(f.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // 新版本签发的功能名，旧版本服务端不认识，忽略即可
            }
        }
        return set;
    }

    public Edition currentEdition() {
        return effective.edition;
    }

    public State currentState() {
        return effective.state;
    }

    public String getInstallationId() {
        return installationId;
    }

    public boolean isFeatureEnabled(LicenseFeature feature) {
        return effective.features.contains(feature);
    }

    /**
     * 返回给前端的完整授权状态（含当前用量）。
     */
    public Map<String, Object> getStatus() {
        Effective e = effective;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("state", e.state.name());
        m.put("valid", e.state == State.ACTIVE || e.state == State.GRACE);
        m.put("edition", e.edition.name());
        m.put("editionName", e.edition.getDisplayName());
        m.put("message", e.message);
        m.put("installationId", installationId);
        m.put("machineCode", installationId);
        m.put("hardwareFingerprint", hardwareFingerprint);
        m.put("licenseServerConfigured", licenseServerUrl != null && !licenseServerUrl.isBlank());
        m.put("publicKeyPresent", publicKeyPresent);
        m.put("source", e.source);
        m.put("graceDays", GRACE_DAYS);
        LicensePayload p = e.payload;
        m.put("licenseId", p != null ? p.getId() : null);
        m.put("licensee", p != null ? p.getLicensee() : null);
        m.put("issuedAt", p != null ? p.getIssuedAt() : null);
        m.put("expiresAt", p != null ? p.getExpiresAt() : null);
        Long daysUntilExpiry = null;
        boolean expiringSoon = false;
        if (p != null && p.getExpiresAt() != null && !p.getExpiresAt().isBlank()) {
            try {
                LocalDate exp = LicenseVerifier.parseDate(p.getExpiresAt(), "到期日期");
                daysUntilExpiry = ChronoUnit.DAYS.between(LocalDate.now(clock), exp);
                expiringSoon = daysUntilExpiry <= 30;
            } catch (Exception ignored) {
            }
        }
        m.put("daysUntilExpiry", daysUntilExpiry);
        m.put("expiringSoon", expiringSoon);
        m.put("boundToInstallation", p != null && p.getInstallationId() != null && !p.getInstallationId().isBlank());
        m.put("maxInstances", e.maxInstances);
        m.put("maxUsers", e.maxUsers);
        m.put("instanceCount", countSafely("SELECT COUNT(*) FROM db_instance"));
        m.put("userCount", countSafely("SELECT COUNT(*) FROM sys_user WHERE status = 1"));
        List<Map<String, Object>> features = new ArrayList<>();
        for (LicenseFeature f : LicenseFeature.values()) {
            Map<String, Object> fm = new LinkedHashMap<>();
            fm.put("code", f.name());
            fm.put("name", f.getDisplayName());
            fm.put("enabled", e.features.contains(f));
            features.add(fm);
        }
        m.put("features", features);
        return m;
    }

    // ------------------------------------------------------------------ 激活 / 移除

    /**
     * 校验并保存新的授权码。无效或已过期的授权码不会覆盖现有授权。
     */
    public synchronized Map<String, Object> activate(String licenseKey) {
        if (!configuredKey.isEmpty()) {
            throw new BusinessException("A0400", "当前授权由环境变量 WMDB_LICENSE_KEY 提供，请修改环境变量后重启服务");
        }
        LicensePayload payload;
        try {
            payload = verifier.verify(licenseKey);
        } catch (LicenseException e) {
            throw new BusinessException("A0400", e.getMessage());
        }
        Effective candidate = evaluate(payload, "file");
        if (candidate.state == State.INVALID || candidate.state == State.EXPIRED) {
            throw new BusinessException("A0400", candidate.message);
        }
        writeStoredKey(licenseKey.replaceAll("\\s+", ""));
        effective = candidate;
        log.info("已导入授权 {}：{}，被授权方 {}", payload.getId(), candidate.edition.getDisplayName(), payload.getLicensee());
        return getStatus();
    }

    /**
     * F11: 在线激活 / 续费拉取授权码（将激活码 + 安装标识 + 硬件指纹发往授权中心换取 Ed25519 签名授权码并自动生效）
     */
    public synchronized Map<String, Object> activateOnline(String activationCode, String customServerUrl) {
        if (!configuredKey.isEmpty()) {
            throw new BusinessException("A0400", "当前授权由环境变量 WMDB_LICENSE_KEY 提供，请直接更新环境变量后重启");
        }
        if (activationCode == null || activationCode.trim().isEmpty()) {
            throw new BusinessException("A0400", "请输入在线激活码（或订单兑换码）");
        }
        String endpoint = (customServerUrl != null && !customServerUrl.trim().isEmpty())
                ? customServerUrl.trim()
                : (licenseServerUrl != null ? licenseServerUrl.trim() : "");
        if (endpoint.isEmpty()) {
            throw new BusinessException("A0400", "尚未配置在线授权服务器地址（wmdb.license.server-url），请填入激活服务器 URL 或改用离线授权码导入");
        }
        if (outboundUrlValidator != null) {
            outboundUrlValidator.validateOrThrow(endpoint);
        }
        try {
            RestTemplate rt = new RestTemplate(OutboundUrlValidator.createNoRedirectRequestFactory(5000, 15000));
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            Map<String, Object> req = new LinkedHashMap<>();
            req.put("product", "pacer");
            req.put("activationCode", activationCode.trim());
            req.put("installationId", installationId);
            req.put("hardwareFingerprint", hardwareFingerprint);

            ResponseEntity<String> resp = rt.postForEntity(endpoint, new HttpEntity<>(req, headers), String.class);
            if (!resp.getStatusCode().is2xxSuccessful() || resp.getBody() == null) {
                throw new BusinessException("A0400", "在线激活服务器返回 HTTP " + resp.getStatusCode().value());
            }
            JsonNode root = new ObjectMapper().readTree(resp.getBody());
            String issuedKey = root.path("licenseKey").asText("");
            if (issuedKey.isBlank()) issuedKey = root.path("data").path("licenseKey").asText("");
            if (issuedKey.isBlank()) {
                String msg = root.path("message").asText("激活服务器未返回有效授权码，请核对激活码或设备数配额");
                throw new BusinessException("A0400", msg);
            }
            return activate(issuedKey);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0400", "在线激活请求失败：" + e.getMessage());
        }
    }

    /**
     * B20: 单调时钟高水位防回拨检测（HMAC 签名写入 data/license-clock.dat）
     */
    boolean checkAndRecordClockRollback() {
        Path file = dataDir.resolve(CLOCK_WATERMARK_FILE);
        long nowMs = clock.millis();
        try {
            if (Files.isRegularFile(file)) {
                String raw = Files.readString(file, StandardCharsets.UTF_8).trim();
                String[] parts = raw.split("\\|");
                if (parts.length == 2) {
                    long lastSeen = Long.parseLong(parts[0]);
                    String expectedSig = signClockWatermark(parts[0]);
                    if (expectedSig.equalsIgnoreCase(parts[1])) {
                        if (nowMs + CLOCK_ROLLBACK_TOLERANCE_MS < lastSeen) {
                            log.error("检测到系统时间回拨：now={}, highWaterMark={}", nowMs, lastSeen);
                            return true;
                        }
                        if (nowMs <= lastSeen) {
                            return false;
                        }
                    }
                }
            }
            Files.createDirectories(dataDir);
            String ts = String.valueOf(nowMs);
            Files.writeString(file, ts + "|" + signClockWatermark(ts) + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // 不可写目录时不阻断正常服务启动
        }
        return false;
    }

    private String signClockWatermark(String ts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec((installationId + ":" + hardwareFingerprint).getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(ts.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized Map<String, Object> deactivate() {
        if (!configuredKey.isEmpty()) {
            throw new BusinessException("A0400", "当前授权由环境变量 WMDB_LICENSE_KEY 提供，请修改环境变量后重启服务");
        }
        try {
            Files.deleteIfExists(dataDir.resolve(LICENSE_FILE));
        } catch (IOException e) {
            throw new BusinessException("A0500", "无法删除授权文件：" + e.getMessage());
        }
        reload();
        return getStatus();
    }

    private String readStoredKey() {
        Path file = dataDir.resolve(LICENSE_FILE);
        try {
            return Files.isRegularFile(file) ? Files.readString(file, StandardCharsets.UTF_8).trim() : null;
        } catch (IOException e) {
            log.warn("无法读取授权文件 {}：{}", file.toAbsolutePath(), e.getMessage());
            return null;
        }
    }

    private void writeStoredKey(String key) {
        Path file = dataDir.resolve(LICENSE_FILE);
        try {
            Files.createDirectories(dataDir);
            Path tmp = dataDir.resolve(LICENSE_FILE + ".tmp");
            Files.writeString(tmp, key + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new BusinessException("A0500", "授权码有效，但无法写入数据目录 " + dataDir.toAbsolutePath()
                    + "，请检查目录权限或改用环境变量 WMDB_LICENSE_KEY：" + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 限额与功能

    public void requireFeature(LicenseFeature feature) {
        if (!isFeatureEnabled(feature)) {
            throw new BusinessException("A0402", "「" + feature.getDisplayName() + "」需要"
                    + minimumEditionFor(feature).getDisplayName() + "及以上授权，当前为"
                    + effective.edition.getDisplayName() + "。请在「系统与配置 → 授权管理」导入授权码");
        }
    }

    /**
     * 新增实例前调用。
     */
    public void checkInstanceQuota() {
        int max = effective.maxInstances;
        if (max == Edition.UNLIMITED) return;
        long current = countSafely("SELECT COUNT(*) FROM db_instance");
        if (current >= max) {
            throw new BusinessException("A0402", effective.edition.getDisplayName() + "最多接入 " + max
                    + " 个数据库实例（当前 " + current + " 个）。如需接入更多实例，请升级授权");
        }
    }

    /**
     * 新增启用状态的用户前调用。
     */
    public void checkUserQuota() {
        int max = effective.maxUsers;
        if (max == Edition.UNLIMITED) return;
        long current = countSafely("SELECT COUNT(*) FROM sys_user WHERE status = 1");
        if (current >= max) {
            throw new BusinessException("A0402", effective.edition.getDisplayName() + "最多 " + max
                    + " 个启用用户（当前 " + current + " 个）。请停用不用的账号，或升级授权");
        }
    }

    static Edition minimumEditionFor(LicenseFeature feature) {
        for (Edition e : Edition.values()) {
            if (e.getDefaultFeatures().contains(feature)) return e;
        }
        return Edition.ENTERPRISE;
    }

    /**
     * 直接用 JDBC 计数，绕开 MyBatis 多租户过滤：配额按整个安装计算，而不是按租户。
     */
    private long countSafely(String sql) {
        if (dataSource == null) return 0;
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0;
        } catch (Exception e) {
            log.debug("授权用量统计失败：{}", e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ 内部模型

    private static final class Effective {
        final State state;
        final Edition edition;
        final int maxInstances;
        final int maxUsers;
        final Set<LicenseFeature> features;
        final LicensePayload payload;
        final String message;
        final String source;

        Effective(State state, Edition edition, int maxInstances, int maxUsers, Set<LicenseFeature> features,
                  LicensePayload payload, String message, String source) {
            this.state = state;
            this.edition = edition;
            this.maxInstances = maxInstances;
            this.maxUsers = maxUsers;
            this.features = Collections.unmodifiableSet(features);
            this.payload = payload;
            this.message = message;
            this.source = source;
        }

        static Effective community(State state, LicensePayload payload, String message, String source) {
            Edition c = Edition.COMMUNITY;
            return new Effective(state, c, c.getDefaultMaxInstances(), c.getDefaultMaxUsers(),
                    EnumSet.noneOf(LicenseFeature.class), payload, message, source);
        }
    }
}
