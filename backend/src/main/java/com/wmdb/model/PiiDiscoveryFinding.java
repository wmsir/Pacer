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
 * 全库敏感个人隐私字段（PII）自动探查发现记录实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("pii_discovery_finding")
public class PiiDiscoveryFinding {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long instanceId;

    private String dbName;

    private String tableName;

    private String columnName;

    private String dataType;

    private String detectedPiiType;

    private Integer confidenceScore;

    private String evidenceSummary;

    private String recommendedMaskType;

    private Long boundRuleId;

    private String status;

    private Date scannedAt;
}
