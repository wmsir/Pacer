package com.wmdb.license;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * 授权码中经过签名的明文内容。
 * <p>
 * 字段说明见 docs/LICENSING.md。新增字段时保持向后兼容：旧版本服务端会忽略不认识的字段。
 * </p>
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class LicensePayload {

    /** 授权格式版本，目前为 1 */
    private Integer v;
    /** 授权编号，例如 LIC-20261215-0001 */
    private String id;
    /** 适用产品：pacer-server（服务端）、pacer-desktop（桌面端）或 pacer（全部） */
    private String product;
    /** COMMUNITY / PROFESSIONAL / ENTERPRISE */
    private String edition;
    /** 被授权的组织或个人名称 */
    private String licensee;
    /** 签发日期 yyyy-MM-dd */
    private String issuedAt;
    /** 到期日 yyyy-MM-dd（含当天）；为空表示永久授权 */
    private String expiresAt;
    /** 实例配额，为空则使用版本默认值，-1 表示不限 */
    private Integer maxInstances;
    /** 用户配额，为空则使用版本默认值，-1 表示不限 */
    private Integer maxUsers;
    /** 开放的功能，为空则使用版本默认功能 */
    private List<String> features;
    /** 绑定的安装标识；为空表示不绑定，可在任意安装上使用 */
    private String installationId;
}
