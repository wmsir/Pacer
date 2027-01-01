package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.GitOpsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * GitOps 变更集成、PR/MR SQL 自动审核与 Webhook 接收控制器
 */
@RestController
@RequestMapping("/api/v1/gitops")
@RequiredArgsConstructor
public class GitOpsController {

    private final GitOpsService gitOpsService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping("/configs")
    public Result<List<Map<String, Object>>> listConfigs() {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        return Result.success(gitOpsService.listConfigs());
    }

    @PostMapping("/configs")
    public Result<Map<String, Object>> saveConfig(@RequestBody Map<String, Object> body) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        return Result.success(gitOpsService.saveConfig(body));
    }

    @DeleteMapping("/configs/{id}")
    public Result<Void> deleteConfig(@PathVariable("id") Long id) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA");
        gitOpsService.deleteConfig(id);
        return Result.success(null);
    }

    @PostMapping("/review-preview")
    public Result<Map<String, Object>> previewSqlReview(@RequestBody Map<String, Object> body) {
        privilegeGuard.requireAuthenticatedUser();
        String sql = body != null && body.get("sqlText") != null ? String.valueOf(body.get("sqlText")) : "";
        String dialect = body != null && body.get("dialect") != null ? String.valueOf(body.get("dialect")) : "mysql";
        String env = body != null && body.get("env") != null ? String.valueOf(body.get("env")) : "PROD";
        return Result.success(gitOpsService.reviewSql(sql, dialect, env));
    }

    @PostMapping("/webhook/github")
    public Result<Map<String, Object>> githubWebhook(
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestHeader(value = "X-GitHub-Event", required = false) String eventType,
            @RequestBody String rawBody) {
        return Result.success(gitOpsService.handleGitHubWebhook(signature, eventType, rawBody));
    }

    @PostMapping("/webhook/gitlab")
    public Result<Map<String, Object>> gitlabWebhook(
            @RequestHeader(value = "X-Gitlab-Token", required = false) String token,
            @RequestHeader(value = "X-Gitlab-Event", required = false) String eventType,
            @RequestBody String rawBody) {
        return Result.success(gitOpsService.handleGitLabWebhook(token, eventType, rawBody));
    }
}
