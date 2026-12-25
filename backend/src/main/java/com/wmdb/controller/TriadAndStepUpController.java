package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.ComplianceTriadConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.StepUpMfaService;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 三员分立职责隔离与高危操作二次身份核验 (Step-Up MFA) 控制器（P3）
 */
@Tag(name = "企业合规：三员分立与二次核验", description = "配置三员分立互斥策略、生成合规体检报告及签发高危操作 Step-Up MFA 核验令牌")
@RestController
@RequestMapping("/api/v1/compliance")
@RequiredArgsConstructor
public class TriadAndStepUpController {

    private final TriadComplianceService triadComplianceService;
    private final StepUpMfaService stepUpMfaService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询三员分立与高危二次核验策略配置")
    @GetMapping("/triad/config")
    public Result<ComplianceTriadConfig> getTriadConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(triadComplianceService.getConfig());
    }

    @Operation(summary = "更新三员分立与高危二次核验策略配置")
    @PutMapping("/triad/config")
    public Result<ComplianceTriadConfig> updateTriadConfig(
            @RequestBody ComplianceTriadConfig req,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_TRIAD_CONFIG_CHANGE, null, stepUpToken);
        return Result.success(triadComplianceService.updateConfig(admin, req));
    }

    @Operation(summary = "获取三员分立合规体检报告（角色互斥冲突检测与 Step-Up 覆盖统计）")
    @GetMapping("/triad/report")
    public Result<Map<String, Object>> getTriadReport() {
        SysUser user = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        triadComplianceService.enforceDomainBoundary(user, TriadComplianceService.DOMAIN_AUDIT_READ);
        return Result.success(triadComplianceService.buildComplianceReport());
    }

    @Operation(summary = "校验动态口令或密码回退并签发高危操作二次核验令牌 (X-Pacer-Step-Up)")
    @PostMapping("/step-up/verify")
    public Result<Map<String, Object>> verifyStepUp(@RequestBody StepUpVerifyRequest req, HttpServletRequest httpReq) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String actionCode = req != null ? req.getActionCode() : null;
        String targetRef = req != null ? req.getTargetRef() : null;
        String totpCode = req != null ? req.getTotpCode() : null;
        String passwordFallback = req != null
                ? (req.getPasswordFallback() != null && !req.getPasswordFallback().isBlank()
                ? req.getPasswordFallback() : req.getPassword())
                : null;
        String clientIp = httpReq != null ? httpReq.getRemoteAddr() : "127.0.0.1";
        return Result.success(stepUpMfaService.verifyAndIssueToken(
                user, actionCode, targetRef, totpCode, passwordFallback, clientIp));
    }

    @Operation(summary = "获取当前用户的二次核验策略状态及 2FA 绑定情况")
    @GetMapping("/step-up/status")
    public Result<Map<String, Object>> getStepUpStatus() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(stepUpMfaService.getStatusForUser(user));
    }

    @Data
    public static class StepUpVerifyRequest {
        private String actionCode;
        private String targetRef;
        private String totpCode;
        private String passwordFallback;
        private String password;
    }
}
