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
 * JIT 零常设特权临时访问授权记录实体（V18 jit_ephemeral_grant）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("jit_ephemeral_grant")
public class JitEphemeralGrant {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String grantCode;

    private String username;

    private Long instanceId;

    private String dbName;

    /** READ_ONLY | DML_WRITE | DDL_ADMIN | EMERGENCY_DBA */
    private String privilegeScope;

    private String tableScope;

    private Integer durationMinutes;

    private String reason;

    /** PENDING | ACTIVE | REJECTED | REVOKED | EXPIRED */
    private String status;

    private String approvedBy;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String ephemeralTokenHash;

    private String sessionTranscriptJson;

    private Date activatedAt;

    private Date expiresAt;

    private Date revokedAt;

    private String revokeReason;

    private Date createdAt;
}
