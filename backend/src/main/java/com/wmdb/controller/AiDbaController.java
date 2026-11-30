package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.AiDbaService;
import com.wmdb.service.DbInstanceService;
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
    private final DbInstanceService dbInstanceService;

    public AiDbaController(AiDbaService aiDbaService,
                           PrivilegeGuard privilegeGuard,
                           DbInstanceService dbInstanceService) {
        this.aiDbaService = aiDbaService;
        this.privilegeGuard = privilegeGuard;
        this.dbInstanceService = dbInstanceService;
    }

    @PostMapping("/ask")
    public Result<String> askQuestion(@RequestBody DbaQuestionRequest request) {
        privilegeGuard.requireAuthenticatedUser();
        return Result.success(aiDbaService.askDatabaseQuestion(request.getQuestion()));
    }

    @GetMapping("/capacity-predict")
    public Result<Map<String, Object>> predictCapacity(@RequestParam("instanceId") Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return Result.success(aiDbaService.predictCapacity(instanceId));
    }

    @Data
    public static class DbaQuestionRequest {
        private String question;
    }
}
