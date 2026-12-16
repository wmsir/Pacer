package com.wmdb.service;

import com.wmdb.model.DbInstance;
import com.wmdb.utils.InstanceExecConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Wave 2 离线单元回归测试：覆盖 B19 / S2 / S3 / S4 / S6 / S9 / F8。
 */
class Wave2StabilityAndExecutionTest {

    // B19: 真主键拆批解析与范围 SQL 构造
    @Test
    void b19_canaryBatchAnalyzerAndChunkSqlBuilder() {
        CanaryBatchExecutor.ChunkableDml upd = CanaryBatchExecutor.analyzeChunkableDml(
                "UPDATE orders SET status = 2 WHERE created_at < '2026-01-01'", "mysql");
        assertNotNull(upd);
        assertEquals("UPDATE", upd.getKind());
        assertEquals("orders", upd.getTableName());
        String chunkSql = CanaryBatchExecutor.buildChunkDmlSql(upd, "`id`", 100L, 599L);
        assertTrue(chunkSql.contains("`id` >= 100"));
        assertTrue(chunkSql.contains("`id` <= 599"));
        assertTrue(chunkSql.contains("created_at < '2026-01-01'"));

        CanaryBatchExecutor.ChunkableDml del = CanaryBatchExecutor.analyzeChunkableDml(
                "DELETE FROM audit_tmp WHERE flag = 0", "mysql");
        assertNotNull(del);
        assertEquals("DELETE", del.getKind());
        String delChunk = CanaryBatchExecutor.buildChunkDmlSql(del, "`id`", 1L, 500L);
        assertTrue(delChunk.contains("`id` >= 1"));
        assertTrue(delChunk.contains("`id` <= 500"));

        // DDL / INSERT / 无 WHERE 语句不能被拆批，返回 null 由执行引擎走单语句顺序执行并如实标注
        assertNull(CanaryBatchExecutor.analyzeChunkableDml("ALTER TABLE orders ADD COLUMN note VARCHAR(64)", "mysql"));
        assertNull(CanaryBatchExecutor.analyzeChunkableDml("INSERT INTO orders(id) VALUES (1)", "mysql"));
        assertNull(CanaryBatchExecutor.analyzeChunkableDml("UPDATE orders SET status = 2", "mysql"));
    }

    // S2 + S6 + F8: 实时 Statement.cancel() 与队列位置/快照追踪
    @Test
    void s2_s6_executionRegistryCancelAndQueueSnapshot() throws Exception {
        ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
        pool.setCorePoolSize(2);
        pool.setMaxPoolSize(8);
        pool.setQueueCapacity(50);
        pool.initialize();
        try {
            TicketExecutionRegistry registry = new TicketExecutionRegistry(pool);
            registry.markQueued(901L);
            registry.markQueued(902L);
            assertEquals(1, registry.getQueuePosition(901L));
            assertEquals(2, registry.getQueuePosition(902L));

            TicketExecutionRegistry.ExecutionHandle handle = registry.registerExecution(901L);
            assertEquals(0, registry.getQueuePosition(901L), "Active execution has queuePosition 0");
            assertEquals(1, registry.getQueuePosition(902L));

            Statement mockStmt = mock(Statement.class);
            handle.setActiveStatement(mockStmt);
            assertTrue(registry.cancelExecution(901L));
            assertTrue(handle.isCancelRequested());
            verify(mockStmt, times(1)).cancel();

            TicketExecutionRegistry.QueueSnapshot snap = registry.getQueueSnapshot();
            assertEquals(2, snap.getCorePoolSize());
            assertEquals(8, snap.getMaxPoolSize());
            assertEquals(50, snap.getQueueCapacity());
            assertTrue(snap.getActiveTicketIds().contains(901L));
            assertTrue(snap.getQueuedTicketIds().contains(902L));

            registry.unregisterExecution(901L);
            assertFalse(registry.isCancelRequested(901L));
        } finally {
            pool.shutdown();
        }
    }

    // S3: 实例级只读查询超时与最大行数配置解析
    @Test
    void s3_instanceExecConfigParsesReadQueryLimits() {
        DbInstance inst = new DbInstance();
        inst.setInstanceConfig("{\"execParams\":{\"readQueryTimeoutSec\":45,\"maxQueryRows\":2500}}");
        InstanceExecConfig cfg = InstanceExecConfig.parse(inst);
        assertEquals(45, cfg.getReadQueryTimeoutSec());
        assertEquals(2500, cfg.getMaxQueryRows());
    }

    // S4: 二进制与超长文本单元格安全格式化与截断
    @Test
    void s4_formatCellValueSafelyHandlesBinaryAndLongText() {
        SqlQueryService.FormattedCell bin = SqlQueryService.formatCellValue(new byte[128], 4096);
        assertTrue(bin.truncated());
        assertEquals("<BINARY 128 bytes>", bin.text());

        String big = "x".repeat(5000);
        SqlQueryService.FormattedCell clipped = SqlQueryService.formatCellValue(big, 1024);
        assertTrue(clipped.truncated());
        assertTrue(clipped.text().contains("已截断"));
        assertTrue(clipped.text().contains("5000"));
        assertTrue(clipped.text().length() < 1100);

        SqlQueryService.FormattedCell normal = SqlQueryService.formatCellValue("hello", 1024);
        assertFalse(normal.truncated());
        assertEquals("hello", normal.text());

        SqlQueryService.FormattedCell nullCell = SqlQueryService.formatCellValue(null, 1024);
        assertFalse(nullCell.truncated());
        assertEquals("NULL", nullCell.text());
    }

    // S9: Prometheus Micrometer 业务指标注册与计数递增
    @Test
    void s9_prometheusMetricsRegistersCountersAndGauges() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        PacerMetricsService metrics = new PacerMetricsService(meterRegistry, null, null);
        metrics.registerMeters();

        metrics.recordTicketExecuted();
        metrics.recordTicketExecuted();
        metrics.recordTicketFailed();
        metrics.recordTicketCancelled();
        metrics.recordStuckRecovered(3);

        assertEquals(2.0, meterRegistry.get("pacer_tickets_executed_total").counter().count());
        assertEquals(1.0, meterRegistry.get("pacer_tickets_failed_total").counter().count());
        assertEquals(1.0, meterRegistry.get("pacer_tickets_cancelled_total").counter().count());
        assertEquals(3.0, meterRegistry.get("pacer_tickets_stuck_recovered_total").counter().count());
    }
}
