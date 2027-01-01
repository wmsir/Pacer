package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.OnlineDdlAndTeamQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 在线无锁 DDL 运行时限流控制与团队参数化共享查询库控制器
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OnlineDdlAndTeamQueryController {

    private final OnlineDdlAndTeamQueryService service;
    private final PrivilegeGuard privilegeGuard;

    // ==================== 在线无锁 DDL 运行时控制 ====================

    @PostMapping("/online-ddl/precheck")
    public Result<Map<String, Object>> precheckOnlineDdl(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.precheckOnlineDdl(user, body != null ? body : Collections.emptyMap()));
    }

    @PostMapping("/online-ddl/analyze-instant")
    public Result<Map<String, Object>> analyzeInstantDdl(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.analyzeInstantDdl(user, body != null ? body : Collections.emptyMap()));
    }

    @GetMapping("/online-ddl/tickets/{ticketId}")
    public Result<Map<String, Object>> getOnlineDdlState(@PathVariable("ticketId") Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.getControlState(user, ticketId));
    }

    @PostMapping("/online-ddl/tickets/{ticketId}/throttle")
    public Result<Map<String, Object>> throttleOnlineDdl(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Integer chunkSize = parseInt(body != null ? body.get("chunkSize") : null);
        Integer maxLagSec = parseInt(body != null ? body.get("maxLagSec") : null);
        Boolean requireManualCutover = parseBool(body != null ? body.get("requireManualCutover") : null);
        return Result.success(service.updateThrottle(user, ticketId, chunkSize, maxLagSec, requireManualCutover));
    }

    @PostMapping("/online-ddl/tickets/{ticketId}/pause")
    public Result<Map<String, Object>> pauseOnlineDdl(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String reason = body != null && body.get("reason") != null ? String.valueOf(body.get("reason")) : null;
        return Result.success(service.pauseOnlineDdl(user, ticketId, reason));
    }

    @PostMapping("/online-ddl/tickets/{ticketId}/resume")
    public Result<Map<String, Object>> resumeOnlineDdl(@PathVariable("ticketId") Long ticketId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.resumeOnlineDdl(user, ticketId));
    }

    @PostMapping("/online-ddl/tickets/{ticketId}/approve-cutover")
    public Result<Map<String, Object>> approveCutover(
            @PathVariable("ticketId") Long ticketId,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : null;
        Boolean forceOverride = parseBool(body != null ? body.get("forceOverrideDiskCheck") : null);
        return Result.success(service.approveCutover(user, ticketId, comment, forceOverride));
    }

    // ==================== 团队参数化共享查询库与排障短链 ====================

    @GetMapping("/team-queries/list")
    public Result<List<Map<String, Object>>> listTeamQueries(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "resourceGroupId", required = false) Long resourceGroupId,
            @RequestParam(value = "tag", required = false) String tag) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.listTeamQueries(user, keyword, instanceId, resourceGroupId, tag));
    }

    @PostMapping("/team-queries/save")
    public Result<Map<String, Object>> saveTeamQuery(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.saveTeamQuery(user, body != null ? body : Collections.emptyMap()));
    }

    @DeleteMapping("/team-queries/{id}")
    public Result<Void> deleteTeamQuery(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        service.deleteTeamQuery(user, id);
        return Result.success(null);
    }

    @PostMapping("/team-queries/{id}/execute")
    public Result<Map<String, Object>> executeTeamQuery(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.executeTeamQuery(user, id, body != null ? body : Collections.emptyMap()));
    }

    @PostMapping("/team-queries/{id}/permalink")
    public Result<Map<String, Object>> generatePermalink(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Integer ttlHours = parseInt(body != null ? body.get("ttlHours") : null);
        return Result.success(service.generatePermalink(user, id, ttlHours));
    }

    @GetMapping("/team-queries/permalink/{code}")
    public Result<Map<String, Object>> resolvePermalink(@PathVariable("code") String code) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(service.resolvePermalink(user, code));
    }

    private static Integer parseInt(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : Integer.parseInt(s);
    }

    private static Boolean parseBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(String.valueOf(v).trim());
    }
}
