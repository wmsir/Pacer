package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.SysUser;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 外部组织架构同步对接服务
 * <p>
 * 接收外部企业级系统（如 OA/HR/LDAP）的用户推送，过滤并同步至本地 RBAC 体系，并与
 * {@link HrDirectorySyncService} / {@link ScimLifecycleService} 保持一致的外部标识收敛与转岗/离职治理语义：
 * 严禁明文持久化或按明文长期索引身份证号（{@code id_card}），统一收敛为加盐 SHA-256 摘要（{@code ext_id_digest}）
 * 存入 {@code external_id} 并派生确定性安全用户名。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class ExternalSyncService {

    public static final String AUTH_SOURCE_HR_SYNC = "HR_SYNC";
    private static final String DEFAULT_DIGEST_SALT = "pacer-ext-sync-v1";
    private static final Pattern CHINA_ID_CARD_LIKE = Pattern.compile("^[1-9]\\d{5}(?:19|20)\\d{2}\\d{4}\\d{3}[\\dXx]$");
    private static final Pattern SAFE_USERNAME = Pattern.compile("^[A-Za-z0-9._@-]{2,64}$");

    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final com.wmdb.license.LicenseService licenseService;

    @Value("${wmdb.sync.id-digest-salt:pacer-ext-sync-v1}")
    private String idDigestSalt = DEFAULT_DIGEST_SALT;

    @Lazy
    @Autowired(required = false)
    private ScimLifecycleService scimLifecycleService;

    @Lazy
    @Autowired(required = false)
    private AuditChainService auditChainService;

    public ExternalSyncService(SysUserMapper sysUserMapper, PasswordEncoder passwordEncoder,
                               com.wmdb.license.LicenseService licenseService) {
        this.licenseService = licenseService;
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
    }

    public void setIdDigestSalt(String idDigestSalt) {
        this.idDigestSalt = (idDigestSalt != null && !idDigestSalt.isBlank()) ? idDigestSalt.trim() : DEFAULT_DIGEST_SALT;
    }

    public void setScimLifecycleService(ScimLifecycleService scimLifecycleService) {
        this.scimLifecycleService = scimLifecycleService;
    }

    public void setAuditChainService(AuditChainService auditChainService) {
        this.auditChainService = auditChainService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExternalUserSyncPayload {
        private String realName;
        /** 历史调用方传入的证件号，仅用于派生不可逆加盐 SHA-256 摘要，严禁明文入库 */
        private String idCard;
        /** 推荐使用的企业目录唯一标识（与 HrDirectorySyncService 对齐） */
        private String externalId;
        private String username;
        private String email;
        private String department;
        private String tenantId;
        private Boolean active;
        private String feishu;
        private String dingtalk;
        private String workWechat;
    }

    /**
     * 对外部敏感身份标识派生不可逆加盐 SHA-256 摘要（ext_id_digest），格式为 {@code ext_<32位十六进制>}。
     */
    public static String deriveSaltedExternalDigest(String tenantId, String rawIdentityKey, String salt) {
        if (rawIdentityKey == null || rawIdentityKey.trim().isEmpty()) {
            throw new BusinessException("A0400", "外部同步用户缺少有效唯一标识（externalId 或 idCard）");
        }
        String normTenant = (tenantId != null && !tenantId.isBlank()) ? tenantId.trim() : "1";
        String effectiveSalt = (salt != null && !salt.isBlank()) ? salt.trim() : DEFAULT_DIGEST_SALT;
        String normalizedKey = rawIdentityKey.trim().toUpperCase(Locale.ROOT);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String material = effectiveSalt + ":" + normTenant + ":" + normalizedKey;
            byte[] hash = md.digest(material.getBytes(StandardCharsets.UTF_8));
            return "ext_" + HexFormat.of().formatHex(hash).substring(0, 32);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * 根据外部标识摘要派生确定性、无个人明文泄露的安全登录用户名。
     */
    public static String deriveUsernameFromDigest(String extIdDigest) {
        if (extIdDigest == null || extIdDigest.isBlank()) {
            return "u_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        }
        String cleaned = extIdDigest.startsWith("ext_") ? extIdDigest.substring(4) : extIdDigest;
        String alphaNum = cleaned.replaceAll("[^A-Za-z0-9]", "").toLowerCase(Locale.ROOT);
        if (alphaNum.length() < 8) {
            alphaNum = deriveSaltedExternalDigest("1", extIdDigest, DEFAULT_DIGEST_SALT).substring(4);
        }
        return "u_" + alphaNum.substring(0, Math.min(16, alphaNum.length()));
    }

    /**
     * 兼容历史接口签名：同步外部用户至本地库（不再存储明文 id_card，统一收敛为加盐 SHA-256 摘要 external_id）。
     */
    @Transactional(rollbackFor = Exception.class)
    public void syncUser(String realName, String idCard, String externalDepartment, String tenantId) {
        syncUserProfile(ExternalUserSyncPayload.builder()
                .realName(realName)
                .idCard(idCard)
                .department(externalDepartment)
                .tenantId(tenantId)
                .active(true)
                .build());
    }

    /**
     * 外部组织架构用户收敛同步（支持 externalId / 加盐摘要匹配、历史明文 id_card 自动清洗迁移、转岗/离职生命周期联动）。
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> syncUserProfile(ExternalUserSyncPayload payload) {
        if (payload == null) {
            throw new BusinessException("A0400", "外部用户同步载荷不能为空");
        }
        String effectiveTenant = resolveTenantId(payload.getTenantId());
        String rawIdCard = trimToNull(payload.getIdCard());
        String rawExternalId = trimToNull(payload.getExternalId());
        String explicitUsername = trimToNull(payload.getUsername());
        String realName = trimToNull(payload.getRealName());
        String department = trimToNull(payload.getDepartment());
        String email = trimToNull(payload.getEmail());

        String extIdDigest;
        if (rawIdCard != null) {
            // 只要携带证件号，始终派生不可逆加盐摘要，绝不明文入库
            extIdDigest = deriveSaltedExternalDigest(effectiveTenant, rawIdCard, idDigestSalt);
        } else if (rawExternalId != null) {
            if (CHINA_ID_CARD_LIKE.matcher(rawExternalId).matches()) {
                extIdDigest = deriveSaltedExternalDigest(effectiveTenant, rawExternalId, idDigestSalt);
            } else {
                extIdDigest = rawExternalId;
            }
        } else if (explicitUsername != null) {
            extIdDigest = deriveSaltedExternalDigest(effectiveTenant, explicitUsername, idDigestSalt);
        } else {
            throw new BusinessException("A0400", "同步外部用户必须提供 externalId、username 或身份标识");
        }

        String mappedRole = mapExternalDepartmentToRole(department);
        String resolvedUsername = (explicitUsername != null && SAFE_USERNAME.matcher(explicitUsername).matches())
                ? explicitUsername
                : deriveUsernameFromDigest(extIdDigest);

        boolean migratedLegacyPlaintext = false;
        SysUser existingUser = findExistingUserConverged(effectiveTenant, extIdDigest, explicitUsername, email, payload);
        if (existingUser == null && rawIdCard != null) {
            // 仅作一次性历史明文存量迁移：命中后立即清除明文 id_card 并收敛为 external_id 摘要
            existingUser = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                    .eq("id_card", rawIdCard)
                    .last("LIMIT 1"));
            if (existingUser != null) {
                migratedLegacyPlaintext = true;
            }
        }

        String action;
        String lifecycleAction = "NONE";

        if (existingUser != null) {
            action = migratedLegacyPlaintext ? "MIGRATED_AND_UPDATED" : "UPDATED";
            String oldDept = existingUser.getDepartment();
            boolean deactivate = Boolean.FALSE.equals(payload.getActive());

            existingUser.setExternalId(extIdDigest);
            // 强制清除明文 id_card，彻底消除敏感证件明文落库
            existingUser.setIdCard(null);
            if (existingUser.getUsername() == null || existingUser.getUsername().isBlank()) {
                existingUser.setUsername(resolvedUsername);
            }
            if (realName != null) {
                existingUser.setRealName(realName);
            }
            existingUser.setRole(mappedRole);
            if (department != null) {
                existingUser.setDepartment(department);
            }
            if (email != null) {
                existingUser.setEmail(email);
            }
            applyHrChannelIds(existingUser, payload);
            if (existingUser.getAuthSource() == null || existingUser.getAuthSource().isBlank()) {
                existingUser.setAuthSource(AUTH_SOURCE_HR_SYNC);
            }
            existingUser.setTenantId(effectiveTenant);

            if (deactivate) {
                existingUser.setStatus(0);
                sysUserMapper.updateById(existingUser);
                if (scimLifecycleService != null) {
                    scimLifecycleService.handleLeaver(existingUser, "external_sync", null);
                }
                lifecycleAction = "LEAVER";
            } else {
                sysUserMapper.updateById(existingUser);
                if (department != null && !Objects.equals(trimToNull(oldDept), department)) {
                    if (scimLifecycleService != null) {
                        scimLifecycleService.handleMover(
                                existingUser,
                                oldDept,
                                department,
                                existingUser.getResourceGroup(),
                                existingUser.getResourceGroup(),
                                "external_sync");
                    }
                    lifecycleAction = "MOVER";
                }
            }
            resolvedUsername = existingUser.getUsername();
        } else {
            action = "CREATED";
            SysUser newUser = new SysUser();
            newUser.setTenantId(effectiveTenant);
            newUser.setUsername(resolvedUsername);
            newUser.setRealName(realName != null ? realName : resolvedUsername);
            newUser.setExternalId(extIdDigest);
            newUser.setIdCard(null); // 严禁明文存储身份证号
            newUser.setRole(mappedRole);
            newUser.setDepartment(department);
            newUser.setEmail(email);
            newUser.setAuthSource(AUTH_SOURCE_HR_SYNC);
            applyHrChannelIds(newUser, payload);

            // 同步账号默认走 SSO 登录：设置不可猜测的随机密码，需要本地密码时由管理员重置
            if (licenseService != null) {
                licenseService.checkUserQuota();
            }
            String randomHash = passwordEncoder.encode(UUID.randomUUID().toString());
            newUser.setPasswordCipher(randomHash);
            newUser.setPasswordHash(randomHash);
            newUser.setStatus(Boolean.FALSE.equals(payload.getActive()) ? 0 : 1);

            sysUserMapper.insert(newUser);
        }

        recordAuditSafe("external_sync", "EXTERNAL_USER_" + action,
                "username=" + resolvedUsername + ", extId=" + extIdDigest + ", role=" + mappedRole
                        + ", lifecycle=" + lifecycleAction + ", migratedLegacy=" + migratedLegacyPlaintext);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("action", action);
        result.put("lifecycleAction", lifecycleAction);
        result.put("username", resolvedUsername);
        result.put("extIdDigest", extIdDigest);
        result.put("externalId", extIdDigest);
        result.put("role", mappedRole);
        result.put("department", department);
        result.put("tenantId", effectiveTenant);
        result.put("plaintextIdCardStored", false);
        result.put("migratedLegacyPlaintext", migratedLegacyPlaintext);
        return result;
    }

    private SysUser findExistingUserConverged(String tenantId,
                                              String extIdDigest,
                                              String explicitUsername,
                                              String email,
                                              ExternalUserSyncPayload payload) {
        SysUser byExt = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                .eq("external_id", extIdDigest)
                .last("LIMIT 1"));
        if (byExt != null) {
            return byExt;
        }
        if (explicitUsername != null) {
            SysUser byUser = sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                    .eq("username", explicitUsername)
                    .last("LIMIT 1"));
            if (byUser != null) {
                return byUser;
            }
        }
        String feishu = trimToNull(payload.getFeishu());
        if (feishu != null) {
            SysUser byFs = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("feishu", feishu).last("LIMIT 1"));
            if (byFs != null) return byFs;
        }
        String dingtalk = trimToNull(payload.getDingtalk());
        if (dingtalk != null) {
            SysUser byDt = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("dingtalk", dingtalk).last("LIMIT 1"));
            if (byDt != null) return byDt;
        }
        String workWechat = trimToNull(payload.getWorkWechat());
        if (workWechat != null) {
            SysUser byWc = sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("work_wechat", workWechat).last("LIMIT 1"));
            if (byWc != null) return byWc;
        }
        if (email != null) {
            return sysUserMapper.selectOne(new QueryWrapper<SysUser>().eq("email", email).last("LIMIT 1"));
        }
        return null;
    }

    private static void applyHrChannelIds(SysUser target, ExternalUserSyncPayload payload) {
        String feishu = trimToNull(payload.getFeishu());
        if (feishu != null) target.setFeishu(feishu);
        String dingtalk = trimToNull(payload.getDingtalk());
        if (dingtalk != null) target.setDingtalk(dingtalk);
        String workWechat = trimToNull(payload.getWorkWechat());
        if (workWechat != null) target.setWorkWechat(workWechat);
    }

    /**
     * 将外部部门或岗位特征转换为本地系统 role
     */
    private String mapExternalDepartmentToRole(String externalDepartment) {
        if (externalDepartment == null) return "DEV";

        String lowerDept = externalDepartment.toLowerCase(Locale.ROOT);
        if (lowerDept.contains("dba") || lowerDept.contains("database")) {
            return "DBA";
        } else if (lowerDept.contains("admin") || lowerDept.contains("security")) {
            return "ADMIN";
        } else if (lowerDept.contains("audit") || lowerDept.contains("compliance")) {
            return "AUDITOR";
        } else {
            return "DEV";
        }
    }

    private static String resolveTenantId(String requested) {
        if (requested != null && !requested.isBlank()) {
            return requested.trim();
        }
        String ctx = TenantContextHolder.getTenantId();
        return (ctx != null && !ctx.isBlank()) ? ctx.trim() : "1";
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [EXTERNAL_SYNC] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append external-sync audit skipped: {}", e.getMessage());
        }
    }
}
