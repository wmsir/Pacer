package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.StepUpVerificationLogMapper;
import com.wmdb.model.ComplianceTriadConfig;
import com.wmdb.model.StepUpVerificationLog;
import com.wmdb.model.SysUser;
import com.wmdb.security.SmUtils;
import com.wmdb.utils.BoundedTtlCache;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 高危操作二次身份核验 (Step-Up MFA) 令牌签发与拦截服务（P3）
 */
@Slf4j
@Service
public class StepUpMfaService {

    public static final String HEADER_STEP_UP_TOKEN = "X-Pacer-Step-Up";

    public static final String ACTION_PROD_INSTANCE_CHANGE = "PROD_INSTANCE_CHANGE";
    public static final String ACTION_SESSION_KILL = "SESSION_KILL";
    public static final String ACTION_DANGEROUS_DDL = "DANGEROUS_DDL";
    public static final String ACTION_MASKING_RULE_CHANGE = "MASKING_RULE_CHANGE";
    public static final String ACTION_EXPORT_DOWNLOAD = "EXPORT_DOWNLOAD";
    public static final String ACTION_OPENAPI_KEY_MANAGE = "OPENAPI_KEY_MANAGE";
    public static final String ACTION_KMS_ROTATE = "KMS_ROTATE";
    public static final String ACTION_TRIAD_CONFIG_CHANGE = "TRIAD_CONFIG_CHANGE";

    public static final Set<String> VALID_ACTIONS = Set.of(
            ACTION_PROD_INSTANCE_CHANGE,
            ACTION_SESSION_KILL,
            ACTION_DANGEROUS_DDL,
            ACTION_MASKING_RULE_CHANGE,
            ACTION_EXPORT_DOWNLOAD,
            ACTION_OPENAPI_KEY_MANAGE,
            ACTION_KMS_ROTATE,
            ACTION_TRIAD_CONFIG_CHANGE
    );

    public static final String STEP_UP_REQUIRED_MESSAGE =
            "该高危操作已开启二次身份核验 (Step-Up MFA)，请先完成动态口令验证";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final TriadComplianceService triadComplianceService;
    private final StepUpVerificationLogMapper stepUpLogMapper;
    private final TotpService totpService;
    private final PasswordEncoder passwordEncoder;
    private final AuditChainService auditChainService;

    private final BoundedTtlCache<String, CachedStepUpGrant> tokenCache =
            new BoundedTtlCache<>(20_000, 300_000L);

    @Autowired
    public StepUpMfaService(TriadComplianceService triadComplianceService,
                            StepUpVerificationLogMapper stepUpLogMapper,
                            TotpService totpService,
                            PasswordEncoder passwordEncoder,
                            @Autowired(required = false) AuditChainService auditChainService) {
        this.triadComplianceService = triadComplianceService;
        this.stepUpLogMapper = stepUpLogMapper;
        this.totpService = totpService;
        this.passwordEncoder = passwordEncoder;
        this.auditChainService = auditChainService;
    }

    /**
     * 校验用户的 TOTP 动态口令（或未绑定 2FA 且策略允许时的登录密码回退），签发短期高危操作核验令牌。
     */
    public Map<String, Object> verifyAndIssueToken(SysUser user,
                                                   String actionCode,
                                                   String targetRef,
                                                   String totpCode,
                                                   String passwordFallback,
                                                   String clientIp) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        String normAction = normalizeActionCode(actionCode);
        String cleanTarget = trimNullable(targetRef, 255);
        ComplianceTriadConfig cfg = triadComplianceService.getConfig();

        boolean userHas2fa = totpService != null && totpService.isTotpEnabled(user);
        String verifyMethod;

        if (userHas2fa) {
            if (totpCode == null || totpCode.isBlank()) {
                throw new BusinessException("A0400", "请输入 6 位动态口令验证码或应急恢复码");
            }
            if (!totpService.verifyUserCode(user, totpCode)) {
                throw new BusinessException("A0400", "动态口令验证码错误或已过期，请核对验证器时间后重试");
            }
            verifyMethod = "TOTP";
        } else {
            if (!Boolean.TRUE.equals(cfg.getAllowPasswordFallback())) {
                throw new BusinessException("A0403", "系统已禁用密码回退核验，请先在个人安全设置中绑定 2FA 动态口令验证器");
            }
            if (passwordFallback == null || passwordFallback.isBlank()) {
                throw new BusinessException("A0400", "当前账号未绑定 2FA 验证器，请输入当前登录密码完成二次核验");
            }
            String plainPwd = SmUtils.decryptPasswordFailClosed(passwordFallback.trim());
            if (!verifyUserPassword(user, plainPwd)) {
                throw new BusinessException("A0400", "登录密码核验失败，请确认当前账号密码后重试");
            }
            verifyMethod = "PASSWORD_FALLBACK";
        }

        int ttlSeconds = (cfg.getStepUpTtlSeconds() != null && cfg.getStepUpTtlSeconds() >= 60)
                ? Math.min(cfg.getStepUpTtlSeconds(), 3600)
                : 300;
        byte[] rawTokenBytes = new byte[32];
        SECURE_RANDOM.nextBytes(rawTokenBytes);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(rawTokenBytes);
        String tokenHash = sha256Hex(rawToken);

        long nowMs = System.currentTimeMillis();
        Date verifiedAt = new Date(nowMs);
        Date expiresAt = new Date(nowMs + ttlSeconds * 1000L);
        String tenantId = resolveTenantId();

        StepUpVerificationLog logRow = StepUpVerificationLog.builder()
                .tenantId(tenantId)
                .tokenHash(tokenHash)
                .username(user.getUsername().trim())
                .actionCode(normAction)
                .targetRef(cleanTarget)
                .verifyMethod(verifyMethod)
                .verifiedAt(verifiedAt)
                .expiresAt(expiresAt)
                .usedCount(0)
                .clientIp(trimNullable(clientIp, 64))
                .build();
        stepUpLogMapper.insert(logRow);

        tokenCache.put(
                tokenHash,
                new CachedStepUpGrant(
                        tenantId,
                        user.getUsername().trim(),
                        normAction,
                        cleanTarget,
                        expiresAt.getTime(),
                        verifyMethod
                ),
                ttlSeconds * 1000L
        );

        recordAuditSafe(user.getUsername(), "STEP_UP_VERIFIED",
                String.format("action=%s, method=%s, target=%s, ttlSec=%d",
                        normAction, verifyMethod, cleanTarget != null ? cleanTarget : "*", ttlSeconds));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stepUpToken", rawToken);
        result.put("expiresAt", UTC_ISO.format(expiresAt.toInstant()));
        result.put("ttlSeconds", ttlSeconds);
        result.put("actionCode", normAction);
        result.put("targetRef", cleanTarget);
        result.put("verifyMethod", verifyMethod);
        return result;
    }

    /**
     * 高危接口入口强制校验：若租户已开启该操作的 Step-Up MFA 策略，必须携带有效、未过期、匹配当前用户与操作码的令牌。
     */
    public void requireStepUpIfEnabled(SysUser user, String actionCode, String targetRef, String headerToken) {
        String normAction = normalizeActionCode(actionCode);
        ComplianceTriadConfig cfg = triadComplianceService.getConfig();
        if (!isActionStepUpRequired(cfg, normAction)) {
            return;
        }
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (headerToken == null || headerToken.isBlank()) {
            throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
        }

        String tokenHash = sha256Hex(headerToken.trim());
        long nowMs = System.currentTimeMillis();
        CachedStepUpGrant grant = tokenCache.get(tokenHash);

        if (grant == null) {
            StepUpVerificationLog dbRow = stepUpLogMapper.selectOne(
                    new QueryWrapper<StepUpVerificationLog>().eq("token_hash", tokenHash).last("LIMIT 1"));
            if (dbRow == null || dbRow.getExpiresAt() == null || dbRow.getExpiresAt().getTime() <= nowMs) {
                throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
            }
            grant = new CachedStepUpGrant(
                    dbRow.getTenantId(),
                    dbRow.getUsername(),
                    dbRow.getActionCode(),
                    dbRow.getTargetRef(),
                    dbRow.getExpiresAt().getTime(),
                    dbRow.getVerifyMethod()
            );
            long remainingMs = dbRow.getExpiresAt().getTime() - nowMs;
            if (remainingMs > 0) {
                tokenCache.put(tokenHash, grant, remainingMs);
            }
        }

        if (grant.getExpiresAtMs() <= nowMs) {
            tokenCache.remove(tokenHash);
            throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
        }
        if (!user.getUsername().trim().equalsIgnoreCase(grant.getUsername())) {
            throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
        }
        if (!normAction.equalsIgnoreCase(grant.getActionCode())) {
            throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
        }
        String reqTarget = trimNullable(targetRef, 255);
        if (grant.getTargetRef() != null && !grant.getTargetRef().isBlank()
                && reqTarget != null && !reqTarget.isBlank()
                && !grant.getTargetRef().equals(reqTarget)) {
            throw new BusinessException("A0428", STEP_UP_REQUIRED_MESSAGE);
        }

        // 原子累计使用次数便于事后合规审计
        try {
            stepUpLogMapper.update(null, new UpdateWrapper<StepUpVerificationLog>()
                    .eq("token_hash", tokenHash)
                    .setSql("used_count = used_count + 1"));
        } catch (Exception e) {
            log.debug("Increment step-up used_count skipped: {}", e.getMessage());
        }
    }

    /**
     * 返回当前租户各高危操作是否启用二次核验及当前用户 2FA 绑定状态，供前端弹窗决策验证方式。
     */
    public Map<String, Object> getStatusForUser(SysUser user) {
        ComplianceTriadConfig cfg = triadComplianceService.getConfig();
        boolean userTotpEnabled = totpService != null && totpService.isTotpEnabled(user);

        Map<String, Boolean> actionRequirements = new LinkedHashMap<>();
        for (String action : List.of(
                ACTION_PROD_INSTANCE_CHANGE,
                ACTION_SESSION_KILL,
                ACTION_DANGEROUS_DDL,
                ACTION_MASKING_RULE_CHANGE,
                ACTION_EXPORT_DOWNLOAD,
                ACTION_OPENAPI_KEY_MANAGE,
                ACTION_KMS_ROTATE,
                ACTION_TRIAD_CONFIG_CHANGE)) {
            actionRequirements.put(action, isActionStepUpRequired(cfg, action));
        }

        Map<String, Object> status = new LinkedHashMap<>();
        status.put("stepUpMfaEnabled", Boolean.TRUE.equals(cfg.getStepUpMfaEnabled()));
        status.put("stepUpTtlSeconds", cfg.getStepUpTtlSeconds());
        status.put("ttlSeconds", cfg.getStepUpTtlSeconds());
        status.put("allowPasswordFallback", Boolean.TRUE.equals(cfg.getAllowPasswordFallback()));
        status.put("userTotpEnabled", userTotpEnabled);
        status.put("totpEnabled", userTotpEnabled);
        status.put("recommendedMethod", userTotpEnabled ? "TOTP" : (Boolean.TRUE.equals(cfg.getAllowPasswordFallback()) ? "PASSWORD_FALLBACK" : "BIND_TOTP_REQUIRED"));
        status.put("headerName", HEADER_STEP_UP_TOKEN);
        status.put("actions", actionRequirements);
        return status;
    }

    public static boolean isActionStepUpRequired(ComplianceTriadConfig cfg, String actionCode) {
        if (cfg == null || !Boolean.TRUE.equals(cfg.getStepUpMfaEnabled()) || actionCode == null) {
            return false;
        }
        return switch (actionCode.trim().toUpperCase(Locale.ROOT)) {
            case ACTION_PROD_INSTANCE_CHANGE -> Boolean.TRUE.equals(cfg.getRequireStepUpProdInstance());
            case ACTION_SESSION_KILL -> Boolean.TRUE.equals(cfg.getRequireStepUpSessionKill());
            case ACTION_DANGEROUS_DDL -> Boolean.TRUE.equals(cfg.getRequireStepUpDangerousDdl());
            case ACTION_MASKING_RULE_CHANGE -> Boolean.TRUE.equals(cfg.getRequireStepUpMaskingRule());
            case ACTION_EXPORT_DOWNLOAD -> Boolean.TRUE.equals(cfg.getRequireStepUpExportDownload());
            case ACTION_OPENAPI_KEY_MANAGE -> Boolean.TRUE.equals(cfg.getRequireStepUpOpenapiKey());
            case ACTION_KMS_ROTATE, ACTION_TRIAD_CONFIG_CHANGE -> true;
            default -> false;
        };
    }

    /**
     * 供单元测试或安全事件触发时清理内存缓存中的指定令牌。
     */
    public void evictCachedToken(String rawToken) {
        if (rawToken != null && !rawToken.isBlank()) {
            tokenCache.remove(sha256Hex(rawToken.trim()));
        }
    }

    private boolean verifyUserPassword(SysUser user, String rawPassword) {
        if (user == null || rawPassword == null) return false;
        String bcryptCandidate = isBcryptHash(user.getPasswordHash())
                ? user.getPasswordHash()
                : (isBcryptHash(user.getPasswordCipher()) ? user.getPasswordCipher() : null);
        if (bcryptCandidate != null && passwordEncoder != null) {
            try {
                if (passwordEncoder.matches(rawPassword, bcryptCandidate)) {
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        String legacySm3 = null;
        if (user.getPasswordCipher() != null && !user.getPasswordCipher().isEmpty() && !isBcryptHash(user.getPasswordCipher())) {
            legacySm3 = user.getPasswordCipher();
        } else if (user.getPasswordHash() != null && !user.getPasswordHash().isEmpty() && !isBcryptHash(user.getPasswordHash())) {
            legacySm3 = user.getPasswordHash();
        }
        return legacySm3 != null && SmUtils.sm3Matches(rawPassword, legacySm3);
    }

    private static boolean isBcryptHash(String value) {
        return value != null && (value.startsWith("$2a$") || value.startsWith("$2b$") || value.startsWith("$2y$"));
    }

    private static String normalizeActionCode(String actionCode) {
        if (actionCode == null || actionCode.isBlank()) {
            throw new BusinessException("A0400", "请指定二次身份核验对应的操作类型 (actionCode)");
        }
        String norm = actionCode.trim().toUpperCase(Locale.ROOT);
        if (!VALID_ACTIONS.contains(norm)) {
            throw new BusinessException("A0400", "不支持的二次身份核验操作类型: " + norm);
        }
        return norm;
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String trimNullable(String value, int maxLen) {
        if (value == null) return null;
        String t = value.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [STEP_UP_MFA] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append step-up audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }

    @Data
    @AllArgsConstructor
    private static class CachedStepUpGrant {
        private String tenantId;
        private String username;
        private String actionCode;
        private String targetRef;
        private long expiresAtMs;
        private String verifyMethod;
    }
}
