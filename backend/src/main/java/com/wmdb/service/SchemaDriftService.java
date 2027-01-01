package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.schemacompare.SchemaDiff;
import com.wmdb.schemacompare.SchemaDiffer;
import com.wmdb.schemacompare.SchemaLoader;
import com.wmdb.schemacompare.SchemaModel;
import com.wmdb.schemacompare.SyncDdlGenerator;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 表结构漂移检测、自动工单溯源与告警修复服务（F13 + Polish #4）
 * <p>
 * 采集目标实例/数据库的表结构基线快照并持久化，支持手动立即巡检与后台定时巡检：
 * 1. 自动比对线上实时结构与基线差异并生成基线修复 DDL；
 * 2. 自动关联近期目标 (instanceId, dbName) 已执行变更工单，精准标记漂移来源
 *    （AUTHORIZED_TICKET 合法工单变更 vs OUT_OF_BAND_UNAUTHORIZED 计划外私改漂移）；
 * 3. 对 OUT_OF_BAND_UNAUTHORIZED 触发企业 IM 告警推送（异常完全隔离不中断巡检）；
 * 4. 支持一键接受当前结构为新基线与一键生成带同步修复 SQL 的修复工单。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaDriftService {

    public static final String ORIGIN_NO_DRIFT = "NO_DRIFT";
    public static final String ORIGIN_AUTHORIZED_TICKET = "AUTHORIZED_TICKET";
    public static final String ORIGIN_OUT_OF_BAND = "OUT_OF_BAND_UNAUTHORIZED";

    private static final Pattern ORIGIN_TAG_PATTERN = Pattern.compile("\\[漂移溯源:\\s*([A-Z_]+)(?:\\s*\\|[^\\]]*)?\\]");
    private static final Pattern TICKET_IDS_PATTERN = Pattern.compile("关联工单:\\s*([#\\d,\\s]+)");
    private static final Pattern DDL_KEYWORD_PATTERN = Pattern.compile(
            "(?i)\\b(ALTER\\s+TABLE|CREATE\\s+TABLE|DROP\\s+TABLE|RENAME\\s+TABLE|CREATE\\s+(?:UNIQUE\\s+)?INDEX|DROP\\s+INDEX|TRUNCATE\\s+TABLE)\\b");
    private static final Set<String> NON_SCHEMA_TICKET_TYPES = Set.of("DATA_EXPORT", "PERMISSION", "ACCOUNT");
    private static final DateTimeFormatter TICKET_TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long TICKET_MATCH_GRACE_MS = 5 * 60_000L;
    private static final long DEFAULT_LOOKBACK_MS = 72L * 3600_000L;

    private final SchemaBaselineMapper baselineMapper;
    private final SchemaDriftRecordMapper driftRecordMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private NotificationService notificationService;

    @Autowired(required = false)
    private NotificationConfigService notificationConfigService;

    @Autowired(required = false)
    private SqlTicketMapper sqlTicketMapper;

    @Autowired(required = false)
    private SqlTicketDetailMapper sqlTicketDetailMapper;

    @Autowired(required = false)
    private TicketService ticketService;

    @Value("${wmdb.schema-compare.max-tables:2000}")
    private int maxTables = 2000;

    @Value("${wmdb.schema-drift.enabled:true}")
    private boolean scheduledScanEnabled = true;

    public void setNotificationService(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    public void setNotificationConfigService(NotificationConfigService notificationConfigService) {
        this.notificationConfigService = notificationConfigService;
    }

    public void setSqlTicketMapper(SqlTicketMapper sqlTicketMapper) {
        this.sqlTicketMapper = sqlTicketMapper;
    }

    public void setSqlTicketDetailMapper(SqlTicketDetailMapper sqlTicketDetailMapper) {
        this.sqlTicketDetailMapper = sqlTicketDetailMapper;
    }

    public void setTicketService(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    public SchemaBaseline captureBaseline(SysUser user, Long instanceId, String dbName) {
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        if (NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType)) {
            throw new BusinessException("A0400", "暂不支持对非关系型引擎（" + dbType + "）采集表结构基线");
        }
        String safeDb = JdbcUrlSecurityValidator.validateDbName(dbName);
        if (safeDb.isEmpty()) {
            throw new BusinessException("A0400", "请选择目标数据库名称");
        }

        List<SchemaModel.Table> tables = loadLiveTables(instance, dbType, safeDb);
        String json;
        try {
            json = objectMapper.writeValueAsString(tables);
        } catch (Exception e) {
            throw new BusinessException("A0500", "序列化表结构基线快照失败：" + e.getMessage());
        }

        String tenantId = currentTenant();
        Date now = new Date();
        SchemaBaseline existing = baselineMapper.selectOne(new QueryWrapper<SchemaBaseline>()
                .eq("tenant_id", tenantId)
                .eq("instance_id", instance.getId())
                .eq("db_name", safeDb)
                .last("LIMIT 1"));

        if (existing != null) {
            existing.setInstanceName(instance.getName());
            existing.setSnapshotJson(json);
            existing.setTableCount(tables.size());
            existing.setCapturedBy(user != null ? user.getUsername() : "system");
            existing.setCapturedAt(now);
            baselineMapper.updateById(existing);
            return existing;
        }

        SchemaBaseline baseline = new SchemaBaseline();
        baseline.setTenantId(tenantId);
        baseline.setInstanceId(instance.getId());
        baseline.setInstanceName(instance.getName());
        baseline.setDbName(safeDb);
        baseline.setSnapshotJson(json);
        baseline.setTableCount(tables.size());
        baseline.setCapturedBy(user != null ? user.getUsername() : "system");
        baseline.setCapturedAt(now);
        baselineMapper.insert(baseline);
        return baseline;
    }

    public List<Map<String, Object>> listBaselines(SysUser user) {
        List<SchemaBaseline> baselines = baselineMapper.selectList(new QueryWrapper<SchemaBaseline>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("captured_at"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (SchemaBaseline b : baselines) {
            DbInstance inst = dbInstanceMapper.selectById(b.getInstanceId());
            if (inst != null && user != null && !dbInstanceService.canUserAccessInstance(inst, user)) {
                continue;
            }
            SchemaDriftRecord latest = driftRecordMapper.selectOne(new QueryWrapper<SchemaDriftRecord>()
                    .eq("baseline_id", b.getId())
                    .orderByDesc("checked_at")
                    .orderByDesc("id")
                    .last("LIMIT 1"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", b.getId());
            item.put("instanceId", b.getInstanceId());
            item.put("instanceName", b.getInstanceName());
            item.put("dbName", b.getDbName());
            item.put("tableCount", b.getTableCount());
            item.put("capturedBy", b.getCapturedBy());
            item.put("capturedAt", b.getCapturedAt());
            item.put("latestDrift", latest != null ? toDriftRecordView(latest, null, false) : null);
            out.add(item);
        }
        return out;
    }

    public void deleteBaseline(SysUser user, Long baselineId) {
        SchemaBaseline b = baselineMapper.selectById(baselineId);
        if (b == null || !currentTenant().equals(normTenant(b.getTenantId()))) return;
        dbInstanceService.requireInstanceAccess(b.getInstanceId(), user);
        driftRecordMapper.delete(new QueryWrapper<SchemaDriftRecord>().eq("baseline_id", baselineId));
        baselineMapper.deleteById(baselineId);
    }

    public Map<String, Object> checkBaselineNow(SysUser user, Long baselineId) {
        SchemaBaseline baseline = baselineMapper.selectById(baselineId);
        if (baseline == null || !currentTenant().equals(normTenant(baseline.getTenantId()))) {
            throw new BusinessException("A0404", "结构基线不存在: #" + baselineId);
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(baseline.getInstanceId(), user);
        DriftCheckOutcome outcome = runDriftComparison(baseline, instance, user != null ? user.getUsername() : "manual");
        return toDriftRecordView(outcome.record(), outcome.matchedTickets(), outcome.alertDispatched());
    }

    /**
     * 一键确认并接受当前线上表结构作为新基线（解除历史未处理漂移告警）
     */
    public Map<String, Object> acceptCurrentAsBaseline(SysUser user, Long baselineId, String reason) {
        SchemaBaseline baseline = baselineMapper.selectById(baselineId);
        if (baseline == null || !currentTenant().equals(normTenant(baseline.getTenantId()))) {
            throw new BusinessException("A0404", "结构基线不存在: #" + baselineId);
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(baseline.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        List<SchemaModel.Table> liveTables = loadLiveTables(instance, dbType, baseline.getDbName());
        String json;
        try {
            json = objectMapper.writeValueAsString(liveTables);
        } catch (Exception e) {
            throw new BusinessException("A0500", "序列化最新表结构快照失败：" + e.getMessage());
        }

        Date now = new Date();
        String operator = user != null ? user.getUsername() : "system";
        baseline.setInstanceName(instance.getName());
        baseline.setSnapshotJson(json);
        baseline.setTableCount(liveTables.size());
        baseline.setCapturedBy(operator);
        baseline.setCapturedAt(now);
        baselineMapper.updateById(baseline);

        // 写入一条已确认基线的清零巡检记录，使后续发布门禁与视图立即可见“无漂移”
        SchemaDriftRecord cleanRecord = new SchemaDriftRecord();
        cleanRecord.setTenantId(normTenant(baseline.getTenantId()));
        cleanRecord.setBaselineId(baseline.getId());
        cleanRecord.setInstanceId(baseline.getInstanceId());
        cleanRecord.setInstanceName(baseline.getInstanceName());
        cleanRecord.setDbName(baseline.getDbName());
        cleanRecord.setHasDrift(false);
        cleanRecord.setAddedTables(0);
        cleanRecord.setRemovedTables(0);
        cleanRecord.setModifiedTables(0);
        String note = (reason != null && !reason.isBlank()) ? ("（确认说明：" + reason.trim() + "）") : "";
        cleanRecord.setDiffSummary("[漂移溯源: NO_DRIFT] 已由 " + operator + " 确认并接受当前线上表结构为最新基线（共 "
                + liveTables.size() + " 张表）" + note);
        cleanRecord.setDiffDdl("");
        cleanRecord.setCheckedBy(operator + " (accept-current)");
        cleanRecord.setCheckedAt(now);
        driftRecordMapper.insert(cleanRecord);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", true);
        out.put("baseline", baseline);
        out.put("record", toDriftRecordView(cleanRecord, Collections.emptyList(), false));
        out.put("message", "已接受当前线上表结构作为最新基线（共 " + liveTables.size() + " 张表）");
        return out;
    }

    /**
     * 基于漂移巡检记录生成带同步修复 SQL 的预填/变更工单结果
     */
    public Map<String, Object> createRepairTicketFromRecord(SysUser user, Long recordId,
                                                            String customReason, Boolean prefillOnly) {
        if (recordId == null) {
            throw new BusinessException("A0400", "漂移巡检记录 ID 不能为空");
        }
        SchemaDriftRecord record = driftRecordMapper.selectById(recordId);
        if (record == null || !currentTenant().equals(normTenant(record.getTenantId()))) {
            throw new BusinessException("A0404", "表结构漂移记录不存在: #" + recordId);
        }
        dbInstanceService.requireInstanceAccess(record.getInstanceId(), user);
        if (!Boolean.TRUE.equals(record.getHasDrift()) || record.getDiffDdl() == null || record.getDiffDdl().isBlank()) {
            throw new BusinessException("A0400", "该巡检记录无结构漂移或未生成可执行的同步修复 SQL");
        }

        String repairSql = record.getDiffDdl().trim();
        String origin = parseDriftOrigin(record);
        String reason = (customReason != null && !customReason.isBlank())
                ? customReason.trim()
                : ("表结构漂移修复（记录 #" + record.getId() + " · " + originLabel(origin)
                + " · " + record.getInstanceName() + "/" + record.getDbName() + "）");

        Map<String, Object> prefill = new LinkedHashMap<>();
        prefill.put("instanceId", record.getInstanceId());
        prefill.put("instanceName", record.getInstanceName());
        prefill.put("dbName", record.getDbName());
        prefill.put("type", "DDL_CHANGE");
        prefill.put("reason", reason);
        prefill.put("sqlText", repairSql);
        prefill.put("driftRecordId", record.getId());
        prefill.put("driftOrigin", origin);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("recordId", record.getId());
        out.put("driftOrigin", origin);
        out.put("repairSql", repairSql);
        out.put("sqlText", repairSql);
        out.put("prefill", prefill);

        if (!Boolean.TRUE.equals(prefillOnly) && ticketService != null && user != null) {
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        user.getUsername(),
                        record.getInstanceId(),
                        record.getDbName(),
                        "DDL_CHANGE",
                        reason,
                        repairSql,
                        null,
                        null,
                        null,
                        null
                );
                out.put("mode", "CREATED");
                out.put("created", true);
                out.put("ticketId", ticket.getId());
                out.put("ticketStatus", ticket.getStatus());
                out.put("message", "已基于漂移同步修复 SQL 创建变更工单 #" + ticket.getId());
                return out;
            } catch (Exception ex) {
                log.info("[SchemaDrift] 漂移修复 SQL 自动建单被审核门禁拦截，降级返回工单预填数据: {}", ex.getMessage());
                out.put("fallbackReason", ex.getMessage());
            }
        }

        out.put("mode", "PREFILL");
        out.put("created", false);
        out.put("ticketId", null);
        out.put("message", "已生成携带同步修复 SQL 的变更工单预填数据，请在工单页复核后提交");
        return out;
    }

    public List<Map<String, Object>> listDriftRecords(SysUser user, Long baselineId, int limit) {
        QueryWrapper<SchemaDriftRecord> qw = new QueryWrapper<SchemaDriftRecord>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("checked_at")
                .orderByDesc("id")
                .last("LIMIT " + Math.max(1, Math.min(limit, 100)));
        if (baselineId != null) {
            qw.eq("baseline_id", baselineId);
        }
        List<SchemaDriftRecord> list = driftRecordMapper.selectList(qw);
        List<Map<String, Object>> filtered = new ArrayList<>();
        if (list != null) {
            for (SchemaDriftRecord r : list) {
                DbInstance inst = dbInstanceMapper.selectById(r.getInstanceId());
                if (inst == null || user == null || dbInstanceService.canUserAccessInstance(inst, user)) {
                    filtered.add(toDriftRecordView(r, null, false));
                }
            }
        }
        return filtered;
    }

    /**
     * 后台定时漂移巡检（默认每小时执行一次），带自动工单溯源与计划外漂移 IM 告警推送
     */
    @Scheduled(fixedDelayString = "${wmdb.schema-drift.scan-interval-ms:3600000}", initialDelay = 180000)
    public void scheduledDriftScan() {
        if (!scheduledScanEnabled) return;
        try {
            List<SchemaBaseline> baselines = baselineMapper.selectList(new QueryWrapper<SchemaBaseline>());
            if (baselines == null) return;
            for (SchemaBaseline b : baselines) {
                String prevTenant = TenantContextHolder.getTenantId();
                TenantContextHolder.setTenantId(normTenant(b.getTenantId()));
                try {
                    DbInstance inst = dbInstanceMapper.selectById(b.getInstanceId());
                    if (inst == null) continue;
                    DriftCheckOutcome outcome = runDriftComparison(b, inst, "scheduled-scanner");
                    if (Boolean.TRUE.equals(outcome.record().getHasDrift())) {
                        log.warn("[SchemaDrift] 检测到结构漂移：实例={} 库={} 来源={} 差异={}",
                                inst.getName(), b.getDbName(), outcome.driftOrigin(), outcome.record().getDiffSummary());
                    }
                } catch (Exception ex) {
                    log.debug("[SchemaDrift] 定时巡检基线 #{} 跳过: {}", b.getId(), ex.getMessage());
                } finally {
                    if (prevTenant != null) TenantContextHolder.setTenantId(prevTenant);
                    else TenantContextHolder.clear();
                }
            }
        } catch (Exception e) {
            log.debug("[SchemaDrift] 定时任务异常: {}", e.getMessage());
        }
    }

    /**
     * 核心漂移计算（保持既有静态签名兼容，便于单测直接调用）
     */
    public static SchemaDriftRecord evaluateDriftSnapshot(SchemaBaseline baseline,
                                                          List<SchemaModel.Table> baselineTables,
                                                          List<SchemaModel.Table> liveTables,
                                                          String dbType,
                                                          String checkedBy) {
        SchemaDiff diff = SchemaDiffer.compare(baselineTables, liveTables);
        SchemaDiff.Summary summary = diff.summary();
        boolean hasDrift = !diff.tables().isEmpty();

        StringBuilder summarySb = new StringBuilder();
        if (!hasDrift) {
            summarySb.append("线上表结构与基线完全一致（共 ").append(liveTables.size()).append(" 张表，无漂移）");
        } else {
            summarySb.append("检测到结构漂移：缺少基线表 ").append(summary.addedTables())
                    .append(" 张、线上多出未登记表 ").append(summary.removedTables())
                    .append(" 张、结构被修改表 ").append(summary.modifiedTables()).append(" 张。\n");
            for (SchemaDiff.TableDiff td : diff.tables()) {
                summarySb.append("- [").append(switch (td.type()) {
                    case ADDED -> "基线有/线上缺失";
                    case REMOVED -> "线上私自新增";
                    case MODIFIED -> "线上结构变更";
                }).append("] ").append(td.table());
                if (td.type() == SchemaDiff.ChangeType.MODIFIED) {
                    summarySb.append("（字段变更 ").append(td.columns().size())
                            .append(" 处，索引变更 ").append(td.indexes().size()).append(" 处")
                            .append(td.pkChanged() ? "，主键变更" : "")
                            .append(td.commentChanged() ? "，表注释变更" : "")
                            .append("）");
                }
                summarySb.append("\n");
            }
        }

        String diffDdl = "";
        if (hasDrift) {
            SqlDialect dialect = SqlDialect.of(dbType);
            List<SyncDdlGenerator.TableDdl> ddls = SyncDdlGenerator.generate(diff, dialect, false);
            String header = "-- Pacer 表结构漂移修复参考脚本（将线上结构恢复至基线）\n"
                    + "-- 实例：" + baseline.getInstanceName() + " / " + baseline.getDbName() + "\n"
                    + "-- 巡检时间：" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + "\n";
            diffDdl = ddls.isEmpty() ? "" : SyncDdlGenerator.toScript(ddls, header);
        }

        SchemaDriftRecord record = new SchemaDriftRecord();
        record.setTenantId(baseline.getTenantId() != null ? baseline.getTenantId() : "1");
        record.setBaselineId(baseline.getId());
        record.setInstanceId(baseline.getInstanceId());
        record.setInstanceName(baseline.getInstanceName());
        record.setDbName(baseline.getDbName());
        record.setHasDrift(hasDrift);
        record.setAddedTables(summary.addedTables());
        record.setRemovedTables(summary.removedTables());
        record.setModifiedTables(summary.modifiedTables());
        record.setDiffSummary(summarySb.toString().trim());
        record.setDiffDdl(diffDdl);
        record.setCheckedBy(checkedBy);
        record.setCheckedAt(new Date());
        return record;
    }

    /**
     * 关联近期目标 (instanceId, dbName) 已执行 SqlTicket，自动判定漂移来源
     */
    public DriftAttribution attributeDriftOrigin(SchemaBaseline baseline,
                                               SchemaDriftRecord record,
                                               Collection<String> driftedTables) {
        if (record == null || !Boolean.TRUE.equals(record.getHasDrift())) {
            return new DriftAttribution(ORIGIN_NO_DRIFT, Collections.emptyList());
        }
        if (sqlTicketMapper == null) {
            return new DriftAttribution(ORIGIN_OUT_OF_BAND, Collections.emptyList());
        }

        String tenantId = normTenant(baseline != null ? baseline.getTenantId() : record.getTenantId());
        Long instanceId = record.getInstanceId();
        String dbName = record.getDbName();
        long windowStartMs = (baseline != null && baseline.getCapturedAt() != null)
                ? (baseline.getCapturedAt().getTime() - TICKET_MATCH_GRACE_MS)
                : (System.currentTimeMillis() - DEFAULT_LOOKBACK_MS);

        List<SqlTicket> candidates;
        try {
            QueryWrapper<SqlTicket> qw = new QueryWrapper<SqlTicket>()
                    .eq("tenant_id", tenantId)
                    .eq("instance_id", instanceId)
                    .eq("status", "EXECUTED")
                    .orderByDesc("id")
                    .last("LIMIT 50");
            if (dbName != null && !dbName.isBlank()) {
                qw.eq("db_name", dbName);
            }
            candidates = sqlTicketMapper.selectList(qw);
        } catch (Exception e) {
            log.warn("[SchemaDrift] 查询近期已执行工单溯源失败，按计划外漂移处理: {}", e.getMessage());
            return new DriftAttribution(ORIGIN_OUT_OF_BAND, Collections.emptyList());
        }

        if (candidates == null || candidates.isEmpty()) {
            return new DriftAttribution(ORIGIN_OUT_OF_BAND, Collections.emptyList());
        }

        Set<String> lowerDriftedTables = new LinkedHashSet<>();
        if (driftedTables != null) {
            for (String t : driftedTables) {
                if (t != null && !t.isBlank()) {
                    lowerDriftedTables.add(t.trim().toLowerCase(Locale.ROOT));
                }
            }
        }

        List<SqlTicket> matched = new ArrayList<>();
        for (SqlTicket ticket : candidates) {
            if (ticket == null) continue;
            if (ticket.getType() != null && NON_SCHEMA_TICKET_TYPES.contains(ticket.getType().trim().toUpperCase(Locale.ROOT))) {
                continue;
            }
            Long ticketTimeMs = parseTicketCreateTimeMs(ticket.getCreateTime());
            if (ticketTimeMs != null && ticketTimeMs < windowStartMs) {
                continue;
            }
            if (ticketMatchesDrift(ticket, lowerDriftedTables)) {
                matched.add(ticket);
            }
        }

        String origin = matched.isEmpty() ? ORIGIN_OUT_OF_BAND : ORIGIN_AUTHORIZED_TICKET;
        return new DriftAttribution(origin, matched);
    }

    private boolean ticketMatchesDrift(SqlTicket ticket, Set<String> lowerDriftedTables) {
        String sqlText = null;
        if (sqlTicketDetailMapper != null && ticket.getId() != null) {
            try {
                SqlTicketDetail detail = sqlTicketDetailMapper.selectOne(
                        new QueryWrapper<SqlTicketDetail>().eq("ticket_id", ticket.getId()).last("LIMIT 1"));
                if (detail != null && detail.getSqlText() != null && !detail.getSqlText().isBlank()) {
                    sqlText = detail.getSqlText();
                }
            } catch (Exception ignored) {
            }
        }
        if (sqlText != null) {
            if (!DDL_KEYWORD_PATTERN.matcher(sqlText).find()) {
                return false;
            }
            if (lowerDriftedTables.isEmpty()) {
                return true;
            }
            String lowerSql = sqlText.toLowerCase(Locale.ROOT);
            for (String tbl : lowerDriftedTables) {
                if (Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(tbl) + "(?![a-z0-9_])").matcher(lowerSql).find()) {
                    return true;
                }
            }
            return false;
        }
        // 无详情正文时按已执行的变更类工单（DDL_CHANGE / SQL_AUDIT / DB_TABLE）匹配
        String type = ticket.getType() != null ? ticket.getType().trim().toUpperCase(Locale.ROOT) : "";
        return type.isEmpty() || "DDL_CHANGE".equals(type) || "SQL_AUDIT".equals(type) || "DB_TABLE".equals(type);
    }

    /**
     * 从持久化的漂移记录解析漂移来源（供历史记录查询与发布前漂移门禁复用）
     */
    public static String parseDriftOrigin(SchemaDriftRecord record) {
        if (record == null || !Boolean.TRUE.equals(record.getHasDrift())) {
            return ORIGIN_NO_DRIFT;
        }
        String summary = record.getDiffSummary();
        if (summary != null) {
            Matcher m = ORIGIN_TAG_PATTERN.matcher(summary);
            if (m.find()) {
                String tag = m.group(1);
                if (ORIGIN_AUTHORIZED_TICKET.equals(tag) || ORIGIN_OUT_OF_BAND.equals(tag) || ORIGIN_NO_DRIFT.equals(tag)) {
                    return tag;
                }
            }
        }
        // 历史未标记记录默认按计划外漂移处理（fail-closed）
        return ORIGIN_OUT_OF_BAND;
    }

    public static List<Long> parseMatchedTicketIds(SchemaDriftRecord record) {
        if (record == null || record.getDiffSummary() == null) return Collections.emptyList();
        Matcher m = TICKET_IDS_PATTERN.matcher(record.getDiffSummary());
        if (!m.find()) return Collections.emptyList();
        List<Long> ids = new ArrayList<>();
        for (String tok : m.group(1).split("[,\\s]+")) {
            String cleaned = tok.replace("#", "").trim();
            if (!cleaned.isEmpty()) {
                try {
                    ids.add(Long.parseLong(cleaned));
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return ids;
    }

    private DriftCheckOutcome runDriftComparison(SchemaBaseline baseline, DbInstance instance, String checkedBy) {
        List<SchemaModel.Table> baselineTables;
        try {
            baselineTables = objectMapper.readValue(baseline.getSnapshotJson(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException("A0500", "解析历史表结构基线快照失败：" + e.getMessage());
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        List<SchemaModel.Table> liveTables = loadLiveTables(instance, dbType, baseline.getDbName());

        SchemaDiff diff = SchemaDiffer.compare(baselineTables, liveTables);
        List<String> driftedTables = new ArrayList<>();
        for (SchemaDiff.TableDiff td : diff.tables()) {
            driftedTables.add(td.table());
        }

        SchemaDriftRecord record = evaluateDriftSnapshot(baseline, baselineTables, liveTables, dbType, checkedBy);
        DriftAttribution attribution = attributeDriftOrigin(baseline, record, driftedTables);

        if (Boolean.TRUE.equals(record.getHasDrift())) {
            String headerTag;
            if (ORIGIN_AUTHORIZED_TICKET.equals(attribution.driftOrigin())) {
                String idStr = attribution.matchedTickets().stream()
                        .map(t -> "#" + t.getId())
                        .reduce((a, b) -> a + ", " + b)
                        .orElse("");
                headerTag = "[漂移溯源: " + ORIGIN_AUTHORIZED_TICKET + " | 关联工单: " + idStr + "]\n";
            } else {
                headerTag = "[漂移溯源: " + ORIGIN_OUT_OF_BAND + " | 未匹配到近期已执行平台工单，疑似绕过平台手工改库]\n";
            }
            record.setDiffSummary(headerTag + (record.getDiffSummary() != null ? record.getDiffSummary() : ""));
        } else {
            record.setDiffSummary("[漂移溯源: " + ORIGIN_NO_DRIFT + "] " + (record.getDiffSummary() != null ? record.getDiffSummary() : ""));
        }

        driftRecordMapper.insert(record);

        boolean alertDispatched = false;
        if (Boolean.TRUE.equals(record.getHasDrift()) && ORIGIN_OUT_OF_BAND.equals(attribution.driftOrigin())) {
            alertDispatched = dispatchUnauthorizedDriftAlert(baseline, instance, record);
        }

        return new DriftCheckOutcome(record, attribution.driftOrigin(), attribution.matchedTickets(), alertDispatched);
    }

    /**
     * 对计划外未授权结构漂移推送企业 IM 告警，严格异常隔离不中断巡检主流程
     */
    private boolean dispatchUnauthorizedDriftAlert(SchemaBaseline baseline, DbInstance instance, SchemaDriftRecord record) {
        String title = "【高危告警】检测到计划外数据库表结构漂移：" + instance.getName() + " / " + record.getDbName();
        String markdown = "### 🚨 " + title + "\n"
                + "> **漂移来源**：`OUT_OF_BAND_UNAUTHORIZED`（未匹配到近期已执行平台工单）\n"
                + "> **目标实例**：`" + instance.getName() + "`（环境：" + (instance.getEnv() != null ? instance.getEnv() : "-") + "）\n"
                + "> **数据库**：`" + record.getDbName() + "`\n"
                + "> **差异统计**：缺少基线表 " + record.getAddedTables()
                + " · 私自新增表 " + record.getRemovedTables()
                + " · 结构变更表 " + record.getModifiedTables() + "\n"
                + "> **摘要**：\n```\n" + truncate(record.getDiffSummary(), 600) + "\n```\n"
                + "请及时登录稳骥 Pacer 核查，确认无误后可点击「接受当前基线」或「一键生成修复工单」。";

        boolean anySent = false;
        if (notificationService != null) {
            try {
                String recipient = (baseline != null && baseline.getCapturedBy() != null && !baseline.getCapturedBy().isBlank())
                        ? baseline.getCapturedBy().trim()
                        : "admin";
                notificationService.sendMessage(recipient, markdown);
                anySent = true;
            } catch (Exception ex) {
                log.warn("[SchemaDrift] 调用 NotificationService 推送计划外漂移告警失败（已隔离）: {}", ex.getMessage());
            }
        }
        if (notificationConfigService != null) {
            try {
                notificationConfigService.sendWecomWebhookMessage(markdown);
                anySent = true;
            } catch (Exception ex) {
                log.warn("[SchemaDrift] 企微群告警推送异常（已隔离）: {}", ex.getMessage());
            }
            try {
                notificationConfigService.sendDingtalkMessage(title, markdown);
                anySent = true;
            } catch (Exception ex) {
                log.warn("[SchemaDrift] 钉钉群告警推送异常（已隔离）: {}", ex.getMessage());
            }
            try {
                notificationConfigService.sendFeishuMessage(title, markdown, "FAILED", record.getId());
                anySent = true;
            } catch (Exception ex) {
                log.warn("[SchemaDrift] 飞书群告警推送异常（已隔离）: {}", ex.getMessage());
            }
            try {
                notificationConfigService.sendGenericWebhook("SCHEMA_DRIFT_UNAUTHORIZED", title, markdown, record.getId());
            } catch (Exception ex) {
                log.warn("[SchemaDrift] 通用 Webhook 漂移告警推送异常（已隔离）: {}", ex.getMessage());
            }
        }
        return anySent;
    }

    private Map<String, Object> toDriftRecordView(SchemaDriftRecord r, List<SqlTicket> matchedTickets, boolean alertDispatched) {
        String origin = parseDriftOrigin(r);
        List<Long> matchedIds;
        List<Map<String, Object>> ticketSummaries = new ArrayList<>();
        if (matchedTickets != null) {
            matchedIds = new ArrayList<>();
            for (SqlTicket t : matchedTickets) {
                if (t == null) continue;
                matchedIds.add(t.getId());
                Map<String, Object> ts = new LinkedHashMap<>();
                ts.put("id", t.getId());
                ts.put("businessKey", t.getBusinessKey());
                ts.put("type", t.getType());
                ts.put("reason", t.getReason());
                ts.put("applicantName", t.getApplicantName());
                ts.put("createTime", t.getCreateTime());
                ts.put("status", t.getStatus());
                ticketSummaries.add(ts);
            }
        } else {
            matchedIds = parseMatchedTicketIds(r);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("tenantId", r.getTenantId());
        m.put("baselineId", r.getBaselineId());
        m.put("instanceId", r.getInstanceId());
        m.put("instanceName", r.getInstanceName());
        m.put("dbName", r.getDbName());
        m.put("hasDrift", r.getHasDrift());
        m.put("addedTables", r.getAddedTables());
        m.put("removedTables", r.getRemovedTables());
        m.put("modifiedTables", r.getModifiedTables());
        m.put("diffSummary", r.getDiffSummary());
        m.put("diffDdl", r.getDiffDdl());
        m.put("checkedBy", r.getCheckedBy());
        m.put("checkedAt", r.getCheckedAt());
        m.put("driftOrigin", origin);
        m.put("driftOriginLabel", originLabel(origin));
        m.put("matchedTicketIds", matchedIds);
        m.put("matchedTicketId", matchedIds.isEmpty() ? null : matchedIds.get(0));
        m.put("matchedTickets", ticketSummaries);
        m.put("alertDispatched", alertDispatched);
        return m;
    }

    private static String originLabel(String origin) {
        if (ORIGIN_AUTHORIZED_TICKET.equals(origin)) return "合法工单变更";
        if (ORIGIN_OUT_OF_BAND.equals(origin)) return "计划外私改漂移";
        return "与基线一致";
    }

    protected List<SchemaModel.Table> loadLiveTables(DbInstance instance, String dbType, String db) {
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), db);
        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(),
                dbInstanceService.resolvePassword(instance))) {
            return SchemaLoader.load(conn, dbType, db, maxTables);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("A0500", "读取【" + instance.getName() + " / " + db + "】实时表结构失败：" + e.getMessage());
        }
    }

    private static Long parseTicketCreateTimeMs(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            LocalDateTime ldt = LocalDateTime.parse(raw.trim(), TICKET_TIME_FMT);
            return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }

    private static String normTenant(String tid) {
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }

    public record DriftAttribution(String driftOrigin, List<SqlTicket> matchedTickets) {
    }

    public record DriftCheckOutcome(SchemaDriftRecord record, String driftOrigin,
                                    List<SqlTicket> matchedTickets, boolean alertDispatched) {
    }
}
