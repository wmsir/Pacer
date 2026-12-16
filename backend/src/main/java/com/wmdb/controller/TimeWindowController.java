package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DbInstance;
import com.wmdb.model.TimeWindowPolicy;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.TimeWindowService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 查询与变更时间窗口及节假日封网策略控制器（F18）
 */
@RestController
@RequestMapping("/api/v1/time-windows")
@RequiredArgsConstructor
public class TimeWindowController {

    private final TimeWindowService timeWindowService;
    private final DbInstanceService dbInstanceService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping
    public Result<List<TimeWindowPolicy>> listPolicies() {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(timeWindowService.listPolicies());
    }

    @PostMapping
    public Result<TimeWindowPolicy> savePolicy(@RequestBody TimeWindowPolicy policy) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        return Result.success(timeWindowService.savePolicy(policy));
    }

    @DeleteMapping("/{id}")
    public Result<Void> deletePolicy(@PathVariable("id") Long id) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        timeWindowService.deletePolicy(id);
        return Result.success(null);
    }

    @GetMapping("/evaluate")
    public Result<TimeWindowService.WindowCheckResult> evaluateNow(
            @RequestParam("instanceId") Long instanceId,
            @RequestParam(value = "actionType", defaultValue = "CHANGE") String actionType) {
        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, privilegeGuard.requireAuthenticatedUser());
        return Result.success(timeWindowService.evaluateAccess(inst, actionType, LocalDateTime.now()));
    }
}
