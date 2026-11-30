package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.SqlSplitUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

/**
 * 智能化 SQL 审核服务 (SQL Lint & EXPLAIN)
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SqlLintService {

    private static final int LINT_QUERY_TIMEOUT_SEC = 10;

    private final DbCredentialCrypto dbCredentialCrypto;
    private final TargetDataSourceManager targetDataSourceManager;

    public boolean explainCheck(DbInstance instance, String script, Integer expectedRows) {
        if (instance == null || !"mysql".equalsIgnoreCase(instance.getDbType())) {
            return true;
        }
        if (script == null || script.trim().isEmpty()) {
            return true;
        }

        String pwd = (instance.getPasswordCipher() != null && !instance.getPasswordCipher().isEmpty())
                ? dbCredentialCrypto.decrypt(instance.getPasswordCipher())
                : "";
        String safeUrl = JdbcUrlSecurityValidator.sanitizeJdbcUrl(instance.getDbType(), instance.getJdbcUrl());

        try (Connection conn = targetDataSourceManager.getConnection(instance, safeUrl, instance.getUsername(), pwd);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(LINT_QUERY_TIMEOUT_SEC);

            List<String> queries = SqlSplitUtils.split(script);
            for (String query : queries) {
                String trimmed = query.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("--") || trimmed.startsWith("#")) continue;

                String upper = trimmed.toUpperCase();
                boolean isDml = upper.startsWith("UPDATE") || upper.startsWith("DELETE");
                boolean isSelect = upper.startsWith("SELECT");

                if (isSelect || isDml) {
                    long totalRows = 0;
                    try (ResultSet rs = stmt.executeQuery("EXPLAIN " + trimmed)) {
                        while (rs.next()) {
                            String type = rs.getString("type");
                            if ("ALL".equalsIgnoreCase(type)) {
                                throw new RuntimeException("SQL Lint Error: EXPLAIN plan shows a full table scan (type=ALL) for query: " + trimmed);
                            }
                            if (isDml) {
                                try {
                                    String rowsStr = rs.getString("rows");
                                    if (rowsStr != null) {
                                        totalRows += Long.parseLong(rowsStr);
                                    }
                                } catch (Exception ignore) {
                                }
                            }
                        }
                    }

                    if (isDml && expectedRows != null) {
                        if (totalRows > expectedRows) {
                            throw new RuntimeException(String.format("SQL Lint Error: Estimated affected rows (%d) exceeds the expected maximum (%d) for query: %s", totalRows, expectedRows, trimmed));
                        }
                    } else if (isDml && totalRows > 1000) {
                        throw new RuntimeException(String.format("SQL Lint Error: Estimated affected rows (%d) exceeds the hard limit (1000) for query: %s", totalRows, trimmed));
                    }
                }
            }
            return true;
        } catch (Exception e) {
            if (e instanceof RuntimeException && e.getMessage() != null && e.getMessage().startsWith("SQL Lint Error:")) {
                throw (RuntimeException) e;
            }
            log.warn("SQL Lint EXPLAIN connection warning (host unreachable or timeout, proceeding with ticket): {}", e.getMessage());
            return true;
        }
    }
}
