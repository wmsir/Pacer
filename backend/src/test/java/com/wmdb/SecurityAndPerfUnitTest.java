package com.wmdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.config.TenantInterceptor;
import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.DbCredentialCrypto;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.JwtTokenResolver;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.security.OpenApiProperties;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.security.SmUtils;
import com.wmdb.service.AuditService;
import com.wmdb.service.SqlQueryService;
import com.wmdb.service.StorageService;
import com.wmdb.service.WorkflowService;
import com.wmdb.utils.BoundedTtlCache;
import com.wmdb.utils.SqlSplitUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 离线安全与性能核心单元回归测试（零数据库 / 零外部依赖，覆盖 S3/S4/S5/S7/S8/S9/S15）
 */
public class SecurityAndPerfUnitTest {

    @AfterEach
    void cleanupTenantContext() {
        TenantContextHolder.clear();
        SecurityContextHolder.clearContext();
    }

    // =========================================================================
    // S5: SqlSplitUtils 词法拆分防注释引号脱同步
    // =========================================================================

    @Test
    void testSqlSplitHandlesCommentQuotesAndEscapes() {
        List<String> blockCommentSmuggle = SqlSplitUtils.split("SELECT 1 /* ' */ ; DROP TABLE users;");
        assertEquals(2, blockCommentSmuggle.size(), "Block comment quote must not hide statement boundary");
        assertTrue(blockCommentSmuggle.get(1).toUpperCase().startsWith("DROP TABLE"));

        List<String> hashCommentSmuggle = SqlSplitUtils.split("SELECT 1 # ' \n; DROP TABLE users;");
        assertEquals(2, hashCommentSmuggle.size(), "MySQL # comment quote must not hide statement boundary");

        List<String> dashCommentSmuggle = SqlSplitUtils.split("SELECT 1 -- ' \n; DROP TABLE users;");
        assertEquals(2, dashCommentSmuggle.size(), "SQL -- comment quote must not hide statement boundary");

        List<String> escapedQuotes = SqlSplitUtils.split("SELECT 'it\\'s ; fine', 'doubled '' ; quote', `col;name` FROM t;");
        assertEquals(1, escapedQuotes.size(), "Semicolons inside properly quoted/escaped strings must stay 1 statement");
    }

    // =========================================================================
    // S5: SqlQueryService Fail-Closed 只读 Druid AST 校验
    // =========================================================================

    @Test
    void testReadOnlySqlValidationAllowsLegitAndBlocksAttacks() {
        // 合法只读语句
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql("SELECT id, name FROM users WHERE id = 1", false));
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql("WITH cte AS (SELECT 1 AS x) SELECT * FROM cte", false));
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql("SHOW TABLES", false));
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql("DESC users", false));
        assertDoesNotThrow(() -> SqlQueryService.validateReadOnlySql("EXPLAIN SELECT * FROM users WHERE id = 1", true));

        // 恶意绕过尝试一律拦截
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("SELECT 1 /* ' */ ; DROP TABLE users;", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("SELECT 1 /*!50000 ; DROP TABLE users */", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("EXPLAIN ANALYZE SELECT 1", true));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("EXPLAIN DELETE FROM users WHERE id = 1", true));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("SELECT 1 INTO OUTFILE '/tmp/pwned'", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("SELECT * FROM users WHERE id = 1 FOR UPDATE", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("SELECT 1 UNION SELECT id FROM users FOR UPDATE", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("UPDATE users SET role='ADMIN'", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("DELETE FROM users", false));
        assertThrows(BusinessException.class, () ->
                SqlQueryService.validateReadOnlySql("THIS IS NOT VALID SQL @@@ ###", false),
                "Unparseable SQL must fail closed");
    }

    // =========================================================================
    // S3: OpenApiInterceptor 强签名、时间窗、防重放与客户端绑定
    // =========================================================================

    @Test
    void testOpenApiInterceptorAuthAndReplayProtection() throws Exception {
        OpenApiProperties props = new OpenApiProperties();
        OpenApiProperties.ClientConfig client = new OpenApiProperties.ClientConfig();
        client.setSecretKey("super-strong-openapi-secret-2026");
        client.setTenantId("tenant-acme");
        client.setPrincipal("ci-bot-acme");
        client.setEnabled(true);
        Map<String, OpenApiProperties.ClientConfig> clients = new HashMap<>();
        clients.put("ak_acme_01", client);
        props.setClients(clients);

        OpenApiInterceptor interceptor = new OpenApiInterceptor(props);

        String ts = String.valueOf(System.currentTimeMillis());
        String nonce = "nonce-1234567890";
        String method = "POST";
        String uri = "/api/v1/openapi/tickets";
        String query = "env=prod";
        String payload = OpenApiInterceptor.buildCanonicalPayload(method, uri, query, ts, nonce);
        String validSig = OpenApiInterceptor.hmacSha256Hex("super-strong-openapi-secret-2026", payload);

        // 1. 合法签名应放行并绑定租户和主体
        MockHttpServletRequest validReq = new MockHttpServletRequest(method, uri);
        validReq.setQueryString(query);
        validReq.addHeader("X-Access-Key", "ak_acme_01");
        validReq.addHeader("X-Timestamp", ts);
        validReq.addHeader("X-Nonce", nonce);
        validReq.addHeader("X-Signature", validSig);
        MockHttpServletResponse validResp = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(validReq, validResp, new Object()));
        assertEquals("tenant-acme", validReq.getAttribute(OpenApiInterceptor.ATTR_TENANT_ID));
        assertEquals("ci-bot-acme", validReq.getAttribute(OpenApiInterceptor.ATTR_PRINCIPAL));
        assertEquals("tenant-acme", TenantContextHolder.getTenantId());
        interceptor.afterCompletion(validReq, validResp, new Object(), null);
        assertEquals("1", TenantContextHolder.getTenantId(), "TenantContextHolder must be cleared back to default in afterCompletion");

        // 2. 相同 Nonce 重放必须拦截
        MockHttpServletResponse replayResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(validReq, replayResp, new Object()));
        assertEquals(401, replayResp.getStatus());

        // 3. 未知 AccessKey 必须拦截（禁止确定性伪造 Secret）
        String unknownAk = "evil_attacker_ak";
        String forgedSecret = "wmdb-secret-key-for-" + unknownAk;
        String forgedSig = OpenApiInterceptor.hmacSha256Hex(forgedSecret,
                OpenApiInterceptor.buildCanonicalPayload(method, uri, query, ts, "nonce-forged-1234"));
        MockHttpServletRequest unknownReq = new MockHttpServletRequest(method, uri);
        unknownReq.setQueryString(query);
        unknownReq.addHeader("X-Access-Key", unknownAk);
        unknownReq.addHeader("X-Timestamp", ts);
        unknownReq.addHeader("X-Nonce", "nonce-forged-1234");
        unknownReq.addHeader("X-Signature", forgedSig);
        MockHttpServletResponse unknownResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(unknownReq, unknownResp, new Object()));
        assertEquals(401, unknownResp.getStatus());

        // 4. 过期时间戳（>5 分钟）必须拦截
        String expiredTs = String.valueOf(System.currentTimeMillis() - 10 * 60 * 1000L);
        String expiredSig = OpenApiInterceptor.hmacSha256Hex("super-strong-openapi-secret-2026",
                OpenApiInterceptor.buildCanonicalPayload(method, uri, query, expiredTs, "nonce-expired-1234"));
        MockHttpServletRequest expiredReq = new MockHttpServletRequest(method, uri);
        expiredReq.setQueryString(query);
        expiredReq.addHeader("X-Access-Key", "ak_acme_01");
        expiredReq.addHeader("X-Timestamp", expiredTs);
        expiredReq.addHeader("X-Nonce", "nonce-expired-1234");
        expiredReq.addHeader("X-Signature", expiredSig);
        MockHttpServletResponse expiredResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(expiredReq, expiredResp, new Object()));
        assertEquals(401, expiredResp.getStatus());

        // 5. 错误签名必须拦截
        MockHttpServletRequest badSigReq = new MockHttpServletRequest(method, uri);
        badSigReq.setQueryString(query);
        badSigReq.addHeader("X-Access-Key", "ak_acme_01");
        badSigReq.addHeader("X-Timestamp", ts);
        badSigReq.addHeader("X-Nonce", "nonce-badsig-1234");
        badSigReq.addHeader("X-Signature", "0000000000000000");
        MockHttpServletResponse badSigResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(badSigReq, badSigResp, new Object()));
        assertEquals(401, badSigResp.getStatus());
    }

    // =========================================================================
    // S4: DbCredentialCrypto AES-256-GCM + 历史密文兼容 + DbInstance WRITE_ONLY
    // =========================================================================

    @Test
    void testDbCredentialCryptoAndPasswordWriteOnly() throws Exception {
        String key = "UnitTestStrongEncryptionKey_2026!@#";
        DbCredentialCrypto crypto = DbCredentialCrypto.forKey(key);

        String enc1 = crypto.encrypt("MySuperSecretDbPass!1");
        String enc2 = crypto.encrypt("MySuperSecretDbPass!1");
        assertTrue(enc1.startsWith(DbCredentialCrypto.GCM_PREFIX));
        assertNotEquals(enc1, enc2, "AES-GCM must generate a fresh random IV per encryption");
        assertEquals("MySuperSecretDbPass!1", crypto.decrypt(enc1));
        assertEquals("MySuperSecretDbPass!1", crypto.decrypt(enc2));

        // 历史 SM4 密文向后兼容解密
        String legacySm4 = SmUtils.sm4Encrypt("LegacyDbPass999", key);
        assertEquals("LegacyDbPass999", crypto.decrypt(legacySm4));
        assertEquals("LegacyDbPass999", crypto.decrypt("SM4:" + legacySm4));

        // DbInstance.passwordCipher 绝不可被序列化到 GET 响应中，但可从 POST/PUT 反序列化
        ObjectMapper om = new ObjectMapper();
        DbInstance inst = DbInstance.builder()
                .id(1L)
                .name("prod-db")
                .passwordCipher(enc1)
                .build();
        String json = om.writeValueAsString(inst);
        assertFalse(json.contains("passwordCipher"), "passwordCipher must NOT be serialized in JSON responses");
        assertFalse(json.contains(enc1), "Ciphertext must NOT appear in serialized JSON");

        DbInstance deserialized = om.readValue("{\"name\":\"prod-db\",\"passwordCipher\":\"incoming-pass\"}", DbInstance.class);
        assertEquals("incoming-pass", deserialized.getPasswordCipher(), "passwordCipher must still deserialize on write");
    }

    // =========================================================================
    // S5: JdbcUrlSecurityValidator 参数注入与数据库名校验
    // =========================================================================

    @Test
    void testJdbcUrlSecurityValidator() {
        String built = JdbcUrlSecurityValidator.buildSafeJdbcUrl("mysql", "10.0.1.5", 3306, "app_db_01");
        assertTrue(built.contains("allowLoadLocalInfile=false"));
        assertTrue(built.contains("autoDeserialize=false"));
        assertTrue(built.contains("allowMultiQueries=false"));

        // 即使历史 URL 带 allowMultiQueries=true，也必须被覆写为 false
        String sanitized = JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "mysql",
                "jdbc:mysql://10.0.1.5:3306/app_db?allowMultiQueries=true&allowLoadLocalInfile=true&autoDeserialize=true&useSSL=false"
        );
        assertTrue(sanitized.contains("allowMultiQueries=false"));
        assertTrue(sanitized.contains("allowLoadLocalInfile=false"));
        assertTrue(sanitized.contains("autoDeserialize=false"));
        assertFalse(sanitized.contains("allowMultiQueries=true"));

        // 高危驱动参数拦截
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "mysql", "jdbc:mysql://10.0.1.5:3306/db?queryInterceptors=com.mysql.cj.jdbc.interceptors.ServerStatusDiffInterceptor"));
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "postgresql", "jdbc:postgresql://10.0.1.5:5432/db?socketFactory=org.springframework.context.support.ClassPathXmlApplicationContext"));
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.sanitizeJdbcUrl(
                "mysql", "jdbc:mysql://10.0.1.5:3306/db?init=DROP TABLE users"));
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.validateDbName("test; DROP TABLE users; --"));
        assertThrows(BusinessException.class, () -> JdbcUrlSecurityValidator.validateDbType("h2"));
    }

    // =========================================================================
    // S8: OutboundUrlValidator SSRF 防护
    // =========================================================================

    @Test
    void testOutboundUrlValidatorBlocksSsrfTargets() {
        OutboundUrlValidator validator = new OutboundUrlValidator(false, false);

        assertNotNull(validator.validate("http://example.com/webhook", false), "Plain HTTP must be rejected by default");
        assertNotNull(validator.validate("https://127.0.0.1/admin", false), "Loopback IPv4 must be blocked");
        assertNotNull(validator.validate("https://localhost:8080/api", false), "localhost must be blocked");
        assertNotNull(validator.validate("https://169.254.169.254/latest/meta-data/", false), "Cloud metadata IP must be blocked");
        assertNotNull(validator.validate("https://10.0.0.1/internal", false), "RFC1918 10/8 must be blocked");
        assertNotNull(validator.validate("https://172.16.5.4/internal", false), "RFC1918 172.16/12 must be blocked");
        assertNotNull(validator.validate("https://192.168.1.1/router", false), "RFC1918 192.168/16 must be blocked");
        assertNotNull(validator.validate("https://0.0.0.0/", false), "0.0.0.0 must be blocked");
        assertNotNull(validator.validate("https://[::1]/", false), "IPv6 loopback must be blocked");
        assertNotNull(validator.validate("https://user:pass@1.1.1.1/", false), "Userinfo in URL must be blocked");

        // 公网 IPv4 (1.1.1.1) 通过校验（无需外网 DNS）
        assertNull(validator.validate("https://1.1.1.1/webhook", false));
    }

    // =========================================================================
    // S9: WorkflowService BPMN XXE / RCE 校验、StorageService 文件名净化、AuditService CSV 净化
    // =========================================================================

    @Test
    void testWorkflowBpmnXmlSecurityValidation() {
        WorkflowService wf = new WorkflowService();
        wf.getPresetTemplates().forEach(tpl ->
                assertDoesNotThrow(() -> WorkflowService.validateBpmnXml(tpl.getBpmnXml()),
                        "Preset template should pass validation: " + tpl.getId()));

        // XXE 拒绝
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <bpmn2:definitions xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL">
                  <bpmn2:process id="p1"><bpmn2:startEvent id="s1" name="&xxe;"/></bpmn2:process>
                </bpmn2:definitions>
                """;
        assertThrows(BusinessException.class, () -> WorkflowService.validateBpmnXml(xxeXml));

        // scriptTask 拒绝
        String scriptTaskXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpmn2:definitions xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL">
                  <bpmn2:process id="p1">
                    <bpmn2:scriptTask id="st1" scriptFormat="groovy"><bpmn2:script>Runtime.getRuntime().exec("id")</bpmn2:script></bpmn2:scriptTask>
                  </bpmn2:process>
                </bpmn2:definitions>
                """;
        assertThrows(BusinessException.class, () -> WorkflowService.validateBpmnXml(scriptTaskXml));

        // flowable:class / delegateExpression / expression 拒绝
        String classExecXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpmn2:definitions xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:flowable="http://flowable.org/bpmn">
                  <bpmn2:process id="p1">
                    <bpmn2:serviceTask id="t1" flowable:class="com.evil.ExploitDelegate"/>
                  </bpmn2:process>
                </bpmn2:definitions>
                """;
        assertThrows(BusinessException.class, () -> WorkflowService.validateBpmnXml(classExecXml));

        String delegateExprXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpmn2:definitions xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:activiti="http://activiti.org/bpmn">
                  <bpmn2:process id="p1">
                    <bpmn2:serviceTask id="t1" activiti:delegateExpression="${''.getClass().forName('java.lang.Runtime')}"/>
                  </bpmn2:process>
                </bpmn2:definitions>
                """;
        assertThrows(BusinessException.class, () -> WorkflowService.validateBpmnXml(delegateExprXml));

        // executionListener 拒绝
        String listenerXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpmn2:definitions xmlns:bpmn2="http://www.omg.org/spec/BPMN/20100524/MODEL" xmlns:flowable="http://flowable.org/bpmn">
                  <bpmn2:process id="p1">
                    <bpmn2:startEvent id="s1">
                      <bpmn2:extensionElements>
                        <flowable:executionListener event="start" expression="${1+1}"/>
                      </bpmn2:extensionElements>
                    </bpmn2:startEvent>
                  </bpmn2:process>
                </bpmn2:definitions>
                """;
        assertThrows(BusinessException.class, () -> WorkflowService.validateBpmnXml(listenerXml));
    }

    @Test
    void testStorageFilenameSanitization() {
        assertEquals("passwd.sql", StorageService.sanitizeFilename("../../etc/passwd.sql"));
        assertEquals("init_db.sql", StorageService.sanitizeFilename("C:\\Users\\evil\\..\\init_db.sql"));
        assertEquals("flow.bpmn", StorageService.sanitizeFilename("flow.bpmn"));
        assertThrows(BusinessException.class, () -> StorageService.sanitizeFilename("shell.jsp"));
        assertThrows(BusinessException.class, () -> StorageService.sanitizeFilename("payload.exe"));
        assertThrows(BusinessException.class, () -> StorageService.sanitizeFilename("noextension"));
        assertThrows(BusinessException.class, () -> StorageService.sanitizeFilename("foo..bar.sql"));
    }

    @Test
    void testAuditCsvFormulaInjectionSanitization() {
        assertEquals("\"'=CMD|' /C calc'!A0\"", AuditService.sanitizeCsvCell("=CMD|' /C calc'!A0"));
        assertEquals("\"'+1+1\"", AuditService.sanitizeCsvCell("+1+1"));
        assertEquals("\"'-2+3\"", AuditService.sanitizeCsvCell("-2+3"));
        assertEquals("\"'@SUM(1+1)\"", AuditService.sanitizeCsvCell("@SUM(1+1)"));
        assertEquals("\"' =HYPERLINK(\"\"http://evil\"\")\"", AuditService.sanitizeCsvCell(" =HYPERLINK(\"http://evil\")"));
        assertEquals("\"SELECT \"\"a\"\" FROM t\"", AuditService.sanitizeCsvCell("SELECT \"a\" FROM t"));
        assertEquals("\"\"", AuditService.sanitizeCsvCell(null));
    }

    // =========================================================================
    // S15: BoundedTtlCache 有界容量淘汰 + TTL 过期 + 原子 putIfAbsent
    // =========================================================================

    @Test
    void testBoundedTtlCacheCapacityAndExpiration() throws Exception {
        BoundedTtlCache<String, String> cache = new BoundedTtlCache<>(3, 5_000L);
        cache.put("k1", "v1");
        cache.put("k2", "v2");
        cache.put("k3", "v3");
        // 访问 k1 使其成为最近使用
        assertEquals("v1", cache.get("k1"));
        // 写入 k4 应淘汰最久未使用的 k2
        cache.put("k4", "v4");
        assertTrue(cache.size() <= 3);
        assertNull(cache.get("k2"), "LRU eldest entry k2 should be evicted");
        assertEquals("v1", cache.get("k1"));
        assertEquals("v4", cache.get("k4"));

        // 原子 putIfAbsent 与短 TTL 过期
        assertTrue(cache.putIfAbsent("nonce-1", "used", 40L));
        assertFalse(cache.putIfAbsent("nonce-1", "used", 40L), "Active key must reject second putIfAbsent");
        Thread.sleep(60L);
        assertNull(cache.get("nonce-1"), "Expired entry must return null");
        assertTrue(cache.putIfAbsent("nonce-1", "reused", 5_000L), "Expired key may be re-inserted");
    }

    // =========================================================================
    // S7: TenantInterceptor 绑定认证主体租户、拒绝非超管伪造 X-Tenant-Id 与 afterCompletion 清理
    // =========================================================================

    @Test
    void testTenantInterceptorRejectsSpoofedHeaderAndCleansUpAfterCompletion() {
        TenantInterceptor interceptor = new TenantInterceptor();
        MockHttpServletResponse resp = new MockHttpServletResponse();

        // 1. 普通 DEV 用户携带伪造 X-Tenant-Id: tenant-victim 必须被忽略，仍绑定自身租户
        SysUser devUser = new SysUser();
        devUser.setUsername("dev_alice");
        devUser.setRole("DEV");
        devUser.setTenantId("tenant-alice");
        UsernamePasswordAuthenticationToken devAuth =
                new UsernamePasswordAuthenticationToken("dev_alice", null, Collections.emptyList());
        devAuth.setDetails(new JwtTokenResolver.ResolvedPrincipal(
                "dev_alice", "dev_alice", "dev_alice", "LOCAL", "DEV", "jti-1", null, null, devUser));
        SecurityContextHolder.getContext().setAuthentication(devAuth);

        MockHttpServletRequest spoofReq = new MockHttpServletRequest("GET", "/api/v1/tickets");
        spoofReq.addHeader("X-Tenant-Id", "tenant-victim");
        interceptor.preHandle(spoofReq, resp, new Object());
        assertEquals("tenant-alice", TenantContextHolder.getTenantId(), "DEV must not spoof another tenant");
        interceptor.afterCompletion(spoofReq, resp, new Object(), new RuntimeException("simulated controller error"));
        assertEquals("1", TenantContextHolder.getTenantId(), "afterCompletion must clear ThreadLocal even on exception");

        // 2. ADMIN 可合法切换合法格式的 X-Tenant-Id
        SysUser adminUser = new SysUser();
        adminUser.setUsername("sys_admin");
        adminUser.setRole("ADMIN");
        adminUser.setTenantId("1");
        UsernamePasswordAuthenticationToken adminAuth =
                new UsernamePasswordAuthenticationToken("sys_admin", null, Collections.emptyList());
        adminAuth.setDetails(new JwtTokenResolver.ResolvedPrincipal(
                "sys_admin", "sys_admin", "sys_admin", "LOCAL", "ADMIN", "jti-2", null, null, adminUser));
        SecurityContextHolder.getContext().setAuthentication(adminAuth);

        MockHttpServletRequest adminReq = new MockHttpServletRequest("GET", "/api/v1/tickets");
        adminReq.addHeader("X-Tenant-Id", "tenant-other");
        interceptor.preHandle(adminReq, resp, new Object());
        assertEquals("tenant-other", TenantContextHolder.getTenantId());
        interceptor.afterCompletion(adminReq, resp, new Object(), null);
        assertEquals("1", TenantContextHolder.getTenantId());
    }

    // =========================================================================
    // S4: 生产环境缺失强密钥时启动 Fail-Fast 校验
    // =========================================================================

    @Test
    void testDbCredentialCryptoFailsFastInProductionWithoutKey() {
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod");
        DbCredentialCrypto prodCrypto = new DbCredentialCrypto(prodEnv);
        assertThrows(IllegalStateException.class, prodCrypto::initAndValidate,
                "Production profile must fail fast when WMDB_DB_AES_KEY is not configured");
    }
}
