package com.wmdb.rollback;

import java.util.Locale;

/**
 * 生成回滚 / 同步 SQL 时使用的方言族。
 * <ul>
 *     <li>{@link #MYSQL}：MySQL、TiDB、OceanBase（MySQL 模式），反引号标识符，字符串中的反斜杠需要转义；</li>
 *     <li>{@link #ORACLE}：Oracle、达梦，双引号标识符，时间用 TO_TIMESTAMP；</li>
 *     <li>{@link #POSTGRES}：PostgreSQL、openGauss、人大金仓，双引号标识符。</li>
 * </ul>
 */
public enum SqlDialect {
    MYSQL, ORACLE, POSTGRES;

    public static SqlDialect of(String dbType) {
        if (dbType == null) {
            return MYSQL;
        }
        return switch (dbType.trim().toLowerCase(Locale.ROOT)) {
            case "oracle", "dm", "dameng" -> ORACLE;
            case "postgresql", "postgres", "pg", "opengauss", "kingbase" -> POSTGRES;
            default -> MYSQL;
        };
    }

    public String quoteIdentifier(String name) {
        if (this == MYSQL) {
            return "`" + name.replace("`", "``") + "`";
        }
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }
}
