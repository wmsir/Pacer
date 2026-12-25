package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 双人应急破窗通道记录实体类（封网抢修双人确认 + 24h 强制事后补审）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("break_glass_record")
public class BreakGlassRecord {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String incidentNo;

    private Long instanceId;

    private String instanceName;

    private String dbName;

    private String reason;

    private String applicantUsername;

    private String applicantName;

    private String coApproverUsername;

    private String coApproverName;

    /** PENDING_CONFIRM | ACTIVE | EXPIRED | REVOKED */
    private String status;

    /** 单次有效确认码的 SHA-256 摘要，严禁通过接口向外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String confirmCodeHash;

    private Date grantedAt;

    private Date expiresAt;

    private Date postReviewDueAt;

    /** PENDING_REVIEW | COMPLETED | OVERDUE */
    private String postReviewStatus;

    private String postReviewBy;

    private String postReviewNotes;

    private String rootCause;

    private Date postReviewedAt;

    private Date createdAt;

    private Date updatedAt;
}
