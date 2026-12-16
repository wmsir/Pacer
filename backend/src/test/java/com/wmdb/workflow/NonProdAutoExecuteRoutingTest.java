package com.wmdb.workflow;

import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.WorkflowTemplateMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.RoutingPreviewDTO;
import com.wmdb.model.RoutingPreviewRequestDTO;
import com.wmdb.model.WorkflowTemplate;
import com.wmdb.service.WorkflowTemplateService;
import com.wmdb.utils.DeployEnv;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 测试环境“配置了指定审批流即自动通过并执行”的路由判定。
 */
@SpringBootTest
@ActiveProfiles("test")
class NonProdAutoExecuteRoutingTest {

    @Autowired
    private WorkflowTemplateService workflowTemplateService;
    @Autowired
    private WorkflowTemplateMapper workflowTemplateMapper;
    @Autowired
    private DbInstanceMapper dbInstanceMapper;

    private final List<Long> templateIds = new ArrayList<>();
    private final List<Long> instanceIds = new ArrayList<>();

    @AfterEach
    void cleanup() {
        templateIds.forEach(workflowTemplateMapper::deleteById);
        instanceIds.forEach(dbInstanceMapper::deleteById);
        templateIds.clear();
        instanceIds.clear();
    }

    private DbInstance instance(String env) {
        DbInstance inst = new DbInstance();
        inst.setTenantId("1");
        inst.setName("auto-exec-it-" + UUID.randomUUID().toString().substring(0, 8));
        inst.setDbType("mysql");
        inst.setHost("127.0.0.1");
        inst.setPort(3306);
        inst.setEnv(env);
        inst.setStatus("APPROVED");
        dbInstanceMapper.insert(inst);
        instanceIds.add(inst.getId());
        return inst;
    }

    /** 绑定到具体实例的审批流（路由第 1 优先级：目标库/实例细化绑定） */
    private WorkflowTemplate templateFor(DbInstance inst, boolean autoExecute) {
        WorkflowTemplate tpl = WorkflowTemplate.builder()
                .tenantId("1")
                .templateName("自动执行IT-" + UUID.randomUUID().toString().substring(0, 8))
                .flowType("ALL")
                .targetDatabases("[\"" + inst.getName() + "\"]")
                .nodeConfig("[{\"step\":1,\"nodeName\":\"DBA 审核\",\"role\":\"DBA\"}]")
                .status(1)
                .autoExecuteNonProd(autoExecute)
                .createTime(new Date())
                .updateTime(new Date())
                .build();
        workflowTemplateService.saveTemplate(tpl);
        templateIds.add(tpl.getId());
        return tpl;
    }

    private RoutingPreviewDTO route(DbInstance inst) {
        return workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                .instanceId(inst.getId()).ticketType("DML_CHANGE").expectedRows(10)
                .sqlSnippet("UPDATE t SET a = 1 WHERE id = 1").build());
    }

    @Test
    void testEnvWithSwitchOnAutoExecutes() {
        DbInstance inst = instance("TEST");
        WorkflowTemplate tpl = templateFor(inst, true);

        RoutingPreviewDTO dto = route(inst);
        assertEquals(tpl.getId(), dto.getTemplateId(), "应命中为该实例配置的审批流");
        assertTrue(dto.getAutoExecute());
        assertTrue(dto.getRoutingReason().contains("自动审批通过并执行"));
        assertTrue(dto.getNodes().stream().anyMatch(n -> "测试环境自动审批通过".equals(n.getNodeName())));
    }

    @Test
    void testEnvWithSwitchOffNeedsManualApproval() {
        DbInstance inst = instance("DEV");
        WorkflowTemplate tpl = templateFor(inst, false);

        RoutingPreviewDTO dto = route(inst);
        assertEquals(tpl.getId(), dto.getTemplateId());
        assertFalse(dto.getAutoExecute());
        assertTrue(dto.getRoutingReason().contains("未开启"));
    }

    @Test
    void productionNeverAutoExecutesEvenWithSwitchOn() {
        for (String env : new String[]{"PROD", "STAGE", ""}) {
            DbInstance inst = instance(env);
            templateFor(inst, true);
            assertFalse(route(inst).getAutoExecute(), "环境 [" + env + "] 不能自动执行");
        }
    }

    @Test
    void switchCanBeToggledWithoutEditingTheFlow() {
        DbInstance inst = instance("TEST");
        WorkflowTemplate tpl = templateFor(inst, false);
        assertFalse(route(inst).getAutoExecute());

        workflowTemplateService.setAutoExecuteNonProd(tpl.getId(), true);
        assertTrue(route(inst).getAutoExecute());

        workflowTemplateService.setAutoExecuteNonProd(tpl.getId(), false);
        assertFalse(route(inst).getAutoExecute());
    }

    @Test
    void customFlowSurvivesRestartSync() {
        DbInstance inst = instance("TEST");
        WorkflowTemplate tpl = templateFor(inst, true);

        // 模拟应用重启时的内置模板同步
        workflowTemplateService.initTableAndDefaults();

        WorkflowTemplate reloaded = workflowTemplateMapper.selectById(tpl.getId());
        assertNotNull(reloaded, "管理员自建的审批流不能在重启同步时被删除");
        assertTrue(reloaded.getAutoExecuteNonProd());
    }

    @Test
    void envClassification() {
        for (String env : new String[]{"TEST", "dev", " UAT ", "SIT", "LOCAL"}) {
            assertTrue(DeployEnv.isNonProd(env), env);
        }
        for (String env : new String[]{"PROD", "STAGE", "PRE", "", null, "测试"}) {
            assertFalse(DeployEnv.isNonProd(env), String.valueOf(env));
        }
    }
}
