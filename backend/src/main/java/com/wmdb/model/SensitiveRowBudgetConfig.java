package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 租户级日累计敏感行配额策略配置实体（P2 防拖库保护）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sensitive_row_budget_config")
public class SensitiveRowBudgetConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean enabled;

    @TableField("l4_daily_limit")
    private Long l4DailyLimit;

    @TableField("l3_daily_limit")
    private Long l3DailyLimit;

    @TableField("l2_daily_limit")
    private Long l2DailyLimit;

    @TableField("l1_daily_limit")
    private Long l1DailyLimit;

    private Integer alertThresholdPct;

    private Boolean circuitBreakEnabled;

    private String updatedBy;

    private Date updatedAt;
}
