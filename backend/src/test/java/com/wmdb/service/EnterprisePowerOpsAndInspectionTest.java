package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.DataAssetController;
import com.wmdb.controller.DatabaseInspectionController;
import com.wmdb.controller.ReleaseController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * P6 企业后端高阶能力（7 大旗舰特性）与 3 个预览桩模块去桩转正综合单元测试
 */
class EnterprisePowerOpsAndInspectionTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. 预览桩开关已移除验证（生产默认启用）
    // =========================================================================

    @Test
    void previewControllersHaveNoConditionalOnPropertyGate() {
        assertNull(DatabaseInspectionController.class.getAnnotation(ConditionalOnProperty.class),
                "DatabaseInspectionController must be enabled by default in production");
        assertNull(ReleaseController.class.getAnnotation(ConditionalOnProperty.class),
                "ReleaseController must be enabled by default in production");
        assertNull(DataAssetController.class.getAnnotation(ConditionalOnProperty.class),
                "DataAssetController must be enabled by default in production");
    }

    // =========================================================================
    // 2. Flagship #1 — Binlog ROW 解析逆向 Undo SQL 与注入转义保护
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void binlogRowFlashbackGeneratesLifoUndoSqlWithSafeEscaping() {
        String binlog = """
                ### DELETE FROM `shop`.`orders`
                ### WHERE
                ###   @1=1001 /* LONGINT meta=0 nullable=0 */
                ###   @2='O\\'Reilly; DROP TABLE users;--' /* VARSTRING(255) */
                ###   @3=99.50 /* DECIMAL */
                ### UPDATE `shop`.`orders`
                ### WHERE
                ###   @1=1002
                ###   @2='OLD_STATUS'
                ###   @3=120.00
                ### SET
                ###   @1=1002
                ###   @2='CANCELLED'
                ###   @3=120.00
                ### INSERT INTO `shop`.`orders`
                ### SET
                ###   @1=1003
                ###   @2='WRONG_ROW'
                ###   @3=NULL
                """;

        Map<String, Object> result = EnterprisePowerOpsService.parseRowBinlogToUndo(
                binlog, "shop", "orders", List.of("id", "remark", "amount"), "mysql");

        List<Map<String, Object>> diffs = (List<Map<String, Object>>) result.get("diffs");
        assertEquals(3, diffs.size());

        // LIFO 逆序：第 1 条应为 INSERT 的逆向 DELETE，第 2 条为 UPDATE 逆向 UPDATE，第 3 条为 DELETE 逆向 INSERT
        assertEquals("INSERT", diffs.get(0).get("operationType"));
        String undo0 = String.valueOf(diffs.get(0).get("undoSql"));
        assertTrue(undo0.startsWith("DELETE FROM `shop`.`orders` WHERE "));
        assertTrue(undo0.contains("`amount` IS NULL"));

        assertEquals("UPDATE", diffs.get(1).get("operationType"));
        String undo1 = String.valueOf(diffs.get(1).get("undoSql"));
        assertTrue(undo1.startsWith("UPDATE `shop`.`orders` SET `remark` = 'OLD_STATUS' WHERE "));
        assertTrue(undo1.contains("`remark` = 'CANCELLED'"));

        assertEquals("DELETE", diffs.get(2).get("operationType"));
        String undo2 = String.valueOf(diffs.get(2).get("undoSql"));
        assertTrue(undo2.startsWith("INSERT INTO `shop`.`orders` (`id`, `remark`, `amount`) VALUES (1001, "));
        assertTrue(undo2.contains("O''Reilly; DROP TABLE users;--"), "Single quote must be safely escaped");

        Map<String, Object> summary = (Map<String, Object>) result.get("summary");
        assertEquals(1, summary.get("insertUndoCount"));
        assertEquals(1, summary.get("updateUndoCount"));
        assertEquals(1, summary.get("deleteUndoCount"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void asOfTimestampSnapshotDiffAndFlashbackTicketValidation() {
        List<Map<String, Object>> historical = List.of(
                orderedRow("id", 1L, "balance", 500, "name", "Alice"),
                orderedRow("id", 2L, "balance", 300, "name", "Bob")
        );
        List<Map<String, Object>> current = List.of(
                orderedRow("id", 1L, "balance", 0, "name", "Alice"),
                orderedRow("id", 3L, "balance", 999, "name", "Mistake")
        );

        Map<String, Object> diff = EnterprisePowerOpsService.diffSnapshotRowsByPk(
                "bank", "accounts", historical, current, List.of("id"), SqlDialect.MYSQL);
        List<Map<String, Object>> diffs = (List<Map<String, Object>>) diff.get("diffs");
        assertEquals(3, diffs.size());
        String script = String.valueOf(diff.get("undoScript"));
        assertTrue(script.contains("UPDATE `bank`.`accounts` SET `balance` = 500 WHERE `id` = 1"));
        assertTrue(script.contains("INSERT INTO `bank`.`accounts` (`id`, `balance`, `name`) VALUES (2, 300, 'Bob')"));
        assertTrue(script.contains("DELETE FROM `bank`.`accounts` WHERE `id` = 3"));

        // 闪回建单拦截非 DML 破坏语句
        DbInstanceService instSvc = mock(DbInstanceService.class);
        SysUser user = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(10L, "prod-mysql", "mysql", "jdbc:mysql://10.0.0.1:3306/bank");
        when(instSvc.requireInstanceAccess(10L, user)).thenReturn(inst);

        EnterprisePowerOpsService service = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);

        EnterprisePowerOpsService.FlashbackTicketRequest badReq = EnterprisePowerOpsService.FlashbackTicketRequest.builder()
                .instanceId(10L).dbName("bank").undoSql("DROP TABLE accounts;").build();
        assertThrows(BusinessException.class, () -> service.createFlashbackTicket(user, badReq));

        EnterprisePowerOpsService.FlashbackTicketRequest goodReq = EnterprisePowerOpsService.FlashbackTicketRequest.builder()
                .instanceId(10L).dbName("bank").undoSql("UPDATE `bank`.`accounts` SET `balance` = 500 WHERE `id` = 1;")
                .autoSubmit(false).expectedRows(1).build();
        Map<String, Object> ticketRes = service.createFlashbackTicket(user, goodReq);
        assertEquals(Boolean.FALSE, ticketRes.get("created"));
        assertNotNull(ticketRes.get("prefillPayload"));
    }

    // =========================================================================
    // 3. Flagship #2 — Luhn + 身份证校验 + 语义敏感发现与一键应用脱敏规则
    // =========================================================================

    @Test
    void sensitiveDiscoveryValidatesLuhnIdCardRegexAndAppliesMaskingRules() {
        // Luhn 银行卡校验
        assertTrue(EnterprisePowerOpsService.isValidLuhn("6222020200111234569"));
        assertTrue(EnterprisePowerOpsService.isValidLuhn("4532015112830366"));
        assertFalse(EnterprisePowerOpsService.isValidLuhn("6222020200111234561"));
        assertFalse(EnterprisePowerOpsService.isValidLuhn("4532015112830367"));
        assertFalse(EnterprisePowerOpsService.isValidLuhn("0000000000000000"));

        // 18 位中国身份证 GB 11643-1999 校验位
        assertTrue(EnterprisePowerOpsService.isValidChinaIdCard("11010519491231002X"));
        assertFalse(EnterprisePowerOpsService.isValidChinaIdCard("110105194912310021"));

        // 即使列名是无语义的 ext_col_1，通过样本 Luhn 银行卡识别为 L4 BANK_CARD
        var bankCls = EnterprisePowerOpsService.classifySensitiveColumn(
                "ext_col_1", "varchar(32)", "",
                List.of("4532015112830366", "6222020200111234569", "4532015112830366"));
        assertNotNull(bankCls);
        assertEquals("BANK_CARD", bankCls.category());
        assertEquals("L4", bankCls.level());
        assertTrue(bankCls.confidenceScore() >= 85);

        // 语义 + 样本双重命中手机号 -> L3 PHONE 高置信度
        var phoneCls = EnterprisePowerOpsService.classifySensitiveColumn(
                "user_mobile", "varchar(20)", "客户手机号",
                List.of("13800138000", "13912345678", "18600001111"));
        assertNotNull(phoneCls);
        assertEquals("PHONE", phoneCls.category());
        assertEquals("L3", phoneCls.level());
        assertTrue(phoneCls.confidenceScore() >= 95);

        // 语义命中密钥令牌 -> L4 SECRET_TOKEN -> PASSWORD
        var secretCls = EnterprisePowerOpsService.classifySensitiveColumn("api_secret_key", "varchar(128)", "接口密钥", Collections.emptyList());
        assertNotNull(secretCls);
        assertEquals("SECRET_TOKEN", secretCls.category());
        assertEquals("L4", secretCls.level());
        assertEquals("PASSWORD", secretCls.recommendedAlgorithm());

        // 普通无敏感列返回 null
        assertNull(EnterprisePowerOpsService.classifySensitiveColumn("order_status", "int", "状态", List.of("1", "2", "3")));

        // 一键应用至 DataMaskingRuleMapper 并更新 rule_applied = 1
        DbInstanceService instSvc = mock(DbInstanceService.class);
        SensitiveScanFindingMapper findingMapper = mock(SensitiveScanFindingMapper.class);
        DataMaskingRuleMapper ruleMapper = mock(DataMaskingRuleMapper.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(10L, "crm-prod", "mysql", "jdbc:mysql://10.0.0.1:3306/crm");
        when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(inst);

        SensitiveScanFinding f1 = SensitiveScanFinding.builder()
                .id(501L).tenantId("1").scanBatchId("SCAN-001").instanceId(10L)
                .dbName("crm").tableName("customers").columnName("mobile").dataType("varchar(20)")
                .sensitiveCategory("PHONE").sensitivityLevel("L3").confidenceScore(98)
                .recommendedAlgorithm("PHONE").ruleApplied(0).build();
        when(findingMapper.selectList(any())).thenReturn(List.of(f1));
        when(ruleMapper.selectOne(any())).thenReturn(null);

        EnterprisePowerOpsService service = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                mock(PartitionLifecyclePolicyMapper.class), findingMapper, ruleMapper,
                null, new MaskingEngine(), null, null);

        Map<String, Object> applyRes = service.applyMaskingRulesFromFindings(dba,
                EnterprisePowerOpsService.ApplyMaskingRulesRequest.builder().findingIds(List.of(501L)).build());
        assertEquals(1, applyRes.get("appliedCount"));
        assertEquals(1, applyRes.get("createdCount"));
        assertEquals(1, f1.getRuleApplied());
        verify(ruleMapper, times(1)).insert(any(DataMaskingRule.class));
        verify(findingMapper, times(1)).updateById(f1);
    }

    // =========================================================================
    // 4. Flagship #3 — 纯 Java 内存跨实例联邦 Hash-Join + WHERE + GROUP BY + ORDER BY + LIMIT
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void pureJavaFederatedEngineExecutesHashJoinWhereGroupByHavingOrderByLimit() {
        EnterprisePowerOpsService.InMemoryTable users = new EnterprisePowerOpsService.InMemoryTable(
                "u",
                List.of("id", "name", "city"),
                List.of(
                        orderedRow("id", 1, "name", "Alice", "city", "Shanghai"),
                        orderedRow("id", 2, "name", "Bob", "city", "Shanghai"),
                        orderedRow("id", 3, "name", "Carol", "city", "Beijing"),
                        orderedRow("id", 4, "name", "Dave", "city", "Shenzhen")
                ));
        EnterprisePowerOpsService.InMemoryTable orders = new EnterprisePowerOpsService.InMemoryTable(
                "o",
                List.of("order_id", "user_id", "amount", "status"),
                List.of(
                        orderedRow("order_id", 101, "user_id", 1, "amount", 200, "status", "PAID"),
                        orderedRow("order_id", 102, "user_id", 1, "amount", 300, "status", "PAID"),
                        orderedRow("order_id", 103, "user_id", 2, "amount", 150, "status", "PAID"),
                        orderedRow("order_id", 104, "user_id", 3, "amount", 800, "status", "PAID"),
                        orderedRow("order_id", 105, "user_id", 3, "amount", 50, "status", "CANCELLED")
                ));
        Map<String, EnterprisePowerOpsService.InMemoryTable> tables = Map.of("u", users, "o", orders);

        // INNER JOIN + WHERE + GROUP BY + COUNT/SUM/AVG/MIN/MAX + ORDER BY DESC + LIMIT
        String aggSql = "SELECT u.city, COUNT(*) AS order_cnt, SUM(o.amount) AS total_amt, " +
                "AVG(o.amount) AS avg_amt, MIN(o.amount) AS min_amt, MAX(o.amount) AS max_amt " +
                "FROM u INNER JOIN o ON u.id = o.user_id " +
                "WHERE o.status IN ('PAID') AND o.amount >= 100 " +
                "GROUP BY u.city ORDER BY total_amt DESC LIMIT 10";

        Map<String, Object> res = EnterprisePowerOpsService.executeInMemoryFederatedSql(tables, aggSql, 100);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(2, rows.size());
        // Beijing total = 800, Shanghai total = 650
        assertEquals("Beijing", rows.get(0).get("city"));
        assertEquals(1L, ((Number) rows.get(0).get("order_cnt")).longValue());
        assertEquals(800L, ((Number) rows.get(0).get("total_amt")).longValue());

        assertEquals("Shanghai", rows.get(1).get("city"));
        assertEquals(3L, ((Number) rows.get(1).get("order_cnt")).longValue());
        assertEquals(650L, ((Number) rows.get(1).get("total_amt")).longValue());
        assertEquals(150, ((Number) rows.get(1).get("min_amt")).intValue());
        assertEquals(300, ((Number) rows.get(1).get("max_amt")).intValue());

        // LEFT JOIN 验证无订单用户 Dave (Shenzhen) 保留且右表列为 NULL
        String leftJoinSql = "SELECT u.name, o.order_id FROM u LEFT JOIN o ON u.id = o.user_id " +
                "WHERE u.name LIKE 'D%' ORDER BY u.name ASC";
        Map<String, Object> leftRes = EnterprisePowerOpsService.executeInMemoryFederatedSql(tables, leftJoinSql, 100);
        List<Map<String, Object>> leftRows = (List<Map<String, Object>>) leftRes.get("rows");
        assertEquals(1, leftRows.size());
        assertEquals("Dave", leftRows.get(0).get("name"));
        assertNull(leftRows.get(0).get("order_id"));

        // 严格阻断写语句与多语句拼接
        assertThrows(BusinessException.class, () -> EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "DELETE FROM u WHERE id = 1", 100));
        assertThrows(BusinessException.class, () -> EnterprisePowerOpsService.executeInMemoryFederatedSql(
                tables, "SELECT * FROM u; DROP TABLE o", 100));
    }

    @Test
    @SuppressWarnings("unchecked")
    void federatedQueryEnforcesDynamicMaskingAndSensitiveRowBudgetPerSource() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        DataMaskingRuleService maskingRuleSvc = mock(DataMaskingRuleService.class);
        SensitiveRowBudgetService budgetSvc = mock(SensitiveRowBudgetService.class);

        SysUser user = SysUser.builder().id(1L).tenantId("1").username("analyst").role("DEV").build();
        DbInstance userInst = buildInstance(1L, "user-db", "mysql", "jdbc:mysql://10.0.0.1:3306/user_db");
        DbInstance orderInst = buildInstance(2L, "order-db", "postgresql", "jdbc:postgresql://10.0.0.2:5432/order_db");

        when(instSvc.requireInstanceAccess(1L, user)).thenReturn(userInst);
        when(instSvc.requireInstanceAccess(2L, user)).thenReturn(orderInst);
        when(instSvc.resolvePassword(any())).thenReturn("pwd");

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .instanceId(1L).dbName("user_db").tableName("users").columnName("phone").ruleType("PHONE").status(1).build();
        when(maskingRuleSvc.listActiveRulesForInstance(1L)).thenReturn(List.of(phoneRule));
        when(maskingRuleSvc.listActiveRulesForInstance(2L)).thenReturn(Collections.emptyList());

        Connection c1 = mockSingleQueryConnection(List.of("id", "phone"),
                List.of(orderedRow("id", 10, "phone", "13800138000")));
        Connection c2 = mockSingleQueryConnection(List.of("user_id", "amount"),
                List.of(orderedRow("user_id", 10, "amount", 520)));
        when(dsMgr.getConnection(eq(userInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(c1);
        when(dsMgr.getConnection(eq(orderInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(c2);

        EnterprisePowerOpsService service = new EnterprisePowerOpsService(
                instSvc, mock(DbInstanceMapper.class), dsMgr,
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), maskingRuleSvc, new MaskingEngine(), budgetSvc, null);

        EnterprisePowerOpsService.FederatedQueryRequest req = EnterprisePowerOpsService.FederatedQueryRequest.builder()
                .sources(List.of(
                        EnterprisePowerOpsService.FederatedSourceSpec.builder().alias("u").instanceId(1L).dbName("user_db").tableOrSql("users").limit(100).build(),
                        EnterprisePowerOpsService.FederatedSourceSpec.builder().alias("o").instanceId(2L).dbName("order_db").tableOrSql("orders").limit(100).build()
                ))
                .federatedSql("SELECT u.id, u.phone, o.amount FROM u INNER JOIN o ON u.id = o.user_id")
                .limit(50)
                .build();

        Map<String, Object> res = service.executeFederatedQuery(user, req);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) res.get("rows");
        assertEquals(1, rows.size());
        assertEquals("138****8000", rows.get(0).get("phone"), "Sensitive phone column must be masked before federation");
        assertEquals(520, ((Number) rows.get(0).get("amount")).intValue());
        verify(budgetSvc, times(2)).checkAndConsume(eq(user), anyString(), eq(1L), anyLong(), anyString());
    }

    // =========================================================================
    // 5. Flagship #4 — 分区表边界计算与 MySQL / PostgreSQL DDL 生成
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void partitionPlannerComputesMysqlAndPostgresDdlsAndHandlesPmaxAndExpiration() {
        LocalDate ref = LocalDate.of(2026, 4, 15);

        // MySQL MONTHLY 含 pmax 兜底分区 + 1 个已存在当前月分区 + 1 个过期分区
        Map<String, Object> mysqlPlan = EnterprisePowerOpsService.planPartitionMaintenance(
                "mysql", "shop", "order_events", "created_at", "MONTHLY",
                2, 6, true, List.of("p202508", "p202604", "pmax"), ref);

        List<String> createDdls = (List<String>) mysqlPlan.get("plannedCreateDdls");
        List<String> dropDdls = (List<String>) mysqlPlan.get("plannedDropDdls");
        List<String> skipped = (List<String>) mysqlPlan.get("skippedExistingPartitions");

        assertEquals(List.of("p202604"), skipped);
        assertEquals(2, createDdls.size(), "Should plan p202605 and p202606");
        assertTrue(createDdls.get(0).contains("REORGANIZE PARTITION `pmax` INTO (PARTITION `p202605` VALUES LESS THAN ('2026-06-01')"));
        assertTrue(createDdls.get(1).contains("PARTITION `p202606` VALUES LESS THAN ('2026-07-01')"));
        assertEquals(1, dropDdls.size());
        assertEquals("ALTER TABLE `shop`.`order_events` DROP PARTITION `p202508`;", dropDdls.get(0));

        // PostgreSQL QUARTERLY + 安全 DETACH PARTITION
        Map<String, Object> pgPlan = EnterprisePowerOpsService.planPartitionMaintenance(
                "postgresql", "analytics", "audit_logs", "created_at", "QUARTERLY",
                1, 2, true, List.of("audit_logs_p2025q1"), ref);
        List<String> pgCreates = (List<String>) pgPlan.get("plannedCreateDdls");
        List<String> pgDrops = (List<String>) pgPlan.get("plannedDropDdls");
        assertEquals(2, pgCreates.size()); // Q2 2026 + Q3 2026
        assertTrue(pgCreates.get(0).contains("CREATE TABLE IF NOT EXISTS \"analytics\".\"audit_logs_p2026q2\" PARTITION OF \"analytics\".\"audit_logs\" FOR VALUES FROM ('2026-04-01') TO ('2026-07-01');"));
        assertEquals(1, pgDrops.size());
        assertTrue(pgDrops.get(0).contains("DETACH PARTITION \"analytics\".\"audit_logs_p2025q1\""));

        // 拒绝非法表名注入
        assertThrows(BusinessException.class, () -> EnterprisePowerOpsService.planPartitionMaintenance(
                "mysql", "shop", "orders; DROP TABLE x", "created_at", "DAILY", 2, 7, false, List.of(), ref));
    }

    // =========================================================================
    // 6. Flagship #5 — 数据质量剖析与 Top-10 直方图
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void dataProfileComputesNullPctDistinctPctNumericStatsAndTop10Histogram() {
        List<Map<String, Object>> rows = List.of(
                orderedRow("amount", 10, "region", "CN"),
                orderedRow("amount", 20, "region", "CN"),
                orderedRow("amount", 30, "region", "US"),
                orderedRow("amount", 40, "region", "CN"),
                orderedRow("amount", null, "region", null)
        );
        Map<String, Object> profile = EnterprisePowerOpsService.computeDataProfile(List.of("amount", "region"), rows, "sales");
        assertEquals(5, profile.get("sampledRows"));
        List<Map<String, Object>> cols = (List<Map<String, Object>>) profile.get("columns");
        assertEquals(2, cols.size());

        Map<String, Object> amtCol = cols.get(0);
        assertEquals("NUMERIC", amtCol.get("inferredType"));
        assertEquals(20.0, ((Number) amtCol.get("nullPct")).doubleValue(), 0.01);
        assertEquals(100.0, ((Number) amtCol.get("distinctPct")).doubleValue(), 0.01);
        assertEquals(10L, ((Number) amtCol.get("min")).longValue());
        assertEquals(40L, ((Number) amtCol.get("max")).longValue());
        assertEquals(25L, ((Number) amtCol.get("avg")).longValue());

        Map<String, Object> regCol = cols.get(1);
        assertEquals("STRING", regCol.get("inferredType"));
        List<Map<String, Object>> top = (List<Map<String, Object>>) regCol.get("topValues");
        assertEquals("CN", top.get(0).get("value"));
        assertEquals(3, top.get(0).get("count"));
        assertEquals(75.0, ((Number) top.get(0).get("pct")).doubleValue(), 0.01);
    }

    // =========================================================================
    // 7. Flagship #6 — Root Blocker 阻塞树与 InnoDB 死锁环路解析
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void blockingTreeIdentifiesRootBlockerAndDownstreamCount() {
        List<EnterprisePowerOpsService.LockWaitEdge> edges = List.of(
                new EnterprisePowerOpsService.LockWaitEdge("101", "102", "X", "shop.orders"),
                new EnterprisePowerOpsService.LockWaitEdge("102", "104", "X", "shop.orders"),
                new EnterprisePowerOpsService.LockWaitEdge("101", "103", "S", "shop.orders"),
                new EnterprisePowerOpsService.LockWaitEdge("201", "202", "X", "shop.stock")
        );
        Map<String, EnterprisePowerOpsService.SessionNodeInfo> sessions = Map.of(
                "101", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("101").user("app").waitSeconds(45L).sqlText("UPDATE orders SET status=2 WHERE id=1").build(),
                "102", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("102").user("app").waitSeconds(30L).build(),
                "103", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("103").user("bi").waitSeconds(12L).build(),
                "104", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("104").user("app").waitSeconds(8L).build(),
                "201", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("201").user("wms").waitSeconds(20L).build(),
                "202", EnterprisePowerOpsService.SessionNodeInfo.builder().sessionId("202").user("wms").waitSeconds(5L).build()
        );

        Map<String, Object> tree = EnterprisePowerOpsService.buildBlockingTree(edges, sessions);
        assertEquals(2, tree.get("rootBlockerCount"));
        assertEquals(4, tree.get("totalBlockedSessions"));

        List<Map<String, Object>> roots = (List<Map<String, Object>>) tree.get("roots");
        Map<String, Object> topRoot = roots.get(0);
        assertEquals("101", topRoot.get("sessionId"));
        assertEquals(Boolean.TRUE, topRoot.get("isRootBlocker"));
        assertEquals(0, topRoot.get("depth"));
        assertEquals(2, topRoot.get("directBlockedCount"));
        assertEquals(3, topRoot.get("downstreamBlockedCount"));

        List<Map<String, Object>> children = (List<Map<String, Object>>) topRoot.get("children");
        Map<String, Object> node102 = children.stream().filter(c -> "102".equals(c.get("sessionId"))).findFirst().orElseThrow();
        assertEquals(1, node102.get("depth"));
        assertEquals(1, node102.get("downstreamBlockedCount"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parsesInnoDbLatestDetectedDeadlockCycle() {
        String statusText = """
                =====================================
                2026-04-15 10:20:30 0x7f9a1c000700 INNODB MONITOR OUTPUT
                =====================================
                ------------------------
                LATEST DETECTED DEADLOCK
                ------------------------
                2026-04-15 10:19:45 0x7f9a1c000700
                *** (1) TRANSACTION:
                TRANSACTION 42198011, ACTIVE 12 sec starting index read
                mysql tables in use 1, locked 1
                LOCK WAIT 3 lock struct(s), heap size 1136, 2 row lock(s)
                MySQL thread id 8801, OS thread handle 140299, query id 9910 localhost 127.0.0.1 app_user updating
                UPDATE accounts SET balance = balance - 100 WHERE id = 2
                *** (1) HOLDS THE LOCK(S):
                RECORD LOCKS space id 42 page no 4 n bits 72 index PRIMARY of table `bank`.`accounts` trx id 42198011 lock_mode X locks rec but not gap
                *** (1) WAITING FOR THIS LOCK TO BE GRANTED:
                RECORD LOCKS space id 42 page no 4 n bits 72 index PRIMARY of table `bank`.`accounts` trx id 42198011 lock_mode X locks rec but not gap waiting
                *** (2) TRANSACTION:
                TRANSACTION 42198012, ACTIVE 9 sec starting index read
                MySQL thread id 8802, OS thread handle 140300, query id 9911 localhost 127.0.0.1 app_user updating
                UPDATE accounts SET balance = balance + 100 WHERE id = 1
                *** (2) HOLDS THE LOCK(S):
                RECORD LOCKS space id 42 page no 4 n bits 72 index PRIMARY of table `bank`.`accounts` trx id 42198012 lock_mode X locks rec but not gap
                *** (2) WAITING FOR THIS LOCK TO BE GRANTED:
                RECORD LOCKS space id 42 page no 4 n bits 72 index PRIMARY of table `bank`.`accounts` trx id 42198012 lock_mode X locks rec but not gap waiting
                *** WE ROLL BACK TRANSACTION (2)
                ------------
                TRANSACTIONS
                ------------
                """;

        List<Map<String, Object>> deadlocks = EnterprisePowerOpsService.parseInnoDbDeadlockSection(statusText);
        assertEquals(1, deadlocks.size());
        Map<String, Object> dl = deadlocks.get(0);
        assertEquals("2026-04-15 10:19:45", dl.get("detectedAt"));
        assertEquals("2", dl.get("rolledBackTransactionIndex"));

        List<Map<String, Object>> txns = (List<Map<String, Object>>) dl.get("transactions");
        assertEquals(2, txns.size());
        assertEquals("8801", txns.get(0).get("threadId"));
        assertEquals("bank.accounts", txns.get(0).get("lockedTable"));
        assertEquals(Boolean.FALSE, txns.get(0).get("rolledBackVictim"));
        assertTrue(String.valueOf(txns.get(0).get("sqlText")).contains("UPDATE accounts SET balance = balance - 100"));

        assertEquals("8802", txns.get(1).get("threadId"));
        assertEquals(Boolean.TRUE, txns.get(1).get("rolledBackVictim"));

        List<Map<String, String>> cycle = (List<Map<String, String>>) dl.get("cycleEdges");
        assertEquals(2, cycle.size());
    }

    // =========================================================================
    // 8. Flagship #7 — 异构数据库迁移兼容性评估与目标方言自动改写
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void migrationAssessmentScoresDetectsBlockingSyntaxAndRewritesDialects() {
        String oracleSql = """
                CREATE TABLE emp (
                  id NUMBER(18) PRIMARY KEY,
                  name VARCHAR2(64 CHAR),
                  salary NUMBER(12, 2),
                  bio CLOB,
                  created_at DATE DEFAULT SYSDATE
                );
                SELECT NVL(name, 'N/A'), DECODE(status, 1, 'ACTIVE', 'INACTIVE') FROM emp
                START WITH manager_id IS NULL CONNECT BY PRIOR id = manager_id;
                """;

        Map<String, Object> oraToPg = EnterprisePowerOpsService.assessMigrationCompatibility("oracle", "postgresql", oracleSql);
        int score = ((Number) oraToPg.get("score")).intValue();
        assertTrue(score >= 0 && score < 90, "Score should reflect CONNECT BY blocking penalty");
        assertEquals(1, oraToPg.get("blockingCount"));
        assertTrue(((Number) oraToPg.get("autoRewrittenCount")).intValue() >= 5);
        String rewritten = String.valueOf(oraToPg.get("rewrittenSql"));
        assertTrue(rewritten.contains("VARCHAR(64)"));
        assertTrue(rewritten.contains("NUMERIC(12,2)"));
        assertTrue(rewritten.contains("COALESCE("));
        assertTrue(rewritten.contains("CURRENT_TIMESTAMP"));
        assertTrue(rewritten.contains("CASE WHEN status = 1 THEN 'ACTIVE' ELSE 'INACTIVE' END"));

        String mysqlSql = "CREATE TABLE `orders` (`id` BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY, `paid` TINYINT(1), `created_at` DATETIME) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4; SELECT * FROM `orders` LIMIT 10, 20;";
        Map<String, Object> mysqlToPg = EnterprisePowerOpsService.assessMigrationCompatibility("mysql", "postgresql", mysqlSql);
        String pgRewritten = String.valueOf(mysqlToPg.get("rewrittenSql"));
        assertTrue(pgRewritten.contains("\"orders\""));
        assertTrue(pgRewritten.contains("GENERATED BY DEFAULT AS IDENTITY"));
        assertTrue(pgRewritten.contains("BOOLEAN"));
        assertTrue(pgRewritten.contains("TIMESTAMP"));
        assertTrue(pgRewritten.contains("LIMIT 20 OFFSET 10"));
        assertFalse(pgRewritten.contains("ENGINE=InnoDB"));
    }

    // =========================================================================
    // 9. Polish #1A — 去桩真实数据库健康巡检、落库、离线降级与 HTML 导出
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void realDatabaseInspectionCollectsMetricsPersistsReportAndExportsSafeHtml() throws Exception {
        // 纯函数核验：冗余前缀索引与自增主键耗尽预警 (> 75%)
        Map<String, DatabaseInspectionService.IndexDef> idxMap = new LinkedHashMap<>();
        idxMap.put("PRIMARY", new DatabaseInspectionService.IndexDef("PRIMARY", true, List.of("id")));
        idxMap.put("idx_uid", new DatabaseInspectionService.IndexDef("idx_uid", false, List.of("user_id")));
        idxMap.put("idx_uid_status", new DatabaseInspectionService.IndexDef("idx_uid_status", false, List.of("user_id", "status")));
        List<Map<String, Object>> redundants = DatabaseInspectionService.detectRedundantPrefixIndexes(Map.of("shop.orders", idxMap));
        assertEquals(1, redundants.size());
        assertEquals("idx_uid", redundants.get(0).get("redundantIndex"));
        assertEquals("idx_uid_status", redundants.get(0).get("coveredBy"));

        double intUsage = DatabaseInspectionService.computeAutoIncrementUsagePct("int", "int(11)", 1_800_000_000L);
        assertTrue(intUsage > 80.0, "Signed INT at 1.8B must trigger >75% exhaustion warning");

        // 模拟目标库离线优雅降级（不抛 500、落库报告、不含任何旧 mock 文案）
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        DatabaseInspectionReportMapper reportMapper = mock(DatabaseInspectionReportMapper.class);
        SysUser dba = SysUser.builder().id(7L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(15L, "prod-core<script>", "mysql", "jdbc:mysql://10.0.0.99:3306/core");
        when(instSvc.requireInstanceAccess(15L, dba)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt()))
                .thenThrow(new SQLException("Connection refused"));
        doAnswer(inv -> {
            DatabaseInspectionReport r = inv.getArgument(0);
            r.setId(900L);
            return 1;
        }).when(reportMapper).insert(any(DatabaseInspectionReport.class));

        DatabaseInspectionService inspSvc = new DatabaseInspectionService(instSvc, dsMgr, reportMapper, objectMapper);
        Map<String, Object> report = inspSvc.generateInspectionReport(dba, 15L);

        assertEquals("DEGRADED", report.get("probeStatus"));
        assertNotNull(report.get("healthScore"));
        assertTrue(((Number) report.get("healthScore")).intValue() < 100);
        String serialized = report.toString();
        assertFalse(serialized.contains("mock-minio-url"), "Must never return legacy mock URL");
        assertFalse(serialized.contains("表 t_order 碎片率超过 30%"), "Must never return hardcoded stub finding");

        ArgumentCaptor<DatabaseInspectionReport> captor = ArgumentCaptor.forClass(DatabaseInspectionReport.class);
        verify(reportMapper, times(1)).insert(captor.capture());
        DatabaseInspectionReport saved = captor.getValue();
        when(reportMapper.selectOne(any())).thenReturn(saved);

        String html = inspSvc.exportReportHtml(dba, 900L);
        assertTrue(html.contains("<!DOCTYPE html>"));
        assertTrue(html.contains("数据库健康巡检报告"));
        assertFalse(html.contains("<script>"), "HTML export must escape XSS characters");
        assertTrue(html.contains("prod-core&lt;script&gt;"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void liveMysqlInspectionCollectsAllSevenRealMetricsAndComputesScore() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        DatabaseInspectionReportMapper reportMapper = mock(DatabaseInspectionReportMapper.class);
        SysUser dba = SysUser.builder().id(8L).tenantId("1").username("dba").role("DBA").build();
        DbInstance inst = buildInstance(16L, "prod-mysql-live", "mysql", "jdbc:mysql://10.0.0.16:3306/shop");
        when(instSvc.requireInstanceAccess(16L, dba)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            if (sql.contains("Threads_connected")) {
                return mockRowsResultSet(List.of("Variable_name", "Value"), List.of(orderedRow("Variable_name", "Threads_connected", "Value", "160")));
            }
            if (sql.contains("max_connections")) {
                return mockRowsResultSet(List.of("Variable_name", "Value"), List.of(orderedRow("Variable_name", "max_connections", "Value", "200")));
            }
            if (sql.contains("TABLE_CONSTRAINTS")) {
                return mockRowsResultSet(List.of("TABLE_SCHEMA", "TABLE_NAME"), List.of(orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "audit_tmp")));
            }
            if (sql.contains("information_schema.STATISTICS")) {
                return mockRowsResultSet(
                        List.of("TABLE_SCHEMA", "TABLE_NAME", "INDEX_NAME", "NON_UNIQUE", "COLUMN_NAME"),
                        List.of(
                                orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_u", "NON_UNIQUE", 1, "COLUMN_NAME", "user_id"),
                                orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_u_s", "NON_UNIQUE", 1, "COLUMN_NAME", "user_id"),
                                orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_u_s", "NON_UNIQUE", 1, "COLUMN_NAME", "status")
                        ));
            }
            if (sql.contains("COALESCE(DATA_FREE")) {
                return mockRowsResultSet(
                        List.of("TABLE_SCHEMA", "TABLE_NAME", "DATA_LENGTH", "INDEX_LENGTH", "DATA_FREE"),
                        List.of(orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "events", "DATA_LENGTH", 20_000_000L, "INDEX_LENGTH", 5_000_000L, "DATA_FREE", 25_000_000L)));
            }
            if (sql.contains("auto_increment")) {
                return mockRowsResultSet(
                        List.of("TABLE_SCHEMA", "TABLE_NAME", "COLUMN_NAME", "DATA_TYPE", "COLUMN_TYPE", "AUTO_INCREMENT"),
                        List.of(orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "COLUMN_NAME", "id", "DATA_TYPE", "int", "COLUMN_TYPE", "int(11)", "AUTO_INCREMENT", 1_900_000_000L)));
            }
            if (sql.contains("INNODB_TRX")) {
                return mockRowsResultSet(
                        List.of("trx_id", "trx_mysql_thread_id", "duration_sec", "trx_state"),
                        List.of(orderedRow("trx_id", "991", "trx_mysql_thread_id", 77L, "duration_sec", 45L, "trx_state", "RUNNING")));
            }
            if (sql.contains("SHOW REPLICA STATUS")) {
                return mockRowsResultSet(
                        List.of("Replica_IO_Running", "Replica_SQL_Running", "Seconds_Behind_Source"),
                        List.of(orderedRow("Replica_IO_Running", "Yes", "Replica_SQL_Running", "Yes", "Seconds_Behind_Source", 18L)));
            }
            return mockRowsResultSet(List.of("v"), Collections.emptyList());
        });
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);
        doAnswer(inv -> {
            DatabaseInspectionReport r = inv.getArgument(0);
            r.setId(901L);
            return 1;
        }).when(reportMapper).insert(any(DatabaseInspectionReport.class));

        DatabaseInspectionService inspSvc = new DatabaseInspectionService(instSvc, dsMgr, reportMapper, objectMapper);
        Map<String, Object> report = inspSvc.generateInspectionReport(dba, 16L);

        assertEquals("LIVE_PROBED", report.get("probeStatus"));
        Map<String, Object> metrics = (Map<String, Object>) report.get("metrics");
        assertEquals(80.0, ((Number) metrics.get("connectionUsagePct")).doubleValue(), 0.01);
        assertEquals(1, metrics.get("tablesWithoutPrimaryKey"));
        assertEquals(1, metrics.get("redundantIndexCount"));
        assertEquals(1, metrics.get("fragmentedTableCount"));
        assertEquals(1, metrics.get("autoIncRiskCount"));
        assertEquals(1, metrics.get("longTransactionCount"));
        assertEquals(18L, metrics.get("replicationLagSeconds"));

        List<Map<String, Object>> findings = (List<Map<String, Object>>) report.get("findings");
        assertEquals(7, findings.size(), "All 7 live inspection probes should produce structured findings");
        int score = ((Number) report.get("healthScore")).intValue();
        assertTrue(score >= 0 && score < 50, "Score should accurately deduct for 7 risks, got: " + score);
    }

    // =========================================================================
    // 10. Polish #1B — 主从复制实时拓扑探测与优雅回退
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void releaseTopologyProbesLiveReplicationAndFallsBackGracefully() throws Exception {
        // MySQL REPLICA STATUS 解析
        Map<String, Object> replicaRow = new LinkedHashMap<>();
        replicaRow.put("Replica_IO_Running", "Yes");
        replicaRow.put("Replica_SQL_Running", "Yes");
        replicaRow.put("Seconds_Behind_Source", 2L);
        replicaRow.put("Executed_Gtid_Set", "3e11fa47-71ca-11e1-9e33-c80aa9429562:1-5402");
        replicaRow.put("Source_Host", "10.0.0.10");
        replicaRow.put("Source_Port", 3306);

        Map<String, Object> parsedMysql = ReleaseService.parseMysqlReplicaStatusRow(replicaRow);
        assertEquals(2L, parsedMysql.get("replicationLagSeconds"));
        assertEquals("Yes", parsedMysql.get("ioThreadRunning"));
        assertEquals("Yes", parsedMysql.get("sqlThreadRunning"));
        assertEquals("IN_SYNC", parsedMysql.get("syncStatus"));
        assertTrue(String.valueOf(parsedMysql.get("gtidPosition")).contains("1-5402"));

        // PostgreSQL pg_stat_replication 解析
        List<Map<String, Object>> pgSlaves = ReleaseService.parsePgReplicationRows(List.of(
                Map.of("client_addr", "10.0.0.21", "state", "streaming", "sync_state", "sync", "lag_sec", 15.4, "replay_lsn", "0/18A03F8")));
        assertEquals(1, pgSlaves.size());
        assertEquals("DELAYED", pgSlaves.get(0).get("syncStatus"));
        assertEquals(15L, pgSlaves.get(0).get("replicationLagSeconds"));
        assertEquals("0/18A03F8", pgSlaves.get(0).get("gtidPosition"));

        // 权限不足时优雅回退标注 PERMISSION_DENIED，不抛 500
        DbInstanceMapper instMapper = mock(DbInstanceMapper.class);
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        DbInstance inst = buildInstance(22L, "prod-rw", "mysql", "jdbc:mysql://10.0.0.10:3306/app");
        inst.setReadOnlyJdbcUrl("jdbc:mysql://10.0.0.11:3306/app");
        when(instMapper.selectById(22L)).thenReturn(inst);
        when(instSvc.resolvePassword(inst)).thenReturn("pwd");

        Connection deniedConn = mock(Connection.class);
        Statement deniedStmt = mock(Statement.class);
        when(deniedConn.createStatement()).thenReturn(deniedStmt);
        when(deniedStmt.executeQuery(anyString())).thenThrow(new SQLException("Access denied; you need REPLICATION CLIENT privilege"));
        when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(deniedConn);

        ReleaseService releaseService = new ReleaseService(instMapper, instSvc, dsMgr);
        Map<String, Object> topo = releaseService.getReplicationTopology(22L);
        assertEquals("PERMISSION_DENIED", topo.get("probeStatus"));
        assertNotNull(topo.get("probeMessage"));
        assertEquals(2, topo.get("totalNodes"));
    }

    // =========================================================================
    // 11. Polish #1C — 数据资产真实血缘图谱聚合（外键 + 视图引用 + 审计 SQL）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void dataAssetLineageAggregatesForeignKeysViewsAndAuditSqlEdges() {
        // 审计 SQL 提取 DATA_FLOW 与 SQL_JOIN 边
        List<DataAssetService.LineageEdgeSpec> flowEdges = DataAssetService.extractAuditSqlLineageEdges(
                "INSERT INTO dws_order_daily SELECT o.id, u.name FROM orders o INNER JOIN users u ON o.user_id = u.id", "mysql");
        assertTrue(flowEdges.stream().anyMatch(e -> "orders".equals(e.source()) && "dws_order_daily".equals(e.target()) && "DATA_FLOW".equals(e.relationType())));
        assertTrue(flowEdges.stream().anyMatch(e -> "users".equals(e.source()) && "dws_order_daily".equals(e.target()) && "DATA_FLOW".equals(e.relationType())));

        List<DataAssetService.LineageEdgeSpec> joinEdges = DataAssetService.extractAuditSqlLineageEdges(
                "SELECT o.id, p.amount FROM orders o JOIN payments p ON o.id = p.order_id", "mysql");
        assertEquals(1, joinEdges.size());
        assertEquals("SQL_JOIN", joinEdges.get(0).relationType());

        // 综合构图：外键 + 视图 + 审计边 + 敏感表标注
        DbInstance inst = buildInstance(30L, "core-shop", "mysql", "jdbc:mysql://10.0.0.1:3306/shop");
        Map<String, Object> graph = DataAssetService.buildLineageGraph(
                inst,
                "shop",
                null,
                Set.of("users", "orders", "payments"),
                Set.of("v_user_orders"),
                Set.of("users"),
                List.of(new DataAssetService.LineageEdgeSpec("users", "orders", "FOREIGN_KEY", "id → user_id", 1)),
                List.of(new DataAssetService.LineageEdgeSpec("orders", "v_user_orders", "VIEW_REF", "视图引用", 1)),
                joinEdges,
                "LIVE_PROBED",
                "已实时采集");

        List<Map<String, Object>> nodes = (List<Map<String, Object>>) graph.get("nodes");
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        Map<String, Object> stats = (Map<String, Object>) graph.get("stats");

        assertEquals(4, nodes.size());
        assertEquals(3, edges.size());
        assertEquals(1, stats.get("fkEdges"));
        assertEquals(1, stats.get("viewEdges"));
        assertEquals(1, stats.get("auditSqlEdges"));

        Map<String, Object> viewNode = nodes.stream().filter(n -> "v_user_orders".equals(n.get("id"))).findFirst().orElseThrow();
        assertEquals("VIEW", viewNode.get("type"));
        Map<String, Object> userNode = nodes.stream().filter(n -> "users".equals(n.get("id"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, userNode.get("sensitive"));
    }

    // =========================================================================
    // 12. 标识符安全白名单全量边界测试
    // =========================================================================

    @Test
    void strictIdentifierWhitelistRejectsInjectionPayloads() {
        assertEquals("orders_2026$1", EnterprisePowerOpsService.validateIdentifier("orders_2026$1", "表名"));
        for (String bad : List.of("", "  ", "tbl; DROP TABLE x", "a.b", "tbl`", "tbl--", "../etc/passwd", "a".repeat(65))) {
            assertThrows(BusinessException.class,
                    () -> EnterprisePowerOpsService.validateIdentifier(bad, "表名"),
                    "Should reject unsafe identifier: " + bad);
        }
    }

    // =========================================================================
    // 测试辅助夹具
    // =========================================================================

    private static DbInstance buildInstance(Long id, String name, String dbType, String jdbcUrl) {
        return DbInstance.builder()
                .id(id)
                .tenantId("1")
                .name(name)
                .dbType(dbType)
                .jdbcUrl(jdbcUrl)
                .username("pacer_ro")
                .passwordCipher("cipher")
                .databaseName("app")
                .status("APPROVED")
                .supportedOps("支持查询,支持上线")
                .build();
    }

    private static LinkedHashMap<String, Object> orderedRow(Object... kv) {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    private static Connection mockSingleQueryConnection(List<String> cols, List<LinkedHashMap<String, Object>> rows) throws Exception {
        Connection conn = mock(Connection.class);
        Statement stmt = mock(Statement.class);
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(conn.createStatement()).thenReturn(stmt);
        when(stmt.executeQuery(anyString())).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            int idx = i + 1;
            String col = cols.get(i);
            when(md.getColumnLabel(idx)).thenReturn(col);
            when(md.getColumnName(idx)).thenReturn(col);
            when(md.getTableName(idx)).thenReturn("users");
            when(md.getSchemaName(idx)).thenReturn("user_db");
        }
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> {
            int idx = inv.getArgument(0);
            return rows.get(cursor.get()).get(cols.get(idx - 1));
        });
        return conn;
    }

    private static ResultSet mockRowsResultSet(List<String> cols, List<LinkedHashMap<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            int idx = i + 1;
            when(md.getColumnLabel(idx)).thenReturn(cols.get(i));
            when(md.getColumnName(idx)).thenReturn(cols.get(i));
        }
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> rows.get(cursor.get()).get(cols.get((Integer) inv.getArgument(0) - 1)));
        when(rs.getString(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((Integer) inv.getArgument(0) - 1));
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getLong(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((Integer) inv.getArgument(0) - 1));
            return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
        });
        when(rs.getInt(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((Integer) inv.getArgument(0) - 1));
            return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
        });
        return rs;
    }
}
