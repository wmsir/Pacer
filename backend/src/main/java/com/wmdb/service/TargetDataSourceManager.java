package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.*;
import java.util.logging.Logger;

/**
 * 受管目标数据库实例的有界驱逐 HikariCP 连接池管理器（集成零重启热换驱动引擎）
 * <p>
 * 1. 通过 {@link DynamicJdbcDriverManager} 解析当前生效的驱动（优先热加载外置驱动，否则内置驱动）；
 * 2. 使用 {@link DynamicDriverDataSource} 直接调用 {@code driver.connect(safeUrl, props)}，
 *    彻底摆脱 {@code DriverManager} 与父优先类加载器限制；
 * 3. 在驱动上传/重载/切换/删除、或实例编辑/删除/闲置超时时，自动驱逐并释放对应连接池。
 * </p>
 */
@Slf4j
@Component
public class TargetDataSourceManager {

    private static final int MAX_POOLS = 64;
    private static final long IDLE_EVICT_MILLIS = 10L * 60 * 1000;
    public static final int DEFAULT_SOCKET_TIMEOUT_SEC = 15;

    private final DynamicJdbcDriverManager dynamicJdbcDriverManager;

    private static final class PoolEntry {
        final Long instanceId;
        final String dbType;
        final HikariDataSource dataSource;
        volatile long lastUsedAt;

        PoolEntry(Long instanceId, String dbType, HikariDataSource dataSource) {
            this.instanceId = instanceId;
            this.dbType = dbType;
            this.dataSource = dataSource;
            this.lastUsedAt = System.currentTimeMillis();
        }
    }

    /**
     * 供连接测试使用的一次性直连包装（复用热换驱动但不污染长连接池）
     */
    public static final class DirectTestConnection implements AutoCloseable {
        private final Connection connection;
        private final DynamicJdbcDriverManager.ResolvedDriver resolvedDriver;

        public DirectTestConnection(Connection connection, DynamicJdbcDriverManager.ResolvedDriver resolvedDriver) {
            this.connection = connection;
            this.resolvedDriver = resolvedDriver;
        }

        public Connection getConnection() {
            return connection;
        }

        public DynamicJdbcDriverManager.ResolvedDriver getResolvedDriver() {
            return resolvedDriver;
        }

        @Override
        public void close() throws SQLException {
            if (connection != null) {
                connection.close();
            }
        }
    }

    /**
     * 基于显式 {@link Driver} 实例的轻量 DataSource 适配器。
     * 交由 HikariCP 托管，直接调用 {@code driver.connect(jdbcUrl, props)} 并临时绑定驱动类加载器为 TCCL，
     * 从而完整支持 Child-First 隔离类加载与零重启驱动热替换。
     */
    static final class DynamicDriverDataSource implements DataSource {

        private final Driver driver;
        private final String jdbcUrl;
        private final String username;
        private final String password;
        private volatile int loginTimeout = 5;
        private volatile PrintWriter logWriter;

        DynamicDriverDataSource(Driver driver, String jdbcUrl, String username, String password) {
            this.driver = Objects.requireNonNull(driver, "JDBC driver must not be null");
            this.jdbcUrl = Objects.requireNonNull(jdbcUrl, "JDBC URL must not be null");
            this.username = username != null ? username : "";
            this.password = password != null ? password : "";
        }

        Driver getDriver() {
            return driver;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return getConnection(this.username, this.password);
        }

        @Override
        public Connection getConnection(String user, String pwd) throws SQLException {
            Properties props = new Properties();
            if (user != null) {
                props.setProperty("user", user);
            }
            if (pwd != null) {
                props.setProperty("password", pwd);
            }
            Thread current = Thread.currentThread();
            ClassLoader prevTccl = current.getContextClassLoader();
            try {
                ClassLoader driverCl = driver.getClass().getClassLoader();
                if (driverCl != null) {
                    current.setContextClassLoader(driverCl);
                }
                Connection conn = driver.connect(jdbcUrl, props);
                if (conn == null) {
                    throw new SQLException("JDBC 驱动 [" + driver.getClass().getName() + "] 拒绝接受当前连接地址");
                }
                return conn;
            } finally {
                current.setContextClassLoader(prevTccl);
            }
        }

        @Override
        public PrintWriter getLogWriter() {
            return logWriter;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            this.logWriter = out;
        }

        @Override
        public void setLoginTimeout(int seconds) {
            this.loginTimeout = seconds;
        }

        @Override
        public int getLoginTimeout() {
            return loginTimeout;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            return driver.getParentLogger();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface != null && iface.isInstance(this)) {
                return iface.cast(this);
            }
            if (iface != null && iface.isInstance(driver)) {
                return iface.cast(driver);
            }
            throw new SQLException("Cannot unwrap to " + iface);
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface != null && (iface.isInstance(this) || iface.isInstance(driver));
        }
    }

    private final LinkedHashMap<String, PoolEntry> poolCache = new LinkedHashMap<>(32, 0.75f, true);

    @Autowired
    public TargetDataSourceManager(DynamicJdbcDriverManager dynamicJdbcDriverManager) {
        this.dynamicJdbcDriverManager = dynamicJdbcDriverManager;
        if (this.dynamicJdbcDriverManager != null) {
            this.dynamicJdbcDriverManager.setPoolEvictionHook(new DynamicJdbcDriverManager.PoolEvictionHook() {
                @Override
                public int evictByDbType(String dbType) {
                    return TargetDataSourceManager.this.evictByDbType(dbType);
                }

                @Override
                public int evictAll() {
                    return TargetDataSourceManager.this.evictAll();
                }
            });
        }
    }

    /**
     * 兼容既有单测的无参构造器
     */
    public TargetDataSourceManager() {
        this.dynamicJdbcDriverManager = null;
    }

    public boolean hasHotExternalDriver(String dbType) {
        return dynamicJdbcDriverManager != null && dynamicJdbcDriverManager.hasHotExternalDriver(dbType);
    }

    public String resolveActiveDriverClassName(String dbType) {
        if (dynamicJdbcDriverManager != null) {
            try {
                return dynamicJdbcDriverManager.resolveDriver(dbType, null).className();
            } catch (Exception ignored) {
            }
        }
        return resolveDriverClassName(dbType);
    }

    /**
     * 获取目标数据库实例的池化连接（先校验并净化 JDBC URL，默认 15s socketTimeout 用于常规只读/元数据查询）
     */
    public Connection getConnection(DbInstance instance, String rawJdbcUrl, String username, String password) throws SQLException {
        return getConnection(instance, rawJdbcUrl, username, password, DEFAULT_SOCKET_TIMEOUT_SEC);
    }

    /**
     * 获取目标数据库实例的池化连接，支持自定义 socketTimeout（秒，0 表示不限制，供大表 DDL/长耗时变更执行使用）
     */
    public Connection getConnection(DbInstance instance, String rawJdbcUrl, String username, String password, int socketTimeoutSec) throws SQLException {
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance != null ? instance.getDbType() : "mysql");
        String normDbType = DynamicJdbcDriverManager.normalizeDbTypeKey(dbType);
        String safeUrl = appendDriverTimeouts(dbType, JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, rawJdbcUrl), socketTimeoutSec);
        String user = username != null ? username : "";
        String pwd = password != null ? password : "";
        Long instanceId = instance != null ? instance.getId() : null;
        long driverGen = dynamicJdbcDriverManager != null ? dynamicJdbcDriverManager.getEngineGeneration(normDbType) : 0L;
        String cacheKey = (instanceId != null ? instanceId : "adhoc") + "|" + normDbType + "|g" + driverGen
                + "|" + safeUrl + "|" + user + "|" + shortHash(pwd);

        HikariDataSource ds = acquirePool(instanceId, normDbType, safeUrl, user, pwd, cacheKey);
        try {
            return ds.getConnection();
        } catch (SQLException ex) {
            if (ds.isClosed() || (ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("has been closed"))) {
                log.debug("Target HikariDataSource was concurrently evicted/closed for instance {}; retrying once", instanceId);
                long retryGen = dynamicJdbcDriverManager != null ? dynamicJdbcDriverManager.getEngineGeneration(normDbType) : 0L;
                String retryKey = (instanceId != null ? instanceId : "adhoc") + "|" + normDbType + "|g" + retryGen
                        + "|" + safeUrl + "|" + user + "|" + shortHash(pwd);
                HikariDataSource retryDs = acquirePool(instanceId, normDbType, safeUrl, user, pwd, retryKey);
                return retryDs.getConnection();
            }
            throw ex;
        }
    }

    /**
     * 使用当前生效驱动（支持零重启热换外置驱动）建立一次性测试连接，避免临时探活污染连接池缓存
     */
    public DirectTestConnection openDirectTestConnection(String dbType, String rawJdbcUrl, String username, String password, int socketTimeoutSec) throws SQLException {
        String safeType = JdbcUrlSecurityValidator.validateDbType(dbType);
        String normType = DynamicJdbcDriverManager.normalizeDbTypeKey(safeType);
        String safeUrl = appendDriverTimeouts(safeType, JdbcUrlSecurityValidator.sanitizeJdbcUrl(safeType, rawJdbcUrl), socketTimeoutSec);
        DynamicJdbcDriverManager.ResolvedDriver resolved = resolveEffectiveDriver(normType, safeUrl);
        DynamicDriverDataSource ds = new DynamicDriverDataSource(resolved.driver(), safeUrl, username, password);
        Connection conn = ds.getConnection();
        return new DirectTestConnection(conn, resolved);
    }

    public static String appendDriverTimeouts(String dbType, String safeUrl, int socketTimeoutSec) {
        if (safeUrl == null) {
            return "";
        }
        int effectiveSec = Math.max(0, socketTimeoutSec);
        String lowerUrl = safeUrl.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(safeUrl);
        if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
            if (!lowerUrl.contains("connecttimeout=")) {
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("connectTimeout=3000");
            }
            if (!lowerUrl.contains("sockettimeout=")) {
                long millis = effectiveSec == 0 ? 0L : effectiveSec * 1000L;
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("socketTimeout=").append(millis);
            }
        } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
            if (!lowerUrl.contains("connecttimeout=")) {
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("connectTimeout=5");
            }
            if (!lowerUrl.contains("sockettimeout=") && effectiveSec > 0) {
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("socketTimeout=").append(effectiveSec);
            }
        } else if ("sqlserver".equals(dbType)) {
            if (!lowerUrl.contains("logintimeout=")) {
                sb.append(sb.toString().endsWith(";") ? "" : ";").append("loginTimeout=5");
            }
            if (!lowerUrl.contains("sockettimeout=") && effectiveSec > 0) {
                sb.append(";socketTimeout=").append(effectiveSec * 1000L);
            }
        } else if ("clickhouse".equals(dbType)) {
            if (!lowerUrl.contains("connect_timeout=") && !lowerUrl.contains("connecttimeout=")) {
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("connect_timeout=3000");
            }
            if (!lowerUrl.contains("socket_timeout=") && !lowerUrl.contains("sockettimeout=") && effectiveSec > 0) {
                sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("socket_timeout=").append(effectiveSec * 1000L);
            }
        }
        return sb.toString();
    }

    private HikariDataSource acquirePool(Long instanceId, String normDbType, String safeUrl, String user, String pwd, String cacheKey) {
        List<HikariDataSource> toClose = new ArrayList<>();
        HikariDataSource ds;
        synchronized (poolCache) {
            evictIdlePoolsLocked(toClose);
            PoolEntry existing = poolCache.get(cacheKey);
            if (existing != null && !existing.dataSource.isClosed()) {
                existing.lastUsedAt = System.currentTimeMillis();
                ds = existing.dataSource;
            } else {
                if (existing != null) {
                    poolCache.remove(cacheKey);
                    toClose.add(existing.dataSource);
                }
                while (poolCache.size() >= MAX_POOLS) {
                    Iterator<Map.Entry<String, PoolEntry>> it = poolCache.entrySet().iterator();
                    if (!it.hasNext()) break;
                    Map.Entry<String, PoolEntry> eldest = it.next();
                    it.remove();
                    toClose.add(eldest.getValue().dataSource);
                }
                HikariDataSource created = createPool(instanceId, normDbType, safeUrl, user, pwd);
                poolCache.put(cacheKey, new PoolEntry(instanceId, normDbType, created));
                ds = created;
            }
        }
        // BM5: 严禁在 synchronized 锁内同步关闭连接池，统一在释放锁后静默关闭
        for (HikariDataSource old : toClose) {
            closeQuietly(old);
        }
        return ds;
    }

    /**
     * 当数据库实例被修改、禁用或删除时，立即驱逐并关闭其所有缓存连接池
     */
    public void evictInstance(Long instanceId) {
        if (instanceId == null) {
            return;
        }
        List<HikariDataSource> toClose = new ArrayList<>();
        synchronized (poolCache) {
            Iterator<Map.Entry<String, PoolEntry>> it = poolCache.entrySet().iterator();
            while (it.hasNext()) {
                PoolEntry entry = it.next().getValue();
                if (instanceId.equals(entry.instanceId)) {
                    toClose.add(entry.dataSource);
                    it.remove();
                }
            }
        }
        for (HikariDataSource ds : toClose) {
            closeQuietly(ds);
        }
    }

    /**
     * 按数据库引擎类型驱逐并关闭所有受影响的连接池，返回已驱逐池数量（供驱动热换后立即切换生效）
     */
    public int evictByDbType(String dbType) {
        if (dbType == null || dbType.trim().isEmpty()) {
            return 0;
        }
        String norm = DynamicJdbcDriverManager.normalizeDbTypeKey(dbType);
        List<HikariDataSource> toClose = new ArrayList<>();
        synchronized (poolCache) {
            Iterator<Map.Entry<String, PoolEntry>> it = poolCache.entrySet().iterator();
            while (it.hasNext()) {
                PoolEntry entry = it.next().getValue();
                if (norm.equals(entry.dbType)) {
                    toClose.add(entry.dataSource);
                    it.remove();
                }
            }
        }
        for (HikariDataSource ds : toClose) {
            closeQuietly(ds);
        }
        if (!toClose.isEmpty()) {
            log.info("Evicted {} target HikariCP pool(s) for dbType [{}]", toClose.size(), norm);
        }
        return toClose.size();
    }

    /**
     * 驱逐并关闭全部缓存目标库连接池，返回已驱逐池数量（供全量目录热重载调用）
     */
    public int evictAll() {
        List<HikariDataSource> all;
        synchronized (poolCache) {
            all = new ArrayList<>(poolCache.size());
            for (PoolEntry entry : poolCache.values()) {
                all.add(entry.dataSource);
            }
            poolCache.clear();
        }
        for (HikariDataSource ds : all) {
            closeQuietly(ds);
        }
        if (!all.isEmpty()) {
            log.info("Evicted all {} cached target HikariCP pool(s)", all.size());
        }
        return all.size();
    }

    public int getActivePoolCount() {
        synchronized (poolCache) {
            return poolCache.size();
        }
    }

    @PreDestroy
    public void shutdown() {
        evictAll();
    }

    private void evictIdlePoolsLocked(List<HikariDataSource> toClose) {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PoolEntry>> it = poolCache.entrySet().iterator();
        while (it.hasNext()) {
            PoolEntry entry = it.next().getValue();
            if (entry.dataSource.isClosed() || (now - entry.lastUsedAt) > IDLE_EVICT_MILLIS) {
                it.remove();
                toClose.add(entry.dataSource);
            }
        }
    }

    private DynamicJdbcDriverManager.ResolvedDriver resolveEffectiveDriver(String normDbType, String safeUrl) {
        if (dynamicJdbcDriverManager != null) {
            return dynamicJdbcDriverManager.resolveDriver(normDbType, safeUrl);
        }
        String driverClass = resolveDriverClassName(normDbType, safeUrl);
        ensureDriverAvailable(normDbType, driverClass);
        try {
            Class<?> cls = Class.forName(driverClass, true, TargetDataSourceManager.class.getClassLoader());
            Driver driver = (Driver) cls.getDeclaredConstructor().newInstance();
            String ver = driver.getMajorVersion() + "." + driver.getMinorVersion();
            return new DynamicJdbcDriverManager.ResolvedDriver(driver, driverClass, ver, DynamicJdbcDriverManager.SOURCE_BUILTIN, null);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", missingDriverGuidance(normDbType, driverClass));
        }
    }

    private HikariDataSource createPool(Long instanceId, String normDbType, String safeUrl, String username, String password) {
        DynamicJdbcDriverManager.ResolvedDriver resolved = resolveEffectiveDriver(normDbType, safeUrl);
        DynamicDriverDataSource customDataSource = new DynamicDriverDataSource(resolved.driver(), safeUrl, username, password);

        HikariConfig config = new HikariConfig();
        config.setPoolName("wmdb-target-" + (instanceId != null ? instanceId : "tmp"));
        config.setDataSource(customDataSource);
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3500L);
        config.setIdleTimeout(120_000L);
        config.setMaxLifetime(300_000L);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    public static void ensureDriverAvailable(String dbType, String driverClass) {
        if (!isClassAvailable(driverClass)) {
            throw new BusinessException("A0500", missingDriverGuidance(dbType, driverClass));
        }
    }

    public static String missingDriverGuidance(String dbType, String driverClass) {
        if ("kingbase".equalsIgnoreCase(dbType)) {
            return "未检测到人大金仓 JDBC 驱动（" + driverClass + "）。请前往「系统设置 - 驱动热更新」直接上传官方 kingbase8-*.jar（零重启即时生效），或放入服务端 /app/drivers 目录后执行热重载，详见 docs/MULTI_DATABASE_GUIDE.md";
        }
        if ("mariadb".equalsIgnoreCase(dbType)) {
            return "未检测到 MariaDB 专用 JDBC 驱动（" + driverClass + "）。请前往「系统设置 - 驱动热更新」上传 mariadb-java-client-*.jar，或使用兼容连接模式，详见 docs/MULTI_DATABASE_GUIDE.md";
        }
        if ("clickhouse".equalsIgnoreCase(dbType)) {
            return "未检测到 ClickHouse JDBC 驱动（" + driverClass + "）。请前往「系统设置 - 驱动热更新」上传 clickhouse-jdbc-*.jar，或使用默认 HTTP 只读连接模式";
        }
        return "未检测到 [" + dbType + "] 数据库 JDBC 驱动（" + driverClass + "），请在管理台上传对应驱动包或检查服务端 /app/drivers 目录";
    }

    public static String resolveDriverClassName(String dbType) {
        return resolveDriverClassName(dbType, null);
    }

    public static String resolveDriverClassName(String dbType, String jdbcUrl) {
        if (dbType == null) return "com.mysql.cj.jdbc.Driver";
        String lowerUrl = jdbcUrl != null ? jdbcUrl.trim().toLowerCase(Locale.ROOT) : "";
        return switch (dbType.toLowerCase(Locale.ROOT)) {
            case "dameng" -> "dm.jdbc.driver.DmDriver";
            case "oracle" -> "oracle.jdbc.OracleDriver";
            case "postgresql", "postgres" -> "org.postgresql.Driver";
            case "opengauss" -> {
                if (lowerUrl.startsWith("jdbc:postgresql://")) {
                    yield "org.postgresql.Driver";
                }
                yield isClassAvailable("org.opengauss.Driver")
                        ? "org.opengauss.Driver"
                        : "org.postgresql.Driver";
            }
            case "kingbase" -> "com.kingbase8.Driver";
            case "sqlserver" -> "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "mariadb" -> {
                if (lowerUrl.startsWith("jdbc:mariadb://")) {
                    yield "org.mariadb.jdbc.Driver";
                }
                yield isClassAvailable("org.mariadb.jdbc.Driver")
                        ? "org.mariadb.jdbc.Driver"
                        : "com.mysql.cj.jdbc.Driver";
            }
            case "clickhouse" -> {
                if (isClassAvailable("com.clickhouse.jdbc.ClickHouseDriver")) {
                    yield "com.clickhouse.jdbc.ClickHouseDriver";
                }
                if (isClassAvailable("ru.yandex.clickhouse.ClickHouseDriver")) {
                    yield "ru.yandex.clickhouse.ClickHouseDriver";
                }
                yield "com.clickhouse.jdbc.ClickHouseDriver";
            }
            case "oceanbase" -> {
                if (lowerUrl.startsWith("jdbc:mysql://")) {
                    yield "com.mysql.cj.jdbc.Driver";
                }
                yield isClassAvailable("com.alipay.oceanbase.jdbc.Driver")
                        ? "com.alipay.oceanbase.jdbc.Driver"
                        : "com.mysql.cj.jdbc.Driver";
            }
            default -> "com.mysql.cj.jdbc.Driver";
        };
    }

    private static boolean isClassAvailable(String className) {
        try {
            Class.forName(className, false, TargetDataSourceManager.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void closeQuietly(HikariDataSource ds) {
        if (ds != null && !ds.isClosed()) {
            try {
                ds.close();
            } catch (Exception e) {
                log.debug("Close target HikariDataSource note: {}", e.getMessage());
            }
        }
    }

    private static String shortHash(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOf(d, 12));
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
