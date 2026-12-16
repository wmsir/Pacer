package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("batch_release_job")
public class BatchReleaseJob {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private String jobName;
    /** MULTI_SHARD（多库并行发布）| ENV_PIPELINE（多环境逐级推进 DEV->TEST->PROD） */
    private String releaseMode;
    private String sqlText;
    private String reason;
    private String status;
    private String createdBy;
    private Date createdAt;
    private Date updatedAt;
}
