package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.KmsExternalProviderConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.ExternalKmsProviderService;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 外部 KMS / Vault / 云密钥托管与国密 HSM 适配器配置控制器（P4）
 */
@Tag(name = "企业合规：外部 KMS 与国密 HSM 适配器", description = "配置并测试外部密钥托管服务（HashiCorp Vault、阿里云 KMS、AWS KMS、国密 HSM）")
@RestController
@RequestMapping("/api/v1/compliance/kms/provider")
@RequiredArgsConstructor
public class KmsExternalProviderController {

    private final ExternalKmsProviderService externalKmsProviderService;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前外部 KMS / 国密 HSM 适配器配置")
    @GetMapping
    public Result<KmsExternalProviderConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(externalKmsProviderService.getConfig());
    }

    @Operation(summary = "更新外部 KMS / 国密 HSM 适配器配置")
    @PutMapping
    public Result<KmsExternalProviderConfig> updateConfig(@RequestBody Map<String, Object> req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(externalKmsProviderService.updateConfig(admin, req));
    }

    @Operation(summary = "执行外部密钥托管适配器加解密闭环自测")
    @PostMapping("/test")
    public Result<Map<String, Object>> testProvider() {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(externalKmsProviderService.testProvider(admin));
    }
}
