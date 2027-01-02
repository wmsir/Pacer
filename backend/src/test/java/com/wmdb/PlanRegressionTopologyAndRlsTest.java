package com.wmdb;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.RlsPolicySandboxRecordMapper;
import com.wmdb.mapper.SqlPlanBaselineMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.RlsPolicySandboxRecord;
import com.wmdb.model.SqlPlanBaseline;
import com.wmdb.model.SysUser;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.EnterprisePowerOpsService;
import com.wmdb.service.PlanRegressionAndTopologyService;
import com.wmdb.service.TargetDataSourceManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V18 执行计划退化检测与 Hint 固钉、主从复制拓扑与切换就绪度体检、
 * PostgreSQL 行级安全（RLS）多租户回滚沙盒模拟及 EnterprisePowerOpsService 瘦身回归测试套件（26 项 JUnit 5 测试）。
 */
class PlanRegressionTopologyAndRlsTest {

    private SqlPlanBaselineMapper planBaselineMapper;
    private RlsPolicySandboxRecordMapper rlsPolicyMapper;
    private DbInstanceService dbInstanceService;
    private DbInstanceMapper dbInstanceMapper;
    private TargetDataSourceManager targetDataSourceManager;

    private PlanRegressionAndTopologyService service;

    private SysUser dbaUser;
    private DbInstance mysqlProd;
    private DbInstance pgProd;
    private DbInstance oracleProd;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");

        planBaselineMapper = mock(SqlPlanBaselineMapper.class);
        rlsPolicyMapper = mock(RlsPolicySandboxRecordMapper.class);
        dbInstanceService = mock(DbInstanceService.class);
        dbInstanceMapper = mock(DbInstanceMapper.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);

        service = new PlanRegressionAndTopologyService(
                planBaselineMapper,
                rlsPolicyMapper,
                dbInstanceService,
                dbInstanceMapper,
                targetDataSourceManager,
                null,
                new ObjectMapper());
        service.setClock(Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC));

        dbaUser = SysUser.builder()
                .id(10L)
                .tenantId("1")
                .username("dba_zenith")
                .role("DBA")
                .status(1)
                .build();

        mysqlProd = DbInstance.builder()
                .id(101L)
                .tenantId("1")
                .name("prod-orders-mysql")
                .dbType("mysql")
                .host("10.10.1.11")
                .port(3306)
                .databaseName("shop_db")
                .jdbcUrl("jdbc:mysql://10.10.1.11:3306/shop_db")
                .readOnlyJdbcUrl("jdbc:mysql://10.10.1.12:3306/shop_db")
                .username("pacer_ro")
                .env("PROD")
                .status("APPROVED")
                .build();

        pgProd = DbInstance.builder()
                .id(202L)
                .tenantId("1")
                .name("prod-core-pg")
                .dbType("postgresql")
                .host("10.10.2.21")
                .port(5432)
                .databaseName("saas_core")
                .jdbcUrl("jdbc:postgresql://10.10.2.21:5432/saas_core")
                .username("pacer_pg")
                .env("PROD")
                .status("APPROVED")
                .build();

        oracleProd = DbInstance.builder()
                .id(303L)
                .tenantId("1")
                .name("prod-erp-oracle")
                .dbType("oracle")
                .host("10.10.3.31")
                .port(1521)
                .databaseName("orcl")
                .jdbcUrl("jdbc:oracle:thin:@//10.10.3.31:1521/orcl")
                .username("pacer_ora")
                .env("PROD")
                .status("APPROVED")
                .build();

        when(dbInstanceService.requireInstanceAccess(eq(101L), any())).thenReturn(mysqlProd);
        when(dbInstanceService.requireInstanceAccess(eq(202L), any())).thenReturn(pgProd);
        when(dbInstanceService.requireInstanceAccess(eq(303L), any())).thenReturn(oracleProd);
        when(dbInstanceService.canUserAccessInstance(any(), any())).thenReturn(true);
        when(dbInstanceService.resolvePassword(any())).thenReturn("secret");
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // -------------------------------------------------------------------------
    // 1. V18 模型实体映射完整性校验
    // -------------------------------------------------------------------------

    @Test
    void modelAnnotationsMatchV18Schema() throws Exception {
        TableName planTn = SqlPlanBaseline.class.getAnnotation(TableName.class);
        assertNotNull(planTn);
        assertEquals("sql_plan_baseline", planTn.value());
        Field planId = SqlPlanBaseline.class.getDeclaredField("id");
        assertEquals(IdType.AUTO, planId.getAnnotation(TableId.class).type());
        for (String field : List.of("tenantId", "instanceId", "dbName", "sqlFingerprint", "sampleSql",
                "baselinePlanSig", "baselineAccessType", "baselineCost", "latestPlanSig",
                "latestAccessType", "latestCost", "regressionType", "pinnedHintSql", "status", "checkedAt", "createdAt")) {
            assertNotNull(SqlPlanBaseline.class.getDeclaredField(field), "Missing field: " + field);
        }

        TableName rlsTn = RlsPolicySandboxRecord.class.getAnnotation(TableName.class);
        assertNotNull(rlsTn);
        assertEquals("rls_policy_sandbox_record", rlsTn.value());
        Field rlsId = RlsPolicySandboxRecord.class.getDeclaredField("id");
        assertEquals(IdType.AUTO, rlsId.getAnnotation(TableId.class).type());
        for (String field : List.of("tenantId", "instanceId", "dbName", "schemaName", "tableName",
                "policyName", "commandScope", "targetRoles", "usingExpr", "withCheckExpr",
                "generatedDdl", "lastSimSummaryJson", "createdBy", "createdAt")) {
            assertNotNull(RlsPolicySandboxRecord.class.getDeclaredField(field), "Missing field: " + field);
        }
    }

    // -------------------------------------------------------------------------
    // 2. 执行计划指纹、基线捕获与三类退化分类
    // -------------------------------------------------------------------------

    @Test
    void sqlFingerprintNormalizesLiteralsAndInLists() {
        String sql1 = "/* req-1 */ SELECT id, amount FROM orders WHERE tenant_id = 't1' AND status IN (1, 2, 3) -- tail";
        String sql2 = "select   id, amount   from orders where tenant_id = 't99' and status in (99, 100)";
        String sql3 = "SELECT id, amount FROM orders WHERE customer_id = 42";

        String fp1 = PlanRegressionAndTopologyService.computeSqlFingerprint(sql1);
        String fp2 = PlanRegressionAndTopologyService.computeSqlFingerprint(sql2);
        String fp3 = PlanRegressionAndTopologyService.computeSqlFingerprint(sql3);

        assertEquals(64, fp1.length());
        assertEquals(fp1, fp2);
        assertNotEquals(fp1, fp3);
    }

    @Test
    void captureInitialPlanBaselineStoresHealthyMysqlJsonPlan() {
        AtomicLong idGen = new AtomicLong(500L);
        when(planBaselineMapper.selectOne(any())).thenReturn(null);
        when(planBaselineMapper.insert(any(SqlPlanBaseline.class))).thenAnswer(inv -> {
            SqlPlanBaseline b = inv.getArgument(0);
            b.setId(idGen.incrementAndGet());
            return 1;
        });

        String mysqlExplainJson = """
                {
                  "query_block": {
                    "cost_info": { "query_cost": "14.25" },
                    "table": {
                      "table_name": "orders",
                      "access_type": "ref",
                      "key": "idx_orders_tenant_status",
                      "rows_examined_per_scan": 12
                    }
                  }
                }
                """;

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop_db",
                "sql", "SELECT * FROM orders WHERE tenant_id = 't1' AND status = 'PAID'",
                "explainJson", mysqlExplainJson));

        assertEquals(Boolean.TRUE, res.get("isNewBaseline"));
        assertEquals(Boolean.FALSE, res.get("regressed"));
        assertEquals("NONE", res.get("regressionType"));
        assertEquals("HEALTHY", res.get("status"));
        assertEquals("INDEX_SCAN", res.get("baselineAccessType"));
        assertEquals(14.25d, ((Number) res.get("baselineCost")).doubleValue(), 0.01);
        verify(planBaselineMapper, times(1)).insert(any(SqlPlanBaseline.class));
    }

    @Test
    void detectIndexToFullScanRegressionMarksRegressed() {
        String sql = "SELECT id, total FROM orders WHERE tenant_id = 't1'";
        String fp = PlanRegressionAndTopologyService.computeSqlFingerprint(sql);
        SqlPlanBaseline existing = SqlPlanBaseline.builder()
                .id(11L)
                .tenantId("1")
                .instanceId(101L)
                .dbName("shop_db")
                .sqlFingerprint(fp)
                .sampleSql(sql)
                .baselinePlanSig("ACCESS=INDEX_SCAN|JOIN=orders")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(12.0d)
                .status("HEALTHY")
                .build();
        when(planBaselineMapper.selectOne(any())).thenReturn(existing);

        List<Map<String, Object>> fullScanRows = List.of(Map.of(
                "table", "orders",
                "type", "ALL",
                "key", "",
                "rows", 50000));

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop_db",
                "sql", sql,
                "explainRows", fullScanRows));

        assertEquals(Boolean.FALSE, res.get("isNewBaseline"));
        assertEquals(Boolean.TRUE, res.get("regressed"));
        assertEquals("INDEX_TO_FULL_SCAN", res.get("regressionType"));
        assertEquals("REGRESSED", res.get("status"));
        assertEquals("ALL", res.get("latestAccessType"));
        assertEquals("REGRESSED", existing.getStatus());
        verify(planBaselineMapper, times(1)).updateById(existing);
    }

    @Test
    void detectJoinOrderFlipRegressionOnPgExplainJson() {
        String sql = "SELECT o.id, c.name FROM orders o JOIN customers c ON o.customer_id = c.id WHERE o.tenant_id = 't1'";
        String fp = PlanRegressionAndTopologyService.computeSqlFingerprint(sql);
        SqlPlanBaseline existing = SqlPlanBaseline.builder()
                .id(22L)
                .tenantId("1")
                .instanceId(202L)
                .dbName("saas_core")
                .sqlFingerprint(fp)
                .sampleSql(sql)
                .baselinePlanSig("ACCESS=INDEX_SCAN|JOIN=orders->customers")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(45.0d)
                .status("HEALTHY")
                .build();
        when(planBaselineMapper.selectOne(any())).thenReturn(existing);

        String flippedPgJson = """
                [
                  {
                    "Plan": {
                      "Node Type": "Hash Join",
                      "Total Cost": 68.50,
                      "Plans": [
                        { "Node Type": "Index Scan", "Relation Name": "customers", "Index Name": "idx_cust_pk" },
                        { "Node Type": "Index Scan", "Relation Name": "orders", "Index Name": "idx_orders_cust" }
                      ]
                    }
                  }
                ]
                """;

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 202L,
                "dbName", "saas_core",
                "sql", sql,
                "explainJson", flippedPgJson));

        assertEquals(Boolean.TRUE, res.get("regressed"));
        assertEquals("JOIN_ORDER_FLIP", res.get("regressionType"));
        assertEquals("REGRESSED", res.get("status"));
        assertEquals(List.of("customers", "orders"), res.get("joinOrder"));
    }

    @Test
    void detectCostSpike3xRegressionWithoutAccessChange() {
        String sql = "SELECT * FROM orders WHERE created_at >= '2026-01-01'";
        String fp = PlanRegressionAndTopologyService.computeSqlFingerprint(sql);
        SqlPlanBaseline existing = SqlPlanBaseline.builder()
                .id(33L)
                .tenantId("1")
                .instanceId(101L)
                .dbName("shop_db")
                .sqlFingerprint(fp)
                .sampleSql(sql)
                .baselinePlanSig("ACCESS=INDEX_SCAN|JOIN=orders")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(20.0d)
                .status("HEALTHY")
                .build();
        when(planBaselineMapper.selectOne(any())).thenReturn(existing);

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop_db",
                "sql", sql,
                "simulatedAccessType", "INDEX_SCAN",
                "simulatedJoinOrder", List.of("orders"),
                "simulatedCost", 78.0d));

        assertEquals(Boolean.TRUE, res.get("regressed"));
        assertEquals("COST_SPIKE_3X", res.get("regressionType"));
        assertEquals("REGRESSED", res.get("status"));
        assertTrue(((Number) res.get("costRatio")).doubleValue() >= 3.0d);
    }

    @Test
    void healthyRecheckPreservesPinnedStatusAndNoneRegression() {
        String sql = "SELECT * FROM orders WHERE tenant_id = 't1'";
        SqlPlanBaseline existing = SqlPlanBaseline.builder()
                .id(44L)
                .tenantId("1")
                .instanceId(101L)
                .dbName("shop_db")
                .sqlFingerprint(PlanRegressionAndTopologyService.computeSqlFingerprint(sql))
                .sampleSql(sql)
                .baselinePlanSig("ACCESS=INDEX_SCAN|JOIN=orders")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(18.0d)
                .pinnedHintSql("SELECT /*+ INDEX(orders idx_orders_tenant) */ * FROM orders WHERE tenant_id = 't1'")
                .status("PINNED")
                .build();
        when(planBaselineMapper.selectOne(any())).thenReturn(existing);

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop_db",
                "sql", sql,
                "simulatedAccessType", "INDEX_SCAN",
                "simulatedJoinOrder", List.of("orders"),
                "simulatedCost", 21.0d));

        assertEquals(Boolean.FALSE, res.get("regressed"));
        assertEquals("NONE", res.get("regressionType"));
        assertEquals("PINNED", res.get("status"));
    }

    @Test
    void forceResetBaselineReplacesStalePlanAndResetsHealthy() {
        String sql = "SELECT * FROM orders WHERE status = 'OPEN'";
        SqlPlanBaseline existing = SqlPlanBaseline.builder()
                .id(45L)
                .tenantId("1")
                .instanceId(101L)
                .dbName("shop_db")
                .sqlFingerprint(PlanRegressionAndTopologyService.computeSqlFingerprint(sql))
                .sampleSql(sql)
                .baselinePlanSig("ACCESS=ALL|JOIN=orders")
                .baselineAccessType("ALL")
                .baselineCost(900.0d)
                .regressionType("INDEX_TO_FULL_SCAN")
                .status("REGRESSED")
                .build();
        when(planBaselineMapper.selectOne(any())).thenReturn(existing);

        Map<String, Object> res = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "dbName", "shop_db",
                "sql", sql,
                "forceResetBaseline", true,
                "simulatedAccessType", "INDEX_SCAN",
                "simulatedCost", 15.0d));

        assertEquals("HEALTHY", res.get("status"));
        assertEquals("INDEX_SCAN", res.get("baselineAccessType"));
        assertEquals(15.0d, ((Number) res.get("baselineCost")).doubleValue(), 0.01);
        assertEquals("NONE", res.get("regressionType"));
    }

    @Test
    void rejectsNonReadOnlyOrMultiStatementSqlInPlanCheck() {
        assertThrows(BusinessException.class, () -> service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "sql", "DELETE FROM orders WHERE id = 1")));
        assertThrows(BusinessException.class, () -> service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 101L,
                "sql", "SELECT * FROM orders; DROP TABLE orders")));
    }

    @Test
    void liveH2ExplainCaptureAndPlanClassification() throws Exception {
        DbInstance h2Inst = DbInstance.builder()
                .id(404L)
                .tenantId("1")
                .name("h2-plan-test")
                .dbType("mysql")
                .databaseName("shop_db")
                .jdbcUrl("jdbc:mysql://127.0.0.1:3306/shop_db")
                .username("sa")
                .env("TEST")
                .status("APPROVED")
                .build();
        when(dbInstanceService.requireInstanceAccess(eq(404L), any())).thenReturn(h2Inst);

        Connection mockH2Conn1 = mock(Connection.class);
        DatabaseMetaData md1 = mock(DatabaseMetaData.class);
        Statement st1 = mock(Statement.class);
        ResultSet rs1 = mock(ResultSet.class);
        when(mockH2Conn1.getMetaData()).thenReturn(md1);
        when(md1.getDatabaseProductName()).thenReturn("H2");
        when(mockH2Conn1.createStatement()).thenReturn(st1);
        when(st1.executeQuery(startsWith("EXPLAIN "))).thenReturn(rs1);
        when(rs1.next()).thenReturn(true, false);
        when(rs1.getString(1)).thenReturn("SELECT ID, AMOUNT FROM PUBLIC.ORDERS_LIVE /* PUBLIC.ORDERS_LIVE.IDX_ORDERS_LIVE_TENANT: TENANT_ID = 't1' */ WHERE TENANT_ID = 't1'");

        Connection mockH2Conn2 = mock(Connection.class);
        DatabaseMetaData md2 = mock(DatabaseMetaData.class);
        Statement st2 = mock(Statement.class);
        ResultSet rs2 = mock(ResultSet.class);
        when(mockH2Conn2.getMetaData()).thenReturn(md2);
        when(md2.getDatabaseProductName()).thenReturn("H2");
        when(mockH2Conn2.createStatement()).thenReturn(st2);
        when(st2.executeQuery(startsWith("EXPLAIN "))).thenReturn(rs2);
        when(rs2.next()).thenReturn(true, false);
        when(rs2.getString(1)).thenReturn("SELECT ID, AMOUNT FROM PUBLIC.ORDERS_LIVE /* PUBLIC.ORDERS_LIVE.tableScan */ WHERE TENANT_ID = 't1'");

        when(targetDataSourceManager.getConnection(eq(h2Inst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mockH2Conn1, mockH2Conn2);

        final SqlPlanBaseline[] stored = new SqlPlanBaseline[1];
        when(planBaselineMapper.selectOne(any())).thenAnswer(inv -> stored[0]);
        when(planBaselineMapper.insert(any(SqlPlanBaseline.class))).thenAnswer(inv -> {
            SqlPlanBaseline b = inv.getArgument(0);
            b.setId(4041L);
            stored[0] = b;
            return 1;
        });

        String query = "SELECT id, amount FROM orders_live WHERE tenant_id = 't1'";
        Map<String, Object> first = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 404L,
                "dbName", "shop_db",
                "sql", query));

        assertEquals("LIVE_EXPLAIN", first.get("probeMode"));
        assertEquals("INDEX_SCAN", first.get("baselineAccessType"));
        assertEquals("HEALTHY", first.get("status"));

        Map<String, Object> second = service.captureOrCheckPlanBaseline(dbaUser, Map.of(
                "instanceId", 404L,
                "dbName", "shop_db",
                "sql", query));

        assertEquals("LIVE_EXPLAIN", second.get("probeMode"));
        assertEquals("INDEX_TO_FULL_SCAN", second.get("regressionType"));
        assertEquals("REGRESSED", second.get("status"));
        assertEquals("ALL", second.get("latestAccessType"));
    }

    // -------------------------------------------------------------------------
    // 3. 多方言优化器 Hint 固钉生成与校验
    // -------------------------------------------------------------------------

    @Test
    void generatePinnedHintSqlMysql8WithIndexAndSetVar() {
        SqlPlanBaseline base = SqlPlanBaseline.builder()
                .id(77L)
                .tenantId("1")
                .instanceId(101L)
                .dbName("shop_db")
                .sqlFingerprint("fp77")
                .sampleSql("SELECT o.id, o.amount FROM orders o WHERE o.tenant_id = 't1'")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(12.0d)
                .status("REGRESSED")
                .build();
        when(planBaselineMapper.selectById(77L)).thenReturn(base);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("tableAlias", "o");
        req.put("indexName", "idx_orders_tenant");
        req.put("setVars", Map.of("optimizer_switch", "'index_merge=off'", "max_execution_time", "5000"));
        req.put("simulatedAccessType", "INDEX_SCAN");
        req.put("simulatedCost", 11.5d);

        Map<String, Object> res = service.generateAndVerifyPinnedHintSql(dbaUser, 77L, req);

        String pinnedSql = String.valueOf(res.get("pinnedHintSql"));
        assertTrue(pinnedSql.contains("/*+ INDEX(o idx_orders_tenant)"));
        assertTrue(pinnedSql.contains("SET_VAR(optimizer_switch='index_merge=off')"));
        assertTrue(pinnedSql.contains("SET_VAR(max_execution_time=5000)"));
        assertEquals("PINNED", res.get("status"));
        assertEquals(Boolean.TRUE, res.get("verified"));
        assertEquals(Boolean.TRUE, res.get("regressionCleared"));
        assertEquals("PINNED", base.getStatus());
        assertEquals(pinnedSql, base.getPinnedHintSql());
        verify(planBaselineMapper, times(1)).updateById(base);
    }

    @Test
    void generatePinnedHintSqlPostgresqlPgHintPlan() {
        SqlPlanBaseline base = SqlPlanBaseline.builder()
                .id(78L)
                .tenantId("1")
                .instanceId(202L)
                .dbName("saas_core")
                .sqlFingerprint("fp78")
                .sampleSql("SELECT o.id FROM orders o JOIN customers c ON o.cust_id = c.id WHERE o.tenant_id = 't1'")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(30.0d)
                .status("REGRESSED")
                .build();
        when(planBaselineMapper.selectById(78L)).thenReturn(base);

        Map<String, Object> res = service.generateAndVerifyPinnedHintSql(dbaUser, 78L, Map.of(
                "tableAlias", "o",
                "indexName", "idx_orders_tenant",
                "joinOrder", List.of("o", "c"),
                "verifyLive", false));

        String pinnedSql = String.valueOf(res.get("pinnedHintSql"));
        assertTrue(pinnedSql.startsWith("/*+ Leading((o c)) IndexScan(o idx_orders_tenant) */"));
        assertEquals("postgresql", res.get("dialect"));
        assertEquals("PINNED", res.get("status"));
        assertEquals(Boolean.TRUE, res.get("verified"));
    }

    @Test
    void generatePinnedHintSqlOracleDialectAndRejectsUnsafeSetVar() {
        SqlPlanBaseline base = SqlPlanBaseline.builder()
                .id(79L)
                .tenantId("1")
                .instanceId(303L)
                .dbName("orcl")
                .sqlFingerprint("fp79")
                .sampleSql("SELECT emp_id, salary FROM employees WHERE dept_id = 10")
                .baselineAccessType("INDEX_SCAN")
                .baselineCost(10.0d)
                .status("REGRESSED")
                .build();
        when(planBaselineMapper.selectById(79L)).thenReturn(base);

        Map<String, Object> res = service.generateAndVerifyPinnedHintSql(dbaUser, 79L, Map.of(
                "tableName", "employees",
                "indexName", "idx_emp_dept",
                "verifyLive", false));

        assertTrue(String.valueOf(res.get("pinnedHintSql")).contains("SELECT /*+ INDEX(employees idx_emp_dept) */"));
        assertEquals("oracle", res.get("dialect"));

        // 注入防护：拒绝 SET_VAR 注释闭合逃逸
        assertThrows(BusinessException.class, () -> service.generateAndVerifyPinnedHintSql(dbaUser, 79L, Map.of(
                "dialect", "mysql",
                "setVars", Map.of("max_execution_time", "1000*/;DROP TABLE employees"))));
    }

    @Test
    void listPlanBaselinesEnforcesTenantAndInstanceAccessIsolation() {
        SqlPlanBaseline b1 = SqlPlanBaseline.builder().id(1L).tenantId("1").instanceId(101L).status("HEALTHY").build();
        SqlPlanBaseline b2 = SqlPlanBaseline.builder().id(2L).tenantId("1").instanceId(999L).status("REGRESSED").build();
        when(planBaselineMapper.selectList(any())).thenReturn(List.of(b1, b2));
        when(dbInstanceMapper.selectList(any())).thenReturn(List.of(mysqlProd));

        List<Map<String, Object>> list = service.listPlanBaselines(dbaUser, null);
        assertEquals(1, list.size());
        assertEquals(101L, list.get(0).get("instanceId"));
    }

    // -------------------------------------------------------------------------
    // 4. 主从复制拓扑探查、只读漂移告警与切换就绪度评分
    // -------------------------------------------------------------------------

    @Test
    void inspectReplicationTopologyHealthyMysqlClusterScores100() {
        List<Map<String, Object>> snaps = List.of(
                Map.of(
                        "nodeId", "mysql-m1",
                        "name", "prod-orders-primary",
                        "role", "PRIMARY",
                        "dbType", "mysql",
                        "readOnly", false,
                        "superReadOnly", false,
                        "gtidExecuted", "aaaa-1111:1-9000"),
                Map.ofEntries(
                        Map.entry("nodeId", "mysql-r1"),
                        Map.entry("name", "prod-orders-replica-1"),
                        Map.entry("role", "REPLICA"),
                        Map.entry("primaryNodeId", "mysql-m1"),
                        Map.entry("dbType", "mysql"),
                        Map.entry("readOnly", true),
                        Map.entry("superReadOnly", true),
                        Map.entry("ioRunning", true),
                        Map.entry("sqlRunning", true),
                        Map.entry("lagSec", 0.35d),
                        Map.entry("gtidExecuted", "aaaa-1111:1-9000"))
        );

        Map<String, Object> res = service.inspectReplicationTopology(dbaUser, Map.of("simulatedSnapshots", snaps));

        assertEquals(100, res.get("failoverReadinessScore"));
        assertEquals(Boolean.TRUE, res.get("failoverReady"));
        assertEquals(0.35d, ((Number) res.get("maxLagSec")).doubleValue(), 0.01);
        assertTrue(((List<?>) res.get("readOnlyDriftWarnings")).isEmpty());
        assertEquals(2, ((List<?>) res.get("nodes")).size());
        assertEquals(1, ((List<?>) res.get("edges")).size());
    }

    @Test
    void inspectReplicationTopologyDetectsReadOnlyDriftAndHighLag() {
        List<Map<String, Object>> snaps = List.of(
                Map.of(
                        "nodeId", "m1",
                        "name", "primary-ro-drift",
                        "role", "PRIMARY",
                        "dbType", "mysql",
                        "readOnly", true),
                Map.of(
                        "nodeId", "r1",
                        "name", "replica-writable-drift",
                        "role", "REPLICA",
                        "primaryNodeId", "m1",
                        "dbType", "mysql",
                        "readOnly", false,
                        "superReadOnly", false,
                        "lagSec", 42.5d)
        );

        Map<String, Object> res = service.inspectReplicationTopology(dbaUser, Map.of("simulatedSnapshots", snaps));

        @SuppressWarnings("unchecked")
        List<String> driftWarnings = (List<String>) res.get("readOnlyDriftWarnings");
        assertEquals(2, driftWarnings.size());
        assertEquals(42.5d, ((Number) res.get("maxLagSec")).doubleValue(), 0.01);
        assertTrue(((Number) res.get("failoverReadinessScore")).intValue() <= 50);
        assertEquals(Boolean.FALSE, res.get("failoverReady"));
    }

    @Test
    void inspectReplicationTopologyPostgresLsnByteGapCalculation() {
        long byteDiff = PlanRegressionAndTopologyService.computePgLsnByteDiff("0/50000000", "0/40000000");
        assertEquals(268_435_456L, byteDiff);

        List<Map<String, Object>> snaps = List.of(
                Map.of(
                        "nodeId", "pg-m1",
                        "name", "pg-primary",
                        "role", "PRIMARY",
                        "dbType", "postgresql",
                        "readOnly", false,
                        "walLsn", "0/50000000"),
                Map.of(
                        "nodeId", "pg-r1",
                        "name", "pg-standby",
                        "role", "REPLICA",
                        "primaryNodeId", "pg-m1",
                        "dbType", "postgresql",
                        "readOnly", true,
                        "walLsn", "0/40000000",
                        "lagSec", 3.0d)
        );

        Map<String, Object> res = service.inspectReplicationTopology(dbaUser, Map.of("simulatedSnapshots", snaps));
        assertEquals(268_435_456L, ((Number) res.get("maxLagBytes")).longValue());
        assertTrue(((Number) res.get("failoverReadinessScore")).intValue() <= 85);
    }

    @Test
    void inspectReplicationTopologyDeterministicOfflineFallbackSynthesis() throws Exception {
        DbInstance replicaInst = DbInstance.builder()
                .id(102L)
                .tenantId("1")
                .name("prod-orders-mysql-只读从库")
                .dbType("mysql")
                .host("10.10.1.13")
                .port(3306)
                .databaseName("shop_db")
                .jdbcUrl("jdbc:mysql://10.10.1.13:3306/shop_db")
                .username("pacer_ro")
                .env("PROD")
                .status("APPROVED")
                .build();
        when(dbInstanceMapper.selectList(any())).thenReturn(List.of(mysqlProd, replicaInst));
        when(targetDataSourceManager.getConnection(any(), anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new SQLException("offline instance"));

        Map<String, Object> res = service.inspectReplicationTopology(dbaUser, Map.of("instanceId", 101L));

        assertEquals("SYNTHESIZED_FALLBACK", res.get("probeMode"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nodes = (List<Map<String, Object>>) res.get("nodes");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> edges = (List<Map<String, Object>>) res.get("edges");
        // 主库 + readOnlyJdbcUrl 自动合成从库 + 独立只读从库实例 = 3 节点，2 条复制连线
        assertEquals(3, nodes.size());
        assertEquals(2, edges.size());
        assertEquals(85, res.get("failoverReadinessScore"));
    }

    @Test
    void inspectReplicationTopologySinglePointOfFailurePenalty() {
        List<Map<String, Object>> snaps = List.of(Map.of(
                "nodeId", "solo-primary",
                "name", "solo-db",
                "role", "PRIMARY",
                "dbType", "mysql",
                "readOnly", false));

        Map<String, Object> res = service.inspectReplicationTopology(dbaUser, Map.of("simulatedSnapshots", snaps));

        assertEquals(55, res.get("failoverReadinessScore"));
        assertEquals(Boolean.FALSE, res.get("failoverReady"));
        assertEquals(0, res.get("replicaCount"));
    }

    // -------------------------------------------------------------------------
    // 5. PostgreSQL RLS 策略设计与多租户事务回滚沙盒模拟
    // -------------------------------------------------------------------------

    @Test
    void buildAndSaveRlsPolicyGeneratesCanonicalEnableForceCreateDdl() {
        when(rlsPolicyMapper.insert(any(RlsPolicySandboxRecord.class))).thenAnswer(inv -> {
            RlsPolicySandboxRecord r = inv.getArgument(0);
            r.setId(801L);
            return 1;
        });

        Map<String, Object> res = service.buildAndSaveRlsPolicy(dbaUser, Map.of(
                "instanceId", 202L,
                "dbName", "saas_core",
                "schemaName", "public",
                "tableName", "tenant_orders",
                "policyName", "p_orders_tenant_iso",
                "commandScope", "ALL",
                "targetRoles", List.of("app_reader", "app_writer"),
                "usingExpr", "tenant_id = current_setting('app.tenant_id', true)",
                "withCheckExpr", "tenant_id = current_setting('app.tenant_id', true)"));

        String ddl = String.valueOf(res.get("generatedDdl"));
        assertEquals(801L, res.get("id"));
        assertTrue(ddl.contains("ALTER TABLE \"public\".\"tenant_orders\" ENABLE ROW LEVEL SECURITY;"));
        assertTrue(ddl.contains("ALTER TABLE \"public\".\"tenant_orders\" FORCE ROW LEVEL SECURITY;"));
        assertTrue(ddl.contains("CREATE POLICY \"p_orders_tenant_iso\""));
        assertTrue(ddl.contains("FOR ALL"));
        assertTrue(ddl.contains("TO \"app_reader\", \"app_writer\""));
        assertTrue(ddl.contains("USING (tenant_id = current_setting('app.tenant_id', true))"));
        assertTrue(ddl.contains("WITH CHECK (tenant_id = current_setting('app.tenant_id', true))"));
        verify(rlsPolicyMapper, times(1)).insert(any(RlsPolicySandboxRecord.class));
    }

    @Test
    void buildAndSaveRlsPolicyRejectsSqlInjectionInIdentifierAndPredicate() {
        assertThrows(BusinessException.class, () -> service.buildAndSaveRlsPolicy(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "orders; DROP TABLE users",
                "usingExpr", "tenant_id = 't1'")));

        assertThrows(BusinessException.class, () -> service.buildAndSaveRlsPolicy(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "orders",
                "usingExpr", "tenant_id = 't1'; DROP TABLE orders")));

        assertThrows(BusinessException.class, () -> service.buildAndSaveRlsPolicy(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "orders",
                "usingExpr", "tenant_id = 't1' -- bypass")));

        assertThrows(BusinessException.class, () -> service.buildAndSaveRlsPolicy(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "orders",
                "commandScope", "TRUNCATE",
                "usingExpr", "tenant_id = 't1'")));
    }

    @Test
    void simulateRlsMultiTenantInMemoryProvesZeroCrossTenantLeakage() {
        RlsPolicySandboxRecord saved = RlsPolicySandboxRecord.builder()
                .id(802L)
                .tenantId("1")
                .instanceId(202L)
                .dbName("saas_core")
                .schemaName("public")
                .tableName("invoices")
                .policyName("p_invoices_iso")
                .commandScope("ALL")
                .targetRoles("app_tenant_user")
                .usingExpr("tenant_id = current_setting('app.tenant_id', true)")
                .withCheckExpr("tenant_id = current_setting('app.tenant_id', true)")
                .generatedDdl("ALTER TABLE \"public\".\"invoices\" ENABLE ROW LEVEL SECURITY;")
                .build();
        when(rlsPolicyMapper.selectById(802L)).thenReturn(saved);

        List<Map<String, Object>> sampleRows = List.of(
                Map.of("id", 1, "tenant_id", "acme", "amount", 500),
                Map.of("id", 2, "tenant_id", "acme", "amount", 750),
                Map.of("id", 3, "tenant_id", "globex", "amount", 999),
                Map.of("id", 4, "tenant_id", "initech", "amount", 120)
        );
        List<Map<String, Object>> personas = List.of(
                Map.of("name", "ACME Reader", "role", "app_tenant_user", "tenantId", "acme", "expectedVisibleCount", 2),
                Map.of("name", "Globex Reader", "role", "app_tenant_user", "tenantId", "globex", "expectedVisibleCount", 1)
        );

        Map<String, Object> sim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "policyId", 802L,
                "sampleRows", sampleRows,
                "personas", personas));

        assertEquals(Boolean.TRUE, sim.get("zeroLeakageProven"));
        assertEquals(Boolean.TRUE, sim.get("allPersonasPassed"));
        assertEquals(0, sim.get("totalLeakedRows"));
        assertEquals(Boolean.TRUE, sim.get("rollbackVerified"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pr = (List<Map<String, Object>>) sim.get("personas");
        assertEquals(2, pr.get(0).get("visibleRowCount"));
        assertEquals(Boolean.TRUE, pr.get(0).get("crossTenantWriteBlocked"));
        assertEquals(1, pr.get(1).get("visibleRowCount"));
        assertNotNull(saved.getLastSimSummaryJson());
        verify(rlsPolicyMapper, times(1)).updateById(saved);
    }

    @Test
    void simulateRlsJwtClaimsJsonbExpressionAndRoleRestriction() {
        List<Map<String, Object>> sampleRows = List.of(
                Map.of("id", 1, "tenant_id", "org_alpha", "secret", "A1"),
                Map.of("id", 2, "tenant_id", "org_beta", "secret", "B1")
        );
        List<Map<String, Object>> personas = List.of(
                Map.of(
                        "name", "Alpha JWT",
                        "role", "app_jwt_role",
                        "jwtClaims", Map.of("tenant_id", "org_alpha", "sub", "u1"),
                        "expectedVisibleCount", 1),
                Map.of(
                        "name", "Unmatched Role Default Deny",
                        "role", "guest_role",
                        "jwtClaims", Map.of("tenant_id", "org_alpha"),
                        "expectedVisibleCount", 0)
        );

        Map<String, Object> sim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "secrets",
                "targetRoles", List.of("app_jwt_role"),
                "usingExpr", "tenant_id = (current_setting('request.jwt.claims', true)::jsonb ->> 'tenant_id')",
                "sampleRows", sampleRows,
                "personas", personas));

        assertEquals(Boolean.TRUE, sim.get("zeroLeakageProven"));
        assertEquals(Boolean.TRUE, sim.get("allPersonasPassed"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pr = (List<Map<String, Object>>) sim.get("personas");
        assertEquals(1, pr.get(0).get("visibleRowCount"));
        assertEquals(0, pr.get(1).get("visibleRowCount"));
        assertEquals(Boolean.FALSE, pr.get(1).get("policyAppliedToRole"));
    }

    @Test
    void simulateRlsDetectsCrossTenantLeakageOnPermissivePolicy() {
        List<Map<String, Object>> sampleRows = List.of(
                Map.of("id", 1, "tenant_id", "t_a", "title", "A doc"),
                Map.of("id", 2, "tenant_id", "t_b", "title", "B doc")
        );
        List<Map<String, Object>> personas = List.of(
                Map.of("name", "Tenant A", "role", "PUBLIC", "tenantId", "t_a")
        );

        Map<String, Object> sim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "docs",
                "usingExpr", "TRUE",
                "sampleRows", sampleRows,
                "personas", personas));

        assertEquals(Boolean.FALSE, sim.get("zeroLeakageProven"));
        assertEquals(Boolean.FALSE, sim.get("allPersonasPassed"));
        assertEquals(1, sim.get("totalLeakedRows"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pr = (List<Map<String, Object>>) sim.get("personas");
        assertEquals(Boolean.TRUE, pr.get(0).get("crossTenantLeakageDetected"));
    }

    @Test
    void simulateRlsLiveJdbcTransactionMandatoryRollbackOnPgAndH2() throws Exception {
        // (a) 模拟 H2 连接验证 H2_TX_ROLLBACK_SIMULATED 路径、严格 setAutoCommit(false)+finally rollback 与零泄漏结果
        DbInstance h2Pg = DbInstance.builder()
                .id(505L).tenantId("1").name("h2-rls-box").dbType("postgresql")
                .databaseName("saas_core").jdbcUrl("jdbc:postgresql://127.0.0.1:5432/saas_core")
                .username("sa").env("TEST").status("APPROVED").build();
        when(dbInstanceService.requireInstanceAccess(eq(505L), any())).thenReturn(h2Pg);

        Connection mockH2Conn = mock(Connection.class);
        DatabaseMetaData mockH2Meta = mock(DatabaseMetaData.class);
        when(mockH2Conn.getMetaData()).thenReturn(mockH2Meta);
        when(mockH2Meta.getDatabaseProductName()).thenReturn("H2");
        when(mockH2Conn.getAutoCommit()).thenReturn(true);

        PreparedStatement h2Ps = mock(PreparedStatement.class);
        ResultSet h2Rs = mock(ResultSet.class);
        ResultSetMetaData h2RsMd = mock(ResultSetMetaData.class);
        when(mockH2Conn.prepareStatement(contains("SELECT * FROM rls_orders LIMIT ?"))).thenReturn(h2Ps);
        when(h2Ps.executeQuery()).thenReturn(h2Rs);
        when(h2Rs.getMetaData()).thenReturn(h2RsMd);
        when(h2RsMd.getColumnCount()).thenReturn(3);
        when(h2RsMd.getColumnLabel(1)).thenReturn("ID");
        when(h2RsMd.getColumnLabel(2)).thenReturn("TENANT_ID");
        when(h2RsMd.getColumnLabel(3)).thenReturn("AMT");
        when(h2Rs.next()).thenReturn(true, true, true, false);
        when(h2Rs.getObject(1)).thenReturn(1L, 2L, 3L);
        when(h2Rs.getObject(2)).thenReturn("t1", "t1", "t2");
        when(h2Rs.getObject(3)).thenReturn(10, 20, 30);

        when(targetDataSourceManager.getConnection(eq(h2Pg), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mockH2Conn);

        Map<String, Object> h2Sim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "instanceId", 505L,
                "tableName", "rls_orders",
                "usingExpr", "tenant_id = current_setting('app.tenant_id', true)",
                "personas", List.of(
                        Map.of("name", "T1", "role", "PUBLIC", "tenantId", "t1", "expectedVisibleCount", 2),
                        Map.of("name", "T2", "role", "PUBLIC", "tenantId", "t2", "expectedVisibleCount", 1))));

        assertEquals("H2_TX_ROLLBACK_SIMULATED", h2Sim.get("executionMode"));
        assertEquals(Boolean.TRUE, h2Sim.get("rollbackVerified"));
        assertEquals(Boolean.TRUE, h2Sim.get("zeroLeakageProven"));
        assertEquals(3, h2Sim.get("totalRowCount"));
        InOrder h2Order = inOrder(mockH2Conn, h2Ps);
        h2Order.verify(mockH2Conn).setAutoCommit(false);
        h2Order.verify(h2Ps).executeQuery();
        h2Order.verify(mockH2Conn).rollback();
        h2Order.verify(mockH2Conn).setAutoCommit(true);
        verify(mockH2Conn, never()).commit();

        // (b) 模拟真实 PostgreSQL Connection，严格验证 setAutoCommit(false) -> SET LOCAL ROLE -> set_config -> savepoint rollback -> finally rollback()
        Connection mockPgConn = mock(Connection.class);
        DatabaseMetaData mockMeta = mock(DatabaseMetaData.class);
        when(mockPgConn.getMetaData()).thenReturn(mockMeta);
        when(mockMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockPgConn.getAutoCommit()).thenReturn(true);

        Savepoint sp = mock(Savepoint.class);
        when(mockPgConn.setSavepoint(anyString())).thenReturn(sp);

        Statement ddlStmt = mock(Statement.class);
        when(mockPgConn.createStatement()).thenReturn(ddlStmt);

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true, false);
        when(countRs.getInt(1)).thenReturn(2);

        PreparedStatement setTenantPs = mock(PreparedStatement.class);
        PreparedStatement setJwtPs = mock(PreparedStatement.class);

        PreparedStatement selectPs = mock(PreparedStatement.class);
        ResultSet selectRs = mock(ResultSet.class);
        ResultSetMetaData selectRsMd = mock(ResultSetMetaData.class);
        when(selectPs.executeQuery()).thenReturn(selectRs);
        when(selectRs.getMetaData()).thenReturn(selectRsMd);
        when(selectRsMd.getColumnCount()).thenReturn(2);
        when(selectRsMd.getColumnLabel(1)).thenReturn("id");
        when(selectRsMd.getColumnLabel(2)).thenReturn("tenant_id");
        when(selectRs.next()).thenReturn(true, false);
        when(selectRs.getObject(1)).thenReturn(1L);
        when(selectRs.getObject(2)).thenReturn("t_pg_1");

        when(mockPgConn.prepareStatement(contains("COUNT(*)"))).thenReturn(countPs);
        when(mockPgConn.prepareStatement(contains("app.tenant_id"))).thenReturn(setTenantPs);
        when(mockPgConn.prepareStatement(contains("request.jwt.claims"))).thenReturn(setJwtPs);
        when(mockPgConn.prepareStatement(contains("SELECT * FROM"))).thenReturn(selectPs);

        when(targetDataSourceManager.getConnection(eq(pgProd), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mockPgConn);

        Map<String, Object> pgSim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "pg_orders",
                "usingExpr", "tenant_id = current_setting('app.tenant_id', true)",
                "personas", List.of(Map.of(
                        "name", "PG Tenant 1",
                        "role", "app_pg_reader",
                        "tenantId", "t_pg_1",
                        "jwtClaims", Map.of("tenant_id", "t_pg_1")))));

        assertEquals("PG_LIVE_TX_ROLLBACK", pgSim.get("executionMode"));
        assertEquals(Boolean.TRUE, pgSim.get("rollbackVerified"));
        assertEquals(Boolean.TRUE, pgSim.get("zeroLeakageProven"));

        InOrder order = inOrder(mockPgConn, ddlStmt, setTenantPs, setJwtPs, selectPs);
        order.verify(mockPgConn).setAutoCommit(false);
        order.verify(ddlStmt).execute(contains("SET LOCAL ROLE \"app_pg_reader\""));
        order.verify(setTenantPs).setString(1, "t_pg_1");
        order.verify(setTenantPs).execute();
        order.verify(setJwtPs).setString(eq(1), contains("t_pg_1"));
        order.verify(setJwtPs).execute();
        order.verify(selectPs).executeQuery();
        order.verify(mockPgConn).rollback(sp);
        order.verify(mockPgConn).rollback();
        order.verify(mockPgConn).setAutoCommit(true);
        verify(mockPgConn, never()).commit();
    }

    @Test
    void simulateRlsPgLiveExceptionStillExecutesMandatoryRollback() throws Exception {
        Connection mockPgConn = mock(Connection.class);
        DatabaseMetaData mockMeta = mock(DatabaseMetaData.class);
        when(mockPgConn.getMetaData()).thenReturn(mockMeta);
        when(mockMeta.getDatabaseProductName()).thenReturn("PostgreSQL");
        when(mockPgConn.getAutoCommit()).thenReturn(true);

        Savepoint sp = mock(Savepoint.class);
        when(mockPgConn.setSavepoint(anyString())).thenReturn(sp);
        when(mockPgConn.createStatement()).thenReturn(mock(Statement.class));

        PreparedStatement countPs = mock(PreparedStatement.class);
        ResultSet countRs = mock(ResultSet.class);
        when(countPs.executeQuery()).thenReturn(countRs);
        when(countRs.next()).thenReturn(true, false);
        when(countRs.getInt(1)).thenReturn(1);
        when(mockPgConn.prepareStatement(contains("COUNT(*)"))).thenReturn(countPs);
        when(mockPgConn.prepareStatement(contains("app.tenant_id"))).thenThrow(new SQLException("simulated PG error"));

        when(targetDataSourceManager.getConnection(eq(pgProd), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mockPgConn);

        Map<String, Object> fallbackSim = service.simulateRlsMultiTenantVisibility(dbaUser, Map.of(
                "instanceId", 202L,
                "tableName", "pg_orders",
                "usingExpr", "tenant_id = current_setting('app.tenant_id', true)",
                "personas", List.of(Map.of("name", "P1", "role", "app_r1", "tenantId", "t1"))));

        // 即使 PG 沙盒执行中途异常，finally 块仍强制执行 savepoint rollback + conn.rollback()，永不提交
        verify(mockPgConn, atLeastOnce()).rollback(sp);
        verify(mockPgConn, times(1)).rollback();
        verify(mockPgConn, never()).commit();
        assertEquals("IN_MEMORY_SANDBOX", fallbackSim.get("executionMode"));
        assertEquals(Boolean.TRUE, fallbackSim.get("rollbackVerified"));
    }

    // -------------------------------------------------------------------------
    // 6. EnterprisePowerOpsService 瘦身行数门禁与委托回归验证
    // -------------------------------------------------------------------------

    @Test
    void enterprisePowerOpsSlimmingPreservesPublicStaticParity() throws Exception {
        Path powerOpsPath = Paths.get("src/main/java/com/wmdb/service/EnterprisePowerOpsService.java");
        if (Files.exists(powerOpsPath)) {
            long lines = Files.readAllLines(powerOpsPath).size();
            assertTrue(lines < 4800, "EnterprisePowerOpsService.java must be < 4800 lines, actual: " + lines);
        }

        // Luhn / 身份证 / 敏感列分类委托校验
        assertTrue(EnterprisePowerOpsService.isValidLuhn("4532015112830366"));
        assertFalse(EnterprisePowerOpsService.isValidLuhn("0000000000000000"));
        assertTrue(EnterprisePowerOpsService.isValidChinaIdCard("11010519491231002X"));
        EnterprisePowerOpsService.SensitiveClassification cls = EnterprisePowerOpsService.classifySensitiveColumn(
                "user_mobile", "varchar(32)", "用户手机号", List.of("13812345678", "13987654321"));
        assertNotNull(cls);
        assertEquals("PHONE", cls.category());

        // 分区规划委托校验
        Map<String, Object> partPlan = EnterprisePowerOpsService.planPartitionMaintenance(
                "mysql", "shop_db", "orders", "created_at", "MONTHLY", 2, 6, true,
                List.of("p202501", "p202701"), LocalDate.of(2027, 1, 15));
        assertEquals("mysql", partPlan.get("dialect"));
        assertFalse(((List<?>) partPlan.get("plannedCreateDdls")).isEmpty());
        assertFalse(((List<?>) partPlan.get("plannedDropDdls")).isEmpty());

        // 数据剖析委托校验
        Map<String, Object> profile = EnterprisePowerOpsService.computeDataProfile(
                List.of("amount"),
                List.of(Map.of("amount", 10), Map.of("amount", 20), Map.of("amount", 30)),
                "orders");
        assertEquals(3, profile.get("sampledRows"));

        // 锁等待阻塞树与迁移兼容评估委托校验
        Map<String, Object> tree = EnterprisePowerOpsService.buildBlockingTree(
                List.of(new EnterprisePowerOpsService.LockWaitEdge("10", "20", "X", "orders")),
                Map.of("10", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("10").user("app").build()));
        assertEquals(1, tree.get("rootBlockerCount"));

        Map<String, Object> mig = EnterprisePowerOpsService.assessMigrationCompatibility(
                "oracle", "postgresql", "SELECT NVL(a, 0), SYSDATE FROM DUAL;");
        assertTrue(String.valueOf(mig.get("rewrittenSql")).contains("COALESCE("));

        // PostgreSQL 逻辑变更流解析委托校验
        Map<String, Object> pgUndo = EnterprisePowerOpsService.parsePostgresLogicalChanges(
                List.of(new EnterprisePowerOpsService.PgLogicalChangeRecord(
                        "0/16B3748", "1001",
                        "{\"action\":\"D\",\"schema\":\"public\",\"table\":\"orders\",\"identity\":[{\"name\":\"id\",\"value\":99}]}")),
                "public", "orders", "WAL2JSON", List.of("id"));
        assertTrue(String.valueOf(pgUndo.get("undoScript")).contains("INSERT INTO \"public\".\"orders\""));
    }
}
