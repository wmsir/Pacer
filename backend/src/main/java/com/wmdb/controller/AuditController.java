package com.wmdb.controller;

import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.common.Result;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AuditChainService;
import com.wmdb.service.AuditService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * SQL 审计与合规中心控制器
 *
 * @author wm
 */
@Tag(name = "SQL 审计与安全合规中心", description = "提供 SQL 审计日志检索、安全合规大屏聚合统计及审计报表一键导出功能")
@Slf4j
@RestController
@RequestMapping("/api/v1/audit")
@RequiredArgsConstructor
public class AuditController {

    private final AuditService auditService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "多维度检索 SQL 审计日志列表")
    @GetMapping("/logs")
    public Result<Map<String, Object>> listAuditLogs(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "ticketId", required = false) Long ticketId,
            @RequestParam(value = "minDuration", required = false) Long minDuration,
            @RequestParam(value = "maxDuration", required = false) Long maxDuration,
            @RequestParam(value = "page", defaultValue = "1") Integer page,
            @RequestParam(value = "size", defaultValue = "20") Integer size) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.listAuditLogs(keyword, status, ticketId, minDuration, maxDuration, page, size));
    }

    @Operation(summary = "获取企业数据安全与 SQL 合规分析大屏指标")
    @GetMapping("/dashboard-stats")
    public Result<Map<String, Object>> getDashboardStats() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.getDashboardStats());
    }

    @Operation(summary = "一键校验 SM3 防篡改审计哈希链完整性")
    @GetMapping("/verify-chain")
    public Result<AuditChainService.VerificationReport> verifyHashChain() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.verifyHashChain());
    }

    @Operation(summary = "生成多维度等保合规审计统计报表（按人、实例、时间段 + 哈希链校验结果）")
    @RequiresFeature(LicenseFeature.AUDIT_EXPORT)
    @GetMapping("/compliance-report")
    public Result<Map<String, Object>> getComplianceReport(
            @RequestParam(value = "startDate", required = false) String startDate,
            @RequestParam(value = "endDate", required = false) String endDate,
            @RequestParam(value = "executor", required = false) String executor,
            @RequestParam(value = "instanceId", required = false) Long instanceId) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.getComplianceReport(startDate, endDate, executor, instanceId));
    }

    @Operation(summary = "一键导出 SQL 审计日志或合规报告（支持 format=csv 或 html）")
    @RequiresFeature(LicenseFeature.AUDIT_EXPORT)
    @GetMapping("/export")
    public void exportAuditLogs(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "ticketId", required = false) Long ticketId,
            @RequestParam(value = "format", defaultValue = "csv") String format,
            HttpServletResponse response) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        auditService.exportAuditLogs(keyword, status, ticketId, format, response);
    }

    @Operation(summary = "多维度检索在线只读查询与 EXPLAIN 审计日志")
    @GetMapping("/query-logs")
    public Result<Map<String, Object>> listQueryAuditLogs(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "opType", required = false) String opType,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "username", required = false) String username,
            @RequestParam(value = "minDuration", required = false) Long minDuration,
            @RequestParam(value = "maxDuration", required = false) Long maxDuration,
            @RequestParam(value = "page", defaultValue = "1") Integer page,
            @RequestParam(value = "size", defaultValue = "20") Integer size) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.listQueryAuditLogs(keyword, opType, dbName, status, username, minDuration, maxDuration, page, size));
    }

    @Operation(summary = "获取在线查询审计策略配置")
    @GetMapping("/query-config")
    public Result<com.wmdb.service.QueryAuditConfigService.AuditPolicyConfig> getQueryAuditConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
        return Result.success(auditService.getQueryAuditConfig());
    }

    @Operation(summary = "更新在线查询审计策略配置")
    @PostMapping("/query-config")
    public Result<String> updateQueryAuditConfig(@RequestBody com.wmdb.service.QueryAuditConfigService.AuditPolicyConfig config) {
        privilegeGuard.requireAdminOrDba();
        auditService.updateQueryAuditConfig(config);
        return Result.success("查询审计策略已成功更新生效");
    }
}

