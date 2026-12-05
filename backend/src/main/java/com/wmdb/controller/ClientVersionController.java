package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.service.ClientVersionService;
import com.wmdb.service.ClientVersionService.ClientCheckRequest;
import com.wmdb.service.ClientVersionService.ClientCheckResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 桌面端版本检测与启动 IP 上报控制器
 */
@Tag(name = "客户端版本检测与启动上报")
@RestController
@RequestMapping("/api/v1/client")
@RequiredArgsConstructor
public class ClientVersionController {

    private final ClientVersionService clientVersionService;

    @Operation(summary = "桌面端启动版本检测与使用端 IP 上报")
    @RateLimit(time = 60, count = 30)
    @PostMapping("/check-update")
    public Result<ClientCheckResponse> checkUpdate(
            @RequestBody(required = false) ClientCheckRequest requestBody,
            HttpServletRequest httpRequest) {
        return Result.success(clientVersionService.checkAndRecordStartup(requestBody, httpRequest));
    }

    @Operation(summary = "查询桌面端最新版本信息")
    @RateLimit(time = 60, count = 60)
    @GetMapping("/latest")
    public Result<ClientCheckResponse> getLatestVersion(
            @RequestParam(value = "version", required = false) String version,
            @RequestParam(value = "os", required = false) String os,
            @RequestParam(value = "report", defaultValue = "false") boolean report,
            HttpServletRequest httpRequest) {
        if (report) {
            ClientCheckRequest req = new ClientCheckRequest();
            req.setVersion(version);
            req.setOs(os);
            req.setTrigger("latest-query");
            return Result.success(clientVersionService.checkAndRecordStartup(req, httpRequest));
        }
        return Result.success(clientVersionService.peekLatestVersion(version, httpRequest));
    }
}
