package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("gitops_webhook_config")
public class GitOpsWebhookConfig {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private String name;
    /** GITHUB | GITLAB */
    private String provider;
    /** 仓库标识，如 owner/repo */
    private String repoFullName;
    private String targetBranch;
    private String secretCipher;
    private String apiTokenCipher;
    private String apiBaseUrl;
    private Long instanceId;
    private String dbName;
    private String sqlPathPattern;
    private String submitterUsername;
    private Boolean enabled;
    private Date lastEventAt;
    private Long lastTicketId;
    private Date createdAt;
}
