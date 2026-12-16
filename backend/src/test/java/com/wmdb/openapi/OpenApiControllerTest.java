package com.wmdb.openapi;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.controller.OpenApiController;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.security.OpenApiInterceptor;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.TicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpenApiControllerTest {

    private TicketService ticketService;
    private DbInstanceService dbInstanceService;
    private OpenApiController controller;

    @BeforeEach
    void setUp() {
        ticketService = mock(TicketService.class);
        dbInstanceService = mock(DbInstanceService.class);
        controller = new OpenApiController(ticketService, dbInstanceService, new ObjectMapper());
    }

    private MockHttpServletRequest authed(byte[] signedBody) {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute(OpenApiInterceptor.ATTR_PRINCIPAL, "devops");
        req.setAttribute(OpenApiInterceptor.ATTR_TENANT_ID, "1");
        req.setAttribute(OpenApiInterceptor.ATTR_CLIENT_KEY, "ci-bot");
        if (signedBody != null) {
            req.setAttribute(OpenApiInterceptor.ATTR_BODY_SHA256, OpenApiInterceptor.sha256Hex(signedBody));
        }
        return req;
    }

    private static byte[] json(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void submitRequiresSignedBodyHash() throws Exception {
        byte[] body = json("{\"instanceId\":1,\"dbName\":\"app\",\"sqlText\":\"select 1\"}");
        Result<Map<String, Object>> r = controller.submitTicket(body, authed(null));
        assertEquals("A0220", r.getCode());
        verify(ticketService, never()).submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void submitRejectsBodyThatDoesNotMatchSignedHash() throws Exception {
        byte[] signed = json("{\"instanceId\":1,\"dbName\":\"app\",\"sqlText\":\"select 1\"}");
        byte[] tampered = json("{\"instanceId\":1,\"dbName\":\"app\",\"sqlText\":\"drop table t\"}");
        Result<Map<String, Object>> r = controller.submitTicket(tampered, authed(signed));
        assertEquals("A0220", r.getCode());
        verify(ticketService, never()).submitTicket(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void submitRejectsPrincipalWithoutPlatformUser() throws Exception {
        byte[] body = json("{\"instanceId\":1,\"dbName\":\"app\",\"sqlText\":\"select 1\"}");
        when(ticketService.getSysUserByPrincipal("devops")).thenReturn(null);
        Result<Map<String, Object>> r = controller.submitTicket(body, authed(body));
        assertEquals("A0403", r.getCode());
    }

    @Test
    void submitValidatesFields() throws Exception {
        when(ticketService.getSysUserByPrincipal("devops")).thenReturn(new SysUser());
        byte[] noSql = json("{\"instanceId\":1,\"dbName\":\"app\"}");
        assertEquals("A0400", controller.submitTicket(noSql, authed(noSql)).getCode());
        byte[] badType = json("{\"instanceId\":1,\"dbName\":\"app\",\"sqlText\":\"select 1\",\"type\":\"EXPORT\"}");
        assertEquals("A0400", controller.submitTicket(badType, authed(badType)).getCode());
        byte[] notJson = json("instanceId=1");
        assertEquals("A0400", controller.submitTicket(notJson, authed(notJson)).getCode());
    }

    @Test
    void submitGoesThroughNormalTicketFlowAsBoundUser() throws Exception {
        when(ticketService.getSysUserByPrincipal("devops")).thenReturn(new SysUser());
        SqlTicket created = new SqlTicket();
        created.setId(42L);
        created.setStatus("PENDING_APPROVAL");
        created.setInstanceId(7L);
        created.setDbName("app");
        when(ticketService.submitTicket(eq("devops"), eq(7L), eq("app"), eq("DDL_CHANGE"), eq("发布 v2.3"),
                eq("ALTER TABLE t ADD c INT"), isNull(), isNull(), eq("ALTER TABLE t DROP c"), isNull())).thenReturn(created);

        byte[] body = json("{\"instanceId\":7,\"dbName\":\"app\",\"sqlText\":\"ALTER TABLE t ADD c INT\","
                + "\"rollbackSqlText\":\"ALTER TABLE t DROP c\",\"reason\":\"发布 v2.3\",\"type\":\"ddl_change\"}");
        Result<Map<String, Object>> r = controller.submitTicket(body, authed(body));
        assertEquals("00000", r.getCode());
        assertEquals(42L, r.getData().get("ticketId"));
        assertEquals("PENDING_APPROVAL", r.getData().get("status"));
    }

    @Test
    void instancesNeverExposeConnectionDetails() {
        SysUser user = new SysUser();
        when(ticketService.getSysUserByPrincipal("devops")).thenReturn(user);
        DbInstance ok = new DbInstance();
        ok.setId(1L);
        ok.setName("订单库");
        ok.setDbType("mysql");
        ok.setEnv("PROD");
        ok.setStatus("APPROVED");
        ok.setHost("10.0.0.5");
        ok.setUsername("root");
        ok.setPasswordCipher("cipher");
        ok.setJdbcUrl("jdbc:mysql://10.0.0.5/app");
        DbInstance disabled = new DbInstance();
        disabled.setId(2L);
        disabled.setStatus("DISABLED");
        when(dbInstanceService.listInstancesForUser(user)).thenReturn(List.of(ok, disabled));

        Result<List<Map<String, Object>>> r = controller.listInstances(authed(null));
        assertEquals(1, r.getData().size());
        Map<String, Object> m = r.getData().get(0);
        assertEquals(1L, m.get("instanceId"));
        assertFalse(m.containsKey("host"));
        assertFalse(m.toString().contains("10.0.0.5"));
        assertFalse(m.toString().contains("cipher"));
        assertFalse(m.toString().contains("root"));
    }

    @Test
    void detailHidesTicketsFromOtherTenants() {
        SqlTicket t = new SqlTicket();
        t.setId(5L);
        t.setTenantId("2");
        when(ticketService.getTicketDetail(5L, "devops")).thenReturn(Map.of("ticket", t));
        assertEquals("A0403", controller.getTicket(5L, authed(null)).getCode());
    }
}
