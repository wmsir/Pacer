package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.KmsKeyRotationJobMapper;
import com.wmdb.mapper.KmsKeyVersionMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.KmsKeyRotationJob;
import com.wmdb.model.KmsKeyVersion;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.ExternalKmsProviderService;
import com.wmdb.security.KmsKeyRing;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * KMS 版本化信封密钥环生命周期管理与在线无感密钥轮换服务（P3）
 * <p>
 * 1. 启动时从 {@code kms_key_version} 加载全量历史及当前激活密钥，经主密钥 KEK 解封后装入内存密钥环；
 * 2. 在线轮换时生成新版本 256-bit DEK 并先激活写入，保留全部旧版本 DEK 以确保业务零停机平滑解密；
 * 3. 遍历重加密全部数据库实例凭据与云端客户端连接加密备份，完整记录轮换任务与防篡改审计轨迹。
 * </p>
 */
@Slf4j
@Service
public class KmsKeyRingService {

    private final KmsKeyRing kmsKeyRing;
    private final DbCredentialCrypto dbCredentialCrypto;
    private final KmsKeyVersionMapper keyVersionMapper;
    private final KmsKeyRotationJobMapper rotationJobMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final JdbcTemplate jdbcTemplate;
    private final AuditChainService auditChainService;
    private final List<KmsKeyRing.ExternalKmsProvider> externalProviders;
    private final ReentrantLock rotationLock = new ReentrantLock();

    @Autowired(required = false)
    private ExternalKmsProviderService externalKmsProviderService;

    @Autowired
    public KmsKeyRingService(KmsKeyRing kmsKeyRing,
                             DbCredentialCrypto dbCredentialCrypto,
                             KmsKeyVersionMapper keyVersionMapper,
                             KmsKeyRotationJobMapper rotationJobMapper,
                             DbInstanceMapper dbInstanceMapper,
                             @Autowired(required = false) JdbcTemplate jdbcTemplate,
                             @Autowired(required = false) AuditChainService auditChainService,
                             @Autowired(required = false) List<KmsKeyRing.ExternalKmsProvider> externalProviders) {
        this.kmsKeyRing = kmsKeyRing;
        this.dbCredentialCrypto = dbCredentialCrypto;
        this.keyVersionMapper = keyVersionMapper;
        this.rotationJobMapper = rotationJobMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.auditChainService = auditChainService;
        this.externalProviders = externalProviders != null ? externalProviders : Collections.emptyList();
    }

    @PostConstruct
    public void loadKeyRingOnStartup() {
        kmsKeyRing.setLegacyCrypto(dbCredentialCrypto);
        try {
            List<KmsKeyVersion> versions = keyVersionMapper.selectList(
                    new QueryWrapper<KmsKeyVersion>().orderByAsc("key_version"));
            if (versions == null || versions.isEmpty()) {
                log.info("[KMS] No versioned DEK found in kms_key_version; running in legacy v0 compatibility mode until first rotation.");
                return;
            }
            int loaded = 0;
            for (KmsKeyVersion kv : versions) {
                if (kv == null || kv.getKeyVersion() == null || kv.getWrappedDek() == null || kv.getWrappedDek().isBlank()) {
                    continue;
                }
                try {
                    byte[] rawDek = unwrapDek(kv.getProviderType(), kv.getWrappedDek(), kv.getExternalKeyRef());
                    boolean isActive = "ACTIVE".equalsIgnoreCase(kv.getStatus());
                    kmsKeyRing.registerKeyVersion(kv.getKeyVersion(), rawDek, isActive);
                    Arrays.fill(rawDek, (byte) 0);
                    loaded++;
                } catch (Exception ex) {
                    log.error("[KMS] Failed to unwrap DEK version v{}: {}", kv.getKeyVersion(), ex.getMessage());
                }
            }
            log.info("[KMS] Loaded {} versioned DEK(s) into key ring; activeVersion=v{}", loaded, kmsKeyRing.getActiveVersion());
        } catch (Exception e) {
            log.warn("[KMS] Key ring startup hydration skipped (table may not be migrated yet): {}", e.getMessage());
        }
    }

    /**
     * 获取当前密钥环状态、历史版本清单（仅含指纹，绝不暴露原始密钥字节）、实例密文版本分布与近期轮换任务。
     */
    public Map<String, Object> getStatus() {
        List<KmsKeyVersion> keys = keyVersionMapper.selectList(
                new QueryWrapper<KmsKeyVersion>().orderByDesc("key_version"));
        if (keys == null) keys = Collections.emptyList();

        List<KmsKeyRotationJob> jobs = rotationJobMapper.selectList(
                new QueryWrapper<KmsKeyRotationJob>().orderByDesc("id").last("LIMIT 20"));
        if (jobs == null) jobs = Collections.emptyList();

        Map<String, Integer> instanceBreakdown = new LinkedHashMap<>();
        try {
            List<DbInstance> instances = dbInstanceMapper.selectList(new QueryWrapper<>());
            if (instances != null) {
                for (DbInstance inst : instances) {
                    if (inst == null || inst.getPasswordCipher() == null || inst.getPasswordCipher().isBlank()) {
                        continue;
                    }
                    OptionalInt ver = KmsKeyRing.extractVersion(inst.getPasswordCipher());
                    String label = ver.isPresent() ? ("v" + ver.getAsInt()) : "legacy";
                    instanceBreakdown.merge(label, 1, Integer::sum);
                }
            }
        } catch (Exception e) {
            log.debug("Inspect db_instance cipher version breakdown skipped: {}", e.getMessage());
        }

        int activeVer = kmsKeyRing.getActiveVersion();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("activeVersion", activeVer);
        resp.put("keyFormat", activeVer >= 1 ? ("GCM:v" + activeVer + ":<ciphertext>") : "GCM:<legacy-v0>");
        resp.put("loadedVersions", new ArrayList<>(kmsKeyRing.getLoadedVersions()));
        resp.put("versions", keys);
        resp.put("keyVersions", keys);
        resp.put("keys", keys);
        resp.put("jobs", jobs);
        resp.put("rotationJobs", jobs);
        resp.put("recentJobs", jobs);
        resp.put("instanceVersionBreakdown", instanceBreakdown);
        return resp;
    }

    /**
     * 在线无感轮换数据加密密钥 (DEK) 并全量重加密数据库实例凭据与云端客户端连接备份。
     */
    public Map<String, Object> rotateAndReencrypt(SysUser operator, String remark, String externalKeyRef) {
        rotationLock.lock();
        try {
            kmsKeyRing.setLegacyCrypto(dbCredentialCrypto);
            String opUser = (operator != null && operator.getUsername() != null && !operator.getUsername().isBlank())
                    ? operator.getUsername().trim() : "admin";

            int fromVersion = kmsKeyRing.getActiveVersion();
            int maxDbVersion = resolveMaxDbKeyVersion();
            int toVersion = Math.max(fromVersion, maxDbVersion) + 1;

            byte[] newDek = KmsKeyRing.generateRandomDek256();
            String fingerprint = KmsKeyRing.computeKeyFingerprint(newDek);
            String cleanExtRef = (externalKeyRef != null && !externalKeyRef.isBlank()) ? externalKeyRef.trim() : null;
            KmsKeyRing.ExternalKmsProvider extProvider = findExternalProvider(cleanExtRef);
            String providerType = extProvider != null ? extProvider.providerType() : KmsKeyRing.PROVIDER_LOCAL_ENVELOPE;
            String wrappedDek = wrapDek(extProvider, newDek, cleanExtRef);

            Date now = new Date();
            String keyAlias = "pacer-dek-v" + toVersion;

            // 1. 先将历史 ACTIVE 版本置为 RETIRED（但保留内存密钥环中的解密能力以保证零停机）
            keyVersionMapper.update(null, new UpdateWrapper<KmsKeyVersion>()
                    .eq("status", "ACTIVE")
                    .set("status", "RETIRED")
                    .set("rotated_at", now));

            // 2. 持久化新版本 DEK 元数据与信封密文，并激活到内存密钥环
            KmsKeyVersion newKeyRow = KmsKeyVersion.builder()
                    .keyVersion(toVersion)
                    .keyAlias(keyAlias)
                    .providerType(providerType)
                    .externalKeyRef(cleanExtRef)
                    .wrappedDek(wrappedDek)
                    .keyFingerprint(fingerprint)
                    .status("ACTIVE")
                    .createdBy(opUser)
                    .createdAt(now)
                    .build();
            keyVersionMapper.insert(newKeyRow);
            kmsKeyRing.registerKeyVersion(toVersion, newDek, true);
            Arrays.fill(newDek, (byte) 0);

            // 3. 创建轮换作业记录
            KmsKeyRotationJob job = KmsKeyRotationJob.builder()
                    .fromVersion(fromVersion)
                    .toVersion(toVersion)
                    .operatorUsername(opUser)
                    .instancesReencrypted(0)
                    .backupsReencrypted(0)
                    .failedCount(0)
                    .status("RUNNING")
                    .remark(remark != null && !remark.isBlank() ? remark.trim() : "在线无感密钥轮换")
                    .startedAt(now)
                    .build();
            rotationJobMapper.insert(job);

            int instancesOk = 0;
            int backupsOk = 0;
            int failed = 0;

            // 4. 重加密全部纳管数据库实例密码密文
            List<DbInstance> instances = dbInstanceMapper.selectList(new QueryWrapper<>());
            if (instances != null) {
                for (DbInstance inst : instances) {
                    if (inst == null || inst.getPasswordCipher() == null || inst.getPasswordCipher().isBlank()) {
                        continue;
                    }
                    try {
                        String plain = kmsKeyRing.decryptVersioned(inst.getPasswordCipher());
                        String reEncrypted = kmsKeyRing.encryptVersioned(plain);
                        inst.setPasswordCipher(reEncrypted);
                        dbInstanceMapper.updateById(inst);
                        instancesOk++;
                    } catch (Exception ex) {
                        failed++;
                        log.error("[KMS] Failed to re-encrypt DbInstance id={}: {}", inst.getId(), ex.getMessage());
                    }
                }
            }

            // 5. 重加密全部桌面端云备份密文载荷
            if (jdbcTemplate != null) {
                try {
                    List<Map<String, Object>> backupRows = jdbcTemplate.queryForList(
                            "SELECT id, encrypted_payload FROM client_connection_backup");
                    for (Map<String, Object> row : backupRows) {
                        Object idObj = row.get("id");
                        Object payloadObj = row.get("encrypted_payload");
                        if (idObj == null || payloadObj == null) continue;
                        String cipher = String.valueOf(payloadObj);
                        if (cipher.isBlank()) continue;
                        try {
                            String plain = kmsKeyRing.decryptVersioned(cipher);
                            String reEncrypted = kmsKeyRing.encryptVersioned(plain);
                            jdbcTemplate.update(
                                    "UPDATE client_connection_backup SET encrypted_payload = ? WHERE id = ?",
                                    reEncrypted, ((Number) idObj).longValue());
                            backupsOk++;
                        } catch (Exception ex) {
                            failed++;
                            log.error("[KMS] Failed to re-encrypt client_connection_backup id={}: {}", idObj, ex.getMessage());
                        }
                    }
                } catch (Exception e) {
                    log.debug("[KMS] Re-encrypt client_connection_backup skipped: {}", e.getMessage());
                }
            }

            job.setInstancesReencrypted(instancesOk);
            job.setBackupsReencrypted(backupsOk);
            job.setFailedCount(failed);
            job.setStatus(failed == 0 ? "COMPLETED" : "PARTIAL_FAILED");
            job.setFinishedAt(new Date());
            rotationJobMapper.updateById(job);

            recordAuditSafe(opUser, "KMS_ROTATE",
                    String.format("v%d -> v%d (alias=%s, fingerprint=%s, instances=%d, backups=%d, failed=%d)",
                            fromVersion, toVersion, keyAlias, fingerprint.substring(0, 16), instancesOk, backupsOk, failed));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("job", job);
            result.put("fromVersion", fromVersion);
            result.put("newVersion", toVersion);
            result.put("activeVersion", toVersion);
            result.put("keyAlias", keyAlias);
            result.put("keyFingerprint", fingerprint);
            result.put("providerType", providerType);
            return result;
        } finally {
            rotationLock.unlock();
        }
    }

    private int resolveMaxDbKeyVersion() {
        KmsKeyVersion latest = keyVersionMapper.selectOne(
                new QueryWrapper<KmsKeyVersion>().orderByDesc("key_version").last("LIMIT 1"));
        return (latest != null && latest.getKeyVersion() != null) ? latest.getKeyVersion() : 0;
    }

    private KmsKeyRing.ExternalKmsProvider findExternalProvider(String externalKeyRef) {
        if (externalKmsProviderService != null && externalKmsProviderService.isExternalProviderActive()) {
            return externalKmsProviderService;
        }
        if (externalKeyRef == null || externalKeyRef.isBlank() || externalProviders.isEmpty()) {
            return null;
        }
        return externalProviders.get(0);
    }

    private String wrapDek(KmsKeyRing.ExternalKmsProvider extProvider, byte[] rawDek, String externalKeyRef) {
        if (extProvider != null) {
            return extProvider.wrapDek(rawDek, externalKeyRef);
        }
        return KmsKeyRing.wrapDekWithMaster(rawDek, dbCredentialCrypto);
    }

    private byte[] unwrapDek(String providerType, String wrappedDek, String externalKeyRef) {
        if (providerType != null && !KmsKeyRing.PROVIDER_LOCAL_ENVELOPE.equalsIgnoreCase(providerType)) {
            if (externalKmsProviderService != null && externalKmsProviderService.supportsProviderType(providerType)) {
                return externalKmsProviderService.unwrapDekForProvider(providerType, wrappedDek, externalKeyRef);
            }
            for (KmsKeyRing.ExternalKmsProvider p : externalProviders) {
                if (providerType.equalsIgnoreCase(p.providerType())) {
                    return p.unwrapDek(wrappedDek, externalKeyRef);
                }
            }
            throw new IllegalStateException("External KMS provider [" + providerType + "] is not registered");
        }
        return KmsKeyRing.unwrapDekWithMaster(wrappedDek, dbCredentialCrypto);
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [KMS] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append KMS audit log skipped: {}", e.getMessage());
        }
    }
}
