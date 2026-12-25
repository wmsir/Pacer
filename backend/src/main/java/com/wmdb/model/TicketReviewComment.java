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
 * 工单 SQL 行级评审批注实体类（PR 风格逐行协作评审）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("ticket_review_comment")
public class TicketReviewComment {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    @JsonSerialize(using = ToStringSerializer.class)
    private Long ticketId;

    private Integer revisionNo;

    private Integer lineNumber;

    private Integer endLineNumber;

    private String authorUsername;

    private String authorName;

    private String content;

    /** OPEN | RESOLVED */
    private String status;

    private String resolvedBy;

    private Date resolvedAt;

    private Date createdAt;

    private Date updatedAt;
}
