package com.wmdb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.BatchReleaseItem;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SchemaBaseline;
import com.wmdb.model.SchemaDriftRecord;
import com.wmdb.model.TimeWindowPolicy;
import com.wmdb.schemacompare.SchemaModel;
import com.wmdb.security.JdbcUrlSecurityValidator;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 6（F13~F18）高阶治理与多引擎扩展单元测试
 */
class Wave6GovernanceP3Test {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void f13_schemaDriftDetectsAddedRemovedAndModifiedTables() {
        SchemaModel.Table tOrdersBase = new SchemaModel.Table(
                "orders",
                List.of(
                        new SchemaModel.Column("id", "bigint", false, null, "auto_increment", "主键"),
                        new SchemaModel.Column("amount", "decimal(10,2)", false, "0.00", "", "金额")
                ),
                List.of("id"),
                List.of(),
                "订单表",
                "CREATE TABLE `orders` (`id` bigint NOT NULL, `amount` decimal(10,2) NOT NULL)"
        );
        SchemaModel.Table tAuditBase = new SchemaModel.Table(
                "audit_log",
                List.of(new SchemaModel.Column("id", "bigint", false, null, "", "")),
                List.of("id"),
                List.of(),
                "",
                "CREATE TABLE `audit_log` (`id` bigint NOT NULL)"
        );

        // 线上发生了手工漂移：orders.amount 改为 varchar、删了 audit_log、私自新建了 tmp_manual_hack 表
        SchemaModel.Table tOrdersLive = new SchemaModel.Table(
                "orders",
                List.of(
                        new SchemaModel.Column("id", "bigint", false, null, "auto_increment", "主键"),
                        new SchemaModel.Column("amount", "varchar(64)", true, null, "", "金额")
                ),
                List.of("id"),
                List.of(),
                "订单表",
                null
        );
        SchemaModel.Table tHackLive = new SchemaModel.Table(
                "tmp_manual_hack",
                List.of(new SchemaModel.Column("k", "varchar(32)", true, null, "", "")),
                List.of(),
                List.of(),
                "",
                null
        );

        SchemaBaseline baseline = new SchemaBaseline();
        baseline.setId(1L);
        baseline.setTenantId("1");
        baseline.setInstanceId(10L);
        baseline.setInstanceName("prod-mysql");
        baseline.setDbName("shop");

        SchemaDriftRecord rec = SchemaDriftService.evaluateDriftSnapshot(
                baseline, List.of(tOrdersBase, tAuditBase), List.of(tOrdersLive, tHackLive), "mysql", "tester");

        assertTrue(Boolean.TRUE.equals(rec.getHasDrift()));
        assertEquals(1, rec.getAddedTables());    // audit_log 在基线有、线上缺失
        assertEquals(1, rec.getRemovedTables());  // tmp_manual_hack 线上私自新增
        assertEquals(1, rec.getModifiedTables()); // orders 字段被改
        assertTrue(rec.getDiffSummary().contains("orders"));
        assertTrue(rec.getDiffSummary().contains("tmp_manual_hack"));
        assertFalse(rec.getDiffDdl().isBlank());
    }

    @Test
    void f14_batchReleaseAggregateStatusComputesAccurately() {
        BatchReleaseItem a = new BatchReleaseItem();
        a.setStatus("EXECUTED");
        BatchReleaseItem b = new BatchReleaseItem();
        b.setStatus("EXECUTED");
        assertEquals("COMPLETED", BatchReleaseService.computeAggregateStatus(List.of(a, b)));

        b.setStatus("FAILED");
        assertEquals("PARTIAL_FAILED", BatchReleaseService.computeAggregateStatus(List.of(a, b)));

        a.setStatus("REJECTED");
        assertEquals("FAILED", BatchReleaseService.computeAggregateStatus(List.of(a, b)));

        a.setStatus("AUDITING");
        b.setStatus("PENDING");
        assertEquals("RUNNING", BatchReleaseService.computeAggregateStatus(List.of(a, b)));
    }

    @Test
    void f15_gitOpsSignatureVerificationAndSqlExtraction() throws Exception {
        String secret = "pacer-gitops-top-secret";
        String body = "{\"pull_request\":{\"number\":42,\"body\":\"本次变更：\\n```sql\\nALTER TABLE users ADD COLUMN age INT DEFAULT 0;\\n```\"}}";

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder("sha256=");
        for (byte b : digest) hex.append(String.format("%02x", b));

        assertTrue(GitOpsService.verifyGitHubSignature(secret, body, hex.toString()));
        assertFalse(GitOpsService.verifyGitHubSignature(secret, body, "sha256=deadbeef"));
        assertFalse(GitOpsService.verifyGitHubSignature("wrong", body, hex.toString()));

        JsonNode root = objectMapper.readTree(body);
        String sql = GitOpsService.extractSqlFromPayload(root, root.path("pull_request").path("body").asText());
        assertEquals("ALTER TABLE users ADD COLUMN age INT DEFAULT 0;", sql);
    }

    @Test
    void f16_slowQueryFingerprintAndHeuristics() {
        String fp1 = SlowQueryService.normalizeFingerprint("SELECT * FROM orders WHERE user_id = 12345 AND status = 'PAID'");
        String fp2 = SlowQueryService.normalizeFingerprint("SELECT * FROM orders WHERE user_id = 99999 AND status = 'PENDING'");
        assertEquals(fp1, fp2);

        List<String> advice = SlowQueryService.buildHeuristicAdvice(
                "SELECT * FROM orders WHERE name LIKE '%foo%' ORDER BY created_at",
                Map.of("fullScan", true));
        assertTrue(advice.size() >= 3);
        assertTrue(advice.stream().anyMatch(s -> s.contains("SELECT *")));
        assertTrue(advice.stream().anyMatch(s -> s.contains("LIKE '%")));
    }

    @Test
    void f17_multiEngineValidationAndReadOnlyGuards() {
        // SQL Server URL 白名单校验与危险属性拦截
        String mssql = JdbcUrlSecurityValidator.buildSafeJdbcUrl("sqlserver", "10.0.0.10", 1433, "erp");
        assertTrue(mssql.startsWith("jdbc:sqlserver://10.0.0.10:1433;databaseName=erp"));
        assertThrows(BusinessException.class, () ->
                JdbcUrlSecurityValidator.sanitizeJdbcUrl("sqlserver", "jdbc:sqlserver://10.0.0.10:1433;integratedSecurity=true"));

        // ClickHouse / MongoDB / Redis 安全构造
        assertEquals("http://10.0.0.20:8123/analytics",
                JdbcUrlSecurityValidator.buildSafeJdbcUrl("clickhouse", "10.0.0.20", 8123, "analytics"));
        assertEquals("mongodb://10.0.0.21:27017/crm",
                JdbcUrlSecurityValidator.buildSafeJdbcUrl("mongodb", "10.0.0.21", 27017, "crm"));
        assertEquals("redis://10.0.0.22:6379/2",
                JdbcUrlSecurityValidator.buildSafeJdbcUrl("redis", "10.0.0.22", 6379, "2"));

        // ClickHouse 只读校验
        assertDoesNotThrow(() -> NoSqlReadOnlyQueryService.validateClickHouseReadOnlySql("SELECT count() FROM events"));
        assertThrows(BusinessException.class, () ->
                NoSqlReadOnlyQueryService.validateClickHouseReadOnlySql("DROP TABLE events"));

        // Redis 只读白名单校验
        List<String> okRedis = NoSqlReadOnlyQueryService.parseAndValidateRedisCommand("hgetall user:1001");
        assertEquals("HGETALL", okRedis.get(0));
        assertThrows(BusinessException.class, () ->
                NoSqlReadOnlyQueryService.parseAndValidateRedisCommand("FLUSHALL"));
        assertThrows(BusinessException.class, () ->
                NoSqlReadOnlyQueryService.parseAndValidateRedisCommand("SET foo bar"));

        // MongoDB 只读校验
        assertDoesNotThrow(() -> NoSqlReadOnlyQueryService.parseAndValidateMongoQuery(
                objectMapper, "{\"collection\":\"users\",\"operation\":\"find\",\"filter\":{\"active\":true},\"limit\":10}"));
        assertThrows(BusinessException.class, () -> NoSqlReadOnlyQueryService.parseAndValidateMongoQuery(
                objectMapper, "{\"collection\":\"users\",\"operation\":\"delete\",\"filter\":{}}"));
        assertThrows(BusinessException.class, () -> NoSqlReadOnlyQueryService.parseAndValidateMongoQuery(
                objectMapper, "{\"collection\":\"users\",\"operation\":\"find\",\"filter\":{\"$where\":\"sleep(5000)\"}}"));
    }

    @Test
    void f18_timeWindowPolicyEvaluatesBlackoutWeekdaysAndOvernightWindows() {
        DbInstance prod = new DbInstance();
        prod.setId(99L);
        prod.setEnv("PROD");

        // 1. 常规工作时间窗 + 国庆封网区间
        TimeWindowPolicy p1 = new TimeWindowPolicy();
        p1.setPolicyName("生产变更窗口");
        p1.setScopeType("ENV");
        p1.setScopeValue("PROD");
        p1.setActionScope("CHANGE");
        p1.setAllowedDays("1,2,3,4,5");
        p1.setAllowedStartTime("09:00");
        p1.setAllowedEndTime("18:00");
        p1.setBlackoutDates("2026-10-01~2026-10-07,2026-11-11");
        p1.setEnabled(true);

        // 周三上午 10:30 允许
        TimeWindowService.WindowCheckResult ok = TimeWindowService.evaluatePolicies(
                List.of(p1), prod, "CHANGE", LocalDateTime.of(2026, 9, 16, 10, 30));
        assertTrue(ok.isAllowed());

        // 周三晚上 20:00 拦截
        TimeWindowService.WindowCheckResult outsideHour = TimeWindowService.evaluatePolicies(
                List.of(p1), prod, "CHANGE", LocalDateTime.of(2026, 9, 16, 20, 0));
        assertFalse(outsideHour.isAllowed());

        // 周六拦截
        TimeWindowService.WindowCheckResult weekend = TimeWindowService.evaluatePolicies(
                List.of(p1), prod, "CHANGE", LocalDateTime.of(2026, 9, 19, 10, 0));
        assertFalse(weekend.isAllowed());

        // 国庆封网日拦截
        assertTrue(TimeWindowService.isBlackoutDate(p1.getBlackoutDates(), LocalDate.of(2026, 10, 3)));
        TimeWindowService.WindowCheckResult holiday = TimeWindowService.evaluatePolicies(
                List.of(p1), prod, "CHANGE", LocalDateTime.of(2026, 10, 1, 10, 0));
        assertFalse(holiday.isAllowed());

        // actionScope=CHANGE 时不影响 QUERY
        TimeWindowService.WindowCheckResult queryAllowed = TimeWindowService.evaluatePolicies(
                List.of(p1), prod, "QUERY", LocalDateTime.of(2026, 10, 1, 20, 0));
        assertTrue(queryAllowed.isAllowed());

        // 2. 跨午夜维护窗 22:00 ~ 06:00
        TimeWindowPolicy overnight = new TimeWindowPolicy();
        overnight.setPolicyName("凌晨低峰维护窗");
        overnight.setScopeType("INSTANCE");
        overnight.setScopeValue("99");
        overnight.setActionScope("ALL");
        overnight.setAllowedDays("1,2,3,4,5,6,7");
        overnight.setAllowedStartTime("22:00");
        overnight.setAllowedEndTime("06:00");
        overnight.setEnabled(true);

        assertTrue(TimeWindowService.evaluatePolicies(List.of(overnight), prod, "CHANGE",
                LocalDateTime.of(2026, 9, 16, 23, 30)).isAllowed());
        assertTrue(TimeWindowService.evaluatePolicies(List.of(overnight), prod, "CHANGE",
                LocalDateTime.of(2026, 9, 17, 2, 15)).isAllowed());
        assertFalse(TimeWindowService.evaluatePolicies(List.of(overnight), prod, "CHANGE",
                LocalDateTime.of(2026, 9, 17, 14, 0)).isAllowed());
    }
}
