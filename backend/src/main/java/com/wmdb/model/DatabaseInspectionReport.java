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
 * 数据库真实健康巡检报告持久化实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("database_inspection_report")
public class DatabaseInspectionReport {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String reportCode;

    private Long instanceId;

    private String instanceName;

    private Integer healthScore;

    private String summaryText;

    private String findingsJson;

    private String metricsJson;

    private Long createdBy;

    private Date createdAt;
}
