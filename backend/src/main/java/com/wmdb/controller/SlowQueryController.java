package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SlowQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 慢查询采集、排行分析与 AI 索引建议控制器（F16）
 */
@RestController
@RequestMapping("/api/v1/slow-query")
@RequiredArgsConstructor
public class SlowQueryController {

    private final SlowQueryService slowQueryService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping("/analyze")
    public Result<Map<String, Object>> analyze(
            @RequestParam("instanceId") Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "limit", defaultValue = "30") int limit,
            @RequestParam(value = "minAvgMs", defaultValue = "0") long minAvgMs) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(slowQueryService.analyzeSlowQueries(user, instanceId, dbName, limit, minAvgMs));
    }

    @PostMapping("/advise")
    @SuppressWarnings("unchecked")
    public Result<Map<String, Object>> advise(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long instanceId = body.get("instanceId") != null ? Long.parseLong(String.valueOf(body.get("instanceId"))) : null;
        String dbName = body.get("dbName") != null ? String.valueOf(body.get("dbName")) : null;
        String sqlText = body.get("sqlText") != null ? String.valueOf(body.get("sqlText")) : "";
        Map<String, Object> metrics = body.get("metrics") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        return Result.success(slowQueryService.adviseSlowSql(user, instanceId, dbName, sqlText, metrics));
    }

    @PostMapping("/index-advisor")
    public Result<Map<String, Object>> indexAdvisor(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long instanceId = null;
        if (body != null && body.get("instanceId") != null && !String.valueOf(body.get("instanceId")).isBlank()) {
            instanceId = Long.parseLong(String.valueOf(body.get("instanceId")));
        }
        String dbName = (body != null && body.get("dbName") != null) ? String.valueOf(body.get("dbName")) : null;
        String sqlText = (body != null && body.get("sqlText") != null) ? String.valueOf(body.get("sqlText")) : "";
        return Result.success(slowQueryService.recommendIndexes(user, instanceId, dbName, sqlText));
    }
}
