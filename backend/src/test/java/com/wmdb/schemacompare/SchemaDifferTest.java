package com.wmdb.schemacompare;

import com.wmdb.rollback.SqlDialect;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SchemaDifferTest {

    private static SchemaModel.Column col(String n, String type, boolean nullable, String def) {
        return new SchemaModel.Column(n, type, nullable, def, "", "");
    }

    private static SchemaModel.Table table(String n, List<SchemaModel.Column> cols, List<String> pk, List<SchemaModel.Index> idx) {
        return new SchemaModel.Table(n, cols, pk, idx, "", null);
    }

    private final SchemaModel.Table srcUser = table("t_user",
            List.of(col("id", "bigint", false, null), col("name", "varchar(64)", false, null),
                    col("email", "varchar(128)", true, null), col("status", "tinyint", false, "1")),
            List.of("id"),
            List.of(new SchemaModel.Index("uk_email", true, List.of("email"))));

    private final SchemaModel.Table tgtUser = table("T_USER",
            List.of(col("id", "bigint(20)", false, null), col("name", "varchar(32)", false, null),
                    col("legacy", "int", true, null)),
            List.of("id"),
            List.of(new SchemaModel.Index("idx_legacy", false, List.of("legacy"))));

    @Test
    void detectsAddedRemovedAndModified() {
        SchemaModel.Table onlySrc = table("t_order", List.of(col("id", "bigint", false, null)), List.of("id"), List.of());
        SchemaModel.Table onlyTgt = table("t_tmp", List.of(col("id", "int", false, null)), List.of(), List.of());
        SchemaModel.Table same = table("t_same", List.of(col("id", "int", false, null)), List.of("id"), List.of());
        SchemaDiff diff = SchemaDiffer.compare(List.of(srcUser, onlySrc, same), List.of(tgtUser, onlyTgt, same));

        SchemaDiff.Summary s = diff.summary();
        assertEquals(1, s.addedTables());
        assertEquals(1, s.removedTables());
        assertEquals(1, s.modifiedTables());
        assertEquals(1, s.sameTables());

        SchemaDiff.TableDiff user = diff.tables().stream().filter(t -> t.type() == SchemaDiff.ChangeType.MODIFIED).findFirst().orElseThrow();
        // bigint(20) 与 bigint 视为相同，id 不应被视为修改
        assertTrue(user.columns().stream().noneMatch(c -> c.column().equals("id")));
        assertTrue(user.columns().stream().anyMatch(c -> c.column().equals("name") && c.type() == SchemaDiff.ChangeType.MODIFIED));
        assertTrue(user.columns().stream().anyMatch(c -> c.column().equals("email") && c.type() == SchemaDiff.ChangeType.ADDED
                && "name".equals(c.afterColumn())));
        assertTrue(user.columns().stream().anyMatch(c -> c.column().equals("legacy") && c.type() == SchemaDiff.ChangeType.REMOVED));
        assertEquals(2, user.indexes().size());
        assertFalse(user.pkChanged());
    }

    @Test
    void mysqlDdlCommentsOutDropsByDefault() {
        SchemaDiff diff = SchemaDiffer.compare(List.of(srcUser), List.of(tgtUser));
        String script = SyncDdlGenerator.toScript(SyncDdlGenerator.generate(diff, SqlDialect.MYSQL, false), null);
        assertTrue(script.contains("-- [需确认后执行] ALTER TABLE `t_user` DROP INDEX `idx_legacy`;"), script);
        assertTrue(script.contains("ALTER TABLE `t_user` MODIFY COLUMN `name` varchar(64) NOT NULL;"), script);
        assertTrue(script.contains("ALTER TABLE `t_user` ADD COLUMN `email` varchar(128) DEFAULT NULL AFTER `name`;"), script);
        assertTrue(script.contains("ALTER TABLE `t_user` ADD COLUMN `status` tinyint NOT NULL DEFAULT 1 AFTER `email`;"), script);
        assertTrue(script.contains("-- [需确认后执行] ALTER TABLE `t_user` DROP COLUMN `legacy`;"), script);
        assertTrue(script.contains("ALTER TABLE `t_user` ADD UNIQUE INDEX `uk_email` (`email`);"), script);
        // 删除旧索引排在新增字段之前，新增索引排在最后
        assertTrue(script.indexOf("DROP INDEX") < script.indexOf("ADD COLUMN `email`"));
        assertTrue(script.indexOf("ADD UNIQUE INDEX") > script.indexOf("DROP COLUMN"));

        String withDrops = SyncDdlGenerator.toScript(SyncDdlGenerator.generate(diff, SqlDialect.MYSQL, true), null);
        assertTrue(withDrops.contains("\nALTER TABLE `t_user` DROP COLUMN `legacy`;"), withDrops);
    }

    @Test
    void newTableUsesShowCreateWithoutAutoIncrementCounter() {
        SchemaModel.Table src = new SchemaModel.Table("t_order", List.of(col("id", "bigint", false, null)), List.of("id"), List.of(), "",
                "CREATE TABLE `t_order` (\n  `id` bigint NOT NULL AUTO_INCREMENT,\n  PRIMARY KEY (`id`)\n) ENGINE=InnoDB AUTO_INCREMENT=1234 DEFAULT CHARSET=utf8mb4");
        SchemaDiff diff = SchemaDiffer.compare(List.of(src), List.of());
        List<SyncDdlGenerator.TableDdl> ddl = SyncDdlGenerator.generate(diff, SqlDialect.MYSQL, false);
        String stmt = ddl.get(0).statements().get(0);
        assertFalse(stmt.contains("AUTO_INCREMENT=1234"), stmt);
        assertTrue(stmt.contains("`id` bigint NOT NULL AUTO_INCREMENT"));
        assertTrue(stmt.endsWith(";"));
    }

    @Test
    void postgresAndOracleDdl() {
        SchemaModel.Table src = table("orders", List.of(col("id", "int8", false, null), col("amount", "numeric(12,2)", false, "0")),
                List.of("id"), List.of(new SchemaModel.Index("idx_amount", false, List.of("amount"))));
        SchemaModel.Table tgt = table("orders", List.of(col("id", "int8", false, null), col("amount", "numeric(10,2)", true, null)),
                List.of("id"), List.of());
        SchemaDiff diff = SchemaDiffer.compare(List.of(src), List.of(tgt));

        String pg = SyncDdlGenerator.toScript(SyncDdlGenerator.generate(diff, SqlDialect.POSTGRES, false), null);
        assertTrue(pg.contains("ALTER TABLE \"orders\" ALTER COLUMN \"amount\" TYPE numeric(12,2);"), pg);
        assertTrue(pg.contains("ALTER TABLE \"orders\" ALTER COLUMN \"amount\" SET DEFAULT 0;"), pg);
        assertTrue(pg.contains("ALTER TABLE \"orders\" ALTER COLUMN \"amount\" SET NOT NULL;"), pg);
        assertTrue(pg.contains("CREATE INDEX \"idx_amount\" ON \"orders\" (\"amount\");"), pg);

        String ora = SyncDdlGenerator.toScript(SyncDdlGenerator.generate(diff, SqlDialect.ORACLE, false), null);
        assertTrue(ora.contains("ALTER TABLE \"orders\" MODIFY (\"amount\" numeric(12,2) DEFAULT 0 NOT NULL);"), ora);
    }

    @Test
    void primaryKeyChange() {
        SchemaModel.Table src = table("t", List.of(col("a", "int", false, null), col("b", "int", false, null)), List.of("a", "b"), List.of());
        SchemaModel.Table tgt = table("t", List.of(col("a", "int", false, null), col("b", "int", false, null)), List.of("a"), List.of());
        SchemaDiff diff = SchemaDiffer.compare(List.of(src), List.of(tgt));
        assertTrue(diff.tables().get(0).pkChanged());
        String my = SyncDdlGenerator.toScript(SyncDdlGenerator.generate(diff, SqlDialect.MYSQL, false), null);
        assertTrue(my.indexOf("DROP PRIMARY KEY") < my.indexOf("ADD PRIMARY KEY (`a`, `b`)"), my);
    }

    @Test
    void stringDefaultsAreQuotedAndFunctionsAreNot() {
        assertEquals("'N''A'", SyncDdlGenerator.defaultLiteral(col("c", "varchar(10)", false, "N'A"), SqlDialect.MYSQL));
        assertEquals("CURRENT_TIMESTAMP", SyncDdlGenerator.defaultLiteral(col("c", "datetime", false, "CURRENT_TIMESTAMP"), SqlDialect.MYSQL));
        assertEquals("'0'", SyncDdlGenerator.defaultLiteral(col("c", "char(1)", false, "0"), SqlDialect.MYSQL));
        assertEquals("'active'::character varying", SyncDdlGenerator.defaultLiteral(col("c", "varchar(10)", false, "'active'::character varying"), SqlDialect.POSTGRES));
    }
}
