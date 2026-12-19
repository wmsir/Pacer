package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.BatchReleaseItemMapper;
import com.wmdb.mapper.BatchReleaseJobMapper;
import com.wmdb.mapper.SqlTicketMapper;
import com.wmdb.model.BatchReleaseItem;
import com.wmdb.model.BatchReleaseJob;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * 多库批量变更与多环境逐级发布服务（F14）
 * <p>
 * 支持两种模式：
 * <ul>
 *   <li><b>MULTI_SHARD</b>：同一份变更脚本批量派发至多个分库/实例并行走工单审核执行；</li>
 *   <li><b>ENV_PIPELINE</b>：按阶段顺序（如 1=DEV → 2=TEST → 3=PROD）逐级推进，仅当前置阶段全部 EXECUTED 后才放行下一环境工单。</li>
 * </ul>
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchReleaseService {

    private final BatchReleaseJobMapper jobMapper;
    private final BatchReleaseItemMapper itemMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final DbInstanceService dbInstanceService;
    private final TicketService ticketService;

    @Data
    public static class TargetSpec {
        private Long instanceId;
        private String dbName;
        private Integer stageOrder;
        private String env;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> createBatchJob(SysUser user, String jobName, String releaseMode,
                                              String sqlText, String reason, List<TargetSpec> targets) {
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

        String mode = "ENV_PIPELINE".equalsIgnoreCase(releaseMode) ? "ENV_PIPELINE" : "MULTI_SHARD";
        String tenantId = currentTenant();
        Date now = new Date();

        // 先校验所有目标实例访问权限与库名合法性
        List<DbInstance> resolvedInstances = new ArrayList<>();
        for (TargetSpec spec : targets) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(spec.getInstanceId(), user);
            JdbcUrlSecurityValidator.validateDbName(spec.getDbName());
            resolvedInstances.add(inst);
        }

        BatchReleaseJob job = new BatchReleaseJob();
        job.setTenantId(tenantId);
        job.setJobName(jobName.trim());
        job.setReleaseMode(mode);
        job.setSqlText(sqlText);
        job.setReason(reason != null && !reason.isBlank() ? reason.trim() : ("批量发布：" + jobName.trim()));
        job.setStatus("RUNNING");
        job.setCreatedBy(user.getUsername());
        job.setCreatedAt(now);
        job.setUpdatedAt(now);
        jobMapper.insert(job);

        List<BatchReleaseItem> items = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            TargetSpec spec = targets.get(i);
            DbInstance inst = resolvedInstances.get(i);
            int stage = (spec.getStageOrder() != null && spec.getStageOrder() > 0)
                    ? spec.getStageOrder()
                    : ("ENV_PIPELINE".equals(mode) ? (i + 1) : 1);
            BatchReleaseItem item = new BatchReleaseItem();
            item.setTenantId(tenantId);
            item.setJobId(job.getId());
            item.setStageOrder(stage);
            item.setEnv(spec.getEnv() != null && !spec.getEnv().isBlank() ? spec.getEnv().trim() : inst.getEnv());
            item.setInstanceId(inst.getId());
            item.setInstanceName(inst.getName());
            item.setDbName(spec.getDbName() != null ? spec.getDbName().trim() : "");
            item.setStatus("PENDING");
            item.setUpdatedAt(now);
            itemMapper.insert(item);
            items.add(item);
        }

        // 确定首批需要立即提交工单的阶段
        int minStage = items.stream().mapToInt(it -> it.getStageOrder() != null ? it.getStageOrder() : 1).min().orElse(1);
        for (BatchReleaseItem item : items) {
            boolean submitNow = "MULTI_SHARD".equals(mode) || Objects.equals(item.getStageOrder(), minStage);
            if (submitNow) {
                submitItemTicket(job, item, user);
            }
        }

        recomputeJobStatus(job, items);
        return buildJobView(job, items);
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
        for (BatchReleaseJob j : jobs) {
            List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                    .eq("job_id", j.getId())
                    .orderByAsc("stage_order", "id"));
            syncItemStatuses(items);
            recomputeJobStatus(j, items);
            out.add(buildJobView(j, items));
        }
        return out;
    }

    public Map<String, Object> getJobDetail(SysUser user, Long jobId) {
        BatchReleaseJob job = jobMapper.selectById(jobId);
        if (job == null) {
            throw new BusinessException("A0404", "批量发布任务不存在: #" + jobId);
        }
        requireCanAccessJob(user, job, "查看");
        List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                .eq("job_id", job.getId())
                .orderByAsc("stage_order", "id"));
        syncItemStatuses(items);
        recomputeJobStatus(job, items);
        return buildJobView(job, items);
    }

    /**
     * 推进多环境流水线下一阶段（仅当前置阶段全部 EXECUTED 时允许放行）
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> advancePipelineStage(SysUser user, Long jobId) {
        BatchReleaseJob job = jobMapper.selectById(jobId);
        if (job == null) {
            throw new BusinessException("A0404", "批量发布任务不存在: #" + jobId);
        }
        requireCanAccessJob(user, job, "推进");
        List<BatchReleaseItem> items = itemMapper.selectList(new QueryWrapper<BatchReleaseItem>()
                .eq("job_id", job.getId())
                .orderByAsc("stage_order", "id"));
        syncItemStatuses(items);

        Integer nextPendingStage = items.stream()
                .filter(it -> "PENDING".equalsIgnoreCase(it.getStatus()))
                .map(BatchReleaseItem::getStageOrder)
                .filter(Objects::nonNull)
                .min(Integer::compareTo)
                .orElse(null);
        if (nextPendingStage == null) {
            throw new BusinessException("A0400", "所有阶段均已提交，无需继续推进");
        }

        // 检查所有前置阶段是否全部 EXECUTED
        for (BatchReleaseItem it : items) {
            if (it.getStageOrder() != null && it.getStageOrder() < nextPendingStage) {
                if (!"EXECUTED".equalsIgnoreCase(it.getStatus())) {
                    throw new BusinessException("A0400", "前置阶段（Stage " + it.getStageOrder()
                            + " / " + it.getInstanceName() + "）尚未执行成功（当前状态：" + it.getStatus() + "），禁止推进下一环境");
                }
            }
        }

        for (BatchReleaseItem it : items) {
            if (Objects.equals(it.getStageOrder(), nextPendingStage) && "PENDING".equalsIgnoreCase(it.getStatus())) {
                submitItemTicket(job, it, user);
            }
        }
        recomputeJobStatus(job, items);
        return buildJobView(job, items);
    }

    private void submitItemTicket(BatchReleaseJob job, BatchReleaseItem item, SysUser user) {
        try {
            String ticketReason = "[批量发布#" + job.getId() + " Stage-" + item.getStageOrder() + "] " + job.getReason();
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
        item.setUpdatedAt(new Date());
        itemMapper.updateById(item);
    }

    private void syncItemStatuses(List<BatchReleaseItem> items) {
        for (BatchReleaseItem item : items) {
            if (item.getTicketId() == null) continue;
            SqlTicket t = sqlTicketMapper.selectById(item.getTicketId());
            if (t != null && t.getStatus() != null && !t.getStatus().equals(item.getStatus())) {
                item.setStatus(t.getStatus());
                item.setUpdatedAt(new Date());
                itemMapper.updateById(item);
            }
        }
    }

    private void recomputeJobStatus(BatchReleaseJob job, List<BatchReleaseItem> items) {
        String computed = computeAggregateStatus(items);
        if (!computed.equals(job.getStatus())) {
            job.setStatus(computed);
            job.setUpdatedAt(new Date());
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

    private Map<String, Object> buildJobView(BatchReleaseJob job, List<BatchReleaseItem> items) {
        long executed = items.stream().filter(i -> "EXECUTED".equalsIgnoreCase(i.getStatus())).count();
        long pending = items.stream().filter(i -> "PENDING".equalsIgnoreCase(i.getStatus())).count();
        boolean canAdvance = "ENV_PIPELINE".equalsIgnoreCase(job.getReleaseMode()) && pending > 0 && isNextStageReady(items);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", job.getId());
        map.put("jobName", job.getJobName());
        map.put("releaseMode", job.getReleaseMode());
        map.put("sqlText", job.getSqlText());
        map.put("reason", job.getReason());
        map.put("status", job.getStatus());
        map.put("createdBy", job.getCreatedBy());
        map.put("createdAt", job.getCreatedAt());
        map.put("updatedAt", job.getUpdatedAt());
        map.put("totalCount", items.size());
        map.put("executedCount", executed);
        map.put("canAdvance", canAdvance);
        map.put("items", items);
        return map;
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

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
