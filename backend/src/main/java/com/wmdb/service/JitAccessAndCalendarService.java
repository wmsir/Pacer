package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLExprTableSource;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.PrivilegeGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V18 JIT 零常设特权临时访问与企业全局变更日历 / 封网冲突热力图服务
 * <p>
 * 1. JIT 零常设特权临时访问授权：支持有界时长申请（15~240 分钟）、DBA/管理员/审批人审批激活、
 *    一次性高熵临时令牌签发（仅落库 SHA-256 摘要）、秒级熔断吊销、会话执行回放审计与分布式锁守卫定时自动过期回收；
 * 2. 企业全局变更日历与封网冲突热力图：聚合排期工单、逻辑分片波次发布、数据归档定时任务与封网时间窗口策略，
 *    构建按日×小时风险热力矩阵，识别同实例同表碰撞与封网期重叠，并计算 Top 3 推荐低风险错峰窗口。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JitAccessAndCalendarService {

    public static final int MIN_DURATION_MINUTES = 15;
    public static final int MAX_DURATION_MINUTES = 240;
    public static final int DEFAULT_DURATION_MINUTES = 30;
    public static final int MAX_TRANSCRIPT_EVENTS = 500;
    public static final int MAX_CALENDAR_RANGE_DAYS = 31;
    public static final String EXPIRY_CLUSTER_LOCK_KEY = "zenith:jit:expire_overdue_grants";

    private static final Set<String> ALLOWED_PRIVILEGE_SCOPES = Set.of(
            "READ_ONLY", "DML_WRITE", "DDL_ADMIN", "EMERGENCY_DBA");

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ISO_LOCAL_DATE;
    private static final DateTimeFormatter DATE_TIME_SEC_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DATE_TIME_MIN_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter CODE_DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final Pattern DATETIME_PATTERN = Pattern.compile("(\\d{4}-\\d{2}-\\d{2}[T\\s]\\d{2}:\\d{2}(?::\\d{2})?)");
    private static final Pattern TABLE_FALLBACK_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN|UPDATE|INTO|TABLE)\\s+([`\"\\[]?[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)?[`\"\\]]?)");

    private final JitEphemeralGrantMapper jitGrantMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final LogicalShardGroupMapper logicalShardGroupMapper;
    private final DataArchivePolicyMapper dataArchivePolicyMapper;
    private final DataArchiveJobLogMapper dataArchiveJobLogMapper;
    private final TimeWindowPolicyMapper timeWindowPolicyMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final PrivilegeGuard privilegeGuard;
    private final HaClusterCoordinatorService haClusterCoordinatorService;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemUTC();

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    // =========================================================================
    // 1. JIT 零常设特权临时访问授权与会话回放
    // =========================================================================

    public List<Map<String, Object>> listJitGrants(SysUser user, String status) {
        requireUser(user);
        String tenantId = resolveTenant(user);
        QueryWrapper<JitEphemeralGrant> qw = new QueryWrapper<JitEphemeralGrant>()
                .eq("tenant_id", tenantId);

        boolean privilegedViewer = privilegeGuard.hasAnyRole(
                user, "ADMIN", "SUPER_ADMIN", "DBA", "APPROVER", "AUDITOR", "SECURITY_ADMIN", "DEV_LEAD");
        if (!privilegedViewer) {
            qw.eq("username", user.getUsername());
        }
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status.trim())) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        qw.orderByDesc("created_at").orderByDesc("id");

        List<JitEphemeralGrant> rows = safeList(jitGrantMapper.selectList(qw));
        Map<Long, DbInstance> instMap = loadInstanceMap(tenantId);
        List<Map<String, Object>> result = new ArrayList<>(rows.size());
        for (JitEphemeralGrant grant : rows) {
            result.add(toGrantView(grant, instMap.get(grant.getInstanceId())));
        }
        return result;
    }

    public Map<String, Object> requestJitGrant(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Map<String, Object> input = req != null ? req : Collections.emptyMap();

        Long instanceId = parseLong(input.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例 ID");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);

        String dbName = str(input.get("dbName"));
        if (dbName.isEmpty()) {
            dbName = instance.getDatabaseName() != null ? instance.getDatabaseName().trim() : "";
        }
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定临时授权的目标数据库名称");
        }
        if (!dbName.matches("^[a-zA-Z0-9_.-]{1,128}$")) {
            throw new BusinessException("A0400", "目标数据库名称格式非法");
        }

        String privilegeScope = str(input.get("privilegeScope"));
        if (privilegeScope.isEmpty()) {
            privilegeScope = "READ_ONLY";
        } else {
            privilegeScope = privilegeScope.toUpperCase(Locale.ROOT);
        }
        if (!ALLOWED_PRIVILEGE_SCOPES.contains(privilegeScope)) {
            throw new BusinessException("A0400", "不支持的临时权限范围：" + privilegeScope
                    + "（仅允许 READ_ONLY / DML_WRITE / DDL_ADMIN / EMERGENCY_DBA）");
        }

        Integer rawDuration = parseInt(input.get("durationMinutes"));
        int durationMinutes = rawDuration != null ? rawDuration : DEFAULT_DURATION_MINUTES;
        if (durationMinutes < MIN_DURATION_MINUTES || durationMinutes > MAX_DURATION_MINUTES) {
            throw new BusinessException("A0400", "JIT 临时授权时长必须在 "
                    + MIN_DURATION_MINUTES + " 至 " + MAX_DURATION_MINUTES + " 分钟之间");
        }

        String reason = str(input.get("reason"));
        if (reason.isEmpty()) {
            throw new BusinessException("A0400", "请填写临时授权申请理由（用于合规审计留痕）");
        }
        if (reason.length() > 512) {
            reason = reason.substring(0, 512);
        }

        String tableScope = str(input.get("tableScope"));
        if (tableScope.isEmpty()) {
            tableScope = "*";
        }

        Instant now = clock.instant();
        String tenantId = resolveTenant(user);
        String grantCode = "JIT-" + LocalDate.ofInstant(now, ZoneOffset.UTC).format(CODE_DAY_FMT)
                + "-" + randomHex(4).toUpperCase(Locale.ROOT);

        List<Map<String, Object>> initTranscript = new ArrayList<>();
        initTranscript.add(buildAuditEvent(1, now, "-- [JIT_REQUESTED] " + user.getUsername()
                + " 申请 " + privilegeScope + " (" + durationMinutes + "m)", "REQUESTED", 0L));

        JitEphemeralGrant grant = JitEphemeralGrant.builder()
                .tenantId(tenantId)
                .grantCode(grantCode)
                .username(user.getUsername())
                .instanceId(instance.getId())
                .dbName(dbName)
                .privilegeScope(privilegeScope)
                .tableScope(tableScope)
                .durationMinutes(durationMinutes)
                .reason(reason)
                .status("PENDING")
                .sessionTranscriptJson(toJsonQuietly(initTranscript, "[]"))
                .createdAt(Date.from(now))
                .build();

        jitGrantMapper.insert(grant);
        return toGrantView(grant, instance);
    }

    public Map<String, Object> approveJitGrant(SysUser approver, Long id, String comment) {
        requireUser(approver);
        requireJitApproverRole(approver);
        JitEphemeralGrant grant = requireGrantForTenant(id, resolveTenant(approver));

        if (!"PENDING".equalsIgnoreCase(grant.getStatus())) {
            throw new BusinessException("A0400", "仅待审批（PENDING）状态的临时授权允许批准，当前状态：" + grant.getStatus());
        }

        int boundedMinutes = grant.getDurationMinutes() != null
                ? Math.max(MIN_DURATION_MINUTES, Math.min(grant.getDurationMinutes(), MAX_DURATION_MINUTES))
                : DEFAULT_DURATION_MINUTES;

        Instant now = clock.instant();
        Instant expiresAt = now.plusSeconds(boundedMinutes * 60L);

        String oneTimeToken = "pjit_" + randomHex(20);
        String tokenPrefix = oneTimeToken.substring(0, Math.min(13, oneTimeToken.length())) + "...";
        String tokenHash = sha256Hex(oneTimeToken);

        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
        String note = (comment != null && !comment.isBlank()) ? ("；备注：" + comment.trim()) : "";
        events.add(buildAuditEvent(events.size() + 1, now,
                "-- [JIT_APPROVED] 审批人 " + approver.getUsername() + " 激活临时授权至 " + expiresAt + note,
                "APPROVED", 0L));

        grant.setStatus("ACTIVE");
        grant.setApprovedBy(approver.getUsername());
        grant.setEphemeralTokenHash(tokenHash);
        grant.setActivatedAt(Date.from(now));
        grant.setExpiresAt(Date.from(expiresAt));
        grant.setSessionTranscriptJson(toJsonQuietly(trimTranscript(events), "[]"));

        jitGrantMapper.updateById(grant);

        DbInstance inst = dbInstanceMapper != null ? dbInstanceMapper.selectById(grant.getInstanceId()) : null;
        Map<String, Object> view = toGrantView(grant, inst);
        // 一次性明文令牌仅在批准瞬间返回一次，后续任何接口均不可再次读取明文
        view.put("ephemeralToken", oneTimeToken);
        view.put("ephemeralTokenPrefix", tokenPrefix);
        view.put("approvalComment", comment != null ? comment.trim() : "");
        return view;
    }

    public Map<String, Object> rejectJitGrant(SysUser approver, Long id, String comment) {
        requireUser(approver);
        requireJitApproverRole(approver);
        JitEphemeralGrant grant = requireGrantForTenant(id, resolveTenant(approver));

        if (!"PENDING".equalsIgnoreCase(grant.getStatus())) {
            throw new BusinessException("A0400", "仅待审批（PENDING）状态的临时授权允许驳回，当前状态：" + grant.getStatus());
        }

        Instant now = clock.instant();
        String rejectReason = (comment != null && !comment.isBlank()) ? comment.trim() : "审批人驳回临时授权申请";
        if (rejectReason.length() > 255) {
            rejectReason = rejectReason.substring(0, 255);
        }

        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
        events.add(buildAuditEvent(events.size() + 1, now,
                "-- [JIT_REJECTED] 审批人 " + approver.getUsername() + " 驳回：" + rejectReason,
                "REJECTED", 0L));

        grant.setStatus("REJECTED");
        grant.setApprovedBy(approver.getUsername());
        grant.setRevokedAt(Date.from(now));
        grant.setRevokeReason(rejectReason);
        grant.setEphemeralTokenHash(null);
        grant.setSessionTranscriptJson(toJsonQuietly(trimTranscript(events), "[]"));

        jitGrantMapper.updateById(grant);

        DbInstance inst = dbInstanceMapper != null ? dbInstanceMapper.selectById(grant.getInstanceId()) : null;
        return toGrantView(grant, inst);
    }

    public Map<String, Object> revokeJitGrantNow(SysUser operator, Long id, String reason) {
        requireUser(operator);
        JitEphemeralGrant grant = requireGrantForTenant(id, resolveTenant(operator));

        boolean canRevoke = privilegeGuard.hasAnyRole(
                operator, "ADMIN", "SUPER_ADMIN", "DBA", "APPROVER", "SECURITY_ADMIN")
                || Objects.equals(operator.getUsername(), grant.getUsername());
        if (!canRevoke) {
            throw new BusinessException("A0301", "权限不足：仅管理员、DBA、审批人或授权本人可立即熔断吊销该临时授权");
        }
        if (!"ACTIVE".equalsIgnoreCase(grant.getStatus()) && !"PENDING".equalsIgnoreCase(grant.getStatus())) {
            throw new BusinessException("A0400", "该临时授权当前状态为 " + grant.getStatus() + "，无需重复吊销");
        }

        Instant now = clock.instant();
        String revokeReason = (reason != null && !reason.isBlank()) ? reason.trim() : "管理员触发立即熔断吊销";
        if (revokeReason.length() > 255) {
            revokeReason = revokeReason.substring(0, 255);
        }

        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
        events.add(buildAuditEvent(events.size() + 1, now,
                "-- [JIT_REVOKED] 操作人 " + operator.getUsername() + " 立即熔断吊销：" + revokeReason,
                "REVOKED", 0L));

        grant.setStatus("REVOKED");
        grant.setRevokedAt(Date.from(now));
        grant.setRevokeReason(revokeReason);
        // 立即销毁令牌哈希，防止原临时凭据继续通过校验
        grant.setEphemeralTokenHash(null);
        grant.setSessionTranscriptJson(toJsonQuietly(trimTranscript(events), "[]"));

        jitGrantMapper.updateById(grant);

        DbInstance inst = dbInstanceMapper != null ? dbInstanceMapper.selectById(grant.getInstanceId()) : null;
        Map<String, Object> view = toGrantView(grant, inst);
        view.put("revokedImmediately", true);
        return view;
    }

    public Map<String, Object> appendJitSessionTranscript(Long id, String sql, String status, long durationMs) {
        if (id == null) {
            throw new BusinessException("A0400", "临时授权 ID 不能为空");
        }
        JitEphemeralGrant grant = jitGrantMapper.selectById(id);
        if (grant == null) {
            throw new BusinessException("A0404", "JIT 临时授权记录不存在");
        }

        Instant now = clock.instant();
        if (!"ACTIVE".equalsIgnoreCase(grant.getStatus())) {
            throw new BusinessException("A0403", "临时授权当前未处于激活状态（" + grant.getStatus() + "），禁止继续会话操作");
        }
        if (grant.getExpiresAt() != null && !now.isBefore(grant.getExpiresAt().toInstant())) {
            throw new BusinessException("A0403", "临时授权租约已到期，禁止继续会话操作");
        }

        String normalizedSql = sql != null ? sql.trim() : "";
        if (normalizedSql.isEmpty()) {
            throw new BusinessException("A0400", "会话回放记录的 SQL 文本不能为空");
        }
        String normalizedStatus = (status != null && !status.isBlank())
                ? status.trim().toUpperCase(Locale.ROOT)
                : "SUCCESS";
        long safeDurationMs = Math.max(0L, durationMs);

        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
        int nextSeq = events.size() + 1;
        Map<String, Object> entry = buildAuditEvent(nextSeq, now, normalizedSql, normalizedStatus, safeDurationMs);
        events.add(entry);
        List<Map<String, Object>> bounded = trimTranscript(events);

        grant.setSessionTranscriptJson(toJsonQuietly(bounded, "[]"));
        jitGrantMapper.updateById(grant);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("grantId", grant.getId());
        out.put("grantCode", grant.getGrantCode());
        out.put("event", entry);
        out.put("totalEvents", bounded.size());
        return out;
    }

    public Map<String, Object> getJitPlaybackTranscript(SysUser user, Long id) {
        requireUser(user);
        JitEphemeralGrant grant = requireGrantForTenant(id, resolveTenant(user));

        boolean canView = privilegeGuard.hasAnyRole(
                user, "ADMIN", "SUPER_ADMIN", "DBA", "APPROVER", "AUDITOR", "SECURITY_ADMIN")
                || Objects.equals(user.getUsername(), grant.getUsername());
        if (!canView) {
            throw new BusinessException("A0301", "权限不足：仅管理员、审计员或授权本人可查阅会话回放记录");
        }

        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
        int sqlStatements = 0;
        int succeeded = 0;
        int failed = 0;
        long totalDurationMs = 0L;
        for (Map<String, Object> ev : events) {
            String evSql = str(ev.get("sql"));
            String evStatus = str(ev.get("status")).toUpperCase(Locale.ROOT);
            if (!evSql.startsWith("-- [JIT_")) {
                sqlStatements++;
                if ("SUCCESS".equals(evStatus) || "OK".equals(evStatus)) {
                    succeeded++;
                } else if ("FAILED".equals(evStatus) || "ERROR".equals(evStatus) || "BLOCKED".equals(evStatus)) {
                    failed++;
                }
            }
            Object dur = ev.get("durationMs");
            if (dur instanceof Number n) {
                totalDurationMs += Math.max(0L, n.longValue());
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalEvents", events.size());
        stats.put("totalStatements", sqlStatements);
        stats.put("succeededStatements", succeeded);
        stats.put("failedStatements", failed);
        stats.put("totalDurationMs", totalDurationMs);

        DbInstance inst = dbInstanceMapper != null ? dbInstanceMapper.selectById(grant.getInstanceId()) : null;
        Map<String, Object> out = toGrantView(grant, inst);
        out.put("grantId", grant.getId());
        out.put("events", events);
        out.put("stats", stats);
        return out;
    }

    /**
     * 校验一次性临时授权令牌在当前时刻是否依然有效（常数时间摘要比对 + 状态与租期校验）。
     */
    public boolean verifyActiveEphemeralToken(Long grantId, String rawToken) {
        if (grantId == null || rawToken == null || rawToken.isBlank()) {
            return false;
        }
        JitEphemeralGrant grant = jitGrantMapper.selectById(grantId);
        if (grant == null || !"ACTIVE".equalsIgnoreCase(grant.getStatus())) {
            return false;
        }
        if (grant.getEphemeralTokenHash() == null || grant.getEphemeralTokenHash().isBlank()) {
            return false;
        }
        if (grant.getExpiresAt() != null && !clock.instant().isBefore(grant.getExpiresAt().toInstant())) {
            return false;
        }
        String candidateHash = sha256Hex(rawToken.trim());
        return MessageDigest.isEqual(
                grant.getEphemeralTokenHash().getBytes(StandardCharsets.UTF_8),
                candidateHash.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 多副本高可用集群分布式锁守卫的定时过期回收任务：每 30 秒扫描并吊销已超时活跃 JIT 授权。
     */
    @Scheduled(fixedDelay = 30000)
    public void expireOverdueJitGrants() {
        expireOverdueJitGrantsWithCount();
    }

    public int expireOverdueJitGrantsWithCount() {
        if (haClusterCoordinatorService == null) {
            return doExpireOverdueJitGrants();
        }
        return haClusterCoordinatorService.tryCallWithClusterLock(
                EXPIRY_CLUSTER_LOCK_KEY,
                Duration.ofSeconds(25),
                this::doExpireOverdueJitGrants
        ).orElse(0);
    }

    private int doExpireOverdueJitGrants() {
        Instant now = clock.instant();
        Date nowDate = Date.from(now);
        List<JitEphemeralGrant> overdue = safeList(jitGrantMapper.selectList(
                new QueryWrapper<JitEphemeralGrant>()
                        .eq("status", "ACTIVE")
                        .le("expires_at", nowDate)
                        .orderByAsc("expires_at")
                        .last("LIMIT 200")));
        if (overdue.isEmpty()) {
            return 0;
        }
        int expiredCount = 0;
        for (JitEphemeralGrant grant : overdue) {
            if (grant == null) continue;
            List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());
            events.add(buildAuditEvent(events.size() + 1, now,
                    "-- [JIT_EXPIRED] 授权租约到期，系统自动回收临时凭据", "EXPIRED", 0L));
            grant.setStatus("EXPIRED");
            grant.setRevokedAt(nowDate);
            grant.setRevokeReason("授权租约到期自动回收");
            grant.setEphemeralTokenHash(null);
            grant.setSessionTranscriptJson(toJsonQuietly(trimTranscript(events), "[]"));
            jitGrantMapper.updateById(grant);
            expiredCount++;
        }
        if (expiredCount > 0) {
            log.info("[JIT] Auto-expired {} overdue ephemeral database grant(s)", expiredCount);
        }
        return expiredCount;
    }

    // =========================================================================
    // 2. 企业全局变更日历与封网冲突热力图
    // =========================================================================

    public Map<String, Object> getChangeCalendarAndHeatmap(SysUser user, String startDate, String endDate, Long instanceId) {
        requireUser(user);
        String tenantId = resolveTenant(user);

        DbInstance scopedInstance = null;
        if (instanceId != null) {
            scopedInstance = dbInstanceService.requireInstanceAccess(instanceId, user);
        }

        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        LocalDate start = parseDateOrDefault(startDate, today);
        LocalDate end = parseDateOrDefault(endDate, start.plusDays(6));
        if (end.isBefore(start)) {
            throw new BusinessException("A0400", "结束日期不能早于开始日期");
        }
        if (start.plusDays(MAX_CALENDAR_RANGE_DAYS - 1L).isBefore(end)) {
            end = start.plusDays(MAX_CALENDAR_RANGE_DAYS - 1L);
        }

        Map<Long, DbInstance> instanceMap = loadInstanceMap(tenantId);
        if (scopedInstance != null) {
            instanceMap.put(scopedInstance.getId(), scopedInstance);
        }

        List<CalendarEvent> allEvents = new ArrayList<>();
        int ticketEvents = collectTicketEvents(tenantId, start, end, instanceId, instanceMap, allEvents);
        int shardEvents = collectShardRolloutEvents(tenantId, start, end, instanceId, instanceMap, allEvents);
        int archiveEvents = collectArchiveEvents(tenantId, start, end, instanceId, instanceMap, allEvents);

        List<TimeWindowPolicy> freezePolicies = loadChangeTimeWindowPolicies(tenantId);
        List<Map<String, Object>> freezeWindows = summarizeFreezeWindows(freezePolicies, start, end);

        // 构建 Date x Hour 热力图网格
        Map<String, List<CalendarEvent>> slotEventsMap = new LinkedHashMap<>();
        for (CalendarEvent ev : allEvents) {
            String key = slotKey(ev.date, ev.hour);
            slotEventsMap.computeIfAbsent(key, k -> new ArrayList<>()).add(ev);
        }

        List<Map<String, Object>> conflicts = new ArrayList<>();
        int sameTableCollisions = 0;
        int freezeWindowOverlaps = 0;
        int conflictSeq = 1;

        // 1) 检测同实例同表碰撞 & 同实例高并发碰撞
        for (Map.Entry<String, List<CalendarEvent>> entry : slotEventsMap.entrySet()) {
            List<CalendarEvent> slotEvs = entry.getValue();
            if (slotEvs.size() < 2) continue;

            Map<Long, List<CalendarEvent>> byInstance = new LinkedHashMap<>();
            for (CalendarEvent ev : slotEvs) {
                if (ev.instanceId != null) {
                    byInstance.computeIfAbsent(ev.instanceId, k -> new ArrayList<>()).add(ev);
                }
            }
            for (Map.Entry<Long, List<CalendarEvent>> instEntry : byInstance.entrySet()) {
                Long instId = instEntry.getKey();
                List<CalendarEvent> instSlotEvents = instEntry.getValue();
                if (instSlotEvents.size() < 2) continue;

                Map<String, List<CalendarEvent>> byTable = new LinkedHashMap<>();
                for (CalendarEvent ev : instSlotEvents) {
                    if (ev.tables != null && !ev.tables.isEmpty()) {
                        for (String tbl : ev.tables) {
                            byTable.computeIfAbsent(tbl, k -> new ArrayList<>()).add(ev);
                        }
                    }
                }

                boolean foundSameTable = false;
                for (Map.Entry<String, List<CalendarEvent>> tblEntry : byTable.entrySet()) {
                    if (tblEntry.getValue().size() >= 2) {
                        foundSameTable = true;
                        sameTableCollisions++;
                        CalendarEvent first = tblEntry.getValue().get(0);
                        Map<String, Object> c = new LinkedHashMap<>();
                        c.put("conflictId", "CONF-" + (conflictSeq++));
                        c.put("conflictType", "SAME_TABLE_COLLISION");
                        c.put("severity", "PROD".equalsIgnoreCase(first.env) ? "CRITICAL" : "HIGH");
                        c.put("instanceId", instId);
                        c.put("instanceName", first.instanceName);
                        c.put("tableName", tblEntry.getKey());
                        c.put("date", first.date.format(DATE_FMT));
                        c.put("hour", first.hour);
                        c.put("slotKey", entry.getKey());
                        c.put("involvedEventIds", tblEntry.getValue().stream().map(e -> e.eventId).toList());
                        c.put("involvedEvents", tblEntry.getValue().stream().map(CalendarEvent::toMap).toList());
                        c.put("description", "实例【" + first.instanceName + "】表 `" + tblEntry.getKey()
                                + "` 在 " + entry.getKey() + " 存在 " + tblEntry.getValue().size()
                                + " 项并发变更/归档任务，存在元数据锁等待与写冲突风险");
                        c.put("recommendation", "建议将其中至少 1 项变更错峰移至下方推荐的低风险维护窗口");
                        conflicts.add(c);
                    }
                }

                if (!foundSameTable) {
                    CalendarEvent first = instSlotEvents.get(0);
                    Map<String, Object> c = new LinkedHashMap<>();
                    c.put("conflictId", "CONF-" + (conflictSeq++));
                    c.put("conflictType", "SAME_INSTANCE_CONCURRENCY");
                    c.put("severity", "MEDIUM");
                    c.put("instanceId", instId);
                    c.put("instanceName", first.instanceName);
                    c.put("date", first.date.format(DATE_FMT));
                    c.put("hour", first.hour);
                    c.put("slotKey", entry.getKey());
                    c.put("involvedEventIds", instSlotEvents.stream().map(e -> e.eventId).toList());
                    c.put("involvedEvents", instSlotEvents.stream().map(CalendarEvent::toMap).toList());
                    c.put("description", "实例【" + first.instanceName + "】在 " + entry.getKey()
                            + " 安排了 " + instSlotEvents.size() + " 项并发任务，可能抬升 I/O 与主从延迟");
                    c.put("recommendation", "建议错峰调度或开启灰度限速批处理");
                    conflicts.add(c);
                }
            }
        }

        // 2) 检测与封网时间窗口的重叠冲突
        for (CalendarEvent ev : allEvents) {
            DbInstance targetInst = resolveInstanceForPolicy(ev.instanceId, ev.env, instanceMap);
            LocalDateTime slotDt = LocalDateTime.of(ev.date, LocalTime.of(ev.hour, 0));
            TimeWindowService.WindowCheckResult check = TimeWindowService.evaluatePolicies(
                    freezePolicies, targetInst, "CHANGE", slotDt);
            if (!check.isAllowed()) {
                freezeWindowOverlaps++;
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("conflictId", "CONF-" + (conflictSeq++));
                c.put("conflictType", "FREEZE_WINDOW_OVERLAP");
                c.put("severity", "CRITICAL");
                c.put("instanceId", ev.instanceId);
                c.put("instanceName", ev.instanceName);
                c.put("policyName", check.getBlockingPolicyName());
                c.put("date", ev.date.format(DATE_FMT));
                c.put("hour", ev.hour);
                c.put("slotKey", slotKey(ev.date, ev.hour));
                c.put("involvedEventIds", List.of(ev.eventId));
                c.put("involvedEvents", List.of(ev.toMap()));
                c.put("description", "变更任务【" + ev.title + "】落入封网/禁变策略「"
                        + check.getBlockingPolicyName() + "」保护时段：" + check.getReason());
                c.put("recommendation", "请改期至允许变更窗口执行，或按流程发起应急破窗审批");
                conflicts.add(c);
            }
        }

        // 映射每个 slot 的冲突计数
        Map<String, Integer> slotConflictCounts = new HashMap<>();
        for (Map<String, Object> c : conflicts) {
            String sk = str(c.get("slotKey"));
            slotConflictCounts.merge(sk, 1, Integer::sum);
        }

        // 构建热力图槽位与按日汇总
        DbInstance defaultPolicyInst = scopedInstance != null
                ? scopedInstance
                : resolveDefaultPolicyInstance(instanceMap);
        List<Map<String, Object>> heatmapSlots = new ArrayList<>();
        List<Map<String, Object>> dailySummary = new ArrayList<>();
        int frozenSlots = 0;

        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            int dayEvents = 0;
            int dayConflicts = 0;
            int dayFrozenHours = 0;
            int dayMaxRisk = 0;
            for (int hour = 0; hour < 24; hour++) {
                String sk = slotKey(d, hour);
                List<CalendarEvent> slotEvs = slotEventsMap.getOrDefault(sk, Collections.emptyList());
                int confCount = slotConflictCounts.getOrDefault(sk, 0);

                LocalDateTime slotDt = LocalDateTime.of(d, LocalTime.of(hour, 0));
                TimeWindowService.WindowCheckResult check = TimeWindowService.evaluatePolicies(
                        freezePolicies, defaultPolicyInst, "CHANGE", slotDt);
                boolean frozen = !check.isAllowed();
                if (frozen) {
                    frozenSlots++;
                    dayFrozenHours++;
                }

                int riskScore = Math.min(100,
                        slotEvs.size() * 20
                                + confCount * 40
                                + (frozen ? (slotEvs.isEmpty() ? 35 : 55) : 0));
                String riskLevel = toRiskLevel(riskScore, confCount > 0, frozen && !slotEvs.isEmpty());

                dayEvents += slotEvs.size();
                dayConflicts += confCount;
                dayMaxRisk = Math.max(dayMaxRisk, riskScore);

                Map<String, Object> slot = new LinkedHashMap<>();
                slot.put("date", d.format(DATE_FMT));
                slot.put("hour", hour);
                slot.put("slotKey", sk);
                slot.put("eventCount", slotEvs.size());
                slot.put("collisionCount", confCount);
                slot.put("frozen", frozen);
                if (frozen && check.getBlockingPolicyName() != null) {
                    slot.put("freezePolicyName", check.getBlockingPolicyName());
                    slot.put("freezeReason", check.getReason());
                }
                slot.put("riskScore", riskScore);
                slot.put("riskLevel", riskLevel);
                slot.put("eventIds", slotEvs.stream().map(e -> e.eventId).toList());
                heatmapSlots.add(slot);
            }

            Map<String, Object> dayRow = new LinkedHashMap<>();
            dayRow.put("date", d.format(DATE_FMT));
            dayRow.put("totalEvents", dayEvents);
            dayRow.put("conflictCount", dayConflicts);
            dayRow.put("frozenHours", dayFrozenHours);
            dayRow.put("maxRiskScore", dayMaxRisk);
            dayRow.put("maxRiskLevel", toRiskLevel(dayMaxRisk, dayConflicts > 0, false));
            dailySummary.add(dayRow);
        }

        // 计算 Top 3 推荐低风险执行窗口
        List<Map<String, Object>> recommendedWindows = computeTopRecommendedWindows(
                start, end, heatmapSlots, slotEventsMap);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalEvents", allEvents.size());
        summary.put("ticketEvents", ticketEvents);
        summary.put("shardEvents", shardEvents);
        summary.put("archiveEvents", archiveEvents);
        summary.put("totalConflicts", conflicts.size());
        summary.put("sameTableCollisions", sameTableCollisions);
        summary.put("freezeWindowOverlaps", freezeWindowOverlaps);
        summary.put("frozenSlots", frozenSlots);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("startDate", start.format(DATE_FMT));
        response.put("endDate", end.format(DATE_FMT));
        response.put("instanceId", instanceId);
        response.put("summary", summary);
        response.put("events", allEvents.stream().map(CalendarEvent::toMap).toList());
        response.put("freezeWindows", freezeWindows);
        response.put("conflicts", conflicts);
        response.put("heatmapSlots", heatmapSlots);
        response.put("dailySummary", dailySummary);
        response.put("recommendedWindows", recommendedWindows);
        return response;
    }

    private int collectTicketEvents(String tenantId, LocalDate start, LocalDate end, Long instanceId,
                                    Map<Long, DbInstance> instanceMap, List<CalendarEvent> out) {
        if (sqlTicketMapper == null) return 0;
        QueryWrapper<SqlTicket> qw = new QueryWrapper<SqlTicket>()
                .eq("tenant_id", tenantId)
                .in("status", "SCHEDULED", "WAITING_EXECUTION", "APPROVED", "EXECUTING", "AUDITING");
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        qw.orderByDesc("id").last("LIMIT 300");
        List<SqlTicket> tickets = safeList(sqlTicketMapper.selectList(qw));
        if (tickets.isEmpty()) return 0;

        Map<Long, SqlTicketDetail> detailMap = new HashMap<>();
        if (sqlTicketDetailMapper != null) {
            List<Long> ticketIds = tickets.stream().map(SqlTicket::getId).filter(Objects::nonNull).toList();
            if (!ticketIds.isEmpty()) {
                List<SqlTicketDetail> details = safeList(sqlTicketDetailMapper.selectList(
                        new QueryWrapper<SqlTicketDetail>().in("ticket_id", ticketIds)));
                for (SqlTicketDetail d : details) {
                    if (d != null && d.getTicketId() != null) {
                        detailMap.put(d.getTicketId(), d);
                    }
                }
            }
        }

        int count = 0;
        for (SqlTicket t : tickets) {
            if (t == null) continue;
            LocalDateTime dt = parseScheduledDateTime(t.getExecutionWindow());
            if (dt == null) {
                dt = parseScheduledDateTime(t.getCreateTime());
            }
            if (dt == null) continue;
            LocalDate d = dt.toLocalDate();
            if (d.isBefore(start) || d.isAfter(end)) continue;

            DbInstance inst = instanceMap.get(t.getInstanceId());
            SqlTicketDetail detail = detailMap.get(t.getId());
            Set<String> tables = detail != null
                    ? extractTableNamesFromSql(detail.getSqlText(), inst != null ? inst.getDbType() : "mysql")
                    : Collections.emptySet();

            String title = (t.getBusinessKey() != null && !t.getBusinessKey().isBlank())
                    ? ("工单 " + t.getBusinessKey())
                    : ("SQL 变更工单 #" + t.getId());
            if (t.getReason() != null && !t.getReason().isBlank()) {
                String shortReason = t.getReason().trim();
                if (shortReason.length() > 36) shortReason = shortReason.substring(0, 36) + "...";
                title = title + " · " + shortReason;
            }

            out.add(new CalendarEvent(
                    "ticket-" + t.getId(),
                    "SQL_TICKET",
                    t.getId(),
                    title,
                    t.getInstanceId(),
                    inst != null && inst.getName() != null ? inst.getName() : ("实例 #" + t.getInstanceId()),
                    inst != null && inst.getEnv() != null ? inst.getEnv() : "PROD",
                    t.getDbName() != null ? t.getDbName() : (inst != null ? inst.getDatabaseName() : ""),
                    new ArrayList<>(tables),
                    t.getStatus(),
                    t.getRiskLevel() != null ? t.getRiskLevel() : "MEDIUM",
                    d,
                    dt.getHour(),
                    dt.format(DATE_TIME_MIN_FMT),
                    t.getApplicantName() != null ? t.getApplicantName() : ""
            ));
            count++;
        }
        return count;
    }

    private int collectShardRolloutEvents(String tenantId, LocalDate start, LocalDate end, Long instanceId,
                                          Map<Long, DbInstance> instanceMap, List<CalendarEvent> out) {
        if (logicalShardGroupMapper == null) return 0;
        List<LogicalShardGroup> groups = safeList(logicalShardGroupMapper.selectList(
                new QueryWrapper<LogicalShardGroup>()
                        .eq("tenant_id", tenantId)
                        .eq("enabled", 1)
                        .orderByDesc("id")
                        .last("LIMIT 100")));
        int count = 0;
        for (LogicalShardGroup group : groups) {
            if (group == null) continue;
            List<Long> targetInstIds = extractShardInstanceIds(group.getShardTopologyJson());
            if (instanceId != null && !targetInstIds.isEmpty() && !targetInstIds.contains(instanceId)) {
                continue;
            }
            Long primaryInstId = instanceId != null ? instanceId
                    : (!targetInstIds.isEmpty() ? targetInstIds.get(0) : null);
            LocalDateTime dt = resolveShardEventTime(group);
            if (dt == null) continue;
            LocalDate d = dt.toLocalDate();
            if (d.isBefore(start) || d.isAfter(end)) continue;

            DbInstance inst = primaryInstId != null ? instanceMap.get(primaryInstId) : null;
            List<String> tables = new ArrayList<>();
            if (group.getLogicalTablePattern() != null && !group.getLogicalTablePattern().isBlank()) {
                tables.add(normalizeTableName(group.getLogicalTablePattern()));
            }
            out.add(new CalendarEvent(
                    "shard-" + group.getId(),
                    "SHARD_ROLLOUT",
                    group.getId(),
                    "分片波次发布 · " + (group.getTitle() != null ? group.getTitle() : group.getGroupCode()),
                    primaryInstId,
                    inst != null && inst.getName() != null ? inst.getName() : ("分片组 " + group.getGroupCode()),
                    inst != null && inst.getEnv() != null ? inst.getEnv() : "PROD",
                    inst != null && inst.getDatabaseName() != null ? inst.getDatabaseName() : "",
                    tables,
                    group.getLastRolloutStatus() != null ? group.getLastRolloutStatus() : "SCHEDULED",
                    "HIGH",
                    d,
                    dt.getHour(),
                    dt.format(DATE_TIME_MIN_FMT),
                    group.getGroupCode() != null ? group.getGroupCode() : ""
            ));
            count++;
        }
        return count;
    }

    private int collectArchiveEvents(String tenantId, LocalDate start, LocalDate end, Long instanceId,
                                     Map<Long, DbInstance> instanceMap, List<CalendarEvent> out) {
        int count = 0;
        if (dataArchivePolicyMapper != null) {
            QueryWrapper<DataArchivePolicy> qw = new QueryWrapper<DataArchivePolicy>()
                    .eq("tenant_id", tenantId)
                    .eq("enabled", true);
            if (instanceId != null) {
                qw.eq("source_instance_id", instanceId);
            }
            List<DataArchivePolicy> policies = safeList(dataArchivePolicyMapper.selectList(qw));
            for (DataArchivePolicy policy : policies) {
                if (policy == null) continue;
                List<LocalDateTime> slots = projectCronOccurrences(policy.getScheduleCron(), start, end);
                DbInstance inst = instanceMap.get(policy.getSourceInstanceId());
                String tableName = normalizeTableName(policy.getSourceTableName());
                for (LocalDateTime dt : slots) {
                    out.add(new CalendarEvent(
                            "archive-policy-" + policy.getId() + "-" + dt.toLocalDate() + "H" + dt.getHour(),
                            "DATA_ARCHIVING",
                            policy.getId(),
                            "数据归档任务 · " + (policy.getPolicyName() != null ? policy.getPolicyName() : tableName),
                            policy.getSourceInstanceId(),
                            inst != null && inst.getName() != null ? inst.getName() : ("实例 #" + policy.getSourceInstanceId()),
                            inst != null && inst.getEnv() != null ? inst.getEnv() : "PROD",
                            policy.getSourceDbName() != null ? policy.getSourceDbName() : "",
                            tableName.isEmpty() ? Collections.emptyList() : List.of(tableName),
                            policy.getLastStatus() != null ? policy.getLastStatus() : "SCHEDULED",
                            Boolean.TRUE.equals(policy.getPurgeSource()) ? "HIGH" : "MEDIUM",
                            dt.toLocalDate(),
                            dt.getHour(),
                            dt.format(DATE_TIME_MIN_FMT),
                            policy.getCreatedBy() != null ? policy.getCreatedBy() : ""
                    ));
                    count++;
                }
            }
        }
        if (dataArchiveJobLogMapper != null) {
            List<DataArchiveJobLog> logs = safeList(dataArchiveJobLogMapper.selectList(
                    new QueryWrapper<DataArchiveJobLog>()
                            .eq("tenant_id", tenantId)
                            .in("status", "RUNNING", "PENDING", "SCHEDULED")
                            .orderByDesc("started_at")
                            .last("LIMIT 50")));
            for (DataArchiveJobLog job : logs) {
                if (job == null || job.getStartedAt() == null) continue;
                LocalDateTime dt = LocalDateTime.ofInstant(job.getStartedAt().toInstant(), ZoneOffset.UTC);
                if (dt.toLocalDate().isBefore(start) || dt.toLocalDate().isAfter(end)) continue;
                out.add(new CalendarEvent(
                        "archive-job-" + job.getId(),
                        "DATA_ARCHIVING",
                        job.getId(),
                        "归档作业执行中 · " + (job.getPolicyName() != null ? job.getPolicyName() : ("#" + job.getId())),
                        instanceId,
                        "归档作业",
                        "PROD",
                        "",
                        Collections.emptyList(),
                        job.getStatus(),
                        "MEDIUM",
                        dt.toLocalDate(),
                        dt.getHour(),
                        dt.format(DATE_TIME_MIN_FMT),
                        job.getTriggeredBy() != null ? job.getTriggeredBy() : ""
                ));
                count++;
            }
        }
        return count;
    }

    private List<Map<String, Object>> computeTopRecommendedWindows(LocalDate start,
                                                                   LocalDate end,
                                                                   List<Map<String, Object>> heatmapSlots,
                                                                   Map<String, List<CalendarEvent>> slotEventsMap) {
        LocalDateTime nowHour = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
                .withMinute(0).withSecond(0).withNano(0);
        List<Map<String, Object>> candidates = new ArrayList<>();
        List<Map<String, Object>> futureCandidates = new ArrayList<>();

        for (Map<String, Object> slot : heatmapSlots) {
            if (Boolean.TRUE.equals(slot.get("frozen"))) continue;
            LocalDate d = LocalDate.parse(String.valueOf(slot.get("date")));
            int h = ((Number) slot.get("hour")).intValue();
            int evCount = ((Number) slot.get("eventCount")).intValue();
            int confCount = ((Number) slot.get("collisionCount")).intValue();

            int hourPenalty;
            String windowHint;
            if (h >= 2 && h <= 5) {
                hourPenalty = 0;
                windowHint = "凌晨低峰黄金维护时段";
            } else if (h <= 1 || h >= 22) {
                hourPenalty = 5;
                windowHint = "夜间业务低峰窗口";
            } else if (h <= 8) {
                hourPenalty = 12;
                windowHint = "早间平峰窗口";
            } else {
                hourPenalty = 25;
                windowHint = "日间常规业务窗口";
            }

            int adjacentEvents = 0;
            if (h > 0) adjacentEvents += slotEventsMap.getOrDefault(slotKey(d, h - 1), Collections.emptyList()).size();
            if (h < 23) adjacentEvents += slotEventsMap.getOrDefault(slotKey(d, h + 1), Collections.emptyList()).size();

            int recScore = evCount * 25 + confCount * 60 + hourPenalty + adjacentEvents * 8;
            String endHourStr = String.format("%02d:00", (h + 1) % 24);
            String label = d.format(DATE_FMT) + " " + String.format("%02d:00", h) + " ~ " + endHourStr;

            Map<String, Object> cand = new LinkedHashMap<>();
            cand.put("date", d.format(DATE_FMT));
            cand.put("hour", h);
            cand.put("slotKey", slot.get("slotKey"));
            cand.put("windowLabel", label);
            cand.put("riskScore", recScore);
            cand.put("riskLevel", recScore <= 15 ? "LOW" : (recScore <= 40 ? "MEDIUM" : "HIGH"));
            cand.put("scheduledEvents", evCount);
            cand.put("reason", evCount == 0 && confCount == 0
                    ? (windowHint + "，无封网限制且无同窗并发冲突")
                    : (windowHint + "，当前仅有 " + evCount + " 项轻载任务"));

            candidates.add(cand);
            if (!LocalDateTime.of(d, LocalTime.of(h, 0)).isBefore(nowHour)) {
                futureCandidates.add(cand);
            }
        }

        List<Map<String, Object>> pool = futureCandidates.size() >= 3 ? futureCandidates : candidates;
        pool.sort(Comparator
                .comparingInt((Map<String, Object> m) -> ((Number) m.get("riskScore")).intValue())
                .thenComparingInt(m -> ((Number) m.get("scheduledEvents")).intValue())
                .thenComparing(m -> String.valueOf(m.get("date")))
                .thenComparingInt(m -> ((Number) m.get("hour")).intValue()));

        List<Map<String, Object>> top3 = new ArrayList<>();
        Set<String> pickedDates = new HashSet<>();
        // 优先分散到不同日期，不足 3 个再补同日次优时段
        for (Map<String, Object> c : pool) {
            if (top3.size() >= 3) break;
            if (pickedDates.add(String.valueOf(c.get("date")))) {
                Map<String, Object> item = new LinkedHashMap<>(c);
                item.put("rank", top3.size() + 1);
                top3.add(item);
            }
        }
        for (Map<String, Object> c : pool) {
            if (top3.size() >= 3) break;
            boolean already = top3.stream().anyMatch(x -> Objects.equals(x.get("slotKey"), c.get("slotKey")));
            if (!already) {
                Map<String, Object> item = new LinkedHashMap<>(c);
                item.put("rank", top3.size() + 1);
                top3.add(item);
            }
        }
        return top3;
    }

    // =========================================================================
    // 辅助工具方法
    // =========================================================================

    private List<TimeWindowPolicy> loadChangeTimeWindowPolicies(String tenantId) {
        if (timeWindowPolicyMapper == null) return Collections.emptyList();
        List<TimeWindowPolicy> raw = safeList(timeWindowPolicyMapper.selectList(
                new QueryWrapper<TimeWindowPolicy>()
                        .eq("tenant_id", tenantId)
                        .eq("enabled", true)));
        List<TimeWindowPolicy> out = new ArrayList<>();
        for (TimeWindowPolicy p : raw) {
            if (p == null) continue;
            String scope = p.getActionScope() != null ? p.getActionScope().trim().toUpperCase(Locale.ROOT) : "CHANGE";
            if ("CHANGE".equals(scope) || "ALL".equals(scope)) {
                out.add(p);
            }
        }
        return out;
    }

    private List<Map<String, Object>> summarizeFreezeWindows(List<TimeWindowPolicy> policies, LocalDate start, LocalDate end) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (TimeWindowPolicy p : policies) {
            List<String> blackoutInRange = new ArrayList<>();
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                if (TimeWindowService.isBlackoutDate(p.getBlackoutDates(), d)) {
                    blackoutInRange.add(d.format(DATE_FMT));
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.getId());
            item.put("policyName", p.getPolicyName());
            item.put("scopeType", p.getScopeType());
            item.put("scopeValue", p.getScopeValue());
            item.put("actionScope", p.getActionScope());
            item.put("allowedDays", p.getAllowedDays());
            item.put("allowedStartTime", p.getAllowedStartTime());
            item.put("allowedEndTime", p.getAllowedEndTime());
            item.put("blackoutDates", p.getBlackoutDates());
            item.put("blackoutDatesInRange", blackoutInRange);
            item.put("description", p.getDescription());
            list.add(item);
        }
        return list;
    }

    private static DbInstance resolveInstanceForPolicy(Long instanceId, String env, Map<Long, DbInstance> map) {
        if (instanceId != null && map.containsKey(instanceId)) {
            return map.get(instanceId);
        }
        return DbInstance.builder()
                .id(instanceId != null ? instanceId : 0L)
                .env(env != null && !env.isBlank() ? env : "PROD")
                .build();
    }

    private static DbInstance resolveDefaultPolicyInstance(Map<Long, DbInstance> map) {
        for (DbInstance inst : map.values()) {
            if (inst != null && "PROD".equalsIgnoreCase(inst.getEnv())) {
                return inst;
            }
        }
        return DbInstance.builder().id(0L).env("PROD").build();
    }

    public static Set<String> extractTableNamesFromSql(String sql, String dbType) {
        Set<String> tables = new LinkedHashSet<>();
        if (sql == null || sql.isBlank()) return tables;
        try {
            DbType dt = SqlQueryService.resolveDruidDbType(dbType);
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, dt);
            for (SQLStatement st : stmts) {
                st.accept(new SQLASTVisitorAdapter() {
                    @Override
                    public boolean visit(SQLExprTableSource x) {
                        String raw = x.getTableName();
                        if (raw != null && !raw.isBlank()) {
                            tables.add(normalizeTableName(raw));
                        }
                        return true;
                    }
                });
            }
        } catch (Exception ignored) {
            // AST 解析失败时走正则兜底提取表名
        }
        if (tables.isEmpty()) {
            Matcher m = TABLE_FALLBACK_PATTERN.matcher(sql);
            while (m.find()) {
                String norm = normalizeTableName(m.group(1));
                if (!norm.isEmpty()) {
                    tables.add(norm);
                }
            }
        }
        return tables;
    }

    public static List<LocalDateTime> projectCronOccurrences(String cron, LocalDate start, LocalDate end) {
        List<LocalDateTime> result = new ArrayList<>();
        if (cron == null || cron.isBlank()) return result;
        String[] parts = cron.trim().split("\\s+");
        String hourExpr;
        String domExpr;
        String monthExpr;
        String dowExpr;
        if (parts.length >= 6) {
            hourExpr = parts[2];
            domExpr = parts[3];
            monthExpr = parts[4];
            dowExpr = parts[5];
        } else if (parts.length == 5) {
            hourExpr = parts[1];
            domExpr = parts[2];
            monthExpr = parts[3];
            dowExpr = parts[4];
        } else {
            return result;
        }
        Set<Integer> hours = parseCronField(hourExpr, 0, 23);
        Set<Integer> doms = parseCronField(domExpr, 1, 31);
        Set<Integer> months = parseCronField(monthExpr, 1, 12);
        Set<Integer> dows = parseCronDowField(dowExpr);
        if (hours.isEmpty()) return result;

        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (!months.isEmpty() && !months.contains(d.getMonthValue())) continue;
            boolean domWild = "*".equals(domExpr) || "?".equals(domExpr);
            boolean dowWild = "*".equals(dowExpr) || "?".equals(dowExpr);
            boolean domMatch = domWild || doms.contains(d.getDayOfMonth());
            boolean dowMatch = dowWild || dows.contains(d.getDayOfWeek().getValue());
            boolean dayMatches = (domWild && dowWild) || (domWild ? dowMatch : (dowWild ? domMatch : (domMatch || dowMatch)));
            if (!dayMatches) continue;
            for (int h : hours) {
                result.add(LocalDateTime.of(d, LocalTime.of(h, 0)));
            }
        }
        return result;
    }

    private static Set<Integer> parseCronField(String expr, int min, int max) {
        Set<Integer> out = new TreeSet<>();
        if (expr == null || expr.isBlank() || "*".equals(expr) || "?".equals(expr)) {
            for (int i = min; i <= max; i++) out.add(i);
            return out;
        }
        for (String seg : expr.split(",")) {
            String s = seg.trim();
            if (s.isEmpty()) continue;
            int step = 1;
            if (s.contains("/")) {
                String[] sp = s.split("/", 2);
                s = sp[0].trim();
                try {
                    step = Math.max(1, Integer.parseInt(sp[1].trim()));
                } catch (NumberFormatException ignored) {
                    step = 1;
                }
            }
            if ("*".equals(s) || "?".equals(s)) {
                for (int i = min; i <= max; i += step) out.add(i);
            } else if (s.contains("-")) {
                String[] rg = s.split("-", 2);
                try {
                    int a = Math.max(min, Integer.parseInt(rg[0].trim()));
                    int b = Math.min(max, Integer.parseInt(rg[1].trim()));
                    for (int i = a; i <= b; i += step) out.add(i);
                } catch (NumberFormatException ignored) {
                }
            } else {
                try {
                    int v = Integer.parseInt(s);
                    if (v >= min && v <= max) out.add(v);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return out;
    }

    private static Set<Integer> parseCronDowField(String expr) {
        Set<Integer> raw = parseCronField(expr, 0, 7);
        Set<Integer> iso = new TreeSet<>();
        for (int v : raw) {
            iso.add(v == 0 ? 7 : v);
        }
        return iso;
    }

    private List<Long> extractShardInstanceIds(String topologyJson) {
        List<Long> ids = new ArrayList<>();
        if (topologyJson == null || topologyJson.isBlank()) return ids;
        try {
            Object parsed = objectMapper.readValue(topologyJson, Object.class);
            collectInstanceIdsRecursive(parsed, ids);
        } catch (Exception ignored) {
        }
        return ids;
    }

    private void collectInstanceIdsRecursive(Object node, List<Long> out) {
        if (node instanceof Map<?, ?> m) {
            Object idVal = m.get("instanceId");
            Long parsed = parseLong(idVal);
            if (parsed != null && !out.contains(parsed)) {
                out.add(parsed);
            }
            for (Object v : m.values()) {
                collectInstanceIdsRecursive(v, out);
            }
        } else if (node instanceof Collection<?> col) {
            for (Object item : col) {
                collectInstanceIdsRecursive(item, out);
            }
        }
    }

    private LocalDateTime resolveShardEventTime(LogicalShardGroup group) {
        for (String json : List.of(
                group.getLastRolloutJson() != null ? group.getLastRolloutJson() : "",
                group.getCanaryPolicyJson() != null ? group.getCanaryPolicyJson() : "")) {
            if (json.isBlank()) continue;
            LocalDateTime parsed = parseScheduledDateTime(json);
            if (parsed != null) return parsed;
        }
        if (group.getUpdatedAt() != null) {
            return LocalDateTime.ofInstant(group.getUpdatedAt().toInstant(), ZoneOffset.UTC);
        }
        if (group.getCreatedAt() != null) {
            return LocalDateTime.ofInstant(group.getCreatedAt().toInstant(), ZoneOffset.UTC);
        }
        return null;
    }

    private static LocalDateTime parseScheduledDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        Matcher m = DATETIME_PATTERN.matcher(raw);
        if (!m.find()) return null;
        String token = m.group(1).replace('T', ' ').trim();
        try {
            if (token.length() == 16) {
                return LocalDateTime.parse(token, DATE_TIME_MIN_FMT);
            }
            return LocalDateTime.parse(token, DATE_TIME_SEC_FMT);
        } catch (Exception ignored) {
            return null;
        }
    }

    private Map<Long, DbInstance> loadInstanceMap(String tenantId) {
        Map<Long, DbInstance> map = new LinkedHashMap<>();
        if (dbInstanceMapper == null) return map;
        List<DbInstance> list = safeList(dbInstanceMapper.selectList(
                new QueryWrapper<DbInstance>().eq("tenant_id", tenantId)));
        for (DbInstance inst : list) {
            if (inst != null && inst.getId() != null) {
                map.put(inst.getId(), inst);
            }
        }
        return map;
    }

    private JitEphemeralGrant requireGrantForTenant(Long id, String tenantId) {
        if (id == null) {
            throw new BusinessException("A0400", "JIT 临时授权 ID 不能为空");
        }
        JitEphemeralGrant grant = jitGrantMapper.selectOne(new QueryWrapper<JitEphemeralGrant>()
                .eq("id", id)
                .eq("tenant_id", tenantId)
                .last("LIMIT 1"));
        if (grant == null) {
            throw new BusinessException("A0404", "JIT 临时授权记录不存在或无权访问");
        }
        return grant;
    }

    private void requireUser(SysUser user) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private void requireJitApproverRole(SysUser approver) {
        if (!privilegeGuard.hasAnyRole(approver, "ADMIN", "SUPER_ADMIN", "DBA", "APPROVER")) {
            throw new BusinessException("A0301", "权限不足：仅管理员、DBA 或授权审批人可审批 JIT 临时访问申请");
        }
    }

    private Map<String, Object> toGrantView(JitEphemeralGrant grant, DbInstance inst) {
        Instant now = clock.instant();
        long remainingSeconds = 0L;
        boolean expired = false;
        if ("ACTIVE".equalsIgnoreCase(grant.getStatus()) && grant.getExpiresAt() != null) {
            long diff = grant.getExpiresAt().toInstant().getEpochSecond() - now.getEpochSecond();
            if (diff > 0) {
                remainingSeconds = diff;
            } else {
                expired = true;
            }
        }
        List<Map<String, Object>> events = parseTranscriptEvents(grant.getSessionTranscriptJson());

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", grant.getId());
        m.put("tenantId", grant.getTenantId());
        m.put("grantCode", grant.getGrantCode());
        m.put("username", grant.getUsername());
        m.put("instanceId", grant.getInstanceId());
        m.put("instanceName", inst != null && inst.getName() != null ? inst.getName() : ("实例 #" + grant.getInstanceId()));
        m.put("env", inst != null && inst.getEnv() != null ? inst.getEnv() : "");
        m.put("dbName", grant.getDbName());
        m.put("privilegeScope", grant.getPrivilegeScope());
        m.put("tableScope", grant.getTableScope());
        m.put("durationMinutes", grant.getDurationMinutes());
        m.put("reason", grant.getReason());
        m.put("status", grant.getStatus());
        m.put("approvedBy", grant.getApprovedBy());
        m.put("tokenIssued", grant.getEphemeralTokenHash() != null && !grant.getEphemeralTokenHash().isBlank());
        m.put("activatedAt", grant.getActivatedAt());
        m.put("expiresAt", grant.getExpiresAt());
        m.put("revokedAt", grant.getRevokedAt());
        m.put("revokeReason", grant.getRevokeReason());
        m.put("createdAt", grant.getCreatedAt());
        m.put("remainingSeconds", remainingSeconds);
        m.put("expired", expired);
        m.put("transcriptCount", events.size());
        return m;
    }

    private Map<String, Object> buildAuditEvent(int seq, Instant ts, String sql, String status, long durationMs) {
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("seq", seq);
        ev.put("timestamp", ts.toString());
        ev.put("sql", sql);
        ev.put("status", status);
        ev.put("durationMs", durationMs);
        ev.put("sqlFingerprint", sha256Hex(sql).substring(0, 16));
        return ev;
    }

    private List<Map<String, Object>> parseTranscriptEvents(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<Map<String, Object>> list = objectMapper.readValue(
                    json, new TypeReference<List<Map<String, Object>>>() {});
            return list != null ? new ArrayList<>(list) : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static List<Map<String, Object>> trimTranscript(List<Map<String, Object>> events) {
        if (events.size() <= MAX_TRANSCRIPT_EVENTS) return events;
        return new ArrayList<>(events.subList(events.size() - MAX_TRANSCRIPT_EVENTS, events.size()));
    }

    private String toJsonQuietly(Object obj, String fallback) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static String toRiskLevel(int score, boolean hasConflict, boolean frozenWithEvent) {
        if (frozenWithEvent || score >= 75) return "CRITICAL";
        if (hasConflict || score >= 45) return "HIGH";
        if (score >= 20) return "MEDIUM";
        return "LOW";
    }

    private static String slotKey(LocalDate date, int hour) {
        return date.format(DATE_FMT) + " " + String.format("%02d:00", hour);
    }

    private static LocalDate parseDateOrDefault(String raw, LocalDate def) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return LocalDate.parse(raw.trim(), DATE_FMT);
        } catch (Exception e) {
            throw new BusinessException("A0400", "日期格式无效：" + raw + "（请使用 YYYY-MM-DD）");
        }
    }

    private static String normalizeTableName(String raw) {
        if (raw == null) return "";
        String cleaned = raw.trim().replace("`", "").replace("\"", "").replace("[", "").replace("]", "");
        int dot = cleaned.lastIndexOf('.');
        if (dot >= 0 && dot < cleaned.length() - 1) {
            cleaned = cleaned.substring(dot + 1);
        }
        return cleaned.trim().toLowerCase(Locale.ROOT);
    }

    private static String resolveTenant(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        String ctx = TenantContextHolder.getTenantId();
        return (ctx != null && !ctx.isBlank()) ? ctx.trim() : "1";
    }

    private static String randomHex(int numBytes) {
        byte[] bytes = new byte[numBytes];
        SECURE_RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(numBytes * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest((text != null ? text : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 digest unavailable", e);
        }
    }

    private static <T> List<T> safeList(List<T> list) {
        return list != null ? list : Collections.emptyList();
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static Long parseLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "参数数值格式非法：" + s);
        }
    }

    private static Integer parseInt(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "参数整数格式非法：" + s);
        }
    }

    private static class CalendarEvent {
        final String eventId;
        final String sourceType;
        final Long sourceId;
        final String title;
        final Long instanceId;
        final String instanceName;
        final String env;
        final String dbName;
        final List<String> tables;
        final String status;
        final String riskLevel;
        final LocalDate date;
        final int hour;
        final String startTime;
        final String owner;

        CalendarEvent(String eventId, String sourceType, Long sourceId, String title,
                      Long instanceId, String instanceName, String env, String dbName,
                      List<String> tables, String status, String riskLevel,
                      LocalDate date, int hour, String startTime, String owner) {
            this.eventId = eventId;
            this.sourceType = sourceType;
            this.sourceId = sourceId;
            this.title = title;
            this.instanceId = instanceId;
            this.instanceName = instanceName;
            this.env = env;
            this.dbName = dbName;
            this.tables = tables;
            this.status = status;
            this.riskLevel = riskLevel;
            this.date = date;
            this.hour = hour;
            this.startTime = startTime;
            this.owner = owner;
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("eventId", eventId);
            m.put("sourceType", sourceType);
            m.put("sourceId", sourceId);
            m.put("title", title);
            m.put("instanceId", instanceId);
            m.put("instanceName", instanceName);
            m.put("env", env);
            m.put("dbName", dbName);
            m.put("tables", tables);
            m.put("status", status);
            m.put("riskLevel", riskLevel);
            m.put("date", date.format(DATE_FMT));
            m.put("hour", hour);
            m.put("slotKey", slotKey(date, hour));
            m.put("startTime", startTime);
            m.put("owner", owner);
            return m;
        }
    }
}
