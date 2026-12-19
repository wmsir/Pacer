package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.BrandingService;
import com.wmdb.service.SystemConfigService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 平台全局安全与审计策略控制器
 */
@Tag(name = "平台全局安全与审计策略配置")
@RestController
@RequestMapping("/api/v1/config")
@RequiredArgsConstructor
public class SystemConfigController {

    private final SystemConfigService systemConfigService;
    private final BrandingService brandingService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "获取平台白标品牌与公开注册配置")
    @GetMapping("/branding")
    public Result<BrandingService.BrandingConfig> getBranding() {
        return Result.success(brandingService.getBranding());
    }

    @Operation(summary = "更新平台白标品牌与公开注册配置 (管理员权限)")
    @PostMapping("/branding")
    public Result<BrandingService.BrandingConfig> updateBranding(@RequestBody BrandingService.BrandingConfig dto) {
        privilegeGuard.requireAdmin();
        return Result.success(brandingService.updateBranding(dto));
    }

    @Operation(summary = "获取全局安全策略配置")
    @GetMapping("/safety-policies")
    public Result<SystemConfigService.SafetyPolicyDTO> getSafetyPolicies() {
        return Result.success(systemConfigService.getSafetyPolicies());
    }

    @Operation(summary = "更新全局安全策略配置 (管理员/DBA权限)")
    @PostMapping("/safety-policies")
    public Result<SystemConfigService.SafetyPolicyDTO> updateSafetyPolicies(@RequestBody SystemConfigService.SafetyPolicyDTO dto) {
        privilegeGuard.requireAdminOrDba();
        systemConfigService.updateSafetyPolicies(dto);
        return Result.success(systemConfigService.getSafetyPolicies());
    }

    @Operation(summary = "获取集群执行策略配置 (默认：查询走从节点/执行走主节点)")
    @GetMapping("/execution-policy")
    public Result<SystemConfigService.ExecutionPolicyDTO> getExecutionPolicy() {
        return Result.success(systemConfigService.getExecutionPolicy());
    }

    @Operation(summary = "更新集群执行策略配置 (支持动态配置多节点路由)")
    @PostMapping("/execution-policy")
    public Result<SystemConfigService.ExecutionPolicyDTO> updateExecutionPolicy(@RequestBody SystemConfigService.ExecutionPolicyDTO dto) {
        privilegeGuard.requireAdminOrDba();
        systemConfigService.updateExecutionPolicy(dto);
        return Result.success(systemConfigService.getExecutionPolicy());
    }

    @Operation(summary = "获取非生产环境（DEV/SIT/UAT/TEST）免审留痕与客户端默认提单策略")
    @GetMapping("/non-prod-policy")
    public Result<SystemConfigService.NonProdGovernancePolicyDTO> getNonProdPolicy() {
        return Result.success(systemConfigService.getNonProdPolicy());
    }

    @Operation(summary = "更新非生产环境免审留痕策略 (管理员/DBA权限，生产环境严格不可配置免审)")
    @PostMapping("/non-prod-policy")
    public Result<SystemConfigService.NonProdGovernancePolicyDTO> updateNonProdPolicy(
            @RequestBody SystemConfigService.NonProdGovernancePolicyDTO dto) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(systemConfigService.updateNonProdPolicy(dto));
    }
}