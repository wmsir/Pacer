package com.wmdb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.service.ClientVersionService;
import com.wmdb.service.ClientVersionService.ClientCheckRequest;
import com.wmdb.service.ClientVersionService.ClientCheckResponse;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 桌面端版本检测与真实客户端 IP 提取单元测试（零外部依赖 / 零数据库）
 */
public class ClientVersionServiceTest {

    @Test
    void testCompareSemver() {
        assertTrue(ClientVersionService.compareSemver("0.10.5", "0.10.6") < 0);
        assertTrue(ClientVersionService.compareSemver("0.10.9", "0.10.10") < 0);
        assertEquals(0, ClientVersionService.compareSemver("pacer-v0.10.6", "0.10.6"));
        assertEquals(0, ClientVersionService.compareSemver("v0.10.6-rc1", "0.10.6"));
        assertTrue(ClientVersionService.compareSemver("1.0.0", "0.10.6") > 0);
        assertTrue(ClientVersionService.compareSemver("0.10.6", "0.9.99") > 0);
    }

    @Test
    void testExtractClientIpPriorityAndSanitization() {
        MockHttpServletRequest reqRealIp = new MockHttpServletRequest();
        reqRealIp.addHeader("X-Real-IP", "203.0.113.10");
        reqRealIp.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");
        reqRealIp.setRemoteAddr("127.0.0.1");
        assertEquals("203.0.113.10", ClientVersionService.extractClientIp(reqRealIp));

        MockHttpServletRequest reqXff = new MockHttpServletRequest();
        reqXff.addHeader("X-Forwarded-For", "198.51.100.8, 172.16.0.2");
        reqXff.setRemoteAddr("127.0.0.1");
        assertEquals("198.51.100.8", ClientVersionService.extractClientIp(reqXff));

        MockHttpServletRequest reqMalicious = new MockHttpServletRequest();
        reqMalicious.addHeader("X-Real-IP", "192.0.2.5\r\n<script>alert(1)</script>");
        // 非法的 X-Real-IP 被整体丢弃，回退到连接来源地址（MockHttpServletRequest 默认 127.0.0.1）
        assertEquals("127.0.0.1", ClientVersionService.extractClientIp(reqMalicious));

        MockHttpServletRequest reqFallback = new MockHttpServletRequest();
        reqFallback.setRemoteAddr("10.20.30.40");
        assertEquals("10.20.30.40", ClientVersionService.extractClientIp(reqFallback));
    }

    @Test
    void testCheckAndRecordStartupOfflineMode() {
        ClientVersionService service = new ClientVersionService(null, new ObjectMapper());
        service.configureForTest("0.10.6", "0.10.0", "https://github.com/wmsir/Pacer/releases/tag/pacer-v0.10.6", false);

        ClientCheckRequest req = new ClientCheckRequest();
        req.setApp("pacer-desktop");
        req.setVersion("0.10.5");
        req.setOs("windows");
        req.setArch("x86_64");
        req.setInstallId("test-device-001");
        req.setLocalIp("192.168.1.88");
        req.setLocale("zh-CN");
        req.setTrigger("startup");

        MockHttpServletRequest httpReq = new MockHttpServletRequest();
        httpReq.addHeader("X-Forwarded-For", "203.0.113.55, 10.0.0.1");
        httpReq.addHeader("User-Agent", "Pacer-Desktop/0.10.5");

        ClientCheckResponse resp = service.checkAndRecordStartup(req, httpReq);
        assertEquals("0.10.5", resp.getCurrentVersion());
        assertEquals("0.10.6", resp.getLatestVersion());
        assertTrue(resp.isHasUpdate());
        assertFalse(resp.isForceUpdate());
        assertEquals("203.0.113.55", resp.getClientIp());
        assertEquals("192.168.1.88", resp.getLocalIp());
        assertFalse(resp.isRecorded());

        req.setVersion("0.9.9");
        ClientCheckResponse forcedResp = service.checkAndRecordStartup(req, httpReq);
        assertTrue(forcedResp.isHasUpdate());
        assertTrue(forcedResp.isForceUpdate());

        req.setVersion("0.10.6");
        ClientCheckResponse currentResp = service.checkAndRecordStartup(req, httpReq);
        assertFalse(currentResp.isHasUpdate());
        assertFalse(currentResp.isForceUpdate());
    }
}
