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
 * 异步数据导出工单实体（F6：超 1000 行受控导出、审批流、自动脱敏与水印）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("data_export_task")
public class DataExportTask {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String applicantUsername;

    private String applicantName;

    private Long instanceId;

    private String instanceName;

    private String dbName;

    private String sqlText;

    private String reason;

    private Integer maxRows;

    private String format;

    /** PENDING / APPROVED / EXPORTING / COMPLETED / FAILED / REJECTED / EXPIRED */
    private String status;

    private String approverUsername;

    private String approverName;

    private String approveComment;

    private Long exportedRows;

    private String filePath;

    private Long fileSizeBytes;

    private String errorMessage;

    private Date expiresAt;

    private Date createdAt;

    private Date updatedAt;
}
