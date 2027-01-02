package com.wmdb;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.controller.EnterprisePowerOpsController;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.DbInstance;
import com.wmdb.model.PartitionLifecyclePolicy;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.connection.DefaultMessage;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 企业级后端 HA 集群分布式锁、跨副本 Redis Pub/Sub SSE 总线、纯 Java MySQL ROW 二进制 Binlog 解码
 * 与 COM_BINLOG_DUMP 复制协议及存储膨胀治理拆分模块综合单元测试（22 项）。
 */
class HaProtocolAndRowBinlogTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        TenantContextHolder.setTenantId("1");
    }

    @AfterEach
    void tearDown() {
        TenantContextHolder.clear();
    }

    // =========================================================================
    // 1. HA Cluster Distributed Locking (HaClusterCoordinatorService)
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t01_redisDistributedLockAcquireExecuteAndAtomicLuaRelease() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        AtomicReference<String> storedToken = new AtomicReference<>();
        when(valueOps.setIfAbsent(eq("pacer:ha:lock:job:nightly-scan"), anyString(), eq(Duration.ofSeconds(45))))
                .thenAnswer(inv -> {
                    storedToken.set(inv.getArgument(1));
                    return Boolean.TRUE;
                });
        when(redis.execute(any(RedisScript.class), eq(List.of("pacer:ha:lock:job:nightly-scan")), any()))
                .thenAnswer(inv -> {
                    RedisScript<Long> script = inv.getArgument(0);
                    assertTrue(script.getScriptAsString().contains("redis.call('get', KEYS[1]) == ARGV[1]"));
                    String tokenArg = inv.getArgument(2);
                    return tokenArg.equals(storedToken.get()) ? 1L : 0L;
                });

        HaClusterCoordinatorService ha = new HaClusterCoordinatorService(redis, "replica-alpha");
        AtomicBoolean ran = new AtomicBoolean(false);
        AtomicReference<Map<String, Object>> midStatus = new AtomicReference<>();

        boolean ok = ha.tryRunWithClusterLock("job:nightly-scan", Duration.ofSeconds(45), () -> {
            ran.set(true);
            midStatus.set(ha.getClusterStatus());
        });

        assertTrue(ok);
        assertTrue(ran.get());
        assertNotNull(storedToken.get());
        assertTrue(storedToken.get().startsWith("replica-alpha:"));

        assertEquals("replica-alpha", midStatus.get().get("nodeId"));
        assertEquals("REDIS_DISTRIBUTED", midStatus.get().get("distributedLockMode"));
        assertEquals(List.of("job:nightly-scan"), midStatus.get().get("activeLocalLocks"));

        // 任务完成后活跃锁必须清理
        Map<String, Object> afterStatus = ha.getClusterStatus();
        assertEquals(Collections.emptyList(), afterStatus.get("activeLocalLocks"));
        verify(redis, times(1)).execute(any(RedisScript.class), eq(List.of("pacer:ha:lock:job:nightly-scan")), eq(storedToken.get()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t02_redisLockConflictPreventsDuplicateReplicaExecution() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(Boolean.FALSE);

        HaClusterCoordinatorService ha = new HaClusterCoordinatorService(redis, "replica-beta");
        AtomicInteger runs = new AtomicInteger(0);

        assertFalse(ha.tryRunWithClusterLock("scheduled:partition", Duration.ofMinutes(5), runs::incrementAndGet));
        assertTrue(ha.tryCallWithClusterLock("scheduled:partition", Duration.ofMinutes(5), () -> {
            runs.incrementAndGet();
            return "executed";
        }).isEmpty());
        assertEquals(0, runs.get());
        verify(redis, never()).execute(any(RedisScript.class), anyList(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void t03_redisAntiForeignUnlockRefusesWrongReplicaToken() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);

        AtomicReference<String> ownerToken = new AtomicReference<>();
        when(valueOps.setIfAbsent(eq("pacer:ha:lock:cdc-worker"), anyString(), any(Duration.class)))
                .thenAnswer(inv -> {
                    ownerToken.set(inv.getArgument(1));
                    return Boolean.TRUE;
                });
        when(redis.execute(any(RedisScript.class), eq(List.of("pacer:ha:lock:cdc-worker")), any()))
                .thenAnswer(inv -> {
                    String arg = inv.getArgument(2);
                    return arg.equals(ownerToken.get()) ? 1L : 0L;
                });

        HaClusterCoordinatorService ha = new HaClusterCoordinatorService(redis, "replica-1");
        String validToken = ha.tryAcquireLock("cdc-worker", Duration.ofSeconds(60));
        assertNotNull(validToken);

        // 其他副本传入伪造/旧租约令牌释放必须返回 false，且不得破坏原持有者状态
        assertFalse(ha.releaseLock("cdc-worker", "replica-2:foreign-token"));
        assertEquals(List.of("cdc-worker"), ha.getClusterStatus().get("activeLocalLocks"));

        // 合法令牌方可成功释放
        assertTrue(ha.releaseLock("cdc-worker", validToken));
        assertEquals(Collections.emptyList(), ha.getClusterStatus().get("activeLocalLocks"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void t04_localJvmFallbackWhenRedisNullOrUnreachableHandlesExpiryAndAntiForeignUnlock() throws Exception {
        // 场景 A：无 Redis 单机模式
        HaClusterCoordinatorService standalone = new HaClusterCoordinatorService(null, "standalone-1");
        assertEquals("LOCAL_JVM_FALLBACK", standalone.getClusterStatus().get("distributedLockMode"));

        String token1 = standalone.tryAcquireLock("local-job", Duration.ofMillis(180));
        assertNotNull(token1);
        assertNull(standalone.tryAcquireLock("local-job", Duration.ofSeconds(10)), "Concurrent lock must fail");
        assertFalse(standalone.releaseLock("local-job", "other-node:fake-token"), "Foreign token must not release local lease");
        assertEquals(List.of("local-job"), standalone.getClusterStatus().get("activeLocalLocks"));

        // 租约过期后可重新获取
        Thread.sleep(220);
        String token2 = standalone.tryAcquireLock("local-job", Duration.ofSeconds(10));
        assertNotNull(token2);
        assertNotEquals(token1, token2);
        assertTrue(standalone.releaseLock("local-job", token2));

        // 场景 B：Redis 临时不可达异常降级
        StringRedisTemplate brokenRedis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> brokenOps = mock(ValueOperations.class);
        when(brokenRedis.opsForValue()).thenReturn(brokenOps);
        when(brokenOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("Connection refused"));

        HaClusterCoordinatorService degraded = new HaClusterCoordinatorService(brokenRedis, "replica-degraded");
        AtomicBoolean ran = new AtomicBoolean(false);
        assertTrue(degraded.tryRunWithClusterLock("fallback-job", Duration.ofSeconds(10), () -> ran.set(true)));
        assertTrue(ran.get());
        assertEquals("LOCAL_JVM_FALLBACK_DEGRADED", degraded.getClusterStatus().get("distributedLockMode"));
    }

    @Test
    void t05_tryCallWithClusterLockReturnsValueAndReleasesEvenOnTaskException() {
        HaClusterCoordinatorService ha = new HaClusterCoordinatorService(null, "node-call");
        Optional<String> ok = ha.tryCallWithClusterLock("calc-job", Duration.ofSeconds(10), () -> "RESULT-42");
        assertEquals(Optional.of("RESULT-42"), ok);
        assertEquals(0, ha.getClusterStatus().get("activeLocalLockCount"));

        assertThrows(IllegalStateException.class, () -> ha.tryCallWithClusterLock("fail-job", Duration.ofSeconds(10), () -> {
            throw new IllegalStateException("boom");
        }));
        assertEquals(0, ha.getClusterStatus().get("activeLocalLockCount"), "Lock must be released in finally even on exception");
        assertNotNull(ha.tryAcquireLock("fail-job", Duration.ofSeconds(5)));
    }

    @Test
    void t06_scheduledPartitionLifecycleMaintenanceUsesClusterLock() {
        PartitionLifecyclePolicyMapper policyMapper = mock(PartitionLifecyclePolicyMapper.class);
        when(policyMapper.selectList(any())).thenReturn(Collections.emptyList());

        HaClusterCoordinatorService sharedHa = new HaClusterCoordinatorService(null, "node-sched");
        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                mock(DbInstanceService.class), mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                policyMapper, mock(SensitiveScanFindingMapper.class), mock(DataMaskingRuleMapper.class),
                null, new MaskingEngine(), null, null);
        svc.setHaClusterCoordinatorService(sharedHa);

        // 模拟另一副本正持有分区巡检锁 -> 本节点跳过 DB 查询
        String heldToken = sharedHa.tryAcquireLock("scheduled:partition-lifecycle-maintenance", Duration.ofMinutes(5));
        assertNotNull(heldToken);
        svc.scheduledPartitionLifecycleMaintenance();
        verify(policyMapper, never()).selectList(any());

        // 释放锁后 -> 本节点获得锁并正常执行
        assertTrue(sharedHa.releaseLock("scheduled:partition-lifecycle-maintenance", heldToken));
        svc.scheduledPartitionLifecycleMaintenance();
        verify(policyMapper, times(1)).selectList(any());
    }

    // =========================================================================
    // 2. Cross-Node Redis Pub/Sub SSE Event Bus (RealtimeEventBus)
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t07_realtimeEventBusPublishesJsonEnvelopeForPendingApprovalsTicketProgressAndCustomUserEvents() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RealtimeEventBus bus = new RealtimeEventBus("node-a", redis, null);

        // 即使本节点无任何本地 SSE 订阅，仍必须发布跨节点广播信封！
        bus.publishPendingApprovalsChanged(List.of("Alice", "BOB"));
        bus.publishTicketProgress(9001L, Map.of("status", "EXECUTING", "pct", 60));
        bus.publishCustomUserEvent(List.of("dba_lin"), "schema_drift_alert", Map.of("table", "orders"));

        ArgumentCaptor<String> jsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(redis, times(3)).convertAndSend(eq(RealtimeEventBus.CLUSTER_BUS_CHANNEL), jsonCaptor.capture());

        List<String> sent = jsonCaptor.getAllValues();
        Map<String, Object> env0 = objectMapper.readValue(sent.get(0), new TypeReference<>() {});
        assertEquals("node-a", env0.get("nodeId"));
        assertEquals("USER", env0.get("kind"));
        assertEquals(List.of("alice", "bob"), env0.get("targetUsers"));
        assertEquals("pending_approvals_changed", env0.get("eventName"));
        assertNotNull(env0.get("payload"));

        Map<String, Object> env1 = objectMapper.readValue(sent.get(1), new TypeReference<>() {});
        assertEquals("node-a", env1.get("nodeId"));
        assertEquals("TICKET", env1.get("kind"));
        assertEquals(9001, ((Number) env1.get("ticketId")).intValue());
        assertEquals("ticket_progress", env1.get("eventName"));
        assertEquals(60, ((Map<String, Object>) env1.get("payload")).get("pct"));

        Map<String, Object> env2 = objectMapper.readValue(sent.get(2), new TypeReference<>() {});
        assertEquals("node-a", env2.get("nodeId"));
        assertEquals("schema_drift_alert", env2.get("eventName"));
        assertEquals(List.of("dba_lin"), env2.get("targetUsers"));
    }

    @Test
    void t08_realtimeEventBusRelaysPeerNodeMessagesToLocalEmittersAndBlocksSelfEcho() throws Exception {
        StringRedisTemplate redisA = mock(StringRedisTemplate.class);
        StringRedisTemplate redisB = mock(StringRedisTemplate.class);
        RealtimeEventBus nodeA = new RealtimeEventBus("node-a", redisA, null);
        RealtimeEventBus nodeB = new RealtimeEventBus("node-b", redisB, null);

        List<String> nodeAUserEvents = new CopyOnWriteArrayList<>();
        List<String> nodeBUserEvents = new CopyOnWriteArrayList<>();
        List<String> nodeBTicketEvents = new CopyOnWriteArrayList<>();

        nodeA.registerUserEmitter("alice", capturingEmitter(nodeAUserEvents));
        nodeB.registerUserEmitter("alice", capturingEmitter(nodeBUserEvents));
        nodeB.registerTicketEmitter(501L, "alice", capturingEmitter(nodeBTicketEvents));
        nodeAUserEvents.clear();
        nodeBUserEvents.clear();
        nodeBTicketEvents.clear();

        // Node A 触发审批提醒和工单进度 -> 捕获 Pub/Sub 消息
        nodeA.publishPendingApprovalsChanged(List.of("alice"));
        nodeA.publishTicketProgress(501L, Map.of("step", 2, "status", "RUNNING"));

        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        verify(redisA, times(2)).convertAndSend(eq(RealtimeEventBus.CLUSTER_BUS_CHANNEL), captor.capture());
        List<String> published = captor.getAllValues();

        // 1. 回放给 Node A 自身 -> 必须触发防回声拦截（零重复投递！）
        assertEquals(1, nodeAUserEvents.size());
        assertFalse(nodeA.handleClusterBusMessage(published.get(0)));
        assertFalse(nodeA.handleClusterBusMessage(published.get(1)));
        assertEquals(1, nodeAUserEvents.size(), "Self-echo must NEVER duplicate local SSE events");
        assertEquals(2L, nodeA.getClusterBusStats().get("echoIgnoredCount"));

        // 2. 通过 Redis MessageListener 回调投递给 Node B -> 必须精准中继到 Node B 本地连接且绝不二次回写 Redis！
        nodeB.onClusterRedisMessage(new DefaultMessage(
                RealtimeEventBus.CLUSTER_BUS_CHANNEL.getBytes(StandardCharsets.UTF_8),
                published.get(0).getBytes(StandardCharsets.UTF_8)), null);
        nodeB.onClusterRedisMessage(new DefaultMessage(
                RealtimeEventBus.CLUSTER_BUS_CHANNEL.getBytes(StandardCharsets.UTF_8),
                published.get(1).getBytes(StandardCharsets.UTF_8)), null);

        assertEquals(1, nodeBUserEvents.size());
        assertTrue(nodeBUserEvents.get(0).contains("pending_approvals_changed"));
        assertEquals(1, nodeBTicketEvents.size());
        assertTrue(nodeBTicketEvents.get(0).contains("ticket_progress"));
        assertEquals(2L, nodeB.getClusterBusStats().get("relayedFromPeersCount"));
        verifyNoInteractions(redisB);
    }

    @Test
    void t09_realtimeEventBusPublishCollabRoomEventRelaysTargetedAndBroadcast() throws Exception {
        StringRedisTemplate redisA = mock(StringRedisTemplate.class);
        RealtimeEventBus nodeA = new RealtimeEventBus("node-a", redisA, null);
        RealtimeEventBus nodeB = new RealtimeEventBus("node-b", null, null);

        List<String> bobEvents = new CopyOnWriteArrayList<>();
        List<String> carolEvents = new CopyOnWriteArrayList<>();
        nodeB.registerUserEmitter("bob", capturingEmitter(bobEvents));
        nodeB.registerUserEmitter("carol", capturingEmitter(carolEvents));
        bobEvents.clear();
        carolEvents.clear();

        nodeA.publishCollabRoomEvent("ROOM-SQL-99", List.of("bob"), Map.of("cursorLine", 12, "author", "alice"));
        ArgumentCaptor<String> cap = ArgumentCaptor.forClass(String.class);
        verify(redisA).convertAndSend(eq(RealtimeEventBus.CLUSTER_BUS_CHANNEL), cap.capture());

        assertTrue(nodeB.handleClusterBusMessage(cap.getValue()));
        assertEquals(1, bobEvents.size());
        assertTrue(bobEvents.get(0).contains("collab_room_event"));
        assertTrue(bobEvents.get(0).contains("ROOM-SQL-99"));
        assertTrue(carolEvents.isEmpty(), "Targeted collab room event must not leak to non-member");

        // null 表示广播给房间全体在线成员
        nodeA.publishCollabRoomEvent("ROOM-ALL", null, Map.of("action", "shared_exec_done"));
        verify(redisA, times(2)).convertAndSend(eq(RealtimeEventBus.CLUSTER_BUS_CHANNEL), cap.capture());
        assertTrue(nodeB.handleClusterBusMessage(cap.getValue()));
        assertEquals(2, bobEvents.size());
        assertEquals(1, carolEvents.size());
    }

    @Test
    void t10_realtimeEventBusGracefullyDegradesWhenRedisOfflineAtStartupOrPublishFails() {
        RedisConnectionFactory failingFactory = mock(RedisConnectionFactory.class);
        when(failingFactory.getConnection()).thenThrow(new RuntimeException("Redis offline"));
        StringRedisTemplate failingTemplate = mock(StringRedisTemplate.class);
        doThrow(new RuntimeException("Redis write timeout")).when(failingTemplate).convertAndSend(anyString(), anyString());

        RealtimeEventBus bus = new RealtimeEventBus("node-offline", failingTemplate, failingFactory);
        assertDoesNotThrow(bus::initClusterBusSubscription, "Offline Redis must NEVER crash startup");

        List<String> localEvents = new CopyOnWriteArrayList<>();
        bus.registerUserEmitter("dba", capturingEmitter(localEvents));
        localEvents.clear();

        assertDoesNotThrow(() -> bus.publishPendingApprovalsChanged(List.of("dba")));
        assertEquals(1, localEvents.size(), "Local SSE must still deliver when Redis publish fails");
        bus.shutdown();
    }

    @Test
    void t11_realtimeEventBusIgnoresMalformedClusterEnvelopesCleanly() {
        RealtimeEventBus bus = new RealtimeEventBus("node-safe", null, null);
        assertFalse(bus.handleClusterBusMessage(""));
        assertFalse(bus.handleClusterBusMessage("{not-valid-json"));
        assertFalse(bus.handleClusterBusMessage("{\"nodeId\":\"peer\",\"kind\":\"TICKET\",\"ticketId\":\"bad-num\"}"));
    }

    // =========================================================================
    // 3. Pure-Java MySQL ROW Binary Binlog Decoder & COM_BINLOG_DUMP Client
    // =========================================================================

    @Test
    void t12_decodeFormatDescriptionQueryAndTableMapEventsWithCrc32Checksum() {
        byte[] fde = buildFormatDescriptionEvent("8.0.36", true, 123);
        byte[] query = buildQueryEvent("shop", "BEGIN", true, 1, 200);
        byte[] tableMap = buildTableMapEvent(
                108L, "shop", "orders",
                new int[]{MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONGLONG, MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR},
                new int[]{0, 255},
                new byte[]{0x02}, // col 1 nullable
                List.of("id", "order_no"),
                new boolean[]{false, false},
                true, 280);

        byte[] binlog = concat(MysqlBinaryLogPacketDecoder.BINLOG_MAGIC, fde, query, tableMap);
        MysqlBinaryLogPacketDecoder.BinlogDecodeResult res = MysqlBinaryLogPacketDecoder.decodeBinlogBytes(binlog);

        assertEquals("8.0.36", res.serverVersion());
        assertEquals(4, res.binlogVersion());
        assertTrue(res.checksumEnabled());
        assertEquals(3, res.events().size());
        assertEquals("Format_desc", res.events().get(0).eventTypeName());
        assertEquals("Query", res.events().get(1).eventTypeName());
        assertEquals("shop", res.events().get(1).schemaName());
        assertEquals("BEGIN", res.events().get(1).querySql());

        MysqlBinaryLogPacketDecoder.TableMapMeta tm = res.tableMaps().get(108L);
        assertNotNull(tm);
        assertEquals("shop", tm.schemaName());
        assertEquals("orders", tm.tableName());
        assertEquals(List.of("id", "order_no"), tm.optionalColumnNames());
        assertEquals(255, tm.columnMetadata()[1]);
    }

    @Test
    @SuppressWarnings("unchecked")
    void t13_decodeWriteUpdateDeleteRowsV2RoundtripAllColumnTypesAndNullBitmap() {
        // 覆盖全部 16 种列类型 + NULL 位图：
        // 0:TINY, 1:SHORT, 2:INT24, 3:LONG, 4:LONGLONG, 5:FLOAT, 6:DOUBLE, 7:VARCHAR,
        // 8:VAR_STRING, 9:STRING(CHAR), 10:NEWDECIMAL(10,2), 11:DATETIME2(3),
        // 12:TIMESTAMP2(0), 13:DATE, 14:BLOB(binary), 15:BLOB(UTF-8 TEXT)
        int[] colTypes = new int[]{
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_TINY,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_SHORT,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_INT24,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONG,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONGLONG,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_FLOAT,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_DOUBLE,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VAR_STRING,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_STRING,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_NEWDECIMAL,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_DATETIME2,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_TIMESTAMP2,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_DATE,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_BLOB,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_BLOB
        };
        int[] colMeta = new int[]{
                0, 0, 0, 0, 0,
                4, 8,
                300, // VARCHAR(300) -> 2-byte length prefix
                64,  // VAR_STRING(64) -> 1-byte length prefix
                (MysqlBinaryLogPacketDecoder.MYSQL_TYPE_STRING << 8) | 32, // CHAR(32)
                (10 << 8) | 2, // DECIMAL(10,2)
                3,   // DATETIME(3)
                0,   // TIMESTAMP(0)
                0,   // DATE
                2,   // BLOB packlen=2
                2    // TEXT packlen=2
        };
        List<String> colNames = List.of(
                "c_tiny", "c_short", "c_int24", "c_long", "c_bigint",
                "c_float", "c_double", "c_varchar", "c_varstr", "c_char",
                "c_decimal", "c_dt2", "c_ts2", "c_date", "c_blob", "c_text"
        );

        byte[] row1Payload = encodeFullTestRow(
                (byte) -7, (short) -1234, -65432, 90001, 9000000001L,
                1.5f, 3.25d, "O'Reilly-v1", "TAG_A", "CN",
                encodeDecimal10_2(new BigDecimal("1234.56")),
                encodeDatetime2Fsp3(2026, 6, 15, 14, 35, 42, 789),
                1781534142L, // 2026-06-15 14:35:42 UTC
                encodeDate(2026, 6, 15),
                new byte[]{(byte) 0xDE, (byte) 0xAD, 0x00, (byte) 0xBE},
                "稳骥闪回备注",
                false); // no null

        byte[] row1AfterPayload = encodeFullTestRow(
                (byte) 9, (short) 2048, 123456, 90001, 9000000001L,
                2.5f, 6.75d, null, "TAG_B", "US",
                encodeDecimal10_2(new BigDecimal("-99.05")),
                encodeDatetime2Fsp3(2026, 6, 16, 8, 5, 9, 120),
                1781597109L,
                encodeDate(2026, 6, 16),
                new byte[]{0x01, 0x00, 0x02},
                "已修改",
                true); // col 7 (c_varchar) is NULL!

        byte[] fde = buildFormatDescriptionEvent("8.0.36", true, 120);
        byte[] tm = buildTableMapEvent(55L, "shop", "all_types", colTypes, colMeta, new byte[]{(byte) 0xFF, (byte) 0xFF}, colNames, null, true, 240);
        byte[] writeEv = buildRowsEventV2(MysqlBinaryLogPacketDecoder.EVENT_WRITE_ROWS_V2, 55L, colTypes.length, List.of(row1Payload), true, 400);
        byte[] updateEv = buildUpdateRowsEventV2(55L, colTypes.length, row1Payload, row1AfterPayload, true, 650);
        byte[] deleteEv = buildRowsEventV2(MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V2, 55L, colTypes.length, List.of(row1AfterPayload), true, 820);

        byte[] stream = concat(MysqlBinaryLogPacketDecoder.BINLOG_MAGIC, fde, tm, writeEv, updateEv, deleteEv);
        MysqlBinaryLogPacketDecoder.BinlogDecodeResult decoded = MysqlBinaryLogPacketDecoder.decodeBinlogBytes(stream);

        assertEquals(3, decoded.rowChanges().size());

        // 校验 WRITE_ROWS_V2 全部 16 列解码值
        Map<String, Object> ins = decoded.rowChanges().get(0).afterRow();
        assertEquals(-7, ins.get("c_tiny"));
        assertEquals(-1234, ins.get("c_short"));
        assertEquals(-65432, ins.get("c_int24"));
        assertEquals(90001, ins.get("c_long"));
        assertEquals(9000000001L, ins.get("c_bigint"));
        assertEquals(1.5f, ((Float) ins.get("c_float")), 0.0001f);
        assertEquals(3.25d, ((Double) ins.get("c_double")), 0.0001d);
        assertEquals("O'Reilly-v1", ins.get("c_varchar"));
        assertEquals("TAG_A", ins.get("c_varstr"));
        assertEquals("CN", ins.get("c_char"));
        assertEquals(new BigDecimal("1234.56"), ins.get("c_decimal"));
        assertEquals("2026-06-15 14:35:42.789", ins.get("c_dt2"));
        assertEquals("2026-06-15 14:35:42", ins.get("c_ts2"));
        assertEquals("2026-06-15", ins.get("c_date"));
        assertArrayEquals(new byte[]{(byte) 0xDE, (byte) 0xAD, 0x00, (byte) 0xBE}, (byte[]) ins.get("c_blob"));
        assertEquals("稳骥闪回备注", ins.get("c_text"));

        // 校验 UPDATE_ROWS_V2 的 NULL 位图与负数 NEWDECIMAL
        MysqlBinaryLogPacketDecoder.DecodedRowChange upd = decoded.rowChanges().get(1);
        assertEquals("UPDATE", upd.operationType());
        assertEquals("O'Reilly-v1", upd.beforeRow().get("c_varchar"));
        assertNull(upd.afterRow().get("c_varchar"), "NULL bitmap bit for c_varchar must decode as null");
        assertEquals(new BigDecimal("-99.05"), upd.afterRow().get("c_decimal"));

        // 生成 LIFO 逆向 Undo SQL
        Map<String, Object> undo = MysqlBinaryLogPacketDecoder.buildUndoFromDecodedRows(
                decoded, "shop", "all_types", null, List.of("c_bigint"), "mysql");
        List<Map<String, Object>> diffs = (List<Map<String, Object>>) undo.get("diffs");
        assertEquals(3, diffs.size());
        // LIFO: 0=DELETE->INSERT, 1=UPDATE->UPDATE, 2=INSERT->DELETE
        String undo0 = String.valueOf(diffs.get(0).get("undoSql"));
        assertTrue(undo0.startsWith("INSERT INTO `shop`.`all_types`"), undo0);
        assertTrue(undo0.contains("-99.05"), undo0);
        assertTrue(undo0.contains("NULL"), undo0);
        assertTrue(undo0.contains("X'010002'"), undo0);

        String undo1 = String.valueOf(diffs.get(1).get("undoSql"));
        assertTrue(undo1.startsWith("UPDATE `shop`.`all_types` SET "), undo1);
        assertTrue(undo1.contains("`c_varchar` = 'O''Reilly-v1'"), undo1);
        assertTrue(undo1.contains("WHERE `c_bigint` = 9000000001 LIMIT 1;"), undo1);

        String undo2 = String.valueOf(diffs.get(2).get("undoSql"));
        assertEquals("DELETE FROM `shop`.`all_types` WHERE `c_bigint` = 9000000001 LIMIT 1;", undo2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void t14_decodeWriteUpdateDeleteRowsV1FormatAndControllerBase64Endpoint() {
        int[] types = {MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONG, MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR};
        int[] meta = {0, 100};
        byte[] tm = buildTableMapEvent(9L, "crm", "leads", types, meta, new byte[]{0x02}, null, null, false, 100);
        byte[] rowV1 = encodeTwoColRow(42, "VIP_LEAD");
        byte[] writeV1 = buildRowsEventV1(MysqlBinaryLogPacketDecoder.EVENT_WRITE_ROWS_V1, 9L, 2, rowV1, null, 180);
        byte[] delV1 = buildRowsEventV1(MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V1, 9L, 2, rowV1, null, 250);

        String base64 = Base64.getEncoder().encodeToString(concat(tm, writeV1, delV1));

        EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                mock(DbInstanceService.class), mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);
        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        when(guard.requireAuthenticatedUser()).thenReturn(dba);

        EnterprisePowerOpsController ctrl = new EnterprisePowerOpsController(svc, guard);
        Result<Map<String, Object>> resp = ctrl.decodeRowBinlog(
                EnterprisePowerOpsService.RowBinlogDecodeRequest.builder()
                        .dbName("crm").tableName("leads")
                        .binlogBase64(base64)
                        .columnNames(List.of("id", "tag"))
                        .primaryKeyColumns(List.of("id"))
                        .build());

        assertEquals("00000", resp.getCode());
        Map<String, Object> data = resp.getData();
        assertEquals("BINARY_ROW_BASE64", data.get("mode"));
        assertEquals(Boolean.TRUE, data.get("binaryProtocolUsed"));
        List<Map<String, Object>> diffs = (List<Map<String, Object>>) data.get("diffs");
        assertEquals(2, diffs.size());
        assertEquals("INSERT INTO `crm`.`leads` (`id`, `tag`) VALUES (42, 'VIP_LEAD');", diffs.get(0).get("undoSql"));
        assertEquals("DELETE FROM `crm`.`leads` WHERE `id` = 42 LIMIT 1;", diffs.get(1).get("undoSql"));
    }

    @Test
    void t15_decodeNewDecimalEdgeCasesPositiveNegativeZeroAndLargePrecision() {
        int[] types = {
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_NEWDECIMAL,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_NEWDECIMAL,
                MysqlBinaryLogPacketDecoder.MYSQL_TYPE_NEWDECIMAL
        };
        int[] meta = {(10 << 8) | 2, (10 << 8) | 2, (18 << 8) | 6};

        ByteArrayOutputStream row = new ByteArrayOutputStream();
        row.write(0x00); // null bitmap: none null
        row.writeBytes(encodeDecimal10_2(new BigDecimal("0.00")));
        row.writeBytes(encodeDecimal10_2(new BigDecimal("-987654.32")));
        row.writeBytes(encodeDecimal18_6(new BigDecimal("123456789012.345678")));

        byte[] tm = buildTableMapEvent(77L, "fin", "amounts", types, meta, new byte[]{0}, List.of("z", "neg", "big"), null, false, 100);
        byte[] wr = buildRowsEventV2(MysqlBinaryLogPacketDecoder.EVENT_WRITE_ROWS_V2, 77L, 3, List.of(row.toByteArray()), false, 200);
        MysqlBinaryLogPacketDecoder.BinlogDecodeResult res = MysqlBinaryLogPacketDecoder.decodeBinlogBytes(concat(tm, wr));

        assertEquals(1, res.rowChanges().size());
        Map<String, Object> r = res.rowChanges().get(0).afterRow();
        assertEquals(new BigDecimal("0.00"), r.get("z"));
        assertEquals(new BigDecimal("-987654.32"), r.get("neg"));
        assertEquals(new BigDecimal("123456789012.345678"), r.get("big"));
    }

    @Test
    void t16_streamBinlogDumpPacketsRealTcpLoopbackMysqlNativePassword() throws Exception {
        byte[] fde = buildFormatDescriptionEvent("8.0.36", true, 120);
        int[] types = {MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONG, MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR};
        int[] meta = {0, 128};
        byte[] tm = buildTableMapEvent(88L, "shop", "orders", types, meta, new byte[]{0}, List.of("id", "status"), null, true, 200);
        byte[] before = encodeTwoColRow(5001, "PAID");
        byte[] after = encodeTwoColRow(5001, "CANCELLED");
        byte[] upd = buildUpdateRowsEventV2(88L, 2, before, after, true, 320);

        AtomicReference<String> receivedFile = new AtomicReference<>();
        AtomicReference<Long> receivedPos = new AtomicReference<>();
        AtomicBoolean authVerified = new AtomicBoolean(false);

        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = startFakeMysqlBinlogServer(server, "mysql_native_password", "s3cr3t",
                    List.of(fde, tm, upd), authVerified, receivedFile, receivedPos, false);

            MysqlBinaryLogPacketDecoder.BinlogDecodeResult decoded =
                    MysqlBinaryLogPacketDecoder.streamBinlogDumpPackets(
                            "127.0.0.1", port, "repl_user", "s3cr3t",
                            "mysql-bin.000042", 4L, 100, 4000);
            t.join(3000);

            assertTrue(authVerified.get(), "mysql_native_password SHA-1 scramble must match spec");
            assertEquals("mysql-bin.000042", receivedFile.get());
            assertEquals(4L, receivedPos.get());
            assertEquals("8.0.36", decoded.serverVersion());
            assertTrue(decoded.checksumEnabled());
            assertEquals(1, decoded.rowChanges().size());
            assertEquals("PAID", decoded.rowChanges().get(0).beforeRow().get("status"));
            assertEquals("CANCELLED", decoded.rowChanges().get(0).afterRow().get("status"));
        }
    }

    @Test
    void t17_streamBinlogDumpPacketsRealTcpLoopbackCachingSha2FastAuth() throws Exception {
        byte[] fde = buildFormatDescriptionEvent("8.0.40", true, 120);
        int[] types = {MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONG, MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR};
        int[] meta = {0, 128};
        byte[] tm = buildTableMapEvent(99L, "shop", "users", types, meta, new byte[]{0}, List.of("id", "name"), null, true, 200);
        byte[] del1 = buildRowsEventV2(MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V2, 99L, 2, List.of(encodeTwoColRow(1, "Alice")), true, 280);
        byte[] del2 = buildRowsEventV2(MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V2, 99L, 2, List.of(encodeTwoColRow(2, "Bob")), true, 360);

        AtomicBoolean authVerified = new AtomicBoolean(false);
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = startFakeMysqlBinlogServer(server, "caching_sha2_password", "pacer80pwd",
                    List.of(fde, tm, del1, del2), authVerified, new AtomicReference<>(), new AtomicReference<>(), false);

            // 验证 maxEvents=3 截断（FDE + TM + del1，不含 del2）
            MysqlBinaryLogPacketDecoder.BinlogDecodeResult decoded =
                    MysqlBinaryLogPacketDecoder.streamBinlogDumpPackets(
                            "127.0.0.1", port, "repl8", "pacer80pwd",
                            "binlog.000009", 4L, 3, 4000);
            t.join(3000);

            assertTrue(authVerified.get(), "caching_sha2_password SHA-256 fast-auth scramble must match spec");
            assertEquals(3, decoded.events().size());
            assertEquals(1, decoded.rowChanges().size());
            assertEquals("Alice", decoded.rowChanges().get(0).beforeRow().get("name"));
        }
    }

    @Test
    void t18_extractMysqlLiveBinlogAutoUpgradesToBinaryDumpWhenShowBinlogHitsRowFormat() throws Exception {
        byte[] fde = buildFormatDescriptionEvent("8.0.36", true, 120);
        int[] types = {MysqlBinaryLogPacketDecoder.MYSQL_TYPE_LONG, MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR};
        int[] meta = {0, 128};
        byte[] tm = buildTableMapEvent(108L, "shop", "orders", types, meta, new byte[]{0}, null, null, true, 200);
        byte[] upd = buildUpdateRowsEventV2(108L, 2, encodeTwoColRow(7001, "PAID"), encodeTwoColRow(7001, "REFUNDED"), true, 320);

        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread serverThread = startFakeMysqlBinlogServer(server, "mysql_native_password", "pwd",
                    List.of(fde, tm, upd), new AtomicBoolean(), new AtomicReference<>(), new AtomicReference<>(), false);

            DbInstanceService instSvc = mock(DbInstanceService.class);
            TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
            SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
            DbInstance inst = DbInstance.builder()
                    .id(10L).tenantId("1").name("mysql-row-prod").dbType("mysql")
                    .host("127.0.0.1").port(port)
                    .jdbcUrl("jdbc:mysql://127.0.0.1:" + port + "/shop")
                    .username("repl").databaseName("shop").build();
            when(instSvc.requireInstanceAccess(10L, dba)).thenReturn(inst);
            when(instSvc.resolvePassword(inst)).thenReturn("pwd");

            Connection conn = mock(Connection.class);
            Statement st = mock(Statement.class);
            when(conn.createStatement()).thenReturn(st);

            ResultSet rsMaster = mockResultSet(List.of("File", "Position"), List.of(orderedRow("File", "mysql-bin.000018", "Position", 512L)));
            ResultSet rsLogs = mockResultSet(List.of("Log_name", "File_size"), List.of(orderedRow("Log_name", "mysql-bin.000018", "File_size", 4096L)));
            // 模拟真实 MySQL binlog_format=ROW 下 SHOW BINLOG EVENTS 仅返回元数据不含 ### 行文本！
            ResultSet rsEvents = mockResultSet(List.of("Log_name", "Pos", "Event_type", "Server_id", "End_log_pos", "Info"), List.of(
                    orderedRow("Log_name", "mysql-bin.000018", "Pos", 120L, "Event_type", "Table_map", "Server_id", 1L, "End_log_pos", 200L, "Info", "table_id: 108 (shop.orders)"),
                    orderedRow("Log_name", "mysql-bin.000018", "Pos", 200L, "Event_type", "Update_rows", "Server_id", 1L, "End_log_pos", 320L, "Info", "table_id: 108 flags: STMT_END_F")
            ));
            when(st.executeQuery("SHOW MASTER STATUS")).thenReturn(rsMaster);
            when(st.executeQuery("SHOW BINARY LOGS")).thenReturn(rsLogs);
            when(st.executeQuery(startsWith("SHOW BINLOG EVENTS"))).thenReturn(rsEvents);

            PreparedStatement psCols = mock(PreparedStatement.class);
            ResultSet rsCols = mockResultSet(List.of("COLUMN_NAME", "COLUMN_KEY"), List.of(
                    orderedRow("COLUMN_NAME", "id", "COLUMN_KEY", "PRI"),
                    orderedRow("COLUMN_NAME", "status", "COLUMN_KEY", "")));
            when(conn.prepareStatement(contains("information_schema.COLUMNS"))).thenReturn(psCols);
            when(psCols.executeQuery()).thenReturn(rsCols);
            when(dsMgr.getConnection(eq(inst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

            EnterprisePowerOpsService svc = new EnterprisePowerOpsService(
                    instSvc, mock(DbInstanceMapper.class), dsMgr,
                    mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                    mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);

            Map<String, Object> res = svc.extractLiveFlashback(dba, EnterprisePowerOpsService.LiveFlashbackExtractRequest.builder()
                    .instanceId(10L).dbName("shop").tableName("orders").binaryDumpTimeoutMs(4000).build());
            serverThread.join(3000);

            assertEquals("LIVE_MYSQL_BINLOG_BINARY", res.get("mode"));
            assertEquals("LIVE_BINARY_ROW_DECODED", res.get("probeStatus"));
            assertEquals(Boolean.TRUE, res.get("binaryProtocolUsed"));
            String undo = String.valueOf(res.get("undoScript"));
            assertTrue(undo.contains("UPDATE `shop`.`orders` SET `status` = 'PAID' WHERE `id` = 7001 LIMIT 1;"), undo);
        }
    }

    @Test
    void t19_streamBinlogDumpRejectsAuthErrorAndEnforcesBoundedTimeout() throws Exception {
        // 1. 认证失败（ERR_Packet 0xFF）应立即返回明确异常
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = startFakeMysqlBinlogServer(server, "mysql_native_password", "real-pass",
                    Collections.emptyList(), new AtomicBoolean(), new AtomicReference<>(), new AtomicReference<>(), false);
            BusinessException ex = assertThrows(BusinessException.class, () ->
                    MysqlBinaryLogPacketDecoder.streamBinlogDumpPackets(
                            "127.0.0.1", port, "repl", "wrong-pass", "mysql-bin.000001", 4L, 10, 2000));
            t.join(2000);
            assertTrue(ex.getMessage().contains("Access denied"), ex.getMessage());
        }

        // 2. 服务端挂起不发 EOF 时必须在 timeoutMs 有界返回并关闭 socket
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            CountDownLatch releaseServer = new CountDownLatch(1);
            Thread t = startFakeMysqlBinlogServer(server, "mysql_native_password", "pwd",
                    Collections.emptyList(), new AtomicBoolean(), new AtomicReference<>(), new AtomicReference<>(), true);
            long start = System.currentTimeMillis();
            MysqlBinaryLogPacketDecoder.BinlogDecodeResult res =
                    MysqlBinaryLogPacketDecoder.streamBinlogDumpPackets(
                            "127.0.0.1", port, "repl", "pwd", "mysql-bin.000001", 4L, 10, 600);
            long elapsed = System.currentTimeMillis() - start;
            releaseServer.countDown();
            t.join(2000);
            assertTrue(elapsed < 3500, "Must respect bounded timeout, took " + elapsed + "ms");
            assertTrue(res.events().isEmpty());
        }
    }

    // =========================================================================
    // 4. Modularized StorageBloatAdvisorService & Delegation
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void t20_storageBloatAdvisorDirectMysqlAndPostgresLiveProbeAndTreemap() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TargetDataSourceManager dsMgr = mock(TargetDataSourceManager.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();
        DbInstance mysqlInst = DbInstance.builder()
                .id(31L).tenantId("1").name("shop-mysql").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.0.0.31:3306/shop").username("ro").databaseName("shop").build();
        when(instSvc.requireInstanceAccess(31L, dba)).thenReturn(mysqlInst);
        when(instSvc.resolvePassword(mysqlInst)).thenReturn("pwd");

        Connection conn = mock(Connection.class);
        PreparedStatement psTables = mock(PreparedStatement.class);
        ResultSet rsTables = mockResultSet(
                List.of("TABLE_SCHEMA", "TABLE_NAME", "ENGINE", "TABLE_ROWS", "DATA_LENGTH", "INDEX_LENGTH", "DATA_FREE", "CREATE_TIME"),
                List.of(orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "ENGINE", "InnoDB",
                        "TABLE_ROWS", 500_000L, "DATA_LENGTH", 400L * 1024 * 1024, "INDEX_LENGTH", 100L * 1024 * 1024,
                        "DATA_FREE", 250L * 1024 * 1024, "CREATE_TIME", new java.sql.Timestamp(System.currentTimeMillis() - 60L * 86400_000L))));
        when(psTables.executeQuery()).thenReturn(rsTables);

        PreparedStatement psStats = mock(PreparedStatement.class);
        ResultSet rsStats = mockResultSet(
                List.of("TABLE_SCHEMA", "TABLE_NAME", "INDEX_NAME", "NON_UNIQUE", "COLUMN_NAME"),
                List.of(
                        orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "PRIMARY", "NON_UNIQUE", 0, "COLUMN_NAME", "id"),
                        orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_uid", "NON_UNIQUE", 1, "COLUMN_NAME", "user_id"),
                        orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_uid_ts", "NON_UNIQUE", 1, "COLUMN_NAME", "user_id"),
                        orderedRow("TABLE_SCHEMA", "shop", "TABLE_NAME", "orders", "INDEX_NAME", "idx_uid_ts", "NON_UNIQUE", 1, "COLUMN_NAME", "created_at")
                ));
        when(psStats.executeQuery()).thenReturn(rsStats);

        PreparedStatement psUsage = mock(PreparedStatement.class);
        ResultSet rsUsage = mockResultSet(
                List.of("OBJECT_SCHEMA", "OBJECT_NAME", "INDEX_NAME", "COUNT_STAR", "COUNT_READ", "COUNT_WRITE"),
                List.of(orderedRow("OBJECT_SCHEMA", "shop", "OBJECT_NAME", "orders", "INDEX_NAME", "idx_unused", "COUNT_STAR", 0L, "COUNT_READ", 0L, "COUNT_WRITE", 900L)));
        when(psUsage.executeQuery()).thenReturn(rsUsage);

        when(conn.prepareStatement(contains("information_schema.TABLES"))).thenReturn(psTables);
        when(conn.prepareStatement(contains("information_schema.STATISTICS"))).thenReturn(psStats);
        when(conn.prepareStatement(contains("performance_schema.table_io_waits_summary_by_index_usage"))).thenReturn(psUsage);
        when(dsMgr.getConnection(eq(mysqlInst), anyString(), anyString(), anyString(), anyInt())).thenReturn(conn);

        StorageBloatAdvisorService advisor = new StorageBloatAdvisorService(instSvc, dsMgr, null);
        Map<String, Object> report = advisor.analyzeStorageBloat(dba, 31L, "shop");

        assertEquals("LIVE_PROBED", report.get("probeStatus"));
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        assertEquals(1, summary.get("bloatedTableCount"));
        assertEquals(1, summary.get("unusedIndexCount"));
        assertEquals(1, summary.get("redundantIndexCount"));
        List<Map<String, Object>> redundant = (List<Map<String, Object>>) report.get("redundantIndexes");
        assertEquals("idx_uid", redundant.get(0).get("indexName"));
        assertEquals("idx_uid_ts", redundant.get(0).get("coveredByIndex"));
    }

    @Test
    void t21_enterprisePowerOpsDelegatesStorageBloatAndSlimTicketToInjectedAdvisor() {
        StorageBloatAdvisorService mockAdvisor = mock(StorageBloatAdvisorService.class);
        HaClusterCoordinatorService ha = new HaClusterCoordinatorService(null, "ha-node-verify");
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba").role("DBA").build();

        Map<String, Object> expectedReport = Map.of("probeStatus", "DELEGATED_OK");
        Map<String, Object> expectedTicket = Map.of("created", true, "ticketId", "8801");
        EnterprisePowerOpsService.StorageSlimTicketRequest slimReq =
                EnterprisePowerOpsService.StorageSlimTicketRequest.builder().instanceId(9L).build();
        when(mockAdvisor.analyzeStorageBloat(dba, 9L, "shop")).thenReturn(expectedReport);
        when(mockAdvisor.createStorageSlimTicket(dba, slimReq)).thenReturn(expectedTicket);

        EnterprisePowerOpsService powerOps = new EnterprisePowerOpsService(
                mock(DbInstanceService.class), mock(DbInstanceMapper.class), mock(TargetDataSourceManager.class),
                mock(PartitionLifecyclePolicyMapper.class), mock(SensitiveScanFindingMapper.class),
                mock(DataMaskingRuleMapper.class), null, new MaskingEngine(), null, null);
        powerOps.setStorageBloatAdvisorService(mockAdvisor);
        powerOps.setHaClusterCoordinatorService(ha);

        assertSame(expectedReport, powerOps.analyzeStorageBloat(dba, 9L, "shop"));
        assertSame(expectedTicket, powerOps.createStorageSlimTicket(dba, slimReq));
        verify(mockAdvisor).analyzeStorageBloat(dba, 9L, "shop");
        verify(mockAdvisor).createStorageSlimTicket(dba, slimReq);

        PrivilegeGuard guard = mock(PrivilegeGuard.class);
        EnterprisePowerOpsController ctrl = new EnterprisePowerOpsController(powerOps, guard);
        Result<Map<String, Object>> haStatus = ctrl.getHaClusterStatus();
        assertEquals("00000", haStatus.getCode());
        assertEquals("ha-node-verify", haStatus.getData().get("nodeId"));
    }

    @Test
    void t22_storageBloatAdvisorStandaloneTicketSubmissionAndPrimaryGuard() throws Exception {
        DbInstanceService instSvc = mock(DbInstanceService.class);
        TicketService ticketSvc = mock(TicketService.class);
        SysUser dba = SysUser.builder().id(1L).tenantId("1").username("dba_wang").role("DBA").build();
        DbInstance mysqlInst = DbInstance.builder()
                .id(44L).tenantId("1").name("prod-core").dbType("mysql")
                .jdbcUrl("jdbc:mysql://10.0.0.44:3306/shop").username("dba").databaseName("shop").build();
        when(instSvc.requireInstanceAccess(44L, dba)).thenReturn(mysqlInst);

        SqlTicket ticket = new SqlTicket();
        ticket.setId(9527L);
        ticket.setStatus("AUDITING");
        when(ticketSvc.submitTicket(eq("dba_wang"), eq(44L), eq("shop"), eq("DDL_CHANGE"),
                anyString(), contains("DROP INDEX `idx_stale`"), isNull(), eq(2), isNull(), isNull()))
                .thenReturn(ticket);

        StorageBloatAdvisorService advisor = new StorageBloatAdvisorService(instSvc, mock(TargetDataSourceManager.class), ticketSvc);
        Map<String, Object> res = advisor.createStorageSlimTicket(dba,
                EnterprisePowerOpsService.StorageSlimTicketRequest.builder()
                        .instanceId(44L).dbName("shop").autoSubmit(true)
                        .targets(List.of(
                                EnterprisePowerOpsService.StorageSlimTarget.builder().tableName("orders").indexName("idx_stale").action("DROP_INDEX").build(),
                                EnterprisePowerOpsService.StorageSlimTarget.builder().tableName("orders").action("OPTIMIZE_TABLE").build()
                        ))
                        .build());

        assertEquals(Boolean.TRUE, res.get("created"));
        assertEquals("9527", res.get("ticketId"));
        assertTrue(String.valueOf(res.get("sqlScript")).contains("OPTIMIZE TABLE `shop`.`orders`;"));
    }

    // =========================================================================
    // Test Helpers — Authentic MySQL Binary Binlog v4 Frame & Wire Builders
    // =========================================================================

    private static SseEmitter capturingEmitter(List<String> sink) {
        return new SseEmitter(60_000L) {
            @Override
            public void send(SseEventBuilder builder) {
                StringBuilder sb = new StringBuilder();
                for (org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType part : builder.build()) {
                    sb.append(part.getData());
                }
                sink.add(sb.toString());
            }
        };
    }

    private static byte[] buildFormatDescriptionEvent(String serverVersion, boolean withCrc32, long nextPos) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU16LE(body, 4); // binlog_version = 4
        byte[] verBytes = new byte[50];
        byte[] src = serverVersion.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(src, 0, verBytes, 0, Math.min(src.length, 50));
        body.writeBytes(verBytes);
        writeU32LE(body, 1780000000L); // create_timestamp
        body.write(19); // header_length
        byte[] postLens = new byte[38];
        postLens[MysqlBinaryLogPacketDecoder.EVENT_QUERY - 1] = 13;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_TABLE_MAP - 1] = 8;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_WRITE_ROWS_V1 - 1] = 8;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_UPDATE_ROWS_V1 - 1] = 8;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V1 - 1] = 8;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_WRITE_ROWS_V2 - 1] = 10;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_UPDATE_ROWS_V2 - 1] = 10;
        postLens[MysqlBinaryLogPacketDecoder.EVENT_DELETE_ROWS_V2 - 1] = 10;
        body.writeBytes(postLens);
        if (withCrc32) {
            body.write(1); // BINLOG_CHECKSUM_ALG_CRC32
        }
        return wrapBinlogFrame(MysqlBinaryLogPacketDecoder.EVENT_FORMAT_DESCRIPTION, 1780000000L, 1L, nextPos, body.toByteArray(), withCrc32);
    }

    private static byte[] buildQueryEvent(String schema, String sql, boolean withCrc32, long serverId, long nextPos) {
        byte[] schemaBytes = schema.getBytes(StandardCharsets.UTF_8);
        byte[] sqlBytes = sql.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU32LE(body, 10L); // thread_id
        writeU32LE(body, 0L);  // exec_time
        body.write(schemaBytes.length);
        writeU16LE(body, 0);   // error_code
        writeU16LE(body, 0);   // status_vars_len
        body.writeBytes(schemaBytes);
        body.write(0);
        body.writeBytes(sqlBytes);
        return wrapBinlogFrame(MysqlBinaryLogPacketDecoder.EVENT_QUERY, 1780000001L, serverId, nextPos, body.toByteArray(), withCrc32);
    }

    private static byte[] buildTableMapEvent(long tableId, String schema, String table,
                                             int[] colTypes, int[] colMeta, byte[] nullBitmap,
                                             List<String> optionalColNames, boolean[] unsignedFlags,
                                             boolean withCrc32, long nextPos) {
        byte[] schemaBytes = schema.getBytes(StandardCharsets.UTF_8);
        byte[] tableBytes = table.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU48LE(body, tableId);
        writeU16LE(body, 1); // flags
        body.write(schemaBytes.length);
        body.writeBytes(schemaBytes);
        body.write(0);
        body.write(tableBytes.length);
        body.writeBytes(tableBytes);
        body.write(0);
        body.write(colTypes.length);
        for (int t : colTypes) {
            body.write(t & 0xFF);
        }

        ByteArrayOutputStream metaBuf = new ByteArrayOutputStream();
        for (int i = 0; i < colTypes.length; i++) {
            int t = colTypes[i];
            int m = colMeta[i];
            switch (t) {
                case MysqlBinaryLogPacketDecoder.MYSQL_TYPE_FLOAT,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_DOUBLE,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_BLOB,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_TIMESTAMP2,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_DATETIME2 -> metaBuf.write(m & 0xFF);
                case MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VARCHAR,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_VAR_STRING -> writeU16LE(metaBuf, m);
                case MysqlBinaryLogPacketDecoder.MYSQL_TYPE_NEWDECIMAL,
                     MysqlBinaryLogPacketDecoder.MYSQL_TYPE_STRING -> {
                    metaBuf.write((m >> 8) & 0xFF);
                    metaBuf.write(m & 0xFF);
                }
                default -> {
                }
            }
        }
        byte[] metaBytes = metaBuf.toByteArray();
        body.write(metaBytes.length);
        body.writeBytes(metaBytes);
        body.writeBytes(nullBitmap);

        // Optional MySQL 8 COLUMN_NAME metadata (type = 11)
        if (optionalColNames != null && !optionalColNames.isEmpty()) {
            ByteArrayOutputStream namesPayload = new ByteArrayOutputStream();
            for (String n : optionalColNames) {
                byte[] nb = n.getBytes(StandardCharsets.UTF_8);
                namesPayload.write(nb.length);
                namesPayload.writeBytes(nb);
            }
            byte[] np = namesPayload.toByteArray();
            body.write(11); // OPTIONAL_META_COLUMN_NAME
            writePackedInt(body, np.length);
            body.writeBytes(np);
        }
        return wrapBinlogFrame(MysqlBinaryLogPacketDecoder.EVENT_TABLE_MAP, 1780000002L, 1L, nextPos, body.toByteArray(), withCrc32);
    }

    private static byte[] buildRowsEventV2(int eventType, long tableId, int colCount, List<byte[]> rowImages,
                                           boolean withCrc32, long nextPos) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU48LE(body, tableId);
        writeU16LE(body, 1); // STMT_END_F
        writeU16LE(body, 2); // extra_data_len = 2 (no extra headers)
        body.write(colCount);
        body.writeBytes(allOnesBitmap(colCount));
        for (byte[] r : rowImages) {
            body.writeBytes(r);
        }
        return wrapBinlogFrame(eventType, 1780000003L, 1L, nextPos, body.toByteArray(), withCrc32);
    }

    private static byte[] buildUpdateRowsEventV2(long tableId, int colCount, byte[] beforeImg, byte[] afterImg,
                                                 boolean withCrc32, long nextPos) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU48LE(body, tableId);
        writeU16LE(body, 1);
        writeU16LE(body, 2);
        body.write(colCount);
        body.writeBytes(allOnesBitmap(colCount)); // cols present before
        body.writeBytes(allOnesBitmap(colCount)); // cols present after
        body.writeBytes(beforeImg);
        body.writeBytes(afterImg);
        return wrapBinlogFrame(MysqlBinaryLogPacketDecoder.EVENT_UPDATE_ROWS_V2, 1780000004L, 1L, nextPos, body.toByteArray(), withCrc32);
    }

    private static byte[] buildRowsEventV1(int eventType, long tableId, int colCount, byte[] img1, byte[] img2, long nextPos) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeU48LE(body, tableId);
        writeU16LE(body, 1);
        body.write(colCount);
        body.writeBytes(allOnesBitmap(colCount));
        if (img2 != null) {
            body.writeBytes(allOnesBitmap(colCount));
        }
        body.writeBytes(img1);
        if (img2 != null) {
            body.writeBytes(img2);
        }
        return wrapBinlogFrame(eventType, 1780000005L, 1L, nextPos, body.toByteArray(), false);
    }

    private static byte[] wrapBinlogFrame(int eventType, long ts, long serverId, long nextPos, byte[] body, boolean withCrc32) {
        int totalLen = 19 + body.length + (withCrc32 ? 4 : 0);
        ByteArrayOutputStream frame = new ByteArrayOutputStream(totalLen);
        writeU32LE(frame, ts);
        frame.write(eventType & 0xFF);
        writeU32LE(frame, serverId);
        writeU32LE(frame, totalLen);
        writeU32LE(frame, nextPos);
        writeU16LE(frame, 0);
        frame.writeBytes(body);
        if (withCrc32) {
            byte[] partial = frame.toByteArray();
            CRC32 crc = new CRC32();
            crc.update(partial);
            writeU32LE(frame, crc.getValue() & 0xFFFFFFFFL);
        }
        return frame.toByteArray();
    }

    private static byte[] encodeTwoColRow(int id, String text) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x00); // null bitmap
        writeU32LE(out, id);
        byte[] tb = text.getBytes(StandardCharsets.UTF_8);
        out.write(tb.length & 0xFF); // meta=128 < 256 -> 1-byte len
        out.writeBytes(tb);
        return out.toByteArray();
    }

    private static byte[] encodeFullTestRow(byte tinyV, short shortV, int int24V, int longV, long bigintV,
                                            float floatV, double doubleV, String varcharV, String varstrV, String charV,
                                            byte[] dec10_2, byte[] dt2Fsp3, long ts2Epoch, byte[] dateBytes,
                                            byte[] blobBytes, String textV, boolean varcharIsNull) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // 16 columns -> 2-byte null bitmap; bit 7 is in byte 0 (0x80)
        out.write(varcharIsNull ? 0x80 : 0x00);
        out.write(0x00);

        out.write(tinyV);
        writeU16LE(out, shortV & 0xFFFF);
        out.write(int24V & 0xFF);
        out.write((int24V >>> 8) & 0xFF);
        out.write((int24V >>> 16) & 0xFF);
        writeU32LE(out, longV);
        out.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bigintV).array());
        writeU32LE(out, Float.floatToRawIntBits(floatV));
        out.writeBytes(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(Double.doubleToRawLongBits(doubleV)).array());

        if (!varcharIsNull) {
            byte[] vb = varcharV.getBytes(StandardCharsets.UTF_8);
            writeU16LE(out, vb.length); // meta=300 >= 256 -> 2-byte length
            out.writeBytes(vb);
        }
        byte[] vsb = varstrV.getBytes(StandardCharsets.UTF_8);
        out.write(vsb.length & 0xFF);
        out.writeBytes(vsb);

        byte[] cb = charV.getBytes(StandardCharsets.UTF_8);
        out.write(cb.length & 0xFF);
        out.writeBytes(cb);

        out.writeBytes(dec10_2);
        out.writeBytes(dt2Fsp3);
        writeU32BE(out, ts2Epoch);
        out.writeBytes(dateBytes);

        writeU16LE(out, blobBytes.length);
        out.writeBytes(blobBytes);

        byte[] tb = textV.getBytes(StandardCharsets.UTF_8);
        writeU16LE(out, tb.length);
        out.writeBytes(tb);
        return out.toByteArray();
    }

    private static byte[] encodeDecimal10_2(BigDecimal bd) {
        boolean neg = bd.signum() < 0;
        BigDecimal abs = bd.abs().setScale(2);
        long unscaled = abs.movePointRight(2).longValueExact();
        int intPart = (int) (unscaled / 100L);
        int fracPart = (int) (unscaled % 100L);
        byte[] raw = new byte[]{
                (byte) ((intPart >>> 24) & 0xFF),
                (byte) ((intPart >>> 16) & 0xFF),
                (byte) ((intPart >>> 8) & 0xFF),
                (byte) (intPart & 0xFF),
                (byte) (fracPart & 0xFF)
        };
        if (neg) {
            for (int i = 0; i < raw.length; i++) raw[i] ^= (byte) 0xFF;
        }
        raw[0] ^= (byte) 0x80;
        return raw;
    }

    private static byte[] encodeDecimal18_6(BigDecimal bd) {
        // intg=12 -> intg0=1 (4B), intg0x=3 (2B); scale=6 -> frac0=0, frac0x=6 (3B)
        boolean neg = bd.signum() < 0;
        BigDecimal abs = bd.abs().setScale(6);
        long intWhole = abs.longValue();
        int hi3 = (int) (intWhole / 1_000_000_000L);
        int lo9 = (int) (intWhole % 1_000_000_000L);
        int frac6 = abs.remainder(BigDecimal.ONE).movePointRight(6).intValueExact();
        byte[] raw = new byte[]{
                (byte) ((hi3 >>> 8) & 0xFF), (byte) (hi3 & 0xFF),
                (byte) ((lo9 >>> 24) & 0xFF), (byte) ((lo9 >>> 16) & 0xFF), (byte) ((lo9 >>> 8) & 0xFF), (byte) (lo9 & 0xFF),
                (byte) ((frac6 >>> 16) & 0xFF), (byte) ((frac6 >>> 8) & 0xFF), (byte) (frac6 & 0xFF)
        };
        if (neg) {
            for (int i = 0; i < raw.length; i++) raw[i] ^= (byte) 0xFF;
        }
        raw[0] ^= (byte) 0x80;
        return raw;
    }

    private static byte[] encodeDatetime2Fsp3(int y, int mo, int d, int h, int mi, int s, int millis) {
        long ym = y * 13L + mo;
        long ymd = (ym << 5) | d;
        long hms = ((long) h << 12) | ((long) mi << 6) | s;
        long packed = ((ymd << 17) | hms) + 0x8000000000L;
        int frac = millis * 10; // fsp=3 -> 2 bytes = usec/100
        return new byte[]{
                (byte) ((packed >>> 32) & 0xFF),
                (byte) ((packed >>> 24) & 0xFF),
                (byte) ((packed >>> 16) & 0xFF),
                (byte) ((packed >>> 8) & 0xFF),
                (byte) (packed & 0xFF),
                (byte) ((frac >>> 8) & 0xFF),
                (byte) (frac & 0xFF)
        };
    }

    private static byte[] encodeDate(int y, int mo, int d) {
        int val = (y << 9) | (mo << 5) | d;
        return new byte[]{(byte) (val & 0xFF), (byte) ((val >>> 8) & 0xFF), (byte) ((val >>> 16) & 0xFF)};
    }

    private static Thread startFakeMysqlBinlogServer(ServerSocket server,
                                                     String pluginName,
                                                     String expectedPassword,
                                                     List<byte[]> eventFrames,
                                                     AtomicBoolean authVerified,
                                                     AtomicReference<String> dumpFileOut,
                                                     AtomicReference<Long> dumpPosOut,
                                                     boolean stallAfterDump) {
        Thread thread = new Thread(() -> {
            byte[] scramble = "0123456789abcdefghij".getBytes(StandardCharsets.US_ASCII);
            try (Socket client = server.accept();
                 BufferedInputStream in = new BufferedInputStream(client.getInputStream());
                 BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream())) {
                client.setSoTimeout(3000);
                // 1. Send MySQL v10 Initial Handshake Greeting (seq 0)
                ByteArrayOutputStream greeting = new ByteArrayOutputStream();
                greeting.write(10); // protocol v10
                greeting.writeBytes("8.0.36-pacer-test".getBytes(StandardCharsets.UTF_8));
                greeting.write(0);
                writeU32LE(greeting, 1001L); // conn id
                greeting.writeBytes(Arrays.copyOfRange(scramble, 0, 8));
                greeting.write(0);
                int caps = 0x00008205 | 0x00080000; // PROTOCOL_41 | SECURE_CONN | PLUGIN_AUTH
                writeU16LE(greeting, caps & 0xFFFF);
                greeting.write(45); // utf8mb4
                writeU16LE(greeting, 2); // SERVER_STATUS_AUTOCOMMIT
                writeU16LE(greeting, (caps >>> 16) & 0xFFFF);
                greeting.write(21); // auth plugin data len
                greeting.writeBytes(new byte[10]);
                greeting.writeBytes(Arrays.copyOfRange(scramble, 8, 20));
                greeting.write(0);
                greeting.writeBytes(pluginName.getBytes(StandardCharsets.UTF_8));
                greeting.write(0);
                sendWirePacket(out, 0, greeting.toByteArray());

                // 2. Read client HandshakeResponse41 (seq 1)
                byte[] resp = readWirePacket(in);
                int pos = 4 + 4 + 1 + 23;
                while (pos < resp.length && resp[pos] != 0) pos++;
                pos++; // skip username NUL
                int authLen = resp[pos++] & 0xFF;
                byte[] clientAuth = Arrays.copyOfRange(resp, pos, pos + authLen);
                byte[] expectedAuth = expectedScramble(pluginName, expectedPassword, scramble);
                if (!Arrays.equals(clientAuth, expectedAuth)) {
                    ByteArrayOutputStream err = new ByteArrayOutputStream();
                    err.write(0xFF);
                    writeU16LE(err, 1045);
                    err.writeBytes("#28000Access denied for user".getBytes(StandardCharsets.UTF_8));
                    sendWirePacket(out, 2, err.toByteArray());
                    return;
                }
                authVerified.set(true);

                if ("caching_sha2_password".equals(pluginName)) {
                    sendWirePacket(out, 2, new byte[]{0x01, 0x03}); // FAST_AUTH_SUCCESS
                    sendWirePacket(out, 3, new byte[]{0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00}); // OK
                } else {
                    sendWirePacket(out, 2, new byte[]{0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00}); // OK
                }

                // 3. Handle optional COM_QUERY checksum negotiation + COM_BINLOG_DUMP (0x12)
                for (int round = 0; round < 3; round++) {
                    byte[] cmd = readWirePacket(in);
                    int op = cmd[0] & 0xFF;
                    if (op == 0x03) { // COM_QUERY
                        sendWirePacket(out, 1, new byte[]{0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00});
                        continue;
                    }
                    if (op == 0x12) { // COM_BINLOG_DUMP
                        long binPos = ((long) (cmd[1] & 0xFF)) | (((long) (cmd[2] & 0xFF)) << 8)
                                | (((long) (cmd[3] & 0xFF)) << 16) | (((long) (cmd[4] & 0xFF)) << 24);
                        String binFile = new String(cmd, 11, cmd.length - 11, StandardCharsets.UTF_8);
                        dumpPosOut.set(binPos);
                        dumpFileOut.set(binFile);
                        if (stallAfterDump) {
                            Thread.sleep(1500);
                            return;
                        }
                        int seq = 1;
                        for (byte[] frame : eventFrames) {
                            byte[] wrapped = new byte[1 + frame.length];
                            wrapped[0] = 0x00;
                            System.arraycopy(frame, 0, wrapped, 1, frame.length);
                            sendWirePacket(out, seq++, wrapped);
                        }
                        sendWirePacket(out, seq, new byte[]{(byte) 0xFE, 0x00, 0x00, 0x02, 0x00}); // EOF
                        return;
                    }
                }
            } catch (Exception ignored) {
            }
        });
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static byte[] expectedScramble(String plugin, String password, byte[] scramble) throws Exception {
        byte[] pwd = password.getBytes(StandardCharsets.UTF_8);
        if ("caching_sha2_password".equals(plugin)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] s1 = md.digest(pwd);
            byte[] s2 = md.digest(s1);
            byte[] comb = concat(s2, scramble);
            byte[] s3 = md.digest(comb);
            byte[] out = new byte[s1.length];
            for (int i = 0; i < s1.length; i++) out[i] = (byte) (s1[i] ^ s3[i]);
            return out;
        }
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] s1 = md.digest(pwd);
        byte[] s2 = md.digest(s1);
        byte[] comb = concat(scramble, s2);
        byte[] s3 = md.digest(comb);
        byte[] out = new byte[s1.length];
        for (int i = 0; i < s1.length; i++) out[i] = (byte) (s1[i] ^ s3[i]);
        return out;
    }

    private static void sendWirePacket(OutputStream out, int seq, byte[] payload) throws IOException {
        int len = payload.length;
        out.write(len & 0xFF);
        out.write((len >>> 8) & 0xFF);
        out.write((len >>> 16) & 0xFF);
        out.write(seq & 0xFF);
        out.write(payload);
        out.flush();
    }

    private static byte[] readWirePacket(InputStream in) throws IOException {
        byte[] hdr = in.readNBytes(4);
        int len = (hdr[0] & 0xFF) | ((hdr[1] & 0xFF) << 8) | ((hdr[2] & 0xFF) << 16);
        return in.readNBytes(len);
    }

    private static byte[] allOnesBitmap(int colCount) {
        byte[] bm = new byte[(colCount + 7) / 8];
        for (int i = 0; i < colCount; i++) {
            bm[i / 8] |= (byte) (1 << (i % 8));
        }
        return bm;
    }

    private static void writeU16LE(OutputStream out, int v) {
        try {
            out.write(v & 0xFF);
            out.write((v >>> 8) & 0xFF);
        } catch (IOException ignored) {
        }
    }

    private static void writeU32LE(OutputStream out, long v) {
        try {
            out.write((int) (v & 0xFF));
            out.write((int) ((v >>> 8) & 0xFF));
            out.write((int) ((v >>> 16) & 0xFF));
            out.write((int) ((v >>> 24) & 0xFF));
        } catch (IOException ignored) {
        }
    }

    private static void writeU32BE(OutputStream out, long v) {
        try {
            out.write((int) ((v >>> 24) & 0xFF));
            out.write((int) ((v >>> 16) & 0xFF));
            out.write((int) ((v >>> 8) & 0xFF));
            out.write((int) (v & 0xFF));
        } catch (IOException ignored) {
        }
    }

    private static void writeU48LE(OutputStream out, long v) {
        try {
            for (int i = 0; i < 6; i++) {
                out.write((int) ((v >>> (8 * i)) & 0xFF));
            }
        } catch (IOException ignored) {
        }
    }

    private static void writePackedInt(OutputStream out, int v) {
        try {
            if (v < 251) {
                out.write(v);
            } else {
                out.write(252);
                writeU16LE(out, v);
            }
        } catch (IOException ignored) {
        }
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    private static Map<String, Object> orderedRow(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    private static ResultSet mockResultSet(List<String> cols, List<Map<String, Object>> rows) throws Exception {
        ResultSet rs = mock(ResultSet.class);
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(cols.size());
        for (int i = 0; i < cols.size(); i++) {
            when(md.getColumnName(i + 1)).thenReturn(cols.get(i));
            when(md.getColumnLabel(i + 1)).thenReturn(cols.get(i));
        }
        when(rs.getMetaData()).thenReturn(md);
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows.size());
        when(rs.getString(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((int) inv.getArgument(0) - 1));
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getString(anyString())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(inv.getArgument(0));
            return v != null ? String.valueOf(v) : null;
        });
        when(rs.getLong(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((int) inv.getArgument(0) - 1));
            return v instanceof Number n ? n.longValue() : 0L;
        });
        when(rs.getLong(anyString())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(inv.getArgument(0));
            return v instanceof Number n ? n.longValue() : 0L;
        });
        when(rs.getInt(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((int) inv.getArgument(0) - 1));
            return v instanceof Number n ? n.intValue() : 0;
        });
        when(rs.getTimestamp(anyInt())).thenAnswer(inv -> {
            Object v = rows.get(cursor.get()).get(cols.get((int) inv.getArgument(0) - 1));
            return v instanceof java.sql.Timestamp ts ? ts : null;
        });
        return rs;
    }
}
