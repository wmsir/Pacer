package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.InstanceExecConfig;
import com.wmdb.utils.SqlSplitUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;

/**
 * 智能化 SQL 审核服务 (SQL Lint & EXPLAIN)
 * <p>
 * 1. 自动绑定目标库（dbName -> withDatabase + setCatalog），避免不带库名的表名报错；
 * 2. 正确剥离前导注释（如 `-- 1` 预期行数注解），不再跳过带注释的 DML；
 * 3. EXPLAIN 执行期报错（表不存在、语法错误、权限不足等）严格 fail-closed 阻断，不再当作通过；
 * 4. 行数上限与全表扫描阈值支持实例级 instanceConfig 和全局配置调整。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlLintService {

    private static final int LINT_QUERY_TIMEOUT_SEC = 10;

    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;

    @Value("${wmdb.lint.max-explain-rows:1000}")
    private int defaultMaxExplainRows = 1000;

    @Value("${wmdb.lint.block-full-table-scan:true}")
    private boolean defaultBlockFullTableScan = true;

    @Value("${wmdb.lint.full-scan-min-rows:100}")
    private long fullScanMinRows = 100L;

    @Value("${wmdb.lint.fail-on-connection-error:true}")
    private boolean failOnConnectionError = true;

    public boolean explainCheck(DbInstance instance, String script, Integer expectedRows) {
        String defaultDb = instance != null ? instance.getDatabaseName() : null;
        return explainCheck(instance, defaultDb, script, expectedRows);
    }

    public boolean explainCheck(DbInstance instance, String dbName, String script, Integer expectedRows) {
        if (instance == null || !"mysql".equalsIgnoreCase(instance.getDbType())) {
            return true;
        }
        if (script == null || script.trim().isEmpty()) {
            return true;
        }

        List<String> queries = SqlSplitUtils.split(script, instance.getDbType());
        boolean hasCheckableQuery = false;
        for (String q : queries) {
            String clean = SqlQueryService.stripLeadingComments(q);
            if (isExplainCheckable(clean)) {
                hasCheckableQuery = true;
                break;
            }
        }
        if (!hasCheckableQuery) {
            return true;
        }

        String effectiveDb = (dbName != null && !dbName.trim().isEmpty())
                ? dbName.trim()
                : (instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "");
        String safeTargetDb = JdbcUrlSecurityValidator.validateDbName(effectiveDb);

        InstanceExecConfig execCfg = InstanceExecConfig.parse(instance);
        int maxRowsThreshold = resolveMaxRowsThreshold(execCfg, expectedRows);
        boolean blockFullScan = execCfg.getBlockFullTableScan() != null
                ? execCfg.getBlockFullTableScan()
                : defaultBlockFullTableScan;

        String pwd = (instance.getPasswordCipher() != null && !instance.getPasswordCipher().isEmpty())
                ? dbCredentialCrypto.decrypt(instance.getPasswordCipher())
                : "";

        Connection conn;
        try {
            conn = openExplainConnection(instance, safeTargetDb, pwd);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception connEx) {
            if (failOnConnectionError) {
                log.warn("SQL EXPLAIN 审核连接目标库失败 (instance={}, db={}): {}", instance.getName(), safeTargetDb, connEx.getMessage());
                throw new BusinessException("A0500",
                        "SQL 审核未通过：无法连接目标库【" + (safeTargetDb.isEmpty() ? instance.getName() : safeTargetDb)
                                + "】执行 EXPLAIN 预检，请检查实例连通性与目标库配置：" + sanitizeMsg(connEx.getMessage()));
            }
            log.warn("SQL Lint EXPLAIN connection warning (fail-on-connection-error=false): {}", connEx.getMessage());
            return true;
        }

        try (Connection activeConn = conn;
             Statement stmt = activeConn.createStatement()) {
            if (!safeTargetDb.isEmpty()) {
                try {
                    activeConn.setCatalog(safeTargetDb);
                } catch (Exception catalogEx) {
                    throw new BusinessException("A0400",
                            "SQL 审核未通过：无法切换至目标库【" + safeTargetDb + "】执行 EXPLAIN：" + sanitizeMsg(catalogEx.getMessage()));
                }
            }
            stmt.setQueryTimeout(LINT_QUERY_TIMEOUT_SEC);

            for (String rawQuery : queries) {
                String trimmed = SqlQueryService.stripLeadingComments(rawQuery);
                if (!isExplainCheckable(trimmed)) {
                    continue;
                }

                String upper = trimmed.toUpperCase(Locale.ROOT);
                boolean isDml = upper.startsWith("UPDATE") || upper.startsWith("DELETE");
                long totalRows = 0L;

                try (ResultSet rs = stmt.executeQuery("EXPLAIN " + trimmed)) {
                    while (rs.next()) {
                        String type = rs.getString("type");
                        long rowEst = parseLongSafe(rs.getString("rows"));
                        if (isDml) {
                            totalRows += rowEst;
                        }
                        if (blockFullScan && "ALL".equalsIgnoreCase(type) && rowEst >= fullScanMinRows) {
                            throw new BusinessException("A0400",
                                    String.format("SQL 审核未通过：EXPLAIN 检测到全表扫描（type=ALL，预估扫描 %d 行），请为 WHERE 条件补充合适索引：%s",
                                            rowEst, snippet(trimmed)));
                        }
                    }
                } catch (BusinessException be) {
                    throw be;
                } catch (SQLException sqlEx) {
                    // EXPLAIN 本身执行报错（如表不存在、列名错误、语法错误、未选库、无权限）必须严格拦截，绝不能放行
                    throw new BusinessException("A0400",
                            String.format("SQL 审核未通过（EXPLAIN 执行计划校验失败）：%s；语句：%s",
                                    sanitizeMsg(sqlEx.getMessage()), snippet(trimmed)));
                }

                if (isDml) {
                    if (expectedRows != null && expectedRows > 0 && totalRows > expectedRows) {
                        throw new BusinessException("A0400",
                                String.format("SQL 审核未通过：EXPLAIN 预估影响 %d 行，超过工单声明的预期影响行数（%d 行）：%s",
                                        totalRows, expectedRows, snippet(trimmed)));
                    }
                    if (maxRowsThreshold > 0 && totalRows > maxRowsThreshold) {
                        throw new BusinessException("A0400",
                                String.format("SQL 审核未通过：EXPLAIN 预估影响 %d 行，超过当前实例允许的最大影响行数阈值（%d 行，可在实例参数配置中调整）：%s",
                                        totalRows, maxRowsThreshold, snippet(trimmed)));
                    }
                }
            }
            return true;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0400", "SQL 审核未通过（EXPLAIN 校验异常）：" + sanitizeMsg(e.getMessage()));
        }
    }

    private Connection openExplainConnection(DbInstance instance, String safeTargetDb, String pwd) throws SQLException {
        boolean hasReplica = instance.getReadOnlyJdbcUrl() != null && !instance.getReadOnlyJdbcUrl().trim().isEmpty();
        if (hasReplica) {
            try {
                String replicaUrl = JdbcUrlSecurityValidator.withDatabase(
                        instance.getDbType(), instance.getReadOnlyJdbcUrl().trim(), safeTargetDb);
                return targetDataSourceManager.getConnection(instance, replicaUrl, instance.getUsername(), pwd);
            } catch (Exception replicaEx) {
                log.warn("EXPLAIN 连接只读从库失败，回退主库执行只读 EXPLAIN: {}", replicaEx.getMessage());
            }
        }
        String masterUrl = JdbcUrlSecurityValidator.withDatabase(instance.getDbType(), instance.getJdbcUrl(), safeTargetDb);
        return targetDataSourceManager.getConnection(instance, masterUrl, instance.getUsername(), pwd);
    }

    int resolveMaxRowsThreshold(InstanceExecConfig execCfg, Integer expectedRows) {
        if (execCfg != null && execCfg.getMaxAffectRows() != null) {
            return execCfg.getMaxAffectRows();
        }
        return defaultMaxExplainRows;
    }

    static boolean isExplainCheckable(String strippedSql) {
        if (strippedSql == null || strippedSql.isEmpty()) {
            return false;
        }
        String upper = strippedSql.toUpperCase(Locale.ROOT);
        return upper.startsWith("UPDATE ") || upper.startsWith("UPDATE\t") || upper.startsWith("UPDATE\n")
                || upper.startsWith("DELETE ") || upper.startsWith("DELETE\t") || upper.startsWith("DELETE\n")
                || upper.startsWith("SELECT ") || upper.startsWith("SELECT\t") || upper.startsWith("SELECT\n");
    }

    private static long parseLongSafe(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String snippet(String sql) {
        String oneLine = sql.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 100 ? oneLine : oneLine.substring(0, 100) + "...";
    }

    private static String sanitizeMsg(String msg) {
        if (msg == null || msg.isBlank()) {
            return "未知数据库错误";
        }
        String clean = msg.replaceAll("[\\r\\n]+", " ").trim();
        return clean.length() <= 200 ? clean : clean.substring(0, 200) + "...";
    }
}
