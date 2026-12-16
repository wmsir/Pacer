package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlAuditRule;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.SqlAuditRuleEngine;
import com.wmdb.service.SqlAuditRuleService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可配置 SQL 审核规则库 API（F1）
 */
@RestController
@RequestMapping("/api/v1/audit-rules")
@RequiredArgsConstructor
public class SqlAuditRuleController {

    private final SqlAuditRuleService ruleService;
    private final SqlAuditRuleEngine ruleEngine;
    private final DbInstanceMapper dbInstanceMapper;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping
    public Result<Map<String, Object>> listRules(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String edition,
            @RequestParam(required = false) String keyword) {
        List<SqlAuditRule> rules = ruleService.listRules(category, edition, keyword);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", rules);
        out.put("proUnlocked", ruleService.isProRulesUnlocked());
        out.put("total", rules.size());
        return Result.success(out);
    }

    @PutMapping("/{id}")
    public Result<SqlAuditRule> updateRule(@PathVariable Long id, @RequestBody Map<String, Object> body) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(ruleService.updateRule(id, body));
    }

    @PostMapping
    public Result<SqlAuditRule> createCustomRule(@RequestBody Map<String, Object> body) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(ruleService.createCustomRule(body));
    }

    @DeleteMapping("/{id}")
    public Result<String> deleteCustomRule(@PathVariable Long id) {
        privilegeGuard.requireAdminOrDba();
        ruleService.deleteCustomRule(id);
        return Result.success("自定义规则已删除");
    }

    @PostMapping("/reset")
    public Result<Map<String, Object>> resetDefaults() {
        privilegeGuard.requireAdminOrDba();
        List<SqlAuditRule> rules = ruleService.ensureDefaultRulesSeeded();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", rules);
        out.put("proUnlocked", ruleService.isProRulesUnlocked());
        out.put("total", rules.size());
        return Result.success(out);
    }

    /**
     * 在线试跑 SQL 审核规则库（提交前实时预检与规则测试器共用）
     */
    @PostMapping("/check")
    public Result<SqlAuditRuleEngine.AuditReport> checkSql(@RequestBody Map<String, Object> body) {
        String sqlText = body.get("sqlText") != null ? String.valueOf(body.get("sqlText")) : "";
        if (sqlText.trim().isEmpty()) {
            throw new BusinessException("A0400", "待检测 SQL 内容不能为空");
        }
        String dbType = body.get("dbType") != null ? String.valueOf(body.get("dbType")) : "mysql";
        String env = body.get("env") != null ? String.valueOf(body.get("env")) : "PROD";
        if (body.get("instanceId") != null) {
            try {
                Long instId = Long.parseLong(String.valueOf(body.get("instanceId")));
                DbInstance inst = dbInstanceMapper.selectById(instId);
                if (inst != null) {
                    if (inst.getDbType() != null && !inst.getDbType().isBlank()) dbType = inst.getDbType();
                    if (inst.getEnv() != null && !inst.getEnv().isBlank()) env = inst.getEnv();
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return Result.success(ruleEngine.evaluate(sqlText, dbType, env));
    }
}
