package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.BatchReleaseService;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 多库批量变更与多环境逐级发布控制器（F14 + Polish #3）
 */
@RestController
@RequestMapping("/api/v1/batch-release")
@RequiredArgsConstructor
public class BatchReleaseController {

    private final BatchReleaseService batchReleaseService;
    private final PrivilegeGuard privilegeGuard;

    @Data
    public static class CreateBatchJobRequest {
        private String jobName;
        private String releaseMode;
        private String sqlText;
        private String reason;
        private List<BatchReleaseService.TargetSpec> targets;
        private Integer soakMinutes;
        private Integer maxConcurrency;
        private Integer failureThresholdPct;
    }

    @Data
    public static class PrecheckStageRequest {
        private Integer targetStageOrder;
        private Integer soakMinutes;
        private Boolean checkDrift;
    }

    @GetMapping("/jobs")
    public Result<List<Map<String, Object>>> listJobs() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(batchReleaseService.listJobs(user));
    }

    @GetMapping("/jobs/{id}")
    public Result<Map<String, Object>> getJobDetail(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(batchReleaseService.getJobDetail(user, id));
    }

    @PostMapping("/jobs")
    public Result<Map<String, Object>> createJob(@RequestBody CreateBatchJobRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(batchReleaseService.createBatchJob(
                user,
                req.getJobName(),
                req.getReleaseMode(),
                req.getSqlText(),
                req.getReason(),
                req.getTargets(),
                req.getSoakMinutes(),
                req.getMaxConcurrency(),
                req.getFailureThresholdPct()));
    }

    @PostMapping("/jobs/{id}/precheck-stage")
    public Result<Map<String, Object>> precheckStage(
            @PathVariable("id") Long id,
            @RequestBody(required = false) PrecheckStageRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Integer targetStage = req != null ? req.getTargetStageOrder() : null;
        Integer soakMinutes = req != null ? req.getSoakMinutes() : null;
        Boolean checkDrift = req != null ? req.getCheckDrift() : Boolean.TRUE;
        return Result.success(batchReleaseService.precheckStage(user, id, targetStage, soakMinutes, checkDrift));
    }

    @PostMapping("/jobs/{id}/advance")
    public Result<Map<String, Object>> advanceStage(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Integer soakMinutes = body != null && body.get("soakMinutes") != null
                ? Integer.parseInt(String.valueOf(body.get("soakMinutes")))
                : null;
        Boolean skipDrift = body != null && body.get("skipDriftCheck") != null
                ? Boolean.parseBoolean(String.valueOf(body.get("skipDriftCheck")))
                : Boolean.FALSE;
        return Result.success(batchReleaseService.advancePipelineStage(user, id, soakMinutes, skipDrift));
    }
}
