package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AiDbaService;
import lombok.Data;
import org.springframework.web.bind.annotation.*;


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

    @PostMapping("/ask")
    @RequiresFeature(LicenseFeature.AI_ASSISTANT)
    public Result<String> askQuestion(@RequestBody DbaQuestionRequest request) {
        privilegeGuard.requireAuthenticatedUser();
        String question = request.getQuestion() == null ? "" : request.getQuestion().trim();
        if (question.isEmpty() || question.length() > 4000) {
            throw new BusinessException("A0400", "问题不能为空，且不超过 4000 字");
        }
        return Result.success(aiDbaService.askDatabaseQuestion(question));
    }

    @Data
    public static class DbaQuestionRequest {
        private String question;
    }
}
