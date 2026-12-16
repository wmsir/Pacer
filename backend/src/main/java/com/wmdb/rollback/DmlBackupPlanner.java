package com.wmdb.rollback;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateSetItem;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import com.wmdb.service.SqlQueryService;

import java.util.ArrayList;
import java.util.List;

/**
 * 判断一条 SQL 能否在执行前做快照，并给出抓取受影响行的查询。
 * <p>
 * 只处理单表、无 LIMIT / ORDER BY / 子查询表源的 UPDATE 和 DELETE；其它语句返回 {@link Result#skip(String)}，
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
        String head = stripped.length() > 10 ? stripped.substring(0, 10).toUpperCase() : stripped.toUpperCase();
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
        if (update instanceof MySqlUpdateStatement my && (my.getLimit() != null || my.getOrderBy() != null)) {
            return Result.skip("带 ORDER BY / LIMIT 的 UPDATE 暂不支持自动备份");
        }
        if (update.getFrom() != null) {
            return Result.skip("多表 UPDATE 暂不支持自动备份");
        }
        SQLExprTableSource table = singleTable(update.getTableSource());
        if (table == null) {
            return Result.skip("多表或子查询 UPDATE 暂不支持自动备份");
        }
        List<String> setColumns = new ArrayList<>();
        for (SQLUpdateSetItem item : update.getItems()) {
            String col = columnName(item.getColumn());
            if (col == null) {
                return Result.skip("SET 子句中有无法识别的列");
            }
            setColumns.add(col);
        }
        if (setColumns.isEmpty()) {
            return Result.skip("UPDATE 没有 SET 列");
        }
        String tableExpr = SQLUtils.toSQLString(table.getExpr(), druidType);
        String select = buildSelect(tableExpr, update.getWhere(), druidType);
        return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.UPDATE, tableExpr,
                unquote(table.getSchema()), unquote(table.getTableName()), setColumns, select));
    }

    private static Result planDelete(SQLDeleteStatement delete, DbType druidType) {
        if (delete instanceof MySqlDeleteStatement my
                && (my.getLimit() != null || my.getOrderBy() != null || my.getFrom() != null || my.getUsing() != null)) {
            return Result.skip("多表或带 ORDER BY / LIMIT 的 DELETE 暂不支持自动备份");
        }
        SQLExprTableSource table = singleTable(delete.getTableSource());
        if (table == null) {
            return Result.skip("多表或子查询 DELETE 暂不支持自动备份");
        }
        String tableExpr = SQLUtils.toSQLString(table.getExpr(), druidType);
        String select = buildSelect(tableExpr, delete.getWhere(), druidType);
        return Result.ok(new DmlBackupPlan(DmlBackupPlan.Kind.DELETE, tableExpr,
                unquote(table.getSchema()), unquote(table.getTableName()), List.of(), select));
    }

    private static SQLExprTableSource singleTable(SQLTableSource source) {
        if (source instanceof SQLExprTableSource ts && ts.getExpr() != null
                && (ts.getExpr() instanceof SQLIdentifierExpr || ts.getExpr() instanceof SQLPropertyExpr)) {
            return ts;
        }
        return null;
    }

    private static String buildSelect(String tableExpr, SQLExpr where, DbType druidType) {
        StringBuilder sb = new StringBuilder("SELECT * FROM ").append(tableExpr);
        if (where != null) {
            sb.append(" WHERE ").append(SQLUtils.toSQLString(where, druidType));
        }
        return sb.toString();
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
