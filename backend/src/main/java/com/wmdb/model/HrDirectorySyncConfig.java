package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;
import java.util.Map;

/**
 * 企业 HR 通讯录 Webhook 事件回调与定时 LDAP/AD 增量同步配置实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("hr_directory_sync_config")
public class HrDirectorySyncConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean enabled;

    private Boolean ldapSyncEnabled;

    private Integer ldapSyncIntervalMinutes;

    private Boolean feishuWebhookEnabled;

    /** 飞书事件加密/签名密钥密文，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String feishuEncryptKeyCipher;

    /** 飞书 Verification Token SHA-256 哈希，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String feishuVerifyTokenHash;

    private Boolean dingtalkWebhookEnabled;

    /** 钉钉事件回调签名密钥密文，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String dingtalkSecretCipher;

    private Boolean wecomWebhookEnabled;

    /** 企业微信回调校验 Token（加密凭据或哈希），禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String wecomTokenHash;

    private Date lastSyncAt;

    private String lastSyncSummary;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private Boolean hasFeishuEncryptKey;

    @TableField(exist = false)
    private Boolean hasFeishuVerifyToken;

    @TableField(exist = false)
    private Boolean hasDingtalkSecret;

    @TableField(exist = false)
    private Boolean hasWecomToken;

    @TableField(exist = false)
    private Map<String, String> webhookEndpoints;
}
