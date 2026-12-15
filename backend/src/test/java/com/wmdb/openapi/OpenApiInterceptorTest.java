package com.wmdb.openapi;

import com.wmdb.config.TenantContextHolder;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.security.OpenApiProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OpenApiInterceptorTest {

    private static final String AK = "ci-bot";
    private static final String SK = "test-secret-key-0123456789";

    private OpenApiInterceptor newInterceptor() {
        OpenApiProperties props = new OpenApiProperties();
        OpenApiProperties.ClientConfig client = new OpenApiProperties.ClientConfig();
        client.setSecretKey(SK);
        client.setPrincipal("devops");
        client.setTenantId("1");
        props.getClients().put(AK, client);
        return new OpenApiInterceptor(props);
    }

    @AfterEach
    void clearTenant() {
        TenantContextHolder.clear();
    }

    private MockHttpServletRequest signed(String method, String path, String query, byte[] body, boolean includeBodyHash) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, path);
        req.setQueryString(query);
        if (body != null) req.setContent(body);
        String ts = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        String bodyHash = includeBodyHash ? OpenApiInterceptor.sha256Hex(body) : null;
        String sig = OpenApiInterceptor.hmacSha256Hex(SK,
                OpenApiInterceptor.buildCanonicalPayload(method, path, query, ts, nonce, bodyHash));
        req.addHeader("X-Access-Key", AK);
        req.addHeader("X-Signature", sig);
        req.addHeader("X-Timestamp", ts);
        req.addHeader("X-Nonce", nonce);
        if (bodyHash != null) req.addHeader("X-Content-SHA256", bodyHash);
        return req;
    }

    @Test
    void getWithoutBodyHashStillWorks() throws Exception {
        MockHttpServletRequest req = signed("GET", "/api/v1/openapi/tickets", "page=1&size=5", null, false);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(newInterceptor().preHandle(req, resp, null));
        assertEquals("devops", req.getAttribute(OpenApiInterceptor.ATTR_PRINCIPAL));
        assertNull(req.getAttribute(OpenApiInterceptor.ATTR_BODY_SHA256));
    }

    @Test
    void bodyHashIsPartOfSignature() throws Exception {
        byte[] body = "{\"instanceId\":1}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest req = signed("POST", "/api/v1/openapi/tickets", null, body, true);
        assertTrue(newInterceptor().preHandle(req, new MockHttpServletResponse(), null));
        assertEquals(OpenApiInterceptor.sha256Hex(body), req.getAttribute(OpenApiInterceptor.ATTR_BODY_SHA256));
    }

    @Test
    void swappingBodyHashHeaderBreaksSignature() throws Exception {
        byte[] body = "{\"instanceId\":1}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest req = signed("POST", "/api/v1/openapi/tickets", null, body, true);
        // 攻击者替换请求体并改写哈希头，但无法重新签名
        MockHttpServletRequest forged = new MockHttpServletRequest("POST", "/api/v1/openapi/tickets");
        forged.addHeader("X-Access-Key", req.getHeader("X-Access-Key"));
        forged.addHeader("X-Signature", req.getHeader("X-Signature"));
        forged.addHeader("X-Timestamp", req.getHeader("X-Timestamp"));
        forged.addHeader("X-Nonce", req.getHeader("X-Nonce"));
        forged.addHeader("X-Content-SHA256", OpenApiInterceptor.sha256Hex("{\"instanceId\":2}".getBytes(StandardCharsets.UTF_8)));
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertFalse(newInterceptor().preHandle(forged, resp, null));
        assertEquals(401, resp.getStatus());
    }

    @Test
    void malformedBodyHashRejected() throws Exception {
        MockHttpServletRequest req = signed("GET", "/api/v1/openapi/instances", null, null, false);
        req.addHeader("X-Content-SHA256", "not-a-hash");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertFalse(newInterceptor().preHandle(req, resp, null));
        assertEquals(401, resp.getStatus());
    }

    @Test
    void sha256OfEmptyBodyIsWellKnown() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                OpenApiInterceptor.sha256Hex(new byte[0]));
    }
}
