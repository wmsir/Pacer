package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DataArchiveJobLogMapper;
import com.wmdb.mapper.DataArchivePolicyMapper;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DataArchiveJobLog;
import com.wmdb.model.DataArchivePolicy;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P5 数据归档生命周期引擎与智能基数索引建议综合单元测试：
 * 1. 标识符白名单与过滤谓词防 SQL 注入校验（拒绝分号、注释、DML/DDL、UNION、INTO OUTFILE、子查询、SLEEP）；
 * 2. 无侵入 Dry-Run 预演估算；
 * 3. ARCHIVE_DB 微批有序归档 + INSERT IGNORE 幂等写入 + SHA-256 摘要回读校验 + 仅校验通过后清理源表；
 * 4. 校验失败阻断源表清理（零数据丢失）与 COLD_FILE 流式 NDJSON 归档；
 * 5. 活跃锁等待熔断器（短暂锁峰退避恢复 vs 持续锁风暴安全熔断）；
 * 6. 智能基数索引建议引擎（最左前缀排序、JOIN 多表、冗余前缀检测、静态 AST 降级）与 V13 迁移脚本双库兼容性校验。
 */
class DataArchivingAndIndexAdvisorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. 标识符与过滤条件防注入安全校验
    // =========================================================================

    @Test
    void rejectsMaliciousIdentifiersAndSqlInjectionFilters() {
        // 合法标识符通过
        assertEquals("orders_2025", DataArchivingService.validateIdentifier("orders_2025", "源表名"));
        assertEquals("pk$id_1", DataArchivingService.validateIdentifier("pk$id_1", "主键列"));

        // 非法标识符全部拦截
        List<String> badIdentifiers = List.of(
                "",
                "   ",
                "orders; DROP TABLE users",
                "orders -- comment",
                "../etc/passwd",
                "orders`",
                "db.orders",
                "orders union select"
        );
        for (String bad : badIdentifiers) {
            assertThrows(BusinessException.class,
                    () -> DataArchivingService.validateIdentifier(bad, "表名"),
                    "Expected identifier rejection for: " + bad);
        }

        // 合法过滤谓词通过
        assertEquals("created_at < '2025-01-01' AND status = 'CLOSED'",
                DataArchivingService.validateFilterCondition("created_at < '2025-01-01' AND status = 'CLOSED'", "mysql"));
        assertEquals("updated_at <= '2025-06-30 23:59:59' AND deleted_flag IN (1, 2)",
                DataArchivingService.validateFilterCondition("updated_at <= '2025-06-30 23:59:59' AND deleted_flag IN (1, 2)", "mysql"));

        // 恶意过滤条件全部拒绝
        List<String> maliciousFilters = List.of(
                "1=1; DROP TABLE orders",
                "status = 'CLOSED' -- bypass",
                "status = 'CLOSED' /* block comment */",
                "status = 'CLOSED' UNION SELECT 1,2,3 FROM mysql.user",
                "status = 'CLOSED' INTO OUTFILE '/tmp/dump.txt'",
                "DELETE FROM orders WHERE id > 0",
                "UPDATE orders SET status = 'X'",
                "id IN (SELECT id FROM sys_user)",
                "EXISTS (SELECT 1 FROM sys_user)",
                "SLEEP(10) = 0",
                "status = 'CLOSED' # hash comment"
        );
        for (String badFilter : maliciousFilters) {
            assertThrows(BusinessException.class,
                    () -> DataArchivingService.validateFilterCondition(badFilter, "mysql"),
                    "Expected SQL injection filter rejection for: " + badFilter);
        }
    }

    // =========================================================================
    // 2. Dry-Run 预演估算测试
    // =========================================================================

    @Test
    void dryRunEstimatesMatchedRowsPkRangeAndBatchCountWithoutModifyingData() throws Exception {
        DataArchivePolicyMapper policyMapper = mock(DataArchivePolicyMapper.class);
        DataArchiveJobLogMapper jobLogMapper = mock(DataArchiveJobLogMapper.class);
        DbInstanceService dbInstanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);

        SysUser user = SysUser.builder().id(1L).tenantId("1").username("dba_wang").role("DBA").build();
        DbInstance srcInst = buildInstance(10L, "prod-orders", "mysql", "jdbc:mysql://10.0.0.10:3306/shop");
        DataArchivePolicy policy = buildPolicy(100L, 10L, 11L, DataArchivingService.TARGET_MODE_ARCHIVE_DB, 250, true);

        when(policyMapper.selectById(100L)).thenReturn(policy);
        when(dbInstanceService.requireInstanceAccess(10L, user)).thenReturn(srcInst);
        when(dbInstanceService.resolvePassword(srcInst)).thenReturn("secret");

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        ResultSet rs = mock(ResultSet.class);
        when(conn.prepareStatement(contains("SELECT COUNT(*), MIN("))).thenReturn(ps);
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.next()).thenReturn(true);
        when(rs.getLong(1)).thenReturn(620L);
        when(rs.getObject(2)).thenReturn(1001L);
        when(rs.getObject(3)).thenReturn(1620L);
        when(dsManager.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

        DataArchivingService service = new DataArchivingService(
                policyMapper, jobLogMapper, dbInstanceService, dsManager, objectMapper);
        Map<String, Object> res = service.dryRunPolicy(user, 100L);

        assertEquals(Boolean.TRUE, res.get("dryRun"));
        assertEquals(620L, res.get("matchedRows"));
        assertEquals(1001L, res.get("minPk"));
        assertEquals(1620L, res.get("maxPk"));
        assertEquals(3L, res.get("estimatedBatches")); // ceil(620 / 250) = 3
        assertEquals(DataArchivingService.STATUS_DRY_RUN_OK, res.get("status"));
        verify(jobLogMapper, times(1)).insert(any(DataArchiveJobLog.class));
        verify(policyMapper, times(1)).updateById(policy);
    }

    // =========================================================================
    // 3. ARCHIVE_DB 分批归档 + SHA-256 校验 + 源表清理（及校验失败零数据丢失保护）
    // =========================================================================

    @Test
    void executeArchiveDbChunksVerifiesChecksumAndPurgesSourceOnlyAfterVerification() throws Exception {
        DataArchivePolicyMapper policyMapper = mock(DataArchivePolicyMapper.class);
        DataArchiveJobLogMapper jobLogMapper = mock(DataArchiveJobLogMapper.class);
        DbInstanceService dbInstanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);

        SysUser user = SysUser.builder().id(1L).tenantId("1").username("dba_li").role("DBA").build();
        DbInstance srcInst = buildInstance(10L, "prod-orders", "mysql", "jdbc:mysql://10.0.0.10:3306/shop");
        DbInstance tgtInst = buildInstance(11L, "archive-orders", "mysql", "jdbc:mysql://10.0.0.11:3306/shop_archive");

        // 250 行源数据，batchSize=100 -> 恰好拆成 3 个微批 (100 + 100 + 50)
        DataArchivePolicy policy = buildPolicy(201L, 10L, 11L, DataArchivingService.TARGET_MODE_ARCHIVE_DB, 100, true);
        when(policyMapper.selectById(201L)).thenReturn(policy);
        when(dbInstanceService.requireInstanceAccess(10L, user)).thenReturn(srcInst);
        when(dbInstanceService.requireInstanceAccess(11L, user)).thenReturn(tgtInst);
        when(dbInstanceService.resolvePassword(any())).thenReturn("secret");

        NavigableMap<Long, LinkedHashMap<String, Object>> sourceStore = createSampleRows(250);
        NavigableMap<Long, LinkedHashMap<String, Object>> targetStore = new TreeMap<>();
        AtomicBoolean corruptTargetReadback = new AtomicBoolean(false);

        Connection srcConn = buildFakeSourceConnection(sourceStore);
        Connection tgtConn = buildFakeTargetConnection(targetStore, corruptTargetReadback);

        when(dsManager.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(srcConn);
        when(dsManager.getConnection(eq(tgtInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(tgtConn);

        List<Long> sleepCalls = new ArrayList<>();
        DataArchivingService service = new DataArchivingService(
                policyMapper, jobLogMapper, dbInstanceService, dsManager, objectMapper);
        service.setActiveLockProbe((c, t) -> 0);
        service.setBatchSleeper(sleepCalls::add);

        Map<String, Object> res = service.executePolicy(user, 201L);

        assertEquals(DataArchivingService.STATUS_SUCCESS, res.get("status"));
        assertEquals(3, res.get("batches"));
        assertEquals(250L, res.get("matchedRows"));
        assertEquals(250L, res.get("archivedRows"));
        assertEquals(250L, res.get("purgedRows"));
        assertEquals(Boolean.TRUE, res.get("checksumVerified"));
        assertEquals(0, sourceStore.size(), "Source table must be purged after checksum verification");
        assertEquals(250, targetStore.size(), "Archive DB must hold all 250 verified rows");
        assertEquals(2, sleepCalls.size(), "Throttle sleep should fire between the 3 batches (2 gaps)");

        // 场景 B：模拟目标库回读篡改/校验失败 -> 严禁清理源表（零数据丢失）
        NavigableMap<Long, LinkedHashMap<String, Object>> sourceStore2 = createSampleRows(120);
        NavigableMap<Long, LinkedHashMap<String, Object>> targetStore2 = new TreeMap<>();
        corruptTargetReadback.set(true);

        Connection srcConn2 = buildFakeSourceConnection(sourceStore2);
        Connection tgtConn2 = buildFakeTargetConnection(targetStore2, corruptTargetReadback);
        when(dsManager.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(srcConn2);
        when(dsManager.getConnection(eq(tgtInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(tgtConn2);

        Map<String, Object> failedRes = service.executePolicy(user, 201L);
        assertEquals(DataArchivingService.STATUS_FAILED, failedRes.get("status"));
        assertEquals(Boolean.FALSE, failedRes.get("checksumVerified"));
        assertEquals(0L, failedRes.get("purgedRows"), "Source rows MUST NOT be deleted when checksum fails");
        assertEquals(120, sourceStore2.size(), "All source rows must remain intact on checksum failure");
    }

    // =========================================================================
    // 4. COLD_FILE 流式冷归档与锁等待熔断器测试
    // =========================================================================

    @Test
    void executeColdFileAndLockCircuitBreakerThrottleAndAbortSafely(@TempDir Path tempDir) throws Exception {
        DataArchivePolicyMapper policyMapper = mock(DataArchivePolicyMapper.class);
        DataArchiveJobLogMapper jobLogMapper = mock(DataArchiveJobLogMapper.class);
        DbInstanceService dbInstanceService = mock(DbInstanceService.class);
        TargetDataSourceManager dsManager = mock(TargetDataSourceManager.class);

        SysUser user = SysUser.builder().id(2L).tenantId("1").username("sre_zhao").role("DBA").build();
        DbInstance srcInst = buildInstance(20L, "prod-logs", "mysql", "jdbc:mysql://10.0.0.20:3306/logs");
        DataArchivePolicy coldPolicy = buildPolicy(301L, 20L, null, DataArchivingService.TARGET_MODE_COLD_FILE, 100, true);
        coldPolicy.setMaxActiveLocks(3);

        when(policyMapper.selectById(301L)).thenReturn(coldPolicy);
        when(dbInstanceService.requireInstanceAccess(20L, user)).thenReturn(srcInst);
        when(dbInstanceService.resolvePassword(srcInst)).thenReturn("secret");

        // 场景 A：首批次遇到短暂锁峰（activeLocks=6 > maxActiveLocks=3），暂停退避 2 次后恢复，完整冷归档 150 行
        NavigableMap<Long, LinkedHashMap<String, Object>> sourceRows = createSampleRows(150);
        Connection coldSrcConn = buildFakeSourceConnection(sourceRows);
        when(dsManager.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(coldSrcConn);

        AtomicInteger lockProbeCalls = new AtomicInteger(0);
        DataArchivingService service = new DataArchivingService(
                policyMapper, jobLogMapper, dbInstanceService, dsManager, objectMapper);
        service.setColdArchiveDir(tempDir.toString());
        service.setBatchSleeper(ms -> {});
        service.setActiveLockProbe((conn, dbType) -> lockProbeCalls.incrementAndGet() <= 2 ? 6 : 1);

        Map<String, Object> coldRes = service.executePolicy(user, 301L);
        assertEquals(DataArchivingService.STATUS_SUCCESS, coldRes.get("status"));
        assertEquals(150L, coldRes.get("archivedRows"));
        assertEquals(150L, coldRes.get("purgedRows"));
        assertEquals(2, coldRes.get("throttledPauses"), "Should record 2 lock-throttle pauses before recovering");
        assertEquals(Boolean.TRUE, coldRes.get("checksumVerified"));
        assertNotNull(coldRes.get("coldFilePath"));
        assertNotNull(coldRes.get("sha256"));
        Path coldFile = Path.of(String.valueOf(coldRes.get("coldFilePath")));
        assertTrue(Files.exists(coldFile));
        assertTrue(coldFile.toAbsolutePath().normalize().startsWith(tempDir.toAbsolutePath().normalize()));
        List<String> ndjsonLines = Files.readAllLines(coldFile, StandardCharsets.UTF_8);
        assertEquals(150, ndjsonLines.size(), "NDJSON file must contain all 150 archived rows");
        assertEquals(0, sourceRows.size());

        // 场景 B：持续锁风暴（activeLocks 始终为 12 > maxActiveLocks=3）-> 退避耗尽安全熔断，零数据丢失
        NavigableMap<Long, LinkedHashMap<String, Object>> protectedRows = createSampleRows(120);
        Connection protectedSrcConn = buildFakeSourceConnection(protectedRows);
        when(dsManager.getConnection(eq(srcInst), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(protectedSrcConn);
        service.setMaxLockPauseRetries(3);
        service.setActiveLockProbe((conn, dbType) -> 12);

        Map<String, Object> brokenRes = service.executePolicy(user, 301L);
        assertEquals(DataArchivingService.STATUS_CIRCUIT_BROKEN, brokenRes.get("status"));
        assertEquals(3, brokenRes.get("throttledPauses"));
        assertEquals(0L, brokenRes.get("archivedRows"));
        assertEquals(0L, brokenRes.get("purgedRows"));
        assertEquals(120, protectedRows.size(), "Circuit-breaker abort must never lose source data");
    }

    // =========================================================================
    // 5. 智能基数索引建议引擎测试（最左前缀 + 基数排序 + 冗余前缀检测 + 静态降级）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void indexAdvisorOrdersByCardinalityDetectsRedundantPrefixesAndSupportsStaticFallback() throws Exception {
        // 1. 带实时基数与既有索引元数据：status 基数仅 4，user_id 基数 500,000，created_at 为范围过滤列
        String slowSql = "SELECT id, order_no, amount FROM orders "
                + "WHERE status = 'PAID' AND user_id = 88421 AND created_at >= '2026-01-01' "
                + "ORDER BY created_at DESC LIMIT 50";

        SlowQueryService.TableSchemaMetadata ordersMeta = SlowQueryService.TableSchemaMetadata.builder()
                .tableName("orders")
                .tableRows(2_400_000L)
                .columns(Set.of("id", "order_no", "user_id", "status", "amount", "created_at"))
                .columnCardinalities(Map.of(
                        "id", 2_400_000L,
                        "user_id", 500_000L,
                        "status", 4L,
                        "created_at", 1_800_000L
                ))
                .existingIndexes(List.of(
                        SlowQueryService.ExistingIndexMeta.builder()
                                .indexName("PRIMARY").unique(true).columns(List.of("id")).build(),
                        SlowQueryService.ExistingIndexMeta.builder()
                                .indexName("idx_user_id").unique(false).columns(List.of("user_id")).build(),
                        SlowQueryService.ExistingIndexMeta.builder()
                                .indexName("idx_user_status").unique(false).columns(List.of("user_id", "status")).build()
                ))
                .build();

        Map<String, Object> report = SlowQueryService.analyzeIndexRecommendations(
                slowSql, "mysql", "shop_db", Map.of("orders", ordersMeta));

        assertEquals("LIVE_SCHEMA", report.get("metadataSource"));
        List<Map<String, Object>> recs = (List<Map<String, Object>>) report.get("recommendations");
        assertEquals(1, recs.size());
        Map<String, Object> rec = recs.get(0);
        // 高基数等值列 user_id 必须排在低基数 status 前，范围列 created_at 居末
        assertEquals(List.of("user_id", "status", "created_at"), rec.get("columns"));
        assertEquals(3, rec.get("stars"));
        assertTrue(((Number) rec.get("estimatedReductionPct")).intValue() >= 85);
        String ddl = String.valueOf(rec.get("ddl"));
        assertTrue(ddl.startsWith("CREATE INDEX "), "DDL should be CREATE INDEX: " + ddl);
        assertTrue(ddl.contains("`shop_db`.`orders` (`user_id`, `status`, `created_at`)"), "DDL columns order mismatch: " + ddl);

        // 冗余前缀索引检测：idx_user_id (user_id) 被 idx_user_status (user_id, status) 覆盖；
        // 且 idx_user_status 将被新推荐的 (user_id, status, created_at) 替代
        List<Map<String, Object>> redundants = (List<Map<String, Object>>) report.get("redundantIndexes");
        assertTrue(redundants.stream().anyMatch(r ->
                "idx_user_id".equals(r.get("redundantIndex"))
                        && "idx_user_status".equals(r.get("coveredByIndex"))
                        && "EXISTING_REDUNDANT".equals(r.get("type"))));
        assertTrue(redundants.stream().anyMatch(r ->
                "idx_user_status".equals(r.get("redundantIndex"))
                        && "SUPERSEDED_BY_RECOMMENDATION".equals(r.get("type"))));

        // 2. 纯等值 + GROUP BY / ORDER BY（无范围列）应把排序列纳入联合索引以消除 filesort
        String orderBySql = "SELECT merchant_id, COUNT(*) FROM settlements "
                + "WHERE status = 1 AND merchant_id = 99 GROUP BY merchant_id ORDER BY settle_date DESC";
        Map<String, Object> staticReport = SlowQueryService.analyzeIndexRecommendations(
                orderBySql, "mysql", "finance", Collections.emptyMap());
        assertEquals("STATIC_AST", staticReport.get("metadataSource"));
        List<Map<String, Object>> staticRecs = (List<Map<String, Object>>) staticReport.get("recommendations");
        assertEquals(1, staticRecs.size());
        assertEquals(List.of("merchant_id", "status", "settle_date"), staticRecs.get(0).get("columns"));

        // 3. JOIN 多表关联 SQL 应分别生成关联表索引建议，且检测前导通配符 LIKE 警告
        String joinSql = "SELECT o.id, u.email FROM orders o INNER JOIN users u ON o.user_id = u.id "
                + "WHERE o.tenant_id = 't1' AND u.nickname LIKE '%vip%'";
        Map<String, Object> joinReport = SlowQueryService.analyzeIndexRecommendations(
                joinSql, "mysql", "shop_db", Collections.emptyMap());
        List<Map<String, Object>> joinRecs = (List<Map<String, Object>>) joinReport.get("recommendations");
        assertEquals(2, joinRecs.size());
        List<String> warnings = (List<String>) joinReport.get("warnings");
        assertTrue(warnings.stream().anyMatch(w -> w.contains("前导通配符")), "Should warn on leading wildcard LIKE");

        // 4. 实例不可达时 recommendIndexes 自动平滑降级至 STATIC_AST
        DbInstanceService dbInstSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        QueryAuditLogMapper auditMapper = mock(QueryAuditLogMapper.class);
        SysUser user = SysUser.builder().id(1L).username("dba").role("DBA").build();
        DbInstance unreachable = buildInstance(99L, "unreachable-db", "mysql", "jdbc:mysql://10.255.255.1:3306/app");
        when(dbInstSvc.requireInstanceAccess(99L, user)).thenReturn(unreachable);
        when(dbInstSvc.resolvePassword(unreachable)).thenReturn("pwd");
        when(dsMgr.getConnection(eq(unreachable), anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new SQLException("Connection timed out"));

        SlowQueryService slowSvc = new SlowQueryService(dbInstSvc, dsMgr, auditMapper);
        Map<String, Object> fallbackRes = slowSvc.recommendIndexes(user, 99L, "app",
                "SELECT id FROM invoice WHERE order_no = 'ORD-100' AND created_at > '2026-01-01'");
        assertEquals("STATIC_AST", fallbackRes.get("metadataSource"));
        assertFalse(((List<?>) fallbackRes.get("recommendations")).isEmpty());
    }

    // =========================================================================
    // 6. V13 迁移脚本双库兼容性校验（MySQL 8.0 + H2 MODE=MySQL）
    // =========================================================================

    @Test
    void v13MigrationScriptFollowsMysqlAndH2DualCompatibilityRules() throws Exception {
        Path migrationPath = Path.of("src/main/resources/db/migration/V13__p5_data_archiving_lifecycle.sql");
        assertTrue(Files.exists(migrationPath), "V13 migration script must exist");
        String sql = Files.readString(migrationPath, StandardCharsets.UTF_8);
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS data_archive_policy"));
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS data_archive_job_log"));
        assertTrue(sql.contains("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4"));
        assertFalse(sql.toUpperCase(Locale.ROOT).matches("(?s).*\\bJSON\\b.*"),
                "V13 migration MUST NOT use JSON column types for H2 MODE=MySQL compatibility");
    }

    // =========================================================================
    // 测试夹具与内存模拟 JDBC 连接
    // =========================================================================

    private static DbInstance buildInstance(Long id, String name, String dbType, String jdbcUrl) {
        return DbInstance.builder()
                .id(id)
                .tenantId("1")
                .name(name)
                .dbType(dbType)
                .jdbcUrl(jdbcUrl)
                .username("pacer_archiver")
                .passwordCipher("cipher")
                .databaseName("shop")
                .status("APPROVED")
                .build();
    }

    private static DataArchivePolicy buildPolicy(Long id, Long srcInstId, Long tgtInstId,
                                                 String targetMode, int batchSize, boolean purgeSource) {
        return DataArchivePolicy.builder()
                .id(id)
                .tenantId("1")
                .policyName("orders_cold_archive_" + id)
                .sourceInstanceId(srcInstId)
                .sourceDbName("shop")
                .sourceTableName("orders")
                .pkColumn("id")
                .filterCondition("created_at < '2025-01-01' AND status = 'CLOSED'")
                .retentionDays(180)
                .targetMode(targetMode)
                .targetInstanceId(tgtInstId)
                .targetDbName(tgtInstId != null ? "shop_archive" : null)
                .targetTableName(tgtInstId != null ? "orders_archive" : null)
                .batchSize(batchSize)
                .sleepMs(10)
                .maxActiveLocks(5)
                .purgeSource(purgeSource)
                .enabled(true)
                .build();
    }

    private static NavigableMap<Long, LinkedHashMap<String, Object>> createSampleRows(int count) {
        NavigableMap<Long, LinkedHashMap<String, Object>> store = new TreeMap<>();
        for (long i = 1; i <= count; i++) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", i);
            row.put("order_no", "ORD-" + String.format("%06d", i));
            row.put("status", "CLOSED");
            row.put("amount", i * 10L);
            store.put(i, row);
        }
        return store;
    }

    private static Connection buildFakeSourceConnection(NavigableMap<Long, LinkedHashMap<String, Object>> sourceStore) throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.startsWith("SELECT * FROM")) {
                return buildSelectChunkPs(sql, sourceStore);
            }
            if (sql.startsWith("DELETE FROM")) {
                return buildDeleteChunkPs(sourceStore);
            }
            throw new UnsupportedOperationException("Unexpected source SQL: " + sql);
        });
        return conn;
    }

    private static PreparedStatement buildSelectChunkPs(String sql, NavigableMap<Long, LinkedHashMap<String, Object>> store) throws Exception {
        PreparedStatement ps = mock(PreparedStatement.class);
        boolean hasLastPk = sql.contains("> ?");
        AtomicLong lastPk = new AtomicLong(0L);
        AtomicInteger limit = new AtomicInteger(100);

        doAnswer(inv -> {
            int idx = inv.getArgument(0);
            int val = inv.getArgument(1);
            if ((!hasLastPk && idx == 1) || (hasLastPk && idx == 2)) {
                limit.set(val);
            }
            return null;
        }).when(ps).setInt(anyInt(), anyInt());

        doAnswer(inv -> {
            int idx = inv.getArgument(0);
            Object val = inv.getArgument(1);
            if (hasLastPk && idx == 1 && val instanceof Number n) {
                lastPk.set(n.longValue());
            }
            return null;
        }).when(ps).setObject(anyInt(), any());

        when(ps.executeQuery()).thenAnswer(inv -> {
            List<LinkedHashMap<String, Object>> chunk = new ArrayList<>();
            NavigableMap<Long, LinkedHashMap<String, Object>> tail = hasLastPk
                    ? store.tailMap(lastPk.get(), false)
                    : store;
            for (LinkedHashMap<String, Object> row : tail.values()) {
                chunk.add(new LinkedHashMap<>(row));
                if (chunk.size() >= limit.get()) break;
            }
            return buildListResultSet(List.of("id", "order_no", "status", "amount"), chunk);
        });
        return ps;
    }

    private static PreparedStatement buildDeleteChunkPs(NavigableMap<Long, LinkedHashMap<String, Object>> store) throws Exception {
        PreparedStatement ps = mock(PreparedStatement.class);
        Map<Integer, Object> bound = new TreeMap<>();
        doAnswer(inv -> {
            bound.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ps).setObject(anyInt(), any());
        when(ps.executeUpdate()).thenAnswer(inv -> {
            int removed = 0;
            for (Object pk : bound.values()) {
                if (pk instanceof Number n && store.remove(n.longValue()) != null) {
                    removed++;
                }
            }
            return removed;
        });
        return ps;
    }

    private static Connection buildFakeTargetConnection(
            NavigableMap<Long, LinkedHashMap<String, Object>> targetStore,
            AtomicBoolean corruptReadback) throws Exception {
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.startsWith("INSERT IGNORE INTO") || sql.startsWith("INSERT INTO")) {
                PreparedStatement ps = mock(PreparedStatement.class);
                List<String> cols = List.of("id", "order_no", "status", "amount");
                List<Map<Integer, Object>> pendingBatch = new ArrayList<>();
                Map<Integer, Object> current = new HashMap<>();

                doAnswer(a -> {
                    current.put(a.getArgument(0), a.getArgument(1));
                    return null;
                }).when(ps).setObject(anyInt(), any());

                doAnswer(a -> {
                    pendingBatch.add(new HashMap<>(current));
                    current.clear();
                    return null;
                }).when(ps).addBatch();

                when(ps.executeBatch()).thenAnswer(a -> {
                    int[] counts = new int[pendingBatch.size()];
                    for (int i = 0; i < pendingBatch.size(); i++) {
                        Map<Integer, Object> b = pendingBatch.get(i);
                        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                        for (int c = 0; c < cols.size(); c++) {
                            row.put(cols.get(c), b.get(c + 1));
                        }
                        long id = ((Number) row.get("id")).longValue();
                        targetStore.putIfAbsent(id, row); // INSERT IGNORE 幂等语义
                        counts[i] = 1;
                    }
                    return counts;
                });
                return ps;
            }
            if (sql.startsWith("SELECT ")) {
                PreparedStatement ps = mock(PreparedStatement.class);
                Map<Integer, Object> bound = new TreeMap<>();
                doAnswer(a -> {
                    bound.put(a.getArgument(0), a.getArgument(1));
                    return null;
                }).when(ps).setObject(anyInt(), any());
                when(ps.executeQuery()).thenAnswer(a -> {
                    List<LinkedHashMap<String, Object>> rows = new ArrayList<>();
                    for (Object pk : bound.values()) {
                        if (pk instanceof Number n) {
                            LinkedHashMap<String, Object> row = targetStore.get(n.longValue());
                            if (row != null) {
                                LinkedHashMap<String, Object> copy = new LinkedHashMap<>(row);
                                if (corruptReadback.get() && rows.isEmpty()) {
                                    copy.put("status", "CORRUPTED");
                                }
                                rows.add(copy);
                            }
                        }
                    }
                    rows.sort(Comparator.comparingLong(r -> ((Number) r.get("id")).longValue()));
                    return buildListResultSet(List.of("id", "order_no", "status", "amount"), rows);
                });
                return ps;
            }
            throw new UnsupportedOperationException("Unexpected target SQL: " + sql);
        });
        return conn;
    }

    private static ResultSet buildListResultSet(List<String> columns, List<LinkedHashMap<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            int colIdx = i + 1;
            String colName = columns.get(i);
            when(md.getColumnLabel(colIdx)).thenReturn(colName);
            when(md.getColumnName(colIdx)).thenReturn(colName);
        }
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> {
            int colIdx = inv.getArgument(0);
            return rows.get(cursor.get()).get(columns.get(colIdx - 1));
        });
        return rs;
    }
}
