package com.wmdb.rollback;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DmlBackupPlannerTest {

    @Test
    void updateWithWhereProducesSelect() {
        DmlBackupPlanner.Result r = DmlBackupPlanner.plan("UPDATE t_user SET name = 'a', `age` = age + 1 WHERE id IN (1, 2)", "mysql");
        assertNotNull(r.plan());
        assertEquals(DmlBackupPlan.Kind.UPDATE, r.plan().kind());
        assertEquals("t_user", r.plan().tableName());
        assertEquals(List.of("name", "age"), r.plan().setColumns());
        assertTrue(r.plan().selectSql().startsWith("SELECT * FROM t_user WHERE"), r.plan().selectSql());
        assertTrue(r.plan().selectSql().contains("id IN (1, 2)"), r.plan().selectSql());
    }

    @Test
    void deleteWithSchemaPrefix() {
        DmlBackupPlanner.Result r = DmlBackupPlanner.plan("-- 清理\nDELETE FROM shop.orders WHERE status = 'X'", "mysql");
        assertNotNull(r.plan());
        assertEquals(DmlBackupPlan.Kind.DELETE, r.plan().kind());
        assertEquals("shop", r.plan().schema());
        assertEquals("orders", r.plan().tableName());
        assertEquals("shop.orders", r.plan().tableExpr());
    }

    @Test
    void deleteWithoutWhereBacksUpWholeTable() {
        DmlBackupPlanner.Result r = DmlBackupPlanner.plan("DELETE FROM tmp_log", "mysql");
        assertNotNull(r.plan());
        assertEquals("SELECT * FROM tmp_log", r.plan().selectSql());
    }

    @Test
    void quotedIdentifiersAreUnquoted() {
        DmlBackupPlanner.Result r = DmlBackupPlanner.plan("UPDATE \"APP\".\"T_USER\" SET \"NAME\" = 'x' WHERE \"ID\" = 1", "oracle");
        assertNotNull(r.plan(), r.skipReason());
        assertEquals("APP", r.plan().schema());
        assertEquals("T_USER", r.plan().tableName());
        assertEquals(List.of("NAME"), r.plan().setColumns());
    }

    @Test
    void limitAndJoinProducePreImageSelect() {
        DmlBackupPlanner.Result uLimit = DmlBackupPlanner.plan("UPDATE t SET a = 1 WHERE b = 2 ORDER BY id LIMIT 10", "mysql");
        assertNotNull(uLimit.plan(), uLimit.skipReason());
        assertTrue(uLimit.plan().selectSql().toUpperCase().contains("LIMIT 10"), uLimit.plan().selectSql());

        DmlBackupPlanner.Result uJoin = DmlBackupPlanner.plan("UPDATE a JOIN b ON a.id = b.id SET a.x = b.x WHERE b.flag = 1", "mysql");
        assertNotNull(uJoin.plan(), uJoin.skipReason());
        assertTrue(uJoin.plan().selectSql().toUpperCase().contains("JOIN"), uJoin.plan().selectSql());

        DmlBackupPlanner.Result dJoin = DmlBackupPlanner.plan("DELETE a FROM a JOIN b ON a.id = b.id WHERE b.flag = 1", "mysql");
        assertNotNull(dJoin.plan(), dJoin.skipReason());
        assertTrue(dJoin.plan().selectSql().toUpperCase().contains("JOIN"), dJoin.plan().selectSql());
    }

    @Test
    void nonDmlIsIgnored() {
        DmlBackupPlanner.Result r = DmlBackupPlanner.plan("ALTER TABLE t ADD COLUMN c INT", "mysql");
        assertFalse(r.isDml());
        assertFalse(DmlBackupPlanner.plan("INSERT INTO t VALUES (1)", "mysql").isDml());
        assertFalse(DmlBackupPlanner.plan("", "mysql").isDml());
    }
}
