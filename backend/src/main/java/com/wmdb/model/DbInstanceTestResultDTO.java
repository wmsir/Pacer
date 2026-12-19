package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 数据库实例连接测试响应结果 DTO
 *
 * @author wm
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DbInstanceTestResultDTO {

    /**
     * 连接是否成功
     */
    private boolean success;

    /**
     * 网络连接与握手耗时 (毫秒)
     */
    private long latencyMs;

    /**
     * 数据库产品名称 (如 MySQL, DM DBMS, Oracle 等)
     */
    private String databaseProductName;

    /**
     * 数据库产品版本号 (如 8.0.28, 19.3.0 等)
     */
    private String databaseProductVersion;

    /**
     * 驱动名称
     */
    private String driverName;

    /**
     * 当前生效驱动版本号（向后兼容新增字段）
     */
    private String driverVersion;

    /**
     * 驱动来源：EXTERNAL_HOT | BUILTIN | NONE（向后兼容新增字段）
     */
    private String driverSource;

    /**
     * 当前生效驱动类名（向后兼容新增字段）
     */
    private String driverClassName;

    /**
     * 外置热加载驱动包文件名（仅 EXTERNAL_HOT 时非空，向后兼容新增字段）
     */
    private String driverJarFileName;

    /**
     * 提示说明
     */
    private String message;

    /**
     * 失败详细报错原因
     */
    private String errorMessage;
}
