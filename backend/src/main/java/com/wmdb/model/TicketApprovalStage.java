package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 工单动态审批阶段运行时实体（B7 / F3）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_approval_stage")
public class TicketApprovalStage {

    @TableId(type = IdType.AUTO)
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long ticketId;

    /** 阶段顺序（从 1 开始） */
    private Integer stageOrder;

    /** 阶段名称 */
    private String stageName;

    /** 审批人指派方式：ROLE / USER / RG_DEV_LEAD / RG_DBA_LEAD / SYSTEM */
    private String approverType;

    /** 角色编码（如 DEV_LEAD / DBA / ADMIN）或逗号分隔用户名 */
    private String approverValue;

    /** 审批模式：ORSIGN（或签）/ COUNTERSIGN（会签）/ SEQUENTIAL（顺签） */
    private String approvalMode;

    /** 会签或候选人用户名列表（JSON 数组） */
    private String requiredApprovers;

    /** 已同意该阶段的审批人用户名列表（JSON 数组） */
    private String approvedBy;

    /** PENDING / ACTIVE / APPROVED / AUTO_PASSED / REJECTED / ESCALATED / CANCELLED */
    private String status;

    /** SLA 超时时长（分钟，0=不限时） */
    private Integer timeoutMinutes;

    /** 超时自动升级目标角色（如 ADMIN / DBA） */
    private String escalateToRole;

    /** 超时自动升级目标指定人（可选） */
    private String escalateToUser;

    private Date remindedAt;

    private Date activatedAt;

    private Date completedAt;

    private String lastComment;
}
