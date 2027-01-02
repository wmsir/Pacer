package com.wmdb;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLOrderingSpecification;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.*;
import com.alibaba.druid.sql.ast.statement.*;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.Serializable;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.Date;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V17 逻辑分库分表联邦广播查询与三阶段金丝雀波次发布、ASH 活跃会话等待时间轴、
 * 假想/不可见索引压测模拟、存储耗尽线性回归预测与冗余前缀索引检测、
 * 纯 Java PostgreSQL pgoutput / wal2json 逻辑解码与跨引擎逆向闪回补偿综合单元测试（24 项）。
 */
class ShardAshAndPgLogicalTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private LogicalShardGroupMapper shardGroupMapper;
    private AshWaitSampleMapper ashSampleMapper;
    private IndexWhatifExperimentMapper indexExperimentMapper;
    private DbInstanceService dbInstanceService;
    private TargetDataSourceManager targetDataSourceManager;
    private DataMaskingRuleService dataMaskingRuleService;
    private MaskingEngine maskingEngine;
    private SensitiveRowBudgetService sensitiveRowBudgetService;
    private NextGenGovernanceService nextGenGovernanceService;

    private ShardFederationService shardService;
    private AshAndIndexSimulatorService ashIndexService;
    private StorageBloatAdvisorService bloatAdvisorService;
    private PostgresLogicalDecodingParser pgLogicalParser;

    private final Map<Long, LogicalShardGroup> shardGroupStore = new LinkedHashMap<>();
    private final List<AshWaitSample> ashSampleStore = new ArrayList<>();
    private final List<IndexWhatifExperiment> indexExpStore = new ArrayList<>();
    private final Map<String, MiniSqlEngine> miniDbs = new ConcurrentHashMap<>();
    private final AtomicLong idSeq = new AtomicLong(1000L);

    private SysUser dbaUser;
    private SysUser devUser;
    private SysUser tenant2User;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");
        shardGroupStore.clear();
        ashSampleStore.clear();
        indexExpStore.clear();
        miniDbs.clear();

        shardGroupMapper = mock(LogicalShardGroupMapper.class);
        ashSampleMapper = mock(AshWaitSampleMapper.class);
        indexExperimentMapper = mock(IndexWhatifExperimentMapper.class);
        dbInstanceService = mock(DbInstanceService.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);
        dataMaskingRuleService = mock(DataMaskingRuleService.class);
        maskingEngine = new MaskingEngine();
        sensitiveRowBudgetService = mock(SensitiveRowBudgetService.class);
        nextGenGovernanceService = mock(NextGenGovernanceService.class);

        wireInMemoryShardGroupMapper();
        wireInMemoryAshAndIndexMappers();

        shardService = new ShardFederationService(
                shardGroupMapper, dbInstanceService, targetDataSourceManager,
                dataMaskingRuleService, maskingEngine, sensitiveRowBudgetService,
                nextGenGovernanceService, objectMapper);
        shardService.setClock(Clock.fixed(Instant.parse("2027-01-02T09:00:00Z"), ZoneOffset.UTC));

        ashIndexService = new AshAndIndexSimulatorService(
                ashSampleMapper, indexExperimentMapper, dbInstanceService,
                targetDataSourceManager, objectMapper);
        ashIndexService.setClock(Clock.fixed(Instant.parse("2027-01-02T09:15:00Z"), ZoneOffset.UTC));

        bloatAdvisorService = new StorageBloatAdvisorService(dbInstanceService, targetDataSourceManager, null);
        pgLogicalParser = new PostgresLogicalDecodingParser(dbInstanceService, null);

        dbaUser = SysUser.builder()
                .id(1L).tenantId("1").username("dba_chen").realName("陈DBA").role("DBA,ADMIN").status(1).build();
        devUser = SysUser.builder()
                .id(2L).tenantId("1").username("dev_zhao").realName("赵研发").role("DEV").status(1).build();
        tenant2User = SysUser.builder()
                .id(3L).tenantId("2").username("other_tenant").realName("租户二").role("DBA").status(1).build();

        when(dbInstanceService.isAdminOrDba(dbaUser)).thenReturn(true);
        when(dbInstanceService.isAdminOrDba(devUser)).thenReturn(false);
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    @SuppressWarnings("unchecked")
    private void wireInMemoryShardGroupMapper() {
        when(shardGroupMapper.insert(any(LogicalShardGroup.class))).thenAnswer(inv -> {
            LogicalShardGroup g = inv.getArgument(0);
            if (g.getId() == null) g.setId(idSeq.incrementAndGet());
            shardGroupStore.put(g.getId(), g);
            return 1;
        });
        when(shardGroupMapper.updateById(any(LogicalShardGroup.class))).thenAnswer(inv -> {
            LogicalShardGroup g = inv.getArgument(0);
            shardGroupStore.put(g.getId(), g);
            return 1;
        });
        when(shardGroupMapper.selectById(any())).thenAnswer(inv -> {
            Object rawId = inv.getArgument(0);
            if (rawId instanceof Number n) return shardGroupStore.get(n.longValue());
            return null;
        });
        when(shardGroupMapper.deleteById(any(Serializable.class))).thenAnswer(inv -> {
            Object rawId = inv.getArgument(0);
            if (rawId instanceof Number n) shardGroupStore.remove(n.longValue());
            return 1;
        });
        when(shardGroupMapper.selectCount(any(QueryWrapper.class))).thenReturn(0L);
        when(shardGroupMapper.selectList(any(QueryWrapper.class))).thenAnswer(inv -> new ArrayList<>(shardGroupStore.values()));
    }

    @SuppressWarnings("unchecked")
    private void wireInMemoryAshAndIndexMappers() {
        when(ashSampleMapper.insert(any(AshWaitSample.class))).thenAnswer(inv -> {
            AshWaitSample s = inv.getArgument(0);
            if (s.getId() == null) s.setId(idSeq.incrementAndGet());
            ashSampleStore.add(s);
            return 1;
        });
        when(ashSampleMapper.selectList(any(QueryWrapper.class))).thenAnswer(inv -> new ArrayList<>(ashSampleStore));

        when(indexExperimentMapper.insert(any(IndexWhatifExperiment.class))).thenAnswer(inv -> {
            IndexWhatifExperiment e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idSeq.incrementAndGet());
            indexExpStore.add(e);
            return 1;
        });
        when(indexExperimentMapper.selectList(any(QueryWrapper.class))).thenAnswer(inv -> new ArrayList<>(indexExpStore));
    }

    private MiniSqlEngine registerMiniDbInstance(long instanceId, String dbKey) throws Exception {
        MiniSqlEngine engine = miniDbs.computeIfAbsent(dbKey, k -> new MiniSqlEngine());
        DbInstance inst = DbInstance.builder()
                .id(instanceId)
                .tenantId("1")
                .name("MiniDB-" + instanceId)
                .dbType("mysql")
                .jdbcUrl("jdbc:mysql://127.0.0.1:3306/" + dbKey)
                .username("pacer")
                .databaseName("public")
                .status("APPROVED")
                .build();
        when(dbInstanceService.requireInstanceAccess(eq(instanceId), any(SysUser.class))).thenAnswer(inv -> {
            SysUser u = inv.getArgument(1);
            if (!"1".equals(u.getTenantId())) {
                throw new BusinessException("A0301", "跨租户禁止访问数据库实例");
            }
            return inst;
        });
        when(dbInstanceService.resolvePassword(inst)).thenReturn("pwd");
        when(targetDataSourceManager.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> engine.openMockConnection());
        return engine;
    }

    // =========================================================================
    // 1. V17 Schema Alignment & UltimatePlatformService Slimming Gate
    // =========================================================================

    @Test
    void t01_v17ModelsMatchFlywayMigrationSchemaAndServiceSlimTarget() throws Exception {
        assertEquals("logical_shard_group", LogicalShardGroup.class.getAnnotation(TableName.class).value());
        assertEquals("ash_wait_sample", AshWaitSample.class.getAnnotation(TableName.class).value());
        assertEquals("index_whatif_experiment", IndexWhatifExperiment.class.getAnnotation(TableName.class).value());

        Path v17SqlPath = Paths.get("src/main/resources/db/migration/V17__p9_omni_competitor_flagship.sql");
        if (!Files.exists(v17SqlPath)) {
            v17SqlPath = Paths.get("backend/src/main/resources/db/migration/V17__p9_omni_competitor_flagship.sql");
        }
        assertTrue(Files.exists(v17SqlPath), "V17 migration SQL must exist");
        String ddl = Files.readString(v17SqlPath, StandardCharsets.UTF_8);
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS logical_shard_group"));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS ash_wait_sample"));
        assertTrue(ddl.contains("CREATE TABLE IF NOT EXISTS index_whatif_experiment"));

        // 零 JSON 列类型校验（保证 MySQL 8 与 H2 双引擎 100% 兼容）
        String strippedComments = ddl.replaceAll("(?m)^\\s*--.*$", "");
        assertFalse(strippedComments.matches("(?is).*\\bJSON\\b.*"), "V17 DDL must use TEXT/LONGTEXT instead of JSON type");

        // Druid AST 解析整份 V17 迁移 SQL 0 语法错误
        List<SQLStatement> parsedStmts = SQLUtils.parseStatements(strippedComments, DbType.mysql);
        assertTrue(parsedStmts.size() >= 18);

        // 验证 UltimatePlatformService 行数瘦身至 < 5,400 行
        Path upsPath = Paths.get("src/main/java/com/wmdb/service/UltimatePlatformService.java");
        if (!Files.exists(upsPath)) {
            upsPath = Paths.get("backend/src/main/java/com/wmdb/service/UltimatePlatformService.java");
        }
        long lineCount = Files.lines(upsPath, StandardCharsets.UTF_8).count();
        assertTrue(lineCount < 5400L, "UltimatePlatformService must be slimmed below 5,400 lines, actual=" + lineCount);
    }

    // =========================================================================
    // 2. Logical Shard Groups, Parallel Broadcast Query & Canary Wave Rollouts
    // =========================================================================

    @Test
    void t02_shardGroupCrudTenantIsolationAndRbacEnforcement() throws Exception {
        registerMiniDbInstance(101L, "crud_s0");
        registerMiniDbInstance(102L, "crud_s1");

        Map<String, Object> saved = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "orders_4_shards",
                "title", "核心订单逻辑分片集群",
                "logicalTablePattern", "t_order",
                "shardKeyColumn", "order_id",
                "routingStrategy", "HASH_MOD",
                "shards", List.of(
                        Map.of("shardId", "s0", "instanceId", 101L, "dbName", "public", "physicalTablePattern", "t_order_0"),
                        Map.of("shardId", "s1", "instanceId", 102L, "dbName", "public", "physicalTablePattern", "t_order_1")
                ),
                "canaryPolicy", Map.of("canaryShards", 1, "grayPct", 50, "pauseAfterCanary", true)
        ));
        Long groupId = ((Number) saved.get("id")).longValue();
        assertEquals("orders_4_shards", saved.get("groupCode"));
        assertEquals(1, shardService.listShardGroups(dbaUser).size());

        BusinessException crossTenantEx = assertThrows(BusinessException.class,
                () -> shardService.deleteShardGroup(tenant2User, groupId));
        assertEquals("A0404", crossTenantEx.getCode());

        when(shardGroupMapper.selectCount(any(QueryWrapper.class))).thenReturn(1L);
        assertThrows(BusinessException.class, () -> shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "orders_4_shards",
                "title", "重复分片",
                "logicalTablePattern", "t_order",
                "shards", List.of(Map.of("shardId", "s0", "instanceId", 101L, "dbName", "public", "physicalTablePattern", "t_order_0"))
        )));

        Map<String, Object> del = shardService.deleteShardGroup(dbaUser, groupId);
        assertEquals(Boolean.TRUE, del.get("deleted"));
    }

    @Test
    void t03_rewriteLogicalTableInSqlPreservesLiteralsAndComments() {
        String sql = "/* comment t_order */ SELECT o.id, 'literal t_order keep' AS note "
                + "FROM `t_order` o WHERE o.code <> 't_order' -- trailing t_order\nORDER BY o.id DESC";
        String rewritten = ShardFederationService.rewriteLogicalTableInSql(sql, "t_order", "t_order_03");
        assertTrue(rewritten.contains("FROM `t_order_03` o"));
        assertTrue(rewritten.contains("'literal t_order keep'"));
        assertTrue(rewritten.contains("o.code <> 't_order'"));
        assertTrue(rewritten.contains("/* comment t_order */"));
        assertTrue(rewritten.contains("-- trailing t_order"));

        assertThrows(BusinessException.class,
                () -> ShardFederationService.rewriteLogicalTableInSql("SELECT * FROM t_order", "t_order", "t_order_0; DROP TABLE x"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t04_broadcastQueryParallelMergeShardTaggingOrderLimitAndDynamicMasking() throws Exception {
        MiniSqlEngine db0 = registerMiniDbInstance(201L, "bcast_db0");
        MiniSqlEngine db1 = registerMiniDbInstance(202L, "bcast_db1");

        db0.execute("CREATE TABLE t_order_0 (id BIGINT PRIMARY KEY, buyer_phone VARCHAR(32), status VARCHAR(16), amount DECIMAL(10,2))");
        db0.execute("INSERT INTO t_order_0 VALUES (1, '13812345678', 'PAID', 100.00), (3, '13987654321', 'PENDING', 450.00)");

        db1.execute("CREATE TABLE t_order_1 (id BIGINT PRIMARY KEY, buyer_phone VARCHAR(32), status VARCHAR(16), amount DECIMAL(10,2))");
        db1.execute("INSERT INTO t_order_1 VALUES (2, '13700001111', 'PAID', 300.00), (4, '13622223333', 'PAID', 900.00)");

        DataMaskingRule phoneRule0 = DataMaskingRule.builder()
                .instanceId(201L).dbName("public").tableName("t_order_0").columnName("buyer_phone").ruleType("PHONE").status(1).build();
        DataMaskingRule phoneRule1 = DataMaskingRule.builder()
                .instanceId(202L).dbName("public").tableName("t_order_1").columnName("buyer_phone").ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(201L)).thenReturn(List.of(phoneRule0));
        when(dataMaskingRuleService.listActiveRulesForInstance(202L)).thenReturn(List.of(phoneRule1));

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "bcast_orders",
                "title", "广播订单分片",
                "logicalTablePattern", "t_order",
                "shards", List.of(
                        Map.of("shardId", "shard_a", "instanceId", 201L, "dbName", "public", "physicalTablePattern", "t_order_0"),
                        Map.of("shardId", "shard_b", "instanceId", 202L, "dbName", "public", "physicalTablePattern", "t_order_1")
                )
        ));
        Long gid = ((Number) group.get("id")).longValue();

        Map<String, Object> res = shardService.executeBroadcastQuery(
                devUser, gid, "SELECT id, buyer_phone, amount FROM t_order ORDER BY amount DESC LIMIT 3", 100, 100);

        List<String> cols = (List<String>) res.get("columns");
        assertEquals("_shard_id", cols.get(0));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(3, rows.size());

        assertEquals("shard_b", rows.get(0).get("_shard_id"));
        assertEquals(0, new BigDecimal(String.valueOf(rows.get(0).get("amount"))).compareTo(new BigDecimal("900.00")));
        assertEquals("136****3333", rows.get(0).get("buyer_phone"));

        assertEquals("shard_a", rows.get(1).get("_shard_id"));
        assertEquals("139****4321", rows.get(1).get("buyer_phone"));
        assertTrue(((Map<String, Object>) res.get("maskedColumns")).containsKey("buyer_phone"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t05_broadcastQueryCrossShardPostAggregationWeightedAvgGroupByOrderBy() throws Exception {
        MiniSqlEngine db0 = registerMiniDbInstance(211L, "agg_db0");
        MiniSqlEngine db1 = registerMiniDbInstance(212L, "agg_db1");

        // 分片 0：PAID 1 笔 (100)；分片 1：PAID 3 笔 (200, 200, 200) -> 全局加权 AVG = (100 + 600)/4 = 175
        db0.execute("CREATE TABLE orders_s0 (id BIGINT PRIMARY KEY, status VARCHAR(16), amount DECIMAL(10,2))");
        db0.execute("INSERT INTO orders_s0 VALUES (1, 'PAID', 100.00), (2, 'REFUND', 50.00)");

        db1.execute("CREATE TABLE orders_s1 (id BIGINT PRIMARY KEY, status VARCHAR(16), amount DECIMAL(10,2))");
        db1.execute("INSERT INTO orders_s1 VALUES (3, 'PAID', 200.00), (4, 'PAID', 200.00), (5, 'PAID', 200.00)");

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "agg_orders",
                "title", "聚合订单分片",
                "logicalTablePattern", "orders",
                "shards", List.of(
                        Map.of("shardId", "s0", "instanceId", 211L, "dbName", "public", "physicalTablePattern", "orders_s0"),
                        Map.of("shardId", "s1", "instanceId", 212L, "dbName", "public", "physicalTablePattern", "orders_s1")
                )
        ));
        Long gid = ((Number) group.get("id")).longValue();

        Map<String, Object> res = shardService.executeBroadcastQuery(
                dbaUser, gid,
                "SELECT status, COUNT(*) AS cnt, SUM(amount) AS total_amt, MIN(amount) AS min_amt, MAX(amount) AS max_amt, AVG(amount) AS avg_amt "
                        + "FROM orders GROUP BY status ORDER BY total_amt DESC",
                200, 200);

        assertEquals(Boolean.TRUE, res.get("postAggregated"));
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(2, rows.size());

        Map<String, Object> paidRow = rows.get(0);
        assertEquals("PAID", paidRow.get("status"));
        assertEquals(4L, ((Number) paidRow.get("cnt")).longValue());
        assertEquals(700.0d, ((Number) paidRow.get("total_amt")).doubleValue(), 0.01d);
        assertEquals(100.0d, ((Number) paidRow.get("min_amt")).doubleValue(), 0.01d);
        assertEquals(200.0d, ((Number) paidRow.get("max_amt")).doubleValue(), 0.01d);
        assertEquals(175.0d, ((Number) paidRow.get("avg_amt")).doubleValue(), 0.01d);

        Map<String, Object> refundRow = rows.get(1);
        assertEquals("REFUND", refundRow.get("status"));
        assertEquals(1L, ((Number) refundRow.get("cnt")).longValue());
        assertEquals(50.0d, ((Number) refundRow.get("total_amt")).doubleValue(), 0.01d);
    }

    @Test
    void t06_broadcastQueryRejectsDmlMultiStatementAndMaskingSideChannel() throws Exception {
        MiniSqlEngine db0 = registerMiniDbInstance(221L, "sec_db0");
        db0.execute("CREATE TABLE users_0 (id BIGINT PRIMARY KEY, phone VARCHAR(32))");

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(221L).dbName("public").tableName("users_0").columnName("phone").ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(221L)).thenReturn(List.of(phoneRule));

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "sec_users",
                "title", "安全校验分片",
                "logicalTablePattern", "users",
                "shards", List.of(Map.of("shardId", "s0", "instanceId", 221L, "dbName", "public", "physicalTablePattern", "users_0"))
        ));
        Long gid = ((Number) group.get("id")).longValue();

        assertThrows(BusinessException.class, () -> shardService.executeBroadcastQuery(dbaUser, gid, "DELETE FROM users WHERE id = 1", 50, 50));
        assertThrows(BusinessException.class, () -> shardService.executeBroadcastQuery(dbaUser, gid, "SELECT * FROM users; SELECT * FROM users", 50, 50));

        BusinessException scEx = assertThrows(BusinessException.class,
                () -> shardService.executeBroadcastQuery(devUser, gid, "SELECT id, phone FROM users WHERE phone LIKE '138%'", 50, 50));
        assertEquals("A0403", scEx.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t07_shardWaveRolloutThreeStagesCanaryGrayFullExecution() throws Exception {
        MiniSqlEngine db = registerMiniDbInstance(301L, "wave_db");
        for (int i = 0; i < 4; i++) {
            db.execute("CREATE TABLE t_item_" + i + " (id BIGINT PRIMARY KEY, title VARCHAR(64))");
        }

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "items_wave",
                "title", "四分片灰度测试",
                "logicalTablePattern", "t_item",
                "shards", List.of(
                        Map.of("shardId", "s0", "instanceId", 301L, "dbName", "public", "physicalTablePattern", "t_item_0"),
                        Map.of("shardId", "s1", "instanceId", 301L, "dbName", "public", "physicalTablePattern", "t_item_1"),
                        Map.of("shardId", "s2", "instanceId", 301L, "dbName", "public", "physicalTablePattern", "t_item_2"),
                        Map.of("shardId", "s3", "instanceId", 301L, "dbName", "public", "physicalTablePattern", "t_item_3")
                ),
                "canaryPolicy", Map.of("canaryShards", 1, "grayPct", 50, "pauseAfterCanary", false)
        ));
        Long gid = ((Number) group.get("id")).longValue();

        when(nextGenGovernanceService.runQualityAssertionSuite(any(), anyMap()))
                .thenReturn(Map.of("blockerPassed", true, "blockerFailedCount", 0, "errorCount", 0, "passedCount", 2, "totalAssertions", 2));

        Map<String, Object> rollout = shardService.executeShardWaveRollout(
                dbaUser, gid, "ALTER TABLE t_item ADD COLUMN wave_tag VARCHAR(32)", false, List.of(11L, 12L));

        assertEquals("COMPLETED", rollout.get("status"));
        List<Map<String, Object>> waves = (List<Map<String, Object>>) rollout.get("waves");
        assertEquals(3, waves.size());
        assertEquals("SUCCEEDED", waves.get(0).get("status"));
        assertEquals("SUCCEEDED", waves.get(1).get("status"));
        assertEquals("SUCCEEDED", waves.get(2).get("status"));

        for (int i = 0; i < 4; i++) {
            assertTrue(db.hasColumn("t_item_" + i, "wave_tag"), "Shard table t_item_" + i + " must have wave_tag column");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void t08_shardWaveRolloutAutoHaltsOnStage1ErrorAndSkipsRemainingWaves() throws Exception {
        MiniSqlEngine db = registerMiniDbInstance(311L, "halt_db");
        db.execute("CREATE TABLE t_pay_0 (id BIGINT PRIMARY KEY, dup_col VARCHAR(32))");
        db.execute("CREATE TABLE t_pay_1 (id BIGINT PRIMARY KEY)");
        db.execute("CREATE TABLE t_pay_2 (id BIGINT PRIMARY KEY)");

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "pay_halt",
                "title", "金丝雀异常自动熔断验证",
                "logicalTablePattern", "t_pay",
                "shards", List.of(
                        Map.of("shardId", "s0", "instanceId", 311L, "dbName", "public", "physicalTablePattern", "t_pay_0"),
                        Map.of("shardId", "s1", "instanceId", 311L, "dbName", "public", "physicalTablePattern", "t_pay_1"),
                        Map.of("shardId", "s2", "instanceId", 311L, "dbName", "public", "physicalTablePattern", "t_pay_2")
                )
        ));
        Long gid = ((Number) group.get("id")).longValue();

        Map<String, Object> rollout = shardService.executeShardWaveRollout(
                dbaUser, gid, "ALTER TABLE t_pay ADD COLUMN dup_col VARCHAR(32)", false, Collections.emptyList());

        assertEquals("HALTED_STAGE_1", rollout.get("status"));
        List<Map<String, Object>> waves = (List<Map<String, Object>>) rollout.get("waves");
        assertEquals("HALTED_ON_ERROR", waves.get(0).get("status"));
        assertEquals("SKIPPED_AFTER_HALT", waves.get(1).get("status"));
        assertEquals("SKIPPED_AFTER_HALT", waves.get(2).get("status"));
        assertFalse(db.hasColumn("t_pay_1", "dup_col"));
        assertFalse(db.hasColumn("t_pay_2", "dup_col"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t09_shardWaveRolloutPrecheckBlockerAndPauseResumeAbortControl() throws Exception {
        MiniSqlEngine db = registerMiniDbInstance(321L, "ctrl_db");
        for (int i = 0; i < 3; i++) {
            db.execute("CREATE TABLE t_ledger_" + i + " (id BIGINT PRIMARY KEY)");
        }

        Map<String, Object> group = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "ledger_ctrl",
                "title", "金丝雀暂停恢复控制",
                "logicalTablePattern", "t_ledger",
                "shards", List.of(
                        Map.of("shardId", "s0", "instanceId", 321L, "dbName", "public", "physicalTablePattern", "t_ledger_0"),
                        Map.of("shardId", "s1", "instanceId", 321L, "dbName", "public", "physicalTablePattern", "t_ledger_1"),
                        Map.of("shardId", "s2", "instanceId", 321L, "dbName", "public", "physicalTablePattern", "t_ledger_2")
                ),
                "canaryPolicy", Map.of("canaryShards", 1, "grayPct", 50, "pauseAfterCanary", true)
        ));
        Long gid = ((Number) group.get("id")).longValue();

        when(nextGenGovernanceService.runQualityAssertionSuite(any(), anyMap()))
                .thenReturn(Map.of("blockerPassed", false, "blockerFailedCount", 1, "errorCount", 0, "summary", "对账总额不平阻断发布"));
        Map<String, Object> blocked = shardService.executeShardWaveRollout(
                dbaUser, gid, "ALTER TABLE t_ledger ADD COLUMN v_col INT", false, List.of(99L));
        assertEquals("HALTED_PRECHECK_BLOCKER", blocked.get("status"));
        assertFalse(db.hasColumn("t_ledger_0", "v_col"));

        when(nextGenGovernanceService.runQualityAssertionSuite(any(), anyMap()))
                .thenReturn(Map.of("blockerPassed", true, "blockerFailedCount", 0, "errorCount", 0));
        Map<String, Object> paused = shardService.executeShardWaveRollout(
                dbaUser, gid, "ALTER TABLE t_ledger ADD COLUMN v_col INT", false, List.of(99L));
        assertEquals("PAUSED", paused.get("status"));
        assertTrue(db.hasColumn("t_ledger_0", "v_col"));
        assertFalse(db.hasColumn("t_ledger_1", "v_col"));

        Map<String, Object> resumed = shardService.controlShardRolloutWave(dbaUser, gid, "RESUME");
        assertEquals("COMPLETED", resumed.get("status"));
        assertTrue(db.hasColumn("t_ledger_1", "v_col"));
        assertTrue(db.hasColumn("t_ledger_2", "v_col"));

        Map<String, Object> pausedDry = shardService.executeShardWaveRollout(
                dbaUser, gid, "ALTER TABLE t_ledger ADD COLUMN v_col2 INT", true, Collections.emptyList());
        assertEquals("PAUSED", pausedDry.get("status"));
        Map<String, Object> aborted = shardService.controlShardRolloutWave(dbaUser, gid, "ABORT");
        assertEquals("ABORTED", aborted.get("status"));
        List<Map<String, Object>> abWaves = (List<Map<String, Object>>) aborted.get("waves");
        assertEquals("ABORTED_BY_OPERATOR", abWaves.get(1).get("status"));
    }

    // =========================================================================
    // 3. ASH Wait Event Classifier, Fingerprinter, Sampling & What-If Index
    // =========================================================================

    @Test
    void t10_ashWaitClassifierCoversAllSixCategoriesAcrossDialects() {
        assertEquals("COMMIT", AshAndIndexSimulatorService.classifyWaitCategory("postgresql", "IO", "WALWrite", "active"));
        assertEquals("COMMIT", AshAndIndexSimulatorService.classifyWaitCategory("oracle", "Commit", "log file sync", "ACTIVE"));
        assertEquals("COMMIT", AshAndIndexSimulatorService.classifyWaitCategory("sqlserver", "", "WRITELOG", "suspended"));

        assertEquals("LOCK", AshAndIndexSimulatorService.classifyWaitCategory("postgresql", "Lock", "transactionid", "active"));
        assertEquals("LOCK", AshAndIndexSimulatorService.classifyWaitCategory("oracle", "Application", "enq: TX - row lock contention", "ACTIVE"));
        assertEquals("LOCK", AshAndIndexSimulatorService.classifyWaitCategory("mysql", "", "wait/lock/metadata/sql/mdl", "Waiting for table metadata lock"));
        assertEquals("LOCK", AshAndIndexSimulatorService.classifyWaitCategory("sqlserver", "", "LCK_M_X", "suspended"));

        assertEquals("IO", AshAndIndexSimulatorService.classifyWaitCategory("postgresql", "IO", "DataFileRead", "active"));
        assertEquals("IO", AshAndIndexSimulatorService.classifyWaitCategory("oracle", "User I/O", "db file sequential read", "ACTIVE"));
        assertEquals("IO", AshAndIndexSimulatorService.classifyWaitCategory("sqlserver", "", "PAGEIOLATCH_SH", "suspended"));

        assertEquals("NETWORK", AshAndIndexSimulatorService.classifyWaitCategory("oracle", "Network", "SQL*Net more data to client", "ACTIVE"));
        assertEquals("NETWORK", AshAndIndexSimulatorService.classifyWaitCategory("sqlserver", "", "ASYNC_NETWORK_IO", "suspended"));

        assertEquals("CPU", AshAndIndexSimulatorService.classifyWaitCategory("postgresql", "", "", "active"));
        assertEquals("CPU", AshAndIndexSimulatorService.classifyWaitCategory("sqlserver", "", "SOS_SCHEDULER_YIELD", "runnable"));

        assertEquals("OTHER", AshAndIndexSimulatorService.classifyWaitCategory("postgresql", "LWLock", "ProcArray", "active"));
    }

    @Test
    void t11_ashSqlFingerprinterStripsPiiLiteralsDeterministically() {
        String q1 = "SELECT * FROM users WHERE phone = '13800138000' AND age > 18 AND id IN (1, 2, 3)";
        String q2 = "SELECT   *  FROM users WHERE phone = '13999998888' AND age > 35 AND id IN (99, 100)";
        String sanitized = AshAndIndexSimulatorService.sanitizeSampleSql(q1);
        assertFalse(sanitized.contains("13800138000"));
        assertEquals(
                AshAndIndexSimulatorService.computeSqlFingerprint(q1),
                AshAndIndexSimulatorService.computeSqlFingerprint(q2));
        assertEquals(16, AshAndIndexSimulatorService.computeSqlFingerprint(q1).length());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t12_ashCaptureLiveSampleAndTimelineStackedBucketsTopSqlRootBlockers() throws Exception {
        DbInstance pgInst = DbInstance.builder()
                .id(401L).tenantId("1").name("PG-Core").dbType("postgresql")
                .jdbcUrl("jdbc:postgresql://127.0.0.1:5432/app").username("pg").databaseName("app").build();
        when(dbInstanceService.requireInstanceAccess(eq(401L), any())).thenReturn(pgInst);
        when(dbInstanceService.resolvePassword(pgInst)).thenReturn("secret");

        Connection mockConn = mock(Connection.class);
        PreparedStatement mockPs = mock(PreparedStatement.class);
        ResultSet mockRs = mock(ResultSet.class);
        when(targetDataSourceManager.getConnection(eq(pgInst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(mockConn);
        when(mockConn.prepareStatement(contains("pg_stat_activity"))).thenReturn(mockPs);
        when(mockPs.executeQuery()).thenReturn(mockRs);
        when(mockRs.next()).thenReturn(true, true, true, false);
        when(mockRs.getString(1)).thenReturn("8002", "8003", "8001");
        when(mockRs.getString(2)).thenReturn("app", "app", "app");
        when(mockRs.getString(3)).thenReturn("Lock", "IO", "");
        when(mockRs.getString(4)).thenReturn("transactionid", "DataFileRead", "");
        when(mockRs.getString(5)).thenReturn("active", "active", "active");
        when(mockRs.getString(6)).thenReturn("8001", "", "");
        when(mockRs.getString(7)).thenReturn(
                "UPDATE accounts SET balance = balance - 100 WHERE id = 42",
                "SELECT * FROM ledger WHERE created_at > '2027-01-01'",
                "UPDATE accounts SET balance = balance + 100 WHERE id = 42");

        Map<String, Object> cap = ashIndexService.captureAshSample(dbaUser, 401L, "app");
        assertEquals("LIVE_SAMPLED", cap.get("probeStatus"));
        assertEquals(3, cap.get("totalActiveSessions"));

        Map<String, Object> timeline = ashIndexService.getAshTimeline(dbaUser, 401L, 30);
        assertEquals(3L, timeline.get("totalActiveSessionSamples"));
        List<Map<String, Object>> buckets = (List<Map<String, Object>>) timeline.get("buckets");
        assertEquals(1, buckets.size());
        assertEquals(1, buckets.get(0).get("LOCK"));
        assertEquals(1, buckets.get(0).get("IO"));
        assertEquals(1, buckets.get(0).get("CPU"));

        List<Map<String, Object>> rootBlockers = (List<Map<String, Object>>) timeline.get("rootBlockers");
        assertEquals(1, rootBlockers.size());
        assertEquals("8001", rootBlockers.get(0).get("blockingSessionId"));
        assertEquals(Boolean.TRUE, rootBlockers.get(0).get("isRootBlocker"));
        assertFalse(((List<Map<String, Object>>) timeline.get("topSql")).isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t13_hypotheticalIndexSimulatorWithPgHypoPgVirtualIndexAndCleanup() throws Exception {
        DbInstance pgInst = DbInstance.builder()
                .id(411L).tenantId("1").name("PG-HypoPG").dbType("postgresql")
                .jdbcUrl("jdbc:postgresql://127.0.0.1:5432/trade").username("pg").databaseName("trade").build();
        when(dbInstanceService.requireInstanceAccess(eq(411L), any())).thenReturn(pgInst);
        when(dbInstanceService.resolvePassword(pgInst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        Statement extStmt = mock(Statement.class);
        ResultSet extRs = mock(ResultSet.class);
        Statement explainBeforeStmt = mock(Statement.class);
        ResultSet explainBeforeRs = mock(ResultSet.class);
        PreparedStatement hypoCreatePs = mock(PreparedStatement.class);
        ResultSet hypoCreateRs = mock(ResultSet.class);
        Statement explainAfterStmt = mock(Statement.class);
        ResultSet explainAfterRs = mock(ResultSet.class);
        PreparedStatement hypoDropPs = mock(PreparedStatement.class);

        when(targetDataSourceManager.getConnection(eq(pgInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);
        when(conn.createStatement()).thenReturn(extStmt, explainBeforeStmt, explainAfterStmt);
        when(extStmt.executeQuery(contains("pg_extension"))).thenReturn(extRs);
        when(extRs.next()).thenReturn(true);

        when(explainBeforeStmt.executeQuery(startsWith("EXPLAIN (FORMAT JSON)"))).thenReturn(explainBeforeRs);
        when(explainBeforeRs.next()).thenReturn(true, false);
        when(explainBeforeRs.getString(1)).thenReturn("[{\"Plan\":{\"Node Type\":\"Seq Scan\",\"Total Cost\":2000.0}}]");

        when(conn.prepareStatement("SELECT indexrelid FROM hypopg_create_index(?)")).thenReturn(hypoCreatePs);
        when(hypoCreatePs.executeQuery()).thenReturn(hypoCreateRs);
        when(hypoCreateRs.next()).thenReturn(true);
        when(hypoCreateRs.getLong(1)).thenReturn(98765L);

        when(explainAfterStmt.executeQuery(startsWith("EXPLAIN (FORMAT JSON)"))).thenReturn(explainAfterRs);
        when(explainAfterRs.next()).thenReturn(true, false);
        when(explainAfterRs.getString(1)).thenReturn("[{\"Plan\":{\"Node Type\":\"Index Scan\",\"Total Cost\":18.4}}]");

        when(conn.prepareStatement("SELECT hypopg_drop_index(?)")).thenReturn(hypoDropPs);

        Map<String, Object> sim = ashIndexService.simulateHypotheticalIndex(
                dbaUser, 411L, "public", "trades", "idx_trades_acct_ts",
                List.of("account_id", "trade_ts"),
                "SELECT id, amount FROM trades WHERE account_id = 10086 ORDER BY trade_ts DESC",
                false);

        assertEquals(2000.0d, ((Number) sim.get("costBefore")).doubleValue(), 0.01d);
        assertEquals(18.4d, ((Number) sim.get("costAfter")).doubleValue(), 0.01d);
        assertTrue(((Number) sim.get("improvementPct")).doubleValue() > 98.0d);

        Map<String, Object> detail = (Map<String, Object>) sim.get("detail");
        assertEquals("PG_HYPOPG_VIRTUAL_INDEX", detail.get("simulatorEngine"));
        assertEquals(Boolean.TRUE, detail.get("usedHypoPg"));
        assertEquals(Boolean.TRUE, detail.get("rollbackVerified"));

        verify(hypoDropPs, times(1)).setLong(1, 98765L);
        verify(hypoDropPs, times(1)).execute();
        verify(conn, times(1)).rollback();
    }

    @Test
    void t14_hypotheticalIndexSimulatorFallbackAnalyticalCostModel() throws Exception {
        MiniSqlEngine db = registerMiniDbInstance(421L, "whatif_db");
        db.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, customer_id BIGINT, status VARCHAR(16), region VARCHAR(16), created_at VARCHAR(32))");
        for (int i = 1; i <= 300; i++) {
            db.execute("INSERT INTO orders VALUES (" + i + ", " + (i % 60) + ", 'PAID', 'CN', '2027-01-01')");
        }

        Map<String, Object> hit = ashIndexService.simulateHypotheticalIndex(
                devUser, 421L, "public", "orders", "idx_orders_cust_status_ts",
                List.of("customer_id", "status", "created_at"),
                "SELECT id FROM orders WHERE customer_id = 12 AND status = 'PAID' ORDER BY created_at DESC",
                false);
        assertTrue(((Number) hit.get("improvementPct")).doubleValue() > 70.0d);

        Map<String, Object> miss = ashIndexService.simulateHypotheticalIndex(
                devUser, 421L, "public", "orders", "idx_orders_region_cust",
                List.of("region", "customer_id"),
                "SELECT id FROM orders WHERE customer_id = 12",
                false);
        assertEquals(0.0d, ((Number) miss.get("improvementPct")).doubleValue(), 0.01d);

        assertThrows(BusinessException.class, () -> ashIndexService.simulateHypotheticalIndex(
                devUser, 421L, "public", "orders", "idx_bad", List.of("customer_id"),
                "DELETE FROM orders WHERE customer_id = 12", false));

        assertEquals(2, ashIndexService.listIndexExperiments(devUser, 421L).size());
    }

    @Test
    void t15_invisibleIndexCanaryToggleMysqlDdlRbacAndPrimaryProtection() throws Exception {
        registerMiniDbInstance(431L, "inv_canary");

        Map<String, Object> dryRun = ashIndexService.toggleInvisibleIndexCanary(
                devUser, 431L, "shop", "orders", "idx_legacy_status", true, false);
        assertEquals("DRY_RUN", dryRun.get("status"));
        assertEquals("ALTER TABLE `shop`.`orders` ALTER INDEX `idx_legacy_status` INVISIBLE;", dryRun.get("indexDdl"));

        BusinessException rbacEx = assertThrows(BusinessException.class, () ->
                ashIndexService.toggleInvisibleIndexCanary(devUser, 431L, "shop", "orders", "idx_legacy_status", true, true));
        assertEquals("A0403", rbacEx.getCode());

        BusinessException pkEx = assertThrows(BusinessException.class, () ->
                ashIndexService.toggleInvisibleIndexCanary(dbaUser, 431L, "shop", "orders", "PRIMARY", true, false));
        assertEquals("A0403", pkEx.getCode());
    }

    // =========================================================================
    // 4. StorageBloatAdvisorService: OLS Disk Full Forecast & Prefix Redundancy
    // =========================================================================

    @Test
    void t16_storageBloatLeastSquaresForecastDaysToDiskFull() {
        List<double[]> linearPts = List.of(
                new double[]{0.0d, 100.0d},
                new double[]{10.0d, 120.0d},
                new double[]{20.0d, 140.0d}
        );
        Map<String, Object> res = StorageBloatAdvisorService.forecastDaysToDiskFull(linearPts, 200.0d);
        assertEquals("GROWING", res.get("status"));
        assertEquals(2.0d, ((Number) res.get("slopeGbPerDay")).doubleValue(), 0.0001d);
        assertEquals(1.0d, ((Number) res.get("rSquared")).doubleValue(), 0.0001d);
        assertEquals(30.0d, ((Number) res.get("daysToFull")).doubleValue(), 0.01d);
        assertEquals("WARNING", res.get("alertLevel"));

        Map<String, Object> flat = StorageBloatAdvisorService.forecastDaysToDiskFull(
                List.of(new double[]{0, 80}, new double[]{15, 78}), 500.0d);
        assertEquals("STABLE_OR_SHRINKING", flat.get("status"));
        assertNull(flat.get("daysToFull"));

        Map<String, Object> full = StorageBloatAdvisorService.forecastDaysToDiskFull(
                List.of(new double[]{0, 490}, new double[]{5, 505}), 500.0d);
        assertEquals("DISK_FULL", full.get("status"));
        assertEquals(0.0d, ((Number) full.get("daysToFull")).doubleValue(), 0.001d);
        assertEquals("CRITICAL", full.get("alertLevel"));

        Map<String, Object> single = StorageBloatAdvisorService.forecastDaysToDiskFull(
                List.of(new double[]{0, 50}), 500.0d);
        assertEquals("INSUFFICIENT_DATA", single.get("status"));
        assertNull(single.get("daysToFull"));

        assertThrows(BusinessException.class, () -> StorageBloatAdvisorService.forecastDaysToDiskFull(linearPts, 0.0d));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t17_storageBloatDetectRedundantPrefixIndexesAndUniqueProtection() {
        List<StorageBloatAdvisorService.IndexSpec> specs = List.of(
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "PRIMARY", List.of("id"), true, true, "BTREE", 64 * 1024 * 1024L),
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "idx_user", List.of("user_id"), false, false, "BTREE", 32 * 1024 * 1024L),
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "idx_user_created", List.of("user_id", "created_at"), false, false, "BTREE", 48 * 1024 * 1024L),
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "uk_order_no", List.of("order_no"), true, false, "BTREE", 16 * 1024 * 1024L),
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "idx_order_no_tenant", List.of("order_no", "tenant_id"), false, false, "BTREE", 24 * 1024 * 1024L),
                new StorageBloatAdvisorService.IndexSpec("shop", "orders", "ft_title", List.of("user_id"), false, false, "FULLTEXT", 10 * 1024 * 1024L)
        );

        List<Map<String, Object>> redundant = StorageBloatAdvisorService.detectRedundantPrefixIndexes(specs);
        assertEquals(1, redundant.size());
        Map<String, Object> hit = redundant.get(0);
        assertEquals("idx_user", hit.get("indexName"));
        assertEquals("idx_user_created", hit.get("coveredByIndex"));
        assertEquals(32.0d, ((Number) hit.get("reclaimableMb")).doubleValue(), 0.01d);
        assertEquals("ALTER TABLE `shop`.`orders` ALTER INDEX `idx_user` INVISIBLE;", hit.get("invisibleCanaryDdl"));

        Map<String, Object> combined = bloatAdvisorService.analyzeForecastAndRedundantIndexes(dbaUser, Map.of(
                "dbName", "shop",
                "diskCapacityGb", 300.0d,
                "daySizePoints", List.of(List.of(0, 150.0), List.of(10, 200.0)),
                "indexes", List.of(
                        Map.of("tableName", "orders", "indexName", "idx_a", "columns", List.of("a"), "unique", false),
                        Map.of("tableName", "orders", "indexName", "idx_a_b", "columns", List.of("a", "b"), "unique", false)
                )
        ));
        assertEquals(1, combined.get("redundantCount"));
        Map<String, Object> fc = (Map<String, Object>) combined.get("forecast");
        assertEquals(20.0d, ((Number) fc.get("daysToFull")).doubleValue(), 0.01d);
    }

    // =========================================================================
    // 5. Pure-Java PostgreSQL pgoutput & wal2json Decoder + Unified Undo SQL
    // =========================================================================

    private static byte[] buildPgBegin(long finalLsn, long pgMicros, int xid) {
        ByteBuffer b = ByteBuffer.allocate(1 + 8 + 8 + 4).order(ByteOrder.BIG_ENDIAN);
        b.put((byte) 'B').putLong(finalLsn).putLong(pgMicros).putInt(xid);
        return b.array();
    }

    private static byte[] buildPgCommit(long commitLsn, long endLsn, long pgMicros) {
        ByteBuffer b = ByteBuffer.allocate(1 + 1 + 8 + 8 + 8).order(ByteOrder.BIG_ENDIAN);
        b.put((byte) 'C').put((byte) 0).putLong(commitLsn).putLong(endLsn).putLong(pgMicros);
        return b.array();
    }

    private static byte[] buildPgRelation(int relId, String schema, String table, char replicaIdent,
                                          List<PostgresLogicalDecodingParser.PgColumnMeta> cols) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write('R');
        bos.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(relId).array());
        bos.writeBytes(schema.getBytes(StandardCharsets.UTF_8));
        bos.write(0);
        bos.writeBytes(table.getBytes(StandardCharsets.UTF_8));
        bos.write(0);
        bos.write((byte) replicaIdent);
        bos.writeBytes(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort((short) cols.size()).array());
        for (PostgresLogicalDecodingParser.PgColumnMeta c : cols) {
            bos.write(c.replicaIdentityKey() ? 1 : 0);
            bos.writeBytes(c.name().getBytes(StandardCharsets.UTF_8));
            bos.write(0);
            bos.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN)
                    .putInt(c.typeOid()).putInt(c.typeModifier()).array());
        }
        return bos.toByteArray();
    }

    private static void writePgTupleData(ByteArrayOutputStream bos, List<String> tupleSpec) {
        bos.writeBytes(ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort((short) tupleSpec.size()).array());
        for (String val : tupleSpec) {
            if (val == null) {
                bos.write('n');
            } else if ("__TOAST_UNCHANGED__".equals(val)) {
                bos.write('u');
            } else {
                byte[] utf8 = val.getBytes(StandardCharsets.UTF_8);
                bos.write('t');
                bos.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(utf8.length).array());
                bos.writeBytes(utf8);
            }
        }
    }

    private static byte[] buildPgInsert(int relId, List<String> newValues) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write('I');
        bos.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(relId).array());
        bos.write('N');
        writePgTupleData(bos, newValues);
        return bos.toByteArray();
    }

    private static byte[] buildPgUpdate(int relId, char oldTag, List<String> oldValues, List<String> newValues) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write('U');
        bos.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(relId).array());
        if (oldValues != null) {
            bos.write((byte) oldTag);
            writePgTupleData(bos, oldValues);
        }
        bos.write('N');
        writePgTupleData(bos, newValues);
        return bos.toByteArray();
    }

    private static byte[] buildPgDelete(int relId, char oldTag, List<String> oldValues) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        bos.write('D');
        bos.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(relId).array());
        bos.write((byte) oldTag);
        writePgTupleData(bos, oldValues);
        return bos.toByteArray();
    }

    @Test
    void t18_pgOutputBinaryDecoderBeginRelationInsertUpdateDeleteCommit() {
        int relId = 16384;
        List<PostgresLogicalDecodingParser.PgColumnMeta> cols = List.of(
                new PostgresLogicalDecodingParser.PgColumnMeta("id", PostgresLogicalDecodingParser.OID_INT8, -1, true),
                new PostgresLogicalDecodingParser.PgColumnMeta("status", PostgresLogicalDecodingParser.OID_VARCHAR, -1, false),
                new PostgresLogicalDecodingParser.PgColumnMeta("amount", PostgresLogicalDecodingParser.OID_NUMERIC, -1, false),
                new PostgresLogicalDecodingParser.PgColumnMeta("active", PostgresLogicalDecodingParser.OID_BOOL, -1, false),
                new PostgresLogicalDecodingParser.PgColumnMeta("memo", PostgresLogicalDecodingParser.OID_TEXT, -1, false)
        );

        byte[] innerBegin = buildPgBegin(0x00000001_00001080L, 852_000_000_000_000L, 501);
        ByteBuffer wrappedBegin = ByteBuffer.allocate(1 + 24 + innerBegin.length).order(ByteOrder.BIG_ENDIAN);
        wrappedBegin.put((byte) 'w').putLong(0x100001000L).putLong(0x100001080L).putLong(852_000_000_000_000L).put(innerBegin);

        byte[] framed = PostgresLogicalDecodingParser.encodeLengthPrefixedFrames(List.of(
                wrappedBegin.array(),
                buildPgRelation(relId, "public", "orders", 'f', cols),
                buildPgInsert(relId, List.of("101", "CREATED", "88.50", "t", "big_toast_memo")),
                buildPgUpdate(relId, 'O',
                        List.of("101", "CREATED", "88.50", "t", "big_toast_memo"),
                        List.of("101", "PAID", "88.50", "t", "__TOAST_UNCHANGED__")),
                buildPgDelete(relId, 'O', List.of("101", "PAID", "88.50", "t", "big_toast_memo")),
                buildPgCommit(0x00000001_00001200L, 0x00000001_00001240L, 852_000_001_000_000L)
        ));

        String base64 = Base64.getEncoder().encodeToString(framed);
        PostgresLogicalDecodingParser.PgDecodeSummary summary = PostgresLogicalDecodingParser.decodePgOutputBase64(base64);

        assertEquals("PGOUTPUT", summary.format());
        assertEquals(6, summary.frames().size());
        assertEquals(501L, summary.lastXid());
        assertEquals(3, summary.rowChanges().size());

        PostgresLogicalDecodingParser.UnifiedRowChange ins = summary.rowChanges().get(0);
        assertEquals("INSERT", ins.operationType());
        assertEquals(101L, ins.afterRow().get("id"));
        assertEquals(new BigDecimal("88.50"), ins.afterRow().get("amount"));
        assertEquals(Boolean.TRUE, ins.afterRow().get("active"));

        PostgresLogicalDecodingParser.UnifiedRowChange upd = summary.rowChanges().get(1);
        assertEquals("UPDATE", upd.operationType());
        assertEquals("CREATED", upd.beforeRow().get("status"));
        assertEquals("PAID", upd.afterRow().get("status"));
        assertEquals("big_toast_memo", upd.afterRow().get("memo"));

        PostgresLogicalDecodingParser.UnifiedRowChange del = summary.rowChanges().get(2);
        assertEquals("DELETE", del.operationType());
        assertEquals(101L, del.beforeRow().get("id"));
    }

    @Test
    void t19_pgOutputBinaryDecoderKeyOnlyDeleteAndCorruptFrameRejection() {
        int relId = 20001;
        List<PostgresLogicalDecodingParser.PgColumnMeta> cols = List.of(
                new PostgresLogicalDecodingParser.PgColumnMeta("id", PostgresLogicalDecodingParser.OID_INT8, -1, true),
                new PostgresLogicalDecodingParser.PgColumnMeta("email", PostgresLogicalDecodingParser.OID_VARCHAR, -1, false)
        );
        byte[] framed = PostgresLogicalDecodingParser.encodeLengthPrefixedFrames(List.of(
                buildPgRelation(relId, "public", "members", 'd', cols),
                buildPgDelete(relId, 'K', Arrays.asList("77", null))
        ));
        PostgresLogicalDecodingParser.PgDecodeSummary decoded = PostgresLogicalDecodingParser.decodePgOutputStream(framed);
        assertEquals(1, decoded.rowChanges().size());
        PostgresLogicalDecodingParser.UnifiedRowChange del = decoded.rowChanges().get(0);
        assertTrue(del.partialDeleteKeyOnly());
        assertEquals(Map.of("id", 77L), del.beforeRow());

        PostgresLogicalDecodingParser.FlashbackUndoResult undo =
                PostgresLogicalDecodingParser.generateFlashbackUndoSql(decoded.rowChanges(), "postgresql", Collections.emptyList());
        assertFalse(undo.warnings().isEmpty());

        assertThrows(BusinessException.class,
                () -> PostgresLogicalDecodingParser.decodePgOutputMessages(List.of(new byte[]{'Z', 1, 2})));
        assertThrows(BusinessException.class,
                () -> PostgresLogicalDecodingParser.decodePgOutputStream(new byte[]{0, 0, 0, 50, 'B', 1, 2}));
    }

    @Test
    void t20_wal2JsonV1AndV2NdjsonDecoding() {
        String v1Json = """
                {
                  "xid": 901,
                  "nextlsn": "0/16B3748",
                  "change": [
                    {
                      "kind": "insert",
                      "schema": "public",
                      "table": "wallets",
                      "columnnames": ["id", "owner", "balance"],
                      "columntypes": ["bigint", "varchar", "numeric"],
                      "columnvalues": [10, "alice", 500.25]
                    },
                    {
                      "kind": "update",
                      "schema": "public",
                      "table": "wallets",
                      "columnnames": ["id", "owner", "balance"],
                      "columntypes": ["bigint", "varchar", "numeric"],
                      "columnvalues": [10, "alice", 300.25],
                      "oldkeys": {
                        "keynames": ["id", "balance"],
                        "keytypes": ["bigint", "numeric"],
                        "keyvalues": [10, 500.25]
                      }
                    }
                  ]
                }
                """;
        PostgresLogicalDecodingParser.PgDecodeSummary v1 = PostgresLogicalDecodingParser.decodeWal2Json(v1Json);
        assertEquals("WAL2JSON_V1", v1.format());
        assertEquals(2, v1.rowChanges().size());
        assertEquals(901L, v1.lastXid());

        String v2Ndjson = """
                {"action":"B","xid":902,"lsn":"0/16B3800"}
                {"action":"D","schema":"public","table":"wallets","identity":[{"name":"id","type":"bigint","value":10},{"name":"owner","type":"varchar","value":"alice"}]}
                {"action":"C","xid":902,"lsn":"0/16B3850"}
                """;
        PostgresLogicalDecodingParser.PgDecodeSummary v2 = PostgresLogicalDecodingParser.decodeWal2Json(v2Ndjson);
        assertEquals("WAL2JSON_V2", v2.format());
        assertEquals(1, v2.rowChanges().size());
        assertEquals("DELETE", v2.rowChanges().get(0).operationType());
    }

    @Test
    void t21_unifiedFlashbackUndoLifoCompensatingSqlForPgAndMysql() {
        LinkedHashMap<String, Object> rowV1 = new LinkedHashMap<>();
        rowV1.put("id", 5L);
        rowV1.put("name", "Init");
        rowV1.put("amt", 100L);

        LinkedHashMap<String, Object> rowV2 = new LinkedHashMap<>();
        rowV2.put("id", 5L);
        rowV2.put("name", "O'Reilly");
        rowV2.put("amt", 200L);

        List<PostgresLogicalDecodingParser.UnifiedRowChange> pgEvents = List.of(
                new PostgresLogicalDecodingParser.UnifiedRowChange("PGOUTPUT", "INSERT", "public", "accounts",
                        List.of("id"), new LinkedHashMap<>(), rowV1, false, "0/10", 1L),
                new PostgresLogicalDecodingParser.UnifiedRowChange("PGOUTPUT", "UPDATE", "public", "accounts",
                        List.of("id"), rowV1, rowV2, false, "0/20", 1L),
                new PostgresLogicalDecodingParser.UnifiedRowChange("PGOUTPUT", "DELETE", "public", "accounts",
                        List.of("id"), rowV2, new LinkedHashMap<>(), false, "0/30", 1L)
        );

        PostgresLogicalDecodingParser.FlashbackUndoResult pgUndo =
                PostgresLogicalDecodingParser.generateFlashbackUndoSql(pgEvents, "postgresql", List.of("id"));
        assertEquals(3, pgUndo.statements().size());
        assertEquals(1, pgUndo.insertUndoCount());
        assertEquals(1, pgUndo.updateUndoCount());
        assertEquals(1, pgUndo.deleteUndoCount());

        assertTrue(pgUndo.statements().get(0).startsWith("INSERT INTO \"public\".\"accounts\""));
        assertTrue(pgUndo.statements().get(0).contains("'O''Reilly'"));
        assertTrue(pgUndo.statements().get(1).startsWith("UPDATE \"public\".\"accounts\" SET \"name\" = 'Init', \"amt\" = 100 WHERE \"id\" = 5 AND \"name\" = 'O''Reilly' AND \"amt\" = 200;"));
        assertEquals("DELETE FROM \"public\".\"accounts\" WHERE \"id\" = 5;", pgUndo.statements().get(2));

        List<MysqlBinaryLogPacketDecoder.DecodedRowChange> mysqlRows = List.of(
                new MysqlBinaryLogPacketDecoder.DecodedRowChange("UPDATE", "shop", "accounts", 1L, 1000L, 2048L, rowV1, rowV2)
        );
        PostgresLogicalDecodingParser.FlashbackUndoResult mysqlUndo =
                PostgresLogicalDecodingParser.generateFlashbackUndoSqlFromMysql(mysqlRows, "shop", "accounts", List.of("id"));
        assertEquals(1, mysqlUndo.statements().size());
        assertTrue(mysqlUndo.statements().get(0).startsWith("UPDATE `shop`.`accounts` SET `name` = 'Init'"));
    }

    @Test
    void t22_flashbackUndoExecutableRoundtripOnMiniDatabase() throws Exception {
        MiniSqlEngine db = new MiniSqlEngine();
        db.execute("CREATE TABLE accounts (id BIGINT PRIMARY KEY, holder VARCHAR(64), balance BIGINT)");
        db.execute("INSERT INTO accounts VALUES (1, 'Zhang', 1000), (2, 'Li', 2000)");

        db.execute("INSERT INTO accounts VALUES (3, 'Ghost', 999)");
        db.execute("UPDATE accounts SET balance = 0 WHERE id = 1");
        db.execute("DELETE FROM accounts WHERE id = 2");

        String wal2json = """
                {"action":"I","schema":"public","table":"accounts","pk":[{"name":"id","type":"bigint"}],"columns":[{"name":"id","value":3},{"name":"holder","value":"Ghost"},{"name":"balance","value":999}]}
                {"action":"U","schema":"public","table":"accounts","pk":[{"name":"id","type":"bigint"}],"identity":[{"name":"id","value":1},{"name":"holder","value":"Zhang"},{"name":"balance","value":1000}],"columns":[{"name":"id","value":1},{"name":"holder","value":"Zhang"},{"name":"balance","value":0}]}
                {"action":"D","schema":"public","table":"accounts","pk":[{"name":"id","type":"bigint"}],"columns":[{"name":"id","value":2},{"name":"holder","value":"Li"},{"name":"balance","value":2000}]}
                """;
        PostgresLogicalDecodingParser.PgDecodeSummary decoded = PostgresLogicalDecodingParser.decodeWal2Json(wal2json);
        PostgresLogicalDecodingParser.FlashbackUndoResult undo =
                PostgresLogicalDecodingParser.generateFlashbackUndoSql(decoded.rowChanges(), "postgresql", List.of("id"));
        assertEquals(3, undo.statements().size());

        for (String undoStmt : undo.statements()) {
            db.execute(undoStmt);
        }

        List<Map<String, Object>> rows = db.queryRows("SELECT id, holder, balance FROM accounts ORDER BY id ASC");
        assertEquals(2, rows.size());
        assertEquals(1L, ((Number) rows.get(0).get("id")).longValue());
        assertEquals("Zhang", rows.get(0).get("holder"));
        assertEquals(1000L, ((Number) rows.get(0).get("balance")).longValue());
        assertEquals(2L, ((Number) rows.get(1).get("id")).longValue());
        assertEquals("Li", rows.get(1).get("holder"));
        assertEquals(2000L, ((Number) rows.get(1).get("balance")).longValue());
    }

    // =========================================================================
    // 6. UltimatePlatformService PG Logical CDC Stream & Controller Overloads
    // =========================================================================

    @Test
    void t23_ultimatePlatformServicePgLogicalCdcStreamAndFlashbackIntegration() throws Exception {
        CdcReplicationPipelineMapper cdcMapper = mock(CdcReplicationPipelineMapper.class);
        UltimatePlatformService ups = new UltimatePlatformService(
                cdcMapper, mock(SchemaMigrationLedgerMapper.class), mock(WorkloadReplayJobMapper.class),
                mock(DbSandboxBranchMapper.class), mock(OpsActionCardMapper.class),
                mock(ScheduledReportSubscriptionMapper.class), mock(SqlNotebookDocMapper.class),
                dbInstanceService, mock(DbInstanceMapper.class), targetDataSourceManager,
                null, dataMaskingRuleService, maskingEngine, sensitiveRowBudgetService,
                null, null, null, null, null, null, objectMapper);
        ups.setPostgresLogicalDecodingParser(pgLogicalParser);

        MiniSqlEngine srcDb = registerMiniDbInstance(501L, "cdc_pg_src");
        MiniSqlEngine tgtDb = registerMiniDbInstance(502L, "cdc_pg_tgt");

        srcDb.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        srcDb.execute("INSERT INTO items VALUES (1, 'Keyboard')");

        tgtDb.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, name VARCHAR(64))");
        tgtDb.execute("INSERT INTO items VALUES (1, 'Keyboard'), (99, 'StaleToBeDeleted')");

        CdcReplicationPipeline pipe = CdcReplicationPipeline.builder()
                .id(77L).tenantId("1").pipelineName("PG-Logical-CDC")
                .sourceInstanceId(501L).sourceDbName("public")
                .targetInstanceId(502L).targetDbName("public")
                .tableFilter("items").syncMode("INCREMENTAL_ONLY")
                .checkpointPos("pg-wal:0/1000").antiLoopTag("pacer_cdc_v17").status("RUNNING").build();
        when(cdcMapper.selectById(77L)).thenReturn(pipe);

        int relId = 30001;
        List<PostgresLogicalDecodingParser.PgColumnMeta> cols = List.of(
                new PostgresLogicalDecodingParser.PgColumnMeta("id", PostgresLogicalDecodingParser.OID_INT8, -1, true),
                new PostgresLogicalDecodingParser.PgColumnMeta("name", PostgresLogicalDecodingParser.OID_VARCHAR, -1, false)
        );
        String pgoutputB64 = Base64.getEncoder().encodeToString(
                PostgresLogicalDecodingParser.encodeLengthPrefixedFrames(List.of(
                        buildPgRelation(relId, "public", "items", 'f', cols),
                        buildPgInsert(relId, List.of("2", "Monitor")),
                        buildPgDelete(relId, 'O', List.of("99", "StaleToBeDeleted"))
                )));

        List<UltimatePlatformService.LogicalDeleteEvent> delEvents =
                UltimatePlatformService.parseLogicalSlotDeletes(List.of("pgoutput:" + pgoutputB64));
        assertEquals(1, delEvents.size());
        assertEquals(99L, delEvents.get(0).pkValue());

        Map<String, Object> syncRes = ups.runCdcSync(dbaUser, 77L, Map.of("pgoutputBase64", pgoutputB64));
        assertEquals(1L, ((Number) syncRes.get("deletedRowsSynced")).longValue());

        List<Map<String, Object>> tgtRows = tgtDb.queryRows("SELECT id, name FROM items ORDER BY id ASC");
        assertEquals(2, tgtRows.size());
        assertEquals(1L, ((Number) tgtRows.get(0).get("id")).longValue());
        assertEquals(2L, ((Number) tgtRows.get(1).get("id")).longValue());
        assertEquals("Monitor", tgtRows.get(1).get("name"));

        Map<String, Object> fbRes = ups.decodePgLogicalAndGenerateFlashbackUndo(
                dbaUser, Map.of("payloadBase64", pgoutputB64, "generateUndo", true));
        assertEquals("PGOUTPUT", fbRes.get("format"));
        assertTrue(String.valueOf(fbRes.get("undoScript")).contains("DELETE FROM"));
    }

    @Test
    void t24_controllerMapOverloadsAndUnauthenticatedGuardChecks() throws Exception {
        MiniSqlEngine db = registerMiniDbInstance(601L, "map_overload_db");
        db.execute("CREATE TABLE t_log_0 (id BIGINT PRIMARY KEY, msg VARCHAR(64))");
        db.execute("INSERT INTO t_log_0 VALUES (1, 'ok')");

        assertEquals("A0220", assertThrows(BusinessException.class, () -> shardService.listShardGroups(null)).getCode());
        assertEquals("A0220", assertThrows(BusinessException.class, () -> ashIndexService.getAshTimeline(null, 601L, 15)).getCode());
        assertEquals("A0220", assertThrows(BusinessException.class, () -> bloatAdvisorService.analyzeForecastAndRedundantIndexes(null, Map.of())).getCode());
        assertEquals("A0220", assertThrows(BusinessException.class, () -> pgLogicalParser.decodeLogicalPayload(null, Map.of())).getCode());

        Map<String, Object> grp = shardService.saveShardGroup(dbaUser, Map.of(
                "groupCode", "logs_grp",
                "title", "日志分片",
                "logicalTablePattern", "t_log",
                "shards", List.of(Map.of("shardId", "s0", "instanceId", 601L, "dbName", "public", "physicalTablePattern", "t_log_0"))
        ));
        Long gid = ((Number) grp.get("id")).longValue();
        Map<String, Object> qRes = shardService.executeBroadcastQuery(dbaUser, gid, Map.of("sql", "SELECT id, msg FROM t_log"));
        assertEquals(1, qRes.get("totalRows"));

        Map<String, Object> ashRes = ashIndexService.captureAshSample(dbaUser, Map.of("instanceId", 601L, "dbName", "public"));
        assertEquals(601L, ashRes.get("instanceId"));

        Map<String, Object> undoRes = pgLogicalParser.generateUnifiedFlashbackUndo(dbaUser, Map.of(
                "dialect", "mysql",
                "dbName", "shop",
                "tableName", "t_log",
                "primaryKeyColumns", List.of("id"),
                "changes", List.of(Map.of(
                        "operationType", "INSERT",
                        "afterRow", Map.of("id", 10L, "msg", "hello")
                ))
        ));
        assertTrue(String.valueOf(undoRes.get("undoScript")).contains("DELETE FROM `shop`.`t_log` WHERE `id` = 10;"));
    }

    // =========================================================================
    // 内置零外部驱动内存 JDBC 测试数据库（支持 Druid AST SELECT/聚合/GROUP/ORDER/LIMIT + DDL/DML/MetaData）
    // =========================================================================

    private static final class MiniSqlEngine {
        private static final Pattern ALTER_ADD_COL = Pattern.compile(
                "(?i)ALTER\\s+TABLE\\s+(?:[`\"]?[A-Za-z0-9_$]+[`\"]?\\.)?[`\"]?([A-Za-z0-9_$]+)[`\"]?\\s+ADD\\s+(?:COLUMN\\s+)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");

        private static final class TableData {
            final String name;
            final List<String> columns = new ArrayList<>();
            final List<String> pkColumns = new ArrayList<>();
            final List<Map<String, Object>> rows = new ArrayList<>();

            TableData(String name) {
                this.name = name;
            }
        }

        private final Map<String, TableData> tables = new ConcurrentHashMap<>();

        boolean hasColumn(String table, String col) {
            TableData t = tables.get(table.toLowerCase(Locale.ROOT));
            if (t == null) return false;
            return t.columns.stream().anyMatch(c -> c.equalsIgnoreCase(col));
        }

        synchronized int execute(String rawSql) throws SQLException {
            return executeWithParams(rawSql, Collections.emptyList());
        }

        synchronized int executeWithParams(String rawSql, List<Object> params) throws SQLException {
            String sql = stripLeadingComments(rawSql).trim();
            while (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1).trim();
            String upper = sql.toUpperCase(Locale.ROOT);

            if (upper.startsWith("ALTER TABLE")) {
                Matcher m = ALTER_ADD_COL.matcher(sql);
                if (m.find()) {
                    String tbl = m.group(1).toLowerCase(Locale.ROOT);
                    String col = m.group(2);
                    TableData td = requireTable(tbl);
                    if (td.columns.stream().anyMatch(c -> c.equalsIgnoreCase(col))) {
                        throw new SQLException("Duplicate column name '" + col + "'");
                    }
                    td.columns.add(col);
                    return 0;
                }
                return 0;
            }

            List<SQLStatement> stmts;
            String boundSql = bindQuestionMarksAsLiterals(sql, params);
            DbType preferred = boundSql.contains("\"") ? DbType.postgresql : DbType.mysql;
            try {
                stmts = SQLUtils.parseStatements(boundSql, preferred);
            } catch (Exception e) {
                stmts = SQLUtils.parseStatements(boundSql, preferred == DbType.mysql ? DbType.postgresql : DbType.mysql);
            }
            if (stmts.isEmpty()) return 0;
            SQLStatement stmt = stmts.get(0);

            if (stmt instanceof SQLCreateTableStatement ct) {
                String tbl = unq(ct.getTableName());
                TableData td = new TableData(tbl);
                for (SQLTableElement el : ct.getTableElementList()) {
                    if (el instanceof SQLColumnDefinition colDef) {
                        String cn = unq(colDef.getName().getSimpleName());
                        td.columns.add(cn);
                        boolean isPk = colDef.getConstraints() != null && colDef.getConstraints().stream()
                                .anyMatch(c -> c instanceof SQLColumnPrimaryKey);
                        if (isPk) td.pkColumns.add(cn);
                    } else if (el instanceof SQLPrimaryKey pk && pk.getColumns() != null) {
                        for (SQLSelectOrderByItem item : pk.getColumns()) {
                            td.pkColumns.add(unq(item.getExpr().toString()));
                        }
                    }
                }
                tables.put(tbl.toLowerCase(Locale.ROOT), td);
                return 0;
            }

            if (stmt instanceof SQLInsertStatement ins) {
                String tbl = unq(ins.getTableName().getSimpleName());
                TableData td = requireTable(tbl);
                List<String> targetCols = new ArrayList<>();
                if (ins.getColumns() == null || ins.getColumns().isEmpty()) {
                    targetCols.addAll(td.columns);
                } else {
                    for (SQLExpr ce : ins.getColumns()) targetCols.add(unq(ce.toString()));
                }
                int affected = 0;
                for (SQLInsertStatement.ValuesClause vc : ins.getValuesList()) {
                    Map<String, Object> newRow = new LinkedHashMap<>();
                    for (String c : td.columns) newRow.put(c, null);
                    for (int i = 0; i < targetCols.size() && i < vc.getValues().size(); i++) {
                        newRow.put(matchCol(td, targetCols.get(i)), evalLiteral(vc.getValues().get(i)));
                    }
                    // Upsert support (ON DUPLICATE KEY / ON CONFLICT)
                    if (!td.pkColumns.isEmpty()) {
                        String pk = td.pkColumns.get(0);
                        Object pkVal = newRow.get(pk);
                        td.rows.removeIf(existing -> valuesEq(existing.get(pk), pkVal));
                    }
                    td.rows.add(newRow);
                    affected++;
                }
                return affected;
            }

            if (stmt instanceof SQLUpdateStatement upd) {
                String tbl = extractTableName(upd.getTableSource());
                TableData td = requireTable(tbl);
                int affected = 0;
                for (Map<String, Object> r : td.rows) {
                    if (matchesWhere(r, upd.getWhere())) {
                        for (SQLUpdateSetItem item : upd.getItems()) {
                            String col = matchCol(td, unq(item.getColumn().toString()));
                            r.put(col, evalLiteral(item.getValue()));
                        }
                        affected++;
                    }
                }
                return affected;
            }

            if (stmt instanceof SQLDeleteStatement del) {
                String tbl = extractTableName(del.getTableSource());
                TableData td = requireTable(tbl);
                int before = td.rows.size();
                td.rows.removeIf(r -> matchesWhere(r, del.getWhere()));
                return before - td.rows.size();
            }
            return 0;
        }

        synchronized List<Map<String, Object>> queryRows(String sql) throws SQLException {
            return queryWithMeta(sql, Collections.emptyList()).rows;
        }

        private record QueryRes(String tableName, List<String> columns, List<Map<String, Object>> rows) {
        }

        synchronized QueryRes queryWithMeta(String rawSql, List<Object> params) throws SQLException {
            String sql = stripLeadingComments(bindQuestionMarksAsLiterals(rawSql, params)).trim();
            while (sql.endsWith(";")) sql = sql.substring(0, sql.length() - 1).trim();
            String upper = sql.toUpperCase(Locale.ROOT);
            if (upper.startsWith("EXPLAIN")) {
                return new QueryRes("explain", List.of("plan"),
                        List.of(Map.of("plan", "tableScan cost=300.0")));
            }
            if (upper.contains("INFORMATION_SCHEMA.PROCESSLIST") || upper.contains("INFORMATION_SCHEMA.SESSIONS")) {
                return new QueryRes("sessions", List.of("ID", "DB", "COMMAND", "STATE", "INFO"), Collections.emptyList());
            }

            List<SQLStatement> stmts;
            try {
                stmts = SQLUtils.parseStatements(sql, DbType.mysql);
            } catch (Exception e) {
                stmts = SQLUtils.parseStatements(sql, DbType.postgresql);
            }
            SQLSelectStatement selStmt = (SQLSelectStatement) stmts.get(0);
            SQLSelectQueryBlock qb = (SQLSelectQueryBlock) selStmt.getSelect().getQuery();
            String tbl = extractTableName(qb.getFrom());
            TableData td = requireTable(tbl);

            List<Map<String, Object>> filtered = new ArrayList<>();
            for (Map<String, Object> r : td.rows) {
                if (matchesWhere(r, qb.getWhere())) {
                    filtered.add(new LinkedHashMap<>(r));
                }
            }

            boolean hasAgg = qb.getGroupBy() != null || qb.getSelectList().stream()
                    .anyMatch(it -> it.getExpr() instanceof SQLAggregateExpr);

            List<String> outCols = new ArrayList<>();
            List<Map<String, Object>> outRows = new ArrayList<>();

            if (hasAgg) {
                List<String> groupCols = new ArrayList<>();
                if (qb.getGroupBy() != null && qb.getGroupBy().getItems() != null) {
                    for (SQLExpr ge : qb.getGroupBy().getItems()) groupCols.add(stripQualifier(unq(ge.toString())));
                }
                Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
                if (groupCols.isEmpty()) {
                    buckets.put("__ALL__", filtered);
                } else {
                    for (Map<String, Object> r : filtered) {
                        StringBuilder k = new StringBuilder();
                        for (String gc : groupCols) k.append(getIgnoreCase(r, gc)).append('|');
                        buckets.computeIfAbsent(k.toString(), x -> new ArrayList<>()).add(r);
                    }
                }
                for (SQLSelectItem it : qb.getSelectList()) {
                    outCols.add(it.getAlias() != null ? unq(it.getAlias()) : stripQualifier(unq(it.getExpr().toString())));
                }
                for (List<Map<String, Object>> bRows : buckets.values()) {
                    Map<String, Object> aggRow = new LinkedHashMap<>();
                    for (int i = 0; i < qb.getSelectList().size(); i++) {
                        SQLSelectItem it = qb.getSelectList().get(i);
                        String label = outCols.get(i);
                        aggRow.put(label, evalSelectExpr(it.getExpr(), bRows));
                    }
                    outRows.add(aggRow);
                }
            } else {
                boolean star = qb.getSelectList().size() == 1 && "*".equals(qb.getSelectList().get(0).getExpr().toString());
                if (star) {
                    outCols.addAll(td.columns);
                    outRows.addAll(filtered);
                } else {
                    for (SQLSelectItem it : qb.getSelectList()) {
                        outCols.add(it.getAlias() != null ? unq(it.getAlias()) : stripQualifier(unq(it.getExpr().toString())));
                    }
                    for (Map<String, Object> r : filtered) {
                        Map<String, Object> pr = new LinkedHashMap<>();
                        for (int i = 0; i < qb.getSelectList().size(); i++) {
                            SQLExpr expr = qb.getSelectList().get(i).getExpr();
                            pr.put(outCols.get(i), evalRowExpr(expr, r));
                        }
                        outRows.add(pr);
                    }
                }
            }

            SQLOrderBy ob = qb.getOrderBy() != null ? qb.getOrderBy() : selStmt.getSelect().getOrderBy();
            if (ob != null && ob.getItems() != null && !ob.getItems().isEmpty()) {
                SQLSelectOrderByItem item = ob.getItems().get(0);
                String sortCol = stripQualifier(unq(item.getExpr().toString()));
                boolean desc = item.getType() == SQLOrderingSpecification.DESC;
                outRows.sort((a, b) -> {
                    int c = compareObj(getIgnoreCase(a, sortCol), getIgnoreCase(b, sortCol));
                    return desc ? -c : c;
                });
            }

            SQLLimit lim = qb.getLimit();
            if (lim != null && lim.getRowCount() instanceof SQLIntegerExpr rc) {
                int off = lim.getOffset() instanceof SQLIntegerExpr oc ? oc.getNumber().intValue() : 0;
                int cnt = rc.getNumber().intValue();
                int from = Math.min(off, outRows.size());
                int to = Math.min(outRows.size(), from + cnt);
                outRows = new ArrayList<>(outRows.subList(from, to));
            }
            return new QueryRes(td.name, outCols, outRows);
        }

        Connection openMockConnection() throws SQLException {
            Connection conn = mock(Connection.class);
            when(conn.getAutoCommit()).thenReturn(true);

            DatabaseMetaData md = mock(DatabaseMetaData.class);
            when(conn.getMetaData()).thenReturn(md);
            when(md.getTables(any(), any(), anyString(), any())).thenAnswer(inv -> {
                List<Map<String, Object>> tRows = new ArrayList<>();
                for (TableData td : tables.values()) tRows.add(Map.of("TABLE_NAME", td.name));
                return buildMockResultSet("tables", List.of("TABLE_NAME"), tRows);
            });
            when(md.getColumns(any(), any(), anyString(), anyString())).thenAnswer(inv -> {
                String tbl = inv.getArgument(2);
                TableData td = tables.get(tbl.toLowerCase(Locale.ROOT));
                List<Map<String, Object>> cRows = new ArrayList<>();
                if (td != null) {
                    for (String c : td.columns) cRows.add(Map.of("COLUMN_NAME", c));
                }
                return buildMockResultSet("cols", List.of("COLUMN_NAME"), cRows);
            });
            when(md.getPrimaryKeys(any(), any(), anyString())).thenAnswer(inv -> {
                String tbl = inv.getArgument(2);
                TableData td = tables.get(tbl.toLowerCase(Locale.ROOT));
                List<Map<String, Object>> pRows = new ArrayList<>();
                if (td != null) {
                    for (String pk : td.pkColumns) pRows.add(Map.of("COLUMN_NAME", pk));
                }
                return buildMockResultSet("pks", List.of("COLUMN_NAME"), pRows);
            });

            when(conn.createStatement()).thenAnswer(inv -> {
                Statement st = mock(Statement.class);
                when(st.executeQuery(anyString())).thenAnswer(qInv -> {
                    QueryRes qr = queryWithMeta(qInv.getArgument(0), Collections.emptyList());
                    return buildMockResultSet(qr.tableName, qr.columns, qr.rows);
                });
                when(st.executeUpdate(anyString())).thenAnswer(uInv -> execute(uInv.getArgument(0)));
                when(st.execute(anyString())).thenAnswer(eInv -> {
                    execute(eInv.getArgument(0));
                    return false;
                });
                return st;
            });

            when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
                final String sqlTemplate = inv.getArgument(0);
                PreparedStatement ps = mock(PreparedStatement.class);
                final Map<Integer, Object> currentParams = new LinkedHashMap<>();
                final List<List<Object>> batches = new ArrayList<>();

                doAnswer(pInv -> {
                    currentParams.put(pInv.getArgument(0), pInv.getArgument(1));
                    return null;
                }).when(ps).setObject(anyInt(), any());
                doAnswer(pInv -> {
                    currentParams.put(pInv.getArgument(0), pInv.getArgument(1));
                    return null;
                }).when(ps).setString(anyInt(), any());
                doAnswer(pInv -> {
                    currentParams.put(pInv.getArgument(0), pInv.getArgument(1));
                    return null;
                }).when(ps).setLong(anyInt(), anyLong());

                doAnswer(bInv -> {
                    batches.add(orderedParams(currentParams));
                    currentParams.clear();
                    return null;
                }).when(ps).addBatch();

                when(ps.executeBatch()).thenAnswer(ebInv -> {
                    int[] counts = new int[batches.size()];
                    for (int i = 0; i < batches.size(); i++) {
                        counts[i] = executeWithParams(sqlTemplate, batches.get(i));
                    }
                    batches.clear();
                    return counts;
                });
                when(ps.executeQuery()).thenAnswer(eqInv -> {
                    QueryRes qr = queryWithMeta(sqlTemplate, orderedParams(currentParams));
                    return buildMockResultSet(qr.tableName, qr.columns, qr.rows);
                });
                when(ps.executeUpdate()).thenAnswer(euInv -> executeWithParams(sqlTemplate, orderedParams(currentParams)));
                return ps;
            });
            return conn;
        }

        private static List<Object> orderedParams(Map<Integer, Object> map) {
            int max = map.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
            List<Object> list = new ArrayList<>(max);
            for (int i = 1; i <= max; i++) list.add(map.get(i));
            return list;
        }

        private static ResultSet buildMockResultSet(String tableName, List<String> columns, List<Map<String, Object>> rows) throws SQLException {
            ResultSet rs = mock(ResultSet.class);
            ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
            when(rs.getMetaData()).thenReturn(rsmd);
            when(rsmd.getColumnCount()).thenReturn(columns.size());
            when(rsmd.getColumnLabel(anyInt())).thenAnswer(i -> columns.get((int) i.getArgument(0) - 1));
            when(rsmd.getColumnName(anyInt())).thenAnswer(i -> columns.get((int) i.getArgument(0) - 1));
            when(rsmd.getTableName(anyInt())).thenReturn(tableName);
            when(rsmd.getSchemaName(anyInt())).thenReturn("public");

            final int[] cursor = {-1};
            when(rs.next()).thenAnswer(inv -> {
                cursor[0]++;
                return cursor[0] < rows.size();
            });
            when(rs.getObject(anyInt())).thenAnswer(inv -> {
                int colIdx = (int) inv.getArgument(0) - 1;
                return rows.get(cursor[0]).get(columns.get(colIdx));
            });
            when(rs.getObject(anyString())).thenAnswer(inv -> getIgnoreCase(rows.get(cursor[0]), inv.getArgument(0)));
            when(rs.getString(anyInt())).thenAnswer(inv -> {
                Object v = rs.getObject((int) inv.getArgument(0));
                return v == null ? null : String.valueOf(v);
            });
            when(rs.getString(anyString())).thenAnswer(inv -> {
                Object v = getIgnoreCase(rows.get(cursor[0]), inv.getArgument(0));
                return v == null ? null : String.valueOf(v);
            });
            when(rs.getLong(anyInt())).thenAnswer(inv -> {
                Object v = rs.getObject((int) inv.getArgument(0));
                return v instanceof Number n ? n.longValue() : (v == null ? 0L : Long.parseLong(String.valueOf(v)));
            });
            when(rs.getInt(anyInt())).thenAnswer(inv -> (int) rs.getLong((int) inv.getArgument(0)));
            return rs;
        }

        private TableData requireTable(String tbl) throws SQLException {
            TableData td = tables.get(tbl.toLowerCase(Locale.ROOT));
            if (td == null) throw new SQLException("Table not found: " + tbl);
            return td;
        }

        private static String matchCol(TableData td, String col) {
            return td.columns.stream().filter(c -> c.equalsIgnoreCase(col)).findFirst().orElse(col);
        }

        private static String extractTableName(SQLTableSource ts) {
            if (ts instanceof SQLExprTableSource ets) {
                SQLExpr e = ets.getExpr();
                if (e instanceof SQLPropertyExpr pe) return unq(pe.getName());
                return unq(e.toString());
            }
            return unq(ts.toString());
        }

        private static Object evalSelectExpr(SQLExpr expr, List<Map<String, Object>> rows) {
            if (expr instanceof SQLAggregateExpr agg) {
                String fn = agg.getMethodName().toUpperCase(Locale.ROOT);
                boolean distinct = agg.getOption() == SQLAggregateOption.DISTINCT;
                SQLExpr arg = agg.getArguments().isEmpty() ? null : agg.getArguments().get(0);
                if ("COUNT".equals(fn)) {
                    if (arg == null || "*".equals(arg.toString()) || arg instanceof SQLAllColumnExpr || arg instanceof SQLIntegerExpr) {
                        return (long) rows.size();
                    }
                    String col = stripQualifier(unq(arg.toString()));
                    if (distinct) {
                        Set<String> set = new HashSet<>();
                        for (Map<String, Object> r : rows) {
                            Object v = getIgnoreCase(r, col);
                            if (v != null) set.add(String.valueOf(v));
                        }
                        return (long) set.size();
                    }
                    return rows.stream().filter(r -> getIgnoreCase(r, col) != null).count();
                }
                String col = stripQualifier(unq(arg.toString()));
                BigDecimal sum = BigDecimal.ZERO;
                long cnt = 0;
                BigDecimal min = null, max = null;
                for (Map<String, Object> r : rows) {
                    Object v = getIgnoreCase(r, col);
                    if (v != null) {
                        BigDecimal bd = new BigDecimal(String.valueOf(v));
                        sum = sum.add(bd);
                        cnt++;
                        if (min == null || bd.compareTo(min) < 0) min = bd;
                        if (max == null || bd.compareTo(max) > 0) max = bd;
                    }
                }
                return switch (fn) {
                    case "SUM" -> cnt > 0 ? sum : null;
                    case "MIN" -> min;
                    case "MAX" -> max;
                    case "AVG" -> cnt > 0 ? sum.divide(BigDecimal.valueOf(cnt), 4, RoundingMode.HALF_UP) : null;
                    default -> null;
                };
            }
            return rows.isEmpty() ? null : evalRowExpr(expr, rows.get(0));
        }

        private static Object evalRowExpr(SQLExpr expr, Map<String, Object> row) {
            if (expr instanceof SQLIdentifierExpr id) return getIgnoreCase(row, unq(id.getName()));
            if (expr instanceof SQLPropertyExpr pe) return getIgnoreCase(row, unq(pe.getName()));
            return evalLiteral(expr);
        }

        private static boolean matchesWhere(Map<String, Object> row, SQLExpr where) {
            if (where == null) return true;
            if (where instanceof SQLBinaryOpExpr bin) {
                SQLBinaryOperator op = bin.getOperator();
                if (op == SQLBinaryOperator.BooleanAnd) {
                    return matchesWhere(row, bin.getLeft()) && matchesWhere(row, bin.getRight());
                }
                if (op == SQLBinaryOperator.BooleanOr) {
                    return matchesWhere(row, bin.getLeft()) || matchesWhere(row, bin.getRight());
                }
                Object lv = evalRowExpr(bin.getLeft(), row);
                Object rv = evalRowExpr(bin.getRight(), row);
                return switch (op) {
                    case Equality, Is -> valuesEq(lv, rv);
                    case NotEqual, LessThanOrGreater -> !valuesEq(lv, rv);
                    case GreaterThan -> compareObj(lv, rv) > 0;
                    case GreaterThanOrEqual -> compareObj(lv, rv) >= 0;
                    case LessThan -> compareObj(lv, rv) < 0;
                    case LessThanOrEqual -> compareObj(lv, rv) <= 0;
                    default -> true;
                };
            }
            return true;
        }

        private static Object evalLiteral(SQLExpr expr) {
            if (expr == null || expr instanceof SQLNullExpr) return null;
            if (expr instanceof SQLCharExpr ce) return ce.getText();
            if (expr instanceof SQLIntegerExpr ie) return ie.getNumber().longValue();
            if (expr instanceof SQLNumberExpr ne) return new BigDecimal(ne.getNumber().toString());
            if (expr instanceof SQLBooleanExpr be) return be.getBooleanValue();
            return unq(expr.toString());
        }

        private static String bindQuestionMarksAsLiterals(String sql, List<Object> params) {
            if (params == null || params.isEmpty()) return sql;
            StringBuilder sb = new StringBuilder();
            int pIdx = 0;
            boolean inQuote = false;
            for (int i = 0; i < sql.length(); i++) {
                char c = sql.charAt(i);
                if (c == '\'') inQuote = !inQuote;
                if (!inQuote && c == '?' && pIdx < params.size()) {
                    Object v = params.get(pIdx++);
                    if (v == null) sb.append("NULL");
                    else if (v instanceof Number || v instanceof Boolean) sb.append(v);
                    else sb.append('\'').append(String.valueOf(v).replace("'", "''")).append('\'');
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private static String stripLeadingComments(String sql) {
            String s = sql.trim();
            while (s.startsWith("/*")) {
                int end = s.indexOf("*/");
                if (end < 0) break;
                s = s.substring(end + 2).trim();
            }
            return s;
        }

        private static boolean valuesEq(Object a, Object b) {
            if (a == null && b == null) return true;
            if (a == null || b == null) return false;
            if (a instanceof Number && b instanceof Number) {
                return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
            }
            return String.valueOf(a).equals(String.valueOf(b));
        }

        private static int compareObj(Object a, Object b) {
            if (a == b) return 0;
            if (a == null) return -1;
            if (b == null) return 1;
            try {
                return new BigDecimal(String.valueOf(a)).compareTo(new BigDecimal(String.valueOf(b)));
            } catch (Exception e) {
                return String.valueOf(a).compareTo(String.valueOf(b));
            }
        }

        private static Object getIgnoreCase(Map<String, Object> row, String col) {
            if (row.containsKey(col)) return row.get(col);
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(col)) return e.getValue();
            }
            return null;
        }

        private static String stripQualifier(String s) {
            int dot = s.lastIndexOf('.');
            return dot >= 0 ? unq(s.substring(dot + 1)) : unq(s);
        }

        private static String unq(String s) {
            String t = s == null ? "" : s.trim();
            if (t.length() >= 2 && ((t.startsWith("`") && t.endsWith("`")) || (t.startsWith("\"") && t.endsWith("\"")))) {
                return t.substring(1, t.length() - 1);
            }
            return t;
        }
    }
}
