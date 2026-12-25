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
 * 外部 KMS / Vault / 云密钥托管与国密 HSM 适配器配置实体（P4）
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("kms_external_provider_config")
public class KmsExternalProviderConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    /** LOCAL_ENVELOPE | HASHICORP_VAULT | ALIYUN_KMS | AWS_KMS | GM_HSM */
    private String activeProvider;

    private String endpointUrl;

    private String region;

    private String keyIdOrPath;

    /** Vault Token / HSM 访问凭据密文，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String authTokenCipher;

    private String accessKeyId;

    /** 云 KMS AccessKey Secret 密文，禁止对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String accessSecretCipher;

    private Boolean tlsVerify;

    private String updatedBy;

    private Date updatedAt;

    @TableField(exist = false)
    private Boolean hasAuthToken;

    @TableField(exist = false)
    private Boolean hasAccessSecret;
}
