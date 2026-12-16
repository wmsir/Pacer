package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DataExportService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 异步数据导出工单 API（F6）
 */
@RestController
@RequestMapping("/api/v1/data-export")
@RequiredArgsConstructor
public class DataExportController {

    private final DataExportService dataExportService;
    private final PrivilegeGuard privilegeGuard;

    @GetMapping
    public Result<List<DataExportTask>> list(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean onlyMine) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        return Result.success(dataExportService.listTasks(user, status, onlyMine));
    }

    @PostMapping
    public Result<DataExportTask> submit(@RequestBody Map<String, Object> body) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Long instanceId = body.get("instanceId") != null ? Long.parseLong(String.valueOf(body.get("instanceId"))) : null;
        String dbName = body.get("dbName") != null ? String.valueOf(body.get("dbName")) : "";
        String sqlText = body.get("sqlText") != null ? String.valueOf(body.get("sqlText")) : "";
        Integer maxRows = body.get("maxRows") != null ? Integer.parseInt(String.valueOf(body.get("maxRows"))) : 50000;
        String reason = body.get("reason") != null ? String.valueOf(body.get("reason")) : "";
        return Result.success(dataExportService.submitExportRequest(user, instanceId, dbName, sqlText, maxRows, reason));
    }

    @PostMapping("/{id}/approve")
    public Result<DataExportTask> approve(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        SysUser approver = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : "";
        return Result.success(dataExportService.approveAndStartExport(id, approver, comment));
    }

    @PostMapping("/{id}/reject")
    public Result<DataExportTask> reject(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body) {
        SysUser approver = privilegeGuard.requireAuthenticatedUser();
        String comment = body != null && body.get("comment") != null ? String.valueOf(body.get("comment")) : "";
        return Result.success(dataExportService.rejectExport(id, approver, comment));
    }

    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        Path file = dataExportService.resolveDownloadFile(id, user);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file.getFileName().toString() + "\"")
                .contentType(MediaType.parseMediaType("text/csv; charset=UTF-8"))
                .body(new FileSystemResource(file));
    }
}
