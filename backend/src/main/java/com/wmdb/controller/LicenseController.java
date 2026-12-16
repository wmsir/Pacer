package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.license.LicenseService;
import com.wmdb.security.PrivilegeGuard;
import lombok.Data;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 商业授权接口：查看状态、导入授权码、移除授权码。
 */
@RestController
@RequestMapping("/api/v1/license")
public class LicenseController {

    private final LicenseService licenseService;
    private final PrivilegeGuard privilegeGuard;

    public LicenseController(LicenseService licenseService, PrivilegeGuard privilegeGuard) {
        this.licenseService = licenseService;
        this.privilegeGuard = privilegeGuard;
    }

    /**
     * 当前授权状态、配额与用量（登录用户可见，用于前端展示版本与功能开关）。
     */
    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(licenseService.getStatus());
    }

    /**
     * 兼容旧版前端的接口，返回内容与 /status 相同。
     */
    @GetMapping("/check")
    public Result<Map<String, Object>> checkLicense() {
        return status();
    }

    @PostMapping("/activate")
    public Result<Map<String, Object>> activate(@RequestBody ActivateRequest request) {
        privilegeGuard.requireAdmin();
        return Result.success(licenseService.activate(request != null ? request.getLicenseKey() : null));
    }

    @PostMapping("/activate-online")
    public Result<Map<String, Object>> activateOnline(@RequestBody OnlineActivateRequest request) {
        privilegeGuard.requireAdmin();
        return Result.success(licenseService.activateOnline(
                request != null ? request.getActivationCode() : null,
                request != null ? request.getServerUrl() : null));
    }

    @DeleteMapping
    public Result<Map<String, Object>> deactivate() {
        privilegeGuard.requireAdmin();
        return Result.success(licenseService.deactivate());
    }

    @Data
    public static class ActivateRequest {
        private String licenseKey;
    }

    @Data
    public static class OnlineActivateRequest {
        private String activationCode;
        private String serverUrl;
    }
}
