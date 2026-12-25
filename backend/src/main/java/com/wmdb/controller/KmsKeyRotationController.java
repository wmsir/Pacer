package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.KmsKeyRingService;
import com.wmdb.service.StepUpMfaService;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * KMS 版本化信封密钥环与在线无感密钥轮换控制器（P3）
 */
@Tag(name = "企业合规：KMS 密钥信封与在线轮换", description = "查看密钥版本指纹、触发全库凭据零停机在线轮换与重加密任务")
@RestController
@RequestMapping("/api/v1/compliance/kms")
@RequiredArgsConstructor
public class KmsKeyRotationController {

    private final KmsKeyRingService kmsKeyRingService;
    private final StepUpMfaService stepUpMfaService;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前密钥环状态、版本指纹清单、密文分布及近期轮换作业")
    @GetMapping("/status")
    public Result<Map<String, Object>> getStatus() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(kmsKeyRingService.getStatus());
    }

    @Operation(summary = "触发在线无感密钥轮换并全量重加密数据库实例凭据与云端连接备份")
    @PostMapping("/rotate")
    public Result<Map<String, Object>> rotate(
            @RequestBody(required = false) RotateKeyRequest req,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser operator = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(operator, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        stepUpMfaService.requireStepUpIfEnabled(operator, StepUpMfaService.ACTION_KMS_ROTATE, "kms-key-ring", stepUpToken);
        String remark = req != null ? req.getRemark() : null;
        String externalKeyRef = req != null ? req.getExternalKeyRef() : null;
        return Result.success(kmsKeyRingService.rotateAndReencrypt(operator, remark, externalKeyRef));
    }

    @Data
    public static class RotateKeyRequest {
        private String remark;
        private String externalKeyRef;
    }
}
