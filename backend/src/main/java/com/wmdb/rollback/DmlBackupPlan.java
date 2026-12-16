package com.wmdb.rollback;

import java.util.List;

/**
 * 一条 UPDATE / DELETE 语句的执行前快照计划。
 *
 * @param kind          UPDATE 或 DELETE
 * @param tableExpr     原语句中的表名写法（含库名前缀时原样保留），用于拼回滚语句
 * @param schema        表名中的库 / 模式前缀，没有则为 null
 * @param tableName     不含前缀、去掉引号的表名，用于查主键
 * @param setColumns    UPDATE 修改的列（去掉引号），DELETE 为空
 * @param selectSql     执行前抓取受影响行的查询（不含 FOR UPDATE）
 */
public record DmlBackupPlan(Kind kind,
                            String tableExpr,
                            String schema,
                            String tableName,
                            List<String> setColumns,
                            String selectSql) {

    public enum Kind { UPDATE, DELETE }
}
