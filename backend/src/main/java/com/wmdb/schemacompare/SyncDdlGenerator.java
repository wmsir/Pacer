package com.wmdb.schemacompare;

import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 根据结构差异生成让目标库与源库一致的 DDL。
 * <p>
 * 删除表、删除字段、删除索引默认以注释形式输出，需要使用者确认后手工去掉注释，避免误删数据。
 * </p>
 */
public final class SyncDdlGenerator {

    private static final Pattern AUTO_INC_OPTION = Pattern.compile("\\s+AUTO_INCREMENT=\\d+", Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMERIC_TYPE = Pattern.compile(
            "^(tinyint|smallint|mediumint|int|integer|bigint|decimal|numeric|number|float|double|real|bit|bool|boolean|serial|bigserial).*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FUNCTION_DEFAULT = Pattern.compile(
            "^(current_timestamp|now|localtimestamp|sysdate|systimestamp|current_date|nextval|uuid|gen_random_uuid).*",
            Pattern.CASE_INSENSITIVE);

    private SyncDdlGenerator() {
    }

    public record TableDdl(String table, List<String> statements) {
    }

    public static List<TableDdl> generate(SchemaDiff diff, SqlDialect dialect, boolean includeDrops) {
        List<TableDdl> out = new ArrayList<>();
        for (SchemaDiff.TableDiff t : diff.tables()) {
            List<String> stmts = switch (t.type()) {
                case ADDED -> createTable(t.source(), dialect);
                case REMOVED -> List.of(maybeComment("DROP TABLE " + q(dialect, t.table()) + ";", includeDrops));
                case MODIFIED -> alterTable(t, dialect, includeDrops);
            };
            if (!stmts.isEmpty()) {
                out.add(new TableDdl(t.table(), stmts));
            }
        }
        return out;
    }

    public static String toScript(List<TableDdl> ddl, String header) {
        StringBuilder sb = new StringBuilder();
        if (header != null && !header.isEmpty()) {
            sb.append(header).append("\n\n");
        }
        for (TableDdl t : ddl) {
            sb.append("-- 表 ").append(t.table()).append('\n');
            for (String s : t.statements()) {
                sb.append(s).append('\n');
            }
            sb.append('\n');
        }
        return sb.toString().trim() + "\n";
    }

    // ------------------------------------------------------------------ CREATE

    static List<String> createTable(SchemaModel.Table s, SqlDialect dialect) {
        List<String> out = new ArrayList<>();
        if (dialect == SqlDialect.MYSQL && s.createDdl() != null && !s.createDdl().isBlank()) {
            String ddl = AUTO_INC_OPTION.matcher(s.createDdl().trim()).replaceAll("");
            out.add(ddl.endsWith(";") ? ddl : ddl + ";");
            return out;
        }
        StringBuilder sb = new StringBuilder("CREATE TABLE ").append(q(dialect, s.name())).append(" (\n");
        List<String> parts = new ArrayList<>();
        for (SchemaModel.Column c : s.columns()) {
            parts.add("  " + columnDefinition(c, dialect));
        }
        if (!s.primaryKey().isEmpty()) {
            parts.add("  PRIMARY KEY (" + cols(dialect, s.primaryKey()) + ")");
        }
        if (dialect == SqlDialect.MYSQL) {
            for (SchemaModel.Index i : s.indexes()) {
                parts.add("  " + (i.unique() ? "UNIQUE KEY " : "KEY ") + q(dialect, i.name()) + " (" + cols(dialect, i.columns()) + ")");
            }
        }
        sb.append(String.join(",\n", parts)).append("\n)");
        if (dialect == SqlDialect.MYSQL && s.comment() != null && !s.comment().isEmpty()) {
            sb.append(" COMMENT=").append(SqlLiteral.quote(s.comment(), dialect));
        }
        out.add(sb.append(";").toString());
        if (dialect != SqlDialect.MYSQL) {
            for (SchemaModel.Index i : s.indexes()) {
                out.add(createIndex(s.name(), i, dialect));
            }
            out.addAll(comments(s, dialect));
        }
        return out;
    }

    private static List<String> comments(SchemaModel.Table s, SqlDialect dialect) {
        List<String> out = new ArrayList<>();
        if (s.comment() != null && !s.comment().isEmpty()) {
            out.add("COMMENT ON TABLE " + q(dialect, s.name()) + " IS " + SqlLiteral.quote(s.comment(), dialect) + ";");
        }
        for (SchemaModel.Column c : s.columns()) {
            if (c.comment() != null && !c.comment().isEmpty()) {
                out.add(columnComment(s.name(), c, dialect));
            }
        }
        return out;
    }

    private static String columnComment(String table, SchemaModel.Column c, SqlDialect dialect) {
        return "COMMENT ON COLUMN " + q(dialect, table) + "." + q(dialect, c.name()) + " IS "
                + SqlLiteral.quote(c.comment() == null ? "" : c.comment(), dialect) + ";";
    }

    // ------------------------------------------------------------------ ALTER

    static List<String> alterTable(SchemaDiff.TableDiff t, SqlDialect dialect, boolean includeDrops) {
        List<String> out = new ArrayList<>();
        String table = q(dialect, t.table());

        // 先删索引，再改字段，最后加索引，避免索引引用的列不存在
        for (SchemaDiff.IndexChange ic : t.indexes()) {
            if (ic.type() == SchemaDiff.ChangeType.MODIFIED) {
                out.add(dropIndex(t.table(), ic.target(), dialect));
            } else if (ic.type() == SchemaDiff.ChangeType.REMOVED) {
                out.add(maybeComment(dropIndex(t.table(), ic.target(), dialect), includeDrops));
            }
        }
        if (t.pkChanged() && !t.target().primaryKey().isEmpty()) {
            out.add(dialect == SqlDialect.MYSQL
                    ? "ALTER TABLE " + table + " DROP PRIMARY KEY;"
                    : "-- 请先删除目标表 " + t.table() + " 原有的主键约束（约束名因库而异）");
        }

        for (SchemaDiff.ColumnChange cc : t.columns()) {
            switch (cc.type()) {
                case ADDED -> out.add(addColumn(table, cc, dialect));
                case MODIFIED -> out.addAll(modifyColumn(t.table(), cc, dialect));
                case REMOVED -> out.add(maybeComment("ALTER TABLE " + table + " DROP COLUMN " + q(dialect, cc.column()) + ";", includeDrops));
            }
        }

        if (t.pkChanged() && !t.source().primaryKey().isEmpty()) {
            out.add("ALTER TABLE " + table + " ADD PRIMARY KEY (" + cols(dialect, t.source().primaryKey()) + ");");
        }
        for (SchemaDiff.IndexChange ic : t.indexes()) {
            if (ic.type() != SchemaDiff.ChangeType.REMOVED) {
                out.add(createIndex(t.table(), ic.source(), dialect));
            }
        }
        if (t.commentChanged()) {
            String c = t.source().comment() == null ? "" : t.source().comment();
            out.add(dialect == SqlDialect.MYSQL
                    ? "ALTER TABLE " + table + " COMMENT = " + SqlLiteral.quote(c, dialect) + ";"
                    : "COMMENT ON TABLE " + table + " IS " + SqlLiteral.quote(c, dialect) + ";");
        }
        return out;
    }

    private static String addColumn(String table, SchemaDiff.ColumnChange cc, SqlDialect dialect) {
        String def = columnDefinition(cc.source(), dialect);
        return switch (dialect) {
            case MYSQL -> "ALTER TABLE " + table + " ADD COLUMN " + def
                    + (cc.afterColumn() == null ? " FIRST" : " AFTER " + q(dialect, cc.afterColumn())) + ";";
            case ORACLE -> "ALTER TABLE " + table + " ADD (" + def + ");";
            case POSTGRES -> "ALTER TABLE " + table + " ADD COLUMN " + def + ";";
        };
    }

    private static List<String> modifyColumn(String tableName, SchemaDiff.ColumnChange cc, SqlDialect dialect) {
        String table = q(dialect, tableName);
        SchemaModel.Column s = cc.source();
        SchemaModel.Column t = cc.target();
        String col = q(dialect, s.name());
        List<String> out = new ArrayList<>();
        if (dialect == SqlDialect.MYSQL) {
            out.add("ALTER TABLE " + table + " MODIFY COLUMN " + columnDefinition(s, dialect) + ";");
            return out;
        }
        boolean typeChanged = !SchemaModel.normType(s.type()).equals(SchemaModel.normType(t.type()));
        boolean nullChanged = s.nullable() != t.nullable();
        boolean defaultChanged = !java.util.Objects.equals(SchemaModel.blankToNull(s.defaultValue()), SchemaModel.blankToNull(t.defaultValue()));
        boolean commentChanged = !java.util.Objects.equals(SchemaModel.blankToNull(s.comment()), SchemaModel.blankToNull(t.comment()));
        if (dialect == SqlDialect.ORACLE) {
            if (typeChanged || nullChanged || defaultChanged) {
                StringBuilder sb = new StringBuilder("ALTER TABLE ").append(table).append(" MODIFY (").append(col);
                if (typeChanged) {
                    sb.append(' ').append(s.type());
                }
                if (defaultChanged) {
                    sb.append(" DEFAULT ").append(s.defaultValue() == null ? "NULL" : defaultLiteral(s, dialect));
                }
                if (nullChanged) {
                    sb.append(s.nullable() ? " NULL" : " NOT NULL");
                }
                out.add(sb.append(");").toString());
            }
        } else {
            if (typeChanged) {
                out.add("ALTER TABLE " + table + " ALTER COLUMN " + col + " TYPE " + s.type() + ";");
            }
            if (defaultChanged) {
                out.add(s.defaultValue() == null
                        ? "ALTER TABLE " + table + " ALTER COLUMN " + col + " DROP DEFAULT;"
                        : "ALTER TABLE " + table + " ALTER COLUMN " + col + " SET DEFAULT " + defaultLiteral(s, dialect) + ";");
            }
            if (nullChanged) {
                out.add("ALTER TABLE " + table + " ALTER COLUMN " + col + (s.nullable() ? " DROP NOT NULL;" : " SET NOT NULL;"));
            }
        }
        if (commentChanged) {
            out.add(columnComment(tableName, s, dialect));
        }
        if (out.isEmpty()) {
            out.add("-- 字段 " + s.name() + " 仅附加属性不同（" + String.join("；", cc.details()) + "），请人工确认");
        }
        return out;
    }

    static String columnDefinition(SchemaModel.Column c, SqlDialect dialect) {
        StringBuilder sb = new StringBuilder(q(dialect, c.name())).append(' ').append(c.type());
        String extra = SchemaModel.normExtra(c.extra());
        boolean autoInc = extra.contains("auto_increment");
        if (dialect == SqlDialect.ORACLE) {
            if (c.defaultValue() != null) {
                sb.append(" DEFAULT ").append(defaultLiteral(c, dialect));
            }
            if (!c.nullable()) {
                sb.append(" NOT NULL");
            }
            return sb.toString();
        }
        if (!c.nullable()) {
            sb.append(" NOT NULL");
        }
        if (c.defaultValue() != null) {
            sb.append(" DEFAULT ").append(defaultLiteral(c, dialect));
        } else if (c.nullable() && dialect == SqlDialect.MYSQL && !autoInc && !isLob(c.type())) {
            sb.append(" DEFAULT NULL");
        }
        if (dialect == SqlDialect.MYSQL) {
            String rawExtra = c.extra() == null ? "" : c.extra().replaceAll("(?i)DEFAULT_GENERATED", "").trim();
            if (!rawExtra.isEmpty() && !rawExtra.toUpperCase(Locale.ROOT).contains("GENERATED")) {
                sb.append(' ').append(rawExtra);
            }
            if (c.comment() != null && !c.comment().isEmpty()) {
                sb.append(" COMMENT ").append(SqlLiteral.quote(c.comment(), dialect));
            }
        }
        return sb.toString();
    }

    private static boolean isLob(String type) {
        String t = type == null ? "" : type.toLowerCase(Locale.ROOT);
        return t.contains("text") || t.contains("blob") || t.equals("json") || t.startsWith("geometry");
    }

    static String defaultLiteral(SchemaModel.Column c, SqlDialect dialect) {
        String v = c.defaultValue().trim();
        if (NUMERIC_TYPE.matcher(c.type().trim()).matches() && v.matches("-?\\d+(\\.\\d+)?")) {
            return v;
        }
        if (FUNCTION_DEFAULT.matcher(v).matches()) {
            return v;
        }
        if (v.startsWith("(") || v.startsWith("'") || v.contains("::")) {
            // 已经是表达式或带引号 / 带类型转换的字面量（PostgreSQL 元数据常见）
            return v;
        }
        if (dialect == SqlDialect.MYSQL && SchemaModel.normExtra(c.extra()).isEmpty()
                && c.extra() != null && c.extra().toUpperCase(Locale.ROOT).contains("DEFAULT_GENERATED")) {
            return "(" + v + ")";
        }
        return SqlLiteral.quote(v, dialect);
    }

    private static String createIndex(String table, SchemaModel.Index i, SqlDialect dialect) {
        if (dialect == SqlDialect.MYSQL) {
            return "ALTER TABLE " + q(dialect, table) + " ADD " + (i.unique() ? "UNIQUE INDEX " : "INDEX ")
                    + q(dialect, i.name()) + " (" + cols(dialect, i.columns()) + ");";
        }
        return "CREATE " + (i.unique() ? "UNIQUE INDEX " : "INDEX ") + q(dialect, i.name()) + " ON "
                + q(dialect, table) + " (" + cols(dialect, i.columns()) + ");";
    }

    private static String dropIndex(String table, SchemaModel.Index i, SqlDialect dialect) {
        if (dialect == SqlDialect.MYSQL) {
            return "ALTER TABLE " + q(dialect, table) + " DROP INDEX " + q(dialect, i.name()) + ";";
        }
        return "DROP INDEX " + q(dialect, i.name()) + ";";
    }

    private static String maybeComment(String stmt, boolean includeDrops) {
        return includeDrops ? stmt : "-- [需确认后执行] " + stmt;
    }

    private static String cols(SqlDialect dialect, List<String> cols) {
        return String.join(", ", cols.stream().map(c -> q(dialect, c)).toList());
    }

    private static String q(SqlDialect dialect, String name) {
        return dialect.quoteIdentifier(name);
    }
}
