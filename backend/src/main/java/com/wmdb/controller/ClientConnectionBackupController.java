package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.exception.BusinessException;
import com.wmdb.service.ClientConnectionBackupService;
import com.wmdb.service.ClientConnectionBackupService.BackupDownloadDTO;
import com.wmdb.service.ClientConnectionBackupService.BackupMetaDTO;
import com.wmdb.service.ClientConnectionBackupService.BackupUploadRequest;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 桌面端连接配置与密码云端加密同步控制器。
 * 仅允许已认证用户读写自身账号隔离空间内的加密连接备份。
 */
@Tag(name = "客户端云端连接备份", description = "提供登录官方账号后的数据库连接与凭据加密云端备份及跨设备同步恢复")
@RestController
@RequestMapping("/api/v1/user/client-backup")
@RequiredArgsConstructor
public class ClientConnectionBackupController {

    private final ClientConnectionBackupService backupService;

    @Value("${wmdb.security.trust-proxy-headers:false}")
    private boolean trustProxyHeaders = false;

    private String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "127.0.0.1";
        }
        String ip = request.getRemoteAddr();
        if (trustProxyHeaders) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                ip = xff.split(",")[0].trim();
            }
        }
        return (ip == null || ip.isBlank()) ? "127.0.0.1" : ip;
    }

    private static String requireAuthenticatedPrincipal() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth.getPrincipal() == null) {
            throw new BusinessException("A0220", "请先登录账号后再使用云端备份同步");
        }
        String principal = String.valueOf(auth.getPrincipal()).trim();
        if (principal.isEmpty() || "anonymousUser".equalsIgnoreCase(principal)) {
            throw new BusinessException("A0220", "请先登录账号后再使用云端备份同步");
        }
        return principal;
    }

    @Operation(summary = "查询当前账号云端备份元信息")
    @GetMapping("/meta")
    public Result<BackupMetaDTO> getMeta() {
        return Result.success(backupService.getMeta(requireAuthenticatedPrincipal()));
    }

    @Operation(summary = "下载当前账号云端连接备份")
    @RateLimit(time = 60, count = 30)
    @GetMapping
    public Result<BackupDownloadDTO> download() {
        return Result.success(backupService.download(requireAuthenticatedPrincipal()));
    }

    @Operation(summary = "上传或更新当前账号云端连接加密备份")
    @RateLimit(time = 60, count = 30)
    @PutMapping
    public Result<BackupMetaDTO> upload(@RequestBody BackupUploadRequest request, HttpServletRequest httpRequest) {
        return Result.success(backupService.saveBackup(requireAuthenticatedPrincipal(), request, resolveClientIp(httpRequest)));
    }

    @Operation(summary = "清空当前账号云端连接备份")
    @RateLimit(time = 60, count = 20)
    @DeleteMapping
    public Result<Map<String, Object>> delete(HttpServletRequest httpRequest) {
        boolean deleted = backupService.deleteBackup(requireAuthenticatedPrincipal(), resolveClientIp(httpRequest));
        return Result.success(Map.of("deleted", deleted));
    }
}
