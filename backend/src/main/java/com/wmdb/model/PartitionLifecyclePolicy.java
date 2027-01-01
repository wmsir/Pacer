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
 * 分区表全生命周期自动预建与清理策略实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("partition_lifecycle_policy")
public class PartitionLifecyclePolicy {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String policyName;

    private Long instanceId;

    private String dbName;

    private String tableName;

    private String partitionColumn;

    /** DAILY | MONTHLY | QUARTERLY */
    private String granularity;

    private Integer advanceCount;

    private Integer retentionCount;

    /** 0-保留过期分区，1-自动卸载/清理过期分区 */
    private Integer dropExpired;

    private String cronExpr;

    /** 1-启用，0-停用 */
    private Integer enabled;

    private String lastRunStatus;

    private String lastRunSummary;

    private Date lastRunAt;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;

    @TableField(exist = false)
    private String instanceName;
}
