package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.security.DbCredentialCrypto;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 桌面端连接配置与凭据云端加密备份服务。
 * <p>
 * 按 (tenant_id, user_identifier) 严格隔离，服务端落库前强制使用 AES-256-GCM (DbCredentialCrypto)
 * 二次加密，严禁明文落盘或跨账号访问；用户换机登录后即可直接一键同步恢复所有数据库连接与凭据。
 * </p>
 */
@Slf4j
@Service
public class ClientConnectionBackupService {

    public static final int MAX_PAYLOAD_BYTES = 8 * 1024 * 1024; // 8 MB
    public static final String ENCRYPTED_ENVELOPE_FORMAT = "pacer-encrypted-envelope";

    private static final ObjectMapper JSON_INSPECTOR = new ObjectMapper();

    private final JdbcTemplate jdbcTemplate;
    private final DbCredentialCrypto credentialCrypto;
    private volatile boolean tableEnsured = false;

    @Value("${wmdb.client-backup.require-passphrase:false}")
    private boolean requirePassphrase = false;

    public ClientConnectionBackupService(JdbcTemplate jdbcTemplate, DbCredentialCrypto credentialCrypto) {
        this.jdbcTemplate = jdbcTemplate;
        this.credentialCrypto = credentialCrypto;
    }

    public void setRequirePassphrase(boolean requirePassphrase) {
        this.requirePassphrase = requirePassphrase;
    }

    public boolean isRequirePassphrase() {
        return requirePassphrase;
    }

    /**
     * 服务端独立校验备份负载是否为客户端端到端加密信封（pacer-encrypted-envelope），
     * 严禁盲目信任请求体中的 hasSyncPassphrase 布尔字段。
     */
    public static boolean isClientEncryptedEnvelope(String payload) {
        if (payload == null || payload.isBlank()) {
            return false;
        }
        try {
            JsonNode root = JSON_INSPECTOR.readTree(payload);
            if (root == null || !root.isObject()) {
                return false;
            }
            String format = root.path("format").asText("");
            String cipher = root.path("cipher").asText("");
            String ciphertext = root.path("ciphertextB64").asText("");
            String salt = root.path("saltB64").asText("");
            String nonce = root.path("nonceB64").asText("");
            return ENCRYPTED_ENVELOPE_FORMAT.equals(format)
                    && "aes-256-gcm".equalsIgnoreCase(cipher)
                    && !ciphertext.isBlank()
                    && !salt.isBlank()
                    && !nonce.isBlank();
        } catch (Exception ignored) {
            return false;
        }
    }

    private void ensureTable() {
        if (tableEnsured) {
            return;
        }
        synchronized (this) {
            if (tableEnsured) {
                return;
            }
            try {
                jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS client_connection_backup (
                        id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                        tenant_id VARCHAR(50) NOT NULL DEFAULT '1',
                        user_identifier VARCHAR(128) NOT NULL,
                        format_version INT NOT NULL DEFAULT 1,
                        encrypted_payload LONGTEXT NOT NULL,
                        payload_sha256 VARCHAR(64) NOT NULL,
                        device_name VARCHAR(128) DEFAULT NULL,
                        app_version VARCHAR(32) DEFAULT NULL,
                        project_count INT NOT NULL DEFAULT 0,
                        connection_count INT NOT NULL DEFAULT 0,
                        credential_count INT NOT NULL DEFAULT 0,
                        has_sync_passphrase TINYINT(1) NOT NULL DEFAULT 0,
                        revision BIGINT NOT NULL DEFAULT 1,
                        updated_at DATETIME NOT NULL,
                        created_at DATETIME NOT NULL,
                        UNIQUE KEY uk_client_backup_tenant_user (tenant_id, user_identifier)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            } catch (Exception e) {
                log.debug("client_connection_backup ensureTable skipped (likely already migrated): {}", e.getMessage());
            }
            tableEnsured = true;
        }
    }

    private static String normalizePrincipal(String principal) {
        if (principal == null || principal.trim().isEmpty()) {
            throw new BusinessException("A0220", "登录身份无效，请重新登录后再试");
        }
        String clean = principal.trim();
        return clean.length() > 128 ? clean.substring(0, 128) : clean;
    }

    private static String normalizeTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.trim().isEmpty()) ? "1" : tid.trim();
    }

    private static String trimNullable(String value, int maxLen) {
        if (value == null) return null;
        String t = value.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String formatTimestamp(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Timestamp ts) {
            return DateTimeFormatter.ISO_INSTANT.format(ts.toInstant().atOffset(ZoneOffset.UTC));
        }
        return String.valueOf(raw);
    }

    public BackupMetaDTO getMeta(String principal) {
        ensureTable();
        String user = normalizePrincipal(principal);
        String tenantId = normalizeTenantId();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                """
                SELECT format_version, payload_sha256, device_name, app_version,
                       project_count, connection_count, credential_count,
                       has_sync_passphrase, revision, updated_at
                FROM client_connection_backup
                WHERE tenant_id = ? AND user_identifier = ?
                """,
                tenantId, user
        );
        if (rows.isEmpty()) {
            return BackupMetaDTO.builder()
                    .exists(false)
                    .formatVersion(1)
                    .projectCount(0)
                    .connectionCount(0)
                    .credentialCount(0)
                    .hasSyncPassphrase(false)
                    .revision(0L)
                    .build();
        }
        return toMetaDto(rows.get(0));
    }

    public BackupDownloadDTO download(String principal) {
        ensureTable();
        String user = normalizePrincipal(principal);
        String tenantId = normalizeTenantId();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                """
                SELECT format_version, encrypted_payload, payload_sha256, device_name, app_version,
                       project_count, connection_count, credential_count,
                       has_sync_passphrase, revision, updated_at
                FROM client_connection_backup
                WHERE tenant_id = ? AND user_identifier = ?
                """,
                tenantId, user
        );
        if (rows.isEmpty()) {
            return BackupDownloadDTO.builder()
                    .exists(false)
                    .formatVersion(1)
                    .projectCount(0)
                    .connectionCount(0)
                    .credentialCount(0)
                    .hasSyncPassphrase(false)
                    .revision(0L)
                    .payload(null)
                    .build();
        }

        Map<String, Object> row = rows.get(0);
        String encrypted = row.get("encrypted_payload") != null ? String.valueOf(row.get("encrypted_payload")) : "";
        String decrypted = encrypted.isEmpty() ? "" : credentialCrypto.decrypt(encrypted);

        BackupMetaDTO meta = toMetaDto(row);
        String expectedSha = meta.getPayloadSha256();
        if (expectedSha != null && !expectedSha.isBlank()) {
            String actualSha = sha256Hex(decrypted);
            boolean digestOk = MessageDigest.isEqual(
                    expectedSha.trim().toLowerCase().getBytes(StandardCharsets.UTF_8),
                    actualSha.getBytes(StandardCharsets.UTF_8)
            );
            if (!digestOk) {
                log.error("[ClientBackup] SHA-256 integrity verification failed for user={} tenant={}", user, tenantId);
                throw new BusinessException("A0500", "云端连接备份完整性校验失败（SHA-256 不匹配），已拦截加载");
            }
        }
        return BackupDownloadDTO.builder()
                .exists(true)
                .formatVersion(meta.getFormatVersion())
                .payloadSha256(meta.getPayloadSha256())
                .deviceName(meta.getDeviceName())
                .appVersion(meta.getAppVersion())
                .projectCount(meta.getProjectCount())
                .connectionCount(meta.getConnectionCount())
                .credentialCount(meta.getCredentialCount())
                .hasSyncPassphrase(meta.isHasSyncPassphrase())
                .revision(meta.getRevision())
                .updatedAt(meta.getUpdatedAt())
                .payload(decrypted)
                .build();
    }

    public BackupMetaDTO saveBackup(String principal, BackupUploadRequest req) {
        return saveBackup(principal, req, null);
    }

    public BackupMetaDTO saveBackup(String principal, BackupUploadRequest req, String clientIp) {
        ensureTable();
        String user = normalizePrincipal(principal);
        String tenantId = normalizeTenantId();

        if (req == null || req.getPayload() == null || req.getPayload().trim().isEmpty()) {
            throw new BusinessException("A0400", "备份内容不能为空");
        }
        byte[] rawBytes = req.getPayload().getBytes(StandardCharsets.UTF_8);
        if (rawBytes.length > MAX_PAYLOAD_BYTES) {
            throw new BusinessException("A0400", "备份数据超过 8MB 上限，请精简后再上传");
        }

        boolean envelopeDetected = isClientEncryptedEnvelope(req.getPayload());
        if (Boolean.TRUE.equals(req.getHasSyncPassphrase()) && !envelopeDetected) {
            throw new BusinessException("A0400", "备份声明为端到端口令加密，但负载并非合法加密信封，已拒绝保存");
        }
        if (requirePassphrase && !envelopeDetected) {
            throw new BusinessException("A0400", "企业安全策略要求云端连接备份必须启用端到端同步加密口令（pacer-encrypted-envelope）");
        }

        int formatVersion = req.getFormatVersion() != null && req.getFormatVersion() > 0 ? req.getFormatVersion() : 1;
        int projectCount = Math.max(0, req.getProjectCount() != null ? req.getProjectCount() : 0);
        int connectionCount = Math.max(0, req.getConnectionCount() != null ? req.getConnectionCount() : 0);
        int credentialCount = Math.max(0, req.getCredentialCount() != null ? req.getCredentialCount() : 0);
        boolean hasSyncPassphrase = envelopeDetected;
        String deviceName = trimNullable(req.getDeviceName(), 128);
        String appVersion = trimNullable(req.getAppVersion(), 32);

        String payloadSha256 = sha256Hex(req.getPayload());
        String encrypted = credentialCrypto.encrypt(req.getPayload());
        Timestamp now = Timestamp.from(Instant.now());

        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
                "SELECT id, revision FROM client_connection_backup WHERE tenant_id = ? AND user_identifier = ?",
                tenantId, user
        );

        long nextRevision;
        if (existing.isEmpty()) {
            nextRevision = 1L;
            jdbcTemplate.update(
                    """
                    INSERT INTO client_connection_backup (
                        tenant_id, user_identifier, format_version, encrypted_payload, payload_sha256,
                        device_name, app_version, project_count, connection_count, credential_count,
                        has_sync_passphrase, revision, updated_at, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    tenantId, user, formatVersion, encrypted, payloadSha256,
                    deviceName, appVersion, projectCount, connectionCount, credentialCount,
                    hasSyncPassphrase ? 1 : 0, nextRevision, now, now
            );
        } else {
            long prevRev = ((Number) existing.get(0).get("revision")).longValue();
            nextRevision = prevRev + 1L;
            jdbcTemplate.update(
                    """
                    UPDATE client_connection_backup
                    SET format_version = ?, encrypted_payload = ?, payload_sha256 = ?,
                        device_name = ?, app_version = ?, project_count = ?, connection_count = ?,
                        credential_count = ?, has_sync_passphrase = ?, revision = ?, updated_at = ?
                    WHERE tenant_id = ? AND user_identifier = ?
                    """,
                    formatVersion, encrypted, payloadSha256,
                    deviceName, appVersion, projectCount, connectionCount,
                    credentialCount, hasSyncPassphrase ? 1 : 0, nextRevision, now,
                    tenantId, user
            );
        }

        recordAuditSafe(tenantId, user, "CLIENT_BACKUP_UPLOAD",
                String.format("上传客户端连接配置云端加密备份（%d 个项目，%d 个连接，%d 条凭据，版本 #%d，E2E=%s）",
                        projectCount, connectionCount, credentialCount, nextRevision, hasSyncPassphrase),
                clientIp);

        return BackupMetaDTO.builder()
                .exists(true)
                .formatVersion(formatVersion)
                .payloadSha256(payloadSha256)
                .deviceName(deviceName)
                .appVersion(appVersion)
                .projectCount(projectCount)
                .connectionCount(connectionCount)
                .credentialCount(credentialCount)
                .hasSyncPassphrase(hasSyncPassphrase)
                .revision(nextRevision)
                .updatedAt(formatTimestamp(now))
                .build();
    }

    public boolean deleteBackup(String principal) {
        return deleteBackup(principal, null);
    }

    public boolean deleteBackup(String principal, String clientIp) {
        ensureTable();
        String user = normalizePrincipal(principal);
        String tenantId = normalizeTenantId();

        int deleted = jdbcTemplate.update(
                "DELETE FROM client_connection_backup WHERE tenant_id = ? AND user_identifier = ?",
                tenantId, user
        );
        if (deleted > 0) {
            recordAuditSafe(tenantId, user, "CLIENT_BACKUP_DELETE", "清空客户端连接配置云端备份", clientIp);
        }
        return deleted > 0;
    }

    private BackupMetaDTO toMetaDto(Map<String, Object> row) {
        Object passFlag = row.get("has_sync_passphrase");
        boolean hasPass = passFlag instanceof Boolean b
                ? b
                : (passFlag instanceof Number n && n.intValue() != 0);
        return BackupMetaDTO.builder()
                .exists(true)
                .formatVersion(row.get("format_version") instanceof Number n ? n.intValue() : 1)
                .payloadSha256(row.get("payload_sha256") != null ? String.valueOf(row.get("payload_sha256")) : null)
                .deviceName(row.get("device_name") != null ? String.valueOf(row.get("device_name")) : null)
                .appVersion(row.get("app_version") != null ? String.valueOf(row.get("app_version")) : null)
                .projectCount(row.get("project_count") instanceof Number n ? n.intValue() : 0)
                .connectionCount(row.get("connection_count") instanceof Number n ? n.intValue() : 0)
                .credentialCount(row.get("credential_count") instanceof Number n ? n.intValue() : 0)
                .hasSyncPassphrase(hasPass)
                .revision(row.get("revision") instanceof Number n ? n.longValue() : 1L)
                .updatedAt(formatTimestamp(row.get("updated_at")))
                .build();
    }

    private void recordAuditSafe(String tenantId, String username, String op, String details, String clientIp) {
        try {
            long tid = 1L;
            try {
                tid = Long.parseLong(tenantId);
            } catch (NumberFormatException ignored) {
            }
            String resolvedIp = trimNullable(clientIp, 64);
            if (resolvedIp == null) {
                resolvedIp = "127.0.0.1";
            }
            jdbcTemplate.update(
                    "INSERT INTO sys_audit_log (tenant_id, username, resource_type, operation, details, ip_address, result, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    tid, username, "PACER_CLIENT_BACKUP", op, details, resolvedIp, "SUCCESS", Timestamp.from(Instant.now())
            );
        } catch (Exception ignored) {
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BackupMetaDTO {
        private boolean exists;
        private int formatVersion;
        private String payloadSha256;
        private String deviceName;
        private String appVersion;
        private int projectCount;
        private int connectionCount;
        private int credentialCount;
        private boolean hasSyncPassphrase;
        private long revision;
        private String updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BackupDownloadDTO {
        private boolean exists;
        private int formatVersion;
        private String payloadSha256;
        private String deviceName;
        private String appVersion;
        private int projectCount;
        private int connectionCount;
        private int credentialCount;
        private boolean hasSyncPassphrase;
        private long revision;
        private String updatedAt;
        private String payload;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BackupUploadRequest {
        private Integer formatVersion;
        private String payload;
        private String deviceName;
        private String appVersion;
        private Integer projectCount;
        private Integer connectionCount;
        private Integer credentialCount;
        private Boolean hasSyncPassphrase;
    }
}
