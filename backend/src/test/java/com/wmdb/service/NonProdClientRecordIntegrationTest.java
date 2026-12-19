package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 端到端集成测试（真实 MySQL 8 + Spring Boot）：
 * 1. 非生产环境（SIT / UAT）本地直连客户端上报变更留痕 -> 默认审核通过（EXECUTED），工作台与详情均正确回显；
 * 2. 生产环境（PROD）调用免审留痕通道 -> 强制抛出 A0403 拒绝；
 * 3. 全局非生产免审留痕策略开启后，SIT/UAT 路由自动标记 autoExecute=true & recordOnly=true，PROD 永不自动通过。
 */
@SpringBootTest
@ActiveProfiles("test")
class NonProdClientRecordIntegrationTest {

    @Autowired
    private TicketService ticketService;
    @Autowired
    private SystemConfigService systemConfigService;
    @Autowired
    private WorkflowTemplateService workflowTemplateService;
    @Autowired
    private DbInstanceMapper dbInstanceMapper;
    @Autowired
    private SqlTicketMapper sqlTicketMapper;
    @Autowired
    private SqlTicketDetailMapper sqlTicketDetailMapper;
    @Autowired
    private TicketOperationLogMapper ticketOperationLogMapper;
    @Autowired
    private SqlAuditLogMapper sqlAuditLogMapper;

    private final List<Long> createdTicketIds = new ArrayList<>();
    private final List<Long> createdInstanceIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        // Restore default policy so other tests see clean state
        systemConfigService.updateNonProdPolicy(SystemConfigService.buildDefaultNonProdPolicy());
        for (Long tid : createdTicketIds) {
            sqlAuditLogMapper.delete(new QueryWrapper<SqlAuditLog>().eq("ticket_id", tid));
            ticketOperationLogMapper.delete(new QueryWrapper<TicketOperationLog>().eq("ticket_id", tid));
            sqlTicketDetailMapper.delete(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", tid));
            sqlTicketMapper.deleteById(tid);
        }
        for (Long iid : createdInstanceIds) {
            dbInstanceMapper.deleteById(iid);
        }
        createdTicketIds.clear();
        createdInstanceIds.clear();
    }

    @Test
    void sitAndUatLocalClientRecordAutoApprovesAndShowsInWorkbench() {
        SqlTicket ticket = ticketService.recordNonProdClientChange(
                "admin",
                null,
                "sit-order-local",
                "mysql",
                "SIT",
                "orders_sit",
                "DML_CHANGE",
                "", // blank reason should auto-fill default
                "UPDATE orders SET status = 2 WHERE id = 1001;",
                null,
                1,
                18L,
                "EXECUTED",
                "Pacer Desktop"
        );
        assertNotNull(ticket);
        assertNotNull(ticket.getId());
        createdTicketIds.add(ticket.getId());

        assertEquals("EXECUTED", ticket.getStatus());
        assertEquals(0L, ticket.getInstanceId());
        assertEquals(TicketService.AUTO_RECORD_WINDOW, ticket.getExecutionWindow());
        assertNotNull(ticket.getReason());
        assertTrue(ticket.getReason().contains("SIT"));

        Map<String, Object> detail = ticketService.getTicketDetail(ticket.getId(), "admin");
        assertNotNull(detail);
        assertEquals("SIT", detail.get("env"));
        assertEquals("[本地直连] sit-order-local", detail.get("instanceName"));
        assertEquals("mysql", detail.get("dbType"));

        List<TicketOperationLog> logs = ticketService.getTicketLogs(ticket.getId());
        assertTrue(logs.stream().anyMatch(l -> "AUTO_APPROVE".equals(l.getOperationType())));

        Map<String, Object> wb = ticketService.getTicketWorkbench("admin", 1, 20, "ALL", null, null, "sit-order-local");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recs = (List<Map<String, Object>>) wb.get("records");
        assertNotNull(recs);
        assertTrue(recs.stream().anyMatch(r -> String.valueOf(ticket.getId()).equals(r.get("id"))
                && "SIT".equals(r.get("env"))
                && "[本地直连] sit-order-local".equals(r.get("instanceName"))));
    }

    @Test
    void prodIsStrictlyRejectedFromRecordOnlyChannel() {
        BusinessException ex = assertThrows(BusinessException.class, () ->
                ticketService.recordNonProdClientChange(
                        "admin",
                        null,
                        "prod-core-db",
                        "mysql",
                        "PROD",
                        "core_db",
                        "DML_CHANGE",
                        "企图绕过生产审批",
                        "UPDATE users SET vip = 1 WHERE id = 1;",
                        null,
                        1,
                        10L,
                        "EXECUTED",
                        "Pacer Desktop"
                ));
        assertEquals("A0403", ex.getCode());
    }

    @Test
    void globalNonProdRecordOnlyPolicyRoutesSitAsAutoExecuteRecordOnly() {
        DbInstance sitInst = new DbInstance();
        sitInst.setTenantId("1");
        sitInst.setName("sit-policy-it-" + UUID.randomUUID().toString().substring(0, 8));
        sitInst.setDbType("mysql");
        sitInst.setHost("127.0.0.1");
        sitInst.setPort(3306);
        sitInst.setEnv("SIT");
        sitInst.setStatus("APPROVED");
        dbInstanceMapper.insert(sitInst);
        createdInstanceIds.add(sitInst.getId());

        DbInstance prodInst = new DbInstance();
        prodInst.setTenantId("1");
        prodInst.setName("prod-policy-it-" + UUID.randomUUID().toString().substring(0, 8));
        prodInst.setDbType("mysql");
        prodInst.setHost("127.0.0.1");
        prodInst.setPort(3306);
        prodInst.setEnv("PROD");
        prodInst.setStatus("APPROVED");
        dbInstanceMapper.insert(prodInst);
        createdInstanceIds.add(prodInst.getId());

        systemConfigService.updateNonProdPolicy(SystemConfigService.NonProdGovernancePolicyDTO.builder()
                .autoApproveNonProdEnabled(true)
                .recordClientChangesEnabled(true)
                .recordOnlyMode(true)
                .blockOnAuditError(true)
                .autoApproveEnvs(List.of("SIT", "UAT", "PROD"))
                .build());

        RoutingPreviewDTO sitPreview = workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                .instanceId(sitInst.getId())
                .ticketType("DML_CHANGE")
                .expectedRows(5)
                .sqlSnippet("UPDATE orders SET status = 1 WHERE id = 1;")
                .build());
        assertTrue(Boolean.TRUE.equals(sitPreview.getAutoExecute()));
        assertTrue(Boolean.TRUE.equals(sitPreview.getRecordOnly()));

        RoutingPreviewDTO prodPreview = workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                .instanceId(prodInst.getId())
                .ticketType("DML_CHANGE")
                .expectedRows(5)
                .sqlSnippet("UPDATE orders SET status = 1 WHERE id = 1;")
                .build());
        assertFalse(Boolean.TRUE.equals(prodPreview.getAutoExecute()));
        assertFalse(Boolean.TRUE.equals(prodPreview.getRecordOnly()));
    }
}
