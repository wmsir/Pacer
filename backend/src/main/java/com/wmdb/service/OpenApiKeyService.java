package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.OpenApiKeyMapper;
import com.wmdb.model.OpenApiKey;
import com.wmdb.security.DbCredentialCrypto;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.*;

/**
 * OpenAPI 密钥生命周期管理服务（B17）
 */
@Slf4j
@Service
public class OpenApiKeyService {

    public static final Set<String> VALID_SCOPES = Set.of(
            "instances:read", "tickets:read", "tickets:write"
    );
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String ALPHANUM = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";

    private final OpenApiKeyMapper openApiKeyMapper;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final JdbcTemplate jdbcTemplate;

    @org.springframework.beans.factory.annotation.Value("${spring.flyway.enabled:true}")
    private boolean flywayEnabled = true;

    public OpenApiKeyService(OpenApiKeyMapper openApiKeyMapper,
                             DbCredentialCrypto dbCredentialCrypto,
                             @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        this.openApiKeyMapper = openApiKeyMapper;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void ensureTable() {
        if (flywayEnabled || jdbcTemplate == null) return;
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS open_api_key (
                      id bigint NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      tenant_id varchar(50) NOT NULL DEFAULT '1',
                      name varchar(100) NOT NULL,
                      access_key varchar(64) NOT NULL,
                      secret_key_cipher varchar(512) NOT NULL,
                      principal varchar(100) NOT NULL,
                      scopes varchar(255) DEFAULT 'instances:read,tickets:read,tickets:write',
                      ip_whitelist varchar(500),
                      status int DEFAULT 1,
                      expires_at datetime,
                      last_used_at datetime,
                      created_by varchar(100),
                      created_at datetime DEFAULT CURRENT_TIMESTAMP,
                      updated_at datetime DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_openapi_ak (access_key),
                      KEY idx_openapi_tenant_status (tenant_id, status)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
        } catch (Exception e) {
            log.debug("[OpenApiKeyService] 建表检查已跳过: {}", e.getMessage());
        }
    }

    public List<OpenApiKey> listKeys() {
        return openApiKeyMapper.selectList(new QueryWrapper<OpenApiKey>()
                .eq("tenant_id", TenantContextHolder.getTenantId())
                .orderByDesc("id"));
    }

    public CreateOrRotateResult createKey(String name, String principal, String scopes, String ipWhitelist,
                                          Date expiresAt, String createdBy) {
        if (name == null || name.isBlank()) {
            throw new BusinessException("A0400", "密钥名称不能为空");
        }
        if (principal == null || principal.isBlank()) {
            throw new BusinessException("A0400", "请绑定一个有效的平台用户名 (principal)");
        }
        String normalizedScopes = normalizeScopes(scopes);
        validateIpWhitelist(ipWhitelist);

        String ak = "ak_" + randomToken(24);
        String rawSk = "sk_" + randomToken(40);

        Date now = new Date();
        OpenApiKey entity = OpenApiKey.builder()
                .tenantId(TenantContextHolder.getTenantId())
                .name(name.trim())
                .accessKey(ak)
                .secretKeyCipher(dbCredentialCrypto.encrypt(rawSk))
                .principal(principal.trim())
                .scopes(normalizedScopes)
                .ipWhitelist(ipWhitelist != null ? ipWhitelist.trim() : "")
                .status(1)
                .expiresAt(expiresAt)
                .createdBy(createdBy)
                .createdAt(now)
                .updatedAt(now)
                .build();
        openApiKeyMapper.insert(entity);
        return CreateOrRotateResult.builder()
                .key(entity)
                .plainSecretKey(rawSk)
                .build();
    }

    public CreateOrRotateResult rotateSecret(Long id) {
        OpenApiKey entity = openApiKeyMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException("A0404", "指定的 OpenAPI 密钥不存在");
        }
        String newSk = "sk_" + randomToken(40);
        entity.setSecretKeyCipher(dbCredentialCrypto.encrypt(newSk));
        entity.setUpdatedAt(new Date());
        openApiKeyMapper.updateById(entity);
        return CreateOrRotateResult.builder()
                .key(entity)
                .plainSecretKey(newSk)
                .build();
    }

    public OpenApiKey updateKey(Long id, String name, String principal, String scopes, String ipWhitelist,
                                Date expiresAt, Integer status) {
        OpenApiKey entity = openApiKeyMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException("A0404", "指定的 OpenAPI 密钥不存在");
        }
        if (name != null && !name.isBlank()) entity.setName(name.trim());
        if (principal != null && !principal.isBlank()) entity.setPrincipal(principal.trim());
        if (scopes != null) entity.setScopes(normalizeScopes(scopes));
        if (ipWhitelist != null) {
            validateIpWhitelist(ipWhitelist);
            entity.setIpWhitelist(ipWhitelist.trim());
        }
        entity.setExpiresAt(expiresAt);
        if (status != null) entity.setStatus(status == 1 ? 1 : 0);
        entity.setUpdatedAt(new Date());
        openApiKeyMapper.updateById(entity);
        return entity;
    }

    public void revokeKey(Long id) {
        OpenApiKey entity = openApiKeyMapper.selectById(id);
        if (entity == null) {
            throw new BusinessException("A0404", "指定的 OpenAPI 密钥不存在");
        }
        entity.setStatus(0);
        entity.setUpdatedAt(new Date());
        openApiKeyMapper.updateById(entity);
    }

    public void deleteKey(Long id) {
        openApiKeyMapper.deleteById(id);
    }

    public ResolvedClient findActiveClient(String accessKey) {
        if (accessKey == null || accessKey.isBlank()) {
            return null;
        }
        try {
            OpenApiKey key = openApiKeyMapper.selectOne(new QueryWrapper<OpenApiKey>()
                    .eq("access_key", accessKey.trim())
                    .last("LIMIT 1"));
            if (key == null || key.getStatus() == null || key.getStatus() != 1) {
                return null;
            }
            if (key.getExpiresAt() != null && key.getExpiresAt().before(new Date())) {
                return null;
            }
            String secret = dbCredentialCrypto.decrypt(key.getSecretKeyCipher());
            return ResolvedClient.builder()
                    .id(key.getId())
                    .accessKey(key.getAccessKey())
                    .secretKey(secret)
                    .tenantId(key.getTenantId() != null ? key.getTenantId() : "1")
                    .principal(key.getPrincipal())
                    .scopes(parseScopes(key.getScopes()))
                    .ipWhitelist(key.getIpWhitelist())
                    .dbManaged(true)
                    .build();
        } catch (Exception e) {
            log.warn("[OpenApiKeyService] 查询 OpenAPI Key 失败: {}", e.getMessage());
            return null;
        }
    }

    public void touchLastUsed(Long keyId) {
        if (keyId == null) return;
        try {
            OpenApiKey patch = new OpenApiKey();
            patch.setId(keyId);
            patch.setLastUsedAt(new Date());
            openApiKeyMapper.updateById(patch);
        } catch (Exception ignored) {
        }
    }

    public static Set<String> parseScopes(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return VALID_SCOPES;
        }
        Set<String> result = new LinkedHashSet<>();
        for (String part : scopes.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result.isEmpty() ? VALID_SCOPES : result;
    }

    public static String normalizeScopes(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return "instances:read,tickets:read,tickets:write";
        }
        List<String> valid = new ArrayList<>();
        for (String part : scopes.split(",")) {
            String s = part.trim().toLowerCase(Locale.ROOT);
            if (s.isEmpty()) continue;
            if (!VALID_SCOPES.contains(s)) {
                throw new BusinessException("A0400", "不支持的 OpenAPI 权限范围: " + s + "（可选值：" + String.join(", ", VALID_SCOPES) + "）");
            }
            if (!valid.contains(s)) {
                valid.add(s);
            }
        }
        if (valid.isEmpty()) {
            throw new BusinessException("A0400", "请至少选择一项 OpenAPI 权限范围");
        }
        return String.join(",", valid);
    }

    public static void validateIpWhitelist(String ipWhitelist) {
        if (ipWhitelist == null || ipWhitelist.isBlank()) {
            return;
        }
        for (String entry : ipWhitelist.split(",")) {
            String item = entry.trim();
            if (item.isEmpty()) continue;
            String[] parts = item.split("/");
            if (parts.length > 2) {
                throw new BusinessException("A0400", "IP 白名单格式非法: " + item);
            }
            try {
                InetAddress addr = InetAddress.getByName(parts[0].trim());
                if (parts.length == 2) {
                    int prefix = Integer.parseInt(parts[1].trim());
                    int maxBits = addr.getAddress().length * 8;
                    if (prefix < 0 || prefix > maxBits) {
                        throw new BusinessException("A0400", "CIDR 掩码位数超出范围: " + item);
                    }
                }
            } catch (BusinessException be) {
                throw be;
            } catch (Exception e) {
                throw new BusinessException("A0400", "IP 白名单地址无效: " + item);
            }
        }
    }

    public static boolean isIpAllowed(String clientIp, String ipWhitelist) {
        if (ipWhitelist == null || ipWhitelist.isBlank()) {
            return true;
        }
        if (clientIp == null || clientIp.isBlank()) {
            return false;
        }
        try {
            InetAddress clientAddr = InetAddress.getByName(clientIp.trim());
            byte[] clientBytes = clientAddr.getAddress();
            for (String entry : ipWhitelist.split(",")) {
                String item = entry.trim();
                if (item.isEmpty()) continue;
                String[] parts = item.split("/");
                InetAddress ruleAddr = InetAddress.getByName(parts[0].trim());
                byte[] ruleBytes = ruleAddr.getAddress();
                if (ruleBytes.length != clientBytes.length) {
                    continue;
                }
                int prefixBits = parts.length == 2 ? Integer.parseInt(parts[1].trim()) : ruleBytes.length * 8;
                if (matchesPrefix(clientBytes, ruleBytes, prefixBits)) {
                    return true;
                }
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    private static boolean matchesPrefix(byte[] a, byte[] b, int prefixBits) {
        int fullBytes = prefixBits / 8;
        int remBits = prefixBits % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (a[i] != b[i]) return false;
        }
        if (remBits > 0) {
            int mask = (-1) << (8 - remBits);
            return (a[fullBytes] & mask) == (b[fullBytes] & mask);
        }
        return true;
    }

    private static String randomToken(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHANUM.charAt(SECURE_RANDOM.nextInt(ALPHANUM.length())));
        }
        return sb.toString();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreateOrRotateResult {
        private OpenApiKey key;
        private String plainSecretKey;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ResolvedClient {
        private Long id;
        private String accessKey;
        private String secretKey;
        private String tenantId;
        private String principal;
        private Set<String> scopes;
        private String ipWhitelist;
        private boolean dbManaged;
    }
}
