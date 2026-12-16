package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.common.annotation.RateLimit;
import com.wmdb.model.SysUser;
import com.wmdb.service.SetupService;
import lombok.Data;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 首次安装向导接口（无需登录，系统中已有管理员后自动关闭）。
 */
@RestController
@RequestMapping("/api/v1/setup")
public class SetupController {

    private final SetupService setupService;

    public SetupController(SetupService setupService) {
        this.setupService = setupService;
    }

    @GetMapping("/status")
    public Result<Map<String, Object>> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("setupRequired", setupService.isSetupRequired());
        return Result.success(m);
    }

    @PostMapping("/init-admin")
    @RateLimit(time = 300, count = 10)
    public Result<Map<String, Object>> initAdmin(@RequestBody InitAdminRequest req) {
        SysUser admin = setupService.initAdmin(req.getSetupToken(), req.getUsername(), req.getRealName(),
                req.getEmail(), req.getPassword());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("username", admin.getUsername());
        m.put("message", "管理员已创建，请使用该账号登录");
        return Result.success(m);
    }

    @Data
    public static class InitAdminRequest {
        private String setupToken;
        private String username;
        private String realName;
        private String email;
        /** 与登录接口相同的加密密码（前端用 /api/v1/auth/crypto-config 下发的公钥加密） */
        private String password;
    }
}
