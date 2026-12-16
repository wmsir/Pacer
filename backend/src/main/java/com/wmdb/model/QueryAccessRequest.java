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
 * 库表级临时查询权限申请实体（F2）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("query_access_request")
public class QueryAccessRequest {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String applicantUsername;

    private String applicantName;

    private Long instanceId;

    private String instanceName;

    private String dbName;

    /** 授权表清单（JSON 数组，如 ["orders","order_items"] 或 ["*"] 表示整库） */
    private String tableNames;

    private String reason;

    /** 申请有效期（小时，1~720） */
    private Integer expireHours;

    /** PENDING / APPROVED / REJECTED / EXPIRED / REVOKED */
    private String status;

    private String approverUsername;

    private String approverName;

    private String approveComment;

    private Date approvedAt;

    private Date expiresAt;

    private Date createdAt;

    private Date updatedAt;
}
