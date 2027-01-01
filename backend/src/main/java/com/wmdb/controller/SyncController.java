package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.license.LicenseFeature;
import com.wmdb.license.RequiresFeature;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.ExternalSyncService;
import lombok.Data;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 组织架构同步控制器
 * <p>
 * 提供标准 Webhook 接口接收外部现成的 OA/HR 系统用户信息推送，
 * 统一以不可逆加盐摘要或目录唯一标识收敛入库（严禁明文持久化证件号），实现企业级系统对接。
 * </p>
 *
 * @author wm
 */
@RestController
@RequestMapping("/api/v1/sync")
public class SyncController {

    private final ExternalSyncService externalSyncService;
    private final PrivilegeGuard privilegeGuard;

    public SyncController(ExternalSyncService externalSyncService, PrivilegeGuard privilegeGuard) {
        this.externalSyncService = externalSyncService;
        this.privilegeGuard = privilegeGuard;
    }

    /**
     * 接收外部用户推送 Webhook（保持历史接口兼容，底层已收敛为加盐 SHA-256 外部标识摘要）
     *
     * @param request 外部推送的用户信息数据包
     * @return 同步结果
     */
    @RequiresFeature(LicenseFeature.ENTERPRISE_SSO)
    @PostMapping("/users")
    public Result<String> syncUsers(@RequestBody UserSyncRequest request) {
        privilegeGuard.requireAdmin();
        externalSyncService.syncUserProfile(toPayload(request));
        return Result.success("User synchronized successfully");
    }

    /**
     * 接收外部用户推送 Webhook（返回收敛后的结构化摘要与生命周期处置结果，绝不回显明文证件号）
     */
    @RequiresFeature(LicenseFeature.ENTERPRISE_SSO)
    @PostMapping("/users/converged")
    public Result<Map<String, Object>> syncUsersConverged(@RequestBody UserSyncRequest request) {
        privilegeGuard.requireAdmin();
        return Result.success(externalSyncService.syncUserProfile(toPayload(request)));
    }

    private static ExternalSyncService.ExternalUserSyncPayload toPayload(UserSyncRequest request) {
        if (request == null) {
            return null;
        }
        return ExternalSyncService.ExternalUserSyncPayload.builder()
                .realName(request.getRealName())
                .idCard(request.getIdCard())
                .externalId(request.getExternalId())
                .username(request.getUsername())
                .email(request.getEmail())
                .department(request.getDepartment())
                .tenantId(request.getTenantId())
                .active(request.getActive() == null || request.getActive())
                .feishu(request.getFeishu())
                .dingtalk(request.getDingtalk())
                .workWechat(request.getWorkWechat())
                .build();
    }

    /**
     * 同步请求实体（兼容历史 idCard 入参，推荐传递 externalId / username）
     */
    @Data
    public static class UserSyncRequest {
        private String realName;
        private String idCard;
        private String externalId;
        private String username;
        private String email;
        private String department;
        private String tenantId;
        private Boolean active;
        private String feishu;
        private String dingtalk;
        private String workWechat;
    }
}
