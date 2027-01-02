package com.wmdb;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V16 新一代企业级数据治理与 V15 引擎深化综合单元测试（25 项测试覆盖全部 11 项核心能力）
 */
class NextGenGovernanceV16Test {

    private final ObjectMapper objectMapper = new ObjectMapper();

    // V16 Mappers & Dependencies
    private ColumnLineageEdgeMapper lineageMapper;
    private PublishedDataApiMapper dataApiMapper;
    private DbParamBaselineSnapshotMapper paramSnapshotMapper;
    private SqlQualityAssertionMapper qualityAssertionMapper;
    private LiveCollabQueryRoomMapper collabRoomMapper;
    private MobilePushSubscriptionMapper mobilePushMapper;

    // V15 Mappers & Shared Services
    private CdcReplicationPipelineMapper cdcMapper;
    private SchemaMigrationLedgerMapper migrationMapper;
    private WorkloadReplayJobMapper replayJobMapper;
    private DbSandboxBranchMapper branchMapper;
    private OpsActionCardMapper actionCardMapper;
    private ScheduledReportSubscriptionMapper reportSubMapper;
    private SqlNotebookDocMapper notebookMapper;
    private SavedQueryMapper savedQueryMapper;
    private TeamSharedQueryMapper teamSharedQueryMapper;
    private DataMaskingRuleMapper dataMaskingRuleMapper;
    private QueryAuditLogMapper queryAuditLogMapper;

    private DbInstanceService dbInstanceService;
    private DbInstanceMapper dbInstanceMapper;
    private TargetDataSourceManager targetDataSourceManager;
    private DataMaskingRuleService dataMaskingRuleService;
    private MaskingEngine maskingEngine;
    private SensitiveRowBudgetService sensitiveRowBudgetService;
    private TicketService ticketService;
    private ExportArchiveCryptoService exportArchiveCryptoService;
    private NotificationConfigService notificationConfigService;
    private EmailService emailService;
    private OutboundUrlValidator outboundUrlValidator;
    private DbCredentialCrypto dbCredentialCrypto;
    private RealtimeEventBus realtimeEventBus;
    private AuditChainService auditChainService;

    private NextGenGovernanceService govService;
    private UltimatePlatformService platformService;
    private DataAssetService dataAssetService;

    private SysUser dbaUser;
    private SysUser devUser;
    private DbInstance prodMysql;
    private DbInstance biMysql;
    private DbInstance pgAnalytics;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");

        lineageMapper = mock(ColumnLineageEdgeMapper.class);
        dataApiMapper = mock(PublishedDataApiMapper.class);
        paramSnapshotMapper = mock(DbParamBaselineSnapshotMapper.class);
        qualityAssertionMapper = mock(SqlQualityAssertionMapper.class);
        collabRoomMapper = mock(LiveCollabQueryRoomMapper.class);
        mobilePushMapper = mock(MobilePushSubscriptionMapper.class);

        cdcMapper = mock(CdcReplicationPipelineMapper.class);
        migrationMapper = mock(SchemaMigrationLedgerMapper.class);
        replayJobMapper = mock(WorkloadReplayJobMapper.class);
        branchMapper = mock(DbSandboxBranchMapper.class);
        actionCardMapper = mock(OpsActionCardMapper.class);
        reportSubMapper = mock(ScheduledReportSubscriptionMapper.class);
        notebookMapper = mock(SqlNotebookDocMapper.class);
        savedQueryMapper = mock(SavedQueryMapper.class);
        teamSharedQueryMapper = mock(TeamSharedQueryMapper.class);
        dataMaskingRuleMapper = mock(DataMaskingRuleMapper.class);
        queryAuditLogMapper = mock(QueryAuditLogMapper.class);

        dbInstanceService = mock(DbInstanceService.class);
        dbInstanceMapper = mock(DbInstanceMapper.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);
        dataMaskingRuleService = mock(DataMaskingRuleService.class);
        maskingEngine = new MaskingEngine();
        sensitiveRowBudgetService = mock(SensitiveRowBudgetService.class);
        ticketService = mock(TicketService.class);
        exportArchiveCryptoService = new ExportArchiveCryptoService(
                mock(ExportArchiveSecurityMapper.class), null, null, null, null, null);
        notificationConfigService = mock(NotificationConfigService.class);
        emailService = mock(EmailService.class);
        outboundUrlValidator = new OutboundUrlValidator();
        dbCredentialCrypto = DbCredentialCrypto.forKey("PacerV16UnitTestStrongAesKey_2026_Secret!");
        realtimeEventBus = mock(RealtimeEventBus.class);
        auditChainService = mock(AuditChainService.class);

        govService = new NextGenGovernanceService(
                lineageMapper, dataApiMapper, paramSnapshotMapper, qualityAssertionMapper,
                collabRoomMapper, mobilePushMapper, dbInstanceService, dbInstanceMapper,
                targetDataSourceManager, dataMaskingRuleService, maskingEngine,
                sensitiveRowBudgetService, outboundUrlValidator, dbCredentialCrypto,
                realtimeEventBus, actionCardMapper, reportSubMapper, savedQueryMapper,
                teamSharedQueryMapper, objectMapper);

        platformService = new UltimatePlatformService(
                cdcMapper, migrationMapper, replayJobMapper, branchMapper,
                actionCardMapper, reportSubMapper, notebookMapper,
                dbInstanceService, dbInstanceMapper, targetDataSourceManager,
                queryAuditLogMapper, dataMaskingRuleService, maskingEngine,
                sensitiveRowBudgetService, ticketService, exportArchiveCryptoService,
                notificationConfigService, emailService, outboundUrlValidator,
                auditChainService, objectMapper);

        dataAssetService = new DataAssetService(
                dbInstanceMapper, dataMaskingRuleMapper, dbInstanceService,
                targetDataSourceManager, queryAuditLogMapper, null, lineageMapper);

        dbaUser = SysUser.builder()
                .id(10L).tenantId("1").username("dba_lin").realName("林DBA").role("DBA,ADMIN").status(1).build();
        devUser = SysUser.builder()
                .id(20L).tenantId("1").username("dev_wu").realName("吴研发").role("DEV,USER").status(1).build();

        prodMysql = DbInstance.builder()
                .id(101L).tenantId("1").name("生产订单主库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.11:3306/shop?useSSL=false")
                .username("pacer_ro").databaseName("shop").env("PROD").status("APPROVED").build();
        biMysql = DbInstance.builder()
                .id(102L).tenantId("1").name("影子分析库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.12:3306/shop_bi?useSSL=false")
                .username("pacer_rw").databaseName("shop_bi").env("TEST").status("APPROVED").build();
        pgAnalytics = DbInstance.builder()
                .id(103L).tenantId("1").name("分析数仓PG").dbType("postgresql")
                .jdbcUrl("jdbc:postgresql://10.10.0.13:5432/analytics")
                .username("pacer_ro").databaseName("analytics").env("PROD").status("APPROVED").build();

        when(dbInstanceService.requireInstanceAccess(eq(101L), any())).thenReturn(prodMysql);
        when(dbInstanceService.requireInstanceAccess(eq(102L), any())).thenReturn(biMysql);
        when(dbInstanceService.requireInstanceAccess(eq(103L), any())).thenReturn(pgAnalytics);
        when(dbInstanceService.resolvePassword(any())).thenReturn("secret");
        when(dbInstanceMapper.selectById(101L)).thenReturn(prodMysql);
        when(dbInstanceMapper.selectById(102L)).thenReturn(biMysql);
        when(dbInstanceMapper.selectById(103L)).thenReturn(pgAnalytics);
        when(dataMaskingRuleService.listActiveRulesForInstance(anyLong())).thenReturn(Collections.emptyList());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 0. V16 迁移脚本与 6 个实体双库兼容校验
    // =========================================================================

    @Test
    void v16MigrationAndModelsMatchDualMysqlH2Rules() throws Exception {
        Path v16Path = Paths.get("src/main/resources/db/migration/V16__p8_nextgen_competitor_parity.sql");
        assertTrue(Files.isRegularFile(v16Path), "V16 migration SQL must exist");
        String sql = Files.readString(v16Path, StandardCharsets.UTF_8);
        String ddlWithoutComments = sql.replaceAll("(?m)^\\s*--.*$", "");
        assertFalse(ddlWithoutComments.matches("(?is).*\\bJSON\\b.*"),
                "V16 migration must NOT use JSON column types for dual MySQL/H2 compatibility");

        List<Class<?>> models = List.of(
                ColumnLineageEdge.class,
                PublishedDataApi.class,
                DbParamBaselineSnapshot.class,
                SqlQualityAssertion.class,
                LiveCollabQueryRoom.class,
                MobilePushSubscription.class
        );
        for (Class<?> cls : models) {
            TableName tn = cls.getAnnotation(TableName.class);
            assertNotNull(tn, cls.getSimpleName() + " must carry @TableName");
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + tn.value()),
                    "V16 SQL must create table " + tn.value());
        }
    }

    // =========================================================================
    // 1. 字段级血缘、脱敏级别传播、变更爆炸半径 & DataAsset 集成（4 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void columnLineageExtractsViewsInsertSelectCteAndPropagatesMaskLevels() {
        // 1a. CREATE VIEW + CONCAT 表达式 + 脱敏级别 L4 / L3 传播
        DataMaskingRule idCardRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("users").columnName("id_card")
                .ruleType("ID_CARD").status(1).build();
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("users").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(idCardRule, phoneRule));

        List<ColumnLineageEdge> persisted = new ArrayList<>();
        AtomicLong idGen = new AtomicLong(1L);
        doAnswer(inv -> {
            ColumnLineageEdge e = inv.getArgument(0);
            e.setId(idGen.getAndIncrement());
            persisted.add(e);
            return 1;
        }).when(lineageMapper).insert(any(ColumnLineageEdge.class));

        String viewSql = "CREATE VIEW v_vip_profile AS "
                + "SELECT u.id AS user_id, u.phone AS contact_phone, CONCAT(u.name, '-', u.id_card) AS identity_tag, o.amount "
                + "FROM users u JOIN orders o ON o.user_id = u.id";
        Map<String, Object> res = govService.analyzeColumnLineage(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "sql", viewSql
        ));

        assertEquals(true, res.get("persisted"));
        assertEquals("L4", res.get("maxInheritedMaskLevel"));
        assertTrue(persisted.stream().anyMatch(e ->
                "users".equals(e.getSourceTable()) && "phone".equals(e.getSourceColumn())
                        && "v_vip_profile".equals(e.getTargetName()) && "contact_phone".equals(e.getTargetColumn())
                        && "L3".equals(e.getInheritedMaskLevel())));
        assertTrue(persisted.stream().anyMatch(e ->
                "users".equals(e.getSourceTable()) && "id_card".equals(e.getSourceColumn())
                        && "identity_tag".equals(e.getTargetColumn()) && "L4".equals(e.getInheritedMaskLevel())));

        // 1b. INSERT...SELECT + WITH CTE 追踪
        String cteInsertSql = "INSERT INTO dws_user_orders (uid, total_pay) "
                + "WITH paid AS (SELECT o.user_id AS uid, o.amount AS amt FROM orders o WHERE o.status = 'PAID') "
                + "SELECT p.uid, SUM(p.amt) FROM paid p GROUP BY p.uid";
        List<NextGenGovernanceService.ExtractedColumnEdge> cteEdges =
                NextGenGovernanceService.extractColumnLineageFromSql(cteInsertSql, "mysql", "shop", "TABLE", "dws_user_orders");
        assertTrue(cteEdges.stream().anyMatch(e ->
                "orders".equals(e.sourceTable()) && "user_id".equals(e.sourceColumn())
                        && "dws_user_orders".equals(e.targetName()) && "uid".equals(e.targetColumn())));
        assertTrue(cteEdges.stream().anyMatch(e ->
                "orders".equals(e.sourceTable()) && "amount".equals(e.sourceColumn())
                        && "total_pay".equals(e.targetColumn())));
    }

    @Test
    void columnLineageWorkspaceAssetScannerHarvestsCardsReportsAndSavedQueries() {
        OpsActionCard card = OpsActionCard.builder()
                .id(11L).tenantId("1").instanceId(101L).dbName("shop").title("客服订单点查")
                .parameterizedSql("SELECT o.id, o.customer_phone FROM orders o WHERE o.id = :order_id").build();
        ScheduledReportSubscription sub = ScheduledReportSubscription.builder()
                .id(22L).tenantId("1").instanceId(101L).dbName("shop").title("每日营收汇总")
                .sqlQuery("SELECT region, SUM(amount) AS gmv FROM orders GROUP BY region").build();
        SavedQuery sq = new SavedQuery();
        sq.setId(33L);
        sq.setTenantId("1");
        sq.setInstanceId(101L);
        sq.setDbName("shop");
        sq.setTitle("大客户查询");
        sq.setSqlText("SELECT u.email AS vip_mail FROM users u");

        when(actionCardMapper.selectList(any())).thenReturn(List.of(card));
        when(reportSubMapper.selectList(any())).thenReturn(List.of(sub));
        when(savedQueryMapper.selectList(any())).thenReturn(List.of(sq));
        when(teamSharedQueryMapper.selectList(any())).thenReturn(Collections.emptyList());

        List<ColumnLineageEdge> inserted = new ArrayList<>();
        doAnswer(inv -> {
            inserted.add(inv.getArgument(0));
            return 1;
        }).when(lineageMapper).insert(any(ColumnLineageEdge.class));

        Map<String, Object> scanRes = govService.analyzeColumnLineage(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "scanWorkspaceAssets", true
        ));
        assertTrue(((Integer) scanRes.get("scannedAssets")) >= 3);
        assertTrue(inserted.stream().anyMatch(e -> "ACTION_CARD".equals(e.getTargetType()) && "customer_phone".equals(e.getSourceColumn())));
        assertTrue(inserted.stream().anyMatch(e -> "REPORT_SUBSCRIPTION".equals(e.getTargetType()) && "amount".equals(e.getSourceColumn())));
        assertTrue(inserted.stream().anyMatch(e -> "SAVED_QUERY".equals(e.getTargetType()) && "email".equals(e.getSourceColumn())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void columnImpactRadiusParsesAlterDropModifyChangeAndTraversesMultiHop() {
        // 两跳链路：users.phone -> VIEW v_user_contact.contact_phone -> REPORT_SUBSCRIPTION vip_daily.contact_phone
        ColumnLineageEdge hop1 = ColumnLineageEdge.builder()
                .id(1L).tenantId("1").sourceInstanceId(101L).sourceDb("shop")
                .sourceTable("users").sourceColumn("phone")
                .targetType("VIEW").targetName("v_user_contact").targetColumn("contact_phone")
                .transformExpr("DIRECT").inheritedMaskLevel("L3").build();
        ColumnLineageEdge hop2 = ColumnLineageEdge.builder()
                .id(2L).tenantId("1").sourceInstanceId(101L).sourceDb("shop")
                .sourceTable("v_user_contact").sourceColumn("contact_phone")
                .targetType("REPORT_SUBSCRIPTION").targetName("vip_daily").targetColumn("contact_phone")
                .transformExpr("DIRECT").inheritedMaskLevel("L3").build();
        when(lineageMapper.selectList(any())).thenReturn(List.of(hop1, hop2));

        Map<String, Object> dropImpact = govService.evaluateColumnImpactRadius(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "ddlSql", "ALTER TABLE users DROP COLUMN phone;"
        ));
        assertEquals("CRITICAL", dropImpact.get("riskGrade"));
        assertEquals(2, dropImpact.get("impactedCount"));
        assertEquals("L3", dropImpact.get("highestInheritedMaskLevel"));
        List<Map<String, Object>> targets = (List<Map<String, Object>>) dropImpact.get("impactedTargets");
        assertTrue(targets.stream().anyMatch(t -> "v_user_contact".equals(t.get("targetName")) && Integer.valueOf(1).equals(t.get("hop"))));
        assertTrue(targets.stream().anyMatch(t -> "vip_daily".equals(t.get("targetName")) && Integer.valueOf(2).equals(t.get("hop"))));

        // 同时验证 CHANGE COLUMN 与 MODIFY COLUMN 解析
        List<NextGenGovernanceService.ParsedColumnChange> multiChanges =
                NextGenGovernanceService.parseAlterColumnChanges(
                        "ALTER TABLE users CHANGE COLUMN phone mobile_no VARCHAR(32); ALTER TABLE orders MODIFY COLUMN amount DECIMAL(18,2);",
                        "mysql", "shop");
        assertEquals(2, multiChanges.size());
        assertEquals("CHANGE_COLUMN", multiChanges.get(0).changeAction());
        assertEquals("phone", multiChanges.get(0).columnName());
        assertEquals("mobile_no", multiChanges.get(0).newColumnName());
        assertEquals("MODIFY_COLUMN", multiChanges.get(1).changeAction());
    }

    @Test
    @SuppressWarnings("unchecked")
    void dataAssetServiceWiresColumnLineageSummaryIntoLineageAndSummaryEndpoint() {
        ColumnLineageEdge e1 = ColumnLineageEdge.builder()
                .id(10L).tenantId("1").sourceInstanceId(101L).sourceDb("shop")
                .sourceTable("users").sourceColumn("phone")
                .targetType("VIEW").targetName("v_users").targetColumn("phone")
                .inheritedMaskLevel("L3").build();
        when(lineageMapper.selectList(any())).thenReturn(List.of(e1));

        Map<String, Object> summary = dataAssetService.getColumnLineageSummary(dbaUser, 101L, "shop", "users");
        assertEquals(1, summary.get("totalColumnEdges"));
        assertEquals(1, summary.get("sensitiveColumnEdges"));

        Map<String, Object> fullLineage = dataAssetService.getLineage(dbaUser, 101L, "shop", "users");
        Map<String, Object> embedded = (Map<String, Object>) fullLineage.get("columnLineageSummary");
        assertNotNull(embedded);
        assertEquals(1, embedded.get("totalColumnEdges"));
    }

    // =========================================================================
    // 2. 低代码受控脱敏 Data API（3 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void publishedDataApiCreateRotateAndInvokeEnforcesTokenPreparedStmtMaskingAndBudget() throws Exception {
        AtomicReference<PublishedDataApi> storedRef = new AtomicReference<>();
        doAnswer(inv -> {
            PublishedDataApi entity = inv.getArgument(0);
            entity.setId(801L);
            storedRef.set(entity);
            return 1;
        }).when(dataApiMapper).insert(any(PublishedDataApi.class));
        when(dataApiMapper.selectOne(any())).thenAnswer(inv -> storedRef.get());
        when(dataApiMapper.selectById(801L)).thenAnswer(inv -> storedRef.get());

        // 发布接口
        Map<String, Object> created = govService.savePublishedDataApi(dbaUser, Map.of(
                "title", "客户脱敏档案查询API",
                "pathSlug", "customer-profile",
                "instanceId", 101L,
                "dbName", "shop",
                "parameterizedSql", "SELECT id, phone FROM customers WHERE code = :cust_code",
                "qpsLimit", 20,
                "cacheTtlSec", 0,
                "ipAllowlist", "10.10.0.0/16"
        ));
        String initialToken = (String) created.get("plaintextToken");
        assertNotNull(initialToken);
        assertTrue(initialToken.startsWith("pda_"));
        assertNotEquals(initialToken, storedRef.get().getScopeTokenHash(), "Only SHA-256 hash may be persisted");
        assertEquals(NextGenGovernanceService.sha256Hex(initialToken), storedRef.get().getScopeTokenHash());

        // 配置脱敏规则与 JDBC Mock
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("customers").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        AtomicReference<String> preparedSql = new AtomicReference<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSql.set(inv.getArgument(0));
            return ps;
        });
        when(ps.executeQuery()).thenAnswer(inv -> mockResultSet(
                List.of("id", "phone"), List.of(List.of(1L, "13912345678")), "customers"));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        // SQL 注入载荷必须作为 ? 绑定参数传入，且手机号强制脱敏 + 计入敏感行配额
        String sqliPayload = "C001' OR '1'='1";
        Map<String, Object> invoked = govService.invokePublishedDataApi(
                "customer-profile", initialToken, Map.of("cust_code", sqliPayload), "10.10.5.8", null);
        assertEquals("SELECT id, phone FROM customers WHERE code = ?", preparedSql.get());
        verify(ps).setString(1, sqliPayload);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) invoked.get("rows");
        assertEquals("139****5678", rows.get(0).get("phone"));
        verify(sensitiveRowBudgetService).checkAndConsume(any(), eq("L3"), eq(1L), eq(101L), eq("shop"));

        // 令牌轮换后旧令牌立即失效，新令牌生效
        Map<String, Object> rotated = govService.rotateDataApiToken(dbaUser, 801L);
        String newToken = (String) rotated.get("plaintextToken");
        assertNotEquals(initialToken, newToken);

        BusinessException oldTokEx = assertThrows(BusinessException.class, () ->
                govService.invokePublishedDataApi("customer-profile", initialToken, Map.of("cust_code", "C001"), "10.10.5.8", null));
        assertEquals("A0301", oldTokEx.getCode());

        Map<String, Object> afterRotate = govService.invokePublishedDataApi(
                "customer-profile", newToken, Map.of("cust_code", "C001"), "10.10.5.8", null);
        assertEquals(1, afterRotate.get("totalRows"));
    }

    @Test
    void publishedDataApiEnforcesIpCidrAllowlistSlidingQpsAndTtlCache() throws Exception {
        String token = "pda_0123456789abcdef0123456789abcdef";
        PublishedDataApi api = PublishedDataApi.builder()
                .id(802L).tenantId("1").apiCode("api_qps").title("限流缓存测试")
                .pathSlug("qps-cache-demo").instanceId(101L).dbName("shop")
                .parameterizedSql("SELECT id FROM orders WHERE status = :st")
                .paramsSchemaJson("[{\"name\":\"st\",\"type\":\"string\",\"required\":true}]")
                .scopeTokenHash(NextGenGovernanceService.sha256Hex(token))
                .tokenPrefix("pda_01234567")
                .qpsLimit(2).cacheTtlSec(10).ipAllowlist("10.20.0.0/16,127.0.0.1")
                .enabled(1).callCount(0L).build();
        when(dataApiMapper.selectOne(any())).thenReturn(api);

        // IP CIDR 校验
        assertTrue(NextGenGovernanceService.isIpAllowedByCidrList("10.20.30.40", "10.20.0.0/16"));
        assertFalse(NextGenGovernanceService.isIpAllowedByCidrList("192.168.1.9", "10.20.0.0/16"));
        BusinessException ipEx = assertThrows(BusinessException.class, () ->
                govService.invokePublishedDataApi("qps-cache-demo", token, Map.of("st", "PAID"), "192.168.1.9", null));
        assertEquals("A0403", ipEx.getCode());

        // 模拟可控时钟测试 TTL 缓存命中与滑动窗口 QPS 限流
        AtomicLong nowMs = new AtomicLong(1_700_000_000_000L);
        govService.setClock(new MutableClock(nowMs));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(ps.executeQuery()).thenAnswer(inv -> mockResultSet(List.of("id"), List.of(List.of(100L)), "orders"));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        // 第 1 次调用：未命中缓存
        Map<String, Object> r1 = govService.invokePublishedDataApi("qps-cache-demo", token, Map.of("st", "PAID"), "10.20.1.5", null);
        assertEquals(false, r1.get("cacheHit"));

        // 第 2 次调用（+100ms）：命中 TTL 缓存（不访问数据库！）
        nowMs.addAndGet(100L);
        Map<String, Object> r2 = govService.invokePublishedDataApi("qps-cache-demo", token, Map.of("st", "PAID"), "10.20.1.5", null);
        assertEquals(true, r2.get("cacheHit"));
        verify(ps, times(1)).executeQuery();

        // 第 3 次调用（同一 1 秒窗口内第 3 次，超过 qpsLimit=2）-> A0429
        nowMs.addAndGet(100L);
        BusinessException qpsEx = assertThrows(BusinessException.class, () ->
                govService.invokePublishedDataApi("qps-cache-demo", token, Map.of("st", "PAID"), "10.20.1.5", null));
        assertEquals("A0429", qpsEx.getCode());

        // 推进时钟 +11 秒（既滑出 QPS 窗口又超过 10s 缓存 TTL）-> 再次击穿缓存查询数据库
        nowMs.addAndGet(11_000L);
        Map<String, Object> r3 = govService.invokePublishedDataApi("qps-cache-demo", token, Map.of("st", "PAID"), "10.20.1.5", null);
        assertEquals(false, r3.get("cacheHit"));
        verify(ps, times(2)).executeQuery();
    }

    @Test
    @SuppressWarnings("unchecked")
    void publishedDataApiGeneratesStandardOpenApi303Spec() {
        PublishedDataApi api = PublishedDataApi.builder()
                .id(803L).tenantId("1").apiCode("order_lookup").title("订单查询接口")
                .description("按订单号查询脱敏订单").pathSlug("order-lookup")
                .instanceId(101L).dbName("shop")
                .parameterizedSql("SELECT id, amount FROM orders WHERE id = :order_id")
                .paramsSchemaJson("[{\"name\":\"order_id\",\"type\":\"number\",\"required\":true,\"label\":\"订单ID\"}]")
                .qpsLimit(50).cacheTtlSec(15).enabled(1).build();
        when(dataApiMapper.selectById(803L)).thenReturn(api);

        Map<String, Object> spec = govService.generateDataApiOpenApiSpec(dbaUser, 803L);
        assertEquals("3.0.3", spec.get("openapi"));
        Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
        assertTrue(paths.containsKey("/api/v1/nextgen-gov/data-apis/invoke/order-lookup"));
        Map<String, Object> components = (Map<String, Object>) spec.get("components");
        Map<String, Object> schemes = (Map<String, Object>) components.get("securitySchemes");
        assertTrue(schemes.containsKey("PacerApiToken"));
        assertTrue(schemes.containsKey("BearerScopeAuth"));
    }

    // =========================================================================
    // 3. 数据库内核参数采集、对比与 CIS 安全/高并发基线体检（2 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void dbParamsCaptureEvaluatesMysqlAndPostgresCisBaselines() throws Exception {
        Connection mysqlConn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(mysqlConn.createStatement()).thenReturn(st);
        when(st.executeQuery("SHOW GLOBAL VARIABLES")).thenReturn(mockResultSet(
                List.of("Variable_name", "Value"),
                List.of(
                        List.of("local_infile", "ON"),
                        List.of("sync_binlog", "0"),
                        List.of("innodb_flush_log_at_trx_commit", "2"),
                        List.of("character_set_server", "latin1"),
                        List.of("max_connections", "50")
                ), null));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mysqlConn);

        doAnswer(inv -> {
            DbParamBaselineSnapshot s = inv.getArgument(0);
            s.setId(901L);
            return 1;
        }).when(paramSnapshotMapper).insert(any(DbParamBaselineSnapshot.class));

        Map<String, Object> mysqlCap = govService.captureDbParamsSnapshot(dbaUser, Map.of(
                "instanceId", 101L,
                "snapshotLabel", "生产主库体检"
        ));
        assertEquals(5, mysqlCap.get("variableCount"));
        assertEquals(5, mysqlCap.get("violationCount"));
        assertTrue(((Integer) mysqlCap.get("complianceScore")) < 50);

        // PostgreSQL CIS 关键规则检查（fsync=off -> CRITICAL）
        List<Map<String, Object>> pgViolations = NextGenGovernanceService.evaluateDbParamBaseline("postgresql", Map.of(
                "fsync", "off",
                "full_page_writes", "off",
                "password_encryption", "md5",
                "max_connections", "30"
        ));
        assertTrue(pgViolations.stream().anyMatch(v -> "fsync".equals(v.get("paramName")) && "CRITICAL".equals(v.get("severity"))));
        assertTrue(pgViolations.stream().anyMatch(v -> "password_encryption".equals(v.get("paramName"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dbParamsCompareHighlightsCategoryDiffsBetweenSnapshots() throws Exception {
        DbParamBaselineSnapshot prodSnap = DbParamBaselineSnapshot.builder()
                .id(911L).tenantId("1").instanceId(101L).dbType("mysql").snapshotLabel("生产基线")
                .variablesJson(objectMapper.writeValueAsString(Map.of(
                        "local_infile", "OFF",
                        "sync_binlog", "1",
                        "max_connections", "1000",
                        "innodb_buffer_pool_size", "8589934592"
                ))).build();
        DbParamBaselineSnapshot testSnap = DbParamBaselineSnapshot.builder()
                .id(912L).tenantId("1").instanceId(102L).dbType("mysql").snapshotLabel("测试库")
                .variablesJson(objectMapper.writeValueAsString(Map.of(
                        "local_infile", "ON",
                        "sync_binlog", "0",
                        "max_connections", "1000",
                        "slow_query_log", "ON"
                ))).build();
        when(paramSnapshotMapper.selectById(911L)).thenReturn(prodSnap);
        when(paramSnapshotMapper.selectById(912L)).thenReturn(testSnap);

        Map<String, Object> cmp = govService.compareDbParams(dbaUser, Map.of(
                "leftSnapshotId", 911L,
                "rightSnapshotId", 912L
        ));
        assertEquals(2, cmp.get("changedCount"));
        assertEquals(1, cmp.get("onlyInLeftCount"));
        assertEquals(1, cmp.get("onlyInRightCount"));
        assertEquals(4, cmp.get("diffCount"));
        Map<String, Object> byCat = (Map<String, Object>) cmp.get("diffsByCategory");
        assertTrue(byCat.containsKey("SECURITY"));
        assertTrue(byCat.containsKey("DURABILITY_REPLICATION"));
    }

    // =========================================================================
    // 4. SQL 数据质量断言与变更后不变量套件（2 项测试）
    // =========================================================================

    @Test
    void sqlQualityAssertionSaveBlocksWriteSqlAndEvaluatesAllFourTypes() {
        // 写 SQL 必须被只读 AST 门禁拦截
        BusinessException writeEx = assertThrows(BusinessException.class, () -> govService.saveQualityAssertion(dbaUser, Map.of(
                "suiteName", "billing_invariants",
                "instanceId", 101L,
                "dbName", "shop",
                "assertionType", "ZERO_ROWS",
                "assertionSql", "DELETE FROM ledger WHERE balance < 0"
        )));
        assertEquals("A0403", writeEx.getCode());

        // 四种断言纯函数精确核验
        assertTrue(NextGenGovernanceService.evaluateAssertionOutcome("ZERO_ROWS", null, 0L, null).passed());
        assertFalse(NextGenGovernanceService.evaluateAssertionOutcome("ZERO_ROWS", null, 2L, 1L).passed());
        assertTrue(NextGenGovernanceService.evaluateAssertionOutcome("SCALAR_EQUALS", "100", 1L, "100.00").passed());
        assertFalse(NextGenGovernanceService.evaluateAssertionOutcome("SCALAR_EQUALS", "100", 1L, "99").passed());
        assertTrue(NextGenGovernanceService.evaluateAssertionOutcome("NON_NEGATIVE", null, 1L, "0.00").passed());
        assertFalse(NextGenGovernanceService.evaluateAssertionOutcome("NON_NEGATIVE", null, 1L, "-5.25").passed());
        assertTrue(NextGenGovernanceService.evaluateAssertionOutcome("ROW_COUNT_MATCH", "3", 3L, "x").passed());
        assertFalse(NextGenGovernanceService.evaluateAssertionOutcome("ROW_COUNT_MATCH", "3", 2L, "x").passed());
    }

    @Test
    void sqlQualityAssertionRunSuiteMarksBlockerFailuresAndPersistsStatus() throws Exception {
        SqlQualityAssertion a1 = SqlQualityAssertion.builder()
                .id(701L).tenantId("1").suiteName("post_release").instanceId(101L).dbName("shop")
                .targetTable("accounts").assertionType("NON_NEGATIVE")
                .assertionSql("SELECT MIN(balance) FROM accounts").severity("BLOCKER").enabled(1).build();
        SqlQualityAssertion a2 = SqlQualityAssertion.builder()
                .id(702L).tenantId("1").suiteName("post_release").instanceId(101L).dbName("shop")
                .targetTable("orders").assertionType("ZERO_ROWS")
                .assertionSql("SELECT id FROM orders WHERE amount < 0").severity("WARNING").enabled(1).build();
        when(qualityAssertionMapper.selectList(any())).thenReturn(List.of(a1, a2));

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery("SELECT MIN(balance) FROM accounts"))
                .thenReturn(mockResultSet(List.of("min_bal"), List.of(List.of(-12.5)), null));
        when(st.executeQuery("SELECT id FROM orders WHERE amount < 0"))
                .thenReturn(mockResultSet(List.of("id"), Collections.emptyList(), null));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        Map<String, Object> res = govService.runQualityAssertionSuite(dbaUser, Map.of(
                "instanceId", 101L,
                "suiteName", "post_release"
        ));
        assertEquals("BLOCK", res.get("gateDecision"));
        assertEquals(false, res.get("blockerPassed"));
        assertEquals(1, res.get("blockerFailedCount"));
        assertEquals(1, res.get("passedCount"));
        assertEquals("FAILED", a1.getLastStatus());
        assertEquals("PASSED", a2.getLastStatus());
        verify(qualityAssertionMapper, times(2)).updateById(any(SqlQualityAssertion.class));
    }

    // =========================================================================
    // 5. 外键闭包参照完整 + 确定性 HMAC 一致脱敏子集导出（2 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void referentialSubsetExportDiscoversFkClosureAndKeepsHmacJoinIntegrity() throws Exception {
        // 根表 orders (fk -> customers.phone), 子表 order_items (fk -> orders.id)
        // customers.phone 为敏感列且是外键关联键：脱敏后 customers.phone 与 orders.customer_phone 必须完全相等！
        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(md);

        when(md.getColumns(eq("shop"), isNull(), eq("orders"), eq("%"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("customer_phone"), List.of("total_amt")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("customers"), eq("%"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("phone"), List.of("email")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("order_items"), eq("%"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("item_id"), List.of("order_id"), List.of("sku")), null));

        when(md.getPrimaryKeys(eq("shop"), isNull(), eq("orders"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id")), null));
        when(md.getPrimaryKeys(eq("shop"), isNull(), eq("customers"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("phone")), null));
        when(md.getPrimaryKeys(eq("shop"), isNull(), eq("order_items"))).thenAnswer(inv ->
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("item_id")), null));

        when(md.getImportedKeys(eq("shop"), isNull(), eq("orders"))).thenAnswer(inv ->
                mockResultSet(List.of("PKTABLE_NAME", "PKCOLUMN_NAME", "FKCOLUMN_NAME", "FK_NAME"),
                        List.of(List.of("customers", "phone", "customer_phone", "fk_orders_cust_phone")), null));
        when(md.getExportedKeys(eq("shop"), isNull(), eq("orders"))).thenAnswer(inv ->
                mockResultSet(List.of("FKTABLE_NAME", "FKCOLUMN_NAME", "PKCOLUMN_NAME", "FK_NAME"),
                        List.of(List.of("order_items", "order_id", "id", "fk_items_order")), null));
        when(md.getImportedKeys(eq("shop"), isNull(), eq("customers"))).thenAnswer(inv ->
                mockResultSet(List.of("PKTABLE_NAME", "PKCOLUMN_NAME", "FKCOLUMN_NAME", "FK_NAME"), Collections.emptyList(), null));
        when(md.getExportedKeys(eq("shop"), isNull(), eq("customers"))).thenAnswer(inv ->
                mockResultSet(List.of("FKTABLE_NAME", "FKCOLUMN_NAME", "PKCOLUMN_NAME", "FK_NAME"), Collections.emptyList(), null));
        when(md.getImportedKeys(eq("shop"), isNull(), eq("order_items"))).thenAnswer(inv ->
                mockResultSet(List.of("PKTABLE_NAME", "PKCOLUMN_NAME", "FKCOLUMN_NAME", "FK_NAME"), Collections.emptyList(), null));
        when(md.getExportedKeys(eq("shop"), isNull(), eq("order_items"))).thenAnswer(inv ->
                mockResultSet(List.of("FKTABLE_NAME", "FKCOLUMN_NAME", "PKCOLUMN_NAME", "FK_NAME"), Collections.emptyList(), null));

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("FROM `orders`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("id", "customer_phone", "total_amt"),
                        List.of(List.of(1001L, "13800001111", 299.0)), "orders"));
            } else if (sql.contains("FROM `customers`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("phone", "email"),
                        List.of(List.of("13800001111", "alice@corp.com")), "customers"));
            } else {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("item_id", "order_id", "sku"),
                        List.of(List.of(5001L, 1001L, "SKU-A")), "order_items"));
            }
            return ps;
        });
        Statement ddlSt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(ddlSt);
        when(ddlSt.executeQuery(anyString())).thenThrow(new SQLException("fallback synthesize"));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        Map<String, Object> res = govService.exportMaskedReferentialSubset(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "rootTable", "orders",
                "filterCondition", "id = 1001",
                "maxRootRows", 50,
                "hmacSalt", "fixed_salt_2026"
        ));

        // 拓扑序：customers -> orders -> order_items
        assertEquals(List.of("customers", "orders", "order_items"), res.get("topologicalOrder"));
        assertEquals(3, res.get("totalRowsExported"));

        String script = (String) res.get("sqlScript");
        assertFalse(script.contains("13800001111"), "Raw phone number MUST NOT leak into exported subset");
        assertFalse(script.contains("alice@corp.com"), "Raw email MUST NOT leak into exported subset");

        // 提取 customers 与 orders INSERT 中写入的脱敏手机号，验证完全一致（JOIN 参照完整性保持）
        String expectedMaskedPhone = String.valueOf(NextGenGovernanceService.deterministicHmacMask(
                "13800001111", "PHONE", "fixed_salt_2026", "fk_group:customers.phone"));
        assertTrue(script.contains("INSERT INTO `customers` (`phone`, `email`) VALUES ('" + expectedMaskedPhone + "'"));
        assertTrue(script.contains("INSERT INTO `orders` (`id`, `customer_phone`, `total_amt`) VALUES (1001, '" + expectedMaskedPhone + "'"));
    }

    @Test
    void kahnTopologicalSortHandlesChainsAndDefersCyclicFks() {
        List<NextGenGovernanceService.FkEdge> dagFks = List.of(
                new NextGenGovernanceService.FkEdge("countries", "id", "users", "country_id", "fk_u_c"),
                new NextGenGovernanceService.FkEdge("users", "id", "orders", "user_id", "fk_o_u"),
                new NextGenGovernanceService.FkEdge("orders", "id", "order_items", "order_id", "fk_i_o")
        );
        NextGenGovernanceService.TopologicalSortResult dag = NextGenGovernanceService.kahnTopologicalSortTables(
                List.of("order_items", "orders", "users", "countries"), dagFks);
        assertEquals(List.of("countries", "users", "orders", "order_items"), dag.order());
        assertTrue(dag.deferredCyclicFks().isEmpty());

        // 循环外键 a <-> b：安全拆环并产出 deferredCyclicFks
        List<NextGenGovernanceService.FkEdge> cyclicFks = List.of(
                new NextGenGovernanceService.FkEdge("node_a", "id", "node_b", "a_id", "fk_b_a"),
                new NextGenGovernanceService.FkEdge("node_b", "id", "node_a", "b_id", "fk_a_b")
        );
        NextGenGovernanceService.TopologicalSortResult cyc = NextGenGovernanceService.kahnTopologicalSortTables(
                List.of("node_a", "node_b"), cyclicFks);
        assertEquals(2, cyc.order().size());
        assertFalse(cyc.deferredCyclicFks().isEmpty(), "Cyclic FK must be deferred to ALTER TABLE");
    }

    // =========================================================================
    // 6. 多人实时协作查询房间 & 移动端锁屏离线推送网关（2 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void collabRoomCreateSyncStateBroadcastsViaRealtimeEventBusAndExecutesSharedMaskedSql() throws Exception {
        AtomicReference<LiveCollabQueryRoom> roomRef = new AtomicReference<>();
        doAnswer(inv -> {
            LiveCollabQueryRoom r = inv.getArgument(0);
            r.setId(601L);
            roomRef.set(r);
            return 1;
        }).when(collabRoomMapper).insert(any(LiveCollabQueryRoom.class));
        when(collabRoomMapper.selectOne(any())).thenAnswer(inv -> roomRef.get());

        Map<String, Object> created = govService.createCollabRoom(dbaUser, Map.of(
                "title", "大促慢查询联合排障",
                "instanceId", 101L,
                "dbName", "shop",
                "sharedSql", "SELECT id, phone FROM users LIMIT 5"
        ));
        String code = (String) created.get("roomCode");
        assertTrue(code.startsWith("ROOM-"));

        // 成员加入同步光标、批注并广播
        Map<String, Object> synced = govService.syncCollabRoomState(devUser, code, Map.of(
                "sharedSql", "SELECT id, phone FROM users WHERE id = 1",
                "cursor", Map.of("line", 2, "column", 14),
                "annotation", Map.of("line", 1, "content", "这里命中主键索引")
        ));
        Map<String, Object> cursors = (Map<String, Object>) synced.get("cursorMap");
        assertTrue(cursors.containsKey("dba_lin"));
        assertTrue(cursors.containsKey("dev_wu"));
        assertEquals(1, ((List<?>) synced.get("annotations")).size());
        verify(realtimeEventBus, atLeastOnce()).publishPendingApprovalsChanged(anyCollection());

        // 执行共享 SQL（带脱敏与快照回写）
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("users").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));
        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(mockResultSet(
                List.of("id", "phone"), List.of(List.of(1L, "13800009999")), "users"));
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        Map<String, Object> exec = govService.executeCollabRoomSharedSql(devUser, code, Collections.emptyMap());
        List<Map<String, Object>> rows = (List<Map<String, Object>>) exec.get("rows");
        assertEquals("138****9999", rows.get(0).get("phone"));
        assertNotNull(roomRef.get().getLastResultSnapshotJson());
        assertFalse(roomRef.get().getLastResultSnapshotJson().contains("13800009999"));
    }

    @Test
    void mobilePushRegisterBlocksSsrfEncryptsSecretAndDeliversSignedTestPush() {
        // 1. 真实 OutboundUrlValidator 严格拦截云元数据与回环 SSRF
        BusinessException ssrf1 = assertThrows(BusinessException.class, () -> govService.registerMobilePushSubscription(dbaUser, Map.of(
                "deviceId", "dev-ios-1",
                "platform", "IOS",
                "endpointUrl", "http://169.254.169.254/latest/meta-data/",
                "authSecret", "top-secret-key"
        )));
        assertEquals("A0403", ssrf1.getCode());

        BusinessException ssrf2 = assertThrows(BusinessException.class, () -> govService.registerMobilePushSubscription(dbaUser, Map.of(
                "deviceId", "dev-ios-2",
                "platform", "IOS",
                "endpointUrl", "https://127.0.0.1/push",
                "authSecret", "top-secret-key"
        )));
        assertEquals("A0403", ssrf2.getCode());

        // 2. 使用放行校验桩测试合法 HTTPS 推送注册、密文存储与带 HMAC 签名的离线测试推送
        OutboundUrlValidator allowValidator = mock(OutboundUrlValidator.class);
        NextGenGovernanceService pushSvc = new NextGenGovernanceService(
                lineageMapper, dataApiMapper, paramSnapshotMapper, qualityAssertionMapper,
                collabRoomMapper, mobilePushMapper, dbInstanceService, dbInstanceMapper,
                targetDataSourceManager, dataMaskingRuleService, maskingEngine,
                sensitiveRowBudgetService, allowValidator, dbCredentialCrypto,
                realtimeEventBus, actionCardMapper, reportSubMapper, savedQueryMapper,
                teamSharedQueryMapper, objectMapper);

        AtomicReference<MobilePushSubscription> subRef = new AtomicReference<>();
        doAnswer(inv -> {
            MobilePushSubscription s = inv.getArgument(0);
            s.setId(951L);
            subRef.set(s);
            return 1;
        }).when(mobilePushMapper).insert(any(MobilePushSubscription.class));
        when(mobilePushMapper.selectOne(any())).thenAnswer(inv -> subRef.get());
        when(mobilePushMapper.selectById(951L)).thenAnswer(inv -> subRef.get());

        Map<String, Object> reg = pushSvc.registerMobilePushSubscription(dbaUser, Map.of(
                "deviceId", "huawei-mate-01",
                "platform", "HARMONYOS",
                "pushChannel", "HMS",
                "endpointUrl", "https://push-api.cloud.huawei.com/v2/demo/send",
                "authSecret", "my-device-secret-999"
        ));
        assertEquals(true, reg.get("hasAuthSecret"));
        assertFalse(reg.containsKey("authSecret"), "Plaintext authSecret must never be returned");
        assertTrue(subRef.get().getAuthSecretEnc().startsWith(DbCredentialCrypto.GCM_PREFIX),
                "authSecret must be AES-GCM encrypted before persistence");
        assertEquals("my-device-secret-999", dbCredentialCrypto.decrypt(subRef.get().getAuthSecretEnc()));

        AtomicReference<Map<String, String>> capturedHeaders = new AtomicReference<>();
        pushSvc.setPushPoster((url, body, headers) -> {
            capturedHeaders.set(headers);
            return 200;
        });

        Map<String, Object> testRes = pushSvc.sendTestMobilePush(dbaUser, Map.of("subscriptionId", 951L));
        assertEquals(true, testRes.get("delivered"));
        assertEquals(200, testRes.get("httpStatus"));
        assertTrue(capturedHeaders.get().get("X-Pacer-Push-Signature").startsWith("sha256="));
        assertNotNull(subRef.get().getLastPushedAt());
    }

    // =========================================================================
    // 7. V15 深化：CDC PK 游标无限快照 + 物理 DELETE 传播 + 后台持续守护（3 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void cdcUnlimitedPkCursorSnapshotIteratesMultipleBatchesBeyond500Rows() throws Exception {
        CdcReplicationPipeline pipeline = CdcReplicationPipeline.builder()
                .id(551L).tenantId("1").pipelineName("大表无限游标快照")
                .sourceInstanceId(101L).sourceDbName("shop")
                .targetInstanceId(102L).targetDbName("shop_bi")
                .tableFilter("orders").syncMode("FULL_ONLY")
                .antiLoopTag("pacer_cdc_v2").rowsSynced(0L).status("IDLE").build();
        when(cdcMapper.selectById(551L)).thenReturn(pipeline);

        Connection srcConn = mock(Connection.class);
        Connection tgtConn = mock(Connection.class);
        Statement metaSt = mock(Statement.class);
        when(srcConn.createStatement()).thenReturn(metaSt);
        when(metaSt.executeQuery("SHOW MASTER STATUS")).thenReturn(
                mockResultSet(List.of("File", "Position"), List.of(List.of("mysql-bin.000099", "4096")), null));

        DatabaseMetaData srcMd = mock(DatabaseMetaData.class);
        when(srcConn.getMetaData()).thenReturn(srcMd);
        when(srcMd.getColumns(eq("shop"), isNull(), eq("orders"), eq("%"))).thenReturn(
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("amount")), null));
        when(srcMd.getPrimaryKeys(eq("shop"), isNull(), eq("orders"))).thenReturn(
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id")), null));

        List<String> executedSelects = new ArrayList<>();
        List<Object> boundCursors = new ArrayList<>();
        AtomicInteger batchIdx = new AtomicInteger(0);
        when(srcConn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedSelects.add(sql);
            PreparedStatement ps = mock(PreparedStatement.class);
            doAnswer(bInv -> {
                boundCursors.add(bInv.getArgument(1));
                return null;
            }).when(ps).setObject(eq(1), any());
            int cur = batchIdx.getAndIncrement();
            if (cur == 0) {
                when(ps.executeQuery()).thenReturn(mockResultSet(List.of("id", "amount"),
                        List.of(List.of(1L, 10), List.of(2L, 20)), "orders"));
            } else if (cur == 1) {
                when(ps.executeQuery()).thenReturn(mockResultSet(List.of("id", "amount"),
                        List.of(List.of(3L, 30), List.of(4L, 40)), "orders"));
            } else {
                when(ps.executeQuery()).thenReturn(mockResultSet(List.of("id", "amount"),
                        List.of(List.of(5L, 50)), "orders"));
            }
            return ps;
        });

        PreparedStatement tgtUps = mock(PreparedStatement.class);
        when(tgtConn.prepareStatement(anyString())).thenReturn(tgtUps);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn);
        when(targetDataSourceManager.getConnection(eq(biMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(tgtConn);

        Map<String, Object> res = platformService.runCdcSync(dbaUser, 551L, Map.of(
                "batchSize", 2,
                "propagateDeletes", false
        ));
        assertEquals(5L, res.get("batchRowsSynced"));
        assertEquals(3, executedSelects.size());
        assertTrue(executedSelects.get(1).contains("WHERE `id` > ? ORDER BY `id` ASC LIMIT 2"));
        assertEquals(List.of(2L, 4L), boundCursors);
        verify(tgtUps, times(3)).executeBatch();
    }

    @Test
    void cdcPhysicalDeletePropagationReconcilesOrphanPksAndParsesLogicalSlotDeletes() throws Exception {
        // 1. 解析 wal2json / test_decoding / MySQL ROW DELETE 逻辑槽事件
        List<UltimatePlatformService.LogicalDeleteEvent> parsedDeletes = UltimatePlatformService.parseLogicalSlotDeletes(List.of(
                "{\"action\":\"D\",\"table\":\"orders\",\"identity\":[{\"name\":\"id\",\"value\":901}]}",
                "table public.orders: DELETE: id[bigint]:902",
                "### DELETE FROM `shop`.`orders`\n### WHERE\n###   @1=903"
        ));
        assertEquals(3, parsedDeletes.size());
        assertEquals(901, ((Number) parsedDeletes.get(0).pkValue()).intValue());
        assertEquals(902L, parsedDeletes.get(1).pkValue());
        assertEquals(903L, parsedDeletes.get(2).pkValue());

        // 2. PK 差集物理 DELETE 对账：源库有 {1, 2}，目标库有 {1, 2, 99} -> 自动删除孤儿主键 99
        CdcReplicationPipeline pipeline = CdcReplicationPipeline.builder()
                .id(552L).tenantId("1").pipelineName("物理删除对账管道")
                .sourceInstanceId(101L).sourceDbName("shop")
                .targetInstanceId(102L).targetDbName("shop_bi")
                .tableFilter("orders").syncMode("FULL_ONLY")
                .antiLoopTag("pacer_cdc_del").rowsSynced(0L).status("RUNNING").build();
        when(cdcMapper.selectById(552L)).thenReturn(pipeline);

        Connection srcConn = mock(Connection.class);
        Connection tgtConn = mock(Connection.class);
        Statement srcSt = mock(Statement.class);
        when(srcConn.createStatement()).thenReturn(srcSt);
        when(srcSt.executeQuery(anyString())).thenThrow(new SQLException("fallback ts"));

        DatabaseMetaData srcMd = mock(DatabaseMetaData.class);
        when(srcConn.getMetaData()).thenReturn(srcMd);
        when(srcMd.getColumns(eq("shop"), isNull(), eq("orders"), eq("%"))).thenReturn(
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("amount")), null));
        when(srcMd.getPrimaryKeys(eq("shop"), isNull(), eq("orders"))).thenReturn(
                mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id")), null));

        PreparedStatement srcPs = mock(PreparedStatement.class);
        when(srcConn.prepareStatement(anyString())).thenReturn(srcPs);
        when(srcPs.executeQuery()).thenReturn(mockResultSet(
                List.of("id", "amount"), List.of(List.of(1L, 10), List.of(2L, 20)), "orders"));

        Statement tgtPkSt = mock(Statement.class);
        when(tgtConn.createStatement()).thenReturn(tgtPkSt);
        when(tgtPkSt.executeQuery("SELECT `id` FROM `orders`")).thenReturn(
                mockResultSet(List.of("id"), List.of(List.of(1L), List.of(2L), List.of(99L)), "orders"));

        PreparedStatement tgtUps = mock(PreparedStatement.class);
        PreparedStatement tgtDel = mock(PreparedStatement.class);
        List<Object> deletedKeys = new ArrayList<>();
        doAnswer(inv -> {
            deletedKeys.add(inv.getArgument(1));
            return null;
        }).when(tgtDel).setObject(eq(1), any());
        when(tgtConn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            return sql.contains("DELETE FROM") ? tgtDel : tgtUps;
        });

        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn);
        when(targetDataSourceManager.getConnection(eq(biMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(tgtConn);

        Map<String, Object> res = platformService.reconcileCdcDeletes(dbaUser, 552L, Collections.emptyMap());
        assertEquals(2L, res.get("batchRowsSynced"));
        assertEquals(1L, res.get("deletedRowsSynced"));
        assertEquals(List.of(99L), deletedKeys);
        verify(tgtDel).executeBatch();
    }

    @Test
    @SuppressWarnings("unchecked")
    void cdcContinuousBackgroundWorkerUsesDistributedRedisLockAndFallback() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valOps);
        platformService.setStringRedisTemplate(redis);

        // Case 1: 其他节点持有 Redis 锁 -> 跳过执行
        when(valOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        Map<String, Object> skipped = platformService.runContinuousCdcWorkerTick();
        assertEquals(false, skipped.get("acquiredLock"));
        verify(cdcMapper, never()).selectList(any());

        // Case 2: 成功抢占 Redis 分布式锁 -> 执行完成并通过原子 Lua 脚本释放锁
        when(valOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(cdcMapper.selectList(any())).thenReturn(Collections.emptyList());
        Map<String, Object> acquired = platformService.runContinuousCdcWorkerTick();
        assertEquals(true, acquired.get("acquiredLock"));
        assertEquals("REDIS", acquired.get("lockMode"));
        verify(redis).execute(any(RedisScript.class), anyList(), any());

        // Case 3: Redis 不可用（null）时平滑降级为 LOCAL 模式
        platformService.setStringRedisTemplate(null);
        Map<String, Object> local = platformService.runContinuousCdcWorkerTick();
        assertEquals(true, local.get("acquiredLock"));
        assertEquals("LOCAL", local.get("lockMode"));
        assertEquals(2L, platformService.getCdcWorkerStatus(dbaUser).get("daemonRunCount"));
    }

    // =========================================================================
    // 8. V15 深化：跨实例 50,000 行 Web SQL 笔记本联邦串联（1 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void notebookCrossInstance50kRowFederatedChainingExecutesInMemory() throws Exception {
        // 构造超过旧 200 行 CTE 上限的 600 行上游 cell_1（来自实例 101）+ 跨实例 cell_2（来自实例 102）
        List<Map<String, Object>> orders600 = new ArrayList<>(600);
        for (int i = 1; i <= 600; i++) {
            orders600.add(Map.of("order_id", i, "region_id", (i % 3) + 1, "amount", 10));
        }
        List<Map<String, Object>> regions = List.of(
                Map.of("id", 1, "region_name", "华东"),
                Map.of("id", 2, "region_name", "华北"),
                Map.of("id", 3, "region_name", "华南")
        );

        SqlNotebookDoc doc = SqlNotebookDoc.builder()
                .id(777L).tenantId("1").title("跨实例多源联邦分析")
                .cellsJson("[]").sharedFlag(1).createdBy(10L).build();
        when(notebookMapper.selectById(777L)).thenReturn(doc);

        Map<String, Object> execRes = platformService.executeNotebookCell(dbaUser, 777L, Map.of(
                "instanceId", 102L,
                "dbName", "shop_bi",
                "sql", "SELECT r.region_name, COUNT(*) AS cnt, SUM(o.amount) AS total_amt "
                        + "FROM $cell_1 o JOIN $cell_2 r ON o.region_id = r.id "
                        + "GROUP BY r.region_name ORDER BY r.region_name ASC",
                "upstreamResults", Map.of(
                        "cell_1", Map.of("instanceId", 101L, "columns", List.of("order_id", "region_id", "amount"), "rows", orders600),
                        "cell_2", Map.of("instanceId", 102L, "columns", List.of("id", "region_name"), "rows", regions)
                )
        ));

        assertEquals("FEDERATED_IN_MEMORY", execRes.get("executionMode"));
        assertEquals(true, execRes.get("crossInstance"));
        assertEquals(603, execRes.get("federatedInputRows"));
        assertEquals(50_000, execRes.get("maxFederatedRowsCap"));

        List<Map<String, Object>> rows = (List<Map<String, Object>>) execRes.get("rows");
        assertEquals(3, rows.size());
        for (Map<String, Object> r : rows) {
            assertEquals(200L, ((Number) r.get("cnt")).longValue());
            assertEquals(2000L, ((Number) r.get("total_amt")).longValue());
        }
        // 纯内存联邦执行无需回源查询数据库
        verifyNoInteractions(targetDataSourceManager);
    }

    // =========================================================================
    // 9. V15 深化：外键拓扑序数据库分支沙箱（1 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void sandboxBranchFkTopologicalOrderingCreatesParentsFirstAndDefersCycles() throws Exception {
        Connection parentConn = mock(Connection.class);
        Connection branchConn = mock(Connection.class);
        Statement parentSt = mock(Statement.class);
        Statement branchSt = mock(Statement.class);
        when(parentConn.createStatement()).thenReturn(parentSt);
        when(branchConn.createStatement()).thenReturn(branchSt);

        // 主干库表（按字母序故意将子表 order_items 排在父表 orders 之前！）
        PreparedStatement tblPs = mock(PreparedStatement.class);
        when(tblPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "TABLE_COMMENT"),
                List.of(List.of("order_items", "子表"), List.of("orders", "父表")), null));
        PreparedStatement colPs = mock(PreparedStatement.class);
        when(colPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "COLUMN_NAME", "COLUMN_TYPE", "IS_NULLABLE", "COLUMN_DEFAULT", "EXTRA", "COLUMN_COMMENT"),
                List.of(
                        Arrays.asList("order_items", "id", "bigint", "NO", null, "", ""),
                        Arrays.asList("order_items", "order_id", "bigint", "NO", null, "", ""),
                        Arrays.asList("orders", "id", "bigint", "NO", null, "", ""),
                        Arrays.asList("orders", "phone", "varchar(20)", "YES", null, "", "")
                ), null));
        PreparedStatement idxPs = mock(PreparedStatement.class);
        when(idxPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "INDEX_NAME", "NON_UNIQUE", "SEQ_IN_INDEX", "COLUMN_NAME"),
                List.of(List.of("orders", "PRIMARY", 0, 1, "id"), List.of("order_items", "PRIMARY", 0, 1, "id")), null));

        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(parentConn.getMetaData()).thenReturn(md);
        when(md.getImportedKeys(eq("shop"), isNull(), eq("order_items"))).thenReturn(
                mockResultSet(List.of("PKTABLE_NAME", "PKCOLUMN_NAME", "FKCOLUMN_NAME", "FK_NAME"),
                        List.of(List.of("orders", "id", "order_id", "fk_items_orders")), null));
        when(md.getImportedKeys(eq("shop"), isNull(), eq("orders"))).thenReturn(
                mockResultSet(List.of("PKTABLE_NAME", "PKCOLUMN_NAME", "FKCOLUMN_NAME", "FK_NAME"), Collections.emptyList(), null));

        when(parentSt.executeQuery(contains("`orders`"))).thenReturn(mockResultSet(
                List.of("Table", "Create Table"),
                List.of(List.of("orders", "CREATE TABLE `orders` (`id` bigint NOT NULL, `phone` varchar(20), PRIMARY KEY (`id`))")), null));
        when(parentSt.executeQuery(contains("`order_items`"))).thenReturn(mockResultSet(
                List.of("Table", "Create Table"),
                List.of(List.of("order_items", "CREATE TABLE `order_items` (`id` bigint NOT NULL, `order_id` bigint NOT NULL, PRIMARY KEY (`id`))")), null));

        List<String> executedBranchDdls = new ArrayList<>();
        when(branchSt.execute(anyString())).thenAnswer(inv -> {
            executedBranchDdls.add(inv.getArgument(0));
            return true;
        });

        List<String> seedSelectOrder = new ArrayList<>();
        when(parentConn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("information_schema.TABLES")) return tblPs;
            if (sql.contains("information_schema.COLUMNS")) return colPs;
            if (sql.contains("information_schema.STATISTICS")) return idxPs;
            seedSelectOrder.add(sql);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("FROM `orders`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(List.of("id", "phone"),
                        List.of(List.of(101L, "13800001234")), "orders"));
            } else {
                when(ps.executeQuery()).thenReturn(mockResultSet(List.of("id", "order_id"),
                        List.of(List.of(9001L, 101L)), "order_items"));
            }
            return ps;
        });

        PreparedStatement insPs = mock(PreparedStatement.class);
        when(branchConn.prepareStatement(startsWith("INSERT INTO"))).thenReturn(insPs);

        when(targetDataSourceManager.getConnection(eq(prodMysql), contains("/shop?"), anyString(), anyString(), anyInt()))
                .thenReturn(parentConn);
        when(targetDataSourceManager.getConnection(eq(prodMysql), contains("/pacer_branch_topo_test?"), anyString(), anyString(), anyInt()))
                .thenReturn(branchConn);

        Map<String, Object> res = platformService.createSandboxBranch(dbaUser, Map.of(
                "branchName", "topo-test",
                "parentInstanceId", 101L,
                "parentDbName", "shop",
                "seedMode", "MASKED_SAMPLE",
                "sampleRowsLimit", 20
        ));

        // 拓扑排序必须先建父表 orders，再建子表 order_items！
        assertEquals(List.of("orders", "order_items"), res.get("topologicalOrder"));
        assertEquals(1, res.get("fkEdgeCount"));
        assertTrue(executedBranchDdls.get(0).contains("CREATE TABLE `orders`"));
        assertTrue(executedBranchDdls.get(1).contains("CREATE TABLE `order_items`"));
        // 子表种子查询必须按父表采样主键过滤（WHERE `order_id` IN (?)）保证参照完整
        assertTrue(seedSelectOrder.get(1).contains("WHERE `order_id` IN (?)"));

        // 同时验证循环外键内联剥离工具函数
        String stripped = UltimatePlatformService.stripInlineForeignKeysFromCreateDdl(
                "CREATE TABLE `a` (`id` BIGINT, `b_id` BIGINT, CONSTRAINT `fk_ab` FOREIGN KEY (`b_id`) REFERENCES `b` (`id`))");
        assertFalse(stripped.contains("FOREIGN KEY"));
    }

    // =========================================================================
    // 10. V15 深化：10,000+ 异步时间戳配速流量回放 & EXPLAIN 退化检测（2 项测试）
    // =========================================================================

    @Test
    void workloadReplaySupports10kLimitAsyncModeAndTimestampPacing() throws Exception {
        assertEquals(10_000, UltimatePlatformService.MAX_REPLAY_QUERIES);
        assertEquals(100L, UltimatePlatformService.computePacedDelayMs(500L, 5, 2000L));
        assertEquals(2000L, UltimatePlatformService.computePacedDelayMs(60_000L, 2, 2000L));

        // 采集 260 条只读 SQL（突破旧 200 上限）
        List<Map<String, Object>> queries260 = new ArrayList<>(260);
        for (int i = 0; i < 260; i++) {
            queries260.add(Map.of("sql", "SELECT " + i, "timestampMs", 1_700_000_000_000L + i * 100L));
        }
        doAnswer(inv -> {
            WorkloadReplayJob j = inv.getArgument(0);
            j.setId(351L);
            return 1;
        }).when(replayJobMapper).insert(any(WorkloadReplayJob.class));
        Map<String, Object> cap = platformService.captureWorkload(dbaUser, Map.of(
                "sourceInstanceId", 101L,
                "targetInstanceId", 102L,
                "dbName", "shop",
                "queries", queries260
        ));
        assertEquals(260, cap.get("totalQueries"));

        // 时间戳配速 + 异步执行测试（使用无阻塞测试 sleeper）
        String pacedJson = objectMapper.writeValueAsString(List.of(
                Map.of("sql", "SELECT 1", "interArrivalMs", 0L),
                Map.of("sql", "SELECT 2", "interArrivalMs", 400L),
                Map.of("sql", "SELECT 3", "interArrivalMs", 600L)
        ));
        WorkloadReplayJob job = WorkloadReplayJob.builder()
                .id(352L).tenantId("1").jobName("异步配速压测")
                .sourceInstanceId(101L).targetInstanceId(102L).dbName("shop")
                .speedMultiplier(2).capturedQueriesJson(pacedJson).totalQueries(3).status("CAPTURED").build();
        when(replayJobMapper.selectById(352L)).thenReturn(job);

        List<Long> sleptMillis = Collections.synchronizedList(new ArrayList<>());
        platformService.setReplaySleeper(sleptMillis::add);

        when(targetDataSourceManager.getConnection(any(), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);
                    when(st.executeQuery(anyString())).thenReturn(mockResultSet(List.of("v"), List.of(List.of(1)), null));
                    return c;
                });

        Map<String, Object> asyncStart = platformService.executeReplayJob(dbaUser, 352L, Map.of(
                "async", true,
                "paceByTimestamp", true,
                "speedMultiplier", 2
        ));
        assertEquals(true, asyncStart.get("async"));

        // 等待异步任务完成（通常 < 50ms）
        long deadline = System.currentTimeMillis() + 3000L;
        while (!"COMPLETED".equals(job.getStatus()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(15L);
        }
        assertEquals("COMPLETED", job.getStatus());
        assertEquals(List.of(200L, 300L), sleptMillis, "2x pacing must halve 400ms & 600ms inter-arrival gaps");
        Map<String, Object> status = platformService.getReplayJobStatus(dbaUser, 352L);
        assertEquals("COMPLETED", status.get("status"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void workloadReplayExplainDiffDetectsMysqlAndPostgresFullScanRegressions() throws Exception {
        // 静态 EXPLAIN 解析与退化判断
        assertEquals("ref", UltimatePlatformService.extractExplainAccessType("mysql", List.of(Map.of("type", "ref"))));
        assertEquals("ALL", UltimatePlatformService.extractExplainAccessType("mysql", List.of(Map.of("type", "ALL"))));
        assertEquals("Index Scan", UltimatePlatformService.extractExplainAccessType("postgresql",
                List.of(Map.of("QUERY PLAN", "Index Scan using idx_uid on orders"))));
        assertEquals("Seq Scan", UltimatePlatformService.extractExplainAccessType("postgresql",
                List.of(Map.of("QUERY PLAN", "Seq Scan on orders  (cost=0.00..999.00)"))));

        assertTrue(UltimatePlatformService.isFullScanRegression("ref", "ALL"));
        assertTrue(UltimatePlatformService.isFullScanRegression("Index Scan", "Seq Scan"));
        assertFalse(UltimatePlatformService.isFullScanRegression("ref", "range"));
        assertFalse(UltimatePlatformService.isFullScanRegression("ALL", "ALL"));

        // 端到端回放触发 EXPLAIN 对比并检出全表扫描退化
        WorkloadReplayJob job = WorkloadReplayJob.builder()
                .id(353L).tenantId("1").jobName("索引退化检测")
                .sourceInstanceId(101L).targetInstanceId(102L).dbName("shop")
                .speedMultiplier(1)
                .capturedQueriesJson(objectMapper.writeValueAsString(List.of(
                        Map.of("sql", "SELECT id FROM orders WHERE user_id = 42"))))
                .totalQueries(1).status("CAPTURED").build();
        when(replayJobMapper.selectById(353L)).thenReturn(job);

        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);
                    when(st.executeQuery(anyString())).thenAnswer(qInv -> {
                        String q = qInv.getArgument(0);
                        if (q.startsWith("EXPLAIN ")) {
                            return mockResultSet(List.of("id", "type"), List.of(List.of(1, "ref")), null);
                        }
                        return mockResultSet(List.of("id"), List.of(List.of(100L)), "orders");
                    });
                    return c;
                });
        when(targetDataSourceManager.getConnection(eq(biMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);
                    when(st.executeQuery(anyString())).thenAnswer(qInv -> {
                        String q = qInv.getArgument(0);
                        if (q.startsWith("EXPLAIN ")) {
                            return mockResultSet(List.of("id", "type"), List.of(List.of(1, "ALL")), null);
                        }
                        return mockResultSet(List.of("id"), List.of(List.of(100L)), "orders");
                    });
                    return c;
                });

        Map<String, Object> res = platformService.executeReplayJob(dbaUser, 353L, Map.of("compareExplain", true));
        assertEquals(1, res.get("explainRegressionCount"));
        Map<String, Object> report = (Map<String, Object>) res.get("report");
        List<Map<String, Object>> exRegs = (List<Map<String, Object>>) report.get("explainRegressions");
        assertEquals(1, exRegs.size());
        assertEquals("ref", exRegs.get(0).get("sourceAccessType"));
        assertEquals("ALL", exRegs.get(0).get("targetAccessType"));
    }

    // =========================================================================
    // 11. V15 深化：R__ 可重复脚本、U__ 成对降级脚本与 Git Push Webhook（2 项测试）
    // =========================================================================

    @Test
    void migrationsSupportRepeatableReapplyAndUndoPairedDowngradeTicket() throws Exception {
        // 1. 解析 V__ / R__ / U__
        UltimatePlatformService.ParsedMigrationFile rParsed =
                UltimatePlatformService.parseMigrationFilename("migrations/R__refresh_order_views.sql");
        assertTrue(rParsed.isRepeatable());
        assertEquals("R__refresh_order_views", rParsed.versionTag());

        UltimatePlatformService.ParsedMigrationFile uParsed =
                UltimatePlatformService.parseMigrationFilename("migrations/U2.0__drop_coupon_col.sql");
        assertTrue(uParsed.isUndo());
        assertEquals("U2.0", uParsed.versionTag());
        assertEquals(2, uParsed.major());

        // 2. R__ 内容变化（CRC32 改变）时自动更新为 PENDING_REAPPLY，不报漂移告警、不报乱序
        SchemaMigrationLedger existingR = SchemaMigrationLedger.builder()
                .id(41L).tenantId("1").instanceId(101L).dbName("shop")
                .versionRank(1).versionTag("R__refresh_order_views")
                .scriptName("R__refresh_order_views.sql")
                .scriptSql("CREATE OR REPLACE VIEW v_o AS SELECT id FROM orders;")
                .checksumCrc32(UltimatePlatformService.computeCrc32Hex("CREATE OR REPLACE VIEW v_o AS SELECT id FROM orders;"))
                .state("APPLIED").build();
        when(migrationMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(existingR)));

        Map<String, Object> importRes = platformService.importMigrations(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "scripts", List.of(
                        Map.of("scriptName", "R__refresh_order_views.sql",
                                "scriptSql", "CREATE OR REPLACE VIEW v_o AS SELECT id, amount FROM orders;"),
                        Map.of("scriptName", "U2.0__drop_coupon_col.sql",
                                "scriptSql", "ALTER TABLE orders DROP COLUMN coupon_code;")
                )
        ));
        assertEquals(1, importRes.get("repeatableUpdatedCount"));
        assertEquals(0, ((List<?>) importRes.get("driftWarnings")).size());
        assertEquals(0, ((List<?>) importRes.get("outOfOrderWarnings")).size());
        assertEquals("PENDING_REAPPLY", existingR.getState());

        // 3. 根据 V2.0 自动查找成对 U2.0 降级脚本并生成受控降级审批工单
        String v2Sql = "ALTER TABLE orders ADD COLUMN coupon_code VARCHAR(32);";
        String u2Sql = "ALTER TABLE orders DROP COLUMN coupon_code;";
        SchemaMigrationLedger v2 = SchemaMigrationLedger.builder()
                .id(42L).tenantId("1").instanceId(101L).dbName("shop")
                .versionTag("2.0").scriptName("V2.0__add_coupon.sql").scriptSql(v2Sql)
                .checksumCrc32(UltimatePlatformService.computeCrc32Hex(v2Sql)).state("APPLIED").build();
        SchemaMigrationLedger u2 = SchemaMigrationLedger.builder()
                .id(43L).tenantId("1").instanceId(101L).dbName("shop")
                .versionTag("U2.0").description("drop coupon col").scriptName("U2.0__drop_coupon_col.sql")
                .scriptSql(u2Sql).checksumCrc32(UltimatePlatformService.computeCrc32Hex(u2Sql))
                .state("UNDO_READY").build();
        when(migrationMapper.selectById(42L)).thenReturn(v2);
        when(migrationMapper.selectOne(any())).thenReturn(u2);

        SqlTicket undoTicket = new SqlTicket();
        undoTicket.setId(95001L);
        undoTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("dba_lin"), eq(101L), eq("shop"), eq("DDL_CHANGE"),
                contains("U2.0"), eq(u2Sql), isNull(), isNull(), eq(v2Sql), isNull()))
                .thenReturn(undoTicket);

        Map<String, Object> undoRes = platformService.createUndoMigrationTicket(dbaUser, 42L, Collections.emptyMap());
        assertEquals(95001L, undoRes.get("ticketId"));
        assertEquals("UNDO_TICKET_SUBMITTED", u2.getState());
    }

    @Test
    @SuppressWarnings("unchecked")
    void migrationsGitPushWebhookIngestsSqlFilesAndBlocksPathTraversal() {
        // 路径穿越拦截
        BusinessException traversalEx = assertThrows(BusinessException.class, () ->
                platformService.ingestGitPushMigrationsWebhook(dbaUser, Map.of(
                        "instanceId", 101L,
                        "dbName", "shop",
                        "files", List.of(Map.of("path", "../migrations/V1__evil.sql", "content", "SELECT 1"))
                )));
        assertEquals("A0403", traversalEx.getCode());

        // 正常 Git Push Webhook 自动纳管 migrations/*.sql 并忽略无关文件
        when(migrationMapper.selectList(any())).thenReturn(new ArrayList<>());
        AtomicLong idGen = new AtomicLong(100L);
        doAnswer(inv -> {
            SchemaMigrationLedger e = inv.getArgument(0);
            e.setId(idGen.incrementAndGet());
            return 1;
        }).when(migrationMapper).insert(any(SchemaMigrationLedger.class));

        Map<String, Object> webhookRes = platformService.ingestGitPushMigrationsWebhook(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "ref", "refs/heads/main",
                "after", "a1b2c3d4",
                "files", List.of(
                        Map.of("path", "README.md", "content", "# docs"),
                        Map.of("path", "migrations/V4.0__add_tags.sql", "content", "ALTER TABLE orders ADD COLUMN tags VARCHAR(100);"),
                        Map.of("path", "migrations/R__refresh_views.sql", "content", "CREATE OR REPLACE VIEW v_tags AS SELECT id, tags FROM orders;"),
                        Map.of("path", "migrations/U4.0__drop_tags.sql", "content", "ALTER TABLE orders DROP COLUMN tags;")
                )
        ));

        assertEquals(3, webhookRes.get("matchedFilesCount"));
        assertEquals(1, webhookRes.get("ignoredFilesCount"));
        Map<String, Object> imp = (Map<String, Object>) webhookRes.get("importResult");
        assertEquals(3, imp.get("importedCount"));
    }

    // =========================================================================
    // 测试工具：Mock JDBC ResultSet & 可控 Clock
    // =========================================================================

    private static ResultSet mockResultSet(List<String> columns, List<List<Object>> rows, String tableName) {
        String tbl = tableName != null ? tableName : "";
        ResultSetMetaData md = (ResultSetMetaData) java.lang.reflect.Proxy.newProxyInstance(
                ResultSetMetaData.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getColumnCount" -> columns.size();
                    case "getColumnLabel", "getColumnName" -> {
                        int idx = (int) args[0];
                        yield (idx >= 1 && idx <= columns.size()) ? columns.get(idx - 1) : "";
                    }
                    case "getTableName" -> tbl;
                    case "getSchemaName", "getCatalogName" -> "";
                    default -> defaultPrimitiveValue(method.getReturnType());
                });

        AtomicInteger cursor = new AtomicInteger(-1);
        return (ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getMetaData".equals(name)) return md;
                    if ("next".equals(name)) return cursor.incrementAndGet() < rows.size();
                    if ("close".equals(name)) return null;
                    if ("isClosed".equals(name)) return false;
                    if ("wasNull".equals(name)) return false;
                    if (args != null && args.length >= 1) {
                        int colIdx = -1;
                        if (args[0] instanceof Integer i) {
                            colIdx = i;
                        } else if (args[0] instanceof String colName) {
                            for (int i = 0; i < columns.size(); i++) {
                                if (columns.get(i).equalsIgnoreCase(colName)) {
                                    colIdx = i + 1;
                                    break;
                                }
                            }
                        }
                        int rowIdx = cursor.get();
                        Object val = (rowIdx >= 0 && rowIdx < rows.size() && colIdx >= 1 && colIdx <= rows.get(rowIdx).size())
                                ? rows.get(rowIdx).get(colIdx - 1) : null;
                        return switch (name) {
                            case "getObject" -> val;
                            case "getString" -> val != null ? String.valueOf(val) : null;
                            case "getInt" -> val instanceof Number n ? n.intValue() : (val != null ? Integer.parseInt(String.valueOf(val)) : 0);
                            case "getLong" -> val instanceof Number n ? n.longValue() : (val != null ? Long.parseLong(String.valueOf(val)) : 0L);
                            case "getDouble" -> val instanceof Number n ? n.doubleValue() : (val != null ? Double.parseDouble(String.valueOf(val)) : 0.0d);
                            case "getBoolean" -> val instanceof Boolean b ? b : (val != null && Boolean.parseBoolean(String.valueOf(val)));
                            default -> defaultPrimitiveValue(method.getReturnType());
                        };
                    }
                    return defaultPrimitiveValue(method.getReturnType());
                });
    }

    private static Object defaultPrimitiveValue(Class<?> retType) {
        if (retType == boolean.class) return false;
        if (retType == int.class) return 0;
        if (retType == long.class) return 0L;
        if (retType == double.class) return 0.0d;
        if (retType == float.class) return 0.0f;
        if (retType == short.class) return (short) 0;
        if (retType == byte.class) return (byte) 0;
        return null;
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(AtomicLong millis) {
            this.millis = millis;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
