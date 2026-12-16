package com.wmdb.rollback;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在 CI 提供的 MySQL 上真实执行 UPDATE / DELETE，再执行自动生成的回滚脚本，确认数据恢复原样。
 * 没有 WMDB_DB_URL 环境变量时跳过。
 */
class DmlBackupSessionIntegrationTest {

    private static final String DB = "pacer_it_rollback";

    private Connection open() throws Exception {
        String url = System.getenv("WMDB_DB_URL");
        assumeTrue(url != null && url.startsWith("jdbc:mysql:"), "需要 MySQL（WMDB_DB_URL）");
        String serverUrl = url.replaceFirst("(jdbc:mysql://[^/]+)/[^?]*", "$1/");
        Connection c = DriverManager.getConnection(serverUrl, System.getenv("WMDB_DB_USERNAME"), System.getenv("WMDB_DB_PASSWORD"));
        try (Statement st = c.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS " + DB);
        }
        c.setCatalog(DB);
        return c;
    }

    @BeforeEach
    void setUp() throws Exception {
        try (Connection c = open(); Statement st = c.createStatement()) {
            st.execute("DROP TABLE IF EXISTS t_account");
            st.execute("CREATE TABLE t_account (id BIGINT PRIMARY KEY, name VARCHAR(50), balance DECIMAL(10,2), note TEXT, updated_at DATETIME(3))");
            st.execute("INSERT INTO t_account VALUES (1, 'O''Brien', 10.50, 'a\\\\b', '2026-01-01 08:00:00.123'), "
                    + "(2, '张三', 20.00, NULL, '2026-01-02 09:00:00'), (3, 'keep', 30.00, 'x', NULL)");
        }
    }

    private String snapshot(Connection c) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM t_account ORDER BY id")) {
            while (rs.next()) {
                for (int i = 1; i <= 5; i++) {
                    sb.append(rs.getString(i)).append('|');
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    private void runScript(Connection c, String script) throws Exception {
        try (Statement st = c.createStatement()) {
            for (String line : script.split("\n")) {
                String s = line.trim();
                if (s.isEmpty() || s.startsWith("--")) {
                    continue;
                }
                st.execute(s.endsWith(";") ? s.substring(0, s.length() - 1) : s);
            }
        }
    }

    @Test
    void updateAndDeleteCanBeRolledBack() throws Exception {
        try (Connection c = open()) {
            String before = snapshot(c);
            DmlBackupService.Session session = new DmlBackupService.Session("mysql", 1000, 5000);

            int updated = session.execute(c, "UPDATE t_account SET balance = balance * 2, note = 'changed', updated_at = NOW() WHERE id IN (1, 2)", 30);
            assertEquals(2, updated);
            int deleted = session.execute(c, "DELETE FROM t_account WHERE id = 3", 30);
            assertEquals(1, deleted);
            session.execute(c, "UPDATE t_account SET name = 'x' WHERE id = 1 LIMIT 1", 30);
            assertTrue(c.getAutoCommit(), "执行后应恢复自动提交");
            assertNotEquals(before, snapshot(c));

            String script = session.buildScript(99L);
            assertEquals(2, session.getBackedUpStatements());
            assertEquals(1, session.getSkippedStatements());
            assertEquals(3, session.getTotalRows());
            assertTrue(script.contains("未自动备份"), script);

            // 先手工撤销没有备份的那条，再执行自动脚本
            try (Statement st = c.createStatement()) {
                st.execute("UPDATE t_account SET name = 'O''Brien' WHERE id = 1");
            }
            runScript(c, script);
            assertEquals(before, snapshot(c));
        }
    }

    @Test
    void tooManyRowsIsNotBackedUpButStillExecuted() throws Exception {
        try (Connection c = open()) {
            DmlBackupService.Session session = new DmlBackupService.Session("mysql", 2, 5000);
            int n = session.execute(c, "DELETE FROM t_account", 30);
            assertEquals(3, n);
            assertEquals(0, session.getBackedUpStatements());
            assertTrue(session.buildScript(1L).contains("超过备份上限"));
        }
    }

    @Test
    void failedStatementIsRolledBackAndRethrown() throws Exception {
        try (Connection c = open()) {
            DmlBackupService.Session session = new DmlBackupService.Session("mysql", 100, 5000);
            assertThrows(Exception.class, () -> session.execute(c, "UPDATE t_account SET no_such_col = 1 WHERE id = 1", 30));
            assertTrue(c.getAutoCommit());
            assertEquals(0, session.getBackedUpStatements());
        }
    }
}
