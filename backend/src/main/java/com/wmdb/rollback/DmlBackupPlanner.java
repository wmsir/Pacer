package com.wmdb.rollback;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLJoinTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.wmdb.service.SqlQueryService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 判断一条 SQL 能否在执行前做快照，并给出抓取受影响行的查询。
 * <p>
 * 支持单表 UPDATE / DELETE、带 ORDER BY / LIMIT 的 UPDATE / DELETE、WHERE 子查询（IN / EXISTS / 标量子查询）、
 * 单目标表的多表 JOIN UPDATE / DELETE（如 {@code UPDATE t1 JOIN t2 ... SET t1.c = ...}、
 * {@code DELETE t1 FROM t1 JOIN t2 ...} 以及 PostgreSQL {@code UPDATE t1 SET ... FROM t2} /
 * {@code DELETE FROM t1 USING t2}）；同时修改多张目标表或无法解析的语句返回 {@link Result#skip(String)}，
 * 由调用方在回滚脚本里注明原因，不影响原语句执行。
 * </p>
 */
public final class DmlBackupPlanner {

    private DmlBackupPlanner() {
    }

    public record Result(DmlBackupPlan plan, String skipReason) {
        static Result ok(DmlBackupPlan plan) {
            return new Result(plan, null);
        }

        static Result skip(String reason) {
            return new Result(null, reason);
        }

        /** 不是 UPDATE / DELETE，回滚脚本里不需要提到它 */
        static Result notDml() {
            return new Result(null, null);
        }

        public boolean isDml() {
            return plan != null || skipReason != null;
        }
    }

    public static Result plan(String sql, String dbType) {
        if (sql == null || sql.isBlank()) {
            return Result.notDml();
        }
        String stripped = SqlQueryService.stripLeadingComments(sql.trim());
        String head = stripped.length() > 10 ? stripped.substring(0, 10).toUpperCase(Locale.ROOT) : stripped.toUpperCase(Locale.ROOT);
        boolean looksDml = head.startsWith("UPDATE") || head.startsWith("DELETE");
        if (!looksDml) {
            return Result.notDml();
        }
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> statements;
        try {
            statements = SQLUtils.parseStatements(stripped, druidType);
        } catch (Exception e) {
            return Result.skip("语句无法解析");
        }
        if (statements.size() != 1) {
            return Result.skip("一次只能处理一条语句");
        }
        SQLStatement stmt = statements.get(0);
        if (stmt instanceof SQLUpdateStatement update) {
            return planUpdate(update, druidType);
        }
        if (stmt instanceof SQLDeleteStatement delete) {
            return planDelete(delete, druidType);
        }
        return Result.notDml();
    }

    private static Result planUpdate(SQLUpdateStatement update, DbType druidType) {
        SQLOrderBy orderBy = update.getOrderBy();
        SQLLimit limit = (update instanceof MySqlUpdateStatement my) ? my.getLimit() : null;

        // 1. PostgreSQL / ANSI 风格：UPDATE target SET ... FROM other_table WHERE ...
        if (update.getFrom() != null) {
            SQLExprTableSource target = singleTable(update.getTableSource());
            if (target == null) {
                return Result.skip("多目标表或子查询 UPDATE 暂不支持自动备份");
            }
            List<String> setColumns = extractSetColumnsForSingleTarget(update.getItems(), target);
            if (setColumns == null) {
                return Result.skip("SET 子句中有无法识别或跨表的列");
            }
            if (setColumns.isEmpty()) {
                return Result.skip("UPDATE 没有 SET 列");
            }
            String tableExpr = SQLUtils.toSQLString(target.getExpr(), druidType);
            String qualifier = resolveQualifier(target, tableExpr);
            String targetSourceSql = toSingleLineSql(target, druidType);
            String fromSql = toSingleLineSql(update.getFrom(), druidType);
            String select = buildComplexSelect(
                    "DISTINCT " + qualifier + ".*",
                    targetSourceSql + ", " + fromSql,
                    update.getWhere(), orderBy, limit, druidType);
            return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.UPDATE, tableExpr,
                    unquote(target.getSchema()), unquote(target.getTableName()), setColumns, select));
        }

        // 2. 单表 UPDATE（支持 WHERE 子查询、表别名、ORDER BY、LIMIT）
        SQLExprTableSource single = singleTable(update.getTableSource());
        if (single != null) {
            List<String> setColumns = extractSetColumnsForSingleTarget(update.getItems(), single);
            if (setColumns == null) {
                return Result.skip("SET 子句中有无法识别的列");
            }
            if (setColumns.isEmpty()) {
                return Result.skip("UPDATE 没有 SET 列");
            }
            String tableExpr = SQLUtils.toSQLString(single.getExpr(), druidType);
            boolean hasAlias = single.getAlias() != null && !single.getAlias().isBlank();
            String projection = hasAlias ? (single.getAlias().trim() + ".*") : "*";
            String fromClause = hasAlias ? toSingleLineSql(single, druidType) : tableExpr;
            String select = buildComplexSelect(projection, fromClause, update.getWhere(), orderBy, limit, druidType);
            return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.UPDATE, tableExpr,
                    unquote(single.getSchema()), unquote(single.getTableName()), setColumns, select));
        }

        // 3. 多表 JOIN UPDATE（MySQL: UPDATE t1 JOIN t2 ON ... SET t1.c = ...）
        if (update.getTableSource() instanceof SQLJoinTableSource joinSource) {
            List<SQLExprTableSource> tables = new ArrayList<>();
            collectBaseTables(joinSource, tables);
            if (tables.isEmpty()) {
                return Result.skip("子查询表源 UPDATE 暂不支持自动备份");
            }
            Map<String, SQLExprTableSource> lookup = buildTableLookup(tables);
            Set<SQLExprTableSource> modifiedTargets = new LinkedHashSet<>();
            List<String> setColumns = new ArrayList<>();
            for (SQLUpdateSetItem item : update.getItems()) {
                SQLExpr colExpr = item.getColumn();
                if (colExpr instanceof SQLPropertyExpr prop) {
                    String owner = unquote(prop.getOwnernName());
                    String col = unquote(prop.getName());
                    if (owner == null || owner.isBlank() || col == null || col.isBlank()) {
                        return Result.skip("SET 子句中有无法识别的列");
                    }
                    SQLExprTableSource resolved = lookup.get(owner.toLowerCase(Locale.ROOT));
                    if (resolved == null) {
                        return Result.skip("SET 子句引用了未知表别名：" + owner);
                    }
                    modifiedTargets.add(resolved);
                    setColumns.add(col);
                } else if (colExpr instanceof SQLIdentifierExpr id) {
                    String col = unquote(id.getName());
                    if (col == null || col.isBlank()) {
                        return Result.skip("SET 子句中有无法识别的列");
                    }
                    if (tables.size() == 1) {
                        modifiedTargets.add(tables.get(0));
                        setColumns.add(col);
                    } else if (modifiedTargets.size() == 1) {
                        setColumns.add(col);
                    } else {
                        modifiedTargets.add(tables.get(0));
                        setColumns.add(col);
                    }
                } else {
                    return Result.skip("SET 子句中有无法识别的列");
                }
            }
            if (setColumns.isEmpty()) {
                return Result.skip("UPDATE 没有 SET 列");
            }
            if (modifiedTargets.size() != 1) {
                return Result.skip("同时修改多张表的 UPDATE 暂不支持自动备份");
            }
            SQLExprTableSource target = modifiedTargets.iterator().next();
            String tableExpr = SQLUtils.toSQLString(target.getExpr(), druidType);
            String qualifier = resolveQualifier(target, tableExpr);
            String fromClause = toSingleLineSql(joinSource, druidType);
            String select = buildComplexSelect(
                    "DISTINCT " + qualifier + ".*",
                    fromClause,
                    update.getWhere(), orderBy, limit, druidType);
            return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.UPDATE, tableExpr,
                    unquote(target.getSchema()), unquote(target.getTableName()), setColumns, select));
        }

        return Result.skip("子查询表源 UPDATE 暂不支持自动备份");
    }

    private static Result planDelete(SQLDeleteStatement delete, DbType druidType) {
        SQLOrderBy orderBy = (delete instanceof MySqlDeleteStatement my) ? my.getOrderBy() : null;
        SQLLimit limit = (delete instanceof MySqlDeleteStatement my) ? my.getLimit() : null;
        SQLTableSource fromSource = delete.getFrom();
        SQLTableSource usingSource = delete.getUsing();

        // 1. 多表 JOIN DELETE：DELETE t1 FROM t1 JOIN t2 ... 或 DELETE FROM t1 USING ...
        if (fromSource != null || usingSource != null) {
            SQLExprTableSource targetRef = singleTable(delete.getTableSource());
            if (targetRef == null) {
                return Result.skip("同时删除多张表或子查询表源的 DELETE 暂不支持自动备份");
            }
            SQLTableSource joinOrExtraSource = fromSource != null ? fromSource : usingSource;
            List<SQLExprTableSource> sourceTables = new ArrayList<>();
            collectBaseTables(joinOrExtraSource, sourceTables);

            SQLExprTableSource matchedTarget = matchTargetInSources(targetRef, sourceTables);
            SQLExprTableSource realTarget = matchedTarget != null ? matchedTarget : targetRef;
            String tableExpr = SQLUtils.toSQLString(realTarget.getExpr(), druidType);
            String qualifier = resolveQualifier(realTarget, tableExpr);

            String fromClause;
            if (fromSource != null || matchedTarget != null) {
                // MySQL 风格：DELETE t1 FROM t1 JOIN t2 ... 或 DELETE FROM t1 USING t1 JOIN t2 ...
                fromClause = toSingleLineSql(joinOrExtraSource, druidType);
            } else {
                // PostgreSQL 风格：DELETE FROM t1 USING t2 WHERE t1.id = t2.t1_id
                fromClause = toSingleLineSql(targetRef, druidType) + ", " + toSingleLineSql(joinOrExtraSource, druidType);
            }

            String select = buildComplexSelect(
                    "DISTINCT " + qualifier + ".*",
                    fromClause,
                    delete.getWhere(), orderBy, limit, druidType);
            return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.DELETE, tableExpr,
                    unquote(realTarget.getSchema()), unquote(realTarget.getTableName()), List.of(), select));
        }

        // 2. 单表 DELETE（支持 WHERE 子查询、表别名、ORDER BY、LIMIT）
        SQLExprTableSource table = singleTable(delete.getTableSource());
        if (table == null) {
            return Result.skip("多表或子查询 DELETE 暂不支持自动备份");
        }
        String tableExpr = SQLUtils.toSQLString(table.getExpr(), druidType);
        boolean hasAlias = table.getAlias() != null && !table.getAlias().isBlank();
        String projection = hasAlias ? (table.getAlias().trim() + ".*") : "*";
        String fromClause = hasAlias ? toSingleLineSql(table, druidType) : tableExpr;
        String select = buildComplexSelect(projection, fromClause, delete.getWhere(), orderBy, limit, druidType);
        return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.DELETE, tableExpr,
                unquote(table.getSchema()), unquote(table.getTableName()), List.of(), select));
    }

    private static List<String> extractSetColumnsForSingleTarget(List<SQLUpdateSetItem> items, SQLExprTableSource target) {
        List<String> setColumns = new ArrayList<>();
        String targetAlias = target.getAlias() != null ? unquote(target.getAlias()) : null;
        String targetName = unquote(target.getTableName());
        for (SQLUpdateSetItem item : items) {
            SQLExpr colExpr = item.getColumn();
            if (colExpr instanceof SQLPropertyExpr prop) {
                String owner = unquote(prop.getOwnernName());
                if (owner != null && !owner.isBlank()
                        && !owner.equalsIgnoreCase(targetAlias)
                        && !owner.equalsIgnoreCase(targetName)) {
                    return null;
                }
                String col = unquote(prop.getName());
                if (col == null || col.isBlank()) {
                    return null;
                }
                setColumns.add(col);
            } else {
                String col = columnName(colExpr);
                if (col == null || col.isBlank()) {
                    return null;
                }
                setColumns.add(col);
            }
        }
        return setColumns;
    }

    private static void collectBaseTables(SQLTableSource source, List<SQLExprTableSource> out) {
        if (source == null) {
            return;
        }
        if (source instanceof SQLExprTableSource ts && singleTable(ts) != null) {
            out.add(ts);
        } else if (source instanceof SQLJoinTableSource join) {
            collectBaseTables(join.getLeft(), out);
            collectBaseTables(join.getRight(), out);
        }
    }

    private static Map<String, SQLExprTableSource> buildTableLookup(List<SQLExprTableSource> tables) {
        Map<String, SQLExprTableSource> map = new LinkedHashMap<>();
        for (SQLExprTableSource ts : tables) {
            String tblName = unquote(ts.getTableName());
            if (tblName != null && !tblName.isBlank()) {
                map.putIfAbsent(tblName.toLowerCase(Locale.ROOT), ts);
            }
            if (ts.getAlias() != null && !ts.getAlias().isBlank()) {
                String alias = unquote(ts.getAlias());
                if (alias != null && !alias.isBlank()) {
                    map.put(alias.toLowerCase(Locale.ROOT), ts);
                }
            }
        }
        return map;
    }

    private static SQLExprTableSource matchTargetInSources(SQLExprTableSource targetRef, List<SQLExprTableSource> sources) {
        if (targetRef == null || sources == null || sources.isEmpty()) {
            return null;
        }
        String refName = unquote(targetRef.getTableName());
        String refAlias = targetRef.getAlias() != null ? unquote(targetRef.getAlias()) : null;
        for (SQLExprTableSource src : sources) {
            String srcAlias = src.getAlias() != null ? unquote(src.getAlias()) : null;
            String srcName = unquote(src.getTableName());
            if (refName != null && srcAlias != null && refName.equalsIgnoreCase(srcAlias)) {
                return src;
            }
            if (refAlias != null && srcAlias != null && refAlias.equalsIgnoreCase(srcAlias)) {
                return src;
            }
            if (refName != null && srcName != null && refName.equalsIgnoreCase(srcName)) {
                return src;
            }
        }
        return null;
    }

    private static String resolveQualifier(SQLExprTableSource table, String fallbackTableExpr) {
        if (table.getAlias() != null && !table.getAlias().isBlank()) {
            return table.getAlias().trim();
        }
        return fallbackTableExpr;
    }

    private static SQLExprTableSource singleTable(SQLTableSource source) {
        if (source instanceof SQLExprTableSource ts && ts.getExpr() != null
                && (ts.getExpr() instanceof SQLIdentifierExpr || ts.getExpr() instanceof SQLPropertyExpr)) {
            return ts;
        }
        return null;
    }

    private static String buildComplexSelect(String projection,
                                             String fromClause,
                                             SQLExpr where,
                                             SQLOrderBy orderBy,
                                             SQLLimit limit,
                                             DbType druidType) {
        StringBuilder sb = new StringBuilder("SELECT ").append(projection).append(" FROM ").append(fromClause);
        if (where != null) {
            sb.append(" WHERE ").append(toSingleLineSql(where, druidType));
        }
        if (orderBy != null && orderBy.getItems() != null && !orderBy.getItems().isEmpty()) {
            sb.append(' ').append(toSingleLineSql(orderBy, druidType));
        }
        if (limit != null) {
            sb.append(' ').append(toSingleLineSql(limit, druidType));
        }
        return sb.toString();
    }

    private static String toSingleLineSql(com.alibaba.druid.sql.ast.SQLObject node, DbType druidType) {
        return SQLUtils.toSQLString(node, druidType).replaceAll("\\s+", " ").trim();
    }

    private static String columnName(SQLExpr expr) {
        if (expr instanceof SQLIdentifierExpr id) {
            return unquote(id.getName());
        }
        if (expr instanceof SQLPropertyExpr prop) {
            return unquote(prop.getName());
        }
        return null;
    }

    static String unquote(String name) {
        if (name == null) {
            return null;
        }
        String n = name.trim();
        if (n.length() >= 2) {
            char f = n.charAt(0);
            char l = n.charAt(n.length() - 1);
            if ((f == '`' && l == '`') || (f == '"' && l == '"') || (f == '[' && l == ']')) {
                return n.substring(1, n.length() - 1);
            }
        }
        return n;
    }
}
