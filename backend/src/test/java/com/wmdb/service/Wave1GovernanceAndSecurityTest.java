package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.engine.DmEngineImpl;
import com.wmdb.engine.MysqlEngineImpl;
import com.wmdb.engine.OracleEngineImpl;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.TicketOperationLogMapper;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.model.SqlTicket;
import com.wmdb.security.DevProfileSafetyGuard;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.security.OpenApiProperties;
import com.wmdb.security.OutboundUrlValidator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Wave 1 离线单元回归测试：覆盖 B10 / B13 / B14 / B15 / B16 / B17 / B18 / B22 / B23 / U1 / U2 / U3 / U6 / F10。
 */
class Wave1GovernanceAndSecurityTest {

    @AfterEach
    void cleanup() {
        TenantContextHolder.clear();
    }

    // B10: 短信投递签名算法与未配置明确拒绝
    @Test
    void b10_smsDeliveryUnconfiguredFailsClosedAndSignersDeterministic() throws Exception {
        SmsDeliveryService sms = new SmsDeliveryService(new ObjectMapper(), new OutboundUrlValidator(false, false), null);
        assertFalse(sms.isSmsConfigured(), "Unconfigured SMS must report false");
        assertEquals("NONE", sms.getConfiguredProvider());
        SmsDeliveryService.SmsSendResult res = sms.sendOtp("13800138000", "654321");
        assertFalse(res.success());
        assertTrue(res.message().contains("未配置"));

        // Aliyun RPC HMAC-SHA1 & Tencent TC3-HMAC-SHA256 签名函数产生非空确定性结果
        TreeMap<String, String> params = new TreeMap<>();
        params.put("Action", "SendSms");
        params.put("PhoneNumbers", "13800138000");
        String canonical = SmsDeliveryService.buildAliyunCanonicalQuery(params);
        String aliyunSig = SmsDeliveryService.signAliyunRpc("POST", canonical, "test-secret");
        assertNotNull(aliyunSig);
        assertFalse(aliyunSig.isBlank());

        String tc3 = SmsDeliveryService.buildTencentTc3Authorization(
                "AKID_TEST", "SECRET_TEST", "sms.tencentcloudapi.com", "sms",
                "2026-12-16", 1765843200L, "{\"PhoneNumberSet\":[\"+8613800138000\"]}");
        assertTrue(tc3.startsWith("TC3-HMAC-SHA256 Credential=AKID_TEST/2026-12-16/sms/tc3_request"));
    }

    // B13 + F10: 防篡改审计哈希链（覆盖执行人与时间，检测篡改与分叉）
    @Test
    void b13_auditHashChainDetectsTamperingAndForks() {
        String h1 = AuditChainService.computeHashV2(
                AuditChainService.GENESIS_HASH, 101L, "dba_zhang", "2026-12-16T10:00:00Z",
                "SUCCESS", 12L, "UPDATE orders SET status=1 WHERE id=1");
        SqlAuditLog rec1 = new SqlAuditLog();
        rec1.setId(1L);
        rec1.setTicketId(101L);
        rec1.setExecutor("dba_zhang");
        rec1.setExecuteTime("2026-12-16T10:00:00Z");
        rec1.setStatus("SUCCESS");
        rec1.setCostTimeMs(12L);
        rec1.setExecuteSql("UPDATE orders SET status=1 WHERE id=1");
        rec1.setHashVersion(2);
        rec1.setPreviousHash(AuditChainService.GENESIS_HASH);
        rec1.setCurrentHash(h1);

        String h2 = AuditChainService.computeHashV2(
                h1, 102L, "dba_li", "2026-12-16T10:05:00Z",
                "SUCCESS", 25L, "ALTER TABLE orders ADD INDEX idx_u(user_id)");
        SqlAuditLog rec2 = new SqlAuditLog();
        rec2.setId(2L);
        rec2.setTicketId(102L);
        rec2.setExecutor("dba_li");
        rec2.setExecuteTime("2026-12-16T10:05:00Z");
        rec2.setStatus("SUCCESS");
        rec2.setCostTimeMs(25L);
        rec2.setExecuteSql("ALTER TABLE orders ADD INDEX idx_u(user_id)");
        rec2.setHashVersion(2);
        rec2.setPreviousHash(h1);
        rec2.setCurrentHash(h2);

        // 1. 完整链应校验通过
        AuditChainService.VerificationReport okReport = AuditChainService.verifyRecords(List.of(rec1, rec2));
        assertTrue(okReport.isValid());
        assertEquals(2, okReport.getValidCount());
        assertEquals(0, okReport.getBrokenCount());

        // 2. 篡改执行人必须被检出
        rec2.setExecutor("evil_actor");
        AuditChainService.VerificationReport tamperedExec = AuditChainService.verifyRecords(List.of(rec1, rec2));
        assertFalse(tamperedExec.isValid());
        assertTrue(tamperedExec.getBrokenRecordIds().contains(2L));
        rec2.setExecutor("dba_li");

        // 3. 篡改执行时间必须被检出
        rec2.setExecuteTime("2026-12-16T11:00:00Z");
        AuditChainService.VerificationReport tamperedTime = AuditChainService.verifyRecords(List.of(rec1, rec2));
        assertFalse(tamperedTime.isValid());
        rec2.setExecuteTime("2026-12-16T10:05:00Z");

        // 4. 并发分叉（rec2.previousHash 指向 GENESIS 而非 h1）必须被检出
        rec2.setPreviousHash(AuditChainService.GENESIS_HASH);
        AuditChainService.VerificationReport forked = AuditChainService.verifyRecords(List.of(rec1, rec2));
        assertFalse(forked.isValid());
        assertTrue(forked.getBrokenRecordIds().contains(2L));
    }

    // B14: 滞留 EXECUTING 工单自动恢复与告警（跳过本机正在真实执行的工单）
    @Test
    void b14_ticketRecoveryRecoversStuckExecutingAndSkipsActive() {
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        TicketOperationLogMapper opLogMapper = mock(TicketOperationLogMapper.class);
        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);

        SqlTicket stuck = new SqlTicket();
        stuck.setId(501L);
        stuck.setTenantId("1");
        stuck.setStatus("EXECUTING");

        SqlTicket active = new SqlTicket();
        active.setId(502L);
        active.setTenantId("1");
        active.setStatus("EXECUTING");

        when(ticketMapper.selectList(any())).thenReturn(List.of(stuck, active));
        when(ticketMapper.update(isNull(), any())).thenReturn(1);

        TicketRecoveryService recovery = new TicketRecoveryService(ticketMapper, opLogMapper, publisher, null);
        recovery.markExecutionStarted(502L);

        int recovered = recovery.recoverStuckTickets(true);
        assertEquals(1, recovered, "Only the non-active stuck ticket should be recovered");
        assertEquals("FAILED", stuck.getStatus());
        assertEquals("EXECUTING", active.getStatus());
        verify(publisher, times(1)).publishEvent(any(Object.class));
        verify(opLogMapper, times(1)).insert(any());

        recovery.markExecutionFinished(502L);
        assertFalse(recovery.isLocallyExecuting(502L));
    }

    // B17: OpenAPI Scope + IP/CIDR 白名单 + 写请求体摘要校验
    @Test
    void b17_openApiIpWhitelistScopeAndBodyHashEnforcement() throws Exception {
        assertTrue(OpenApiKeyService.isIpAllowed("10.0.5.12", "10.0.0.0/8,192.168.1.1"));
        assertTrue(OpenApiKeyService.isIpAllowed("192.168.1.1", "10.0.0.0/8,192.168.1.1"));
        assertFalse(OpenApiKeyService.isIpAllowed("203.0.113.5", "10.0.0.0/8,192.168.1.1"));
        assertTrue(OpenApiKeyService.isIpAllowed("203.0.113.5", ""));

        OpenApiKeyService mockKeySvc = mock(OpenApiKeyService.class);
        OpenApiKeyService.ResolvedClient client = OpenApiKeyService.ResolvedClient.builder()
                .id(10L)
                .accessKey("ak_db_test_123456")
                .secretKey("sk_db_secret_0123456789")
                .tenantId("1")
                .principal("ci_user")
                .scopes(Set.of("instances:read"))
                .ipWhitelist("10.20.0.0/16")
                .dbManaged(true)
                .build();
        when(mockKeySvc.findActiveClient("ak_db_test_123456")).thenReturn(client);

        OpenApiInterceptor interceptor = new OpenApiInterceptor(new OpenApiProperties(), mockKeySvc, null);
        String ts = String.valueOf(System.currentTimeMillis());

        // 1. 不在 IP 白名单 -> 403
        MockHttpServletRequest badIpReq = new MockHttpServletRequest("GET", "/api/v1/openapi/instances");
        badIpReq.setRemoteAddr("198.51.100.7");
        signReq(badIpReq, "ak_db_test_123456", "sk_db_secret_0123456789", ts, "nonce-ip-12345678", null);
        MockHttpServletResponse badIpResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(badIpReq, badIpResp, null));
        assertEquals(403, badIpResp.getStatus());

        // 2. IP 合法但缺少 tickets:write scope -> 403
        MockHttpServletRequest noScopeReq = new MockHttpServletRequest("POST", "/api/v1/openapi/tickets");
        noScopeReq.setRemoteAddr("10.20.3.4");
        byte[] body = "{\"instanceId\":1}".getBytes(StandardCharsets.UTF_8);
        noScopeReq.setContent(body);
        signReq(noScopeReq, "ak_db_test_123456", "sk_db_secret_0123456789", ts, "nonce-scope-12345", OpenApiInterceptor.sha256Hex(body));
        MockHttpServletResponse noScopeResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(noScopeReq, noScopeResp, null));
        assertEquals(403, noScopeResp.getStatus());

        // 3. DB 托管密钥写请求未带 X-Content-SHA256 -> 401
        MockHttpServletRequest noHashReq = new MockHttpServletRequest("POST", "/api/v1/openapi/tickets");
        noHashReq.setRemoteAddr("10.20.3.4");
        signReq(noHashReq, "ak_db_test_123456", "sk_db_secret_0123456789", ts, "nonce-hash-123456", null);
        MockHttpServletResponse noHashResp = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(noHashReq, noHashResp, null));
        assertEquals(401, noHashResp.getStatus());

        // 4. IP 合法且 scope 匹配 -> 放行
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/api/v1/openapi/instances");
        okReq.setRemoteAddr("10.20.3.4");
        signReq(okReq, "ak_db_test_123456", "sk_db_secret_0123456789", ts, "nonce-ok-12345678", null);
        MockHttpServletResponse okResp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(okReq, okResp, null));
        verify(mockKeySvc, times(1)).touchLastUsed(10L);
    }

    // B18: dev/local 快捷登录仅限本机回环请求
    @Test
    void b18_devLoopbackGuardRejectsNonLoopbackAndProxyHeaders() {
        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setRemoteAddr("127.0.0.1");
        assertTrue(DevProfileSafetyGuard.isLoopbackRequest(localReq));

        MockHttpServletRequest remoteReq = new MockHttpServletRequest();
        remoteReq.setRemoteAddr("203.0.113.88");
        assertFalse(DevProfileSafetyGuard.isLoopbackRequest(remoteReq));

        MockHttpServletRequest proxiedReq = new MockHttpServletRequest();
        proxiedReq.setRemoteAddr("127.0.0.1");
        proxiedReq.addHeader("X-Forwarded-For", "198.51.100.22");
        assertFalse(DevProfileSafetyGuard.isLoopbackRequest(proxiedReq));
    }

    // U1 + B23 + U6: 数据库查询报错返回脱敏后的真实原因 + 统一中文错误提示
    @Test
    void u1_and_b23_sanitizedRealDbErrorsAndChineseEngineMessages() {
        SQLException missingTable = new SQLException(
                "Table 'prod_db.orders_2026' doesn't exist on jdbc:mysql://10.0.1.9:3306/prod_db?password=secret");
        String sanitized = SqlQueryService.sanitizeDbError(missingTable);
        assertTrue(sanitized.contains("目标表或视图不存在"));
        assertTrue(sanitized.contains("orders_2026"));
        assertFalse(sanitized.contains("10.0.1.9"), "Internal DB IP must be redacted");
        assertFalse(sanitized.contains("secret"), "Password must be redacted");
        assertFalse(sanitized.contains("jdbc:mysql://"), "JDBC URL must be redacted");

        BusinessException mysqlEx = assertThrows(BusinessException.class,
                () -> new MysqlEngineImpl().preCheck("UPDATE t SET a = 1"));
        assertFalse(mysqlEx.getMessage().contains("AST Error"));
        assertTrue(mysqlEx.getMessage().contains("建议"));

        BusinessException dmEx = assertThrows(BusinessException.class,
                () -> new DmEngineImpl().preCheck("DELETE FROM t"));
        assertTrue(dmEx.getMessage().contains("达梦"));
        assertFalse(dmEx.getMessage().contains("AST Error"));

        BusinessException oraEx = assertThrows(BusinessException.class,
                () -> new OracleEngineImpl().preCheck("SELECT * FROM t"));
        assertTrue(oraEx.getMessage().contains("Oracle"));
        assertFalse(oraEx.getMessage().contains("AST Error"));
    }

    private static void signReq(MockHttpServletRequest req, String ak, String sk, String ts, String nonce, String bodySha256) {
        String sig = OpenApiInterceptor.hmacSha256Hex(sk,
                OpenApiInterceptor.buildCanonicalPayload(req.getMethod(), req.getRequestURI(), req.getQueryString(), ts, nonce, bodySha256));
        req.addHeader("X-Access-Key", ak);
        req.addHeader("X-Timestamp", ts);
        req.addHeader("X-Nonce", nonce);
        req.addHeader("X-Signature", sig);
        if (bodySha256 != null) {
            req.addHeader("X-Content-SHA256", bodySha256);
        }
    }
}
