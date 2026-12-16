package com.wmdb.rollback;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RollbackSqlGeneratorTest {

    private static DmlBackupPlan update(List<String> set) {
        return new DmlBackupPlan(DmlBackupPlan.Kind.UPDATE, "t_user", null, "t_user", set, "SELECT * FROM t_user");
    }

    @Test
    void deleteBecomesInsert() {
        DmlBackupPlan plan = new DmlBackupPlan(DmlBackupPlan.Kind.DELETE, "t_user", null, "t_user", List.of(), "x");
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(plan, SqlDialect.MYSQL,
                List.of("id", "name", "note"),
                List.of(),
                List.of(Arrays.asList(1L, "O'Brien", null), Arrays.asList(2L, "a\\b", "x")));
        assertNull(out.skipReason());
        assertEquals("INSERT INTO t_user (`id`, `name`, `note`) VALUES (1, 'O''Brien', NULL);", out.statements().get(0));
        assertEquals("INSERT INTO t_user (`id`, `name`, `note`) VALUES (2, 'a\\\\b', 'x');", out.statements().get(1));
    }

    @Test
    void updateRestoresOnlySetColumnsByPrimaryKey() {
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(update(List.of("NAME")), SqlDialect.MYSQL,
                List.of("id", "name", "age"), List.of("id"),
                List.of(Arrays.asList(7L, "old", 30)));
        assertEquals(List.of("UPDATE t_user SET `name` = 'old' WHERE `id` = 7;"), out.statements());
    }

    @Test
    void updateWithoutKeyIsSkipped() {
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(update(List.of("name")), SqlDialect.MYSQL,
                List.of("id", "name"), List.of(), List.of(Arrays.asList(1L, "x")));
        assertNotNull(out.skipReason());
        assertTrue(out.statements().isEmpty());
    }

    @Test
    void updateOfPrimaryKeyIsSkipped() {
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(update(List.of("id")), SqlDialect.MYSQL,
                List.of("id", "name"), List.of("id"), List.of(Arrays.asList(1L, "x")));
        assertNotNull(out.skipReason());
    }

    @Test
    void nullKeyValueIsSkipped() {
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(update(List.of("name")), SqlDialect.MYSQL,
                List.of("code", "name"), List.of("code"), List.of(Arrays.asList(null, "x")));
        assertNotNull(out.skipReason());
    }

    @Test
    void oracleLiteralsAndQuoting() {
        RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(update(List.of("AMOUNT", "UPDATED_AT")), SqlDialect.ORACLE,
                List.of("ID", "AMOUNT", "UPDATED_AT"), List.of("ID"),
                List.of(Arrays.asList(new BigDecimal("10"), new BigDecimal("12.50"), Timestamp.valueOf("2026-01-02 03:04:05"))));
        assertEquals("UPDATE t_user SET \"AMOUNT\" = 12.50, \"UPDATED_AT\" = TO_TIMESTAMP('2026-01-02 03:04:05.000000', 'YYYY-MM-DD HH24:MI:SS.FF6') WHERE \"ID\" = 10;",
                out.statements().get(0));
    }

    @Test
    void literalsForBinaryAndBoolean() {
        assertEquals("X'00ff'", SqlLiteral.of(new byte[]{0, (byte) 0xff}, SqlDialect.MYSQL));
        assertEquals("decode('00ff', 'hex')", SqlLiteral.of(new byte[]{0, (byte) 0xff}, SqlDialect.POSTGRES));
        assertEquals("TRUE", SqlLiteral.of(true, SqlDialect.POSTGRES));
        assertEquals("1", SqlLiteral.of(true, SqlDialect.MYSQL));
        assertEquals("'it''s'", SqlLiteral.of("it's", SqlDialect.POSTGRES));
        assertEquals("'a\\b'", SqlLiteral.of("a\\b", SqlDialect.POSTGRES));
    }
}
