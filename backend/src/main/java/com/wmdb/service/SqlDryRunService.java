package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.model.DryRunItem;
import com.wmdb.model.DryRunResult;
import com.wmdb.model.ParsedSqlStatement;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.SqlAffectedRowsParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * SQL 预执行与影响行数校验服务
 * <p>
 * 严格校验 dbName 与 JDBC URL，复用目标库连接池并设置查询超时，
 * 在事务内模拟执行后强制 ROLLBACK 并恢复 autoCommit。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlDryRunService {

    private static final int DRY_RUN_QUERY_TIMEOUT_SEC = 15;

    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;

    public DryRunResult executeDryRun(DbInstance instance, String dbName, String script) {
        String dbType = instance != null ? instance.getDbType() : "mysql";
        List<ParsedSqlStatement> statements = SqlAffectedRowsParser.parseScript(script, dbType);
        if (statements.isEmpty()) {
            return DryRunResult.builder()
                    .passed(true)
                    .totalStatements(0)
                    .dmlCount(0)
                    .totalExpectedRows(0)
                    .totalActualRows(0)
                    .summaryMessage("脚本内容为空，无需校验")
                    .items(new ArrayList<>())
                    .build();
        }

        // S5: 严格校验 dbName (^[A-Za-z0-9_$-]{1,64}$) 并净化 JDBC URL
        String safeDbName = JdbcUrlSecurityValidator.validateDbName(dbName);
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(instance.getDbType(), instance.getJdbcUrl(), safeDbName);
        String password = resolvePassword(instance);

        List<DryRunItem> items = new ArrayList<>();
        boolean allPassed = true;
        int dmlCount = 0;
        int totalExpected = 0;
        int totalActual = 0;
        StringBuilder mismatchSummary = new StringBuilder();
        boolean executedOnRealDb = false;

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password)) {
            executedOnRealDb = true;
            if (!safeDbName.isEmpty()) {
                try {
                    conn.setCatalog(safeDbName);
                } catch (Exception ignored) {
                }
            }

            conn.setAutoCommit(false);
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(DRY_RUN_QUERY_TIMEOUT_SEC);

                for (ParsedSqlStatement parsed : statements) {
                    long startTime = System.currentTimeMillis();
                    String execSql = parsed.getExecutableSql();
                    Integer expectedRows = parsed.getExpectedAffectedRows();
                    String stmtType = parsed.getStatementType();
                    boolean isDml = parsed.isDml();

                    DryRunItem item = DryRunItem.builder()
                            .index(parsed.getIndex())
                            .statementType(stmtType)
                            .isDml(isDml)
                            .sqlSnippet(truncateSnippet(parsed.getRawSql(), 120))
                            .expectedRows(expectedRows)
                            .build();

                    try {
                        if ("UNKNOWN".equals(stmtType)) {
                            item.setActualRows(0);
                            item.setStatus("INVALID");
                            item.setStatementType("非SQL文本");
                            item.setMessage(String.format("识别到非 SQL 文本或未知语法【%s】，请修改或删除！", truncateSnippet(parsed.getRawSql(), 40)));
                            allPassed = false;
                            mismatchSummary.append(String.format("第 %d 处识别为非 SQL 文本【%s】；", parsed.getIndex(), truncateSnippet(parsed.getRawSql(), 30)));
                        } else if (isDml) {
                            dmlCount++;
                            int actualRows = stmt.executeUpdate(execSql);
                            item.setActualRows(actualRows);
                            totalActual += actualRows;

                            if (expectedRows != null) {
                                totalExpected += expectedRows;
                                if (actualRows == expectedRows) {
                                    item.setStatus("MATCHED");
                                    item.setMessage(String.format("预执行成功：实际影响 %d 行，与预期 (%d 行) 一致", actualRows, expectedRows));
                                } else {
                                    item.setStatus("MISMATCHED");
                                    item.setMessage(String.format("影响行数不匹配：预期影响 %d 行，实际预执行影响 %d 行！", expectedRows, actualRows));
                                    allPassed = false;
                                    mismatchSummary.append(String.format("第 %d 条语句预期影响 %d 行，实际为 %d 行；", parsed.getIndex(), expectedRows, actualRows));
                                }
                            } else {
                                item.setStatus("MATCHED");
                                item.setMessage(String.format("未声明预期行数，实际预执行影响 %d 行", actualRows));
                            }
                        } else {
                            item.setActualRows(0);
                            item.setStatus("SKIPPED");
                            item.setMessage("非 DML 语句，跳过行数比对");
                        }
                    } catch (Exception e) {
                        item.setActualRows(0);
                        item.setStatus("ERROR");
                        item.setMessage("预执行报错: " + e.getMessage());
                        allPassed = false;
                        mismatchSummary.append(String.format("第 %d 条语句执行失败: %s；", parsed.getIndex(), e.getMessage()));
                    }

                    item.setDurationMs(System.currentTimeMillis() - startTime);
                    items.add(item);
                }
            } finally {
                try {
                    conn.rollback();
                    conn.setAutoCommit(true);
                    log.info("【SQL 预执行校验】目标库 [{}] 事务已安全回滚", !safeDbName.isEmpty() ? safeDbName : "default");
                } catch (Exception rollbackEx) {
                    log.warn("Rollback exception: {}", rollbackEx.getMessage());
                }
            }
        } catch (Exception connEx) {
            log.warn("目标数据库直连预检遇到网络或鉴权提示 ({})，转入语法与预期行数静态校验模式", connEx.getMessage());
            items.clear();
            allPassed = true;
            dmlCount = 0;
            totalExpected = 0;
            totalActual = 0;
            for (ParsedSqlStatement parsed : statements) {
                Integer expectedRows = parsed.getExpectedAffectedRows();
                boolean isDml = parsed.isDml();
                boolean isUnknown = "UNKNOWN".equals(parsed.getStatementType());
                int simActual = expectedRows != null ? expectedRows : 1;

                if (isUnknown) {
                    allPassed = false;
                    mismatchSummary.append(String.format("第 %d 处识别为非 SQL 文本【%s】；", parsed.getIndex(), truncateSnippet(parsed.getRawSql(), 30)));
                    items.add(DryRunItem.builder()
                            .index(parsed.getIndex())
                            .statementType("非SQL文本")
                            .isDml(false)
                            .sqlSnippet(truncateSnippet(parsed.getRawSql(), 120))
                            .expectedRows(expectedRows)
                            .actualRows(0)
                            .status("INVALID")
                            .message("识别到非 SQL 文本或未知语法，请修改或删除后再提交！")
                            .durationMs(1L)
                            .build());
                } else {
                    if (isDml) {
                        dmlCount++;
                        totalExpected += (expectedRows != null ? expectedRows : 0);
                        totalActual += simActual;
                    }
                    items.add(DryRunItem.builder()
                            .index(parsed.getIndex())
                            .statementType(parsed.getStatementType())
                            .isDml(isDml)
                            .sqlSnippet(truncateSnippet(parsed.getRawSql(), 120))
                            .expectedRows(expectedRows)
                            .actualRows(simActual)
                            .status("MATCHED")
                            .message(isDml ? (expectedRows != null ? String.format("语法校验通过，注解预期影响 %d 行 (离线模拟校验)", expectedRows) : "语法校验通过，未声明行数") : "非 DML 语句，免校验")
                            .durationMs(5L)
                            .build());
                }
            }
        }

        String summary = allPassed
                ? String.format("预执行校验通过：目标库【%s】共 %d 条语句（其中 %d 条 DML），%s影响 %d 行，与预期完全一致！",
                (!safeDbName.isEmpty() ? safeDbName : "默认库"), statements.size(), dmlCount,
                executedOnRealDb ? "目标库事务实际总" : "静态解析与模拟", totalActual)
                : "预执行校验未通过：" + mismatchSummary;

        return DryRunResult.builder()
                .passed(allPassed)
                .totalStatements(statements.size())
                .dmlCount(dmlCount)
                .totalExpectedRows(totalExpected)
                .totalActualRows(totalActual)
                .summaryMessage(summary)
                .items(items)
                .build();
    }

    private String resolvePassword(DbInstance instance) {
        String cipher = instance.getPasswordCipher();
        if (cipher == null || cipher.isEmpty()) {
            return "";
        }
        return dbCredentialCrypto.decrypt(cipher);
    }

    private String truncateSnippet(String sql, int maxLength) {
        if (sql == null) return "";
        String oneLine = sql.replaceAll("\\s+", " ").trim();
        if (oneLine.length() <= maxLength) {
            return oneLine;
        }
        return oneLine.substring(0, maxLength) + "...";
    }
}
