package com.wmdb.query;

import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.mapper.SavedQueryMapper;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SavedQuery;
import com.wmdb.model.SysUser;
import com.wmdb.service.SavedQueryService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class SavedQueryServiceTest {

    @Autowired
    private SavedQueryService savedQueryService;

    @Autowired
    private SavedQueryMapper savedQueryMapper;

    @Autowired
    private QueryAuditLogMapper queryAuditLogMapper;

    private static SysUser user(long id) {
        SysUser u = new SysUser();
        u.setId(id);
        u.setUsername("it_user_" + id);
        return u;
    }

    @Test
    void savedQueriesArePrivateToTheirOwner() {
        SysUser alice = user(9_100_001L);
        SysUser bob = user(9_100_002L);

        SavedQuery q = savedQueryService.create(alice, "", "SELECT *\n  FROM orders WHERE status = 'PAID'", 1L, "app");
        assertNotNull(q.getId());
        assertEquals("SELECT * FROM orders WHERE status = 'PAID'", q.getTitle());

        assertTrue(savedQueryService.list(alice, null).stream().anyMatch(s -> s.getId().equals(q.getId())));
        assertTrue(savedQueryService.list(alice, "orders").stream().anyMatch(s -> s.getId().equals(q.getId())));
        assertTrue(savedQueryService.list(bob, null).stream().noneMatch(s -> s.getId().equals(q.getId())));

        BusinessException e1 = assertThrows(BusinessException.class,
                () -> savedQueryService.update(bob, q.getId(), "x", "SELECT 1", null, null));
        assertEquals("A0404", e1.getCode());
        assertThrows(BusinessException.class, () -> savedQueryService.delete(bob, q.getId()));

        SavedQuery renamed = savedQueryService.update(alice, q.getId(), "已支付订单", "SELECT 1", null, " ");
        assertEquals("已支付订单", renamed.getTitle());
        assertNull(renamed.getDbName());

        savedQueryService.delete(alice, q.getId());
        assertNull(savedQueryMapper.selectById(q.getId()));
    }

    @Test
    void rejectsEmptySql() {
        SysUser alice = user(9_100_003L);
        assertThrows(BusinessException.class, () -> savedQueryService.create(alice, "空", "   ", null, null));
        assertThrows(BusinessException.class, () -> savedQueryService.create(null, "x", "SELECT 1", null, null));
    }

    @Test
    void myHistoryOnlyReturnsOwnRecords() {
        SysUser alice = user(9_100_004L);
        SysUser bob = user(9_100_005L);
        String marker = "pacer_it_marker_" + System.nanoTime();
        insertLog(alice, "SELECT '" + marker + "' AS a");
        insertLog(bob, "SELECT '" + marker + "' AS b");

        Map<String, Object> page = savedQueryService.myHistory(alice, marker, 1, 30);
        @SuppressWarnings("unchecked")
        List<QueryAuditLog> records = (List<QueryAuditLog>) page.get("records");
        assertEquals(1, records.size());
        assertTrue(records.get(0).getSqlText().contains("AS a"));
        assertEquals(1L, ((Number) page.get("total")).longValue());
    }

    private void insertLog(SysUser u, String sql) {
        QueryAuditLog log = new QueryAuditLog();
        log.setUserId(u.getId());
        log.setUsername(u.getUsername());
        log.setInstanceId(1L);
        log.setInstanceName("it");
        log.setDbName("app");
        log.setOpType("QUERY");
        log.setSqlText(sql);
        log.setCostMs(3L);
        log.setResultRows(1);
        log.setStatus("SUCCESS");
        log.setCreateTime(new Date());
        queryAuditLogMapper.insert(log);
    }
}
