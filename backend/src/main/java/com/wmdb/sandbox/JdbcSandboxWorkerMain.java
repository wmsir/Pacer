package com.wmdb.sandbox;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * 进程级隔离外部 JDBC 驱动执行沙箱子进程入口（纯 JDK 17，零外部框架依赖）。
 * <p>
 * 通信协议：
 * - STDIN：单行 JSON 请求 {@code { driverClass, jdbcUrl, username, password, sql, maxRows, timeoutSec, readOnly }}；
 * - STDOUT：单行 JSON 响应 {@code { ok, columns, rows, rowCount, durationMs, error }}，完成后立即退出。
 * 运行前自动将 {@code System.out} 重定向至 {@code System.err}，避免第三方驱动日志污染标准输出 JSON 通道。
 * </p>
 */
public final class JdbcSandboxWorkerMain {

    private static final int MAX_ROWS_CAP = 5000;
    private static final int MAX_CELL_CHARS = 4096;

    private JdbcSandboxWorkerMain() {
    }

    public static void main(String[] args) {
        PrintStream protocolOut = System.out;
        System.setOut(System.err);
        long startMs = System.currentTimeMillis();

        Map<String, Object> response;
        try {
            String line;
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
                line = reader.readLine();
            }
            if (line == null || line.isBlank()) {
                response = errorResult(startMs, "沙箱请求为空");
            } else {
                Map<String, Object> req = parseJsonObject(line);
                response = executeRequest(req, startMs);
            }
        } catch (Throwable t) {
            response = errorResult(startMs, sanitizeError(t));
        }

        try {
            protocolOut.println(toJson(response));
            protocolOut.flush();
        } finally {
            System.exit(0);
        }
    }

    private static Map<String, Object> executeRequest(Map<String, Object> req, long startMs) throws Exception {
        String driverClass = asString(req.get("driverClass"));
        String jdbcUrl = asString(req.get("jdbcUrl"));
        String username = asString(req.get("username"));
        String password = asString(req.get("password"));
        String sql = asString(req.get("sql"));
        int maxRows = clampInt(asInt(req.get("maxRows"), 100), 1, MAX_ROWS_CAP);
        int timeoutSec = clampInt(asInt(req.get("timeoutSec"), 10), 1, 120);

        if (driverClass.isEmpty() || jdbcUrl.isEmpty()) {
            return errorResult(startMs, "缺少必要的驱动类名或数据库连接地址");
        }
        if (!jdbcUrl.regionMatches(true, 0, "jdbc:", 0, 5)) {
            return errorResult(startMs, "无效的数据库连接协议头");
        }

        Driver driver = loadDriver(driverClass);
        Properties props = new Properties();
        if (!username.isEmpty()) {
            props.setProperty("user", username);
        }
        if (password != null) {
            props.setProperty("password", password);
        }

        DriverManager.setLoginTimeout(Math.min(timeoutSec, 30));
        try (Connection conn = openConnection(driver, jdbcUrl, props, username, password)) {
            if (conn == null) {
                return errorResult(startMs, "目标驱动拒绝处理该数据库连接地址");
            }
            try {
                conn.setReadOnly(true);
            } catch (Throwable ignored) {
                // 部分驱动或方言不支持动态切换连接只读标志
            }

            if (sql.isEmpty()) {
                DatabaseMetaData md = conn.getMetaData();
                String product = safeMeta(() -> md.getDatabaseProductName());
                String version = safeMeta(() -> md.getDatabaseProductVersion());
                List<String> cols = List.of("database_product", "database_version");
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("database_product", product);
                row.put("database_version", version);
                return successResult(startMs, cols, List.of(row));
            }

            try (Statement stmt = conn.createStatement()) {
                stmt.setMaxRows(maxRows);
                stmt.setQueryTimeout(timeoutSec);
                try (ResultSet rs = stmt.executeQuery(sql)) {
                    ResultSetMetaData meta = rs.getMetaData();
                    int colCount = meta.getColumnCount();
                    List<String> columns = new ArrayList<>(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        String label = meta.getColumnLabel(i);
                        if (label == null || label.isEmpty()) {
                            label = meta.getColumnName(i);
                        }
                        if (label == null || label.isEmpty()) {
                            label = "col_" + i;
                        }
                        columns.add(label);
                    }

                    List<Map<String, Object>> rows = new ArrayList<>();
                    while (rs.next() && rows.size() < maxRows) {
                        Map<String, Object> row = new LinkedHashMap<>(colCount * 2);
                        for (int i = 1; i <= colCount; i++) {
                            Object val = rs.getObject(i);
                            row.put(columns.get(i - 1), formatCell(val));
                        }
                        rows.add(row);
                    }
                    return successResult(startMs, columns, rows);
                }
            }
        }
    }

    private static Driver loadDriver(String driverClass) throws Exception {
        Class<?> cls = Class.forName(driverClass, true, JdbcSandboxWorkerMain.class.getClassLoader());
        if (!Driver.class.isAssignableFrom(cls)) {
            throw new IllegalArgumentException("指定类未实现标准数据库驱动接口: " + driverClass);
        }
        return (Driver) cls.getDeclaredConstructor().newInstance();
    }

    private static Connection openConnection(Driver driver, String jdbcUrl, Properties props,
                                             String username, String password) throws Exception {
        Connection conn = driver.connect(jdbcUrl, props);
        if (conn != null) {
            return conn;
        }
        return DriverManager.getConnection(jdbcUrl, username, password);
    }

    private static Object formatCell(Object val) {
        if (val == null) {
            return null;
        }
        if (val instanceof byte[] bytes) {
            return "<BINARY " + bytes.length + " bytes>";
        }
        if (val instanceof Number || val instanceof Boolean) {
            return val;
        }
        String text = String.valueOf(val);
        if (text.length() > MAX_CELL_CHARS) {
            return text.substring(0, MAX_CELL_CHARS) + "...";
        }
        return text;
    }

    private static Map<String, Object> successResult(long startMs, List<String> columns, List<Map<String, Object>> rows) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("rowCount", rows.size());
        out.put("durationMs", Math.max(0L, System.currentTimeMillis() - startMs));
        out.put("error", null);
        return out;
    }

    private static Map<String, Object> errorResult(long startMs, String error) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("columns", Collections.emptyList());
        out.put("rows", Collections.emptyList());
        out.put("rowCount", 0);
        out.put("durationMs", Math.max(0L, System.currentTimeMillis() - startMs));
        out.put("error", error != null ? error : "沙箱执行失败");
        return out;
    }

    private static String sanitizeError(Throwable t) {
        String msg = t != null ? t.getMessage() : null;
        if (msg == null || msg.isBlank()) {
            msg = t != null ? t.getClass().getSimpleName() : "未知错误";
        }
        msg = msg.replaceAll("jdbc:[a-zA-Z0-9:_\\-/.@?=&%]+", "[jdbc-url]")
                .replaceAll("(?i)(password|pwd|secret)\\s*=\\s*[^\\s,;'\"]+", "$1=***")
                .replaceAll("[\\r\\n]+", " ")
                .trim();
        return msg.length() > 300 ? msg.substring(0, 300) + "..." : msg;
    }

    @FunctionalInterface
    private interface MetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(MetaSupplier supplier) {
        try {
            String v = supplier.get();
            return v != null ? v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String asString(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static int asInt(Object v, int defaultVal) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultVal;
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    // =========================================================================
    // 零依赖轻量级 JSON 解析与序列化工具（RFC 8259 子集，支持完整转义）
    // =========================================================================

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseJsonObject(String json) {
        Object parsed = new JsonParser(json).parseValue();
        if (parsed instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        throw new IllegalArgumentException("JSON 根节点必须为对象");
    }

    public static String toJson(Object value) {
        StringBuilder sb = new StringBuilder(256);
        appendJson(sb, value);
        return sb.toString();
    }

    private static void appendJson(StringBuilder sb, Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean || value instanceof Number) {
            sb.append(value);
        } else if (value instanceof CharSequence cs) {
            appendJsonString(sb, cs.toString());
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                appendJsonString(sb, String.valueOf(entry.getKey()));
                sb.append(':');
                appendJson(sb, entry.getValue());
            }
            sb.append('}');
        } else if (value instanceof Iterable<?> iterable) {
            sb.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) sb.append(',');
                first = false;
                appendJson(sb, item);
            }
            sb.append(']');
        } else {
            appendJsonString(sb, String.valueOf(value));
        }
    }

    private static void appendJsonString(StringBuilder sb, String str) {
        sb.append('"');
        for (int i = 0; i < str.length(); i++) {
            char c = str.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class JsonParser {
        private final String s;
        private int pos;

        JsonParser(String s) {
            this.s = s != null ? s : "";
        }

        Object parseValue() {
            skipWhitespace();
            if (pos >= s.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> parseNumber();
            };
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < s.length()) {
                skipWhitespace();
                if (pos >= s.length() || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key at " + pos);
                }
                String key = parseString();
                skipWhitespace();
                if (pos >= s.length() || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' at " + pos);
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWhitespace();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < s.length() && s.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
            }
            throw new IllegalArgumentException("Unterminated JSON object");
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < s.length()) {
                list.add(parseValue());
                skipWhitespace();
                if (pos < s.length() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (pos < s.length() && s.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
            }
            throw new IllegalArgumentException("Unterminated JSON array");
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= s.length()) {
                        throw new IllegalArgumentException("Unterminated escape sequence");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > s.length()) {
                                throw new IllegalArgumentException("Invalid unicode escape");
                            }
                            int codePoint = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            sb.append((char) codePoint);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        private Object parseLiteral(String expected, Object value) {
            if (s.regionMatches(pos, expected, 0, expected.length())) {
                pos += expected.length();
                return value;
            }
            throw new IllegalArgumentException("Unexpected token at " + pos);
        }

        private Number parseNumber() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < s.length() && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                while (pos < s.length() && Character.isDigit(s.charAt(pos))) pos++;
            }
            String token = s.substring(start, pos);
            if (token.isEmpty() || "-".equals(token)) {
                throw new IllegalArgumentException("Invalid number at " + start);
            }
            return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
        }

        private void skipWhitespace() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) {
                pos++;
            }
        }
    }
}
