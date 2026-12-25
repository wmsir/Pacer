package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 纳管数据库账号密码自动轮换策略实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("db_account_rotation_policy")
public class DbAccountRotationPolicy {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String targetUsername;

    private String targetHost;

    private Integer rotationIntervalDays;

    private String vaultSecretsRole;

    private Boolean enabled;

    private Date lastRotatedAt;

    private Date nextRotationAt;

    /** SUCCESS | FAILED | PENDING */
    private String lastStatus;

    private String lastError;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private String instanceName;

    @TableField(exist = false)
    private String dbType;
}
