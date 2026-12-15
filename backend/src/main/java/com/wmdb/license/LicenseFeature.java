package com.wmdb.license;

/**
 * 按版本开放的商业功能点。
 * <p>
 * 授权码中的 {@code features} 列表与这里的枚举名一一对应；未知的功能名会被忽略，便于向后兼容。
 * </p>
 */
public enum LicenseFeature {

    /** AI SQL 审查、Text2SQL、执行计划解读等大模型能力 */
    AI_ASSISTANT("AI SQL 助手"),
    /** 新建或修改数据脱敏规则（已有规则在任何版本下都持续生效，不会因降级而失效） */
    DATA_MASKING("数据脱敏规则配置"),
    /** 新建或修改自定义审批流模板（内置模板在任何版本下都可使用） */
    CUSTOM_WORKFLOW("自定义审批流设计"),
    /** 邮件 / 钉钉 / 企业微信 / 飞书 / Webhook 通知配置 */
    NOTIFICATIONS("消息通知集成"),
    /** 审计日志导出 */
    AUDIT_EXPORT("审计日志导出"),
    /** 执行 UPDATE / DELETE 前自动备份受影响的行并生成回滚脚本 */
    AUTO_ROLLBACK("DML 自动备份与回滚"),
    /** 跨库表结构对比与同步 DDL 生成 */
    SCHEMA_COMPARE("表结构对比与同步"),
    /** 带签名的 OpenAPI 对外接口 */
    OPEN_API("OpenAPI 开放接口"),
    /** LDAP / OIDC / 外部组织架构同步 */
    ENTERPRISE_SSO("企业目录与单点登录同步");

    private final String displayName;

    LicenseFeature(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
