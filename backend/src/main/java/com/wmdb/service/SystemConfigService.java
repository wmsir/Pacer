package com.wmdb.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.utils.DeployEnv;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 平台全局安全与审计策略配置服务
 * <p>
 * 管理员可在线动态配置：事务级预执行校验强制策略、DML/DDL 数据备份必填策略、最大查询行数限制等。
 * </p>
 *
 * @author wm
 */
@Slf4j
@Service
public class SystemConfigService {

    private static final String NON_PROD_POLICY_FILE = "config/non_prod_policy.json";
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentHashMap<String, Object> configStore = new ConcurrentHashMap<>();

    public SystemConfigService() {
        // 默认策略配置
        configStore.put("enforceDryRun", true);
        configStore.put("requireBackup", true);
        configStore.put("maxQueryRows", 1000);
        configStore.put("allowDbaManualTool", true);
        configStore.put("nonProdPolicy", buildDefaultNonProdPolicy());

        // 默认集群执行策略：查询走从节点，执行走主节点
        ExecutionPolicyDTO defaultPolicy = ExecutionPolicyDTO.builder()
                .policyMode("MASTER_WRITE_SLAVE_READ")
                .policyName("智能读写分离与高可用路由策略 (系统默认)")
                .queryRoute("WORKER_SLAVE_FIRST")
                .executeRoute("MASTER_ONLY")
                .failoverEnabled(true)
                .maxLagSeconds(5)
                .heavyQueryNode("WORKER_ONLY")
                .description("当系统扩展至多台机器时，日常 DQL 查询自动负载均衡分流到只读 Worker 从机，变更工单与审批发布锁定 Master 主机。")
                .updateTime(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .build();
        configStore.put("executionPolicy", defaultPolicy);
    }

    public ExecutionPolicyDTO getExecutionPolicy() {
        Object val = configStore.get("executionPolicy");
        if (val instanceof ExecutionPolicyDTO) {
            return (ExecutionPolicyDTO) val;
        }
        return ExecutionPolicyDTO.builder()
                .policyMode("MASTER_WRITE_SLAVE_READ")
                .policyName("智能读写分离与高可用路由策略 (系统默认)")
                .queryRoute("WORKER_SLAVE_FIRST")
                .executeRoute("MASTER_ONLY")
                .failoverEnabled(true)
                .maxLagSeconds(5)
                .heavyQueryNode("WORKER_ONLY")
                .description("查询走从节点，执行走主节点")
                .updateTime(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .build();
    }

    public void updateExecutionPolicy(ExecutionPolicyDTO dto) {
        if (dto != null) {
            dto.setUpdateTime(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            configStore.put("executionPolicy", dto);
            log.info("Updated cluster execution policy: mode={}, queryRoute={}, executeRoute={}, failover={}",
                    dto.getPolicyMode(), dto.getQueryRoute(), dto.getExecuteRoute(), dto.getFailoverEnabled());
        }
    }

    public boolean isEnforceDryRun() {
        Object val = configStore.get("enforceDryRun");
        return val instanceof Boolean ? (Boolean) val : Boolean.parseBoolean(String.valueOf(val));
    }

    public boolean isRequireBackup() {
        Object val = configStore.get("requireBackup");
        return val instanceof Boolean ? (Boolean) val : Boolean.parseBoolean(String.valueOf(val));
    }

    public int getMaxQueryRows() {
        Object val = configStore.get("maxQueryRows");
        return val instanceof Integer ? (Integer) val : 1000;
    }

    public SafetyPolicyDTO getSafetyPolicies() {
        return SafetyPolicyDTO.builder()
                .enforceDryRun(isEnforceDryRun())
                .requireBackup(isRequireBackup())
                .maxQueryRows(getMaxQueryRows())
                .build();
    }

    public void updateSafetyPolicies(SafetyPolicyDTO dto) {
        if (dto != null) {
            if (dto.getEnforceDryRun() != null) {
                configStore.put("enforceDryRun", dto.getEnforceDryRun());
            }
            if (dto.getRequireBackup() != null) {
                configStore.put("requireBackup", dto.getRequireBackup());
            }
            if (dto.getMaxQueryRows() != null) {
                configStore.put("maxQueryRows", dto.getMaxQueryRows());
            }
            log.info("Updated safety policies: enforceDryRun={}, requireBackup={}, maxQueryRows={}",
                    isEnforceDryRun(), isRequireBackup(), getMaxQueryRows());
        }
    }

    @PostConstruct
    public void loadPersistedPolicies() {
        File file = new File(NON_PROD_POLICY_FILE);
        if (file.isFile()) {
            try {
                NonProdGovernancePolicyDTO loaded = objectMapper.readValue(file, NonProdGovernancePolicyDTO.class);
                if (loaded != null) {
                    configStore.put("nonProdPolicy", sanitizeNonProdPolicy(loaded, buildDefaultNonProdPolicy()));
                }
            } catch (Exception e) {
                log.warn("Load non-prod governance policy failed, using defaults: {}", e.getMessage());
            }
        }
    }

    public static NonProdGovernancePolicyDTO buildDefaultNonProdPolicy() {
        return NonProdGovernancePolicyDTO.builder()
                .autoApproveNonProdEnabled(false)
                .recordClientChangesEnabled(true)
                .recordOnlyMode(false)
                .blockOnAuditError(true)
                .autoApproveEnvs(new ArrayList<>(List.of("DEV", "SIT", "UAT", "TEST", "LOCAL")))
                .defaultReasonTemplate("[{env}][{op}] 变更 {tables}（{count} 条语句）")
                .updateTime(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .build();
    }

    public NonProdGovernancePolicyDTO getNonProdPolicy() {
        Object val = configStore.get("nonProdPolicy");
        if (val instanceof NonProdGovernancePolicyDTO dto) {
            return dto;
        }
        NonProdGovernancePolicyDTO def = buildDefaultNonProdPolicy();
        configStore.put("nonProdPolicy", def);
        return def;
    }

    public synchronized NonProdGovernancePolicyDTO updateNonProdPolicy(NonProdGovernancePolicyDTO incoming) {
        NonProdGovernancePolicyDTO base = getNonProdPolicy();
        NonProdGovernancePolicyDTO updated = sanitizeNonProdPolicy(incoming, base);
        updated.setUpdateTime(java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        configStore.put("nonProdPolicy", updated);
        persistNonProdPolicy(updated);
        log.info("Updated non-prod governance policy: autoApprove={}, recordClient={}, recordOnly={}, envs={}",
                updated.getAutoApproveNonProdEnabled(), updated.getRecordClientChangesEnabled(),
                updated.getRecordOnlyMode(), updated.getAutoApproveEnvs());
        return updated;
    }

    /**
     * 仅当管理员显式开启全局非生产免审且目标环境属于合法非生产环境（DEV/SIT/UAT/TEST/LOCAL）时返回 true。
     * PROD / PRE / STAGE 永远返回 false。
     */
    public boolean isGlobalNonProdAutoApprove(String env) {
        if (!DeployEnv.isNonProd(env)) {
            return false;
        }
        NonProdGovernancePolicyDTO p = getNonProdPolicy();
        if (!Boolean.TRUE.equals(p.getAutoApproveNonProdEnabled())) {
            return false;
        }
        return containsEnv(p.getAutoApproveEnvs(), env);
    }

    /**
     * 判断指定非生产环境是否允许客户端直连执行后自动上报「默认审核通过（仅留存修改记录）」。
     * PROD / PRE / STAGE 永远返回 false。
     */
    public boolean isNonProdRecordAllowed(String env) {
        if (!DeployEnv.isNonProd(env)) {
            return false;
        }
        NonProdGovernancePolicyDTO p = getNonProdPolicy();
        if (!Boolean.TRUE.equals(p.getRecordClientChangesEnabled())) {
            return false;
        }
        return containsEnv(p.getAutoApproveEnvs(), env);
    }

    private static boolean containsEnv(List<String> envs, String target) {
        if (envs == null || target == null) return false;
        String norm = target.trim().toUpperCase(Locale.ROOT);
        for (String e : envs) {
            if (e != null && e.trim().toUpperCase(Locale.ROOT).equals(norm)) {
                return true;
            }
        }
        return false;
    }

    static NonProdGovernancePolicyDTO sanitizeNonProdPolicy(NonProdGovernancePolicyDTO in, NonProdGovernancePolicyDTO base) {
        if (in == null) return base;
        List<String> rawEnvs = in.getAutoApproveEnvs() != null ? in.getAutoApproveEnvs() : base.getAutoApproveEnvs();
        LinkedHashSet<String> cleanEnvs = new LinkedHashSet<>();
        if (rawEnvs != null) {
            for (String e : rawEnvs) {
                if (e != null && DeployEnv.isNonProd(e)) {
                    cleanEnvs.add(e.trim().toUpperCase(Locale.ROOT));
                }
            }
        }
        String tpl = (in.getDefaultReasonTemplate() != null && !in.getDefaultReasonTemplate().trim().isEmpty())
                ? in.getDefaultReasonTemplate().trim()
                : base.getDefaultReasonTemplate();
        return NonProdGovernancePolicyDTO.builder()
                .autoApproveNonProdEnabled(in.getAutoApproveNonProdEnabled() != null
                        ? in.getAutoApproveNonProdEnabled() : Boolean.TRUE.equals(base.getAutoApproveNonProdEnabled()))
                .recordClientChangesEnabled(in.getRecordClientChangesEnabled() != null
                        ? in.getRecordClientChangesEnabled() : Boolean.TRUE.equals(base.getRecordClientChangesEnabled()))
                .recordOnlyMode(in.getRecordOnlyMode() != null
                        ? in.getRecordOnlyMode() : Boolean.TRUE.equals(base.getRecordOnlyMode()))
                .blockOnAuditError(in.getBlockOnAuditError() != null
                        ? in.getBlockOnAuditError() : Boolean.TRUE.equals(base.getBlockOnAuditError()))
                .autoApproveEnvs(new ArrayList<>(cleanEnvs))
                .defaultReasonTemplate(tpl)
                .updateTime(base.getUpdateTime())
                .build();
    }

    private void persistNonProdPolicy(NonProdGovernancePolicyDTO dto) {
        try {
            File file = new File(NON_PROD_POLICY_FILE);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                parent.mkdirs();
            }
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(file, dto);
        } catch (Exception e) {
            log.warn("Persist non-prod governance policy failed: {}", e.getMessage());
        }
    }

    @Data
    @lombok.Builder
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class ExecutionPolicyDTO {
        /**
         * 策略模式代码 (如: "MASTER_WRITE_SLAVE_READ", "LEAST_LOAD_FIRST", "WORKER_COMPUTE_ISOLATION", "ROUND_ROBIN")
         */
        private String policyMode;

        /**
         * 策略名称 (如: "智能读写分离与高可用路由策略 (默认)")
         */
        private String policyName;

        /**
         * 数据查询 DQL 路由策略 (如: "WORKER_SLAVE_FIRST" 优先从节点/从库, "WORKER_ONLY" 仅从节点, "MASTER_ONLY" 仅主节点)
         */
        private String queryRoute;

        /**
         * 工单变更 DDL/DML 路由策略 (如: "MASTER_ONLY" 强制主节点/主库, "PRIMARY_COORDINATOR" 主协调机)
         */
        private String executeRoute;

        /**
         * 是否开启故障自动降级 (从库异常/延迟超标时自动回退主库)
         */
        private Boolean failoverEnabled;

        /**
         * 主从复制最大容忍延迟(秒)
         */
        private Integer maxLagSeconds;

        /**
         * 慢查询或大算力隔离节点 (如: "WORKER_ONLY", "ALL_WORKERS")
         */
        private String heavyQueryNode;

        /**
         * 策略说明
         */
        private String description;

        /**
         * 最近更新时间
         */
        private String updateTime;
    }

    @Data
    @lombok.Builder
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class SafetyPolicyDTO {
        private Boolean enforceDryRun;
        private Boolean requireBackup;
        private Integer maxQueryRows;
    }

    @Data
    @lombok.Builder
    @lombok.NoArgsConstructor
    @lombok.AllArgsConstructor
    public static class NonProdGovernancePolicyDTO {
        /** 是否开启全局非生产环境（DEV/SIT/UAT/TEST）默认审核通过 */
        private Boolean autoApproveNonProdEnabled;
        /** 是否允许本地桌面客户端在非生产环境执行变更后上报默认通过的留痕记录 */
        private Boolean recordClientChangesEnabled;
        /** 非生产环境免审通过后是否仅留存变更记录（不重复执行，适合客户端直连或留痕归档场景） */
        private Boolean recordOnlyMode;
        /** 非生产环境命中阻断级 SQL 规范错误（如无 WHERE 全表删除、DROP DATABASE）时是否仍然拦截 */
        private Boolean blockOnAuditError;
        /** 允许自动审核通过的非生产环境列表（服务端强制过滤，绝不允许 PROD/PRE/STAGE） */
        private List<String> autoApproveEnvs;
        /** 客户端一键提交审核默认变更说明模板 */
        private String defaultReasonTemplate;
        /** 最近更新时间 */
        private String updateTime;
    }
}