package com.wmdb.service;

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
     * 获取目标数据库实例的池化连接（先校验并净化 JDBC URL）
     */
    public Connection getConnection(DbInstance instance, String rawJdbcUrl, String username, String password) throws SQLException {
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance != null ? instance.getDbType() : "mysql");
        String safeUrl = JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, rawJdbcUrl);
        if (!safeUrl.contains("connectTimeout") && ("mysql".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType))) {
            safeUrl += (safeUrl.contains("?") ? "&" : "?") + "connectTimeout=3000&socketTimeout=15000";
        }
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
        HikariConfig config = new HikariConfig();
        config.setPoolName("wmdb-target-" + (instanceId != null ? instanceId : "tmp"));
        config.setJdbcUrl(safeUrl);
        config.setUsername(username);
        config.setPassword(password);
        config.setDriverClassName(resolveDriverClassName(dbType, safeUrl));
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3500L);
        config.setIdleTimeout(120_000L);
        config.setMaxLifetime(300_000L);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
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
            case "opengauss" -> isClassAvailable("org.opengauss.Driver")
                    ? "org.opengauss.Driver"
                    : "org.postgresql.Driver";
            case "kingbase" -> "com.kingbase8.Driver";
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
