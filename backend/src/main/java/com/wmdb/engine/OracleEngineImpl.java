package com.wmdb.engine;

import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Oracle 引擎插件实现类
 */
@Component
public class OracleEngineImpl implements DbEnginePlugin {

    @Override
    public void preCheck(String script) {
        com.alibaba.druid.DbType dbType = com.alibaba.druid.DbType.oracle;
        List<SQLStatement> statements = SQLUtils.parseStatements(script, dbType);

        for (SQLStatement stmt : statements) {
            if (stmt instanceof SQLUpdateStatement updateStmt) {
                if (updateStmt.getWhere() == null) {
                    throw new BusinessException("A0400", "SQL 审核未通过（Oracle）：严禁执行无 WHERE 条件的 UPDATE 语句（建议：请补充主键或索引过滤条件）");
                }
            } else if (stmt instanceof SQLDeleteStatement deleteStmt) {
                if (deleteStmt.getWhere() == null) {
                    throw new BusinessException("A0400", "SQL 审核未通过（Oracle）：严禁执行无 WHERE 条件的 DELETE 语句（建议：请补充明确的 WHERE 条件）");
                }
            } else if (stmt instanceof SQLSelectStatement) {
                String stmtString = SQLUtils.toSQLString(stmt, dbType).toUpperCase();
                if (stmtString.contains("SELECT *")) {
                    throw new BusinessException("A0400", "SQL 审核未通过（Oracle）：禁止使用 SELECT *（建议：请显式列出所需查询字段）");
                }
            }
        }
    }

    @Override
    public void execute(DbInstance instance, String script) {
        // Implementation for execution handled centrally via dynamic-datasource
        System.out.println("Executing Oracle script on instance: " + instance.getName());
    }
}
