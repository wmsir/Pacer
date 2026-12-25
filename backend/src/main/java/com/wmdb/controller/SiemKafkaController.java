package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SiemKafkaConfig;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SiemKafkaPublisher;
import com.wmdb.service.TriadComplianceService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * SIEM 实时审计流 Kafka 通道配置与连通性测试控制器（P4）
 */
@Tag(name = "企业合规：SIEM Kafka 实时流", description = "配置并测试 SIEM 实时审计事件 Kafka 流发布通道")
@RestController
@RequestMapping("/api/v1/compliance/siem/kafka")
@RequiredArgsConstructor
public class SiemKafkaController {

    private final SiemKafkaPublisher siemKafkaPublisher;
    private final TriadComplianceService triadComplianceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前 SIEM Kafka 实时通道配置与投递计数指标")
    @GetMapping
    public Result<SiemKafkaConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(siemKafkaPublisher.getConfig());
    }

    @Operation(summary = "更新 SIEM Kafka 实时通道配置")
    @PutMapping
    public Result<SiemKafkaConfig> updateConfig(@RequestBody Map<String, Object> req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(siemKafkaPublisher.updateConfig(admin, req));
    }

    @Operation(summary = "发送测试审计事件检验 Kafka 集群连通性与认证配置")
    @PostMapping("/test")
    public Result<Map<String, Object>> testConnection() {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        return Result.success(siemKafkaPublisher.testConnection(admin));
    }
}
