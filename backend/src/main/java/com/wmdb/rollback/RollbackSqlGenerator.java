package com.wmdb.rollback;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 根据执行前快照生成回滚语句。
 * <ul>
 *     <li>DELETE：把删掉的行用 INSERT 写回；</li>
 *     <li>UPDATE：按主键（或唯一键）把被修改的列改回原值。没有主键、或 SET 改了主键列时无法定位原行，不生成。</li>
 * </ul>
 */
public final class RollbackSqlGenerator {

    private RollbackSqlGenerator() {
    }

    public record Output(List<String> statements, String skipReason) {
    }

    public static Output generate(DmlBackupPlan plan, SqlDialect dialect, List<String> columns,
                                  List<String> keyColumns, List<List<Object>> rows) {
        List<String> out = new ArrayList<>();
        if (rows.isEmpty()) {
            return new Output(out, null);
        }
        if (plan.kind() == DmlBackupPlan.Kind.DELETE) {
            String colList = String.join(", ", columns.stream().map(dialect::quoteIdentifier).toList());
            for (List<Object> row : rows) {
                StringBuilder sb = new StringBuilder("INSERT INTO ").append(plan.tableExpr())
                        .append(" (").append(colList).append(") VALUES (");
                for (int i = 0; i < row.size(); i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(SqlLiteral.of(row.get(i), dialect));
                }
                out.add(sb.append(");").toString());
            }
            return new Output(out, null);
        }

        // UPDATE
        if (keyColumns == null || keyColumns.isEmpty()) {
            return new Output(out, "表没有主键或唯一键，无法定位原行");
        }
        List<Integer> keyIdx = indexesOf(columns, keyColumns);
        if (keyIdx == null) {
            return new Output(out, "查询结果中缺少主键列");
        }
        for (String set : plan.setColumns()) {
            for (String key : keyColumns) {
                if (key.equalsIgnoreCase(set)) {
                    return new Output(out, "语句修改了主键列 " + set + "，无法定位原行");
                }
            }
        }
        List<Integer> setIdx = indexesOf(columns, plan.setColumns());
        if (setIdx == null) {
            return new Output(out, "查询结果中缺少被修改的列");
        }
        for (List<Object> row : rows) {
            StringBuilder sb = new StringBuilder("UPDATE ").append(plan.tableExpr()).append(" SET ");
            for (int i = 0; i < setIdx.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                int c = setIdx.get(i);
                sb.append(dialect.quoteIdentifier(columns.get(c))).append(" = ").append(SqlLiteral.of(row.get(c), dialect));
            }
            sb.append(" WHERE ");
            for (int i = 0; i < keyIdx.size(); i++) {
                if (i > 0) {
                    sb.append(" AND ");
                }
                int c = keyIdx.get(i);
                Object v = row.get(c);
                if (v == null) {
                    return new Output(List.of(), "键列 " + columns.get(c) + " 存在空值，无法唯一定位原行");
                }
                sb.append(dialect.quoteIdentifier(columns.get(c))).append(" = ").append(SqlLiteral.of(v, dialect));
            }
            out.add(sb.append(";").toString());
        }
        return new Output(out, null);
    }

    /** 按名字（忽略大小写）找列下标，任意一列找不到返回 null */
    static List<Integer> indexesOf(List<String> columns, List<String> wanted) {
        List<Integer> idx = new ArrayList<>();
        for (String w : wanted) {
            int found = -1;
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).toLowerCase(Locale.ROOT).equals(w.toLowerCase(Locale.ROOT))) {
                    found = i;
                    break;
                }
            }
            if (found < 0) {
                return null;
            }
            idx.add(found);
        }
        return idx;
    }
}
