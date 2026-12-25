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
 * 三员分立与高危二次核验 (Step-Up MFA) 租户级合规策略实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("compliance_triad_config")
public class ComplianceTriadConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    /** 是否开启三员分立模式 */
    private Boolean triadEnabled;

    /** 是否强制执行三员角色严格互斥及数据访问隔离 */
    private Boolean strictMutualExclusion;

    /** 是否开启高危操作二次身份核验 (Step-Up MFA) */
    private Boolean stepUpMfaEnabled;

    /** Step-Up 核验令牌有效期（秒，默认 300） */
    private Integer stepUpTtlSeconds;

    /** 生产数据库实例变更是否要求 Step-Up */
    private Boolean requireStepUpProdInstance;

    /** 终止数据库活动会话是否要求 Step-Up */
    private Boolean requireStepUpSessionKill;

    /** 高危 DDL 审批/执行是否要求 Step-Up */
    private Boolean requireStepUpDangerousDdl;

    /** 数据脱敏策略修改是否要求 Step-Up */
    private Boolean requireStepUpMaskingRule;

    /** 敏感数据导出包下载是否要求 Step-Up */
    private Boolean requireStepUpExportDownload;

    /** OpenAPI 密钥管理是否要求 Step-Up */
    private Boolean requireStepUpOpenapiKey;

    /** 未绑定 2FA 时是否允许使用登录密码回退核验 */
    private Boolean allowPasswordFallback;

    private String updatedBy;

    private Date updatedAt;
}
