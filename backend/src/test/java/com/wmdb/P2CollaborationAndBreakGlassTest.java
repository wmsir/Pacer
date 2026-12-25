package com.wmdb;

import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.BreakGlassRecordMapper;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.mapper.SysUserMapper;
import com.wmdb.model.BreakGlassRecord;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SqlTicketDetail;
import com.wmdb.model.SysUser;
import com.wmdb.service.AuditChainService;
import com.wmdb.service.BreakGlassService;
import com.wmdb.service.ImInteractiveCardService;
import com.wmdb.service.RealtimeEventBus;
import com.wmdb.service.TicketCollaborationService;
import com.wmdb.service.TicketService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * P2 协作评审、SQL 版本对比、DDL+DML 拆分、双人应急破窗、即时通讯审批卡片及实时推送总线单元测试
 */
class P2CollaborationAndBreakGlassTest {

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. SQL 逐行 LCS Diff 算法验证
    // =========================================================================

    @Test
    void sqlLineDiffComputesContextAddedRemovedAndLineNumbersAccurately() {
        String oldSql = String.join("\n",
                "ALTER TABLE orders",
                "  ADD COLUMN tag VARCHAR(32),",
                "  ADD COLUMN legacy_flag TINYINT DEFAULT 0;",
                "UPDATE orders SET tag = 'init' WHERE id = 1;"
        );
        String newSql = String.join("\n",
                "ALTER TABLE orders",
                "  ADD COLUMN tag VARCHAR(64) NOT NULL DEFAULT '' COMMENT '标签',",
                "  ADD COLUMN ext_code VARCHAR(32) NOT NULL DEFAULT '' COMMENT '扩展码';",
                "UPDATE orders SET tag = 'init' WHERE id = 1;"
        );

        TicketCollaborationService.SqlRevisionDiffDTO diff = TicketCollaborationService.computeLineDiff(oldSql, newSql);
        assertEquals(2, diff.getUnchangedCount());
        assertEquals(2, diff.getRemovedCount());
        assertEquals(2, diff.getAddedCount());
        assertEquals(6, diff.getLines().size());

        assertEquals("CONTEXT", diff.getLines().get(0).getType());
        assertEquals(1, diff.getLines().get(0).getOldLineNo());
        assertEquals(1, diff.getLines().get(0).getNewLineNo());

        assertEquals("CONTEXT", diff.getLines().get(5).getType());
        assertEquals(4, diff.getLines().get(5).getOldLineNo());
        assertEquals(4, diff.getLines().get(5).getNewLineNo());

        long removedWithNullNew = diff.getLines().stream()
                .filter(l -> "REMOVED".equals(l.getType()) && l.getOldLineNo() != null && l.getNewLineNo() == null)
                .count();
        long addedWithNullOld = diff.getLines().stream()
                .filter(l -> "ADDED".equals(l.getType()) && l.getOldLineNo() == null && l.getNewLineNo() != null)
                .count();
        assertEquals(2, removedWithNullNew);
        assertEquals(2, addedWithNullOld);

        // 相同脚本零变更
        TicketCollaborationService.SqlRevisionDiffDTO identical = TicketCollaborationService.computeLineDiff(oldSql, oldSql);
        assertEquals(0, identical.getAddedCount());
        assertEquals(0, identical.getRemovedCount());
        assertEquals(4, identical.getUnchangedCount());

        // 空脚本对比
        TicketCollaborationService.SqlRevisionDiffDTO fromEmpty = TicketCollaborationService.computeLineDiff("", "SELECT 1;\nSELECT 2;");
        assertEquals(2, fromEmpty.getAddedCount());
        assertEquals(0, fromEmpty.getRemovedCount());
        assertEquals(0, fromEmpty.getUnchangedCount());
    }

    // =========================================================================
    // 2. DDL + DML 混写事务边界分析与分段拆分
    // =========================================================================

    @Test
    void mixedScriptAnalyzerDetectsImplicitCommitBoundaryAndSplitsSegments() {
        String mixedSql = ""
                + "-- 新增标签列\n"
                + "ALTER TABLE orders ADD COLUMN tag VARCHAR(32) NOT NULL DEFAULT '';\n"
                + "UPDATE orders SET tag = 'vip;gold' WHERE id = 1001;\n"
                + "INSERT INTO order_audit(order_id, note) VALUES (1001, 'tagged');\n"
                + "CREATE INDEX idx_orders_tag ON orders(tag);\n";

        TicketCollaborationService.MixedScriptAnalysisDTO analysis =
                TicketCollaborationService.analyzeMixedScript(mixedSql, "mysql");

        assertTrue(analysis.isHasDdl());
        assertTrue(analysis.isHasDml());
        assertTrue(analysis.isMixed());
        assertEquals(4, analysis.getTotalStatements());
        assertNotNull(analysis.getWarningMessage());
        assertEquals(3, analysis.getSegments().size());

        // 段 1: DDL (ALTER TABLE)
        TicketCollaborationService.ScriptSegment seg1 = analysis.getSegments().get(0);
        assertEquals(1, seg1.getSeqOrder());
        assertEquals("DDL", seg1.getCategory());
        assertEquals("DDL_CHANGE", seg1.getTicketType());
        assertEquals(1, seg1.getStatementCount());
        assertTrue(seg1.getSqlText().toUpperCase(Locale.ROOT).contains("ALTER TABLE"));

        // 段 2: 连续两条 DML 合并为一段 (UPDATE + INSERT)，且字符串字面量内的分号未误切分
        TicketCollaborationService.ScriptSegment seg2 = analysis.getSegments().get(1);
        assertEquals(2, seg2.getSeqOrder());
        assertEquals("DML", seg2.getCategory());
        assertEquals("DML_CHANGE", seg2.getTicketType());
        assertEquals(2, seg2.getStatementCount());
        assertTrue(seg2.getSqlText().contains("'vip;gold'"));

        // 段 3: DDL (CREATE INDEX)
        TicketCollaborationService.ScriptSegment seg3 = analysis.getSegments().get(2);
        assertEquals(3, seg3.getSeqOrder());
        assertEquals("DDL", seg3.getCategory());
        assertEquals("DDL_CHANGE", seg3.getTicketType());
        assertEquals(1, seg3.getStatementCount());

        // 纯 DML 不触发混写告警
        TicketCollaborationService.MixedScriptAnalysisDTO pureDml =
                TicketCollaborationService.analyzeMixedScript(
                        "UPDATE orders SET status = 2 WHERE id = 1; DELETE FROM orders WHERE id = 2;", "mysql");
        assertFalse(pureDml.isHasDdl());
        assertTrue(pureDml.isHasDml());
        assertFalse(pureDml.isMixed());
        assertEquals(1, pureDml.getSegments().size());
        assertNull(pureDml.getWarningMessage());
    }

    // =========================================================================
    // 3. 双人应急破窗通道：防自审、确认码核验、激活窗口与事后补审职责分离
    // =========================================================================

    @Test
    void breakGlassEnforcesDualPersonControlConfirmCodeActiveWindowAndSeparatePostReview() {
        BreakGlassRecordMapper recordMapper = mock(BreakGlassRecordMapper.class);
        DbInstanceMapper instanceMapper = mock(DbInstanceMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        AuditChainService auditChainService = mock(AuditChainService.class);
        RealtimeEventBus eventBus = spy(new RealtimeEventBus());

        BreakGlassService service = new BreakGlassService(recordMapper, instanceMapper, userMapper);
        service.setAuditChainService(auditChainService);
        service.setRealtimeEventBus(eventBus);

        SysUser applicant = SysUser.builder()
                .id(1L).username("dev_alice").realName("Alice").role("DEV").status(1).tenantId("1").build();
        SysUser coApprover = SysUser.builder()
                .id(2L).username("dba_bob").realName("Bob").role("DBA").status(1).tenantId("1").build();
        SysUser auditor = SysUser.builder()
                .id(3L).username("sec_carol").realName("Carol").role("AUDITOR").status(1).tenantId("1").build();

        DbInstance prodInst = DbInstance.builder()
                .id(88L).name("prod-core-mysql").env("PROD").dbType("mysql").tenantId("1").build();

        when(instanceMapper.selectById(88L)).thenReturn(prodInst);
        when(userMapper.selectOne(any())).thenReturn(coApprover);

        Map<Long, BreakGlassRecord> store = new LinkedHashMap<>();
        AtomicInteger idSeq = new AtomicInteger(100);
        when(recordMapper.insert(any(BreakGlassRecord.class))).thenAnswer(inv -> {
            BreakGlassRecord rec = inv.getArgument(0);
            rec.setId((long) idSeq.incrementAndGet());
            store.put(rec.getId(), rec);
            return 1;
        });
        when(recordMapper.selectById(anyLong())).thenAnswer(inv -> store.get(inv.getArgument(0)));
        when(recordMapper.updateById(any(BreakGlassRecord.class))).thenAnswer(inv -> {
            BreakGlassRecord rec = inv.getArgument(0);
            store.put(rec.getId(), rec);
            return 1;
        });

        // 3.1 拒绝申请人指定自己作为第二复核人
        BusinessException selfEx = assertThrows(BusinessException.class, () ->
                service.requestBreakGlass(applicant, 88L, "orders", "INC-2026-001",
                        "生产订单阻塞抢修", "dev_alice", null, 30));
        assertEquals("A0400", selfEx.getCode());

        // 3.2 正常发起双人破窗申请
        Map<String, Object> reqRes = service.requestBreakGlass(
                applicant, 88L, "orders", "INC-2026-001", "生产核心索引热点紧急止血", "dba_bob", null, 45);
        BreakGlassRecord created = (BreakGlassRecord) reqRes.get("record");
        String confirmCode = (String) reqRes.get("confirmCode");
        assertNotNull(created);
        assertNotNull(created.getId());
        assertEquals("PENDING_CONFIRM", created.getStatus());
        assertEquals("PENDING_REVIEW", created.getPostReviewStatus());
        assertNotNull(confirmCode);
        assertTrue(confirmCode.matches("^\\d{6}$"));
        assertNotEquals(confirmCode, created.getConfirmCodeHash());
        assertNotNull(created.getPostReviewDueAt());

        // 3.3 申请人本人试图确认破窗 -> 拒绝
        assertThrows(BusinessException.class, () ->
                service.confirmBreakGlass(created.getId(), applicant, confirmCode, null));

        // 3.4 错误确认码 -> 拒绝
        String wrongCode = "000000".equals(confirmCode) ? "999999" : "000000";
        assertThrows(BusinessException.class, () ->
                service.confirmBreakGlass(created.getId(), coApprover, wrongCode, null));

        // 3.5 第二复核人使用正确确认码激活破窗
        BreakGlassRecord activated = service.confirmBreakGlass(created.getId(), coApprover, confirmCode, null);
        assertEquals("ACTIVE", activated.getStatus());
        assertNotNull(activated.getGrantedAt());
        assertNotNull(activated.getExpiresAt());
        assertTrue(activated.getExpiresAt().after(new Date()));
        assertNull(activated.getConfirmCodeHash(), "一次性确认码摘要消费后必须立即销毁");
        verify(auditChainService, atLeast(2)).appendAuditLog(anyLong(), anyString(), anyString(), anyLong(), anyString(), any());
        verify(eventBus, atLeast(2)).publishSecurityAlert(anyString(), anyString());

        // 3.6 hasActiveBreakGlass 返回 true
        when(recordMapper.selectOne(any())).thenReturn(activated);
        assertTrue(service.hasActiveBreakGlass("dev_alice", 88L));
        when(recordMapper.selectOne(any())).thenReturn(null);
        assertFalse(service.hasActiveBreakGlass("dev_alice", 999L));

        // 3.7 事后补审强制职责分离：申请人不能自己补审自己
        BusinessException selfReviewEx = assertThrows(BusinessException.class, () ->
                service.completePostReview(created.getId(), applicant, "自行核验通过", "热点索引缺失", true));
        assertEquals("A0403", selfReviewEx.getCode());

        // 3.8 由独立审计员完成事后复盘补审
        BreakGlassRecord reviewed = service.completePostReview(
                created.getId(), auditor, "已核对执行 SQL 与业务影响范围，符合应急预案", "大促期间热点字段缺少联合索引", true);
        assertEquals("COMPLETED", reviewed.getPostReviewStatus());
        assertEquals("sec_carol", reviewed.getPostReviewBy());
        assertNotNull(reviewed.getPostReviewedAt());
        assertTrue(reviewed.getPostReviewNotes().contains("核验合规"));

        // 3.9 超 24 小时未补审巡检自动翻转 OVERDUE
        BreakGlassRecord overdueRec = BreakGlassRecord.builder()
                .id(200L).tenantId("1").incidentNo("INC-2026-009").instanceId(88L).instanceName("prod-core-mysql")
                .applicantUsername("dev_alice").coApproverUsername("dba_bob")
                .status("EXPIRED").postReviewStatus("PENDING_REVIEW")
                .postReviewDueAt(new Date(System.currentTimeMillis() - 3600_000L))
                .build();
        when(recordMapper.selectList(any()))
                .thenReturn(Collections.emptyList()) // expiredActives
                .thenReturn(Collections.emptyList()) // stalePending
                .thenReturn(List.of(overdueRec));    // overdueList
        int marked = service.detectExpiredAndOverdueReviews();
        assertEquals(1, marked);
        assertEquals("OVERDUE", overdueRec.getPostReviewStatus());
    }

    // =========================================================================
    // 4. IM 互动审批卡片载荷、HMAC 签名、防重放与高危工单直审拦截
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void imInteractiveCardsSignVerifyRejectTamperReplayAndBlockHighRiskDirectApproval() {
        SqlTicketMapper ticketMapper = mock(SqlTicketMapper.class);
        SysUserMapper userMapper = mock(SysUserMapper.class);
        DbInstanceMapper instanceMapper = mock(DbInstanceMapper.class);
        TicketService ticketService = mock(TicketService.class);
        RealtimeEventBus eventBus = spy(new RealtimeEventBus());

        ImInteractiveCardService cardService = new ImInteractiveCardService(
                ticketMapper, userMapper, instanceMapper, ticketService);
        String secret = "UnitTestImCallbackSecretKey2026!";
        cardService.setConfiguredCallbackSecret(secret);
        cardService.setPublicBaseUrl("https://pacer.example.internal");
        cardService.setRealtimeEventBus(eventBus);

        SqlTicket lowRiskTicket = new SqlTicket();
        lowRiskTicket.setId(202612250001L);
        lowRiskTicket.setDbName("shop_core");
        lowRiskTicket.setApplicantName("研发小明");
        lowRiskTicket.setRiskLevel("LOW");
        lowRiskTicket.setType("DML_CHANGE");
        lowRiskTicket.setStatus("AUDITING");

        SqlTicketDetail longDetail = new SqlTicketDetail();
        longDetail.setTicketId(lowRiskTicket.getId());
        longDetail.setAffectRowsEstimate(12);
        longDetail.setSqlText("UPDATE shop_orders SET remark = '" + "X".repeat(420) + "' WHERE id = 1;");

        // 4.1 生成三端卡片载荷且 SQL 摘要严格截断 <= 300 字符
        String preview = ImInteractiveCardService.truncateSqlPreview(longDetail.getSqlText(), ImInteractiveCardService.MAX_SQL_PREVIEW_CHARS);
        assertTrue(preview.length() <= 300);

        Map<String, Object> dingCard = cardService.buildDingtalkActionCard(lowRiskTicket, longDetail, "https://pacer.example.internal", secret);
        assertEquals("actionCard", dingCard.get("msgtype"));
        Map<String, Object> dingBody = (Map<String, Object>) dingCard.get("actionCard");
        assertTrue(String.valueOf(dingBody.get("text")).contains("LOW"));
        assertTrue(String.valueOf(dingBody.get("text")).contains("12 行"));
        List<Map<String, Object>> dingBtns = (List<Map<String, Object>>) dingBody.get("btns");
        assertTrue(String.valueOf(dingBtns.get(0).get("actionURL")).contains("signature="));

        Map<String, Object> feishuCard = cardService.buildFeishuInteractiveCard(lowRiskTicket, longDetail, "https://pacer.example.internal", secret);
        assertEquals("interactive", feishuCard.get("msg_type"));

        Map<String, Object> wecomCard = cardService.buildWecomTemplateCard(lowRiskTicket, longDetail, "https://pacer.example.internal", secret);
        assertEquals("template_card", wecomCard.get("msgtype"));
        Map<String, Object> wecomBody = (Map<String, Object>) wecomCard.get("template_card");
        Map<String, Object> quoteArea = (Map<String, Object>) wecomBody.get("quote_area");
        assertTrue(String.valueOf(quoteArea.get("quote_text")).length() <= 300);

        // 4.2 HMAC 签名与篡改校验
        long nowSec = Instant.now().getEpochSecond();
        String nonce1 = "nonce-abc-123";
        String sig1 = ImInteractiveCardService.signCallbackPayload("dingtalk", lowRiskTicket.getId(), "APPROVE", nowSec, nonce1, secret);
        assertTrue(ImInteractiveCardService.verifyCallbackSignature("dingtalk", lowRiskTicket.getId(), "APPROVE", nowSec, nonce1, secret, sig1));
        assertFalse(ImInteractiveCardService.verifyCallbackSignature("dingtalk", lowRiskTicket.getId(), "REJECT", nowSec, nonce1, secret, sig1));
        assertFalse(ImInteractiveCardService.verifyCallbackSignature("dingtalk", lowRiskTicket.getId(), "APPROVE", nowSec, nonce1, "wrong-secret", sig1));

        SysUser dbaUser = SysUser.builder()
                .id(10L).username("dba_zhang").realName("张DBA").role("DBA").dingtalk("dt_zhang").status(1).build();
        when(userMapper.selectOne(any())).thenReturn(dbaUser);
        when(ticketMapper.selectById(lowRiskTicket.getId())).thenReturn(lowRiskTicket);

        // 4.3 低危工单有效回调 -> 审批通过并推送实时事件
        ImInteractiveCardService.ImCallbackRequest validReq = ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(lowRiskTicket.getId())
                .action("APPROVE")
                .timestamp(nowSec)
                .nonce(nonce1)
                .signature(sig1)
                .actorId("dt_zhang")
                .comment("钉钉快捷审批同意")
                .build();
        ImInteractiveCardService.ImCallbackResponse okResp = cardService.handleInteractiveCallback("dingtalk", validReq);
        assertTrue(okResp.isSuccess());
        assertFalse(okResp.isRequiresWebMfa());
        verify(ticketService, times(1)).approveTicket(eq(lowRiskTicket.getId()), eq("dba_zhang"), anyString());
        verify(eventBus, times(1)).publishPendingApprovalsChanged(null);

        // 4.4 相同 Nonce 重放攻击 -> 拒绝
        BusinessException replayEx = assertThrows(BusinessException.class, () ->
                cardService.handleInteractiveCallback("dingtalk", validReq));
        assertEquals("A0403", replayEx.getCode());

        // 4.5 过期时间戳（超过 5 分钟）-> 拒绝
        long expiredTs = nowSec - 600L;
        String expiredSig = ImInteractiveCardService.signCallbackPayload("dingtalk", lowRiskTicket.getId(), "APPROVE", expiredTs, "nonce-exp", secret);
        ImInteractiveCardService.ImCallbackRequest expiredReq = ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(lowRiskTicket.getId()).action("APPROVE").timestamp(expiredTs).nonce("nonce-exp").signature(expiredSig).actorId("dt_zhang").build();
        assertThrows(BusinessException.class, () -> cardService.handleInteractiveCallback("dingtalk", expiredReq));

        // 4.6 签名篡改 -> 拒绝
        ImInteractiveCardService.ImCallbackRequest tamperedReq = ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(lowRiskTicket.getId()).action("APPROVE").timestamp(nowSec).nonce("nonce-tamp").signature("00deadbeef").actorId("dt_zhang").build();
        assertThrows(BusinessException.class, () -> cardService.handleInteractiveCallback("dingtalk", tamperedReq));

        // 4.7 高危/严重工单拒绝直接 IM 审批，返回控制台二次 MFA 直达链接
        SqlTicket highRiskTicket = new SqlTicket();
        highRiskTicket.setId(202612259999L);
        highRiskTicket.setDbName("finance_prod");
        highRiskTicket.setRiskLevel("HIGH");
        highRiskTicket.setType("DDL_CHANGE");
        highRiskTicket.setStatus("AUDITING");
        when(ticketMapper.selectById(highRiskTicket.getId())).thenReturn(highRiskTicket);

        String highNonce = "nonce-high-001";
        String highSig = ImInteractiveCardService.signCallbackPayload("feishu", highRiskTicket.getId(), "APPROVE", nowSec, highNonce, secret);
        ImInteractiveCardService.ImCallbackRequest highReq = ImInteractiveCardService.ImCallbackRequest.builder()
                .ticketId(highRiskTicket.getId()).action("APPROVE").timestamp(nowSec).nonce(highNonce).signature(highSig).actorId("dt_zhang").build();
        ImInteractiveCardService.ImCallbackResponse highResp = cardService.handleInteractiveCallback("feishu", highReq);

        assertFalse(highResp.isSuccess());
        assertTrue(highResp.isRequiresWebMfa());
        assertNotNull(highResp.getDeepLinkUrl());
        assertTrue(highResp.getDeepLinkUrl().contains("/ticket/" + highRiskTicket.getId()));
        assertTrue(highResp.getDeepLinkUrl().contains("requireMfa=1"));
        verify(ticketService, never()).approveTicket(eq(highRiskTicket.getId()), anyString(), anyString());
    }

    // =========================================================================
    // 5. RealtimeEventBus 订阅、发布、死连接自动回收与容量上界控制
    // =========================================================================

    @Test
    void realtimeEventBusManagesSubscriptionsPublishesAndCleansUpDeadEmitters() {
        RealtimeEventBus bus = new RealtimeEventBus(2, 4, 20, 60_000L);

        // 5.1 正常订阅与广播推送
        SseEmitter alice1 = bus.subscribeUser("alice");
        SseEmitter alice2 = bus.subscribeUser("alice");
        assertNotNull(alice1);
        assertNotNull(alice2);
        assertEquals(2, bus.getActiveUserEmitterCount("alice"));

        // 超出单用户上限 (2) 时自动淘汰最旧连接
        SseEmitter alice3 = bus.subscribeUser("alice");
        assertNotNull(alice3);
        assertEquals(2, bus.getActiveUserEmitterCount("alice"));

        // 订阅工单实时通道并发布进度与日志
        SseEmitter ticketSub = bus.subscribeTicket(777L, "alice");
        assertNotNull(ticketSub);
        assertEquals(1, bus.getActiveTicketEmitterCount(777L));
        assertDoesNotThrow(() -> bus.publishTicketProgress(777L, Map.of("status", "EXECUTING", "done", 1, "total", 3)));
        assertDoesNotThrow(() -> bus.publishTicketLog(777L, Map.of("operationType", "STAGE_APPROVE", "comment", "ok")));
        assertDoesNotThrow(() -> bus.publishPendingApprovalsChanged(List.of("alice")));
        assertDoesNotThrow(() -> bus.publishSecurityAlert("测试告警", "内容"));
        assertDoesNotThrow(bus::sendHeartbeats);

        // 5.2 模拟已断开的死连接（首次连接成功，后续发送抛 IOException）自动回收且不向调用方抛异常
        AtomicBoolean failNextSend = new AtomicBoolean(false);
        SseEmitter flakyEmitter = new SseEmitter(60_000L) {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                if (failNextSend.get()) {
                    throw new IOException("Broken pipe");
                }
            }
        };
        bus.registerUserEmitter("bob", flakyEmitter);
        assertEquals(1, bus.getActiveUserEmitterCount("bob"));

        failNextSend.set(true);
        assertDoesNotThrow(() -> bus.publishPendingApprovalsChanged(List.of("bob")));
        assertEquals(0, bus.getActiveUserEmitterCount("bob"), "发送遇到 IOException 的死连接必须立即从注册表回收");

        // 5.3 工单死连接同样自动回收
        AtomicBoolean failTicketSend = new AtomicBoolean(false);
        SseEmitter flakyTicketEmitter = new SseEmitter(60_000L) {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                if (failTicketSend.get()) {
                    throw new IOException("Client disconnected");
                }
            }
        };
        bus.registerTicketEmitter(888L, "bob", flakyTicketEmitter);
        assertEquals(1, bus.getActiveTicketEmitterCount(888L));
        failTicketSend.set(true);
        assertDoesNotThrow(() -> bus.publishTicketProgress(888L, Map.of("status", "EXECUTED")));
        assertEquals(0, bus.getActiveTicketEmitterCount(888L));

        // 5.4 shutdown 彻底清空
        bus.shutdown();
        assertEquals(0, bus.getTotalActiveEmitterCount());
    }
}
