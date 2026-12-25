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
 * 用户按日按敏感级别累计查看行数消耗记录实体（P2 防拖库保护）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sensitive_row_budget_usage")
public class SensitiveRowBudgetUsage {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String username;

    /** 日期键（YYYY-MM-DD） */
    private String usageDate;

    /** 敏感等级：L4 / L3 / L2 / L1 */
    private String sensitivityLevel;

    private Long rowsConsumed;

    private Integer queryCount;

    private Long lastInstanceId;

    private String lastDbName;

    private Boolean circuitBroken;

    private Boolean alertSent;

    private Date updatedAt;
}
