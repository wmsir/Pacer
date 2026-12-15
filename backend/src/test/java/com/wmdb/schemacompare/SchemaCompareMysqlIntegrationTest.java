package com.wmdb.schemacompare;

import com.wmdb.rollback.SqlDialect;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 在 CI 的 MySQL 上建两个结构不同的库，对比后把生成的 DDL 执行到目标库，再次对比应当没有差异。
 */
class SchemaCompareMysqlIntegrationTest {

    private Connection open() throws Exception {
        String url = System.getenv("WMDB_DB_URL");
        assumeTrue(url != null && url.startsWith("jdbc:mysql:"), "需要 MySQL（WMDB_DB_URL）");
        String serverUrl = url.replaceFirst("(jdbc:mysql://[^/]+)/[^?]*", "$1/");
        return DriverManager.getConnection(serverUrl, System.getenv("WMDB_DB_USERNAME"), System.getenv("WMDB_DB_PASSWORD"));
    }

    @Test
    void generatedDdlMakesTargetMatchSource() throws Exception {
        try (Connection c = open(); Statement st = c.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS pacer_it_src");
            st.execute("DROP DATABASE IF EXISTS pacer_it_tgt");
            st.execute("CREATE DATABASE pacer_it_src");
            st.execute("CREATE DATABASE pacer_it_tgt");
            st.execute("CREATE TABLE pacer_it_src.t_user (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR(64) NOT NULL COMMENT '姓名', "
                    + "email VARCHAR(128) NULL, status TINYINT NOT NULL DEFAULT 1, created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                    + "note VARCHAR(20) DEFAULT 'it''s', PRIMARY KEY (id), UNIQUE KEY uk_email (email), KEY idx_status_created (status, created_at)) COMMENT='用户'");
            st.execute("CREATE TABLE pacer_it_src.t_order (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, amount DECIMAL(12,2) NOT NULL DEFAULT 0.00, KEY idx_user (user_id))");
            st.execute("CREATE TABLE pacer_it_tgt.t_user (id BIGINT NOT NULL AUTO_INCREMENT, name VARCHAR(32) NOT NULL, legacy INT, "
                    + "status TINYINT NOT NULL DEFAULT 0, PRIMARY KEY (id), KEY idx_legacy (legacy))");
            st.execute("CREATE TABLE pacer_it_tgt.t_tmp (id INT)");

            List<SchemaModel.Table> src = SchemaLoader.load(c, "mysql", "pacer_it_src", 100);
            List<SchemaModel.Table> tgt = SchemaLoader.load(c, "mysql", "pacer_it_tgt", 100);
            SchemaDiff diff = SchemaDiffer.compare(src, tgt);
            assertEquals(1, diff.summary().addedTables());
            assertEquals(1, diff.summary().removedTables());
            assertEquals(1, diff.summary().modifiedTables());

            List<SyncDdlGenerator.TableDdl> ddl = SyncDdlGenerator.generate(diff, SqlDialect.MYSQL, true);
            c.setCatalog("pacer_it_tgt");
            try (Statement tst = c.createStatement()) {
                for (SyncDdlGenerator.TableDdl t : ddl) {
                    for (String s : t.statements()) {
                        assertFalse(s.startsWith("--"), s);
                        tst.execute(s.substring(0, s.length() - 1));
                    }
                }
            }

            SchemaDiff after = SchemaDiffer.compare(SchemaLoader.load(c, "mysql", "pacer_it_src", 100),
                    SchemaLoader.load(c, "mysql", "pacer_it_tgt", 100));
            assertTrue(after.tables().isEmpty(), () -> "仍有差异：" + SchemaCompareService.describeAll(after));
            assertEquals(2, after.summary().sameTables());
        }
    }
}
