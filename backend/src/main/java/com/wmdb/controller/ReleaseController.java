package com.wmdb.controller;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.ReleaseService;
import lombok.Data;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 数据库发布平台控制器
 *
 * @author wm
 */
/* 预览功能：当前返回的是演示数据，默认不对外暴露。设置 wmdb.preview-features.enabled=true 才会注册这些接口。 */
@ConditionalOnProperty(name = "wmdb.preview-features.enabled", havingValue = "true")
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

    @org.springframework.web.bind.annotation.GetMapping("/topology")
    public Result<Map<String, Object>> getTopology(@org.springframework.web.bind.annotation.RequestParam("instanceId") Long instanceId) {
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
