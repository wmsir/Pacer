package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.ComplianceTriadConfigMapper;
import com.wmdb.mapper.StepUpVerificationLogMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.ComplianceTriadConfig;
import com.wmdb.model.StepUpVerificationLog;
import com.wmdb.model.SysUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 三员分立（系统管理员 / 安全保密员 / 安全审计员）职责隔离与合规体检服务（P3）
 */
@Slf4j
@Service
public class TriadComplianceService {

    public static final String ROLE_SYS_ADMIN = "SYS_ADMIN";
    public static final String ROLE_SEC_ADMIN = "SEC_ADMIN";
    public static final String ROLE_AUDIT_ADMIN = "AUDIT_ADMIN";

    public static final Set<String> TRIAD_ROLES = Set.of(ROLE_SYS_ADMIN, ROLE_SEC_ADMIN, ROLE_AUDIT_ADMIN);

    public static final String DOMAIN_SYSTEM_OPS = "SYSTEM_OPS";
    public static final String DOMAIN_SECURITY_POLICY = "SECURITY_POLICY";
    public static final String DOMAIN_AUDIT_READ = "AUDIT_READ";
    public static final String DOMAIN_AUDIT_MODIFY = "AUDIT_MODIFY";
    public static final String DOMAIN_DATA_QUERY = "DATA_QUERY";

    private static final DateTimeFormatter UTC_ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final ComplianceTriadConfigMapper configMapper;
    private final SysUserMapper sysUserMapper;
    private final StepUpVerificationLogMapper stepUpLogMapper;
    private final AuditChainService auditChainService;

    @Autowired
    public TriadComplianceService(ComplianceTriadConfigMapper configMapper,
                                  SysUserMapper sysUserMapper,
                                  StepUpVerificationLogMapper stepUpLogMapper,
                                  @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.sysUserMapper = sysUserMapper;
        this.stepUpLogMapper = stepUpLogMapper;
        this.auditChainService = auditChainService;
    }

    public ComplianceTriadConfig getConfig() {
        String tenantId = resolveTenantId();
        ComplianceTriadConfig existing = configMapper.selectOne(
                new QueryWrapper<ComplianceTriadConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        if (existing != null) {
            return normalizeDefaults(existing, tenantId);
        }
        return defaultConfig(tenantId);
    }

    public ComplianceTriadConfig updateConfig(SysUser admin, ComplianceTriadConfig req) {
        if (req == null) {
            throw new BusinessException("A0400", "三员分立与二次核验配置不能为空");
        }
        String tenantId = resolveTenantId();
        String operator = (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim() : "admin";

        ComplianceTriadConfig existing = configMapper.selectOne(
                new QueryWrapper<ComplianceTriadConfig>().eq("tenant_id", tenantId).last("LIMIT 1"));
        Date now = new Date();
        boolean isNew = (existing == null);
        ComplianceTriadConfig target = isNew ? defaultConfig(tenantId) : normalizeDefaults(existing, tenantId);

        if (req.getTriadEnabled() != null) target.setTriadEnabled(req.getTriadEnabled());
        if (req.getStrictMutualExclusion() != null) target.setStrictMutualExclusion(req.getStrictMutualExclusion());
        if (req.getStepUpMfaEnabled() != null) target.setStepUpMfaEnabled(req.getStepUpMfaEnabled());
        if (req.getStepUpTtlSeconds() != null) {
            int clamped = Math.max(60, Math.min(req.getStepUpTtlSeconds(), 3600));
            target.setStepUpTtlSeconds(clamped);
        }
        if (req.getRequireStepUpProdInstance() != null) target.setRequireStepUpProdInstance(req.getRequireStepUpProdInstance());
        if (req.getRequireStepUpSessionKill() != null) target.setRequireStepUpSessionKill(req.getRequireStepUpSessionKill());
        if (req.getRequireStepUpDangerousDdl() != null) target.setRequireStepUpDangerousDdl(req.getRequireStepUpDangerousDdl());
        if (req.getRequireStepUpMaskingRule() != null) target.setRequireStepUpMaskingRule(req.getRequireStepUpMaskingRule());
        if (req.getRequireStepUpExportDownload() != null) target.setRequireStepUpExportDownload(req.getRequireStepUpExportDownload());
        if (req.getRequireStepUpOpenapiKey() != null) target.setRequireStepUpOpenapiKey(req.getRequireStepUpOpenapiKey());
        if (req.getAllowPasswordFallback() != null) target.setAllowPasswordFallback(req.getAllowPasswordFallback());

        target.setTenantId(tenantId);
        target.setUpdatedBy(operator);
        target.setUpdatedAt(now);

        if (isNew) {
            configMapper.insert(target);
        } else {
            configMapper.updateById(target);
        }

        recordAuditSafe(operator, "TRIAD_CONFIG_UPDATE",
                String.format("triadEnabled=%s, strictMutualExclusion=%s, stepUpMfaEnabled=%s, ttlSec=%d",
                        target.getTriadEnabled(), target.getStrictMutualExclusion(),
                        target.getStepUpMfaEnabled(), target.getStepUpTtlSeconds()));
        return target;
    }

    /**
     * 静态纯方法：检测角色集合中是否存在三员分立互斥冲突（SYS_ADMIN / SEC_ADMIN / AUDIT_ADMIN 任意两两不可兼任）。
     */
    public static List<String> findTriadConflicts(String roles) {
        Set<String> parsed = parseRoleTokens(roles);
        if (parsed.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> presentTriad = new ArrayList<>();
        if (parsed.contains(ROLE_SYS_ADMIN)) presentTriad.add(ROLE_SYS_ADMIN);
        if (parsed.contains(ROLE_SEC_ADMIN)) presentTriad.add(ROLE_SEC_ADMIN);
        if (parsed.contains(ROLE_AUDIT_ADMIN)) presentTriad.add(ROLE_AUDIT_ADMIN);

        if (presentTriad.size() < 2) {
            return Collections.emptyList();
        }
        List<String> labels = new ArrayList<>();
        for (String r : presentTriad) {
            labels.add(describeTriadRole(r));
        }
        return List.of("三员分立角色互斥冲突：同一账号严禁同时兼任【" + String.join("、", labels) + "】");
    }

    /**
     * 校验角色分配是否符合当前租户的三员互斥策略（供用户管理与角色分配钩子调用）。
     */
    public void validateRoleAssignment(String proposedRoles) {
        validateRoleAssignment(proposedRoles, getConfig());
    }

    public static void validateRoleAssignment(String proposedRoles, ComplianceTriadConfig config) {
        if (config == null
                || !Boolean.TRUE.equals(config.getTriadEnabled())
                || !Boolean.TRUE.equals(config.getStrictMutualExclusion())) {
            return;
        }
        List<String> conflicts = findTriadConflicts(proposedRoles);
        if (!conflicts.isEmpty()) {
            throw new BusinessException("A0403", conflicts.get(0));
        }
    }

    /**
     * 校验当前用户在三员分立模式下的职能域边界：
     * - SYSTEM_OPS（实例/用户/驱动管理）：拒绝 SEC_ADMIN 与 AUDIT_ADMIN
     * - SECURITY_POLICY（脱敏/审核规则/时间窗口/审批流策略）：拒绝 SYS_ADMIN 与 AUDIT_ADMIN
     * - AUDIT_READ（审计核验与合规报表只读查看）：允许 AUDIT_ADMIN；拒绝 AUDIT_ADMIN 对审计与业务数据做修改（AUDIT_MODIFY）
     * - DATA_QUERY（业务数据查询）：三员严格模式下拒绝 SYS_ADMIN 直接查询业务数据
     */
    public void enforceDomainBoundary(SysUser user, String domain) {
        enforceDomainBoundary(user, domain, getConfig());
    }

    public static void enforceDomainBoundary(SysUser user, String domain, ComplianceTriadConfig config) {
        if (user == null || domain == null || domain.isBlank()) {
            return;
        }
        if (config == null || !Boolean.TRUE.equals(config.getTriadEnabled())) {
            return;
        }
        Set<String> roles = parseRoleTokens(user.getRole());
        boolean isSysAdmin = roles.contains(ROLE_SYS_ADMIN);
        boolean isSecAdmin = roles.contains(ROLE_SEC_ADMIN);
        boolean isAuditAdmin = roles.contains(ROLE_AUDIT_ADMIN);
        boolean strict = Boolean.TRUE.equals(config.getStrictMutualExclusion());

        String normDomain = domain.trim().toUpperCase(Locale.ROOT);
        switch (normDomain) {
            case DOMAIN_SYSTEM_OPS -> {
                if (isSecAdmin || isAuditAdmin) {
                    throw new BusinessException("A0403",
                            "三员分立权限隔离拦截：安全保密员与安全审计员禁止执行系统运维变更操作（实例、用户与驱动管理仅限系统管理员执行）");
                }
            }
            case DOMAIN_SECURITY_POLICY -> {
                if (isSysAdmin || isAuditAdmin) {
                    throw new BusinessException("A0403",
                            "三员分立权限隔离拦截：系统管理员与安全审计员禁止修改安全保密策略（脱敏规则、审核策略、时间窗口与审批流仅限安全保密员维护）");
                }
            }
            case DOMAIN_AUDIT_READ -> {
                // AUDIT_ADMIN 具备只读审计与合规报告检视权限；若开启严格模式且用户为单纯业务研发则仍由接口本身角色守卫拦截
            }
            case DOMAIN_AUDIT_MODIFY, "AUDIT_WRITE" -> {
                if (isAuditAdmin || isSysAdmin) {
                    throw new BusinessException("A0403",
                            "三员分立权限隔离拦截：安全审计员仅具备审计只读检视权限，且系统管理员严禁修改或删除审计记录");
                }
            }
            case DOMAIN_DATA_QUERY -> {
                if (isSysAdmin && strict) {
                    throw new BusinessException("A0403",
                            "三员分立严格隔离拦截：系统管理员 (SYS_ADMIN) 仅负责系统与基础设施运维，禁止直接查询目标业务库敏感数据");
                }
            }
            default -> {
                // 未知域默认不拦截，交由常规 RBAC 守卫控制
            }
        }
    }

    /**
     * 扫描全量活跃用户并汇总三员分立合规体检报告与 Step-Up MFA 覆盖统计。
     */
    public Map<String, Object> buildComplianceReport() {
        ComplianceTriadConfig cfg = getConfig();
        List<SysUser> users = sysUserMapper.selectList(new QueryWrapper<SysUser>());
        if (users == null) {
            users = Collections.emptyList();
        }

        int totalActiveUsers = 0;
        int totpEnabledUsers = 0;
        int sysAdminCount = 0;
        int secAdminCount = 0;
        int auditAdminCount = 0;
        int legacyAdminCount = 0;
        List<Map<String, Object>> conflicts = new ArrayList<>();

        for (SysUser u : users) {
            if (u == null) continue;
            if (u.getStatus() != null && u.getStatus() == 0) continue;
            totalActiveUsers++;

            if (Integer.valueOf(1).equals(u.getTotpEnabled())
                    && u.getTotpSecretCipher() != null && !u.getTotpSecretCipher().isBlank()) {
                totpEnabledUsers++;
            }

            Set<String> roles = parseRoleTokens(u.getRole());
            if (roles.contains(ROLE_SYS_ADMIN)) sysAdminCount++;
            if (roles.contains(ROLE_SEC_ADMIN)) secAdminCount++;
            if (roles.contains(ROLE_AUDIT_ADMIN)) auditAdminCount++;
            if (roles.contains("ADMIN") || roles.contains("SUPER_ADMIN")) legacyAdminCount++;

            List<String> userConflicts = findTriadConflicts(u.getRole());
            if (!userConflicts.isEmpty()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("userId", u.getId());
                item.put("username", u.getUsername());
                item.put("realName", u.getRealName());
                item.put("department", u.getDepartment());
                item.put("role", u.getRole());
                item.put("conflicts", userConflicts);
                conflicts.add(item);
            }
        }

        long stepUpTotalCount = 0L;
        long stepUpLast24hCount = 0L;
        if (stepUpLogMapper != null) {
            Long total = stepUpLogMapper.selectCount(new QueryWrapper<>());
            stepUpTotalCount = total != null ? total : 0L;
            Date since24h = new Date(System.currentTimeMillis() - 24L * 3600L * 1000L);
            Long recent = stepUpLogMapper.selectCount(
                    new QueryWrapper<StepUpVerificationLog>().ge("verified_at", since24h));
            stepUpLast24hCount = recent != null ? recent : 0L;
        }

        int totpCoveragePct = totalActiveUsers > 0
                ? (int) Math.round((totpEnabledUsers * 100.0) / totalActiveUsers)
                : 0;

        int score = 100;
        List<String> recommendations = new ArrayList<>();
        if (!Boolean.TRUE.equals(cfg.getTriadEnabled())) {
            score -= 25;
            recommendations.add("尚未启用三员分立模式，建议开启以实现系统运维、安全策略与审计监督三权分离");
        }
        if (!conflicts.isEmpty()) {
            score -= Math.min(40, conflicts.size() * 20);
            recommendations.add("检测到 " + conflicts.size() + " 个活跃账号存在三员角色互斥冲突，请立即拆分职责账号");
        }
        if (Boolean.TRUE.equals(cfg.getTriadEnabled()) && (sysAdminCount == 0 || secAdminCount == 0 || auditAdminCount == 0)) {
            score -= 15;
            recommendations.add("三员角色配置尚不完整：建议为 SYS_ADMIN（系统管理员）、SEC_ADMIN（安全保密员）、AUDIT_ADMIN（安全审计员）分别指派独立责任人");
        }
        if (Boolean.TRUE.equals(cfg.getTriadEnabled()) && legacyAdminCount > 0) {
            score -= 10;
            recommendations.add("当前仍有 " + legacyAdminCount + " 个传统全权管理员账号（ADMIN/SUPER_ADMIN），建议逐步过渡为三员独立账号");
        }
        if (!Boolean.TRUE.equals(cfg.getStepUpMfaEnabled())) {
            score -= 20;
            recommendations.add("高危操作二次身份核验 (Step-Up MFA) 尚未开启，建议针对生产实例、终止会话与脱敏变更强制启用");
        }
        if (totalActiveUsers > 0 && totpCoveragePct < 80) {
            score -= 10;
            recommendations.add("活跃用户 2FA 动态口令绑定率为 " + totpCoveragePct + "%，建议推动全体管理员与 DBA 完成验证器绑定");
        }
        score = Math.max(0, Math.min(100, score));

        String complianceStatus = !conflicts.isEmpty()
                ? "NON_COMPLIANT"
                : (score >= 85 ? "COMPLIANT" : "ATTENTION");

        Map<String, Integer> roleDist = new LinkedHashMap<>();
        roleDist.put(ROLE_SYS_ADMIN, sysAdminCount);
        roleDist.put(ROLE_SEC_ADMIN, secAdminCount);
        roleDist.put(ROLE_AUDIT_ADMIN, auditAdminCount);
        roleDist.put("LEGACY_ADMIN", legacyAdminCount);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("triadEnabled", Boolean.TRUE.equals(cfg.getTriadEnabled()));
        report.put("strictMutualExclusion", Boolean.TRUE.equals(cfg.getStrictMutualExclusion()));
        report.put("stepUpMfaEnabled", Boolean.TRUE.equals(cfg.getStepUpMfaEnabled()));
        report.put("stepUpTtlSeconds", cfg.getStepUpTtlSeconds());
        report.put("totalActiveUsers", totalActiveUsers);
        report.put("totalUsersScanned", totalActiveUsers);
        report.put("totpEnabledUsers", totpEnabledUsers);
        report.put("totpCoveragePct", totpCoveragePct);
        report.put("roleDistribution", roleDist);
        report.put("conflictCount", conflicts.size());
        report.put("conflicts", conflicts);
        report.put("stepUpTotalCount", stepUpTotalCount);
        report.put("stepUpVerificationCount", stepUpTotalCount);
        report.put("stepUpLast24hCount", stepUpLast24hCount);
        report.put("readinessScore", score);
        report.put("complianceStatus", complianceStatus);
        report.put("recommendations", recommendations);
        report.put("generatedAt", UTC_ISO.format(Instant.now()));
        return report;
    }

    public static Set<String> parseRoleTokens(String rawRole) {
        Set<String> out = new LinkedHashSet<>();
        if (rawRole == null || rawRole.isBlank()) {
            return out;
        }
        for (String tok : rawRole.split("[,\\[\\]\\s\"']+")) {
            if (tok == null) continue;
            String clean = tok.trim().toUpperCase(Locale.ROOT);
            if (!clean.isEmpty()) {
                out.add(clean);
            }
        }
        return out;
    }

    public static String describeTriadRole(String roleCode) {
        return switch (roleCode) {
            case ROLE_SYS_ADMIN -> "SYS_ADMIN（系统管理员）";
            case ROLE_SEC_ADMIN -> "SEC_ADMIN（安全保密员）";
            case ROLE_AUDIT_ADMIN -> "AUDIT_ADMIN（安全审计员）";
            default -> roleCode;
        };
    }

    public static ComplianceTriadConfig defaultConfig(String tenantId) {
        return ComplianceTriadConfig.builder()
                .tenantId(tenantId)
                .triadEnabled(false)
                .strictMutualExclusion(true)
                .stepUpMfaEnabled(false)
                .stepUpTtlSeconds(300)
                .requireStepUpProdInstance(true)
                .requireStepUpSessionKill(true)
                .requireStepUpDangerousDdl(true)
                .requireStepUpMaskingRule(true)
                .requireStepUpExportDownload(true)
                .requireStepUpOpenapiKey(true)
                .allowPasswordFallback(true)
                .build();
    }

    private static ComplianceTriadConfig normalizeDefaults(ComplianceTriadConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getTriadEnabled() == null) cfg.setTriadEnabled(false);
        if (cfg.getStrictMutualExclusion() == null) cfg.setStrictMutualExclusion(true);
        if (cfg.getStepUpMfaEnabled() == null) cfg.setStepUpMfaEnabled(false);
        if (cfg.getStepUpTtlSeconds() == null || cfg.getStepUpTtlSeconds() < 60) cfg.setStepUpTtlSeconds(300);
        if (cfg.getRequireStepUpProdInstance() == null) cfg.setRequireStepUpProdInstance(true);
        if (cfg.getRequireStepUpSessionKill() == null) cfg.setRequireStepUpSessionKill(true);
        if (cfg.getRequireStepUpDangerousDdl() == null) cfg.setRequireStepUpDangerousDdl(true);
        if (cfg.getRequireStepUpMaskingRule() == null) cfg.setRequireStepUpMaskingRule(true);
        if (cfg.getRequireStepUpExportDownload() == null) cfg.setRequireStepUpExportDownload(true);
        if (cfg.getRequireStepUpOpenapiKey() == null) cfg.setRequireStepUpOpenapiKey(true);
        if (cfg.getAllowPasswordFallback() == null) cfg.setAllowPasswordFallback(true);
        return cfg;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [COMPLIANCE] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append triad audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
