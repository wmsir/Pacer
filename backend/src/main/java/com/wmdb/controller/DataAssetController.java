package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DataAssetService;
import com.wmdb.service.DbInstanceService;
import org.springframework.web.bind.annotation.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据资产与表级血缘图谱控制器
 */
@RestController
@RequestMapping("/api/v1/asset")
public class DataAssetController {

    private final DataAssetService dataAssetService;
    private final PrivilegeGuard privilegeGuard;
    private final DbInstanceService dbInstanceService;

    public DataAssetController(DataAssetService dataAssetService,
                               PrivilegeGuard privilegeGuard,
                               DbInstanceService dbInstanceService) {
        this.dataAssetService = dataAssetService;
        this.privilegeGuard = privilegeGuard;
        this.dbInstanceService = dbInstanceService;
    }

    @GetMapping("/overview")
    public Result<Map<String, Object>> getOverview() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataAssetService.getAssetOverview(user));
    }

    @GetMapping("/lineage")
    public Result<Map<String, Object>> getLineage(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "tableName", required = false) String tableName) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            return Result.success(dataAssetService.getLineage(user, instanceId, dbName, tableName));
        }
        Map<String, Object> empty = new LinkedHashMap<>();
        empty.put("nodes", Collections.emptyList());
        empty.put("edges", Collections.emptyList());
        empty.put("items", dataAssetService.analyzeDataLineage(tableName));
        empty.put("probeStatus", "INSTANCE_REQUIRED");
        empty.put("probeMessage", "请选择目标数据库实例与库名以加载表级血缘图谱");
        return Result.success(empty);
    }

    @GetMapping("/column-lineage-summary")
    public Result<Map<String, Object>> getColumnLineageSummary(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "dbName", required = false) String dbName,
            @RequestParam(value = "tableName", required = false) String tableName) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
        }
        return Result.success(dataAssetService.getColumnLineageSummary(user, instanceId, dbName, tableName));
    }
}
