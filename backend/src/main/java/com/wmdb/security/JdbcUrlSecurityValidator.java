package com.wmdb.security;

import com.wmdb.exception.BusinessException;

import java.util.*;
import java.util.regex.Pattern;

/**
 * JDBC URL、主机、端口与数据库名安全校验与净化工具
 * <p>
 * 防止 JDBC URL 参数注入（如 allowLoadLocalInfile、autoDeserialize、queryInterceptors、
 * socketFactory、allowMultiQueries、init）与数据库名 SQL/URL 注入。
 * </p>
 */
public final class JdbcUrlSecurityValidator {

    private static final Set<String> ALLOWED_DB_TYPES = Set.of(
            "mysql", "mariadb", "tidb", "oceanbase", "postgresql", "postgres", "opengauss", "oracle", "dameng", "kingbase",
            "sqlserver", "clickhouse", "mongodb", "redis"
    );

    private static final Pattern DB_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_$-]{1,64}$");
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\[\\]-]{1,255}$");
    private static final Pattern SAFE_PARAM_KEY_PATTERN = Pattern.compile("^[A-Za-z][A-Za-z0-9_.-]{0,63}$");

    private static final Set<String> EXPLICITLY_BLOCKED_PG_PARAMS = Set.of(
            "sslfactory",
            "sslfactoryarg",
            "sslpasswordcallback",
            "loggerfile"
    );

    private static final Set<String> ALLOWED_MYSQL_PARAMS = Set.of(
            "useunicode",
            "characterencoding",
            "servertimezone",
            "connecttimeout",
            "sockettimeout",
            "usessl",
            "sslmode",
            "allowpublickeyretrieval",
            "zerodatetimebehavior",
            "rewritebatchedstatements",
            "tinyint1isbit",
            "useaffectedrows",
            "tcpkeepalive",
            "permitmysqlscheme"
    );

    private static final Set<String> ALLOWED_PG_PARAMS = Set.of(
            "ssl",
            "sslmode",
            "currentschema",
            "schema",
            "connecttimeout",
            "sockettimeout",
            "preferquerymode",
            "applicationname",
            "tcpkeepalive",
            "useunicode",
            "characterencoding"
    );

    private static final Set<String> ALLOWED_DAMENG_PARAMS = Set.of(
            "schema",
            "currentschema",
            "connecttimeout",
            "sockettimeout",
            "useunicode",
            "characterencoding",
            "ssl",
            "sslmode",
            "tcpkeepalive",
            "applicationname"
    );

    private static final Set<String> ALLOWED_ORACLE_PARAMS = Set.of(
            "connecttimeout",
            "sockettimeout",
            "ssl",
            "sslmode",
            "tcpkeepalive",
            "applicationname"
    );

    private static final Set<String> ALLOWED_SQLSERVER_PARAMS = Set.of(
            "databasename",
            "database",
            "encrypt",
            "trustservercertificate",
            "logintimeout",
            "sockettimeout",
            "applicationname",
            "sendstringparametersasunicode"
    );

    private static final Set<String> ALLOWED_CLICKHOUSE_PARAMS = Set.of(
            "ssl",
            "sslmode",
            "tls",
            "compress",
            "decompress",
            "database",
            "timeout",
            "connect_timeout",
            "socket_timeout",
            "connecttimeout",
            "sockettimeout",
            "max_execution_time",
            "client_name",
            "applicationname",
            "use_server_time_zone",
            "server_time_zone"
    );

    private static final Set<String> ALLOWED_NOSQL_PARAMS = Set.of(
            "authsource",
            "connecttimeoutms",
            "sockettimeoutms",
            "ssl",
            "tls",
            "compress",
            "database",
            "timeout"
    );

    private static final Set<String> FORCED_MYSQL_OVERRIDE_KEYS = Set.of(
            "allowloadlocalinfile",
            "allowlocalinfile",
            "autodeserialize",
            "allowmultiqueries",
            "allowurlinlocalinfile"
    );

    private static final Set<String> FORCED_PG_OVERRIDE_KEYS = Set.of(
            "preferquerymode"
    );

    private JdbcUrlSecurityValidator() {
    }

    public static String validateDbType(String dbType) {
        String normalized = (dbType == null || dbType.trim().isEmpty())
                ? "mysql"
                : dbType.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_DB_TYPES.contains(normalized)) {
            throw new BusinessException("A0400", "不支持的数据库引擎类型：" + dbType);
        }
        return normalized;
    }

    public static String validateHost(String host) {
        if (host == null || host.trim().isEmpty()) {
            throw new BusinessException("A0400", "数据库主机地址不能为空");
        }
        String trimmed = host.trim();
        if (!HOST_PATTERN.matcher(trimmed).matches()
                || trimmed.contains("..")
                || trimmed.contains("/")
                || trimmed.contains("?")
                || trimmed.contains("&")
                || trimmed.contains("@")
                || trimmed.contains(";")) {
            throw new BusinessException("A0400", "非法数据库主机地址格式");
        }
        return trimmed;
    }

    public static int validatePort(Integer port, int defaultPort) {
        int p = (port != null && port > 0) ? port : defaultPort;
        if (p < 1 || p > 65535) {
            throw new BusinessException("A0400", "数据库端口号超出合法范围 (1~65535)");
        }
        return p;
    }

    public static String validateDbName(String dbName) {
        if (dbName == null || dbName.trim().isEmpty()) {
            return "";
        }
        String trimmed = dbName.trim();
        if (!DB_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new BusinessException("A0400", "非法数据库名称【" + trimmed + "】：仅支持字母、数字、下划线、连字符与 $，长度 1~64");
        }
        return trimmed;
    }

    public static int getDefaultPort(String dbType) {
        String type = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        return switch (type) {
            case "postgresql", "postgres", "opengauss" -> 5432;
            case "oracle" -> 1521;
            case "dameng" -> 5236;
            case "kingbase" -> 54321;
            case "sqlserver" -> 1433;
            case "clickhouse" -> 8123;
            case "mongodb" -> 27017;
            case "redis" -> 6379;
            default -> 3306;
        };
    }

    /**
     * 服务端基于白名单引擎与校验后的 host/port/dbName 构造安全 JDBC URL
     */
    public static String buildSafeJdbcUrl(String dbType, String host, Integer port, String dbName) {
        String type = validateDbType(dbType);
        String safeHost = validateHost(host);
        int safePort = validatePort(port, getDefaultPort(type));
        String safeDb = validateDbName(dbName);

        return switch (type) {
            case "postgresql", "postgres" -> {
                String db = !safeDb.isEmpty() ? safeDb : "postgres";
                yield "jdbc:postgresql://" + safeHost + ":" + safePort + "/" + db + "?ssl=false&preferQueryMode=extended";
            }
            case "opengauss" -> {
                String db = !safeDb.isEmpty() ? safeDb : "postgres";
                yield "jdbc:opengauss://" + safeHost + ":" + safePort + "/" + db + "?ssl=false&preferQueryMode=extended";
            }
            case "oracle" -> {
                String sid = !safeDb.isEmpty() ? safeDb : "ORCL";
                yield "jdbc:oracle:thin:@" + safeHost + ":" + safePort + ":" + sid;
            }
            case "dameng" -> {
                String dbParam = !safeDb.isEmpty() ? "?schema=" + safeDb : "";
                yield "jdbc:dm://" + safeHost + ":" + safePort + dbParam;
            }
            case "kingbase" -> {
                String db = !safeDb.isEmpty() ? safeDb : "SYSTEM";
                yield "jdbc:kingbase8://" + safeHost + ":" + safePort + "/" + db;
            }
            case "sqlserver" -> {
                String dbPart = !safeDb.isEmpty() ? ";databaseName=" + safeDb : "";
                yield "jdbc:sqlserver://" + safeHost + ":" + safePort + dbPart + ";encrypt=false;trustServerCertificate=true";
            }
            case "clickhouse" -> {
                String db = !safeDb.isEmpty() ? safeDb : "default";
                yield "http://" + safeHost + ":" + safePort + "/" + db;
            }
            case "mongodb" -> {
                String db = !safeDb.isEmpty() ? safeDb : "admin";
                yield "mongodb://" + safeHost + ":" + safePort + "/" + db;
            }
            case "redis" -> {
                String db = (!safeDb.isEmpty() && safeDb.matches("\\d+")) ? safeDb : "0";
                yield "redis://" + safeHost + ":" + safePort + "/" + db;
            }
            default -> {
                String dbPart = !safeDb.isEmpty() ? "/" + safeDb : "";
                yield "jdbc:mysql://" + safeHost + ":" + safePort + dbPart
                        + "?useUnicode=true&characterEncoding=utf-8&useSSL=false&serverTimezone=UTC"
                        + "&allowLoadLocalInfile=false&autoDeserialize=false&allowMultiQueries=false&allowUrlInLocalInfile=false";
            }
        };
    }

    /**
     * 校验并强制净化外部传入或已保存的 JDBC URL，拒绝危险参数并强制覆写安全属性
     */
    public static String sanitizeJdbcUrl(String dbType, String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new BusinessException("A0400", "JDBC URL 不能为空");
        }
        String type = validateDbType(dbType);
        String url = rawUrl.trim();
        if (url.indexOf('\r') >= 0 || url.indexOf('\n') >= 0 || url.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "JDBC URL 包含非法控制字符");
        }

        String lowerUrl = url.toLowerCase(Locale.ROOT);
        validateSchemePrefix(type, lowerUrl);

        // 拒绝反斜杠或井号截断注入技巧
        if (lowerUrl.contains("address=(") || lowerUrl.contains("\\") || lowerUrl.contains("#")) {
            throw new BusinessException("A0403", "安全拦截：JDBC URL 包含非标准高危连接语法");
        }

        // SQL Server 使用分号分隔连接属性，单独按严格白名单解析净化
        if ("sqlserver".equals(type)) {
            return sanitizeSqlServerUrl(url);
        }

        int qIdx = url.indexOf('?');
        String base = qIdx >= 0 ? url.substring(0, qIdx) : url;
        String query = qIdx >= 0 ? url.substring(qIdx + 1) : "";

        // BC3: 非 Oracle 协议严禁在 host/authority 区域出现括号、等号、分号或 URL 编码（彻底封堵 MySQL 主机元组注入 (host=...,queryInterceptors=...)）
        if (!"oracle".equals(type)) {
            if (base.indexOf('(') >= 0 || base.indexOf(')') >= 0 || base.indexOf(';') >= 0) {
                throw new BusinessException("A0403", "安全拦截：非 Oracle JDBC URL 严禁包含主机元组括号或分号语法");
            }
            int protoEnd = base.indexOf("://");
            if (protoEnd >= 0) {
                int slashAfterHost = base.indexOf('/', protoEnd + 3);
                String authority = slashAfterHost >= 0 ? base.substring(protoEnd + 3, slashAfterHost) : base.substring(protoEnd + 3);
                if (authority.indexOf('(') >= 0 || authority.indexOf(')') >= 0
                        || authority.indexOf('=') >= 0 || authority.indexOf('%') >= 0
                        || authority.indexOf('@') >= 0) {
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 主机/权限段包含非法字符或元组注入语法");
                }
            }
        }

        boolean isMysqlFamily = "mysql".equals(type) || "mariadb".equals(type) || "tidb".equals(type) || "oceanbase".equals(type);
        boolean isPgFamily = "postgresql".equals(type) || "postgres".equals(type) || "opengauss".equals(type);
        Set<String> allowedParams = getAllowedParamsForDialect(type);

        // BC3: 强制按方言白名单校验 query 中的全部参数，拒绝 % 编码参数名与非白名单/高危驱动参数
        Map<String, String> safeParams = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq).trim() : pair.trim();
                String val = eq >= 0 ? pair.substring(eq + 1).trim() : "";
                if (key.isEmpty()) {
                    continue;
                }
                if (key.indexOf('%') >= 0 || !SAFE_PARAM_KEY_PATTERN.matcher(key).matches()) {
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 参数名包含非法或 URL 编码字符 [" + key + "]");
                }
                String lowerKey = key.toLowerCase(Locale.ROOT);

                if (EXPLICITLY_BLOCKED_PG_PARAMS.contains(lowerKey)) {
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 禁止包含高危 PostgreSQL 驱动参数 [" + key + "]");
                }
                if (isMysqlFamily && FORCED_MYSQL_OVERRIDE_KEYS.contains(lowerKey)) {
                    // Strip caller value and force safe value below
                    continue;
                }
                if (isPgFamily && FORCED_PG_OVERRIDE_KEYS.contains(lowerKey)) {
                    // Strip caller value and force preferQueryMode=extended below
                    continue;
                }
                if (!allowedParams.contains(lowerKey)) {
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 包含不在 [" + type + "] 方言白名单内的参数 [" + key + "]");
                }
                safeParams.put(key, val);
            }
        }

        // MySQL / MariaDB 系强制覆写安全属性
        if (isMysqlFamily) {
            if (lowerUrl.startsWith("jdbc:mariadb://")) {
                safeParams.put("allowLocalInfile", "false");
                safeParams.put("allowMultiQueries", "false");
            } else {
                safeParams.put("allowLoadLocalInfile", "false");
                safeParams.put("autoDeserialize", "false");
                safeParams.put("allowMultiQueries", "false");
                safeParams.put("allowUrlInLocalInfile", "false");
            }
        }
        // PostgreSQL 系强制启用 extended 协议模式，阻断 simple 协议多语句拼接
        if (isPgFamily) {
            safeParams.put("preferQueryMode", "extended");
        }

        if (safeParams.isEmpty()) {
            return base;
        }
        StringBuilder sb = new StringBuilder(base).append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : safeParams.entrySet()) {
            if (!first) sb.append('&');
            first = false;
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /**
     * 安全替换 JDBC URL 中的目标数据库名并附带安全参数净化
     */
    public static String withDatabase(String dbType, String rawUrl, String dbName) {
        String sanitized = sanitizeJdbcUrl(dbType, rawUrl);
        String safeDb = validateDbName(dbName);
        if (safeDb.isEmpty()) {
            return sanitized;
        }
        String type = validateDbType(dbType);
        if ("oracle".equals(type) || "dameng".equals(type)) {
            return sanitized;
        }
        if ("sqlserver".equals(type)) {
            String stripped = sanitized.replaceAll("(?i);databaseName=[^;]*", "").replaceAll("(?i);database=[^;]*", "");
            return stripped + ";databaseName=" + safeDb;
        }
        int qIdx = sanitized.indexOf('?');
        String params = qIdx >= 0 ? sanitized.substring(qIdx) : "";
        String base = qIdx >= 0 ? sanitized.substring(0, qIdx) : sanitized;
        int protoEnd = base.indexOf("://");
        if (protoEnd < 0) {
            return sanitized;
        }
        int slashAfterHost = base.indexOf('/', protoEnd + 3);
        if (slashAfterHost > 0) {
            return base.substring(0, slashAfterHost + 1) + safeDb + params;
        }
        return base + "/" + safeDb + params;
    }

    private static String sanitizeSqlServerUrl(String url) {
        if (url.indexOf('(') >= 0 || url.indexOf(')') >= 0 || url.indexOf('?') >= 0 || url.indexOf('%') >= 0) {
            throw new BusinessException("A0403", "安全拦截：SQL Server JDBC URL 包含非法字符或注入语法");
        }
        String[] parts = url.split(";");
        String base = parts[0].trim();
        int protoEnd = base.indexOf("://");
        if (protoEnd < 0 || base.substring(protoEnd + 3).isBlank()) {
            throw new BusinessException("A0400", "SQL Server JDBC URL 主机地址格式无效");
        }
        String authority = base.substring(protoEnd + 3);
        if (authority.indexOf('@') >= 0 || authority.indexOf('=') >= 0 || authority.indexOf('/') >= 0) {
            throw new BusinessException("A0403", "安全拦截：SQL Server 主机段包含非法字符");
        }
        Map<String, String> safeProps = new LinkedHashMap<>();
        for (int i = 1; i < parts.length; i++) {
            String part = parts[i].trim();
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            if (eq <= 0) {
                throw new BusinessException("A0403", "安全拦截：SQL Server 连接属性格式无效 [" + part + "]");
            }
            String key = part.substring(0, eq).trim();
            String val = part.substring(eq + 1).trim();
            if (!SAFE_PARAM_KEY_PATTERN.matcher(key).matches() || !ALLOWED_SQLSERVER_PARAMS.contains(key.toLowerCase(Locale.ROOT))) {
                throw new BusinessException("A0403", "安全拦截：SQL Server JDBC URL 包含不在白名单内的属性 [" + key + "]");
            }
            safeProps.put(key, val);
        }
        StringBuilder sb = new StringBuilder(base);
        for (Map.Entry<String, String> e : safeProps.entrySet()) {
            sb.append(';').append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    private static Set<String> getAllowedParamsForDialect(String type) {
        return switch (type) {
            case "mysql", "mariadb", "tidb", "oceanbase" -> ALLOWED_MYSQL_PARAMS;
            case "postgresql", "postgres", "opengauss", "kingbase" -> ALLOWED_PG_PARAMS;
            case "dameng" -> ALLOWED_DAMENG_PARAMS;
            case "oracle" -> ALLOWED_ORACLE_PARAMS;
            case "sqlserver" -> ALLOWED_SQLSERVER_PARAMS;
            case "clickhouse" -> ALLOWED_CLICKHOUSE_PARAMS;
            case "mongodb", "redis" -> ALLOWED_NOSQL_PARAMS;
            default -> Collections.emptySet();
        };
    }

    private static void validateSchemePrefix(String type, String lowerUrl) {
        boolean valid = switch (type) {
            case "mysql", "tidb", "oceanbase" -> lowerUrl.startsWith("jdbc:mysql://") || lowerUrl.startsWith("jdbc:oceanbase://");
            case "mariadb" -> lowerUrl.startsWith("jdbc:mariadb://") || lowerUrl.startsWith("jdbc:mysql://");
            case "postgresql", "postgres", "opengauss" -> lowerUrl.startsWith("jdbc:postgresql://") || lowerUrl.startsWith("jdbc:opengauss://");
            case "oracle" -> lowerUrl.startsWith("jdbc:oracle:thin:@");
            case "dameng" -> lowerUrl.startsWith("jdbc:dm://");
            case "kingbase" -> lowerUrl.startsWith("jdbc:kingbase8://");
            case "sqlserver" -> lowerUrl.startsWith("jdbc:sqlserver://");
            case "clickhouse" -> lowerUrl.startsWith("http://")
                    || lowerUrl.startsWith("https://")
                    || lowerUrl.startsWith("jdbc:clickhouse://")
                    || lowerUrl.startsWith("jdbc:clickhouse:http://")
                    || lowerUrl.startsWith("jdbc:clickhouse:https://")
                    || lowerUrl.startsWith("jdbc:ch://");
            case "mongodb" -> lowerUrl.startsWith("mongodb://") || lowerUrl.startsWith("mongodb+srv://");
            case "redis" -> lowerUrl.startsWith("redis://") || lowerUrl.startsWith("rediss://");
            default -> false;
        };
        if (!valid) {
            throw new BusinessException("A0403", "JDBC URL 协议与数据库类型 [" + type + "] 不匹配");
        }
    }
}
