package com.wmdb.model;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 待办审批工单提醒 DTO
 *
 * @author wm
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PendingApprovalDTO {

    /**
     * 工单 ID（18位数字通过 ToStringSerializer 防止前端 JS 精度丢失）
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long id;

    /**
     * 工单业务编号
     */
    private String businessKey;

    /**
     * 变更类型 (SQL_AUDIT, DML_CHANGE, DDL_CHANGE, DATA_QUERY)
     */
    private String type;

    /**
     * 工单状态
     */
    private String status;

    /**
     * 环境标识 (PROD / TEST / DEV)
     */
    private String env;

    /**
     * 风险等级
     */
    private String riskLevel;

    /**
     * 目标实例 ID
     */
    private Long instanceId;

    /**
     * 数据库实例名称
     */
    private String instanceName;

    /**
     * 目标数据库 Schema
     */
    private String dbName;

    /**
     * 申请人身份证/账号
     */
    private String applicantIdCard;

    /**
     * 申请人真实姓名
     */
    private String applicantName;

    /**
     * 申请原因/工单描述
     */
    private String reason;

    /**
     * 当前审批节点 (如: 开发组长初审, DBA安全复审, 管理员终审)
     */
    private String currentNodeName;

    /**
     * 当前节点审批角色/候选人标识
     */
    private String currentApproverRole;

    /**
     * 预估影响行数
     */
    private Integer affectRows;

    /**
     * 申请提交时间（兼容字符串或 Date）
     */
    private Object createTime;
}
