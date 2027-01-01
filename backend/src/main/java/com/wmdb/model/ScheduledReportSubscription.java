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
 * 企业级定时脱敏报表订阅实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("scheduled_report_subscription")
public class ScheduledReportSubscription {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String title;

    private Long instanceId;

    private String dbName;

    private String sqlQuery;

    private String cronExpr;

    private String chartType;

    private String deliveryChannel;

    private String recipientsConfig;

    private Integer encryptAttachment;

    private Integer enabled;

    private Date lastRunAt;

    private String lastRunStatus;

    private String lastRunSummary;

    private Long createdBy;

    private Date createdAt;

    private Date updatedAt;
}
