package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.controller.DriverManagerController;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.*;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 零重启 JDBC 驱动热替换引擎单元测试
 * <p>
 * 动态编译生成合规 Fake JDBC Driver JAR，真实端到端验证：
 * 1. Child-First 隔离类加载覆盖内置同名驱动（com.mysql.cj.jdbc.Driver）与二次热升级；
 * 2. 安全校验（非法后缀、路径穿越、非 ZIP 魔数、无 Driver 实现、超 64MB）；
 * 3. reloadFromDisk 自动发现新 JAR 与 driver_manifest.json 重启状态恢复；
 * 4. bind / unbind 恢复内置（含 preferBuiltin 持久保护）与删除 JAR 释放文件句柄；
 * 5. 与 TargetDataSourceManager 联动（DynamicDriverDataSource 托管连接池 + evictByDbType 零重启热切换）；
 * 6. MariaDB / ClickHouse URL 净化与超时参数；
 * 7. DriverManagerController 权限门禁与 camelCase REST 契约。
 * </p>
 */
class DynamicJdbcDriverManagerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void childFirstHotSwapOverridesBuiltinMysqlDriverAndUpgradesLive(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        DynamicJdbcDriverManager manager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        try {
            // 1. 初始状态：MySQL 使用内置驱动
            DynamicJdbcDriverManager.ResolvedDriver builtin = manager.resolveDriver("mysql", "jdbc:mysql://127.0.0.1:3306/app");
            assertEquals(DynamicJdbcDriverManager.SOURCE_BUILTIN, builtin.source());
            assertEquals("com.mysql.cj.jdbc.Driver", builtin.className());
            assertFalse(builtin.driver().getClass().getClassLoader() instanceof DynamicJdbcDriverManager.HotDriverClassLoader);

            // 2. 上传同名类 com.mysql.cj.jdbc.Driver v9.1，验证 Child-First 真正覆盖内置驱动
            byte[] jarV1 = buildFakeDriverJar(tempDir.resolve("build-v1"),
                    "com.mysql.cj.jdbc.Driver", 9, 1, "jdbc:mysql://", "MySQL-Hot-9.1", true);
            MockMultipartFile uploadV1 = new MockMultipartFile(
                    "file", "mysql-connector-j-9.1.0.jar", "application/java-archive", jarV1);

            DriverUploadResultDTO res1 = manager.uploadDriver(uploadV1, null, null);
            assertNotNull(res1.getUploadedJar());
            assertEquals("mysql-connector-j-9.1.0.jar", res1.getUploadedJar().getFileName());
            assertTrue(res1.getUploadedJar().getBoundDbTypes().contains("mysql"));

            DynamicJdbcDriverManager.ResolvedDriver hot1 = manager.resolveDriver("mysql", "jdbc:mysql://127.0.0.1:3306/app");
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, hot1.source());
            assertEquals("9.1", hot1.version());
            assertEquals("mysql-connector-j-9.1.0.jar", hot1.jarFileName());
            assertInstanceOf(DynamicJdbcDriverManager.HotDriverClassLoader.class, hot1.driver().getClass().getClassLoader());
            assertNotSame(builtin.driver().getClass(), hot1.driver().getClass(),
                    "Child-First classloader must load distinct Driver class overriding parent classpath");

            // 3. 再次热上传 v9.5，验证零重启原地版本跃升
            byte[] jarV2 = buildFakeDriverJar(tempDir.resolve("build-v2"),
                    "com.mysql.cj.jdbc.Driver", 9, 5, "jdbc:mysql://", "MySQL-Hot-9.5", true);
            MockMultipartFile uploadV2 = new MockMultipartFile(
                    "file", "mysql-connector-j-9.5.0.jar", "application/java-archive", jarV2);
            manager.uploadDriver(uploadV2, "mysql", null);

            DynamicJdbcDriverManager.ResolvedDriver hot2 = manager.resolveDriver("mysql", "jdbc:mysql://127.0.0.1:3306/app");
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, hot2.source());
            assertEquals("9.5", hot2.version());
            assertEquals("mysql-connector-j-9.5.0.jar", hot2.jarFileName());

            // 4. 端到端 testDriver（无 URL 探测 + 带 URL 实测连通性）
            DriverTestResultDTO probeRes = manager.testDriver("mysql", null, null, null);
            assertTrue(probeRes.isSuccess());
            assertEquals("9.5", probeRes.getDriverVersion());
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, probeRes.getSource());

            DriverTestResultDTO connRes = manager.testDriver("mysql", "jdbc:mysql://127.0.0.1:3306/app", "root", "secret");
            assertTrue(connRes.isSuccess(), "Expected live connect via fake hot driver to succeed: " + connRes.getMessage());
            assertEquals("9.5", connRes.getDriverVersion());
            assertEquals("MySQL-Hot-9.5", connRes.getDatabaseProductVersion());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void uploadAndDeleteEnforceStrictSecurityValidation(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        DynamicJdbcDriverManager manager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        try {
            // 1. 非 .jar 后缀拦截
            MockMultipartFile nonJar = new MockMultipartFile("file", "evil.txt", "text/plain", "hello".getBytes(StandardCharsets.UTF_8));
            assertThrows(BusinessException.class, () -> manager.uploadDriver(nonJar, "mysql", null));

            // 2. 路径穿越拦截
            byte[] validJar = buildFakeDriverJar(tempDir.resolve("build-sec"),
                    "com.kingbase8.Driver", 8, 6, "jdbc:kingbase8://", "KES-8.6", true);
            assertThrows(BusinessException.class, () -> manager.uploadDriver(
                    new MockMultipartFile("file", "../escape.jar", "application/java-archive", validJar), "kingbase", null));
            assertThrows(BusinessException.class, () -> manager.uploadDriver(
                    new MockMultipartFile("file", "sub/nested.jar", "application/java-archive", validJar), "kingbase", null));
            assertThrows(BusinessException.class, () -> manager.uploadDriver(
                    new MockMultipartFile("file", "sub\\nested.jar", "application/java-archive", validJar), "kingbase", null));
            assertThrows(BusinessException.class, () -> manager.uploadDriver(
                    new MockMultipartFile("file", ".hidden.jar", "application/java-archive", validJar), "kingbase", null));

            // 3. 伪造 .jar 但非 ZIP 魔数拦截
            MockMultipartFile fakeMagic = new MockMultipartFile(
                    "file", "fake-driver.jar", "application/java-archive", "NOT_A_ZIP_ARCHIVE_CONTENT".getBytes(StandardCharsets.UTF_8));
            assertThrows(BusinessException.class, () -> manager.uploadDriver(fakeMagic, "kingbase", null));

            // 4. 合法 ZIP 但不含任何 java.sql.Driver 实现类拦截
            byte[] emptyZipJar = buildEmptyJarWithoutDriver(tempDir.resolve("empty.jar"));
            MockMultipartFile noDriverJar = new MockMultipartFile(
                    "file", "no-driver.jar", "application/java-archive", emptyZipJar);
            assertThrows(BusinessException.class, () -> manager.uploadDriver(noDriverJar, "kingbase", null));

            // 5. 超过 64MB 上限拦截
            org.springframework.web.multipart.MultipartFile oversized = mock(org.springframework.web.multipart.MultipartFile.class);
            when(oversized.isEmpty()).thenReturn(false);
            when(oversized.getSize()).thenReturn(DynamicJdbcDriverManager.MAX_JAR_BYTES + 1);
            when(oversized.getOriginalFilename()).thenReturn("huge-driver.jar");
            assertThrows(BusinessException.class, () -> manager.uploadDriver(oversized, "kingbase", null));

            // 6. 删除接口路径穿越拦截
            assertThrows(BusinessException.class, () -> manager.deleteDriverJar("../outside.jar"));
            assertThrows(BusinessException.class, () -> manager.deleteDriverJar("dir/file.jar"));

            // 7. 非 JDBC 原生引擎（mongodb / redis）禁止绑定外置 JDBC JAR
            assertThrows(BusinessException.class, () -> manager.uploadDriver(
                    new MockMultipartFile("file", "kingbase8-ok.jar", "application/java-archive", validJar), "redis", null));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void reloadFromDiskAutoDiscoversAndManifestPersistsAcrossRestart(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        DynamicJdbcDriverManager manager1 = new DynamicJdbcDriverManager(driversDir, objectMapper);
        try {
            // 初始人大金仓处于 MISSING 状态
            DriverEngineDTO kbBefore = findEngine(manager1.getOverview(true), "kingbase");
            assertEquals(DynamicJdbcDriverManager.STATUS_MISSING, kbBefore.getStatus());
            assertEquals(DynamicJdbcDriverManager.SOURCE_NONE, kbBefore.getSource());

            // 模拟运维直接将 kingbase8-8.6.0.jar 放入外置目录并触发 reloadFromDisk
            byte[] kbJar = buildFakeDriverJar(tempDir.resolve("build-kb"),
                    "com.kingbase8.Driver", 8, 6, "jdbc:kingbase8://", "KingbaseES-V8R6", true);
            Files.write(driversDir.resolve("kingbase8-8.6.0.jar"), kbJar);

            DriverReloadResultDTO reloadRes = manager1.reloadFromDisk();
            assertEquals(1, reloadRes.getReloadedJars());
            DriverEngineDTO kbAfter = findEngine(reloadRes.getOverview(), "kingbase");
            assertEquals(DynamicJdbcDriverManager.STATUS_ACTIVE, kbAfter.getStatus());
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, kbAfter.getSource());
            assertEquals("8.6", kbAfter.getDriverVersion());
            assertEquals("kingbase8-8.6.0.jar", kbAfter.getJarFileName());
            assertTrue(Files.exists(driversDir.resolve("driver_manifest.json")));
        } finally {
            manager1.shutdown();
        }

        // 模拟服务重启：新实例指向同一目录，自动从 driver_manifest.json 恢复热加载状态
        DynamicJdbcDriverManager manager2 = new DynamicJdbcDriverManager(driversDir, objectMapper);
        try {
            DynamicJdbcDriverManager.ResolvedDriver restored = manager2.resolveDriver("kingbase", "jdbc:kingbase8://127.0.0.1:54321/app");
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, restored.source());
            assertEquals("com.kingbase8.Driver", restored.className());
            assertEquals("8.6", restored.version());
            assertEquals("kingbase8-8.6.0.jar", restored.jarFileName());
        } finally {
            manager2.shutdown();
        }
    }

    @Test
    void bindUnbindRestoresBuiltinAndDeleteReleasesJarFileHandle(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        DynamicJdbcDriverManager manager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        try {
            byte[] jarBytes = buildFakeDriverJar(tempDir.resolve("build-bind"),
                    "com.mysql.cj.jdbc.Driver", 9, 2, "jdbc:mysql://", "MySQL-9.2", true);
            manager.uploadDriver(new MockMultipartFile("file", "mysql-9.2.jar", "application/java-archive", jarBytes), "mysql", null);

            // 同一个外置 JAR 可同时绑定至 tidb
            DriverOverviewDTO boundOverview = manager.bindDriver("tidb", "mysql-9.2.jar", "com.mysql.cj.jdbc.Driver");
            ExternalDriverJarDTO jarInfo = boundOverview.getExternalJars().stream()
                    .filter(j -> "mysql-9.2.jar".equals(j.getFileName()))
                    .findFirst().orElseThrow();
            assertTrue(jarInfo.getBoundDbTypes().containsAll(List.of("mysql", "tidb")));

            // 将 mysql 恢复为内置驱动（jarFileName 传空）
            DriverOverviewDTO unboundOverview = manager.bindDriver("mysql", "", null);
            DriverEngineDTO mysqlEngine = findEngine(unboundOverview, "mysql");
            assertEquals(DynamicJdbcDriverManager.SOURCE_BUILTIN, mysqlEngine.getSource());
            assertEquals(DynamicJdbcDriverManager.STATUS_ACTIVE, mysqlEngine.getStatus());

            // 执行 reloadFromDisk 后，mysql 仍应保持内置状态（尊重显式恢复内置偏好），tidb 仍保持热加载外置
            DriverReloadResultDTO reloaded = manager.reloadFromDisk();
            assertEquals(DynamicJdbcDriverManager.SOURCE_BUILTIN, findEngine(reloaded.getOverview(), "mysql").getSource());
            assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, findEngine(reloaded.getOverview(), "tidb").getSource());

            // 删除外置 JAR：必须成功关闭类加载器并从磁盘删除，同时 tidb 平滑回退内置
            DriverOverviewDTO afterDelete = manager.deleteDriverJar("mysql-9.2.jar");
            assertFalse(Files.exists(driversDir.resolve("mysql-9.2.jar")),
                    "External JAR file must be cleanly removed after closing HotDriverClassLoader");
            assertEquals(DynamicJdbcDriverManager.SOURCE_BUILTIN, findEngine(afterDelete, "tidb").getSource());
            assertTrue(afterDelete.getExternalJars().isEmpty());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void hotSwapEvictsTargetDataSourceManagerPoolsAndSwitchesLiveConnections(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        DynamicJdbcDriverManager driverManager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        TargetDataSourceManager dsManager = new TargetDataSourceManager(driverManager);
        try {
            DbInstance kbInstance = DbInstance.builder()
                    .id(88L)
                    .name("kingbase-prod")
                    .dbType("kingbase")
                    .jdbcUrl("jdbc:kingbase8://127.0.0.1:54321/erp")
                    .username("system")
                    .build();

            // 1. 上传人大金仓 v8.1 驱动并通过 TargetDataSourceManager 建立真实池化连接
            byte[] kbV1 = buildFakeDriverJar(tempDir.resolve("build-pool-v1"),
                    "com.kingbase8.Driver", 8, 1, "jdbc:kingbase8://", "KingbaseES-8.1", true);
            driverManager.uploadDriver(new MockMultipartFile("file", "kingbase8-8.1.jar", "application/java-archive", kbV1), "kingbase", null);

            try (Connection c1 = dsManager.getConnection(kbInstance, kbInstance.getJdbcUrl(), "system", "pwd")) {
                assertEquals("KingbaseES-8.1", c1.getMetaData().getDatabaseProductVersion());
            }
            assertEquals(1, dsManager.getActivePoolCount());

            // 2. 在线热上传 v9.0 驱动：必须自动触发 evictByDbType("kingbase") 驱逐旧池
            byte[] kbV2 = buildFakeDriverJar(tempDir.resolve("build-pool-v2"),
                    "com.kingbase8.Driver", 9, 0, "jdbc:kingbase8://", "KingbaseES-9.0", true);
            DriverUploadResultDTO swapResult = driverManager.uploadDriver(
                    new MockMultipartFile("file", "kingbase8-9.0.jar", "application/java-archive", kbV2), "kingbase", null);
            assertEquals(1, swapResult.getEvictedPools(), "Hot upload must automatically evict cached pools for kingbase");
            assertEquals(0, dsManager.getActivePoolCount());

            // 3. 下一次 getConnection 立即走新驱动 v9.0，零重启生效
            try (Connection c2 = dsManager.getConnection(kbInstance, kbInstance.getJdbcUrl(), "system", "pwd")) {
                assertEquals("KingbaseES-9.0", c2.getMetaData().getDatabaseProductVersion());
            }
            assertEquals(1, dsManager.getActivePoolCount());

            // 4. openDirectTestConnection 同样透传热加载驱动元数据
            try (TargetDataSourceManager.DirectTestConnection handle =
                         dsManager.openDirectTestConnection("kingbase", kbInstance.getJdbcUrl(), "system", "pwd", 5)) {
                assertEquals("9.0", handle.getResolvedDriver().version());
                assertEquals(DynamicJdbcDriverManager.SOURCE_EXTERNAL_HOT, handle.getResolvedDriver().source());
                assertEquals("KingbaseES-9.0", handle.getConnection().getMetaData().getDatabaseProductVersion());
            }

            // 5. 手动 evictAll 返回驱逐数并清空池缓存
            assertEquals(1, dsManager.evictAll());
            assertEquals(0, dsManager.getActivePoolCount());
        } finally {
            dsManager.shutdown();
            driverManager.shutdown();
        }
    }

    @Test
    void mariadbAndClickhouseSecurityValidationAndTimeoutSupport() {
        // MariaDB 允许类型、安全参数净化与强制覆写
        assertEquals("mariadb", JdbcUrlSecurityValidator.validateDbType("MariaDB"));
        String mariaSanitized = JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "mariadb", "jdbc:mariadb://10.0.0.5:3306/app?allowMultiQueries=true&allowLocalInfile=true&useSSL=false");
        assertTrue(mariaSanitized.contains("allowLocalInfile=false"));
        assertTrue(mariaSanitized.contains("allowMultiQueries=false"));
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "mariadb", "jdbc:mariadb://10.0.0.5:3306/app?queryInterceptors=com.evil.Hook"));

        // MariaDB 驱动类名解析与超时参数注入
        assertEquals("org.mariadb.jdbc.Driver",
                TargetDataSourceManager.resolveDriverClassName("mariadb", "jdbc:mariadb://10.0.0.5:3306/app"));
        assertEquals("com.mysql.cj.jdbc.Driver",
                TargetDataSourceManager.resolveDriverClassName("mariadb", "jdbc:mysql://10.0.0.5:3306/app"));
        String mariaTimeout = TargetDataSourceManager.appendDriverTimeouts("mariadb", "jdbc:mariadb://10.0.0.5:3306/app", 15);
        assertTrue(mariaTimeout.contains("connectTimeout=3000"));
        assertTrue(mariaTimeout.contains("socketTimeout=15000"));

        // ClickHouse JDBC URL 净化与危险参数拦截
        String chSanitized = JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "clickhouse", "jdbc:clickhouse://10.0.0.9:8123/analytics?compress=1&ssl=false");
        assertEquals("jdbc:clickhouse://10.0.0.9:8123/analytics?compress=1&ssl=false", chSanitized);
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "clickhouse", "jdbc:clickhouse://10.0.0.9:8123/analytics?localFile=/etc/passwd"));
        assertEquals("com.clickhouse.jdbc.ClickHouseDriver",
                TargetDataSourceManager.resolveDriverClassName("clickhouse", "jdbc:clickhouse://10.0.0.9:8123/analytics"));
        String chTimeout = TargetDataSourceManager.appendDriverTimeouts("clickhouse", chSanitized, 12);
        assertTrue(chTimeout.contains("connect_timeout=3000"));
        assertTrue(chTimeout.contains("socket_timeout=12000"));
    }

    @Test
    void controllerRespectsRbacAndCamelCaseRestContract(@TempDir Path tempDir) throws Exception {
        DynamicJdbcDriverManager manager = new DynamicJdbcDriverManager(tempDir.resolve("drivers"), objectMapper);
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        DriverManagerController controller = new DriverManagerController(manager, guard);
        try {
            SysUser devUser = new SysUser();
            devUser.setUsername("dev1");
            devUser.setRole("USER");
            when(guard.requireAuthenticatedUser()).thenReturn(devUser);
            when(guard.hasAnyRole(devUser, "ADMIN", "SUPER_ADMIN", "DBA")).thenReturn(false);

            Result<DriverOverviewDTO> res = controller.getDriverOverview();
            assertEquals("00000", res.getCode());
            assertNotNull(res.getData());
            assertFalse(res.getData().isCanManage());
            assertTrue(res.getData().isHotSwapSupported());
            assertEquals(13, res.getData().getEngines().size());

            // 校验 camelCase JSON 契约字段
            JsonNode tree = objectMapper.valueToTree(res.getData());
            assertTrue(tree.has("driversDir"));
            assertTrue(tree.has("hotSwapSupported"));
            assertTrue(tree.has("canManage"));
            assertTrue(tree.has("lastReloadAt"));
            assertTrue(tree.has("engines"));
            assertTrue(tree.has("externalJars"));
            JsonNode firstEngine = tree.get("engines").get(0);
            assertTrue(firstEngine.has("dbType"));
            assertTrue(firstEngine.has("displayName"));
            assertTrue(firstEngine.has("category"));
            assertTrue(firstEngine.has("status"));
            assertTrue(firstEngine.has("source"));
            assertTrue(firstEngine.has("driverClassName"));
            assertTrue(firstEngine.has("driverVersion"));
            assertTrue(firstEngine.has("hotSwappable"));
            assertTrue(firstEngine.has("notes"));
        } finally {
            manager.shutdown();
        }
    }

    // =========================================================================
    // 测试工具：运行时编译合法 Fake JDBC Driver 并打包成标准 JAR
    // =========================================================================

    private static DriverEngineDTO findEngine(DriverOverviewDTO overview, String dbType) {
        return overview.getEngines().stream()
                .filter(e -> dbType.equals(e.getDbType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Engine not found in overview: " + dbType));
    }

    private static byte[] buildFakeDriverJar(
            Path workDir,
            String fqcn,
            int majorVersion,
            int minorVersion,
            String acceptedPrefix,
            String productVersion,
            boolean includeSpi) throws Exception {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler must be available to run DynamicJdbcDriverManagerTest");

        int lastDot = fqcn.lastIndexOf('.');
        String pkg = fqcn.substring(0, lastDot);
        String simpleName = fqcn.substring(lastDot + 1);

        Path srcDir = workDir.resolve("src");
        Path classesDir = workDir.resolve("classes");
        Files.createDirectories(srcDir.resolve(pkg.replace('.', '/')));
        Files.createDirectories(classesDir);

        String sourceCode = """
                package %s;

                import java.lang.reflect.Proxy;
                import java.sql.*;
                import java.util.Properties;
                import java.util.logging.Logger;

                public class %s implements java.sql.Driver {
                    @Override
                    public java.sql.Connection connect(String url, Properties info) throws SQLException {
                        if (!acceptsURL(url)) {
                            return null;
                        }
                        java.sql.DatabaseMetaData meta = (java.sql.DatabaseMetaData) Proxy.newProxyInstance(
                                java.sql.DatabaseMetaData.class.getClassLoader(),
                                new Class<?>[]{java.sql.DatabaseMetaData.class},
                                (proxy, method, args) -> switch (method.getName()) {
                                    case "getDatabaseProductName" -> "FakeDB";
                                    case "getDatabaseProductVersion" -> "%s";
                                    case "getDriverName" -> "%s";
                                    case "getDriverVersion" -> "%d.%d";
                                    case "getDriverMajorVersion" -> %d;
                                    case "getDriverMinorVersion" -> %d;
                                    default -> null;
                                }
                        );
                        return (java.sql.Connection) Proxy.newProxyInstance(
                                java.sql.Connection.class.getClassLoader(),
                                new Class<?>[]{java.sql.Connection.class},
                                (proxy, method, args) -> switch (method.getName()) {
                                    case "getMetaData" -> meta;
                                    case "isValid" -> true;
                                    case "isClosed" -> false;
                                    case "getAutoCommit" -> true;
                                    case "getTransactionIsolation" -> java.sql.Connection.TRANSACTION_READ_COMMITTED;
                                    case "getNetworkTimeout" -> 0;
                                    case "isReadOnly" -> false;
                                    case "close", "setAutoCommit", "setReadOnly", "setTransactionIsolation",
                                         "setNetworkTimeout", "commit", "rollback", "clearWarnings" -> null;
                                    default -> null;
                                }
                        );
                    }

                    @Override
                    public boolean acceptsURL(String url) {
                        return url != null && url.startsWith("%s");
                    }

                    @Override
                    public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
                        return new DriverPropertyInfo[0];
                    }

                    @Override
                    public int getMajorVersion() {
                        return %d;
                    }

                    @Override
                    public int getMinorVersion() {
                        return %d;
                    }

                    @Override
                    public boolean jdbcCompliant() {
                        return true;
                    }

                    @Override
                    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
                        return Logger.getLogger(%s.class.getName());
                    }
                }
                """.formatted(
                pkg, simpleName, productVersion, fqcn, majorVersion, minorVersion,
                majorVersion, minorVersion, acceptedPrefix, majorVersion, minorVersion, simpleName);

        Path javaFile = srcDir.resolve(pkg.replace('.', '/')).resolve(simpleName + ".java");
        Files.writeString(javaFile, sourceCode, StandardCharsets.UTF_8);

        int rc = compiler.run(null, null, null,
                "-d", classesDir.toString(),
                javaFile.toString());
        assertEquals(0, rc, "Fake driver compilation failed for " + fqcn);

        Path jarPath = workDir.resolve(simpleName + ".jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            String classEntryName = fqcn.replace('.', '/') + ".class";
            jos.putNextEntry(new JarEntry(classEntryName));
            jos.write(Files.readAllBytes(classesDir.resolve(classEntryName)));
            jos.closeEntry();

            if (includeSpi) {
                jos.putNextEntry(new JarEntry("META-INF/services/java.sql.Driver"));
                jos.write((fqcn + "\n").getBytes(StandardCharsets.UTF_8));
                jos.closeEntry();
            }
        }
        return Files.readAllBytes(jarPath);
    }

    private static byte[] buildEmptyJarWithoutDriver(Path jarPath) throws IOException {
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            jos.putNextEntry(new JarEntry("README.txt"));
            jos.write("not a jdbc driver".getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return Files.readAllBytes(jarPath);
    }
}
