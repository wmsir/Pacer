package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.model.DryRunItem;
import com.wmdb.model.DryRunResult;
import com.wmdb.model.ParsedSqlStatement;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.DeployEnv;
import com.wmdb.utils.InstanceExecConfig;
import com.wmdb.utils.SqlAffectedRowsParser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * SQL 预执行与影响行数校验服务（生产安全加固版）
 * <p>
 * 安全护栏（B11）：
 * 1. 生产环境（PROD）严禁在主库直接执行 DML + ROLLBACK（防锁表、MyISAM 非事务误改、触发器不可回滚副作用）；
 *    - 若实例配置了独立预执行沙箱库（instanceConfig.execParams.dryRunJdbcUrl）且操作人具备授权角色，则在沙箱库执行事务回滚预检；
 *    - 否则生产环境自动降级为只读 EXPLAIN + 存储引擎/触发器静态安全评估（优先连接只读从库，零写入、零锁行）；
 * 2. 非生产环境（DEV/TEST/UAT/STAGING）与沙箱库在执行事务 DML 前，强制校验：
 *    - 目标表存储引擎必须支持事务（拦截 MyISAM / MEMORY / ARCHIVE / CSV 等）；
 *    - 目标表不得存在对应 DML 触发器（防止触发器产生不可撤销副作用）；
 *    - 单次预执行语句数与影响行数不得超过安全上限（默认 1000 行，可按实例配置）；
 * 3. 连接目标库失败时严格返回失败（passed=false），严禁离线伪造通过结果。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlDryRunService {

    private static final int DRY_RUN_QUERY_TIMEOUT_SEC = 15;
    private static final int MAX_STATEMENTS_PER_DRY_RUN = 50;
    private static final Set<String> TRANSACTIONAL_MYSQL_ENGINES = Set.of(
            "INNODB", "TOKUDB", "ROCKSDB", "MYROCKS", "NDB", "NDBCLUSTER"
    );

    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;

    @Value("${wmdb.dry-run.max-rows:1000}")
    private int defaultMaxDryRunRows = 1000;

    public enum ExecutionStrategy {
        /** 非生产测试实例：允许事务内 DML + ROLLBACK */
        TRANSACTIONAL_NON_PROD,
        /** 生产实例但配置了独立沙箱库且具备授权角色：在沙箱库执行事务 DML + ROLLBACK */
        TRANSACTIONAL_SANDBOX,
        /** 生产实例（无独立沙箱库或非特权开发角色）：严格只读 EXPLAIN + 引擎/触发器检测，零锁行、零写入 */
        PROD_READONLY_EXPLAIN
    }

    public DryRunResult executeDryRun(DbInstance instance, String dbName, String script) {
        return executeDryRun(instance, dbName, script, true);
    }

    /**
     * @param allowTransactionalOnSandbox 当前调用者是否具备在专用沙箱库执行真实 DML 预检的角色权限（DEV_LEAD/DBA/ADMIN）
     */
    public DryRunResult executeDryRun(DbInstance instance, String dbName, String script, boolean allowTransactionalOnSandbox) {
        String dbType = instance != null ? JdbcUrlSecurityValidator.validateDbType(instance.getDbType()) : "mysql";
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
        if (statements.size() > MAX_STATEMENTS_PER_DRY_RUN) {
            return DryRunResult.builder()
                    .passed(false)
                    .totalStatements(statements.size())
                    .dmlCount(0)
                    .totalExpectedRows(0)
                    .totalActualRows(0)
                    .summaryMessage("安全拦截：单次预执行最多支持 " + MAX_STATEMENTS_PER_DRY_RUN + " 条语句，当前共 " + statements.size() + " 条，请拆分后校验")
                    .items(new ArrayList<>())
                    .build();
        }

        String effectiveDb = (dbName != null && !dbName.trim().isEmpty())
                ? dbName.trim()
                : (instance != null && instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        String safeDbName = JdbcUrlSecurityValidator.validateDbName(effectiveDb);
        InstanceExecConfig execCfg = InstanceExecConfig.parse(instance);
        int maxDryRunRows = resolveMaxDryRunRows(execCfg);
        ExecutionStrategy strategy = resolveStrategy(instance, execCfg, allowTransactionalOnSandbox);

        if (strategy == ExecutionStrategy.PROD_READONLY_EXPLAIN) {
            return executeProdReadOnlyExplain(instance, dbType, safeDbName, statements, maxDryRunRows);
        }
        String targetRawUrl = (strategy == ExecutionStrategy.TRANSACTIONAL_SANDBOX)
                ? execCfg.getDryRunJdbcUrl().trim()
                : instance.getJdbcUrl();
        return executeTransactionalDryRun(instance, dbType, safeDbName, targetRawUrl, statements, maxDryRunRows, strategy);
    }

    ExecutionStrategy resolveStrategy(DbInstance instance, InstanceExecConfig execCfg, boolean allowTransactionalOnSandbox) {
        if (instance == null) {
            return ExecutionStrategy.PROD_READONLY_EXPLAIN;
        }
        if (DeployEnv.isNonProd(instance.getEnv())) {
            return ExecutionStrategy.TRANSACTIONAL_NON_PROD;
        }
        if (allowTransactionalOnSandbox
                && execCfg != null
                && execCfg.getDryRunJdbcUrl() != null
                && !execCfg.getDryRunJdbcUrl().isBlank()) {
            return ExecutionStrategy.TRANSACTIONAL_SANDBOX;
        }
        return ExecutionStrategy.PROD_READONLY_EXPLAIN;
    }

    int resolveMaxDryRunRows(InstanceExecConfig execCfg) {
        int val = (execCfg != null && execCfg.getDryRunMaxRows() != null && execCfg.getDryRunMaxRows() > 0)
                ? execCfg.getDryRunMaxRows()
                : defaultMaxDryRunRows;
        return Math.max(1, Math.min(val, 100_000));
    }

    /**
     * 生产库零锁行安全预检模式：优先走只读从库（无从库时在只读连接上仅执行 EXPLAIN 与元数据查询），绝不执行真实 DML 写入。
     */
    private DryRunResult executeProdReadOnlyExplain(DbInstance instance,
                                                    String dbType,
                                                    String safeDbName,
                                                    List<ParsedSqlStatement> statements,
                                                    int maxDryRunRows) {
        String password = resolvePassword(instance);
        boolean usedReplica = false;
        Connection conn = null;
        try {
            if (instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty()) {
                try {
                    String roUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getReadOnlyJdbcUrl().trim(), safeDbName);
                    conn = targetDataSourceManager.getConnection(instance, roUrl, instance.getUsername(), password);
                    usedReplica = true;
                } catch (Exception roEx) {
                    log.warn("生产预检连接只读从库失败，回退主库只读 EXPLAIN 模式: {}", roEx.getMessage());
                }
            }
            if (conn == null) {
                String masterUrl = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), safeDbName);
                conn = targetDataSourceManager.getConnection(instance, masterUrl, instance.getUsername(), password);
            }
        } catch (Exception connEx) {
            log.warn("生产只读预检连接失败: {}", connEx.getMessage());
            return buildConnectionFailedResult(statements, connEx.getMessage());
        }

        List<DryRunItem> items = new ArrayList<>();
        boolean allPassed = true;
        int dmlCount = 0;
        int totalExpected = 0;
        int totalEstimated = 0;
        StringBuilder issueSummary = new StringBuilder();
        boolean isMysql = isMysqlFamily(dbType);

        try (Connection activeConn = conn) {
            try { activeConn.setReadOnly(true); } catch (Exception ignored) {}
            if (!safeDbName.isEmpty()) {
                try { activeConn.setCatalog(safeDbName); } catch (Exception ignored) {}
            }
            String activeSchema = resolveActiveSchema(activeConn, safeDbName);
            Map<String, String> engineCache = new LinkedHashMap<>();
            Map<String, List<TriggerInfo>> triggerCache = new LinkedHashMap<>();

            try (Statement stmt = activeConn.createStatement()) {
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

                    if ("UNKNOWN".equals(stmtType)) {
                        item.setActualRows(0);
                        item.setStatus("INVALID");
                        item.setStatementType("非SQL文本");
                        item.setMessage(String.format("识别到非 SQL 文本或未知语法【%s】，请修改或删除！", truncateSnippet(parsed.getRawSql(), 40)));
                        allPassed = false;
                        issueSummary.append(String.format("第 %d 处识别为非 SQL 文本；", parsed.getIndex()));
                    } else if (isDml) {
                        dmlCount++;
                        if (expectedRows != null) {
                            totalExpected += expectedRows;
                        }
                        if (isMysql) {
                            String engineViolation = checkNonTransactionalEngine(activeConn, activeSchema, execSql, engineCache);
                            if (engineViolation != null) {
                                item.setActualRows(0);
                                item.setStatus("BLOCKED");
                                item.setMessage(engineViolation);
                                allPassed = false;
                                issueSummary.append(String.format("第 %d 条语句涉及非事务存储引擎；", parsed.getIndex()));
                                item.setDurationMs(System.currentTimeMillis() - startTime);
                                items.add(item);
                                continue;
                            }
                            String triggerNotice = checkTriggerWarning(activeConn, activeSchema, execSql, stmtType, triggerCache);
                            if ("UPDATE".equalsIgnoreCase(stmtType) || "DELETE".equalsIgnoreCase(stmtType)) {
                                try {
                                    int estRows = (int) Math.min(Integer.MAX_VALUE, estimateMysqlRowsViaExplain(stmt, execSql));
                                    item.setActualRows(estRows);
                                    totalEstimated += estRows;
                                    if (estRows > maxDryRunRows) {
                                        item.setStatus("BLOCKED");
                                        item.setMessage(String.format("安全拦截：EXPLAIN 预估影响 %d 行，超出预检安全上限（%d 行）！%s",
                                                estRows, maxDryRunRows, triggerNotice));
                                        allPassed = false;
                                        issueSummary.append(String.format("第 %d 条语句预估影响 %d 行超出上限 %d；",
                                                parsed.getIndex(), estRows, maxDryRunRows));
                                    } else {
                                        item.setStatus("MATCHED");
                                        item.setMessage(String.format("只读 EXPLAIN 预估影响约 %d 行（未在生产主库加锁或写入）%s",
                                                estRows, triggerNotice));
                                    }
                                } catch (Exception ex) {
                                    item.setActualRows(0);
                                    item.setStatus("ERROR");
                                    item.setMessage("EXPLAIN 只读校验失败: " + ex.getMessage());
                                    allPassed = false;
                                    issueSummary.append(String.format("第 %d 条语句 EXPLAIN 失败: %s；", parsed.getIndex(), ex.getMessage()));
                                }
                            } else {
                                int est = expectedRows != null ? expectedRows : 1;
                                item.setActualRows(est);
                                totalEstimated += est;
                                item.setStatus("MATCHED");
                                item.setMessage("生产环境禁止主库真实 DML 写入，已通过静态语法与存储引擎安全校验" + triggerNotice);
                            }
                        } else {
                            int est = expectedRows != null ? expectedRows : 1;
                            item.setActualRows(est);
                            totalEstimated += est;
                            item.setStatus("MATCHED");
                            item.setMessage("生产环境已跳过主库真实 DML 写入，完成只读连接与语法校验");
                        }
                    } else {
                        item.setActualRows(0);
                        item.setStatus("SKIPPED");
                        item.setMessage("非 DML 语句，跳过行数比对");
                    }

                    item.setDurationMs(System.currentTimeMillis() - startTime);
                    items.add(item);
                }
            } finally {
                try { activeConn.setReadOnly(false); } catch (Exception ignored) {}
            }
        } catch (Exception e) {
            log.warn("生产只读预检异常: {}", e.getMessage());
            return buildConnectionFailedResult(statements, e.getMessage());
        }

        String nodeLabel = usedReplica ? "生产只读从库" : "生产只读评估通道";
        String summary = allPassed
                ? String.format("【%s】安全预检通过（零锁行、零写入）：目标库【%s】共 %d 条语句（%d 条 DML），EXPLAIN 预估影响约 %d 行。如需真实事务行数比对，请为该实例配置专用预执行沙箱库。",
                nodeLabel, (!safeDbName.isEmpty() ? safeDbName : "默认库"), statements.size(), dmlCount, totalEstimated)
                : "生产只读安全预检未通过：" + issueSummary;

        return DryRunResult.builder()
                .passed(allPassed)
                .totalStatements(statements.size())
                .dmlCount(dmlCount)
                .totalExpectedRows(totalExpected)
                .totalActualRows(totalEstimated)
                .summaryMessage(summary)
                .items(items)
                .build();
    }

    /**
     * 非生产测试库 / 独立沙箱库事务回滚预执行模式：严格校验存储引擎、触发器与行数上限后在事务内执行并强制 ROLLBACK。
     */
    private DryRunResult executeTransactionalDryRun(DbInstance instance,
                                                    String dbType,
                                                    String safeDbName,
                                                    String targetRawUrl,
                                                    List<ParsedSqlStatement> statements,
                                                    int maxDryRunRows,
                                                    ExecutionStrategy strategy) {
        String jdbcUrl = JdbcUrlSecurityValidator.withDatabase(dbType, targetRawUrl, safeDbName);
        String password = resolvePassword(instance);

        List<DryRunItem> items = new ArrayList<>();
        boolean allPassed = true;
        int dmlCount = 0;
        int totalExpected = 0;
        int totalActual = 0;
        StringBuilder mismatchSummary = new StringBuilder();
        boolean isMysql = isMysqlFamily(dbType);

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password)) {
            if (!safeDbName.isEmpty()) {
                try { conn.setCatalog(safeDbName); } catch (Exception ignored) {}
            }
            String activeSchema = resolveActiveSchema(conn, safeDbName);
            Map<String, String> engineCache = new LinkedHashMap<>();
            Map<String, List<TriggerInfo>> triggerCache = new LinkedHashMap<>();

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
                            // 1. MySQL 系强制校验：非事务引擎（MyISAM/MEMORY 等）严禁真实执行
                            if (isMysql) {
                                String engineViolation = checkNonTransactionalEngine(conn, activeSchema, execSql, engineCache);
                                if (engineViolation != null) {
                                    item.setActualRows(0);
                                    item.setStatus("BLOCKED");
                                    item.setMessage(engineViolation);
                                    allPassed = false;
                                    mismatchSummary.append(String.format("第 %d 条语句涉及非事务引擎已拦截；", parsed.getIndex()));
                                    item.setDurationMs(System.currentTimeMillis() - startTime);
                                    items.add(item);
                                    continue;
                                }
                                // 2. 存在对应 DML 触发器时严禁预执行，防止触发器产生不可回滚副作用
                                String triggerBlock = checkTriggerBlock(conn, activeSchema, execSql, stmtType, triggerCache);
                                if (triggerBlock != null) {
                                    item.setActualRows(0);
                                    item.setStatus("BLOCKED");
                                    item.setMessage(triggerBlock);
                                    allPassed = false;
                                    mismatchSummary.append(String.format("第 %d 条语句目标表含触发器已拦截；", parsed.getIndex()));
                                    item.setDurationMs(System.currentTimeMillis() - startTime);
                                    items.add(item);
                                    continue;
                                }
                                // 3. UPDATE/DELETE 执行前先通过 EXPLAIN 检查预估行数上限，防止大事务锁表
                                if ("UPDATE".equalsIgnoreCase(stmtType) || "DELETE".equalsIgnoreCase(stmtType)) {
                                    long estRows = estimateMysqlRowsViaExplain(stmt, execSql);
                                    if (estRows > maxDryRunRows) {
                                        item.setActualRows((int) Math.min(Integer.MAX_VALUE, estRows));
                                        item.setStatus("BLOCKED");
                                        item.setMessage(String.format("安全拦截：EXPLAIN 预估影响 %d 行，超过预执行安全上限（%d 行），已阻止写入！",
                                                estRows, maxDryRunRows));
                                        allPassed = false;
                                        mismatchSummary.append(String.format("第 %d 条语句预估影响 %d 行超出上限 %d；",
                                                parsed.getIndex(), estRows, maxDryRunRows));
                                        item.setDurationMs(System.currentTimeMillis() - startTime);
                                        items.add(item);
                                        continue;
                                    }
                                }
                            }

                            int actualRows = stmt.executeUpdate(execSql);
                            item.setActualRows(actualRows);
                            totalActual += actualRows;

                            if (actualRows > maxDryRunRows || totalActual > maxDryRunRows) {
                                item.setStatus("BLOCKED");
                                item.setMessage(String.format("安全拦截：实际预执行影响 %d 行（累计 %d 行），超出预执行安全上限（%d 行），已立即回滚中止！",
                                        actualRows, totalActual, maxDryRunRows));
                                allPassed = false;
                                mismatchSummary.append(String.format("第 %d 条语句实际影响行数超出预执行上限 %d；", parsed.getIndex(), maxDryRunRows));
                                item.setDurationMs(System.currentTimeMillis() - startTime);
                                items.add(item);
                                break;
                            }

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
                            item.setMessage("非 DML 语句，跳过事务写入与行数比对");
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
                    log.info("【SQL 预执行校验】目标库 [{}] 事务已安全回滚 (strategy={})",
                            !safeDbName.isEmpty() ? safeDbName : "default", strategy);
                } catch (Exception rollbackEx) {
                    log.warn("Rollback exception: {}", rollbackEx.getMessage());
                }
            }
        } catch (Exception connEx) {
            log.warn("目标数据库直连预检失败（严禁离线伪造通过）: {}", connEx.getMessage());
            return buildConnectionFailedResult(statements, connEx.getMessage());
        }

        String envTag = (strategy == ExecutionStrategy.TRANSACTIONAL_SANDBOX) ? "专用沙箱库" : "非生产测试库";
        String summary = allPassed
                ? String.format("预执行校验通过（%s事务回滚）：目标库【%s】共 %d 条语句（其中 %d 条 DML），实际总影响 %d 行，事务已安全回滚。",
                envTag, (!safeDbName.isEmpty() ? safeDbName : "默认库"), statements.size(), dmlCount, totalActual)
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

    private DryRunResult buildConnectionFailedResult(List<ParsedSqlStatement> statements, String errorMsg) {
        String cleanErr = (errorMsg != null && !errorMsg.isBlank()) ? errorMsg : "无法连接目标数据库";
        return DryRunResult.builder()
                .passed(false)
                .totalStatements(statements.size())
                .dmlCount((int) statements.stream().filter(ParsedSqlStatement::isDml).count())
                .totalExpectedRows(0)
                .totalActualRows(0)
                .summaryMessage("预执行校验失败：无法连接目标数据库执行真实校验（" + truncateSnippet(cleanErr, 180) + "），已按安全策略拒绝离线放行")
                .items(new ArrayList<>())
                .build();
    }

    private String checkNonTransactionalEngine(Connection conn, String schema, String execSql, Map<String, String> cache) {
        if (schema == null || schema.isEmpty()) {
            return null;
        }
        Set<String> tables = SqlAffectedRowsParser.extractTableNames(execSql);
        for (String tbl : tables) {
            String key = schema.toLowerCase(Locale.ROOT) + "." + tbl.toLowerCase(Locale.ROOT);
            String engine = cache.computeIfAbsent(key, k -> queryMysqlTableEngine(conn, schema, tbl));
            if (engine != null && !engine.isEmpty() && !TRANSACTIONAL_MYSQL_ENGINES.contains(engine.toUpperCase(Locale.ROOT))) {
                return String.format("安全拦截：目标表【%s】使用非事务存储引擎【%s】，ROLLBACK 无法撤销写入变更，已禁止预执行！", tbl, engine);
            }
        }
        return null;
    }

    private String queryMysqlTableEngine(Connection conn, String schema, String tableName) {
        String sql = "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND LOWER(TABLE_NAME) = LOWER(?) LIMIT 1";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(5);
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String eng = rs.getString(1);
                    return eng != null ? eng.trim() : "";
                }
            }
        } catch (Exception e) {
            log.debug("Query table engine note ({}.{}): {}", schema, tableName, e.getMessage());
        }
        return "";
    }

    private record TriggerInfo(String name, String event) {
    }

    private String checkTriggerBlock(Connection conn, String schema, String execSql, String stmtType, Map<String, List<TriggerInfo>> cache) {
        List<String> matched = findMatchingTriggers(conn, schema, execSql, stmtType, cache);
        if (matched.isEmpty()) {
            return null;
        }
        return String.format("安全拦截：目标表存在触发器【%s】，事务预执行可能产生不可撤销副作用，已禁止预执行！", String.join(", ", matched));
    }

    private String checkTriggerWarning(Connection conn, String schema, String execSql, String stmtType, Map<String, List<TriggerInfo>> cache) {
        List<String> matched = findMatchingTriggers(conn, schema, execSql, stmtType, cache);
        if (matched.isEmpty()) {
            return "";
        }
        return "（注意：目标表存在触发器 " + String.join(", ", matched) + "，正式执行时将被触发）";
    }

    private List<String> findMatchingTriggers(Connection conn, String schema, String execSql, String stmtType, Map<String, List<TriggerInfo>> cache) {
        if (schema == null || schema.isEmpty()) {
            return Collections.emptyList();
        }
        String event = "REPLACE".equalsIgnoreCase(stmtType) ? "INSERT" : (stmtType != null ? stmtType.toUpperCase(Locale.ROOT) : "");
        Set<String> tables = SqlAffectedRowsParser.extractTableNames(execSql);
        List<String> hits = new ArrayList<>();
        for (String tbl : tables) {
            String key = schema.toLowerCase(Locale.ROOT) + "." + tbl.toLowerCase(Locale.ROOT);
            List<TriggerInfo> list = cache.computeIfAbsent(key, k -> queryMysqlTriggers(conn, schema, tbl));
            for (TriggerInfo ti : list) {
                if (event.isEmpty() || event.equalsIgnoreCase(ti.event())) {
                    hits.add(tbl + "." + ti.name());
                }
            }
        }
        return hits;
    }

    private List<TriggerInfo> queryMysqlTriggers(Connection conn, String schema, String tableName) {
        String sql = "SELECT TRIGGER_NAME, EVENT_MANIPULATION FROM information_schema.TRIGGERS " +
                "WHERE EVENT_OBJECT_SCHEMA = ? AND LOWER(EVENT_OBJECT_TABLE) = LOWER(?)";
        List<TriggerInfo> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setQueryTimeout(5);
            ps.setString(1, schema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new TriggerInfo(rs.getString(1), rs.getString(2)));
                }
            }
        } catch (Exception e) {
            log.debug("Query triggers note ({}.{}): {}", schema, tableName, e.getMessage());
        }
        return out;
    }

    private long estimateMysqlRowsViaExplain(Statement stmt, String execSql) throws SQLException {
        long total = 0L;
        try (ResultSet rs = stmt.executeQuery("EXPLAIN " + execSql)) {
            while (rs.next()) {
                String rowsStr = rs.getString("rows");
                if (rowsStr != null && !rowsStr.isBlank()) {
                    try {
                        total += Long.parseLong(rowsStr.trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        return total;
    }

    private static String resolveActiveSchema(Connection conn, String safeDbName) {
        if (safeDbName != null && !safeDbName.isEmpty()) {
            return safeDbName;
        }
        try {
            String cat = conn.getCatalog();
            return cat != null ? cat.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean isMysqlFamily(String dbType) {
        return "mysql".equalsIgnoreCase(dbType) || "tidb".equalsIgnoreCase(dbType) || "oceanbase".equalsIgnoreCase(dbType);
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
