package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.PrivilegeGuard;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Wave 4 离线单测：覆盖 B7 / F3（真实可配置审批流：多级、指定人、会签/或签、SLA 超时升级）与 F2（库表级限时查询权限申请与 AST 拦截）。
 */
class Wave4WorkflowAndQueryAccessTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void f3_parsesArbitraryStagesWithUserAndCountersignAndTimeoutFromNodeConfig() {
        WorkflowRuntimeEngine engine = new WorkflowRuntimeEngine(
                mock(TicketApprovalStageMapper.class),
                mock(WorkflowTemplateMapper.class),
                mock(SysUserMapper.class),
                mock(ResourceGroupMapper.class),
                mock(SqlTicketMapper.class),
                mock(TicketOperationLogMapper.class),
                mock(UserDisplayNameService.class),
                objectMapper,
                mock(ApplicationEventPublisher.class)
        );

        WorkflowTemplate customTpl = WorkflowTemplate.builder()
                .id(99L)
                .templateName("自定义核心发布审批流") // 不含“三级”或“四级”字样
                .nodeConfig("["
                        + "{\"step\":1,\"nodeName\":\"自动预检\",\"approverType\":\"SYSTEM\",\"role\":\"SYSTEM\"},"
                        + "{\"step\":2,\"nodeName\":\"双人会签复核\",\"approverType\":\"USER\",\"approverValue\":\"alice,bob\",\"approvalMode\":\"COUNTERSIGN\",\"timeoutMinutes\":60,\"escalateToRole\":\"ADMIN\"},"
                        + "{\"step\":3,\"nodeName\":\"资源组DBA终审\",\"approverType\":\"RG_DBA_LEAD\",\"approvalMode\":\"ORSIGN\",\"timeoutMinutes\":30}"
                        + "]")
                .build();

        List<WorkflowRuntimeEngine.StageBlueprint> bps = engine.resolveStageBlueprints(customTpl, 50, false);
        assertEquals(3, bps.size());
        assertEquals("SYSTEM", bps.get(0).getApproverType());
        assertEquals("USER", bps.get(1).getApproverType());
        assertEquals("alice,bob", bps.get(1).getApproverValue());
        assertEquals("COUNTERSIGN", bps.get(1).getApprovalMode());
        assertEquals(60, bps.get(1).getTimeoutMinutes());
        assertEquals("RG_DBA_LEAD", bps.get(2).getApproverType());
    }

    @Test
    void f3_countersignRequiresAllDesigneesBeforeAdvancingToNextStage() {
        TicketApprovalStageMapper stageMapper = mock(TicketApprovalStageMapper.class);
        WorkflowRuntimeEngine engine = new WorkflowRuntimeEngine(
                stageMapper,
                mock(WorkflowTemplateMapper.class),
                mock(SysUserMapper.class),
                mock(ResourceGroupMapper.class),
                mock(SqlTicketMapper.class),
                mock(TicketOperationLogMapper.class),
                mock(UserDisplayNameService.class),
                objectMapper,
                mock(ApplicationEventPublisher.class)
        );

        TicketApprovalStage s1 = TicketApprovalStage.builder()
                .id(1L).ticketId(500L).stageOrder(1).stageName("双人会签")
                .approverType("USER").approverValue("alice,bob")
                .approvalMode("COUNTERSIGN")
                .requiredApprovers("[\"alice\",\"bob\"]")
                .approvedBy("[]")
                .status("ACTIVE")
                .build();
        TicketApprovalStage s2 = TicketApprovalStage.builder()
                .id(2L).ticketId(500L).stageOrder(2).stageName("DBA 终审")
                .approverType("ROLE").approverValue("DBA")
                .approvalMode("ORSIGN")
                .requiredApprovers("[\"dba_wang\"]")
                .approvedBy("[]")
                .status("PENDING")
                .build();

        when(stageMapper.selectList(any())).thenReturn(List.of(s1, s2));

        SqlTicket ticket = new SqlTicket();
        ticket.setId(500L);
        DbInstance inst = new DbInstance();
        inst.setId(1L);

        // 非指定人 charlie 不能审批
        SysUser charlie = new SysUser();
        charlie.setUsername("charlie");
        assertThrows(BusinessException.class, () ->
                engine.advanceStage(ticket, null, inst, charlie, List.of("DEV_LEAD"), "ok"));

        // 第一位会签人 alice 审批通过 -> 本阶段尚未完成，仍等待 bob
        SysUser alice = new SysUser();
        alice.setUsername("alice");
        WorkflowRuntimeEngine.StageAdvanceResult r1 = engine.advanceStage(ticket, null, inst, alice, List.of("DEV_LEAD"), "alice同意");
        assertFalse(r1.isStageCompleted());
        assertFalse(r1.isAllStagesCompleted());
        assertEquals(1, r1.getCountersignPendingCount());
        assertEquals(List.of("bob"), r1.getWaitingApprovers());
        assertEquals("ACTIVE", s1.getStatus());

        // 第二位会签人 bob 审批通过 -> s1 完成并自动激活 s2
        SysUser bob = new SysUser();
        bob.setUsername("bob");
        WorkflowRuntimeEngine.StageAdvanceResult r2 = engine.advanceStage(ticket, null, inst, bob, List.of("DEV_LEAD"), "bob同意");
        assertTrue(r2.isStageCompleted());
        assertFalse(r2.isAllStagesCompleted());
        assertEquals("DBA 终审", r2.getNextStageName());
        assertEquals("APPROVED", s1.getStatus());
        assertEquals("ACTIVE", s2.getStatus());

        // 终审 DBA 通过 -> 全流程结束
        SysUser dba = new SysUser();
        dba.setUsername("dba_wang");
        WorkflowRuntimeEngine.StageAdvanceResult r3 = engine.advanceStage(ticket, null, inst, dba, List.of("DBA"), "终审放行");
        assertTrue(r3.isStageCompleted());
        assertTrue(r3.isAllStagesCompleted());
        assertEquals("APPROVED", s2.getStatus());
    }

    @Test
    void f2_tableQueryAccessExtractsTablesAndEnforcesActiveGrants() {
        Set<String> tables = QueryAccessService.extractReferencedTables(
                "SELECT o.id, u.name FROM orders o JOIN users u ON o.user_id = u.id WHERE o.status = 1", "mysql");
        assertEquals(Set.of("orders", "users"), tables);

        QueryAccessRequestMapper qaMapper = mock(QueryAccessRequestMapper.class);
        PrivilegeGuard guard = mock(PrivilegeGuard.class);

        QueryAccessService qaService = new QueryAccessService(qaMapper, mock(DbInstanceService.class), guard, objectMapper);
        SysUser dev = new SysUser();
        dev.setUsername("dev_zhang");
        DbInstance inst = new DbInstance();
        inst.setId(7L);
        inst.setInstanceConfig("{\"execParams\":{\"requireTableQueryGrant\":true}}");

        // 仅获授 orders 表，查询 orders + users 应被拦截
        QueryAccessRequest grant = QueryAccessRequest.builder()
                .applicantUsername("dev_zhang")
                .instanceId(7L)
                .dbName("app_db")
                .tableNames("[\"orders\"]")
                .status("APPROVED")
                .expiresAt(new Date(System.currentTimeMillis() + 3600_000L))
                .build();
        when(qaMapper.selectList(any())).thenReturn(List.of(grant));

        assertDoesNotThrow(() -> qaService.enforceTableQueryAccess(dev, inst, "app_db", "SELECT * FROM orders LIMIT 10", "mysql"));

        BusinessException blocked = assertThrows(BusinessException.class, () ->
                qaService.enforceTableQueryAccess(dev, inst, "app_db",
                        "SELECT o.id, u.name FROM orders o JOIN users u ON o.user_id = u.id", "mysql"));
        assertTrue(blocked.getMessage().contains("users"));
    }
}
