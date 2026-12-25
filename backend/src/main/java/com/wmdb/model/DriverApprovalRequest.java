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
 * 非白名单外置数据库驱动四眼安全审批申请单实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("driver_approval_request")
public class DriverApprovalRequest {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String jarFilename;

    private String sha256Hash;

    private Long fileSizeBytes;

    private String uploaderUsername;

    private String reason;

    /** PENDING_SEC_APPROVAL | APPROVED | REJECTED */
    private String status;

    private String approverUsername;

    private String approverComment;

    private Date approvedAt;

    private Date createdAt;

    private Date updatedAt;
}
