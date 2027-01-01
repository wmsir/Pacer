package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.ReleaseService;
import lombok.Data;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 数据库发布平台与主从复制拓扑控制器
 */
@RestController
@RequestMapping("/api/v1/release")
public class ReleaseController {

    private final ReleaseService releaseService;
    private final PrivilegeGuard privilegeGuard;
    private final DbInstanceService dbInstanceService;

    public ReleaseController(ReleaseService releaseService,
                             PrivilegeGuard privilegeGuard,
                             DbInstanceService dbInstanceService) {
        this.releaseService = releaseService;
        this.privilegeGuard = privilegeGuard;
        this.dbInstanceService = dbInstanceService;
    }

    @PostMapping("/canary")
    public Result<Map<String, Object>> canaryRelease(@RequestBody ReleaseRequest request) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(releaseService.canaryRelease(request.getTicketId(), request.getPercentage()));
    }

    @PostMapping("/blue-green")
    public Result<Map<String, Object>> blueGreenDeploy(@RequestBody ReleaseRequest request) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(releaseService.blueGreenDeployment(request.getTicketId(), request.getTargetEnv()));
    }

    @GetMapping("/topology")
    public Result<Map<String, Object>> getTopology(@RequestParam("instanceId") Long instanceId) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return Result.success(releaseService.getReplicationTopology(instanceId));
    }

    @PostMapping("/rollback")
    public Result<Map<String, Object>> rollback(@RequestBody ReleaseRequest request) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(releaseService.rollbackRelease(request.getReleaseId()));
    }

    @Data
    public static class ReleaseRequest {
        private Long ticketId;
        private int percentage;
        private String targetEnv;
        private String releaseId;
    }
}
