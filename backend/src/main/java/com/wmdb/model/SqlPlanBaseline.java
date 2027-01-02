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
 * SQL 执行计划基线、退化检测与优化器 Hint 固钉实体（V18 sql_plan_baseline）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sql_plan_baseline")
public class SqlPlanBaseline {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private String sqlFingerprint;

    private String sampleSql;

    private String baselinePlanSig;

    private String baselineAccessType;

    private Double baselineCost;

    private String latestPlanSig;

    private String latestAccessType;

    private Double latestCost;

    private String regressionType;

    private String pinnedHintSql;

    private String status;

    private Date checkedAt;

    private Date createdAt;
}
