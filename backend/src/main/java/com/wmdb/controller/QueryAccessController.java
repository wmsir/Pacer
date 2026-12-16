package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.QueryAccessRequest;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.QueryAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 库表级限时查询权限申请 API（F2）
 */
@RestController
@RequestMapping("/api/v1/query-access")
@RequiredArgsConstructor
public class QueryAccessController {

    private final QueryAccessService queryAccessService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping
    public Result<List<QueryAccessRequest>> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean onlyMine) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(queryAccessService.listRequests(user, status, onlyMine));
    }

    @GetMapping("/active")
    public Result<List<QueryAccessRequest>> activeGrants(
            @RequestParam(required = false) Long instanceId,
            @RequestParam(required = false) String dbName) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(queryAccessService.listActiveGrantsForUser(user.getUsername(), instanceId, dbName));
    }

    @PostMapping
    @SuppressWarnings("unchecked")
    public Result<QueryAccessRequest> submit(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long instanceId = body.get("instanceId") != null ? Long.parseLong(String.valueOf(body.get("instanceId"))) : null;
        String dbName = body.get("dbName") != null ? String.valueOf(body.get("dbName")) : "";
        List<String> tables = body.get("tables") instanceof List<?> rawList
                ? rawList.stream().map(String::valueOf).toList()
                : (body.get("tableNames") != null ? List.of(String.valueOf(body.get("tableNames"))) : Collections.emptyList());
        Integer expireHours = body.get("expireHours") != null ? Integer.parseInt(String.valueOf(body.get("expireHours"))) : 24;
        String reason = body.get("reason") != null ? String.valueOf(body.get("reason")) : "";
        return Result.success(queryAccessService.submitRequest(user, instanceId, dbName, tables, expireHours, reason));
    }

    @PostMapping("/{id}/approve")
    public Result<QueryAccessRequest> approve(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        SysUser approver = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : "";
        return Result.success(queryAccessService.approveRequest(id, approver, comment));
    }

    @PostMapping("/{id}/reject")
    public Result<QueryAccessRequest> reject(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        SysUser approver = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : "";
        return Result.success(queryAccessService.rejectRequest(id, approver, comment));
    }

    @PostMapping("/{id}/revoke")
    public Result<QueryAccessRequest> revoke(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        SysUser op = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : "";
        return Result.success(queryAccessService.revokeRequest(id, op, comment));
    }
}
