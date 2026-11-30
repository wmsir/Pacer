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
            "mysql", "tidb", "oceanbase", "postgresql", "postgres", "opengauss", "oracle", "dameng", "kingbase"
    );

    private static final Pattern DB_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9_$-]{1,64}$");
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._:\\[\\]-]{1,255}$");

    private static final Set<String> FORBIDDEN_PARAMS = Set.of(
            "queryinterceptors",
            "statementinterceptors",
            "socketfactory",
            "socketfactoryarg",
            "customsocketfactory",
            "init",
            "initsql",
            "logger",
            "loggerclassname",
            "authenticationplugins",
            "defaultauthenticationplugin",
            "allowloadlocalinfileinpath",
            "allowurlinlocalinfile",
            "sslclientcertificatekeystoreurl",
            "trustcertificatekeystoreurl",
            "clientcertificatekeystoreurl",
            "detectcustomcollations"
    );

    private static final Set<String> FORCED_MYSQL_OVERRIDE_KEYS = Set.of(
            "allowloadlocalinfile",
            "autodeserialize",
            "allowmultiqueries",
            "allowurlinlocalinfile"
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
            case "postgresql", "postgres", "opengauss" -> {
                String db = !safeDb.isEmpty() ? safeDb : "postgres";
                yield "jdbc:postgresql://" + safeHost + ":" + safePort + "/" + db + "?ssl=false";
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

        // 拒绝反斜杠或括号参数注入技巧（如 MySQL address=(...)(...)）
        if (lowerUrl.contains("address=(") || lowerUrl.contains("\\") || lowerUrl.contains("#")) {
            throw new BusinessException("A0403", "安全拦截：JDBC URL 包含非标准高危连接语法");
        }

        int qIdx = url.indexOf('?');
        String base = qIdx >= 0 ? url.substring(0, qIdx) : url;
        String query = qIdx >= 0 ? url.substring(qIdx + 1) : "";

        // 校验 query 中的所有参数
        Map<String, String> safeParams = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            for (String pair : query.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq).trim() : pair.trim();
                String val = eq >= 0 ? pair.substring(eq + 1).trim() : "";
                String lowerKey = key.toLowerCase(Locale.ROOT);

                if (FORBIDDEN_PARAMS.contains(lowerKey)) {
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 禁止包含高危参数 [" + key + "]");
                }
                // PostgreSQL/OpenGauss socketFactory / loggerLevel / connectionFactory 等高危参数检查
                if (lowerKey.contains("interceptor") || lowerKey.contains("socketfactory")
                        || lowerKey.contains("class") || lowerKey.equals("allowmultiqueries")
                        || lowerKey.equals("allowloadlocalinfile") || lowerKey.equals("autodeserialize")
                        || lowerKey.equals("allowurlinlocalinfile")) {
                    if (FORCED_MYSQL_OVERRIDE_KEYS.contains(lowerKey)) {
                        // Strip and force safe value below
                        continue;
                    }
                    throw new BusinessException("A0403", "安全拦截：JDBC URL 禁止包含危险驱动参数 [" + key + "]");
                }
                if (!key.isEmpty()) {
                    safeParams.put(key, val);
                }
            }
        }

        // MySQL 系强制覆写安全属性
        if ("mysql".equals(type) || "tidb".equals(type) || "oceanbase".equals(type)) {
            safeParams.put("allowLoadLocalInfile", "false");
            safeParams.put("autoDeserialize", "false");
            safeParams.put("allowMultiQueries", "false");
            safeParams.put("allowUrlInLocalInfile", "false");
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

    private static void validateSchemePrefix(String type, String lowerUrl) {
        boolean valid = switch (type) {
            case "mysql", "tidb", "oceanbase" -> lowerUrl.startsWith("jdbc:mysql://") || lowerUrl.startsWith("jdbc:oceanbase://");
            case "postgresql", "postgres", "opengauss" -> lowerUrl.startsWith("jdbc:postgresql://") || lowerUrl.startsWith("jdbc:opengauss://");
            case "oracle" -> lowerUrl.startsWith("jdbc:oracle:thin:@");
            case "dameng" -> lowerUrl.startsWith("jdbc:dm://");
            case "kingbase" -> lowerUrl.startsWith("jdbc:kingbase8://");
            default -> false;
        };
        if (!valid) {
            throw new BusinessException("A0403", "JDBC URL 协议与数据库类型 [" + type + "] 不匹配");
        }
    }
}
