package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DriverApprovalRequest;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DriverFourEyesApprovalService;
import com.wmdb.service.JdbcDriverSandboxExecutor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 非白名单数据库驱动四眼审批与隔离沙箱状态控制器（P4）
 */
@Tag(name = "数据库驱动四眼安全审批", description = "管理非白名单外置驱动双人四眼审批及进程级驱动隔离沙箱状态")
@RestController
@RequestMapping("/api/v1/drivers/approvals")
@RequiredArgsConstructor
public class DriverApprovalController {

    private final DriverFourEyesApprovalService approvalService;
    private final JdbcDriverSandboxExecutor sandboxExecutor;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询非白名单驱动四眼审批申请列表")
    @GetMapping
    public Result<List<DriverApprovalRequest>> listApprovals(
            @RequestParam(value = "status", required = false) String status) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "SYS_ADMIN", "SEC_ADMIN", "AUDIT_ADMIN", "AUDITOR");
        return Result.success(approvalService.listRequests(status));
    }

    @Operation(summary = "提交非白名单驱动包四眼审批申请")
    @PostMapping("/request")
    public Result<DriverApprovalRequest> submitApprovalRequest(@RequestBody DriverApprovalSubmitRequest req) {
        SysUser uploader = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "SYS_ADMIN");
        long fileSize = (req != null && req.getFileSizeBytes() != null) ? req.getFileSizeBytes() : 0L;
        return Result.success(approvalService.requestApproval(
                uploader,
                req != null ? req.getJarFilename() : null,
                req != null ? req.getSha256Hash() : null,
                fileSize,
                req != null ? req.getReason() : null
        ));
    }

    @Operation(summary = "安全保密员审批通过非白名单驱动（强制四眼分离）")
    @PostMapping("/{id}/approve")
    public Result<DriverApprovalRequest> approveRequest(
            @PathVariable("id") Long id,
            @RequestBody(required = false) DriverApprovalDecisionRequest req) {
        SysUser approver = privilegeGuard.requireAnyRole("SEC_ADMIN", "ADMIN", "SUPER_ADMIN");
        return Result.success(approvalService.approveRequest(id, approver, req != null ? req.getComment() : null));
    }

    @Operation(summary = "安全保密员驳回非白名单驱动审批申请")
    @PostMapping("/{id}/reject")
    public Result<DriverApprovalRequest> rejectRequest(
            @PathVariable("id") Long id,
            @RequestBody(required = false) DriverApprovalDecisionRequest req) {
        SysUser approver = privilegeGuard.requireAnyRole("SEC_ADMIN", "ADMIN", "SUPER_ADMIN");
        return Result.success(approvalService.rejectRequest(id, approver, req != null ? req.getComment() : null));
    }

    @Operation(summary = "查询进程级外置驱动隔离沙箱状态")
    @GetMapping("/sandbox-status")
    public Result<Map<String, Object>> getSandboxStatus() {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(sandboxExecutor.getSandboxStatus());
    }

    @Data
    public static class DriverApprovalSubmitRequest {
        private String jarFilename;
        private String sha256Hash;
        private Long fileSizeBytes;
        private String reason;
    }

    @Data
    public static class DriverApprovalDecisionRequest {
        private String comment;
    }
}
