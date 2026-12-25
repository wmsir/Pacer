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
 * 用户通行密钥 (WebAuthn / Passkey) 公钥凭证实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("user_passkey_credential")
public class UserPasskeyCredential {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String username;

    private String credentialId;

    private String publicKeySpki;

    /** ES256 | RS256 */
    private String algorithm;

    private Long signCount;

    private String deviceName;

    private String transports;

    private Date lastUsedAt;

    private Date createdAt;
}
