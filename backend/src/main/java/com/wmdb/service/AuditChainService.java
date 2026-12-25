package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.mapper.SqlAuditLogMapper;
import com.wmdb.model.SqlAuditLog;
import com.wmdb.security.SmUtils;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 防篡改审计哈希链串行写入与完整性校验服务（B13 / F10）
 * <p>
 * 1. 通过 JVM 排他锁 + 数据库行级锁/MySQL 命名锁严格串行化追加，杜绝并发写入产生哈希链分叉；
 * 2. v2 签名载荷覆盖 previousHash、ticketId、executor、executeTime、status、costTimeMs、executeSql；
 * 3. 提供全链逐条校验能力（兼容历史 v1 与现行 v2 记录），可精确识别分叉、删除或字段篡改记录 ID。
 * </p>
 */
@Slf4j
@Service
public class AuditChainService {

    public static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";
    public static final int HASH_VERSION_V2 = 2;
    private static final DateTimeFormatter UTC_ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final ReentrantLock chainWriteLock = new ReentrantLock(true);
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final JdbcTemplate jdbcTemplate;

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private SiemAuditExporter siemAuditExporter;

    @org.springframework.beans.factory.annotation.Value("${spring.flyway.enabled:true}")
    private boolean flywayEnabled = true;

    public AuditChainService(SqlAuditLogMapper sqlAuditLogMapper,
                             @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        this.sqlAuditLogMapper = sqlAuditLogMapper;
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void ensureColumns() {
        if (flywayEnabled || jdbcTemplate == null) return;
        for (String ddl : List.of(
                "ALTER TABLE sql_audit_log ADD COLUMN executor VARCHAR(100)",
                "ALTER TABLE sql_audit_log ADD COLUMN execute_time VARCHAR(32)",
                "ALTER TABLE sql_audit_log ADD COLUMN hash_version INT DEFAULT 1"
        )) {
            try {
                jdbcTemplate.execute(ddl);
            } catch (Exception ignored) {
                // 列已存在或非 MySQL 方言时忽略
            }
        }
    }

    /**
     * 串行加锁追加一条防篡改审计记录。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public SqlAuditLog appendAuditLog(Long ticketId, String executor, String sql, long costMs, String status, String errorTrace) {
        chainWriteLock.lock();
        boolean acquiredDbLock = false;
        try {
            acquiredDbLock = tryAcquireAdvisoryLock();
            SqlAuditLog lastLog = sqlAuditLogMapper.selectOne(
                    new QueryWrapper<SqlAuditLog>().orderByDesc("id").last("LIMIT 1 FOR UPDATE"));
            String prevHash = (lastLog != null && lastLog.getCurrentHash() != null && !lastLog.getCurrentHash().isBlank())
                    ? lastLog.getCurrentHash()
                    : GENESIS_HASH;

            String safeExecutor = (executor != null && !executor.isBlank()) ? executor.trim() : "system_engine";
            String safeStatus = (status != null && !status.isBlank()) ? status.trim().toUpperCase(Locale.ROOT) : "UNKNOWN";
            String safeSql = sql != null ? sql : "";
            Instant now = Instant.now();
            String executeTime = UTC_ISO.format(now);

            SqlAuditLog record = new SqlAuditLog();
            record.setTenantId(TenantContextHolder.getTenantId());
            record.setTicketId(ticketId);
            record.setExecutor(safeExecutor);
            record.setExecuteTime(executeTime);
            record.setExecuteSql(safeSql);
            record.setCostTimeMs(costMs);
            record.setStatus(safeStatus);
            record.setErrorTrace(errorTrace);
            record.setHashVersion(HASH_VERSION_V2);
            record.setPreviousHash(prevHash);
            record.setCurrentHash(computeHashV2(prevHash, ticketId, safeExecutor, executeTime, safeStatus, costMs, safeSql));
            record.setCreatedAt(Date.from(now));

            sqlAuditLogMapper.insert(record);
            if (siemAuditExporter != null) {
                siemAuditExporter.publishAsync(record);
            }
            return record;
        } catch (Exception e) {
            log.error("[AuditChain] 追加防篡改审计日志失败 (ticketId={}): {}", ticketId, e.getMessage());
            throw e;
        } finally {
            if (acquiredDbLock) {
                releaseAdvisoryLock();
            }
            chainWriteLock.unlock();
        }
    }

    /**
     * 逐条校验全量审计哈希链的连续性与内容完整性。
     */
    public VerificationReport verifyChain() {
        List<SqlAuditLog> logs = sqlAuditLogMapper.selectList(
                new QueryWrapper<SqlAuditLog>().orderByAsc("id"));
        return verifyRecords(logs);
    }

    /**
     * 对给定的按 id 升序排列的审计记录列表执行完整性校验（便于离线单测与导出核验）。
     */
    public static VerificationReport verifyRecords(List<SqlAuditLog> logs) {
        if (logs == null || logs.isEmpty()) {
            return VerificationReport.builder()
                    .valid(true)
                    .totalChecked(0)
                    .validCount(0)
                    .brokenCount(0)
                    .brokenRecordIds(Collections.emptyList())
                    .brokenReasons(Collections.emptyList())
                    .latestHash(GENESIS_HASH)
                    .verifiedAt(UTC_ISO.format(Instant.now()))
                    .summary("当前尚无审计记录，防篡改哈希链处于初始干净状态")
                    .build();
        }

        List<Long> brokenIds = new ArrayList<>();
        List<String> brokenReasons = new ArrayList<>();
        int validCount = 0;
        String expectedPrev = GENESIS_HASH;
        Long firstId = logs.get(0).getId();
        Long lastId = logs.get(logs.size() - 1).getId();
        String latestHash = GENESIS_HASH;

        for (int i = 0; i < logs.size(); i++) {
            SqlAuditLog rec = logs.get(i);
            Long id = rec.getId();
            boolean rowValid = true;

            String actualPrev = rec.getPreviousHash();
            String actualCurr = rec.getCurrentHash();

            if (actualCurr == null || actualCurr.isBlank()) {
                rowValid = false;
                brokenReasons.add("记录 #" + id + " 缺失 current_hash 存证哈希");
            } else {
                if (i > 0) {
                    if (actualPrev == null || !constantTimeEquals(expectedPrev, actualPrev)) {
                        rowValid = false;
                        brokenReasons.add("记录 #" + id + " 前序哈希断裂或发生并发分叉（期望 " + shortHash(expectedPrev) + "，实际 " + shortHash(actualPrev) + "）");
                    }
                } else if (actualPrev != null && !actualPrev.isBlank() && !constantTimeEquals(GENESIS_HASH, actualPrev)) {
                    rowValid = false;
                    brokenReasons.add("首条记录 #" + id + " 前序哈希非创世全零哈希，可能存在早期审计记录被删除");
                }

                String recomputed = recomputeRecordHash(rec);
                if (!constantTimeEquals(recomputed, actualCurr)) {
                    rowValid = false;
                    brokenReasons.add("记录 #" + id + " 内容摘要与 SM3 存证哈希不匹配（疑似 SQL/状态/执行人/时间字段被篡改）");
                }
            }

            if (rowValid) {
                validCount++;
            } else {
                brokenIds.add(id);
            }
            if (actualCurr != null && !actualCurr.isBlank()) {
                expectedPrev = actualCurr;
                latestHash = actualCurr;
            }
        }

        boolean allValid = brokenIds.isEmpty();
        String summary = allValid
                ? String.format("哈希链完整无篡改：已校验 %d 条存证记录（#%s ~ #%s），全部通过 SM3 完整性验证", logs.size(), firstId, lastId)
                : String.format("检测到 %d 条异常存证记录（共校验 %d 条），请立即核查数据库审计表变更历史", brokenIds.size(), logs.size());

        return VerificationReport.builder()
                .valid(allValid)
                .totalChecked(logs.size())
                .validCount(validCount)
                .brokenCount(brokenIds.size())
                .brokenRecordIds(brokenIds)
                .brokenReasons(brokenReasons)
                .firstId(firstId)
                .lastId(lastId)
                .latestHash(latestHash)
                .verifiedAt(UTC_ISO.format(Instant.now()))
                .summary(summary)
                .build();
    }

    public static String computeHashV2(String prevHash, Long ticketId, String executor, String executeTime,
                                       String status, Long costMs, String sql) {
        String payload = "v2|"
                + nonNull(prevHash) + "|"
                + (ticketId != null ? ticketId : "") + "|"
                + nonNull(executor) + "|"
                + nonNull(executeTime) + "|"
                + nonNull(status) + "|"
                + (costMs != null ? costMs : 0L) + "|"
                + nonNull(sql);
        return SmUtils.sm3Hash(payload);
    }

    public static String computeHashV1(String prevHash, Long ticketId, String status, String sql) {
        String rawStr = nonNull(prevHash) + ticketId + nonNull(status) + nonNull(sql);
        return SmUtils.sm3Hash(rawStr);
    }

    private static String recomputeRecordHash(SqlAuditLog rec) {
        if (rec.getHashVersion() != null && rec.getHashVersion() >= HASH_VERSION_V2) {
            return computeHashV2(
                    rec.getPreviousHash(),
                    rec.getTicketId(),
                    rec.getExecutor(),
                    rec.getExecuteTime(),
                    rec.getStatus(),
                    rec.getCostTimeMs(),
                    rec.getExecuteSql()
            );
        }
        return computeHashV1(rec.getPreviousHash(), rec.getTicketId(), rec.getStatus(), rec.getExecuteSql());
    }

    private boolean tryAcquireAdvisoryLock() {
        if (jdbcTemplate == null) return false;
        try {
            Integer res = jdbcTemplate.queryForObject("SELECT GET_LOCK('pacer_audit_hash_chain', 10)", Integer.class);
            return res != null && res == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void releaseAdvisoryLock() {
        if (jdbcTemplate == null) return;
        try {
            jdbcTemplate.queryForObject("SELECT RELEASE_LOCK('pacer_audit_hash_chain')", Integer.class);
        } catch (Exception ignored) {
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(
                a.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8),
                b.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String shortHash(String h) {
        if (h == null || h.isBlank()) return "<empty>";
        return h.length() <= 12 ? h : h.substring(0, 12) + "...";
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class VerificationReport {
        private boolean valid;
        private int totalChecked;
        private int validCount;
        private int brokenCount;
        private List<Long> brokenRecordIds;
        private List<String> brokenReasons;
        private Long firstId;
        private Long lastId;
        private String latestHash;
        private String verifiedAt;
        private String summary;
    }
}
