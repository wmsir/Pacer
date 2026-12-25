package com.wmdb.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Date;

/**
 * 高危操作二次身份核验 (Step-Up MFA) 签发与使用审计日志实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("step_up_verification_log")
public class StepUpVerificationLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String tokenHash;

    private String username;

    private String actionCode;

    private String targetRef;

    /** TOTP | PASSWORD_FALLBACK */
    private String verifyMethod;

    private Date verifiedAt;

    private Date expiresAt;

    private Integer usedCount;

    private String clientIp;
}
