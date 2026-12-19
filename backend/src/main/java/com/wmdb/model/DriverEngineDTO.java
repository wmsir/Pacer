package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单个数据库引擎的当前驱动运行状态 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DriverEngineDTO {

    /**
     * 数据库引擎标识（如 mysql / mariadb / postgresql / oracle / dameng / kingbase / opengauss / sqlserver / clickhouse 等）
     */
    private String dbType;

    /**
     * 展示名称
     */
    private String displayName;

    /**
     * 引擎分组分类
     */
    private String category;

    /**
     * 就绪状态：ACTIVE | MISSING
     */
    private String status;

    /**
     * 驱动来源：EXTERNAL_HOT | BUILTIN | NONE
     */
    private String source;

    /**
     * 当前生效驱动全类名
     */
    private String driverClassName;

    /**
     * 当前驱动版本号
     */
    private String driverVersion;

    /**
     * 外置驱动 JAR 文件名（仅 EXTERNAL_HOT 时非空）
     */
    private String jarFileName;

    /**
     * 外置驱动 JAR 字节大小（仅 EXTERNAL_HOT 时非空）
     */
    private Long jarSizeBytes;

    /**
     * 外置驱动 JAR SHA-256 摘要（仅 EXTERNAL_HOT 时非空）
     */
    private String jarSha256;

    /**
     * 驱动加载时间（ISO-8601）
     */
    private String loadedAt;

    /**
     * 是否支持在线上传 JAR 零重启热替换
     */
    private boolean hotSwappable;

    /**
     * 补充说明
     */
    private String notes;
}
