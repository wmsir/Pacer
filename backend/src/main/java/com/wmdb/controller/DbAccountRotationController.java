package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DbAccountRotationPolicy;
import com.wmdb.model.DbEphemeralCredentialLease;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DbAccountRotationService;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 纳管数据库账号自动轮换与动态临时子账号租约控制器（P4）
 */
@Tag(name = "企业合规：纳管库密码轮换与临时子账号", description = "管理数据库账号定期自动改密策略及动态最小权限临时子账号租约")
@RestController
@RequestMapping("/api/v1/compliance/db-rotation")
@RequiredArgsConstructor
public class DbAccountRotationController {

    private final DbAccountRotationService dbAccountRotationService;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询全部纳管数据库账号密码自动轮换策略")
    @GetMapping("/policies")
    public Result<List<DbAccountRotationPolicy>> listPolicies() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "DBA", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(dbAccountRotationService.listPolicies());
    }

    @Operation(summary = "新建或更新纳管数据库账号密码自动轮换策略")
    @PostMapping("/policies")
    public Result<DbAccountRotationPolicy> savePolicy(@RequestBody Map<String, Object> req) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "DBA");
        triadComplianceService.enforceDomainBoundary(operator, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(dbAccountRotationService.savePolicy(operator, req));
    }

    @Operation(summary = "删除指定的数据库账号密码轮换策略")
    @DeleteMapping("/policies/{id}")
    public Result<Void> deletePolicy(@PathVariable("id") Long id) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "DBA");
        triadComplianceService.enforceDomainBoundary(operator, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        dbAccountRotationService.deletePolicy(id, operator);
        return Result.success();
    }

    @Operation(summary = "立即触发指定策略的纳管数据库账号改密并验活同步")
    @PostMapping("/policies/{id}/rotate-now")
    public Result<Map<String, Object>> rotateNow(@PathVariable("id") Long id) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "DBA");
        triadComplianceService.enforceDomainBoundary(operator, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(dbAccountRotationService.rotateAccountNow(id, operator));
    }

    @Operation(summary = "查询动态临时子账号凭据租约台账")
    @GetMapping("/leases")
    public Result<List<DbEphemeralCredentialLease>> listLeases(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "DBA", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(dbAccountRotationService.listLeases(limit));
    }

    @Operation(summary = "签发动态临时最小权限数据库子账号（一次性返回短期凭据）")
    @PostMapping("/leases/issue")
    public Result<Map<String, Object>> issueLease(@RequestBody IssueLeaseRequest req) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "DBA");
        String effectiveVaultRole = (req != null && req.getVaultRole() != null && !req.getVaultRole().isBlank())
                ? req.getVaultRole()
                : (req != null ? req.getVaultSecretsRole() : null);
        return Result.success(dbAccountRotationService.issueEphemeralLease(
                req != null ? req.getTicketId() : null,
                req != null ? req.getInstanceId() : null,
                req != null ? req.getDbName() : null,
                req != null ? req.getTtlMinutes() : 30,
                effectiveVaultRole,
                operator
        ));
    }

    @Operation(summary = "提前吊销并清理指定的临时子账号租约")
    @PostMapping("/leases/{id}/revoke")
    public Result<Map<String, Object>> revokeLease(@PathVariable("id") Long id) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "DBA");
        return Result.success(dbAccountRotationService.revokeEphemeralLease(id, operator));
    }

    @Data
    public static class IssueLeaseRequest {
        private Long ticketId;
        private Long instanceId;
        private String dbName;
        private Integer ttlMinutes;
        private String vaultRole;
        private String vaultSecretsRole;
    }
}
