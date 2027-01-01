package com.wmdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.AiController;
import com.wmdb.controller.AiDbaController;
import com.wmdb.controller.SyncController;
import com.wmdb.exception.BusinessException;
import com.wmdb.license.LicenseService;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.DmlBackupPlan;
import com.wmdb.rollback.DmlBackupPlanner;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 企业级后端核心能力深化与打磨（7 大交付项）离线单元回归测试集。
 */
class UltimateCorePolishTest {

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
    // 1. AI DBA Agent 只读工具链 RCA 循环
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void d1_aiAgentRcaLoopGathersLiveEvidenceScrubsLiteralsAndComputesRootCauses() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        SlowQueryService slowSvc = mock(SlowQueryService.class);
        EnterprisePowerOpsService powerOps = mock(EnterprisePowerOpsService.class);
        AiSchemaContextService schemaCtxSvc = mock(AiSchemaContextService.class);
        AiService aiService = mock(AiService.class);

        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba_chen").role("DBA").build();
        DbInstance inst = buildInstance(10L, "prod-orders", "mysql", "jdbc:mysql://10.0.0.10:3306/shop");
        when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");

        when(slowSvc.analyzeSlowQueries(eq(dba), eq(10L), eq("shop"), anyInt(), eq(0L))).thenReturn(Map.of(
                "source", "PERFORMANCE_SCHEMA",
                "digestCount", 3,
                "fullScanCount", 2L,
                "items", List.of(Map.of("digestText", "SELECT * FROM orders WHERE mobile = ?", "execCount", 1200L, "avgMs", 860.5d, "fullScan", true))
        ));
        when(powerOps.analyzeBlockingTree(dba, 10L, true)).thenReturn(Map.of(
                "rootBlockerCount", 1,
                "totalBlockedSessions", 4,
                "probeStatus", "LIVE_PROBED",
                "roots", List.of(Map.of("sessionId", "9001", "waitSeconds", 42L, "downstreamBlockedCount", 4)),
                "deadlocks", List.of(Map.of("detectedAt", "2026-06-01 10:00:00"))
        ));
        when(slowSvc.recommendIndexes(eq(dba), eq(10L), eq("shop"), anyString())).thenReturn(Map.of(
                "metadataSource", "LIVE_SCHEMA",
                "recommendations", List.of(Map.of(
                        "table", "orders",
                        "indexName", "idx_orders_mobile_created",
                        "columns", List.of("mobile", "created_at"),
                        "ddl", "ALTER TABLE `shop`.`orders` ADD INDEX `idx_orders_mobile_created` (`mobile`, `created_at`);",
                        "reason", "高基数等值列优先"
                )),
                "warnings", List.of("SELECT *")
        ));
        when(schemaCtxSvc.loadPermittedSchemaContext(dba, 10L, "shop", null))
                .thenReturn("TABLE orders(id BIGINT, mobile VARCHAR(20), created_at DATETIME)");

        Connection explainConn = mockSingleQueryConnection(
                List.of("id", "table", "type", "key", "rows", "Extra"),
                List.of(orderedRow("id", 1, "table", "orders", "type", "ALL", "key", null, "rows", 250000L, "Extra", "Using where; Using filesort")));
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(explainConn);
        when(aiService.callLlm(anyString(), anyString())).thenReturn("综合建议：先终止 9001 长事务，再上线联合索引并改写 YEAR() 条件。");

        AiAgentService agent = new AiAgentService(instSvc, dsMgr, slowSvc, powerOps, schemaCtxSvc, aiService);
        String rawSql = "SELECT * FROM orders WHERE mobile = '13800138000' AND YEAR(created_at) = 2025 ORDER BY created_at DESC LIMIT 5000, 20";
        Map<String, Object> report = agent.diagnose(dba, AiAgentService.DiagnoseRequest.builder()
                .instanceId(10L)
                .dbName("shop")
                .sql(rawSql)
                .question("订单查询突然变慢，测试手机号 13800138000 查不到")
                .build());

        // 验证 6 步完整证据链
        List<Map<String, Object>> chain = (List<Map<String, Object>>) report.get("evidenceChain");
        assertEquals(6, chain.size());
        assertEquals("sql_safety_sanitizer", chain.get(0).get("tool"));
        assertEquals("slow_query_collector", chain.get(1).get("tool"));
        assertEquals("lock_blocking_tree_inspector", chain.get(2).get("tool"));
        assertEquals("schema_and_index_inspector", chain.get(3).get("tool"));
        assertEquals("explain_plan_analyzer", chain.get(4).get("tool"));
        assertEquals("llm_rca_synthesizer", chain.get(5).get("tool"));

        // 验证确定性根因覆盖锁阻塞、死锁、全表扫描、文件排序、函数包裹、SELECT *、深分页、慢查询热点
        List<Map<String, Object>> causes = (List<Map<String, Object>>) report.get("rootCauses");
        List<String> codes = causes.stream().map(c -> String.valueOf(c.get("code"))).toList();
        assertTrue(codes.contains("RCA-LOCK-001"));
        assertTrue(codes.contains("RCA-LOCK-002"));
        assertTrue(codes.contains("RCA-PLAN-001"));
        assertTrue(codes.contains("RCA-PLAN-002"));
        assertTrue(codes.contains("RCA-SQL-002"));
        assertTrue(codes.contains("RCA-SQL-003"));
        assertTrue(codes.contains("RCA-SQL-004"));
        assertTrue(codes.contains("RCA-SLOW-001"));

        // 验证索引建议与确定性 SQL 改写（YEAR(created_at) = 2025 -> 范围区间）
        List<Map<String, Object>> recIndexes = (List<Map<String, Object>>) report.get("recommendedIndexes");
        assertEquals(1, recIndexes.size());
        String rewrittenSql = String.valueOf(report.get("rewrittenSql"));
        assertTrue(rewrittenSql.contains("created_at >= '2025-01-01 00:00:00' AND created_at < '2026-01-01 00:00:00'"), rewrittenSql);

        // 验证安全检查与 LLM 出站字面量/手机号脱敏
        Map<String, Object> safety = (Map<String, Object>) report.get("safetyChecks");
        assertEquals(Boolean.TRUE, safety.get("readOnlyToolsOnly"));
        assertEquals(Boolean.TRUE, safety.get("explainAnalyzeBlocked"));
        assertEquals(Boolean.TRUE, safety.get("sqlReadOnlyVerified"));
        assertEquals(Boolean.TRUE, safety.get("sqlLiteralsScrubbed"));

        ArgumentCaptor<String> promptCap = ArgumentCaptor.forClass(String.class);
        verify(aiService).callLlm(anyString(), promptCap.capture());
        assertFalse(promptCap.getValue().contains("13800138000"), "Raw sensitive phone literal MUST NEVER leak to LLM");
        assertNotNull(report.get("llmSynthesis"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void d1_aiAgentBlocksLiveExplainOnWriteSqlAndPreservesInteractBackCompat() {
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        AiAgentService agent = new AiAgentService(null, dsMgr, null, null, null, null);

        Map<String, Object> writeReport = agent.diagnose(null, AiAgentService.DiagnoseRequest.builder()
                .sql("DELETE FROM orders WHERE name LIKE '%abc%'")
                .question("为什么删除慢")
                .build());
        Map<String, Object> safety = (Map<String, Object>) writeReport.get("safetyChecks");
        assertEquals(Boolean.FALSE, safety.get("sqlReadOnlyVerified"));
        verifyNoInteractions(dsMgr);

        // 兼容旧版 interactWithAgent(String) 入口
        String text = agent.interactWithAgent("帮我诊断慢查询: SELECT * FROM orders WHERE title LIKE '%vip%'");
        assertTrue(text.contains("诊断完成"), text);
        assertTrue(text.contains("LIKE"), text);
        assertFalse(text.contains("正在自主规划和执行"), "Legacy stub text must be replaced by real RCA summary");
    }

    @Test
    void d1_aiControllersExposeDiagnoseEndpointsCleanly() throws Exception {
        AiService aiService = mock(AiService.class);
        when(aiService.callLlm(anyString(), anyString())).thenReturn("(AI 提示) 未配置真实 API Key");
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        SysUser user = SysUser.builder().id(1L).tenantId("1").username("dev1").role("DEV").build();
        when(guard.requireAuthenticatedUser()).thenReturn(user);

        AiController aiController = new AiController(aiService, mock(AiConfigService.class), guard);
        AiController.AgentDiagnoseRequest req = new AiController.AgentDiagnoseRequest();
        req.setSql("SELECT * FROM orders WHERE YEAR(created_at) = 2024");
        req.setQuestion("查询慢");
        Result<Map<String, Object>> r1 = aiController.diagnoseWithAgent(req);
        assertEquals("00000", r1.getCode());
        assertNotNull(r1.getData().get("rootCauses"));
        assertNotNull(r1.getData().get("evidenceChain"));

        AiDbaService dbaService = new AiDbaService(aiService);
        dbaService.setAiAgentService(new AiAgentService());
        AiDbaController dbaController = new AiDbaController(dbaService, guard);
        AiDbaController.DbaQuestionRequest dReq = new AiDbaController.DbaQuestionRequest();
        dReq.setSql("SELECT * FROM users WHERE name LIKE '%tom'");
        dReq.setQuestion("为何不走索引");
        Result<Map<String, Object>> r2 = dbaController.diagnoseWithContext(dReq);
        assertEquals("00000", r2.getCode());
        assertNotNull(r2.getData().get("answer"));
        assertNotNull(r2.getData().get("rootCauses"));
    }

    // =========================================================================
    // 2. 实时网络 Binlog 与多方言时间点闪回
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void d2_liveMysqlBinlogExtractionProbesMasterLogsEventsColumnsAndCreatesTicket() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        TicketService ticketSvc = mock(TicketService.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(10L, "mysql-prod", "mysql", "jdbc:mysql://10.0.0.1:3306/shop");
        when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);

        ResultSet rsMaster = mockResultSet(List.of("File", "Position", "Binlog_Do_DB", "Binlog_Ignore_DB", "Executed_Gtid_Set"),
                List.of(orderedRow("File", "mysql-bin.000012", "Position", 8840L, "Binlog_Do_DB", "", "Binlog_Ignore_DB", "", "Executed_Gtid_Set", "uuid-1:1-100")));
        ResultSet rsLogs = mockResultSet(List.of("Log_name", "File_size"),
                List.of(orderedRow("Log_name", "mysql-bin.000012", "File_size", 1048576L)));
        String rowEventInfo = "### DELETE FROM `shop`.`orders`\n### WHERE\n###   @1=9001\n###   @2='PAID'\n";
        ResultSet rsEvents = mockResultSet(List.of("Log_name", "Pos", "Event_type", "Server_id", "End_log_pos", "Info"),
                List.of(
                        orderedRow("Log_name", "mysql-bin.000012", "Pos", 120L, "Event_type", "Gtid", "Server_id", 1L, "End_log_pos", 185L, "Info", "SET @@SESSION.GTID_NEXT= 'uuid-1:99'"),
                        orderedRow("Log_name", "mysql-bin.000012", "Pos", 185L, "Event_type", "Table_map", "Server_id", 1L, "End_log_pos", 260L, "Info", "table_id: 108 (shop.orders)"),
                        orderedRow("Log_name", "mysql-bin.000012", "Pos", 260L, "Event_type", "Delete_rows", "Server_id", 1L, "End_log_pos", 340L, "Info", rowEventInfo)
                ));
        when(st.executeQuery("SHOW MASTER STATUS")).thenReturn(rsMaster);
        when(st.executeQuery("SHOW BINARY LOGS")).thenReturn(rsLogs);
        when(st.executeQuery(startsWith("SHOW BINLOG EVENTS IN 'mysql-bin.000012'"))).thenReturn(rsEvents);

        PreparedStatement psCols = mock(PreparedStatement.class);
        ResultSet rsCols = mockResultSet(List.of("COLUMN_NAME", "COLUMN_KEY"),
                List.of(orderedRow("COLUMN_NAME", "id", "COLUMN_KEY", "PRI"),
                        orderedRow("COLUMN_NAME", "status", "COLUMN_KEY", "")));
        when(conn.prepareStatement(contains("information_schema.COLUMNS"))).thenReturn(psCols);
        when(psCols.executeQuery()).thenReturn(rsCols);
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

        SqlTicket createdTicket = new SqlTicket();
        createdTicket.setId(777L);
        createdTicket.setStatus("AUDITING");
        when(ticketSvc.submitTicket(eq("dba"), eq(10L), eq("shop"), eq("DATA_RECOVERY"), anyString(), contains("INSERT INTO `shop`.`orders`"),
                isNull(), anyInt(), isNull(), isNull())).thenReturn(createdTicket);

        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), dsMgr,
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, ticketSvc);

        Map<String, Object> res = svc.extractLiveFlashback(dba, EnterprisePowerOpsService.LiveFlashbackExtractRequest.builder()
                .instanceId(10L).dbName("shop").tableName("orders").createTicket(true).build());

        assertEquals("LIVE_MYSQL_BINLOG", res.get("mode"));
        assertEquals("LIVE_EXTRACTED", res.get("probeStatus"));
        assertEquals(List.of("id", "status"), res.get("tableColumns"));
        assertEquals(List.of("id"), res.get("primaryKeyColumns"));
        String undo = String.valueOf(res.get("undoScript"));
        assertTrue(undo.contains("INSERT INTO `shop`.`orders` (`id`, `status`) VALUES (9001, 'PAID');"), undo);
        Map<String, Object> ticket = (Map<String, Object>) res.get("ticket");
        assertEquals(Boolean.TRUE, ticket.get("created"));
        assertEquals("777", ticket.get("ticketId"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void d2_oracleVersionsBetweenTimestampGeneratesLifoUndoSql() {
        List<Map<String, Object>> versionRows = List.of(
                orderedRow("VERSIONS_OPERATION", null, "VERSIONS_XID", "0000", "ID", 1L, "BALANCE", 500),
                orderedRow("VERSIONS_OPERATION", "U", "VERSIONS_XID", "0001", "ID", 1L, "BALANCE", 100),
                orderedRow("VERSIONS_OPERATION", "D", "VERSIONS_XID", "0002", "ID", 1L, "BALANCE", 100),
                orderedRow("VERSIONS_OPERATION", "I", "VERSIONS_XID", "0003", "ID", 2L, "BALANCE", 999)
        );
        Map<String, Object> res = EnterprisePowerOpsService.parseOracleFlashbackVersions(
                "FIN", "ACCOUNTS", versionRows, List.of("ID"));
        List<Map<String, Object>> diffs = (List<Map<String, Object>>) res.get("diffs");
        assertEquals(3, diffs.size());
        // LIFO: 先撤回 INSERT(ID=2) -> DELETE，再撤回 DELETE(ID=1) -> INSERT，再撤回 UPDATE(ID=1) -> UPDATE 500
        assertTrue(String.valueOf(diffs.get(0).get("undoSql")).startsWith("DELETE FROM \"FIN\".\"ACCOUNTS\" WHERE \"ID\" = 2"));
        assertTrue(String.valueOf(diffs.get(1).get("undoSql")).startsWith("INSERT INTO \"FIN\".\"ACCOUNTS\" (\"ID\", \"BALANCE\") VALUES (1, 100)"));
        assertTrue(String.valueOf(diffs.get(2).get("undoSql")).startsWith("UPDATE \"FIN\".\"ACCOUNTS\" SET \"BALANCE\" = 500 WHERE \"ID\" = 1"));
    }

    @Test
    void d2_tidbFlashbackFallsBackToSessionSnapshotAndResetsSnapshot() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(11L, "tidb-prod", "tidb", "jdbc:mysql://10.0.0.11:4000/trade");
        when(instSvc.requireInstanceAccess(11L, dba)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(contains("AS OF TIMESTAMP"))).thenThrow(new SQLException("AS OF syntax unsupported on old TiDB"));

        ResultSet pastRs = mockResultSet(List.of("id", "amount"), List.of(orderedRow("id", 10L, "amount", 888)));
        ResultSet nowRs = mockResultSet(List.of("id", "amount"), List.of(orderedRow("id", 10L, "amount", 0)));
        when(st.executeQuery(argThat(s -> s != null && !s.contains("AS OF TIMESTAMP")))).thenReturn(pastRs, nowRs);
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), dsMgr,
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);

        Map<String, Object> res = svc.extractLiveFlashback(dba, EnterprisePowerOpsService.LiveFlashbackExtractRequest.builder()
                .instanceId(11L).dbName("trade").tableName("ledger")
                .targetTimestamp("2026-06-01 10:00:00").primaryKeyColumns(List.of("id")).build());

        assertEquals("LIVE_TIDB_SESSION_SNAPSHOT", res.get("mode"));
        assertTrue(String.valueOf(res.get("undoScript")).contains("UPDATE `trade`.`ledger` SET `amount` = 888 WHERE `id` = 10"));
        verify(st).execute("SET @@tidb_snapshot = '2026-06-01 10:00:00'");
        verify(st).execute("SET @@tidb_snapshot = ''");
    }

    @Test
    @SuppressWarnings("unchecked")
    void d2_postgresLogicalSlotParserHandlesWal2JsonV1V2AndTestDecoding() {
        List<EnterprisePowerOpsService.PgLogicalChangeRecord> records = List.of(
                // wal2json v1 DELETE
                new EnterprisePowerOpsService.PgLogicalChangeRecord("0/101", "501",
                        "{\"change\":[{\"kind\":\"delete\",\"schema\":\"public\",\"table\":\"orders\",\"oldkeys\":{\"keynames\":[\"id\",\"status\"],\"keyvalues\":[101,\"PAID\"]}}]}"),
                // wal2json v2 UPDATE
                new EnterprisePowerOpsService.PgLogicalChangeRecord("0/102", "502",
                        "{\"action\":\"U\",\"schema\":\"public\",\"table\":\"orders\",\"identity\":[{\"name\":\"id\",\"value\":102},{\"name\":\"status\",\"value\":\"OPEN\"}],\"columns\":[{\"name\":\"id\",\"value\":102},{\"name\":\"status\",\"value\":\"CLOSED\"}]}"),
                // test_decoding INSERT
                new EnterprisePowerOpsService.PgLogicalChangeRecord("0/103", "503",
                        "table public.orders: INSERT: id[bigint]:103 status[character varying]:'WRONG'")
        );
        Map<String, Object> parsed = EnterprisePowerOpsService.parsePostgresLogicalChanges(
                records, "public", "orders", "AUTO", List.of("id"));

        List<Map<String, Object>> diffs = (List<Map<String, Object>>) parsed.get("diffs");
        assertEquals(3, diffs.size());
        // LIFO 逆序
        assertTrue(String.valueOf(diffs.get(0).get("undoSql")).startsWith("DELETE FROM \"public\".\"orders\" WHERE \"id\" = 103"));
        assertTrue(String.valueOf(diffs.get(1).get("undoSql")).startsWith("UPDATE \"public\".\"orders\" SET \"status\" = 'OPEN' WHERE \"id\" = 102"));
        assertTrue(String.valueOf(diffs.get(2).get("undoSql")).startsWith("INSERT INTO \"public\".\"orders\" (\"id\", \"status\") VALUES (101, 'PAID')"));
    }

    // =========================================================================
    // 3. 联邦 SQL：WITH CTE、UNION/INTERSECT/EXCEPT、窗口函数与单源远端下推
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void d3_federatedSqlSupportsSequentialWithCtesAndDerivedTables() {
        EnterprisePowerOpsService.InMemoryTable users = new EnterprisePowerOpsService.InMemoryTable(
                "u", List.of("id", "name", "city"), List.of(
                orderedRow("id", 1, "name", "Alice", "city", "Shanghai"),
                orderedRow("id", 2, "name", "Bob", "city", "Shanghai"),
                orderedRow("id", 3, "name", "Carol", "city", "Beijing")
        ));
        EnterprisePowerOpsService.InMemoryTable orders = new EnterprisePowerOpsService.InMemoryTable(
                "o", List.of("oid", "uid", "amount"), List.of(
                orderedRow("oid", 10, "uid", 1, "amount", 500),
                orderedRow("oid", 11, "uid", 2, "amount", 100),
                orderedRow("oid", 12, "uid", 3, "amount", 900)
        ));
        String cteSql = """
                WITH big_orders AS (
                    SELECT o.uid, o.amount FROM o WHERE o.amount >= 200
                ),
                city_agg AS (
                    SELECT u.city, SUM(b.amount) AS total_amt
                    FROM big_orders b INNER JOIN u ON b.uid = u.id
                    GROUP BY u.city
                )
                SELECT city, total_amt FROM city_agg ORDER BY total_amt DESC
                """;
        Map<String, Object> res = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                Map.of("u", users, "o", orders), cteSql, 100);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(2, rows.size());
        assertEquals("Beijing", rows.get(0).get("city"));
        assertEquals(900L, ((Number) rows.get(0).get("total_amt")).longValue());
        assertEquals("Shanghai", rows.get(1).get("city"));
        assertEquals(500L, ((Number) rows.get(1).get("total_amt")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void d3_federatedSqlSupportsUnionUnionAllIntersectAndExcept() {
        EnterprisePowerOpsService.InMemoryTable a = new EnterprisePowerOpsService.InMemoryTable(
                "a", List.of("id", "tag"), List.of(
                orderedRow("id", 1, "tag", "A"),
                orderedRow("id", 2, "tag", "B"),
                orderedRow("id", 3, "tag", "C")
        ));
        EnterprisePowerOpsService.InMemoryTable b = new EnterprisePowerOpsService.InMemoryTable(
                "b", List.of("id", "tag"), List.of(
                orderedRow("id", 2, "tag", "B"),
                orderedRow("id", 3, "tag", "C"),
                orderedRow("id", 4, "tag", "D")
        ));
        Map<String, EnterprisePowerOpsService.InMemoryTable> tables = Map.of("a", a, "b", b);

        // UNION ALL -> 6 rows
        Map<String, Object> unionAll = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "SELECT id, tag FROM a UNION ALL SELECT id, tag FROM b", 100);
        assertEquals(6, ((List<?>) unionAll.get("rows")).size());

        // UNION -> 4 deduplicated rows
        Map<String, Object> union = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "SELECT id, tag FROM a UNION SELECT id, tag FROM b ORDER BY id ASC", 100);
        List<Map<String, Object>> uRows = (List<Map<String, Object>>) union.get("rows");
        assertEquals(4, uRows.size());
        assertEquals(1, ((Number) uRows.get(0).get("id")).intValue());
        assertEquals(4, ((Number) uRows.get(3).get("id")).intValue());

        // INTERSECT -> ids 2, 3
        Map<String, Object> intersect = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "SELECT id, tag FROM a INTERSECT SELECT id, tag FROM b ORDER BY id ASC", 100);
        List<Map<String, Object>> iRows = (List<Map<String, Object>>) intersect.get("rows");
        assertEquals(2, iRows.size());
        assertEquals(2, ((Number) iRows.get(0).get("id")).intValue());
        assertEquals(3, ((Number) iRows.get(1).get("id")).intValue());

        // EXCEPT -> id 1 only
        Map<String, Object> except = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "SELECT id, tag FROM a EXCEPT SELECT id, tag FROM b", 100);
        List<Map<String, Object>> eRows = (List<Map<String, Object>>) except.get("rows");
        assertEquals(1, eRows.size());
        assertEquals(1, ((Number) eRows.get(0).get("id")).intValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void d3_federatedSqlSupportsWindowFunctionsRowNumberRankDenseRankAndAggregates() {
        EnterprisePowerOpsService.InMemoryTable sales = new EnterprisePowerOpsService.InMemoryTable(
                "s", List.of("dept", "emp", "amt"), List.of(
                orderedRow("dept", "SH", "emp", "E1", "amt", 300),
                orderedRow("dept", "SH", "emp", "E2", "amt", 300),
                orderedRow("dept", "SH", "emp", "E3", "amt", 100),
                orderedRow("dept", "BJ", "emp", "E4", "amt", 500)
        ));
        String winSql = """
                SELECT s.dept, s.emp, s.amt,
                       ROW_NUMBER() OVER (PARTITION BY s.dept ORDER BY s.amt DESC) AS rn,
                       RANK() OVER (PARTITION BY s.dept ORDER BY s.amt DESC) AS rnk,
                       DENSE_RANK() OVER (PARTITION BY s.dept ORDER BY s.amt DESC) AS drnk,
                       SUM(s.amt) OVER (PARTITION BY s.dept) AS dept_total,
                       AVG(s.amt) OVER (PARTITION BY s.dept) AS dept_avg,
                       COUNT(*) OVER (PARTITION BY s.dept) AS dept_cnt,
                       SUM(s.amt) OVER (PARTITION BY s.dept ORDER BY s.amt DESC) AS running_sum
                FROM s
                ORDER BY s.dept ASC, rn ASC
                """;
        Map<String, Object> res = EnterprisePowerOpsService.executeInMemoryFederatedSql(
                Map.of("s", sales), winSql, 100);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(4, rows.size());

        // BJ: 1 row
        assertEquals("BJ", rows.get(0).get("dept"));
        assertEquals(1L, ((Number) rows.get(0).get("rn")).longValue());
        assertEquals(500L, ((Number) rows.get(0).get("dept_total")).longValue());

        // SH: amt=300, 300, 100 -> rn=1,2,3; rnk=1,1,3; drnk=1,1,2; dept_total=700; running_sum=600,600,700
        assertEquals("SH", rows.get(1).get("dept"));
        assertEquals(1L, ((Number) rows.get(1).get("rnk")).longValue());
        assertEquals(1L, ((Number) rows.get(2).get("rnk")).longValue());
        assertEquals(3L, ((Number) rows.get(3).get("rnk")).longValue());
        assertEquals(2L, ((Number) rows.get(3).get("drnk")).longValue());
        assertEquals(700L, ((Number) rows.get(1).get("dept_total")).longValue());
        assertEquals(3L, ((Number) rows.get(1).get("dept_cnt")).longValue());
        assertEquals(600L, ((Number) rows.get(1).get("running_sum")).longValue());
        assertEquals(700L, ((Number) rows.get(3).get("running_sum")).longValue());
    }

    @Test
    void d3_federatedSqlPlansRemoteWherePredicateAndColumnProjectionPushdownSafely() {
        String fedSql = "SELECT u.id, u.name, o.amount FROM u INNER JOIN o ON u.id = o.user_id "
                + "WHERE u.city = 'Shanghai' AND o.amount >= 100 AND u.level = o.min_level";

        EnterprisePowerOpsService.SourcePushdownPlan uPlan = EnterprisePowerOpsService.planSourcePushdown(
                fedSql, "u", "users", "user_db", "mysql");
        assertTrue(uPlan.pushdownApplied());
        assertTrue(uPlan.pushedColumns().containsAll(List.of("id", "name", "city", "level")));
        assertEquals(1, uPlan.pushedPredicates().size());
        assertTrue(uPlan.optimizedSql().contains("WHERE (`city` = 'Shanghai')"), uPlan.optimizedSql());
        assertFalse(uPlan.optimizedSql().contains("min_level"), "Cross-source predicate must NOT be pushed");

        EnterprisePowerOpsService.SourcePushdownPlan oPlan = EnterprisePowerOpsService.planSourcePushdown(
                fedSql, "o", "orders", "order_db", "postgresql");
        assertTrue(oPlan.pushdownApplied());
        assertTrue(oPlan.optimizedSql().contains("WHERE (\"amount\" >= 100)"), oPlan.optimizedSql());

        // LEFT JOIN 右表可空侧绝不下推 WHERE 谓词，避免破坏外连接语义
        String leftJoinSql = "SELECT u.id, o.amount FROM u LEFT JOIN o ON u.id = o.user_id WHERE o.status IS NULL";
        EnterprisePowerOpsService.SourcePushdownPlan rightNullablePlan = EnterprisePowerOpsService.planSourcePushdown(
                leftJoinSql, "o", "orders", "order_db", "mysql");
        assertTrue(rightNullablePlan.pushedPredicates().isEmpty(), "Must not push WHERE predicate to nullable right side of LEFT JOIN");
    }

    // =========================================================================
    // 4. 存储空间 Treemap、膨胀率、90 天预测与零命中/冗余索引顾问
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void d4_storageBloatAdvisorBuildsTreemap90dForecastUnusedAndRedundantIndexes() {
        long thirtyDaysAgo = System.currentTimeMillis() - 30L * 86400_000L;
        List<EnterprisePowerOpsService.TableStorageMetric> tables = List.of(
                new EnterprisePowerOpsService.TableStorageMetric("shop", "orders", "InnoDB", 1_000_000L,
                        500L * 1024 * 1024, 200L * 1024 * 1024, 300L * 1024 * 1024, 1_000_000L, 0L, new Date(thirtyDaysAgo)),
                new EnterprisePowerOpsService.TableStorageMetric("shop", "users", "InnoDB", 50_000L,
                        40L * 1024 * 1024, 10L * 1024 * 1024, 2L * 1024 * 1024, 50_000L, 0L, new Date(thirtyDaysAgo))
        );
        List<EnterprisePowerOpsService.IndexUsageMetric> usages = List.of(
                new EnterprisePowerOpsService.IndexUsageMetric("shop", "orders", "idx_legacy_tag", 0L, 0L, 5200L, 64L * 1024 * 1024, false),
                new EnterprisePowerOpsService.IndexUsageMetric("shop", "orders", "idx_uid_status", 18000L, 18000L, 5200L, 96L * 1024 * 1024, false)
        );
        List<EnterprisePowerOpsService.IndexDefinitionMeta> defs = List.of(
                new EnterprisePowerOpsService.IndexDefinitionMeta("shop", "orders", "PRIMARY", true, true, List.of("id")),
                new EnterprisePowerOpsService.IndexDefinitionMeta("shop", "orders", "idx_uid", false, false, List.of("user_id")),
                new EnterprisePowerOpsService.IndexDefinitionMeta("shop", "orders", "idx_uid_status", false, false, List.of("user_id", "status")),
                // UNIQUE(order_no) 即使被非唯一 (order_no, status) 前缀覆盖，也绝不可判为冗余！
                new EnterprisePowerOpsService.IndexDefinitionMeta("shop", "orders", "uk_order_no", true, false, List.of("order_no")),
                new EnterprisePowerOpsService.IndexDefinitionMeta("shop", "orders", "idx_order_no_status", false, false, List.of("order_no", "status"))
        );

        Map<String, Object> report = EnterprisePowerOpsService.analyzeStorageBloatAndIndexes("mysql", tables, usages, defs);
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        assertEquals(2, summary.get("tableCount"));
        assertEquals(1, summary.get("bloatedTableCount"));
        assertEquals(1, summary.get("unusedIndexCount"));
        assertEquals(1, summary.get("redundantIndexCount"));

        Map<String, Object> treemap = (Map<String, Object>) report.get("treemap");
        List<Map<String, Object>> dbNodes = (List<Map<String, Object>>) treemap.get("children");
        assertEquals(1, dbNodes.size());
        assertEquals("shop", dbNodes.get(0).get("name"));

        List<Map<String, Object>> unused = (List<Map<String, Object>>) report.get("unusedIndexes");
        assertEquals("idx_legacy_tag", unused.get(0).get("indexName"));
        assertTrue(String.valueOf(unused.get(0).get("dropDdl")).contains("DROP INDEX `idx_legacy_tag`"));

        List<Map<String, Object>> redundant = (List<Map<String, Object>>) report.get("redundantIndexes");
        assertEquals(1, redundant.size());
        assertEquals("idx_uid", redundant.get(0).get("indexName"));
        assertEquals("idx_uid_status", redundant.get(0).get("coveredByIndex"));

        Map<String, Object> forecast = (Map<String, Object>) report.get("growthProjection90d");
        assertTrue(((Number) forecast.get("projected90dMb")).doubleValue() > ((Number) forecast.get("currentSizeMb")).doubleValue());
        assertEquals(7, ((List<?>) forecast.get("milestones")).size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void d4_storageBloatPostgresAndSlimTicketGeneratorBlocksPrimaryAndBuildsPgRepack() {
        List<EnterprisePowerOpsService.TableStorageMetric> pgTables = List.of(
                new EnterprisePowerOpsService.TableStorageMetric("public", "events", "heap", 600_000L,
                        800L * 1024 * 1024, 200L * 1024 * 1024, 0L, 600_000L, 400_000L, null)
        );
        Map<String, Object> pgReport = EnterprisePowerOpsService.analyzeStorageBloatAndIndexes(
                "postgresql", pgTables, Collections.emptyList(), Collections.emptyList());
        List<Map<String, Object>> bloated = (List<Map<String, Object>>) pgReport.get("bloatedTables");
        assertEquals(1, bloated.size());
        assertEquals(40.0d, ((Number) bloated.get(0).get("bloatPct")).doubleValue());
        assertEquals("PG_REPACK", bloated.get(0).get("recommendedAction"));

        // 1-Click 瘦身工单生成 & 拦截 PRIMARY 删除
        DbInstanceService instSvc = mock(DbInstanceService.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance pgInst = buildInstance(20L, "pg-core", "postgresql", "jdbc:postgresql://10.0.0.20:5432/analytics");
        pgInst.setHost("10.0.0.20");
        pgInst.setPort(5432);
        pgInst.setDatabaseName("analytics");
        when(instSvc.requireInstanceAccess(20L, dba)).thenReturn(pgInst);

        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);

        assertThrows(BusinessException.class, () -> svc.createStorageSlimTicket(dba,
                EnterprisePowerOpsService.StorageSlimTicketRequest.builder()
                        .instanceId(20L).dbName("public").actionType("DROP_INDEX")
                        .targets(List.of(EnterprisePowerOpsService.StorageSlimTarget.builder()
                                .tableName("events").indexName("PRIMARY").build()))
                        .build()));

        Map<String, Object> slimRes = svc.createStorageSlimTicket(dba,
                EnterprisePowerOpsService.StorageSlimTicketRequest.builder()
                        .instanceId(20L).dbName("public").autoSubmit(false)
                        .targets(List.of(
                                EnterprisePowerOpsService.StorageSlimTarget.builder()
                                        .tableName("events").indexName("idx_unused_old").action("DROP_INDEX").build(),
                                EnterprisePowerOpsService.StorageSlimTarget.builder()
                                        .tableName("events").action("PG_REPACK").build()
                        ))
                        .build());
        String script = String.valueOf(slimRes.get("sqlScript"));
        assertTrue(script.contains("DROP INDEX CONCURRENTLY IF EXISTS \"public\".\"idx_unused_old\";"), script);
        assertTrue(script.contains("VACUUM (ANALYZE) \"public\".\"events\";"), script);
        List<List<String>> repackCmds = (List<List<String>>) slimRes.get("pgRepackCommands");
        assertEquals(1, repackCmds.size());
        assertEquals("pg_repack", repackCmds.get(0).get(0));
    }

    // =========================================================================
    // 5. gh-ost 交互式 Socket/Flag 控制、ALGORITHM=INSTANT 可行性与 pg_repack
    // =========================================================================

    @Test
    void d5_instantDdlFeasibilityDetectsInstantInplaceAndCopyAcrossVersionsAndDialects() {
        // MySQL 8.0.29+ 任意位置 ADD COLUMN / DROP COLUMN -> INSTANT
        Map<String, Object> m829 = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "mysql", "8.0.36", "ALTER TABLE orders ADD COLUMN tag VARCHAR(32) DEFAULT '' AFTER status");
        assertEquals("INSTANT", m829.get("algorithm"));
        assertEquals(Boolean.TRUE, m829.get("instantSupported"));
        assertEquals(Boolean.FALSE, m829.get("requiresShadowTool"));
        assertTrue(String.valueOf(m829.get("recommendedSql")).contains("ALGORITHM=INSTANT"));

        // MySQL 8.0.18 DROP COLUMN 不支持 INSTANT -> INPLACE
        Map<String, Object> m818Drop = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "mysql", "8.0.18", "ALTER TABLE orders DROP COLUMN legacy_flag");
        assertEquals("INPLACE", m818Drop.get("algorithm"));
        assertEquals(Boolean.FALSE, m818Drop.get("instantSupported"));

        // MySQL 5.7 ADD COLUMN -> INPLACE（不支持 INSTANT）
        Map<String, Object> m57 = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "mysql", "5.7.44", "ALTER TABLE orders ADD COLUMN extra_note VARCHAR(64)");
        assertEquals("INPLACE", m57.get("algorithm"));
        assertEquals(Boolean.FALSE, m57.get("instantSupported"));

        // MySQL MODIFY COLUMN 改类型 -> COPY + requiresShadowTool=true
        Map<String, Object> mCopy = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "mysql", "8.0.36", "ALTER TABLE orders MODIFY COLUMN amount DECIMAL(18,4) NOT NULL");
        assertEquals("COPY", mCopy.get("algorithm"));
        assertEquals(Boolean.TRUE, mCopy.get("requiresShadowTool"));
        assertEquals("GH_OST", mCopy.get("recommendedTool"));

        // PostgreSQL 15 ADD COLUMN DEFAULT -> INSTANT；ALTER COLUMN TYPE -> COPY + PG_REPACK
        Map<String, Object> pgAdd = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "postgresql", "15.4", "ALTER TABLE orders ADD COLUMN channel VARCHAR(16) DEFAULT 'WEB'");
        assertEquals("INSTANT", pgAdd.get("algorithm"));
        assertEquals(Boolean.TRUE, pgAdd.get("instantSupported"));

        Map<String, Object> pgType = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(
                "postgresql", "15.4", "ALTER TABLE orders ALTER COLUMN amount TYPE NUMERIC(18,4)");
        assertEquals("COPY", pgType.get("algorithm"));
        assertEquals("PG_REPACK", pgType.get("recommendedTool"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void d5_ghostCommandWiresSocketFlagsAndDispatchesRealTcpAndFlagControls(@TempDir Path tempDir) throws Exception {
        Path postponeFlag = tempDir.resolve("ticket-801.postpone.flag");
        Path throttleFlag = tempDir.resolve("ticket-801.throttle.flag");
        Files.writeString(postponeFlag, "hold\n", StandardCharsets.UTF_8);

        // 启动真实本地回环监听模拟 gh-ost --serve-tcp-port 交互端口
        List<String> receivedCommands = new CopyOnWriteArrayList<>();
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            AtomicBoolean running = new AtomicBoolean(true);
            Thread listener = new Thread(() -> {
                while (running.get()) {
                    try (Socket client = server.accept();
                         BufferedReader br = new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                         OutputStreamWriter bw = new OutputStreamWriter(client.getOutputStream(), StandardCharsets.UTF_8)) {
                        String line = br.readLine();
                        if (line != null) {
                            receivedCommands.add(line.trim());
                            bw.write("OK: " + line.trim() + "\n");
                            bw.flush();
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
            listener.setDaemon(true);
            listener.start();

            OnlineDdlExecutorService execSvc = new OnlineDdlExecutorService();
            OnlineDdlExecutorService.GhostControlOptions opts = OnlineDdlExecutorService.GhostControlOptions.builder()
                    .serveSocketFile(tempDir.resolve("ghost.sock").toString())
                    .serveTcpPort(port)
                    .postponeCutOverFlagFile(postponeFlag.toString())
                    .throttleFlagFile(throttleFlag.toString())
                    .chunkSizeOverride(2000)
                    .maxLagMillisOverride(3000)
                    .build();

            DbInstance inst = buildInstance(10L, "prod-mysql", "mysql", "jdbc:mysql://10.0.0.10:3306/shop");
            inst.setHost("10.0.0.10");
            inst.setPort(3306);
            inst.setUsername("dba");
            OnlineDdlExecutorService.ParsedAlter parsed = OnlineDdlExecutorService.parseAlterTable(
                    "ALTER TABLE orders ADD INDEX idx_created(created_at)", "shop");

            List<String> cmd = execSvc.buildCommand("GH_OST", inst, "secret", parsed, tempDir.resolve("my.cnf"), opts);
            assertTrue(cmd.contains("--serve-socket-file=" + tempDir.resolve("ghost.sock")));
            assertTrue(cmd.contains("--serve-tcp-port=" + port));
            assertTrue(cmd.contains("--postpone-cut-over-flag-file=" + postponeFlag));
            assertTrue(cmd.contains("--throttle-flag-file=" + throttleFlag));
            assertTrue(cmd.contains("--chunk-size=2000"));
            assertTrue(cmd.contains("--max-lag-millis=3000"));

            // 通过 OnlineDdlAndTeamQueryService 联动下发实时控制命令
            OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
            SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
            DbInstanceService instSvc = mock(DbInstanceService.class);
            SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba_lin").role("DBA").build();
            SqlTicket ticket = new SqlTicket();
            ticket.setId(801L);
            ticket.setTenantId("1");
            ticket.setInstanceId(10L);
            ticket.setDbName("shop");
            ticket.setStatus("EXECUTING");
            when(ticketMapper.selectById(801L)).thenReturn(ticket);
            when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(inst);

            final OnlineDdlControlState[] box = new OnlineDdlControlState[1];
            when(ddlMapper.selectOne(any())).thenAnswer(inv -> box[0]);
            doAnswer(inv -> { OnlineDdlControlState s = inv.getArgument(0); s.setId(1L); box[0] = s; return 1; })
                    .when(ddlMapper).insert(any(OnlineDdlControlState.class));
            doAnswer(inv -> { box[0] = inv.getArgument(0); return 1; })
                    .when(ddlMapper).updateById(any(OnlineDdlControlState.class));

            execSvc.registerTicketControl(801L, opts);
            OnlineDdlAndTeamQueryService teamSvc = new OnlineDdlAndTeamQueryService(
                    ddlMapper, mock(TeamSharedQueryMapper.class), ticketMapper, mock(SqlTicketDetailMapper.class),
                    mock(DbInstanceMapper.class), instSvc, mock(ResourceGroupMapper.class),
                    new UserDisplayNameService(mock(SysUserMapper.class), objectMapper),
                    mock(SqlQueryService.class), null, execSvc, objectMapper);

            teamSvc.updateThrottle(dba, 801L, 3000, 4, true);
            teamSvc.pauseOnlineDdl(dba, 801L, "高峰限流");
            assertTrue(Files.exists(throttleFlag), "Pause must create throttle flag file");

            teamSvc.resumeOnlineDdl(dba, 801L);
            assertFalse(Files.exists(throttleFlag), "Resume must remove throttle flag file");

            Map<String, Object> cutoverRes = teamSvc.approveCutover(dba, 801L, "低峰放行切表", false);
            assertEquals(Boolean.TRUE, cutoverRes.get("cutoverFlagReleased"));
            assertFalse(Files.exists(postponeFlag), "approveCutover must delete postpone-cut-over-flag-file");

            running.set(false);
            assertTrue(receivedCommands.contains("chunk-size=3000"), "Got: " + receivedCommands);
            assertTrue(receivedCommands.contains("max-lag-millis=4000"), "Got: " + receivedCommands);
            assertTrue(receivedCommands.contains("throttle"), "Got: " + receivedCommands);
            assertTrue(receivedCommands.contains("no-throttle"), "Got: " + receivedCommands);
            assertTrue(receivedCommands.contains("unpostpone"), "Got: " + receivedCommands);

            // 拒绝非法注入命令
            assertThrows(BusinessException.class, () -> execSvc.dispatchGhostCommand(opts, "throttle; rm -rf /"));
        }
    }

    @Test
    void d5_pgRepackCommandBuilderValidatesIdentifiersAndOmitsPassword() {
        OnlineDdlExecutorService execSvc = new OnlineDdlExecutorService();
        DbInstance pg = buildInstance(30L, "pg-prod", "postgresql", "jdbc:postgresql://10.0.0.30:5432/core");
        pg.setHost("10.0.0.30");
        pg.setPort(5432);
        pg.setUsername("repack_ops");
        pg.setInstanceConfig("{\"execParams\":{\"onlineDdlTool\":\"PG_REPACK\"}}");

        assertEquals("PG_REPACK", execSvc.resolveToolForInstance(pg));
        List<String> cmd = execSvc.buildPgRepackCommand(pg, "core", "public", "orders", true, true, 120);
        assertEquals("pg_repack", cmd.get(0));
        assertTrue(cmd.contains("-h") && cmd.contains("10.0.0.30"));
        assertTrue(cmd.contains("-t") && cmd.contains("public.orders"));
        assertTrue(cmd.contains("--only-indexes"));
        assertTrue(cmd.contains("--no-order"));
        assertTrue(cmd.contains("--wait-timeout=120"));

        assertThrows(BusinessException.class, () -> execSvc.buildPgRepackCommand(pg, "core", "public", "orders;DROP", false, false, 60));
    }

    // =========================================================================
    // 6. 复杂 DML 自动回滚备份计划（ORDER BY/LIMIT、多表 JOIN、PG FROM/USING、WHERE 子查询）
    // =========================================================================

    @Test
    void d6_dmlBackupPlannerHandlesOrderByLimitJoinsPgFromAndWhereSubqueries() {
        // 1. UPDATE 带 ORDER BY + LIMIT
        DmlBackupPlanner.Result uLimit = DmlBackupPlanner.plan(
                "UPDATE orders SET status = 'ARCHIVED' WHERE created_at < '2025-01-01' ORDER BY id ASC LIMIT 500", "mysql");
        assertNotNull(uLimit.plan(), uLimit.skipReason());
        assertEquals(DmlBackupPlan.Kind.UPDATE, uLimit.plan().kind());
        assertEquals("orders", uLimit.plan().tableName());
        assertTrue(uLimit.plan().selectSql().contains("ORDER BY id ASC"));
        assertTrue(uLimit.plan().selectSql().contains("LIMIT 500"));

        // 2. DELETE 带 ORDER BY + LIMIT
        DmlBackupPlanner.Result dLimit = DmlBackupPlanner.plan(
                "DELETE FROM audit_logs WHERE created_at < '2024-01-01' ORDER BY id ASC LIMIT 1000", "mysql");
        assertNotNull(dLimit.plan(), dLimit.skipReason());
        assertEquals(DmlBackupPlan.Kind.DELETE, dLimit.plan().kind());
        assertTrue(dLimit.plan().selectSql().contains("ORDER BY id ASC"));
        assertTrue(dLimit.plan().selectSql().contains("LIMIT 1000"));

        // 3. MySQL 多表 JOIN UPDATE（单目标表修改）
        DmlBackupPlanner.Result uJoin = DmlBackupPlanner.plan(
                "UPDATE shop.orders o INNER JOIN shop.users u ON o.uid = u.id SET o.status = 'VIP', o.discount = 10 WHERE u.vip = 1", "mysql");
        assertNotNull(uJoin.plan(), uJoin.skipReason());
        assertEquals("shop", uJoin.plan().schema());
        assertEquals("orders", uJoin.plan().tableName());
        assertEquals(List.of("status", "discount"), uJoin.plan().setColumns());
        assertTrue(uJoin.plan().selectSql().startsWith("SELECT DISTINCT o.* FROM "), uJoin.plan().selectSql());
        assertTrue(uJoin.plan().selectSql().contains("JOIN shop.users u"), uJoin.plan().selectSql());

        // 4. MySQL 多表 JOIN DELETE
        DmlBackupPlanner.Result dJoin = DmlBackupPlanner.plan(
                "DELETE o FROM shop.orders o INNER JOIN shop.users u ON o.uid = u.id WHERE u.banned = 1", "mysql");
        assertNotNull(dJoin.plan(), dJoin.skipReason());
        assertEquals(DmlBackupPlan.Kind.DELETE, dJoin.plan().kind());
        assertEquals("shop", dJoin.plan().schema());
        assertEquals("orders", dJoin.plan().tableName());
        assertTrue(dJoin.plan().selectSql().startsWith("SELECT DISTINCT o.* FROM "), dJoin.plan().selectSql());

        // 5. PostgreSQL UPDATE ... FROM
        DmlBackupPlanner.Result pgUpdateFrom = DmlBackupPlanner.plan(
                "UPDATE orders SET status = 'CLOSED' FROM users WHERE orders.user_id = users.id AND users.active = false", "postgresql");
        assertNotNull(pgUpdateFrom.plan(), pgUpdateFrom.skipReason());
        assertEquals("orders", pgUpdateFrom.plan().tableName());
        assertEquals(List.of("status"), pgUpdateFrom.plan().setColumns());
        assertTrue(pgUpdateFrom.plan().selectSql().startsWith("SELECT DISTINCT orders.* FROM orders, users WHERE "),
                pgUpdateFrom.plan().selectSql());

        // 6. PostgreSQL DELETE ... USING
        DmlBackupPlanner.Result pgDeleteUsing = DmlBackupPlanner.plan(
                "DELETE FROM orders USING users WHERE orders.user_id = users.id AND users.active = false", "postgresql");
        assertNotNull(pgDeleteUsing.plan(), pgDeleteUsing.skipReason());
        assertEquals(DmlBackupPlan.Kind.DELETE, pgDeleteUsing.plan().kind());
        assertTrue(pgDeleteUsing.plan().selectSql().startsWith("SELECT DISTINCT orders.* FROM orders, users WHERE "),
                pgDeleteUsing.plan().selectSql());

        // 7. WHERE IN 子查询 与 相关 EXISTS 子查询（含表别名保留）
        DmlBackupPlanner.Result whereInSub = DmlBackupPlanner.plan(
                "UPDATE orders SET status = 'X' WHERE user_id IN (SELECT id FROM users WHERE deleted = 1)", "mysql");
        assertNotNull(whereInSub.plan(), whereInSub.skipReason());
        assertTrue(whereInSub.plan().selectSql().contains("user_id IN (")
                && whereInSub.plan().selectSql().contains("SELECT id FROM users WHERE deleted = 1"),
                whereInSub.plan().selectSql());

        DmlBackupPlanner.Result whereExistsAlias = DmlBackupPlanner.plan(
                "DELETE FROM orders o WHERE EXISTS (SELECT 1 FROM users u WHERE u.id = o.user_id AND u.deleted = 1)", "mysql");
        assertNotNull(whereExistsAlias.plan(), whereExistsAlias.skipReason());
        assertTrue(whereExistsAlias.plan().selectSql().startsWith("SELECT o.* FROM orders o WHERE EXISTS"),
                whereExistsAlias.plan().selectSql());

        // 8. 同时修改两张不同表的 UPDATE 依然安全 skip
        DmlBackupPlanner.Result multiTargetSkip = DmlBackupPlanner.plan(
                "UPDATE a JOIN b ON a.id = b.id SET a.x = 1, b.y = 2", "mysql");
        assertNull(multiTargetSkip.plan());
        assertNotNull(multiTargetSkip.skipReason());
    }

    // =========================================================================
    // 7. 数据归档磁盘摘要校验 + 分片限速清理 + 一键回溯 & ExternalSync 摘要收敛
    // =========================================================================

    @Test
    void d7_dataArchivingDiskChecksumThrottledDeleteAndColdFileUnarchive(@TempDir Path tempDir) throws Exception {
        DataArchivePolicyMapper policyMapper = mock(DataArchivePolicyMapper.class);
        DataArchiveJobLogMapper jobLogMapper = mock(DataArchiveJobLogMapper.class);
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);

        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba_wang").role("DBA").build();
        DbInstance srcInst = buildInstance(40L, "prod-orders", "mysql", "jdbc:mysql://10.0.0.40:3306/shop");
        DataArchivePolicy policy = DataArchivePolicy.builder()
                .id(401L).tenantId("1").policyName("cold-orders").sourceInstanceId(40L)
                .sourceDbName("shop").sourceTableName("orders").pkColumn("id")
                .filterCondition("status = 'CLOSED'").targetMode(DataArchivingService.TARGET_MODE_COLD_FILE)
                .batchSize(100).sleepMs(40).maxActiveLocks(5).purgeSource(true).enabled(true).build();

        when(policyMapper.selectById(401L)).thenReturn(policy);
        when(instSvc.requireInstanceAccess(40L, dba)).thenReturn(srcInst);
        when(instSvc.resolvePassword(srcInst)).thenReturn("pwd");

        NavigableMap<Long, LinkedHashMap<String, Object>> sourceStore = new TreeMap<>();
        for (long i = 1; i <= 120; i++) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", i);
            row.put("status", "CLOSED");
            row.put("amount", 100 + i);
            sourceStore.put(i, row);
        }

        final DataArchiveJobLog[] savedJob = new DataArchiveJobLog[1];
        doAnswer(inv -> {
            DataArchiveJobLog logRow = inv.getArgument(0);
            logRow.setId(9001L);
            savedJob[0] = logRow;
            return 1;
        }).when(jobLogMapper).insert(any(DataArchiveJobLog.class));
        doAnswer(inv -> {
            savedJob[0] = inv.getArgument(0);
            return 1;
        }).when(jobLogMapper).updateById(any(DataArchiveJobLog.class));
        when(jobLogMapper.selectById(9001L)).thenAnswer(inv -> savedJob[0]);

        Connection srcConn = buildInMemoryArchiveConnection(sourceStore);
        when(dsMgr.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(srcConn);

        List<Long> sleepDurations = new ArrayList<>();
        DataArchivingService archivingService = new DataArchivingService(policyMapper, jobLogMapper, instSvc, dsMgr, objectMapper);
        archivingService.setColdArchiveDir(tempDir.toString());
        archivingService.setActiveLockProbe((c, t) -> 0);
        archivingService.setBatchSleeper(sleepDurations::add);
        // 设小删除分片为 50 行 -> 第一批 100 行拆为 2 次分片 DELETE 并触发分片休眠
        archivingService.setDeleteSubChunkSize(50);

        Map<String, Object> execRes = archivingService.executePolicy(dba, 401L);
        assertEquals(DataArchivingService.STATUS_SUCCESS, execRes.get("status"));
        assertEquals(120L, execRes.get("archivedRows"));
        assertEquals(120L, execRes.get("purgedRows"));
        assertEquals(0, sourceStore.size(), "All 120 rows purged after disk read-back SHA-256 verification");
        assertTrue(sleepDurations.size() >= 2, "Expected both delete sub-chunk throttle and batch throttle sleeps");

        // 篡改冷文件哈希时磁盘校验必报错阻断
        Path coldFile = Path.of(String.valueOf(execRes.get("coldFilePath")));
        assertThrows(BusinessException.class, () ->
                archivingService.verifyColdFileBatchOnDisk(coldFile, 0L, 120, "0000deadbeef"));

        // 一键冷数据恢复预演（Dry-Run）
        Map<String, Object> preview = archivingService.unarchiveJob(dba, 9001L, Map.of("dryRun", true));
        assertEquals(DataArchivingService.STATUS_DRY_RUN_OK, preview.get("status"));
        assertEquals(120L, preview.get("restorableRows"));
        assertEquals(0, sourceStore.size());

        // 一键冷数据真实恢复 + 回读 SHA-256 校验
        Connection restoreConn = buildInMemoryArchiveConnection(sourceStore);
        when(dsMgr.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(restoreConn);

        Map<String, Object> restored = archivingService.unarchiveJob(dba, 9001L, Map.of("batchSize", 100));
        assertEquals(DataArchivingService.STATUS_SUCCESS, restored.get("status"));
        assertEquals(120L, restored.get("restoredRows"));
        assertEquals(Boolean.TRUE, restored.get("checksumVerified"));
        assertEquals(120, sourceStore.size(), "All 120 rows must be restored idempotently back into source table");

        // 路径越权防护：篡改 coldFilePath 指向冷归档目录外必须被 A0403 拦截
        savedJob[0].setColdFilePath(tempDir.getParent().resolve("outside-secret.ndjson").toString());
        BusinessException traversalEx = assertThrows(BusinessException.class,
                () -> archivingService.unarchiveJob(dba, 9001L, Collections.emptyMap()));
        assertEquals("A0403", traversalEx.getCode());
    }

    @Test
    void d7_externalSyncConvergesToSaltedDigestPurgesLegacyPlaintextAndTriggersLifecycle() {
        SysUserMapper userMapper = mock(SysUserMapper.class);
        PasswordEncoder encoder = mock(PasswordEncoder.class);
        LicenseService licenseService = mock(LicenseService.class);
        ScimLifecycleService scimSvc = mock(ScimLifecycleService.class);
        when(encoder.encode(anyString())).thenReturn("$2a$10$randomhash");

        ExternalSyncService syncSvc = new ExternalSyncService(userMapper, encoder, licenseService);
        syncSvc.setIdDigestSalt("unit-test-salt-2026");
        syncSvc.setScimLifecycleService(scimSvc);

        String rawIdCard = "11010519491231002X";
        String expectedDigest = ExternalSyncService.deriveSaltedExternalDigest("1", rawIdCard, "unit-test-salt-2026");
        assertTrue(expectedDigest.startsWith("ext_"));
        assertFalse(expectedDigest.contains("110105"), "Digest must never contain plaintext ID card");

        // 场景 A：新建用户 -> 绝不落库明文 id_card，自动写入 external_id 摘要与确定性用户名
        when(userMapper.selectOne(any())).thenReturn(null);
        syncSvc.syncUser("张三", rawIdCard, "核心数据库DBA组", "1");

        ArgumentCaptor<SysUser> insertedCap = ArgumentCaptor.forClass(SysUser.class);
        verify(userMapper).insert(insertedCap.capture());
        SysUser inserted = insertedCap.getValue();
        assertNull(inserted.getIdCard(), "Plaintext id_card MUST NEVER be persisted");
        assertEquals(expectedDigest, inserted.getExternalId());
        assertEquals("DBA", inserted.getRole());
        assertEquals("HR_SYNC", inserted.getAuthSource());
        assertTrue(inserted.getUsername().startsWith("u_"));

        // 场景 B：历史明文存量迁移 + 部门变更触发 Mover + 禁用触发 Leaver
        SysUser legacy = SysUser.builder()
                .id(88L).tenantId("1").realName("李四").idCard(rawIdCard)
                .department("旧研发部").role("DEV").status(1).build();
        // 首次按 external_id 查无记录，按历史 id_card 兜底命中并清洗明文
        when(userMapper.selectOne(any())).thenReturn(null, legacy);

        Map<String, Object> migrated = syncSvc.syncUserProfile(ExternalSyncService.ExternalUserSyncPayload.builder()
                .realName("李四").idCard(rawIdCard).department("Security Admin Team").tenantId("1").active(true).build());
        assertEquals("MIGRATED_AND_UPDATED", migrated.get("action"));
        assertEquals("MOVER", migrated.get("lifecycleAction"));
        assertEquals(Boolean.FALSE, migrated.get("plaintextIdCardStored"));
        assertEquals(Boolean.TRUE, migrated.get("migratedLegacyPlaintext"));
        assertNull(legacy.getIdCard(), "Legacy plaintext id_card must be wiped on convergence");
        assertEquals(expectedDigest, legacy.getExternalId());
        assertEquals("ADMIN", legacy.getRole());
        verify(scimSvc).handleMover(eq(legacy), eq("旧研发部"), eq("Security Admin Team"), any(), any(), eq("external_sync"));

        // 离职禁用触发 Leaver
        when(userMapper.selectOne(any())).thenReturn(legacy);
        Map<String, Object> deactivated = syncSvc.syncUserProfile(ExternalSyncService.ExternalUserSyncPayload.builder()
                .realName("李四").idCard(rawIdCard).department("Security Admin Team").tenantId("1").active(false).build());
        assertEquals("LEAVER", deactivated.get("lifecycleAction"));
        assertEquals(0, legacy.getStatus());
        verify(scimSvc).handleLeaver(eq(legacy), eq("external_sync"), isNull());

        // SyncController 兼容性与零明文回显验证
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        SyncController controller = new SyncController(syncSvc, guard);
        SyncController.UserSyncRequest req = new SyncController.UserSyncRequest();
        req.setRealName("李四");
        req.setIdCard(rawIdCard);
        req.setDepartment("Security Admin Team");
        req.setTenantId("1");
        Result<Map<String, Object>> ctrlRes = controller.syncUsersConverged(req);
        assertEquals("00000", ctrlRes.getCode());
        assertFalse(String.valueOf(ctrlRes.getData()).contains(rawIdCard), "Controller response must never echo raw idCard");
    }

    @Test
    @SuppressWarnings("unchecked")
    void d2_livePostgresLogicalSlotDiscoveryAndPeekChangesWorkEndToEnd() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance pgInst = buildInstance(25L, "pg-trade", "postgresql", "jdbc:postgresql://10.0.0.25:5432/trade");
        when(instSvc.requireInstanceAccess(25L, dba)).thenReturn(pgInst);
        when(instSvc.resolvePassword(pgInst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        ResultSet rsSlot = mockResultSet(List.of("slot_name", "plugin"),
                List.of(orderedRow("slot_name", "pacer_logical_slot", "plugin", "test_decoding")));
        when(st.executeQuery(contains("pg_replication_slots"))).thenReturn(rsSlot);

        PreparedStatement psPeek = mock(PreparedStatement.class);
        ResultSet rsPeek = mockResultSet(List.of("lsn", "xid", "data"),
                List.of(orderedRow("lsn", "0/200", "xid", "901",
                        "data", "table public.orders: DELETE: id[bigint]:777 status[character varying]:'PAID'")));
        when(conn.prepareStatement(contains("pg_logical_slot_peek_changes"))).thenReturn(psPeek);
        when(psPeek.executeQuery()).thenReturn(rsPeek);
        when(dsMgr.getConnection(eq(pgInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), dsMgr,
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);

        Map<String, Object> res = svc.extractLiveFlashback(dba, EnterprisePowerOpsService.LiveFlashbackExtractRequest.builder()
                .instanceId(25L).dbName("public").tableName("orders").build());
        assertEquals("LIVE_POSTGRES_LOGICAL", res.get("mode"));
        assertEquals("pacer_logical_slot", res.get("slotName"));
        assertEquals("TEST_DECODING", res.get("decoderFormat"));
        assertTrue(String.valueOf(res.get("undoScript")).contains("INSERT INTO \"public\".\"orders\" (\"id\", \"status\") VALUES (777, 'PAID');"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void d5_onlineDdlPrecheckIntegratesInstantFeasibilityAndAnalyzeInstantEndpoint() {
        OnlineDdlControlStateMapper ddlMapper = mock(OnlineDdlControlStateMapper.class);
        DbInstanceService instSvc = mock(DbInstanceService.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance mysqlInst = buildInstance(10L, "prod-mysql", "mysql", "jdbc:mysql://10.0.0.10:3306/shop");
        when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(mysqlInst);

        OnlineDdlAndTeamQueryService svc = new OnlineDdlAndTeamQueryService(
                ddlMapper, mock(TeamSharedQueryMapper.class), mock(SqlTicketMapper.class), mock(SqlTicketDetailMapper.class),
                mock(DbInstanceMapper.class), instSvc, mock(ResourceGroupMapper.class),
                new UserDisplayNameService(mock(SysUserMapper.class), objectMapper),
                mock(SqlQueryService.class), null, new OnlineDdlExecutorService(), objectMapper);

        Map<String, Object> precheck = svc.precheckOnlineDdl(dba, Map.of(
                "instanceId", 10L,
                "dbName", "shop",
                "sqlText", "ALTER TABLE orders ADD COLUMN memo VARCHAR(64) DEFAULT ''",
                "dbVersion", "8.0.35",
                "tableSizeMb", 800.0,
                "freeDiskMb", 3000.0));
        assertEquals(Boolean.TRUE, precheck.get("passed"));
        assertEquals("NATIVE_INSTANT_DDL", precheck.get("recommendedTool"));
        Map<String, Object> instant = (Map<String, Object>) precheck.get("instantFeasibility");
        assertNotNull(instant);
        assertEquals("INSTANT", instant.get("algorithm"));
        assertEquals(Boolean.TRUE, instant.get("instantSupported"));

        Map<String, Object> analyzed = svc.analyzeInstantDdl(dba, Map.of(
                "instanceId", 10L,
                "dbVersion", "8.0.35",
                "sqlText", "ALTER TABLE orders ADD INDEX idx_status(status)"));
        assertEquals("INPLACE", analyzed.get("algorithm"));
        assertEquals("NONE", analyzed.get("lockMode"));
    }

    @Test
    void d7_dataArchivingUnarchiveFromArchiveDbRestoresMatchingRowsWithChecksumVerify() throws Exception {
        DataArchivePolicyMapper policyMapper = mock(DataArchivePolicyMapper.class);
        DataArchiveJobLogMapper jobLogMapper = mock(DataArchiveJobLogMapper.class);
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);

        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba_sun").role("DBA").build();
        DbInstance srcInst = buildInstance(50L, "prod-db", "mysql", "jdbc:mysql://10.0.0.50:3306/shop");
        DbInstance arcInst = buildInstance(51L, "archive-db", "mysql", "jdbc:mysql://10.0.0.51:3306/shop_arc");

        DataArchivePolicy policy = DataArchivePolicy.builder()
                .id(501L).tenantId("1").policyName("db-archive-orders")
                .sourceInstanceId(50L).sourceDbName("shop").sourceTableName("orders").pkColumn("id")
                .filterCondition("status = 'CLOSED'")
                .targetMode(DataArchivingService.TARGET_MODE_ARCHIVE_DB)
                .targetInstanceId(51L).targetDbName("shop_arc").targetTableName("orders_arc")
                .batchSize(100).sleepMs(0).maxActiveLocks(5).purgeSource(true).enabled(true).build();

        DataArchiveJobLog job = DataArchiveJobLog.builder()
                .id(5001L).tenantId("1").policyId(501L).policyName("db-archive-orders")
                .dryRun(false).archivedRows(40L).status(DataArchivingService.STATUS_SUCCESS).build();

        when(policyMapper.selectById(501L)).thenReturn(policy);
        when(jobLogMapper.selectById(5001L)).thenReturn(job);
        when(instSvc.requireInstanceAccess(50L, dba)).thenReturn(srcInst);
        when(instSvc.requireInstanceAccess(51L, dba)).thenReturn(arcInst);
        when(instSvc.resolvePassword(any())).thenReturn("pwd");

        NavigableMap<Long, LinkedHashMap<String, Object>> sourceStore = new TreeMap<>();
        NavigableMap<Long, LinkedHashMap<String, Object>> archiveStore = new TreeMap<>();
        for (long i = 1; i <= 40; i++) {
            archiveStore.put(i, orderedRow("id", i, "status", "CLOSED", "amount", 500 + i));
        }

        Connection srcConn = buildInMemoryArchiveConnection(sourceStore);
        Connection arcConn = buildInMemoryArchiveConnection(archiveStore);
        when(dsMgr.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(srcConn);
        when(dsMgr.getConnection(eq(arcInst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(arcConn);

        DataArchivingService svc = new DataArchivingService(policyMapper, jobLogMapper, instSvc, dsMgr, objectMapper);
        Map<String, Object> restored = svc.unarchiveJob(dba, 5001L, Map.of("dryRun", false));
        assertEquals(DataArchivingService.STATUS_SUCCESS, restored.get("status"));
        assertEquals(DataArchivingService.TARGET_MODE_ARCHIVE_DB, restored.get("mode"));
        assertEquals(40L, restored.get("restoredRows"));
        assertEquals(Boolean.TRUE, restored.get("checksumVerified"));
        assertEquals(40, sourceStore.size());
    }

    // =========================================================================
    // 辅助测试构造器
    // =========================================================================

    private static DbInstance buildInstance(Long id, String name, String dbType, String jdbcUrl) {
        return DbInstance.builder()
                .id(id).tenantId("1").name(name).dbType(dbType).jdbcUrl(jdbcUrl)
                .username("root").env("PROD").status("ACTIVE").supportedOps("支持查询,支持变更")
                .build();
    }

    private static LinkedHashMap<String, Object> orderedRow(Object... kv) {
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    private static Connection mockSingleQueryConnection(List<String> cols, List<Map<String, Object>> rows) throws Exception {
        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        ResultSet rs = mockResultSet(cols, rows);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery(anyString())).thenReturn(rs);
        return conn;
    }

    private static ResultSet mockResultSet(List<String> cols, List<Map<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            String c = cols.get(i);
            when(md.getColumnLabel(i + 1)).thenReturn(c);
            when(md.getColumnName(i + 1)).thenReturn(c);
        }
        AtomicInteger idx = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> idx.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> {
            int colIdx = (Integer) inv.getArgument(0) - 1;
            return rows.get(idx.get()).get(cols.get(colIdx));
        });
        when(rs.getString(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(idx.get()).get(cols.get((Integer) inv.getArgument(0) - 1));
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getString(anyString())).thenAnswer(inv -> {
            Object v = rows.get(idx.get()).get(inv.getArgument(0));
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getLong(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(idx.get()).get(cols.get((Integer) inv.getArgument(0) - 1));
            return v instanceof Number n ? n.longValue() : 0L;
        });
        when(rs.getLong(anyString())).thenAnswer(inv -> {
            Object v = rows.get(idx.get()).get(inv.getArgument(0));
            return v instanceof Number n ? n.longValue() : 0L;
        });
        return rs;
    }

    /**
     * 轻量内存模拟数据库连接，完整支持 DataArchivingService 的微批拉取、幂等插入、SHA-256 回读校验与分片 DELETE。
     */
    private static Connection buildInMemoryArchiveConnection(NavigableMap<Long, LinkedHashMap<String, Object>> store) throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedStatement ps = mock(PreparedStatement.class);
            Map<Integer, Object> params = new HashMap<>();
            List<Map<Integer, Object>> batchParams = new ArrayList<>();

            doAnswer(pInv -> { params.put(pInv.getArgument(0), pInv.getArgument(1)); return null; })
                    .when(ps).setObject(anyInt(), any());
            doAnswer(pInv -> { params.put(pInv.getArgument(0), pInv.getArgument(1)); return null; })
                    .when(ps).setInt(anyInt(), anyInt());
            doAnswer(pInv -> { batchParams.add(new HashMap<>(params)); params.clear(); return null; })
                    .when(ps).addBatch();

            if (sql.startsWith("SELECT * FROM ")) {
                when(ps.executeQuery()).thenAnswer(qInv -> {
                    boolean hasLastPk = sql.contains("> ?");
                    long minExclusive = hasLastPk ? ((Number) params.get(1)).longValue() : Long.MIN_VALUE;
                    int limit = ((Number) params.get(hasLastPk ? 2 : 1)).intValue();
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Map.Entry<Long, LinkedHashMap<String, Object>> e : store.entrySet()) {
                        if (e.getKey() > minExclusive) {
                            out.add(e.getValue());
                            if (out.size() >= limit) break;
                        }
                    }
                    return mockResultSet(List.of("id", "status", "amount"), out);
                });
            } else if (sql.startsWith("DELETE FROM ")) {
                when(ps.executeUpdate()).thenAnswer(uInv -> {
                    int removed = 0;
                    for (Object pk : params.values()) {
                        if (store.remove(((Number) pk).longValue()) != null) removed++;
                    }
                    return removed;
                });
            } else if (sql.startsWith("INSERT ")) {
                when(ps.executeBatch()).thenAnswer(bInv -> {
                    int[] counts = new int[batchParams.size()];
                    for (int i = 0; i < batchParams.size(); i++) {
                        Map<Integer, Object> bp = batchParams.get(i);
                        long id = ((Number) bp.get(1)).longValue();
                        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                        row.put("id", id);
                        row.put("status", bp.get(2));
                        row.put("amount", ((Number) bp.get(3)).longValue());
                        store.putIfAbsent(id, row);
                        counts[i] = 1;
                    }
                    return counts;
                });
            } else if (sql.startsWith("SELECT ")) {
                // 回读校验查询：SELECT `id`, `status`, `amount` FROM ... WHERE `id` IN (...) ORDER BY `id` ASC
                when(ps.executeQuery()).thenAnswer(qInv -> {
                    TreeSet<Long> pks = new TreeSet<>();
                    for (Object pk : params.values()) {
                        pks.add(((Number) pk).longValue());
                    }
                    List<Map<String, Object>> out = new ArrayList<>();
                    for (Long pk : pks) {
                        LinkedHashMap<String, Object> r = store.get(pk);
                        if (r != null) out.add(r);
                    }
                    return mockResultSet(List.of("id", "status", "amount"), out);
                });
            }
            return ps;
        });
        return conn;
    }
}
