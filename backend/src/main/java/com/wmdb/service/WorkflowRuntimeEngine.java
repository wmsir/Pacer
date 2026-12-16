package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.event.TicketNotificationEvent;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * 真正由审批流模板配置驱动的运行时审批引擎（B7 / F3）
 * <p>
 * 彻底替代早期按模板名称包含“三级/四级”硬编码判断审批阶段的逻辑：
 * 1. 从 {@link WorkflowTemplate#getNodeConfig()} 与排他网关参数实时实例化任意 1..N 级 {@link TicketApprovalStage}；
 * 2. 每级支持按角色（ROLE）、指定审批人（USER）、资源组开发负责人（RG_DEV_LEAD）、资源组 DBA 负责人（RG_DBA_LEAD）或系统自动放行（SYSTEM）；
 * 3. 原生支持或签（ORSIGN）、会签（COUNTERSIGN/AND）与顺签（SEQUENTIAL）；
 * 4. 终审通过/驳回/终止/撤回时统一清理 Flowable 流程实例，杜绝 ACT_RU_* 孤儿流程堆积（B7）；
 * 5. 内置 SLA 超时定时巡检：75% 时长发送催审提醒，100% 超时自动升级至目标升级角色/责任人（F3）。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkflowRuntimeEngine {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final TicketApprovalStageMapper stageMapper;
    private final WorkflowTemplateMapper workflowTemplateMapper;
    private final SysUserMapper sysUserMapper;
    private final ResourceGroupMapper resourceGroupMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final TicketOperationLogMapper ticketOperationLogMapper;
    private final UserDisplayNameService userDisplayNameService;
    private final ObjectMapper objectMapper;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired(required = false)
    private RuntimeService runtimeService;

    @Autowired(required = false)
    private TaskService taskService;

    /**
     * 解析模板配置为有序的阶段蓝图（支持静态多级节点与条件排他网关）。
     */
    public List<StageBlueprint> resolveStageBlueprints(WorkflowTemplate template, int affectRows, boolean hasDdl) {
        List<StageBlueprint> result = new ArrayList<>();
        if (template != null && template.getNodeConfig() != null && !template.getNodeConfig().isBlank()) {
            try {
                JsonNode arr = objectMapper.readTree(template.getNodeConfig());
                if (arr != null && arr.isArray()) {
                    for (JsonNode n : arr) {
                        if (n == null || !n.isObject()) continue;
                        String role = text(n, "role", "").toUpperCase(Locale.ROOT);
                        if ("SERVICE".equals(role) || "END".equals(role) || "EXECUTE".equals(role)) {
                            continue;
                        }
                        if ("GATEWAY".equals(role)) {
                            StageBlueprint gwStage = resolveGatewayBranch(template, affectRows, hasDdl);
                            if (gwStage != null) result.add(gwStage);
                            continue;
                        }
                        String nodeName = text(n, "nodeName", text(n, "name", "审批节点"));
                        String approverType = text(n, "approverType", "").toUpperCase(Locale.ROOT);
                        String approverValue = text(n, "approverValue", text(n, "approverUsers", ""));
                        if (approverType.isEmpty()) {
                            if ("SYSTEM".equals(role)) {
                                approverType = "SYSTEM";
                                approverValue = "SYSTEM";
                            } else if ("RG_DEV_LEAD".equals(role) || "RG_DBA_LEAD".equals(role)) {
                                approverType = role;
                                approverValue = role;
                            } else if (!approverValue.isEmpty() && role.isEmpty()) {
                                approverType = "USER";
                            } else {
                                approverType = "ROLE";
                                approverValue = role.isEmpty() ? "DEV_LEAD" : role;
                            }
                        } else if ("ROLE".equals(approverType) && approverValue.isEmpty()) {
                            approverValue = role.isEmpty() ? "DEV_LEAD" : role;
                        }
                        String approvalMode = normalizeApprovalMode(text(n, "approvalMode", "ORSIGN"));
                        int timeoutMinutes = intVal(n, "timeoutMinutes", 0);
                        String escalateRole = text(n, "escalateToRole", "ADMIN");
                        String escalateUser = text(n, "escalateToUser", "");

                        result.add(StageBlueprint.builder()
                                .stageName(nodeName)
                                .approverType(approverType)
                                .approverValue(approverValue)
                                .approvalMode(approvalMode)
                                .timeoutMinutes(Math.max(0, timeoutMinutes))
                                .escalateToRole(escalateRole)
                                .escalateToUser(escalateUser)
                                .build());
                    }
                }
            } catch (Exception e) {
                log.warn("Parse workflow template nodeConfig failed (templateId={}): {}", template.getId(), e.getMessage());
            }
        }
        if (result.isEmpty()) {
            StageBlueprint fallback = resolveGatewayBranch(template, affectRows, hasDdl);
            result.add(fallback);
        }
        return result;
    }

    private StageBlueprint resolveGatewayBranch(WorkflowTemplate template, int affectRows, boolean hasDdl) {
        int threshold = (template != null && template.getAffectRowsThreshold() != null && template.getAffectRowsThreshold() > 0)
                ? template.getAffectRowsThreshold() : 1000;
        String dim = (template != null && template.getConditionDimension() != null)
                ? template.getConditionDimension() : "AFFECT_ROWS";
        String highRole = (template != null && template.getHighRiskRole() != null && !template.getHighRiskRole().isBlank())
                ? template.getHighRiskRole().trim().toUpperCase(Locale.ROOT) : "DBA";
        String lowRole = (template != null && template.getLowRiskRole() != null && !template.getLowRiskRole().isBlank())
                ? template.getLowRiskRole().trim().toUpperCase(Locale.ROOT) : "DEV_LEAD";

        boolean highRisk = "CHANGE_TYPE".equalsIgnoreCase(dim) ? hasDdl
                : ("COMPOSITE".equalsIgnoreCase(dim) ? (affectRows > threshold || hasDdl) : affectRows > threshold);
        String chosenRole = highRisk ? highRole : lowRole;
        String stageName = switch (chosenRole) {
            case "DBA" -> highRisk ? "核心 DBA 安全复核 (高危分支)" : "核心 DBA 安全复核";
            case "ADMIN", "SUPER_ADMIN" -> "系统管理员终审 (高危分支)";
            case "AUDITOR" -> "安全合规审计复核";
            default -> "业务开发组长初审 (常规分支)";
        };
        return StageBlueprint.builder()
                .stageName(stageName)
                .approverType("ROLE")
                .approverValue(chosenRole)
                .approvalMode("ORSIGN")
                .timeoutMinutes(0)
                .escalateToRole("ADMIN")
                .escalateToUser("")
                .build();
    }

    /**
     * 为工单初始化真实审批阶段记录并激活第一个人工审批节点。
     */
    public List<TicketApprovalStage> initializeStages(SqlTicket ticket, WorkflowTemplate template,
                                                      DbInstance instance, int affectRows, boolean hasDdl) {
        if (ticket == null || ticket.getId() == null) return Collections.emptyList();
        stageMapper.delete(new QueryWrapper<TicketApprovalStage>().eq("ticket_id", ticket.getId()));

        List<StageBlueprint> blueprints = resolveStageBlueprints(template, affectRows, hasDdl);
        String tenantId = resolveTenant();
        Date now = new Date();
        boolean activatedFirstHuman = false;
        List<TicketApprovalStage> created = new ArrayList<>();

        int order = 0;
        for (StageBlueprint bp : blueprints) {
            order++;
            boolean isSystemAuto = "SYSTEM".equalsIgnoreCase(bp.getApproverType());
            List<String> candidates = isSystemAuto
                    ? List.of("SYSTEM")
                    : resolveCandidateUsernames(bp.getApproverType(), bp.getApproverValue(), instance);

            String status;
            Date activatedAt = null;
            Date completedAt = null;
            if (isSystemAuto && !activatedFirstHuman) {
                status = "AUTO_PASSED";
                activatedAt = now;
                completedAt = now;
            } else if (!activatedFirstHuman) {
                status = "ACTIVE";
                activatedAt = now;
                activatedFirstHuman = true;
            } else {
                status = "PENDING";
            }

            TicketApprovalStage stage = TicketApprovalStage.builder()
                    .tenantId(tenantId)
                    .ticketId(ticket.getId())
                    .stageOrder(order)
                    .stageName(bp.getStageName())
                    .approverType(bp.getApproverType())
                    .approverValue(bp.getApproverValue())
                    .approvalMode(bp.getApprovalMode())
                    .requiredApprovers(writeJsonList(candidates))
                    .approvedBy(isSystemAuto ? writeJsonList(List.of("SYSTEM")) : "[]")
                    .status(status)
                    .timeoutMinutes(bp.getTimeoutMinutes())
                    .escalateToRole(bp.getEscalateToRole())
                    .escalateToUser(bp.getEscalateToUser())
                    .activatedAt(activatedAt)
                    .completedAt(completedAt)
                    .lastComment(isSystemAuto ? "系统预检网关自动放行" : null)
                    .build();
            stageMapper.insert(stage);
            created.add(stage);
        }
        return created;
    }

    public List<TicketApprovalStage> listStages(Long ticketId) {
        if (ticketId == null) return Collections.emptyList();
        List<TicketApprovalStage> list = stageMapper.selectList(
                new QueryWrapper<TicketApprovalStage>()
                        .eq("ticket_id", ticketId)
                        .orderByAsc("stage_order"));
        return list != null ? list : Collections.emptyList();
    }

    /**
     * 确保工单拥有运行时阶段记录（兼容 V4 升级前已创建的历史工单）。
     */
    public List<TicketApprovalStage> ensureStagesForTicket(SqlTicket ticket, SqlTicketDetail detail, DbInstance instance) {
        List<TicketApprovalStage> existing = listStages(ticket.getId());
        if (!existing.isEmpty()) {
            return existing;
        }
        WorkflowTemplate tpl = ticket.getWorkflowTemplateId() != null
                ? workflowTemplateMapper.selectById(ticket.getWorkflowTemplateId()) : null;
        int affectRows = detail != null && detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 0;
        String sql = detail != null && detail.getSqlText() != null ? detail.getSqlText().toUpperCase(Locale.ROOT) : "";
        boolean hasDdl = "DDL".equalsIgnoreCase(ticket.getType()) || "DDL_CHANGE".equalsIgnoreCase(ticket.getType())
                || sql.contains("CREATE ") || sql.contains("ALTER ") || sql.contains("DROP ") || sql.contains("TRUNCATE ");
        return initializeStages(ticket, tpl, instance, affectRows, hasDdl);
    }

    public TicketApprovalStage findActiveStage(List<TicketApprovalStage> stages) {
        if (stages == null) return null;
        for (TicketApprovalStage s : stages) {
            if ("ACTIVE".equalsIgnoreCase(s.getStatus()) || "ESCALATED".equalsIgnoreCase(s.getStatus())) {
                return s;
            }
        }
        return null;
    }

    public boolean canOperatorApproveStage(TicketApprovalStage stage, SysUser operator,
                                           List<String> opRoles, DbInstance instance) {
        if (stage == null || operator == null) return false;
        // 超级管理员拥有跨阶段兜底审批权限
        if (hasAnyRole(opRoles, "ADMIN", "SUPER_ADMIN")) {
            return true;
        }
        String opUser = operator.getUsername() != null ? operator.getUsername().trim() : "";
        String type = stage.getApproverType() != null ? stage.getApproverType().toUpperCase(Locale.ROOT) : "ROLE";
        String val = stage.getApproverValue() != null ? stage.getApproverValue().trim() : "";

        // 已超时升级的节点允许目标升级角色/升级人审批
        if ("ESCALATED".equalsIgnoreCase(stage.getStatus())) {
            if (stage.getEscalateToUser() != null && !stage.getEscalateToUser().isBlank()
                    && opUser.equalsIgnoreCase(stage.getEscalateToUser().trim())) {
                return true;
            }
            if (stage.getEscalateToRole() != null && !stage.getEscalateToRole().isBlank()
                    && hasAnyRole(opRoles, stage.getEscalateToRole().trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }

        return switch (type) {
            case "USER" -> parseCsvOrJsonNames(val).stream().anyMatch(u -> u.equalsIgnoreCase(opUser));
            case "RG_DEV_LEAD" -> resolveResourceGroupLeadUsernames(instance, true).stream().anyMatch(u -> u.equalsIgnoreCase(opUser))
                    || hasAnyRole(opRoles, "DEV_LEAD", "LEAD");
            case "RG_DBA_LEAD" -> resolveResourceGroupLeadUsernames(instance, false).stream().anyMatch(u -> u.equalsIgnoreCase(opUser))
                    || hasAnyRole(opRoles, "DBA");
            case "ROLE" -> {
                String req = val.isEmpty() ? "DEV_LEAD" : val.toUpperCase(Locale.ROOT);
                if ("DEV_LEAD".equals(req)) {
                    yield hasAnyRole(opRoles, "DEV_LEAD", "LEAD", "DBA");
                }
                yield hasAnyRole(opRoles, req);
            }
            default -> false;
        };
    }

    /**
     * 推进工单审批阶段（完整支持或签 ORSIGN、会签 COUNTERSIGN/AND、顺签 SEQUENTIAL 与防同一人连批多阶段）。
     */
    public StageAdvanceResult advanceStage(SqlTicket ticket, SqlTicketDetail detail, DbInstance instance,
                                           SysUser operator, List<String> opRoles, String comment) {
        List<TicketApprovalStage> stages = ensureStagesForTicket(ticket, detail, instance);
        TicketApprovalStage active = findActiveStage(stages);
        if (active == null) {
            return StageAdvanceResult.builder()
                    .stageName("审批终审节点")
                    .stageCompleted(true)
                    .allStagesCompleted(true)
                    .build();
        }

        if (!canOperatorApproveStage(active, operator, opRoles, instance)) {
            throw new BusinessException("A0301",
                    "权限不足：当前审批阶段【" + active.getStageName() + "】要求【"
                            + formatApproverRequirement(active) + "】审核");
        }

        String opUsername = operator.getUsername() != null ? operator.getUsername().trim() : "";
        boolean isMultiHumanStage = stages.stream().filter(s -> !"SYSTEM".equalsIgnoreCase(s.getApproverType())).count() > 1;
        if (isMultiHumanStage) {
            for (TicketApprovalStage s : stages) {
                if (!Objects.equals(s.getId(), active.getId()) && "APPROVED".equalsIgnoreCase(s.getStatus())) {
                    List<String> prevApprovers = readJsonList(s.getApprovedBy());
                    if (prevApprovers.stream().anyMatch(u -> u.equalsIgnoreCase(opUsername))) {
                        throw new BusinessException("A0301",
                                "多级审批严禁同一审批人在同一流程中连续审批多个阶段，请交由其他授权审批人审核");
                    }
                }
            }
        }

        List<String> approvedBy = new ArrayList<>(readJsonList(active.getApprovedBy()));
        if (approvedBy.stream().anyMatch(u -> u.equalsIgnoreCase(opUsername))) {
            throw new BusinessException("A0400", "您已在当前阶段【" + active.getStageName() + "】完成过审批，无需重复操作");
        }
        approvedBy.add(opUsername);
        active.setApprovedBy(writeJsonList(approvedBy));
        active.setLastComment(comment);

        // 会签（COUNTERSIGN / AND）判定：必须全部候选审批人签字后才完成本阶段
        boolean isCountersign = "COUNTERSIGN".equalsIgnoreCase(active.getApprovalMode())
                || "AND".equalsIgnoreCase(active.getApprovalMode());
        if (isCountersign) {
            List<String> required = readJsonList(active.getRequiredApprovers());
            List<String> waiting = new ArrayList<>();
            for (String reqUser : required) {
                if (approvedBy.stream().noneMatch(u -> u.equalsIgnoreCase(reqUser))) {
                    waiting.add(reqUser);
                }
            }
            if (!waiting.isEmpty()) {
                stageMapper.updateById(active);
                return StageAdvanceResult.builder()
                        .stageName(active.getStageName())
                        .stageCompleted(false)
                        .allStagesCompleted(false)
                        .countersignPendingCount(waiting.size())
                        .waitingApprovers(waiting)
                        .build();
            }
        }

        // 当前阶段已完成
        Date now = new Date();
        active.setStatus("APPROVED");
        active.setCompletedAt(now);
        stageMapper.updateById(active);

        // 查找并激活下一个待审批阶段（自动跳过 SYSTEM 节点）
        TicketApprovalStage nextHuman = null;
        for (TicketApprovalStage s : stages) {
            if (s.getStageOrder() != null && active.getStageOrder() != null && s.getStageOrder() > active.getStageOrder()) {
                if ("SYSTEM".equalsIgnoreCase(s.getApproverType())) {
                    s.setStatus("AUTO_PASSED");
                    s.setActivatedAt(now);
                    s.setCompletedAt(now);
                    stageMapper.updateById(s);
                } else {
                    s.setStatus("ACTIVE");
                    s.setActivatedAt(now);
                    stageMapper.updateById(s);
                    nextHuman = s;
                    break;
                }
            }
        }

        return StageAdvanceResult.builder()
                .stageName(active.getStageName())
                .stageCompleted(true)
                .allStagesCompleted(nextHuman == null)
                .nextStageName(nextHuman != null ? nextHuman.getStageName() : null)
                .nextStage(nextHuman)
                .build();
    }

    /**
     * 驳回或终止工单时将未完成阶段标记为 REJECTED / CANCELLED，并清理 Flowable 流程实例（B7）。
     */
    public void markStagesClosed(SqlTicket ticket, String terminalStageStatus, String comment) {
        if (ticket == null || ticket.getId() == null) return;
        List<TicketApprovalStage> stages = listStages(ticket.getId());
        Date now = new Date();
        for (TicketApprovalStage s : stages) {
            if ("ACTIVE".equalsIgnoreCase(s.getStatus()) || "ESCALATED".equalsIgnoreCase(s.getStatus())) {
                s.setStatus(terminalStageStatus);
                s.setCompletedAt(now);
                s.setLastComment(comment);
                stageMapper.updateById(s);
            } else if ("PENDING".equalsIgnoreCase(s.getStatus())) {
                s.setStatus("CANCELLED");
                stageMapper.updateById(s);
            }
        }
        completeOrCleanupFlowable(ticket, comment);
    }

    /**
     * B7: 终结或清理 Flowable 运行态流程实例，防止 ACT_RU_* 运行表无限增长。
     */
    public void completeOrCleanupFlowable(SqlTicket ticket, String reason) {
        if (ticket == null || ticket.getFlowInstanceId() == null || ticket.getFlowInstanceId().isBlank()) {
            return;
        }
        String piId = ticket.getFlowInstanceId();
        try {
            if (taskService != null) {
                List<Task> tasks = taskService.createTaskQuery().processInstanceId(piId).list();
                if (tasks != null) {
                    for (Task t : tasks) {
                        try {
                            taskService.complete(t.getId());
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            if (runtimeService != null) {
                long remaining = runtimeService.createProcessInstanceQuery().processInstanceId(piId).count();
                if (remaining > 0) {
                    runtimeService.deleteProcessInstance(piId, reason != null ? reason : "工单流程已结束");
                }
            }
        } catch (Exception e) {
            log.debug("Cleanup Flowable process instance {} skipped: {}", piId, e.getMessage());
        }
    }

    /**
     * F3: SLA 超时提醒与自动升级定时巡检（每 60 秒执行一次）。
     */
    @Scheduled(fixedDelay = 60000L)
    public void sweepApprovalStageSla() {
        try {
            List<TicketApprovalStage> activeStages = stageMapper.selectList(
                    new QueryWrapper<TicketApprovalStage>()
                            .eq("status", "ACTIVE")
                            .gt("timeout_minutes", 0)
                            .isNotNull("activated_at")
                            .last("LIMIT 100"));
            if (activeStages == null || activeStages.isEmpty()) return;

            long nowMs = System.currentTimeMillis();
            for (TicketApprovalStage st : activeStages) {
                if (st.getActivatedAt() == null || st.getTimeoutMinutes() == null || st.getTimeoutMinutes() <= 0) continue;
                long elapsedMin = (nowMs - st.getActivatedAt().getTime()) / 60000L;
                int limitMin = st.getTimeoutMinutes();
                if (elapsedMin >= limitMin) {
                    escalateStage(st, elapsedMin);
                } else if (st.getRemindedAt() == null && elapsedMin >= Math.max(1L, (long) (limitMin * 0.75))) {
                    remindStage(st, limitMin - elapsedMin);
                }
            }
        } catch (Exception e) {
            log.debug("SLA sweep skipped: {}", e.getMessage());
        }
    }

    private void remindStage(TicketApprovalStage st, long remainingMin) {
        st.setRemindedAt(new Date());
        stageMapper.updateById(st);
        SqlTicket ticket = sqlTicketMapper.selectById(st.getTicketId());
        if (ticket == null || !"AUDITING".equalsIgnoreCase(ticket.getStatus())) return;
        String msg = "审批阶段【" + st.getStageName() + "】即将超时（剩余约 " + remainingMin + " 分钟），请及时审批";
        appendSystemLog(st.getTicketId(), "SLA_REMIND", st.getStageName(), msg);
        eventPublisher.publishEvent(TicketNotificationEvent.urge(ticket, "SLA 超时提醒引擎", msg));
    }

    private void escalateStage(TicketApprovalStage st, long elapsedMin) {
        String targetRole = (st.getEscalateToRole() != null && !st.getEscalateToRole().isBlank())
                ? st.getEscalateToRole().trim().toUpperCase(Locale.ROOT) : "ADMIN";
        String targetUser = st.getEscalateToUser() != null ? st.getEscalateToUser().trim() : "";
        st.setStatus("ESCALATED");
        st.setRemindedAt(new Date());
        if (!targetUser.isEmpty()) {
            st.setApproverType("USER");
            st.setApproverValue(targetUser);
        } else {
            st.setApproverType("ROLE");
            st.setApproverValue(targetRole);
        }
        stageMapper.updateById(st);

        SqlTicket ticket = sqlTicketMapper.selectById(st.getTicketId());
        if (ticket == null || !"AUDITING".equalsIgnoreCase(ticket.getStatus())) return;
        String targetDesc = !targetUser.isEmpty() ? ("指定审批人 " + targetUser) : ("角色 " + targetRole);
        String msg = "审批阶段【" + st.getStageName() + "】已等待 " + elapsedMin + " 分钟超过 SLA 阈值（"
                + st.getTimeoutMinutes() + " 分钟），已自动升级交由【" + targetDesc + "】接管审批";
        appendSystemLog(st.getTicketId(), "SLA_ESCALATE", st.getStageName(), msg);
        eventPublisher.publishEvent(TicketNotificationEvent.urge(ticket, "SLA 自动升级引擎", msg));
    }

    /**
     * 解析某阶段的候选审批人用户名列表。
     */
    public List<String> resolveCandidateUsernames(String approverType, String approverValue, DbInstance instance) {
        String type = approverType != null ? approverType.toUpperCase(Locale.ROOT) : "ROLE";
        if ("USER".equals(type)) {
            return parseCsvOrJsonNames(approverValue);
        }
        if ("RG_DEV_LEAD".equals(type)) {
            List<String> leads = resolveResourceGroupLeadUsernames(instance, true);
            if (!leads.isEmpty()) return leads;
            return queryUsernamesByRole("DEV_LEAD", instance);
        }
        if ("RG_DBA_LEAD".equals(type)) {
            List<String> leads = resolveResourceGroupLeadUsernames(instance, false);
            if (!leads.isEmpty()) return leads;
            return queryUsernamesByRole("DBA", instance);
        }
        return queryUsernamesByRole(approverValue != null && !approverValue.isBlank() ? approverValue : "DEV_LEAD", instance);
    }

    /**
     * 解析候选审批人的可读显示名（供详情页展示）。
     */
    public List<String> resolveDisplayNamesForStage(TicketApprovalStage stage, DbInstance instance) {
        if (stage == null) return Collections.emptyList();
        if ("SYSTEM".equalsIgnoreCase(stage.getApproverType())) {
            return List.of("系统智能预检网关");
        }
        List<String> usernames = readJsonList(stage.getRequiredApprovers());
        if (usernames.isEmpty()) {
            usernames = resolveCandidateUsernames(stage.getApproverType(), stage.getApproverValue(), instance);
        }
        if (usernames.isEmpty()) {
            return List.of(formatApproverRequirement(stage));
        }
        List<SysUser> users = sysUserMapper.selectList(
                new QueryWrapper<SysUser>().select("username", "real_name").in("username", usernames));
        Map<String, String> nameMap = new HashMap<>();
        if (users != null) {
            for (SysUser u : users) {
                String dn = (u.getRealName() != null && !u.getRealName().isBlank()) ? u.getRealName().trim() : u.getUsername();
                nameMap.put(u.getUsername().toLowerCase(Locale.ROOT), dn);
            }
        }
        List<String> out = new ArrayList<>();
        for (String un : usernames) {
            out.add(nameMap.getOrDefault(un.toLowerCase(Locale.ROOT), un));
        }
        return out;
    }

    public static String formatApproverRequirement(TicketApprovalStage stage) {
        if (stage == null) return "授权审批人";
        String type = stage.getApproverType() != null ? stage.getApproverType().toUpperCase(Locale.ROOT) : "ROLE";
        return switch (type) {
            case "USER" -> "指定人(" + stage.getApproverValue() + ")";
            case "RG_DEV_LEAD" -> "资源组开发负责人";
            case "RG_DBA_LEAD" -> "资源组 DBA 负责人";
            case "SYSTEM" -> "系统自动审批";
            default -> "角色(" + (stage.getApproverValue() != null ? stage.getApproverValue() : "DEV_LEAD") + ")";
        };
    }

    private List<String> resolveResourceGroupLeadUsernames(DbInstance instance, boolean devLead) {
        if (instance == null || instance.getResourceGroups() == null || resourceGroupMapper == null) {
            return Collections.emptyList();
        }
        List<String> instGroups = userDisplayNameService.parseResourceGroups(instance.getResourceGroups());
        if (instGroups.isEmpty()) return Collections.emptyList();
        List<ResourceGroup> rgs = resourceGroupMapper.selectList(new QueryWrapper<ResourceGroup>().in("group_name", instGroups));
        Set<String> usernames = new LinkedHashSet<>();
        if (rgs != null) {
            for (ResourceGroup rg : rgs) {
                String raw = devLead ? rg.getDevLead() : rg.getDbaLead();
                if (raw != null && !raw.isBlank()) {
                    usernames.addAll(parseCsvOrJsonNames(raw));
                }
            }
        }
        return new ArrayList<>(usernames);
    }

    private List<String> queryUsernamesByRole(String roleCode, DbInstance instance) {
        String rc = roleCode.trim().toUpperCase(Locale.ROOT);
        List<SysUser> users = sysUserMapper.selectList(new QueryWrapper<SysUser>()
                .select("username", "role", "resource_group")
                .eq("status", 1)
                .like("role", rc)
                .last("LIMIT 30"));
        if (users == null || users.isEmpty()) return Collections.emptyList();
        List<String> instGroups = instance != null ? userDisplayNameService.parseResourceGroups(instance.getResourceGroups()) : Collections.emptyList();
        List<String> matched = new ArrayList<>();
        for (SysUser u : users) {
            List<String> uRoles = userDisplayNameService.parseRoles(u.getRole());
            if (!hasAnyRole(uRoles, rc, "ADMIN", "SUPER_ADMIN")) continue;
            if (!instGroups.isEmpty() && !hasAnyRole(uRoles, "ADMIN", "SUPER_ADMIN")) {
                List<String> uGroups = userDisplayNameService.parseResourceGroups(u.getResourceGroup());
                boolean inGroup = uGroups.stream().anyMatch(g ->
                        instGroups.contains(g) || "全部业务资源组通用".equals(g) || "全平台最高决策组".equals(g) || "*".equals(g));
                if (!inGroup) continue;
            }
            if (u.getUsername() != null && !u.getUsername().isBlank()) {
                matched.add(u.getUsername().trim());
            }
        }
        return matched;
    }

    private void appendSystemLog(Long ticketId, String opType, String nodeName, String comment) {
        try {
            TicketOperationLog l = TicketOperationLog.builder()
                    .ticketId(ticketId)
                    .operatorIdCard("SYSTEM")
                    .operatorName("审批流 SLA 监控引擎")
                    .operationType(opType)
                    .nodeName(nodeName)
                    .comment(comment)
                    .tenantId(resolveTenant())
                    .createdTime(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()))
                    .build();
            ticketOperationLogMapper.insert(l);
        } catch (Exception ignored) {
        }
    }

    private static String normalizeApprovalMode(String raw) {
        String m = raw != null ? raw.trim().toUpperCase(Locale.ROOT) : "ORSIGN";
        if ("AND".equals(m) || "COUNTERSIGN".equals(m)) return "COUNTERSIGN";
        if ("SEQUENTIAL".equals(m)) return "SEQUENTIAL";
        return "ORSIGN";
    }

    private static boolean hasAnyRole(List<String> userRoles, String... allowed) {
        if (userRoles == null || allowed == null) return false;
        for (String ur : userRoles) {
            for (String a : allowed) {
                if (ur.equalsIgnoreCase(a)) return true;
            }
        }
        return false;
    }

    public List<String> readJsonList(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            List<String> list = objectMapper.readValue(json, STRING_LIST_TYPE);
            return list != null ? list : Collections.emptyList();
        } catch (Exception e) {
            return parseCsvOrJsonNames(json);
        }
    }

    private String writeJsonList(List<String> list) {
        try {
            return objectMapper.writeValueAsString(list != null ? list : Collections.emptyList());
        } catch (Exception e) {
            return "[]";
        }
    }

    private static List<String> parseCsvOrJsonNames(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        String clean = raw.replace("[", "").replace("]", "").replace("\"", "").replace("'", "");
        List<String> out = new ArrayList<>();
        for (String tok : clean.split("[,，;\\s]+")) {
            if (!tok.trim().isEmpty() && !out.contains(tok.trim())) {
                out.add(tok.trim());
            }
        }
        return out;
    }

    private static String text(JsonNode node, String field, String def) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return def;
        String s = node.get(field).asText("").trim();
        return s.isEmpty() ? def : s;
    }

    private static int intVal(JsonNode node, String field, int def) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return def;
        return node.get(field).asInt(def);
    }

    private String resolveTenant() {
        String t = TenantContextHolder.getTenantId();
        return (t == null || t.isBlank() || "public".equalsIgnoreCase(t)) ? "1" : t.trim();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StageBlueprint {
        private String stageName;
        private String approverType;
        private String approverValue;
        private String approvalMode;
        private int timeoutMinutes;
        private String escalateToRole;
        private String escalateToUser;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StageAdvanceResult {
        private String stageName;
        private boolean stageCompleted;
        private boolean allStagesCompleted;
        private String nextStageName;
        private TicketApprovalStage nextStage;
        private int countersignPendingCount;
        private List<String> waitingApprovers;
    }
}
