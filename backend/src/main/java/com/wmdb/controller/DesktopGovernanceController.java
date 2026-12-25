package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DesktopMdmPolicy;
import com.wmdb.model.SqlQueryResult;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DesktopGovernanceService;
import com.wmdb.service.DesktopGovernanceService.DesktopAuditEntry;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 桌面客户端企业终端管控 (MDM)、受管零凭据代理网关与审计同步控制器（P4）
 */
@Tag(name = "桌面端企业管控与托管网关", description = "提供桌面端 MDM 策略下发与配置、零凭据受管实例查询代理、端云审计同步及生产变更转发工单")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class DesktopGovernanceController {

    private final DesktopGovernanceService desktopGovernanceService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "桌面客户端获取当前租户生效的 MDM 管控策略")
    @GetMapping("/desktop/mdm-policy")
    public Result<DesktopMdmPolicy> getEffectiveMdmPolicy() {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.getEffectivePolicy());
    }

    @Operation(summary = "合规管理台查询当前租户桌面端 MDM 管控策略")
    @GetMapping("/compliance/desktop-mdm/policy")
    public Result<DesktopMdmPolicy> getComplianceMdmPolicy() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN", "SYS_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(desktopGovernanceService.getEffectivePolicy());
    }

    @Operation(summary = "合规管理台更新当前租户桌面端 MDM 管控策略")
    @PutMapping("/compliance/desktop-mdm/policy")
    public Result<DesktopMdmPolicy> updateComplianceMdmPolicy(@RequestBody DesktopMdmPolicy req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        return Result.success(desktopGovernanceService.updatePolicy(admin, req));
    }

    @Operation(summary = "获取当前用户的零凭据托管实例列表")
    @GetMapping("/desktop/managed/instances")
    public Result<List<Map<String, Object>>> listManagedInstances() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.listManagedInstances(user));
    }

    @Operation(summary = "列出托管实例下的数据库列表")
    @GetMapping("/desktop/managed/instances/{id}/databases")
    public Result<List<String>> listManagedDatabases(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.listManagedDatabases(user, id));
    }

    @Operation(summary = "列出托管实例指定数据库下的表列表")
    @GetMapping("/desktop/managed/instances/{id}/databases/{db}/tables")
    public Result<List<Map<String, Object>>> listManagedTables(
            @PathVariable("id") Long id,
            @PathVariable("db") String db) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.listManagedTables(user, id, db));
    }

    @Operation(summary = "列出托管实例指定表的字段元数据")
    @GetMapping("/desktop/managed/instances/{id}/databases/{db}/tables/{table}/columns")
    public Result<List<Map<String, Object>>> listManagedTableColumns(
            @PathVariable("id") Long id,
            @PathVariable("db") String db,
            @PathVariable("table") String table) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.listManagedTableColumns(user, id, db, table));
    }

    @Operation(summary = "经服务端安全脱敏网关代理执行桌面端只读查询")
    @PostMapping("/desktop/managed/query")
    public Result<SqlQueryResult> executeManagedQuery(@RequestBody ManagedQueryRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.executeManagedQuery(
                user,
                req != null ? req.getInstanceId() : null,
                req != null ? req.getDbName() : null,
                req != null ? req.getSql() : null,
                req != null ? req.getLimit() : null,
                req != null ? req.getPage() : null,
                req != null ? req.getPageSize() : null
        ));
    }

    @Operation(summary = "同步桌面端已脱敏审计日志至服务端防篡改审计哈希链")
    @PostMapping("/desktop/audit/sync")
    public Result<Map<String, Object>> syncDesktopAudit(@RequestBody DesktopAuditSyncRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.syncDesktopAuditEntries(
                user, req != null ? req.getEntries() : null));
    }

    @Operation(summary = "将桌面端生产或高危变更 SQL 一键转发为平台审批工单")
    @PostMapping("/desktop/managed/forward-ticket")
    public Result<Map<String, Object>> forwardTicket(@RequestBody ForwardTicketRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(desktopGovernanceService.forwardChangeToTicket(
                user,
                req != null ? req.getInstanceId() : null,
                req != null ? req.getDbName() : null,
                req != null ? req.getSqlText() : null,
                req != null ? req.getRollbackSqlText() : null,
                req != null ? req.getActionCategory() : null,
                req != null ? req.getReason() : null
        ));
    }

    @Data
    public static class ManagedQueryRequest {
        private Long instanceId;
        private String dbName;
        private String sql;
        private Integer limit;
        private Integer page;
        private Integer pageSize;
    }

    @Data
    public static class DesktopAuditSyncRequest {
        private List<DesktopAuditEntry> entries;
    }

    @Data
    public static class ForwardTicketRequest {
        private Long instanceId;
        private String dbName;
        private String sqlText;
        private String rollbackSqlText;
        private String actionCategory;
        private String reason;
    }
}
