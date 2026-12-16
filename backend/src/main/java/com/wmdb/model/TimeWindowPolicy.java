package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

@Data
@TableName("time_window_policy")
public class TimeWindowPolicy {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String tenantId;
    private String policyName;
    /** ENV | INSTANCE */
    private String scopeType;
    /** 环境名（如 PROD/TEST）或实例 ID */
    private String scopeValue;
    /** CHANGE | QUERY | ALL */
    private String actionScope;
    /** 允许执行的 ISO 星期（1=周一 .. 7=周日，逗号分隔） */
    private String allowedDays;
    /** 允许开始时间 HH:mm */
    private String allowedStartTime;
    /** 允许结束时间 HH:mm（支持跨午夜如 22:00 ~ 06:00） */
    private String allowedEndTime;
    /** 封网/节假日禁止日期列表（YYYY-MM-DD 或 YYYY-MM-DD~YYYY-MM-DD，逗号或换行分隔） */
    private String blackoutDates;
    private Boolean enabled;
    private String description;
    private Date createdAt;
    private Date updatedAt;
}
