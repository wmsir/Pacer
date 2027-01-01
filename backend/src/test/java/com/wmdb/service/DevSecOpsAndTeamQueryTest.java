package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.OpenApiController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.schemacompare.SchemaModel;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.security.OutboundUrlValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.client.RestTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * DevSecOps 流水线、漂移溯源、发布泳道、Online DDL 动态限流与团队共享查询库单元测试
 */
class DevSecOpsAndTeamQueryTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void initTenant() {
        TenantContextHolder.setTenantId("1");
    }

    @AfterEach
    void clearTenant() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. GitOps GitHub PR / GitLab MR SQL 审查报告 + SSRF 校验回写
    // =========================================================================

    @Test
    void gitHubPrWebhookBlocksRiskySqlWritesCommentAndCommitStatusWithSsrfGuard() throws Exception {
        GitOpsWebhookConfigMapper cfgMapper = mock(GitOpsWebhookConfigMapper.class);
        TicketService ticketService = mock(TicketService.class);
        DbCredentialCrypto crypto = mock(DbCredentialCrypto.class);
        OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
        RestTemplate restTemplate = mock(RestTemplate.class);

        GitOpsWebhookConfig cfg = new GitOpsWebhookConfig();
        cfg.setId(1L);
        cfg.setTenantId("1");
        cfg.setProvider("GITHUB");
        cfg.setRepoFullName("acme/orders-db");
        cfg.setInstanceId(10L);
        cfg.setDbName("orders");
        cfg.setSecretCipher("gh-secret");
        cfg.setApiTokenCipher("gh-token");
        cfg.setApiBaseUrl("https://api.github.com");
        cfg.setSubmitterUsername("devops");
        cfg.setEnabled(true);

        when(cfgMapper.selectOne(any())).thenReturn(cfg);
        when(crypto.isEncryptedFormat(anyString())).thenReturn(false);
        when(validator.validate(startsWith("https://api.github.com/"), eq(false))).thenReturn(null);
        when(restTemplate.postForEntity(anyString(), any(), eq(String.class))).thenReturn(ResponseEntity.ok("{}"));

        GitOpsService service = new GitOpsService(cfgMapper, ticketService, crypto, objectMapper, validator);
        service.setRestTemplate(restTemplate);

        String payload = """
                {
                  "action": "opened",
                  "repository": {"full_name": "acme/orders-db"},
                  "pull_request": {
                    "number": 88,
                    "title": "紧急清理历史订单",
                    "head": {"sha": "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0"},
                    "body": "```sql\\nDELETE FROM orders;\\nALTER TABLE orders MODIFY COLUMN amount VARCHAR(64);\\nCREATE TABLE tmp_log (msg VARCHAR(100));\\n```"
                  }
                }
                """;
        String sig = hmacSha256Hex("gh-secret", payload);

        Map<String, Object> res = service.handleGitHubWebhook(sig, "pull_request", payload);
        assertEquals(Boolean.FALSE, res.get("passed"));
        assertEquals("blocked", res.get("conclusion"));
        assertTrue(((Number) res.get("blockingCount")).intValue() >= 2);
        assertTrue(((Number) res.get("warningCount")).intValue() >= 1);
        assertTrue(((Number) res.get("score")).intValue() < 50);
        String md = String.valueOf(res.get("markdownSummary"));
        assertTrue(md.contains("| 语句# | 级别 | 维度 | 规则 | 风险说明 | 优化与修复建议 |"));
        assertTrue(md.contains("blocked"));
        assertEquals(Boolean.TRUE, res.get("commentWrittenBack"));
        assertEquals(Boolean.TRUE, res.get("commitStatusWrittenBack"));

        verify(ticketService, never()).submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(validator, atLeast(2)).validate(startsWith("https://api.github.com/"), eq(false));
        verify(restTemplate).postForEntity(contains("/issues/88/comments"), any(), eq(String.class));
        verify(restTemplate).postForEntity(contains("/statuses/a1b2c3d4e5f6"), any(), eq(String.class));

        // SSRF 阻断场景：回调指向内网地址时必须拦截，严禁发出 HTTP 请求
        reset(restTemplate, validator);
        cfg.setApiBaseUrl("http://127.0.0.1:8080");
        when(validator.validate(anyString(), eq(false))).thenReturn("禁止访问回环地址");
        Map<String, Object> ssrfRes = service.handleGitHubWebhook(sig, "pull_request", payload);
        assertEquals(Boolean.FALSE, ssrfRes.get("commentWrittenBack"));
        assertEquals(Boolean.FALSE, ssrfRes.get("commitStatusWrittenBack"));
        verify(restTemplate, never()).postForEntity(anyString(), any(), any());
    }

    @Test
    void gitLabMergeRequestHookExtractsDiffPassesCleanSqlAndSkipsClosedAction() throws Exception {
        GitOpsWebhookConfigMapper cfgMapper = mock(GitOpsWebhookConfigMapper.class);
        TicketService ticketService = mock(TicketService.class);
        DbCredentialCrypto crypto = mock(DbCredentialCrypto.class);
        OutboundUrlValidator validator = mock(OutboundUrlValidator.class);
        RestTemplate restTemplate = mock(RestTemplate.class);

        GitOpsWebhookConfig cfg = new GitOpsWebhookConfig();
        cfg.setId(2L);
        cfg.setTenantId("1");
        cfg.setProvider("GITLAB");
        cfg.setRepoFullName("fin/ledger");
        cfg.setInstanceId(12L);
        cfg.setDbName("ledger");
        cfg.setSecretCipher("gl-token-123");
        cfg.setApiTokenCipher("gl-pat");
        cfg.setApiBaseUrl("https://gitlab.example.com/api/v4");
        cfg.setSqlPathPattern(".*\\.sql$");
        cfg.setSubmitterUsername("devops");
        cfg.setEnabled(true);

        when(cfgMapper.selectOne(any())).thenReturn(cfg);
        when(crypto.isEncryptedFormat(anyString())).thenReturn(false);
        when(validator.validate(anyString(), eq(false))).thenReturn(null);
        when(restTemplate.postForEntity(anyString(), any(), eq(String.class))).thenReturn(ResponseEntity.ok("{}"));

        SqlTicket createdTicket = new SqlTicket();
        createdTicket.setId(501L);
        createdTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("devops"), eq(12L), eq("ledger"), eq("SQL_AUDIT"),
                anyString(), contains("CREATE TABLE ledger_item"), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(createdTicket);

        GitOpsService service = new GitOpsService(cfgMapper, ticketService, crypto, objectMapper, validator);
        service.setRestTemplate(restTemplate);

        String mrOpenPayload = """
                {
                  "object_kind": "merge_request",
                  "project": {"path_with_namespace": "fin/ledger"},
                  "object_attributes": {
                    "iid": 19,
                    "action": "open",
                    "title": "新增账务明细表",
                    "description": "账务初始化脚本",
                    "last_commit": {"id": "deadbeef1234567890"}
                  },
                  "changes": [
                    {
                      "new_path": "db/V2026_01.sql",
                      "diff": "@@ -0,0 +1,4 @@\\n+CREATE TABLE ledger_item (\\n+  id BIGINT NOT NULL COMMENT '主键',\\n+  amount DECIMAL(12,2) NOT NULL COMMENT '金额',\\n+  PRIMARY KEY (id)\\n+) DEFAULT CHARSET=utf8mb4 COMMENT='账务明细表';"
                    }
                  ]
                }
                """;

        Map<String, Object> res = service.handleGitLabWebhook("gl-token-123", "Merge Request Hook", mrOpenPayload);
        assertEquals(Boolean.TRUE, res.get("passed"));
        assertEquals("passed", res.get("conclusion"));
        assertEquals(100, res.get("score"));
        assertEquals(501L, res.get("ticketId"));
        assertEquals(Boolean.TRUE, res.get("commentWrittenBack"));
        assertEquals(Boolean.TRUE, res.get("commitStatusWrittenBack"));
        verify(restTemplate).postForEntity(contains("/merge_requests/19/notes"), any(), eq(String.class));
        verify(restTemplate).postForEntity(contains("/statuses/deadbeef1234567890"), any(), eq(String.class));

        // close 动作应直接跳过
        String mrClosePayload = """
                {
                  "object_kind": "merge_request",
                  "project": {"path_with_namespace": "fin/ledger"},
                  "object_attributes": {"iid": 19, "action": "close"}
                }
                """;
        Map<String, Object> skipped = service.handleGitLabWebhook("gl-token-123", "Merge Request Hook", mrClosePayload);
        assertEquals(Boolean.TRUE, skipped.get("skipped"));
    }

    // =========================================================================
    // 2. OpenAPI CI 门禁接口（POST /api/v1/openapi/sql-review-ci）
    // =========================================================================

    @Test
    void openApiSqlReviewCiEnforcesSignatureAndFailOnWarn() {
        TicketService ticketService = mock(TicketService.class);
        DbInstanceService dbInstanceService = mock(DbInstanceService.class);
        when(ticketService.getSysUserByPrincipal("ci-runner")).thenReturn(new SysUser());

        OpenApiController controller = new OpenApiController(ticketService, dbInstanceService, objectMapper);

        // 1) 高危无 WHERE UPDATE -> blocked
        byte[] badBody = "{\"dialect\":\"mysql\",\"env\":\"PROD\",\"sqlText\":\"UPDATE users SET status = 0;\"}"
                .getBytes(StandardCharsets.UTF_8);
        Result<Map<String, Object>> badRes = controller.sqlReviewCi(badBody, authedOpenApiRequest(badBody));
        assertEquals("00000", badRes.getCode());
        assertEquals(Boolean.FALSE, badRes.getData().get("passed"));
        assertEquals(1, badRes.getData().get("blockingCount"));
        assertTrue(String.valueOf(badRes.getData().get("markdownSummary")).contains("UPDATE 缺少 WHERE 条件"));

        // 2) 仅含 WARN（表缺注释）-> failOnWarn=false 时 passed=true；failOnWarn=true 时 passed=false
        byte[] warnBody = "{\"dialect\":\"mysql\",\"env\":\"PROD\",\"failOnWarn\":false,\"sqlText\":\"CREATE TABLE t_ok (id BIGINT PRIMARY KEY COMMENT '主键') DEFAULT CHARSET=utf8mb4;\"}"
                .getBytes(StandardCharsets.UTF_8);
        Result<Map<String, Object>> warnPass = controller.sqlReviewCi(warnBody, authedOpenApiRequest(warnBody));
        assertEquals("00000", warnPass.getCode());
        assertEquals(Boolean.TRUE, warnPass.getData().get("passed"));
        assertTrue(((Number) warnPass.getData().get("warningCount")).intValue() >= 1);

        byte[] warnFailBody = "{\"dialect\":\"mysql\",\"env\":\"PROD\",\"failOnWarn\":true,\"sqlText\":\"CREATE TABLE t_ok (id BIGINT PRIMARY KEY COMMENT '主键') DEFAULT CHARSET=utf8mb4;\"}"
                .getBytes(StandardCharsets.UTF_8);
        Result<Map<String, Object>> warnFail = controller.sqlReviewCi(warnFailBody, authedOpenApiRequest(warnFailBody));
        assertEquals("00000", warnFail.getCode());
        assertEquals(Boolean.FALSE, warnFail.getData().get("passed"));

        // 3) 摘要不匹配 -> A0220 拦截
        Result<Map<String, Object>> tampered = controller.sqlReviewCi(badBody, authedOpenApiRequest(warnBody));
        assertEquals("A0220", tampered.getCode());
    }

    // =========================================================================
    // 3. 结构漂移工单溯源（AUTHORIZED vs OUT_OF_BAND）+ IM 告警隔离 + 接受/修复
    // =========================================================================

    @Test
    void schemaDriftAttributesAuthorizedTicketVsOutOfBandAndIsolatesAlertErrors() throws Exception {
        SchemaBaselineMapper baselineMapper = mock(SchemaBaselineMapper.class);
        SchemaDriftRecordMapper recordMapper = mock(SchemaDriftRecordMapper.class);
        DbInstanceMapper instanceMapper = mock(DbInstanceMapper.class);
        DbInstanceService instanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        NotificationService notificationService = mock(NotificationService.class);

        SchemaModel.Table baseOrders = new SchemaModel.Table(
                "orders",
                List.of(new SchemaModel.Column("id", "bigint", false, null, "auto_increment", "主键")),
                List.of("id"), List.of(), "订单表", "CREATE TABLE `orders` (`id` bigint NOT NULL)");
        SchemaModel.Table liveOrdersChanged = new SchemaModel.Table(
                "orders",
                List.of(
                        new SchemaModel.Column("id", "bigint", false, null, "auto_increment", "主键"),
                        new SchemaModel.Column("ext_code", "varchar(64)", true, null, "", "扩展码")
                ),
                List.of("id"), List.of(), "订单表", null);

        SchemaBaseline baseline = new SchemaBaseline();
        baseline.setId(10L);
        baseline.setTenantId("1");
        baseline.setInstanceId(3L);
        baseline.setInstanceName("prod-orders");
        baseline.setDbName("shop");
        baseline.setSnapshotJson(objectMapper.writeValueAsString(List.of(baseOrders)));
        baseline.setCapturedBy("dba_wang");
        baseline.setCapturedAt(new Date(System.currentTimeMillis() - 3600_000L));

        DbInstance inst = new DbInstance();
        inst.setId(3L);
        inst.setName("prod-orders");
        inst.setDbType("mysql");
        inst.setEnv("PROD");

        SysUser dba = SysUser.builder().id(1L).username("dba_wang").role("DBA").tenantId("1").build();
        when(baselineMapper.selectById(10L)).thenReturn(baseline);
        when(instanceService.requireInstanceAccess(3L, dba)).thenReturn(inst);

        SchemaDriftService driftService = new SchemaDriftService(
                baselineMapper, recordMapper, instanceMapper, instanceService, dsManager, objectMapper) {
            @Override
            protected List<SchemaModel.Table> loadLiveTables(DbInstance instance, String dbType, String db) {
                return List.of(liveOrdersChanged);
            }
        };
        driftService.setSqlTicketMapper(ticketMapper);
        driftService.setSqlTicketDetailMapper(detailMapper);
        driftService.setNotificationService(notificationService);

        // Case A: 存在近期已执行的 DDL 工单匹配 orders 表 -> AUTHORIZED_TICKET（不触发计划外私改告警）
        SqlTicket execTicket = new SqlTicket();
        execTicket.setId(901L);
        execTicket.setTenantId("1");
        execTicket.setInstanceId(3L);
        execTicket.setDbName("shop");
        execTicket.setType("DDL_CHANGE");
        execTicket.setStatus("EXECUTED");
        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setTicketId(901L);
        detail.setSqlText("ALTER TABLE orders ADD COLUMN ext_code VARCHAR(64);");

        when(ticketMapper.selectList(any())).thenReturn(List.of(execTicket));
        when(detailMapper.selectOne(any())).thenReturn(detail);

        Map<String, Object> authRes = driftService.checkBaselineNow(dba, 10L);
        assertEquals(Boolean.TRUE, authRes.get("hasDrift"));
        assertEquals(SchemaDriftService.ORIGIN_AUTHORIZED_TICKET, authRes.get("driftOrigin"));
        assertEquals(901L, authRes.get("matchedTicketId"));
        assertEquals(Boolean.FALSE, authRes.get("alertDispatched"));
        verify(notificationService, never()).sendMessage(anyString(), anyString());

        // Case B: 无匹配工单 -> OUT_OF_BAND_UNAUTHORIZED，推送 IM 告警；即便 IM 抛出异常也不中断巡检
        when(ticketMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(notificationService.sendMessage(anyString(), anyString())).thenThrow(new RuntimeException("IM gateway timeout"));

        Map<String, Object> unauthRes = driftService.checkBaselineNow(dba, 10L);
        assertEquals(Boolean.TRUE, unauthRes.get("hasDrift"));
        assertEquals(SchemaDriftService.ORIGIN_OUT_OF_BAND, unauthRes.get("driftOrigin"));
        verify(notificationService, times(1)).sendMessage(eq("dba_wang"), contains("OUT_OF_BAND_UNAUTHORIZED"));
        verify(recordMapper, times(2)).insert(any(SchemaDriftRecord.class));
    }

    @Test
    void schemaDriftAcceptCurrentAndCreateRepairTicketWorkEndToEnd() throws Exception {
        SchemaBaselineMapper baselineMapper = mock(SchemaBaselineMapper.class);
        SchemaDriftRecordMapper recordMapper = mock(SchemaDriftRecordMapper.class);
        DbInstanceMapper instanceMapper = mock(DbInstanceMapper.class);
        DbInstanceService instanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        TicketService ticketService = mock(TicketService.class);

        SchemaModel.Table liveTable = new SchemaModel.Table(
                "orders",
                List.of(new SchemaModel.Column("id", "bigint", false, null, "", "主键")),
                List.of("id"), List.of(), "订单表", null);

        SchemaBaseline baseline = new SchemaBaseline();
        baseline.setId(20L);
        baseline.setTenantId("1");
        baseline.setInstanceId(4L);
        baseline.setInstanceName("prod-db");
        baseline.setDbName("core");

        DbInstance inst = new DbInstance();
        inst.setId(4L);
        inst.setName("prod-db");
        inst.setDbType("mysql");

        SysUser dba = SysUser.builder().id(2L).username("dba_li").role("DBA").tenantId("1").build();
        when(baselineMapper.selectById(20L)).thenReturn(baseline);
        when(instanceService.requireInstanceAccess(4L, dba)).thenReturn(inst);

        SchemaDriftService driftService = new SchemaDriftService(
                baselineMapper, recordMapper, instanceMapper, instanceService, dsManager, objectMapper) {
            @Override
            protected List<SchemaModel.Table> loadLiveTables(DbInstance instance, String dbType, String db) {
                return List.of(liveTable);
            }
        };
        driftService.setTicketService(ticketService);

        // 1) accept-current 更新基线并写入清零记录
        Map<String, Object> acceptRes = driftService.acceptCurrentAsBaseline(dba, 20L, "已确认紧急索引变更有效");
        assertEquals(Boolean.TRUE, acceptRes.get("accepted"));
        assertEquals(1, baseline.getTableCount());
        verify(baselineMapper).updateById(baseline);
        verify(recordMapper).insert(argThat(r -> Boolean.FALSE.equals(r.getHasDrift())));

        // 2) create-repair-ticket 成功建单并附带同步修复 SQL
        SchemaDriftRecord driftRec = new SchemaDriftRecord();
        driftRec.setId(77L);
        driftRec.setTenantId("1");
        driftRec.setInstanceId(4L);
        driftRec.setInstanceName("prod-db");
        driftRec.setDbName("core");
        driftRec.setHasDrift(true);
        driftRec.setDiffSummary("[漂移溯源: OUT_OF_BAND_UNAUTHORIZED] 差异");
        driftRec.setDiffDdl("ALTER TABLE `orders` DROP COLUMN `illegal_col`;");
        when(recordMapper.selectById(77L)).thenReturn(driftRec);

        SqlTicket repairTicket = new SqlTicket();
        repairTicket.setId(888L);
        repairTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("dba_li"), eq(4L), eq("core"), eq("DDL_CHANGE"),
                anyString(), eq(driftRec.getDiffDdl()), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(repairTicket);

        Map<String, Object> repairRes = driftService.createRepairTicketFromRecord(dba, 77L, null, false);
        assertEquals("CREATED", repairRes.get("mode"));
        assertEquals(Boolean.TRUE, repairRes.get("created"));
        assertEquals(888L, repairRes.get("ticketId"));
        assertEquals(driftRec.getDiffDdl(), repairRes.get("repairSql"));
    }

    // =========================================================================
    // 4. 多环境发布泳道（DEV->TEST->UAT->GRAY->PROD）+ 浸泡与漂移门禁 + 并发熔断
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void batchReleasePrecheckEnforcesSoakWindowAndTargetDriftGate() {
        BatchReleaseJobMapper jobMapper = mock(BatchReleaseJobMapper.class);
        BatchReleaseItemMapper itemMapper = mock(BatchReleaseItemMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        DbInstanceService instanceService = mock(DbInstanceService.class);
        TicketService ticketService = mock(TicketService.class);
        SchemaDriftRecordMapper driftMapper = mock(SchemaDriftRecordMapper.class);

        BatchReleaseService service = new BatchReleaseService(
                jobMapper, itemMapper, ticketMapper, instanceService, ticketService);
        service.setSchemaDriftRecordMapper(driftMapper);

        Instant t0 = Instant.parse("2026-06-01T10:00:00Z");
        service.setClock(Clock.fixed(t0.plusSeconds(600), ZoneOffset.UTC)); // 仅浸泡 10 分钟

        SysUser dev = SysUser.builder().id(5L).username("release_ops").role("DBA").tenantId("1").build();
        BatchReleaseJob job = new BatchReleaseJob();
        job.setId(300L);
        job.setTenantId("1");
        job.setJobName("订单核心字段五环境晋级");
        job.setReleaseMode("ENV_PIPELINE");
        job.setSqlText("ALTER TABLE orders ADD COLUMN channel VARCHAR(32);");
        job.setReason("Q2版本发布 [policy:soak=30,conc=2,failPct=50]");
        job.setStatus("RUNNING");
        job.setCreatedBy("release_ops");

        BatchReleaseItem devItem = new BatchReleaseItem();
        devItem.setId(1L);
        devItem.setJobId(300L);
        devItem.setStageOrder(1);
        devItem.setEnv("DEV");
        devItem.setInstanceId(101L);
        devItem.setInstanceName("dev-mysql");
        devItem.setDbName("orders");
        devItem.setStatus("EXECUTED");
        devItem.setUpdatedAt(Date.from(t0));

        BatchReleaseItem testItem = new BatchReleaseItem();
        testItem.setId(2L);
        testItem.setJobId(300L);
        testItem.setStageOrder(2);
        testItem.setEnv("TEST");
        testItem.setInstanceId(102L);
        testItem.setInstanceName("test-mysql");
        testItem.setDbName("orders");
        testItem.setStatus("PENDING");

        when(jobMapper.selectById(300L)).thenReturn(job);
        when(itemMapper.selectList(any())).thenReturn(List.of(devItem, testItem));

        // 模拟 TEST 目标库存在未处理的计划外结构漂移
        SchemaDriftRecord unauthDrift = new SchemaDriftRecord();
        unauthDrift.setId(44L);
        unauthDrift.setTenantId("1");
        unauthDrift.setInstanceId(102L);
        unauthDrift.setDbName("orders");
        unauthDrift.setHasDrift(true);
        unauthDrift.setDiffSummary("[漂移溯源: OUT_OF_BAND_UNAUTHORIZED] 线上私改表结构");
        when(driftMapper.selectOne(any())).thenReturn(unauthDrift);

        // 预检：同时命中浸泡窗口未满（10m < 30m）+ 目标库未处理计划外漂移
        Map<String, Object> blocked = service.precheckStage(dev, 300L, null, null, true);
        assertEquals(Boolean.FALSE, blocked.get("canProceed"));
        Map<String, Object> checks = (Map<String, Object>) blocked.get("checks");
        assertEquals(Boolean.TRUE, ((Map<String, Object>) checks.get("previousStageCompleted")).get("passed"));
        assertEquals(Boolean.FALSE, ((Map<String, Object>) checks.get("soakWindowSatisfied")).get("passed"));
        assertEquals(1200L, ((Map<String, Object>) checks.get("soakWindowSatisfied")).get("remainingSeconds"));
        assertEquals(Boolean.FALSE, ((Map<String, Object>) checks.get("targetDriftFree")).get("passed"));

        // 推进必须被阻断
        assertThrows(BusinessException.class, () -> service.advancePipelineStage(dev, 300L));

        // 推进时钟至 31 分钟后，且目标漂移已清零（accept-current 后最新记录 hasDrift=false）
        service.setClock(Clock.fixed(t0.plusSeconds(31 * 60L), ZoneOffset.UTC));
        SchemaDriftRecord cleanDrift = new SchemaDriftRecord();
        cleanDrift.setId(45L);
        cleanDrift.setHasDrift(false);
        when(driftMapper.selectOne(any())).thenReturn(cleanDrift);

        Map<String, Object> ready = service.precheckStage(dev, 300L, null, null, true);
        assertEquals(Boolean.TRUE, ready.get("canProceed"));
        assertEquals("TEST", ready.get("nextStageEnv"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void batchReleaseEnforcesMaxConcurrencyAndFailureCircuitBreakerAndFiveSwimlanes() throws Exception {
        BatchReleaseJobMapper jobMapper = mock(BatchReleaseJobMapper.class);
        BatchReleaseItemMapper itemMapper = mock(BatchReleaseItemMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        DbInstanceService instanceService = mock(DbInstanceService.class);
        TicketService ticketService = mock(TicketService.class);

        BatchReleaseService service = new BatchReleaseService(
                jobMapper, itemMapper, ticketMapper, instanceService, ticketService);

        SysUser dba = SysUser.builder().id(1L).username("dba").role("DBA").tenantId("1").build();
        doAnswer(inv -> {
            BatchReleaseJob j = inv.getArgument(0);
            j.setId(401L);
            return 1;
        }).when(jobMapper).insert(any(BatchReleaseJob.class));

        for (long i = 1; i <= 4; i++) {
            DbInstance inst = DbInstance.builder().id(i).name("shard-" + i).env("PROD").dbType("mysql").build();
            when(instanceService.requireInstanceAccess(i, dba)).thenReturn(inst);
        }

        // 1) 4 个分片、maxConcurrency=2 -> 仅首批 2 个提交工单，后 2 个保持 PENDING
        SqlTicket okTicket = new SqlTicket();
        okTicket.setId(700L);
        okTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(okTicket);

        List<BatchReleaseService.TargetSpec> specs = new ArrayList<>();
        for (long i = 1; i <= 4; i++) {
            BatchReleaseService.TargetSpec s = new BatchReleaseService.TargetSpec();
            s.setInstanceId(i);
            s.setDbName("db_" + i);
            s.setEnv("PROD");
            specs.add(s);
        }

        Map<String, Object> jobView = service.createBatchJob(
                dba, "分片限流发布", "MULTI_SHARD", "ALTER TABLE t ADD COLUMN c INT;", "并发控制测试",
                specs, 0, 2, 50);
        assertEquals(2, jobView.get("maxConcurrency"));
        assertEquals(50, jobView.get("failureThresholdPct"));
        List<BatchReleaseItem> createdItems = (List<BatchReleaseItem>) jobView.get("items");
        assertEquals(2L, createdItems.stream().filter(it -> "AUDITING".equals(it.getStatus())).count());
        assertEquals(2L, createdItems.stream().filter(it -> "PENDING".equals(it.getStatus())).count());
        List<Map<String, Object>> swimlanes = (List<Map<String, Object>>) jobView.get("swimlanes");
        assertEquals(List.of("DEV", "TEST", "UAT", "GRAY", "PROD"),
                swimlanes.stream().map(l -> String.valueOf(l.get("env"))).toList());

        // 2) 失败熔断：第 1 个分片即失败（100% >= 50%）-> 剩余分片自动熔断为 CANCELLED
        when(ticketService.submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new BusinessException("A0400", "审核失败"));
        Map<String, Object> cbView = service.createBatchJob(
                dba, "熔断验证", "MULTI_SHARD", "ALTER TABLE t ADD COLUMN c INT;", "熔断测试",
                specs, 0, 4, 50);
        assertEquals(Boolean.TRUE, cbView.get("circuitBroken"));
        List<BatchReleaseItem> cbItems = (List<BatchReleaseItem>) cbView.get("items");
        assertEquals("FAILED", cbItems.get(0).getStatus());
        assertEquals("CANCELLED", cbItems.get(1).getStatus());
        assertEquals("CANCELLED", cbItems.get(2).getStatus());
        assertEquals("CANCELLED", cbItems.get(3).getStatus());
    }

    // =========================================================================
    // 5. Online DDL 2.2x 磁盘预检与动态限流 / 暂停 / 恢复 / Cut-Over 状态机
    // =========================================================================

    @Test
    void onlineDdlPrecheckValidates2Point2xDiskHeadroom() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        TeamSharedQueryMapper queryMapper = mock(TeamSharedQueryMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instService = mock(DbInstanceService.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        UserDisplayNameService displayService = mock(UserDisplayNameService.class);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);

        SysUser dba = SysUser.builder().id(1L).username("dba").role("DBA").tenantId("1").build();
        DbInstance inst = DbInstance.builder().id(10L).name("prod-core").dbType("mysql").env("PROD").build();
        when(instService.requireInstanceAccess(10L, dba)).thenReturn(inst);

        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, queryMapper, ticketMapper, detailMapper, instMapper,
                instService, rgMapper, displayService, sqlQueryService, null,
                new OnlineDdlExecutorService(), objectMapper);

        // 恰好 2.2x -> 通过
        Map<String, Object> passRes = svc.precheckOnlineDdl(dba, Map.of(
                "instanceId", 10L, "dbName", "orders", "tableName", "t_order",
                "tableSizeMb", 1000.0, "freeDiskMb", 2200.0));
        assertEquals(Boolean.TRUE, passRes.get("passed"));
        assertEquals(2200.0, passRes.get("requiredDiskMb"));
        assertEquals(2.2, passRes.get("actualDiskRatio"));

        // 低于 2.2x -> 拦截
        Map<String, Object> failRes = svc.precheckOnlineDdl(dba, Map.of(
                "instanceId", 10L, "dbName", "orders", "tableName", "t_order",
                "tableSizeMb", 1000.0, "freeDiskMb", 2000.0));
        assertEquals(Boolean.FALSE, failRes.get("passed"));
        assertEquals(Boolean.FALSE, failRes.get("diskCheckPassed"));
    }

    @Test
    void onlineDdlStateMachineCoversThrottlePauseResumeAndManualCutover() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        TeamSharedQueryMapper queryMapper = mock(TeamSharedQueryMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instService = mock(DbInstanceService.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        UserDisplayNameService displayService = new UserDisplayNameService(mock(SysUserMapper.class), objectMapper);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);

        SysUser dba = SysUser.builder().id(1L).username("dba_chen").role("DBA").tenantId("1").build();
        SysUser dev = SysUser.builder().id(2L).username("dev_zhang").role("DEV").tenantId("1").build();
        DbInstance inst = DbInstance.builder().id(10L).name("prod-core").dbType("mysql").env("PROD").build();
        SqlTicket ticket = new SqlTicket();
        ticket.setId(600L);
        ticket.setTenantId("1");
        ticket.setInstanceId(10L);
        ticket.setDbName("orders");
        ticket.setStatus("EXECUTING");

        when(ticketMapper.selectById(600L)).thenReturn(ticket);
        when(instService.requireInstanceAccess(eq(10L), any())).thenReturn(inst);

        // 用内存容器模拟表持久化
        final OnlineDdlControlState[] stored = new OnlineDdlControlState[1];
        when(ddlMapper.selectOne(any())).thenAnswer(inv -> stored[0]);
        doAnswer(inv -> {
            OnlineDdlControlState st = inv.getArgument(0);
            st.setId(1L);
            stored[0] = st;
            return 1;
        }).when(ddlMapper).insert(any(OnlineDdlControlState.class));
        doAnswer(inv -> {
            stored[0] = inv.getArgument(0);
            return 1;
        }).when(ddlMapper).updateById(any(OnlineDdlControlState.class));

        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, queryMapper, ticketMapper, detailMapper, instMapper,
                instService, rgMapper, displayService, sqlQueryService, null,
                new OnlineDdlExecutorService(), objectMapper);

        // 1) 参数边界校验
        assertThrows(BusinessException.class, () -> svc.updateThrottle(dba, 600L, 50, 5, null));
        assertThrows(BusinessException.class, () -> svc.updateThrottle(dba, 600L, 25000, 5, null));
        assertThrows(BusinessException.class, () -> svc.updateThrottle(dba, 600L, 1000, 0, null));
        assertThrows(BusinessException.class, () -> svc.updateThrottle(dba, 600L, 1000, 121, null));

        // 2) 合法限流调整
        Map<String, Object> throttled = svc.updateThrottle(dba, 600L, 2500, 15, true);
        assertEquals(2500, throttled.get("chunkSize"));
        assertEquals(15, throttled.get("maxLagSec"));
        assertEquals("COPYING", throttled.get("phase"));

        // 3) 暂停 -> 暂停状态下不允许 Cut-Over
        Map<String, Object> paused = svc.pauseOnlineDdl(dba, 600L, "业务高峰临时限流暂停");
        assertEquals("PAUSED", paused.get("phase"));
        BusinessException pausedCutover = assertThrows(BusinessException.class,
                () -> svc.approveCutover(dba, 600L, "切表", false));
        assertEquals("A0400", pausedCutover.getCode());

        // 4) 恢复 -> 回到 COPYING
        Map<String, Object> resumed = svc.resumeOnlineDdl(dba, 600L);
        assertEquals("COPYING", resumed.get("phase"));

        // 5) 非授权 DEV 角色禁止审批 Cut-Over
        BusinessException denied = assertThrows(BusinessException.class,
                () -> svc.approveCutover(dev, 600L, "尝试越权切表", false));
        assertEquals("A0301", denied.getCode());

        // 6) DBA 放行原子切表并持久化
        Map<String, Object> approved = svc.approveCutover(dba, 600L, "低峰期确认原子切表", false);
        assertEquals("CUTOVER_APPROVED", approved.get("phase"));
        assertEquals("dba_chen", approved.get("cutoverApprovedBy"));
        assertEquals("CUTOVER_APPROVED", stored[0].getPhase());
    }

    // =========================================================================
    // 6. 团队参数化共享查询库与内网排障短链（自动抽参、防注入、AST 只读、短链时效与权限）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void teamQueryExtractsParamsBlocksWriteTemplatesAndSafelyRendersExecution() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        TeamSharedQueryMapper queryMapper = mock(TeamSharedQueryMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instService = mock(DbInstanceService.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        UserDisplayNameService displayService = new UserDisplayNameService(mock(SysUserMapper.class), objectMapper);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);

        SysUser dev = SysUser.builder().id(11L).username("dev_lin").realName("林工")
                .role("DEV").resourceGroup("交易与订单资源组").tenantId("1").build();
        DbInstance inst = DbInstance.builder().id(20L).name("trade-ro").dbType("mysql").env("PROD").build();
        ResourceGroup rg = ResourceGroup.builder().id(5L).tenantId("1").groupName("交易与订单资源组").build();

        when(instService.requireInstanceAccess(20L, dev)).thenReturn(inst);
        when(instService.canUserAccessInstance(inst, dev)).thenReturn(true);
        when(instMapper.selectById(20L)).thenReturn(inst);
        when(rgMapper.selectById(5L)).thenReturn(rg);

        final TeamSharedQuery[] savedBox = new TeamSharedQuery[1];
        doAnswer(inv -> {
            TeamSharedQuery q = inv.getArgument(0);
            q.setId(99L);
            savedBox[0] = q;
            return 1;
        }).when(queryMapper).insert(any(TeamSharedQuery.class));
        when(queryMapper.selectById(99L)).thenAnswer(inv -> savedBox[0]);

        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, queryMapper, ticketMapper, detailMapper, instMapper,
                instService, rgMapper, displayService, sqlQueryService, null,
                new OnlineDdlExecutorService(), objectMapper);

        // 1) 禁止保存写操作模板
        assertThrows(BusinessException.class, () -> svc.saveTeamQuery(dev, Map.of(
                "title", "非法删除模板",
                "instanceId", 20L,
                "dbName", "trade",
                "sqlTemplate", "DELETE FROM orders WHERE id = :order_id")));

        // 2) 保存只读参数化模板，自动提取 :order_id(NUMBER) 和 :status(STRING)，忽略字符串 ':ignored' 与注释 -- :commented
        String tpl = "-- :commented 注释参数不应被提取\n"
                + "SELECT id, status, ':ignored' AS tag FROM orders WHERE user_id = :user_id AND status = :status LIMIT 20";
        Map<String, Object> saved = svc.saveTeamQuery(dev, Map.of(
                "title", "按用户状态排查订单",
                "resourceGroupId", 5L,
                "instanceId", 20L,
                "dbName", "trade",
                "sqlTemplate", tpl,
                "tags", "排障,订单"));
        List<Map<String, Object>> schema = (List<Map<String, Object>>) saved.get("paramsSchema");
        assertEquals(2, schema.size());
        assertEquals("user_id", schema.get(0).get("name"));
        assertEquals("NUMBER", schema.get(0).get("type"));
        assertEquals("status", schema.get(1).get("name"));
        assertEquals("STRING", schema.get(1).get("type"));

        // 3) 数值参数防注入校验
        assertThrows(BusinessException.class, () -> svc.executeTeamQuery(dev, 99L, Map.of(
                "params", Map.of("user_id", "1 OR 1=1", "status", "PAID"))));

        // 4) 字符串参数单引号安全转义 + 调用 SqlQueryService 执行 + 自增 runCount
        when(sqlQueryService.executeQuery(eq(20L), eq("trade"), anyString(), isNull(), isNull(), isNull()))
                .thenReturn(SqlQueryResult.builder().success(true).totalRows(1)
                        .columns(List.of("id")).rows(List.of(Map.of("id", "1001"))).build());

        Map<String, Object> execRes = svc.executeTeamQuery(dev, 99L, Map.of(
                "params", Map.of("user_id", "1001", "status", "PAID' OR '1'='1")));
        String renderedSql = String.valueOf(execRes.get("renderedSql"));
        assertTrue(renderedSql.contains("user_id = 1001"));
        assertTrue(renderedSql.contains("status = 'PAID'' OR ''1''=''1'"));
        assertEquals(1, execRes.get("runCount"));
        verify(sqlQueryService).executeQuery(eq(20L), eq("trade"), eq(renderedSql), isNull(), isNull(), isNull());
    }

    @Test
    void teamQueryPermalinkEnforcesTtlResourceGroupAndTenantIsolation() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        TeamSharedQueryMapper queryMapper = mock(TeamSharedQueryMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instService = mock(DbInstanceService.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        UserDisplayNameService displayService = new UserDisplayNameService(mock(SysUserMapper.class), objectMapper);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);

        SysUser owner = SysUser.builder().id(11L).username("dev_a").role("DEV").resourceGroup("交易与订单资源组").tenantId("1").build();
        SysUser teammate = SysUser.builder().id(12L).username("dev_b").role("DEV").resourceGroup("交易与订单资源组").tenantId("1").build();
        SysUser outsider = SysUser.builder().id(13L).username("dev_other").role("DEV").resourceGroup("数据分析与报表资源组").tenantId("1").build();
        SysUser otherTenantUser = SysUser.builder().id(14L).username("tenant2_u").role("DBA").tenantId("2").build();

        DbInstance inst = DbInstance.builder().id(20L).name("trade-ro").dbType("mysql").tenantId("1").build();
        ResourceGroup rg = ResourceGroup.builder().id(5L).tenantId("1").groupName("交易与订单资源组").build();

        when(instMapper.selectById(20L)).thenReturn(inst);
        when(instService.canUserAccessInstance(eq(inst), any())).thenReturn(true);
        when(rgMapper.selectById(5L)).thenReturn(rg);

        TeamSharedQuery q = TeamSharedQuery.builder()
                .id(108L)
                .tenantId("1")
                .title("慢订单排障")
                .resourceGroupId(5L)
                .instanceId(20L)
                .dbName("trade")
                .sqlTemplate("SELECT id FROM orders WHERE id = :order_id")
                .paramsSchemaJson("[{\"name\":\"order_id\",\"type\":\"NUMBER\",\"required\":true}]")
                .createdBy(11L)
                .runCount(0)
                .build();
        when(queryMapper.selectById(108L)).thenReturn(q);
        when(queryMapper.selectOne(any())).thenAnswer(inv -> q);

        Instant now = Instant.parse("2026-07-01T08:00:00Z");
        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, queryMapper, ticketMapper, detailMapper, instMapper,
                instService, rgMapper, displayService, sqlQueryService, null,
                new OnlineDdlExecutorService(), objectMapper);
        svc.setClock(Clock.fixed(now, ZoneOffset.UTC));

        // 1) 生成 2 小时有效的排障短链
        Map<String, Object> link = svc.generatePermalink(owner, 108L, 2);
        String code = String.valueOf(link.get("permalinkCode"));
        assertTrue(code.startsWith("pq_"));
        assertEquals(2, link.get("ttlHours"));

        // 2) 同资源组同租户成员在有效期内访问成功
        Map<String, Object> resolved = svc.resolvePermalink(teammate, code);
        assertEquals("慢订单排障", resolved.get("title"));
        assertEquals(code, resolved.get("permalinkCode"));

        // 3) 非该资源组成员被拒绝（A0301）
        BusinessException rgDenied = assertThrows(BusinessException.class, () -> svc.resolvePermalink(outsider, code));
        assertEquals("A0301", rgDenied.getCode());

        // 4) 跨租户访问被拒绝（A0404）
        TenantContextHolder.setTenantId("2");
        BusinessException tenantDenied = assertThrows(BusinessException.class, () -> svc.resolvePermalink(otherTenantUser, code));
        assertEquals("A0404", tenantDenied.getCode());
        TenantContextHolder.setTenantId("1");

        // 5) 超过 2 小时有效期后访问被拒绝（A0410）
        svc.setClock(Clock.fixed(now.plusSeconds(3 * 3600L), ZoneOffset.UTC));
        BusinessException expired = assertThrows(BusinessException.class, () -> svc.resolvePermalink(teammate, code));
        assertEquals("A0410", expired.getCode());
    }

    @Test
    void teamQueryHandlesPostgresTypeCastWithoutMisidentifyingAsParam() {
        List<Map<String, Object>> schema = OnlineDdlAndTeamQueryService.extractParamsFromTemplate(
                "SELECT id::text, created_at::date FROM orders WHERE status = :status AND id > :min_id",
                null);
        assertEquals(2, schema.size());
        assertEquals("status", schema.get(0).get("name"));
        assertEquals("min_id", schema.get(1).get("name"));

        String rendered = OnlineDdlAndTeamQueryService.renderParameterizedSql(
                "SELECT id::text FROM orders WHERE status = :status AND id > :min_id",
                schema,
                Map.of("status", "DONE", "min_id", 100),
                "postgresql");
        assertEquals("SELECT id::text FROM orders WHERE status = 'DONE' AND id > 100", rendered);
    }

    @Test
    void schemaDriftRepairFallsBackToPrefillWhenAuditBlocksAutoSubmit() throws Exception {
        SchemaBaselineMapper baselineMapper = mock(SchemaBaselineMapper.class);
        SchemaDriftRecordMapper recordMapper = mock(SchemaDriftRecordMapper.class);
        DbInstanceMapper instanceMapper = mock(DbInstanceMapper.class);
        DbInstanceService instanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);
        TicketService ticketService = mock(TicketService.class);

        SysUser dba = SysUser.builder().id(3L).username("dba_zhao").role("DBA").tenantId("1").build();
        SchemaDriftRecord driftRec = new SchemaDriftRecord();
        driftRec.setId(88L);
        driftRec.setTenantId("1");
        driftRec.setInstanceId(4L);
        driftRec.setInstanceName("prod-db");
        driftRec.setDbName("core");
        driftRec.setHasDrift(true);
        driftRec.setDiffSummary("[漂移溯源: OUT_OF_BAND_UNAUTHORIZED] 私自新建表");
        driftRec.setDiffDdl("DROP TABLE `tmp_illegal`;");
        when(recordMapper.selectById(88L)).thenReturn(driftRec);
        when(ticketService.submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new BusinessException("A0400", "生产环境禁止直接 DROP TABLE"));

        SchemaDriftService driftService = new SchemaDriftService(
                baselineMapper, recordMapper, instanceMapper, instanceService, dsManager, objectMapper);
        driftService.setTicketService(ticketService);

        Map<String, Object> res = driftService.createRepairTicketFromRecord(dba, 88L, null, false);
        assertEquals("PREFILL", res.get("mode"));
        assertEquals(Boolean.FALSE, res.get("created"));
        assertNull(res.get("ticketId"));
        assertEquals("DROP TABLE `tmp_illegal`;", res.get("repairSql"));
        assertTrue(String.valueOf(res.get("fallbackReason")).contains("DROP TABLE"));
    }

    @Test
    void onlineDdlApproveCutoverBlocksWhenDiskPrecheckFailedUnlessOverridden() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        TeamSharedQueryMapper queryMapper = mock(TeamSharedQueryMapper.class);
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SqlTicketDetailMapper detailMapper = mock(SqlTicketDetailMapper.class);
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instService = mock(DbInstanceService.class);
        ResourceGroupMapper rgMapper = mock(ResourceGroupMapper.class);
        UserDisplayNameService displayService = new UserDisplayNameService(mock(SysUserMapper.class), objectMapper);
        SqlQueryService sqlQueryService = mock(SqlQueryService.class);

        SysUser dba = SysUser.builder().id(1L).username("dba_sun").role("DBA").tenantId("1").build();
        SqlTicket ticket = new SqlTicket();
        ticket.setId(605L);
        ticket.setTenantId("1");
        ticket.setInstanceId(10L);
        ticket.setDbName("orders");
        ticket.setStatus("EXECUTING");
        when(ticketMapper.selectById(605L)).thenReturn(ticket);

        OnlineDdlControlState state = OnlineDdlControlState.builder()
                .id(5L)
                .tenantId("1")
                .ticketId(605L)
                .instanceId(10L)
                .dbName("orders")
                .tableName("t_big")
                .phase("WAITING_CUTOVER")
                .chunkSize(1000)
                .maxLagSec(5)
                .requireManualCutover(1)
                .diskCheckPassed(0)
                .progressPct(90)
                .detailJson("{}")
                .build();
        when(ddlMapper.selectOne(any())).thenReturn(state);

        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, queryMapper, ticketMapper, detailMapper, instMapper,
                instService, rgMapper, displayService, sqlQueryService, null,
                new OnlineDdlExecutorService(), objectMapper);

        BusinessException blocked = assertThrows(BusinessException.class,
                () -> svc.approveCutover(dba, 605L, "尝试切表", false));
        assertEquals("A0400", blocked.getCode());
        assertTrue(blocked.getMessage().contains("2.2"));

        Map<String, Object> forced = svc.approveCutover(dba, 605L, "已线下扩容确认放行", true);
        assertEquals("CUTOVER_APPROVED", forced.get("phase"));
        assertEquals("dba_sun", forced.get("cutoverApprovedBy"));
    }

    // =========================================================================
    // 辅助工具
    // =========================================================================

    private static MockHttpServletRequest authedOpenApiRequest(byte[] signedBody) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(OpenApiInterceptor.ATTR_PRINCIPAL, "ci-runner");
        req.setAttribute(OpenApiInterceptor.ATTR_TENANT_ID, "1");
        req.setAttribute(OpenApiInterceptor.ATTR_CLIENT_KEY, "ak_ci_test");
        if (signedBody != null) {
            req.setAttribute(OpenApiInterceptor.ATTR_BODY_SHA256, OpenApiInterceptor.sha256Hex(signedBody));
        }
        return req;
    }

    private static String hmacSha256Hex(String secret, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder("sha256=");
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
