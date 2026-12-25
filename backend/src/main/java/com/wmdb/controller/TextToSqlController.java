package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AiQuotaService;
import com.wmdb.service.TextToSqlService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 受控自然语言转只读 SQL 控制器（P4）
 */
@Tag(name = "查询台受控自然语言转 SQL", description = "仅基于授权表结构元数据生成只读 SQL，强制通过只读与防脱敏侧信道双重校验")
@RestController
@RequestMapping("/api/v1/query-workbench/text-to-sql")
public class TextToSqlController {

    private final TextToSqlService textToSqlService;
    private final PrivilegeGuard privilegeGuard;
    private final AiQuotaService aiQuotaService;

    @Autowired
    public TextToSqlController(TextToSqlService textToSqlService,
                               PrivilegeGuard privilegeGuard,
                               @Autowired(required = false) AiQuotaService aiQuotaService) {
        this.textToSqlService = textToSqlService;
        this.privilegeGuard = privilegeGuard;
        this.aiQuotaService = aiQuotaService;
    }

    @Operation(summary = "基于授权表 DDL 元数据生成受控只读 SQL（零业务行出境）")
    @PostMapping({"", "/generate"})
    public Result<Map<String, Object>> generate(@RequestBody TextToSqlGenerateRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (aiQuotaService != null) {
            aiQuotaService.consumeOrThrow(user);
        }
        Long instanceId = req != null ? req.getInstanceId() : null;
        String dbName = req != null ? req.getDbName() : null;
        List<String> tableNames = req != null
                ? (req.getTableNames() != null ? req.getTableNames() : req.getTables())
                : null;
        String prompt = req != null
                ? (req.getNaturalLanguagePrompt() != null && !req.getNaturalLanguagePrompt().isBlank()
                ? req.getNaturalLanguagePrompt() : req.getPrompt())
                : null;
        return Result.success(textToSqlService.generateReadOnlySql(user, instanceId, dbName, tableNames, prompt));
    }

    @Data
    public static class TextToSqlGenerateRequest {
        private Long instanceId;
        private String dbName;
        private List<String> tableNames;
        private List<String> tables;
        private String naturalLanguagePrompt;
        private String prompt;
    }
}
