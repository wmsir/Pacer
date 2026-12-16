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
 * 开放接口密钥实体（B17）
 * <p>
 * 支持管理员在控制台创建、轮换、吊销 OpenAPI Key，并细粒度配置权限范围（scopes）、
 * IP/CIDR 白名单与有效期，密钥密文采用 AES-256-GCM 加密落库且绝不向列表响应明文回传。
 * </p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("open_api_key")
public class OpenApiKey {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String tenantId;

    private String name;

    private String accessKey;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String secretKeyCipher;

    /** 绑定的平台用户名，决定实例与工单可见权限 */
    private String principal;

    /** 逗号分隔权限范围，如 instances:read,tickets:read,tickets:write */
    private String scopes;

    /** 逗号分隔 IP 或 CIDR 白名单（留空表示不限制来源 IP） */
    private String ipWhitelist;

    /** 1=启用, 0=已吊销 */
    private Integer status;

    private Date expiresAt;

    private Date lastUsedAt;

    private String createdBy;

    private Date createdAt;

    private Date updatedAt;
}
