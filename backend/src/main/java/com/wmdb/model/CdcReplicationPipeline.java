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
 * CDC 流式复制与全量/增量同步管道实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("cdc_replication_pipeline")
public class CdcReplicationPipeline {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String pipelineName;

    private Long sourceInstanceId;

    private String sourceDbName;

    private Long targetInstanceId;

    private String targetDbName;

    private String tableFilter;

    private String syncMode;

    private String checkpointPos;

    private String antiLoopTag;

    private Long lagMs;

    private Long rowsSynced;

    private String checksumStatus;

    private String status;

    private String lastError;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;
}
