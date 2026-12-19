package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.EnterpriseSsoService;
import com.wmdb.service.TotpService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 企业认证控制器（F4：LDAP/AD 登录、OIDC 钉钉/企微/飞书/通用单点登录、TOTP 2FA 双因素认证）
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class EnterpriseAuthController {

    private final EnterpriseSsoService enterpriseSsoService;
    private final TotpService totpService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping("/enterprise/providers")
    public Result<Map<String, Object>> publicProviders() {
        return Result.success(enterpriseSsoService.getPublicProviders());
    }

    @GetMapping("/enterprise/config")
    public Result<EnterpriseSsoService.EnterpriseAuthConfig> getConfig() {
        privilegeGuard.requireAdmin();
        return Result.success(enterpriseSsoService.getConfig(true));
    }

    @PostMapping("/enterprise/config")
    public Result<String> saveConfig(@RequestBody EnterpriseSsoService.EnterpriseAuthConfig config) {
        privilegeGuard.requireAdmin();
        enterpriseSsoService.updateConfig(config);
        return Result.success("企业单点登录与 LDAP 配置已保存");
    }

    @RateLimit(time = 60, count = 10)
    @PostMapping("/ldap/login")
    public Result<Map<String, Object>> ldapLogin(@RequestBody Map<String, String> body) {
        return Result.success(enterpriseSsoService.authenticateLdap(
                body.get("username"), body.get("password")));
    }

    @GetMapping("/oidc/authorize")
    public Result<Map<String, Object>> oidcAuthorize() {
        return Result.success(enterpriseSsoService.buildOidcAuthorizeUrl());
    }

    @RateLimit(time = 60, count = 10)
    @PostMapping("/oidc/callback")
    public Result<Map<String, Object>> oidcCallback(@RequestBody Map<String, String> body) {
        return Result.success(enterpriseSsoService.handleOidcCallback(
                body.get("code"), body.get("state")));
    }

    // ==================== 2FA 双因素认证（TOTP） ====================

    @GetMapping("/2fa/status")
    public Result<Map<String, Object>> twoFactorStatus() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(Map.of(
                "enabled", totpService.isTotpEnabled(user),
                "username", user.getUsername()
        ));
    }

    @PostMapping("/2fa/setup")
    public Result<Map<String, Object>> beginTwoFactorSetup() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(totpService.beginSetup(user));
    }

    @RateLimit(time = 60, count = 10)
    @PostMapping("/2fa/confirm")
    public Result<Map<String, Object>> confirmTwoFactor(@RequestBody Map<String, String> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(totpService.confirmEnable(user, body.get("code")));
    }

    @RateLimit(time = 60, count = 10)
    @PostMapping("/2fa/disable")
    public Result<String> disableTwoFactor(@RequestBody Map<String, String> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        totpService.disable(user, body.get("code"));
        return Result.success("双因素认证 (2FA) 已关闭");
    }
}
