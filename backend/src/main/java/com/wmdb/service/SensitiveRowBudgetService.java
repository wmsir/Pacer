package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.SensitiveRowBudgetConfigMapper;
import com.wmdb.mapper.SensitiveRowBudgetUsageMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.NotificationConfigDTO;
import com.wmdb.model.SensitiveRowBudgetConfig;
import com.wmdb.model.SensitiveRowBudgetUsage;
import com.wmdb.model.SysUser;
import com.wmdb.utils.BoundedTtlCache;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 防拖库日累计敏感行配额管控与熔断服务（P2）
 * <p>
 * 1. 按敏感等级 L4 > L3 > L2 > L1 分类并结合当日累计与 24 小时滑动窗口实时统计用户查看行数；
 * 2. 达到预警阈值自动发送安全告警，突破上限且开启熔断时立即阻断继续翻页查询（A0429）并写入防篡改安全审计；
 * 3. 支持分布式高速计数通道与数据库持久化兜底双活切换，无外部缓存服务时平滑回退至本地滑动窗口与数据库计数。
 * </p>
 */
@Slf4j
@Service
public class SensitiveRowBudgetService {

    public static final String LEVEL_L4 = "L4";
    public static final String LEVEL_L3 = "L3";
    public static final String LEVEL_L2 = "L2";
    public static final String LEVEL_L1 = "L1";

    public static final long DEFAULT_L4_LIMIT = 5_000L;
    public static final long DEFAULT_L3_LIMIT = 10_000L;
    public static final long DEFAULT_L2_LIMIT = 50_000L;
    public static final long DEFAULT_L1_LIMIT = 200_000L;
    public static final int DEFAULT_ALERT_THRESHOLD_PCT = 80;
    private static final long MAX_CONFIGURABLE_LIMIT = 100_000_000L;

    private static final long SLIDING_WINDOW_MS = 24L * 3600L * 1000L;
    private static final String COUNTER_KEY_PREFIX = "pacer:row_budget:sw:";
    private static final int LOCK_STRIPES = 256;

    private static final List<String> ORDERED_LEVELS = List.of(LEVEL_L4, LEVEL_L3, LEVEL_L2, LEVEL_L1);

    private final SensitiveRowBudgetConfigMapper configMapper;
    private final SensitiveRowBudgetUsageMapper usageMapper;
    private final StringRedisTemplate stringRedisTemplate;
    private final NotificationConfigService notificationConfigService;
    private final AuditChainService auditChainService;

    private final ReentrantLock[] lockStripes = new ReentrantLock[LOCK_STRIPES];
    private final BoundedTtlCache<String, Deque<WindowEvent>> localSlidingWindows =
            new BoundedTtlCache<>(20_000, SLIDING_WINDOW_MS + 3600_000L);

    @Autowired
    public SensitiveRowBudgetService(
            SensitiveRowBudgetConfigMapper configMapper,
            SensitiveRowBudgetUsageMapper usageMapper,
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate,
            @Autowired(required = false) NotificationConfigService notificationConfigService,
            @Autowired(required = false) AuditChainService auditChainService) {
        this.configMapper = configMapper;
        this.usageMapper = usageMapper;
        this.stringRedisTemplate = stringRedisTemplate;
        this.notificationConfigService = notificationConfigService;
        this.auditChainService = auditChainService;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            this.lockStripes[i] = new ReentrantLock();
        }
    }

    /**
     * 根据命中的脱敏规则集合判定本次查询涉及的最高敏感数据等级（L4 > L3 > L2 > L1）。
     */
    public static String classifySensitivityLevel(Collection<DataMaskingRule> matchedRules) {
        if (matchedRules == null || matchedRules.isEmpty()) {
            return LEVEL_L1;
        }
        int highestRank = 1;
        for (DataMaskingRule rule : matchedRules) {
            if (rule == null) {
                continue;
            }
            int rank = sensitivityRank(rule.getRuleType());
            if (rank > highestRank) {
                highestRank = rank;
                if (highestRank == 4) {
                    break;
                }
            }
        }
        return rankToLevel(highestRank);
    }

    /**
     * 便捷方法：直接基于 {@link SqlMaskingResolver.ResolvedMask} 解析最高敏感等级，供查询链路快速集成。
     */
    public static String classifyFromResolvedMasks(Collection<SqlMaskingResolver.ResolvedMask> resolvedMasks) {
        if (resolvedMasks == null || resolvedMasks.isEmpty()) {
            return LEVEL_L1;
        }
        int highestRank = 1;
        for (SqlMaskingResolver.ResolvedMask mask : resolvedMasks) {
            if (mask == null) {
                continue;
            }
            int rank;
            if (mask.rule() != null) {
                rank = sensitivityRank(mask.rule().getRuleType());
            } else if (mask.forceFullMask()) {
                rank = 3;
            } else {
                rank = 1;
            }
            if (rank > highestRank) {
                highestRank = rank;
                if (highestRank == 4) {
                    break;
                }
            }
        }
        return rankToLevel(highestRank);
    }

    /**
     * 校验并扣减用户在当前敏感等级下的日累计（结合 24h 滑动窗口）查看行数配额。
     */
    public BudgetCheckOutcome checkAndConsume(SysUser user, String sensitivityLevel, long rowCount,
                                              Long instanceId, String dbName) {
        String level = normalizeLevel(sensitivityLevel);
        long safeRows = Math.max(0L, rowCount);
        String today = LocalDate.now().toString();

        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            return BudgetCheckOutcome.builder()
                    .allowed(true)
                    .sensitivityLevel(level)
                    .usageDate(today)
                    .dailyLimit(0L)
                    .consumedBefore(0L)
                    .consumedAfter(0L)
                    .remainingRows(0L)
                    .alertTriggered(false)
                    .circuitBroken(false)
                    .build();
        }

        SensitiveRowBudgetConfig cfg = getConfig();
        long dailyLimit = resolveLimitForLevel(cfg, level);
        boolean enabled = Boolean.TRUE.equals(cfg.getEnabled());
        boolean circuitBreakEnabled = Boolean.TRUE.equals(cfg.getCircuitBreakEnabled());
        int alertThresholdPct = clampAlertPct(cfg.getAlertThresholdPct());

        if (!enabled || dailyLimit <= 0L) {
            return BudgetCheckOutcome.builder()
                    .allowed(true)
                    .sensitivityLevel(level)
                    .usageDate(today)
                    .dailyLimit(dailyLimit)
                    .consumedBefore(0L)
                    .consumedAfter(0L)
                    .remainingRows(dailyLimit)
                    .alertTriggered(false)
                    .circuitBroken(false)
                    .build();
        }

        String tenantId = currentTenant();
        String username = user.getUsername().trim();
        String lockKey = tenantId + ":" + username + ":" + level;
        ReentrantLock stripe = lockStripes[Math.floorMod(lockKey.hashCode(), LOCK_STRIPES)];

        boolean sendCircuitBreakAlert = false;
        boolean sendThresholdAlert = false;
        long alertConsumedValue = 0L;
        long blockedRequestedRows = safeRows;
        BudgetCheckOutcome outcome;

        stripe.lock();
        try {
            long nowMs = System.currentTimeMillis();
            Date now = new Date(nowMs);
            SensitiveRowBudgetUsage usage = findUsageRow(tenantId, username, today, level);

            long dbConsumed = (usage != null && usage.getRowsConsumed() != null) ? usage.getRowsConsumed() : 0L;
            int prevQueryCount = (usage != null && usage.getQueryCount() != null) ? usage.getQueryCount() : 0;
            boolean alreadyBroken = usage != null && Boolean.TRUE.equals(usage.getCircuitBroken());
            boolean alreadyAlerted = usage != null && Boolean.TRUE.equals(usage.getAlertSent());

            long slidingConsumed = readSlidingWindowRows(tenantId, username, level, nowMs);
            long consumedBefore = Math.max(dbConsumed, slidingConsumed);
            long projected = consumedBefore + safeRows;
            long thresholdRows = Math.max(1L, (dailyLimit * alertThresholdPct) / 100L);

            if (circuitBreakEnabled && (alreadyBroken || projected > dailyLimit)) {
                SensitiveRowBudgetUsage toSave = (usage != null) ? usage : SensitiveRowBudgetUsage.builder()
                        .tenantId(tenantId)
                        .username(username)
                        .usageDate(today)
                        .sensitivityLevel(level)
                        .rowsConsumed(consumedBefore)
                        .queryCount(prevQueryCount)
                        .build();
                toSave.setRowsConsumed(consumedBefore);
                toSave.setQueryCount(prevQueryCount);
                toSave.setLastInstanceId(instanceId);
                toSave.setLastDbName(trimDbName(dbName));
                toSave.setCircuitBroken(true);
                toSave.setAlertSent(true);
                toSave.setUpdatedAt(now);
                upsertUsageRow(toSave);

                sendCircuitBreakAlert = !alreadyBroken;
                alertConsumedValue = projected;
                outcome = null;
            } else {
                boolean crossedThreshold = projected >= thresholdRows;
                boolean shouldTriggerThresholdAlert = crossedThreshold && !alreadyAlerted;

                SensitiveRowBudgetUsage toSave = (usage != null) ? usage : SensitiveRowBudgetUsage.builder()
                        .tenantId(tenantId)
                        .username(username)
                        .usageDate(today)
                        .sensitivityLevel(level)
                        .rowsConsumed(0L)
                        .queryCount(0)
                        .circuitBroken(false)
                        .alertSent(false)
                        .build();
                toSave.setRowsConsumed(projected);
                toSave.setQueryCount(prevQueryCount + 1);
                toSave.setLastInstanceId(instanceId);
                toSave.setLastDbName(trimDbName(dbName));
                toSave.setCircuitBroken(false);
                toSave.setAlertSent(alreadyAlerted || shouldTriggerThresholdAlert);
                toSave.setUpdatedAt(now);
                upsertUsageRow(toSave);

                if (safeRows > 0L) {
                    recordSlidingWindowRows(tenantId, username, level, safeRows, nowMs);
                }

                sendThresholdAlert = shouldTriggerThresholdAlert;
                alertConsumedValue = projected;
                outcome = BudgetCheckOutcome.builder()
                        .allowed(true)
                        .sensitivityLevel(level)
                        .usageDate(today)
                        .dailyLimit(dailyLimit)
                        .consumedBefore(consumedBefore)
                        .consumedAfter(projected)
                        .remainingRows(Math.max(0L, dailyLimit - projected))
                        .alertTriggered(shouldTriggerThresholdAlert)
                        .circuitBroken(false)
                        .build();
            }
        } finally {
            stripe.unlock();
        }

        if (outcome == null) {
            if (sendCircuitBreakAlert) {
                dispatchAlert(
                        "ROW_BUDGET_CIRCUIT_BREAK",
                        "【安全熔断告警】用户敏感数据查询行数超限",
                        buildCircuitBreakMarkdown(username, level, alertConsumedValue, dailyLimit, blockedRequestedRows, instanceId, dbName),
                        "FAILED"
                );
            }
            recordAuditEvent(
                    username,
                    "ROW_BUDGET_BLOCKED",
                    "ROW_BUDGET_CIRCUIT_BREAK level=" + level + " projected=" + alertConsumedValue
                            + " limit=" + dailyLimit + " instanceId=" + instanceId + " db=" + trimDbName(dbName),
                    "触发防拖库安全熔断，已拦截继续查询"
            );
            throw new BusinessException("A0429",
                    "安全熔断：您今日累计查看 " + level + " 敏感数据已达上限（" + dailyLimit + " 行），已阻断继续翻页查询并上报安全审计");
        }

        if (sendThresholdAlert) {
            dispatchAlert(
                    "ROW_BUDGET_WARNING",
                    "【敏感行配额预警】用户累计查询接近上限",
                    buildThresholdWarningMarkdown(username, level, alertConsumedValue, dailyLimit, alertThresholdPct, instanceId, dbName),
                    "AUDITING"
            );
        }

        return outcome;
    }

    /**
     * 获取当前登录用户的 L4/L3/L2/L1 配额配置、今日消耗与剩余行数。
     */
    public UserBudgetStatus getMyBudgetStatus(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或用户身份无效");
        }
        SensitiveRowBudgetConfig cfg = getConfig();
        String tenantId = currentTenant();
        String username = user.getUsername().trim();
        String today = LocalDate.now().toString();
        long nowMs = System.currentTimeMillis();

        List<SensitiveRowBudgetUsage> rows = usageMapper.selectList(
                new QueryWrapper<SensitiveRowBudgetUsage>()
                        .eq("tenant_id", tenantId)
                        .eq("username", username)
                        .eq("usage_date", today)
        );
        Map<String, SensitiveRowBudgetUsage> byLevel = new LinkedHashMap<>();
        if (rows != null) {
            for (SensitiveRowBudgetUsage r : rows) {
                if (r != null && r.getSensitivityLevel() != null) {
                    byLevel.put(normalizeLevel(r.getSensitivityLevel()), r);
                }
            }
        }

        List<LevelBudgetStatus> levelStatuses = new ArrayList<>(ORDERED_LEVELS.size());
        for (String level : ORDERED_LEVELS) {
            long limit = resolveLimitForLevel(cfg, level);
            SensitiveRowBudgetUsage rec = byLevel.get(level);
            long dbConsumed = (rec != null && rec.getRowsConsumed() != null) ? rec.getRowsConsumed() : 0L;
            long slidingConsumed = readSlidingWindowRows(tenantId, username, level, nowMs);
            long consumed = Math.max(dbConsumed, slidingConsumed);
            long remaining = Math.max(0L, limit - consumed);
            double pct = limit > 0L ? Math.min(100.0, Math.round((consumed * 10000.0) / limit) / 100.0) : 0.0;

            levelStatuses.add(LevelBudgetStatus.builder()
                    .level(level)
                    .dailyLimit(limit)
                    .rowsConsumed(consumed)
                    .remainingRows(remaining)
                    .usagePct(pct)
                    .queryCount(rec != null && rec.getQueryCount() != null ? rec.getQueryCount() : 0)
                    .circuitBroken(rec != null && Boolean.TRUE.equals(rec.getCircuitBroken()))
                    .alertSent(rec != null && Boolean.TRUE.equals(rec.getAlertSent()))
                    .lastInstanceId(rec != null ? rec.getLastInstanceId() : null)
                    .lastDbName(rec != null ? rec.getLastDbName() : null)
                    .updatedAt(rec != null ? rec.getUpdatedAt() : null)
                    .build());
        }

        return UserBudgetStatus.builder()
                .username(username)
                .usageDate(today)
                .enabled(Boolean.TRUE.equals(cfg.getEnabled()))
                .circuitBreakEnabled(Boolean.TRUE.equals(cfg.getCircuitBreakEnabled()))
                .alertThresholdPct(clampAlertPct(cfg.getAlertThresholdPct()))
                .config(cfg)
                .levels(levelStatuses)
                .build();
    }

    /**
     * 读取当前租户敏感行配额策略配置（未持久化时返回企业默认配置）。
     */
    public SensitiveRowBudgetConfig getConfig() {
        String tenantId = currentTenant();
        SensitiveRowBudgetConfig cfg = configMapper.selectOne(
                new QueryWrapper<SensitiveRowBudgetConfig>()
                        .eq("tenant_id", tenantId)
                        .last("LIMIT 1")
        );
        if (cfg != null) {
            fillMissingDefaults(cfg, tenantId);
            return cfg;
        }
        return buildDefaultConfig(tenantId);
    }

    /**
     * 更新当前租户的日累计敏感行配额策略。
     */
    public SensitiveRowBudgetConfig updateConfig(SysUser admin, SensitiveRowBudgetConfig req) {
        if (req == null) {
            throw new BusinessException("A0400", "配额策略配置参数不能为空");
        }
        String tenantId = currentTenant();
        SensitiveRowBudgetConfig existing = configMapper.selectOne(
                new QueryWrapper<SensitiveRowBudgetConfig>()
                        .eq("tenant_id", tenantId)
                        .last("LIMIT 1")
        );
        SensitiveRowBudgetConfig base = existing != null ? existing : buildDefaultConfig(tenantId);

        long l4 = req.getL4DailyLimit() != null ? req.getL4DailyLimit() : base.getL4DailyLimit();
        long l3 = req.getL3DailyLimit() != null ? req.getL3DailyLimit() : base.getL3DailyLimit();
        long l2 = req.getL2DailyLimit() != null ? req.getL2DailyLimit() : base.getL2DailyLimit();
        long l1 = req.getL1DailyLimit() != null ? req.getL1DailyLimit() : base.getL1DailyLimit();
        int alertPct = req.getAlertThresholdPct() != null ? req.getAlertThresholdPct() : base.getAlertThresholdPct();

        validateLimit(l4, "L4");
        validateLimit(l3, "L3");
        validateLimit(l2, "L2");
        validateLimit(l1, "L1");
        if (alertPct < 1 || alertPct > 100) {
            throw new BusinessException("A0400", "告警阈值百分比必须在 1 至 100 之间");
        }

        boolean enabled = req.getEnabled() != null ? req.getEnabled() : Boolean.TRUE.equals(base.getEnabled());
        boolean circuitBreak = req.getCircuitBreakEnabled() != null
                ? req.getCircuitBreakEnabled()
                : Boolean.TRUE.equals(base.getCircuitBreakEnabled());
        String operator = (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim()
                : "admin";
        Date now = new Date();

        if (existing != null) {
            existing.setEnabled(enabled);
            existing.setL4DailyLimit(l4);
            existing.setL3DailyLimit(l3);
            existing.setL2DailyLimit(l2);
            existing.setL1DailyLimit(l1);
            existing.setAlertThresholdPct(alertPct);
            existing.setCircuitBreakEnabled(circuitBreak);
            existing.setUpdatedBy(operator);
            existing.setUpdatedAt(now);
            configMapper.updateById(existing);
            recordAuditEvent(operator, "BUDGET_CFG_UPDATE",
                    "UPDATE_ROW_BUDGET_CONFIG enabled=" + enabled + " L4=" + l4 + " L3=" + l3
                            + " L2=" + l2 + " L1=" + l1 + " alertPct=" + alertPct + " circuitBreak=" + circuitBreak,
                    null);
            return existing;
        }

        SensitiveRowBudgetConfig created = SensitiveRowBudgetConfig.builder()
                .tenantId(tenantId)
                .enabled(enabled)
                .l4DailyLimit(l4)
                .l3DailyLimit(l3)
                .l2DailyLimit(l2)
                .l1DailyLimit(l1)
                .alertThresholdPct(alertPct)
                .circuitBreakEnabled(circuitBreak)
                .updatedBy(operator)
                .updatedAt(now)
                .build();
        try {
            configMapper.insert(created);
        } catch (DuplicateKeyException dup) {
            SensitiveRowBudgetConfig concurrent = configMapper.selectOne(
                    new QueryWrapper<SensitiveRowBudgetConfig>().eq("tenant_id", tenantId).last("LIMIT 1")
            );
            if (concurrent != null) {
                created.setId(concurrent.getId());
                configMapper.updateById(created);
            } else {
                throw dup;
            }
        }
        recordAuditEvent(operator, "BUDGET_CFG_UPDATE",
                "CREATE_ROW_BUDGET_CONFIG enabled=" + enabled + " L4=" + l4 + " L3=" + l3
                        + " L2=" + l2 + " L1=" + l1 + " alertPct=" + alertPct + " circuitBreak=" + circuitBreak,
                null);
        return created;
    }

    /**
     * 查询指定日期（默认今日）各用户敏感行消耗与熔断记录。
     */
    public List<SensitiveRowBudgetUsage> listUsage(String date, boolean onlyBroken) {
        String tenantId = currentTenant();
        String targetDate = (date != null && !date.isBlank()) ? date.trim() : LocalDate.now().toString();
        QueryWrapper<SensitiveRowBudgetUsage> qw = new QueryWrapper<SensitiveRowBudgetUsage>()
                .eq("tenant_id", tenantId)
                .eq("usage_date", targetDate);
        if (onlyBroken) {
            qw.eq("circuit_broken", true);
        }
        qw.orderByDesc("circuit_broken").orderByDesc("rows_consumed").last("LIMIT 500");
        List<SensitiveRowBudgetUsage> list = usageMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 管理员解除并重置指定用户当日所有敏感等级的累计行数与熔断状态。
     */
    public Map<String, Object> resetUserBudget(SysUser admin, String username) {
        if (username == null || username.isBlank()) {
            throw new BusinessException("A0400", "待重置的用户名不能为空");
        }
        String tenantId = currentTenant();
        String targetUser = username.trim();
        String today = LocalDate.now().toString();
        String operator = (admin != null && admin.getUsername() != null && !admin.getUsername().isBlank())
                ? admin.getUsername().trim()
                : "admin";
        Date now = new Date();

        List<SensitiveRowBudgetUsage> rows = usageMapper.selectList(
                new QueryWrapper<SensitiveRowBudgetUsage>()
                        .eq("tenant_id", tenantId)
                        .eq("username", targetUser)
                        .eq("usage_date", today)
        );

        Map<String, SensitiveRowBudgetUsage> rowsByLevel = new LinkedHashMap<>();
        if (rows != null) {
            for (SensitiveRowBudgetUsage row : rows) {
                if (row != null && row.getSensitivityLevel() != null) {
                    rowsByLevel.put(normalizeLevel(row.getSensitivityLevel()), row);
                }
            }
        }

        int resetCount = 0;
        for (String level : ORDERED_LEVELS) {
            String lockKey = tenantId + ":" + targetUser + ":" + level;
            ReentrantLock stripe = lockStripes[Math.floorMod(lockKey.hashCode(), LOCK_STRIPES)];
            stripe.lock();
            try {
                SensitiveRowBudgetUsage row = rowsByLevel.get(level);
                if (row != null) {
                    row.setRowsConsumed(0L);
                    row.setQueryCount(0);
                    row.setCircuitBroken(false);
                    row.setAlertSent(false);
                    row.setUpdatedAt(now);
                    usageMapper.updateById(row);
                    resetCount++;
                }
                // 在同一条带锁内清空本地与分布式 24h 滑动窗口计数，杜绝并发竞态
                clearSlidingWindow(tenantId, targetUser, level);
            } finally {
                stripe.unlock();
            }
        }

        recordAuditEvent(operator, "BUDGET_RESET",
                "RESET_ROW_BUDGET targetUser=" + targetUser + " usageDate=" + today + " resetRows=" + resetCount,
                null);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("username", targetUser);
        result.put("usageDate", today);
        result.put("resetCount", resetCount);
        result.put("resetBy", operator);
        result.put("resetAt", now);
        return result;
    }

    private SensitiveRowBudgetUsage findUsageRow(String tenantId, String username, String usageDate, String level) {
        return usageMapper.selectOne(
                new QueryWrapper<SensitiveRowBudgetUsage>()
                        .eq("tenant_id", tenantId)
                        .eq("username", username)
                        .eq("usage_date", usageDate)
                        .eq("sensitivity_level", level)
                        .last("LIMIT 1")
        );
    }

    private void upsertUsageRow(SensitiveRowBudgetUsage usage) {
        if (usage.getId() != null) {
            usageMapper.updateById(usage);
            return;
        }
        try {
            usageMapper.insert(usage);
        } catch (DuplicateKeyException dup) {
            SensitiveRowBudgetUsage concurrent = findUsageRow(
                    usage.getTenantId(), usage.getUsername(), usage.getUsageDate(), usage.getSensitivityLevel());
            if (concurrent != null) {
                usage.setId(concurrent.getId());
                long mergedRows = Math.max(
                        concurrent.getRowsConsumed() != null ? concurrent.getRowsConsumed() : 0L,
                        usage.getRowsConsumed() != null ? usage.getRowsConsumed() : 0L
                );
                usage.setRowsConsumed(mergedRows);
                usage.setCircuitBroken(Boolean.TRUE.equals(concurrent.getCircuitBroken())
                        || Boolean.TRUE.equals(usage.getCircuitBroken()));
                usage.setAlertSent(Boolean.TRUE.equals(concurrent.getAlertSent())
                        || Boolean.TRUE.equals(usage.getAlertSent()));
                usageMapper.updateById(usage);
            } else {
                throw dup;
            }
        }
    }

    private long readSlidingWindowRows(String tenantId, String username, String level, long nowMs) {
        String key = buildSlidingKey(tenantId, username, level);
        long cutoff = nowMs - SLIDING_WINDOW_MS;

        if (stringRedisTemplate != null) {
            try {
                ZSetOperations<String, String> zset = stringRedisTemplate.opsForZSet();
                if (zset != null) {
                    zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (double) cutoff);
                    Set<String> members = zset.rangeByScore(key, (double) cutoff, Double.POSITIVE_INFINITY);
                    long sum = 0L;
                    if (members != null) {
                        for (String member : members) {
                            sum += parseRowsFromMember(member);
                        }
                    }
                    return sum;
                }
            } catch (Exception ex) {
                log.debug("[RowBudget] 分布式滑动窗口读取失败，回退至本地/数据库计数: {}", ex.getMessage());
            }
        }

        Deque<WindowEvent> deque = localSlidingWindows.get(key);
        if (deque == null) {
            return 0L;
        }
        synchronized (deque) {
            while (!deque.isEmpty() && deque.peekFirst().timestampMs < cutoff) {
                deque.pollFirst();
            }
            long sum = 0L;
            for (WindowEvent ev : deque) {
                sum += ev.rows;
            }
            return sum;
        }
    }

    private void recordSlidingWindowRows(String tenantId, String username, String level, long rows, long nowMs) {
        String key = buildSlidingKey(tenantId, username, level);
        long cutoff = nowMs - SLIDING_WINDOW_MS;

        Deque<WindowEvent> deque = localSlidingWindows.get(key);
        if (deque == null) {
            deque = new ArrayDeque<>();
            localSlidingWindows.put(key, deque, SLIDING_WINDOW_MS + 3600_000L);
        }
        synchronized (deque) {
            while (!deque.isEmpty() && deque.peekFirst().timestampMs < cutoff) {
                deque.pollFirst();
            }
            deque.addLast(new WindowEvent(nowMs, rows));
        }

        if (stringRedisTemplate != null) {
            try {
                ZSetOperations<String, String> zset = stringRedisTemplate.opsForZSet();
                if (zset != null) {
                    String member = nowMs + ":" + UUID.randomUUID().toString().substring(0, 8) + ":" + rows;
                    zset.add(key, member, (double) nowMs);
                    zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (double) cutoff);
                    stringRedisTemplate.expire(key, 25, TimeUnit.HOURS);
                }
            } catch (Exception ex) {
                log.debug("[RowBudget] 分布式滑动窗口写入失败，已保留本地/数据库计数: {}", ex.getMessage());
            }
        }
    }

    private void clearSlidingWindow(String tenantId, String username, String level) {
        String key = buildSlidingKey(tenantId, username, level);
        localSlidingWindows.remove(key);
        if (stringRedisTemplate != null) {
            try {
                stringRedisTemplate.delete(key);
            } catch (Exception ex) {
                log.debug("[RowBudget] 清理分布式滑动窗口计数失败: {}", ex.getMessage());
            }
        }
    }

    private void dispatchAlert(String eventType, String title, String markdown, String feishuStatus) {
        if (notificationConfigService == null) {
            return;
        }
        try {
            NotificationConfigDTO cfg = notificationConfigService.getRawConfig();
            if (cfg == null) {
                return;
            }
            if (cfg.getWechat() != null && Boolean.TRUE.equals(cfg.getWechat().getEnabled())) {
                notificationConfigService.sendWecomWebhookMessage(markdown);
            }
            if (cfg.getDingtalk() != null && Boolean.TRUE.equals(cfg.getDingtalk().getEnabled())) {
                notificationConfigService.sendDingtalkMessage(title, markdown);
            }
            if (cfg.getFeishu() != null && Boolean.TRUE.equals(cfg.getFeishu().getEnabled())) {
                notificationConfigService.sendFeishuMessage(title, markdown, feishuStatus, null);
            }
            if (cfg.getGenericWebhook() != null && Boolean.TRUE.equals(cfg.getGenericWebhook().getEnabled())) {
                notificationConfigService.sendGenericWebhook(eventType, title, markdown, null);
            }
        } catch (Exception ex) {
            log.warn("[RowBudget] 发送敏感行配额告警异常（已忽略以免影响主流程）: {}", ex.getMessage());
        }
    }

    private void recordAuditEvent(String executor, String status, String detail, String errorTrace) {
        if (auditChainService == null) {
            return;
        }
        try {
            auditChainService.appendAuditLog(null, executor, detail, 0L, status, errorTrace);
        } catch (Exception ex) {
            log.warn("[RowBudget] 写入安全审计链异常（已忽略以免影响熔断拦截）: {}", ex.getMessage());
        }
    }

    private static String buildCircuitBreakMarkdown(String username, String level, long projected,
                                                    long limit, long reqRows, Long instanceId, String dbName) {
        return "### 防拖库安全熔断告警\n"
                + "> **触发用户**：`" + username + "`\n"
                + "> **敏感等级**：**" + level + "**\n"
                + "> **当前请求行数**：" + reqRows + " 行\n"
                + "> **累计查看行数**：" + projected + " / " + limit + " 行（已超上限）\n"
                + "> **目标实例 / 库**：#" + (instanceId != null ? instanceId : "-") + " / `" + trimDbName(dbName) + "`\n"
                + "> **处置动作**：已自动阻断后续翻页查询并记入防篡改安全审计，如需恢复请由安全管理员核查后执行配额重置。";
    }

    private static String buildThresholdWarningMarkdown(String username, String level, long consumed,
                                                        long limit, int pct, Long instanceId, String dbName) {
        return "### 敏感数据查询配额预警\n"
                + "> **关联用户**：`" + username + "`\n"
                + "> **敏感等级**：**" + level + "**\n"
                + "> **今日累计查看**：" + consumed + " / " + limit + " 行（已达预警阈值 " + pct + "%）\n"
                + "> **目标实例 / 库**：#" + (instanceId != null ? instanceId : "-") + " / `" + trimDbName(dbName) + "`\n"
                + "> **安全提示**：请关注是否存在异常批量翻页拉取行为。";
    }

    private static int sensitivityRank(String rawRuleType) {
        if (rawRuleType == null || rawRuleType.isBlank()) {
            return 1;
        }
        String norm = rawRuleType.trim().toUpperCase(Locale.ROOT);
        return switch (norm) {
            case "ID_CARD", "BANK_CARD", "PASSPORT", "PASSWORD", "FULL" -> 4;
            case "PHONE", "ADDRESS", "SALARY" -> 3;
            case "EMAIL", "NAME", "CUSTOM", "CUSTOM_REGEX", "HASH", "HASH_SHA256" -> 2;
            default -> 1;
        };
    }

    private static String rankToLevel(int rank) {
        return switch (rank) {
            case 4 -> LEVEL_L4;
            case 3 -> LEVEL_L3;
            case 2 -> LEVEL_L2;
            default -> LEVEL_L1;
        };
    }

    public static String normalizeLevel(String raw) {
        if (raw == null || raw.isBlank()) {
            return LEVEL_L1;
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case LEVEL_L4, LEVEL_L3, LEVEL_L2, LEVEL_L1 -> up;
            default -> LEVEL_L1;
        };
    }

    public static long resolveLimitForLevel(SensitiveRowBudgetConfig cfg, String level) {
        if (cfg == null) {
            return switch (normalizeLevel(level)) {
                case LEVEL_L4 -> DEFAULT_L4_LIMIT;
                case LEVEL_L3 -> DEFAULT_L3_LIMIT;
                case LEVEL_L2 -> DEFAULT_L2_LIMIT;
                default -> DEFAULT_L1_LIMIT;
            };
        }
        return switch (normalizeLevel(level)) {
            case LEVEL_L4 -> cfg.getL4DailyLimit() != null ? cfg.getL4DailyLimit() : DEFAULT_L4_LIMIT;
            case LEVEL_L3 -> cfg.getL3DailyLimit() != null ? cfg.getL3DailyLimit() : DEFAULT_L3_LIMIT;
            case LEVEL_L2 -> cfg.getL2DailyLimit() != null ? cfg.getL2DailyLimit() : DEFAULT_L2_LIMIT;
            default -> cfg.getL1DailyLimit() != null ? cfg.getL1DailyLimit() : DEFAULT_L1_LIMIT;
        };
    }

    private static SensitiveRowBudgetConfig buildDefaultConfig(String tenantId) {
        return SensitiveRowBudgetConfig.builder()
                .tenantId(tenantId)
                .enabled(true)
                .l4DailyLimit(DEFAULT_L4_LIMIT)
                .l3DailyLimit(DEFAULT_L3_LIMIT)
                .l2DailyLimit(DEFAULT_L2_LIMIT)
                .l1DailyLimit(DEFAULT_L1_LIMIT)
                .alertThresholdPct(DEFAULT_ALERT_THRESHOLD_PCT)
                .circuitBreakEnabled(true)
                .build();
    }

    private static void fillMissingDefaults(SensitiveRowBudgetConfig cfg, String tenantId) {
        if (cfg.getTenantId() == null || cfg.getTenantId().isBlank()) cfg.setTenantId(tenantId);
        if (cfg.getEnabled() == null) cfg.setEnabled(true);
        if (cfg.getL4DailyLimit() == null) cfg.setL4DailyLimit(DEFAULT_L4_LIMIT);
        if (cfg.getL3DailyLimit() == null) cfg.setL3DailyLimit(DEFAULT_L3_LIMIT);
        if (cfg.getL2DailyLimit() == null) cfg.setL2DailyLimit(DEFAULT_L2_LIMIT);
        if (cfg.getL1DailyLimit() == null) cfg.setL1DailyLimit(DEFAULT_L1_LIMIT);
        if (cfg.getAlertThresholdPct() == null) cfg.setAlertThresholdPct(DEFAULT_ALERT_THRESHOLD_PCT);
        if (cfg.getCircuitBreakEnabled() == null) cfg.setCircuitBreakEnabled(true);
    }

    private static void validateLimit(long limit, String level) {
        if (limit < 1L || limit > MAX_CONFIGURABLE_LIMIT) {
            throw new BusinessException("A0400", level + " 日累计敏感行上限必须在 1 至 " + MAX_CONFIGURABLE_LIMIT + " 之间");
        }
    }

    private static int clampAlertPct(Integer pct) {
        if (pct == null) return DEFAULT_ALERT_THRESHOLD_PCT;
        return Math.max(1, Math.min(100, pct));
    }

    private static String buildSlidingKey(String tenantId, String username, String level) {
        return COUNTER_KEY_PREFIX + tenantId + ":" + username + ":" + level;
    }

    private static long parseRowsFromMember(String member) {
        if (member == null || member.isEmpty()) return 0L;
        int idx = member.lastIndexOf(':');
        if (idx < 0 || idx + 1 >= member.length()) return 0L;
        try {
            return Math.max(0L, Long.parseLong(member.substring(idx + 1)));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static String trimDbName(String dbName) {
        if (dbName == null) return "";
        String t = dbName.trim();
        return t.length() > 250 ? t.substring(0, 250) : t;
    }

    private static String currentTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }

    private static final class WindowEvent {
        final long timestampMs;
        final long rows;

        WindowEvent(long timestampMs, long rows) {
            this.timestampMs = timestampMs;
            this.rows = rows;
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BudgetCheckOutcome {
        private boolean allowed;
        private String sensitivityLevel;
        private String usageDate;
        private long dailyLimit;
        private long consumedBefore;
        private long consumedAfter;
        private long remainingRows;
        private boolean alertTriggered;
        private boolean circuitBroken;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LevelBudgetStatus {
        private String level;
        private long dailyLimit;
        private long rowsConsumed;
        private long remainingRows;
        private double usagePct;
        private int queryCount;
        private boolean circuitBroken;
        private boolean alertSent;
        private Long lastInstanceId;
        private String lastDbName;
        private Date updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserBudgetStatus {
        private String username;
        private String usageDate;
        private boolean enabled;
        private boolean circuitBreakEnabled;
        private int alertThresholdPct;
        private SensitiveRowBudgetConfig config;
        private List<LevelBudgetStatus> levels;
    }
}
