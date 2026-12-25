package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.model.UserPasskeyCredential;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.WebAuthnPasskeyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 通行密钥 (WebAuthn / Passkey) 注册与高危操作二次核验控制器（P4）
 */
@Tag(name = "企业合规：Passkey 通行密钥二次核验", description = "提供通行密钥绑定管理与硬件安全密钥 Step-Up MFA 断言核验")
@RestController
@RequestMapping("/api/v1/compliance/passkey")
@RequiredArgsConstructor
public class WebAuthnPasskeyController {

    private final WebAuthnPasskeyService passkeyService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前用户已绑定的 Passkey 通行密钥列表")
    @GetMapping("/credentials")
    public Result<List<UserPasskeyCredential>> listMyCredentials() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(passkeyService.listMyCredentials(user));
    }

    @Operation(summary = "解绑并删除当前用户指定的 Passkey 通行密钥")
    @DeleteMapping("/credentials/{id}")
    public Result<Void> deleteMyCredential(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        passkeyService.deleteMyCredential(user, id);
        return Result.success(null);
    }

    @Operation(summary = "发起 Passkey 通行密钥注册挑战")
    @PostMapping({"/register/begin", "/register/options"})
    public Result<Map<String, Object>> beginRegistration(
            @RequestBody(required = false) PasskeyBeginRequest req,
            HttpServletRequest httpReq) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String origin = resolveOrigin(req != null ? req.getOrigin() : null, httpReq);
        String rpId = resolveRpId(req != null ? req.getRpId() : null, httpReq);
        return Result.success(passkeyService.beginRegistration(user, rpId, origin));
    }

    @Operation(summary = "完成 Passkey 通行密钥注册校验并落库")
    @PostMapping({"/register/finish", "/register/verify"})
    public Result<UserPasskeyCredential> finishRegistration(@RequestBody PasskeyFinishRegistrationRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String spki = req != null ? firstNonBlank(req.getPublicKeySpki(), req.getPublicKeySpkiB64()) : null;
        String clientData = req != null ? firstNonBlank(req.getClientDataJson(), req.getClientDataJsonB64()) : null;
        String authData = req != null ? firstNonBlank(req.getAuthenticatorData(), req.getAuthenticatorDataB64()) : null;
        return Result.success(passkeyService.finishRegistration(
                user,
                req != null ? req.getCredentialId() : null,
                spki,
                req != null ? req.getAlgorithm() : null,
                clientData,
                authData,
                req != null ? req.getDeviceName() : null,
                req != null ? req.getTransports() : null
        ));
    }

    @Operation(summary = "发起高危操作 Passkey Step-Up 核验断言挑战")
    @PostMapping({"/step-up/begin", "/step-up/options"})
    public Result<Map<String, Object>> beginStepUp(
            @RequestBody PasskeyStepUpBeginRequest req,
            HttpServletRequest httpReq) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String origin = resolveOrigin(req != null ? req.getOrigin() : null, httpReq);
        String rpId = resolveRpId(req != null ? req.getRpId() : null, httpReq);
        return Result.success(passkeyService.beginStepUpAssertion(
                user,
                req != null ? req.getActionCode() : null,
                req != null ? req.getTargetRef() : null,
                rpId,
                origin
        ));
    }

    @Operation(summary = "核验 Passkey 断言签名并签发高危操作二次核验令牌 (X-Pacer-Step-Up)")
    @PostMapping("/step-up/verify")
    public Result<Map<String, Object>> verifyStepUp(
            @RequestBody PasskeyStepUpVerifyRequest req,
            HttpServletRequest httpReq) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String clientIp = httpReq != null ? httpReq.getRemoteAddr() : "127.0.0.1";
        String clientData = req != null ? firstNonBlank(req.getClientDataJson(), req.getClientDataJsonB64()) : null;
        String authData = req != null ? firstNonBlank(req.getAuthenticatorData(), req.getAuthenticatorDataB64()) : null;
        String sig = req != null ? firstNonBlank(req.getSignature(), req.getSignatureB64()) : null;
        return Result.success(passkeyService.verifyStepUpAssertion(
                user,
                req != null ? req.getCredentialId() : null,
                clientData,
                authData,
                sig,
                req != null ? req.getActionCode() : null,
                req != null ? req.getTargetRef() : null,
                clientIp
        ));
    }

    private static String firstNonBlank(String primary, String fallback) {
        if (StringUtils.hasText(primary)) return primary;
        return StringUtils.hasText(fallback) ? fallback : null;
    }

    private static String resolveOrigin(String explicitOrigin, HttpServletRequest httpReq) {
        if (StringUtils.hasText(explicitOrigin)) {
            return explicitOrigin.trim();
        }
        if (httpReq != null) {
            String headerOrigin = httpReq.getHeader("Origin");
            if (StringUtils.hasText(headerOrigin)) {
                return headerOrigin.trim();
            }
            String scheme = httpReq.getScheme();
            String host = httpReq.getServerName();
            int port = httpReq.getServerPort();
            boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                    || ("https".equalsIgnoreCase(scheme) && port == 443);
            return defaultPort ? (scheme + "://" + host) : (scheme + "://" + host + ":" + port);
        }
        return "http://localhost";
    }

    private static String resolveRpId(String explicitRpId, HttpServletRequest httpReq) {
        if (StringUtils.hasText(explicitRpId)) {
            return explicitRpId.trim();
        }
        if (httpReq != null && StringUtils.hasText(httpReq.getServerName())) {
            return httpReq.getServerName().trim();
        }
        return "localhost";
    }

    @Data
    public static class PasskeyBeginRequest {
        private String rpId;
        private String origin;
    }

    @Data
    public static class PasskeyFinishRegistrationRequest {
        private String credentialId;
        private String publicKeySpki;
        private String publicKeySpkiB64;
        private String algorithm;
        private String clientDataJson;
        private String clientDataJsonB64;
        private String authenticatorData;
        private String authenticatorDataB64;
        private String deviceName;
        private String transports;
    }

    @Data
    public static class PasskeyStepUpBeginRequest {
        private String actionCode;
        private String targetRef;
        private String rpId;
        private String origin;
    }

    @Data
    public static class PasskeyStepUpVerifyRequest {
        private String credentialId;
        private String clientDataJson;
        private String clientDataJsonB64;
        private String authenticatorData;
        private String authenticatorDataB64;
        private String signature;
        private String signatureB64;
        private String actionCode;
        private String targetRef;
    }
}
