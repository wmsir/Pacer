package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AiDbaService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * AI DBA 控制器
 *
 * @author wm
 */
@RestController
@RequestMapping("/api/v1/ai-dba")
public class AiDbaController {

    private final AiDbaService aiDbaService;
    private final PrivilegeGuard privilegeGuard;

    public AiDbaController(AiDbaService aiDbaService,
                           PrivilegeGuard privilegeGuard) {
        this.aiDbaService = aiDbaService;
        this.privilegeGuard = privilegeGuard;
    }

    @Operation(summary = "AI DBA 数据库技术问答")
    @PostMapping("/ask")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    public Result<String> askQuestion(@RequestBody DbaQuestionRequest request) {
        privilegeGuard.requireAuthenticatedUser();
        String question = request != null && request.getQuestion() != null ? request.getQuestion().trim() : "";
        if (question.isEmpty() || question.length() > 4000) {
            throw new BusinessException("A0400", "问题不能为空，且不超过 4000 字");
        }
        return Result.success(aiDbaService.askDatabaseQuestion(question));
    }

    @Operation(summary = "AI DBA 结合实时只读证据链执行根因诊断与问答")
    @PostMapping("/diagnose")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    public Result<Map<String, Object>> diagnoseWithContext(@RequestBody DbaQuestionRequest request) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String question = request != null && request.getQuestion() != null ? request.getQuestion().trim() : "";
        String sql = request != null && request.getSql() != null ? request.getSql().trim() : "";
        if (question.length() > 4000) {
            throw new BusinessException("A0400", "问题描述不能超过 4000 字");
        }
        if (question.isEmpty() && sql.isEmpty() && (request == null || request.getInstanceId() == null)) {
            throw new BusinessException("A0400", "请提供排障问题、SQL 语句或目标数据库实例");
        }
        return Result.success(aiDbaService.askDatabaseQuestionWithRca(
                user,
                request != null ? request.getInstanceId() : null,
                request != null ? request.getDbName() : null,
                sql,
                question));
    }

    @Data
    public static class DbaQuestionRequest {
        private String question;
        private Long instanceId;
        private String dbName;
        private String sql;
    }
}
