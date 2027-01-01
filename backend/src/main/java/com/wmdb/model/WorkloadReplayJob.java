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
 * 生产只读 SQL 流量回放与影子压测任务实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("workload_replay_job")
public class WorkloadReplayJob {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String jobName;

    private Long sourceInstanceId;

    private Long targetInstanceId;

    private String dbName;

    private Integer speedMultiplier;

    private String capturedQueriesJson;

    private Integer totalQueries;

    private Integer errorCount;

    private Integer resultDiffCount;

    @TableField("p95_source_ms")
    private Long p95SourceMs;

    @TableField("p95_target_ms")
    private Long p95TargetMs;

    private String reportJson;

    private String status;

    private Long createdBy;

    private Date createdAt;

    private Date finishedAt;
}
