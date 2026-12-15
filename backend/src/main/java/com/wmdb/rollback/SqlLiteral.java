package com.wmdb.rollback;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * 把从目标库读出的值写回 SQL 字面量。
 */
public final class SqlLiteral {

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS");
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter T = DateTimeFormatter.ofPattern("HH:mm:ss");

    private SqlLiteral() {
    }

    public static String of(Object value, SqlDialect dialect) {
        if (value == null) {
            return "NULL";
        }
        if (value instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        if (value instanceof Number n) {
            String s = n.toString();
            if (s.equals("NaN") || s.contains("Infinity")) {
                return quote(s, dialect);
            }
            return s;
        }
        if (value instanceof Boolean b) {
            return dialect == SqlDialect.POSTGRES ? (b ? "TRUE" : "FALSE") : (b ? "1" : "0");
        }
        if (value instanceof byte[] bytes) {
            String hex = HexFormat.of().formatHex(bytes);
            return switch (dialect) {
                case MYSQL -> bytes.length == 0 ? "''" : "X'" + hex + "'";
                case ORACLE -> "HEXTORAW('" + hex + "')";
                case POSTGRES -> "decode('" + hex + "', 'hex')";
            };
        }
        if (value instanceof java.sql.Timestamp ts) {
            return timestamp(ts.toLocalDateTime(), dialect);
        }
        if (value instanceof LocalDateTime ldt) {
            return timestamp(ldt, dialect);
        }
        if (value instanceof OffsetDateTime odt) {
            return timestamp(odt.toLocalDateTime(), dialect);
        }
        if (value instanceof java.sql.Date d) {
            return date(d.toLocalDate(), dialect);
        }
        if (value instanceof LocalDate ld) {
            return date(ld, dialect);
        }
        if (value instanceof java.sql.Time t) {
            return quote(t.toLocalTime().format(T), dialect);
        }
        if (value instanceof LocalTime lt) {
            return quote(lt.format(T), dialect);
        }
        if (value instanceof java.util.Date d) {
            return timestamp(new java.sql.Timestamp(d.getTime()).toLocalDateTime(), dialect);
        }
        return quote(String.valueOf(value), dialect);
    }

    private static String timestamp(LocalDateTime ldt, SqlDialect dialect) {
        String s = ldt.format(TS);
        if (dialect == SqlDialect.ORACLE) {
            return "TO_TIMESTAMP('" + s + "', 'YYYY-MM-DD HH24:MI:SS.FF6')";
        }
        return quote(s, dialect);
    }

    private static String date(LocalDate ld, SqlDialect dialect) {
        String s = ld.format(D);
        if (dialect == SqlDialect.ORACLE) {
            return "TO_DATE('" + s + "', 'YYYY-MM-DD')";
        }
        return quote(s, dialect);
    }

    public static String quote(String s, SqlDialect dialect) {
        String escaped = s.replace("'", "''");
        if (dialect == SqlDialect.MYSQL) {
            escaped = escaped.replace("\\", "\\\\");
        }
        return "'" + escaped + "'";
    }
}
