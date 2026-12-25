package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.OpenApiKey;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.OpenApiKeyService;
import com.wmdb.service.StepUpMfaService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

import java.util.Date;
import java.util.List;

/**
 * OpenAPI 密钥管理控制器（B17，仅管理员可操作）
 */
@Tag(name = "OpenAPI 密钥管理", description = "创建、轮换、吊销 OpenAPI Key，配置权限范围与 IP 白名单")
@RestController
@RequestMapping("/api/v1/openapi-keys")
@RequiredArgsConstructor
public class OpenApiKeyController {

    private final OpenApiKeyService openApiKeyService;
    private final PrivilegeGuard privilegeGuard;

    @Autowired(required = false)
    private StepUpMfaService stepUpMfaService;

    @Operation(summary = "查询 OpenAPI 密钥列表")
    @GetMapping
    public Result<List<OpenApiKey>> list() {
        privilegeGuard.requireAdmin();
        return Result.success(openApiKeyService.listKeys());
    }

    @Operation(summary = "创建新的 OpenAPI 密钥（仅返回一次明文 Secret）")
    @PostMapping
    public Result<OpenApiKeyService.CreateOrRotateResult> create(
            @RequestBody UpsertKeyRequest req,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAdmin();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_OPENAPI_KEY_MANAGE, "create", stepUpToken);
        }
        String operator = admin != null ? admin.getUsername() : "admin";
        return Result.success(openApiKeyService.createKey(
                req.getName(), req.getPrincipal(), req.getScopes(), req.getIpWhitelist(), req.getExpiresAt(), operator));
    }

    @Operation(summary = "更新 OpenAPI 密钥策略（范围、IP 白名单、有效期、状态）")
    @PutMapping("/{id}")
    public Result<OpenApiKey> update(
            @PathVariable("id") Long id,
            @RequestBody UpsertKeyRequest req,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAdmin();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_OPENAPI_KEY_MANAGE, String.valueOf(id), stepUpToken);
        }
        return Result.success(openApiKeyService.updateKey(
                id, req.getName(), req.getPrincipal(), req.getScopes(), req.getIpWhitelist(), req.getExpiresAt(), req.getStatus()));
    }

    @Operation(summary = "轮换 OpenAPI 密钥 Secret（仅返回一次新 Secret）")
    @PostMapping("/{id}/rotate")
    public Result<OpenApiKeyService.CreateOrRotateResult> rotate(
            @PathVariable("id") Long id,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAdmin();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_OPENAPI_KEY_MANAGE, String.valueOf(id), stepUpToken);
        }
        return Result.success(openApiKeyService.rotateSecret(id));
    }

    @Operation(summary = "吊销 OpenAPI 密钥")
    @PostMapping("/{id}/revoke")
    public Result<String> revoke(
            @PathVariable("id") Long id,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAdmin();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_OPENAPI_KEY_MANAGE, String.valueOf(id), stepUpToken);
        }
        openApiKeyService.revokeKey(id);
        return Result.success("密钥已吊销");
    }

    @Operation(summary = "删除 OpenAPI 密钥")
    @DeleteMapping("/{id}")
    public Result<String> delete(
            @PathVariable("id") Long id,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser admin = privilegeGuard.requireAdmin();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(admin, StepUpMfaService.ACTION_OPENAPI_KEY_MANAGE, String.valueOf(id), stepUpToken);
        }
        openApiKeyService.deleteKey(id);
        return Result.success("密钥已删除");
    }

    @Data
    public static class UpsertKeyRequest {
        private String name;
        private String principal;
        private String scopes;
        private String ipWhitelist;
        private Date expiresAt;
        private Integer status;
    }
}
