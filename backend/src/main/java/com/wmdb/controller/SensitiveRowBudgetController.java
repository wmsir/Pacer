package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SensitiveRowBudgetConfig;
import com.wmdb.model.SensitiveRowBudgetUsage;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SensitiveRowBudgetService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 防拖库日累计敏感行配额与熔断管控 API（P2）
 */
@Tag(name = "敏感行配额管控", description = "日累计敏感数据查询行数配额配置、消耗监控与熔断解除")
@RestController
@RequestMapping("/api/v1/compliance/row-budget")
@RequiredArgsConstructor
public class SensitiveRowBudgetController {

    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "查询当前用户今日 L4/L3/L2/L1 敏感行配额与剩余额度")
    @GetMapping("/my")
    public Result<SensitiveRowBudgetService.UserBudgetStatus> myBudget() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(sensitiveRowBudgetService.getMyBudgetStatus(user));
    }

    @Operation(summary = "获取当前租户敏感行配额管控策略配置")
    @GetMapping("/config")
    public Result<SensitiveRowBudgetConfig> getConfig() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "SEC_ADMIN", "AUDITOR", "AUDIT_ADMIN");
        return Result.success(sensitiveRowBudgetService.getConfig());
    }

    @Operation(summary = "更新当前租户敏感行配额管控策略配置")
    @PutMapping("/config")
    public Result<SensitiveRowBudgetConfig> updateConfig(@RequestBody SensitiveRowBudgetConfig req) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        return Result.success(sensitiveRowBudgetService.updateConfig(admin, req));
    }

    @Operation(summary = "查询指定日期各用户敏感行消耗与熔断记录")
    @GetMapping("/usage")
    public Result<List<SensitiveRowBudgetUsage>> listUsage(
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "onlyBroken", defaultValue = "false") boolean onlyBroken) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "SEC_ADMIN", "AUDITOR", "AUDIT_ADMIN");
        return Result.success(sensitiveRowBudgetService.listUsage(date, onlyBroken));
    }

    @Operation(summary = "重置指定用户当日敏感行消耗计数并解除熔断")
    @PostMapping("/reset/{username}")
    public Result<Map<String, Object>> resetUserBudget(@PathVariable("username") String username) {
        SysUser admin = privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "SEC_ADMIN");
        return Result.success(sensitiveRowBudgetService.resetUserBudget(admin, username));
    }
}
