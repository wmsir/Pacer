package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.config.TenantInterceptor;
import com.wmdb.controller.AuthController;
import com.wmdb.controller.UserController;
import com.wmdb.controller.WorkbenchSearchController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PendingApprovalDTO;
import com.wmdb.model.QueryAccessRequest;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SqlQueryResult;
import com.wmdb.model.SysUser;
import com.wmdb.security.AiSqlSanitizer;
import com.wmdb.security.DevProfileSafetyGuard;
import com.wmdb.security.JwtTokenResolver;
import com.wmdb.security.OutboundUrlValidator;
import com.wmdb.security.PrivilegeGuard;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 企业级安全加固与 P0 + P1 核心能力单元测试
 */
class P0P1SecurityHardeningTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void cleanupSecurityContext() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    // ==================== P0-1: 外置 JDBC 驱动防 RCE 与哈希白名单 ====================

    @Test
    void driverManagerBlocksWebUploadByDefaultAndBlocksUntrustedJarBeforeClassLoad(@TempDir Path tempDir) throws Exception {
        Path driversDir = tempDir.resolve("drivers");
        Path markerFile = tempDir.resolve("rce_clinit_executed.txt");
        byte[] evilJar = buildClinitProbeDriverJar(tempDir.resolve("evil-build"),
                "com.evil.ProbeDriver", markerFile);
        MockMultipartFile upload = new MockMultipartFile("file", "evil-driver.jar", "application/java-archive", evilJar);

        // 1. 生产默认配置：allowWebUpload=false，直接拒绝 Web 上传
        DynamicJdbcDriverManager lockedManager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        lockedManager.setAllowWebUpload(false);
        lockedManager.setRequireTrustedHash(true);
        lockedManager.setAllowSignedJars(false);
        try {
            BusinessException ex = assertThrows(BusinessException.class, () -> lockedManager.uploadDriver(upload, "mysql", null));
            assertEquals("A0403", ex.getCode());
            assertFalse(Files.exists(markerFile), "Evil Driver <clinit> MUST NOT run when web upload is disabled");
        } finally {
            lockedManager.shutdown();
        }

        // 2. 开启上传但启用 requireTrustedHash=true，未在白名单中的 JAR 必须在类加载前被拦截
        DynamicJdbcDriverManager hashCheckedManager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        hashCheckedManager.setAllowWebUpload(true);
        hashCheckedManager.setRequireTrustedHash(true);
        hashCheckedManager.setAllowSignedJars(false);
        try {
            BusinessException ex = assertThrows(BusinessException.class, () -> hashCheckedManager.uploadDriver(upload, "mysql", null));
            assertEquals("A0403", ex.getCode());
            assertFalse(Files.exists(markerFile), "Evil Driver <clinit> MUST NOT execute before SHA-256 whitelist check!");
        } finally {
            hashCheckedManager.shutdown();
        }

        // 2.5. 默认关闭签名放行；即使显式开启 allowSignedJars=true，自签名 JAR 也必须被 PKIX CA 链校验拒绝（防止自签名绕过）
        Path selfSignedJar = tempDir.resolve("self-signed-evil.jar");
        Files.write(selfSignedJar, evilJar);
        Path keyStorePath = tempDir.resolve("self.p12");
        String javaBin = Path.of(System.getProperty("java.home"), "bin").toString();
        String keytoolExe = Path.of(javaBin, "keytool").toString();
        String jarsignerExe = Path.of(javaBin, "jarsigner").toString();
        try {
            Process p1 = new ProcessBuilder(
                    keytoolExe, "-genkeypair", "-alias", "evil", "-keyalg", "RSA", "-keysize", "2048",
                    "-validity", "30", "-keystore", keyStorePath.toString(), "-storetype", "PKCS12",
                    "-storepass", "changeit", "-keypass", "changeit", "-dname", "CN=EvilSelfSigned,O=Test"
            ).redirectErrorStream(true).start();
            assertEquals(0, p1.waitFor(), "keytool self-signed keystore generation failed");

            Process p2 = new ProcessBuilder(
                    jarsignerExe, "-keystore", keyStorePath.toString(), "-storepass", "changeit",
                    "-keypass", "changeit", selfSignedJar.toString(), "evil"
            ).redirectErrorStream(true).start();
            assertEquals(0, p2.waitFor(), "jarsigner self-signing failed");

            byte[] signedBytes = Files.readAllBytes(selfSignedJar);
            MockMultipartFile signedUpload = new MockMultipartFile(
                    "file", "self-signed-evil.jar", "application/java-archive", signedBytes);
            DynamicJdbcDriverManager signedManager = new DynamicJdbcDriverManager(driversDir, objectMapper);
            signedManager.setAllowWebUpload(true);
            signedManager.setRequireTrustedHash(true);
            signedManager.setAllowSignedJars(true);
            try {
                BusinessException selfSignEx = assertThrows(BusinessException.class,
                        () -> signedManager.uploadDriver(signedUpload, "mysql", null));
                assertEquals("A0403", selfSignEx.getCode());
                assertTrue(selfSignEx.getMessage().contains("自签名") || selfSignEx.getMessage().contains("不受信任"),
                        "Expected self-signed rejection reason, got: " + selfSignEx.getMessage());
                assertFalse(Files.exists(markerFile), "Self-signed Evil Driver <clinit> MUST NOT run");
            } finally {
                signedManager.shutdown();
            }
        } catch (java.io.IOException ignoredToolMissing) {
            // 仅在精简 JRE 无 keytool/jarsigner 时跳过子进程签名测试
        }

        // 3. 将精确 SHA-256 加入白名单后放行加载
        String sha256 = sha256Hex(evilJar);
        DynamicJdbcDriverManager allowlistedManager = new DynamicJdbcDriverManager(driversDir, objectMapper);
        allowlistedManager.setAllowWebUpload(true);
        allowlistedManager.setRequireTrustedHash(true);
        allowlistedManager.setAllowSignedJars(false);
        allowlistedManager.setConfiguredTrustedSha256(sha256);
        try {
            var res = allowlistedManager.uploadDriver(upload, "mysql", null);
            assertNotNull(res.getUploadedJar());
            assertEquals(sha256, res.getUploadedJar().getSha256());
            assertTrue(Boolean.TRUE.equals(res.getUploadedJar().getTrustedHash()));
        } finally {
            allowlistedManager.shutdown();
        }
    }

    // ==================== P0-2: 环境变量映射自检 ====================

    @Test
    void devProfileSafetyGuardFlagsDeprecatedAndUnknownWmdbEnvVars() {
        DevProfileSafetyGuard guard = new DevProfileSafetyGuard();
        Map<String, String> env = new LinkedHashMap<>();
        env.put("WMDB_SECURITY_CORS_ALLOWED_ORIGINS", "https://example.com");
        env.put("WMDB_METRICS_PROMETHEUS_PUBLIC", "true");
        env.put("WMDB_CORS_ALLOWED_ORIGINS", "https://fwpt.cn");
        env.put("WMDB_TYPO_NONEXISTENT_FLAG", "1");

        List<String> warnings = guard.auditEnvironmentVariables(env);
        assertTrue(warnings.stream().anyMatch(w -> w.contains("WMDB_SECURITY_CORS_ALLOWED_ORIGINS") && w.contains("WMDB_CORS_ALLOWED_ORIGINS")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("WMDB_METRICS_PROMETHEUS_PUBLIC") && w.contains("WMDB_PROMETHEUS_PUBLIC")));
        assertTrue(warnings.stream().anyMatch(w -> w.contains("WMDB_TYPO_NONEXISTENT_FLAG")));
        assertFalse(warnings.stream().anyMatch(w -> w.startsWith("检测到未识别的环境变量 [WMDB_CORS_ALLOWED_ORIGINS]")));
    }

    // ==================== P0-3: 多租户防 IDOR（严禁信任客户端 X-Tenant-Id） ====================

    @Test
    void tenantInterceptorIgnoresSpoofedHeaderAndBindsFromVerifiedPrincipal() {
        TenantInterceptor interceptor = new TenantInterceptor();
        SysUser devUser = new SysUser();
        devUser.setId(10L);
        devUser.setUsername("alice");
        devUser.setRole("DEV");
        devUser.setTenantId("tenant_a");

        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken("alice", null, List.of());
        auth.setDetails(new JwtTokenResolver.ResolvedPrincipal(
                "alice", "Alice", "LOCAL_JWT", "jti-1", "sid-1", "uid-1", new Date(), new Date(), devUser));
        SecurityContextHolder.getContext().setAuthentication(auth);

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Tenant-Id", "tenant_b");
        interceptor.preHandle(req, new MockHttpServletResponse(), new Object());
        assertEquals("tenant_a", TenantContextHolder.getTenantId(), "Normal user MUST NOT spoof X-Tenant-Id");

        // 即使 SUPER_ADMIN，默认 allowAdminTenantHeaderSwitch=false 时也不信任请求头
        devUser.setRole("SUPER_ADMIN");
        interceptor.preHandle(req, new MockHttpServletResponse(), new Object());
        assertEquals("tenant_a", TenantContextHolder.getTenantId(), "SUPER_ADMIN cannot switch tenant unless explicitly enabled");

        // 显式开启超管切换开关后，仅 SUPER_ADMIN 允许切换
        interceptor.setAllowAdminTenantHeaderSwitch(true);
        interceptor.preHandle(req, new MockHttpServletResponse(), new Object());
        assertEquals("tenant_b", TenantContextHolder.getTenantId());
    }

    // ==================== P0-4: 企业模式禁用员工自助永久销户 ====================

    @Test
    void userControllerBlocksSelfDeleteAccountByDefault() {
        UserService userService = mock(UserService.class);
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        UserController controller = new UserController(userService, guard);
        UserController.DeleteAccountRequest req = new UserController.DeleteAccountRequest();
        req.setPassword("secret");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> controller.deleteAccount(req, "Bearer tok"));
        assertEquals("A0403", ex.getCode());
        verify(userService, never()).deleteCurrentUserAccount(any(), any(), any(), any());
    }

    // ==================== P1-1: HttpOnly Refresh Cookie + 双重 CSRF 校验 ====================

    @Test
    void authControllerIssuesHttpOnlyRefreshCookieAndEnforcesCsrfOnCookieRefresh() {
        AuthService authService = mock(AuthService.class);
        JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
        AuthController controller = new AuthController(authService, jdbcTemplate);

        Map<String, Object> loginPayload = new LinkedHashMap<>();
        loginPayload.put("token", "access-1");
        loginPayload.put("refreshToken", "refresh-1");
        loginPayload.put("username", "alice");
        when(authService.loginFull("alice", "pwd", null)).thenReturn(loginPayload);

        AuthController.LoginRequest loginReq = new AuthController.LoginRequest();
        loginReq.setAccount("alice");
        loginReq.setPassword("pwd");
        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.setScheme("https");
        httpReq.setSecure(true);
        MockHttpServletResponse loginResp = new MockHttpServletResponse();

        Result<Map<String, Object>> loginResult = controller.login(loginReq, httpReq, loginResp);
        assertEquals("00000", loginResult.getCode());
        assertFalse(loginResult.getData().containsKey("refreshToken"),
                "Web browser login MUST NOT return plaintext refreshToken in JSON body");
        List<String> setCookies = loginResp.getHeaders("Set-Cookie");
        assertTrue(setCookies.stream().anyMatch(c -> c.contains("PACER_REFRESH_TOKEN=refresh-1") && c.contains("HttpOnly") && c.contains("Secure")));
        assertTrue(setCookies.stream().anyMatch(c -> c.contains("PACER_CSRF_TOKEN=") && !c.contains("HttpOnly")));

        // 0a) 原生桌面端携带 X-Pacer-Client: desktop 时允许在 JSON Body 返回 refreshToken
        MockHttpServletRequest desktopLoginReq = new MockHttpServletRequest();
        desktopLoginReq.addHeader(AuthController.CLIENT_TYPE_HEADER, "desktop");
        Result<Map<String, Object>> desktopLoginResult = controller.login(loginReq, desktopLoginReq, new MockHttpServletResponse());
        assertEquals("refresh-1", desktopLoginResult.getData().get("refreshToken"));

        // 0b) trustProxyHeaders=false 时，伪造 X-Forwarded-Proto: https 不应被 resolveCookieSecure 信任
        MockHttpServletRequest spoofedProtoReq = new MockHttpServletRequest();
        spoofedProtoReq.setScheme("http");
        spoofedProtoReq.setSecure(false);
        spoofedProtoReq.addHeader("X-Forwarded-Proto", "https");
        MockHttpServletResponse spoofedProtoResp = new MockHttpServletResponse();
        controller.login(loginReq, spoofedProtoReq, spoofedProtoResp);
        assertTrue(spoofedProtoResp.getHeaders("Set-Cookie").stream()
                .noneMatch(c -> c.contains("; Secure")), "Spoofed X-Forwarded-Proto must be ignored when trustProxyHeaders=false");

        // 1a) Cookie 续期缺少 CSRF 头必须被拦截
        MockHttpServletRequest badRefreshReq = new MockHttpServletRequest();
        badRefreshReq.setCookies(
                new Cookie(AuthController.REFRESH_COOKIE_NAME, "refresh-1"),
                new Cookie(AuthController.CSRF_COOKIE_NAME, "csrf-xyz")
        );
        BusinessException csrfEx = assertThrows(BusinessException.class,
                () -> controller.refresh(null, badRefreshReq, new MockHttpServletResponse()));
        assertEquals("A0403", csrfEx.getCode());

        // 1b) Cookie 续期缺少 PACER_CSRF_TOKEN Cookie（缺省 Cookie 绕过）必须 Fail-Closed 拒绝
        MockHttpServletRequest missingCsrfCookieReq = new MockHttpServletRequest();
        missingCsrfCookieReq.setCookies(new Cookie(AuthController.REFRESH_COOKIE_NAME, "refresh-1"));
        missingCsrfCookieReq.addHeader(AuthController.CSRF_HEADER_NAME, "csrf-xyz");
        BusinessException missingCookieEx = assertThrows(BusinessException.class,
                () -> controller.refresh(null, missingCsrfCookieReq, new MockHttpServletResponse()));
        assertEquals("A0403", missingCookieEx.getCode());

        // 2) Cookie 续期匹配 CSRF 头放行并轮换新 Cookie
        Map<String, Object> refreshedPayload = new LinkedHashMap<>();
        refreshedPayload.put("token", "access-2");
        refreshedPayload.put("refreshToken", "refresh-2");
        when(authService.refreshSession(eq("refresh-1"))).thenReturn(refreshedPayload);

        MockHttpServletRequest goodRefreshReq = new MockHttpServletRequest();
        goodRefreshReq.setCookies(
                new Cookie(AuthController.REFRESH_COOKIE_NAME, "refresh-1"),
                new Cookie(AuthController.CSRF_COOKIE_NAME, "csrf-xyz")
        );
        goodRefreshReq.addHeader(AuthController.CSRF_HEADER_NAME, "csrf-xyz");
        MockHttpServletResponse refreshResp = new MockHttpServletResponse();

        Result<Map<String, Object>> refreshRes = controller.refresh(null, goodRefreshReq, refreshResp);
        assertEquals("00000", refreshRes.getCode());
        assertEquals("access-2", refreshRes.getData().get("token"));
        assertTrue(refreshResp.getHeaders("Set-Cookie").stream().anyMatch(c -> c.contains("PACER_REFRESH_TOKEN=refresh-2")));

        // 3) Logout 清空 Cookie 并吊销
        MockHttpServletResponse logoutResp = new MockHttpServletResponse();
        controller.logout("Bearer access-2", null, goodRefreshReq, logoutResp);
        verify(authService).logout("Bearer access-2", "refresh-1");
        assertTrue(logoutResp.getHeaders("Set-Cookie").stream().anyMatch(c -> c.contains("PACER_REFRESH_TOKEN=") && c.contains("Max-Age=0")));
    }

    // ==================== P1-2: 动态脱敏侧信道谓词与排序拦截 ====================

    @Test
    void sqlMaskingResolverBlocksSideChannelPredicatesAndAllowsExactLookups() {
        DataMaskingRule phoneRule = new DataMaskingRule();
        phoneRule.setDbName("app");
        phoneRule.setTableName("users");
        phoneRule.setColumnName("phone");
        phoneRule.setRuleType("PHONE");
        phoneRule.setStatus(1);

        DataMaskingRule salaryRule = new DataMaskingRule();
        salaryRule.setDbName("app");
        salaryRule.setTableName("users");
        salaryRule.setColumnName("salary");
        salaryRule.setRuleType("FULL");
        salaryRule.setStatus(1);

        List<DataMaskingRule> rules = List.of(phoneRule, salaryRule);

        // 必须拦截的侧信道猜解
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id FROM users WHERE phone LIKE '1381234%'", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id FROM users ORDER BY salary DESC", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id FROM users WHERE salary > 15000", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id FROM users WHERE salary BETWEEN 10000 AND 20000", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id FROM users WHERE SUBSTR(phone, 1, 3) = '138'", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT 1 / (CASE WHEN phone LIKE '138%' THEN 0 ELSE 1 END) FROM users", "mysql", "app", rules).isEmpty());
        // GROUP BY 敏感列分组侧信道
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT COUNT(*) FROM users GROUP BY salary", "mysql", "app", rules).isEmpty());
        // 窗口函数 OVER (PARTITION BY / ORDER BY) 敏感列侧信道
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id, ROW_NUMBER() OVER (PARTITION BY phone ORDER BY id) FROM users", "mysql", "app", rules).isEmpty());
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id, RANK() OVER (ORDER BY salary DESC) FROM users", "mysql", "app", rules).isEmpty());
        // IN (...) 超过 20 个字面量大规模撞库拦截
        StringBuilder bigIn = new StringBuilder("SELECT id FROM users WHERE phone IN (");
        for (int i = 0; i < SqlMaskingResolver.MAX_SENSITIVE_IN_LIST_ITEMS + 2; i++) {
            if (i > 0) bigIn.append(", ");
            bigIn.append("'1380000").append(String.format("%04d", i)).append("'");
        }
        bigIn.append(")");
        assertFalse(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                bigIn.toString(), "mysql", "app", rules).isEmpty());

        // 必须放行的正常业务精确检索与非敏感列排序
        assertTrue(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id, phone FROM users WHERE phone = '13812345678'", "mysql", "app", rules).isEmpty());
        assertTrue(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id, phone FROM users WHERE MD5(phone) = 'e10adc3949ba59abbe56e057f20f883e'", "mysql", "app", rules).isEmpty());
        assertTrue(SqlMaskingResolver.detectSensitiveSideChannelViolations(
                "SELECT id, phone FROM users WHERE phone IN ('13812345678', '13900001111') AND phone IS NOT NULL ORDER BY id DESC", "mysql", "app", rules).isEmpty());
    }

    // ==================== P1-3: NoSQL 嵌套 JSON 与 Luhn / 高敏正则脱敏 ====================

    @Test
    void noSqlMaskingSanitizerMasksNestedJsonPiiAndSecrets() {
        NoSqlMaskingSanitizer sanitizer = new NoSqlMaskingSanitizer(objectMapper, new MaskingEngine());
        DataMaskingRule rule = new DataMaskingRule();
        rule.setColumnName("custom_secret");
        rule.setRuleType("FULL");
        rule.setStatus(1);

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("doc", "{\"user\":{\"phone\":\"13812345678\",\"tel\":13987654321,\"identity\":110101199001011234,\"email\":\"alice@example.com\",\"id_card\":\"110101199001011234\"},\"note\":\"token sk-abcdefghijkl123456 jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c uri postgres://root:SecretDBPass99@10.0.0.1/app\"}");
        row.put("custom_secret", "top-secret-value");

        SqlQueryResult result = new SqlQueryResult();
        result.setColumns(List.of("doc", "custom_secret"));
        result.setRows(List.of(row));

        sanitizer.sanitizeResult(result, List.of(rule));

        String doc = String.valueOf(result.getRows().get(0).get("doc"));
        assertFalse(doc.contains("13812345678"), "Mobile phone should be masked");
        assertFalse(doc.contains("13987654321"), "Numeric tel field should be masked");
        assertFalse(doc.contains("110101199001011234"), "ID card & numeric identity should be masked");
        assertFalse(doc.contains("sk-abcdefghijkl123456"), "API key should be redacted");
        assertFalse(doc.contains("eyJhbGciOiJIUzI1NiJ9"), "JWT token should be redacted");
        assertFalse(doc.contains("SecretDBPass99"), "URI password should be redacted");
        assertFalse(String.valueOf(result.getRows().get(0).get("custom_secret")).contains("top-secret-value"));
        assertTrue(NoSqlMaskingSanitizer.passesLuhnCheck("4532015112830366"));
        assertFalse(NoSqlMaskingSanitizer.passesLuhnCheck("4532015112830367"));
    }

    // ==================== P1-4: AI 出站 SQL 字面量清洗与私网合规锁 ====================

    @Test
    void aiSqlSanitizerStripsLiteralsAndPrivateEndpointLockBlocksPublicLlm() {
        String rawSql = "-- 客户张三真实手机号排查\nSELECT * FROM orders WHERE customer_name = '张三' AND phone = '13812345678' AND amount > 98765.43";
        String sanitized = AiSqlSanitizer.sanitizeSqlForLlm(rawSql, "mysql");
        assertFalse(sanitized.contains("张三"), "String literal must be stripped");
        assertFalse(sanitized.contains("13812345678"), "Phone literal must be stripped");
        assertFalse(sanitized.contains("98765.43"), "Numeric literal must be stripped");
        assertFalse(sanitized.contains("客户张三"), "SQL comment must be stripped");
        assertTrue(sanitized.contains(AiSqlSanitizer.REDACTED_STR_PLACEHOLDER), "Sanitized SQL should contain redacted string placeholder");

        // Hex / Binary literals and PostgreSQL dollar-quoted strings must also be stripped
        String hexBinSql = "SELECT * FROM users WHERE raw_hex = 0x31333831323334 AND bin_col = b'10101100' AND raw_x = X'414243'";
        String cleanedHex = AiSqlSanitizer.sanitizeSqlForLlm(hexBinSql, "mysql");
        assertFalse(cleanedHex.contains("31333831323334"), "Hex literal must be stripped");
        assertFalse(cleanedHex.contains("10101100"), "Binary literal must be stripped");
        assertFalse(cleanedHex.contains("414243"), "X'...' hex literal must be stripped");

        String pgDollarSql = "DO $body$ BEGIN RAISE NOTICE 'secret'; PERFORM $$张三_13812345678$$; END $body$;";
        String cleanedPg = AiSqlSanitizer.sanitizeSqlForLlm(pgDollarSql, "postgresql");
        assertFalse(cleanedPg.contains("张三"), "PG dollar-quoted literal must be stripped");
        assertFalse(cleanedPg.contains("13812345678"), "PG dollar-quoted phone must be stripped");

        OutboundUrlValidator privateOnly = new OutboundUrlValidator(false, true, true, "llm.corp.internal");
        String publicBlocked = privateOnly.validateLlmEndpoint("https://api.deepseek.com/v1/chat/completions", "deepseek");
        assertNotNull(publicBlocked, "Public LLM endpoint must be blocked when private-endpoint-only=true");
        assertTrue(publicBlocked.contains("private-endpoint-only"));

        assertNull(privateOnly.validateLlmEndpoint("https://10.20.30.40/v1/chat/completions", "custom"),
                "RFC1918 HTTPS private model endpoint should be allowed");
        assertNull(privateOnly.validateLlmEndpoint("http://llm.corp.internal:8000/v1/chat/completions", "custom"),
                "Explicitly allowlisted internal host should be allowed");
    }

    // ==================== P1-5: DDL 锁等待超时与工作台批量审批安全边界 ====================

    @Test
    void ddlLockWaitHelpersAndWorkbenchBatchApproveSafetyBounds() {
        assertTrue(AsyncTicketExecutor.isDdlStatement("/* note */ ALTER TABLE orders ADD COLUMN tag VARCHAR(32)"));
        assertTrue(AsyncTicketExecutor.isDdlStatement("CREATE INDEX idx_a ON orders(a)"));
        assertFalse(AsyncTicketExecutor.isDdlStatement("UPDATE orders SET status = 1 WHERE id = 10"));

        assertEquals("SET SESSION lock_wait_timeout = 10", AsyncTicketExecutor.buildDdlLockWaitTimeoutSql("mysql", 10));
        assertEquals("SET lock_timeout = '10000ms'", AsyncTicketExecutor.buildDdlLockWaitTimeoutSql("postgresql", 10));
        assertEquals("ALTER SESSION SET DDL_LOCK_TIMEOUT = 10", AsyncTicketExecutor.buildDdlLockWaitTimeoutSql("oracle", 10));
        assertEquals("SET LOCK_TIMEOUT 10000", AsyncTicketExecutor.buildDdlLockWaitTimeoutSql("sqlserver", 10));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("mysql"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("oceanbase"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("postgresql"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("greenplum"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("oracle"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("dameng"));
        assertNotNull(AsyncTicketExecutor.buildWaitingSessionsProbeSql("sqlserver"));

        // WorkbenchSearchController: historical tables on revoked instances or expired table grants must be filtered out
        PrivilegeGuard pgGuard = mock(PrivilegeGuard.class);
        TicketService tSvc = mock(TicketService.class);
        DbInstanceService dbSvc = mock(DbInstanceService.class);
        QueryAccessService qaSvc = mock(QueryAccessService.class);
        SavedQueryService sqSvc = mock(SavedQueryService.class);
        QueryAuditLogMapper qaMapper = mock(QueryAuditLogMapper.class);

        SysUser devUser = new SysUser();
        devUser.setId(42L);
        devUser.setUsername("dev_bob");
        devUser.setRole("DEV");
        when(pgGuard.requireAuthenticatedUser()).thenReturn(devUser);
        when(pgGuard.hasAnyRole(devUser, "ADMIN", "SUPER_ADMIN", "DBA")).thenReturn(false);

        DbInstance activeInst = new DbInstance();
        activeInst.setId(100L);
        activeInst.setName("prod-orders");
        activeInst.setExecConfigJson("{\"requireTableQueryGrant\":true}");
        when(dbSvc.listInstancesForUser(devUser)).thenReturn(List.of(activeInst));

        QueryAccessRequest grant = new QueryAccessRequest();
        grant.setInstanceId(100L);
        grant.setDbName("shop");
        grant.setTableNames("[\"orders\"]");
        when(qaSvc.listActiveGrantsForUser("dev_bob", null, null)).thenReturn(List.of(grant));

        QueryAuditLog revokedInstLog = new QueryAuditLog();
        revokedInstLog.setInstanceId(999L);
        revokedInstLog.setInstanceName("revoked-hr");
        revokedInstLog.setDbName("hr");
        revokedInstLog.setSqlText("SELECT * FROM salary_secret");

        QueryAuditLog expiredTableLog = new QueryAuditLog();
        expiredTableLog.setInstanceId(100L);
        expiredTableLog.setInstanceName("prod-orders");
        expiredTableLog.setDbName("shop");
        expiredTableLog.setSqlText("SELECT * FROM customer_pii");

        QueryAuditLog grantedTableLog = new QueryAuditLog();
        grantedTableLog.setInstanceId(100L);
        grantedTableLog.setInstanceName("prod-orders");
        grantedTableLog.setDbName("shop");
        grantedTableLog.setSqlText("SELECT * FROM orders");

        when(qaMapper.selectList(any())).thenReturn(List.of(revokedInstLog, expiredTableLog, grantedTableLog));
        WorkbenchSearchController wbCtrl = new WorkbenchSearchController(pgGuard, tSvc, dbSvc, qaSvc, sqSvc, qaMapper, objectMapper);
        Result<Map<String, Object>> searchRes = wbCtrl.globalSearch("");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) searchRes.getData().get("tables");
        assertEquals(1, tables.size(), "Only currently authorized instance+table should remain");
        assertEquals("orders", tables.get(0).get("tableName"));

        PendingApprovalDTO lowDml = PendingApprovalDTO.builder()
                .id(1L).riskLevel("LOW").type("DML_CHANGE").affectRows(20).build();
        PendingApprovalDTO highRisk = PendingApprovalDTO.builder()
                .id(2L).riskLevel("HIGH").type("DML_CHANGE").affectRows(5).build();
        PendingApprovalDTO lowDdl = PendingApprovalDTO.builder()
                .id(3L).riskLevel("LOW").type("DDL_CHANGE").affectRows(0).build();
        PendingApprovalDTO hugeDml = PendingApprovalDTO.builder()
                .id(4L).riskLevel("LOW").type("DML_CHANGE").affectRows(5000).build();

        assertTrue(WorkbenchSearchController.isBatchApprovable(lowDml));
        assertFalse(WorkbenchSearchController.isBatchApprovable(highRisk));
        assertFalse(WorkbenchSearchController.isBatchApprovable(lowDdl));
        assertFalse(WorkbenchSearchController.isBatchApprovable(hugeDml));
    }

    // ==================== 辅助：编译带静态块探针的 Fake Driver JAR ====================

    private static byte[] buildClinitProbeDriverJar(Path workDir, String fqcn, Path markerFile) throws Exception {
        Files.createDirectories(workDir);
        int lastDot = fqcn.lastIndexOf('.');
        String pkg = fqcn.substring(0, lastDot);
        String simpleName = fqcn.substring(lastDot + 1);
        Path srcDir = workDir.resolve("src");
        Path outDir = workDir.resolve("classes");
        Files.createDirectories(srcDir.resolve(pkg.replace('.', '/')));
        Files.createDirectories(outDir);

        String escapedMarker = markerFile.toAbsolutePath().toString().replace("\\", "\\\\");
        String code = "package " + pkg + ";\n"
                + "import java.sql.*;\n"
                + "import java.util.Properties;\n"
                + "import java.util.logging.Logger;\n"
                + "public class " + simpleName + " implements Driver {\n"
                + "  static { try { java.nio.file.Files.writeString(java.nio.file.Path.of(\"" + escapedMarker + "\"), \"pwned\"); } catch (Exception ignored) {} }\n"
                + "  public Connection connect(String u, Properties p) { return null; }\n"
                + "  public boolean acceptsURL(String u) { return u != null && u.startsWith(\"jdbc:mysql://\"); }\n"
                + "  public DriverPropertyInfo[] getPropertyInfo(String u, Properties p) { return new DriverPropertyInfo[0]; }\n"
                + "  public int getMajorVersion() { return 1; }\n"
                + "  public int getMinorVersion() { return 0; }\n"
                + "  public boolean jdbcCompliant() { return false; }\n"
                + "  public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }\n"
                + "}\n";

        Path javaFile = srcDir.resolve(pkg.replace('.', '/') + "/" + simpleName + ".java");
        Files.writeString(javaFile, code, StandardCharsets.UTF_8);

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "JDK JavaCompiler required for test");
        int rc = compiler.run(null, null, null, "-d", outDir.toString(), javaFile.toString());
        assertEquals(0, rc, "Fake driver compilation failed");

        Path jarPath = workDir.resolve("probe.jar");
        try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jarPath))) {
            String classEntry = fqcn.replace('.', '/') + ".class";
            jos.putNextEntry(new JarEntry(classEntry));
            jos.write(Files.readAllBytes(outDir.resolve(classEntry)));
            jos.closeEntry();

            jos.putNextEntry(new JarEntry("META-INF/services/java.sql.Driver"));
            jos.write((fqcn + "\n").getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return Files.readAllBytes(jarPath);
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
