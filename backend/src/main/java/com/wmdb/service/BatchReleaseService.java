package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.BatchReleaseItemMapper;
import com.wmdb.mapper.BatchReleaseJobMapper;
import com.wmdb.mapper.SchemaDriftRecordMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.*;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多库批量变更与多环境逐级发布服务（F14 + Polish #3）
 * <p>
 * 支持两种模式与企业级发布治理门禁：
 * <ul>
 *   <li><b>MULTI_SHARD</b>：支持分片并发度（maxConcurrency）控制与失败熔断阈值（failureThresholdPct）；</li>
 *   <li><b>ENV_PIPELINE</b>：支持 DEV -> TEST -> UAT -> GRAY -> PROD 五级泳道模型，推进前强制校验前置阶段全成功、
 *       浸泡观察窗口（soakMinutes）及目标环境是否存在未处理的计划外结构漂移。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchReleaseService {

    public static final List<String> SWIMLANE_ENVS = List.of("DEV", "TEST", "UAT", "GRAY", "PROD");
    public static final int DEFAULT_SOAK_MINUTES = 0;
    public static final int MAX_SOAK_MINUTES = 1440;
    public static final int DEFAULT_MAX_CONCURRENCY = 5;
    public static final int MAX_CONCURRENCY_LIMIT = 20;
    public static final int DEFAULT_FAILURE_THRESHOLD_PCT = 50;

    private static final Pattern POLICY_TAG_PATTERN = Pattern.compile(
            "\\[policy:soak=(\\d+),conc=(\\d+),failPct=(\\d+)\\]");

    private final BatchReleaseJobMapper jobMapper;
    private final BatchReleaseItemMapper itemMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final DbInstanceService dbInstanceService;
    private final TicketService ticketService;

    @Autowired(required = false)
    private SchemaDriftRecordMapper schemaDriftRecordMapper;

    private final Map<Long, ReleasePolicy> policyCache = new ConcurrentHashMap<>();
    private Clock clock = Clock.systemDefaultZone();

    public void setSchemaDriftRecordMapper(SchemaDriftRecordMapper schemaDriftRecordMapper) {
        this.schemaDriftRecordMapper = schemaDriftRecordMapper;
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    @Data
    public static class TargetSpec {
        private Long instanceId;
        private String dbName;
        private Integer stageOrder;
        private String env;
    }

    public record ReleasePolicy(int soakMinutes, int maxConcurrency, int failureThresholdPct) {
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createBatchJob(SysUser user, String jobName, String releaseMode,
                                              String sqlText, String reason, List<TargetSpec> targets) {
        return createBatchJob(user, jobName, releaseMode, sqlText, reason, targets, null, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createBatchJob(SysUser user, String jobName, String releaseMode,
                                              String sqlText, String reason, List<TargetSpec> targets,
                                              Integer soakMinutes, Integer maxConcurrency, Integer failureThresholdPct) {
        if (user == null) {
            throw new BusinessException("A0220", "请先登录后再发起批量发布");
        }
        if (jobName == null || jobName.isBlank()) {
            throw new BusinessException("A0400", "批量发布任务名称不能为空");
        }
        if (sqlText == null || sqlText.isBlank()) {
            throw new BusinessException("A0400", "变更 SQL 脚本不能为空");
        }
        if (targets == null || targets.isEmpty()) {
            throw new BusinessException("A0400", "请至少选择一个目标实例与数据库");
        }
        if (targets.size() > 50) {
            throw new BusinessException("A0400", "单次批量发布最多支持 50 个目标库");
        }

        ReleasePolicy policy = validateAndNormalizePolicy(soakMinutes, maxConcurrency, failureThresholdPct);
        String mode = "ENV_PIPELINE".equalsIgnoreCase(releaseMode) ? "ENV_PIPELINE" : "MULTI_SHARD";
        String tenantId = currentTenant();
        Date now = nowDate();

        List<DbInstance> resolvedInstances = new ArrayList<>();
        for (TargetSpec spec : targets) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(spec.getInstanceId(), user);
            JdbcUrlSecurityValidator.validateDbName(spec.getDbName());
            resolvedInstances.add(inst);
        }

        String baseReason = (reason != null && !reason.isBlank()) ? reason.trim() : ("批量发布：" + jobName.trim());
        String persistedReason = encodePolicyIntoReason(baseReason, policy);

        BatchReleaseJob job = new BatchReleaseJob();
        job.setTenantId(tenantId);
        job.setJobName(jobName.trim());
        job.setReleaseMode(mode);
        job.setSqlText(sqlText);
        job.setReason(persistedReason);
        job.setStatus("RUNNING");
        job.setCreatedBy(user.getUsername());
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobMapper.insert(job);

        if (job.getId() != null) {
            policyCache.put(job.getId(), policy);
        }

        List<BatchReleaseItem> items = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            TargetSpec spec = targets.get(i);
            DbInstance inst = resolvedInstances.get(i);
            String rawEnv = (spec.getEnv() != null && !spec.getEnv().isBlank()) ? spec.getEnv().trim() : inst.getEnv();
            String normEnv = normalizeSwimlaneEnv(rawEnv);
            int stage;
            if (spec.getStageOrder() != null && spec.getStageOrder() > 0) {
                stage = spec.getStageOrder();
            } else if ("ENV_PIPELINE".equals(mode)) {
                int laneOrder = resolveSwimlaneOrder(normEnv);
                stage = laneOrder > 0 ? laneOrder : (i + 1);
            } else {
                stage = 1;
            }

            BatchReleaseItem item = new BatchReleaseItem();
            item.setTenantId(tenantId);
            item.setJobId(job.getId());
            item.setStageOrder(stage);
            item.setEnv(!normEnv.isEmpty() ? normEnv : (rawEnv != null ? rawEnv : "DEV"));
            item.setInstanceId(inst.getId());
            item.setInstanceName(inst.getName());
            item.setDbName(spec.getDbName() != null ? spec.getDbName().trim() : "");
            item.setStatus("PENDING");
            item.setUpdatedAt(now);
            itemMapper.insert(item);
            items.add(item);
        }

        int minStage = items.stream()
                .mapToInt(it -> it.getStageOrder() != null ? it.getStageOrder() : 1)
                .min().orElse(1);

        List<BatchReleaseItem> initialBatch = new ArrayList<>();
        for (BatchReleaseItem item : items) {
            if ("MULTI_SHARD".equals(mode) || Objects.equals(item.getStageOrder(), minStage)) {
                initialBatch.add(item);
            }
        }
        dispatchWaveWithGovernance(job, initialBatch, items, policy, user);

        recomputeJobStatus(job, items);
        return buildJobView(job, items, policy);
    }

    public List<Map<String, Object>> listJobs(SysUser user) {
        QueryWrapper<BatchReleaseJob> qw = new QueryWrapper<BatchReleaseJob>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("created_at")
                .last("LIMIT 50");
        if (!isBatchAdminOrDba(user) && user != null && user.getUsername() != null) {
            qw.eq("created_by", user.getUsername().trim());
        }
        List<BatchReleaseJob> jobs = jobMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (jobs != null) {
            for (BatchReleaseJob j : jobs) {
                List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                        .eq("job_id", j.getId())
                        .orderByAsc("stage_order", "id"));
                syncItemStatuses(items);
                recomputeJobStatus(j, items);
                out.add(buildJobView(j, items, resolvePolicy(j)));
            }
        }
        return out;
    }

    public Map<String, Object> getJobDetail(SysUser user, Long jobId) {
        BatchReleaseJob job = requireJobInTenant(jobId);
        requireCanAccessJob(user, job, "查看");
        List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                .eq("job_id", job.getId())
                .orderByAsc("stage_order", "id"));
        syncItemStatuses(items);
        recomputeJobStatus(job, items);
        return buildJobView(job, items, resolvePolicy(job));
    }

    /**
     * 推进前阶段门禁预检：校验前置阶段全成功、浸泡观察窗口 soakMinutes、目标环境计划外结构漂移及熔断健康度
     */
    public Map<String, Object> precheckStage(SysUser user, Long jobId,
                                             Integer targetStageOrder,
                                             Integer overrideSoakMinutes,
                                             Boolean checkDrift) {
        BatchReleaseJob job = requireJobInTenant(jobId);
        requireCanAccessJob(user, job, "预检");
        List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                .eq("job_id", job.getId())
                .orderByAsc("stage_order", "id"));
        syncItemStatuses(items);

        ReleasePolicy policy = resolvePolicy(job);
        int effectiveSoak = overrideSoakMinutes != null ? Math.max(0, Math.min(overrideSoakMinutes, MAX_SOAK_MINUTES)) : policy.soakMinutes();
        boolean runDriftCheck = checkDrift == null || checkDrift;

        return evaluateStagePrecheck(job, items, targetStageOrder, effectiveSoak, policy, runDriftCheck);
    }

    /**
     * 推进多环境流水线下一阶段（强制先过前置阶段完成、浸泡窗口、目标漂移与熔断门禁）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> advancePipelineStage(SysUser user, Long jobId) {
        return advancePipelineStage(user, jobId, null, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> advancePipelineStage(SysUser user, Long jobId,
                                                    Integer overrideSoakMinutes,
                                                    Boolean skipDriftCheck) {
        BatchReleaseJob job = requireJobInTenant(jobId);
        requireCanAccessJob(user, job, "推进");
        List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                .eq("job_id", job.getId())
                .orderByAsc("stage_order", "id"));
        syncItemStatuses(items);

        ReleasePolicy policy = resolvePolicy(job);
        int effectiveSoak = overrideSoakMinutes != null ? Math.max(0, Math.min(overrideSoakMinutes, MAX_SOAK_MINUTES)) : policy.soakMinutes();
        boolean runDriftCheck = !Boolean.TRUE.equals(skipDriftCheck);

        Map<String, Object> precheck = evaluateStagePrecheck(job, items, null, effectiveSoak, policy, runDriftCheck);
        if (!Boolean.TRUE.equals(precheck.get("canProceed"))) {
            @SuppressWarnings("unchecked")
            List<String> reasons = (List<String>) precheck.get("blockingReasons");
            String msg = (reasons != null && !reasons.isEmpty())
                    ? String.join("；", reasons)
                    : "推进前门禁预检未通过，禁止推进下一阶段";
            throw new BusinessException("A0400", msg);
        }

        Integer nextStage = (Integer) precheck.get("nextStageOrder");
        List<BatchReleaseItem> wave = new ArrayList<>();
        for (BatchReleaseItem it : items) {
            if (Objects.equals(it.getStageOrder(), nextStage) && "PENDING".equalsIgnoreCase(it.getStatus())) {
                wave.add(it);
            }
        }
        dispatchWaveWithGovernance(job, wave, items, policy, user);
        recomputeJobStatus(job, items);
        return buildJobView(job, items, policy);
    }

    private Map<String, Object> evaluateStagePrecheck(BatchReleaseJob job,
                                                      List<BatchReleaseItem> items,
                                                      Integer requestedStageOrder,
                                                      int soakMinutes,
                                                      ReleasePolicy policy,
                                                      boolean runDriftCheck) {
        Integer nextStage = requestedStageOrder != null ? requestedStageOrder : items.stream()
                .filter(it -> "PENDING".equalsIgnoreCase(it.getStatus()))
                .map(BatchReleaseItem::getStageOrder)
                .filter(Objects::nonNull)
                .min(Integer::compareTo)
                .orElse(null);

        List<String> blockingReasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Object> checks = new LinkedHashMap<>();

        if (nextStage == null) {
            blockingReasons.add("所有阶段均已提交，无需继续推进");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("jobId", job.getId());
            out.put("canProceed", false);
            out.put("nextStageOrder", null);
            out.put("checks", checks);
            out.put("blockingReasons", blockingReasons);
            out.put("warnings", warnings);
            return out;
        }

        List<BatchReleaseItem> targetItems = items.stream()
                .filter(it -> Objects.equals(it.getStageOrder(), nextStage) && "PENDING".equalsIgnoreCase(it.getStatus()))
                .toList();
        String nextStageEnv = targetItems.stream()
                .map(BatchReleaseItem::getEnv)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse("STAGE-" + nextStage);

        List<BatchReleaseItem> prevItems = items.stream()
                .filter(it -> it.getStageOrder() != null && it.getStageOrder() < nextStage)
                .toList();
        Integer prevStageOrder = prevItems.stream()
                .map(BatchReleaseItem::getStageOrder)
                .filter(Objects::nonNull)
                .max(Integer::compareTo)
                .orElse(null);
        String prevStageEnv = prevStageOrder == null ? null : prevItems.stream()
                .filter(it -> Objects.equals(it.getStageOrder(), prevStageOrder))
                .map(BatchReleaseItem::getEnv)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse("STAGE-" + prevStageOrder);

        // 1. 校验前置阶段全部 EXECUTED
        List<Map<String, Object>> incomplete = new ArrayList<>();
        for (BatchReleaseItem it : prevItems) {
            if (!"EXECUTED".equalsIgnoreCase(it.getStatus())) {
                Map<String, Object> inc = new LinkedHashMap<>();
                inc.put("itemId", it.getId());
                inc.put("stageOrder", it.getStageOrder());
                inc.put("env", it.getEnv());
                inc.put("instanceName", it.getInstanceName());
                inc.put("dbName", it.getDbName());
                inc.put("status", it.getStatus());
                incomplete.add(inc);
            }
        }
        boolean prevPassed = incomplete.isEmpty();
        if (!prevPassed) {
            BatchReleaseItem firstBad = prevItems.stream()
                    .filter(it -> !"EXECUTED".equalsIgnoreCase(it.getStatus())).findFirst().orElse(null);
            blockingReasons.add("前置阶段（Stage " + (firstBad != null ? firstBad.getStageOrder() : "?")
                    + " / " + (firstBad != null ? firstBad.getInstanceName() : "-")
                    + "）尚未执行成功（当前状态：" + (firstBad != null ? firstBad.getStatus() : "-") + "），禁止推进下一环境");
        }
        Map<String, Object> prevCheck = new LinkedHashMap<>();
        prevCheck.put("passed", prevPassed);
        prevCheck.put("incompleteItems", incomplete);
        prevCheck.put("message", prevPassed ? "所有前置阶段均已执行成功" : ("存在 " + incomplete.size() + " 个前置阶段任务未完成"));
        checks.put("previousStageCompleted", prevCheck);

        // 2. 校验浸泡观察窗口 soakMinutes
        boolean soakPassed = true;
        long elapsedSeconds = 0L;
        long remainingSeconds = 0L;
        Date lastPrevCompletedAt = null;
        if (soakMinutes > 0 && !prevItems.isEmpty()) {
            for (BatchReleaseItem it : prevItems) {
                if (Objects.equals(it.getStageOrder(), prevStageOrder) && it.getUpdatedAt() != null) {
                    if (lastPrevCompletedAt == null || it.getUpdatedAt().after(lastPrevCompletedAt)) {
                        lastPrevCompletedAt = it.getUpdatedAt();
                    }
                }
            }
            if (lastPrevCompletedAt != null) {
                long requiredSec = soakMinutes * 60L;
                elapsedSeconds = Math.max(0L, (nowDate().getTime() - lastPrevCompletedAt.getTime()) / 1000L);
                if (elapsedSeconds < requiredSec) {
                    soakPassed = false;
                    remainingSeconds = requiredSec - elapsedSeconds;
                    blockingReasons.add("前置环境（" + (prevStageEnv != null ? prevStageEnv : "上一阶段")
                            + "）浸泡观察窗口尚未满足：需观察 " + soakMinutes + " 分钟，当前已观察 "
                            + (elapsedSeconds / 60L) + " 分钟，还需等待 " + remainingSeconds + " 秒");
                }
            }
        }
        Map<String, Object> soakCheck = new LinkedHashMap<>();
        soakCheck.put("passed", soakPassed);
        soakCheck.put("requiredMinutes", soakMinutes);
        soakCheck.put("elapsedMinutes", elapsedSeconds / 60L);
        soakCheck.put("elapsedSeconds", elapsedSeconds);
        soakCheck.put("remainingSeconds", remainingSeconds);
        soakCheck.put("lastPrevCompletedAt", lastPrevCompletedAt);
        soakCheck.put("message", soakPassed
                ? (soakMinutes > 0 ? ("浸泡观察期已满（" + soakMinutes + " 分钟）") : "未配置强制浸泡等待时间")
                : ("浸泡观察期剩余 " + remainingSeconds + " 秒"));
        checks.put("soakWindowSatisfied", soakCheck);

        // 3. 校验目标环境是否存在未处理的计划外结构漂移
        List<Map<String, Object>> unauthorizedDrifts = new ArrayList<>();
        if (runDriftCheck && schemaDriftRecordMapper != null) {
            String tenantId = normTenant(job.getTenantId());
            for (BatchReleaseItem target : targetItems) {
                if (target.getInstanceId() == null) continue;
                try {
                    QueryWrapper<SchemaDriftRecord> qw = new QueryWrapper<SchemaDriftRecord>()
                            .eq("tenant_id", tenantId)
                            .eq("instance_id", target.getInstanceId())
                            .orderByDesc("checked_at")
                            .orderByDesc("id")
                            .last("LIMIT 1");
                    if (target.getDbName() != null && !target.getDbName().isBlank()) {
                        qw.eq("db_name", target.getDbName());
                    }
                    SchemaDriftRecord latest = schemaDriftRecordMapper.selectOne(qw);
                    if (latest != null && Boolean.TRUE.equals(latest.getHasDrift())) {
                        String origin = SchemaDriftService.parseDriftOrigin(latest);
                        if (SchemaDriftService.ORIGIN_OUT_OF_BAND.equals(origin)) {
                            Map<String, Object> d = new LinkedHashMap<>();
                            d.put("driftRecordId", latest.getId());
                            d.put("instanceId", target.getInstanceId());
                            d.put("instanceName", target.getInstanceName());
                            d.put("dbName", target.getDbName());
                            d.put("driftOrigin", origin);
                            d.put("checkedAt", latest.getCheckedAt());
                            d.put("diffSummary", latest.getDiffSummary());
                            unauthorizedDrifts.add(d);
                            blockingReasons.add("目标环境【" + target.getInstanceName() + " / " + target.getDbName()
                                    + "】存在未处理的计划外结构漂移（记录 #" + latest.getId() + "），请先修复或确认接受基线");
                        } else if (SchemaDriftService.ORIGIN_AUTHORIZED_TICKET.equals(origin)) {
                            warnings.add("目标环境【" + target.getInstanceName() + " / " + target.getDbName()
                                    + "】存在关联已执行工单的结构差异（记录 #" + latest.getId() + "），建议及时刷新基线");
                        }
                    }
                } catch (Exception ex) {
                    log.debug("[BatchRelease] 推进前校验目标漂移跳过: {}", ex.getMessage());
                }
            }
        }
        boolean driftPassed = unauthorizedDrifts.isEmpty();
        Map<String, Object> driftCheck = new LinkedHashMap<>();
        driftCheck.put("passed", driftPassed);
        driftCheck.put("unauthorizedDrifts", unauthorizedDrifts);
        driftCheck.put("message", driftPassed ? "目标环境无未处理的计划外结构漂移"
                : ("检测到 " + unauthorizedDrifts.size() + " 个目标库存在未处理的计划外结构漂移"));
        checks.put("targetDriftFree", driftCheck);

        // 4. 校验失败熔断阈值健康度
        double failureRatePct = computeFailureRatePct(items);
        boolean circuitHealthy = failureRatePct < policy.failureThresholdPct();
        if (!circuitHealthy) {
            blockingReasons.add(String.format(Locale.ROOT,
                    "当前任务失败率 %.1f%% 已触达熔断阈值 %d%%，禁止继续推进后续阶段",
                    failureRatePct, policy.failureThresholdPct()));
        }
        Map<String, Object> cbCheck = new LinkedHashMap<>();
        cbCheck.put("passed", circuitHealthy);
        cbCheck.put("failureRatePct", Math.round(failureRatePct * 10.0d) / 10.0d);
        cbCheck.put("failureThresholdPct", policy.failureThresholdPct());
        cbCheck.put("message", circuitHealthy ? "失败率低于熔断阈值，允许推进" : "已触发失败熔断阈值保护");
        checks.put("circuitBreakerHealthy", cbCheck);

        boolean canProceed = prevPassed && soakPassed && driftPassed && circuitHealthy;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", job.getId());
        out.put("canProceed", canProceed);
        out.put("nextStageOrder", nextStage);
        out.put("nextStageEnv", nextStageEnv);
        out.put("previousStageOrder", prevStageOrder);
        out.put("previousStageEnv", prevStageEnv);
        out.put("soakMinutes", soakMinutes);
        out.put("maxConcurrency", policy.maxConcurrency());
        out.put("failureThresholdPct", policy.failureThresholdPct());
        out.put("checks", checks);
        out.put("blockingReasons", blockingReasons);
        out.put("warnings", warnings);
        return out;
    }

    /**
     * 按分片并发度上限与失败熔断阈值派发本批次工单
     */
    private void dispatchWaveWithGovernance(BatchReleaseJob job,
                                            List<BatchReleaseItem> waveItems,
                                            List<BatchReleaseItem> allItems,
                                            ReleasePolicy policy,
                                            SysUser user) {
        int dispatched = 0;
        boolean circuitBroken = false;
        for (BatchReleaseItem item : waveItems) {
            if (!"PENDING".equalsIgnoreCase(item.getStatus())) continue;
            if (circuitBroken) {
                item.setStatus("CANCELLED");
                item.setMessage("已触发失败熔断阈值（" + policy.failureThresholdPct() + "%），自动中止该分片派发");
                item.setUpdatedAt(nowDate());
                itemMapper.updateById(item);
                continue;
            }
            if (dispatched >= policy.maxConcurrency()) {
                item.setMessage("等待并发槽位（当前分片并发度上限 " + policy.maxConcurrency() + "）");
                item.setUpdatedAt(nowDate());
                itemMapper.updateById(item);
                continue;
            }
            submitItemTicket(job, item, user);
            dispatched++;

            double failRate = computeFailureRatePct(allItems);
            if (failRate >= policy.failureThresholdPct()) {
                circuitBroken = true;
                log.warn("[BatchRelease] 任务 #{} 失败率 {}% 达到熔断阈值 {}%，触发熔断停止后续派发",
                        job.getId(), failRate, policy.failureThresholdPct());
            }
        }
    }

    private void submitItemTicket(BatchReleaseJob job, BatchReleaseItem item, SysUser user) {
        try {
            String ticketReason = "[批量发布#" + job.getId() + " Stage-" + item.getStageOrder()
                    + "/" + (item.getEnv() != null ? item.getEnv() : "DEFAULT") + "] " + stripPolicyTag(job.getReason());
            SqlTicket ticket = ticketService.submitTicket(
                    user.getUsername(),
                    item.getInstanceId(),
                    item.getDbName(),
                    "SQL_AUDIT",
                    ticketReason,
                    job.getSqlText(),
                    null,
                    null,
                    null,
                    null
            );
            item.setTicketId(ticket.getId());
            item.setStatus(ticket.getStatus() != null ? ticket.getStatus() : "SUBMITTED");
            item.setMessage("已生成变更工单 #" + ticket.getId());
        } catch (Exception e) {
            item.setStatus("FAILED");
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            item.setMessage(msg.length() > 450 ? msg.substring(0, 450) : msg);
        }
        item.setUpdatedAt(nowDate());
        itemMapper.updateById(item);
    }

    private void syncItemStatuses(List<BatchReleaseItem> items) {
        if (items == null) return;
        for (BatchReleaseItem item : items) {
            if (item.getTicketId() == null) continue;
            SqlTicket t = sqlTicketMapper.selectById(item.getTicketId());
            if (t != null && t.getStatus() != null && !t.getStatus().equals(item.getStatus())) {
                item.setStatus(t.getStatus());
                item.setUpdatedAt(nowDate());
                itemMapper.updateById(item);
            }
        }
    }

    private void recomputeJobStatus(BatchReleaseJob job, List<BatchReleaseItem> items) {
        String computed = computeAggregateStatus(items);
        if (!computed.equals(job.getStatus())) {
            job.setStatus(computed);
            job.setUpdatedAt(nowDate());
            jobMapper.updateById(job);
        }
    }

    public static String computeAggregateStatus(List<BatchReleaseItem> items) {
        if (items == null || items.isEmpty()) return "COMPLETED";
        int total = items.size();
        int executed = 0;
        int failed = 0;
        for (BatchReleaseItem it : items) {
            String st = it.getStatus() != null ? it.getStatus().toUpperCase(Locale.ROOT) : "";
            if ("EXECUTED".equals(st)) executed++;
            else if ("FAILED".equals(st) || "REJECTED".equals(st) || "CANCELLED".equals(st)) failed++;
        }
        if (executed == total) return "COMPLETED";
        if (failed == total) return "FAILED";
        if (failed > 0) return "PARTIAL_FAILED";
        return "RUNNING";
    }

    public static double computeFailureRatePct(List<BatchReleaseItem> items) {
        if (items == null || items.isEmpty()) return 0.0d;
        int attempted = 0;
        int failed = 0;
        for (BatchReleaseItem it : items) {
            String st = it.getStatus() != null ? it.getStatus().toUpperCase(Locale.ROOT) : "";
            if ("PENDING".equals(st) || "CANCELLED".equals(st) || st.isEmpty()) continue;
            attempted++;
            if ("FAILED".equals(st) || "REJECTED".equals(st)) {
                failed++;
            }
        }
        if (attempted == 0) return 0.0d;
        return (failed * 100.0d) / attempted;
    }

    public static String normalizeSwimlaneEnv(String rawEnv) {
        if (rawEnv == null || rawEnv.isBlank()) return "";
        String u = rawEnv.trim().toUpperCase(Locale.ROOT);
        return switch (u) {
            case "DEV", "DEVELOPMENT" -> "DEV";
            case "TEST", "QA", "SIT" -> "TEST";
            case "UAT", "STAGING", "PRE", "PREPROD" -> "UAT";
            case "GRAY", "CANARY" -> "GRAY";
            case "PROD", "PRODUCTION" -> "PROD";
            default -> u;
        };
    }

    public static int resolveSwimlaneOrder(String env) {
        int idx = SWIMLANE_ENVS.indexOf(normalizeSwimlaneEnv(env));
        return idx >= 0 ? (idx + 1) : 0;
    }

    private static String swimlaneLabel(String env) {
        return switch (env) {
            case "DEV" -> "开发环境";
            case "TEST" -> "测试环境";
            case "UAT" -> "验收环境";
            case "GRAY" -> "灰度环境";
            case "PROD" -> "生产环境";
            default -> env;
        };
    }

    private List<Map<String, Object>> buildSwimlanes(List<BatchReleaseItem> items, ReleasePolicy policy) {
        Map<String, List<BatchReleaseItem>> grouped = new LinkedHashMap<>();
        for (String lane : SWIMLANE_ENVS) {
            grouped.put(lane, new ArrayList<>());
        }
        for (BatchReleaseItem it : items) {
            String norm = normalizeSwimlaneEnv(it.getEnv());
            if (norm.isEmpty()) {
                int ord = it.getStageOrder() != null ? it.getStageOrder() : 1;
                norm = (ord >= 1 && ord <= SWIMLANE_ENVS.size()) ? SWIMLANE_ENVS.get(ord - 1) : ("STAGE-" + ord);
            }
            grouped.computeIfAbsent(norm, k -> new ArrayList<>()).add(it);
        }

        List<Map<String, Object>> lanes = new ArrayList<>();
        int laneIdx = 0;
        for (Map.Entry<String, List<BatchReleaseItem>> e : grouped.entrySet()) {
            laneIdx++;
            String env = e.getKey();
            List<BatchReleaseItem> laneItems = e.getValue();
            long execCnt = laneItems.stream().filter(i -> "EXECUTED".equalsIgnoreCase(i.getStatus())).count();
            long failCnt = laneItems.stream().filter(i -> "FAILED".equalsIgnoreCase(i.getStatus())
                    || "REJECTED".equalsIgnoreCase(i.getStatus()) || "CANCELLED".equalsIgnoreCase(i.getStatus())).count();
            long pendCnt = laneItems.stream().filter(i -> "PENDING".equalsIgnoreCase(i.getStatus())).count();
            String laneStatus;
            if (laneItems.isEmpty()) laneStatus = "EMPTY";
            else if (execCnt == laneItems.size()) laneStatus = "EXECUTED";
            else if (failCnt > 0) laneStatus = "FAILED";
            else if (pendCnt == laneItems.size()) laneStatus = "PENDING";
            else laneStatus = "RUNNING";

            Date lastUpdated = laneItems.stream()
                    .map(BatchReleaseItem::getUpdatedAt)
                    .filter(Objects::nonNull)
                    .max(Date::compareTo)
                    .orElse(null);

            Map<String, Object> lane = new LinkedHashMap<>();
            lane.put("env", env);
            lane.put("label", swimlaneLabel(env));
            lane.put("stageOrder", resolveSwimlaneOrder(env) > 0 ? resolveSwimlaneOrder(env) : laneIdx);
            lane.put("status", laneStatus);
            lane.put("itemCount", laneItems.size());
            lane.put("executedCount", execCnt);
            lane.put("failedCount", failCnt);
            lane.put("pendingCount", pendCnt);
            lane.put("lastUpdatedAt", lastUpdated);
            lane.put("soakMinutes", policy.soakMinutes());
            lane.put("items", laneItems);
            lanes.add(lane);
        }
        return lanes;
    }

    private Map<String, Object> buildJobView(BatchReleaseJob job, List<BatchReleaseItem> items, ReleasePolicy policy) {
        long executed = items.stream().filter(i -> "EXECUTED".equalsIgnoreCase(i.getStatus())).count();
        long pending = items.stream().filter(i -> "PENDING".equalsIgnoreCase(i.getStatus())).count();
        double failureRatePct = Math.round(computeFailureRatePct(items) * 10.0d) / 10.0d;
        boolean circuitBroken = failureRatePct >= policy.failureThresholdPct();
        boolean canAdvance = pending > 0 && !circuitBroken && isNextStageReady(items);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", job.getId());
        map.put("jobName", job.getJobName());
        map.put("releaseMode", job.getReleaseMode());
        map.put("sqlText", job.getSqlText());
        map.put("reason", stripPolicyTag(job.getReason()));
        map.put("status", job.getStatus());
        map.put("createdBy", job.getCreatedBy());
        map.put("createdAt", job.getCreatedAt());
        map.put("updatedAt", job.getUpdatedAt());
        map.put("totalCount", items.size());
        map.put("executedCount", executed);
        map.put("pendingCount", pending);
        map.put("canAdvance", canAdvance);
        map.put("soakMinutes", policy.soakMinutes());
        map.put("maxConcurrency", policy.maxConcurrency());
        map.put("failureThresholdPct", policy.failureThresholdPct());
        map.put("failureRatePct", failureRatePct);
        map.put("circuitBroken", circuitBroken);
        map.put("swimlanes", buildSwimlanes(items, policy));
        map.put("items", items);
        return map;
    }

    private ReleasePolicy validateAndNormalizePolicy(Integer soakMinutes, Integer maxConcurrency, Integer failureThresholdPct) {
        int soak = soakMinutes != null ? soakMinutes : DEFAULT_SOAK_MINUTES;
        if (soak < 0 || soak > MAX_SOAK_MINUTES) {
            throw new BusinessException("A0400", "浸泡观察窗口 soakMinutes 必须在 0 至 " + MAX_SOAK_MINUTES + " 分钟之间");
        }
        int conc = maxConcurrency != null ? maxConcurrency : DEFAULT_MAX_CONCURRENCY;
        if (conc < 1 || conc > MAX_CONCURRENCY_LIMIT) {
            throw new BusinessException("A0400", "分片并发度 maxConcurrency 必须在 1 至 " + MAX_CONCURRENCY_LIMIT + " 之间");
        }
        int failPct = failureThresholdPct != null ? failureThresholdPct : DEFAULT_FAILURE_THRESHOLD_PCT;
        if (failPct < 1 || failPct > 100) {
            throw new BusinessException("A0400", "失败熔断阈值 failureThresholdPct 必须在 1 至 100 之间");
        }
        return new ReleasePolicy(soak, conc, failPct);
    }

    private ReleasePolicy resolvePolicy(BatchReleaseJob job) {
        if (job == null) {
            return new ReleasePolicy(DEFAULT_SOAK_MINUTES, DEFAULT_MAX_CONCURRENCY, DEFAULT_FAILURE_THRESHOLD_PCT);
        }
        if (job.getId() != null && policyCache.containsKey(job.getId())) {
            return policyCache.get(job.getId());
        }
        if (job.getReason() != null) {
            Matcher m = POLICY_TAG_PATTERN.matcher(job.getReason());
            if (m.find()) {
                return new ReleasePolicy(
                        Integer.parseInt(m.group(1)),
                        Integer.parseInt(m.group(2)),
                        Integer.parseInt(m.group(3))
                );
            }
        }
        return new ReleasePolicy(DEFAULT_SOAK_MINUTES, DEFAULT_MAX_CONCURRENCY, DEFAULT_FAILURE_THRESHOLD_PCT);
    }

    private static String encodePolicyIntoReason(String baseReason, ReleasePolicy p) {
        String tag = "[policy:soak=" + p.soakMinutes() + ",conc=" + p.maxConcurrency() + ",failPct=" + p.failureThresholdPct() + "]";
        String clean = stripPolicyTag(baseReason);
        int maxBase = Math.max(0, 495 - tag.length());
        if (clean.length() > maxBase) {
            clean = clean.substring(0, maxBase);
        }
        return (clean.isEmpty() ? "" : clean + " ") + tag;
    }

    private static String stripPolicyTag(String reason) {
        if (reason == null) return "";
        return POLICY_TAG_PATTERN.matcher(reason).replaceAll("").trim();
    }

    private BatchReleaseJob requireJobInTenant(Long jobId) {
        BatchReleaseJob job = jobMapper.selectById(jobId);
        if (job == null || !currentTenant().equals(normTenant(job.getTenantId()))) {
            throw new BusinessException("A0404", "批量发布任务不存在: #" + jobId);
        }
        return job;
    }

    private boolean isBatchAdminOrDba(SysUser user) {
        if (user == null || user.getRole() == null) return false;
        String r = user.getRole().toUpperCase(Locale.ROOT);
        return r.contains("ADMIN") || r.contains("SUPER_ADMIN") || r.contains("DBA");
    }

    private void requireCanAccessJob(SysUser user, BatchReleaseJob job, String action) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (isBatchAdminOrDba(user)) {
            return;
        }
        String uname = user.getUsername() != null ? user.getUsername().trim() : "";
        if (job.getCreatedBy() != null && job.getCreatedBy().trim().equalsIgnoreCase(uname)) {
            return;
        }
        throw new BusinessException("A0403", "无权" + action + "他人发起的批量发布任务");
    }

    private static boolean isNextStageReady(List<BatchReleaseItem> items) {
        Integer nextStage = items.stream()
                .filter(i -> "PENDING".equalsIgnoreCase(i.getStatus()))
                .map(BatchReleaseItem::getStageOrder)
                .filter(Objects::nonNull)
                .min(Integer::compareTo)
                .orElse(null);
        if (nextStage == null) return false;
        return items.stream()
                .filter(i -> i.getStageOrder() != null && i.getStageOrder() < nextStage)
                .allMatch(i -> "EXECUTED".equalsIgnoreCase(i.getStatus()));
    }

    private Date nowDate() {
        return Date.from(clock.instant());
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }

    private static String normTenant(String tid) {
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
