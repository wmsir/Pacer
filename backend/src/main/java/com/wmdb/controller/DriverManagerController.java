package com.wmdb.controller;

import com.wmdb.common.Result;
import com.wmdb.model.*;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DynamicJdbcDriverManager;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 零重启数据库驱动热更新与多库驱动管理控制器
 * <p>
 * 面向 Web 管理台与桌面客户端提供统一 REST 契约：
 * - 任意已登录用户可读取当前服务端驱动就绪状态矩阵（{@code canManage} 标识是否具备写操作权限）；
 * - ADMIN / SUPER_ADMIN / DBA 可在线上传新版驱动 JAR、热重载目录、切换/恢复内置驱动、删除外置 JAR 及实时测试驱动。
 * </p>
 */
@Tag(name = "数据库驱动热更新管理", description = "提供零重启外置驱动热加载、切换、恢复内置与连通性探测")
@Slf4j
@RestController
@RequestMapping("/api/v1/drivers")
@RequiredArgsConstructor
public class DriverManagerController {

    private final DynamicJdbcDriverManager dynamicJdbcDriverManager;
    private final PrivilegeGuard privilegeGuard;

    @Operation(summary = "获取全部数据库引擎驱动状态矩阵与外置驱动包列表")
    @GetMapping
    public Result<DriverOverviewDTO> getDriverOverview() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        boolean canManage = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA");
        return Result.success(dynamicJdbcDriverManager.getOverview(canManage));
    }

    @Operation(summary = "上传外置 JDBC 驱动 JAR 并零重启热加载生效")
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<DriverUploadResultDTO> uploadDriver(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "dbType", required = false) String dbType,
            @RequestParam(value = "driverClassName", required = false) String driverClassName) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(dynamicJdbcDriverManager.uploadDriver(file, dbType, driverClassName));
    }

    @Operation(summary = "扫描外置驱动目录并热重载全部驱动，平滑驱逐受影响连接池")
    @PostMapping("/reload")
    public Result<DriverReloadResultDTO> reloadDrivers() {
        privilegeGuard.requireAdminOrDba();
        return Result.success(dynamicJdbcDriverManager.reloadFromDisk());
    }

    @Operation(summary = "绑定外置驱动至指定数据库引擎（jarFileName 为空时恢复内置驱动）")
    @PostMapping("/bind")
    public Result<DriverOverviewDTO> bindDriver(@RequestBody DriverBindRequestDTO request) {
        privilegeGuard.requireAdminOrDba();
        String dbType = request != null ? request.getDbType() : null;
        String jarFileName = request != null ? request.getJarFileName() : null;
        String driverClassName = request != null ? request.getDriverClassName() : null;
        return Result.success(dynamicJdbcDriverManager.bindDriver(dbType, jarFileName, driverClassName));
    }

    @Operation(summary = "删除指定外置驱动 JAR 并回退受影响引擎")
    @DeleteMapping("/{fileName}")
    public Result<DriverOverviewDTO> deleteDriverJar(@PathVariable("fileName") String fileName) {
        privilegeGuard.requireAdminOrDba();
        return Result.success(dynamicJdbcDriverManager.deleteDriverJar(fileName));
    }

    @Operation(summary = "测试指定引擎驱动加载状态或带连接串实测目标库连通性")
    @PostMapping("/test")
    public Result<DriverTestResultDTO> testDriver(@RequestBody DriverTestRequestDTO request) {
        privilegeGuard.requireAdminOrDba();
        String dbType = request != null ? request.getDbType() : null;
        String jdbcUrl = request != null ? request.getJdbcUrl() : null;
        String username = request != null ? request.getUsername() : null;
        String password = request != null ? request.getPassword() : null;
        return Result.success(dynamicJdbcDriverManager.testDriver(dbType, jdbcUrl, username, password));
    }
}
