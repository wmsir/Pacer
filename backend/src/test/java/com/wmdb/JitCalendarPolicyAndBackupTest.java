package com.wmdb;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.ZenithEnterpriseController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.DmlBackupService;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * V18 巅峰企业治理单元测试套件（28 项 JUnit 5 测试）：
 * 覆盖 JIT 零常设特权临时访问授权、一次性 SHA-256 令牌、秒级熔断吊销、会话回放审计、分布式锁守卫定时过期回收；
 * 企业全局变更日历、同实例同表碰撞与封网期冲突热力图及 Top 3 错峰推荐窗口；
 * Policy-as-Code 全部 7 类自定义 SQL 审核规则 DSL 与正反例可视化沙盒测试矩阵；
 * Fail-Closed 变更前镜像阻断策略、快照 SHA-256 防篡改校验与一键生成逆向恢复工单；
 * 以及 ZenithEnterpriseController 全部路由委托与 HTTP 401 (A0220) 鉴权守卫。
 */
class JitCalendarPolicyAndBackupTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private JitEphemeralGrantMapper jitGrantMapper;
    private CustomPolicyDslRuleMapper dslRuleMapper;
    private TicketRollbackSnapshotMapper rollbackSnapshotMapper;
    private SqlTicketMapper sqlTicketMapper;
    private SqlTicketDetailMapper sqlTicketDetailMapper;
    private LogicalShardGroupMapper logicalShardGroupMapper;
    private DataArchivePolicyMapper dataArchivePolicyMapper;
    private DataArchiveJobLogMapper dataArchiveJobLogMapper;
    private TimeWindowPolicyMapper timeWindowPolicyMapper;
    private DbInstanceMapper dbInstanceMapper;
    private SysUserMapper sysUserMapper;

    private DbInstanceService dbInstanceService;
    private TargetDataSourceManager targetDataSourceManager;
    private DmlBackupService dmlBackupService;
    private PrivilegeGuard privilegeGuard;
    private HaClusterCoordinatorService haClusterCoordinatorService;

    private JitAccessAndCalendarService jitCalendarService;
    private CustomPolicyDslAndBackupService policyBackupService;

    private SysUser dbaAdminUser;
    private SysUser approverUser;
    private SysUser devUser;
    private SysUser otherDevUser;
    private DbInstance prodMysql;
    private DbInstance testMysql;

    private Clock fixedClock;

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");
        SecurityContextHolder.clearContext();

        fixedClock = Clock.fixed(Instant.parse("2027-01-05T10:00:00Z"), ZoneOffset.UTC);

        jitGrantMapper = mock(JitEphemeralGrantMapper.class);
        dslRuleMapper = mock(CustomPolicyDslRuleMapper.class);
        rollbackSnapshotMapper = mock(TicketRollbackSnapshotMapper.class);
        sqlTicketMapper = mock(SqlTicketMapper.class);
        sqlTicketDetailMapper = mock(SqlTicketDetailMapper.class);
        logicalShardGroupMapper = mock(LogicalShardGroupMapper.class);
        dataArchivePolicyMapper = mock(DataArchivePolicyMapper.class);
        dataArchiveJobLogMapper = mock(DataArchiveJobLogMapper.class);
        timeWindowPolicyMapper = mock(TimeWindowPolicyMapper.class);
        dbInstanceMapper = mock(DbInstanceMapper.class);
        sysUserMapper = mock(SysUserMapper.class);

        dbInstanceService = mock(DbInstanceService.class);
        targetDataSourceManager = mock(TargetDataSourceManager.class);
        dmlBackupService = new DmlBackupService(null, 1000, 5000, true);
        privilegeGuard = new PrivilegeGuard(sysUserMapper);
        haClusterCoordinatorService = new HaClusterCoordinatorService(null, "test-node-1");

        jitCalendarService = new JitAccessAndCalendarService(
                jitGrantMapper,
                sqlTicketMapper,
                sqlTicketDetailMapper,
                logicalShardGroupMapper,
                dataArchivePolicyMapper,
                dataArchiveJobLogMapper,
                timeWindowPolicyMapper,
                dbInstanceMapper,
                dbInstanceService,
                privilegeGuard,
                haClusterCoordinatorService,
                objectMapper);
        jitCalendarService.setClock(fixedClock);

        policyBackupService = new CustomPolicyDslAndBackupService(
                dslRuleMapper,
                rollbackSnapshotMapper,
                sqlTicketMapper,
                sqlTicketDetailMapper,
                dbInstanceMapper,
                dbInstanceService,
                targetDataSourceManager,
                dmlBackupService,
                privilegeGuard,
                objectMapper);
        policyBackupService.setClock(fixedClock);

        dbaAdminUser = SysUser.builder()
                .id(1L).tenantId("1").username("dba_admin").realName("首席DBA")
                .idCard("110101199001011234").role("ADMIN,DBA,SECURITY_ADMIN").status(1).build();
        approverUser = SysUser.builder()
                .id(2L).tenantId("1").username("change_approver").realName("变更审批官")
                .role("APPROVER").status(1).build();
        devUser = SysUser.builder()
                .id(3L).tenantId("1").username("dev_lin").realName("林研发")
                .role("DEV,USER").status(1).build();
        otherDevUser = SysUser.builder()
                .id(4L).tenantId("1").username("dev_wang").realName("王研发")
                .role("DEV,USER").status(1).build();

        prodMysql = DbInstance.builder()
                .id(101L).tenantId("1").name("生产核心交易库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.10:3306/trade?useSSL=false")
                .username("pacer_rw").databaseName("trade").env("PROD").status("APPROVED").build();
        testMysql = DbInstance.builder()
                .id(102L).tenantId("1").name("集成测试交易库").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.10.0.20:3306/trade_test?useSSL=false")
                .username("pacer_rw").databaseName("trade_test").env("TEST").status("APPROVED").build();

        when(dbInstanceService.requireInstanceAccess(eq(101L), any())).thenReturn(prodMysql);
        when(dbInstanceService.requireInstanceAccess(eq(102L), any())).thenReturn(testMysql);
        when(dbInstanceService.resolvePassword(any())).thenReturn("mock_pwd");
        when(dbInstanceMapper.selectById(101L)).thenReturn(prodMysql);
        when(dbInstanceMapper.selectById(102L)).thenReturn(testMysql);
        when(dbInstanceMapper.selectList(any())).thenReturn(List.of(prodMysql, testMysql));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. V18 迁移 SQL 与 3 个新实体字段对齐校验
    // =========================================================================

    @Test
    void t01_v18MigrationAndOwnedModelsMatchDualMysqlH2Rules() throws Exception {
        Path v18Path = Paths.get("src/main/resources/db/migration/V18__p10_zenith_competitor_excellence.sql");
        if (!Files.isRegularFile(v18Path)) {
            v18Path = Paths.get("backend/src/main/resources/db/migration/V18__p10_zenith_competitor_excellence.sql");
        }
        assertTrue(Files.isRegularFile(v18Path), "V18 migration SQL must exist");
        String sql = Files.readString(v18Path, StandardCharsets.UTF_8);
        String ddlNoComments = sql.replaceAll("(?m)^\\s*--.*$", "");
        assertFalse(ddlNoComments.matches("(?is).*\\bJSON\\b.*"),
                "V18 migration must NOT use vendor JSON column types for MySQL + H2 compatibility");

        Map<Class<?>, List<String>> expectedFields = Map.of(
                JitEphemeralGrant.class, List.of("id", "tenantId", "grantCode", "username", "instanceId",
                        "dbName", "privilegeScope", "tableScope", "durationMinutes", "reason", "status",
                        "approvedBy", "ephemeralTokenHash", "sessionTranscriptJson",
                        "activatedAt", "expiresAt", "revokedAt", "revokeReason", "createdAt"),
                CustomPolicyDslRule.class, List.of("id", "tenantId", "ruleCode", "title", "category",
                        "severity", "envScope", "dslKind", "dslConfigJson", "positiveSamplesJson",
                        "negativeSamplesJson", "enabled", "lastTestPassed", "createdBy", "createdAt", "updatedAt"),
                TicketRollbackSnapshot.class, List.of("id", "tenantId", "ticketId", "instanceId", "dbName",
                        "statementCount", "backedUpRows", "failClosedEnforced", "rollbackSql",
                        "snapshotSha256", "restoreTicketId", "status", "createdAt")
        );

        for (Map.Entry<Class<?>, List<String>> entry : expectedFields.entrySet()) {
            Class<?> cls = entry.getKey();
            TableName tn = cls.getAnnotation(TableName.class);
            assertNotNull(tn, cls.getSimpleName() + " must carry @TableName");
            assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS " + tn.value()));
            Field idField = cls.getDeclaredField("id");
            TableId tid = idField.getAnnotation(TableId.class);
            assertNotNull(tid);
            assertEquals(IdType.AUTO, tid.type());
            for (String f : entry.getValue()) {
                assertNotNull(cls.getDeclaredField(f), cls.getSimpleName() + " missing field " + f);
            }
        }
    }

    // =========================================================================
    // 2. JIT 零常设特权临时访问授权、一次性令牌、秒级吊销与分布式锁过期回收（8 项测试）
    // =========================================================================

    @Test
    void t02_requestJitGrantEnforcesDurationBounds15To240AndScopeValidation() {
        AtomicReference<JitEphemeralGrant> saved = new AtomicReference<>();
        doAnswer(inv -> {
            JitEphemeralGrant g = inv.getArgument(0);
            g.setId(501L);
            saved.set(g);
            return 1;
        }).when(jitGrantMapper).insert(any(JitEphemeralGrant.class));

        // Out-of-bounds durations (< 15 or > 240) MUST be rejected
        assertEquals("A0400", assertThrows(BusinessException.class, () ->
                jitCalendarService.requestJitGrant(devUser, Map.of(
                        "instanceId", 101L, "dbName", "trade", "durationMinutes", 10, "reason", "排查订单"))).getCode());
        assertEquals("A0400", assertThrows(BusinessException.class, () ->
                jitCalendarService.requestJitGrant(devUser, Map.of(
                        "instanceId", 101L, "dbName", "trade", "durationMinutes", 241, "reason", "排查订单"))).getCode());
        assertEquals("A0400", assertThrows(BusinessException.class, () ->
                jitCalendarService.requestJitGrant(devUser, Map.of(
                        "instanceId", 101L, "dbName", "trade", "privilegeScope", "ROOT_SUPER", "durationMinutes", 30, "reason", "排查"))).getCode());

        // Valid bounded request (60 minutes)
        Map<String, Object> created = jitCalendarService.requestJitGrant(devUser, Map.of(
                "instanceId", 101L,
                "dbName", "trade",
                "privilegeScope", "READ_ONLY",
                "tableScope", "orders,payments",
                "durationMinutes", 60,
                "reason", "线上支付对账延迟排查"));

        assertEquals(501L, created.get("id"));
        assertEquals("PENDING", created.get("status"));
        assertEquals(60, created.get("durationMinutes"));
        assertEquals("dev_lin", created.get("username"));
        assertTrue(String.valueOf(created.get("grantCode")).startsWith("JIT-20270105-"));
        assertNotNull(saved.get());
        assertNull(saved.get().getEphemeralTokenHash());
    }

    @Test
    void t03_approveJitGrantRequiresApproverRoleAndReturnsOneTimeTokenWithSha256HashOnly() {
        JitEphemeralGrant pending = JitEphemeralGrant.builder()
                .id(502L).tenantId("1").grantCode("JIT-20270105-ABCD1234")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("READ_ONLY").durationMinutes(45)
                .reason("紧急核对账务流水").status("PENDING").sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectOne(any())).thenReturn(pending);
        when(jitGrantMapper.selectById(502L)).thenReturn(pending);

        // Regular DEV cannot approve -> A0301
        BusinessException denied = assertThrows(BusinessException.class,
                () -> jitCalendarService.approveJitGrant(devUser, 502L, "self approve"));
        assertEquals("A0301", denied.getCode());

        // Approver activates grant and receives one-time plaintext token + prefix
        Map<String, Object> approved = jitCalendarService.approveJitGrant(approverUser, 502L, "已核验值班工单");

        assertEquals("ACTIVE", approved.get("status"));
        assertEquals("change_approver", approved.get("approvedBy"));
        assertEquals(45 * 60L, ((Number) approved.get("remainingSeconds")).longValue());
        String oneTimeToken = String.valueOf(approved.get("ephemeralToken"));
        String prefix = String.valueOf(approved.get("ephemeralTokenPrefix"));
        assertTrue(oneTimeToken.startsWith("pjit_"));
        assertTrue(prefix.startsWith("pjit_") && prefix.endsWith("..."));
        assertFalse(approved.containsKey("ephemeralTokenHash"));

        // DB entity stores ONLY SHA-256 hex digest, never raw token!
        assertNotEquals(oneTimeToken, pending.getEphemeralTokenHash());
        assertEquals(JitAccessAndCalendarService.sha256Hex(oneTimeToken), pending.getEphemeralTokenHash());
        assertEquals(Date.from(fixedClock.instant().plusSeconds(45 * 60L)), pending.getExpiresAt());

        assertTrue(jitCalendarService.verifyActiveEphemeralToken(502L, oneTimeToken));
        assertFalse(jitCalendarService.verifyActiveEphemeralToken(502L, "pjit_wrong_token"));
    }

    @Test
    void t04_rejectJitGrantUpdatesStatusAndPreventsDoubleApproval() {
        JitEphemeralGrant pending = JitEphemeralGrant.builder()
                .id(503L).tenantId("1").grantCode("JIT-20270105-REJ01")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("DDL_ADMIN").durationMinutes(30)
                .reason("申请表结构调整").status("PENDING").sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectOne(any())).thenReturn(pending);

        Map<String, Object> rejected = jitCalendarService.rejectJitGrant(dbaAdminUser, 503L, "DDL 变更请走标准审批工单");
        assertEquals("REJECTED", rejected.get("status"));
        assertEquals("dba_admin", rejected.get("approvedBy"));
        assertEquals("DDL 变更请走标准审批工单", rejected.get("revokeReason"));
        assertNull(pending.getEphemeralTokenHash());

        // Cannot approve an already rejected grant
        BusinessException ex = assertThrows(BusinessException.class,
                () -> jitCalendarService.approveJitGrant(dbaAdminUser, 503L, "retry"));
        assertEquals("A0400", ex.getCode());
    }

    @Test
    void t05_revokeJitGrantNowInstantlyKillsActiveGrantAndInvalidatesToken() {
        String rawToken = "pjit_active_secret_token_999";
        JitEphemeralGrant active = JitEphemeralGrant.builder()
                .id(504L).tenantId("1").grantCode("JIT-20270105-KILL1")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("DML_WRITE").durationMinutes(60)
                .reason("线上补数").status("ACTIVE")
                .approvedBy("dba_admin")
                .ephemeralTokenHash(JitAccessAndCalendarService.sha256Hex(rawToken))
                .activatedAt(Date.from(fixedClock.instant().minusSeconds(300)))
                .expiresAt(Date.from(fixedClock.instant().plusSeconds(3300)))
                .sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectOne(any())).thenReturn(active);
        when(jitGrantMapper.selectById(504L)).thenReturn(active);

        assertTrue(jitCalendarService.verifyActiveEphemeralToken(504L, rawToken));

        // Unrelated DEV cannot revoke another user's grant
        assertEquals("A0301", assertThrows(BusinessException.class,
                () -> jitCalendarService.revokeJitGrantNow(otherDevUser, 504L, "越权吊销")).getCode());

        // DBA triggers instant kill/revoke
        Map<String, Object> revoked = jitCalendarService.revokeJitGrantNow(dbaAdminUser, 504L, "检测到异常大扫描，立即熔断");
        assertEquals("REVOKED", revoked.get("status"));
        assertEquals(true, revoked.get("revokedImmediately"));
        assertNull(active.getEphemeralTokenHash(), "Token hash MUST be wiped immediately upon revoke");
        assertFalse(jitCalendarService.verifyActiveEphemeralToken(504L, rawToken));

        // Appending transcript to revoked session is immediately blocked
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> jitCalendarService.appendJitSessionTranscript(504L, "SELECT * FROM orders", "SUCCESS", 12L));
        assertEquals("A0403", blocked.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t06_appendAndGetJitPlaybackTranscriptTracksSqlEventsAndEnforcesRbac() {
        JitEphemeralGrant active = JitEphemeralGrant.builder()
                .id(505L).tenantId("1").grantCode("JIT-20270105-PLAY1")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("READ_ONLY").durationMinutes(30)
                .reason("慢查询诊断").status("ACTIVE")
                .activatedAt(Date.from(fixedClock.instant().minusSeconds(60)))
                .expiresAt(Date.from(fixedClock.instant().plusSeconds(1740)))
                .sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectById(505L)).thenReturn(active);
        when(jitGrantMapper.selectOne(any())).thenReturn(active);

        jitCalendarService.appendJitSessionTranscript(505L, "SELECT id, status FROM orders WHERE id = 1001", "SUCCESS", 18L);
        jitCalendarService.appendJitSessionTranscript(505L, "DELETE FROM orders WHERE id = 1001", "BLOCKED", 4L);

        // Owner & DBA can view playback; unrelated DEV is denied
        assertEquals("A0301", assertThrows(BusinessException.class,
                () -> jitCalendarService.getJitPlaybackTranscript(otherDevUser, 505L)).getCode());

        Map<String, Object> playback = jitCalendarService.getJitPlaybackTranscript(devUser, 505L);
        List<Map<String, Object>> events = (List<Map<String, Object>>) playback.get("events");
        Map<String, Object> stats = (Map<String, Object>) playback.get("stats");
        assertEquals(2, events.size());
        assertEquals(2, stats.get("totalStatements"));
        assertEquals(1, stats.get("succeededStatements"));
        assertEquals(1, stats.get("failedStatements"));
        assertEquals(22L, ((Number) stats.get("totalDurationMs")).longValue());
    }

    @Test
    void t07_listJitGrantsScopesRegularDevToSelfAndHidesTokenHash() throws Exception {
        JitEphemeralGrant g = JitEphemeralGrant.builder()
                .id(506L).tenantId("1").grantCode("JIT-20270105-LIST1")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("READ_ONLY").durationMinutes(30)
                .reason("自查").status("ACTIVE")
                .ephemeralTokenHash("deadbeef0123456789abcdef")
                .expiresAt(Date.from(fixedClock.instant().plusSeconds(900)))
                .sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectList(any())).thenReturn(List.of(g));

        List<Map<String, Object>> list = jitCalendarService.listJitGrants(devUser, "ACTIVE");
        assertEquals(1, list.size());
        assertEquals(true, list.get(0).get("tokenIssued"));
        String serialized = objectMapper.writeValueAsString(list);
        assertFalse(serialized.contains("deadbeef0123456789abcdef"), "Token hash must never be serialized to list API");
    }

    @Test
    void t08_expireOverdueJitGrantsUsesHaClusterCoordinatorLockAndExpiresOverdueOnly() {
        JitEphemeralGrant overdue = JitEphemeralGrant.builder()
                .id(507L).tenantId("1").grantCode("JIT-20270105-EXP1")
                .username("dev_lin").instanceId(101L).dbName("trade")
                .privilegeScope("READ_ONLY").durationMinutes(15)
                .reason("超时测试").status("ACTIVE")
                .ephemeralTokenHash("abc123hash")
                .activatedAt(Date.from(fixedClock.instant().minusSeconds(1200)))
                .expiresAt(Date.from(fixedClock.instant().minusSeconds(300)))
                .sessionTranscriptJson("[]").build();
        when(jitGrantMapper.selectList(any())).thenReturn(List.of(overdue));

        int expiredCount = jitCalendarService.expireOverdueJitGrantsWithCount();
        assertEquals(1, expiredCount);
        assertEquals("EXPIRED", overdue.getStatus());
        assertNull(overdue.getEphemeralTokenHash());
        assertNotNull(overdue.getRevokedAt());
        verify(jitGrantMapper, times(1)).updateById(overdue);
    }

    @Test
    void t09_expireOverdueJitGrantsSkipsSweepWhenClusterLockHeldByAnotherNode() {
        // Pre-acquire the exact cluster lock as another node
        String peerToken = haClusterCoordinatorService.tryAcquireLock(
                JitAccessAndCalendarService.EXPIRY_CLUSTER_LOCK_KEY, Duration.ofSeconds(30));
        assertNotNull(peerToken);
        try {
            int expiredCount = jitCalendarService.expireOverdueJitGrantsWithCount();
            assertEquals(0, expiredCount);
            verify(jitGrantMapper, never()).selectList(any());
        } finally {
            haClusterCoordinatorService.releaseLock(JitAccessAndCalendarService.EXPIRY_CLUSTER_LOCK_KEY, peerToken);
        }
    }

    // =========================================================================
    // 3. 企业全局变更日历与封网冲突热力图（4 项测试）
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t10_changeCalendarAggregatesTicketsShardRolloutsArchivePoliciesAndFreezeWindows() {
        SqlTicket ticket = new SqlTicket();
        ticket.setId(9001L);
        ticket.setTenantId("1");
        ticket.setBusinessKey("CHG-2027-001");
        ticket.setInstanceId(101L);
        ticket.setDbName("trade");
        ticket.setStatus("SCHEDULED");
        ticket.setRiskLevel("HIGH");
        ticket.setExecutionWindow("2027-01-06 03:00:00");
        ticket.setReason("新增订单结算字段");
        ticket.setApplicantName("林研发");

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setId(9101L);
        detail.setTicketId(9001L);
        detail.setSqlText("ALTER TABLE `orders` ADD COLUMN settle_flag TINYINT DEFAULT 0 COMMENT '结算标记';");

        LogicalShardGroup shard = LogicalShardGroup.builder()
                .id(8001L).tenantId("1").groupCode("order_shards").title("订单分库分表组")
                .logicalTablePattern("orders").enabled(1).lastRolloutStatus("SCHEDULED")
                .shardTopologyJson("[{\"instanceId\":101,\"db\":\"trade_0\"}]")
                .canaryPolicyJson("{\"scheduledAt\":\"2027-01-06 04:00:00\"}").build();

        DataArchivePolicy archive = DataArchivePolicy.builder()
                .id(7001L).tenantId("1").policyName("历史订单月度归档")
                .sourceInstanceId(101L).sourceDbName("trade").sourceTableName("orders_history")
                .scheduleCron("0 0 2 * * ?").enabled(true).purgeSource(true).build();

        TimeWindowPolicy freeze = new TimeWindowPolicy();
        freeze.setId(6001L);
        freeze.setTenantId("1");
        freeze.setPolicyName("大促封网保护");
        freeze.setScopeType("ENV");
        freeze.setScopeValue("PROD");
        freeze.setActionScope("CHANGE");
        freeze.setAllowedDays("1,2,3,4,5,6,7");
        freeze.setAllowedStartTime("00:00");
        freeze.setAllowedEndTime("06:00");
        freeze.setBlackoutDates("2027-01-07");
        freeze.setEnabled(true);

        when(sqlTicketMapper.selectList(any())).thenReturn(List.of(ticket));
        when(sqlTicketDetailMapper.selectList(any())).thenReturn(List.of(detail));
        when(logicalShardGroupMapper.selectList(any())).thenReturn(List.of(shard));
        when(dataArchivePolicyMapper.selectList(any())).thenReturn(List.of(archive));
        when(dataArchiveJobLogMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(timeWindowPolicyMapper.selectList(any())).thenReturn(List.of(freeze));

        Map<String, Object> cal = jitCalendarService.getChangeCalendarAndHeatmap(
                dbaAdminUser, "2027-01-06", "2027-01-07", 101L);

        Map<String, Object> summary = (Map<String, Object>) cal.get("summary");
        assertEquals(1, summary.get("ticketEvents"));
        assertEquals(1, summary.get("shardEvents"));
        assertEquals(2, summary.get("archiveEvents")); // Jan 6 02:00 + Jan 7 02:00
        assertEquals(4, summary.get("totalEvents"));
        assertTrue(((Number) summary.get("frozenSlots")).intValue() >= 24);

        List<Map<String, Object>> heatmapSlots = (List<Map<String, Object>>) cal.get("heatmapSlots");
        assertEquals(48, heatmapSlots.size(), "2 days x 24 hours = 48 heatmap slots");
    }

    @Test
    @SuppressWarnings("unchecked")
    void t11_changeCalendarDetectsSameInstanceSameTableCollision() {
        SqlTicket ticket = new SqlTicket();
        ticket.setId(9002L);
        ticket.setTenantId("1");
        ticket.setBusinessKey("CHG-COLLIDE-1");
        ticket.setInstanceId(101L);
        ticket.setDbName("trade");
        ticket.setStatus("SCHEDULED");
        ticket.setExecutionWindow("2027-01-06 02:00:00");
        ticket.setReason("订单表索引重构");

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setTicketId(9002L);
        detail.setSqlText("ALTER TABLE trade.orders ADD INDEX idx_buyer_time (buyer_id, created_at);");

        DataArchivePolicy archiveSameTable = DataArchivePolicy.builder()
                .id(7002L).tenantId("1").policyName("orders 同步归档清理")
                .sourceInstanceId(101L).sourceDbName("trade").sourceTableName("orders")
                .scheduleCron("0 0 2 6 1 ?").enabled(true).purgeSource(true).build();

        when(sqlTicketMapper.selectList(any())).thenReturn(List.of(ticket));
        when(sqlTicketDetailMapper.selectList(any())).thenReturn(List.of(detail));
        when(logicalShardGroupMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchivePolicyMapper.selectList(any())).thenReturn(List.of(archiveSameTable));
        when(dataArchiveJobLogMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(timeWindowPolicyMapper.selectList(any())).thenReturn(Collections.emptyList());

        Map<String, Object> cal = jitCalendarService.getChangeCalendarAndHeatmap(
                dbaAdminUser, "2027-01-06", "2027-01-06", 101L);

        Map<String, Object> summary = (Map<String, Object>) cal.get("summary");
        assertEquals(1, summary.get("sameTableCollisions"));
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) cal.get("conflicts");
        assertEquals(1, conflicts.size());
        assertEquals("SAME_TABLE_COLLISION", conflicts.get(0).get("conflictType"));
        assertEquals("CRITICAL", conflicts.get(0).get("severity"));
        assertEquals("orders", conflicts.get(0).get("tableName"));
        assertEquals("2027-01-06 02:00", conflicts.get(0).get("slotKey"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t12_changeCalendarDetectsFreezeWindowOverlapOnBlackoutDateAndDisallowedHour() {
        SqlTicket ticketOnBlackout = new SqlTicket();
        ticketOnBlackout.setId(9003L);
        ticketOnBlackout.setTenantId("1");
        ticketOnBlackout.setBusinessKey("CHG-FREEZE-1");
        ticketOnBlackout.setInstanceId(101L);
        ticketOnBlackout.setDbName("trade");
        ticketOnBlackout.setStatus("APPROVED");
        ticketOnBlackout.setExecutionWindow("2027-01-07 03:00:00");
        ticketOnBlackout.setReason("封网日变更");

        SqlTicket ticketInPeakHour = new SqlTicket();
        ticketInPeakHour.setId(9004L);
        ticketInPeakHour.setTenantId("1");
        ticketInPeakHour.setBusinessKey("CHG-PEAK-1");
        ticketInPeakHour.setInstanceId(101L);
        ticketInPeakHour.setDbName("trade");
        ticketInPeakHour.setStatus("SCHEDULED");
        ticketInPeakHour.setExecutionWindow("2027-01-06 14:00:00");
        ticketInPeakHour.setReason("白天高峰变更");

        TimeWindowPolicy freeze = new TimeWindowPolicy();
        freeze.setId(6002L);
        freeze.setTenantId("1");
        freeze.setPolicyName("生产夜间变更窗口与大促封网");
        freeze.setScopeType("ENV");
        freeze.setScopeValue("PROD");
        freeze.setActionScope("CHANGE");
        freeze.setAllowedDays("1,2,3,4,5,6,7");
        freeze.setAllowedStartTime("01:00");
        freeze.setAllowedEndTime("05:00");
        freeze.setBlackoutDates("2027-01-07");
        freeze.setEnabled(true);

        when(sqlTicketMapper.selectList(any())).thenReturn(List.of(ticketOnBlackout, ticketInPeakHour));
        when(sqlTicketDetailMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(logicalShardGroupMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchivePolicyMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchiveJobLogMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(timeWindowPolicyMapper.selectList(any())).thenReturn(List.of(freeze));

        Map<String, Object> cal = jitCalendarService.getChangeCalendarAndHeatmap(
                dbaAdminUser, "2027-01-06", "2027-01-07", 101L);

        Map<String, Object> summary = (Map<String, Object>) cal.get("summary");
        assertEquals(2, summary.get("freezeWindowOverlaps"));
        List<Map<String, Object>> conflicts = (List<Map<String, Object>>) cal.get("conflicts");
        assertEquals(2, conflicts.size());
        assertTrue(conflicts.stream().allMatch(c -> "FREEZE_WINDOW_OVERLAP".equals(c.get("conflictType"))));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t13_changeCalendarRecommendsTop3LowRiskNonFrozenWindows() {
        TimeWindowPolicy freeze = new TimeWindowPolicy();
        freeze.setId(6003L);
        freeze.setTenantId("1");
        freeze.setPolicyName("仅允许凌晨维护");
        freeze.setScopeType("ENV");
        freeze.setScopeValue("PROD");
        freeze.setActionScope("CHANGE");
        freeze.setAllowedDays("1,2,3,4,5,6,7");
        freeze.setAllowedStartTime("02:00");
        freeze.setAllowedEndTime("05:00");
        freeze.setBlackoutDates("2027-01-07");
        freeze.setEnabled(true);

        when(sqlTicketMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(sqlTicketDetailMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(logicalShardGroupMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchivePolicyMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchiveJobLogMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(timeWindowPolicyMapper.selectList(any())).thenReturn(List.of(freeze));

        Map<String, Object> cal = jitCalendarService.getChangeCalendarAndHeatmap(
                dbaAdminUser, "2027-01-06", "2027-01-08", 101L);

        List<Map<String, Object>> rec = (List<Map<String, Object>>) cal.get("recommendedWindows");
        assertEquals(3, rec.size(), "Must recommend Top 3 low-risk windows");
        for (int i = 0; i < 3; i++) {
            assertEquals(i + 1, rec.get(i).get("rank"));
            assertNotEquals("2027-01-07", rec.get(i).get("date"), "Recommended windows MUST NOT fall on blackout date");
            int hour = ((Number) rec.get(i).get("hour")).intValue();
            assertTrue(hour >= 2 && hour <= 5, "Recommended hours must respect allowed 02:00~05:00 maintenance window");
            assertEquals("LOW", rec.get(i).get("riskLevel"));
        }
    }

    // =========================================================================
    // 4. Policy-as-Code 自定义 SQL 审核规则 DSL（全部 7 类 + 沙盒测试矩阵，9 项测试）
    // =========================================================================

    @Test
    void t14_dslRuleCrudValidatesConfigAndEnforcesRbac() {
        // DEV cannot save/delete rules -> A0301
        assertEquals("A0301", assertThrows(BusinessException.class, () ->
                policyBackupService.saveDslRule(devUser, Map.of(
                        "ruleCode", "R1", "title", "t", "dslKind", "MAX_IN_ITEMS",
                        "dslConfig", Map.of("maxItems", 50)))).getCode());

        // Unsupported dslKind -> A0400
        assertEquals("A0400", assertThrows(BusinessException.class, () ->
                policyBackupService.saveDslRule(dbaAdminUser, Map.of(
                        "ruleCode", "R_BAD", "title", "t", "dslKind", "UNKNOWN_KIND",
                        "dslConfig", Map.of()))).getCode());

        // Invalid regex in NAMING_REGEX -> A0400
        assertEquals("A0400", assertThrows(BusinessException.class, () ->
                policyBackupService.saveDslRule(dbaAdminUser, Map.of(
                        "ruleCode", "R_REGEX_BAD", "title", "bad", "dslKind", "NAMING_REGEX",
                        "dslConfig", Map.of("target", "TABLE", "pattern", "[unclosed(")))).getCode());

        // Valid save + delete
        AtomicReference<CustomPolicyDslRule> savedRef = new AtomicReference<>();
        doAnswer(inv -> {
            CustomPolicyDslRule r = inv.getArgument(0);
            r.setId(301L);
            savedRef.set(r);
            return 1;
        }).when(dslRuleMapper).insert(any(CustomPolicyDslRule.class));

        Map<String, Object> saved = policyBackupService.saveDslRule(dbaAdminUser, Map.of(
                "ruleCode", "CUST_MAX_IN_100",
                "title", "IN 列表上限 100",
                "category", "PERFORMANCE",
                "severity", "BLOCK",
                "envScope", "PROD",
                "dslKind", "MAX_IN_ITEMS",
                "dslConfig", Map.of("maxItems", 100),
                "positiveSamples", List.of("SELECT id FROM orders WHERE id IN (1, 2, 3)"),
                "negativeSamples", List.of("SELECT id FROM orders WHERE id IN (1,2,3,4)")
        ));
        assertEquals(301L, saved.get("id"));
        assertEquals("CUST_MAX_IN_100", saved.get("ruleCode"));

        when(dslRuleMapper.selectOne(any())).thenReturn(savedRef.get());
        Map<String, Object> deleted = policyBackupService.deleteDslRule(dbaAdminUser, 301L);
        assertEquals(true, deleted.get("deleted"));
        verify(dslRuleMapper, times(1)).deleteById(301L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void t15_dslKindTableRequiredColumnsDetectsMissingAuditColumns() {
        CustomPolicyDslRule rule = dslRule("REQ_COLS", "TABLE_REQUIRED_COLUMNS", "BLOCK",
                "{\"requiredColumns\":[\"id\",\"tenant_id\",\"created_at\",\"updated_at\"]}");

        Map<String, Object> passRes = policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_orders (id BIGINT PRIMARY KEY, tenant_id VARCHAR(32), created_at DATETIME, updated_at DATETIME);",
                List.of(rule));
        assertEquals(true, passRes.get("passed"));
        assertEquals(0, ((List<?>) passRes.get("violations")).size());

        Map<String, Object> failRes = policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_orders (id BIGINT PRIMARY KEY, order_no VARCHAR(64));",
                List.of(rule));
        assertEquals(false, failRes.get("passed"));
        List<Map<String, Object>> violations = (List<Map<String, Object>>) failRes.get("violations");
        assertEquals(1, violations.size());
        assertTrue(String.valueOf(violations.get(0).get("message")).contains("tenant_id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t16_dslKindMaxIndexCountCountsInlineAndSeparateCreateIndex() {
        CustomPolicyDslRule rule = dslRule("MAX_IDX", "MAX_INDEX_COUNT", "BLOCK", "{\"maxIndexes\":2}");

        String okSql = "CREATE TABLE t_pay (id BIGINT PRIMARY KEY, a INT, b INT, KEY idx_a (a), UNIQUE KEY uk_b (b));";
        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(okSql, List.of(rule)).get("passed"));

        String tooManySql = "CREATE TABLE t_pay (id BIGINT PRIMARY KEY, a INT, b INT, c INT, "
                + "KEY idx_a (a), KEY idx_b (b));\nCREATE INDEX idx_c ON t_pay (c);";
        Map<String, Object> failRes = policyBackupService.evaluateSqlWithRuleList(tooManySql, List.of(rule));
        assertEquals(false, failRes.get("passed"));
        assertEquals(1, ((List<?>) failRes.get("violations")).size());
    }

    @Test
    void t17_dslKindMaxVarcharLenCatchesCreateAndAlterVarcharOverflow() {
        CustomPolicyDslRule rule = dslRule("MAX_VC", "MAX_VARCHAR_LEN", "BLOCK", "{\"maxLength\":256}");

        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_note (id BIGINT PRIMARY KEY, title VARCHAR(128));", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_note (id BIGINT PRIMARY KEY, body VARCHAR(1024));", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "ALTER TABLE t_note MODIFY COLUMN title VARCHAR(512);", List.of(rule)).get("passed"));
    }

    @Test
    void t18_dslKindMaxInItemsDetectsLargeInListViaAst() {
        CustomPolicyDslRule rule = dslRule("MAX_IN", "MAX_IN_ITEMS", "BLOCK", "{\"maxItems\":4}");

        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "SELECT id FROM orders WHERE status IN ('NEW', 'PAID', 'SHIPPED');", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "SELECT id FROM orders WHERE id IN (1, 2, 3, 4, 5, 6);", List.of(rule)).get("passed"));
    }

    @Test
    void t19_dslKindNamingRegexValidatesTableColumnAndIndexNames() {
        CustomPolicyDslRule tblRule = dslRule("TBL_NAME", "NAMING_REGEX", "BLOCK",
                "{\"target\":\"TABLE\",\"pattern\":\"^t_[a-z][a-z0-9_]{1,40}$\"}");
        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_trade_order (id BIGINT PRIMARY KEY);", List.of(tblRule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE TradeOrder (id BIGINT PRIMARY KEY);", List.of(tblRule)).get("passed"));

        CustomPolicyDslRule idxRule = dslRule("IDX_NAME", "NAMING_REGEX", "BLOCK",
                "{\"target\":\"INDEX\",\"pattern\":\"^(idx|uk)_[a-z0-9_]+$\"}");
        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "CREATE INDEX idx_order_buyer ON t_trade_order (buyer_id);", List.of(idxRule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "CREATE INDEX badIndexName ON t_trade_order (buyer_id);", List.of(idxRule)).get("passed"));
    }

    @Test
    void t20_dslKindForbiddenAstClauseCatchesSelectStarCrossJoinNoWhereNotInAndOrderByRand() {
        CustomPolicyDslRule rule = dslRule("FORBID_AST", "FORBIDDEN_AST_CLAUSE", "BLOCK",
                "{\"clauses\":[\"SELECT_STAR\",\"CROSS_JOIN\",\"NO_WHERE_DML\",\"NOT_IN\",\"ORDER_BY_RAND\"]}");

        // Clean query passes
        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "SELECT o.id, o.amount FROM orders o JOIN users u ON o.user_id = u.id WHERE o.status = 'PAID';",
                List.of(rule)).get("passed"));

        // Each forbidden clause triggers BLOCK
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "SELECT * FROM orders WHERE id = 1;", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "SELECT a.id FROM orders a CROSS JOIN users b;", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "UPDATE orders SET status = 'CLOSED';", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "SELECT id FROM orders WHERE status NOT IN ('CANCELLED');", List.of(rule)).get("passed"));
        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "SELECT id FROM orders ORDER BY RAND() LIMIT 10;", List.of(rule)).get("passed"));
    }

    @Test
    void t21_dslKindRequireCommentEnforcesTableAndColumnCommentsIncludingPgCommentOn() {
        CustomPolicyDslRule rule = dslRule("REQ_CMT", "REQUIRE_COMMENT", "BLOCK",
                "{\"requireTableComment\":true,\"requireColumnComment\":true}");

        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_ledger (id BIGINT PRIMARY KEY COMMENT '主键ID', amt DECIMAL(10,2) COMMENT '金额') COMMENT='账本表';",
                List.of(rule)).get("passed"));

        assertEquals(false, policyBackupService.evaluateSqlWithRuleList(
                "CREATE TABLE t_ledger (id BIGINT PRIMARY KEY, amt DECIMAL(10,2));",
                List.of(rule)).get("passed"));

        // PostgreSQL COMMENT ON statements satisfy the comment check too
        String pgSql = "CREATE TABLE t_ledger (id BIGINT PRIMARY KEY, amt NUMERIC(10,2));\n"
                + "COMMENT ON TABLE t_ledger IS '账本表';\n"
                + "COMMENT ON COLUMN t_ledger.id IS '主键';\n"
                + "COMMENT ON COLUMN t_ledger.amt IS '金额';";
        assertEquals(true, policyBackupService.evaluateSqlWithRuleList(pgSql, List.of(rule)).get("passed"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t22_runDslRuleSandboxTestComputesFullMatrixAndPersistsLastTestPassed() {
        CustomPolicyDslRule persisted = CustomPolicyDslRule.builder()
                .id(302L).tenantId("1").ruleCode("CUST_MAX_IN_3").title("IN 列表不超过 3 项")
                .category("PERFORMANCE").severity("BLOCK").envScope("ALL")
                .dslKind("MAX_IN_ITEMS").dslConfigJson("{\"maxItems\":3}")
                .positiveSamplesJson("[\"SELECT id FROM t WHERE id IN (1, 2)\",\"SELECT id FROM t WHERE id IN (1, 2, 3)\"]")
                .negativeSamplesJson("[\"SELECT id FROM t WHERE id IN (1, 2, 3, 4)\"]")
                .enabled(1).build();
        when(dslRuleMapper.selectOne(any())).thenReturn(persisted);

        // Pass matrix -> lastTestPassed = 1 persisted!
        Map<String, Object> passReport = policyBackupService.runDslRuleSandboxTest(
                dbaAdminUser, Map.of("ruleId", 302L));
        assertEquals(true, passReport.get("allPassed"));
        assertEquals(1, passReport.get("lastTestPassed"));
        assertEquals(3, passReport.get("passedSamples"));
        assertEquals(0, passReport.get("failedSamples"));
        assertEquals(1, persisted.getLastTestPassed());
        assertEquals(2, ((List<?>) passReport.get("positiveResults")).size());
        assertEquals(1, ((List<?>) passReport.get("negativeResults")).size());

        // Failing negative sample (does NOT trigger rule) -> lastTestPassed = 0 persisted!
        Map<String, Object> failReport = policyBackupService.runDslRuleSandboxTest(
                dbaAdminUser, Map.of(
                        "ruleId", 302L,
                        "positiveSamples", List.of("SELECT id FROM t WHERE id IN (1, 2)"),
                        "negativeSamples", List.of("SELECT id FROM t WHERE id IN (1, 2)")));
        assertEquals(false, failReport.get("allPassed"));
        assertEquals(0, failReport.get("lastTestPassed"));
        assertEquals(1, failReport.get("failedSamples"));
        assertEquals(0, persisted.getLastTestPassed());
        verify(dslRuleMapper, times(2)).updateById(persisted);
    }

    // =========================================================================
    // 5. Fail-Closed 变更前镜像阻断、SHA-256 完整性校验与一键生成逆向回滚工单（4 项测试）
    // =========================================================================

    @Test
    void t23_dmlBackupSessionFailClosedAbortsBeforeMutatingProdOnSnapshotFailureOrNoPkOrOverflow() throws Exception {
        // Case A: Snapshot query fails -> Fail-Closed MUST abort BEFORE calling executeUpdate!
        Connection connFail = mock(Connection.class);
        Statement stFail = mock(Statement.class);
        when(connFail.getAutoCommit()).thenReturn(true);
        when(connFail.createStatement()).thenReturn(stFail);
        when(stFail.executeQuery(anyString())).thenThrow(new SQLException("Lock wait timeout exceeded"));

        DmlBackupService.Session failClosedSession = new DmlBackupService.Session("mysql", 100, 1000, true);
        DmlBackupService.FailClosedBackupException fce1 = assertThrows(
                DmlBackupService.FailClosedBackupException.class,
                () -> failClosedSession.executeWithBackupPolicy(
                        connFail, "UPDATE orders SET status = 'CLOSED' WHERE id = 1", 30, true));
        assertTrue(fce1.getMessage().contains("Fail-Closed"));
        assertTrue(failClosedSession.isFailClosedTriggered());
        verify(stFail, never()).executeUpdate(anyString());
        verify(connFail, never()).commit();
        verify(connFail, atLeastOnce()).rollback();

        // Case B: Table lacks PK/Unique Key for UPDATE -> Fail-Closed aborts BEFORE executeUpdate!
        Connection connNoPk = mock(Connection.class);
        Statement stNoPk = mock(Statement.class);
        DatabaseMetaData mdNoPk = mock(DatabaseMetaData.class);
        when(connNoPk.getAutoCommit()).thenReturn(true);
        when(connNoPk.createStatement()).thenReturn(stNoPk);
        when(connNoPk.getMetaData()).thenReturn(mdNoPk);
        when(connNoPk.getCatalog()).thenReturn("trade");
        ResultSet snapRs = mockPositionalRs(List.of("order_no", "status"), List.of(List.of("ORD-1", "NEW")));
        when(stNoPk.executeQuery(anyString())).thenReturn(snapRs);
        ResultSet emptyPk = mockEmptyRs();
        ResultSet emptyIdx = mockEmptyRs();
        when(mdNoPk.getPrimaryKeys(any(), any(), any())).thenReturn(emptyPk);
        when(mdNoPk.getIndexInfo(any(), any(), any(), anyBoolean(), anyBoolean())).thenReturn(emptyIdx);

        DmlBackupService.Session noPkSession = new DmlBackupService.Session("mysql", 100, 1000, true);
        assertThrows(DmlBackupService.FailClosedBackupException.class,
                () -> noPkSession.executeWithBackupPolicy(
                        connNoPk, "UPDATE no_pk_tbl SET status = 'PAID' WHERE order_no = 'ORD-1'", 30, true));
        verify(stNoPk, never()).executeUpdate(anyString());

        // Case C: Non-fail-closed mode (failClosed = false) still executes best-effort when snapshot fails
        Connection connBestEffort = mock(Connection.class);
        Statement stBest = mock(Statement.class);
        when(connBestEffort.getAutoCommit()).thenReturn(true);
        when(connBestEffort.createStatement()).thenReturn(stBest);
        when(stBest.executeQuery(anyString())).thenThrow(new SQLException("Simulated read error"));
        when(stBest.executeUpdate(anyString())).thenReturn(1);

        DmlBackupService.Session bestEffortSession = new DmlBackupService.Session("mysql", 100, 1000, false);
        int affected = bestEffortSession.executeWithBackupPolicy(
                connBestEffort, "UPDATE orders SET status = 'CLOSED' WHERE id = 1", 30, false);
        assertEquals(1, affected);
        assertEquals(1, bestEffortSession.getSkippedStatements());
        verify(stBest, times(1)).executeUpdate(anyString());
    }

    @Test
    void t24_captureAndPersistRollbackSnapshotLiveCaptureAndDirectModeComputesSha256() throws Exception {
        Connection conn = mock(Connection.class);
        Statement st = mock(Statement.class);
        DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(targetDataSourceManager.getConnection(eq(prodMysql), anyString(), anyString(), anyString(), anyInt()))
                .thenReturn(conn);
        when(conn.createStatement()).thenReturn(st);
        when(conn.getMetaData()).thenReturn(md);
        when(conn.getCatalog()).thenReturn("trade");

        ResultSet snapRs = mockPositionalRs(
                List.of("id", "status", "amount"),
                List.of(List.of(10L, "PENDING", 199), List.of(11L, "PENDING", 299)));
        when(st.executeQuery(contains("SELECT * FROM orders WHERE id IN (10, 11)"))).thenReturn(snapRs);

        ResultSet pkRs = mock(ResultSet.class);
        AtomicInteger pkCursor = new AtomicInteger(-1);
        when(pkRs.next()).thenAnswer(inv -> pkCursor.incrementAndGet() == 0);
        when(pkRs.getInt("KEY_SEQ")).thenReturn(1);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");
        when(md.getPrimaryKeys(any(), any(), any())).thenReturn(pkRs);

        AtomicReference<TicketRollbackSnapshot> persisted = new AtomicReference<>();
        doAnswer(inv -> {
            TicketRollbackSnapshot s = inv.getArgument(0);
            s.setId(777L);
            persisted.set(s);
            return 1;
        }).when(rollbackSnapshotMapper).insert(any(TicketRollbackSnapshot.class));

        Map<String, Object> out = policyBackupService.captureAndPersistRollbackSnapshot(dbaAdminUser, Map.of(
                "ticketId", 8801L,
                "instanceId", 101L,
                "dbName", "trade",
                "failClosed", true,
                "dmlSql", "UPDATE orders SET status = 'CANCELLED' WHERE id IN (10, 11);"
        ));

        assertEquals(777L, out.get("id"));
        assertEquals(true, out.get("failClosedEnforced"));
        assertEquals(true, out.get("integrityVerified"));
        assertEquals("READY", out.get("status"));
        assertEquals(1, out.get("statementCount"));
        assertEquals(2, out.get("backedUpRows"));
        String rbSql = String.valueOf(out.get("rollbackSql"));
        assertTrue(rbSql.contains("UPDATE orders SET `status` = 'PENDING' WHERE `id` = 10;"));
        assertTrue(rbSql.contains("UPDATE orders SET `status` = 'PENDING' WHERE `id` = 11;"));
        assertEquals(CustomPolicyDslAndBackupService.sha256Hex(rbSql), out.get("snapshotSha256"));
    }

    @Test
    void t25_createReverseRestoreTicketVerifiesSha256AndCreatesLinkedTicketAndDetail() {
        String rbSql = "UPDATE orders SET `status` = 'PENDING' WHERE `id` = 10;\n"
                + "UPDATE orders SET `status` = 'PENDING' WHERE `id` = 11;\n";
        TicketRollbackSnapshot snap = TicketRollbackSnapshot.builder()
                .id(778L).tenantId("1").ticketId(8801L).instanceId(101L).dbName("trade")
                .statementCount(2).backedUpRows(2).failClosedEnforced(1)
                .rollbackSql(rbSql)
                .snapshotSha256(CustomPolicyDslAndBackupService.sha256Hex(rbSql))
                .status("READY").build();
        when(rollbackSnapshotMapper.selectOne(any())).thenReturn(snap);

        AtomicReference<SqlTicket> insertedTicket = new AtomicReference<>();
        AtomicReference<SqlTicketDetail> insertedDetail = new AtomicReference<>();
        doAnswer(inv -> {
            insertedTicket.set(inv.getArgument(0));
            return 1;
        }).when(sqlTicketMapper).insert(any(SqlTicket.class));
        doAnswer(inv -> {
            insertedDetail.set(inv.getArgument(0));
            return 1;
        }).when(sqlTicketDetailMapper).insert(any(SqlTicketDetail.class));

        Map<String, Object> res = policyBackupService.createReverseRestoreTicket(dbaAdminUser, 778L);

        assertEquals("RESTORE_TICKET_CREATED", res.get("status"));
        assertEquals(true, res.get("integrityVerified"));
        assertNotNull(res.get("restoreTicketId"));
        Long restoreTicketId = (Long) res.get("restoreTicketId");

        assertNotNull(insertedTicket.get());
        assertEquals(restoreTicketId, insertedTicket.get().getId());
        assertEquals("DATA_RECOVERY", insertedTicket.get().getType());
        assertEquals("AUDITING", insertedTicket.get().getStatus());
        assertEquals("HIGH", insertedTicket.get().getRiskLevel());

        assertNotNull(insertedDetail.get());
        assertEquals(restoreTicketId, insertedDetail.get().getTicketId());
        assertEquals(rbSql, insertedDetail.get().getSqlText());

        assertEquals(restoreTicketId, snap.getRestoreTicketId());
        assertEquals("RESTORE_TICKET_CREATED", snap.getStatus());
        verify(rollbackSnapshotMapper, times(1)).updateById(snap);

        // Second invocation MUST reject duplicate restore ticket creation
        BusinessException dup = assertThrows(BusinessException.class,
                () -> policyBackupService.createReverseRestoreTicket(dbaAdminUser, 778L));
        assertEquals("A0409", dup.getCode());
    }

    @Test
    void t26_createReverseRestoreTicketRejectsTamperedSnapshotSha256() {
        String originalSql = "UPDATE orders SET `status` = 'PENDING' WHERE `id` = 10;";
        TicketRollbackSnapshot tampered = TicketRollbackSnapshot.builder()
                .id(779L).tenantId("1").ticketId(8801L).instanceId(101L).dbName("trade")
                .statementCount(1).backedUpRows(1).failClosedEnforced(1)
                .rollbackSql("DROP TABLE orders; -- tampered!")
                .snapshotSha256(CustomPolicyDslAndBackupService.sha256Hex(originalSql))
                .status("READY").build();
        when(rollbackSnapshotMapper.selectOne(any())).thenReturn(tampered);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> policyBackupService.createReverseRestoreTicket(dbaAdminUser, 779L));
        assertEquals("A0409", ex.getCode());
        assertTrue(ex.getMessage().contains("SHA-256"));
        verify(sqlTicketMapper, never()).insert(any());
        verify(sqlTicketDetailMapper, never()).insert(any());
    }

    // =========================================================================
    // 6. ZenithEnterpriseController 401 (code=A0220) 鉴权守卫与全路由委托校验（2 项测试）
    // =========================================================================

    @Test
    void t27_zenithControllerEnforces401A0220OnEveryEndpointWhenUnauthenticated() {
        PlanRegressionAndTopologyService planTopoSvc = mock(PlanRegressionAndTopologyService.class);
        ZenithEnterpriseController controller = new ZenithEnterpriseController(
                planTopoSvc, jitCalendarService, policyBackupService, privilegeGuard);

        SecurityContextHolder.clearContext();

        List<Runnable> allEndpoints = List.of(
                () -> controller.listPlanBaselines(101L),
                () -> controller.createPlanBaseline(Map.of()),
                () -> controller.checkPlanBaseline(Map.of()),
                () -> controller.pinPlanBaselineHint(1L, Map.of()),
                () -> controller.inspectReplicationTopology(Map.of()),
                () -> controller.listRlsPolicies(101L),
                () -> controller.saveRlsPolicy(Map.of()),
                () -> controller.simulateRlsPolicies(Map.of()),
                () -> controller.listJitGrants("ACTIVE"),
                () -> controller.requestJitGrant(Map.of()),
                () -> controller.approveJitGrant(1L, Map.of()),
                () -> controller.rejectJitGrant(1L, Map.of()),
                () -> controller.revokeJitGrant(1L, Map.of()),
                () -> controller.getJitTranscript(1L),
                () -> controller.getChangeCalendar("2027-01-06", "2027-01-07", 101L),
                () -> controller.listPolicyDslRules(),
                () -> controller.savePolicyDslRule(Map.of()),
                () -> controller.deletePolicyDslRule(1L, null),
                () -> controller.deletePolicyDslRuleByPath(1L),
                () -> controller.evaluatePolicyDsl(Map.of()),
                () -> controller.runPolicyDslSandboxTest(Map.of()),
                () -> controller.listRollbackSnapshots(1L),
                () -> controller.captureRollbackSnapshot(Map.of()),
                () -> controller.createReverseRestoreTicket(1L)
        );

        assertEquals(24, allEndpoints.size());
        for (Runnable call : allEndpoints) {
            BusinessException ex = assertThrows(BusinessException.class, call::run);
            assertEquals("A0220", ex.getCode(),
                    "Every /api/v1/zenith-gov endpoint MUST enforce HTTP 401 code=A0220 when unauthenticated");
        }
    }

    @Test
    void t28_zenithControllerDelegatesCleanlyAcrossAllThreeServices() {
        PlanRegressionAndTopologyService planTopoSvc = mock(PlanRegressionAndTopologyService.class);
        when(sysUserMapper.selectOne(any())).thenReturn(dbaAdminUser);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("dba_admin", null, Collections.emptyList()));

        ZenithEnterpriseController controller = new ZenithEnterpriseController(
                planTopoSvc, jitCalendarService, policyBackupService, privilegeGuard);

        when(planTopoSvc.listPlanBaselines(eq(dbaAdminUser), eq(101L)))
                .thenReturn(List.of(Map.of("status", "HEALTHY")));
        when(planTopoSvc.captureOrCheckPlanBaseline(eq(dbaAdminUser), anyMap()))
                .thenReturn(Map.of("regressionType", "NONE"));
        when(planTopoSvc.generateAndVerifyPinnedHintSql(eq(dbaAdminUser), eq(9L), anyMap()))
                .thenReturn(Map.of("status", "PINNED"));
        when(planTopoSvc.inspectReplicationTopology(eq(dbaAdminUser), anyMap()))
                .thenReturn(Map.of("failoverReadinessScore", 96));
        when(planTopoSvc.listRlsPolicies(eq(dbaAdminUser), eq(101L)))
                .thenReturn(List.of(Map.of("policyName", "tenant_isolation")));
        when(planTopoSvc.buildAndSaveRlsPolicy(eq(dbaAdminUser), anyMap()))
                .thenReturn(Map.of("generatedDdl", "ALTER TABLE orders ENABLE ROW LEVEL SECURITY;"));
        when(planTopoSvc.simulateRlsMultiTenantVisibility(eq(dbaAdminUser), anyMap()))
                .thenReturn(Map.of("crossTenantLeakCount", 0));

        assertEquals("00000", controller.listPlanBaselines(101L).getCode());
        assertEquals("NONE", controller.checkPlanBaseline(Map.of("sql", "SELECT 1")).getData().get("regressionType"));
        assertEquals("PINNED", controller.pinPlanBaselineHint(9L, Map.of()).getData().get("status"));
        assertEquals(96, controller.inspectReplicationTopology(Map.of()).getData().get("failoverReadinessScore"));
        assertEquals(1, controller.listRlsPolicies(101L).getData().size());
        assertEquals(0, controller.simulateRlsPolicies(Map.of()).getData().get("crossTenantLeakCount"));

        when(sqlTicketMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(logicalShardGroupMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchivePolicyMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(dataArchiveJobLogMapper.selectList(any())).thenReturn(Collections.emptyList());
        when(timeWindowPolicyMapper.selectList(any())).thenReturn(Collections.emptyList());
        Result<Map<String, Object>> calRes = controller.getChangeCalendar("2027-01-06", "2027-01-06", 101L);
        assertEquals("00000", calRes.getCode());

        when(dslRuleMapper.selectList(any())).thenReturn(List.of(
                dslRule("NO_STAR", "FORBIDDEN_AST_CLAUSE", "BLOCK", "{\"clauses\":[\"SELECT_STAR\"]}")));
        Result<Map<String, Object>> evalRes = controller.evaluatePolicyDsl(
                Map.of("sql", "SELECT * FROM orders", "env", "PROD"));
        assertEquals(false, evalRes.getData().get("passed"));
    }

    // =========================================================================
    // 辅助构造器
    // =========================================================================

    private static CustomPolicyDslRule dslRule(String code, String kind, String severity, String configJson) {
        return CustomPolicyDslRule.builder()
                .id(1L).tenantId("1").ruleCode(code).title(code)
                .category("DDL").severity(severity).envScope("ALL")
                .dslKind(kind).dslConfigJson(configJson).enabled(1).build();
    }

    private static ResultSet mockEmptyRs() throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(false);
        return rs;
    }

    private static ResultSet mockPositionalRs(List<String> columns, List<List<Object>> rows) throws SQLException {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(rs.getMetaData()).thenReturn(md);
        when(md.getColumnCount()).thenReturn(columns.size());
        when(md.getColumnName(anyInt())).thenAnswer(inv -> columns.get((int) inv.getArgument(0) - 1));
        when(md.getColumnLabel(anyInt())).thenAnswer(inv -> columns.get((int) inv.getArgument(0) - 1));
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getObject(anyInt())).thenAnswer(inv -> rows.get(cursor.get()).get((int) inv.getArgument(0) - 1));
        return rs;
    }
}
