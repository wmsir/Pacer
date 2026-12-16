package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * 受管目标数据库实例的有界驱逐 HikariCP 连接池管理器
 * <p>
 * 替代每次请求直连 DriverManager.getConnection 的高开销方式，
 * 限制池数量与单池最大连接数，并在实例编辑/删除/闲置超时时自动关闭销毁连接池。
 * </p>
 */
@Slf4j
@Component
public class TargetDataSourceManager {

    private static final int MAX_POOLS = 64;
    private static final long IDLE_EVICT_MILLIS = 10L * 60 * 1000;
    public static final int DEFAULT_SOCKET_TIMEOUT_SEC = 15;

    private static final class PoolEntry {
        final Long instanceId;
        final HikariDataSource dataSource;
        volatile long lastUsedAt;

        PoolEntry(Long instanceId, HikariDataSource dataSource) {
            this.instanceId = instanceId;
            this.dataSource = dataSource;
            this.lastUsedAt = System.currentTimeMillis();
        }
    }

    private final LinkedHashMap<String, PoolEntry> poolCache = new LinkedHashMap<>(32, 0.75f, true);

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
        String safeUrl = appendDriverTimeouts(dbType, JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, rawJdbcUrl), socketTimeoutSec);
        String user = username != null ? username : "";
        String pwd = password != null ? password : "";
        Long instanceId = instance != null ? instance.getId() : null;
        String cacheKey = (instanceId != null ? instanceId : "adhoc") + "|" + dbType + "|" + safeUrl + "|" + user + "|" + shortHash(pwd);

        HikariDataSource ds = acquirePool(instanceId, dbType, safeUrl, user, pwd, cacheKey);
        try {
            return ds.getConnection();
        } catch (SQLException ex) {
            if (ds.isClosed() || (ex.getMessage() != null && ex.getMessage().toLowerCase(Locale.ROOT).contains("has been closed"))) {
                log.debug("Target HikariDataSource was concurrently evicted/closed for instance {}; retrying once", instanceId);
                HikariDataSource retryDs = acquirePool(instanceId, dbType, safeUrl, user, pwd, cacheKey);
                return retryDs.getConnection();
            }
            throw ex;
        }
    }

    public static String appendDriverTimeouts(String dbType, String safeUrl, int socketTimeoutSec) {
        if (safeUrl == null) {
            return "";
        }
        int effectiveSec = Math.max(0, socketTimeoutSec);
        String lowerUrl = safeUrl.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(safeUrl);
        if ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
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
        }
        return sb.toString();
    }

    private HikariDataSource acquirePool(Long instanceId, String dbType, String safeUrl, String user, String pwd, String cacheKey) {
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
                HikariDataSource created = createPool(instanceId, dbType, safeUrl, user, pwd);
                poolCache.put(cacheKey, new PoolEntry(instanceId, created));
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

    @PreDestroy
    public void shutdown() {
        List<HikariDataSource> all;
        synchronized (poolCache) {
            all = new ArrayList<>();
            for (PoolEntry entry : poolCache.values()) {
                all.add(entry.dataSource);
            }
            poolCache.clear();
        }
        for (HikariDataSource ds : all) {
            closeQuietly(ds);
        }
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

    private HikariDataSource createPool(Long instanceId, String dbType, String safeUrl, String username, String password) {
        String driverClass = resolveDriverClassName(dbType, safeUrl);
        ensureDriverAvailable(dbType, driverClass);
        HikariConfig config = new HikariConfig();
        config.setPoolName("wmdb-target-" + (instanceId != null ? instanceId : "tmp"));
        config.setJdbcUrl(safeUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(driverClass);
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
            return "未检测到人大金仓 JDBC 驱动（" + driverClass + "）。由于金仓驱动不在 Maven 中央仓库，请从人大金仓官方获取 kingbase8-*.jar 并挂载至后端 /app/drivers 目录（或通过 -Dloader.path 指定）后重启服务，详见 docs/MULTI_DATABASE_GUIDE.md";
        }
        return "未检测到 [" + dbType + "] 数据库 JDBC 驱动（" + driverClass + "），请检查后端依赖或外部驱动目录 /app/drivers";
    }

    public static String resolveDriverClassName(String dbType) {
        return resolveDriverClassName(dbType, null);
    }

    public static String resolveDriverClassName(String dbType, String jdbcUrl) {
        if (dbType == null) return "com.mysql.cj.jdbc.Driver";
        return switch (dbType.toLowerCase(Locale.ROOT)) {
            case "dameng" -> "dm.jdbc.driver.DmDriver";
            case "oracle" -> "oracle.jdbc.OracleDriver";
            case "postgresql", "postgres" -> "org.postgresql.Driver";
            case "opengauss" -> {
                if (jdbcUrl != null && jdbcUrl.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:postgresql://")) {
                    yield "org.postgresql.Driver";
                }
                yield isClassAvailable("org.opengauss.Driver")
                        ? "org.opengauss.Driver"
                        : "org.postgresql.Driver";
            }
            case "kingbase" -> "com.kingbase8.Driver";
            case "sqlserver" -> "com.microsoft.sqlserver.jdbc.SQLServerDriver";
            case "oceanbase" -> {
                if (jdbcUrl != null && jdbcUrl.trim().toLowerCase(Locale.ROOT).startsWith("jdbc:mysql://")) {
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
