package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * SCIM 2.0 身份目录同步与入转调离自动处置配置实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("scim_provisioning_config")
public class ScimProvisioningConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Boolean enabled;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String bearerTokenHash;

    private String bearerTokenHint;

    /** 人员转岗 (Mover) 时自动冻结临时查询授权并回收临时审批角色 */
    private Boolean autoFreezeMoverGrants;

    /** 人员离职 (Leaver) 时自动吊销全端 JWT 会话、API 密钥与云端凭据备份 */
    private Boolean autoRevokeLeaverSessions;

    /** 人员离职 (Leaver) 时自动终止待执行/定时排期工单 */
    private Boolean autoCancelLeaverScheduled;

    /** 离职人员待办审批任务兜底交接人用户名 */
    private String fallbackHandoffManager;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private Boolean hasToken;
}
