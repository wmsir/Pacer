package com.wmdb;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.OmniEnterpriseFlagshipController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.*;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V17 全域旗舰企业治理单元测试套件（26 项 JUnit 5 测试覆盖 PII 零明文自动探查、角色脱敏同屏预演、
 * 离线 HTML/SVG 与 Markdown 数据字典、动态过滤与只读 GraphQL Data API、SSRF+HMAC 出站 Webhook 与死信重放、
 * 事务自动回滚沙盒 SQL 单元测试、SARIF 2.1.0 & JUnit XML、AI DBA Schema-RAG Top-K 与字面量剥离、以及控制器 401 鉴权守卫）
 */
class OmniGovPiiWebhookSarifTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private PiiDiscoveryFindingMapper piiFindingMapper;
    private DataChangeWebhookMapper webhookMapper;
    private SqlUnitTestCaseMapper sqlUnitTestMapper;
    private PublishedDataApiMapper dataApiMapper;
    private DataMaskingRuleMapper dataMaskingRuleMapper;
    private ColumnLineageEdgeMapper lineageEdgeMapper;
    private SysUserMapper sysUserMapper;

    private DbInstanceService dbInstanceService;
    private DbInstanceMapper dbInstanceMapper;
    private TargetDataSourceManager targetDataSourceManager;
    private DataMaskingRuleService dataMaskingRuleService;
    private MaskingEngine maskingEngine;
    private SensitiveRowBudgetService sensitiveRowBudgetService;
    private OutboundUrlValidator outboundUrlValidator;
    private DbCredentialCrypto dbCredentialCrypto;
    private PrivilegeGuard privilegeGuard;

    private PiiDiscoveryAndCatalogService piiCatalogService;
    private WebhookAndGraphqlApiService webhookApiService;

    private SysUser secAdminUser;
    private SysUser devUser;
    private DbInstance prodMysql;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");
        SecurityContextHolder.clearContext();

        piiFindingMapper = mock(PiiDiscoveryFindingMapper.class);
        webhookMapper = mock(DataChangeWebhookMapper.class);
        sqlUnitTestMapper = mock(SqlUnitTestCaseMapper.class);
        dataApiMapper = mock(PublishedDataApiMapper.class);
        dataMaskingRuleMapper = mock(DataMaskingRuleMapper.class);
        lineageEdgeMapper = mock(ColumnLineageEdgeMapper.class);
        sysUserMapper = mock(SysUserMapper.class);

        dbInstanceService = mock(DbInstanceService.class);
        dbInstanceMapper = mock(DbInstanceMapper.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);
        dataMaskingRuleService = mock(DataMaskingRuleService.class);
        maskingEngine = new MaskingEngine();
        sensitiveRowBudgetService = mock(SensitiveRowBudgetService.class);
        outboundUrlValidator = new OutboundUrlValidator();
        dbCredentialCrypto = DbCredentialCrypto.forKey("PacerV17OmniUnitTestStrongAesKey_2027!");
        privilegeGuard = new PrivilegeGuard(sysUserMapper);

        piiCatalogService = new PiiDiscoveryAndCatalogService(
                piiFindingMapper,
                dataMaskingRuleMapper,
                dataMaskingRuleService,
                lineageEdgeMapper,
                dbInstanceService,
                targetDataSourceManager,
                maskingEngine,
                privilegeGuard);

        webhookApiService = new WebhookAndGraphqlApiService(
                dataApiMapper,
                webhookMapper,
                sqlUnitTestMapper,
                dbInstanceService,
                dbInstanceMapper,
                targetDataSourceManager,
                dataMaskingRuleService,
                maskingEngine,
                sensitiveRowBudgetService,
                outboundUrlValidator,
                dbCredentialCrypto,
                null,
                objectMapper);
        webhookApiService.setClock(Clock.fixed(Instant.parse("2027-01-02T09:00:00Z"), ZoneOffset.UTC));

        secAdminUser = SysUser.builder()
                .id(10L).tenantId("1").username("sec_admin").realName("安全管理员")
                .role("DBA,ADMIN,SECURITY_ADMIN").status(1).build();
        devUser = SysUser.builder()
                .id(20L).tenantId("1").username("dev_chen").realName("陈研发")
                .role("DEV,USER").status(1).build();

        prodMysql = DbInstance.builder()
                .id(101L).tenantId("1").name("生产核心交易库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.21:3306/trade?useSSL=false")
                .username("pacer_ro").databaseName("trade").env("PROD").status("APPROVED").build();

        when(dbInstanceService.requireInstanceAccess(eq(101L), any())).thenReturn(prodMysql);
        when(dbInstanceService.resolvePassword(any())).thenReturn("secret_pwd");
        when(dbInstanceMapper.selectById(101L)).thenReturn(prodMysql);
        when(dataMaskingRuleService.listActiveRulesForInstance(anyLong())).thenReturn(Collections.emptyList());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. V17 迁移 SQL 与 3 个新实体字段对齐校验
    // =========================================================================

    @Test
    void t01_v17MigrationAndModelsMatchDualMysqlH2Rules() throws Exception {
        Path v17Path = Paths.get("src/main/resources/db/migration/V17__p9_omni_competitor_flagship.sql");
        if (!Files.isRegularFile(v17Path)) {
            v17Path = Paths.get("backend/src/main/resources/db/migration/V17__p9_omni_competitor_flagship.sql");
        }
        assertTrue(Files.isRegularFile(v17Path), "V17 migration SQL must exist");
        String sql = Files.readString(v17Path, StandardCharsets.UTF_8);
        String ddlNoComments = sql.replaceAll("(?m)^\\s*--.*$", "");
        assertFalse(ddlNoComments.matches("(?is).*\\bJSON\\b.*"),
                "V17 migration must NOT use vendor JSON column types for MySQL + H2 compatibility");

        Map<Class<?>, List<String>> expectedFields = Map.of(
                PiiDiscoveryFinding.class, List.of("id", "tenantId", "instanceId", "dbName", "tableName",
                        "columnName", "dataType", "detectedPiiType", "confidenceScore", "evidenceSummary",
                        "recommendedMaskType", "boundRuleId", "status", "scannedAt"),
                DataChangeWebhook.class, List.of("id", "tenantId", "webhookCode", "title", "eventTopics",
                        "targetUrl", "hmacSecretEnc", "customHeadersJson", "retryMax", "enabled",
                        "successCount", "failureCount", "lastStatusCode", "lastDeadLetterJson",
                        "lastTriggeredAt", "createdAt", "updatedAt"),
                SqlUnitTestCase.class, List.of("id", "tenantId", "suiteName", "caseName", "instanceId",
                        "dbName", "setupSql", "actSql", "assertionMode", "expectedJson",
                        "lastStatus", "lastDurationMs", "lastMessage", "lastRunAt", "createdAt")
        );

        for (Map.Entry<Class<?>, List<String>> e : expectedFields.entrySet()) {
            Class<?> cls = e.getKey();
            TableName tn = cls.getAnnotation(TableName.class);
            assertNotNull(tn, cls.getSimpleName() + " must have @TableName");
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + tn.value()));
            Field idField = cls.getDeclaredField("id");
            TableId tid = idField.getAnnotation(TableId.class);
            assertNotNull(tid);
            assertEquals(IdType.AUTO, tid.type());
            for (String fName : e.getValue()) {
                assertNotNull(cls.getDeclaredField(fName), cls.getSimpleName() + " missing field " + fName);
            }
        }
    }

    // =========================================================================
    // 2. PII 确定性检测算法与零明文全库扫描 & 一键绑定（7 项测试）
    // =========================================================================

    @Test
    void t02_cnIdCard18Iso7064Mod112Validator() {
        // 110101199003077758 -> valid ISO 7064 Mod 11-2 checksum '8'
        assertTrue(PiiDiscoveryAndCatalogService.isValidCnIdCard18("110101199003077758"));
        // 11010519491231002X -> valid ISO 7064 Mod 11-2 checksum 'X' (and lowercase 'x')
        assertTrue(PiiDiscoveryAndCatalogService.isValidCnIdCard18("11010519491231002X"));
        assertTrue(PiiDiscoveryAndCatalogService.isValidCnIdCard18("11010519491231002x"));

        // Wrong check digit
        assertFalse(PiiDiscoveryAndCatalogService.isValidCnIdCard18("110101199003077759"));
        // Impossible calendar date Feb 30
        assertFalse(PiiDiscoveryAndCatalogService.isValidCnIdCard18("110101199002307754"));
        // Non-ID 18-digit order serial
        assertFalse(PiiDiscoveryAndCatalogService.isValidCnIdCard18("990000202600001234"));
    }

    @Test
    void t03_bankCardLuhnMod10Validator() {
        // Valid 16-digit Visa & 19-digit UnionPay Luhn numbers
        assertTrue(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("4532015112830366"));
        assertTrue(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("4532-0151-1283-0366"));
        assertTrue(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("6222021234567890128"));

        // Tampered Luhn check digit
        assertFalse(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("4532015112830367"));
        // All-identical digits
        assertFalse(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("4444444444444440".replace('0', '4')));
        // Valid 18-digit CN ID card must never be misclassified as a bank card
        assertFalse(PiiDiscoveryAndCatalogService.isValidBankCardLuhn("61010219920512001X"));
    }

    @Test
    void t04_mobileEmailAndHighEntropyJwtAkskDetectors() {
        assertTrue(PiiDiscoveryAndCatalogService.isValidMobilePhone("13812345678"));
        assertTrue(PiiDiscoveryAndCatalogService.isValidMobilePhone("+86 18900001111"));
        assertFalse(PiiDiscoveryAndCatalogService.isValidMobilePhone("10086"));

        assertTrue(PiiDiscoveryAndCatalogService.isValidEmail("sec.ops+tag@enterprise.com.cn"));
        assertFalse(PiiDiscoveryAndCatalogService.isValidEmail("not-an-email@localhost"));

        String jwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4ifQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c";
        assertTrue(PiiDiscoveryAndCatalogService.isHighEntropySecretOrJwt(jwt));
        assertTrue(PiiDiscoveryAndCatalogService.isHighEntropySecretOrJwt("AKIAIOSFODNN7EXAMPLE"));
        assertTrue(PiiDiscoveryAndCatalogService.isHighEntropySecretOrJwt("sk-Proj9AbCdEfGhIjKlMnOpQrStUvWxYz123456"));
        assertFalse(PiiDiscoveryAndCatalogService.isHighEntropySecretOrJwt("normal_order_status_completed"));
    }

    @Test
    void t05_scanInstancePiiColumnsCaps50RowsAndNeverStoresRawPii() throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        Statement sampleSt = mock(Statement.class);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.getMetaData()).thenReturn(md);
        when(conn.createStatement()).thenReturn(sampleSt);

        ResultSet tablesRs = mockMapResultSet(List.of("TABLE_NAME"),
                List.of(Map.of("TABLE_NAME", "customer_profile")));
        when(md.getTables(eq("trade"), isNull(), eq("%"), any())).thenReturn(tablesRs);

        ResultSet colsRs = mockMapResultSet(
                List.of("COLUMN_NAME", "TYPE_NAME", "REMARKS"),
                List.of(
                        Map.of("COLUMN_NAME", "id", "TYPE_NAME", "BIGINT", "REMARKS", "主键"),
                        Map.of("COLUMN_NAME", "mobile_no", "TYPE_NAME", "VARCHAR", "REMARKS", "客户手机号"),
                        Map.of("COLUMN_NAME", "citizen_id", "TYPE_NAME", "CHAR", "REMARKS", "居民身份证"),
                        Map.of("COLUMN_NAME", "ext_col_01", "TYPE_NAME", "VARCHAR", "REMARKS", "扩展卡号"),
                        Map.of("COLUMN_NAME", "api_token", "TYPE_NAME", "VARCHAR", "REMARKS", "开放凭证")
                ));
        when(md.getColumns(eq("trade"), isNull(), eq("customer_profile"), eq("%"))).thenReturn(colsRs);

        String rawPhone = "13987654321";
        String rawIdCard = "110101199003077758";
        String rawBankCard = "4532015112830366";
        String rawJwt = "eyJhbGciOiJIUzI1NiJ9.eyJ1aWQiOjk5MX0.XyZ1234567890AbCdEfGhIjKlMn";

        ResultSet sampleRs = mockPositionalResultSet(
                List.of("id", "mobile_no", "citizen_id", "ext_col_01", "api_token"),
                List.of(
                        List.of(1L, rawPhone, rawIdCard, rawBankCard, rawJwt),
                        List.of(2L, "13811112222", "11010519491231002X", "4532015112830366", "AKIAIOSFODNN7EXAMPLE")
                ));
        AtomicReference<String> executedSampleSql = new AtomicReference<>();
        when(sampleSt.executeQuery(anyString())).thenAnswer(inv -> {
            executedSampleSql.set(inv.getArgument(0));
            return sampleRs;
        });

        List<PiiDiscoveryFinding> saved = new ArrayList<>();
        AtomicLong seq = new AtomicLong(100L);
        doAnswer(inv -> {
            PiiDiscoveryFinding f = inv.getArgument(0);
            f.setId(seq.getAndIncrement());
            saved.add(f);
            return 1;
        }).when(piiFindingMapper).insert(any(PiiDiscoveryFinding.class));

        // Request 999 sample rows -> must clamp strictly to <= 50!
        Map<String, Object> res = piiCatalogService.scanInstancePiiColumns(secAdminUser, 101L, "trade", 999);

        assertEquals(50, res.get("sampleLimitApplied"));
        verify(sampleSt).setMaxRows(50);
        assertTrue(executedSampleSql.get().endsWith("LIMIT 50"));
        assertEquals(4, saved.size(), "id column must be ignored; 4 PII columns detected");

        String serializedSaved = objectMapper.writeValueAsString(saved);
        assertFalse(serializedSaved.contains(rawPhone), "Raw phone number MUST NEVER be stored");
        assertFalse(serializedSaved.contains(rawIdCard), "Raw ID card MUST NEVER be stored");
        assertFalse(serializedSaved.contains(rawBankCard), "Raw bank card MUST NEVER be stored");
        assertFalse(serializedSaved.contains(rawJwt), "Raw JWT MUST NEVER be stored");

        assertTrue(saved.stream().anyMatch(f -> "mobile_no".equals(f.getColumnName())
                && "PHONE".equals(f.getDetectedPiiType()) && f.getConfidenceScore() >= 90));
        assertTrue(saved.stream().anyMatch(f -> "citizen_id".equals(f.getColumnName())
                && "ID_CARD".equals(f.getDetectedPiiType()) && f.getConfidenceScore() >= 90));
        // Obfuscated column name ext_col_01 still caught by deterministic Luhn check!
        assertTrue(saved.stream().anyMatch(f -> "ext_col_01".equals(f.getColumnName())
                && "BANK_CARD".equals(f.getDetectedPiiType()) && f.getConfidenceScore() >= 80));
        assertTrue(saved.stream().anyMatch(f -> "api_token".equals(f.getColumnName())
                && "SECRET_TOKEN".equals(f.getDetectedPiiType()) && "PASSWORD".equals(f.getRecommendedMaskType())));
    }

    @Test
    void t06_listPiiFindingsAndBatchBindPiiRulesCreatesMaskingRules() {
        PiiDiscoveryFinding f1 = PiiDiscoveryFinding.builder()
                .id(501L).tenantId("1").instanceId(101L).dbName("trade")
                .tableName("customer_profile").columnName("mobile_no").dataType("VARCHAR")
                .detectedPiiType("PHONE").confidenceScore(98).recommendedMaskType("PHONE")
                .status("PENDING").build();
        PiiDiscoveryFinding f2 = PiiDiscoveryFinding.builder()
                .id(502L).tenantId("1").instanceId(101L).dbName("trade")
                .tableName("customer_profile").columnName("api_token").dataType("VARCHAR")
                .detectedPiiType("SECRET_TOKEN").confidenceScore(95).recommendedMaskType("PASSWORD")
                .status("PENDING").build();

        when(piiFindingMapper.selectList(any())).thenReturn(List.of(f1, f2));
        when(piiFindingMapper.selectOne(any())).thenReturn(f1, f2);

        List<PiiDiscoveryFinding> listed = piiCatalogService.listPiiFindings(secAdminUser, 101L, "trade", "PENDING");
        assertEquals(2, listed.size());

        List<DataMaskingRule> createdRules = new ArrayList<>();
        AtomicLong ruleIdSeq = new AtomicLong(900L);
        doAnswer(inv -> {
            DataMaskingRule r = inv.getArgument(0);
            r.setId(ruleIdSeq.getAndIncrement());
            createdRules.add(r);
            return 1;
        }).when(dataMaskingRuleMapper).insert(any(DataMaskingRule.class));

        Map<String, Object> bindRes = piiCatalogService.batchBindPiiRules(secAdminUser, List.of(501L, 502L));
        assertEquals(2, bindRes.get("boundCount"));
        assertEquals(2, createdRules.size());
        assertEquals("PHONE", createdRules.get(0).getRuleType());
        assertEquals("PASSWORD", createdRules.get(1).getRuleType());
        assertEquals("BOUND", f1.getStatus());
        assertEquals(900L, f1.getBoundRuleId());
        assertEquals("BOUND", f2.getStatus());
        assertEquals(901L, f2.getBoundRuleId());
    }

    @Test
    void t07_batchBindAndRoleMaskPreviewRejectUnprivilegedCaller() {
        BusinessException ex1 = assertThrows(BusinessException.class,
                () -> piiCatalogService.batchBindPiiRules(devUser, List.of(501L)));
        assertEquals("A0301", ex1.getCode());

        BusinessException ex2 = assertThrows(BusinessException.class,
                () -> piiCatalogService.previewRoleMaskingDryRun(devUser, 101L, "trade", "SELECT id FROM users", "DEV"));
        assertEquals("A0301", ex2.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t08_previewRoleMaskingDryRunEvaluatesDirectExpressionAndLineageInheritedMasks() throws Exception {
        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .id(1L).instanceId(101L).dbName("trade").tableName("users").columnName("phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        // View v_vip_users.inherited_id_card inherits L4 from users.id_card via column lineage!
        ColumnLineageEdge edge = ColumnLineageEdge.builder()
                .id(11L).tenantId("1").sourceInstanceId(101L).sourceDb("trade")
                .sourceTable("users").sourceColumn("id_card")
                .targetType("VIEW").targetName("v_vip_users").targetColumn("inherited_id_card")
                .inheritedMaskLevel("L4").build();
        when(lineageEdgeMapper.selectList(any())).thenReturn(List.of(edge));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);

        ResultSet rs = mockResultSetWithPhysicalTables(
                List.of("phone", "wrapped_phone", "inherited_id_card"),
                List.of("phone", "", "inherited_id_card"),
                List.of("users", "", "v_vip_users"),
                List.of(List.of("13800138000", "13800138000-VIP", "110101199003077758")));
        when(ps.executeQuery()).thenReturn(rs);

        String previewSql = "SELECT u.phone, CONCAT(u.phone, '-VIP') AS wrapped_phone, v.inherited_id_card "
                + "FROM users u JOIN v_vip_users v ON u.id = v.uid WHERE u.phone LIKE '138%'";
        Map<String, Object> preview = piiCatalogService.previewRoleMaskingDryRun(
                secAdminUser, 101L, "trade", previewSql, "OUTSOURCE_ANALYST");

        assertEquals("OUTSOURCE_ANALYST", preview.get("simulateRoleCode"));
        assertEquals(true, preview.get("strictExternalRolePolicy"));
        assertEquals(true, preview.get("simulatedRoleBlockedBySideChannel"),
                "WHERE u.phone LIKE '138%' must be flagged as a side-channel violation for non-privileged role");

        List<Map<String, Object>> simRows = (List<Map<String, Object>>) preview.get("simulatedRows");
        assertEquals(1, simRows.size());
        assertEquals("138****8000", simRows.get(0).get("phone"), "Direct phone uses PHONE partial mask");
        assertEquals("******", simRows.get(0).get("wrapped_phone"), "CONCAT(phone) upgrades to FULL_MASK");
        assertEquals("******", simRows.get(0).get("inherited_id_card"), "L4 lineage-inherited column is masked");
    }

    // =========================================================================
    // 3. 离线交互式 HTML (内嵌 SVG ER 图) 与 Markdown 数据字典（2 项测试）
    // =========================================================================

    @Test
    void t09_exportDatabaseDictionaryHtmlIncludesOfflineSearchInlineSvgErAndPiiBadges() throws Exception {
        mockDictionaryJdbcMetadata();
        Map<String, Object> res = piiCatalogService.exportDatabaseDictionary(secAdminUser, 101L, "trade", "HTML");

        assertEquals("HTML", res.get("format"));
        assertEquals(2, res.get("tableCount"));
        assertEquals(1, res.get("foreignKeyCount"));
        assertTrue(((Number) res.get("piiColumnCount")).intValue() >= 1);

        String html = String.valueOf(res.get("content"));
        assertTrue(html.startsWith("<!DOCTYPE html>"));
        assertTrue(html.contains("<svg viewBox="), "Must embed inline SVG ER diagram");
        assertTrue(html.contains("class=\"er-fk-edge\""), "Must render foreign key cubic-bezier SVG curve");
        assertTrue(html.contains("PII:PHONE"), "Must render PII badge on buyer_phone");
        assertTrue(html.contains("function filterDict("), "Must embed offline instant search JS");
        assertFalse(html.contains("<script>alert(1)</script>"), "Must HTML-escape malicious table/column remarks");
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
    }

    @Test
    void t10_exportDatabaseDictionaryMarkdownRendersTablesFksIndexesAndPii() throws Exception {
        mockDictionaryJdbcMetadata();
        Map<String, Object> res = piiCatalogService.exportDatabaseDictionary(secAdminUser, 101L, "trade", "MARKDOWN");

        assertEquals("MARKDOWN", res.get("format"));
        assertTrue(String.valueOf(res.get("fileName")).endsWith(".md"));
        String md = String.valueOf(res.get("content"));
        assertTrue(md.contains("# 数据库数据字典：`trade`"));
        assertTrue(md.contains("## 实体外键关系总览"));
        assertTrue(md.contains("| `orders` | `user_id` | `users` | `id` |"));
        assertTrue(md.contains("`PII:PHONE`"));
        assertTrue(md.contains("`idx_orders_user`"));
    }

    // =========================================================================
    // 4. 动态过滤 Data API 与只读 GraphQL 数据网关（5 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t11_dynamicDataApiExecutesPostgrestFiltersBindingAndDynamicMasking() throws Exception {
        String rawToken = "pda_live_scope_token_001";
        PublishedDataApi api = buildSampleOrderDataApi(rawToken, "10.20.0.0/16", 20);
        when(dataApiMapper.selectOne(any())).thenReturn(api);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .id(2L).instanceId(101L).dbName("trade").tableName("orders").columnName("buyer_phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        AtomicReference<String> capturedSql = new AtomicReference<>();
        Map<Integer, Object> boundParams = new LinkedHashMap<>();

        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            capturedSql.set(inv.getArgument(0));
            return ps;
        });
        doAnswer(inv -> {
            boundParams.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ps).setString(anyInt(), anyString());
        doAnswer(inv -> {
            boundParams.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ps).setLong(anyInt(), anyLong());
        doAnswer(inv -> {
            boundParams.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(ps).setInt(anyInt(), anyInt());

        ResultSet rs = mockResultSetWithPhysicalTables(
                List.of("id", "order_no", "buyer_phone", "amount"),
                List.of("id", "order_no", "buyer_phone", "amount"),
                List.of("orders", "orders", "orders", "orders"),
                List.of(List.of(1001L, "ORD-2027-01", "13812349999", 299)));
        when(ps.executeQuery()).thenReturn(rs);

        Map<String, Object> querySpec = new LinkedHashMap<>();
        querySpec.put("selectFields", List.of("id", "order_no", "buyer_phone", "amount"));
        querySpec.put("filters", Map.of(
                "status", Map.of("eq", "PAID"),
                "amount", Map.of("gte", 100, "lte", 5000),
                "region", Map.of("in", List.of("CN", "SG")),
                "order_no", Map.of("like", "ORD-%")
        ));
        querySpec.put("orderBy", "amount DESC");
        querySpec.put("limit", 15);
        querySpec.put("offset", 5);

        Map<String, Object> out = webhookApiService.queryPublishedDataApiDynamic(
                "orders_feed", rawToken, "10.20.8.9", querySpec);

        assertNotNull(capturedSql.get());
        assertFalse(capturedSql.get().contains("PAID"), "Filter values must be bound via ?, NEVER concatenated");
        assertFalse(capturedSql.get().contains("ORD-%"), "LIKE values must be bound via ?");
        assertTrue(capturedSql.get().contains("ORDER BY `amount` DESC LIMIT 15 OFFSET 5"));
        assertEquals(6, boundParams.size());

        List<Map<String, Object>> rows = (List<Map<String, Object>>) out.get("rows");
        assertEquals(1, rows.size());
        assertEquals("138****9999", rows.get(0).get("buyer_phone"), "Dynamic masking must be applied");
        assertEquals(1L, api.getCallCount());
    }

    @Test
    void t12_dynamicDataApiEnforcesScopeTokenIpCidrAndQpsRateLimit() {
        String rawToken = "pda_qps_token_002";
        PublishedDataApi api = buildSampleOrderDataApi(rawToken, "10.20.0.0/16", 2);
        when(dataApiMapper.selectOne(any())).thenReturn(api);

        // Missing token -> A0220
        BusinessException noTok = assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", "", "10.20.1.1", Map.of()));
        assertEquals("A0220", noTok.getCode());

        // Wrong token -> A0301
        BusinessException badTok = assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", "pda_wrong", "10.20.1.1", Map.of()));
        assertEquals("A0301", badTok.getCode());

        // IP outside CIDR -> A0403
        BusinessException badIp = assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", rawToken, "203.0.113.55", Map.of()));
        assertEquals("A0403", badIp.getCode());

        // QPS limit = 2: third call within same fixed clock second must throw A0429
        when(dbInstanceMapper.selectById(101L)).thenReturn(null); // fail fast after passing QPS gate on calls 1 & 2
        assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", rawToken, "10.20.1.1", Map.of()));
        assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", rawToken, "10.20.1.1", Map.of()));
        BusinessException qpsEx = assertThrows(BusinessException.class,
                () -> webhookApiService.queryPublishedDataApiDynamic("orders_feed", rawToken, "10.20.1.1", Map.of()));
        assertEquals("A0429", qpsEx.getCode());
    }

    @Test
    void t13_dynamicDataApiRejectsSqlInjectionIdentifiersOperatorsAndSideChannels() {
        String rawToken = "pda_sqli_guard_003";
        PublishedDataApi api = buildSampleOrderDataApi(rawToken, "*", 50);
        when(dataApiMapper.selectOne(any())).thenReturn(api);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .id(3L).instanceId(101L).dbName("trade").tableName("orders").columnName("buyer_phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        // 1. SQLi in selectFields
        assertThrows(BusinessException.class, () -> webhookApiService.queryPublishedDataApiDynamic(
                "orders_feed", rawToken, "127.0.0.1",
                Map.of("selectFields", List.of("id; DROP TABLE orders--"))));

        // 2. Column not in PublishedDataApi projected whitelist
        BusinessException nonWhitelist = assertThrows(BusinessException.class, () -> webhookApiService.queryPublishedDataApiDynamic(
                "orders_feed", rawToken, "127.0.0.1",
                Map.of("selectFields", List.of("secret_internal_margin"))));
        assertEquals("A0400", nonWhitelist.getCode());

        // 3. Disallowed filter operator
        assertThrows(BusinessException.class, () -> webhookApiService.queryPublishedDataApiDynamic(
                "orders_feed", rawToken, "127.0.0.1",
                Map.of("filters", Map.of("status", Map.of("$where", "1=1")))));

        // 4. Side-channel LIKE probe on masked column buyer_phone -> A0403
        BusinessException sideCh = assertThrows(BusinessException.class, () -> webhookApiService.queryPublishedDataApiDynamic(
                "orders_feed", rawToken, "127.0.0.1",
                Map.of("filters", Map.of("buyer_phone", Map.of("like", "138%")))));
        assertEquals("A0403", sideCh.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t14_graphqlReadOnlyEngineExecutesParameterizedQueryWithVariablesAndMasking() throws Exception {
        String rawToken = "pda_gql_token_004";
        PublishedDataApi api = buildSampleOrderDataApi(rawToken, "*", 50);
        when(dataApiMapper.selectOne(any())).thenReturn(api);

        DataMaskingRule phoneRule = DataMaskingRule.builder()
                .id(4L).instanceId(101L).dbName("trade").tableName("orders").columnName("buyer_phone")
                .ruleType("PHONE").status(1).build();
        when(dataMaskingRuleService.listActiveRulesForInstance(101L)).thenReturn(List.of(phoneRule));

        Connection conn = mock(Connection.class);
        PreparedStatement ps = mock(PreparedStatement.class);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        ResultSet rs = mockResultSetWithPhysicalTables(
                List.of("id", "order_no", "buyer_phone"),
                List.of("id", "order_no", "buyer_phone"),
                List.of("orders", "orders", "orders"),
                List.of(List.of(88L, "ORD-88", "13600007777")));
        when(ps.executeQuery()).thenReturn(rs);

        String gql = """
                # 只读订单 GraphQL 查询
                query FetchPaidOrders($st: String, $minAmt: Int) {
                  paidOrders: orders_feed(where: { status: { eq: $st }, amount: { gte: $minAmt } }, orderBy: "id DESC", limit: 10) {
                    id
                    order_no
                    buyer_phone
                    __typename
                  }
                }
                """;
        Map<String, Object> out = webhookApiService.executePublishedDataApiGraphql(
                rawToken, "10.0.0.1", gql, Map.of("st", "PAID", "minAmt", 50));

        Map<String, Object> data = (Map<String, Object>) out.get("data");
        List<Map<String, Object>> rows = (List<Map<String, Object>>) data.get("paidOrders");
        assertEquals(1, rows.size());
        assertEquals("136****7777", rows.get(0).get("buyer_phone"));
        assertEquals("orders_feed", rows.get(0).get("__typename"));
    }

    @Test
    void t15_graphqlEngineRejectsMutationsSubscriptionsAndIntrospection() {
        BusinessException mutEx = assertThrows(BusinessException.class,
                () -> webhookApiService.executePublishedDataApiGraphql("tok", "1.1.1.1",
                        "mutation { deleteOrder(id: 1) { id } }", Map.of()));
        assertEquals("A0403", mutEx.getCode());

        BusinessException subEx = assertThrows(BusinessException.class,
                () -> webhookApiService.executePublishedDataApiGraphql("tok", "1.1.1.1",
                        "subscription { orderEvents { id } }", Map.of()));
        assertEquals("A0403", subEx.getCode());

        BusinessException introEx = assertThrows(BusinessException.class,
                () -> webhookApiService.executePublishedDataApiGraphql("tok", "1.1.1.1",
                        "query { __schema { types } }", Map.of()));
        assertEquals("A0403", introEx.getCode());
    }

    // =========================================================================
    // 5. SSRF 防护 + AES-GCM 密文 + HMAC-SHA256 出站 Webhook 与死信重放（3 项测试）
    // =========================================================================

    @Test
    void t16_webhookSaveBlocksSsrfAndEncryptsHmacSecret() {
        // Loopback, metadata IP, and plain HTTP must be blocked by real OutboundUrlValidator
        for (String badUrl : List.of(
                "https://127.0.0.1:8443/hook",
                "https://localhost/hook",
                "https://169.254.169.254/latest/meta-data",
                "https://192.168.1.10/hook",
                "http://8.8.8.8/hook")) {
            BusinessException ex = assertThrows(BusinessException.class, () -> webhookApiService.saveWebhook(
                    secAdminUser, Map.of("title", "恶意出口", "targetUrl", badUrl)));
            assertEquals("A0403", ex.getCode(), "Must block SSRF URL: " + badUrl);
        }

        // Valid public IP HTTPS URL passes SSRF check and encrypts HMAC secret
        AtomicReference<DataChangeWebhook> inserted = new AtomicReference<>();
        doAnswer(inv -> {
            DataChangeWebhook w = inv.getArgument(0);
            w.setId(701L);
            inserted.set(w);
            return 1;
        }).when(webhookMapper).insert(any(DataChangeWebhook.class));

        Map<String, Object> savedView = webhookApiService.saveWebhook(secAdminUser, Map.of(
                "title", "工单执行通知",
                "targetUrl", "https://1.1.1.1/pacer/webhook",
                "hmacSecret", "my_top_secret_signing_key_2027",
                "eventTopics", "ticket.executed,pii.found",
                "customHeaders", Map.of("X-Env", "PROD")
        ));

        assertEquals(701L, savedView.get("id"));
        assertEquals(true, savedView.get("hasHmacSecret"));
        assertNotNull(inserted.get());
        assertTrue(inserted.get().getHmacSecretEnc().startsWith(DbCredentialCrypto.GCM_PREFIX),
                "HMAC secret must be encrypted with AES-256-GCM");
        assertNotEquals("my_top_secret_signing_key_2027", inserted.get().getHmacSecretEnc());
    }

    @Test
    void t17_webhookTriggerSignsHmacSha256HeadersAndTracksSuccess() {
        String rawSecret = "whsec_verify_hmac_key_99";
        DataChangeWebhook wh = DataChangeWebhook.builder()
                .id(702L).tenantId("1").webhookCode("wh_ops").title("安全订阅")
                .eventTopics("pii.found,ticket.*")
                .targetUrl("https://1.1.1.1/events")
                .hmacSecretEnc(dbCredentialCrypto.encrypt(rawSecret))
                .customHeadersJson("{\"X-Custom-Source\":\"PacerGov\"}")
                .retryMax(3).enabled(1).successCount(0L).failureCount(0L).build();
        when(webhookMapper.selectList(any())).thenReturn(List.of(wh));

        AtomicReference<String> sentBody = new AtomicReference<>();
        AtomicReference<Map<String, String>> sentHeaders = new AtomicReference<>();
        webhookApiService.setWebhookPoster((url, body, headers) -> {
            sentBody.set(body);
            sentHeaders.set(headers);
            return 202;
        });

        Map<String, Object> res = webhookApiService.triggerWebhookEvent(
                "1", "pii.found", Map.of("instanceId", 101L, "findingsCount", 4));

        assertEquals(1, res.get("succeeded"));
        assertEquals(1L, wh.getSuccessCount());
        assertNotNull(sentHeaders.get());
        assertEquals("pii.found", sentHeaders.get().get("X-Pacer-Event"));
        assertEquals("PacerGov", sentHeaders.get().get("X-Custom-Source"));
        String sig = sentHeaders.get().get("X-Pacer-Signature-256");
        assertTrue(sig != null && sig.startsWith("sha256="));
        assertTrue(WebhookAndGraphqlApiService.verifyWebhookSignature(rawSecret, sentBody.get(), sig));
        assertFalse(WebhookAndGraphqlApiService.verifyWebhookSignature("wrong_secret", sentBody.get(), sig));
    }

    @Test
    void t18_webhookRetriesOn5xxRecordsDeadLetterAndReplaysCleanly() {
        DataChangeWebhook wh = DataChangeWebhook.builder()
                .id(703L).tenantId("1").webhookCode("wh_dlq").title("死信测试")
                .eventTopics("quality.failed")
                .targetUrl("https://1.1.1.1/dlq-endpoint")
                .hmacSecretEnc(dbCredentialCrypto.encrypt("dlq_secret"))
                .retryMax(3).enabled(1).successCount(0L).failureCount(0L).build();
        when(webhookMapper.selectList(any())).thenReturn(List.of(wh));
        when(webhookMapper.selectOne(any())).thenReturn(wh);

        AtomicInteger postCalls = new AtomicInteger(0);
        webhookApiService.setWebhookPoster((url, body, headers) -> {
            postCalls.incrementAndGet();
            return 503;
        });

        Map<String, Object> failRes = webhookApiService.triggerWebhookEvent(
                "1", "quality.failed", Map.of("suite", "nightly_orders", "blockerCount", 2));

        assertEquals(3, postCalls.get(), "Must retry up to retryMax=3 on 5xx");
        assertEquals(1, failRes.get("failed"));
        assertEquals(1L, wh.getFailureCount());
        assertNotNull(wh.getLastDeadLetterJson(), "Failed delivery must record dead-letter JSON");
        assertTrue(wh.getLastDeadLetterJson().contains("nightly_orders"));

        // Downstream recovers -> replayDeadLetter delivers and clears lastDeadLetterJson!
        webhookApiService.setWebhookPoster((url, body, headers) -> 200);
        Map<String, Object> replayRes = webhookApiService.replayDeadLetter(secAdminUser, 703L);
        assertEquals(true, replayRes.get("delivered"));
        assertEquals(true, replayRes.get("replay"));
        assertEquals(1L, wh.getSuccessCount());
        assertNull(wh.getLastDeadLetterJson(), "Successful replay must clear dead-letter record");
    }

    // =========================================================================
    // 6. 事务自动回滚沙盒 SQL 单元测试与 SARIF 2.1.0 / JUnit XML（4 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t19_sqlUnitTestSuiteAlwaysRollsBackTransactionOnPassFailAndSqlError() throws Exception {
        SqlUnitTestCase c1 = SqlUnitTestCase.builder()
                .id(1L).tenantId("1").suiteName("ledger_suite").caseName("scalar_balance_check")
                .instanceId(101L).dbName("trade")
                .setupSql("INSERT INTO accounts (id, balance) VALUES (901, 500)")
                .actSql("SELECT balance FROM accounts WHERE id = 901")
                .assertionMode("EXPECTED_SCALAR").expectedJson("500").build();
        SqlUnitTestCase c2 = SqlUnitTestCase.builder()
                .id(2L).tenantId("1").suiteName("ledger_suite").caseName("zero_negative_balances")
                .instanceId(101L).dbName("trade")
                .actSql("SELECT id FROM accounts WHERE balance < 0")
                .assertionMode("ZERO_ROWS").build();
        SqlUnitTestCase c3 = SqlUnitTestCase.builder()
                .id(3L).tenantId("1").suiteName("ledger_suite").caseName("row_count_mismatch_fail")
                .instanceId(101L).dbName("trade")
                .actSql("SELECT id FROM accounts")
                .assertionMode("EXPECTED_ROW_COUNT").expectedJson("5").build();
        SqlUnitTestCase c4 = SqlUnitTestCase.builder()
                .id(4L).tenantId("1").suiteName("ledger_suite").caseName("syntax_error_case")
                .instanceId(101L).dbName("trade")
                .actSql("SELECT * FROM missing_table")
                .assertionMode("NO_ERROR").build();

        when(sqlUnitTestMapper.selectList(any())).thenReturn(List.of(c1, c2, c3, c4));

        List<Connection> openedConns = new ArrayList<>();
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenAnswer(inv -> {
                    Connection c = mock(Connection.class);
                    when(c.getAutoCommit()).thenReturn(true);
                    Statement st = mock(Statement.class);
                    when(c.createStatement()).thenReturn(st);

                    int idx = openedConns.size();
                    openedConns.add(c);
                    if (idx == 0) {
                        ResultSet rs = mockPositionalResultSet(List.of("balance"), List.of(List.of(500)));
                        when(st.execute(contains("SELECT balance"))).thenReturn(true);
                        when(st.getResultSet()).thenReturn(rs);
                    } else if (idx == 1) {
                        ResultSet rs = mockPositionalResultSet(List.of("id"), List.of());
                        when(st.execute(anyString())).thenReturn(true);
                        when(st.getResultSet()).thenReturn(rs);
                    } else if (idx == 2) {
                        ResultSet rs = mockPositionalResultSet(List.of("id"), List.of(List.of(1L), List.of(2L)));
                        when(st.execute(anyString())).thenReturn(true);
                        when(st.getResultSet()).thenReturn(rs);
                    } else {
                        when(st.execute(anyString())).thenThrow(new SQLException("Table does not exist"));
                    }
                    return c;
                });

        Map<String, Object> suiteRes = webhookApiService.runSqlUnitTestSuite(secAdminUser, "ledger_suite", 101L);

        assertEquals(4, suiteRes.get("totalCases"));
        assertEquals(2, suiteRes.get("passedCases"));
        assertEquals(1, suiteRes.get("failedCases"));
        assertEquals(1, suiteRes.get("errorCases"));
        assertEquals(false, suiteRes.get("allPassed"));
        assertEquals(true, suiteRes.get("rolledBackAll"));

        // Every single test case connection MUST enter manual transaction, NEVER commit, and ALWAYS rollback!
        assertEquals(4, openedConns.size());
        for (Connection conn : openedConns) {
            InOrder inOrder = inOrder(conn);
            inOrder.verify(conn).setAutoCommit(false);
            inOrder.verify(conn).rollback();
            verify(conn, never()).commit();
        }
    }

    @Test
    void t20_sqlUnitTestRejectsImplicitCommitHighRiskDdl() {
        for (String dangerous : List.of(
                "DROP DATABASE trade",
                "TRUNCATE TABLE orders",
                "GRANT ALL ON *.* TO 'x'@'%'",
                "SELECT * INTO OUTFILE '/tmp/x' FROM users")) {
            BusinessException ex = assertThrows(BusinessException.class, () -> webhookApiService.saveSqlUnitTest(
                    secAdminUser, Map.of(
                            "suiteName", "sec_suite",
                            "caseName", "bad_case",
                            "instanceId", 101L,
                            "dbName", "trade",
                            "actSql", dangerous)));
            assertEquals("A0403", ex.getCode());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void t21_exportLintSarif210ProducesOasisCompliantJson() {
        String sql = "SELECT id FROM orders WHERE id = 1;\n"
                + "UPDATE orders SET status = 'CANCELLED';\n"
                + "SELECT * FROM orders WHERE remark LIKE '%urgent';";
        Map<String, Object> sarif = webhookApiService.exportLintSarif210(
                secAdminUser, sql, "mysql", "migrations/V2027__order_patch.sql");

        assertEquals(WebhookAndGraphqlApiService.SARIF_210_SCHEMA, sarif.get("$schema"));
        assertEquals("2.1.0", sarif.get("version"));
        List<Map<String, Object>> runs = (List<Map<String, Object>>) sarif.get("runs");
        assertEquals(1, runs.size());

        Map<String, Object> tool = (Map<String, Object>) runs.get(0).get("tool");
        Map<String, Object> driver = (Map<String, Object>) tool.get("driver");
        assertEquals("PacerSqlAudit", driver.get("name"));

        List<Map<String, Object>> results = (List<Map<String, Object>>) runs.get(0).get("results");
        assertTrue(results.size() >= 2, "Should report DML_NO_WHERE and DQL_FORBID_SELECT_STAR/LEADING_WILDCARD");
        assertTrue(results.stream().anyMatch(r -> "DML_NO_WHERE".equals(r.get("ruleId")) && "error".equals(r.get("level"))));

        Map<String, Object> dmlNoWhere = results.stream()
                .filter(r -> "DML_NO_WHERE".equals(r.get("ruleId"))).findFirst().orElseThrow();
        List<Map<String, Object>> locs = (List<Map<String, Object>>) dmlNoWhere.get("locations");
        Map<String, Object> phys = (Map<String, Object>) locs.get(0).get("physicalLocation");
        Map<String, Object> art = (Map<String, Object>) phys.get("artifactLocation");
        Map<String, Object> reg = (Map<String, Object>) phys.get("region");
        assertEquals("migrations/V2027__order_patch.sql", art.get("uri"));
        assertEquals(2, reg.get("startLine"), "Second statement starts on line 2");
    }

    @Test
    void t22_exportUnitTestsJunitXmlProducesWellFormedEscapedXml() throws Exception {
        List<SqlUnitTestCase> cases = List.of(
                SqlUnitTestCase.builder().id(1L).suiteName("ci_suite").caseName("pass_case")
                        .lastStatus("PASSED").lastDurationMs(45L).build(),
                SqlUnitTestCase.builder().id(2L).suiteName("ci_suite").caseName("fail_with_xml_chars_<>&\"")
                        .lastStatus("FAILED").lastDurationMs(120L)
                        .lastMessage("Expected <0> & \"OK\" but got 3 > 0").build(),
                SqlUnitTestCase.builder().id(3L).suiteName("ci_suite").caseName("pending_case")
                        .lastStatus(null).build()
        );
        when(sqlUnitTestMapper.selectList(any())).thenReturn(cases);

        String xml = webhookApiService.exportUnitTestsJunitXml(secAdminUser, "ci_suite");
        assertTrue(xml.contains("<testsuite name=\"ci_suite\""));
        assertTrue(xml.endsWith("</testsuite>"));

        // Must parse cleanly with strict XML DOM parser!
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
        Element root = doc.getDocumentElement();
        assertEquals("testsuite", root.getTagName());
        assertEquals("3", root.getAttribute("tests"));
        assertEquals("1", root.getAttribute("failures"));
        assertEquals("1", root.getAttribute("skipped"));
        assertEquals(3, root.getElementsByTagName("testcase").getLength());
    }

    // =========================================================================
    // 7. AI DBA Schema-RAG Top-K 选表与出站强制字面量脱敏（2 项测试）
    // =========================================================================

    @Test
    void t23_aiDbaServiceSelectTopKRelevantTablesSchemaRag() {
        List<AiDbaService.TableRagCandidate> candidates = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            candidates.add(new AiDbaService.TableRagCandidate(
                    "misc_archive_log_" + i, List.of("id", "created_at"), "历史归档流水", "- 表 misc_archive_log_" + i + " (id BIGINT)"));
        }
        candidates.add(new AiDbaService.TableRagCandidate(
                "trade_orders", List.of("id", "buyer_id", "pay_amount"), "交易订单主表", "- 表 trade_orders (id BIGINT, buyer_id BIGINT, pay_amount DECIMAL /*交易订单主表*/)"));
        candidates.add(new AiDbaService.TableRagCandidate(
                "refund_disputes", List.of("id", "order_id", "refund_reason"), "退款纠纷记录", "- 表 refund_disputes (id BIGINT, order_id BIGINT, refund_reason VARCHAR /*退款纠纷记录*/)"));
        candidates.add(new AiDbaService.TableRagCandidate(
                "merchant_settlement", List.of("id", "settle_bank_no"), "商户清结算账单", "- 表 merchant_settlement (id BIGINT, settle_bank_no VARCHAR /*商户清结算账单*/)"));

        String query = "SELECT o.id FROM trade_orders o WHERE o.pay_amount > 100 -- 同时排查退款纠纷与清结算账单关联慢查询";
        List<AiDbaService.TableRagCandidate> top3 = AiDbaService.selectTopKRelevantTables(query, candidates, 3);
        assertEquals(3, top3.size());
        List<String> topNames = top3.stream().map(AiDbaService.TableRagCandidate::tableName).toList();
        assertEquals("trade_orders", topNames.get(0), "Explicit SQL FROM table must rank #1");
        assertTrue(topNames.contains("refund_disputes"), "Chinese comment match must rank into Top-3");
        assertTrue(topNames.contains("merchant_settlement"), "Chinese comment match must rank into Top-3");
    }

    @Test
    void t24_aiDbaServiceMandatorilyStripsSqlLiteralsBeforeExternalLlm() {
        AiService aiService = mock(AiService.class);
        AtomicReference<String> outboundPrompt = new AtomicReference<>();
        when(aiService.callLlm(anyString(), anyString())).thenAnswer(inv -> {
            outboundPrompt.set(inv.getArgument(1));
            return "建议为 phone 与 id_card 建立哈希索引";
        });

        AiDbaService aiDbaService = new AiDbaService(aiService);
        String rawQuestionWithSecrets = "SELECT * FROM users WHERE phone = '13800138000' "
                + "AND id_card = '110101199003077758' AND secret_note = 'CustomerPrivateLiteral99'";
        aiDbaService.askDatabaseQuestion(rawQuestionWithSecrets);

        assertNotNull(outboundPrompt.get());
        assertFalse(outboundPrompt.get().contains("13800138000"), "Phone literal must be stripped before LLM call");
        assertFalse(outboundPrompt.get().contains("110101199003077758"), "ID card literal must be stripped before LLM call");
        assertFalse(outboundPrompt.get().contains("CustomerPrivateLiteral99"), "String literal must be stripped before LLM call");
    }

    // =========================================================================
    // 8. OmniEnterpriseFlagshipController 鉴权守卫 (401 A0220) 与全路由委托校验（2 项测试）
    // =========================================================================

    @Test
    void t25_omniControllerEnforces401A0220OnEveryManagementEndpointWhenUnauthenticated() {
        OmniEnterpriseFlagshipController controller = new OmniEnterpriseFlagshipController(
                mock(ShardFederationService.class),
                mock(AshAndIndexSimulatorService.class),
                mock(StorageBloatAdvisorService.class),
                mock(PostgresLogicalDecodingParser.class),
                piiCatalogService,
                webhookApiService,
                privilegeGuard);

        SecurityContextHolder.clearContext();

        List<Runnable> protectedCalls = List.of(
                () -> controller.listShardGroups(false),
                () -> controller.saveShardGroup(Map.of()),
                () -> controller.deleteShardGroup(1L, null, null),
                () -> controller.deleteShardGroupByPath(1L),
                () -> controller.queryShardGroup(1L, Map.of()),
                () -> controller.rolloutShardGroup(1L, Map.of()),
                () -> controller.controlShardRollout(1L, Map.of()),
                () -> controller.getAshTimeline(101L, 30),
                () -> controller.captureAshSample(Map.of()),
                () -> controller.listIndexWhatIfExperiments(101L),
                () -> controller.simulateHypotheticalIndex(Map.of()),
                () -> controller.toggleInvisibleIndexCanary(Map.of()),
                () -> controller.forecastStorageAndRedundant(Map.of()),
                () -> controller.decodePgLogical(Map.of()),
                () -> controller.generateFlashbackUndo(Map.of()),
                () -> controller.listPiiFindings(101L, "trade", null),
                () -> controller.runPiiScan(Map.of()),
                () -> controller.bindPiiRules(Map.of()),
                () -> controller.previewRoleMasking(Map.of()),
                () -> controller.exportDataDictionary(Map.of()),
                () -> controller.listWebhooks(false),
                () -> controller.saveWebhook(Map.of()),
                () -> controller.deleteWebhook(1L, null),
                () -> controller.testWebhook(1L, Map.of()),
                () -> controller.replayWebhookDeadLetter(1L),
                () -> controller.listSqlUnitTests("s", 101L),
                () -> controller.saveSqlUnitTest(Map.of()),
                () -> controller.runSqlUnitTestSuite(Map.of()),
                () -> controller.exportLintSarif(Map.of()),
                () -> controller.exportJunitXml("s")
        );

        for (Runnable call : protectedCalls) {
            BusinessException ex = assertThrows(BusinessException.class, call::run);
            assertEquals("A0220", ex.getCode(), "Every management endpoint MUST return 401 code=A0220 when unauthenticated");
        }
    }

    @Test
    void t26_omniControllerRoutesDelegateCleanlyAcrossAllFlagshipServices() {
        ShardFederationService shardSvc = mock(ShardFederationService.class);
        AshAndIndexSimulatorService ashSvc = mock(AshAndIndexSimulatorService.class);
        StorageBloatAdvisorService bloatSvc = mock(StorageBloatAdvisorService.class);
        PostgresLogicalDecodingParser pgLogicalSvc = mock(PostgresLogicalDecodingParser.class);

        when(sysUserMapper.selectOne(any())).thenReturn(secAdminUser);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("sec_admin", null, Collections.emptyList()));

        OmniEnterpriseFlagshipController controller = new OmniEnterpriseFlagshipController(
                shardSvc, ashSvc, bloatSvc, pgLogicalSvc, piiCatalogService, webhookApiService, privilegeGuard);

        when(shardSvc.listShardGroups(eq(secAdminUser), eq(true))).thenReturn(List.of(Map.of("groupCode", "orders_shard")));
        when(ashSvc.getAshTimeline(eq(secAdminUser), eq(101L), eq(15))).thenReturn(Map.of("buckets", List.of()));
        when(bloatSvc.analyzeForecastAndRedundantIndexes(eq(secAdminUser), anyMap())).thenReturn(Map.of("daysToFull", 120));
        when(pgLogicalSvc.decodeLogicalPayload(eq(secAdminUser), anyMap())).thenReturn(Map.of("events", List.of()));
        when(pgLogicalSvc.generateUnifiedFlashbackUndo(eq(secAdminUser), anyMap())).thenReturn(Map.of("undoSql", "DELETE FROM t WHERE id=1;"));

        Result<List<Map<String, Object>>> rShards = controller.listShardGroups(true);
        assertEquals("00000", rShards.getCode());
        assertEquals(1, rShards.getData().size());

        Result<Map<String, Object>> rAsh = controller.getAshTimeline(101L, 15);
        assertEquals("00000", rAsh.getCode());

        Result<Map<String, Object>> rForecast = controller.forecastStorageAndRedundant(Map.of("instanceId", 101L));
        assertEquals(120, rForecast.getData().get("daysToFull"));

        Result<Map<String, Object>> rUndo = controller.generateFlashbackUndo(Map.of("events", List.of()));
        assertEquals("DELETE FROM t WHERE id=1;", rUndo.getData().get("undoSql"));

        Result<Map<String, Object>> rSarif = controller.exportLintSarif(Map.of("sql", "DELETE FROM orders;", "dbType", "mysql"));
        assertEquals("2.1.0", rSarif.getData().get("version"));

        HttpServletRequest httpReq = mock(HttpServletRequest.class);
        when(httpReq.getRemoteAddr()).thenReturn("10.0.0.5");
        BusinessException missingScope = assertThrows(BusinessException.class,
                () -> controller.queryDataApiDynamic("missing_api", Map.of(), null, null, httpReq));
        assertEquals("A0404", missingScope.getCode());
    }

    // =========================================================================
    // Mock JDBC ResultSet 构造辅助
    // =========================================================================

    private void mockDictionaryJdbcMetadata() throws Exception {
        Connection conn = mock(Connection.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.getMetaData()).thenReturn(md);

        ResultSet tablesRs = mockMapResultSet(
                List.of("TABLE_NAME", "TABLE_TYPE", "REMARKS"),
                List.of(
                        Map.of("TABLE_NAME", "users", "TABLE_TYPE", "TABLE", "REMARKS", "用户表 <script>alert(1)</script>"),
                        Map.of("TABLE_NAME", "orders", "TABLE_TYPE", "TABLE", "REMARKS", "交易订单表")
                ));
        when(md.getTables(eq("trade"), isNull(), eq("%"), any())).thenReturn(tablesRs);

        ResultSet pkUsers = mockMapResultSet(List.of("COLUMN_NAME"), List.of(Map.of("COLUMN_NAME", "id")));
        ResultSet pkOrders = mockMapResultSet(List.of("COLUMN_NAME"), List.of(Map.of("COLUMN_NAME", "id")));
        when(md.getPrimaryKeys(eq("trade"), isNull(), eq("users"))).thenReturn(pkUsers);
        when(md.getPrimaryKeys(eq("trade"), isNull(), eq("orders"))).thenReturn(pkOrders);

        ResultSet fkUsers = mockMapResultSet(List.of("FKCOLUMN_NAME", "PKTABLE_NAME", "PKCOLUMN_NAME", "FK_NAME"), List.of());
        ResultSet fkOrders = mockMapResultSet(
                List.of("FKCOLUMN_NAME", "PKTABLE_NAME", "PKCOLUMN_NAME", "FK_NAME"),
                List.of(Map.of("FKCOLUMN_NAME", "user_id", "PKTABLE_NAME", "users", "PKCOLUMN_NAME", "id", "FK_NAME", "fk_orders_user")));
        when(md.getImportedKeys(eq("trade"), isNull(), eq("users"))).thenReturn(fkUsers);
        when(md.getImportedKeys(eq("trade"), isNull(), eq("orders"))).thenReturn(fkOrders);

        ResultSet idxUsers = mockMapResultSet(List.of("INDEX_NAME", "COLUMN_NAME", "NON_UNIQUE"), List.of());
        ResultSet idxOrders = mockMapResultSet(
                List.of("INDEX_NAME", "COLUMN_NAME", "NON_UNIQUE"),
                List.of(Map.of("INDEX_NAME", "idx_orders_user", "COLUMN_NAME", "user_id", "NON_UNIQUE", true)));
        when(md.getIndexInfo(eq("trade"), isNull(), eq("users"), anyBoolean(), anyBoolean())).thenReturn(idxUsers);
        when(md.getIndexInfo(eq("trade"), isNull(), eq("orders"), anyBoolean(), anyBoolean())).thenReturn(idxOrders);

        ResultSet colsUsers = mockMapResultSet(
                List.of("COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "IS_NULLABLE", "COLUMN_DEF", "REMARKS"),
                List.of(
                        Map.of("COLUMN_NAME", "id", "TYPE_NAME", "BIGINT", "COLUMN_SIZE", 20, "IS_NULLABLE", "NO", "COLUMN_DEF", "", "REMARKS", "用户ID"),
                        Map.of("COLUMN_NAME", "buyer_phone", "TYPE_NAME", "VARCHAR", "COLUMN_SIZE", 32, "IS_NULLABLE", "YES", "COLUMN_DEF", "", "REMARKS", "联系电话")
                ));
        ResultSet colsOrders = mockMapResultSet(
                List.of("COLUMN_NAME", "TYPE_NAME", "COLUMN_SIZE", "IS_NULLABLE", "COLUMN_DEF", "REMARKS"),
                List.of(
                        Map.of("COLUMN_NAME", "id", "TYPE_NAME", "BIGINT", "COLUMN_SIZE", 20, "IS_NULLABLE", "NO", "COLUMN_DEF", "", "REMARKS", "订单ID"),
                        Map.of("COLUMN_NAME", "user_id", "TYPE_NAME", "BIGINT", "COLUMN_SIZE", 20, "IS_NULLABLE", "NO", "COLUMN_DEF", "", "REMARKS", "关联用户")
                ));
        when(md.getColumns(eq("trade"), isNull(), eq("users"), eq("%"))).thenReturn(colsUsers);
        when(md.getColumns(eq("trade"), isNull(), eq("orders"), eq("%"))).thenReturn(colsOrders);
    }

    private PublishedDataApi buildSampleOrderDataApi(String rawToken, String ipAllowlist, int qpsLimit) {
        return PublishedDataApi.builder()
                .id(301L)
                .tenantId("1")
                .apiCode("api_orders_feed")
                .title("订单实时受控接口")
                .pathSlug("orders_feed")
                .instanceId(101L)
                .dbName("trade")
                .parameterizedSql("SELECT id, order_no, status, region, buyer_phone, amount FROM orders")
                .paramsSchemaJson("[]")
                .scopeTokenHash(NextGenGovernanceService.sha256Hex(rawToken))
                .tokenPrefix("pda_live")
                .qpsLimit(qpsLimit)
                .cacheTtlSec(0)
                .ipAllowlist(ipAllowlist)
                .enabled(1)
                .callCount(0L)
                .createdBy(10L)
                .build();
    }

    private static ResultSet mockMapResultSet(List<String> cols, List<Map<String, Object>> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getString(anyString())).thenAnswer(inv -> {
            String col = inv.getArgument(0);
            Object v = rows.get(cursor.get()).get(col);
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getInt(anyString())).thenAnswer(inv -> {
            String col = inv.getArgument(0);
            Object v = rows.get(cursor.get()).get(col);
            return v instanceof Number n ? n.intValue() : 0;
        });
        when(rs.getBoolean(anyString())).thenAnswer(inv -> {
            String col = inv.getArgument(0);
            Object v = rows.get(cursor.get()).get(col);
            return Boolean.TRUE.equals(v);
        });
        return rs;
    }

    private static ResultSet mockPositionalResultSet(List<String> labels, List<List<Object>> rows) throws SQLException {
        return mockResultSetWithPhysicalTables(labels, labels, Collections.nCopies(labels.size(), ""), rows);
    }

    private static ResultSet mockResultSetWithPhysicalTables(List<String> labels,
                                                             List<String> origCols,
                                                             List<String> origTables,
                                                             List<List<Object>> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(labels.size());
        when(md.getColumnLabel(anyInt())).thenAnswer(inv -> labels.get((int) inv.getArgument(0) - 1));
        when(md.getColumnName(anyInt())).thenAnswer(inv -> origCols.get((int) inv.getArgument(0) - 1));
        when(md.getTableName(anyInt())).thenAnswer(inv -> origTables.get((int) inv.getArgument(0) - 1));
        when(md.getSchemaName(anyInt())).thenReturn("trade");
        when(md.getCatalogName(anyInt())).thenReturn("trade");

        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> {
            int colIdx = (int) inv.getArgument(0) - 1;
            return rows.get(cursor.get()).get(colIdx);
        });
        return rs;
    }
}
