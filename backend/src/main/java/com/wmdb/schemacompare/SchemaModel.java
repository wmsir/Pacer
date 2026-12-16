package com.wmdb.schemacompare;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 表结构对比用到的结构模型（与具体数据库无关）。
 */
public final class SchemaModel {

    private SchemaModel() {
    }

    public record Column(String name, String type, boolean nullable, String defaultValue,
                         String extra, String comment) {

        /** 类型 + 可空 + 默认值 + 附加属性 + 注释，有任何一项不同就算字段被修改 */
        public boolean sameDefinition(Column o) {
            return normType(type).equals(normType(o.type))
                    && nullable == o.nullable
                    && Objects.equals(blankToNull(defaultValue), blankToNull(o.defaultValue))
                    && normExtra(extra).equals(normExtra(o.extra))
                    && Objects.equals(blankToNull(comment), blankToNull(o.comment));
        }

        /** 只比较会影响 DDL 的差异说明，供界面展示 */
        public List<String> describeDifferences(Column target) {
            List<String> d = new ArrayList<>();
            if (!normType(type).equals(normType(target.type))) {
                d.add("类型 " + target.type + " → " + type);
            }
            if (nullable != target.nullable) {
                d.add(nullable ? "改为允许 NULL" : "改为 NOT NULL");
            }
            if (!Objects.equals(blankToNull(defaultValue), blankToNull(target.defaultValue))) {
                d.add("默认值 " + show(target.defaultValue) + " → " + show(defaultValue));
            }
            if (!normExtra(extra).equals(normExtra(target.extra))) {
                d.add("属性 " + show(target.extra) + " → " + show(extra));
            }
            if (!Objects.equals(blankToNull(comment), blankToNull(target.comment))) {
                d.add("注释变更");
            }
            return d;
        }
    }

    public record Index(String name, boolean unique, List<String> columns) {
        public boolean sameDefinition(Index o) {
            return unique == o.unique && lower(columns).equals(lower(o.columns));
        }
    }

    public record Table(String name, List<Column> columns, List<String> primaryKey,
                        List<Index> indexes, String comment, String createDdl) {

        public Column column(String n) {
            for (Column c : columns) {
                if (c.name().equalsIgnoreCase(n)) {
                    return c;
                }
            }
            return null;
        }

        public Index index(String n) {
            for (Index i : indexes) {
                if (i.name().equalsIgnoreCase(n)) {
                    return i;
                }
            }
            return null;
        }
    }

    static String normType(String t) {
        if (t == null) {
            return "";
        }
        // MySQL 8.0.19+ 不再显示整数显示宽度，int(11) 与 int 视为相同
        String s = t.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        s = s.replaceAll("^(tinyint|smallint|mediumint|int|integer|bigint)\\(\\d+\\)", "$1");
        return s;
    }

    static String normExtra(String e) {
        if (e == null) {
            return "";
        }
        return e.replaceAll("(?i)DEFAULT_GENERATED", "").trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }

    static String blankToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static String show(String s) {
        return s == null || s.isEmpty() ? "无" : s;
    }

    static List<String> lower(List<String> l) {
        return l.stream().map(x -> x.toLowerCase(Locale.ROOT)).toList();
    }
}
