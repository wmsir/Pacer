package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DesktopMdmPolicyMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.DesktopMdmPolicy;
import com.wmdb.model.SqlQueryResult;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 桌面客户端企业终端管控 (MDM)、零凭据托管查询网关、端云审计同步与变更工单转发服务（P4）
 * <p>
 * 1. 下发并管理租户级桌面端 MDM 合规策略（禁止直连、禁止无水印导出、禁止连接导出、锁定超时、受管网关等）；
 * 2. 提供托管实例/库/表/列浏览与代理只读查询接口，绝不向桌面端返回 passwordCipher、jdbcUrl 或数据库明文账号；
 * 3. 接收桌面端已脱敏审计条目批量上云并追加写入防篡改审计哈希链（DESKTOP: 执行人前缀）；
 * 4. 将桌面端发起的生产/高危变更 SQL 一键转发为平台正式审批工单。
 * </p>
 */
@Slf4j
@Service
public class DesktopGovernanceService {

    public static final int MAX_AUDIT_SYNC_BATCH = 200;
    public static final int MIN_VAULT_LOCK_TIMEOUT_SEC = 60;
    public static final int MAX_VAULT_LOCK_TIMEOUT_SEC = 86400;

    private final DesktopMdmPolicyMapper mdmPolicyMapper;
    private final DbInstanceService dbInstanceService;
    private final SqlQueryService sqlQueryService;
    private final TicketService ticketService;
    private final AuditChainService auditChainService;
    private final TriadComplianceService triadComplianceService;
    private final BrandingService brandingService;

    @Autowired
    public DesktopGovernanceService(DesktopMdmPolicyMapper mdmPolicyMapper,
                                    DbInstanceService dbInstanceService,
                                    SqlQueryService sqlQueryService,
                                    @Lazy TicketService ticketService,
                                    @Lazy @Autowired(required = false) AuditChainService auditChainService,
                                    @Lazy @Autowired(required = false) TriadComplianceService triadComplianceService,
                                    @Autowired(required = false) BrandingService brandingService) {
        this.mdmPolicyMapper = mdmPolicyMapper;
        this.dbInstanceService = dbInstanceService;
        this.sqlQueryService = sqlQueryService;
        this.ticketService = ticketService;
        this.auditChainService = auditChainService;
        this.triadComplianceService = triadComplianceService;
        this.brandingService = brandingService;
    }

    /**
     * 获取当前租户生效的桌面端 MDM 管控策略。
     */
    public DesktopMdmPolicy getEffectivePolicy() {
        String tenantId = resolveTenantId();
        DesktopMdmPolicy existing = mdmPolicyMapper.selectOne(new QueryWrapper<DesktopMdmPolicy>()
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));
        if (existing != null) {
            return normalizeDefaults(existing, tenantId);
        }
        return defaultPolicy(tenantId);
    }

    /**
     * 更新当前租户的桌面端 MDM 管控策略。
     */
    public DesktopMdmPolicy updatePolicy(SysUser admin, DesktopMdmPolicy req) {
        if (admin == null || !StringUtils.hasText(admin.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        if (req == null) {
            throw new BusinessException("A0400", "桌面端 MDM 管控策略不能为空");
        }
        if (triadComplianceService != null) {
            triadComplianceService.enforceDomainBoundary(admin, TriadComplianceService.DOMAIN_SECURITY_POLICY);
        }

        String tenantId = resolveTenantId();
        String operator = admin.getUsername().trim();
        DesktopMdmPolicy existing = mdmPolicyMapper.selectOne(new QueryWrapper<DesktopMdmPolicy>()
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));

        boolean isNew = (existing == null);
        DesktopMdmPolicy target = isNew ? defaultPolicy(tenantId) : normalizeDefaults(existing, tenantId);

        if (req.getAllowDirectConnections() != null) {
            target.setAllowDirectConnections(req.getAllowDirectConnections());
        }
        if (req.getAllowLocalUnwatermarkedExport() != null) {
            target.setAllowLocalUnwatermarkedExport(req.getAllowLocalUnwatermarkedExport());
        }
        if (req.getAllowDbeaverImport() != null) {
            target.setAllowDbeaverImport(req.getAllowDbeaverImport());
        }
        if (req.getAllowConnectionExport() != null) {
            target.setAllowConnectionExport(req.getAllowConnectionExport());
        }
        if (req.getAllowLocalMcpManaged() != null) {
            target.setAllowLocalMcpManaged(req.getAllowLocalMcpManaged());
        }
        if (req.getEnforceManagedGateway() != null) {
            target.setEnforceManagedGateway(req.getEnforceManagedGateway());
        }
        if (req.getVaultLockTimeoutSec() != null) {
            int clamped = Math.max(MIN_VAULT_LOCK_TIMEOUT_SEC,
                    Math.min(req.getVaultLockTimeoutSec(), MAX_VAULT_LOCK_TIMEOUT_SEC));
            target.setVaultLockTimeoutSec(clamped);
        }
        if (req.getSyncDesktopAuditToServer() != null) {
            target.setSyncDesktopAuditToServer(req.getSyncDesktopAuditToServer());
        }

        target.setTenantId(tenantId);
        target.setUpdatedBy(truncate(operator, 100));
        target.setUpdatedAt(new Date());

        if (isNew) {
            mdmPolicyMapper.insert(target);
        } else {
            mdmPolicyMapper.updateById(target);
        }

        recordAuditSafe(operator, "MDM_POLICY_UPDATE",
                String.format("direct=%s, unwatermarkedExport=%s, enforceGateway=%s, localMcp=%s, lockSec=%d",
                        target.getAllowDirectConnections(),
                        target.getAllowLocalUnwatermarkedExport(),
                        target.getEnforceManagedGateway(),
                        target.getAllowLocalMcpManaged(),
                        target.getVaultLockTimeoutSec()));
        return target;
    }

    /**
     * 获取当前用户有权访问的托管实例清单（强制剥离全部连接凭据、密文密码、账号、内网主机与 JDBC URL）。
     */
    public List<Map<String, Object>> listManagedInstances(SysUser user) {
        assertAuthenticated(user);
        List<DbInstance> visible = dbInstanceService.listInstancesForUser(user);
        if (visible == null || visible.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> sanitized = new ArrayList<>(visible.size());
        for (DbInstance inst : visible) {
            if (inst == null) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", inst.getId());
            item.put("tenantId", inst.getTenantId());
            item.put("name", inst.getName());
            item.put("dbType", inst.getDbType());
            item.put("databaseName", inst.getDatabaseName());
            item.put("env", inst.getEnv());
            item.put("status", inst.getStatus());
            item.put("resourceGroups", inst.getResourceGroups());
            item.put("tags", inst.getTags());
            item.put("supportedOps", inst.getSupportedOps());
            item.put("connectionTunnel", inst.getConnectionTunnel());
            item.put("description", inst.getDescription());
            item.put("managedGatewayOnly", true);
            sanitized.add(item);
        }
        return sanitized;
    }

    public List<String> listManagedDatabases(SysUser user, Long instanceId) {
        assertAuthenticated(user);
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return dbInstanceService.listDatabases(instanceId);
    }

    public List<Map<String, Object>> listManagedTables(SysUser user, Long instanceId, String dbName) {
        assertAuthenticated(user);
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return dbInstanceService.listTables(instanceId, dbName);
    }

    public List<Map<String, Object>> listManagedTableColumns(SysUser user, Long instanceId, String dbName, String tableName) {
        assertAuthenticated(user);
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return dbInstanceService.getTableColumns(instanceId, dbName, tableName);
    }

    /**
     * 经服务端只读查询引擎执行桌面端托管查询，全链路复用服务端动态脱敏、防侧信道、行配额与审计能力。
     */
    public SqlQueryResult executeManagedQuery(SysUser user, Long instanceId, String dbName, String sql,
                                              Integer limit, Integer page, Integer pageSize) {
        assertAuthenticated(user);
        dbInstanceService.requireInstanceAccess(instanceId, user);
        return sqlQueryService.executeQuery(instanceId, dbName, sql, limit, page, pageSize);
    }

    /**
     * 批量接收桌面端脱敏审计记录并追加写入服务端防篡改审计哈希链（DESKTOP: 执行人前缀）。
     */
    public Map<String, Object> syncDesktopAuditEntries(SysUser user, List<DesktopAuditEntry> entries) {
        assertAuthenticated(user);
        String executor = truncate("DESKTOP:" + user.getUsername().trim(), 100);
        if (entries == null || entries.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("syncedCount", 0);
            empty.put("skippedCount", 0);
            empty.put("failedCount", 0);
            empty.put("latestSyncedTsMs", null);
            empty.put("executor", executor);
            empty.put("message", "无待同步的桌面端审计条目");
            return empty;
        }
        if (entries.size() > MAX_AUDIT_SYNC_BATCH) {
            throw new BusinessException("A0400", "单次桌面审计同步条目数不能超过 " + MAX_AUDIT_SYNC_BATCH + " 条");
        }

        int synced = 0;
        int failed = 0;
        Long latestSyncedTsMs = null;
        for (DesktopAuditEntry entry : entries) {
            if (entry == null) continue;
            try {
                String safeStatus = mapAuditStatusWithin20Chars(entry.getStatus(), entry.getPolicyDecision());
                long safeDuration = entry.getDurationMs() != null && entry.getDurationMs() >= 0L ? entry.getDurationMs() : 0L;
                String auditPayload = buildDesktopAuditSqlPayload(entry);
                String safeErr = truncate(entry.getErrorRedacted(), 1000);
                if (auditChainService != null) {
                    auditChainService.appendAuditLog(0L, executor, auditPayload, safeDuration, safeStatus, safeErr);
                }
                synced++;
                if (entry.getTsMs() != null && (latestSyncedTsMs == null || entry.getTsMs() > latestSyncedTsMs)) {
                    latestSyncedTsMs = entry.getTsMs();
                }
            } catch (Exception e) {
                failed++;
                log.warn("[DesktopGovernance] Sync desktop audit entry failed (localId={}): {}",
                        entry.getLocalId(), e.getMessage());
            }
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("syncedCount", synced);
        res.put("skippedCount", failed);
        res.put("failedCount", failed);
        res.put("latestSyncedTsMs", latestSyncedTsMs);
        res.put("executor", executor);
        res.put("message", "已同步 " + synced + " 条桌面端审计记录");
        return res;
    }

    /**
     * 将桌面端生产/高危变更 SQL 一键转发为平台正式审批工单。
     */
    public Map<String, Object> forwardChangeToTicket(SysUser user,
                                                     Long instanceId,
                                                     String dbName,
                                                     String sqlText,
                                                     String rollbackSqlText,
                                                     String actionCategory,
                                                     String reason) {
        assertAuthenticated(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        if (!StringUtils.hasText(sqlText)) {
            throw new BusinessException("A0400", "待转发审批的变更 SQL 不能为空");
        }
        dbInstanceService.requireInstanceAccess(instanceId, user);

        String ticketType = mapActionCategoryToTicketType(actionCategory);
        String effectiveReason = StringUtils.hasText(reason)
                ? (reason.trim().startsWith("[桌面端转发]") ? reason.trim() : "[桌面端转发] " + reason.trim())
                : "[桌面端转发] 由桌面客户端发起的受控变更审批工单";

        SqlTicket created;
        try {
            created = ticketService.submitTicket(
                    user.getUsername().trim(),
                    instanceId,
                    dbName,
                    ticketType,
                    effectiveReason,
                    sqlText,
                    null,
                    null,
                    rollbackSqlText,
                    null
            );
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("[DesktopGovernance] Forward ticket creation failed: {}", e.getMessage());
            throw new BusinessException("A0500", "转发创建审批工单失败：" + e.getMessage());
        }

        String baseUrl = brandingService != null ? brandingService.getFrontendBaseUrl() : "http://localhost:5173";
        String ticketUrl = baseUrl + "/ticket/" + created.getId();

        recordAuditSafe(truncate("DESKTOP:" + user.getUsername().trim(), 100), "DESKTOP_FWD_TICKET",
                String.format("ticketId=%s, inst=%d, db=%s, type=%s", created.getId(), instanceId, dbName, ticketType));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ticketId", String.valueOf(created.getId()));
        out.put("businessKey", created.getBusinessKey());
        out.put("status", created.getStatus());
        out.put("ticketUrl", ticketUrl);
        return out;
    }

    public static DesktopMdmPolicy defaultPolicy(String tenantId) {
        return DesktopMdmPolicy.builder()
                .tenantId(tenantId)
                .allowDirectConnections(true)
                .allowLocalUnwatermarkedExport(true)
                .allowDbeaverImport(true)
                .allowConnectionExport(true)
                .allowLocalMcpManaged(false)
                .enforceManagedGateway(false)
                .vaultLockTimeoutSec(900)
                .syncDesktopAuditToServer(true)
                .build();
    }

    private static DesktopMdmPolicy normalizeDefaults(DesktopMdmPolicy p, String tenantId) {
        if (!StringUtils.hasText(p.getTenantId())) p.setTenantId(tenantId);
        if (p.getAllowDirectConnections() == null) p.setAllowDirectConnections(true);
        if (p.getAllowLocalUnwatermarkedExport() == null) p.setAllowLocalUnwatermarkedExport(true);
        if (p.getAllowDbeaverImport() == null) p.setAllowDbeaverImport(true);
        if (p.getAllowConnectionExport() == null) p.setAllowConnectionExport(true);
        if (p.getAllowLocalMcpManaged() == null) p.setAllowLocalMcpManaged(false);
        if (p.getEnforceManagedGateway() == null) p.setEnforceManagedGateway(false);
        if (p.getVaultLockTimeoutSec() == null || p.getVaultLockTimeoutSec() < MIN_VAULT_LOCK_TIMEOUT_SEC) {
            p.setVaultLockTimeoutSec(900);
        }
        if (p.getSyncDesktopAuditToServer() == null) p.setSyncDesktopAuditToServer(true);
        return p;
    }

    private static String buildDesktopAuditSqlPayload(DesktopAuditEntry e) {
        StringBuilder sb = new StringBuilder();
        sb.append("-- [DESKTOP_AUDIT]")
                .append(" localId=").append(safeMeta(e.getLocalId(), 64))
                .append(" conn=").append(safeMeta(e.getConnectionName(), 128))
                .append(" env=").append(safeMeta(e.getEnv(), 32))
                .append(" dialect=").append(safeMeta(e.getDialect(), 32))
                .append(" category=").append(safeMeta(e.getActionCategory(), 32))
                .append(" decision=").append(safeMeta(e.getPolicyDecision(), 32))
                .append(" rows=").append(e.getRowCount() != null ? e.getRowCount() : 0);
        if (StringUtils.hasText(e.getSqlRedacted())) {
            sb.append("\n").append(truncate(e.getSqlRedacted().trim(), 4000));
        }
        return sb.toString();
    }

    /**
     * 将桌面端上报状态安全映射为 <= 20 字符的审计状态码（匹配 sql_audit_log.status VARCHAR(20)）。
     */
    public static String mapAuditStatusWithin20Chars(String rawStatus, String policyDecision) {
        String decision = policyDecision != null ? policyDecision.trim().toUpperCase(Locale.ROOT) : "";
        String status = rawStatus != null ? rawStatus.trim().toUpperCase(Locale.ROOT) : "";
        if ("DENY".equals(decision) || "BLOCKED".equals(decision) || "BLOCKED".equals(status) || "DENIED".equals(status)) {
            return "DESKTOP_DENIED";
        }
        if ("FAILED".equals(status) || "ERROR".equals(status) || "TIMEOUT".equals(status)) {
            return "DESKTOP_FAILED";
        }
        return "DESKTOP_OK";
    }

    private static String mapActionCategoryToTicketType(String category) {
        if (!StringUtils.hasText(category)) {
            return "SQL_AUDIT";
        }
        return switch (category.trim().toUpperCase(Locale.ROOT)) {
            case "DDL", "DDL_CHANGE", "DDLALTER" -> "DDL";
            case "DML", "DML_CHANGE", "WRITEDML" -> "DML";
            case "DATA_RECOVERY" -> "DATA_RECOVERY";
            default -> "SQL_AUDIT";
        };
    }

    private static void assertAuthenticated(SysUser user) {
        if (user == null || !StringUtils.hasText(user.getUsername())) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String safeMeta(String v, int maxLen) {
        if (v == null || v.isBlank()) return "-";
        String clean = v.replaceAll("[\\r\\n]+", " ").trim();
        return clean.length() > maxLen ? clean.substring(0, maxLen) : clean;
    }

    private static String truncate(String v, int maxLen) {
        if (v == null) return null;
        return v.length() > maxLen ? v.substring(0, maxLen) : v;
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            String safeOp = truncate(operator, 100);
            auditChainService.appendAuditLog(0L, safeOp, "-- [DESKTOP_GOV] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("[DesktopGovernance] Append audit log skipped: {}", e.getMessage());
        }
    }

    private static String resolveTenantId() {
        String tid = TenantContextHolder.getTenantId();
        return (tid == null || tid.isBlank() || "public".equalsIgnoreCase(tid)) ? "1" : tid.trim();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DesktopAuditEntry {
        private String localId;
        private String connectionName;
        private String env;
        private String dialect;
        private String sqlRedacted;
        private String actionCategory;
        private String policyDecision;
        private Long durationMs;
        private Long rowCount;
        private String status;
        private String errorRedacted;
        private Long tsMs;
    }
}
