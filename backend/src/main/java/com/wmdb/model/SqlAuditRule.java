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
 * 可配置 SQL 审核规则实体（F1）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sql_audit_rule")
public class SqlAuditRule {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    /** 唯一规则编码，如 DML_NO_WHERE / DDL_REQUIRE_PRIMARY_KEY / CUSTOM_xxx */
    private String ruleCode;

    /** 规则中文名称 */
    private String ruleName;

    /** 分类：DML / DDL / NAMING / PERFORMANCE / SECURITY / CUSTOM */
    private String category;

    /** 归属版本：COMMUNITY（社区版 10 条核心规则） / PRO（专业版全量与自定义规则） */
    private String edition;

    /** 严重级别：BLOCK（阻断提交） / WARN（告警放行） / INFO（建议提示） */
    private String severity;

    /** 是否启用（1=启用，0=停用） */
    private Integer enabled;

    /** 生效环境：ALL / PROD / NON_PROD */
    private String envScope;

    /** 适用数据库引擎：ALL 或逗号分隔（如 mysql,tidb,oceanbase） */
    private String dbTypes;

    /** 可选阈值参数或自定义正则表达式 */
    private String paramValue;

    /** 规则说明 */
    private String description;

    /** 修复建议（直接展示给开发者） */
    private String fixSuggestion;

    /** 是否系统内置规则（1=内置，0=用户自定义） */
    private Integer builtIn;

    private Date createdAt;

    private Date updatedAt;
}
