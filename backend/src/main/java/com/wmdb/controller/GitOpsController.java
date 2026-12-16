package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.GitOpsService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * GitOps 仓库变更集成与 Webhook 接收控制器（F15）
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
