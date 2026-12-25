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
 * KMS 版本化数据加密密钥 (DEK) 元数据与封装密文实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("kms_key_version")
public class KmsKeyVersion {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Integer keyVersion;

    private String keyAlias;

    /** LOCAL_ENVELOPE | EXTERNAL_KMS */
    private String providerType;

    private String externalKeyRef;

    /** 经主密钥 KEK 封装后的 DEK 密文，严禁对外序列化 */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String wrappedDek;

    /** 安全脱敏密钥指纹（SHA-256 摘要，不含原始密钥字节） */
    private String keyFingerprint;

    /** ACTIVE | RETIRED */
    private String status;

    private String createdBy;

    private Date createdAt;

    private Date rotatedAt;
}
