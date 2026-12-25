package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.ScimLifecycleEvent;
import com.wmdb.model.ScimProvisioningConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.ScimLifecycleService;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SCIM 2.0 (RFC 7643/7644) 协议端点与入转调离管理控制器（P3）
 */
@Tag(name = "企业合规：SCIM 2.0 身份生命周期联动", description = "提供标准 SCIM 2.0 用户同步接口及入转调离自动化处置策略配置")
@RestController
@RequiredArgsConstructor
public class ScimController {

    public static final String SCIM_MEDIA_TYPE = "application/scim+json;charset=UTF-8";

    private final ScimLifecycleService scimLifecycleService;
    private final PrivilegeGuard privilegeGuard;
    private final TriadComplianceService triadComplianceService;

    // =========================================================================
    // 1. 标准 SCIM 2.0 协议端点（/scim/v2/** 与 /api/scim/v2/**，Bearer Token 鉴权）
    // =========================================================================

    @Operation(summary = "SCIM 2.0 ServiceProviderConfig 元数据")
    @GetMapping(value = {"/scim/v2/ServiceProviderConfig", "/api/scim/v2/ServiceProviderConfig"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> serviceProviderConfig(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader) {
        return executeScim(authHeader, HttpStatus.OK, cfg -> scimLifecycleService.getServiceProviderConfig());
    }

    @Operation(summary = "SCIM 2.0 查询用户列表（支持 filter/startIndex/count）")
    @GetMapping(value = {"/scim/v2/Users", "/api/scim/v2/Users"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> listUsers(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @RequestParam(value = "filter", required = false) String filter,
            @RequestParam(value = "startIndex", required = false, defaultValue = "1") Integer startIndex,
            @RequestParam(value = "count", required = false, defaultValue = "50") Integer count) {
        return executeScim(authHeader, HttpStatus.OK, cfg -> scimLifecycleService.listScimUsers(filter, startIndex, count));
    }

    @Operation(summary = "SCIM 2.0 查询单个用户")
    @GetMapping(value = {"/scim/v2/Users/{id}", "/api/scim/v2/Users/{id}"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> getUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable("id") String id) {
        return executeScim(authHeader, HttpStatus.OK, cfg -> scimLifecycleService.getScimUser(id));
    }

    @Operation(summary = "SCIM 2.0 创建新用户 (Joiner)")
    @PostMapping(value = {"/scim/v2/Users", "/api/scim/v2/Users"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> createUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @RequestBody Map<String, Object> payload) {
        return executeScim(authHeader, HttpStatus.CREATED, cfg -> scimLifecycleService.createScimUser(payload, "SCIM_IDP"));
    }

    @Operation(summary = "SCIM 2.0 全量更新用户（自动识别 Mover 转岗与 Leaver 离职）")
    @PutMapping(value = {"/scim/v2/Users/{id}", "/api/scim/v2/Users/{id}"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> replaceUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable("id") String id,
            @RequestBody Map<String, Object> payload) {
        return executeScim(authHeader, HttpStatus.OK, cfg -> scimLifecycleService.replaceScimUser(id, payload, "SCIM_IDP"));
    }

    @Operation(summary = "SCIM 2.0 增量修补用户（支持 Operations.replace active=false 触发离职处置）")
    @PatchMapping(value = {"/scim/v2/Users/{id}", "/api/scim/v2/Users/{id}"}, produces = SCIM_MEDIA_TYPE)
    public ResponseEntity<Map<String, Object>> patchUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable("id") String id,
            @RequestBody Map<String, Object> payload) {
        return executeScim(authHeader, HttpStatus.OK, cfg -> scimLifecycleService.patchScimUser(id, payload, "SCIM_IDP"));
    }

    @Operation(summary = "SCIM 2.0 停用/注销用户（触发 Leaver 冻结、全端会话吊销与待办交接）")
    @DeleteMapping(value = {"/scim/v2/Users/{id}", "/api/scim/v2/Users/{id}"})
    public ResponseEntity<?> deleteUser(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authHeader,
            @PathVariable("id") String id) {
        String prevTenant = TenantContextHolder.peekTenantId();
        try {
            ScimProvisioningConfig cfg = scimLifecycleService.authenticateScimBearer(authHeader);
            TenantContextHolder.setTenantId(cfg.getTenantId() != null ? cfg.getTenantId() : "1");
            scimLifecycleService.deleteScimUser(id, "SCIM_IDP");
            return ResponseEntity.noContent().build();
        } catch (BusinessException be) {
            return buildScimErrorResponse(be);
        } finally {
            restoreTenant(prevTenant);
        }
    }

    // =========================================================================
    // 2. 管理端配置、凭据轮换与演练接口（/api/v1/compliance/scim/**）
    // =========================================================================

    @Operation(summary = "获取 SCIM 2.0 身份生命周期同步配置")
    @GetMapping("/api/v1/compliance/scim/config")
    public Result<ScimProvisioningConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(scimLifecycleService.getConfig());
    }

    @Operation(summary = "更新 SCIM 2.0 身份生命周期同步配置")
    @PutMapping("/api/v1/compliance/scim/config")
    public Result<ScimProvisioningConfig> updateConfig(@RequestBody ScimProvisioningConfig req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(scimLifecycleService.updateConfig(admin, req));
    }

    @Operation(summary = "生成或轮换 SCIM 2.0 Bearer 凭据（仅本次响应展示明文）")
    @PostMapping("/api/v1/compliance/scim/rotate-token")
    public Result<Map<String, Object>> rotateToken() {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(scimLifecycleService.rotateBearerToken(admin));
    }

    @Operation(summary = "查询 SCIM 入转调离联动处置审计流水")
    @GetMapping("/api/v1/compliance/scim/events")
    public Result<List<ScimLifecycleEvent>> listEvents(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(scimLifecycleService.listEvents(limit));
    }

    @Operation(summary = "管理员模拟触发员工转岗 (MOVER) 或离职 (LEAVER) 自动化处置演练")
    @PostMapping("/api/v1/compliance/scim/simulate-event")
    public Result<ScimLifecycleEvent> simulateEvent(@RequestBody SimulateLifecycleRequest req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        String newDept = req.getNewDepartment() != null ? req.getNewDepartment() : req.getNewDept();
        String newGroup = req.getNewResourceGroup() != null ? req.getNewResourceGroup() : req.getNewGroup();
        return Result.success(scimLifecycleService.simulateLifecycleEvent(
                admin, req.getEventType(), req.getUsername(), newDept, newGroup, req.getHandoffManager()));
    }

    // =========================================================================
    // 内部协议辅助
    // =========================================================================

    @FunctionalInterface
    private interface ScimAction {
        Map<String, Object> run(ScimProvisioningConfig cfg);
    }

    private ResponseEntity<Map<String, Object>> executeScim(String authHeader, HttpStatus okStatus, ScimAction action) {
        String prevTenant = TenantContextHolder.peekTenantId();
        try {
            ScimProvisioningConfig cfg = scimLifecycleService.authenticateScimBearer(authHeader);
            TenantContextHolder.setTenantId(cfg.getTenantId() != null ? cfg.getTenantId() : "1");
            Map<String, Object> body = action.run(cfg);
            return ResponseEntity.status(okStatus)
                    .contentType(MediaType.parseMediaType(SCIM_MEDIA_TYPE))
                    .body(body);
        } catch (BusinessException be) {
            return buildScimErrorResponse(be);
        } finally {
            restoreTenant(prevTenant);
        }
    }

    private ResponseEntity<Map<String, Object>> buildScimErrorResponse(BusinessException be) {
        HttpStatus status = switch (be.getCode() != null ? be.getCode() : "A0400") {
            case "A0220" -> HttpStatus.UNAUTHORIZED;
            case "A0301", "A0403" -> HttpStatus.FORBIDDEN;
            case "A0404" -> HttpStatus.NOT_FOUND;
            case "A0409" -> HttpStatus.CONFLICT;
            default -> HttpStatus.BAD_REQUEST;
        };
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("schemas", List.of(ScimLifecycleService.SCIM_ERROR_SCHEMA));
        err.put("status", String.valueOf(status.value()));
        err.put("detail", be.getMessage());
        return ResponseEntity.status(status)
                .contentType(MediaType.parseMediaType(SCIM_MEDIA_TYPE))
                .body(err);
    }

    private static void restoreTenant(String prevTenant) {
        if (prevTenant != null && !prevTenant.isBlank()) {
            TenantContextHolder.setTenantId(prevTenant);
        } else {
            TenantContextHolder.clear();
        }
    }

    @Data
    public static class SimulateLifecycleRequest {
        private String eventType;
        private String username;
        private String newDepartment;
        private String newDept;
        private String newResourceGroup;
        private String newGroup;
        private String handoffManager;
    }
}
