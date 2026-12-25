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

/**
 * SIEM 审计实时外发与 WORM 不可变归档配置实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("siem_export_config")
public class SiemExportConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean enabled;

    private Boolean syslogEnabled;

    private String syslogHost;

    private Integer syslogPort;

    /** UDP | TCP */
    private String syslogProtocol;

    /** Syslog Facility (0-23, default 16=local0) */
    private Integer syslogFacility;

    private Boolean webhookEnabled;

    private String webhookUrl;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String webhookSecretCipher;

    private Boolean wormEnabled;

    private String wormBucket;

    private String wormPrefix;

    private Integer retentionDays;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private Boolean hasWebhookSecret;
}
