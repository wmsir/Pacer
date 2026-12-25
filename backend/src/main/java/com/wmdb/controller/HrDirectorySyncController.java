package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.HrDirectorySyncConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.HrDirectorySyncService;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 企业 HR 通讯录原生事件回调（飞书 / 钉钉 / 企业微信）与 LDAP/AD 增量同步控制器（P4）
 */
@Tag(name = "企业合规：HR 通讯录事件回调与 LDAP 增量同步", description = "接收飞书/钉钉/企业微信通讯录变更回调并配置定时 LDAP/AD 增量同步")
@RestController
@RequiredArgsConstructor
public class HrDirectorySyncController {

    private final HrDirectorySyncService hrDirectorySyncService;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    // =========================================================================
    // 公开 Webhook 端点（通过提供方签名 / Token 鉴权，不依赖 JWT）
    // =========================================================================

    @Operation(summary = "接收飞书 / 钉钉 / 企业微信 HR 通讯录变更事件 POST 回调")
    @PostMapping("/api/v1/hr/webhook/{provider}")
    public ResponseEntity<Object> handleWebhookPost(
            @PathVariable("provider") String provider,
            @RequestBody(required = false) String rawBody,
            @RequestHeader Map<String, String> headers,
            @RequestParam Map<String, String> queryParams) {
        Map<String, Object> result = hrDirectorySyncService.handleWebhook(provider, rawBody, headers, queryParams);
        // 飞书 URL 校验握手要求顶层直接返回 {"challenge": "..."}
        if (Boolean.TRUE.equals(result.get("_rawChallenge"))) {
            return ResponseEntity.ok(Map.of("challenge", result.getOrDefault("challenge", "")));
        }
        return ResponseEntity.ok(Result.success(result));
    }

    @Operation(summary = "企业微信通讯录回调 URL GET 验证握手")
    @GetMapping(value = "/api/v1/hr/webhook/{provider}", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> handleWebhookGet(
            @PathVariable("provider") String provider,
            @RequestParam(value = "msg_signature", required = false) String msgSignature,
            @RequestParam(value = "signature", required = false) String signature,
            @RequestParam(value = "timestamp", required = false) String timestamp,
            @RequestParam(value = "nonce", required = false) String nonce,
            @RequestParam(value = "echostr", required = false) String echostr) {
        String sig = (msgSignature != null && !msgSignature.isBlank()) ? msgSignature : signature;
        String verifiedEcho = hrDirectorySyncService.verifyWeComUrlHandshake(sig, timestamp, nonce, echostr);
        return ResponseEntity.ok(verifiedEcho);
    }

    // =========================================================================
    // 管理端配置与手动同步端点
    // =========================================================================

    @Operation(summary = "查询企业 HR 通讯录回调与 LDAP/AD 增量同步配置")
    @GetMapping("/api/v1/compliance/hr-sync/config")
    public Result<HrDirectorySyncConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(hrDirectorySyncService.getConfig());
    }

    @Operation(summary = "更新企业 HR 通讯录回调与 LDAP/AD 增量同步配置")
    @PutMapping("/api/v1/compliance/hr-sync/config")
    public Result<HrDirectorySyncConfig> updateConfig(@RequestBody Map<String, Object> req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(hrDirectorySyncService.updateConfig(admin, req));
    }

    @Operation(summary = "手动立即触发一次 LDAP/AD 增量同步与在离职状态对账")
    @PostMapping("/api/v1/compliance/hr-sync/ldap-sync-now")
    public Result<Map<String, Object>> syncLdapNow() {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN");
        return Result.success(hrDirectorySyncService.runLdapIncrementalSync(admin.getUsername()));
    }
}
