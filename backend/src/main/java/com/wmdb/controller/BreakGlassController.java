package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.BreakGlassRecord;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.BreakGlassService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 双人应急破窗通道控制器（封网紧急豁免 + 联合确认 + 24 小时强制事后补审）
 */
@Tag(name = "双人应急破窗通道", description = "提供封网故障应急豁免申请、第二复核人一次性口令确认、窗口生效校验与 24h 事后强制复盘补审")
@RestController
@RequestMapping("/api/v1/break-glass")
@RequiredArgsConstructor
public class BreakGlassController {

    private final BreakGlassService breakGlassService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询应急破窗台账列表")
    @GetMapping("/records")
    public Result<List<BreakGlassRecord>> listRecords(
            @RequestParam(value = "status", required = false) String status) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(breakGlassService.listRecords(user, status));
    }

    @Operation(summary = "发起双人应急破窗申请")
    @PostMapping("/request")
    public Result<Map<String, Object>> requestBreakGlass(@RequestBody BreakGlassRequest request) {
        SysUser applicant = privilegeGuard.requireAuthenticatedUser();
        Map<String, Object> result = breakGlassService.requestBreakGlass(
                applicant,
                request != null ? request.getInstanceId() : null,
                request != null ? request.getDbName() : null,
                request != null ? request.getIncidentNo() : null,
                request != null ? request.getReason() : null,
                request != null ? request.getCoApproverUsername() : null,
                request != null ? request.getApplicantTotpCode() : null,
                request != null ? request.getDurationMinutes() : null
        );
        return Result.success(result);
    }

    @Operation(summary = "第二复核人联合确认并激活破窗豁免窗口")
    @PostMapping("/{id}/confirm")
    public Result<BreakGlassRecord> confirmBreakGlass(
            @PathVariable("id") Long id,
            @RequestBody BreakGlassConfirmRequest request) {
        SysUser coApprover = privilegeGuard.requireAuthenticatedUser();
        BreakGlassRecord record = breakGlassService.confirmBreakGlass(
                id,
                coApprover,
                request != null ? request.getConfirmCode() : null,
                request != null ? request.getCoApproverTotpCode() : null
        );
        return Result.success(record);
    }

    @Operation(summary = "提交 24 小时强制事后复盘补审")
    @PostMapping("/{id}/post-review")
    public Result<BreakGlassRecord> completePostReview(
            @PathVariable("id") Long id,
            @RequestBody BreakGlassPostReviewRequest request) {
        SysUser reviewer = privilegeGuard.requireAuthenticatedUser();
        boolean verifiedOk = request == null || request.getVerifiedOk() == null || Boolean.TRUE.equals(request.getVerifiedOk());
        BreakGlassRecord record = breakGlassService.completePostReview(
                id,
                reviewer,
                request != null ? request.getReviewNotes() : null,
                request != null ? request.getRootCause() : null,
                verifiedOk
        );
        return Result.success(record);
    }

    @Operation(summary = "主动吊销正在生效或待确认的破窗通道")
    @PostMapping("/{id}/revoke")
    public Result<BreakGlassRecord> revokeBreakGlass(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body) {
        SysUser operator = privilegeGuard.requireAuthenticatedUser();
        String reason = body != null ? body.get("reason") : null;
        return Result.success(breakGlassService.revokeBreakGlass(id, operator, reason));
    }

    @Operation(summary = "校验当前用户或指定用户在目标实例上是否拥有生效中的破窗豁免窗口")
    @GetMapping("/active-check")
    public Result<Map<String, Object>> activeCheck(
            @RequestParam("instanceId") Long instanceId,
            @RequestParam(value = "username", required = false) String username) {
        SysUser current = privilegeGuard.requireAuthenticatedUser();
        String targetUser = current.getUsername();
        if (username != null && !username.isBlank()
                && privilegeGuard.hasAnyRole(current, "ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR", "SEC_ADMIN")) {
            targetUser = username.trim();
        }
        boolean active = breakGlassService.hasActiveBreakGlass(targetUser, instanceId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", active);
        out.put("instanceId", instanceId);
        out.put("username", targetUser);
        return Result.success(out);
    }

    @Data
    public static class BreakGlassRequest {
        private Long instanceId;
        private String dbName;
        private String incidentNo;
        private String reason;
        private String coApproverUsername;
        private String applicantTotpCode;
        private Integer durationMinutes;
    }

    @Data
    public static class BreakGlassConfirmRequest {
        private String confirmCode;
        private String coApproverTotpCode;
    }

    @Data
    public static class BreakGlassPostReviewRequest {
        private String reviewNotes;
        private String rootCause;
        private Boolean verifiedOk;
    }
}
