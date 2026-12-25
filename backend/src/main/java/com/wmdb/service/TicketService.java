package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.engine.*;
import com.wmdb.event.TicketNotificationEvent;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.utils.DeployEnv;
import com.wmdb.model.*;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.utils.BoundedTtlCache;
import com.wmdb.utils.SqlAffectedRowsParser;
import lombok.extern.slf4j.Slf4j;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.runtime.ProcessInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * SQL 变更工单全生命周期服务
 * <p>
 * 1. 彻底清除 testadmin1/2/3/test_auditor 硬编码特权，严格基于数据库 RBAC 角色授权；
 * 2. 无条件前置 SELF 与 RESOURCE_GROUP 数据范围隔离（忽略伪造 userPerspective）；
 * 3. 所有工单读写与操作 (detail/logs/terminate/reschedule/resubmit/urge) 强制归属或 ADMIN/DBA 鉴权，resubmit 复跑 AST/Lint；
 * 4. 多级审批强制校验当前阶段必需角色并严禁同一审批人连续审批多个阶段；
 * 5. 外部通知改为 AFTER_COMMIT 异步事件发布，执行改为有界线程池异步派发 + SQL 原子 CAS 抢占；
 * 6. 消除 getTicketDetail 双次全表活跃用户扫描与重复查询，催办冷却改用有界 TTL 缓存。
 * </p>
 */
@Slf4j
@Service
public class TicketService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final long URGE_COOLDOWN_MS = 60_000L;
    private static final long DRY_RUN_COOLDOWN_MS = 5_000L;
    private static final Set<String> APPROVABLE_TICKET_STATUSES = Set.of("AUDITING", "PENDING_APPROVAL");
    private static final Set<String> EXECUTABLE_TICKET_STATUSES = Set.of("APPROVED", "WAITING_EXECUTION", "SCHEDULED");
    private static final Set<String> REJECTABLE_TICKET_STATUSES = Set.of("AUDITING", "PENDING_APPROVAL", "WAITING_EXECUTION", "SCHEDULED", "MANUAL_PROCESSING");
    private static final Set<String> FEEDBACKABLE_TICKET_STATUSES = Set.of("MANUAL_PROCESSING", "WAITING_EXECUTION");
    private static final Set<String> GLOBAL_RESOURCE_GROUP_WILDCARDS = Set.of("全平台最高决策组", "全部业务资源组通用", "ALL");

    private final BoundedTtlCache<Long, Long> urgeCooldownTracker = new BoundedTtlCache<>(10_000, URGE_COOLDOWN_MS);
    private final BoundedTtlCache<String, Long> dryRunCooldownTracker = new BoundedTtlCache<>(10_000, DRY_RUN_COOLDOWN_MS);

    private final StorageService storageService;
    private final MysqlEngineImpl mysqlEnginePlugin;
    private final DmEngineImpl dmEnginePlugin;
    private final OracleEngineImpl oracleEnginePlugin;
    private final OceanBaseEngineImpl oceanBaseEnginePlugin;
    private final KingbaseEngineImpl kingbaseEnginePlugin;
    private final TiDBEngineImpl tiDBEnginePlugin;
    private final OpenGaussEngineImpl openGaussEnginePlugin;
    private final RuntimeService runtimeService;
    private final TaskService taskService;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final SysUserMapper sysUserMapper;
    private final SqlAuditLogMapper sqlAuditLogMapper;
    private final TicketOperationLogMapper ticketOperationLogMapper;
    private final AsyncTicketExecutor asyncTicketExecutor;
    private final SqlLintService sqlLintService;
    private final SqlDryRunService sqlDryRunService;
    private final UserDisplayNameService userDisplayNameService;
    private final SystemConfigService systemConfigService;
    private final WorkflowTemplateService workflowTemplateService;
    private final WorkflowTemplateMapper workflowTemplateMapper;
    private final ResourceGroupMapper resourceGroupMapper;
    private final DbInstanceService dbInstanceService;
    private final ApplicationEventPublisher eventPublisher;
    private final DataSource dataSource;

    @Autowired(required = false)
    private AuditChainService auditChainService;

    @Autowired(required = false)
    private TicketExecutionRegistry executionRegistry;

    @Autowired(required = false)
    private TicketStatementResultMapper statementResultMapper;

    @Autowired(required = false)
    private SqlAuditRuleEngine sqlAuditRuleEngine;

    @Autowired(required = false)
    private WorkflowRuntimeEngine workflowRuntimeEngine;

    @Autowired(required = false)
    private TimeWindowService timeWindowService;

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private TicketCollaborationService ticketCollaborationService;

    @Autowired(required = false)
    private RealtimeEventBus realtimeEventBus;

    @org.springframework.context.annotation.Lazy
    @Autowired(required = false)
    private BreakGlassService breakGlassService;

    @org.springframework.beans.factory.annotation.Value("${spring.flyway.enabled:true}")
    private boolean flywayEnabled = true;

    public TicketService(StorageService storageService, MysqlEngineImpl mysqlEnginePlugin,
                         DmEngineImpl dmEnginePlugin, OracleEngineImpl oracleEnginePlugin,
                         OceanBaseEngineImpl oceanBaseEnginePlugin, KingbaseEngineImpl kingbaseEnginePlugin,
                         TiDBEngineImpl tiDBEnginePlugin, OpenGaussEngineImpl openGaussEnginePlugin,
                         RuntimeService runtimeService, TaskService taskService,
                         SqlTicketMapper sqlTicketMapper, SqlTicketDetailMapper sqlTicketDetailMapper,
                         DbInstanceMapper dbInstanceMapper, SysUserMapper sysUserMapper,
                         SqlAuditLogMapper sqlAuditLogMapper, TicketOperationLogMapper ticketOperationLogMapper,
                         AsyncTicketExecutor asyncTicketExecutor,
                         SqlLintService sqlLintService, SqlDryRunService sqlDryRunService,
                         UserDisplayNameService userDisplayNameService,
                         SystemConfigService systemConfigService, WorkflowTemplateService workflowTemplateService,
                         WorkflowTemplateMapper workflowTemplateMapper,
                         ResourceGroupMapper resourceGroupMapper,
                         DbInstanceService dbInstanceService,
                         ApplicationEventPublisher eventPublisher,
                         DataSource dataSource) {
        this.storageService = storageService;
        this.mysqlEnginePlugin = mysqlEnginePlugin;
        this.dmEnginePlugin = dmEnginePlugin;
        this.oracleEnginePlugin = oracleEnginePlugin;
        this.oceanBaseEnginePlugin = oceanBaseEnginePlugin;
        this.kingbaseEnginePlugin = kingbaseEnginePlugin;
        this.tiDBEnginePlugin = tiDBEnginePlugin;
        this.openGaussEnginePlugin = openGaussEnginePlugin;
        this.runtimeService = runtimeService;
        this.taskService = taskService;
        this.sqlTicketMapper = sqlTicketMapper;
        this.sqlTicketDetailMapper = sqlTicketDetailMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.sysUserMapper = sysUserMapper;
        this.sqlAuditLogMapper = sqlAuditLogMapper;
        this.ticketOperationLogMapper = ticketOperationLogMapper;
        this.asyncTicketExecutor = asyncTicketExecutor;
        this.sqlLintService = sqlLintService;
        this.sqlDryRunService = sqlDryRunService;
        this.userDisplayNameService = userDisplayNameService;
        this.systemConfigService = systemConfigService;
        this.workflowTemplateService = workflowTemplateService;
        this.workflowTemplateMapper = workflowTemplateMapper;
        this.resourceGroupMapper = resourceGroupMapper;
        this.dbInstanceService = dbInstanceService;
        this.eventPublisher = eventPublisher;
        this.dataSource = dataSource;
    }

    @jakarta.annotation.PostConstruct
    public void initTableColumns() {
        if (flywayEnabled) {
            return;
        }
        try (java.sql.Connection conn = dataSource.getConnection(); java.sql.Statement stmt = conn.createStatement()) {
            try { stmt.execute("ALTER TABLE sql_ticket_detail ADD COLUMN rollback_sql_text LONGTEXT;"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket_detail ADD COLUMN rollback_oss_key VARCHAR(255);"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket_detail ADD COLUMN custom_field_values TEXT;"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket_detail ADD COLUMN auto_rollback_sql LONGTEXT;"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket ADD COLUMN workflow_template_id BIGINT;"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket ADD COLUMN workflow_template_name VARCHAR(100);"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket ADD COLUMN applicant_name VARCHAR(100);"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket ADD COLUMN db_name VARCHAR(100);"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE sql_ticket ADD COLUMN create_time VARCHAR(30);"); } catch (Exception ignored) {}
            try {
                stmt.execute("CREATE TABLE IF NOT EXISTS ticket_operation_log (id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,ticket_id BIGINT NOT NULL,operator_id_card VARCHAR(50),operator_name VARCHAR(100),operation_type VARCHAR(50) NOT NULL,node_name VARCHAR(100),comment VARCHAR(1000),tenant_id VARCHAR(50) DEFAULT '1',created_time VARCHAR(30),INDEX idx_ticket_id (ticket_id)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='ticket_operation_log';");
            } catch (Exception ignored) {}
        } catch (Exception e) {
            log.warn("Init table columns failed: {}", e.getMessage());
        }
    }

    public void appendLog(Long ticketId, String operatorIdCard, String operatorName, String operationType, String nodeName, String comment) {
        try {
            String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
            TicketOperationLog logEntry = TicketOperationLog.builder()
                    .ticketId(ticketId)
                    .operatorIdCard(operatorIdCard)
                    .operatorName(operatorName != null ? operatorName : operatorIdCard)
                    .operationType(operationType)
                    .nodeName(nodeName)
                    .comment(comment)
                    .tenantId(TenantContextHolder.getTenantId())
                    .createdTime(now)
                    .build();
            ticketOperationLogMapper.insert(logEntry);
            if (realtimeEventBus != null) {
                Map<String, Object> logPayload = new LinkedHashMap<>();
                logPayload.put("ticketId", String.valueOf(ticketId));
                logPayload.put("operatorName", logEntry.getOperatorName() != null ? logEntry.getOperatorName() : "");
                logPayload.put("operationType", operationType != null ? operationType : "");
                logPayload.put("nodeName", nodeName != null ? nodeName : "");
                logPayload.put("comment", comment != null ? comment : "");
                logPayload.put("createdTime", now);
                realtimeEventBus.publishTicketLog(ticketId, logPayload);
            }
        } catch (Exception e) {
            log.warn("Write ticket log failed: {}", e.getMessage());
        }
    }

    public List<TicketOperationLog> getTicketLogs(Long ticketId) {
        return ticketOperationLogMapper.selectList(new QueryWrapper<TicketOperationLog>().eq("ticket_id", ticketId).orderByAsc("id"));
    }

    /**
     * S6: 带归属与数据范围校验的工单操作日志查询
     */
    public List<TicketOperationLog> getTicketLogs(Long ticketId, String currentPrincipal) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        }
        SysUser currentUser = getSysUserByPrincipal(currentPrincipal);
        if (!canViewTicket(ticket, currentPrincipal, currentUser)) {
            throw new BusinessException("A0301", "权限不足，您无权查看该工单的操作日志");
        }
        return getTicketLogs(ticketId);
    }

    private DbEnginePlugin getEnginePlugin(String dbType) {
        if ("dameng".equalsIgnoreCase(dbType)) return dmEnginePlugin;
        if ("oracle".equalsIgnoreCase(dbType)) return oracleEnginePlugin;
        if ("oceanbase".equalsIgnoreCase(dbType)) return oceanBaseEnginePlugin;
        if ("kingbase".equalsIgnoreCase(dbType)) return kingbaseEnginePlugin;
        if ("tidb".equalsIgnoreCase(dbType)) return tiDBEnginePlugin;
        if ("opengauss".equalsIgnoreCase(dbType)) return openGaussEnginePlugin;
        return mysqlEnginePlugin;
    }

    /**
     * 严格按 canonical username 查找已认证用户（禁止 phone/id_card 多列碰撞）
     */
    public SysUser getSysUserByPrincipal(String principal) {
        if (principal == null || principal.trim().isEmpty()) return null;
        return sysUserMapper.selectOne(new QueryWrapper<SysUser>()
                .eq("username", principal.trim())
                .last("LIMIT 1"));
    }

    private boolean hasRole(SysUser user, String... targetRoles) {
        if (user == null || targetRoles == null) return false;
        List<String> roles = userDisplayNameService.parseRoles(user.getRole());
        for (String r : roles) {
            for (String target : targetRoles) {
                if (r.equalsIgnoreCase(target)) return true;
            }
        }
        return false;
    }

    private boolean isAdminOrDba(SysUser user) {
        return hasRole(user, "ADMIN", "SUPER_ADMIN", "DBA");
    }

    public Set<String> collectOwnApplicantIdentifiers(String principal, SysUser user) {
        Set<String> ids = new LinkedHashSet<>();
        if (principal != null && !principal.trim().isEmpty()) {
            ids.add(principal.trim());
        }
        if (user != null) {
            if (user.getUsername() != null && !user.getUsername().trim().isEmpty()) {
                ids.add(user.getUsername().trim());
            }
            if (user.getIdCard() != null && !user.getIdCard().trim().isEmpty() && !"0".equals(user.getIdCard().trim())) {
                ids.add(user.getIdCard().trim());
            }
        }
        return ids;
    }

    private boolean isSameApplicant(SqlTicket ticket, String operatorPrincipal, SysUser operator) {
        String appId = ticket.getApplicantIdCard() != null ? ticket.getApplicantIdCard().trim() : "";
        if (appId.isEmpty()) return false;
        if (operatorPrincipal != null && operatorPrincipal.trim().equalsIgnoreCase(appId)) return true;
        if (operator != null) {
            if (operator.getUsername() != null && operator.getUsername().trim().equalsIgnoreCase(appId)) return true;
            if (operator.getIdCard() != null && !"0".equals(operator.getIdCard().trim())
                    && operator.getIdCard().trim().equalsIgnoreCase(appId)) return true;
        }
        return false;
    }

    private List<Long> resolveAccessibleInstanceIdsForResourceGroup(SysUser user) {
        if (user == null) return Collections.emptyList();
        List<String> userGroups = userDisplayNameService.parseResourceGroups(user.getResourceGroup());
        if (userGroups.isEmpty()) return Collections.emptyList();

        QueryWrapper<DbInstance> instQw = new QueryWrapper<DbInstance>().select("id");
        instQw.and(w -> {
            for (String g : userGroups) {
                w.or().like("resource_groups", g);
            }
        });
        List<DbInstance> instances = dbInstanceMapper.selectList(instQw);
        if (instances == null || instances.isEmpty()) return Collections.emptyList();
        List<Long> ids = new ArrayList<>(instances.size());
        for (DbInstance inst : instances) {
            if (inst.getId() != null) ids.add(inst.getId());
        }
        return ids;
    }

    private boolean canViewTicket(SqlTicket ticket, String principal, SysUser user) {
        if (ticket == null) return false;
        if (isSameApplicant(ticket, principal, user)) return true;
        String scope = resolveUserDataScope(principal);
        if ("ALL".equals(scope)) return true;
        if ("RESOURCE_GROUP".equals(scope) && user != null) {
            if (ticket.getInstanceId() != null) {
                DbInstance inst = dbInstanceMapper.selectById(ticket.getInstanceId());
                if (inst != null && dbInstanceService.canUserAccessInstance(inst, user)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void requireCanOperateTicket(SqlTicket ticket, String operatorPrincipal, SysUser operator, String actionDesc) {
        if (isSameApplicant(ticket, operatorPrincipal, operator)) {
            return;
        }
        if (hasRole(operator, "ADMIN", "SUPER_ADMIN")) {
            DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
            requireTicketResourceGroupPermission(ticket, targetInst, operator, actionDesc);
            return;
        }
        if (hasRole(operator, "DBA")) {
            DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
            requireTicketResourceGroupPermission(ticket, targetInst, operator, actionDesc);
            return;
        }
        throw new BusinessException("A0301", "权限不足：仅工单申请人本人或所属资源组授权管理员/DBA 可执行【" + actionDesc + "】操作");
    }

    /**
     * B8: 严格校验审批人 / DBA 是否归属目标工单所属实例的业务资源组与租户，防止 A 组组长或 DBA 越权审批/驳回/执行 B 组工单。
     */
    boolean hasTicketResourceGroupPermission(SqlTicket ticket, DbInstance targetInst, SysUser operator) {
        if (ticket == null || operator == null) {
            return false;
        }
        List<String> opRoles = userDisplayNameService.parseRoles(operator.getRole());
        boolean isSuperAdmin = hasAnyRole(opRoles, "SUPER_ADMIN");
        boolean isAdmin = hasAnyRole(opRoles, "ADMIN", "SUPER_ADMIN");

        // 1. 租户隔离（除 SUPER_ADMIN 外严禁跨租户操作）
        if (!isSuperAdmin) {
            String opTenant = normalizeTenant(operator.getTenantId());
            String ticketTenant = normalizeTenant(ticket.getTenantId());
            if (!opTenant.equals(ticketTenant)) {
                return false;
            }
            if (targetInst != null && !opTenant.equals(normalizeTenant(targetInst.getTenantId()))) {
                return false;
            }
        }

        // 2. 租户级系统管理员可跨资源组管理本租户工单
        if (isAdmin) {
            return true;
        }

        // 3. 目标实例已删除或不存在时，仅管理员可处理
        if (targetInst == null) {
            return false;
        }

        // 4. 操作人拥有全局通配资源组（如全平台最高决策组 / 全部业务资源组通用）
        List<String> operatorGroups = userDisplayNameService.parseResourceGroups(operator.getResourceGroup());
        for (String og : operatorGroups) {
            if (isGlobalResourceGroupWildcard(og)) {
                return true;
            }
        }

        // 5. 实例未绑定具体资源组或显式标记为全部资源组通用
        List<String> instGroups = userDisplayNameService.parseResourceGroups(targetInst.getResourceGroups());
        if (instGroups.isEmpty()) {
            return true;
        }
        for (String ig : instGroups) {
            if ("全部业务资源组通用".equalsIgnoreCase(ig) || "ALL".equalsIgnoreCase(ig)) {
                return true;
            }
        }

        // 6. 操作人所属资源组与实例绑定资源组有交集
        for (String og : operatorGroups) {
            for (String ig : instGroups) {
                if (og.equalsIgnoreCase(ig)) {
                    return true;
                }
            }
        }

        // 7. 操作人在 resource_group 表中被显式指派为实例所属资源组的开发组长或 DBA 负责人
        if (resourceGroupMapper != null && operator.getUsername() != null && !operator.getUsername().isBlank()) {
            String opUsername = operator.getUsername().trim();
            try {
                List<ResourceGroup> matchedRgs = resourceGroupMapper.selectList(
                        new QueryWrapper<ResourceGroup>().in("group_name", instGroups));
                if (matchedRgs != null) {
                    for (ResourceGroup rg : matchedRgs) {
                        if (rg == null) continue;
                        if (opUsername.equalsIgnoreCase(rg.getDevLead() != null ? rg.getDevLead().trim() : "")
                                || opUsername.equalsIgnoreCase(rg.getDbaLead() != null ? rg.getDbaLead().trim() : "")) {
                            return true;
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("Query resource_group leaders failed: {}", e.getMessage());
            }
        }

        return false;
    }

    private void requireTicketResourceGroupPermission(SqlTicket ticket, DbInstance targetInst, SysUser operator, String actionDesc) {
        if (!hasTicketResourceGroupPermission(ticket, targetInst, operator)) {
            List<String> instGroups = targetInst != null
                    ? userDisplayNameService.parseResourceGroups(targetInst.getResourceGroups())
                    : Collections.emptyList();
            String groupHint = instGroups.isEmpty() ? "目标实例所属资源组" : String.join("、", instGroups);
            throw new BusinessException("A0301",
                    "权限不足：您不属于【" + groupHint + "】，严禁跨业务资源组执行【" + actionDesc + "】操作");
        }
    }

    private static String normalizeTenant(String tenantId) {
        return (tenantId == null || tenantId.trim().isEmpty()) ? "1" : tenantId.trim();
    }

    private static boolean isGlobalResourceGroupWildcard(String group) {
        if (group == null) return false;
        String trimmed = group.trim();
        for (String w : GLOBAL_RESOURCE_GROUP_WILDCARDS) {
            if (w.equalsIgnoreCase(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private void validateInstanceOperations(DbInstance instance, String type, String sqlText) {
        if (instance == null) return;
        String ops = instance.getSupportedOps() != null ? instance.getSupportedOps() : "[\"支持上线\",\"支持查询\",\"支持DML变更\"]";
        String sql = sqlText != null ? sqlText.toUpperCase(Locale.ROOT) : "";

        boolean isDml = "DATA_RECOVERY".equalsIgnoreCase(type) || "DML".equalsIgnoreCase(type)
                || sql.contains("INSERT ") || sql.contains("UPDATE ") || sql.contains("DELETE ");
        boolean isDdl = "DDL".equalsIgnoreCase(type) || "DDL_CHANGE".equalsIgnoreCase(type)
                || sql.contains("CREATE ") || sql.contains("ALTER ") || sql.contains("DROP ") || sql.contains("TRUNCATE ");

        if (isDml && !ops.contains("支持DML变更")) {
            throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前未开启【支持DML变更】权限，严禁提交 DML 数据变更工单！");
        }
        if (isDdl && !ops.contains("支持DDL结构变更") && !ops.contains("支持DDL变更")) {
            throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前未开启【支持DDL结构变更】权限，严禁提交 DDL 库表结构工单！");
        }
        if (!ops.contains("支持上线")) {
            throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前未开启【支持上线】权限，无法提交发布工单！");
        }
    }

    public DryRunResult dryRun(Long instanceId, String dbName, String sqlText, MultipartFile file) {
        return dryRun(null, instanceId, dbName, sqlText, file);
    }

    public DryRunResult dryRun(String operatorPrincipal, Long instanceId, String dbName, String sqlText, MultipartFile file) {
        DbInstance instance;
        SysUser operator = null;
        if (operatorPrincipal != null && !operatorPrincipal.trim().isEmpty()) {
            operator = getSysUserByPrincipal(operatorPrincipal);
            instance = dbInstanceService.requireInstanceAccess(instanceId, operator);
        } else {
            instance = dbInstanceMapper.selectById(instanceId);
            if (instance == null) throw new BusinessException("A0400", "目标数据库实例不存在");
        }
        if (instance.getSupportedOps() != null && !instance.getSupportedOps().trim().isEmpty()
                && !instance.getSupportedOps().contains("支持事务预执行")) {
            throw new BusinessException("A0403", "目标实例【" + instance.getName() + "】当前未开启【支持事务预执行】能力，禁止执行预检！");
        }

        // B11: 按「用户 + 实例」限流冷却，防止高频反复触发预执行冲击数据库
        String rateKey = (operatorPrincipal != null ? operatorPrincipal.trim().toLowerCase(Locale.ROOT) : "anonymous")
                + ":" + instance.getId();
        long now = System.currentTimeMillis();
        Long lastTs = dryRunCooldownTracker.get(rateKey);
        if (lastTs != null && (now - lastTs) < DRY_RUN_COOLDOWN_MS) {
            long waitSec = Math.max(1L, (DRY_RUN_COOLDOWN_MS - (now - lastTs) + 999L) / 1000L);
            throw new BusinessException("A0429", "预执行请求过于频繁，请等待 " + waitSec + " 秒后再试");
        }
        dryRunCooldownTracker.put(rateKey, now, DRY_RUN_COOLDOWN_MS);

        String safeDbName = JdbcUrlSecurityValidator.validateDbName(dbName);
        String content = sqlText;
        if (file != null && !file.isEmpty()) {
            try {
                content = new String(file.getBytes(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new BusinessException("A0400", "读取 SQL 文件失败");
            }
        }
        if (content == null || content.trim().isEmpty()) throw new BusinessException("A0400", "请输入待预检的 SQL 语句");
        validateInstanceOperations(instance, "SQL_AUDIT", content);
        boolean allowSandboxDml = operator == null
                || hasRole(operator, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD");
        return sqlDryRunService.executeDryRun(instance, safeDbName, content, allowSandboxDml);
    }

    @Transactional(rollbackFor = Exception.class)
    public SqlTicket submitTicket(String principal, Long instanceId, String dbName, String type, String reason,
                                  String sqlText, MultipartFile file, Integer expectedRows, String rollbackSqlText, MultipartFile rollbackFile) throws Exception {
        return submitTicket(principal, instanceId, dbName, type, reason, sqlText, file, expectedRows, rollbackSqlText, rollbackFile, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public SqlTicket submitTicket(String principal, Long instanceId, String dbName, String type, String reason,
                                  String sqlText, MultipartFile file, Integer expectedRows, String rollbackSqlText, MultipartFile rollbackFile, String customFieldValues) throws Exception {
        return submitTicket(principal, instanceId, dbName, type, reason, sqlText, file, expectedRows, rollbackSqlText, rollbackFile, customFieldValues, false);
    }

    @Transactional(rollbackFor = Exception.class)
    public SqlTicket submitTicket(String principal, Long instanceId, String dbName, String type, String reason,
                                  String sqlText, MultipartFile file, Integer expectedRows, String rollbackSqlText, MultipartFile rollbackFile, String customFieldValues, boolean recordOnlyRequested) throws Exception {
        SysUser applicantUser = getSysUserByPrincipal(principal);
        DbInstance instance = (applicantUser != null)
                ? dbInstanceService.requireInstanceAccess(instanceId, applicantUser)
                : dbInstanceMapper.selectById(instanceId);
        if (instance == null) throw new BusinessException("A0404", "目标数据库实例不存在或已被删除");

        String safeDbName = JdbcUrlSecurityValidator.validateDbName(dbName);

        String effectiveSql = sqlText;
        StorageService.StorageResult storageResult = null;
        if (file != null && !file.isEmpty()) {
            storageResult = storageService.processSqlFile(file);
            if (storageResult != null && storageResult.getAstCheckText() != null) {
                effectiveSql = storageResult.getAstCheckText();
            }
        }

        validateInstanceOperations(instance, type, effectiveSql);

        StorageService.StorageResult rollbackStorageResult = null;
        if (rollbackFile != null && !rollbackFile.isEmpty()) {
            rollbackStorageResult = storageService.processSqlFile(rollbackFile);
        }

        String rawSqlContent = storageResult != null ? storageResult.getSqlText() : (sqlText != null ? sqlText : "");
        String rawRollbackSql = rollbackStorageResult != null ? rollbackStorageResult.getSqlText() : rollbackSqlText;

        boolean isSqlTicket = "SQL_AUDIT".equals(type) || "DML".equals(type) || "DDL".equals(type)
                || "DML_CHANGE".equals(type) || "DDL_CHANGE".equals(type) || "DATA_RECOVERY".equals(type);
        SqlAuditRuleEngine.AuditReport ruleAuditReport = null;
        if (isSqlTicket && effectiveSql != null && !effectiveSql.trim().isEmpty()) {
            getEnginePlugin(instance.getDbType()).preCheck(effectiveSql);
            if (sqlAuditRuleEngine != null) {
                ruleAuditReport = sqlAuditRuleEngine.evaluate(effectiveSql, instance.getDbType(), instance.getEnv());
                if (ruleAuditReport != null && !ruleAuditReport.isPassed()) {
                    throw new BusinessException("A0400", SqlAuditRuleEngine.formatBlockingMessage(ruleAuditReport));
                }
            }
            sqlLintService.explainCheck(instance, safeDbName, effectiveSql, expectedRows);
        }

        if (rawSqlContent != null && !rawSqlContent.trim().isEmpty() && isSqlTicket) {
            validateSqlAndRollback(rawSqlContent, rawRollbackSql, instance.getDbType());
        }

        int totalExpectedRows = computeExpectedRows(expectedRows, rawSqlContent, instance.getDbType());

        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        String ts14 = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
        long ticketId = Long.parseLong(ts14 + String.format("%04d", (int) (Math.random() * 10000)));
        String applicantName = applicantUser != null ? userDisplayNameService.getDisplayName(applicantUser) : principal;

        String effectiveReason = (reason != null && !reason.trim().isEmpty())
                ? reason.trim()
                : buildDefaultTicketReason(instance.getEnv(), type, safeDbName, rawSqlContent);

        SqlTicket ticket = new SqlTicket();
        ticket.setId(ticketId);
        ticket.setApplicantIdCard(principal);
        ticket.setApplicantName(applicantName);
        ticket.setInstanceId(instanceId);
        ticket.setDbName(safeDbName);
        ticket.setType(type);
        ticket.setReason(effectiveReason);
        ticket.setStatus("AUDITING");
        ticket.setBusinessKey(UUID.randomUUID().toString());
        ticket.setCreateTime(now);

        boolean autoExecute = false;
        boolean recordOnlyMode = false;
        try {
            RoutingPreviewDTO preview = workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                    .instanceId(instanceId).ticketType(type).expectedRows(totalExpectedRows).sqlSnippet(rawSqlContent).build());
            if (preview != null && preview.getTemplateId() != null) {
                ticket.setWorkflowTemplateId(preview.getTemplateId());
                ticket.setWorkflowTemplateName(preview.getTemplateName());
            }
            autoExecute = isAutoExecute(preview, instance);
            if (autoExecute && preview != null && Boolean.TRUE.equals(preview.getRecordOnly())) {
                recordOnlyMode = true;
            }
        } catch (Exception e) {
            // 路由失败时按人工审批处理，绝不自动执行
            log.warn("Resolve workflow template failed: {}", e.getMessage());
        }
        if (!autoExecute && systemConfigService != null && systemConfigService.isGlobalNonProdAutoApprove(instance.getEnv())) {
            autoExecute = true;
            recordOnlyMode = Boolean.TRUE.equals(systemConfigService.getNonProdPolicy().getRecordOnlyMode());
            if (ticket.getWorkflowTemplateName() == null || ticket.getWorkflowTemplateName().isBlank()) {
                ticket.setWorkflowTemplateName("非生产免审直通策略");
            }
        }
        if (autoExecute && recordOnlyRequested) {
            recordOnlyMode = true;
        }

        if (autoExecute) {
            if (recordOnlyMode) {
                ticket.setStatus("EXECUTED");
                ticket.setExecutionWindow(AUTO_RECORD_WINDOW);
            } else {
                ticket.setStatus("APPROVED");
                ticket.setExecutionWindow(AUTO_EXECUTE_WINDOW);
            }
        }

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setId(IdWorker.getId());
        detail.setTicketId(ticketId);
        detail.setSqlText(rawSqlContent);
        if (storageResult != null) detail.setAttachmentOssKey(storageResult.getAttachmentOssKey());
        detail.setAffectRowsEstimate(totalExpectedRows);
        detail.setRollbackSqlText(rawRollbackSql);
        if (rollbackStorageResult != null) detail.setRollbackOssKey(rollbackStorageResult.getAttachmentOssKey());
        detail.setCustomFieldValues(customFieldValues);

        sqlTicketMapper.insert(ticket);
        sqlTicketDetailMapper.insert(detail);
        if (ticketCollaborationService != null && rawSqlContent != null && !rawSqlContent.isBlank()) {
            try {
                ticketCollaborationService.recordRevision(ticketId, rawSqlContent, rawRollbackSql, "工单初始提交版本", principal, applicantName);
            } catch (Exception ignored) {}
        }
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }
        appendLog(ticketId, principal, applicantName, "SUBMIT", "工单提交节点", "提交工单 类型:" + type + (reason != null ? " 原因:" + reason : ""));
        if (ruleAuditReport != null && ruleAuditReport.getWarnCount() > 0) {
            appendLog(ticketId, "SYSTEM", "SQL 审核规则引擎", "RULE_AUDIT_WARN", "规则预检告警",
                    "SQL 审核规则库检测到 " + ruleAuditReport.getWarnCount() + " 条告警、" + ruleAuditReport.getInfoCount() + " 条优化建议，请审批人重点核验");
        }

        if (autoExecute) {
            if (recordOnlyMode) {
                String envStr = instance.getEnv() != null ? instance.getEnv().trim().toUpperCase(Locale.ROOT) : "";
                appendLog(ticketId, "SYSTEM", "系统免审留痕策略", "AUTO_APPROVE", "非生产环境默认审核通过",
                        "目标实例【" + instance.getName() + "】属于【" + envStr + "】非生产环境，已启用默认审核通过策略，本次变更自动通过并仅留存修改记录（不重复执行）。");
                writeAuditRecordSafe(ticketId, principal, rawSqlContent, 0L, "SUCCESS", null);
                eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "EXECUTED"));
                return ticket;
            }
            appendAutoExecuteLog(ticket, instance);
            dispatchAsyncExecutionAfterCommit(ticketId, null, null);
            // S11: 发布事务后异步通知事件，绝不在 @Transactional 内同步阻塞发送外部 HTTP
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "APPROVED"));
            return ticket;
        }

        if (workflowRuntimeEngine != null) {
            WorkflowTemplate matchedTpl = ticket.getWorkflowTemplateId() != null
                    ? workflowTemplateMapper.selectById(ticket.getWorkflowTemplateId()) : null;
            boolean hasDdlSql = "DDL".equalsIgnoreCase(type) || "DDL_CHANGE".equalsIgnoreCase(type)
                    || (rawSqlContent != null && (rawSqlContent.toUpperCase(Locale.ROOT).contains("CREATE ")
                    || rawSqlContent.toUpperCase(Locale.ROOT).contains("ALTER ")
                    || rawSqlContent.toUpperCase(Locale.ROOT).contains("DROP ")
                    || rawSqlContent.toUpperCase(Locale.ROOT).contains("TRUNCATE ")));
            List<TicketApprovalStage> initStages = workflowRuntimeEngine.initializeStages(
                    ticket, matchedTpl, instance, totalExpectedRows, hasDdlSql);
            for (TicketApprovalStage st : initStages) {
                if ("AUTO_PASSED".equalsIgnoreCase(st.getStatus())) {
                    appendLog(ticketId, "SYSTEM", "系统智能预检网关", "AUTO_APPROVE", st.getStageName(),
                            "第 " + st.getStageOrder() + " 阶段【" + st.getStageName() + "】系统自动预检通过并放行。");
                }
            }
        }

        Map<String, Object> variables = new HashMap<>();
        variables.put("applicant", principal);
        variables.put("ticketId", ticketId);
        variables.put("databaseName", safeDbName);
        variables.put("affectRowsEstimate", totalExpectedRows);
        try {
            ProcessInstance pi = runtimeService.startProcessInstanceByKey("Process_StandardSqlReview", ticket.getBusinessKey(), variables);
            ticket.setFlowInstanceId(pi.getId());
            sqlTicketMapper.updateById(ticket);
        } catch (Exception e) {
            log.warn("Start Flowable process failed: {}", e.getMessage());
        }

        // S11: 事务提交后异步发送审批通知
        eventPublisher.publishEvent(TicketNotificationEvent.stage(ticket, "SUBMITTED", "工单创建提交", applicantName, effectiveReason));
        return ticket;
    }

    /**
     * 非生产环境（DEV / SIT / UAT / TEST / LOCAL）客户端变更留痕上报：
     * 默认自动审核通过，仅留存完整变更记录、SQL 规则检查摘要与 SM3 防篡改审计链。
     * 生产环境（PROD）及未识别环境严格拒绝。
     */
    @Transactional(rollbackFor = Exception.class)
    public SqlTicket recordNonProdClientChange(String principal, Long instanceId, String connectionName,
                                               String dbType, String env, String dbName, String ticketType,
                                               String reason, String sqlText, String rollbackSqlText,
                                               Integer affectedRows, Long durationMs,
                                               String executionStatus, String clientSource) {
        if (sqlText == null || sqlText.trim().isEmpty()) {
            throw new BusinessException("A0400", "变更 SQL 内容不能为空");
        }
        SysUser applicantUser = getSysUserByPrincipal(principal);
        DbInstance instance = null;
        if (instanceId != null && instanceId > 0) {
            instance = (applicantUser != null)
                    ? dbInstanceService.requireInstanceAccess(instanceId, applicantUser)
                    : dbInstanceMapper.selectById(instanceId);
            if (instance == null) {
                throw new BusinessException("A0404", "目标数据库实例不存在: #" + instanceId);
            }
        }

        String effectiveEnv = (instance != null && instance.getEnv() != null && !instance.getEnv().isBlank())
                ? instance.getEnv().trim().toUpperCase(Locale.ROOT)
                : (env != null ? env.trim().toUpperCase(Locale.ROOT) : "");
        if (!DeployEnv.isNonProd(effectiveEnv)) {
            throw new BusinessException("A0403",
                    "安全拦截：环境【" + (effectiveEnv.isEmpty() ? "未指定" : effectiveEnv)
                            + "】不属于非生产测试环境（DEV/SIT/UAT/TEST/LOCAL），严禁走免审留痕通道，请提交正式审批工单！");
        }
        if (systemConfigService != null && !systemConfigService.isNonProdRecordAllowed(effectiveEnv)) {
            throw new BusinessException("A0403",
                    "平台策略当前未对【" + effectiveEnv + "】环境开启非生产免审留痕，请在系统设置中启用或走标准审批流");
        }

        String effectiveDbType = (instance != null && instance.getDbType() != null && !instance.getDbType().isBlank())
                ? instance.getDbType().trim()
                : (dbType != null && !dbType.isBlank() ? dbType.trim() : "mysql");
        String effectiveConnName = (instance != null && instance.getName() != null)
                ? instance.getName()
                : ((connectionName != null && !connectionName.isBlank()) ? connectionName.trim() : "本地直连测试库");
        String effectiveType = (ticketType != null && !ticketType.isBlank()) ? ticketType.trim().toUpperCase(Locale.ROOT) : "DML_CHANGE";
        String safeDbName = (dbName != null && !dbName.isBlank()) ? dbName.trim() : "";
        String effectiveReason = (reason != null && !reason.trim().isEmpty())
                ? reason.trim()
                : buildDefaultTicketReason(effectiveEnv, effectiveType, safeDbName, sqlText);

        SqlAuditRuleEngine.AuditReport ruleAuditReport = null;
        if (sqlAuditRuleEngine != null) {
            ruleAuditReport = sqlAuditRuleEngine.evaluate(sqlText, effectiveDbType, effectiveEnv);
            boolean blockOnError = systemConfigService == null
                    || Boolean.TRUE.equals(systemConfigService.getNonProdPolicy().getBlockOnAuditError());
            boolean alreadyExecutedLocally = "EXECUTED".equalsIgnoreCase(executionStatus) || "FAILED".equalsIgnoreCase(executionStatus);
            if (!alreadyExecutedLocally && blockOnError && ruleAuditReport != null && !ruleAuditReport.isPassed()) {
                throw new BusinessException("A0400", SqlAuditRuleEngine.formatBlockingMessage(ruleAuditReport));
            }
        }

        String now = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());
        String ts14 = new SimpleDateFormat("yyyyMMddHHmmss").format(new Date());
        long ticketId = Long.parseLong(ts14 + String.format("%04d", (int) (Math.random() * 10000)));
        String applicantName = applicantUser != null ? userDisplayNameService.getDisplayName(applicantUser) : principal;
        boolean failed = "FAILED".equalsIgnoreCase(executionStatus) || "EXECUTION_FAILED".equalsIgnoreCase(executionStatus);

        SqlTicket ticket = new SqlTicket();
        ticket.setId(ticketId);
        ticket.setApplicantIdCard(principal);
        ticket.setApplicantName(applicantName);
        ticket.setInstanceId(instance != null ? instance.getId() : 0L);
        ticket.setDbName(safeDbName);
        ticket.setType(effectiveType);
        ticket.setReason(effectiveReason);
        ticket.setRiskLevel("LOW");
        ticket.setStatus(failed ? "FAILED" : "EXECUTED");
        ticket.setBusinessKey("REC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        ticket.setWorkflowTemplateName("非生产免审留痕 (" + effectiveEnv + ")");
        ticket.setExecutionWindow(AUTO_RECORD_WINDOW);
        ticket.setCreateTime(now);

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("clientRecordOnly", true);
        meta.put("clientConnectionName", effectiveConnName);
        meta.put("env", effectiveEnv);
        meta.put("dbType", effectiveDbType);
        meta.put("clientSource", (clientSource != null && !clientSource.isBlank()) ? clientSource.trim() : "Pacer Desktop");
        if (durationMs != null) meta.put("durationMs", durationMs);
        String metaJson = null;
        try {
            metaJson = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(meta);
        } catch (Exception ignored) {}

        SqlTicketDetail detail = new SqlTicketDetail();
        detail.setId(IdWorker.getId());
        detail.setTicketId(ticketId);
        detail.setSqlText(sqlText);
        detail.setAffectRowsEstimate(affectedRows != null ? Math.max(0, affectedRows) : computeExpectedRows(null, sqlText, effectiveDbType));
        detail.setRollbackSqlText(rollbackSqlText);
        detail.setCustomFieldValues(metaJson);

        sqlTicketMapper.insert(ticket);
        sqlTicketDetailMapper.insert(detail);

        appendLog(ticketId, principal, applicantName, "SUBMIT", "客户端变更上报",
                String.format("来源【%s】· 连接【%s (%s)】· 库【%s】· 原因：%s",
                        meta.get("clientSource"), effectiveConnName, effectiveEnv, safeDbName, effectiveReason));
        appendLog(ticketId, "SYSTEM", "系统免审留痕策略", "AUTO_APPROVE", "非生产环境默认审核通过",
                String.format("环境【%s】已配置默认审核通过（仅留存修改记录），影响行数：%d，耗时：%d ms，状态：%s。",
                        effectiveEnv, detail.getAffectRowsEstimate(), durationMs != null ? durationMs : 0L, ticket.getStatus()));
        if (ruleAuditReport != null && (ruleAuditReport.getBlockCount() > 0 || ruleAuditReport.getWarnCount() > 0)) {
            appendLog(ticketId, "SYSTEM", "SQL 审核规则引擎", "RULE_AUDIT_WARN", "留痕规则提示",
                    String.format("规则扫描发现 %d 项严重提示、%d 项规范告警（已随变更记录一并归档）。",
                            ruleAuditReport.getBlockCount(), ruleAuditReport.getWarnCount()));
        }
        writeAuditRecordSafe(ticketId, principal, sqlText, durationMs != null ? durationMs : 0L,
                failed ? "FAILED" : "SUCCESS", failed ? "客户端执行返回失败（已留痕）" : null);
        return ticket;
    }

    /**
     * S6/BH3: 事务化 + 行级锁 (SELECT ... FOR UPDATE) 串行化多级审批，严格校验审批人角色、当前阶段必需角色、禁止申请人自审及禁止同一审批人连批多阶段
     */
    @Transactional(rollbackFor = Exception.class)
    public AsyncTicketExecutor.ExecutionResult approveTicket(Long ticketId, String operatorPrincipal,
            String executionMode, String scheduledTime, Integer batchSize, Integer intervalMs, String comment) {
        SqlTicket ticket = sqlTicketMapper.selectOne(
                new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        if (ticket.getStatus() == null || !APPROVABLE_TICKET_STATUSES.contains(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态为【" + ticket.getStatus() + "】，仅待审批工单允许执行审批操作");
        }

        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (operator == null) {
            throw new BusinessException("A0220", "审批人账号不存在或已失效");
        }
        List<String> opRoles = userDisplayNameService.parseRoles(operator.getRole());
        boolean canApproveAny = hasAnyRole(opRoles, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR");
        if (!canApproveAny) {
            throw new BusinessException("A0301", "权限不足，当前账号无工单审批权限");
        }

        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, "审批工单");
        boolean isTestOrDevEnv = targetInst != null && isNonProdEnv(targetInst.getEnv());
        if (!isTestOrDevEnv && isSameApplicant(ticket, operatorPrincipal, operator)) {
            throw new BusinessException("A0301", "生产环境工单严禁申请人自审自批，请交由其他授权审批人审核");
        }
        String opName = userDisplayNameService.getDisplayName(operator);

        String finalNodeName = "审批流转节点";
        if (workflowRuntimeEngine != null) {
            SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
            WorkflowRuntimeEngine.StageAdvanceResult adv = workflowRuntimeEngine.advanceStage(
                    ticket, detail, targetInst, operator, opRoles, comment);
            finalNodeName = adv.getStageName() != null ? adv.getStageName() : finalNodeName;
            if (!adv.isStageCompleted()) {
                String waitText = adv.getWaitingApprovers() != null ? String.join("、", adv.getWaitingApprovers()) : "";
                appendLog(ticketId, operatorPrincipal, opName, "COUNTERSIGN_APPROVE", finalNodeName,
                        "会签通过（审核人: " + opName + "），本阶段尚需 " + adv.getCountersignPendingCount()
                                + " 位审批人会签（待签：" + waitText + "）" + formatCommentSuffix(comment));
                return AsyncTicketExecutor.ExecutionResult.builder()
                        .success(true).totalActualRows(0).durationMs(0)
                        .message("会签通过，尚需 " + adv.getCountersignPendingCount() + " 人完成本阶段会签（" + waitText + "）").build();
            }
            if (!adv.isAllStagesCompleted()) {
                String nextStage = adv.getNextStageName() != null ? adv.getNextStageName() : "下一审批阶段";
                appendLog(ticketId, operatorPrincipal, opName, "STAGE_APPROVE", finalNodeName,
                        "【" + finalNodeName + "】通过（审核人: " + opName + "），流程已流转至【" + nextStage + "】。" + formatCommentSuffix(comment));
                eventPublisher.publishEvent(TicketNotificationEvent.stage(ticket, "AUDITING", finalNodeName, opName, comment));
                return AsyncTicketExecutor.ExecutionResult.builder()
                        .success(true).totalActualRows(0).durationMs(0)
                        .message("【" + finalNodeName + "】审批通过，流程已推进至【" + nextStage + "】待审核").build();
            }
            // B7: 全部审批阶段完成，清理 Flowable 运行态流程实例，避免流程表无限堆积
            workflowRuntimeEngine.completeOrCleanupFlowable(ticket, "全部审批阶段已完成");
        } else {
            // 无 WorkflowRuntimeEngine 时（单元测试最小装配）回退单级角色校验
            SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
            ApproverInfo approverInfo = resolveApproverInfo(ticket, detail, getTicketLogs(ticketId));
            String requiredRole = approverInfo.targetRole != null ? approverInfo.targetRole.toUpperCase(Locale.ROOT) : "DEV_LEAD";
            if ("ADMIN".equals(requiredRole)) {
                requireStageRole(opRoles, "系统超级管理员终审", "ADMIN", "SUPER_ADMIN");
            } else if ("DBA".equals(requiredRole)) {
                requireStageRole(opRoles, "核心DBA安全复核", "DBA", "ADMIN", "SUPER_ADMIN");
            } else if ("AUDITOR".equals(requiredRole)) {
                requireStageRole(opRoles, "安全合规审计", "AUDITOR", "ADMIN", "SUPER_ADMIN");
            } else {
                requireStageRole(opRoles, "业务开发组长初审", "DEV_LEAD", "LEAD", "DBA", "ADMIN", "SUPER_ADMIN");
            }
        }

        // 终审通过并触发执行
        String mode = executionMode != null && !executionMode.trim().isEmpty() ? executionMode.toUpperCase(Locale.ROOT) : "IMMEDIATE";

        if ("SCHEDULED".equals(mode)) {
            String window = scheduledTime != null && !scheduledTime.trim().isEmpty() ? scheduledTime.trim() : "计划维护低峰窗口";
            ticket.setStatus("WAITING_EXECUTION");
            ticket.setExecutionWindow("计划定时执行: " + window);
            sqlTicketMapper.updateById(ticket);
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "WAITING_EXECUTION"));
            appendLog(ticketId, operatorPrincipal, opName, "SCHEDULED", "审批排期调度节点",
                    "终审通过，已排期预约于 [" + window + "] 定时执行" + formatCommentSuffix(comment));
            return AsyncTicketExecutor.ExecutionResult.builder().success(true).totalActualRows(0).durationMs(0)
                    .message("终审通过，已成功排期预约定时执行").build();
        } else if ("CANARY_BATCH".equals(mode)) {
            int bSize = batchSize != null && batchSize > 0 ? batchSize : 500;
            int ivMs = intervalMs != null && intervalMs >= 0 ? intervalMs : 100;
            ticket.setStatus("APPROVED");
            ticket.setExecutionWindow("灰度分批流式执行 (分批大小:" + bSize + ", 间隔:" + ivMs + "ms)");
            sqlTicketMapper.updateById(ticket);
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "APPROVED"));
            appendLog(ticketId, operatorPrincipal, opName, "CANARY_BATCH", "审批排期调度节点",
                    "灰度分批审批通过 batch=" + bSize + formatCommentSuffix(comment));
            dispatchAsyncExecutionAfterCommit(ticketId, bSize, ivMs);
            return AsyncTicketExecutor.ExecutionResult.builder().success(true).totalActualRows(0).durationMs(0)
                    .message("终审通过，已提交灰度分批流式执行引擎异步执行").build();
        } else if ("MANUAL_DBA".equals(mode)) {
            ticket.setStatus("MANUAL_PROCESSING");
            ticket.setExecutionWindow("转 DBA 线下工具执行");
            sqlTicketMapper.updateById(ticket);
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "MANUAL_PROCESSING"));
            appendLog(ticketId, operatorPrincipal, opName, "APPROVE", finalNodeName,
                    "终审通过，已转交核心 DBA 线下安全执行" + formatCommentSuffix(comment));
            return AsyncTicketExecutor.ExecutionResult.builder().success(true).totalActualRows(0).durationMs(0)
                    .message("终审通过，转 DBA 线下执行").build();
        }

        ticket.setStatus("APPROVED");
        ticket.setExecutionWindow("立即流式执行");
        sqlTicketMapper.updateById(ticket);
        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "APPROVED"));
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }
        appendLog(ticketId, operatorPrincipal, opName, "APPROVE", finalNodeName,
                "终审通过，全流程审批完成，已提交安全流式执行引擎异步执行！" + formatCommentSuffix(comment));
        dispatchAsyncExecutionAfterCommit(ticketId, null, null);
        return AsyncTicketExecutor.ExecutionResult.builder().success(true).totalActualRows(0).durationMs(0)
                .message("终审通过，已提交后台安全流式执行引擎异步执行").build();
    }

    @Transactional(rollbackFor = Exception.class)
    public AsyncTicketExecutor.ExecutionResult approveTicket(Long ticketId, String operatorIdCard, String executionMode, String scheduledTime, String comment) {
        return approveTicket(ticketId, operatorIdCard, executionMode, scheduledTime, null, null, comment);
    }

    @Transactional(rollbackFor = Exception.class)
    public AsyncTicketExecutor.ExecutionResult approveTicket(Long ticketId, String operatorIdCard, String comment) {
        return approveTicket(ticketId, operatorIdCard, "IMMEDIATE", null, comment);
    }

    /**
     * BH3: 严禁绕过审批直接执行——仅当工单状态严格位于 APPROVED / WAITING_EXECUTION / SCHEDULED 时允许手动触发执行
     */
    @Transactional(rollbackFor = Exception.class)
    public AsyncTicketExecutor.ExecutionResult executeNow(Long ticketId, String operatorPrincipal) {
        SqlTicket ticket = sqlTicketMapper.selectOne(
                new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (!isAdminOrDba(operator)) {
            throw new BusinessException("A0403", "仅授权管理员或 DBA 可手动立即触发执行");
        }
        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, "立即执行工单");
        if (timeWindowService != null && targetInst != null) {
            boolean hasApplicantBreakGlass = breakGlassService != null
                    && ticket.getApplicantIdCard() != null
                    && breakGlassService.hasActiveBreakGlass(ticket.getApplicantIdCard(), targetInst.getId());
            if (!hasApplicantBreakGlass) {
                timeWindowService.assertAllowed(targetInst, "CHANGE", operatorPrincipal);
            }
        }
        String currentStatus = ticket.getStatus();
        if (currentStatus == null || !EXECUTABLE_TICKET_STATUSES.contains(currentStatus)) {
            throw new BusinessException("A0400", "当前工单状态为【" + currentStatus + "】，仅已审批通过或待定时执行的工单允许触发立即执行！");
        }
        int updated = sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                .eq("id", ticketId)
                .in("status", EXECUTABLE_TICKET_STATUSES)
                .set("execution_window", "立即手动流式执行"));
        if (updated != 1) {
            throw new BusinessException("A0400", "工单状态已发生变化，无法触发立即执行");
        }
        String opName = operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;
        appendLog(ticketId, operatorPrincipal, opName, "EXECUTE", "立即执行调度节点", "管理员/DBA 手动触发立即流式执行");
        dispatchAsyncExecutionAfterCommit(ticketId, null, null);
        return AsyncTicketExecutor.ExecutionResult.builder().success(true).totalActualRows(0).durationMs(0)
                .message("已提交后台安全流式执行引擎异步执行").build();
    }

    /**
     * S2 / F8: 实时取消正在执行中的 SQL 工单（调用 JDBC Statement.cancel()）
     */
    public Map<String, Object> cancelExecutingTicket(Long ticketId, String operatorPrincipal) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        }
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (!isAdminOrDba(operator)) {
            throw new BusinessException("A0403", "仅管理员或 DBA 可取消正在执行中的工单");
        }
        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, "取消执行工单");
        if (!"EXECUTING".equalsIgnoreCase(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态为【" + ticket.getStatus() + "】，仅 EXECUTING 状态支持实时取消");
        }
        boolean signalled = executionRegistry != null && executionRegistry.cancelExecution(ticketId);
        String opName = operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;
        appendLog(ticketId, operatorPrincipal, opName, "CANCEL_REQUEST", "SQL 变更执行节点",
                signalled ? "已向正在运行的 JDBC 语句发送实时中断信号" : "已登记取消请求（当前节点未持有活跃句柄，已标记为 CANCELLED）");
        if (!signalled) {
            sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                    .eq("id", ticketId)
                    .eq("status", "EXECUTING")
                    .set("status", "CANCELLED")
                    .set("execution_window", "已由管理员手动取消"));
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ticketId", ticketId);
        res.put("signalled", signalled);
        res.put("message", signalled ? "已向数据库发送取消指令，请稍候刷新查看最新进度" : "已强制标记工单为 CANCELLED");
        return res;
    }

    /**
     * S2 / F8: 从失败/取消语句位置断点续跑，或跳过失败语句继续执行后续语句。
     */
    public AsyncTicketExecutor.ExecutionResult resumeOrSkipTicket(Long ticketId, String operatorPrincipal, boolean skipFailedStatement) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) {
            throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        }
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (!isAdminOrDba(operator)) {
            throw new BusinessException("A0403", "仅管理员或 DBA 可对失败工单执行断点续跑或跳过操作");
        }
        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, skipFailedStatement ? "跳过失败语句继续执行" : "断点续跑工单");
        if (!"FAILED".equalsIgnoreCase(ticket.getStatus()) && !"CANCELLED".equalsIgnoreCase(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态为【" + ticket.getStatus() + "】，仅 FAILED 或 CANCELLED 状态支持续跑/跳过");
        }

        int resumeFromIndex = 1;
        if (statementResultMapper != null) {
            List<TicketStatementResult> results = statementResultMapper.selectList(
                    new QueryWrapper<TicketStatementResult>()
                            .eq("ticket_id", ticketId)
                            .orderByAsc("stmt_index"));
            if (results != null && !results.isEmpty()) {
                for (TicketStatementResult r : results) {
                    if ("FAILED".equalsIgnoreCase(r.getStatus()) || "CANCELLED".equalsIgnoreCase(r.getStatus())
                            || "PENDING".equalsIgnoreCase(r.getStatus()) || "RUNNING".equalsIgnoreCase(r.getStatus())) {
                        resumeFromIndex = r.getStmtIndex() != null ? r.getStmtIndex() : 1;
                        break;
                    }
                }
            }
        }

        String opName = operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;
        appendLog(ticketId, operatorPrincipal, opName, skipFailedStatement ? "SKIP_AND_RESUME" : "RESUME", "SQL 变更执行节点",
                skipFailedStatement
                        ? ("管理员/DBA 跳过第 " + resumeFromIndex + " 条失败语句并继续执行后续语句")
                        : ("管理员/DBA 从第 " + resumeFromIndex + " 条语句重新续跑"));

        if (executionRegistry != null) {
            executionRegistry.markQueued(ticketId);
        }
        String tenantId = TenantContextHolder.getTenantId();
        asyncTicketExecutor.executeTicketFromIndexAsync(
                ticketId, resumeFromIndex, skipFailedStatement, null, null, tenantId);

        return AsyncTicketExecutor.ExecutionResult.builder()
                .success(true)
                .message(skipFailedStatement
                        ? ("已跳过第 " + resumeFromIndex + " 条语句，正在异步继续执行后续语句")
                        : ("已从第 " + resumeFromIndex + " 条语句发起异步断点续跑"))
                .build();
    }

    /**
     * S2 / S6 / F8: 获取工单逐条语句执行进度与实时队列排队状态。
     */
    public Map<String, Object> getExecutionProgress(Long ticketId, String currentPrincipal) {
        Map<String, Object> detail = getTicketDetail(ticketId, currentPrincipal);
        if (detail == null || detail.get("ticket") == null) {
            throw new BusinessException("A0403", "拒绝访问或工单不存在");
        }
        SqlTicket ticket = (SqlTicket) detail.get("ticket");
        List<TicketStatementResult> statements = statementResultMapper != null
                ? statementResultMapper.selectList(new QueryWrapper<TicketStatementResult>()
                .eq("ticket_id", ticketId)
                .orderByAsc("stmt_index"))
                : Collections.emptyList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ticketId", ticketId);
        out.put("status", ticket.getStatus());
        out.put("executionWindow", ticket.getExecutionWindow());
        out.put("statements", statements != null ? statements : Collections.emptyList());
        out.put("queuePosition", executionRegistry != null ? executionRegistry.getQueuePosition(ticketId) : -1);
        out.put("queue", executionRegistry != null ? executionRegistry.getQueueSnapshot() : null);
        return out;
    }

    public TicketExecutionRegistry.QueueSnapshot getExecutionQueueSnapshot() {
        return executionRegistry != null
                ? executionRegistry.getQueueSnapshot()
                : TicketExecutionRegistry.QueueSnapshot.builder()
                .activeCount(0).corePoolSize(4).maxPoolSize(16).queueSize(0).queueCapacity(100)
                .activeTicketIds(Collections.emptyList()).queuedTicketIds(Collections.emptyList()).build();
    }

    /**
     * S6: 仅工单申请人或 ADMIN/DBA 可重调度定时执行窗口
     */
    public void rescheduleTicket(Long ticketId, String operatorPrincipal, String newScheduledTime, String comment) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) throw new BusinessException("A0400", "工单不存在: #" + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        requireCanOperateTicket(ticket, operatorPrincipal, operator, "调整定时执行时间");

        if (!"WAITING_EXECUTION".equals(ticket.getStatus()) && !"APPROVED".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态为 " + ticket.getStatus() + "，非定时等待状态，无法修改执行时间");
        }
        if (newScheduledTime == null || newScheduledTime.trim().isEmpty()) {
            throw new BusinessException("A0400", "计划执行时间不能为空");
        }
        String opName = operator != null && operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;
        String oldWindow = ticket.getExecutionWindow() != null ? ticket.getExecutionWindow() : "未指定时间";
        String formattedWindow = newScheduledTime.trim().startsWith("计划定时执行:") ? newScheduledTime.trim() : "计划定时执行: " + newScheduledTime.trim();
        ticket.setExecutionWindow(formattedWindow);
        ticket.setStatus("WAITING_EXECUTION");
        sqlTicketMapper.updateById(ticket);

        appendLog(ticketId, operatorPrincipal, opName, "RESCHEDULE", "定时任务重调度节点",
                "变更计划执行时间：原设定 [" + oldWindow + "] ➔ 调整为 [" + newScheduledTime.trim() + "]" + formatCommentSuffix(comment));
        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "WAITING_EXECUTION"));
    }

    @Transactional(rollbackFor = Exception.class)
    public void submitDbaFeedback(Long ticketId, String operatorPrincipal, String status, Integer affectRows, Long durationMs, String feedbackNotes) {
        SqlTicket ticket = sqlTicketMapper.selectOne(
                new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (!isAdminOrDba(operator)) {
            throw new BusinessException("A0403", "仅 DBA 或管理员可提交线下执行反馈");
        }
        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, "提交线下执行反馈");
        if (ticket.getStatus() == null || !FEEDBACKABLE_TICKET_STATUSES.contains(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态为【" + ticket.getStatus() + "】，仅待 DBA 线下执行或等待执行中的工单可提交执行反馈");
        }
        SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        boolean isSuccess = "SUCCESS".equalsIgnoreCase(status) || "EXECUTED".equalsIgnoreCase(status);
        long cost = durationMs != null && durationMs > 0 ? durationMs : 100L;
        int rows = affectRows != null ? affectRows : (detail != null && detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 1);
        String opName = operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;

        if (isSuccess) {
            ticket.setStatus("EXECUTED");
            if (detail != null) {
                detail.setAffectRowsEstimate(rows);
                sqlTicketDetailMapper.updateById(detail);
            }
            sqlTicketMapper.updateById(ticket);
            String feedbackSql = "[DBA 线下执行] " + (feedbackNotes != null ? feedbackNotes : "执行成功");
            if (auditChainService != null) {
                auditChainService.appendAuditLog(ticketId, operatorPrincipal, feedbackSql, cost, "SUCCESS", null);
            } else {
                SqlAuditLog al = new SqlAuditLog();
                al.setTicketId(ticketId);
                al.setExecutor(operatorPrincipal);
                al.setExecuteSql(feedbackSql);
                al.setCostTimeMs(cost);
                al.setStatus("SUCCESS");
                sqlAuditLogMapper.insert(al);
            }
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "EXECUTED"));
            appendLog(ticketId, operatorPrincipal, opName, "DBA_FEEDBACK", "DBA线下执行节点",
                    "DBA线下执行完成，实际影响 " + rows + " 行" + (feedbackNotes != null ? "; " + feedbackNotes : ""));
            appendLog(ticketId, "system_archive", "系统自动化归档中心", "ARCHIVE", "变更归档完成节点",
                    "DBA线下执行完毕并完成结果反馈，工单已完成合规归档");
        } else {
            ticket.setStatus("FAILED");
            ticket.setReason((ticket.getReason() != null ? ticket.getReason() + " | " : "") + "[DBA 线下执行失败: " + (feedbackNotes != null ? feedbackNotes : "执行中断") + "]");
            sqlTicketMapper.updateById(ticket);
            if (auditChainService != null) {
                auditChainService.appendAuditLog(ticketId, operatorPrincipal, "[DBA 线下执行失败]", cost, "FAILED", feedbackNotes);
            } else {
                SqlAuditLog al = new SqlAuditLog();
                al.setTicketId(ticketId);
                al.setExecutor(operatorPrincipal);
                al.setExecuteSql("[DBA 线下执行失败]");
                al.setCostTimeMs(cost);
                al.setStatus("FAILED");
                al.setErrorTrace(feedbackNotes);
                sqlAuditLogMapper.insert(al);
            }
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "FAILED"));
            appendLog(ticketId, operatorPrincipal, opName, "DBA_FEEDBACK", "DBA线下执行节点",
                    "DBA线下执行失败: " + (feedbackNotes != null ? feedbackNotes : "执行中断"));
            appendLog(ticketId, "system_archive", "系统自动化归档中心", "ARCHIVE", "变更归档完成节点",
                    "DBA反馈执行失败，工单终止并归档记录");
        }
    }

    /**
     * B8/B9: 事务化行级锁驳回工单，严格校验操作人角色、业务资源组权限与工单状态，严禁将正在执行或已终态工单改为 REJECTED。
     */
    @Transactional(rollbackFor = Exception.class)
    public void rejectTicket(Long ticketId, String operatorPrincipal, String reason) {
        SqlTicket ticket = sqlTicketMapper.selectOne(
                new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: #" + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        if (operator == null) {
            throw new BusinessException("A0220", "审批人账号不存在或已失效");
        }
        if (!hasRole(operator, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR")) {
            throw new BusinessException("A0403", "无驳回审批权限");
        }
        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        requireTicketResourceGroupPermission(ticket, targetInst, operator, "驳回工单");

        String currentStatus = ticket.getStatus();
        if (currentStatus == null || !REJECTABLE_TICKET_STATUSES.contains(currentStatus)) {
            throw new BusinessException("A0400",
                    "当前工单状态为【" + currentStatus + "】，正在执行、已执行或已终态的工单严禁驳回！");
        }

        List<String> opRoles = userDisplayNameService.parseRoles(operator.getRole());
        boolean isAdminOrDba = hasAnyRole(opRoles, "ADMIN", "SUPER_ADMIN", "DBA");
        if (workflowRuntimeEngine != null && APPROVABLE_TICKET_STATUSES.contains(currentStatus) && !isAdminOrDba) {
            List<TicketApprovalStage> stages = workflowRuntimeEngine.listStages(ticketId);
            TicketApprovalStage activeStage = workflowRuntimeEngine.findActiveStage(stages);
            if (activeStage != null && !workflowRuntimeEngine.canOperatorApproveStage(activeStage, operator, opRoles, targetInst)) {
                throw new BusinessException("A0301",
                        "权限不足：当前审批阶段【" + activeStage.getStageName() + "】不在您的审核角色范围内，无法驳回");
            }
        }

        String safeReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "审核未通过，驳回修改";
        String updatedReason = (ticket.getReason() != null && !ticket.getReason().isEmpty() ? ticket.getReason() + " | " : "")
                + "[驳回原因: " + safeReason + "]";
        if (updatedReason.length() > 250) {
            updatedReason = updatedReason.substring(0, 247) + "...";
        }
        int updated = sqlTicketMapper.update(null, new UpdateWrapper<SqlTicket>()
                .eq("id", ticketId)
                .in("status", REJECTABLE_TICKET_STATUSES)
                .set("status", "REJECTED")
                .set("reason", updatedReason));
        if (updated != 1) {
            throw new BusinessException("A0400", "工单状态已发生变化，无法执行驳回操作");
        }
        ticket.setStatus("REJECTED");
        ticket.setReason(updatedReason);
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }

        if (workflowRuntimeEngine != null) {
            workflowRuntimeEngine.markStagesClosed(ticket, "REJECTED", safeReason);
        } else if (ticket.getFlowInstanceId() != null) {
            try {
                runtimeService.deleteProcessInstance(ticket.getFlowInstanceId(), "审批驳回: " + safeReason);
            } catch (Exception e) {
                log.warn("Delete Flowable process instance on reject {} failed: {}", ticket.getFlowInstanceId(), e.getMessage());
            }
        }

        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "REJECTED"));
        String opName = operator.getRealName() != null ? operator.getRealName() : operatorPrincipal;
        appendLog(ticketId, operatorPrincipal, opName, "REJECT", "审批驳回节点", "驳回原因：" + safeReason);
    }

    /**
     * 严格基于数据库 RBAC 角色与用户配置解析数据可见范围（无硬编码用户名特权）
     */
    public String resolveUserDataScope(String principal) {
        SysUser user = getSysUserByPrincipal(principal);
        if (user == null) return "SELF";
        if (user.getTicketDataScope() != null && !user.getTicketDataScope().trim().isEmpty()) {
            return user.getTicketDataScope().trim().toUpperCase(Locale.ROOT);
        }
        List<String> roles = userDisplayNameService.parseRoles(user.getRole());
        if (hasAnyRole(roles, "ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR")) return "ALL";
        if (hasAnyRole(roles, "DEV_LEAD", "LEAD")) return "RESOURCE_GROUP";
        return "SELF";
    }

    public Map<String, Object> getDataScopeInfo(String principal) {
        String scope = resolveUserDataScope(principal);
        Map<String, Object> result = new HashMap<>();
        result.put("scope", scope);
        result.put("idCard", principal);
        SysUser user = getSysUserByPrincipal(principal);
        if (user != null) {
            result.put("resourceGroups", userDisplayNameService.parseResourceGroups(user.getResourceGroup()));
            result.put("roles", userDisplayNameService.parseRoles(user.getRole()));
        }
        return result;
    }

    /**
     * S6: 构造无条件强制 SELF / RESOURCE_GROUP 数据范围隔离的工单查询条件
     * （供 listUserTickets、pageUserTickets、DashboardService 统一复用）
     */
    public QueryWrapper<SqlTicket> buildScopedTicketQuery(String principal, String userPerspective) {
        QueryWrapper<SqlTicket> qw = new QueryWrapper<>();
        SysUser user = getSysUserByPrincipal(principal);
        String scope = resolveUserDataScope(principal);
        Set<String> ownIds = collectOwnApplicantIdentifiers(principal, user);

        if ("SELF".equals(scope)) {
            // 无条件强制 SELF 隔离，彻底无视客户端传入的 userPerspective
            if (ownIds.isEmpty()) {
                qw.eq("1", 0);
            } else {
                qw.in("applicant_id_card", ownIds);
            }
        } else if ("RESOURCE_GROUP".equals(scope)) {
            if ("MINE".equalsIgnoreCase(userPerspective)) {
                if (ownIds.isEmpty()) qw.eq("1", 0);
                else qw.in("applicant_id_card", ownIds);
            } else {
                List<Long> allowedInstanceIds = resolveAccessibleInstanceIdsForResourceGroup(user);
                qw.and(w -> {
                    boolean added = false;
                    if (!ownIds.isEmpty()) {
                        w.in("applicant_id_card", ownIds);
                        added = true;
                    }
                    if (!allowedInstanceIds.isEmpty()) {
                        if (added) w.or().in("instance_id", allowedInstanceIds);
                        else {
                            w.in("instance_id", allowedInstanceIds);
                            added = true;
                        }
                    }
                    if (!added) {
                        w.eq("1", 0);
                    }
                });
            }
        } else {
            // ALL scope (ADMIN/DBA/AUDITOR): 仅当显式请求 MINE 视角时过滤本人
            if ("MINE".equalsIgnoreCase(userPerspective) && !ownIds.isEmpty()) {
                qw.in("applicant_id_card", ownIds);
            }
        }
        return qw;
    }

    private Map<String, SysUser> batchGetSysUsersByIdentifiers(Collection<String> identifiers) {
        if (identifiers == null || identifiers.isEmpty()) return Collections.emptyMap();
        Set<String> cleanIds = new LinkedHashSet<>();
        for (String id : identifiers) {
            if (id != null && !id.trim().isEmpty()) cleanIds.add(id.trim());
        }
        if (cleanIds.isEmpty()) return Collections.emptyMap();

        List<SysUser> users = sysUserMapper.selectList(new QueryWrapper<SysUser>()
                .select("id", "username", "real_name", "id_card", "phone")
                .and(w -> w.in("username", cleanIds).or().in("id_card", cleanIds)));
        Map<String, SysUser> userMap = new HashMap<>();
        if (users != null) {
            for (SysUser u : users) {
                if (u.getUsername() != null && !u.getUsername().trim().isEmpty()) {
                    userMap.putIfAbsent(u.getUsername().trim(), u);
                }
                if (u.getIdCard() != null && !u.getIdCard().trim().isEmpty() && !"0".equals(u.getIdCard().trim())) {
                    userMap.putIfAbsent(u.getIdCard().trim(), u);
                }
            }
        }
        return userMap;
    }

    private void enrichTicketsDisplayInfo(List<SqlTicket> tickets) {
        if (tickets == null || tickets.isEmpty()) return;
        List<String> identifiers = new ArrayList<>(tickets.size());
        for (SqlTicket t : tickets) {
            if (t != null && t.getApplicantIdCard() != null && !t.getApplicantIdCard().trim().isEmpty()) {
                identifiers.add(t.getApplicantIdCard().trim());
            }
        }
        Map<String, SysUser> userMap = batchGetSysUsersByIdentifiers(identifiers);
        for (SqlTicket ticket : tickets) {
            if (ticket == null) continue;
            String key = ticket.getApplicantIdCard() != null ? ticket.getApplicantIdCard().trim() : "";
            SysUser u = key.isEmpty() ? null : userMap.get(key);
            if (u != null && u.getRealName() != null && !u.getRealName().trim().isEmpty()) {
                ticket.setApplicantName(u.getRealName().replaceAll("[\\(（].*?[\\)）]", "").trim());
            } else if (ticket.getApplicantName() != null) {
                ticket.setApplicantName(ticket.getApplicantName().replaceAll("[\\(（].*?[\\)）]", "").trim());
            }
        }
    }

    private void enrichTicketDisplayInfo(SqlTicket ticket) {
        if (ticket == null) return;
        enrichTicketsDisplayInfo(Collections.singletonList(ticket));
    }

    public List<SqlTicket> listUserTickets(String principal) {
        QueryWrapper<SqlTicket> qw = buildScopedTicketQuery(principal, null).orderByDesc("id").last("LIMIT 500");
        List<SqlTicket> list = sqlTicketMapper.selectList(qw);
        enrichTicketsDisplayInfo(list);
        return list;
    }

    public PageResultDTO<SqlTicket> pageUserTickets(String principal, int page, int size, String status,
            String userPerspective, Long instanceId, String type, String keyword) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 10, MAX_PAGE_SIZE));

        QueryWrapper<SqlTicket> qw = buildScopedTicketQuery(principal, userPerspective).orderByDesc("id");
        if (status != null && !status.trim().isEmpty()) qw.eq("status", status.trim());
        if (instanceId != null) qw.eq("instance_id", instanceId);
        if (type != null && !type.trim().isEmpty()) qw.eq("type", type.trim());
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("applicant_name", kw).or().like("reason", kw).or().like("db_name", kw));
        }

        Page<SqlTicket> mpPage = new Page<>(safePage, safeSize);
        Page<SqlTicket> result = sqlTicketMapper.selectPage(mpPage, qw);
        enrichTicketsDisplayInfo(result.getRecords());
        return PageResultDTO.<SqlTicket>builder()
                .records(result.getRecords()).total(result.getTotal())
                .current(result.getCurrent()).size(result.getSize()).pages(result.getPages()).build();
    }

    /**
     * S6/S12: 单次查 opLogs、单次解析 ApproverInfo（零重复全表查用户），强制可见性鉴权
     */
    public Map<String, Object> getTicketDetail(Long ticketId, String currentPrincipal) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) return null;
        SysUser currentUser = getSysUserByPrincipal(currentPrincipal);
        if (!canViewTicket(ticket, currentPrincipal, currentUser)) {
            return null;
        }
        enrichTicketDisplayInfo(ticket);

        List<String> roles = currentUser != null ? userDisplayNameService.parseRoles(currentUser.getRole()) : Collections.emptyList();
        boolean isAdmin = hasAnyRole(roles, "ADMIN", "SUPER_ADMIN");
        boolean isDba = hasAnyRole(roles, "DBA");
        boolean isDevLead = hasAnyRole(roles, "DEV_LEAD", "LEAD");
        boolean isAuditor = hasAnyRole(roles, "AUDITOR");

        SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        List<SqlAuditLog> auditLogs = sqlAuditLogMapper.selectList(new QueryWrapper<SqlAuditLog>().eq("ticket_id", ticketId).orderByDesc("id").last("LIMIT 200"));
        List<TicketOperationLog> opLogs = getTicketLogs(ticketId);

        DbInstance targetInst = ticket.getInstanceId() != null ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        boolean inResourceGroupScope = hasTicketResourceGroupPermission(ticket, targetInst, currentUser);

        boolean canApprove = inResourceGroupScope
                && ticket.getStatus() != null && APPROVABLE_TICKET_STATUSES.contains(ticket.getStatus())
                && (isAdmin || isDba || isDevLead || isAuditor);
        boolean canSubmitFeedback = inResourceGroupScope
                && (isAdmin || isDba)
                && ticket.getStatus() != null && FEEDBACKABLE_TICKET_STATUSES.contains(ticket.getStatus());
        boolean canExecuteNow = inResourceGroupScope
                && (isAdmin || isDba)
                && (ticket.getStatus() != null && EXECUTABLE_TICKET_STATUSES.contains(ticket.getStatus()));

        Map<String, Object> result = new HashMap<>();
        result.put("ticket", ticket);
        result.put("detail", detail);
        result.put("auditLogs", auditLogs);
        result.put("canApprove", canApprove);
        result.put("canSubmitFeedback", canSubmitFeedback);
        result.put("canExecuteNow", canExecuteNow);
        result.put("operatorName", currentUser != null && currentUser.getRealName() != null ? currentUser.getRealName() : currentPrincipal);

        // 单次解析 ApproverInfo，并复用于 flowNodes 构建
        ApproverInfo approverInfo = resolveApproverInfo(ticket, detail, opLogs);
        int affectRows = detail != null && detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 0;
        String type = ticket.getType() != null ? ticket.getType() : "SQL_AUDIT";
        String sql = detail != null && detail.getSqlText() != null ? detail.getSqlText().toUpperCase(Locale.ROOT) : "";
        boolean hasDdl = "DDL".equals(type) || "DDL_CHANGE".equals(type)
                || sql.contains("CREATE ") || sql.contains("ALTER ") || sql.contains("DROP ") || sql.contains("TRUNCATE ");

        int threshold = approverInfo.threshold > 0 ? approverInfo.threshold : 1000;
        String spel = (approverInfo.spelExpression != null && !approverInfo.spelExpression.isEmpty())
                ? approverInfo.spelExpression : String.format("#{affectRows > %d || hasDdl == true}", threshold);
        boolean isHighRisk = approverInfo.isHighRisk;

        Map<String, Object> wfInfo = new HashMap<>();
        wfInfo.put("templateId", ticket.getWorkflowTemplateId());
        wfInfo.put("templateName", ticket.getWorkflowTemplateName() != null ? ticket.getWorkflowTemplateName() : "DML 影响行数智能条件分支审批流");
        wfInfo.put("routingReason", isHighRisk
                ? "智能决策自动命中：触发高危阈值管控分支，由专业 DBA 运维专家进行安全复核"
                : "智能决策自动命中：符合常规低危变更放行标准，由申请人所属资源组直属开发组长初审");
        wfInfo.put("triggerCondition", isHighRisk ? ("影响行数 > " + threshold + " 或 包含 DDL") : ("影响行数 ≤ " + threshold + " 且 为纯 DML"));
        wfInfo.put("spelExpression", spel);
        result.put("workflowTemplateInfo", wfInfo);

        List<TicketApprovalStage> runtimeStages = workflowRuntimeEngine != null
                ? workflowRuntimeEngine.ensureStagesForTicket(ticket, detail, targetInst)
                : Collections.emptyList();
        result.put("approvalStages", runtimeStages);

        boolean isFinalApprovalStep = true;
        int currentStageNumber = 1;
        int totalManualStages = 1;
        int stageApprovedCount = 0;
        String nextStageName = "";
        if (!runtimeStages.isEmpty()) {
            List<TicketApprovalStage> humanStages = runtimeStages.stream()
                    .filter(s -> !"SYSTEM".equalsIgnoreCase(s.getApproverType())).toList();
            totalManualStages = Math.max(1, humanStages.size());
            TicketApprovalStage activeStage = workflowRuntimeEngine.findActiveStage(runtimeStages);
            stageApprovedCount = (int) humanStages.stream().filter(s -> "APPROVED".equalsIgnoreCase(s.getStatus())).count();
            if (activeStage != null) {
                int idxInHuman = 0;
                for (int i = 0; i < humanStages.size(); i++) {
                    if (Objects.equals(humanStages.get(i).getId(), activeStage.getId())) {
                        idxInHuman = i;
                        break;
                    }
                }
                currentStageNumber = idxInHuman + 1;
                if (idxInHuman + 1 < humanStages.size()) {
                    isFinalApprovalStep = false;
                    nextStageName = humanStages.get(idxInHuman + 1).getStageName();
                } else {
                    isFinalApprovalStep = true;
                }
                // 更新可审批判断：精确按当前激活阶段的指派配置判定
                canApprove = inResourceGroupScope
                        && ticket.getStatus() != null && APPROVABLE_TICKET_STATUSES.contains(ticket.getStatus())
                        && workflowRuntimeEngine.canOperatorApproveStage(activeStage, currentUser, roles, targetInst);
                result.put("canApprove", canApprove);
                approverInfo.nodeName = activeStage.getStageName();
                approverInfo.targetRole = activeStage.getApproverValue();
                approverInfo.eligibleApprovers = workflowRuntimeEngine.resolveDisplayNamesForStage(activeStage, targetInst);
            }
        }

        Map<String, Object> gwDecision = new HashMap<>();
        gwDecision.put("isHighRisk", isHighRisk);
        gwDecision.put("matchedRole", approverInfo.targetRole != null ? approverInfo.targetRole : (isHighRisk ? "DBA" : "DEV_LEAD"));
        gwDecision.put("matchedBranch", isHighRisk ? "左分支 (高危管控流)" : "右分支 (常规放行流)");
        gwDecision.put("spelExpression", spel);
        gwDecision.put("threshold", threshold);
        gwDecision.put("affectRows", affectRows);
        gwDecision.put("hasDdl", hasDdl);
        gwDecision.put("targetNodeName", approverInfo.nodeName);
        gwDecision.put("eligibleApprovers", approverInfo.eligibleApprovers);
        gwDecision.put("targetApprover", approverInfo.eligibleApprovers.isEmpty() ? "全员" : String.join("、", approverInfo.eligibleApprovers));
        gwDecision.put("matchedRule", String.format("智能排他网关判定：预执行累计影响行数为 %d 行（判定阈值：%d 行，SpEL: %s） ➔ 路由至【%s】",
                affectRows, threshold, spel, approverInfo.nodeName));
        gwDecision.put("isFinalApprovalStep", isFinalApprovalStep);
        gwDecision.put("stageApprovedCount", stageApprovedCount);
        gwDecision.put("currentStageNumber", currentStageNumber);
        gwDecision.put("totalManualStages", totalManualStages);
        gwDecision.put("nextStageName", nextStageName);
        result.put("gatewayDecision", gwDecision);
        result.put("isFinalApprovalStep", isFinalApprovalStep);

        Map<String, String> clientMeta = parseClientRecordMeta(detail != null ? detail.getCustomFieldValues() : null);
        result.put("flowNodes", buildFlowNodes(ticket, detail, auditLogs, opLogs, approverInfo));
        result.put("operationLogs", opLogs);
        result.put("instanceName", targetInst != null
                ? targetInst.getName()
                : (clientMeta.containsKey("clientConnectionName")
                        ? ("[本地直连] " + clientMeta.get("clientConnectionName"))
                        : ("实例 #" + ticket.getInstanceId())));
        result.put("env", targetInst != null && targetInst.getEnv() != null
                ? targetInst.getEnv()
                : clientMeta.getOrDefault("env", "UNKNOWN"));
        result.put("dbType", targetInst != null && targetInst.getDbType() != null
                ? targetInst.getDbType()
                : clientMeta.getOrDefault("dbType", ""));
        result.put("statementResults", statementResultMapper != null
                ? statementResultMapper.selectList(new QueryWrapper<TicketStatementResult>()
                        .eq("ticket_id", ticketId).orderByAsc("stmt_index"))
                : Collections.emptyList());

        Set<String> ownIds = collectOwnApplicantIdentifiers(currentPrincipal, currentUser);
        boolean isApplicant = ticket.getApplicantIdCard() != null && ownIds.contains(ticket.getApplicantIdCard().trim());
        String st = ticket.getStatus() != null ? ticket.getStatus().toUpperCase(Locale.ROOT) : "";
        boolean finalCanApprove = Boolean.TRUE.equals(result.get("canApprove"));
        boolean canReject = inResourceGroupScope
                && REJECTABLE_TICKET_STATUSES.contains(st)
                && ((isAdmin || isDba) || finalCanApprove);
        boolean canWithdraw = (isApplicant || isAdmin || isDba)
                && ("AUDITING".equals(st) || "PENDING_APPROVAL".equals(st) || "WAITING_EXECUTION".equals(st) || "SCHEDULED".equals(st));
        boolean canTerminate = (isApplicant || isAdmin || isDba)
                && !"EXECUTED".equals(st) && !"TERMINATED".equals(st) && !"EXECUTING".equals(st);
        boolean canCancel = (isAdmin || isDba) && "EXECUTING".equals(st);
        boolean canResume = (isAdmin || isDba) && ("FAILED".equals(st) || "CANCELLED".equals(st));
        boolean canResubmit = (isApplicant || isAdmin || isDba)
                && ("REJECTED".equals(st) || "TERMINATED".equals(st) || "FAILED".equals(st));
        boolean canUrge = (isApplicant || isAdmin || isDba)
                && ("AUDITING".equals(st) || "PENDING_APPROVAL".equals(st));

        result.put("canReject", canReject);
        result.put("canWithdraw", canWithdraw);
        result.put("canTerminate", canTerminate);
        result.put("canCancel", canCancel);
        result.put("canResume", canResume);
        result.put("canResubmit", canResubmit);
        result.put("canUrge", canUrge);
        result.put("currentActiveStepIndex", calculateActiveStepIndex(ticket.getStatus()));
        result.put("currentUserName", currentUser != null && currentUser.getRealName() != null ? currentUser.getRealName() : currentPrincipal);
        result.put("currentUserRole", isAdmin ? "系统管理员" : (isDba ? "DBA运维" : (isDevLead ? "开发组长" : "开发人员")));
        result.put("isAdmin", isAdmin);

        int actualRows = detail != null && detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 0;
        long totalCost = 0;
        if (auditLogs != null) {
            for (SqlAuditLog al : auditLogs) {
                if (al.getCostTimeMs() != null) totalCost += al.getCostTimeMs();
            }
        }
        if (totalCost == 0) totalCost = 15L;
        Map<String, Object> execInfo = new HashMap<>();
        execInfo.put("actualAffectRows", actualRows > 0 ? actualRows : (hasDdl ? 0 : 1));
        execInfo.put("durationMs", totalCost);
        execInfo.put("proofHash", "PROOF-" + ticketId + "-" + Math.abs(ticket.hashCode()));
        result.put("executionInfo", execInfo);

        return result;
    }

    public static class ApproverInfo {
        public String nodeName;
        public String roleDesc;
        public String targetRole;
        public boolean isHighRisk;
        public int threshold;
        public String spelExpression;
        public List<String> eligibleApprovers = new ArrayList<>();
        public WorkflowTemplate template;
    }

    /**
     * S12: 按需查询目标角色审批人（投影轻量列 + SQL 过滤 + LIMIT 50），杜绝全表扫描 sys_user
     */
    private List<SysUser> queryEligibleApproverUsers(String... roles) {
        QueryWrapper<SysUser> qw = new QueryWrapper<SysUser>()
                .select("id", "username", "real_name", "role", "resource_group")
                .eq("status", 1)
                .and(w -> {
                    for (String r : roles) {
                        w.or().like("role", r);
                    }
                })
                .last("LIMIT 50");
        List<SysUser> list = sysUserMapper.selectList(qw);
        return list != null ? list : Collections.emptyList();
    }

    private ApproverInfo resolveApproverInfo(SqlTicket ticket, SqlTicketDetail detail, List<TicketOperationLog> opLogs) {
        ApproverInfo info = new ApproverInfo();
        SysUser applicantUser = getSysUserByPrincipal(ticket.getApplicantIdCard());
        List<String> applicantGroups = applicantUser != null ? userDisplayNameService.parseResourceGroups(applicantUser.getResourceGroup()) : Collections.emptyList();

        DbInstance instance = (ticket.getInstanceId() != null && ticket.getInstanceId() > 0)
                ? dbInstanceMapper.selectById(ticket.getInstanceId()) : null;
        if (AUTO_RECORD_WINDOW.equals(ticket.getExecutionWindow())) {
            info.nodeName = "非生产环境默认审核通过（仅留存修改记录）";
            info.roleDesc = "系统非生产免审留痕策略";
            info.targetRole = "SYSTEM";
            info.isHighRisk = false;
            info.threshold = 999999;
            info.spelExpression = "#{env in {'DEV','SIT','UAT','TEST','LOCAL'}}";
            info.eligibleApprovers = List.of("系统默认审核通过（仅留痕）");
            return info;
        }
        if (instance != null && isNonProdEnv(instance.getEnv())
                && (AUTO_EXECUTE_WINDOW.equals(ticket.getExecutionWindow()) || "测试环境免审批直通执行".equals(ticket.getExecutionWindow()))) {
            info.nodeName = "测试环境免审批直通 (自动放行执行)";
            info.roleDesc = "系统自动化免审直通网关";
            info.targetRole = "SYSTEM";
            info.isHighRisk = false;
            info.threshold = 999999;
            info.spelExpression = "#{env in {'DEV','SIT','UAT','TEST','LOCAL'}}";
            info.eligibleApprovers = List.of("系统免审直通执行引擎");
            return info;
        }

        int affectRows = detail != null && detail.getAffectRowsEstimate() != null ? detail.getAffectRowsEstimate() : 0;
        String type = ticket.getType() != null ? ticket.getType() : "SQL_AUDIT";
        String sql = detail != null && detail.getSqlText() != null ? detail.getSqlText().toUpperCase(Locale.ROOT) : "";
        boolean hasDdl = "DDL".equals(type) || "DDL_CHANGE".equals(type)
                || sql.contains("CREATE ") || sql.contains("ALTER ") || sql.contains("DROP ") || sql.contains("TRUNCATE ");

        WorkflowTemplate template = null;
        if (ticket.getWorkflowTemplateId() != null && ticket.getWorkflowTemplateId() > 0) {
            template = workflowTemplateMapper.selectById(ticket.getWorkflowTemplateId());
        }
        if (template == null) {
            try {
                RoutingPreviewDTO preview = workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                        .instanceId(ticket.getInstanceId()).ticketType(type).expectedRows(affectRows)
                        .sqlSnippet(detail != null ? detail.getSqlText() : "").build());
                if (preview != null && preview.getTemplateId() != null) {
                    template = workflowTemplateMapper.selectById(preview.getTemplateId());
                    ticket.setWorkflowTemplateId(preview.getTemplateId());
                    ticket.setWorkflowTemplateName(preview.getTemplateName());
                }
            } catch (Exception ignored) {}
        }

        int stageApproved = extractCurrentCycleStageLogs(opLogs).size();
        String tplName = template != null && template.getTemplateName() != null ? template.getTemplateName() : "";

        if (tplName.contains("四级") || tplName.contains("三级")) {
            boolean is4Level = tplName.contains("四级");
            info.template = template;
            info.threshold = is4Level ? 999999 : 0;
            info.isHighRisk = !is4Level;
            info.spelExpression = is4Level ? "#{nodeIndex == 1 ? auto_pass : manual_review}" : "#{hasDdl == true}";

            List<String> eligible = new ArrayList<>();
            if (stageApproved == 0) {
                info.nodeName = is4Level ? "业务开发组长初审 (四级流程第 2 级)" : "业务开发组长初审 (三级流程第 1 级)";
                info.roleDesc = "业务开发组长初审";
                info.targetRole = "DEV_LEAD";
                for (SysUser u : queryEligibleApproverUsers("DEV_LEAD", "LEAD", "ADMIN")) {
                    List<String> roles = userDisplayNameService.parseRoles(u.getRole());
                    if (hasAnyRole(roles, "DEV_LEAD", "LEAD", "ADMIN")) {
                        List<String> userGroups = userDisplayNameService.parseResourceGroups(u.getResourceGroup());
                        boolean groupMatched = applicantGroups.isEmpty() || applicantGroups.stream().anyMatch(userGroups::contains)
                                || userGroups.contains("全平台最高决策组") || userGroups.contains("全部业务资源组通用") || hasAnyRole(roles, "ADMIN");
                        if (groupMatched) {
                            addUniqueName(eligible, u, " (开发组长)");
                        }
                    }
                }
            } else if (stageApproved == 1) {
                info.nodeName = is4Level ? "核心DBA安全复核 (四级流程第 3 级)" : "核心DBA技术复审 (三级流程第 2 级)";
                info.roleDesc = "核心数据库管理员安全复审";
                info.targetRole = "DBA";
                for (SysUser u : queryEligibleApproverUsers("DBA", "ADMIN")) {
                    List<String> roles = userDisplayNameService.parseRoles(u.getRole());
                    if (hasAnyRole(roles, "DBA", "ADMIN")) {
                        addUniqueName(eligible, u, " (核心 DBA)");
                    }
                }
            } else {
                info.nodeName = is4Level ? "运维安全总监终审 (四级流程第 4 级)" : "系统管理员终审 (三级流程第 3 级)";
                info.roleDesc = is4Level ? "运维安全总监终审 (ADMIN)" : "系统管理员终审";
                info.targetRole = "ADMIN";
                for (SysUser u : queryEligibleApproverUsers("ADMIN")) {
                    List<String> roles = userDisplayNameService.parseRoles(u.getRole());
                    if (hasAnyRole(roles, "ADMIN", "SUPER_ADMIN")) {
                        addUniqueName(eligible, u, " (超级管理员)");
                    }
                }
            }
            if (eligible.isEmpty()) eligible.add("系统管理员");
            info.eligibleApprovers = eligible;
            return info;
        }

        int threshold = (template != null && template.getAffectRowsThreshold() != null && template.getAffectRowsThreshold() > 0)
                ? template.getAffectRowsThreshold() : 1000;
        String dimension = (template != null && template.getConditionDimension() != null) ? template.getConditionDimension() : "AFFECT_ROWS";
        String highRiskRole = (template != null && template.getHighRiskRole() != null && !template.getHighRiskRole().isEmpty())
                ? template.getHighRiskRole() : "DBA";
        String lowRiskRole = (template != null && template.getLowRiskRole() != null && !template.getLowRiskRole().isEmpty())
                ? template.getLowRiskRole() : "DEV_LEAD";

        boolean isHighRisk = "CHANGE_TYPE".equalsIgnoreCase(dimension) ? hasDdl :
                ("COMPOSITE".equalsIgnoreCase(dimension) ? (affectRows > threshold || hasDdl) : affectRows > threshold);
        String targetRole = isHighRisk ? highRiskRole : lowRiskRole;
        info.template = template;
        info.threshold = threshold;
        info.isHighRisk = isHighRisk;
        info.targetRole = targetRole;
        info.spelExpression = (template != null && template.getSpelExpression() != null && !template.getSpelExpression().isEmpty())
                ? template.getSpelExpression() : String.format("#{affectRows > %d || hasDdl == true}", threshold);

        List<String> eligible = new ArrayList<>();
        if ("DBA".equalsIgnoreCase(targetRole)) {
            info.nodeName = isHighRisk ? "核心数据库管理员安全复核 (触发高危管控)" : "核心数据库管理员安全复核";
            info.roleDesc = "核心数据库管理员安全复审";
            for (SysUser u : queryEligibleApproverUsers("DBA", "ADMIN")) {
                if (hasAnyRole(userDisplayNameService.parseRoles(u.getRole()), "DBA", "ADMIN")) {
                    addUniqueName(eligible, u, " (核心 DBA)");
                }
            }
            if (eligible.isEmpty()) eligible.add("核心 DBA 管理员");
        } else if ("ADMIN".equalsIgnoreCase(targetRole)) {
            info.nodeName = "系统超级管理员终审 (高危审批分支)";
            info.roleDesc = "系统超级管理员终审";
            for (SysUser u : queryEligibleApproverUsers("ADMIN")) {
                if (hasAnyRole(userDisplayNameService.parseRoles(u.getRole()), "ADMIN", "SUPER_ADMIN")) {
                    addUniqueName(eligible, u, " (系统超级管理员)");
                }
            }
            if (eligible.isEmpty()) eligible.add("系统管理员");
        } else {
            info.nodeName = "业务开发组长初审 (常规放行分支)";
            info.roleDesc = "业务开发组长初审";
            List<SysUser> candidates = queryEligibleApproverUsers("DEV_LEAD", "LEAD", "ADMIN");
            for (SysUser u : candidates) {
                List<String> roles = userDisplayNameService.parseRoles(u.getRole());
                if (hasAnyRole(roles, "DEV_LEAD", "LEAD")) {
                    List<String> uGroups = userDisplayNameService.parseResourceGroups(u.getResourceGroup());
                    if (applicantGroups.stream().anyMatch(uGroups::contains)) {
                        addUniqueName(eligible, u, " (业务开发组长)");
                    }
                }
            }
            if (eligible.isEmpty()) {
                for (SysUser u : candidates) {
                    if (hasAnyRole(userDisplayNameService.parseRoles(u.getRole()), "DEV_LEAD", "LEAD", "ADMIN")) {
                        addUniqueName(eligible, u, " (开发组长)");
                    }
                }
            }
            if (eligible.isEmpty()) eligible.add("业务开发组长");
        }

        info.eligibleApprovers = eligible;
        return info;
    }

    /**
     * S6/S11/S15: 加急催办（归属/ADMIN/DBA 鉴权 + 有界冷却缓存 + 异步通知）
     */
    public Map<String, Object> urgeTicket(Long ticketId, String operatorPrincipal, String urgeReason) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: " + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        requireCanOperateTicket(ticket, operatorPrincipal, operator, "加急催办");

        if ("EXECUTED".equals(ticket.getStatus()) || "REJECTED".equals(ticket.getStatus()) || "TERMINATED".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单已闭环归档，无需催办！");
        }

        long now = System.currentTimeMillis();
        Long lastUrge = urgeCooldownTracker.get(ticketId);
        if (lastUrge != null && (now - lastUrge) < URGE_COOLDOWN_MS) {
            long remainingSec = (URGE_COOLDOWN_MS - (now - lastUrge)) / 1000;
            throw new BusinessException("A0429", "您刚已发起过催办，请等待 " + remainingSec + " 秒后再次催办");
        }
        urgeCooldownTracker.put(ticketId, now, URGE_COOLDOWN_MS);

        SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        List<TicketOperationLog> opLogs = getTicketLogs(ticketId);
        ApproverInfo approverInfo = resolveApproverInfo(ticket, detail, opLogs);
        List<String> targetApprovers = approverInfo.eligibleApprovers != null ? approverInfo.eligibleApprovers : List.of("当前审批责任人");

        String operatorName = operator != null && operator.getRealName() != null ? operator.getRealName()
                : (operator != null ? operator.getUsername() : operatorPrincipal);
        String reasonText = (urgeReason != null && !urgeReason.trim().isEmpty()) ? urgeReason : "业务发布在即，请尽快完成工单审核与执行";
        String comment = String.format("申请人【%s】发起加急催办：【%s】；已异步通知当前审批责任人【%s】。",
                operatorName, reasonText, String.join("、", targetApprovers));

        appendLog(ticketId, operatorPrincipal, operatorName, "URGE", "审批加急催办", comment);
        eventPublisher.publishEvent(TicketNotificationEvent.urge(ticket, operatorName, reasonText));

        Map<String, Object> res = new HashMap<>();
        res.put("ticketId", ticketId);
        res.put("nodeName", approverInfo.nodeName);
        res.put("targetApprovers", targetApprovers);
        res.put("channels", List.of("企业微信工作消息", "阿里钉钉工作通知", "字节飞书交互卡片", "系统站内待办通知"));
        res.put("urgeTime", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        res.put("message", String.format("已向【%s】派发加急催办通知！", String.join("、", targetApprovers)));
        return res;
    }

    /**
     * S6: 仅工单申请人或 ADMIN/DBA 可终止工单
     */
    @Transactional(rollbackFor = Exception.class)
    public SqlTicket terminateTicket(Long ticketId, String operatorPrincipal, String reason) {
        SqlTicket ticket = sqlTicketMapper.selectOne(new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: " + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        requireCanOperateTicket(ticket, operatorPrincipal, operator, "终止工单");

        if ("TERMINATED".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单已处于终止状态，无需重复终止！");
        }
        if ("EXECUTED".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "已成功执行并归档的工单无法终止！");
        }
        if ("EXECUTING".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "工单正在数据库中实时执行，请先使用「取消执行」中止活跃 SQL 语句！");
        }

        String operatorName = operator != null ? userDisplayNameService.getDisplayName(operator) : operatorPrincipal;
        ticket.setStatus("TERMINATED");
        sqlTicketMapper.updateById(ticket);

        if (workflowRuntimeEngine != null) {
            workflowRuntimeEngine.markStagesClosed(ticket, "CANCELLED", "用户主动终止流程: " + reason);
        } else if (ticket.getFlowInstanceId() != null) {
            try {
                runtimeService.deleteProcessInstance(ticket.getFlowInstanceId(), "用户主动终止流程: " + reason);
            } catch (Exception e) {
                log.warn("Terminate Flowable process instance {} failed: {}", ticket.getFlowInstanceId(), e.getMessage());
            }
        }

        String reasonText = (reason != null && !reason.trim().isEmpty()) ? reason : "业务需要终止工单流程";
        appendLog(ticketId, operatorPrincipal, operatorName, "TERMINATE", "工单流程终止",
                String.format("操作人【%s】主动终止工单流程。终止说明：【%s】", operatorName, reasonText));
        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "TERMINATED"));
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }
        return ticket;
    }

    @Transactional(rollbackFor = Exception.class)
    public SqlTicket withdrawTicket(Long ticketId, String operatorPrincipal) {
        SqlTicket ticket = sqlTicketMapper.selectOne(new QueryWrapper<SqlTicket>().eq("id", ticketId).last("FOR UPDATE"));
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: " + ticketId);
        String st = ticket.getStatus() != null ? ticket.getStatus().toUpperCase(Locale.ROOT) : "";
        if ("EXECUTING".equals(st)) {
            throw new BusinessException("A0400", "工单正在实时执行中，无法撤回，请联系 DBA 取消执行！");
        }
        if (!"AUDITING".equals(st) && !"PENDING_APPROVAL".equals(st) && !"WAITING_EXECUTION".equals(st) && !"SCHEDULED".equals(st)) {
            throw new BusinessException("A0400", "当前工单状态【" + st + "】不支持撤回操作！");
        }

        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        requireCanOperateTicket(ticket, operatorPrincipal, operator, "撤回工单");
        String operatorName = operator != null ? userDisplayNameService.getDisplayName(operator) : operatorPrincipal;

        ticket.setStatus("TERMINATED");
        sqlTicketMapper.updateById(ticket);

        if (workflowRuntimeEngine != null) {
            workflowRuntimeEngine.markStagesClosed(ticket, "CANCELLED", "申请人撤回工单");
        } else if (ticket.getFlowInstanceId() != null) {
            try {
                runtimeService.deleteProcessInstance(ticket.getFlowInstanceId(), "申请人撤回工单");
            } catch (Exception e) {
                log.warn("Terminate Flowable process instance on withdraw {} failed: {}", ticket.getFlowInstanceId(), e.getMessage());
            }
        }

        appendLog(ticketId, operatorPrincipal, operatorName, "WITHDRAW", "工单主动撤回",
                String.format("申请人【%s】主动撤回工单，终止当前审批流并返回重新编辑。", operatorName));
        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "WITHDRAWN"));
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }
        return ticket;
    }

    /**
     * S6: 仅工单申请人或 ADMIN/DBA 可重新提交，且强制复跑实例操作权限、SQL AST 预检与 Lint 校验
     */
    public SqlTicket resubmitTicket(Long ticketId, String operatorPrincipal, String sqlText,
                                    String rollbackSqlText, String reason, Integer expectedRows, String customFieldValues) {
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null) throw new BusinessException("A0404", "工单不存在: " + ticketId);
        SysUser operator = getSysUserByPrincipal(operatorPrincipal);
        requireCanOperateTicket(ticket, operatorPrincipal, operator, "修改并重新提交工单");

        if (!"REJECTED".equals(ticket.getStatus()) && !"TERMINATED".equals(ticket.getStatus()) && !"FAILED".equals(ticket.getStatus())) {
            throw new BusinessException("A0400", "当前工单状态【" + ticket.getStatus() + "】不支持重新修改提交！");
        }

        DbInstance instance = dbInstanceMapper.selectById(ticket.getInstanceId());
        if (instance == null) throw new BusinessException("A0404", "目标数据库实例不存在");

        String operatorName = operator != null ? userDisplayNameService.getDisplayName(operator) : operatorPrincipal;
        String rawSql = sqlText != null ? sqlText : "";
        String rawRollback = rollbackSqlText != null ? rollbackSqlText : "";

        validateInstanceOperations(instance, ticket.getType(), rawSql);
        if (!rawSql.trim().isEmpty()) {
            validateSqlAndRollback(rawSql, rawRollback, instance.getDbType());
            // S6: resubmit 必须复跑引擎 AST 预检与 SQL Lint 检查，严禁绕过
            String type = ticket.getType();
            if ("SQL_AUDIT".equals(type) || "DML".equals(type) || "DDL".equals(type)
                    || "DML_CHANGE".equals(type) || "DDL_CHANGE".equals(type) || "DATA_RECOVERY".equals(type)) {
                getEnginePlugin(instance.getDbType()).preCheck(rawSql);
                if (sqlAuditRuleEngine != null) {
                    SqlAuditRuleEngine.AuditReport ruleReport = sqlAuditRuleEngine.evaluate(rawSql, instance.getDbType(), instance.getEnv());
                    if (ruleReport != null && !ruleReport.isPassed()) {
                        throw new BusinessException("A0400", SqlAuditRuleEngine.formatBlockingMessage(ruleReport));
                    }
                }
                sqlLintService.explainCheck(instance, ticket.getDbName(), rawSql, expectedRows);
            }
        }

        int totalExpectedRows = computeExpectedRows(expectedRows, rawSql, instance.getDbType());

        boolean autoExecute = false;
        try {
            RoutingPreviewDTO preview = workflowTemplateService.previewRouting(RoutingPreviewRequestDTO.builder()
                    .instanceId(ticket.getInstanceId()).ticketType(ticket.getType())
                    .expectedRows(totalExpectedRows).sqlSnippet(rawSql).build());
            if (preview != null && preview.getTemplateId() != null) {
                ticket.setWorkflowTemplateId(preview.getTemplateId());
                ticket.setWorkflowTemplateName(preview.getTemplateName());
            }
            autoExecute = isAutoExecute(preview, instance);
        } catch (Exception e) {
            log.warn("Resolve workflow template on resubmit failed: {}", e.getMessage());
        }

        ticket.setStatus(autoExecute ? "APPROVED" : "AUDITING");
        if (autoExecute) {
            ticket.setExecutionWindow(AUTO_EXECUTE_WINDOW);
        }
        if (reason != null && !reason.trim().isEmpty()) {
            ticket.setReason(reason);
        }
        sqlTicketMapper.updateById(ticket);

        SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticketId).last("LIMIT 1"));
        boolean isNewDetail = (detail == null);
        if (isNewDetail) {
            detail = new SqlTicketDetail();
            detail.setId(IdWorker.getId());
            detail.setTicketId(ticketId);
        }
        detail.setSqlText(rawSql);
        // 安全修复：重新提交修订后的 SQL 时清空历史旧附件 Key，防止执行引擎误执行被驳回的旧 MinIO SQL 文件
        detail.setAttachmentOssKey(null);
        detail.setRollbackSqlText(rawRollback);
        if (rawRollback != null && !rawRollback.isBlank()) {
            detail.setRollbackOssKey(null);
        }
        detail.setAffectRowsEstimate(totalExpectedRows);
        if (customFieldValues != null) {
            detail.setCustomFieldValues(customFieldValues);
        }
        if (isNewDetail) sqlTicketDetailMapper.insert(detail);
        else sqlTicketDetailMapper.updateById(detail);

        if (ticketCollaborationService != null && !rawSql.isBlank()) {
            try {
                ticketCollaborationService.recordRevision(ticketId, rawSql, rawRollback, "工单修改重新提交", operatorPrincipal, operatorName);
            } catch (Exception ignored) {}
        }
        if (realtimeEventBus != null) {
            realtimeEventBus.publishPendingApprovalsChanged(null);
        }

        appendLog(ticketId, operatorPrincipal, operatorName, "RESUBMIT", "修改并重新提交",
                "操作人【" + operatorName + "】修改了工单内容与 SQL 脚本，通过 AST/Lint 校验后重新提交审批流。");

        if (autoExecute) {
            appendAutoExecuteLog(ticket, instance);
            dispatchAsyncExecutionAfterCommit(ticketId, null, null);
            eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "APPROVED"));
            return ticket;
        }

        if (workflowRuntimeEngine != null) {
            workflowRuntimeEngine.completeOrCleanupFlowable(ticket, "重新提交重置流程");
            WorkflowTemplate matchedTpl = ticket.getWorkflowTemplateId() != null
                    ? workflowTemplateMapper.selectById(ticket.getWorkflowTemplateId()) : null;
            boolean hasDdlSql = "DDL".equalsIgnoreCase(ticket.getType()) || "DDL_CHANGE".equalsIgnoreCase(ticket.getType())
                    || (rawSql != null && (rawSql.toUpperCase(Locale.ROOT).contains("CREATE ")
                    || rawSql.toUpperCase(Locale.ROOT).contains("ALTER ")
                    || rawSql.toUpperCase(Locale.ROOT).contains("DROP ")
                    || rawSql.toUpperCase(Locale.ROOT).contains("TRUNCATE ")));
            workflowRuntimeEngine.initializeStages(ticket, matchedTpl, instance, totalExpectedRows, hasDdlSql);
        }

        Map<String, Object> variables = new HashMap<>();
        variables.put("applicant", ticket.getApplicantIdCard());
        variables.put("ticketId", ticketId);
        variables.put("databaseName", ticket.getDbName() != null ? ticket.getDbName() : "");
        variables.put("affectRowsEstimate", totalExpectedRows);
        try {
            ProcessInstance pi = runtimeService.startProcessInstanceByKey("Process_StandardSqlReview", ticket.getBusinessKey(), variables);
            ticket.setFlowInstanceId(pi.getId());
            sqlTicketMapper.updateById(ticket);
        } catch (Exception e) {
            log.warn("Restart Flowable process failed on resubmit: {}", e.getMessage());
        }

        eventPublisher.publishEvent(TicketNotificationEvent.status(ticket, "RESUBMITTED"));
        return ticket;
    }

    private List<FlowNodeDTO> buildFlowNodes(SqlTicket ticket, SqlTicketDetail detail, List<SqlAuditLog> auditLogs,
                                             List<TicketOperationLog> opLogs, ApproverInfo approverInfo) {
        List<FlowNodeDTO> nodes = new ArrayList<>();

        FlowNodeDTO n1 = new FlowNodeDTO();
        n1.setNodeKey("submit");
        n1.setNodeName("提交工单");
        n1.setNodeType("START");
        n1.setStatus("COMPLETED");
        n1.setApproverRole("工单发起人 (研发工程师)");
        String applicant = ticket.getApplicantName() != null && !ticket.getApplicantName().trim().isEmpty()
                ? ticket.getApplicantName() : ticket.getApplicantIdCard();
        n1.setEligibleApprovers(List.of(applicant != null ? applicant : "申请人"));
        n1.setActualApprover(applicant);
        n1.setFinishTime(ticket.getCreateTime());
        n1.setComment("工单提交成功，进入智能审批流程");
        nodes.add(n1);

        List<TicketOperationLog> stageLogs = extractCurrentCycleStageLogs(opLogs);
        TicketOperationLog reviewLog = null;
        TicketOperationLog terminateLog = null;
        TicketOperationLog rejectLog = null;
        if (opLogs != null) {
            for (TicketOperationLog l : opLogs) {
                String opType = l.getOperationType();
                if ("APPROVE".equals(opType) || "SCHEDULED".equals(opType)
                        || "CANARY_BATCH".equals(opType) || "MANUAL_DBA".equals(opType)) {
                    reviewLog = l;
                } else if ("REJECT".equals(opType)) {
                    rejectLog = l;
                } else if ("TERMINATE".equals(opType)) {
                    terminateLog = l;
                }
            }
        }

        String tplName = approverInfo.template != null && approverInfo.template.getTemplateName() != null
                ? approverInfo.template.getTemplateName() : "";

        if (tplName.contains("四级") || tplName.contains("三级")) {
            if (tplName.contains("四级")) {
                FlowNodeDTO autoNode = new FlowNodeDTO();
                autoNode.setNodeKey("auto_precheck");
                autoNode.setNodeName("SQL语法与安全预检网关 (系统自动审批)");
                autoNode.setNodeType("SERVICE_TASK");
                autoNode.setStatus("COMPLETED");
                autoNode.setApproverRole("系统自动化预检引擎");
                autoNode.setEligibleApprovers(List.of("静态语法检测引擎", "影响行数预估引擎"));
                autoNode.setActualApprover("系统预检自动化网关");
                autoNode.setFinishTime(ticket.getCreateTime());
                autoNode.setComment("静态语法与事务预检通过，系统智能自动审批放行");
                nodes.add(autoNode);
            }

            FlowNodeDTO sLead = new FlowNodeDTO();
            sLead.setNodeKey("dev_lead_review");
            sLead.setNodeName("业务开发组长初审");
            sLead.setNodeType("USER_TASK");
            sLead.setApproverRole("业务开发组长初审");
            sLead.setEligibleApprovers(List.of("业务开发组长"));
            if (!stageLogs.isEmpty() || reviewLog != null) {
                sLead.setStatus("COMPLETED");
                TicketOperationLog l = !stageLogs.isEmpty() ? stageLogs.get(0) : reviewLog;
                sLead.setActualApprover(l.getOperatorName());
                sLead.setFinishTime(l.getCreatedTime());
                sLead.setComment(l.getComment() != null ? l.getComment() : "初审通过");
            } else if ("REJECTED".equals(ticket.getStatus())) {
                sLead.setStatus("REJECTED");
                sLead.setActualApprover(rejectLog != null ? rejectLog.getOperatorName() : "开发组长");
                sLead.setFinishTime(rejectLog != null ? rejectLog.getCreatedTime() : null);
                sLead.setComment(rejectLog != null ? rejectLog.getComment() : "初审驳回");
            } else if ("TERMINATED".equals(ticket.getStatus())) {
                sLead.setStatus("REJECTED");
                sLead.setActualApprover(terminateLog != null ? terminateLog.getOperatorName() : "操作人主动终止");
                sLead.setFinishTime(terminateLog != null ? terminateLog.getCreatedTime() : null);
                sLead.setComment("工单已终止");
            } else {
                sLead.setStatus("ACTIVE");
                sLead.setComment("等待业务开发组长审核中...");
            }
            nodes.add(sLead);

            FlowNodeDTO sDba = new FlowNodeDTO();
            sDba.setNodeKey("dba_review");
            sDba.setNodeName("核心DBA安全复核");
            sDba.setNodeType("USER_TASK");
            sDba.setApproverRole("核心数据库管理员安全复审");
            sDba.setEligibleApprovers(List.of("核心 DBA"));
            if (stageLogs.size() >= 2 || (reviewLog != null && stageLogs.size() >= 1)) {
                sDba.setStatus("COMPLETED");
                TicketOperationLog l = stageLogs.size() >= 2 ? stageLogs.get(1) : reviewLog;
                sDba.setActualApprover(l.getOperatorName());
                sDba.setFinishTime(l.getCreatedTime());
                sDba.setComment(l.getComment() != null ? l.getComment() : "DBA 复核通过");
            } else if (stageLogs.size() == 1 && "AUDITING".equals(ticket.getStatus())) {
                sDba.setStatus("ACTIVE");
                sDba.setComment("开发组长已初审通过，等待核心 DBA 安全复核...");
            } else if (stageLogs.size() == 1 && "REJECTED".equals(ticket.getStatus())) {
                sDba.setStatus("REJECTED");
                sDba.setActualApprover(rejectLog != null ? rejectLog.getOperatorName() : "核心 DBA");
                sDba.setFinishTime(rejectLog != null ? rejectLog.getCreatedTime() : null);
                sDba.setComment(rejectLog != null ? rejectLog.getComment() : "DBA 复核驳回");
            } else {
                sDba.setStatus("PENDING");
                sDba.setComment("等待开发组长初审通过后自动流转");
            }
            nodes.add(sDba);

            FlowNodeDTO sAdmin = new FlowNodeDTO();
            sAdmin.setNodeKey("admin_review");
            sAdmin.setNodeName(tplName.contains("四级") ? "运维安全总监终审" : "系统管理员终审");
            sAdmin.setNodeType("USER_TASK");
            sAdmin.setApproverRole("系统管理员终审 (ADMIN)");
            sAdmin.setEligibleApprovers(List.of("系统超级管理员"));
            if (reviewLog != null || "EXECUTED".equals(ticket.getStatus()) || "APPROVED".equals(ticket.getStatus()) || "WAITING_EXECUTION".equals(ticket.getStatus())) {
                sAdmin.setStatus("COMPLETED");
                sAdmin.setActualApprover(reviewLog != null ? reviewLog.getOperatorName() : "系统管理员");
                sAdmin.setFinishTime(reviewLog != null ? reviewLog.getCreatedTime() : ticket.getCreateTime());
                sAdmin.setComment(reviewLog != null && reviewLog.getComment() != null ? reviewLog.getComment() : "终审放行准予执行");
            } else if (stageLogs.size() >= 2 && "AUDITING".equals(ticket.getStatus())) {
                sAdmin.setStatus("ACTIVE");
                sAdmin.setComment("核心 DBA 复核已通过，等待终审放行...");
            } else if (stageLogs.size() >= 2 && "REJECTED".equals(ticket.getStatus())) {
                sAdmin.setStatus("REJECTED");
                sAdmin.setActualApprover(rejectLog != null ? rejectLog.getOperatorName() : "系统管理员");
                sAdmin.setFinishTime(rejectLog != null ? rejectLog.getCreatedTime() : null);
                sAdmin.setComment(rejectLog != null ? rejectLog.getComment() : "终审驳回");
            } else {
                sAdmin.setStatus("PENDING");
                sAdmin.setComment("等待 DBA 复核后终审放行");
            }
            nodes.add(sAdmin);
        } else {
            FlowNodeDTO n2 = new FlowNodeDTO();
            n2.setNodeKey("review");
            n2.setNodeName(approverInfo.nodeName);
            n2.setNodeType("USER_TASK");
            n2.setApproverRole(approverInfo.roleDesc);
            n2.setEligibleApprovers(approverInfo.eligibleApprovers);
            if ("TERMINATED".equals(ticket.getStatus())) {
                n2.setStatus(reviewLog == null ? "REJECTED" : "COMPLETED");
                n2.setActualApprover(reviewLog != null ? reviewLog.getOperatorName() : (terminateLog != null ? terminateLog.getOperatorName() : "操作人主动终止"));
                n2.setFinishTime(reviewLog != null ? reviewLog.getCreatedTime() : (terminateLog != null ? terminateLog.getCreatedTime() : null));
                n2.setComment(reviewLog != null ? reviewLog.getComment() : (terminateLog != null ? terminateLog.getComment() : "工单流程已被主动终止"));
            } else if ("REJECTED".equals(ticket.getStatus())) {
                n2.setStatus("REJECTED");
                n2.setActualApprover(rejectLog != null ? rejectLog.getOperatorName() : "审批人");
                n2.setFinishTime(rejectLog != null ? rejectLog.getCreatedTime() : null);
                n2.setComment(rejectLog != null ? rejectLog.getComment() : "审批驳回");
            } else if ("AUDITING".equals(ticket.getStatus()) || "PENDING_APPROVAL".equals(ticket.getStatus())) {
                n2.setStatus("ACTIVE");
                n2.setComment("等待责任人审核处理中...");
            } else {
                n2.setStatus("COMPLETED");
                n2.setActualApprover(reviewLog != null ? reviewLog.getOperatorName() : "审批责任人");
                n2.setFinishTime(reviewLog != null ? reviewLog.getCreatedTime() : ticket.getCreateTime());
                n2.setComment(reviewLog != null && reviewLog.getComment() != null ? reviewLog.getComment() : "审批通过");
            }
            nodes.add(n2);
        }

        boolean isManualDba = "MANUAL_PROCESSING".equals(ticket.getStatus())
                || (ticket.getExecutionWindow() != null && ticket.getExecutionWindow().contains("DBA"));
        FlowNodeDTO n3 = new FlowNodeDTO();
        n3.setNodeKey("execute");
        n3.setNodeName(isManualDba ? "DBA 线下客户端执行" : "SQL 自动化流式执行");
        n3.setNodeType(isManualDba ? "USER_TASK" : "SERVICE_TASK");
        n3.setApproverRole(isManualDba ? "数据库管理员线下执行 (DBA)" : "系统自动化流式调度引擎");
        n3.setEligibleApprovers(List.of(isManualDba ? "核心 DBA" : "安全流式调度执行引擎"));

        TicketOperationLog execLog = null;
        if (opLogs != null) {
            for (TicketOperationLog l : opLogs) {
                String opType = l.getOperationType();
                if ("DBA_FEEDBACK".equals(opType) || "EXECUTE".equals(opType) || "ENGINE_EXECUTE".equals(opType)) {
                    execLog = l;
                }
            }
        }

        if ("TERMINATED".equals(ticket.getStatus())) {
            n3.setStatus("REJECTED");
            n3.setComment("工单已终止，执行流程已取消");
        } else if ("EXECUTED".equals(ticket.getStatus())) {
            n3.setStatus("COMPLETED");
            n3.setActualApprover(execLog != null ? execLog.getOperatorName() : "系统自动化执行引擎");
            n3.setFinishTime(execLog != null ? execLog.getCreatedTime() : null);
            n3.setComment(execLog != null && execLog.getComment() != null ? execLog.getComment() : "目标数据库执行成功并完成归档");
        } else if ("FAILED".equals(ticket.getStatus())) {
            n3.setStatus("REJECTED");
            n3.setActualApprover(execLog != null ? execLog.getOperatorName() : "执行异常中断");
            n3.setFinishTime(execLog != null ? execLog.getCreatedTime() : null);
            n3.setComment(execLog != null && execLog.getComment() != null ? execLog.getComment() : "目标数据库执行失败");
        } else if ("APPROVED".equals(ticket.getStatus()) || "EXECUTING".equals(ticket.getStatus())) {
            n3.setStatus("ACTIVE");
            n3.setComment("流式执行中...");
        } else if ("WAITING_EXECUTION".equals(ticket.getStatus())) {
            n3.setStatus("ACTIVE");
            n3.setComment(ticket.getExecutionWindow() != null ? ticket.getExecutionWindow() : "等待设定窗口时间执行");
        } else if ("MANUAL_PROCESSING".equals(ticket.getStatus())) {
            n3.setStatus("ACTIVE");
            n3.setComment("转由 DBA 线下专用客户端工具执行中，待反馈结果");
        } else {
            n3.setStatus("PENDING");
            n3.setComment("等待前序审批完成");
        }
        nodes.add(n3);
        return nodes;
    }

    private int calculateActiveStepIndex(String status) {
        if ("AUDITING".equals(status) || "PENDING_APPROVAL".equals(status)) return 1;
        if ("APPROVED".equals(status) || "EXECUTING".equals(status) || "WAITING_EXECUTION".equals(status) || "MANUAL_PROCESSING".equals(status)) return 2;
        if ("EXECUTED".equals(status) || "FAILED".equals(status) || "REJECTED".equals(status)) return 3;
        return 0;
    }

    public List<PendingApprovalDTO> getPendingApprovals(String principal) {
        SysUser user = getSysUserByPrincipal(principal);
        if (!hasRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR")) {
            return Collections.emptyList();
        }
        List<String> userRoles = userDisplayNameService.parseRoles(user.getRole());
        QueryWrapper<SqlTicket> qw = buildScopedTicketQuery(principal, null)
                .in("status", APPROVABLE_TICKET_STATUSES)
                .orderByDesc("id")
                .last("LIMIT 100");
        List<SqlTicket> pending = sqlTicketMapper.selectList(qw);
        if (pending == null || pending.isEmpty()) {
            return Collections.emptyList();
        }
        enrichTicketsDisplayInfo(pending);
        Map<Long, DbInstance> instCache = new HashMap<>();
        List<Long> ticketIds = pending.stream().map(SqlTicket::getId).filter(Objects::nonNull).toList();
        Map<Long, SqlTicketDetail> detailMap = new HashMap<>();
        if (!ticketIds.isEmpty()) {
            for (SqlTicketDetail d : sqlTicketDetailMapper.selectList(
                    new QueryWrapper<SqlTicketDetail>().in("ticket_id", ticketIds))) {
                if (d != null && d.getTicketId() != null) {
                    detailMap.putIfAbsent(d.getTicketId(), d);
                }
            }
        }

        List<PendingApprovalDTO> result = new ArrayList<>();
        for (SqlTicket t : pending) {
            DbInstance inst = t.getInstanceId() != null
                    ? instCache.computeIfAbsent(t.getInstanceId(), dbInstanceMapper::selectById)
                    : null;
            if (!hasTicketResourceGroupPermission(t, inst, user)) {
                continue;
            }
            String nodeName = "待审批节点";
            String approverRole = "";
            if (workflowRuntimeEngine != null) {
                List<TicketApprovalStage> stages = workflowRuntimeEngine.listStages(t.getId());
                TicketApprovalStage active = workflowRuntimeEngine.findActiveStage(stages);
                if (active != null) {
                    if (!workflowRuntimeEngine.canOperatorApproveStage(active, user, userRoles, inst)) {
                        continue;
                    }
                    nodeName = active.getStageName() != null ? active.getStageName() : nodeName;
                    approverRole = active.getApproverValue() != null ? active.getApproverValue() : "";
                }
            }
            SqlTicketDetail det = detailMap.get(t.getId());
            PendingApprovalDTO dto = PendingApprovalDTO.builder()
                    .id(t.getId())
                    .businessKey(t.getBusinessKey())
                    .type(t.getType())
                    .status(t.getStatus())
                    .env(inst != null && inst.getEnv() != null ? inst.getEnv() : "UNKNOWN")
                    .riskLevel(t.getRiskLevel())
                    .instanceId(t.getInstanceId())
                    .instanceName(inst != null ? inst.getName() : ("实例 #" + t.getInstanceId()))
                    .dbName(t.getDbName())
                    .applicantIdCard(t.getApplicantIdCard())
                    .applicantName(t.getApplicantName())
                    .reason(t.getReason())
                    .currentNodeName(nodeName)
                    .currentApproverRole(approverRole)
                    .affectRows(det != null && det.getAffectRowsEstimate() != null ? det.getAffectRowsEstimate() : 0)
                    .createTime(t.getCreateTime())
                    .build();
            result.add(dto);
            if (result.size() >= 50) {
                break;
            }
        }
        return result;
    }

    /**
     * 桌面端与 Web 端一体化流程进度工作台聚合查询：
     * - 一次性返回准确的状态计数、当前审批阶段进度、所属实例与环境信息以及服务端权威可执行按钮标识；
     * - 避免客户端通过正则猜测角色权限，确保桌面端登录后所见即所得、安全合规。
     */
    public Map<String, Object> getTicketWorkbench(String principal, int page, int size,
                                                  String scope, String statusFilter, Long instanceId, String keyword) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size > 0 ? size : 20, MAX_PAGE_SIZE));
        String normScope = scope != null && !scope.trim().isEmpty() ? scope.trim().toUpperCase(Locale.ROOT) : "ALL";
        String normStatus = statusFilter != null && !statusFilter.trim().isEmpty() ? statusFilter.trim().toUpperCase(Locale.ROOT) : "";
        String normKw = keyword != null && !keyword.trim().isEmpty() ? keyword.trim().toLowerCase(Locale.ROOT) : "";

        SysUser currentUser = getSysUserByPrincipal(principal);
        List<String> roles = currentUser != null ? userDisplayNameService.parseRoles(currentUser.getRole()) : Collections.emptyList();
        boolean isAdmin = hasAnyRole(roles, "ADMIN", "SUPER_ADMIN");
        boolean isDba = hasAnyRole(roles, "DBA");
        boolean isApprover = isAdmin || isDba || hasAnyRole(roles, "DEV_LEAD", "LEAD", "AUDITOR");
        Set<String> ownIds = collectOwnApplicantIdentifiers(principal, currentUser);

        // 查询用户数据权限范围内的最近 500 条工单（涵盖全部状态用于精准计算各 Tab 徽标数）
        QueryWrapper<SqlTicket> baseQw = buildScopedTicketQuery(principal, null).orderByDesc("id").last("LIMIT 500");
        List<SqlTicket> allVisible = sqlTicketMapper.selectList(baseQw);
        if (allVisible == null) {
            allVisible = Collections.emptyList();
        }
        enrichTicketsDisplayInfo(allVisible);

        Map<Long, DbInstance> instMap = new HashMap<>();
        Set<Long> instIds = new LinkedHashSet<>();
        List<Long> allIds = new ArrayList<>(allVisible.size());
        for (SqlTicket t : allVisible) {
            if (t.getId() != null) allIds.add(t.getId());
            if (t.getInstanceId() != null) instIds.add(t.getInstanceId());
        }
        if (!instIds.isEmpty()) {
            for (DbInstance inst : dbInstanceMapper.selectBatchIds(instIds)) {
                if (inst != null && inst.getId() != null) {
                    instMap.put(inst.getId(), inst);
                }
            }
        }
        Map<Long, SqlTicketDetail> detailMap = new HashMap<>();
        if (!allIds.isEmpty()) {
            for (SqlTicketDetail d : sqlTicketDetailMapper.selectList(
                    new QueryWrapper<SqlTicketDetail>()
                            .select("ticket_id", "affect_rows_estimate", "custom_field_values")
                            .in("ticket_id", allIds))) {
                if (d != null && d.getTicketId() != null) {
                    detailMap.putIfAbsent(d.getTicketId(), d);
                }
            }
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("all", 0);
        counts.put("mySubmit", 0);
        counts.put("pendingMe", 0);
        counts.put("auditing", 0);
        counts.put("waitingExecution", 0);
        counts.put("executing", 0);
        counts.put("executed", 0);
        counts.put("failed", 0);
        counts.put("rejected", 0);
        counts.put("terminated", 0);

        List<Map<String, Object>> matchedItems = new ArrayList<>();
        for (SqlTicket t : allVisible) {
            DbInstance inst = t.getInstanceId() != null ? instMap.get(t.getInstanceId()) : null;
            String st = t.getStatus() != null ? t.getStatus().toUpperCase(Locale.ROOT) : "UNKNOWN";
            boolean isApplicant = t.getApplicantIdCard() != null && ownIds.contains(t.getApplicantIdCard().trim());
            boolean inRg = hasTicketResourceGroupPermission(t, inst, currentUser);

            // 仅对活跃审批中的工单读取实时阶段信息
            List<TicketApprovalStage> stages = (workflowRuntimeEngine != null && t.getId() != null)
                    ? workflowRuntimeEngine.listStages(t.getId()) : Collections.emptyList();
            List<TicketApprovalStage> humanStages = stages.stream()
                    .filter(s -> !"SYSTEM".equalsIgnoreCase(s.getApproverType())).toList();
            TicketApprovalStage activeStage = workflowRuntimeEngine != null
                    ? workflowRuntimeEngine.findActiveStage(stages) : null;

            boolean canApprove = false;
            if (inRg && APPROVABLE_TICKET_STATUSES.contains(st) && isApprover) {
                if (activeStage != null && workflowRuntimeEngine != null) {
                    canApprove = workflowRuntimeEngine.canOperatorApproveStage(activeStage, currentUser, roles, inst);
                } else {
                    canApprove = true;
                }
            }
            boolean canReject = inRg && REJECTABLE_TICKET_STATUSES.contains(st) && ((isAdmin || isDba) || canApprove);
            boolean canExecuteNow = inRg && (isAdmin || isDba) && EXECUTABLE_TICKET_STATUSES.contains(st);
            boolean canWithdraw = (isApplicant || isAdmin || isDba)
                    && ("AUDITING".equals(st) || "PENDING_APPROVAL".equals(st) || "WAITING_EXECUTION".equals(st) || "SCHEDULED".equals(st));
            boolean canCancel = (isAdmin || isDba) && "EXECUTING".equals(st);
            boolean canResubmit = (isApplicant || isAdmin || isDba)
                    && ("REJECTED".equals(st) || "TERMINATED".equals(st) || "FAILED".equals(st));
            boolean canUrge = (isApplicant || isAdmin || isDba) && APPROVABLE_TICKET_STATUSES.contains(st);

            counts.put("all", counts.get("all") + 1);
            if (isApplicant) counts.put("mySubmit", counts.get("mySubmit") + 1);
            if (canApprove) counts.put("pendingMe", counts.get("pendingMe") + 1);
            if (APPROVABLE_TICKET_STATUSES.contains(st)) counts.put("auditing", counts.get("auditing") + 1);
            else if ("WAITING_EXECUTION".equals(st) || "SCHEDULED".equals(st) || "APPROVED".equals(st) || "MANUAL_PROCESSING".equals(st))
                counts.put("waitingExecution", counts.get("waitingExecution") + 1);
            else if ("EXECUTING".equals(st)) counts.put("executing", counts.get("executing") + 1);
            else if ("EXECUTED".equals(st)) counts.put("executed", counts.get("executed") + 1);
            else if ("FAILED".equals(st) || "CANCELLED".equals(st)) counts.put("failed", counts.get("failed") + 1);
            else if ("REJECTED".equals(st)) counts.put("rejected", counts.get("rejected") + 1);
            else if ("TERMINATED".equals(st)) counts.put("terminated", counts.get("terminated") + 1);

            // Scope filter
            boolean scopeOk = switch (normScope) {
                case "MY_SUBMIT", "MINE" -> isApplicant;
                case "PENDING_ME" -> canApprove;
                case "ACTIVE", "IN_PROGRESS" -> APPROVABLE_TICKET_STATUSES.contains(st)
                        || "APPROVED".equals(st) || "WAITING_EXECUTION".equals(st)
                        || "SCHEDULED".equals(st) || "EXECUTING".equals(st) || "MANUAL_PROCESSING".equals(st);
                case "FINISHED" -> "EXECUTED".equals(st) || "FAILED".equals(st)
                        || "REJECTED".equals(st) || "TERMINATED".equals(st) || "CANCELLED".equals(st);
                default -> true;
            };
            if (!scopeOk) continue;

            if (!normStatus.isEmpty() && !normStatus.equals(st)) continue;
            if (instanceId != null && !instanceId.equals(t.getInstanceId())) continue;

            SqlTicketDetail det = detailMap.get(t.getId());
            Map<String, String> clientMeta = (inst == null && det != null)
                    ? parseClientRecordMeta(det.getCustomFieldValues()) : Collections.emptyMap();
            String instName = inst != null && inst.getName() != null
                    ? inst.getName()
                    : (clientMeta.containsKey("clientConnectionName")
                            ? ("[本地直连] " + clientMeta.get("clientConnectionName"))
                            : ("实例 #" + t.getInstanceId()));
            String itemEnv = inst != null && inst.getEnv() != null
                    ? inst.getEnv()
                    : clientMeta.getOrDefault("env", "UNKNOWN");
            String itemDbType = inst != null && inst.getDbType() != null
                    ? inst.getDbType()
                    : clientMeta.getOrDefault("dbType", "");
            if (!normKw.isEmpty()) {
                String hay = (String.valueOf(t.getId()) + " "
                        + (t.getBusinessKey() != null ? t.getBusinessKey() : "") + " "
                        + (t.getReason() != null ? t.getReason() : "") + " "
                        + (t.getDbName() != null ? t.getDbName() : "") + " "
                        + (t.getApplicantName() != null ? t.getApplicantName() : "") + " "
                        + instName).toLowerCase(Locale.ROOT);
                if (!hay.contains(normKw)) continue;
            }

            int totalStages = Math.max(1, humanStages.size());
            int approvedStages = (int) humanStages.stream()
                    .filter(s -> "APPROVED".equalsIgnoreCase(s.getStatus()) || "AUTO_PASSED".equalsIgnoreCase(s.getStatus()))
                    .count();
            int currentStageIndex = activeStage != null && activeStage.getStageOrder() != null
                    ? activeStage.getStageOrder()
                    : ("EXECUTED".equals(st) ? totalStages : Math.min(totalStages, approvedStages + 1));
            String currentStageName = activeStage != null && activeStage.getStageName() != null
                    ? activeStage.getStageName()
                    : switch (st) {
                        case "EXECUTED" -> AUTO_RECORD_WINDOW.equals(t.getExecutionWindow())
                                ? "默认审核通过 · 已留痕"
                                : "执行完成并归档";
                        case "EXECUTING" -> "目标库流式执行中";
                        case "WAITING_EXECUTION", "SCHEDULED", "APPROVED" -> "审批通过 · 待执行";
                        case "MANUAL_PROCESSING" -> "待 DBA 线下执行反馈";
                        case "REJECTED" -> "已驳回";
                        case "TERMINATED" -> "已撤回 / 终止";
                        case "FAILED", "CANCELLED" -> "执行异常中断";
                        default -> "审批流转中";
                    };

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", String.valueOf(t.getId()));
            item.put("businessKey", t.getBusinessKey());
            item.put("instanceId", t.getInstanceId());
            item.put("instanceName", instName);
            item.put("env", itemEnv);
            item.put("dbType", itemDbType);
            item.put("dbName", t.getDbName());
            item.put("type", t.getType());
            item.put("status", st);
            item.put("riskLevel", t.getRiskLevel());
            item.put("reason", t.getReason());
            item.put("applicantIdCard", t.getApplicantIdCard());
            item.put("applicantName", t.getApplicantName());
            item.put("workflowTemplateName", t.getWorkflowTemplateName());
            item.put("executionWindow", t.getExecutionWindow());
            item.put("createTime", t.getCreateTime());
            item.put("affectRows", det != null && det.getAffectRowsEstimate() != null ? det.getAffectRowsEstimate() : 0);
            item.put("currentStageIndex", currentStageIndex);
            item.put("approvedStages", approvedStages);
            item.put("totalStages", totalStages);
            item.put("currentStageName", currentStageName);
            item.put("currentApproverRole", activeStage != null ? activeStage.getApproverValue() : null);
            item.put("canApprove", canApprove);
            item.put("canReject", canReject);
            item.put("canExecuteNow", canExecuteNow);
            item.put("canWithdraw", canWithdraw);
            item.put("canCancel", canCancel);
            item.put("canResubmit", canResubmit);
            item.put("canUrge", canUrge);
            matchedItems.add(item);
        }

        int total = matchedItems.size();
        int fromIdx = Math.min((safePage - 1) * safeSize, total);
        int toIdx = Math.min(fromIdx + safeSize, total);
        List<Map<String, Object>> pageRecords = matchedItems.subList(fromIdx, toIdx);
        int pages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("records", pageRecords);
        resp.put("total", total);
        resp.put("current", safePage);
        resp.put("size", safeSize);
        resp.put("pages", pages);
        resp.put("statusCounts", counts);
        resp.put("dataScope", resolveUserDataScope(principal));
        return resp;
    }

    // ==========================================
    // Internal helpers
    // ==========================================

    private void dispatchAsyncExecutionAfterCommit(Long ticketId, Integer batchSize, Integer intervalMs) {
        final String capturedTenantId = TenantContextHolder.peekTenantId();
        Runnable submitter = () -> {
            if (executionRegistry != null) {
                executionRegistry.markQueued(ticketId);
            }
            asyncTicketExecutor.executeTicketAsync(ticketId, batchSize, intervalMs, capturedTenantId);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submitter.run();
                }
            });
        } else {
            submitter.run();
        }
    }

    private static boolean isNonProdEnv(String env) {
        return DeployEnv.isNonProd(env);
    }

    /** 自动执行的工单在 executionWindow 上打的标记，详情页据此展示“测试环境自动通过”节点 */
    static final String AUTO_EXECUTE_WINDOW = "测试环境自动通过并执行";

    /** 非生产环境免审留痕工单标记（默认审核通过，仅留存修改记录） */
    static final String AUTO_RECORD_WINDOW = "非生产免审默认通过（仅留存修改记录）";

    private void writeAuditRecordSafe(Long ticketId, String executor, String sqlText, long costMs, String status, String errorTrace) {
        try {
            if (auditChainService != null) {
                auditChainService.appendAuditLog(ticketId, executor, sqlText, costMs, status, errorTrace);
            } else {
                SqlAuditLog al = new SqlAuditLog();
                al.setTicketId(ticketId);
                al.setExecutor(executor);
                al.setExecuteSql(sqlText);
                al.setCostTimeMs(costMs);
                al.setStatus(status);
                al.setErrorTrace(errorTrace);
                sqlAuditLogMapper.insert(al);
            }
        } catch (Exception e) {
            log.warn("Write audit record failed for ticket {}: {}", ticketId, e.getMessage());
        }
    }

    private static String buildDefaultTicketReason(String env, String type, String dbName, String sqlText) {
        String envTag = (env != null && !env.isBlank()) ? env.trim().toUpperCase(Locale.ROOT) : "DB";
        String opTag = (type != null && !type.isBlank()) ? type.trim().toUpperCase(Locale.ROOT) : "SQL";
        String dbPart = (dbName != null && !dbName.isBlank()) ? (" · " + dbName.trim()) : "";
        String snippet = sqlText != null ? sqlText.replaceAll("\\s+", " ").trim() : "";
        if (snippet.length() > 48) {
            snippet = snippet.substring(0, 48) + "...";
        }
        return String.format("[%s][%s]%s %s", envTag, opTag, dbPart, snippet.isEmpty() ? "SQL 变更" : snippet);
    }

    private static Map<String, String> parseClientRecordMeta(String customFieldValues) {
        if (customFieldValues == null || customFieldValues.isBlank() || !customFieldValues.trim().startsWith("{")) {
            return Collections.emptyMap();
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> raw = new com.fasterxml.jackson.databind.ObjectMapper().readValue(customFieldValues, Map.class);
            Map<String, String> out = new HashMap<>();
            for (String key : List.of("clientConnectionName", "env", "dbType", "clientSource")) {
                Object v = raw.get(key);
                if (v != null && !String.valueOf(v).isBlank()) {
                    out.put(key, String.valueOf(v).trim());
                }
            }
            return out;
        } catch (Exception ignored) {
            return Collections.emptyMap();
        }
    }

    /**
     * 只有路由结果标记自动执行、且目标实例确实是测试类环境时才自动执行（双重校验，生产环境永远不会自动执行）。
     */
    static boolean isAutoExecute(RoutingPreviewDTO preview, DbInstance instance) {
        return preview != null && Boolean.TRUE.equals(preview.getAutoExecute())
                && instance != null && DeployEnv.isNonProd(instance.getEnv());
    }

    private void appendAutoExecuteLog(SqlTicket ticket, DbInstance instance) {
        String envStr = instance.getEnv() != null ? instance.getEnv().trim().toUpperCase(Locale.ROOT) : "";
        String flowName = ticket.getWorkflowTemplateName() != null ? ticket.getWorkflowTemplateName() : "";
        appendLog(ticket.getId(), "SYSTEM", "系统自动审批", "AUTO_APPROVE", "测试环境自动通过",
                "目标实例【" + instance.getName() + "】属于【" + envStr + "】测试类环境，审批流【" + flowName
                        + "】开启了「测试环境自动通过并执行」，预检通过后自动审批通过，已提交执行队列。");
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

    private static void requireStageRole(List<String> opRoles, String stageName, String... requiredRoles) {
        if (!hasAnyRole(opRoles, requiredRoles)) {
            throw new BusinessException("A0301", "权限不足：当前审批节点【" + stageName + "】要求角色 " + Arrays.toString(requiredRoles));
        }
    }

    private static List<TicketOperationLog> extractCurrentCycleStageLogs(List<TicketOperationLog> allLogs) {
        if (allLogs == null || allLogs.isEmpty()) return Collections.emptyList();
        int startIdx = 0;
        for (int i = allLogs.size() - 1; i >= 0; i--) {
            if ("RESUBMIT".equals(allLogs.get(i).getOperationType())) {
                startIdx = i + 1;
                break;
            }
        }
        List<TicketOperationLog> stages = new ArrayList<>();
        for (int i = startIdx; i < allLogs.size(); i++) {
            if ("STAGE_APPROVE".equals(allLogs.get(i).getOperationType())) {
                stages.add(allLogs.get(i));
            }
        }
        return stages;
    }

    private static boolean hasOperatorApprovedInCycle(List<TicketOperationLog> stageLogs, String operatorPrincipal, SysUser operator) {
        if (stageLogs == null || stageLogs.isEmpty()) return false;
        Set<String> opIds = new HashSet<>();
        if (operatorPrincipal != null && !operatorPrincipal.trim().isEmpty()) {
            opIds.add(operatorPrincipal.trim().toLowerCase(Locale.ROOT));
        }
        if (operator != null) {
            if (operator.getUsername() != null && !operator.getUsername().trim().isEmpty()) {
                opIds.add(operator.getUsername().trim().toLowerCase(Locale.ROOT));
            }
            if (operator.getIdCard() != null && !"0".equals(operator.getIdCard().trim()) && !operator.getIdCard().trim().isEmpty()) {
                opIds.add(operator.getIdCard().trim().toLowerCase(Locale.ROOT));
            }
        }
        for (TicketOperationLog l : stageLogs) {
            if (l.getOperatorIdCard() != null && opIds.contains(l.getOperatorIdCard().trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static void addUniqueName(List<String> list, SysUser u, String suffix) {
        String name = (u.getRealName() != null && !u.getRealName().trim().isEmpty())
                ? u.getRealName().trim() + suffix
                : u.getUsername() + suffix;
        if (!list.contains(name)) list.add(name);
    }

    private static void validateSqlAndRollback(String rawSqlContent, String rawRollbackSql, String dbType) {
        List<ParsedSqlStatement> parsedStatements = SqlAffectedRowsParser.parseScript(rawSqlContent, dbType);
        for (ParsedSqlStatement st : parsedStatements) {
            if ("UNKNOWN".equals(st.getStatementType())) {
                String snippet = st.getRawSql().length() > 30 ? st.getRawSql().substring(0, 30) + "..." : st.getRawSql();
                throw new BusinessException("A0400", String.format("提交失败：SQL 脚本中第 %d 处包含非 SQL 文本【%s】，请修改或清理后再提交！", st.getIndex(), snippet));
            }
        }
        if (rawRollbackSql != null && !rawRollbackSql.trim().isEmpty()) {
            SqlAffectedRowsParser.RollbackValidationResult rbCheck = SqlAffectedRowsParser.validateRollbackSql(rawSqlContent, rawRollbackSql, dbType);
            if (!rbCheck.isValid()) {
                throw new BusinessException("A0400", "回滚方案校验失败：" + rbCheck.getMessage());
            }
        }
    }

    private static int computeExpectedRows(Integer expectedRows, String rawSqlContent, String dbType) {
        if (expectedRows != null && expectedRows > 0) return expectedRows;
        int total = 0;
        if (rawSqlContent != null && !rawSqlContent.trim().isEmpty()) {
            for (ParsedSqlStatement st : SqlAffectedRowsParser.parseScript(rawSqlContent, dbType)) {
                if (st.getExpectedAffectedRows() != null && st.getExpectedAffectedRows() > 0) {
                    total += st.getExpectedAffectedRows();
                }
            }
        }
        return total;
    }

    private static String formatCommentSuffix(String comment) {
        return (comment != null && !comment.trim().isEmpty()) ? ("；批注: " + comment.trim()) : "";
    }
}
