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
 * 数据库动态临时子账号凭据租约实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("db_ephemeral_credential_lease")
public class DbEphemeralCredentialLease {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private Long ticketId;

    private Long instanceId;

    private String dbName;

    private String ephemeralUsername;

    /** DIRECT_DB | VAULT_DB_ENGINE */
    private String leaseSource;

    private String vaultLeaseId;

    /** ACTIVE | REVOKED | EXPIRED */
    private String status;

    private String issuedBy;

    private Date expiresAt;

    private Date revokedAt;

    private Date createdAt;

    @TableField(exist = false)
    private String instanceName;
}
