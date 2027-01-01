package com.wmdb;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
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
 * V15 企业级平台核心能力（8 大子系统）综合单元测试
 */
class UltimatePlatformParityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private CdcReplicationPipelineMapper cdcMapper;
    private SchemaMigrationLedgerMapper migrationMapper;
    private WorkloadReplayJobMapper replayJobMapper;
    private DbSandboxBranchMapper branchMapper;
    private OpsActionCardMapper actionCardMapper;
    private ScheduledReportSubscriptionMapper reportSubMapper;
    private SqlNotebookDocMapper notebookMapper;
    private DbInstanceService dbInstanceService;
    private DbInstanceMapper dbInstanceMapper;
    private TargetDataSourceManager targetDataSourceManager;
    private QueryAuditLogMapper queryAuditLogMapper;
    private DataMaskingRuleService dataMaskingRuleService;
    private MaskingEngine maskingEngine;
    private SensitiveRowBudgetService sensitiveRowBudgetService;
    private TicketService ticketService;
    private ExportArchiveCryptoService exportArchiveCryptoService;
    private NotificationConfigService notificationConfigService;
    private EmailService emailService;
    private OutboundUrlValidator outboundUrlValidator;
    private AuditChainService auditChainService;

    private UltimatePlatformService service;

    private SysUser dbaUser;
    private SysUser opsUser;
    private DbInstance sourceMysql;
    private DbInstance targetMysql;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");

        cdcMapper = mock(CdcReplicationPipelineMapper.class);
        migrationMapper = mock(SchemaMigrationLedgerMapper.class);
        replayJobMapper = mock(WorkloadReplayJobMapper.class);
        branchMapper = mock(DbSandboxBranchMapper.class);
        actionCardMapper = mock(OpsActionCardMapper.class);
        reportSubMapper = mock(ScheduledReportSubscriptionMapper.class);
        notebookMapper = mock(SqlNotebookDocMapper.class);
        dbInstanceService = mock(DbInstanceService.class);
        dbInstanceMapper = mock(DbInstanceMapper.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);
        queryAuditLogMapper = mock(QueryAuditLogMapper.class);
        dataMaskingRuleService = mock(DataMaskingRuleService.class);
        maskingEngine = new MaskingEngine();
        sensitiveRowBudgetService = mock(SensitiveRowBudgetService.class);
        ticketService = mock(TicketService.class);
        exportArchiveCryptoService = new ExportArchiveCryptoService(
                mock(ExportArchiveSecurityMapper.class), null, null, null, null, null);
        notificationConfigService = mock(NotificationConfigService.class);
        emailService = mock(EmailService.class);
        outboundUrlValidator = new OutboundUrlValidator();
        auditChainService = mock(AuditChainService.class);

        service = new UltimatePlatformService(
                cdcMapper, migrationMapper, replayJobMapper, branchMapper,
                actionCardMapper, reportSubMapper, notebookMapper,
                dbInstanceService, dbInstanceMapper, targetDataSourceManager,
                queryAuditLogMapper, dataMaskingRuleService, maskingEngine,
                sensitiveRowBudgetService, ticketService, exportArchiveCryptoService,
                notificationConfigService, emailService, outboundUrlValidator,
                auditChainService, objectMapper);

        dbaUser = SysUser.builder()
                .id(10L).tenantId("1").username("dba_lin").realName("林DBA").role("DBA,ADMIN").status(1).build();
        opsUser = SysUser.builder()
                .id(20L).tenantId("1").username("ops_chen").realName("陈运营").role("OPS,USER").status(1).build();

        sourceMysql = DbInstance.builder()
                .id(101L).tenantId("1").name("生产主库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.11:3306/shop?useSSL=false")
                .username("pacer_ro").databaseName("shop").env("PROD").status("APPROVED").build();
        targetMysql = DbInstance.builder()
                .id(102L).tenantId("1").name("影子分析库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.12:3306/shop_bi?useSSL=false")
                .username("pacer_rw").databaseName("shop_bi").env("TEST").status("APPROVED").build();

        when(dbInstanceService.requireInstanceAccess(eq(101L), any())).thenReturn(sourceMysql);
        when(dbInstanceService.requireInstanceAccess(eq(102L), any())).thenReturn(targetMysql);
        when(dbInstanceService.resolvePassword(any())).thenReturn("secret");
        when(dbInstanceMapper.selectById(101L)).thenReturn(sourceMysql);
        when(dbInstanceMapper.selectById(102L)).thenReturn(targetMysql);
        when(dataMaskingRuleService.listActiveRulesForInstance(anyLong())).thenReturn(Collections.emptyList());
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 0. V15 迁移脚本与全部 7 个模型表名双库兼容校验
    // =========================================================================

    @Test
    void v15MigrationScriptAndModelsMatchDualMysqlH2Rules() throws Exception {
        Path v15Path = Paths.get("src/main/resources/db/migration/V15__p7_ultimate_competitor_parity.sql");
        assertTrue(Files.isRegularFile(v15Path), "V15 migration file must exist");
        String sql = Files.readString(v15Path, StandardCharsets.UTF_8);
        String ddlWithoutComments = sql.replaceAll("(?m)^\\s*--.*$", "");

        assertFalse(ddlWithoutComments.matches("(?is).*\\bJSON\\b.*"),
                "V15 migration MUST NOT use JSON column types for MySQL + H2 compatibility");

        List<Class<?>> models = List.of(
                CdcReplicationPipeline.class,
                SchemaMigrationLedger.class,
                WorkloadReplayJob.class,
                DbSandboxBranch.class,
                OpsActionCard.class,
                ScheduledReportSubscription.class,
                SqlNotebookDoc.class
        );
        for (Class<?> cls : models) {
            TableName ann = cls.getAnnotation(TableName.class);
            assertNotNull(ann, cls.getSimpleName() + " must carry @TableName");
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + ann.value()),
                    "V15 SQL must define table " + ann.value());
        }
    }

    // =========================================================================
    // 1. CDC 流式复制管道（4 项测试）
    // =========================================================================

    @Test
    void cdcPipelineCreateRejectsSelfLoopAndInvalidIdentifiers() {
        // 相同实例 + 相同库 -> 防复制死循环
        Map<String, Object> selfLoopReq = Map.of(
                "pipelineName", "loop-test",
                "sourceInstanceId", 101L,
                "sourceDbName", "shop",
                "targetInstanceId", 101L,
                "targetDbName", "shop"
        );
        BusinessException loopEx = assertThrows(BusinessException.class,
                () -> service.saveCdcPipeline(dbaUser, selfLoopReq));
        assertEquals("A0400", loopEx.getCode());

        // 含 SQL 注入字符的 tableFilter 必须被拒绝
        Map<String, Object> badFilterReq = Map.of(
                "pipelineName", "bad-filter",
                "sourceInstanceId", 101L,
                "sourceDbName", "shop",
                "targetInstanceId", 102L,
                "targetDbName", "shop_bi",
                "tableFilter", "orders; DROP TABLE users"
        );
        assertThrows(BusinessException.class, () -> service.saveCdcPipeline(dbaUser, badFilterReq));

        // 合法创建成功
        doAnswer(inv -> {
            CdcReplicationPipeline p = inv.getArgument(0);
            p.setId(501L);
            return 1;
        }).when(cdcMapper).insert(any(CdcReplicationPipeline.class));

        Map<String, Object> validReq = Map.of(
                "pipelineName", "核心订单实时同步",
                "sourceInstanceId", 101L,
                "sourceDbName", "shop",
                "targetInstanceId", 102L,
                "targetDbName", "shop_bi",
                "tableFilter", "orders,order_items",
                "antiLoopTag", "pacer_cdc_v1"
        );
        Map<String, Object> created = service.saveCdcPipeline(dbaUser, validReq);
        assertEquals(501L, created.get("id"));
        assertEquals("IDLE", created.get("status"));
        assertEquals("pacer_cdc_v1", created.get("antiLoopTag"));
        assertEquals("orders,order_items", created.get("tableFilter"));
    }

    @Test
    void cdcRunSyncCapturesBinlogCheckpointAppliesAntiLoopTagAndPauseWorks() throws Exception {
        CdcReplicationPipeline pipeline = CdcReplicationPipeline.builder()
                .id(501L).tenantId("1").pipelineName("订单 CDC 同步")
                .sourceInstanceId(101L).sourceDbName("shop")
                .targetInstanceId(102L).targetDbName("shop_bi")
                .tableFilter("orders").syncMode("FULL_AND_INCREMENTAL")
                .antiLoopTag("pacer_cdc_ring1").lagMs(0L).rowsSynced(0L)
                .checksumStatus("PENDING").status("IDLE").build();
        when(cdcMapper.selectById(501L)).thenReturn(pipeline);

        Connection srcConn = mock(Connection.class);
        Connection tgtConn = mock(Connection.class);
        Statement srcMetaStmt = mock(Statement.class);
        ResultSet masterStatusRs = mockResultSet(
                List.of("File", "Position"),
                List.of(List.of("mysql-bin.000012", "98765")),
                null);
        when(srcConn.createStatement()).thenReturn(srcMetaStmt);
        when(srcMetaStmt.executeQuery("SHOW MASTER STATUS")).thenReturn(masterStatusRs);

        DatabaseMetaData srcMd = mock(DatabaseMetaData.class);
        when(srcConn.getMetaData()).thenReturn(srcMd);
        when(srcMd.getColumns(eq("shop"), isNull(), eq("orders"), eq("%")))
                .thenReturn(mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("amount")), null));
        when(srcMd.getPrimaryKeys(eq("shop"), isNull(), eq("orders")))
                .thenReturn(mockResultSet(List.of("COLUMN_NAME"), List.of(List.of("id")), null));

        PreparedStatement srcSelectPs = mock(PreparedStatement.class);
        when(srcConn.prepareStatement(anyString())).thenReturn(srcSelectPs);
        when(srcSelectPs.executeQuery()).thenReturn(mockResultSet(
                List.of("id", "amount"),
                List.of(List.of(1L, 99.5), List.of(2L, 188.0)),
                "orders"));

        AtomicReference<String> executedUpsertSql = new AtomicReference<>();
        PreparedStatement tgtUpsertPs = mock(PreparedStatement.class);
        when(tgtConn.prepareStatement(anyString())).thenAnswer(inv -> {
            executedUpsertSql.set(inv.getArgument(0));
            return tgtUpsertPs;
        });

        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn);
        when(targetDataSourceManager.getConnection(eq(targetMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(tgtConn);

        Map<String, Object> syncRes = service.runCdcSync(dbaUser, 501L, Collections.emptyMap());
        assertEquals("mysql-binlog:mysql-bin.000012:98765", syncRes.get("checkpointPos"));
        assertEquals(2L, syncRes.get("batchRowsSynced"));
        assertEquals("RUNNING", pipeline.getStatus());
        assertNotNull(executedUpsertSql.get());
        assertTrue(executedUpsertSql.get().startsWith("/* pacer_cdc_tag=pacer_cdc_ring1 */ "),
                "CDC writes must carry anti-loop marker comment");
        assertTrue(executedUpsertSql.get().contains("ON DUPLICATE KEY UPDATE"));
        verify(tgtUpsertPs, times(2)).addBatch();
        verify(tgtUpsertPs).executeBatch();

        // 暂停管道
        Map<String, Object> paused = service.pauseCdcPipeline(dbaUser, 501L);
        assertEquals("PAUSED", paused.get("status"));
        assertEquals("PAUSED", pipeline.getStatus());
    }

    @Test
    void cdcVerifyChecksumDetectsExactMatchAndMismatch() throws Exception {
        CdcReplicationPipeline pipeline = CdcReplicationPipeline.builder()
                .id(502L).tenantId("1").pipelineName("账务核对管道")
                .sourceInstanceId(101L).sourceDbName("shop")
                .targetInstanceId(102L).targetDbName("shop_bi")
                .tableFilter("orders").status("RUNNING").build();
        when(cdcMapper.selectById(502L)).thenReturn(pipeline);

        // Case 1: 源与目标完全一致 -> MATCHED
        Connection srcConn1 = mockChecksumConnection("shop", "orders", List.of("id", "amount"),
                List.of(List.of(1L, "100.00"), List.of(2L, "250.00")));
        Connection tgtConn1 = mockChecksumConnection("shop_bi", "orders", List.of("id", "amount"),
                List.of(List.of(1L, "100.00"), List.of(2L, "250.00")));
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn1);
        when(targetDataSourceManager.getConnection(eq(targetMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(tgtConn1);

        Map<String, Object> matchedRes = service.verifyCdcChecksum(dbaUser, 502L, Collections.emptyMap());
        assertEquals("MATCHED", matchedRes.get("checksumStatus"));
        assertEquals(true, matchedRes.get("allMatched"));
        assertEquals(1, matchedRes.get("matchedTables"));

        // Case 2: 目标少 1 行且内容不一致 -> MISMATCHED
        Connection srcConn2 = mockChecksumConnection("shop", "orders", List.of("id", "amount"),
                List.of(List.of(1L, "100.00"), List.of(2L, "250.00")));
        Connection tgtConn2 = mockChecksumConnection("shop_bi", "orders", List.of("id", "amount"),
                List.of(List.of(1L, "100.00")));
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn2);
        when(targetDataSourceManager.getConnection(eq(targetMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(tgtConn2);

        Map<String, Object> mismatchRes = service.verifyCdcChecksum(dbaUser, 502L, Collections.emptyMap());
        assertEquals("MISMATCHED", mismatchRes.get("checksumStatus"));
        assertEquals(false, mismatchRes.get("allMatched"));
        assertEquals(1, mismatchRes.get("mismatchedTables"));
    }

    @Test
    void cdcCaptureCheckpointSupportsPostgresWalAndTimestampFallback() throws Exception {
        Connection pgConn = mock(Connection.class);
        Statement pgStmt = mock(Statement.class);
        when(pgConn.createStatement()).thenReturn(pgStmt);
        when(pgStmt.executeQuery("SELECT pg_current_wal_lsn()::text"))
                .thenReturn(mockResultSet(List.of("pg_current_wal_lsn"), List.of(List.of("0/1A2B3C4D")), null));
        assertEquals("pg-wal:0/1A2B3C4D",
                UltimatePlatformService.captureSourceCheckpoint(pgConn, "postgresql", 1700000000000L));

        Connection failingConn = mock(Connection.class);
        when(failingConn.createStatement()).thenThrow(new SQLException("permission denied"));
        assertEquals("ts:1700000000000",
                UltimatePlatformService.captureSourceCheckpoint(failingConn, "mysql", 1700000000000L));
    }

    // =========================================================================
    // 2. 版本化 Schema 迁移台账（3 项测试）
    // =========================================================================

    @Test
    void migrationParserAndCrc32NormalizeLineEndingsAndSemanticOrder() {
        UltimatePlatformService.ParsedMigrationFile p1 =
                UltimatePlatformService.parseMigrationFilename("db/migration/V1.2.3__add_orders_idx.sql");
        assertEquals("1.2.3", p1.versionTag());
        assertEquals(1, p1.major());
        assertEquals(2, p1.minor());
        assertEquals(3, p1.patch());
        assertEquals("add orders idx", p1.description());

        assertTrue(UltimatePlatformService.compareSemanticVersion("1.10.0", "1.2.9") > 0,
                "Semantic version must compare numbers numerically, not lexicographically");
        assertEquals(0, UltimatePlatformService.compareSemanticVersion("1.2", "1.2.0"));

        String crcLf = UltimatePlatformService.computeCrc32Hex("CREATE TABLE a(id INT);\n");
        String crcCrlf = UltimatePlatformService.computeCrc32Hex("CREATE TABLE a(id INT);\r\n");
        assertEquals(crcLf, crcCrlf, "CRC32 must be identical across Windows CRLF and Unix LF");

        assertThrows(BusinessException.class,
                () -> UltimatePlatformService.parseMigrationFilename("invalid_script.sql"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void migrationImportVerifyDetectsChecksumDriftAndOutOfOrder() {
        String v2Sql = "ALTER TABLE orders ADD COLUMN coupon_code VARCHAR(32);";
        SchemaMigrationLedger existingV2 = SchemaMigrationLedger.builder()
                .id(1L).tenantId("1").instanceId(101L).dbName("shop")
                .versionRank(1).versionTag("2.0").description("add coupon")
                .scriptName("V2.0__add_coupon.sql").scriptSql(v2Sql)
                .checksumCrc32(UltimatePlatformService.computeCrc32Hex(v2Sql))
                .state("APPLIED").baselineFlag(0).build();
        when(migrationMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(existingV2)));

        AtomicLong idGen = new AtomicLong(10L);
        List<SchemaMigrationLedger> inserted = new ArrayList<>();
        doAnswer(inv -> {
            SchemaMigrationLedger e = inv.getArgument(0);
            e.setId(idGen.incrementAndGet());
            inserted.add(e);
            return 1;
        }).when(migrationMapper).insert(any(SchemaMigrationLedger.class));

        // 批量导入：V1.5 乱序、V2.0 校验和漂移、V2.1 正常待应用
        Map<String, Object> importReq = Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "scripts", List.of(
                        Map.of("scriptName", "V1.5__late_patch.sql", "scriptSql", "CREATE INDEX idx_u ON users(name);"),
                        Map.of("scriptName", "V2.0__add_coupon.sql", "scriptSql", "ALTER TABLE orders ADD COLUMN coupon_code VARCHAR(64);"),
                        Map.of("scriptName", "V2.1__add_note.sql", "scriptSql", "ALTER TABLE orders ADD COLUMN note VARCHAR(200);")
                )
        );
        Map<String, Object> importRes = service.importMigrations(dbaUser, importReq);
        assertEquals(2, importRes.get("importedCount"));
        assertEquals(1, ((List<?>) importRes.get("driftWarnings")).size());
        assertEquals(1, ((List<?>) importRes.get("outOfOrderWarnings")).size());
        assertEquals("OUT_OF_ORDER", inserted.get(0).getState());
        assertEquals("PENDING", inserted.get(1).getState());

        // 校验接口检测出乱序 + 仓库脚本 CRC32 漂移
        List<SchemaMigrationLedger> all = new ArrayList<>();
        all.add(existingV2);
        all.addAll(inserted);
        when(migrationMapper.selectList(any())).thenReturn(all);

        Map<String, Object> verifyRes = service.verifyMigrations(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "scripts", List.of(Map.of("scriptName", "V2.0__add_coupon.sql", "scriptSql", "ALTER TABLE orders ADD COLUMN tampered INT;"))
        ));
        assertEquals(false, verifyRes.get("passed"));
        assertEquals(1, verifyRes.get("driftCount"));
        assertEquals(1, verifyRes.get("outOfOrderCount"));
    }

    @Test
    void migrationBaselineAndApplyTicketSubmitsGovernedSqlTicket() throws Exception {
        String v1Sql = "CREATE TABLE legacy(id INT);";
        SchemaMigrationLedger v1 = SchemaMigrationLedger.builder()
                .id(11L).tenantId("1").instanceId(101L).dbName("shop")
                .versionRank(1).versionTag("1.0").description("legacy")
                .scriptName("V1.0__legacy.sql").scriptSql(v1Sql)
                .checksumCrc32(UltimatePlatformService.computeCrc32Hex(v1Sql))
                .state("PENDING").baselineFlag(0).build();
        when(migrationMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(v1)));

        Map<String, Object> baseRes = service.baselineMigrations(dbaUser, Map.of(
                "instanceId", 101L, "dbName", "shop", "versionTag", "1.0", "description", "生产存量基线"));
        assertEquals("1.0", baseRes.get("baselineVersion"));
        assertEquals("BASELINE", v1.getState());
        assertEquals(1, v1.getBaselineFlag());

        // 正常 PENDING 版本一键提单
        String v3Sql = "ALTER TABLE orders ADD COLUMN channel VARCHAR(32);";
        SchemaMigrationLedger v3 = SchemaMigrationLedger.builder()
                .id(13L).tenantId("1").instanceId(101L).dbName("shop")
                .versionRank(3).versionTag("3.0").description("add channel")
                .scriptName("V3.0__add_channel.sql").scriptSql(v3Sql)
                .checksumCrc32(UltimatePlatformService.computeCrc32Hex(v3Sql))
                .state("PENDING").baselineFlag(0).build();
        when(migrationMapper.selectById(13L)).thenReturn(v3);

        SqlTicket ticket = new SqlTicket();
        ticket.setId(90001L);
        ticket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("dba_lin"), eq(101L), eq("shop"), eq("DDL_CHANGE"),
                contains("V3.0"), eq(v3Sql), isNull(), isNull(), any(), isNull()))
                .thenReturn(ticket);

        Map<String, Object> applyRes = service.applyMigrationTicket(dbaUser, 13L, Collections.emptyMap());
        assertEquals(90001L, applyRes.get("ticketId"));
        assertEquals("TICKET_SUBMITTED", v3.getState());
        assertEquals(90001L, v3.getTicketId());

        // 校验和被篡改的脚本严禁提单
        SchemaMigrationLedger drifted = SchemaMigrationLedger.builder()
                .id(14L).tenantId("1").instanceId(101L).dbName("shop")
                .versionTag("3.1").scriptSql("ALTER TABLE orders DROP COLUMN id;")
                .checksumCrc32("DEADBEEF").state("PENDING").build();
        when(migrationMapper.selectById(14L)).thenReturn(drifted);
        BusinessException driftEx = assertThrows(BusinessException.class,
                () -> service.applyMigrationTicket(dbaUser, 14L, Collections.emptyMap()));
        assertEquals("A0403", driftEx.getCode());
    }

    // =========================================================================
    // 3. 生产 SQL 流量回放与影子压测（2 项测试）
    // =========================================================================

    @Test
    void workloadReplayCaptureBlocksWriteSqlAndAcceptsAuditLogReadOnly() {
        // 显式传入写 SQL 必须被严格阻断
        Map<String, Object> maliciousReq = Map.of(
                "sourceInstanceId", 101L,
                "targetInstanceId", 102L,
                "dbName", "shop",
                "queries", List.of("SELECT id FROM orders LIMIT 5", "DELETE FROM orders WHERE id = 1")
        );
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.captureWorkload(dbaUser, maliciousReq));
        assertEquals("A0403", ex.getCode());

        // 从 query_audit_log 采集时自动跳过非只读语句并保留合法 SELECT
        QueryAuditLog okLog = new QueryAuditLog();
        okLog.setId(1L);
        okLog.setSqlText("SELECT id, amount FROM orders WHERE id = 10");
        okLog.setCostMs(12L);
        QueryAuditLog badLog = new QueryAuditLog();
        badLog.setId(2L);
        badLog.setSqlText("EXPLAIN ANALYZE SELECT * FROM orders");
        badLog.setCostMs(5L);
        when(queryAuditLogMapper.selectList(any())).thenReturn(List.of(okLog, badLog));
        doAnswer(inv -> {
            WorkloadReplayJob j = inv.getArgument(0);
            j.setId(301L);
            return 1;
        }).when(replayJobMapper).insert(any(WorkloadReplayJob.class));

        Map<String, Object> captured = service.captureWorkload(dbaUser, Map.of(
                "sourceInstanceId", 101L,
                "targetInstanceId", 102L,
                "dbName", "shop",
                "speedMultiplier", 5
        ));
        assertEquals(301L, captured.get("id"));
        assertEquals(1, captured.get("totalQueries"));
        assertEquals(1, captured.get("skippedNonReadOnly"));
        assertEquals(5, captured.get("speedMultiplier"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void workloadReplayExecuteRunsConcurrentlyDetectsDiffsErrorsAndPercentiles() throws Exception {
        String capturedJson = objectMapper.writeValueAsString(List.of(
                Map.of("sql", "SELECT id, phone FROM users WHERE id = 1"),
                Map.of("sql", "SELECT id, phone FROM users WHERE id = 2"),
                Map.of("sql", "SELECT id, phone FROM users WHERE id = 3")
        ));
        WorkloadReplayJob job = WorkloadReplayJob.builder()
                .id(302L).tenantId("1").jobName("升级前影子压测")
                .sourceInstanceId(101L).targetInstanceId(102L).dbName("shop")
                .speedMultiplier(5).capturedQueriesJson(capturedJson)
                .totalQueries(3).status("CAPTURED").build();
        when(replayJobMapper.selectById(302L)).thenReturn(job);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("users").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));
        when(dataMaskingRuleService.listActiveRulesForInstance(102L)).thenReturn(List.of(phoneRule));

        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);
                    when(st.executeQuery(anyString())).thenAnswer(qInv -> {
                        String sql = qInv.getArgument(0);
                        if (sql.contains("id = 1")) {
                            return mockResultSet(List.of("id", "phone"), List.of(List.of(1L, "13800000001")), "users");
                        }
                        if (sql.contains("id = 2")) {
                            return mockResultSet(List.of("id", "phone"), List.of(List.of(2L, "13900000002")), "users");
                        }
                        return mockResultSet(List.of("id", "phone"), List.of(List.of(3L, "13700000003")), "users");
                    });
                    return c;
                });

        when(targetDataSourceManager.getConnection(eq(targetMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);
                    when(st.executeQuery(anyString())).thenAnswer(qInv -> {
                        String sql = qInv.getArgument(0);
                        if (sql.contains("id = 1")) {
                            return mockResultSet(List.of("id", "phone"), List.of(List.of(1L, "13800000001")), "users");
                        }
                        if (sql.contains("id = 2")) {
                            // 结果差异（值不同）
                            return mockResultSet(List.of("id", "phone"), List.of(List.of(2L, "13900009999")), "users");
                        }
                        // 第 3 条模拟目标实例报错
                        throw new SQLException("Unknown column 'phone' in field list");
                    });
                    return c;
                });

        Map<String, Object> execRes = service.executeReplayJob(dbaUser, 302L, Map.of("speedMultiplier", 5));
        assertEquals("COMPLETED", execRes.get("status"));
        assertEquals(1, execRes.get("errorCount"));
        assertEquals(1, execRes.get("resultDiffCount"));

        Map<String, Object> report = (Map<String, Object>) execRes.get("report");
        assertNotNull(report.get("latencyMatrix"));
        assertEquals(1, ((List<?>) report.get("errors")).size());
        assertEquals(1, ((List<?>) report.get("diffs")).size());

        // 验证百分位算法准确性
        assertEquals(50L, UltimatePlatformService.computePercentile(List.of(10L, 20L, 50L, 80L, 100L), 50));
        assertEquals(100L, UltimatePlatformService.computePercentile(List.of(10L, 20L, 50L, 80L, 100L), 95));
        assertEquals(100L, UltimatePlatformService.computePercentile(List.of(10L, 20L, 50L, 80L, 100L), 99));
    }

    // =========================================================================
    // 4. 数据库分支沙箱（3 项测试）
    // =========================================================================

    @Test
    void sandboxBranchCreateClonesSchemaAndMasksSensitiveSeedRows() throws Exception {
        Connection parentConn = mock(Connection.class);
        Connection branchConn = mock(Connection.class);
        Statement parentStmt = mock(Statement.class);
        Statement branchStmt = mock(Statement.class);
        when(parentConn.createStatement()).thenReturn(parentStmt);
        when(branchConn.createStatement()).thenReturn(branchStmt);

        // Mock SchemaLoader.loadMysql 查询
        PreparedStatement tablesPs = mock(PreparedStatement.class);
        when(tablesPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "TABLE_COMMENT"), List.of(List.of("customers", "客户表")), null));
        PreparedStatement colsPs = mock(PreparedStatement.class);
        when(colsPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "COLUMN_NAME", "COLUMN_TYPE", "IS_NULLABLE", "COLUMN_DEFAULT", "EXTRA", "COLUMN_COMMENT"),
                List.of(
                        Arrays.asList("customers", "id", "bigint", "NO", null, "", ""),
                        Arrays.asList("customers", "phone", "varchar(20)", "YES", null, "", ""),
                        Arrays.asList("customers", "id_card", "varchar(32)", "YES", null, "", "")
                ), null));
        PreparedStatement idxPs = mock(PreparedStatement.class);
        when(idxPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "INDEX_NAME", "NON_UNIQUE", "SEQ_IN_INDEX", "COLUMN_NAME"),
                List.of(List.of("customers", "PRIMARY", 0, 1, "id")), null));

        PreparedStatement seedSelectPs = mock(PreparedStatement.class);
        when(seedSelectPs.executeQuery()).thenReturn(mockResultSet(
                List.of("id", "phone", "id_card"),
                List.of(List.of(1L, "13812345678", "310101199001011234")),
                "customers"));

        when(parentConn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("information_schema.TABLES")) return tablesPs;
            if (sql.contains("information_schema.COLUMNS")) return colsPs;
            if (sql.contains("information_schema.STATISTICS")) return idxPs;
            return seedSelectPs;
        });
        when(parentStmt.executeQuery(startsWith("SHOW CREATE TABLE"))).thenReturn(mockResultSet(
                List.of("Table", "Create Table"),
                List.of(List.of("customers", "CREATE TABLE `customers` (`id` bigint NOT NULL, `phone` varchar(20), `id_card` varchar(32), PRIMARY KEY (`id`))")),
                null));

        List<Object> insertedParams = new ArrayList<>();
        PreparedStatement branchInsertPs = mock(PreparedStatement.class);
        when(branchConn.prepareStatement(startsWith("INSERT INTO"))).thenReturn(branchInsertPs);
        doAnswer(inv -> {
            insertedParams.add(inv.getArgument(1));
            return null;
        }).when(branchInsertPs).setObject(anyInt(), any());

        when(targetDataSourceManager.getConnection(eq(sourceMysql), contains("/shop?"), anyString(), anyString(), anyInt()))
                .thenReturn(parentConn);
        when(targetDataSourceManager.getConnection(eq(sourceMysql), contains("/pacer_branch_feat_vip?"), anyString(), anyString(), anyInt()))
                .thenReturn(branchConn);

        doAnswer(inv -> {
            DbSandboxBranch b = inv.getArgument(0);
            b.setId(401L);
            return 1;
        }).when(branchMapper).insert(any(DbSandboxBranch.class));

        Map<String, Object> created = service.createSandboxBranch(dbaUser, Map.of(
                "branchName", "feat-vip",
                "parentInstanceId", 101L,
                "parentDbName", "shop",
                "seedMode", "MASKED_SAMPLE",
                "sampleRowsLimit", 50,
                "ttlHours", 12
        ));

        assertEquals(401L, created.get("id"));
        assertEquals("pacer_branch_feat_vip", created.get("branchSchemaName"));
        assertEquals(1, created.get("tablesCloned"));
        assertEquals(1, created.get("seedRowsInserted"));
        assertEquals(2, created.get("maskedColumnsCount"));
        verify(parentStmt).execute("CREATE DATABASE IF NOT EXISTS `pacer_branch_feat_vip`");
        verify(branchInsertPs).executeBatch();
        // 严禁把原始手机号和身份证号写入沙箱分支！
        assertEquals(3, insertedParams.size());
        assertEquals("138****5678", insertedParams.get(1));
        assertEquals("3101**********1234", insertedParams.get(2));
    }

    @Test
    void sandboxBranchDiffMergeTicketCreatesGovernedTicketAndDropSafetyGuardBlocksNonBranchSchema() throws Exception {
        DbSandboxBranch branch = DbSandboxBranch.builder()
                .id(402L).tenantId("1").branchName("feat-coupon")
                .parentInstanceId(101L).parentDbName("shop")
                .branchSchemaName("pacer_branch_feat_coupon").status("ACTIVE").build();
        when(branchMapper.selectById(402L)).thenReturn(branch);

        // 分支多了一个 coupon_id 字段，主干没有
        Connection branchConn = mockMysqlSchemaConn("pacer_branch_feat_coupon", "orders",
                List.of(
                        Arrays.asList("orders", "id", "bigint", "NO", null, "", ""),
                        Arrays.asList("orders", "coupon_id", "bigint", "YES", null, "", "优惠券ID")
                ));
        Connection parentConn = mockMysqlSchemaConn("shop", "orders",
                List.of(Arrays.asList("orders", "id", "bigint", "NO", null, "", "")));

        when(targetDataSourceManager.getConnection(eq(sourceMysql), contains("/pacer_branch_feat_coupon?"), anyString(), anyString(), anyInt()))
                .thenReturn(branchConn);
        when(targetDataSourceManager.getConnection(eq(sourceMysql), contains("/shop?"), anyString(), anyString(), anyInt()))
                .thenReturn(parentConn);

        SqlTicket mergeTicket = new SqlTicket();
        mergeTicket.setId(91001L);
        mergeTicket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("dba_lin"), eq(101L), eq("shop"), eq("DDL_CHANGE"),
                contains("feat-coupon"), contains("ADD COLUMN `coupon_id`"), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(mergeTicket);

        Map<String, Object> diffRes = service.diffAndCreateMergeTicket(dbaUser, 402L, Collections.emptyMap());
        assertEquals(true, diffRes.get("hasChanges"));
        assertEquals(91001L, diffRes.get("ticketId"));
        assertEquals("MERGE_SUBMITTED", branch.getStatus());
        assertTrue(String.valueOf(diffRes.get("mergeSql")).contains("ADD COLUMN `coupon_id`"));

        // 安全红线：如果分支表名不是 pacer_branch_ 前缀，严禁执行 DROP DATABASE
        DbSandboxBranch tamperedBranch = DbSandboxBranch.builder()
                .id(403L).tenantId("1").branchName("evil")
                .parentInstanceId(101L).parentDbName("shop")
                .branchSchemaName("production_orders").status("ACTIVE").build();
        when(branchMapper.selectById(403L)).thenReturn(tamperedBranch);

        BusinessException guardEx = assertThrows(BusinessException.class,
                () -> service.dropSandboxBranch(dbaUser, 403L));
        assertEquals("A0403", guardEx.getCode());
    }

    @Test
    void sandboxBranchScheduledTtlReclamationDropsExpiredOnly() throws Exception {
        Clock fixedClock = Clock.fixed(Instant.parse("2026-06-01T12:00:00Z"), ZoneId.of("UTC"));
        service.setClock(fixedClock);

        DbSandboxBranch expired = DbSandboxBranch.builder()
                .id(405L).tenantId("1").branchName("old-feat")
                .parentInstanceId(101L).parentDbName("shop")
                .branchSchemaName("pacer_branch_old_feat")
                .expiresAt(Date.from(Instant.parse("2026-06-01T10:00:00Z")))
                .status("ACTIVE").build();
        when(branchMapper.selectList(any())).thenReturn(List.of(expired));

        Connection dropConn = mock(Connection.class);
        Statement dropStmt = mock(Statement.class);
        when(dropConn.createStatement()).thenReturn(dropStmt);
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(dropConn);

        int reclaimed = service.reclaimExpiredBranches();
        assertEquals(1, reclaimed);
        assertEquals("EXPIRED_DROPPED", expired.getStatus());
        verify(dropStmt).execute("DROP DATABASE IF EXISTS `pacer_branch_old_feat`");
        verify(branchMapper).updateById(expired);
    }

    // =========================================================================
    // 5. 零 SQL 参数化运营操作卡片（3 项测试）
    // =========================================================================

    @Test
    void actionCardCompilePreparedSqlIgnoresLiteralsCommentsAndCasts() {
        String sql = "SELECT id, amount::numeric, ':ignored_literal' AS tag -- :ignored_comment\n"
                + "FROM orders WHERE tenant = :tenant_code AND order_id = :order_id /* :block_ignored */";
        UltimatePlatformService.CompiledPreparedSql compiled = UltimatePlatformService.compileNamedSqlToPrepared(sql);
        assertEquals(List.of("tenant_code", "order_id"), compiled.paramNames());
        assertTrue(compiled.jdbcSql().contains("amount::numeric"));
        assertTrue(compiled.jdbcSql().contains("':ignored_literal'"));
        assertTrue(compiled.jdbcSql().contains("WHERE tenant = ? AND order_id = ?"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void actionCardReadLookupUsesPreparedStatementPreventsSqliMasksAndConsumesBudget() throws Exception {
        String fieldsJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "order_no", "type", "string", "required", true)
        ));
        OpsActionCard card = OpsActionCard.builder()
                .id(601L).tenantId("1").cardCode("lookup_order").title("客服订单点查")
                .instanceId(101L).dbName("shop").actionKind("READ_LOOKUP")
                .parameterizedSql("SELECT id, order_no, phone FROM orders WHERE order_no = :order_no")
                .formFieldsJson(fieldsJson).allowedRoles("OPS,USER").enabled(1).runCount(0).build();
        when(actionCardMapper.selectById(601L)).thenReturn(card);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("orders").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        AtomicReference<String> preparedSqlRef = new AtomicReference<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSqlRef.set(inv.getArgument(0));
            return ps;
        });
        when(ps.executeQuery()).thenReturn(mockResultSet(
                List.of("id", "order_no", "phone"),
                List.of(List.of(1001L, "ORD-001", "13800001234")),
                "orders"));
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        // 传入典型 SQL 注入载荷：必须严格作为 ? 绑定参数传入，零字符串拼接！
        String sqliPayload = "ORD-001' OR '1'='1";
        Map<String, Object> res = service.executeActionCard(opsUser, 601L,
                Map.of("params", Map.of("order_no", sqliPayload)));

        assertEquals("SELECT id, order_no, phone FROM orders WHERE order_no = ?", preparedSqlRef.get());
        verify(ps).setString(1, sqliPayload);

        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(1, rows.size());
        assertEquals("138****1234", rows.get(0).get("phone"), "Sensitive column must be masked");
        verify(sensitiveRowBudgetService).checkAndConsume(eq(opsUser), eq("L3"), eq(1L), eq(101L), eq("shop"));
        assertEquals(1, card.getRunCount());
    }

    @Test
    void actionCardTypeValidationAndApprovedPatchSubmitsSingleRowTicket() throws Exception {
        // 1. 保存无 WHERE 条件的 UPDATE 卡片必须被拒绝
        BusinessException noWhereEx = assertThrows(BusinessException.class, () -> service.saveActionCard(dbaUser, Map.of(
                "title", "危险批量更新",
                "instanceId", 101L,
                "dbName", "shop",
                "actionKind", "APPROVED_PATCH",
                "parameterizedSql", "UPDATE orders SET status = :status"
        )));
        assertEquals("A0403", noWhereEx.getCode());

        // 2. 强类型参数校验：number / enum / date / regex
        String fieldsJson = objectMapper.writeValueAsString(List.of(
                Map.of("name", "order_id", "type", "number", "required", true),
                Map.of("name", "status", "type", "enum", "required", true, "options", List.of("PAID", "REFUNDED")),
                Map.of("name", "biz_date", "type", "date", "required", true)
        ));
        OpsActionCard patchCard = OpsActionCard.builder()
                .id(602L).tenantId("1").cardCode("patch_order_status").title("受控单行订单退款标记")
                .instanceId(101L).dbName("shop").actionKind("APPROVED_PATCH")
                .parameterizedSql("UPDATE orders SET status = :status, biz_date = :biz_date WHERE id = :order_id")
                .formFieldsJson(fieldsJson).allowedRoles("ALL").requireApproval(1).enabled(1).runCount(0).build();
        when(actionCardMapper.selectById(602L)).thenReturn(patchCard);

        // 非法枚举值被拒绝
        assertThrows(BusinessException.class, () -> service.executeActionCard(opsUser, 602L, Map.of(
                "params", Map.of("order_id", "1001", "status", "HACKED", "biz_date", "2026-05-01"))));
        // 非法数字注入被拒绝
        assertThrows(BusinessException.class, () -> service.executeActionCard(opsUser, 602L, Map.of(
                "params", Map.of("order_id", "1001 OR 1=1", "status", "REFUNDED", "biz_date", "2026-05-01"))));

        // 合法参数 -> 生成受控单行工单（expectedRows = 1）
        SqlTicket ticket = new SqlTicket();
        ticket.setId(92001L);
        ticket.setStatus("AUDITING");
        when(ticketService.submitTicket(eq("ops_chen"), eq(101L), eq("shop"), eq("DML_CHANGE"),
                contains("patch_order_status"), contains("WHERE id = 1001"), isNull(), eq(1), isNull(), isNull()))
                .thenReturn(ticket);

        Map<String, Object> patchRes = service.executeActionCard(opsUser, 602L, Map.of(
                "params", Map.of("order_id", "1001", "status", "REFUNDED", "biz_date", "2026-05-01"),
                "reason", "客户核实退单"
        ));
        assertEquals("APPROVED_PATCH", patchRes.get("actionKind"));
        assertEquals(92001L, patchRes.get("ticketId"));
        verifyNoInteractions(targetDataSourceManager);
    }

    // =========================================================================
    // 6. 企业级定时脱敏报表订阅（3 项测试）
    // =========================================================================

    @Test
    void scheduledReportSubscriptionBlocksSsrfUrlsOnSaveAndRun() {
        // 云元数据地址 SSRF 拦截
        BusinessException ssrfEx1 = assertThrows(BusinessException.class, () -> service.saveReportSubscription(dbaUser, Map.of(
                "title", "每日营收日报",
                "instanceId", 101L,
                "dbName", "shop",
                "sqlQuery", "SELECT id, amount FROM orders LIMIT 10",
                "cronExpr", "0 0 9 * * ?",
                "deliveryChannel", "WEBHOOK",
                "recipientsConfig", "{\"webhookUrl\":\"http://169.254.169.254/latest/meta-data/\"}"
        )));
        assertEquals("A0403", ssrfEx1.getCode());

        // 回环地址 SSRF 拦截
        BusinessException ssrfEx2 = assertThrows(BusinessException.class, () -> service.saveReportSubscription(dbaUser, Map.of(
                "title", "回环测试",
                "instanceId", 101L,
                "dbName", "shop",
                "sqlQuery", "SELECT id FROM orders LIMIT 5",
                "cronExpr", "0 0 9 * * ?",
                "deliveryChannel", "FEISHU",
                "recipientsConfig", "https://127.0.0.1/internal-hook"
        )));
        assertEquals("A0403", ssrfEx2.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void scheduledReportRunNowMasksDataEncryptsArchiveAndDeliversWebhook() throws Exception {
        // 使用放行验证桩测试公网 Webhook 投递路径（SSRF 已在上一条使用真实 OutboundUrlValidator 严格测试）
        OutboundUrlValidator mockValidator = mock(OutboundUrlValidator.class);
        UltimatePlatformService svc = new UltimatePlatformService(
                cdcMapper, migrationMapper, replayJobMapper, branchMapper,
                actionCardMapper, reportSubMapper, notebookMapper,
                dbInstanceService, dbInstanceMapper, targetDataSourceManager,
                queryAuditLogMapper, dataMaskingRuleService, maskingEngine,
                sensitiveRowBudgetService, ticketService, exportArchiveCryptoService,
                notificationConfigService, emailService, mockValidator,
                auditChainService, objectMapper);

        AtomicReference<String> deliveredUrl = new AtomicReference<>();
        AtomicReference<String> deliveredPayload = new AtomicReference<>();
        svc.setWebhookPoster((url, body) -> {
            deliveredUrl.set(url);
            deliveredPayload.set(body);
            return 200;
        });

        ScheduledReportSubscription sub = ScheduledReportSubscription.builder()
                .id(701L).tenantId("1").title("大客户每日脱敏日报")
                .instanceId(101L).dbName("shop")
                .sqlQuery("SELECT region, total_amt, phone FROM vip_summary")
                .cronExpr("0 0 9 * * ?").chartType("BAR")
                .deliveryChannel("FEISHU")
                .recipientsConfig("{\"webhookUrl\":\"https://open.feishu.cn/open-apis/bot/v2/hook/demo\"}")
                .encryptAttachment(1).enabled(1).build();
        when(reportSubMapper.selectById(701L)).thenReturn(sub);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("vip_summary").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(mockResultSet(
                List.of("region", "total_amt", "phone"),
                List.of(
                        List.of("华东", 12500.5, "13800001111"),
                        List.of("华北", 9800.0, "13900002222")
                ),
                "vip_summary"));
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        Map<String, Object> runRes = svc.runReportSubscriptionNow(dbaUser, 701L);
        assertEquals("SUCCESS", runRes.get("status"));
        assertEquals("DELIVERED", runRes.get("deliveryStatus"));
        assertEquals(true, runRes.get("archiveEncrypted"));
        assertNotNull(runRes.get("passwordSha256"));
        assertFalse(runRes.containsKey("password"), "Plaintext archive password must NEVER appear in API response");
        assertTrue(((Long) runRes.get("archiveBytes")) > 0L);

        // 图表序列自动解析数值列
        Map<String, Object> chartSeries = (Map<String, Object>) runRes.get("chartSeries");
        assertEquals(List.of("华东", "华北"), chartSeries.get("categories"));
        assertEquals(1, ((List<?>) chartSeries.get("series")).size());

        // Webhook 推送载荷中必须是脱敏手机号
        verify(mockValidator, atLeastOnce()).validateOrThrow("https://open.feishu.cn/open-apis/bot/v2/hook/demo");
        assertEquals("https://open.feishu.cn/open-apis/bot/v2/hook/demo", deliveredUrl.get());
        assertTrue(deliveredPayload.get().contains("138****1111"));
        assertFalse(deliveredPayload.get().contains("13800001111"));
    }

    @Test
    void scheduledReportCronEvaluationHandlesDueAndNotDue() {
        assertNotNull(UltimatePlatformService.parseCronOrThrow("0 0 9 * * ?"));
        assertNotNull(UltimatePlatformService.parseCronOrThrow("0 9 * * *")); // 5-field normalized
        assertThrows(BusinessException.class, () -> UltimatePlatformService.parseCronOrThrow("not a cron"));

        LocalDateTime now = LocalDateTime.of(2026, 6, 1, 9, 5, 0);
        Date yesterdayRun = Date.from(LocalDateTime.of(2026, 5, 31, 9, 0, 0).atZone(ZoneId.systemDefault()).toInstant());
        Date justRan = Date.from(LocalDateTime.of(2026, 6, 1, 9, 1, 0).atZone(ZoneId.systemDefault()).toInstant());

        assertTrue(UltimatePlatformService.isCronDue("0 0 9 * * ?", yesterdayRun, now));
        assertFalse(UltimatePlatformService.isCronDue("0 0 9 * * ?", justRan, now));
    }

    // =========================================================================
    // 7. 协作式交互 SQL 笔记本（2 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void notebookUpstreamCellCteRewritingAndExecutionWithMasking() throws Exception {
        Map<String, Map<String, Object>> upstreams = Map.of(
                "cell_1", Map.of(
                        "columns", List.of("user_id", "city"),
                        "rows", List.of(
                                Map.of("user_id", 101L, "city", "上海"),
                                Map.of("user_id", 102L, "city", "O'Town")
                        )
                )
        );

        UltimatePlatformService.ResolvedNotebookSql resolved = UltimatePlatformService.resolveNotebookUpstreamRefs(
                "SELECT c.city, o.amount FROM $cell_1 c JOIN orders o ON o.user_id = c.user_id",
                upstreams, SqlDialect.MYSQL);

        assertEquals(List.of("cell_1"), resolved.referencedCells());
        assertTrue(resolved.rewrittenSql().startsWith("WITH _pacer_cell_1 AS (SELECT 101 AS `user_id`, '上海' AS `city` UNION ALL SELECT 102 AS `user_id`, 'O''Town' AS `city`)"));
        // 展开后的 CTE 必须通过 Druid 只读 AST 校验
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql(resolved.rewrittenSql(), false, "mysql"));

        // 完整执行单元格并固化脱敏快照
        String cellsJson = objectMapper.writeValueAsString(List.of(
                Map.of("id", "c1", "type", "SQL", "title", "基础城市列表", "content", "SELECT 101 AS user_id, '上海' AS city",
                        "snapshot", upstreams.get("cell_1")),
                Map.of("id", "c2", "type", "SQL", "title", "联合订单汇总",
                        "content", "SELECT c.city, o.phone FROM $cell_1 c JOIN orders o ON o.user_id = c.user_id",
                        "instanceId", 101L, "dbName", "shop", "chartType", "BAR")
        ));
        SqlNotebookDoc doc = SqlNotebookDoc.builder()
                .id(801L).tenantId("1").title("区域销售排障笔记本")
                .cellsJson(cellsJson).sharedFlag(1).createdBy(10L).createdByName("林DBA").build();
        when(notebookMapper.selectById(801L)).thenReturn(doc);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("orders").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(mockResultSet(
                List.of("city", "phone"),
                List.of(List.of("上海", "13899990000")),
                "orders"));
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        Map<String, Object> cellRes = service.executeNotebookCell(dbaUser, 801L, Map.of("cellId", "c2"));
        assertEquals(List.of("cell_1"), cellRes.get("referencedCells"));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) cellRes.get("rows");
        assertEquals("138****0000", rows.get(0).get("phone"));
        verify(notebookMapper).updateById(doc);
        assertTrue(doc.getCellsJson().contains("138****0000"));
        assertFalse(doc.getCellsJson().contains("13899990000"));
    }

    @Test
    void notebookExportHtmlEscapesXssPayloadsCleanly() throws Exception {
        String cellsJson = objectMapper.writeValueAsString(List.of(
                Map.of("id", "c1", "type", "MARKDOWN", "title", "说明<script>alert(1)</script>",
                        "content", "核查说明 <img src=x onerror=alert(2)>"),
                Map.of("id", "c2", "type", "SQL", "title", "明细", "content", "SELECT * FROM orders",
                        "snapshot", Map.of(
                                "columns", List.of("id", "remark"),
                                "rows", List.of(Map.of("id", "1", "remark", "<script>steal()</script>"))
                        ))
        ));
        SqlNotebookDoc doc = SqlNotebookDoc.builder()
                .id(802L).tenantId("1").title("复盘报告<script>x</script>")
                .description("<b>desc</b>").cellsJson(cellsJson)
                .sharedFlag(1).createdBy(10L).createdByName("林DBA").build();
        when(notebookMapper.selectById(802L)).thenReturn(doc);

        String html = service.exportNotebookHtml(dbaUser, 802L);
        assertTrue(html.startsWith("<!DOCTYPE html>"));
        assertFalse(html.contains("<script>"), "Exported HTML must escape all script tags");
        assertFalse(html.contains("<img src=x"), "Exported HTML must escape raw HTML attributes");
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertTrue(html.contains("&lt;script&gt;steal()&lt;/script&gt;"));
    }

    // =========================================================================
    // 8. 外键关联行钻取（物理 + 虚拟外键 + 脱敏 + LIMIT<=50 限制）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void relatedRowsDrillDownDiscoversPhysicalAndVirtualFksMasksAndClampsLimit() throws Exception {
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(101L).dbName("shop").tableName("users").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(md);

        // 1. 物理父表外键: orders.user_id -> users.id
        when(md.getImportedKeys(eq("shop"), isNull(), eq("orders"))).thenReturn(mockResultSet(
                List.of("FKCOLUMN_NAME", "PKTABLE_NAME", "PKCOLUMN_NAME", "FK_NAME"),
                List.of(List.of("user_id", "users", "id", "fk_orders_user")),
                null));

        // 2. 物理子表外键: order_items.order_id -> orders.id
        when(md.getExportedKeys(eq("shop"), isNull(), eq("orders"))).thenReturn(mockResultSet(
                List.of("PKCOLUMN_NAME", "FKTABLE_NAME", "FKCOLUMN_NAME", "FK_NAME"),
                List.of(List.of("id", "order_items", "order_id", "fk_items_order")),
                null));

        // 3. 虚拟外键表清单: orders.merchant_id -> merchants.id（无物理外键），shipments.order_id -> orders.id（无物理外键）
        when(md.getTables(eq("shop"), isNull(), eq("%"), any())).thenReturn(mockResultSet(
                List.of("TABLE_NAME"),
                List.of(List.of("orders"), List.of("users"), List.of("merchants"), List.of("order_items"), List.of("shipments")),
                null));
        when(md.getColumns(eq("shop"), isNull(), eq("orders"), eq("%"))).thenReturn(mockResultSet(
                List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("user_id"), List.of("merchant_id")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("users"), eq("%"))).thenReturn(mockResultSet(
                List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("phone")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("merchants"), eq("%"))).thenReturn(mockResultSet(
                List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("shop_name")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("order_items"), eq("%"))).thenReturn(mockResultSet(
                List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("order_id"), List.of("sku")), null));
        when(md.getColumns(eq("shop"), isNull(), eq("shipments"), eq("%"))).thenReturn(mockResultSet(
                List.of("COLUMN_NAME"), List.of(List.of("id"), List.of("order_id"), List.of("carrier")), null));

        List<String> executedLookupSqls = new ArrayList<>();
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            executedLookupSqls.add(sql);
            PreparedStatement ps = mock(PreparedStatement.class);
            if (sql.contains("`users`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("id", "phone"), List.of(List.of(88L, "13800005555")), "users"));
            } else if (sql.contains("`merchants`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("id", "shop_name"), List.of(List.of(7L, "稳骥旗舰店")), "merchants"));
            } else if (sql.contains("`order_items`")) {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("id", "order_id", "sku"), List.of(List.of(1L, 500L, "SKU-A")), "order_items"));
            } else {
                when(ps.executeQuery()).thenReturn(mockResultSet(
                        List.of("id", "order_id", "carrier"), List.of(List.of(9L, 500L, "顺丰")), "shipments"));
            }
            return ps;
        });
        when(targetDataSourceManager.getConnection(eq(sourceMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);

        // 传入超额 limit=999，必须强制截断至 <= 50
        Map<String, Object> res = service.drillDownRelatedRows(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop",
                "tableName", "orders",
                "limit", 999,
                "row", Map.of("id", 500L, "user_id", 88L, "merchant_id", 7L)
        ));

        assertEquals(50, res.get("limit"), "Related rows limit must be strictly clamped to <= 50");
        assertEquals(2, res.get("totalParentRelations"), "Should find 1 physical + 1 virtual parent");
        assertEquals(2, res.get("totalChildRelations"), "Should find 1 physical + 1 virtual child");
        assertTrue(executedLookupSqls.stream().allMatch(s -> s.contains("= ? LIMIT 50")),
                "All drill-down queries must use parameterized ? binding and clamped LIMIT 50");

        List<Map<String, Object>> parents = (List<Map<String, Object>>) res.get("parents");
        Map<String, Object> usersPanel = parents.stream()
                .filter(p -> "users".equals(p.get("targetTable"))).findFirst().orElseThrow();
        assertEquals("PHYSICAL_FK", usersPanel.get("relationType"));
        List<Map<String, Object>> userRows = (List<Map<String, Object>>) usersPanel.get("rows");
        assertEquals("138****5555", userRows.get(0).get("phone"), "Related parent phone must be masked");

        Map<String, Object> merchantPanel = parents.stream()
                .filter(p -> "merchants".equals(p.get("targetTable"))).findFirst().orElseThrow();
        assertEquals("VIRTUAL_FK", merchantPanel.get("relationType"));

        verify(sensitiveRowBudgetService).checkAndConsume(eq(dbaUser), eq("L3"), eq(4L), eq(101L), eq("shop"));
    }

    // =========================================================================
    // Mock JDBC 辅助工厂
    // =========================================================================

    private Connection mockChecksumConnection(String db, String table, List<String> cols, List<List<Object>> rows) throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(conn.getMetaData()).thenReturn(md);
        List<List<Object>> colMetaRows = cols.stream().map(c -> List.<Object>of(c)).toList();
        when(md.getColumns(eq(db), isNull(), eq(table), eq("%")))
                .thenReturn(mockResultSet(List.of("COLUMN_NAME"), colMetaRows, null));
        when(md.getPrimaryKeys(eq(db), isNull(), eq(table)))
                .thenReturn(mockResultSet(List.of("COLUMN_NAME"), List.of(List.of(cols.get(0))), null));

        Statement countStmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(countStmt);
        when(countStmt.executeQuery(startsWith("SELECT COUNT(*)"))).thenReturn(
                mockResultSet(List.of("cnt"), List.of(List.of((long) rows.size())), null));

        PreparedStatement dataPs = mock(PreparedStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(dataPs);
        when(dataPs.executeQuery()).thenReturn(mockResultSet(cols, rows, table));
        return conn;
    }

    private Connection mockMysqlSchemaConn(String db, String table, List<List<Object>> colRows) throws Exception {
        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(startsWith("SHOW CREATE TABLE"))).thenReturn(mockResultSet(
                List.of("Table", "Create Table"),
                List.of(List.of(table, "CREATE TABLE `" + table + "` (`id` bigint NOT NULL, PRIMARY KEY (`id`))")),
                null));

        PreparedStatement tablesPs = mock(PreparedStatement.class);
        when(tablesPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "TABLE_COMMENT"), List.of(List.of(table, "")), null));
        PreparedStatement colsPs = mock(PreparedStatement.class);
        when(colsPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "COLUMN_NAME", "COLUMN_TYPE", "IS_NULLABLE", "COLUMN_DEFAULT", "EXTRA", "COLUMN_COMMENT"),
                colRows, null));
        PreparedStatement idxPs = mock(PreparedStatement.class);
        when(idxPs.executeQuery()).thenReturn(mockResultSet(
                List.of("TABLE_NAME", "INDEX_NAME", "NON_UNIQUE", "SEQ_IN_INDEX", "COLUMN_NAME"),
                List.of(List.of(table, "PRIMARY", 0, 1, "id")), null));

        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("information_schema.TABLES")) return tablesPs;
            if (sql.contains("information_schema.COLUMNS")) return colsPs;
            return idxPs;
        });
        return conn;
    }

    private ResultSet mockResultSet(List<String> columns, List<List<Object>> rows, String tableName) {
        String safeTable = tableName != null ? tableName : "";
        ResultSetMetaData meta = (ResultSetMetaData) java.lang.reflect.Proxy.newProxyInstance(
                ResultSetMetaData.class.getClassLoader(),
                new Class<?>[]{ResultSetMetaData.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    if ("getColumnCount".equals(m)) return columns.size();
                    if ("getColumnLabel".equals(m) || "getColumnName".equals(m)) {
                        int idx = ((Integer) args[0]) - 1;
                        return columns.get(idx);
                    }
                    if ("getTableName".equals(m)) return safeTable;
                    if ("getSchemaName".equals(m) || "getCatalogName".equals(m)) return "";
                    if ("toString".equals(m)) return "ProxyResultSetMetaData";
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return false;
                    if (rt == int.class) return 0;
                    return null;
                });

        AtomicInteger cursor = new AtomicInteger(-1);
        return (ResultSet) java.lang.reflect.Proxy.newProxyInstance(
                ResultSet.class.getClassLoader(),
                new Class<?>[]{ResultSet.class},
                (proxy, method, args) -> {
                    String m = method.getName();
                    switch (m) {
                        case "getMetaData" -> {
                            return meta;
                        }
                        case "next" -> {
                            return cursor.incrementAndGet() < rows.size();
                        }
                        case "close" -> {
                            return null;
                        }
                        case "wasNull" -> {
                            return false;
                        }
                        case "getObject", "getString", "getLong", "getInt" -> {
                            Object arg0 = args[0];
                            int colIdx = -1;
                            if (arg0 instanceof Integer idx) {
                                colIdx = idx - 1;
                            } else if (arg0 instanceof String colName) {
                                for (int i = 0; i < columns.size(); i++) {
                                    if (columns.get(i).equalsIgnoreCase(colName)) {
                                        colIdx = i;
                                        break;
                                    }
                                }
                            }
                            Object v = (colIdx >= 0 && cursor.get() >= 0 && cursor.get() < rows.size())
                                    ? rows.get(cursor.get()).get(colIdx) : null;
                            if ("getObject".equals(m)) return v;
                            if ("getString".equals(m)) return v == null ? null : String.valueOf(v);
                            if ("getLong".equals(m)) {
                                if (v == null) return 0L;
                                return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
                            }
                            if (v == null) return 0;
                            return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
                        }
                        case "toString" -> {
                            return "ProxyResultSet";
                        }
                        default -> {
                            Class<?> rt = method.getReturnType();
                            if (rt == boolean.class) return false;
                            if (rt == int.class) return 0;
                            if (rt == long.class) return 0L;
                            return null;
                        }
                    }
                });
    }
}
