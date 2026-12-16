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
 * 多库批量变更与多环境逐级发布控制器（F14）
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
                user, req.getJobName(), req.getReleaseMode(), req.getSqlText(), req.getReason(), req.getTargets()));
    }

    @PostMapping("/jobs/{id}/advance")
    public Result<Map<String, Object>> advanceStage(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(batchReleaseService.advancePipelineStage(user, id));
    }
}
