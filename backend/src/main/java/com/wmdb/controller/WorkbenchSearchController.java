package com.wmdb.controller;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.common.Result;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.QueryAuditLogMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.InstanceExecConfig;
import com.wmdb.model.PageResultDTO;
import com.wmdb.model.PendingApprovalDTO;
import com.wmdb.model.QueryAccessRequest;
import com.wmdb.model.QueryAuditLog;
import com.wmdb.model.SavedQuery;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.security.PrivilegeGuard;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.QueryAccessService;
import com.wmdb.service.SavedQueryService;
import com.wmdb.service.TicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 角色定制首页工作台、低风险同构工单批量审批与全局跨实体检索 API（P1）
 */
@Tag(name = "个人工作台与全局检索")
@Slf4j
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class WorkbenchSearchController {

    private static final int MAX_BATCH_APPROVE = 20;
    private static final Pattern TABLE_REF_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN)\\s+(?:[`\"\\[]?([A-Za-z0-9_]+)[`\"\\]]?\\.)?[`\"\\[]?([A-Za-z0-9_]+)[`\"\\]]?"
    );
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};

    private final PrivilegeGuard privilegeGuard;
    private final TicketService ticketService;
    private final DbInstanceService dbInstanceService;
    private final QueryAccessService queryAccessService;
    private final SavedQueryService savedQueryService;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final ObjectMapper objectMapper;

    /**
     * 获取角色定制的个人首页工作台聚合视图：
     * - 研发视角：我的在途工单、即将过期的库表查询权限（附续期元数据）、最近查询的库表、我的收藏 SQL
     * - 审批人 / 技术主管视角：按风险等级聚合的待审工单及低风险批量可审标记
     * - DBA / 管理员视角：全局总览入口与全量指标摘要
     */
    @Operation(summary = "获取角色定制个人工作台聚合摘要")
    @GetMapping("/workbench/summary")
    public Result<Map<String, Object>> getWorkbenchSummary() {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String principal = resolvePrincipal(user);

        boolean isAdmin = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN");
        boolean isDba = privilegeGuard.hasAnyRole(user, "DBA", "OPS");
        boolean isApprover = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR");
        String viewMode = (isAdmin || isDba) ? "DBA_ADMIN" : (isApprover ? "APPROVER" : "DEVELOPER");

        // 1. 我的在途工单（提交中 / 审批中 / 待执行 / 执行中）
        List<SqlTicket> myActiveTickets = Collections.emptyList();
        try {
            PageResultDTO<SqlTicket> page = ticketService.pageUserTickets(principal, 1, 20, null, "MY_SUBMIT", null, null, null);
            List<SqlTicket> records = (page != null && page.getRecords() != null) ? page.getRecords() : Collections.emptyList();
            Set<String> activeStatuses = Set.of("AUDITING", "PENDING_APPROVAL", "APPROVED", "SCHEDULED", "WAITING_EXECUTION", "EXECUTING", "FAILED");
            myActiveTickets = records.stream()
                    .filter(t -> t != null && t.getStatus() != null && activeStatuses.contains(t.getStatus().toUpperCase(Locale.ROOT)))
                    .limit(10)
                    .toList();
            if (myActiveTickets.isEmpty() && !records.isEmpty()) {
                myActiveTickets = records.stream().limit(6).toList();
            }
        } catch (Exception e) {
            log.debug("Workbench myActiveTickets fallback: {}", e.getMessage());
        }

        // 2. 待我审批工单（按风险等级聚合，标记可批量审批的低风险项）
        List<Map<String, Object>> pendingItems = new ArrayList<>();
        Map<String, Integer> pendingRiskCounts = new LinkedHashMap<>();
        pendingRiskCounts.put("HIGH", 0);
        pendingRiskCounts.put("MEDIUM", 0);
        pendingRiskCounts.put("LOW", 0);
        if (isApprover) {
            try {
                List<PendingApprovalDTO> rawPending = ticketService.getPendingApprovals(principal);
                if (rawPending != null) {
                    for (PendingApprovalDTO dto : rawPending) {
                        String bucket = normalizeRiskBucket(dto.getRiskLevel());
                        pendingRiskCounts.compute(bucket, (k, v) -> (v == null ? 0 : v) + 1);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", dto.getId() != null ? String.valueOf(dto.getId()) : "");
                        item.put("businessKey", dto.getBusinessKey());
                        item.put("type", dto.getType());
                        item.put("status", dto.getStatus());
                        item.put("env", dto.getEnv());
                        item.put("riskLevel", dto.getRiskLevel());
                        item.put("riskBucket", bucket);
                        item.put("batchApprovable", isBatchApprovable(dto));
                        item.put("instanceId", dto.getInstanceId());
                        item.put("instanceName", dto.getInstanceName());
                        item.put("dbName", dto.getDbName());
                        item.put("applicantName", dto.getApplicantName() != null ? dto.getApplicantName() : dto.getApplicantIdCard());
                        item.put("reason", dto.getReason());
                        item.put("currentNodeName", dto.getCurrentNodeName());
                        item.put("affectRows", dto.getAffectRows());
                        item.put("createTime", dto.getCreateTime());
                        pendingItems.add(item);
                    }
                }
            } catch (Exception e) {
                log.debug("Workbench pendingApprovals load warning: {}", e.getMessage());
            }
        }

        // 3. 即将过期及有效中的库表查询权限
        List<Map<String, Object>> expiringGrants = new ArrayList<>();
        try {
            List<QueryAccessRequest> grants = queryAccessService.listActiveGrantsForUser(user.getUsername(), null, null);
            long nowMs = System.currentTimeMillis();
            if (grants != null) {
                grants.stream()
                        .sorted(Comparator.comparing(QueryAccessRequest::getExpiresAt, Comparator.nullsLast(Comparator.naturalOrder())))
                        .limit(10)
                        .forEach(g -> {
                            long remHours = g.getExpiresAt() != null
                                    ? Math.max(0L, (g.getExpiresAt().getTime() - nowMs + 3_599_999L) / 3_600_000L)
                                    : 0L;
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("id", g.getId());
                            m.put("instanceId", g.getInstanceId());
                            m.put("instanceName", g.getInstanceName());
                            m.put("dbName", g.getDbName());
                            m.put("tables", parseTableList(g.getTableNames()));
                            m.put("expiresAt", g.getExpiresAt());
                            m.put("remainingHours", remHours);
                            m.put("expiringSoon", remHours <= 24);
                            expiringGrants.add(m);
                        });
            }
        } catch (Exception e) {
            log.debug("Workbench expiringGrants load warning: {}", e.getMessage());
        }

        // 4. 最近使用的查询库表（来自本人审计日志）
        List<Map<String, Object>> recentTables = extractRecentTablesForUser(user, null, 10);

        // 5. 我的收藏 SQL
        List<SavedQuery> savedQueries = Collections.emptyList();
        try {
            List<SavedQuery> list = savedQueryService.list(user, null);
            if (list != null) {
                savedQueries = list.stream().limit(10).toList();
            }
        } catch (Exception e) {
            log.debug("Workbench savedQueries load warning: {}", e.getMessage());
        }

        int accessibleInstanceCount = 0;
        try {
            List<DbInstance> instances = dbInstanceService.listInstancesForUser(user);
            accessibleInstanceCount = instances != null ? instances.size() : 0;
        } catch (Exception ignored) {
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("viewMode", viewMode);
        out.put("isAdmin", isAdmin);
        out.put("isDba", isDba);
        out.put("isApprover", isApprover);
        out.put("accessibleInstanceCount", accessibleInstanceCount);
        out.put("myActiveTickets", myActiveTickets);
        out.put("pendingApprovals", pendingItems);
        out.put("pendingRiskCounts", pendingRiskCounts);
        out.put("expiringGrants", expiringGrants);
        out.put("recentTables", recentTables);
        out.put("savedQueries", savedQueries);
        return Result.success(out);
    }

    /**
     * 批量审批低风险同构工单：仅放行当前登录人名下待审且判定为低风险的工单，高/中风险工单强制跳过并要求进入详情页审查。
     */
    @Operation(summary = "低风险同构工单批量审批")
    @PostMapping("/workbench/batch-approve")
    public Result<Map<String, Object>> batchApproveLowRisk(@RequestBody BatchApproveRequest req) {
        privilegeGuard.requireAnyRole("ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD", "LEAD", "AUDITOR");
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String principal = resolvePrincipal(user);

        if (req == null || req.getTicketIds() == null || req.getTicketIds().isEmpty()) {
            throw new BusinessException("A0400", "请至少勾选一条待审批工单");
        }
        if (req.getTicketIds().size() > MAX_BATCH_APPROVE) {
            throw new BusinessException("A0400", "单次批量审批最多支持 " + MAX_BATCH_APPROVE + " 条工单");
        }

        String executionMode = (req.getExecutionMode() != null && !req.getExecutionMode().isBlank())
                ? req.getExecutionMode().trim()
                : "IMMEDIATE";
        String comment = (req.getComment() != null && !req.getComment().isBlank())
                ? req.getComment().trim()
                : "低风险工作台批量审批通过";

        List<PendingApprovalDTO> pendingList = ticketService.getPendingApprovals(principal);
        Map<Long, PendingApprovalDTO> pendingById = new LinkedHashMap<>();
        if (pendingList != null) {
            for (PendingApprovalDTO dto : pendingList) {
                if (dto.getId() != null) {
                    pendingById.put(dto.getId(), dto);
                }
            }
        }

        List<String> approved = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();

        for (String rawId : req.getTicketIds()) {
            Long ticketId;
            try {
                ticketId = Long.parseLong(String.valueOf(rawId).trim());
            } catch (Exception e) {
                skipped.add(Map.of("ticketId", String.valueOf(rawId), "reason", "无效工单编号"));
                continue;
            }
            PendingApprovalDTO pending = pendingById.get(ticketId);
            if (pending == null) {
                skipped.add(Map.of("ticketId", String.valueOf(ticketId), "reason", "工单不在当前您的待审批队列中"));
                continue;
            }
            if (!isBatchApprovable(pending)) {
                skipped.add(Map.of(
                        "ticketId", String.valueOf(ticketId),
                        "reason", "中高风险或结构变更工单禁止批量审批，请进入详情页逐单核验"
                ));
                continue;
            }
            try {
                ticketService.approveTicket(ticketId, principal, executionMode, null, null, null, comment);
                approved.add(String.valueOf(ticketId));
            } catch (Exception ex) {
                skipped.add(Map.of(
                        "ticketId", String.valueOf(ticketId),
                        "reason", ex.getMessage() != null ? ex.getMessage() : "审批流转异常"
                ));
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("approved", approved);
        result.put("approvedCount", approved.size());
        result.put("skipped", skipped);
        result.put("skippedCount", skipped.size());
        return Result.success(result);
    }

    /**
     * 全局跨实体命令面板检索（Ctrl+K）：支持工单编号/摘要、实例别名、常用库表、收藏 SQL。
     */
    @Operation(summary = "全局跨实体检索 (Ctrl+K)")
    @GetMapping("/search/global")
    public Result<Map<String, Object>> globalSearch(@RequestParam(value = "q", required = false) String q) {
        SysUser user = privilegeGuard.requireAuthenticatedUser();
        String principal = resolvePrincipal(user);
        String kw = q != null ? q.trim() : "";
        if (kw.length() > 100) {
            kw = kw.substring(0, 100);
        }
        String kwLower = kw.toLowerCase(Locale.ROOT);

        // 1. 权限内工单检索
        List<Map<String, Object>> ticketHits = new ArrayList<>();
        try {
            PageResultDTO<SqlTicket> page = ticketService.pageUserTickets(principal, 1, 8, null, null, null, null, kw.isEmpty() ? null : kw);
            if (page != null && page.getRecords() != null) {
                for (SqlTicket t : page.getRecords()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", String.valueOf(t.getId()));
                    item.put("businessKey", t.getBusinessKey());
                    item.put("status", t.getStatus());
                    item.put("type", t.getType());
                    item.put("riskLevel", t.getRiskLevel());
                    item.put("dbName", t.getDbName());
                    item.put("reason", t.getReason());
                    item.put("applicantName", t.getApplicantName());
                    ticketHits.add(item);
                }
            }
        } catch (Exception e) {
            log.debug("Global search tickets skipped: {}", e.getMessage());
        }

        // 2. 权限内数据库实例检索
        List<Map<String, Object>> instanceHits = new ArrayList<>();
        try {
            List<DbInstance> instances = dbInstanceService.listInstancesForUser(user);
            if (instances != null) {
                for (DbInstance inst : instances) {
                    if (!kwLower.isEmpty() && !matchesInstance(inst, kwLower)) {
                        continue;
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", inst.getId());
                    item.put("name", inst.getName());
                    item.put("dbType", inst.getDbType());
                    item.put("env", inst.getEnv());
                    item.put("databaseName", inst.getDatabaseName());
                    item.put("resourceGroup", inst.getResourceGroups());
                    instanceHits.add(item);
                    if (instanceHits.size() >= 8) break;
                }
            }
        } catch (Exception e) {
            log.debug("Global search instances skipped: {}", e.getMessage());
        }

        // 3. 最近查询与已授权库表检索
        List<Map<String, Object>> tableHits = extractRecentTablesForUser(user, kwLower.isEmpty() ? null : kwLower, 10);

        // 4. 我的收藏 SQL 检索
        List<Map<String, Object>> savedHits = new ArrayList<>();
        try {
            List<SavedQuery> saved = savedQueryService.list(user, kw.isEmpty() ? null : kw);
            if (saved != null) {
                for (SavedQuery sq : saved) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("id", sq.getId());
                    item.put("title", sq.getTitle());
                    item.put("instanceId", sq.getInstanceId());
                    item.put("dbName", sq.getDbName());
                    String preview = sq.getSqlText() != null ? sq.getSqlText().replaceAll("\\s+", " ").trim() : "";
                    item.put("sqlPreview", preview.length() > 90 ? preview.substring(0, 90) + "..." : preview);
                    savedHits.add(item);
                    if (savedHits.size() >= 8) break;
                }
            }
        } catch (Exception e) {
            log.debug("Global search savedQueries skipped: {}", e.getMessage());
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("query", kw);
        payload.put("tickets", ticketHits);
        payload.put("instances", instanceHits);
        payload.put("tables", tableHits);
        payload.put("savedQueries", savedHits);
        return Result.success(payload);
    }

    public static String normalizeRiskBucket(String riskLevel) {
        if (riskLevel == null || riskLevel.isBlank()) {
            return "LOW";
        }
        String r = riskLevel.trim().toUpperCase(Locale.ROOT);
        if (r.contains("HIGH") || r.contains("CRITICAL") || r.contains("DANGER") || r.contains("P0") || r.contains("P1") || r.contains("高")) {
            return "HIGH";
        }
        if (r.contains("MEDIUM") || r.contains("WARN") || r.contains("P2") || r.contains("中")) {
            return "MEDIUM";
        }
        return "LOW";
    }

    public static boolean isBatchApprovable(PendingApprovalDTO dto) {
        if (dto == null) return false;
        if (!"LOW".equals(normalizeRiskBucket(dto.getRiskLevel()))) {
            return false;
        }
        String type = dto.getType() != null ? dto.getType().trim().toUpperCase(Locale.ROOT) : "";
        if ("DDL_CHANGE".equals(type) || "DATA_RECOVERY".equals(type)) {
            return false;
        }
        return dto.getAffectRows() == null || dto.getAffectRows() <= 500;
    }

    private boolean matchesInstance(DbInstance inst, String kwLower) {
        return containsIgnoreCase(inst.getName(), kwLower)
                || containsIgnoreCase(inst.getDbType(), kwLower)
                || containsIgnoreCase(inst.getEnv(), kwLower)
                || containsIgnoreCase(inst.getDatabaseName(), kwLower)
                || containsIgnoreCase(inst.getResourceGroups(), kwLower)
                || containsIgnoreCase(String.valueOf(inst.getId()), kwLower);
    }

    private static boolean containsIgnoreCase(String value, String kwLower) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(kwLower);
    }

    private List<Map<String, Object>> extractRecentTablesForUser(SysUser user, String kwLower, int maxItems) {
        Map<String, Map<String, Object>> dedup = new LinkedHashMap<>();

        // 1. 拉取当前仍有效的实例授权范围与未过期的库表查询授权，避免转岗或授权过期后仍通过历史日志枚举敏感库表
        Map<Long, DbInstance> accessibleInstances = new LinkedHashMap<>();
        try {
            List<DbInstance> instances = dbInstanceService.listInstancesForUser(user);
            if (instances != null) {
                for (DbInstance inst : instances) {
                    if (inst != null && inst.getId() != null) {
                        accessibleInstances.put(inst.getId(), inst);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Resolve accessible instances skipped: {}", e.getMessage());
        }
        if (accessibleInstances.isEmpty()) {
            return Collections.emptyList();
        }

        boolean isPrivilegedQueryRole = privilegeGuard.hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA");
        List<QueryAccessRequest> activeGrants = Collections.emptyList();
        try {
            List<QueryAccessRequest> fetched = queryAccessService.listActiveGrantsForUser(user.getUsername(), null, null);
            if (fetched != null) {
                activeGrants = fetched;
            }
        } catch (Exception e) {
            log.debug("Resolve active table grants skipped: {}", e.getMessage());
        }

        // 按 (instanceId -> dbLower -> grantedTablesLower) 建索引用于实时过滤
        Map<Long, Map<String, Set<String>>> grantIndex = new HashMap<>();
        for (QueryAccessRequest g : activeGrants) {
            if (g == null || g.getInstanceId() == null || !accessibleInstances.containsKey(g.getInstanceId())) {
                continue;
            }
            String gDb = g.getDbName() != null ? g.getDbName().trim().toLowerCase(Locale.ROOT) : "";
            Map<String, Set<String>> dbMap = grantIndex.computeIfAbsent(g.getInstanceId(), k -> new HashMap<>());
            Set<String> tableSet = dbMap.computeIfAbsent(gDb, k -> new HashSet<>());
            for (String t : parseTableList(g.getTableNames())) {
                String lt = t.trim().toLowerCase(Locale.ROOT);
                if (!lt.isEmpty()) {
                    tableSet.add(lt);
                }
            }
        }

        try {
            List<QueryAuditLog> logs = queryAuditLogMapper.selectList(
                    new QueryWrapper<QueryAuditLog>()
                            .eq("user_id", user.getId())
                            .eq("status", "SUCCESS")
                            .orderByDesc("id")
                            .last("LIMIT 50")
            );
            if (logs != null) {
                for (QueryAuditLog logRow : logs) {
                    if (logRow.getInstanceId() == null || logRow.getSqlText() == null) continue;
                    DbInstance inst = accessibleInstances.get(logRow.getInstanceId());
                    if (inst == null) {
                        // 实例访问权限已被收回，不再暴露历史查询表名
                        continue;
                    }
                    boolean requireGrant = !isPrivilegedQueryRole
                            && Boolean.TRUE.equals(InstanceExecConfig.parse(inst).getRequireTableQueryGrant());
                    Matcher m = TABLE_REF_PATTERN.matcher(logRow.getSqlText());
                    while (m.find()) {
                        String tbl = m.group(2);
                        if (tbl == null || tbl.isBlank() || isKeywordTableFalsePositive(tbl)) continue;
                        String db = (m.group(1) != null && !m.group(1).isBlank())
                                ? m.group(1)
                                : (logRow.getDbName() != null ? logRow.getDbName() : "");
                        if (requireGrant && !isTableCoveredByActiveGrant(grantIndex, inst.getId(), db, tbl)) {
                            continue;
                        }
                        String instDisplayName = inst.getName() != null
                                ? inst.getName()
                                : (logRow.getInstanceName() != null ? logRow.getInstanceName() : ("实例 #" + logRow.getInstanceId()));
                        if (kwLower != null && !containsIgnoreCase(tbl, kwLower)
                                && !containsIgnoreCase(db, kwLower)
                                && !containsIgnoreCase(instDisplayName, kwLower)) {
                            continue;
                        }
                        String key = logRow.getInstanceId() + "|" + db.toLowerCase(Locale.ROOT) + "|" + tbl.toLowerCase(Locale.ROOT);
                        if (!dedup.containsKey(key)) {
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("instanceId", logRow.getInstanceId());
                            item.put("instanceName", instDisplayName);
                            item.put("dbName", db);
                            item.put("tableName", tbl);
                            item.put("lastUsedAt", logRow.getCreateTime());
                            dedup.put(key, item);
                            if (dedup.size() >= maxItems) return new ArrayList<>(dedup.values());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Extract recent tables skipped: {}", e.getMessage());
        }

        // 补充来自已审批有效库表授权的表（同样限定在当前仍有权访问的实例范围内）
        if (dedup.size() < maxItems) {
            for (QueryAccessRequest g : activeGrants) {
                if (g == null || g.getInstanceId() == null) continue;
                DbInstance inst = accessibleInstances.get(g.getInstanceId());
                if (inst == null) continue;
                String instDisplayName = inst.getName() != null ? inst.getName() : g.getInstanceName();
                for (String tbl : parseTableList(g.getTableNames())) {
                    if ("*".equals(tbl)) continue;
                    if (kwLower != null && !containsIgnoreCase(tbl, kwLower)
                            && !containsIgnoreCase(g.getDbName(), kwLower)
                            && !containsIgnoreCase(instDisplayName, kwLower)) {
                        continue;
                    }
                    String key = g.getInstanceId() + "|" + String.valueOf(g.getDbName()).toLowerCase(Locale.ROOT) + "|" + tbl.toLowerCase(Locale.ROOT);
                    if (!dedup.containsKey(key)) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("instanceId", g.getInstanceId());
                        item.put("instanceName", instDisplayName);
                        item.put("dbName", g.getDbName());
                        item.put("tableName", tbl);
                        item.put("lastUsedAt", g.getApprovedAt());
                        dedup.put(key, item);
                        if (dedup.size() >= maxItems) break;
                    }
                }
                if (dedup.size() >= maxItems) break;
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static boolean isTableCoveredByActiveGrant(
            Map<Long, Map<String, Set<String>>> grantIndex,
            Long instanceId,
            String dbName,
            String tableName) {
        Map<String, Set<String>> dbMap = grantIndex.get(instanceId);
        if (dbMap == null || dbMap.isEmpty()) {
            return false;
        }
        String normDb = dbName != null ? dbName.trim().toLowerCase(Locale.ROOT) : "";
        String normTbl = tableName != null ? tableName.trim().toLowerCase(Locale.ROOT) : "";
        if (normTbl.isEmpty()) {
            return false;
        }
        Set<String> globalTables = dbMap.get("*");
        if (globalTables != null && (globalTables.contains("*") || globalTables.contains(normTbl))) {
            return true;
        }
        Set<String> dbTables = dbMap.get(normDb);
        return dbTables != null && (dbTables.contains("*") || dbTables.contains(normTbl));
    }

    private List<String> parseTableList(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(rawJson, STRING_LIST_TYPE);
        } catch (Exception e) {
            return Arrays.stream(rawJson.split("[,\\s]+")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
    }

    private static boolean isKeywordTableFalsePositive(String ident) {
        String u = ident.toUpperCase(Locale.ROOT);
        return u.equals("SELECT") || u.equals("DUAL") || u.equals("LATERAL") || u.equals("UNNEST");
    }

    private static String resolvePrincipal(SysUser user) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof String s && !s.isBlank()) {
            return s;
        }
        return user.getUsername();
    }

    @Data
    public static class BatchApproveRequest {
        private List<String> ticketIds;
        private String executionMode;
        private String comment;
    }
}
