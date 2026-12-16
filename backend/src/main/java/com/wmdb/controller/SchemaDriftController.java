package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SchemaBaseline;
import com.wmdb.model.SchemaDriftRecord;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SchemaDriftService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 表结构漂移基线与巡检控制器（F13）
 */
@RestController
@RequestMapping("/api/v1/schema-drift")
@RequiredArgsConstructor
public class SchemaDriftController {

    private final SchemaDriftService schemaDriftService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping("/baselines")
    public Result<List<Map<String, Object>>> listBaselines() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(schemaDriftService.listBaselines(user));
    }

    @PostMapping("/baselines/capture")
    public Result<SchemaBaseline> captureBaseline(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD");
        Long instanceId = body.get("instanceId") != null ? Long.parseLong(String.valueOf(body.get("instanceId"))) : null;
        String dbName = body.get("dbName") != null ? String.valueOf(body.get("dbName")) : "";
        return Result.success(schemaDriftService.captureBaseline(user, instanceId, dbName));
    }

    @PostMapping("/baselines/{id}/check")
    public Result<SchemaDriftRecord> checkBaselineNow(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(schemaDriftService.checkBaselineNow(user, id));
    }

    @DeleteMapping("/baselines/{id}")
    public Result<Void> deleteBaseline(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        schemaDriftService.deleteBaseline(user, id);
        return Result.success(null);
    }

    @GetMapping("/records")
    public Result<List<SchemaDriftRecord>> listRecords(
            @RequestParam(value = "baselineId", required = false) Long baselineId,
            @RequestParam(value = "limit", defaultValue = "30") int limit) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(schemaDriftService.listDriftRecords(user, baselineId, limit));
    }
}
