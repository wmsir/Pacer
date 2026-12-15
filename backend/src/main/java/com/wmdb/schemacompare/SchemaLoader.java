package com.wmdb.schemacompare;

import com.wmdb.rollback.SqlDialect;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 从一个连接中读出某个库的全部表结构。
 * <p>
 * MySQL / TiDB / OceanBase 走 information_schema（能拿到完整列类型、注释和建表语句）；
 * 其它数据库走 JDBC 元数据。
 * </p>
 */
public final class SchemaLoader {

    private static final int TIMEOUT_SEC = 30;
    private static final Set<String> SIZED_TYPES = Set.of("char", "varchar", "varchar2", "nvarchar", "nvarchar2",
            "nchar", "raw", "bpchar", "character varying", "character", "varbinary", "binary", "bit varying");
    private static final Set<String> PRECISION_TYPES = Set.of("decimal", "numeric", "number");

    private SchemaLoader() {
    }

    public static List<SchemaModel.Table> load(Connection conn, String dbType, String dbName, int maxTables) throws SQLException {
        if (SqlDialect.of(dbType) == SqlDialect.MYSQL) {
            return loadMysql(conn, dbName, maxTables);
        }
        return loadJdbc(conn, dbType, dbName, maxTables);
    }

    // ------------------------------------------------------------------ MySQL

    static List<SchemaModel.Table> loadMysql(Connection conn, String db, int maxTables) throws SQLException {
        Map<String, String> tableComments = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_NAME, TABLE_COMMENT FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA = ? AND TABLE_TYPE = 'BASE TABLE' ORDER BY TABLE_NAME")) {
            ps.setQueryTimeout(TIMEOUT_SEC);
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (tableComments.size() >= maxTables) {
                        throw new SQLException("库中的表超过 " + maxTables + " 张，请缩小对比范围");
                    }
                    tableComments.put(rs.getString(1), nz(rs.getString(2)));
                }
            }
        }
        Map<String, List<SchemaModel.Column>> columns = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, COLUMN_COMMENT "
                        + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION")) {
            ps.setQueryTimeout(TIMEOUT_SEC);
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    columns.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new SchemaModel.Column(
                            rs.getString(2), rs.getString(3), "YES".equalsIgnoreCase(rs.getString(4)),
                            rs.getString(5), nz(rs.getString(6)), nz(rs.getString(7))));
                }
            }
        }
        Map<String, Map<String, TreeMap<Integer, String>>> idxCols = new LinkedHashMap<>();
        Map<String, Map<String, Boolean>> idxUnique = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT TABLE_NAME, INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX")) {
            ps.setQueryTimeout(TIMEOUT_SEC);
            ps.setString(1, db);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String col = rs.getString(5);
                    if (col == null) {
                        continue; // 函数索引
                    }
                    idxCols.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                            .computeIfAbsent(rs.getString(2), k -> new TreeMap<>())
                            .put(rs.getInt(4), col);
                    idxUnique.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                            .put(rs.getString(2), rs.getInt(3) == 0);
                }
            }
        }
        List<SchemaModel.Table> tables = new ArrayList<>();
        for (Map.Entry<String, String> e : tableComments.entrySet()) {
            String t = e.getKey();
            List<String> pk = new ArrayList<>();
            List<SchemaModel.Index> indexes = new ArrayList<>();
            Map<String, TreeMap<Integer, String>> ic = idxCols.getOrDefault(t, Map.of());
            for (Map.Entry<String, TreeMap<Integer, String>> ie : ic.entrySet()) {
                List<String> cols = new ArrayList<>(ie.getValue().values());
                if ("PRIMARY".equals(ie.getKey())) {
                    pk.addAll(cols);
                } else {
                    indexes.add(new SchemaModel.Index(ie.getKey(), idxUnique.get(t).getOrDefault(ie.getKey(), false), cols));
                }
            }
            tables.add(new SchemaModel.Table(t, columns.getOrDefault(t, List.of()), pk, indexes, e.getValue(),
                    showCreate(conn, db, t)));
        }
        return tables;
    }

    private static String showCreate(Connection conn, String db, String table) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery("SHOW CREATE TABLE " + SqlDialect.MYSQL.quoteIdentifier(db) + "."
                    + SqlDialect.MYSQL.quoteIdentifier(table))) {
                if (rs.next()) {
                    return rs.getString(2);
                }
            }
        } catch (SQLException ignored) {
            // 没有权限时退回到按元数据拼建表语句
        }
        return null;
    }

    // ------------------------------------------------------------------ JDBC 通用

    static List<SchemaModel.Table> loadJdbc(Connection conn, String dbType, String dbName, int maxTables) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        String type = dbType == null ? "" : dbType.toLowerCase(Locale.ROOT);
        String catalog = null;
        String schema;
        if (type.equals("oracle") || type.equals("dm") || type.equals("dameng")) {
            schema = dbName == null || dbName.isBlank() ? md.getUserName() : dbName.toUpperCase(Locale.ROOT);
        } else {
            String current = null;
            try {
                current = conn.getSchema();
            } catch (Throwable ignored) {
                // 老驱动
            }
            schema = current != null ? current : "public";
        }
        List<String> names = new ArrayList<>();
        Map<String, String> comments = new LinkedHashMap<>();
        try (ResultSet rs = md.getTables(catalog, schema, "%", new String[]{"TABLE"})) {
            while (rs.next()) {
                if (names.size() >= maxTables) {
                    throw new SQLException("库中的表超过 " + maxTables + " 张，请缩小对比范围");
                }
                String n = rs.getString("TABLE_NAME");
                names.add(n);
                comments.put(n, nz(rs.getString("REMARKS")));
            }
        }
        List<SchemaModel.Table> tables = new ArrayList<>();
        for (String t : names) {
            List<SchemaModel.Column> cols = new ArrayList<>();
            try (ResultSet rs = md.getColumns(catalog, schema, t, "%")) {
                while (rs.next()) {
                    String typeName = rs.getString("TYPE_NAME");
                    int size = rs.getInt("COLUMN_SIZE");
                    int digits = rs.getInt("DECIMAL_DIGITS");
                    boolean digitsNull = rs.wasNull();
                    cols.add(new SchemaModel.Column(rs.getString("COLUMN_NAME"),
                            typeString(typeName, rs.getInt("DATA_TYPE"), size, digitsNull ? null : digits),
                            rs.getInt("NULLABLE") != DatabaseMetaData.columnNoNulls,
                            trimDefault(rs.getString("COLUMN_DEF")),
                            "YES".equalsIgnoreCase(safeString(rs, "IS_AUTOINCREMENT")) ? "auto_increment" : "",
                            nz(rs.getString("REMARKS"))));
                }
            }
            TreeMap<Integer, String> pk = new TreeMap<>();
            String pkName = null;
            try (ResultSet rs = md.getPrimaryKeys(catalog, schema, t)) {
                while (rs.next()) {
                    pk.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
                    pkName = rs.getString("PK_NAME");
                }
            }
            Map<String, TreeMap<Integer, String>> idx = new LinkedHashMap<>();
            Map<String, Boolean> unique = new LinkedHashMap<>();
            try (ResultSet rs = md.getIndexInfo(catalog, schema, t, false, true)) {
                while (rs.next()) {
                    String in = rs.getString("INDEX_NAME");
                    String cn = rs.getString("COLUMN_NAME");
                    if (in == null || cn == null || in.equals(pkName)) {
                        continue;
                    }
                    idx.computeIfAbsent(in, k -> new TreeMap<>()).put((int) rs.getShort("ORDINAL_POSITION"), cn);
                    unique.put(in, !rs.getBoolean("NON_UNIQUE"));
                }
            }
            List<SchemaModel.Index> indexes = new ArrayList<>();
            List<String> pkCols = new ArrayList<>(pk.values());
            for (Map.Entry<String, TreeMap<Integer, String>> e : idx.entrySet()) {
                List<String> c = new ArrayList<>(e.getValue().values());
                // 主键约束自动生成的唯一索引不单独列出
                if (Boolean.TRUE.equals(unique.get(e.getKey())) && SchemaModel.lower(c).equals(SchemaModel.lower(pkCols))) {
                    continue;
                }
                indexes.add(new SchemaModel.Index(e.getKey(), unique.getOrDefault(e.getKey(), false), c));
            }
            tables.add(new SchemaModel.Table(t, cols, pkCols, indexes, comments.get(t), null));
        }
        return tables;
    }

    static String typeString(String typeName, int sqlType, int size, Integer digits) {
        String base = typeName == null ? "" : typeName;
        String lower = base.toLowerCase(Locale.ROOT);
        if (base.contains("(")) {
            return base;
        }
        if (SIZED_TYPES.contains(lower) && size > 0) {
            return base + "(" + size + ")";
        }
        if ((PRECISION_TYPES.contains(lower) || sqlType == Types.DECIMAL || sqlType == Types.NUMERIC) && size > 0) {
            return digits != null && digits > 0 ? base + "(" + size + "," + digits + ")" : base + "(" + size + ")";
        }
        return base;
    }

    private static String trimDefault(String d) {
        if (d == null) {
            return null;
        }
        String t = d.trim();
        if (t.isEmpty() || t.equalsIgnoreCase("NULL") || t.toUpperCase(Locale.ROOT).startsWith("NULL::")) {
            return null;
        }
        return t;
    }

    private static String safeString(ResultSet rs, String col) {
        try {
            return rs.getString(col);
        } catch (SQLException e) {
            return null;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
