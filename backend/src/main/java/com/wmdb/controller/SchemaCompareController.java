package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.model.SysUser;
import com.wmdb.schemacompare.SchemaCompareService;
import com.wmdb.security.PrivilegeGuard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "表结构对比", description = "跨库表结构对比与同步 DDL 生成（专业版）")
@RestController
@RequestMapping("/api/v1/schema-compare")
@RequiredArgsConstructor
public class SchemaCompareController {

    private final SchemaCompareService schemaCompareService;
    private final PrivilegeGuard privilegeGuard;

    @Data
    public static class CompareRequest {
        private Long sourceInstanceId;
        private String sourceDb;
        private Long targetInstanceId;
        private String targetDb;
        private Boolean includeDrops;
    }

    @Operation(summary = "对比两个库的表结构并生成让目标库与源库一致的 DDL（只读，不执行）")
    @RequiresFeature(LicenseFeature.SCHEMA_COMPARE)
    @com.wmdb.common.annotation.RateLimit(time = 60, count = 20)
    @PostMapping("/compare")
    public Result<Map<String, Object>> compare(@RequestBody CompareRequest req) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (req == null || req.getSourceInstanceId() == null || req.getTargetInstanceId() == null) {
            return Result.error("A0400", "请选择源实例和目标实例");
        }
        return Result.success(schemaCompareService.compare(user, req.getSourceInstanceId(), req.getSourceDb(),
                req.getTargetInstanceId(), req.getTargetDb(), Boolean.TRUE.equals(req.getIncludeDrops())));
    }
}
