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
 * 全库敏感字段自动扫描发现记录实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sensitive_scan_finding")
public class SensitiveScanFinding {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String scanBatchId;

    private Long instanceId;

    private String dbName;

    private String tableName;

    private String columnName;

    private String dataType;

    private String columnComment;

    /** PHONE | ID_CARD | BANK_CARD | EMAIL | NAME | ADDRESS | SECRET_TOKEN */
    private String sensitiveCategory;

    /** L1 | L2 | L3 | L4 */
    private String sensitivityLevel;

    private Integer confidenceScore;

    private String recommendedAlgorithm;

    /** 0-未应用脱敏规则，1-已应用至动态脱敏规则库 */
    private Integer ruleApplied;

    private Date createdAt;

    @TableField(exist = false)
    private String instanceName;
}
