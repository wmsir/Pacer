package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 逻辑分库分表组与金丝雀波次发布实体（V17 logical_shard_group）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("logical_shard_group")
public class LogicalShardGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String groupCode;

    private String title;

    private String logicalTablePattern;

    private String shardKeyColumn;

    private String routingStrategy;

    private String shardTopologyJson;

    private String canaryPolicyJson;

    private Integer enabled;

    private String lastRolloutStatus;

    private String lastRolloutJson;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;
}
