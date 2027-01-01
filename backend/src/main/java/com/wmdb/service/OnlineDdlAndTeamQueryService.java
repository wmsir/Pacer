package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 在线无锁 DDL 运行时控制（Polish #2）与团队参数化共享查询库 / 内网排障短链（Flagship #10）服务
 */
@Slf4j
@Service
public class OnlineDdlAndTeamQueryService {

    public static final int MIN_CHUNK_SIZE = 100;
    public static final int MAX_CHUNK_SIZE = 20000;
    public static final int DEFAULT_CHUNK_SIZE = 1000;

    public static final int MIN_MAX_LAG_SEC = 1;
    public static final int MAX_MAX_LAG_SEC = 120;
    public static final int DEFAULT_MAX_LAG_SEC = 5;

    public static final double DISK_SAFETY_MULTIPLIER = 2.2d;

    private static final int MAX_TITLE_LEN = 160;
    private static final int MAX_SQL_LEN = 200_000;
    private static final int MAX_PARAM_VALUE_LEN = 4096;
    private static final int DEFAULT_PERMALINK_TTL_HOURS = 24;
    private static final int MAX_PERMALINK_TTL_HOURS = 720;

    private static final Pattern NUMBER_LITERAL_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final Pattern TABLE_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_$-]{1,128}$");
    private static final String PERMALINK_ALPHABET = "abcdefghjkmnpqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Set<String> GLOBAL_GROUP_WILDCARDS = Set.of("全平台最高决策组", "全部业务资源组通用", "ALL");

    private final OnlineDdlControlStateMapper ddlControlStateMapper;
    private final TeamSharedQueryMapper teamSharedQueryMapper;
    private final SqlTicketMapper sqlTicketMapper;
    private final SqlTicketDetailMapper sqlTicketDetailMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final ResourceGroupMapper resourceGroupMapper;
    private final UserDisplayNameService userDisplayNameService;
    private final SqlQueryService sqlQueryService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final OnlineDdlExecutorService onlineDdlExecutorService;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();

    @Autowired
    public OnlineDdlAndTeamQueryService(OnlineDdlControlStateMapper ddlControlStateMapper,
                                        TeamSharedQueryMapper teamSharedQueryMapper,
                                        SqlTicketMapper sqlTicketMapper,
                                        SqlTicketDetailMapper sqlTicketDetailMapper,
                                        DbInstanceMapper dbInstanceMapper,
                                        DbInstanceService dbInstanceService,
                                        ResourceGroupMapper resourceGroupMapper,
                                        UserDisplayNameService userDisplayNameService,
                                        SqlQueryService sqlQueryService,
                                        TargetDataSourceManager targetDataSourceManager,
                                        OnlineDdlExecutorService onlineDdlExecutorService,
                                        ObjectMapper objectMapper) {
        this.ddlControlStateMapper = ddlControlStateMapper;
        this.teamSharedQueryMapper = teamSharedQueryMapper;
        this.sqlTicketMapper = sqlTicketMapper;
        this.sqlTicketDetailMapper = sqlTicketDetailMapper;
        this.dbInstanceMapper = dbInstanceMapper;
        this.dbInstanceService = dbInstanceService;
        this.resourceGroupMapper = resourceGroupMapper;
        this.userDisplayNameService = userDisplayNameService;
        this.sqlQueryService = sqlQueryService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.onlineDdlExecutorService = onlineDdlExecutorService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    // =========================================================================
    // 1. Online DDL 预检、动态限流、暂停/恢复与人工 Cut-Over 闸门
    // =========================================================================

    /**
     * 独立入口：评估指定 DDL 语句在目标实例/版本上的 ALGORITHM=INSTANT / INPLACE / COPY 可行性，并按需给出 pg_repack 命令建议。
     */
    public Map<String, Object> analyzeInstantDdl(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Map<String, Object> safeReq = req != null ? req : Collections.emptyMap();
        String sqlText = str(safeReq.get("sqlText"));
        if (sqlText.isEmpty()) {
            sqlText = str(safeReq.get("alterSql"));
        }
        if (sqlText.isEmpty()) {
            throw new BusinessException("A0400", "待评估的 DDL / ALTER 语句不能为空");
        }
        String dbType = str(safeReq.get("dbType"));
        String dbVersion = str(safeReq.get("dbVersion"));
        Long instanceId = parseLong(safeReq.get("instanceId"));
        DbInstance instance = null;
        if (instanceId != null) {
            instance = dbInstanceService.requireInstanceAccess(instanceId, user);
            if (dbType.isEmpty()) {
                dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            }
            if (dbVersion.isEmpty()) {
                dbVersion = probeDbVersionFromLiveDb(instance, dbType);
            }
        }
        if (dbType.isEmpty()) {
            dbType = "mysql";
        }
        Map<String, Object> analysis = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(dbType, dbVersion, sqlText);
        if (instance != null) {
            analysis.put("instanceId", instance.getId());
            analysis.put("instanceName", instance.getName());
            if ("PG_REPACK".equals(analysis.get("recommendedTool")) && onlineDdlExecutorService != null) {
                String dbName = str(safeReq.get("dbName"));
                if (dbName.isEmpty()) dbName = instance.getDatabaseName() != null ? instance.getDatabaseName() : "postgres";
                String tbl = str(safeReq.get("tableName"));
                OnlineDdlExecutorService.ParsedAlter pa = OnlineDdlExecutorService.parseAlterTable(sqlText, dbName);
                if (tbl.isEmpty() && pa != null) tbl = pa.table();
                if (!tbl.isEmpty() && TABLE_NAME_PATTERN.matcher(tbl).matches()) {
                    try {
                        analysis.put("pgRepackCommand", onlineDdlExecutorService.buildPgRepackCommand(
                                instance, dbName, "public", tbl, false, false, 60));
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return analysis;
    }

    public Map<String, Object> precheckOnlineDdl(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());

        String dbName = str(req.get("dbName"));
        if (dbName.isEmpty() && instance.getDatabaseName() != null) {
            dbName = instance.getDatabaseName().trim();
        }
        String safeDb = JdbcUrlSecurityValidator.validateDbName(dbName);
        String sqlText = str(req.get("sqlText"));
        String tableName = str(req.get("tableName"));

        if (tableName.isEmpty() && !sqlText.isEmpty()) {
            OnlineDdlExecutorService.ParsedAlter parsed = OnlineDdlExecutorService.parseAlterTable(sqlText, safeDb);
            if (parsed != null) {
                tableName = parsed.table();
                if (safeDb.isEmpty() && parsed.database() != null) {
                    safeDb = JdbcUrlSecurityValidator.validateDbName(parsed.database());
                }
            }
        }
        if (tableName.isEmpty()) {
            throw new BusinessException("A0400", "请指定待变更的表名或提供有效的 ALTER TABLE 语句");
        }
        if (!TABLE_NAME_PATTERN.matcher(tableName).matches()) {
            throw new BusinessException("A0400", "目标表名格式不合法");
        }

        Double suppliedTableSizeMb = parseDouble(req.get("tableSizeMb"));
        Double suppliedFreeDiskMb = parseDouble(req.get("freeDiskMb"));
        Long estimatedRows = parseLong(req.get("estimatedRows"));

        List<String> warnings = new ArrayList<>();
        double tableSizeMb;
        boolean sizeFromLiveDb = false;

        if (suppliedTableSizeMb != null && suppliedTableSizeMb >= 0) {
            tableSizeMb = suppliedTableSizeMb;
        } else {
            TableSizeProbe probe = probeTableSizeFromLiveDb(instance, dbType, safeDb, tableName);
            tableSizeMb = probe.sizeMb();
            sizeFromLiveDb = probe.probed();
            if (estimatedRows == null) {
                estimatedRows = probe.estimatedRows();
            }
            if (!probe.probed()) {
                warnings.add("未能从实时元数据读取表体积（" + probe.note() + "），已按估算口径评估，建议核对实际表空间");
            }
        }

        double requiredDiskMb = round2(tableSizeMb * DISK_SAFETY_MULTIPLIER);
        boolean diskProbed = true;
        String freeSpaceSource = "USER_SUPPLIED";
        double tablespaceFreeMb = 0.0d;
        double freeDiskMb;
        if (suppliedFreeDiskMb != null && suppliedFreeDiskMb >= 0) {
            freeDiskMb = suppliedFreeDiskMb;
        } else {
            TablespaceFreeProbe fsProbe = probeTablespaceFreeSpaceFromLiveDb(instance, dbType, safeDb);
            tablespaceFreeMb = fsProbe.tablespaceFreeMb();
            if (fsProbe.diskFreeProbed() && fsProbe.freeDiskMb() > 0.0d) {
                freeDiskMb = fsProbe.freeDiskMb();
                diskProbed = true;
                freeSpaceSource = fsProbe.source();
            } else {
                diskProbed = false;
                freeSpaceSource = fsProbe.tablespaceFreeMb() > 0.0d ? "TABLESPACE_EXTENTS_PARTIAL" : "ESTIMATED_FALLBACK";
                freeDiskMb = Math.max(requiredDiskMb * 1.25d, 10240.0d);
                warnings.add("未传入目标实例宿主机剩余磁盘容量（freeDiskMb），系统已给出保守参考值；生产大表变更前请务必传入实际剩余磁盘空间执行 2.2 倍安全校核");
            }
        }

        boolean diskCheckPassed = evaluateDiskHeadroom(tableSizeMb, freeDiskMb);
        double actualRatio = tableSizeMb > 0.0d ? round2(freeDiskMb / tableSizeMb) : 99.9d;
        if (!diskCheckPassed) {
            warnings.add(String.format(Locale.ROOT,
                    "磁盘安全余量不足：表体积 %.2f MB 至少需要 %.2f MB（2.2 倍影子表与日志余量），当前剩余 %.2f MB（仅 %.2f 倍）",
                    tableSizeMb, requiredDiskMb, freeDiskMb, actualRatio));
        }

        // ALGORITHM=INSTANT / INPLACE / COPY 可行性评估
        Map<String, Object> instantFeasibility = null;
        if (!sqlText.isEmpty()) {
            String suppliedVer = str(req.get("dbVersion"));
            String effectiveVer = !suppliedVer.isEmpty() ? suppliedVer : probeDbVersionFromLiveDb(instance, dbType);
            instantFeasibility = OnlineDdlExecutorService.analyzeInstantDdlFeasibility(dbType, effectiveVer, sqlText);
        }
        boolean instantSupported = instantFeasibility != null && Boolean.TRUE.equals(instantFeasibility.get("instantSupported"));

        String resolvedTool = onlineDdlExecutorService != null
                ? onlineDdlExecutorService.resolveToolForInstance(instance)
                : "NONE";
        String recommendedTool;
        if (instantSupported && "NONE".equals(resolvedTool)) {
            recommendedTool = "NATIVE_INSTANT_DDL";
        } else if (!"NONE".equals(resolvedTool)) {
            recommendedTool = resolvedTool;
        } else if ("postgresql".equalsIgnoreCase(dbType) || "postgres".equalsIgnoreCase(dbType)) {
            recommendedTool = tableSizeMb >= 512.0d ? "PG_REPACK" : "NATIVE_ONLINE_DDL";
        } else {
            recommendedTool = tableSizeMb >= 512.0d ? "ONLINE_SHADOW_COPY" : "NATIVE_ONLINE_DDL";
        }
        int recommendedChunkSize = tableSizeMb >= 10240.0d ? 500 : (tableSizeMb >= 1024.0d ? 1000 : 2000);
        int recommendedMaxLagSec = "PROD".equalsIgnoreCase(instance.getEnv()) ? 3 : 5;
        boolean requireManualCutover = !instantSupported && ("PROD".equalsIgnoreCase(instance.getEnv()) || tableSizeMb >= 256.0d);

        List<String> pgRepackCommand = null;
        if (("PG_REPACK".equals(recommendedTool) || "PG_REPACK".equals(resolvedTool)) && onlineDdlExecutorService != null) {
            try {
                pgRepackCommand = onlineDdlExecutorService.buildPgRepackCommand(
                        instance, safeDb.isEmpty() ? "postgres" : safeDb, "public", tableName, false, false, 60);
            } catch (Exception ignored) {
            }
        }

        Long ticketId = parseLong(req.get("ticketId"));
        if (ticketId != null) {
            SqlTicket ticket = requireTicketAccess(user, ticketId);
            OnlineDdlControlState state = loadOrInitState(ticket, instance, safeDb, tableName);
            state.setDiskCheckPassed(diskCheckPassed ? 1 : 0);
            state.setRequireManualCutover(requireManualCutover ? 1 : 0);
            Map<String, Object> detail = parseDetailMap(state.getDetailJson());
            detail.put("estimatedTableSizeMb", round2(tableSizeMb));
            detail.put("freeDiskMb", round2(freeDiskMb));
            detail.put("tablespaceFreeMb", round2(tablespaceFreeMb));
            detail.put("freeSpaceSource", freeSpaceSource);
            detail.put("requiredDiskMb", requiredDiskMb);
            detail.put("actualDiskRatio", actualRatio);
            if (instantFeasibility != null) {
                detail.put("instantFeasibility", instantFeasibility);
            }
            // 可选记录控制 Socket / Flag 路径
            if (req.get("serveSocketFile") != null) detail.put("serveSocketFile", str(req.get("serveSocketFile")));
            if (req.get("serveTcpPort") != null) detail.put("serveTcpPort", parseInt(req.get("serveTcpPort")));
            if (req.get("postponeCutOverFlagFile") != null) detail.put("postponeCutOverFlagFile", str(req.get("postponeCutOverFlagFile")));
            if (req.get("throttleFlagFile") != null) detail.put("throttleFlagFile", str(req.get("throttleFlagFile")));
            detail.put("precheckedAt", nowDate().getTime());
            detail.put("precheckedBy", user.getUsername());
            state.setDetailJson(toJson(detail));
            state.setUpdatedAt(nowDate());
            saveOrUpdateControlState(state);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", diskCheckPassed);
        out.put("diskCheckPassed", diskCheckPassed);
        out.put("instanceId", instance.getId());
        out.put("instanceName", instance.getName());
        out.put("dbName", safeDb);
        out.put("tableName", tableName);
        out.put("estimatedTableSizeMb", round2(tableSizeMb));
        out.put("estimatedRows", estimatedRows != null ? estimatedRows : 0L);
        out.put("sizeFromLiveDb", sizeFromLiveDb);
        out.put("freeDiskMb", round2(freeDiskMb));
        out.put("tablespaceFreeMb", round2(tablespaceFreeMb));
        out.put("freeSpaceSource", freeSpaceSource);
        out.put("diskProbed", diskProbed);
        out.put("requiredDiskMb", requiredDiskMb);
        out.put("safetyMultiplier", DISK_SAFETY_MULTIPLIER);
        out.put("actualDiskRatio", actualRatio);
        out.put("recommendedTool", recommendedTool);
        out.put("recommendedChunkSize", recommendedChunkSize);
        out.put("recommendedMaxLagSec", recommendedMaxLagSec);
        out.put("requireManualCutover", requireManualCutover);
        out.put("instantFeasibility", instantFeasibility);
        if (pgRepackCommand != null) {
            out.put("pgRepackCommand", pgRepackCommand);
        }
        out.put("warnings", warnings);
        out.put("message", diskCheckPassed
                ? String.format(Locale.ROOT, "在线无锁变更磁盘余量预检通过（剩余 %.2f MB >= 所需 %.2f MB，安全倍率 %.2fx）",
                        freeDiskMb, requiredDiskMb, actualRatio)
                : String.format(Locale.ROOT, "在线无锁变更预检未通过：当前剩余磁盘 %.2f MB 低于 2.2 倍安全阈值 %.2f MB",
                        freeDiskMb, requiredDiskMb));
        return out;
    }

    public static boolean evaluateDiskHeadroom(double tableSizeMb, double freeDiskMb) {
        if (tableSizeMb < 0 || freeDiskMb < 0) return false;
        if (tableSizeMb == 0.0d) return freeDiskMb > 0.0d;
        return freeDiskMb + 1e-6d >= tableSizeMb * DISK_SAFETY_MULTIPLIER;
    }

    public Map<String, Object> getControlState(SysUser user, Long ticketId) {
        requireUser(user);
        SqlTicket ticket = requireTicketAccess(user, ticketId);
        OnlineDdlControlState state = findControlStateByTicket(ticket.getId(), currentTenant(user));
        if (state == null) {
            state = buildDefaultState(ticket, null, null);
        }
        return toControlStateView(state, ticket);
    }

    public Map<String, Object> updateThrottle(SysUser user, Long ticketId,
                                              Integer chunkSize, Integer maxLagSec,
                                              Boolean requireManualCutover) {
        requireUser(user);
        SqlTicket ticket = requireTicketAccess(user, ticketId);
        if (chunkSize == null && maxLagSec == null && requireManualCutover == null) {
            throw new BusinessException("A0400", "请至少指定一项限流参数（chunkSize、maxLagSec 或 requireManualCutover）");
        }
        if (chunkSize != null && (chunkSize < MIN_CHUNK_SIZE || chunkSize > MAX_CHUNK_SIZE)) {
            throw new BusinessException("A0400",
                    "分块拷贝行数 chunkSize 必须在 " + MIN_CHUNK_SIZE + " 至 " + MAX_CHUNK_SIZE + " 之间");
        }
        if (maxLagSec != null && (maxLagSec < MIN_MAX_LAG_SEC || maxLagSec > MAX_MAX_LAG_SEC)) {
            throw new BusinessException("A0400",
                    "最大主从延迟阈值 maxLagSec 必须在 " + MIN_MAX_LAG_SEC + " 至 " + MAX_MAX_LAG_SEC + " 秒之间");
        }

        OnlineDdlControlState state = loadOrInitState(ticket, null, null, null);
        if (isTerminalPhase(state.getPhase())) {
            throw new BusinessException("A0400", "当前在线变更已处于终态（" + state.getPhase() + "），无法修改限流参数");
        }
        if (chunkSize != null) state.setChunkSize(chunkSize);
        if (maxLagSec != null) state.setMaxLagSec(maxLagSec);
        if (requireManualCutover != null) state.setRequireManualCutover(requireManualCutover ? 1 : 0);
        if ("PREPARING".equalsIgnoreCase(state.getPhase())) {
            state.setPhase("COPYING");
        }

        Map<String, Object> detail = parseDetailMap(state.getDetailJson());
        List<OnlineDdlExecutorService.GhostDispatchResult> dispatches = new ArrayList<>();
        OnlineDdlExecutorService.GhostControlOptions ghostOpts = resolveGhostControlOptions(ticket.getId(), detail);
        if (onlineDdlExecutorService != null) {
            if (chunkSize != null) {
                dispatches.add(onlineDdlExecutorService.dispatchGhostCommand(ghostOpts, "chunk-size=" + chunkSize));
            }
            if (maxLagSec != null) {
                dispatches.add(onlineDdlExecutorService.dispatchGhostCommand(ghostOpts, "max-lag-millis=" + (maxLagSec * 1000)));
            }
        }
        appendAuditEvent(detail, "THROTTLE", user.getUsername(),
                "调整限流参数：chunkSize=" + state.getChunkSize() + ", maxLagSec=" + state.getMaxLagSec() + "s");
        state.setDetailJson(toJson(detail));
        state.setUpdatedAt(nowDate());
        saveOrUpdateControlState(state);
        Map<String, Object> view = toControlStateView(state, ticket);
        view.put("liveDispatches", dispatches);
        return view;
    }

    public Map<String, Object> pauseOnlineDdl(SysUser user, Long ticketId, String reason) {
        requireUser(user);
        SqlTicket ticket = requireTicketAccess(user, ticketId);
        OnlineDdlControlState state = loadOrInitState(ticket, null, null, null);
        String phase = state.getPhase() != null ? state.getPhase().toUpperCase(Locale.ROOT) : "PREPARING";
        if (isTerminalPhase(phase) || "CUTOVER_APPROVED".equals(phase)) {
            throw new BusinessException("A0400", "当前阶段（" + phase + "）不允许执行暂停操作");
        }
        OnlineDdlExecutorService.GhostDispatchResult dispatch = null;
        if (!"PAUSED".equals(phase)) {
            Map<String, Object> detail = parseDetailMap(state.getDetailJson());
            if (onlineDdlExecutorService != null) {
                dispatch = onlineDdlExecutorService.dispatchGhostCommand(
                        resolveGhostControlOptions(ticket.getId(), detail), "throttle");
            }
            detail.put("previousPhase", phase);
            detail.put("pausedBy", user.getUsername());
            detail.put("pausedAt", nowDate().getTime());
            if (reason != null && !reason.isBlank()) {
                detail.put("pauseReason", reason.trim());
            }
            appendAuditEvent(detail, "PAUSE", user.getUsername(),
                    reason != null && !reason.isBlank() ? reason.trim() : "人工触发暂停节流");
            state.setPhase("PAUSED");
            state.setDetailJson(toJson(detail));
            state.setUpdatedAt(nowDate());
            saveOrUpdateControlState(state);
        }
        Map<String, Object> view = toControlStateView(state, ticket);
        view.put("liveDispatch", dispatch);
        return view;
    }

    public Map<String, Object> resumeOnlineDdl(SysUser user, Long ticketId) {
        requireUser(user);
        SqlTicket ticket = requireTicketAccess(user, ticketId);
        OnlineDdlControlState state = loadOrInitState(ticket, null, null, null);
        if (!"PAUSED".equalsIgnoreCase(state.getPhase())) {
            throw new BusinessException("A0400", "当前在线变更未处于暂停状态（当前阶段：" + state.getPhase() + "），无需恢复");
        }
        Map<String, Object> detail = parseDetailMap(state.getDetailJson());
        OnlineDdlExecutorService.GhostDispatchResult dispatch = null;
        if (onlineDdlExecutorService != null) {
            dispatch = onlineDdlExecutorService.dispatchGhostCommand(
                    resolveGhostControlOptions(ticket.getId(), detail), "no-throttle");
        }
        String prev = detail.get("previousPhase") != null ? String.valueOf(detail.get("previousPhase")).trim() : "";
        String targetPhase = (prev.isEmpty() || "PAUSED".equalsIgnoreCase(prev)) ? "COPYING" : prev;
        detail.put("resumedBy", user.getUsername());
        detail.put("resumedAt", nowDate().getTime());
        appendAuditEvent(detail, "RESUME", user.getUsername(), "恢复在线拷贝与同步，回到阶段 " + targetPhase);
        state.setPhase(targetPhase);
        state.setDetailJson(toJson(detail));
        state.setUpdatedAt(nowDate());
        saveOrUpdateControlState(state);
        Map<String, Object> view = toControlStateView(state, ticket);
        view.put("liveDispatch", dispatch);
        return view;
    }

    public Map<String, Object> approveCutover(SysUser user, Long ticketId, String comment, Boolean forceOverrideDiskCheck) {
        requireUser(user);
        if (!hasCutoverRole(user)) {
            throw new BusinessException("A0301", "权限不足：仅管理员、DBA 或技术负责人可执行原子切表放行");
        }
        SqlTicket ticket = requireTicketAccess(user, ticketId);
        OnlineDdlControlState state = loadOrInitState(ticket, null, null, null);
        String phase = state.getPhase() != null ? state.getPhase().toUpperCase(Locale.ROOT) : "PREPARING";
        if ("PAUSED".equals(phase)) {
            throw new BusinessException("A0400", "在线变更当前处于暂停状态，请先恢复执行后再审批原子切表");
        }
        if (isTerminalPhase(phase)) {
            throw new BusinessException("A0400", "当前在线变更已结束（" + phase + "），无法重复放行切表");
        }
        if (Integer.valueOf(0).equals(state.getDiskCheckPassed()) && !Boolean.TRUE.equals(forceOverrideDiskCheck)) {
            throw new BusinessException("A0400", "磁盘 2.2 倍安全余量预检未通过，禁止放行原子切表（如需强制放行请先完成扩容或显式确认）");
        }

        state.setPhase("CUTOVER_APPROVED");
        state.setCutoverApprovedBy(user.getUsername());
        state.setProgressPct(Math.max(state.getProgressPct() != null ? state.getProgressPct() : 0, 95));
        Map<String, Object> detail = parseDetailMap(state.getDetailJson());
        OnlineDdlExecutorService.GhostDispatchResult dispatch = null;
        if (onlineDdlExecutorService != null) {
            dispatch = onlineDdlExecutorService.releasePostponeCutoverFlag(
                    resolveGhostControlOptions(ticket.getId(), detail));
        }
        detail.put("cutoverApprovedAt", nowDate().getTime());
        if (comment != null && !comment.isBlank()) {
            detail.put("cutoverComment", comment.trim());
        }
        appendAuditEvent(detail, "APPROVE_CUTOVER", user.getUsername(),
                comment != null && !comment.isBlank() ? comment.trim() : "人工确认放行原子切表");
        state.setDetailJson(toJson(detail));
        state.setUpdatedAt(nowDate());
        saveOrUpdateControlState(state);
        Map<String, Object> view = toControlStateView(state, ticket);
        view.put("liveDispatch", dispatch);
        view.put("cutoverFlagReleased", dispatch != null && (dispatch.isFlagFileUpdated() || dispatch.isDispatched()));
        return view;
    }

    // =========================================================================
    // 2. 团队参数化共享查询库与内网排障短链
    // =========================================================================

    public List<Map<String, Object>> listTeamQueries(SysUser user, String keyword, Long instanceId,
                                                     Long resourceGroupId, String tag) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<TeamSharedQuery> qw = new QueryWrapper<TeamSharedQuery>()
                .eq("tenant_id", tenantId)
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        if (resourceGroupId != null) {
            qw.eq("resource_group_id", resourceGroupId);
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("title", kw).or().like("description", kw).or().like("sql_template", kw).or().like("tags", kw));
        }
        if (tag != null && !tag.isBlank()) {
            qw.like("tags", tag.trim());
        }

        List<TeamSharedQuery> rows = teamSharedQueryMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (TeamSharedQuery q : rows) {
                if (canUserAccessTeamQuery(q, user, false)) {
                    out.add(toTeamQueryView(q));
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> saveTeamQuery(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        String description = str(req.get("description"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = JdbcUrlSecurityValidator.validateDbName(str(req.get("dbName")));
        String sqlTemplate = req.get("sqlTemplate") != null ? String.valueOf(req.get("sqlTemplate")).trim() : "";
        Long resourceGroupId = parseLong(req.get("resourceGroupId"));
        String tags = str(req.get("tags"));

        if (title.isEmpty()) {
            throw new BusinessException("A0400", "共享查询标题不能为空");
        }
        if (title.length() > MAX_TITLE_LEN) {
            title = title.substring(0, MAX_TITLE_LEN);
        }
        if (sqlTemplate.isEmpty()) {
            throw new BusinessException("A0400", "SQL 查询模板不能为空");
        }
        if (sqlTemplate.length() > MAX_SQL_LEN) {
            throw new BusinessException("A0400", "SQL 查询模板长度超出上限");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例");
        }
        if (dbName.isEmpty()) {
            throw new BusinessException("A0400", "必须指定目标数据库名称");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        if (resourceGroupId != null) {
            enforceResourceGroupMembership(resourceGroupId, user, true);
        }

        List<Map<String, Object>> suppliedSchema = null;
        if (req.get("paramsSchema") instanceof List<?> rawList) {
            suppliedSchema = new ArrayList<>();
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    suppliedSchema.add(copy);
                }
            }
        }

        List<Map<String, Object>> extractedSchema = extractParamsFromTemplate(sqlTemplate, suppliedSchema);
        // 用样例参数渲染并提前过只读 AST 校验，防止保存写入/DDL 模板
        Map<String, Object> sampleValues = new LinkedHashMap<>();
        for (Map<String, Object> p : extractedSchema) {
            String pName = String.valueOf(p.get("name"));
            String pType = String.valueOf(p.getOrDefault("type", "STRING")).toUpperCase(Locale.ROOT);
            if ("NUMBER".equals(pType) || "INTEGER".equals(pType) || "DECIMAL".equals(pType)) {
                sampleValues.put(pName, "1");
            } else if ("BOOLEAN".equals(pType)) {
                sampleValues.put(pName, "true");
            } else {
                sampleValues.put(pName, "sample");
            }
        }
        String sampleSql = renderParameterizedSql(sqlTemplate, extractedSchema, sampleValues, inst.getDbType());
        SqlQueryService.validateReadOnlySql(sampleSql, false, inst.getDbType());

        String paramsSchemaJson = toJson(extractedSchema);
        String tenantId = currentTenant(user);
        Date now = nowDate();

        Long id = parseLong(req.get("id"));
        TeamSharedQuery entity;
        boolean isNew;
        if (id != null) {
            entity = teamSharedQueryMapper.selectById(id);
            if (entity == null || !tenantId.equals(normTenant(entity.getTenantId()))) {
                throw new BusinessException("A0404", "共享查询不存在或无权修改");
            }
            if (!canUserEditTeamQuery(entity, user)) {
                throw new BusinessException("A0301", "权限不足：仅创建人或管理员/DBA 可修改该共享查询");
            }
            isNew = false;
        } else {
            entity = new TeamSharedQuery();
            entity.setTenantId(tenantId);
            entity.setRunCount(0);
            entity.setCreatedBy(user.getId());
            entity.setCreatedByName(user.getRealName() != null && !user.getRealName().isBlank()
                    ? user.getRealName().trim() : user.getUsername());
            entity.setCreatedAt(now);
            isNew = true;
        }

        entity.setTitle(title);
        entity.setDescription(description);
        entity.setResourceGroupId(resourceGroupId);
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setSqlTemplate(sqlTemplate);
        entity.setParamsSchemaJson(paramsSchemaJson);
        entity.setTags(tags.length() > 255 ? tags.substring(0, 255) : tags);
        entity.setUpdatedAt(now);

        if (isNew) {
            teamSharedQueryMapper.insert(entity);
        } else {
            teamSharedQueryMapper.updateById(entity);
        }
        return toTeamQueryView(entity);
    }

    public void deleteTeamQuery(SysUser user, Long id) {
        requireUser(user);
        if (id == null) {
            throw new BusinessException("A0400", "查询模板 ID 不能为空");
        }
        TeamSharedQuery entity = teamSharedQueryMapper.selectById(id);
        if (entity == null || !currentTenant(user).equals(normTenant(entity.getTenantId()))) {
            throw new BusinessException("A0404", "共享查询不存在或已被删除");
        }
        if (!canUserEditTeamQuery(entity, user)) {
            throw new BusinessException("A0301", "权限不足：仅创建人或管理员/DBA 可删除该共享查询");
        }
        teamSharedQueryMapper.deleteById(id);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> executeTeamQuery(SysUser user, Long id, Map<String, Object> req) {
        requireUser(user);
        TeamSharedQuery query = requireTeamQueryAccess(user, id);
        DbInstance instance = dbInstanceService.requireInstanceAccess(query.getInstanceId(), user);

        List<Map<String, Object>> schema = parseParamsSchema(query.getParamsSchemaJson());
        if (schema.isEmpty()) {
            schema = extractParamsFromTemplate(query.getSqlTemplate(), null);
        }

        Map<String, Object> params = new LinkedHashMap<>();
        if (req != null && req.get("params") instanceof Map<?, ?> rawParams) {
            rawParams.forEach((k, v) -> params.put(String.valueOf(k), v));
        }

        String renderedSql = renderParameterizedSql(query.getSqlTemplate(), schema, params, instance.getDbType());
        // 严格二次只读 AST 拦截，确保参数替换后依然为合法单条只读语句
        SqlQueryService.validateReadOnlySql(renderedSql, false, instance.getDbType());

        Integer limit = req != null ? parseInt(req.get("limit")) : null;
        Integer page = req != null ? parseInt(req.get("page")) : null;
        Integer pageSize = req != null ? parseInt(req.get("pageSize")) : null;

        SqlQueryResult result = sqlQueryService.executeQuery(
                query.getInstanceId(), query.getDbName(), renderedSql, limit, page, pageSize);

        int nextCount = (query.getRunCount() != null ? query.getRunCount() : 0) + 1;
        query.setRunCount(nextCount);
        query.setUpdatedAt(nowDate());
        teamSharedQueryMapper.updateById(query);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryId", query.getId());
        out.put("title", query.getTitle());
        out.put("renderedSql", renderedSql);
        out.put("runCount", nextCount);
        out.put("result", result);
        if (result != null) {
            out.put("success", result.isSuccess());
            out.put("columns", result.getColumns());
            out.put("rows", result.getRows());
            out.put("maskedColumns", result.getMaskedColumns());
            out.put("totalRows", result.getTotalRows());
            out.put("durationMs", result.getDurationMs());
            out.put("errorMessage", result.getErrorMessage());
        }
        return out;
    }

    public Map<String, Object> generatePermalink(SysUser user, Long id, Integer ttlHours) {
        requireUser(user);
        TeamSharedQuery query = requireTeamQueryAccess(user, id);
        int effectiveTtl = (ttlHours == null || ttlHours <= 0)
                ? DEFAULT_PERMALINK_TTL_HOURS
                : Math.min(ttlHours, MAX_PERMALINK_TTL_HOURS);

        String code = "pq_" + randomAlnum(12);
        Date now = nowDate();
        Date expiresAt = new Date(now.getTime() + effectiveTtl * 3600_000L);

        query.setPermalinkCode(code);
        query.setPermalinkExpiresAt(expiresAt);
        query.setUpdatedAt(now);
        teamSharedQueryMapper.updateById(query);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryId", query.getId());
        out.put("title", query.getTitle());
        out.put("permalinkCode", code);
        out.put("expiresAt", expiresAt);
        out.put("ttlHours", effectiveTtl);
        out.put("sharePath", "/query?permalink=" + code);
        return out;
    }

    public Map<String, Object> resolvePermalink(SysUser user, String code) {
        requireUser(user);
        if (code == null || code.isBlank()) {
            throw new BusinessException("A0400", "排障短链码不能为空");
        }
        String tenantId = currentTenant(user);
        TeamSharedQuery query = teamSharedQueryMapper.selectOne(new QueryWrapper<TeamSharedQuery>()
                .eq("tenant_id", tenantId)
                .eq("permalink_code", code.trim())
                .last("LIMIT 1"));
        if (query == null || !tenantId.equals(normTenant(query.getTenantId()))) {
            throw new BusinessException("A0404", "共享查询短链不存在或无权访问");
        }
        Date now = nowDate();
        if (query.getPermalinkExpiresAt() == null || query.getPermalinkExpiresAt().before(now)) {
            throw new BusinessException("A0410", "该内网排障短链已过期，请联系创建人重新生成");
        }
        // 登录态下严格校验资源组与实例访问权限
        canUserAccessTeamQuery(query, user, true);
        return toTeamQueryView(query);
    }

    // =========================================================================
    // 参数化模板解析与安全替换核心算法（纯函数，便于单测）
    // =========================================================================

    /**
     * 从 SQL 模板中提取所有命名参数（:param_name），自动忽略字符串字面量、SQL 注释及 :: 类型转换。
     */
    public static List<Map<String, Object>> extractParamsFromTemplate(String sqlTemplate,
                                                                      List<Map<String, Object>> overrides) {
        Map<String, Map<String, Object>> overrideMap = new LinkedHashMap<>();
        if (overrides != null) {
            for (Map<String, Object> ov : overrides) {
                if (ov != null && ov.get("name") != null) {
                    overrideMap.put(String.valueOf(ov.get("name")).trim(), ov);
                }
            }
        }

        LinkedHashSet<String> foundNames = new LinkedHashSet<>();
        if (sqlTemplate != null) {
            scanTemplateTokens(sqlTemplate, (name, sb) -> foundNames.add(name));
        }

        List<Map<String, Object>> schema = new ArrayList<>();
        for (String name : foundNames) {
            Map<String, Object> ov = overrideMap.get(name);
            Map<String, Object> def = new LinkedHashMap<>();
            def.put("name", name);
            def.put("label", ov != null && ov.get("label") != null && !String.valueOf(ov.get("label")).isBlank()
                    ? String.valueOf(ov.get("label")).trim() : name);
            String inferredType = inferParamType(name);
            String type = ov != null && ov.get("type") != null && !String.valueOf(ov.get("type")).isBlank()
                    ? String.valueOf(ov.get("type")).trim().toUpperCase(Locale.ROOT)
                    : inferredType;
            def.put("type", type);
            boolean required = ov == null || ov.get("required") == null || Boolean.parseBoolean(String.valueOf(ov.get("required")));
            def.put("required", required);
            if (ov != null && ov.get("defaultValue") != null) {
                def.put("defaultValue", ov.get("defaultValue"));
            }
            if (ov != null && ov.get("description") != null) {
                def.put("description", String.valueOf(ov.get("description")).trim());
            }
            schema.add(def);
        }
        return schema;
    }

    /**
     * 单遍词法扫描安全参数替换（类型强校验 + 引号与反斜杠转义，杜绝 SQL 注入与二次替换）。
     */
    public static String renderParameterizedSql(String sqlTemplate,
                                                List<Map<String, Object>> schema,
                                                Map<String, Object> suppliedParams,
                                                String dbType) {
        if (sqlTemplate == null || sqlTemplate.isBlank()) {
            throw new BusinessException("A0400", "SQL 查询模板不能为空");
        }
        Map<String, Map<String, Object>> schemaMap = new LinkedHashMap<>();
        if (schema != null) {
            for (Map<String, Object> item : schema) {
                if (item != null && item.get("name") != null) {
                    schemaMap.put(String.valueOf(item.get("name")).trim(), item);
                }
            }
        }
        Map<String, Object> values = suppliedParams != null ? suppliedParams : Collections.emptyMap();
        boolean mysqlFamily = isMysqlFamily(dbType);

        StringBuilder out = new StringBuilder(sqlTemplate.length() + 64);
        scanTemplateTokens(sqlTemplate, (name, target) -> {
            Map<String, Object> def = schemaMap.get(name);
            Object val = values.containsKey(name) ? values.get(name)
                    : (def != null ? def.get("defaultValue") : null);
            boolean required = def == null || def.get("required") == null || Boolean.parseBoolean(String.valueOf(def.get("required")));
            if (val == null || String.valueOf(val).trim().isEmpty()) {
                if (required) {
                    throw new BusinessException("A0400", "缺少必填查询参数：:" + name);
                }
                target.append("NULL");
                return;
            }
            String type = def != null && def.get("type") != null
                    ? String.valueOf(def.get("type")).trim().toUpperCase(Locale.ROOT)
                    : inferParamType(name);
            target.append(formatSafeSqlLiteral(name, val, type, mysqlFamily));
        }, out);
        return out.toString();
    }

    private static String formatSafeSqlLiteral(String name, Object rawVal, String type, boolean mysqlFamily) {
        String s = String.valueOf(rawVal);
        if (s.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "查询参数 [:" + name + "] 包含非法空字节字符");
        }
        if (s.length() > MAX_PARAM_VALUE_LEN) {
            throw new BusinessException("A0400", "查询参数 [:" + name + "] 长度超过上限 " + MAX_PARAM_VALUE_LEN);
        }
        if ("NUMBER".equals(type) || "INTEGER".equals(type) || "INT".equals(type) || "DECIMAL".equals(type)) {
            String trimmed = s.trim();
            if (!NUMBER_LITERAL_PATTERN.matcher(trimmed).matches() || trimmed.length() > 38) {
                throw new BusinessException("A0400", "数值参数 [:" + name + "] 仅允许合法数字");
            }
            return trimmed;
        }
        if ("BOOLEAN".equals(type)) {
            String lower = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(lower) || "1".equals(lower)) return "TRUE";
            if ("false".equals(lower) || "0".equals(lower)) return "FALSE";
            throw new BusinessException("A0400", "布尔参数 [:" + name + "] 仅允许 true / false");
        }
        String escaped = mysqlFamily
                ? s.replace("\\", "\\\\").replace("'", "''")
                : s.replace("'", "''");
        return "'" + escaped + "'";
    }

    @FunctionalInterface
    private interface ParamConsumer {
        void accept(String paramName, StringBuilder output);
    }

    private static void scanTemplateTokens(String sql, ParamConsumer onParam) {
        scanTemplateTokens(sql, onParam, null);
    }

    private static void scanTemplateTokens(String sql, ParamConsumer onParam, StringBuilder output) {
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            // 单行注释 --
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && sql.charAt(i) != '\n') i++;
                if (output != null) output.append(sql, start, i);
                continue;
            }
            // 单行注释 #
            if (c == '#') {
                int start = i;
                i++;
                while (i < len && sql.charAt(i) != '\n') i++;
                if (output != null) output.append(sql, start, i);
                continue;
            }
            // 块注释 /* ... */
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                if (output != null) output.append(sql, start, i);
                continue;
            }
            // 单引号 / 双引号 / 反引号字面量或标识符
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                int start = i;
                i++;
                while (i < len) {
                    char ch = sql.charAt(i);
                    if (ch == '\\' && quote != '`' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == quote) {
                        if (i + 1 < len && sql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                if (output != null) output.append(sql, start, i);
                continue;
            }
            // 类型转换 :: 跳过
            if (c == ':' && i + 1 < len && sql.charAt(i + 1) == ':') {
                if (output != null) output.append("::");
                i += 2;
                continue;
            }
            // 命名参数 :paramName
            if (c == ':' && i + 1 < len && isParamStart(sql.charAt(i + 1))
                    && (i == 0 || !isParamPart(sql.charAt(i - 1)))) {
                int start = i + 1;
                int end = start + 1;
                while (end < len && isParamPart(sql.charAt(end))) {
                    end++;
                }
                String name = sql.substring(start, end);
                onParam.accept(name, output);
                i = end;
                continue;
            }
            if (output != null) output.append(c);
            i++;
        }
    }

    private static boolean isParamStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isParamPart(char c) {
        return isParamStart(c) || (c >= '0' && c <= '9');
    }

    private static String inferParamType(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("id") || lower.endsWith("_id") || lower.endsWith("limit")
                || lower.endsWith("_count") || lower.endsWith("_num") || lower.equals("offset")) {
            return "NUMBER";
        }
        if (lower.startsWith("is_") || lower.startsWith("has_")) {
            return "BOOLEAN";
        }
        return "STRING";
    }

    private static boolean isMysqlFamily(String dbType) {
        if (dbType == null || dbType.isBlank()) return true;
        String lower = dbType.trim().toLowerCase(Locale.ROOT);
        return lower.contains("mysql") || lower.contains("tidb") || lower.contains("oceanbase") || lower.contains("mariadb");
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private SqlTicket requireTicketAccess(SysUser user, Long ticketId) {
        if (ticketId == null) {
            throw new BusinessException("A0400", "工单 ID 不能为空");
        }
        SqlTicket ticket = sqlTicketMapper.selectById(ticketId);
        if (ticket == null || !currentTenant(user).equals(normTenant(ticket.getTenantId()))) {
            throw new BusinessException("A0404", "目标变更工单不存在或无权访问");
        }
        if (ticket.getInstanceId() != null) {
            dbInstanceService.requireInstanceAccess(ticket.getInstanceId(), user);
        }
        return ticket;
    }

    private OnlineDdlControlState findControlStateByTicket(Long ticketId, String tenantId) {
        return ddlControlStateMapper.selectOne(new QueryWrapper<OnlineDdlControlState>()
                .eq("tenant_id", tenantId)
                .eq("ticket_id", ticketId)
                .last("LIMIT 1"));
    }

    private OnlineDdlControlState loadOrInitState(SqlTicket ticket, DbInstance inst, String dbName, String tableName) {
        String tenantId = normTenant(ticket.getTenantId());
        OnlineDdlControlState existing = findControlStateByTicket(ticket.getId(), tenantId);
        if (existing != null) {
            if ((existing.getTableName() == null || existing.getTableName().isBlank()) && tableName != null && !tableName.isBlank()) {
                existing.setTableName(tableName);
            }
            return existing;
        }
        return buildDefaultState(ticket, dbName, tableName);
    }

    private OnlineDdlControlState buildDefaultState(SqlTicket ticket, String overrideDb, String overrideTable) {
        String dbName = (overrideDb != null && !overrideDb.isBlank()) ? overrideDb : ticket.getDbName();
        String tableName = overrideTable;
        if ((tableName == null || tableName.isBlank()) && sqlTicketDetailMapper != null) {
            try {
                SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(new QueryWrapper<SqlTicketDetail>()
                        .eq("ticket_id", ticket.getId()).last("LIMIT 1"));
                if (detail != null && detail.getSqlText() != null) {
                    OnlineDdlExecutorService.ParsedAlter parsed =
                            OnlineDdlExecutorService.parseAlterTable(detail.getSqlText(), dbName);
                    if (parsed != null) {
                        tableName = parsed.table();
                    }
                }
            } catch (Exception ignored) {
            }
        }
        String initialPhase = "PREPARING";
        int initialProgress = 0;
        if ("EXECUTING".equalsIgnoreCase(ticket.getStatus())) {
            initialPhase = "COPYING";
            initialProgress = 30;
        } else if ("EXECUTED".equalsIgnoreCase(ticket.getStatus())) {
            initialPhase = "COMPLETED";
            initialProgress = 100;
        }
        return OnlineDdlControlState.builder()
                .tenantId(normTenant(ticket.getTenantId()))
                .ticketId(ticket.getId())
                .instanceId(ticket.getInstanceId() != null ? ticket.getInstanceId() : 0L)
                .dbName(dbName)
                .tableName(tableName)
                .phase(initialPhase)
                .chunkSize(DEFAULT_CHUNK_SIZE)
                .maxLagSec(DEFAULT_MAX_LAG_SEC)
                .requireManualCutover(1)
                .diskCheckPassed(1)
                .progressPct(initialProgress)
                .detailJson("{}")
                .updatedAt(nowDate())
                .build();
    }

    private void saveOrUpdateControlState(OnlineDdlControlState state) {
        if (state.getId() == null) {
            ddlControlStateMapper.insert(state);
        } else {
            ddlControlStateMapper.updateById(state);
        }
    }

    private Map<String, Object> toControlStateView(OnlineDdlControlState state, SqlTicket ticket) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", state.getId());
        m.put("ticketId", state.getTicketId());
        m.put("instanceId", state.getInstanceId());
        m.put("dbName", state.getDbName());
        m.put("tableName", state.getTableName());
        m.put("phase", state.getPhase());
        m.put("chunkSize", state.getChunkSize() != null ? state.getChunkSize() : DEFAULT_CHUNK_SIZE);
        m.put("maxLagSec", state.getMaxLagSec() != null ? state.getMaxLagSec() : DEFAULT_MAX_LAG_SEC);
        m.put("requireManualCutover", Integer.valueOf(1).equals(state.getRequireManualCutover()));
        m.put("cutoverApprovedBy", state.getCutoverApprovedBy());
        m.put("diskCheckPassed", !Integer.valueOf(0).equals(state.getDiskCheckPassed()));
        m.put("progressPct", state.getProgressPct() != null ? state.getProgressPct() : 0);
        m.put("detail", parseDetailMap(state.getDetailJson()));
        m.put("updatedAt", state.getUpdatedAt());
        if (ticket != null) {
            m.put("ticketStatus", ticket.getStatus());
        }
        return m;
    }

    private record TableSizeProbe(double sizeMb, long estimatedRows, boolean probed, String note) {
    }

    private record TablespaceFreeProbe(double freeDiskMb, double tablespaceFreeMb, boolean diskFreeProbed, String source) {
    }

    private OnlineDdlExecutorService.GhostControlOptions resolveGhostControlOptions(Long ticketId, Map<String, Object> detail) {
        OnlineDdlExecutorService.GhostControlOptions registered = onlineDdlExecutorService != null
                ? onlineDdlExecutorService.getTicketControl(ticketId) : null;
        if (registered != null) {
            return registered;
        }
        if (detail == null || detail.isEmpty()) {
            return null;
        }
        String sock = detail.get("serveSocketFile") != null ? String.valueOf(detail.get("serveSocketFile")).trim() : null;
        Integer tcpPort = detail.get("serveTcpPort") instanceof Number n ? n.intValue() : null;
        String postpone = detail.get("postponeCutOverFlagFile") != null ? String.valueOf(detail.get("postponeCutOverFlagFile")).trim() : null;
        String throttle = detail.get("throttleFlagFile") != null ? String.valueOf(detail.get("throttleFlagFile")).trim() : null;
        if ((sock == null || sock.isEmpty()) && (tcpPort == null || tcpPort <= 0)
                && (postpone == null || postpone.isEmpty()) && (throttle == null || throttle.isEmpty())) {
            return null;
        }
        return OnlineDdlExecutorService.GhostControlOptions.builder()
                .serveSocketFile(sock)
                .serveTcpPort(tcpPort)
                .postponeCutOverFlagFile(postpone)
                .throttleFlagFile(throttle)
                .build();
    }

    private String probeDbVersionFromLiveDb(DbInstance instance, String dbType) {
        if (targetDataSourceManager == null || instance == null || instance.getJdbcUrl() == null || instance.getJdbcUrl().isBlank()) {
            return "";
        }
        String pwd = dbInstanceService.resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, instance.getJdbcUrl(), instance.getUsername(), pwd, 5);
             Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(5);
            String sql = ("oracle".equalsIgnoreCase(dbType) || "dameng".equalsIgnoreCase(dbType))
                    ? "SELECT BANNER FROM v$version WHERE ROWNUM = 1"
                    : "SELECT VERSION()";
            try (ResultSet rs = stmt.executeQuery(sql)) {
                if (rs.next()) {
                    String v = rs.getString(1);
                    return v != null ? v.trim() : "";
                }
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private TablespaceFreeProbe probeTablespaceFreeSpaceFromLiveDb(DbInstance instance, String dbType, String dbName) {
        if (targetDataSourceManager == null || instance == null || instance.getJdbcUrl() == null || instance.getJdbcUrl().isBlank()) {
            return new TablespaceFreeProbe(0.0d, 0.0d, false, "UNCONNECTED");
        }
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
        String pwd = dbInstanceService.resolvePassword(instance);
        double tsFreeMb = 0.0d;
        double diskFreeMb = 0.0d;
        boolean diskProbed = false;
        String source = "TABLESPACE_PROBE";

        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), pwd, 8)) {
            if (isMysqlFamily(dbType)) {
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(5);
                    try (ResultSet rs = st.executeQuery(
                            "SELECT COALESCE(SUM(FREE_EXTENTS * EXTENT_SIZE), 0) AS free_bytes FROM information_schema.FILES")) {
                        if (rs.next()) {
                            tsFreeMb = round2(rs.getLong(1) / (1024.0d * 1024.0d));
                        }
                    }
                } catch (Exception ignored) {
                }
                if (tsFreeMb <= 0.0d) {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "SELECT COALESCE(SUM(DATA_FREE), 0) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ?")) {
                        ps.setString(1, dbName);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                tsFreeMb = round2(rs.getLong(1) / (1024.0d * 1024.0d));
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
                // 本机回环实例进一步探测 datadir 宿主机真实剩余磁盘空间
                String host = instance.getHost() != null ? instance.getHost().trim().toLowerCase(Locale.ROOT) : "";
                if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
                    try (Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("SELECT @@datadir")) {
                        if (rs.next()) {
                            String dir = rs.getString(1);
                            if (dir != null && !dir.isBlank()) {
                                Path p = Path.of(dir.trim());
                                if (Files.exists(p)) {
                                    long usable = Files.getFileStore(p).getUsableSpace();
                                    if (usable > 0) {
                                        diskFreeMb = round2(usable / (1024.0d * 1024.0d));
                                        diskProbed = true;
                                        source = "LOCAL_DATADIR_FILESTORE";
                                    }
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            } else if ("postgresql".equalsIgnoreCase(dbType) || "postgres".equalsIgnoreCase(dbType)
                    || "opengauss".equalsIgnoreCase(dbType) || "kingbase".equalsIgnoreCase(dbType)) {
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(5);
                    try (ResultSet rs = st.executeQuery(
                            "SELECT COALESCE(SUM(n_dead_tup), 0) AS dead_tups, pg_database_size(current_database()) AS db_bytes FROM pg_stat_user_tables")) {
                        if (rs.next()) {
                            long dbBytes = rs.getLong("db_bytes");
                            tsFreeMb = round2(dbBytes / (1024.0d * 1024.0d) * 0.1d);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            log.debug("[OnlineDDL] 探测表空间剩余容量跳过: {}", e.getMessage());
        }
        return new TablespaceFreeProbe(diskFreeMb, tsFreeMb, diskProbed, source);
    }

    private TableSizeProbe probeTableSizeFromLiveDb(DbInstance instance, String dbType, String dbName, String tableName) {
        if (targetDataSourceManager == null || instance == null || instance.getJdbcUrl() == null || instance.getJdbcUrl().isBlank()) {
            return new TableSizeProbe(0.0d, 0L, false, "连接配置未提供");
        }
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), dbName);
        String pwd = dbInstanceService.resolvePassword(instance);
        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(), pwd, 8)) {
            if (isMysqlFamily(dbType)) {
                String sql = "SELECT COALESCE(DATA_LENGTH, 0) + COALESCE(INDEX_LENGTH, 0) AS total_bytes, "
                        + "COALESCE(TABLE_ROWS, 0) AS est_rows "
                        + "FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, dbName);
                    ps.setString(2, tableName);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            double sizeMb = rs.getLong("total_bytes") / (1024.0d * 1024.0d);
                            long rows = rs.getLong("est_rows");
                            return new TableSizeProbe(round2(sizeMb), rows, true, "ok");
                        }
                    }
                }
            } else if ("postgresql".equalsIgnoreCase(dbType) || "opengauss".equalsIgnoreCase(dbType) || "kingbase".equalsIgnoreCase(dbType)) {
                String sql = "SELECT pg_total_relation_size(c.oid) AS total_bytes, COALESCE(c.reltuples, 0)::bigint AS est_rows "
                        + "FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace "
                        + "WHERE n.nspname = ? AND c.relname = ?";
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, dbName.isEmpty() ? "public" : dbName);
                    ps.setString(2, tableName);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (rs.next()) {
                            double sizeMb = rs.getLong("total_bytes") / (1024.0d * 1024.0d);
                            long rows = rs.getLong("est_rows");
                            return new TableSizeProbe(round2(sizeMb), rows, true, "ok");
                        }
                    }
                }
            }
            return new TableSizeProbe(0.0d, 0L, false, "未匹配到目标表统计信息");
        } catch (Exception e) {
            log.debug("[OnlineDDL] 探测表体积失败 ({}.{}): {}", dbName, tableName, e.getMessage());
            return new TableSizeProbe(0.0d, 0L, false, "实时连接探测不可用");
        }
    }

    private TeamSharedQuery requireTeamQueryAccess(SysUser user, Long id) {
        if (id == null) {
            throw new BusinessException("A0400", "共享查询 ID 不能为空");
        }
        TeamSharedQuery q = teamSharedQueryMapper.selectById(id);
        if (q == null || !currentTenant(user).equals(normTenant(q.getTenantId()))) {
            throw new BusinessException("A0404", "共享查询不存在或无权访问");
        }
        canUserAccessTeamQuery(q, user, true);
        return q;
    }

    private boolean canUserAccessTeamQuery(TeamSharedQuery q, SysUser user, boolean throwOnDeny) {
        if (q == null || user == null) {
            if (throwOnDeny) throw new BusinessException("A0403", "无权访问该共享查询");
            return false;
        }
        if (!currentTenant(user).equals(normTenant(q.getTenantId()))) {
            if (throwOnDeny) throw new BusinessException("A0404", "共享查询不存在或无权访问");
            return false;
        }
        if (isPrivilegedViewer(user)) {
            return true;
        }
        if (q.getInstanceId() != null) {
            DbInstance inst = dbInstanceMapper != null ? dbInstanceMapper.selectById(q.getInstanceId()) : null;
            if (inst != null && !dbInstanceService.canUserAccessInstance(inst, user)) {
                if (throwOnDeny) throw new BusinessException("A0301", "权限不足：您无权访问该共享查询绑定的数据库实例");
                return false;
            }
        }
        if (q.getCreatedBy() != null && q.getCreatedBy().equals(user.getId())) {
            return true;
        }
        if (q.getResourceGroupId() != null) {
            return enforceResourceGroupMembership(q.getResourceGroupId(), user, throwOnDeny);
        }
        return true;
    }

    private boolean enforceResourceGroupMembership(Long resourceGroupId, SysUser user, boolean throwOnDeny) {
        if (resourceGroupId == null || isPrivilegedViewer(user)) {
            return true;
        }
        ResourceGroup rg = resourceGroupMapper != null ? resourceGroupMapper.selectById(resourceGroupId) : null;
        if (rg == null) {
            if (throwOnDeny) throw new BusinessException("A0301", "目标业务资源组不存在或无权访问");
            return false;
        }
        if (!currentTenant(user).equals(normTenant(rg.getTenantId()))) {
            if (throwOnDeny) throw new BusinessException("A0301", "跨租户资源组访问已拒绝");
            return false;
        }
        List<String> userGroups = parseUserResourceGroups(user);
        for (String ug : userGroups) {
            if (GLOBAL_GROUP_WILDCARDS.contains(ug) || ug.equalsIgnoreCase(rg.getGroupName())) {
                return true;
            }
        }
        if (throwOnDeny) {
            throw new BusinessException("A0301", "权限不足：您不属于共享查询所属的业务资源组【" + rg.getGroupName() + "】");
        }
        return false;
    }

    private boolean canUserEditTeamQuery(TeamSharedQuery q, SysUser user) {
        if (user == null || q == null) return false;
        if (hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA")) return true;
        return user.getId() != null && user.getId().equals(q.getCreatedBy());
    }

    private boolean isPrivilegedViewer(SysUser user) {
        return hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "AUDITOR");
    }

    private boolean hasCutoverRole(SysUser user) {
        return hasAnyRole(user, "ADMIN", "SUPER_ADMIN", "DBA", "DEV_LEAD");
    }

    private boolean hasAnyRole(SysUser user, String... roles) {
        if (user == null || user.getRole() == null || user.getRole().isBlank()) return false;
        List<String> parsed = userDisplayNameService != null
                ? userDisplayNameService.parseRoles(user.getRole())
                : Arrays.asList(user.getRole().split("[,\\[\\]\\s\"']+"));
        for (String r : parsed) {
            if (r == null) continue;
            String norm = r.trim().toUpperCase(Locale.ROOT);
            for (String allowed : roles) {
                if (norm.equals(allowed)) return true;
            }
        }
        return false;
    }

    private List<String> parseUserResourceGroups(SysUser user) {
        if (user == null || user.getResourceGroup() == null || user.getResourceGroup().isBlank()) {
            return Collections.emptyList();
        }
        if (userDisplayNameService != null) {
            return userDisplayNameService.parseResourceGroups(user.getResourceGroup());
        }
        String cleaned = user.getResourceGroup().trim();
        if (cleaned.startsWith("[") && cleaned.endsWith("]")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1);
        }
        List<String> list = new ArrayList<>();
        for (String part : cleaned.split("[,，]")) {
            String item = part.replace("\"", "").replace("'", "").trim();
            if (!item.isEmpty()) list.add(item);
        }
        return list;
    }

    private Map<String, Object> toTeamQueryView(TeamSharedQuery q) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", q.getId());
        m.put("title", q.getTitle());
        m.put("description", q.getDescription());
        m.put("resourceGroupId", q.getResourceGroupId());
        if (q.getResourceGroupId() != null && resourceGroupMapper != null) {
            ResourceGroup rg = resourceGroupMapper.selectById(q.getResourceGroupId());
            if (rg != null) m.put("resourceGroupName", rg.getGroupName());
        }
        m.put("instanceId", q.getInstanceId());
        if (q.getInstanceId() != null && dbInstanceMapper != null) {
            DbInstance inst = dbInstanceMapper.selectById(q.getInstanceId());
            if (inst != null) {
                m.put("instanceName", inst.getName());
                m.put("dbType", inst.getDbType());
                m.put("env", inst.getEnv());
            }
        }
        m.put("dbName", q.getDbName());
        m.put("sqlTemplate", q.getSqlTemplate());
        m.put("paramsSchemaJson", q.getParamsSchemaJson());
        m.put("paramsSchema", parseParamsSchema(q.getParamsSchemaJson()));
        m.put("tags", q.getTags());
        m.put("permalinkCode", q.getPermalinkCode());
        m.put("permalinkExpiresAt", q.getPermalinkExpiresAt());
        boolean active = q.getPermalinkCode() != null && !q.getPermalinkCode().isBlank()
                && q.getPermalinkExpiresAt() != null && q.getPermalinkExpiresAt().after(nowDate());
        m.put("permalinkActive", active);
        if (active) {
            m.put("sharePath", "/query?permalink=" + q.getPermalinkCode());
        }
        m.put("runCount", q.getRunCount() != null ? q.getRunCount() : 0);
        m.put("createdBy", q.getCreatedBy());
        m.put("createdByName", q.getCreatedByName());
        m.put("createdAt", q.getCreatedAt());
        m.put("updatedAt", q.getUpdatedAt());
        return m;
    }

    private List<Map<String, Object>> parseParamsSchema(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> parseDetailMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    private void appendAuditEvent(Map<String, Object> detail, String action, String operator, String message) {
        List<Map<String, Object>> events;
        if (detail.get("events") instanceof List<?> existing) {
            events = new ArrayList<>();
            for (Object o : existing) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    events.add(copy);
                }
            }
        } else {
            events = new ArrayList<>();
        }
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("action", action);
        ev.put("operator", operator);
        ev.put("message", message);
        ev.put("at", nowDate().getTime());
        events.add(ev);
        if (events.size() > 30) {
            events = events.subList(events.size() - 30, events.size());
        }
        detail.put("events", events);
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static boolean isTerminalPhase(String phase) {
        if (phase == null) return false;
        String p = phase.toUpperCase(Locale.ROOT);
        return "COMPLETED".equals(p) || "ABORTED".equals(p) || "FAILED".equals(p);
    }

    private static String randomAlnum(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(PERMALINK_ALPHABET.charAt(SECURE_RANDOM.nextInt(PERMALINK_ALPHABET.length())));
        }
        return sb.toString();
    }

    private Date nowDate() {
        return Date.from(clock.instant());
    }

    private static void requireUser(SysUser user) {
        if (user == null) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String currentTenant(SysUser user) {
        String ctx = TenantContextHolder.getTenantId();
        if (ctx != null && !ctx.isBlank()) return ctx.trim();
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return "1";
    }

    private static String normTenant(String tenantId) {
        return (tenantId != null && !tenantId.isBlank()) ? tenantId.trim() : "1";
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static Long parseLong(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "无效的数字参数: " + s);
        }
    }

    private static Integer parseInt(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return null;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "无效的整数参数: " + s);
        }
    }

    private static Double parseDouble(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("A0400", "无效的数值参数: " + s);
        }
    }

    private static double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
