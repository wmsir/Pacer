package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.ast.statement.SQLTableSource;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlDeleteStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlUpdateStatement;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 基于单数值主键的真实分批 DML 执行器（B19）
 * <p>
 * 1. 对具备单整型主键（INT/BIGINT/MEDIUMINT/SMALLINT/TINYINT/NUMBER）且带 WHERE 的单表 UPDATE/DELETE，
 *    自动按主键游标每次最多处理 batchSize 行（Keyset 分页：ORDER BY pk ASC LIMIT batchSize），每批之间休眠 intervalMs；
 * 2. 对无法按单数值主键拆批的语句（DDL、INSERT、复合主键、非数值主键、多表 JOIN 等），返回 chunked=false，
 *    由调用方明确以单语句顺序执行并在执行摘要中如实标注，彻底消除“文案写每批 N 行但实际一次全量执行”的问题。
 * </p>
 */
@Slf4j
public final class CanaryBatchExecutor {

    private static final Set<Integer> INTEGER_SQL_TYPES = Set.of(
            Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.NUMERIC, Types.DECIMAL
    );

    private CanaryBatchExecutor() {
    }

    /**
     * 解析可按单主键拆批的 DML 目标结构；不可拆批时返回 null。
     */
    public static ChunkableDml analyzeChunkableDml(String sql, String dbType) {
        if (sql == null || sql.isBlank()) return null;
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(sql, druidType);
        } catch (Exception e) {
            return null;
        }
        if (stmts == null || stmts.size() != 1) return null;
        SQLStatement stmt = stmts.get(0);

        if (stmt instanceof SQLUpdateStatement upd) {
            if (upd.getWhere() == null) return null;
            if (upd instanceof MySqlUpdateStatement myUpd && myUpd.getLimit() != null) return null;
            SQLTableSource ts = upd.getTableSource();
            if (!(ts instanceof SQLExprTableSource ets)) return null;
            String tableName = stripQuotes(ets.getTableName());
            String schemaName = stripQuotes(ets.getSchema());
            String alias = stripQuotes(ets.getAlias());
            if (tableName == null || tableName.isBlank()) return null;
            String whereSql = SQLUtils.toSQLString(upd.getWhere(), druidType);
            String fullSql = SQLUtils.toSQLString(upd, druidType);
            return ChunkableDml.builder()
                    .kind("UPDATE")
                    .schemaName(schemaName)
                    .tableName(tableName)
                    .tableAlias(alias)
                    .whereSql(whereSql)
                    .originalSql(fullSql)
                    .dbType(dbType)
                    .build();
        }
        if (stmt instanceof SQLDeleteStatement del) {
            if (del.getWhere() == null) return null;
            if (del instanceof MySqlDeleteStatement myDel && myDel.getLimit() != null) return null;
            SQLTableSource ts = del.getTableSource();
            if (!(ts instanceof SQLExprTableSource ets)) return null;
            String tableName = stripQuotes(ets.getTableName());
            String schemaName = stripQuotes(ets.getSchema());
            String alias = stripQuotes(ets.getAlias());
            if (tableName == null || tableName.isBlank()) return null;
            String whereSql = SQLUtils.toSQLString(del.getWhere(), druidType);
            String fullSql = SQLUtils.toSQLString(del, druidType);
            return ChunkableDml.builder()
                    .kind("DELETE")
                    .schemaName(schemaName)
                    .tableName(tableName)
                    .tableAlias(alias)
                    .whereSql(whereSql)
                    .originalSql(fullSql)
                    .dbType(dbType)
                    .build();
        }
        return null;
    }

    /**
     * 尝试按单整型主键拆批执行；若目标表不满足单数值主键条件，返回 chunked=false（不执行任何修改，交由外层普通执行）。
     */
    public static BatchExecOutcome tryExecuteChunked(Connection conn,
                                                     String targetSchema,
                                                     String sql,
                                                     String dbType,
                                                     int batchSize,
                                                     int intervalMs,
                                                     int stmtTimeoutSec,
                                                     BooleanSupplier cancelRequested,
                                                     Consumer<Statement> activeStmtConsumer) throws Exception {
        if (batchSize <= 0) {
            return BatchExecOutcome.notChunked("未开启分批大小");
        }
        ChunkableDml dml = analyzeChunkableDml(sql, dbType);
        if (dml == null) {
            return BatchExecOutcome.notChunked("非单表带 WHERE 的 UPDATE/DELETE 语句，不支持按主键拆批");
        }
        String effectiveSchema = (dml.getSchemaName() != null && !dml.getSchemaName().isBlank())
                ? dml.getSchemaName()
                : targetSchema;

        String pkColumn = findSingleIntegerPrimaryKey(conn, effectiveSchema, dml.getTableName());
        if (pkColumn == null) {
            return BatchExecOutcome.notChunked("目标表【" + dml.getTableName() + "】无单一数值主键，回退单语句顺序执行");
        }

        String qTable = quoteTable(effectiveSchema, dml.getTableName(), dbType);
        String qPk = quoteIdent(pkColumn, dbType);
        String qualifiedPk = (dml.getTableAlias() != null && !dml.getTableAlias().isBlank())
                ? (quoteIdent(dml.getTableAlias(), dbType) + "." + qPk)
                : qPk;
        String aliasClause = (dml.getTableAlias() != null && !dml.getTableAlias().isBlank())
                ? (" " + quoteIdent(dml.getTableAlias(), dbType))
                : "";

        long totalAffected = 0L;
        int chunkCount = 0;
        Long lastCursorPk = null;

        while (true) {
            if (cancelRequested != null && cancelRequested.getAsBoolean()) {
                throw new InterruptedException("分批执行已被管理员手动取消（已完成 " + chunkCount + " 批，共影响 " + totalAffected + " 行）");
            }

            // 1. Keyset 采样本批次最多 batchSize 条主键值（严格按主键升序）
            String cursorCond = (lastCursorPk == null)
                    ? ""
                    : (" AND " + qualifiedPk + " > " + lastCursorPk);
            String selectPksSql = buildKeysetPkQuery(qTable, aliasClause, qualifiedPk, dml.getWhereSql(), cursorCond, batchSize, dbType);

            List<Long> chunkPks = new ArrayList<>(Math.min(batchSize, 1024));
            try (Statement pkStmt = conn.createStatement()) {
                if (activeStmtConsumer != null) activeStmtConsumer.accept(pkStmt);
                if (stmtTimeoutSec > 0) pkStmt.setQueryTimeout(stmtTimeoutSec);
                try (ResultSet rs = pkStmt.executeQuery(selectPksSql)) {
                    while (rs.next()) {
                        chunkPks.add(rs.getLong(1));
                    }
                } finally {
                    if (activeStmtConsumer != null) activeStmtConsumer.accept(null);
                }
            }

            if (chunkPks.isEmpty()) {
                break;
            }

            long minPk = chunkPks.get(0);
            long maxPk = chunkPks.get(chunkPks.size() - 1);
            String chunkSql = buildChunkDmlSql(dml, qualifiedPk, minPk, maxPk);

            try (Statement execStmt = conn.createStatement()) {
                if (activeStmtConsumer != null) activeStmtConsumer.accept(execStmt);
                if (stmtTimeoutSec > 0) execStmt.setQueryTimeout(stmtTimeoutSec);
                int affected = execStmt.executeUpdate(chunkSql);
                if (affected > 0) {
                    totalAffected += affected;
                }
            } finally {
                if (activeStmtConsumer != null) activeStmtConsumer.accept(null);
            }

            chunkCount++;
            lastCursorPk = maxPk;

            if (chunkPks.size() < batchSize) {
                break;
            }
            if (intervalMs > 0) {
                Thread.sleep(Math.min(intervalMs, 5000));
            }
        }

        return BatchExecOutcome.builder()
                .chunked(true)
                .pkColumn(pkColumn)
                .chunksExecuted(chunkCount)
                .totalAffectedRows(totalAffected)
                .summary(String.format("按主键 %s 拆批执行完成（共 %d 批，每批上限 %d 行，累计影响 %d 行）",
                        pkColumn, chunkCount, batchSize, totalAffected))
                .build();
    }

    static String buildChunkDmlSql(ChunkableDml dml, String qualifiedPk, long minPk, long maxPk) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dml.getDbType());
        SQLStatement parsed = SQLUtils.parseSingleStatement(dml.getOriginalSql(), druidType);
        SQLExpr rangeExpr = SQLUtils.toSQLExpr(qualifiedPk + " >= " + minPk + " AND " + qualifiedPk + " <= " + maxPk, druidType);
        if (parsed instanceof SQLUpdateStatement upd) {
            SQLExpr combined = SQLUtils.buildCondition(com.alibaba.druid.sql.ast.expr.SQLBinaryOperator.BooleanAnd,
                    upd.getWhere(), false, rangeExpr);
            upd.setWhere(combined);
            return SQLUtils.toSQLString(upd, druidType);
        }
        if (parsed instanceof SQLDeleteStatement del) {
            SQLExpr combined = SQLUtils.buildCondition(com.alibaba.druid.sql.ast.expr.SQLBinaryOperator.BooleanAnd,
                    del.getWhere(), false, rangeExpr);
            del.setWhere(combined);
            return SQLUtils.toSQLString(del, druidType);
        }
        throw new IllegalStateException("Unsupported DML statement for chunking");
    }

    private static String buildKeysetPkQuery(String qTable, String aliasClause, String qualifiedPk,
                                             String whereSql, String cursorCond, int batchSize, String dbType) {
        String base = "SELECT " + qualifiedPk + " FROM " + qTable + aliasClause
                + " WHERE (" + whereSql + ")" + cursorCond
                + " ORDER BY " + qualifiedPk + " ASC";
        if ("oracle".equalsIgnoreCase(dbType)) {
            return "SELECT * FROM (" + base + ") WHERE ROWNUM <= " + batchSize;
        }
        return base + " LIMIT " + batchSize;
    }

    private static String findSingleIntegerPrimaryKey(Connection conn, String schema, String tableName) {
        try {
            DatabaseMetaData md = conn.getMetaData();
            String catalog = conn.getCatalog();
            String effectiveCatalog = (schema != null && !schema.isBlank()) ? schema : catalog;
            List<String> pkCols = new ArrayList<>();
            try (ResultSet rs = md.getPrimaryKeys(effectiveCatalog, null, tableName)) {
                while (rs.next()) {
                    pkCols.add(rs.getString("COLUMN_NAME"));
                }
            }
            if (pkCols.isEmpty()) {
                try (ResultSet rs = md.getPrimaryKeys(null, effectiveCatalog, tableName)) {
                    while (rs.next()) {
                        pkCols.add(rs.getString("COLUMN_NAME"));
                    }
                }
            }
            if (pkCols.size() != 1) {
                return null;
            }
            String pkCol = pkCols.get(0);
            try (ResultSet cols = md.getColumns(effectiveCatalog, null, tableName, pkCol)) {
                if (cols.next()) {
                    int dataType = cols.getInt("DATA_TYPE");
                    int decimalDigits = cols.getInt("DECIMAL_DIGITS");
                    if (INTEGER_SQL_TYPES.contains(dataType) && decimalDigits == 0) {
                        return pkCol;
                    }
                }
            }
            try (ResultSet cols = md.getColumns(null, effectiveCatalog, tableName, pkCol)) {
                if (cols.next()) {
                    int dataType = cols.getInt("DATA_TYPE");
                    int decimalDigits = cols.getInt("DECIMAL_DIGITS");
                    if (INTEGER_SQL_TYPES.contains(dataType) && decimalDigits == 0) {
                        return pkCol;
                    }
                }
            }
        } catch (Exception e) {
            log.debug("[CanaryBatchExecutor] 查询表 {} 主键元数据失败，回退单语句执行: {}", tableName, e.getMessage());
        }
        return null;
    }

    private static String quoteTable(String schema, String table, String dbType) {
        if (schema != null && !schema.isBlank()) {
            return quoteIdent(schema, dbType) + "." + quoteIdent(table, dbType);
        }
        return quoteIdent(table, dbType);
    }

    private static String quoteIdent(String ident, String dbType) {
        String clean = stripQuotes(ident);
        if ("postgresql".equalsIgnoreCase(dbType) || "opengauss".equalsIgnoreCase(dbType)
                || "kingbase".equalsIgnoreCase(dbType) || "oracle".equalsIgnoreCase(dbType)
                || "dameng".equalsIgnoreCase(dbType) || "dm".equalsIgnoreCase(dbType)) {
            return "\"" + clean.replace("\"", "\"\"") + "\"";
        }
        return "`" + clean.replace("`", "``") + "`";
    }

    private static String stripQuotes(String s) {
        if (s == null) return null;
        return s.trim().replace("`", "").replace("\"", "").replace("[", "").replace("]", "");
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChunkableDml {
        private String kind;
        private String schemaName;
        private String tableName;
        private String tableAlias;
        private String whereSql;
        private String originalSql;
        private String dbType;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BatchExecOutcome {
        private boolean chunked;
        private String pkColumn;
        private int chunksExecuted;
        private long totalAffectedRows;
        private String summary;

        public static BatchExecOutcome notChunked(String reason) {
            return BatchExecOutcome.builder().chunked(false).summary(reason).build();
        }
    }
}
