package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DatabaseInspectionService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 数据库巡检控制器
 *
 * @author wm
 */
/* 预览功能：当前返回的是演示数据，默认不对外暴露。设置 wmdb.preview-features.enabled=true 才会注册这些接口。 */
@ConditionalOnProperty(name = "wmdb.preview-features.enabled", havingValue = "true")
@RestController
@RequestMapping("/api/v1/inspection")
public class DatabaseInspectionController {

    private final DatabaseInspectionService inspectionService;
    private final PrivilegeGuard privilegeGuard;

    public DatabaseInspectionController(DatabaseInspectionService inspectionService,
                                        PrivilegeGuard privilegeGuard) {
        this.inspectionService = inspectionService;
        this.privilegeGuard = privilegeGuard;
    }

    @PostMapping("/generate")
    public Result<Map<String, Object>> generateReport(@RequestParam("instanceId") Long instanceId) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(inspectionService.generateInspectionReport(instanceId));
    }
}
