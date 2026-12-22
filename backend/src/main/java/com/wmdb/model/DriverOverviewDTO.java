package com.wmdb.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 服务端 JDBC 驱动热更新总览 DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DriverOverviewDTO {

    /**
     * 外置驱动存储目录绝对路径
     */
    private String driversDir;

    /**
     * 是否支持零重启热替换
     */
    private boolean hotSwapSupported;

    /**
     * 当前登录用户是否具备驱动管理权限（ADMIN / SUPER_ADMIN / DBA）
     */
    private boolean canManage;

    /**
     * 是否允许通过 Web 接口上传外置驱动 JAR（生产默认关闭，推荐只读卷挂载）
     */
    private Boolean allowWebUpload;

    /**
     * 加载外置驱动前是否强制校验受信任 SHA-256 白名单或合法数字签名
     */
    private Boolean requireTrustedHash;

    /**
     * 上次扫描或热重载时间（ISO-8601）
     */
    private String lastReloadAt;

    /**
     * 全量数据库引擎驱动状态矩阵
     */
    private List<DriverEngineDTO> engines;

    /**
     * 外置驱动目录中已发现的 JAR 包列表
     */
    private List<ExternalDriverJarDTO> externalJars;
}
