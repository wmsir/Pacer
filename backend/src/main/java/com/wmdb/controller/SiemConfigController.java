package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SiemExportConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SiemAuditExporter;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * SIEM 实时审计外发与 WORM 不可变归档配置控制器（P3）
 */
@Tag(name = "企业合规：SIEM 实时审计外发", description = "配置 Syslog (RFC 5424/CEF)、HTTP Webhook 与 WORM 不可变归档并监控实时投递指标")
@RestController
@RequestMapping("/api/v1/compliance/siem")
@RequiredArgsConstructor
public class SiemConfigController {

    private final SiemAuditExporter siemAuditExporter;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前 SIEM 审计外发与 WORM 归档配置")
    @GetMapping("/config")
    public Result<SiemExportConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(siemAuditExporter.getConfig());
    }

    @Operation(summary = "更新 SIEM 审计外发与 WORM 归档配置")
    @PutMapping("/config")
    public Result<SiemExportConfig> updateConfig(@RequestBody SiemConfigUpdateRequest req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        SiemExportConfig cfg = SiemExportConfig.builder()
                .enabled(req.getEnabled())
                .syslogEnabled(req.getSyslogEnabled())
                .syslogHost(req.getSyslogHost())
                .syslogPort(req.getSyslogPort())
                .syslogProtocol(req.getSyslogProtocol())
                .syslogFacility(req.getSyslogFacility())
                .webhookEnabled(req.getWebhookEnabled())
                .webhookUrl(req.getWebhookUrl())
                .wormEnabled(req.getWormEnabled())
                .wormBucket(req.getWormBucket())
                .wormPrefix(req.getWormPrefix())
                .retentionDays(req.getRetentionDays())
                .build();
        return Result.success(siemAuditExporter.updateConfig(admin, cfg, req.getWebhookSecret()));
    }

    @Operation(summary = "发送测试审计事件检验各启用外发通道的连通性")
    @PostMapping("/test")
    public Result<Map<String, Object>> testDelivery() {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(siemAuditExporter.testDelivery(admin));
    }

    @Operation(summary = "查询 SIEM 异步外发队列指标（成功/失败/丢弃/队列深度）与近期投递明细日志")
    @GetMapping("/status")
    public Result<Map<String, Object>> getStatus(
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(siemAuditExporter.getStatus(limit));
    }

    @Data
    public static class SiemConfigUpdateRequest {
        private Boolean enabled;
        private Boolean syslogEnabled;
        private String syslogHost;
        private Integer syslogPort;
        private String syslogProtocol;
        private Integer syslogFacility;
        private Boolean webhookEnabled;
        private String webhookUrl;
        private String webhookSecret;
        private Boolean wormEnabled;
        private String wormBucket;
        private String wormPrefix;
        private Integer retentionDays;
    }
}
