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
 * 数据归档任务执行日志实体（P5）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("data_archive_job_log")
public class DataArchiveJobLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long policyId;

    private String policyName;

    private Boolean dryRun;

    private Long matchedRows;

    private Long archivedRows;

    private Long purgedRows;

    private Boolean checksumVerified;

    private Integer throttledPauses;

    private String coldFilePath;

    /** RUNNING | DRY_RUN_OK | SUCCESS | CIRCUIT_BROKEN | FAILED */
    private String status;

    private String summary;

    private String errorMessage;

    private String triggeredBy;

    private Date startedAt;

    private Date finishedAt;
}
