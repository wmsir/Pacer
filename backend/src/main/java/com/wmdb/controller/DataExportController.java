package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.DataExportTask;
import com.wmdb.model.ExportArchiveSecurity;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DataExportService;
import com.wmdb.service.ExportArchiveCryptoService;
import com.wmdb.service.StepUpMfaService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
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

    @Autowired(required = false)
    private ExportArchiveCryptoService exportArchiveCryptoService;

    @Autowired(required = false)
    private StepUpMfaService stepUpMfaService;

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
    public ResponseEntity<Resource> download(
            @PathVariable Long id,
            @RequestHeader(value = StepUpMfaService.HEADER_STEP_UP_TOKEN, required = false) String stepUpToken) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        if (stepUpMfaService != null) {
            stepUpMfaService.requireStepUpIfEnabled(user, StepUpMfaService.ACTION_EXPORT_DOWNLOAD, String.valueOf(id), stepUpToken);
        }
        Path file = dataExportService.resolveDownloadFile(id, user);
        String fname = file.getFileName().toString();
        MediaType mediaType = fname.toLowerCase(Locale.ROOT).endsWith(".zip")
                ? MediaType.parseMediaType("application/zip")
                : MediaType.parseMediaType("text/csv; charset=UTF-8");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fname + "\"")
                .contentType(mediaType)
                .body(new FileSystemResource(file));
    }

    @GetMapping("/{id}/security")
    public Result<ExportArchiveSecurity> getArchiveSecurity(@PathVariable Long id) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        // 复用权限核验（仅本人或管理员/DBA/审计员可查看带外加密分发元数据，绝不返回明文密码）
        dataExportService.resolveDownloadFile(id, user);
        if (exportArchiveCryptoService == null) {
            return Result.success(null);
        }
        return Result.success(exportArchiveCryptoService.getSecurityRecord(id).orElse(null));
    }
}
