package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DatabaseInspectionService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * 数据库真实健康巡检控制器
 */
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
    public Result<Map<String, Object>> generateReport(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestBody(required = false) Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAdminOrDba();
        Long resolvedId = instanceId;
        if (resolvedId == null && body != null && body.get("instanceId") != null) {
            try {
                resolvedId = Long.parseLong(String.valueOf(body.get("instanceId")).trim());
            } catch (NumberFormatException ex) {
                throw new BusinessException("A0400", "目标实例 ID 格式无效");
            }
        }
        return Result.success(inspectionService.generateInspectionReport(user, resolvedId));
    }

    @GetMapping("/reports")
    public Result<List<Map<String, Object>>> listReports(
            @RequestParam(value = "instanceId", required = false) Long instanceId,
            @RequestParam(value = "limit", defaultValue = "30") int limit) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(inspectionService.listInspectionReports(user, instanceId, limit));
    }

    @GetMapping("/reports/{id:\\d+}/export-html")
    public ResponseEntity<String> exportReportHtml(@PathVariable("id") Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String html = inspectionService.exportReportHtml(user, id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"inspection-report-" + id + ".html\"")
                .contentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8))
                .body(html);
    }
}
