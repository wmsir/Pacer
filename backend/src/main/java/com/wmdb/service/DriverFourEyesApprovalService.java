package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DriverApprovalRequestMapper;
import com.wmdb.model.DriverApprovalRequest;
import com.wmdb.model.SysUser;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 非白名单外置数据库驱动四眼安全审批服务（P4）
 * <p>
 * 强制执行双人四眼职责分离（上传者/申请人严禁自审自批），并在启用三员分立时叠加安全保密员领域边界校验；
 * 审批通过后将驱动 SHA-256 指纹纳入租户级受信任记录，供驱动热加载器信任判定调用。
 * </p>
 */
@Slf4j
@Service
public class DriverFourEyesApprovalService {

    public static final String STATUS_PENDING = "PENDING_SEC_APPROVAL";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> APPROVER_ROLES = Set.of("SEC_ADMIN", "ADMIN", "SUPER_ADMIN");

    private final DriverApprovalRequestMapper approvalMapper;
    private final TriadComplianceService triadComplianceService;
    private final AuditChainService auditChainService;

    @Autowired
    public DriverFourEyesApprovalService(DriverApprovalRequestMapper approvalMapper,
                                         @Lazy @Autowired(required = false) TriadComplianceService triadComplianceService,
                                         @Lazy @Autowired(required = false) AuditChainService auditChainService) {
        this.approvalMapper = approvalMapper;
        this.triadComplianceService = triadComplianceService;
        this.auditChainService = auditChainService;
    }

    /**
     * 提交非白名单驱动包四眼审批申请。
     */
    public DriverApprovalRequest requestApproval(SysUser uploader, String jarFilename,
                                                 String sha256Hash, long fileSize, String reason) {
        if (uploader == null || !StringUtils.hasText(uploader.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        String safeFile = DynamicJdbcDriverManager.validateSafeFileName(jarFilename);
        String normSha = normalizeSha256(sha256Hash);
        if (fileSize < 0 || fileSize > DynamicJdbcDriverManager.MAX_JAR_BYTES) {
            throw new BusinessException("A0400", "驱动文件大小超出安全范围（上限 64MB）");
        }

        String tenantId = resolveTenantId();
        String uploaderName = uploader.getUsername().trim();

        DriverApprovalRequest existingActive = approvalMapper.selectOne(
                new QueryWrapper<DriverApprovalRequest>()
                        .eq("tenant_id", tenantId)
                        .eq("sha256_hash", normSha)
                        .in("status", List.of(STATUS_PENDING, STATUS_APPROVED))
                        .orderByDesc("id")
                        .last("LIMIT 1"));
        if (existingActive != null) {
            if (STATUS_APPROVED.equalsIgnoreCase(existingActive.getStatus())) {
                throw new BusinessException("A0400", "该驱动包 SHA-256 指纹已通过四眼安全审批，无需重复申请");
            }
            throw new BusinessException("A0400", "该驱动包 SHA-256 指纹已存在待审批申请单 (#" + existingActive.getId() + ")，请等待安全管理员复核");
        }

        Date now = new Date();
        DriverApprovalRequest entity = DriverApprovalRequest.builder()
                .tenantId(tenantId)
                .jarFilename(safeFile)
                .sha256Hash(normSha)
                .fileSizeBytes(fileSize)
                .uploaderUsername(uploaderName)
                .reason(trimNullable(reason, 500))
                .status(STATUS_PENDING)
                .createdAt(now)
                .updatedAt(now)
                .build();
        approvalMapper.insert(entity);

        recordAuditSafe(uploaderName, "DRV_FOUR_EYES_REQ",
                String.format("jar=%s, sha256=%s, size=%d, reqId=%s", safeFile, normSha, fileSize, entity.getId()));
        return entity;
    }

    /**
     * 安全审批通过非白名单驱动包（强制四眼分离 + 审批角色 + 三员安全保密域边界校验）。
     */
    public DriverApprovalRequest approveRequest(Long id, SysUser secApprover, String comment) {
        if (id == null) {
            throw new BusinessException("A0400", "驱动审批申请单编号不能为空");
        }
        assertApproverAuthorized(secApprover);

        DriverApprovalRequest req = approvalMapper.selectById(id);
        if (req == null) {
            throw new BusinessException("A0404", "驱动审批申请单不存在: #" + id);
        }
        assertSameTenantOrSuperAdmin(req, secApprover);
        if (!STATUS_PENDING.equalsIgnoreCase(req.getStatus())) {
            throw new BusinessException("A0400", "该驱动审批单当前状态为 [" + req.getStatus() + "]，无法再次审批");
        }

        String approverName = secApprover.getUsername().trim();
        String uploaderName = req.getUploaderUsername() != null ? req.getUploaderUsername().trim() : "";
        if (approverName.equalsIgnoreCase(uploaderName)) {
            throw new BusinessException("A0403",
                    "四眼职责分离拦截：驱动申请人 [" + uploaderName + "] 严禁自审自批，必须由另一位安全管理员完成复核批准");
        }

        Date now = new Date();
        req.setStatus(STATUS_APPROVED);
        req.setApproverUsername(approverName);
        req.setApproverComment(trimNullable(comment, 500));
        req.setApprovedAt(now);
        req.setUpdatedAt(now);
        approvalMapper.updateById(req);

        recordAuditSafe(approverName, "DRV_FOUR_EYES_OK",
                String.format("reqId=%d, jar=%s, sha256=%s, uploader=%s",
                        req.getId(), req.getJarFilename(), req.getSha256Hash(), uploaderName));
        log.info("[DriverFourEyes] Approved non-whitelist driver reqId={}, jar={}, sha256={}, uploader={}, approver={}",
                req.getId(), req.getJarFilename(), req.getSha256Hash(), uploaderName, approverName);
        return req;
    }

    /**
     * 驳回非白名单驱动包审批申请。
     */
    public DriverApprovalRequest rejectRequest(Long id, SysUser secApprover, String comment) {
        if (id == null) {
            throw new BusinessException("A0400", "驱动审批申请单编号不能为空");
        }
        assertApproverAuthorized(secApprover);

        DriverApprovalRequest req = approvalMapper.selectById(id);
        if (req == null) {
            throw new BusinessException("A0404", "驱动审批申请单不存在: #" + id);
        }
        assertSameTenantOrSuperAdmin(req, secApprover);
        if (!STATUS_PENDING.equalsIgnoreCase(req.getStatus())) {
            throw new BusinessException("A0400", "该驱动审批单当前状态为 [" + req.getStatus() + "]，无法驳回");
        }

        String approverName = secApprover.getUsername().trim();
        Date now = new Date();
        req.setStatus(STATUS_REJECTED);
        req.setApproverUsername(approverName);
        req.setApproverComment(trimNullable(comment, 500));
        req.setApprovedAt(now);
        req.setUpdatedAt(now);
        approvalMapper.updateById(req);

        recordAuditSafe(approverName, "DRV_FOUR_EYES_REJ",
                String.format("reqId=%d, jar=%s, sha256=%s, uploader=%s",
                        req.getId(), req.getJarFilename(), req.getSha256Hash(), req.getUploaderUsername()));
        return req;
    }

    /**
     * 判定指定驱动包 SHA-256 指纹是否已通过当前租户的四眼安全审批（失败封闭返回 false）。
     */
    public boolean isFourEyesApproved(String sha256Hash) {
        if (sha256Hash == null || sha256Hash.isBlank()) {
            return false;
        }
        String norm = sha256Hash.trim().toLowerCase(Locale.ROOT);
        if (!SHA256_HEX.matcher(norm).matches()) {
            return false;
        }
        try {
            Long count = approvalMapper.selectCount(new QueryWrapper<DriverApprovalRequest>()
                    .eq("tenant_id", resolveTenantId())
                    .eq("sha256_hash", norm)
                    .eq("status", STATUS_APPROVED));
            return count != null && count > 0L;
        } catch (Exception e) {
            log.warn("[DriverFourEyes] Query approval status failed for sha256={}: {}", norm, e.getMessage());
            return false;
        }
    }

    /**
     * 查询当前租户的驱动四眼审批申请列表。
     */
    public List<DriverApprovalRequest> listRequests(String status) {
        QueryWrapper<DriverApprovalRequest> qw = new QueryWrapper<DriverApprovalRequest>()
                .eq("tenant_id", resolveTenantId());
        if (StringUtils.hasText(status) && !"ALL".equalsIgnoreCase(status.trim())) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        qw.orderByDesc("id");
        List<DriverApprovalRequest> list = approvalMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    private void assertApproverAuthorized(SysUser secApprover) {
        if (secApprover == null || !StringUtils.hasText(secApprover.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        Set<String> roles = TriadComplianceService.parseRoleTokens(secApprover.getRole());
        boolean hasRole = false;
        for (String role : roles) {
            if (APPROVER_ROLES.contains(role)) {
                hasRole = true;
                break;
            }
        }
        if (!hasRole) {
            throw new BusinessException("A0301", "权限不足：仅安全保密员 (SEC_ADMIN) 或授权管理员可执行驱动四眼审批");
        }
        if (triadComplianceService != null) {
            triadComplianceService.enforceDomainBoundary(secApprover, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        }
    }

    private void assertSameTenantOrSuperAdmin(DriverApprovalRequest req, SysUser actor) {
        Set<String> roles = TriadComplianceService.parseRoleTokens(actor.getRole());
        if (roles.contains("SUPER_ADMIN")) {
            return;
        }
        String reqTenant = StringUtils.hasText(req.getTenantId()) ? req.getTenantId().trim() : "1";
        String curTenant = resolveTenantId();
        if (!curTenant.equals(reqTenant)) {
            throw new BusinessException("A0301", "权限不足：严禁跨租户审批驱动申请单");
        }
    }

    private static String normalizeSha256(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException("A0400", "驱动包 SHA-256 指纹不能为空");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT);
        if (!SHA256_HEX.matcher(norm).matches()) {
            throw new BusinessException("A0400", "驱动包 SHA-256 指纹格式非法，必须为 64 位十六进制摘要");
        }
        return norm;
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
            String safeOp = operator != null && operator.length() > 100 ? operator.substring(0, 100) : operator;
            auditChainService.appendAuditLog(0L, safeOp, "-- [DRIVER_FOUR_EYES] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("[DriverFourEyes] Append audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }
}
