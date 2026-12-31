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
 * 数据归档生命周期策略实体（P5）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("data_archive_policy")
public class DataArchivePolicy {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String policyName;

    private Long sourceInstanceId;

    private String sourceDbName;

    private String sourceTableName;

    private String pkColumn;

    private String filterCondition;

    private Integer retentionDays;

    /** ARCHIVE_DB | COLD_FILE */
    private String targetMode;

    private Long targetInstanceId;

    private String targetDbName;

    private String targetTableName;

    private Integer batchSize;

    private Integer sleepMs;

    private Integer maxActiveLocks;

    private Boolean purgeSource;

    private String scheduleCron;

    private Boolean enabled;

    private Date lastRunAt;

    private String lastStatus;

    private String lastSummary;

    private String createdBy;

    private String updatedBy;

    private Date createdAt;

    private Date updatedAt;

    @TableField(exist = false)
    private String sourceInstanceName;

    @TableField(exist = false)
    private String targetInstanceName;
}
