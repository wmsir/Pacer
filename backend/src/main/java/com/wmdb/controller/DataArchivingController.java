package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DataArchiveJobLog;
import com.wmdb.model.DataArchivePolicy;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DataArchivingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 生产数据生命周期归档与定时清理控制器（P5）
 */
@Tag(name = "数据归档与生命周期治理", description = "管理归档策略、无侵入预演、分批校验归档清理、冷数据一键回溯与任务日志")
@RestController
@RequestMapping({"/api/v1/data-archiving", "/api/v1/archiving"})
@RequiredArgsConstructor
public class DataArchivingController {

    private final DataArchivingService dataArchivingService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前租户下可见的数据归档策略列表")
    @GetMapping("/policies")
    public Result<List<DataArchivePolicy>> listPolicies() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.listPolicies(user));
    }

    @Operation(summary = "新建数据归档策略")
    @PostMapping("/policies")
    public Result<DataArchivePolicy> createPolicy(@RequestBody DataArchivePolicy policy) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.createPolicy(user, policy));
    }

    @Operation(summary = "更新数据归档策略")
    @PutMapping("/policies/{id:\\d+}")
    public Result<DataArchivePolicy> updatePolicy(@PathVariable("id") Long id,
                                                  @RequestBody DataArchivePolicy policy) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.updatePolicy(user, id, policy));
    }

    @Operation(summary = "删除数据归档策略")
    @DeleteMapping("/policies/{id:\\d+}")
    public Result<Void> deletePolicy(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        dataArchivingService.deletePolicy(user, id);
        return Result.success();
    }

    @Operation(summary = "无侵入预演归档策略（估算命中行数、主键区间与分批数量）")
    @PostMapping("/policies/{id:\\d+}/dry-run")
    public Result<Map<String, Object>> dryRunPolicy(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.dryRunPolicy(user, id));
    }

    @Operation(summary = "执行数据归档策略（锁监控熔断 + 摘要回读校验 + 安全清理）")
    @PostMapping("/policies/{id:\\d+}/execute")
    public Result<Map<String, Object>> executePolicy(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.executePolicy(user, id));
    }

    @Operation(summary = "查询数据归档任务执行日志")
    @GetMapping("/jobs")
    public Result<List<DataArchiveJobLog>> listJobs(
            @RequestParam(value = "policyId", required = false) Long policyId,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.listJobs(user, policyId, limit));
    }

    @Operation(summary = "冷归档数据一键回溯恢复（校验 SHA-256 摘要并幂等写回源表）")
    @PostMapping("/jobs/{jobId:\\d+}/unarchive")
    public Result<Map<String, Object>> unarchiveJob(
            @PathVariable("jobId") Long jobId,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataArchivingService.unarchiveJob(user, jobId, body));
    }
}
