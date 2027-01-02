package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.*;
import com.wmdb.model.*;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.rollback.SqlLiteral;
import com.wmdb.schemacompare.SchemaDiff;
import com.wmdb.schemacompare.SchemaDiffer;
import com.wmdb.schemacompare.SchemaLoader;
import com.wmdb.schemacompare.SchemaModel;
import com.wmdb.schemacompare.SyncDdlGenerator;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.OutboundUrlValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.*;
import java.text.SimpleDateFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.Date;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * V15 企业级平台核心能力聚合服务（8 大子系统）
 * <ol>
 *   <li>CDC 流式复制管道（全量 + 增量位点同步、防环标记、延迟监控与确定性行/摘要对账）</li>
 *   <li>版本化 Schema 迁移台账（版本解析、CRC32 漂移检测、乱序拦截、基线打标与受控工单下发）</li>
 *   <li>生产只读 SQL 流量回放与影子压测（1x/2x/5x 并发回放、脱敏结果比对与 P50/P95/P99 退化矩阵）</li>
 *   <li>数据库分支沙箱（隔离开发库克隆、脱敏采样种子、主干结构 Diff 合并提单与 TTL 自动回收）</li>
 *   <li>零 SQL 参数化运营操作卡片（强类型表单校验、纯 JDBC PreparedStatement 绑定防注入、脱敏与受控单行订正提单）</li>
 *   <li>企业级定时脱敏报表订阅（定时/手工触发、图表序列、加密归档与 SSRF 校验多通道推送）</li>
 *   <li>协作式交互 SQL 笔记本（Markdown/SQL/Chart 多块编排、$cell_N 上游 CTE 联动、脱敏与离线 HTML 报告导出）</li>
 *   <li>外键关联行钻取（物理外键 + 命名约定虚拟外键发现、受限脱敏父子表联动查询）</li>
 * </ol>
 */
@Slf4j
@Service
public class UltimatePlatformService {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    public static final Pattern SAFE_ANTI_LOOP_TAG = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    public static final Pattern SAFE_BRANCH_SCHEMA = Pattern.compile("^pacer_branch_[a-z0-9_]{1,48}$");
    public static final Pattern MIGRATION_FILE_PATTERN = Pattern.compile(
            "^V(\\d+)(?:[._](\\d+))?(?:[._](\\d+))?__([A-Za-z0-9_.\\-\\u4e00-\\u9fa5 ]{1,180})\\.sql$",
            Pattern.CASE_INSENSITIVE);
    public static final Pattern REPEATABLE_MIGRATION_PATTERN = Pattern.compile(
            "^R__([A-Za-z0-9_.\\-\\u4e00-\\u9fa5 ]{1,180})\\.sql$",
            Pattern.CASE_INSENSITIVE);
    public static final Pattern UNDO_MIGRATION_PATTERN = Pattern.compile(
            "^U(\\d+)(?:[._](\\d+))?(?:[._](\\d+))?__([A-Za-z0-9_.\\-\\u4e00-\\u9fa5 ]{1,180})\\.sql$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER_LITERAL_PATTERN = Pattern.compile("^-?\\d+(?:\\.\\d+)?$");
    private static final Pattern ISO_DATE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}(?:[ T]\\d{2}:\\d{2}:\\d{2})?$");
    private static final Pattern CELL_REF_PATTERN = Pattern.compile("\\$cell_([1-9]\\d{0,3})\\b");
    private static final Pattern URL_EXTRACT_PATTERN = Pattern.compile("https?://[^\\s\"',}\\]>]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_FK_CLAUSE_PATTERN = Pattern.compile(
            "(?im),?\\s*(?:CONSTRAINT\\s+[`\"]?([A-Za-z0-9_$]+)[`\"]?\\s+)?FOREIGN\\s+KEY\\s*\\([^)]+\\)\\s*REFERENCES\\s+[^,\\n)]+(?:\\s+ON\\s+(?:DELETE|UPDATE)\\s+(?:CASCADE|SET\\s+NULL|RESTRICT|NO\\s+ACTION))*");
    private static final Pattern TEST_DECODING_DELETE_PATTERN = Pattern.compile(
            "(?i)table\\s+(?:[A-Za-z0-9_$]+\\.)?([A-Za-z0-9_$]+):\\s*DELETE:\\s*([A-Za-z0-9_$]+)\\[[^\\]]+\\]:(.+)");
    private static final Pattern MYSQL_BINLOG_DELETE_HDR = Pattern.compile(
            "(?i)^###\\s+DELETE\\s+FROM\\s+(?:[`\"]?[A-Za-z0-9_$]+[`\"]?\\.)?[`\"]?([A-Za-z0-9_$]+)[`\"]?");

    public static final String BRANCH_SCHEMA_PREFIX = "pacer_branch_";
    public static final int MAX_RELATED_ROWS_LIMIT = 50;
    public static final int DEFAULT_RELATED_ROWS_LIMIT = 20;
    public static final int MAX_REPLAY_QUERIES = 10_000;
    public static final int CDC_CURSOR_BATCH_SIZE = 2000;
    public static final int MAX_CDC_SNAPSHOT_ROWS_SAFETY_CAP = 5_000_000;
    public static final int MAX_NOTEBOOK_FEDERATED_ROWS = 50_000;
    public static final int MAX_BRANCH_TABLES = 10_000;
    private static final int MAX_CDC_TABLES_PER_RUN = 200;
    private static final int MAX_CHECKSUM_SAMPLE_ROWS = 5000;
    private static final int MAX_ACTION_CARD_ROWS = 200;
    private static final int MAX_REPORT_ROWS = 500;
    private static final int MAX_NOTEBOOK_CELL_ROWS = 500;
    private static final int MAX_UPSTREAM_CTE_ROWS = 200;
    private static final int DEFAULT_TIMEOUT_SEC = 15;
    private static final String CDC_DISTRIBUTED_LOCK_KEY = "pacer:lock:cdc:continuous_worker";
    private static final DefaultRedisScript<Long> UNLOCK_REDIS_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final CdcReplicationPipelineMapper cdcMapper;
    private final SchemaMigrationLedgerMapper migrationMapper;
    private final WorkloadReplayJobMapper replayJobMapper;
    private final DbSandboxBranchMapper branchMapper;
    private final OpsActionCardMapper actionCardMapper;
    private final ScheduledReportSubscriptionMapper reportSubMapper;
    private final SqlNotebookDocMapper notebookMapper;

    private final DbInstanceService dbInstanceService;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final QueryAuditLogMapper queryAuditLogMapper;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final TicketService ticketService;
    private final ExportArchiveCryptoService exportArchiveCryptoService;
    private final NotificationConfigService notificationConfigService;
    private final EmailService emailService;
    private final OutboundUrlValidator outboundUrlValidator;
    private final AuditChainService auditChainService;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();
    private WebhookPoster webhookPoster = UltimatePlatformService::defaultPostJson;
    private ReplaySleeper replaySleeper = Thread::sleep;

    @Autowired(required = false)
    private StringRedisTemplate stringRedisTemplate;

    private final String workerNodeId = "pacer-cdc-" + UUID.randomUUID().toString().substring(0, 8);
    private final ConcurrentHashMap<String, String> localCdcLocks = new ConcurrentHashMap<>();
    private final AtomicLong cdcDaemonRunCount = new AtomicLong(0);
    private final AtomicLong cdcDaemonTotalRowsSynced = new AtomicLong(0);
    private final AtomicLong cdcDaemonTotalDeletedRows = new AtomicLong(0);
    private final AtomicReference<Date> cdcDaemonLastRunAt = new AtomicReference<>();

    private final ExecutorService asyncReplayExecutor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "pacer-async-replay");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<Long, Map<String, Object>> asyncReplayProgress = new ConcurrentHashMap<>();

    @FunctionalInterface
    public interface WebhookPoster {
        int postJson(String targetUrl, String jsonPayload) throws IOException;
    }

    @FunctionalInterface
    public interface ReplaySleeper {
        void sleep(long millis) throws InterruptedException;
    }

    @Autowired
    public UltimatePlatformService(
            CdcReplicationPipelineMapper cdcMapper,
            SchemaMigrationLedgerMapper migrationMapper,
            WorkloadReplayJobMapper replayJobMapper,
            DbSandboxBranchMapper branchMapper,
            OpsActionCardMapper actionCardMapper,
            ScheduledReportSubscriptionMapper reportSubMapper,
            SqlNotebookDocMapper notebookMapper,
            DbInstanceService dbInstanceService,
            DbInstanceMapper dbInstanceMapper,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) QueryAuditLogMapper queryAuditLogMapper,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) SensitiveRowBudgetService sensitiveRowBudgetService,
            @Autowired(required = false) TicketService ticketService,
            @Autowired(required = false) ExportArchiveCryptoService exportArchiveCryptoService,
            @Autowired(required = false) NotificationConfigService notificationConfigService,
            @Autowired(required = false) EmailService emailService,
            @Autowired(required = false) OutboundUrlValidator outboundUrlValidator,
            @Autowired(required = false) AuditChainService auditChainService,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.cdcMapper = cdcMapper;
        this.migrationMapper = migrationMapper;
        this.replayJobMapper = replayJobMapper;
        this.branchMapper = branchMapper;
        this.actionCardMapper = actionCardMapper;
        this.reportSubMapper = reportSubMapper;
        this.notebookMapper = notebookMapper;
        this.dbInstanceService = dbInstanceService;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.queryAuditLogMapper = queryAuditLogMapper;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.sensitiveRowBudgetService = sensitiveRowBudgetService;
        this.ticketService = ticketService;
        this.exportArchiveCryptoService = exportArchiveCryptoService;
        this.notificationConfigService = notificationConfigService;
        this.emailService = emailService;
        this.outboundUrlValidator = outboundUrlValidator != null ? outboundUrlValidator : new OutboundUrlValidator();
        this.auditChainService = auditChainService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    public void setWebhookPoster(WebhookPoster webhookPoster) {
        this.webhookPoster = webhookPoster != null ? webhookPoster : UltimatePlatformService::defaultPostJson;
    }

    public void setReplaySleeper(ReplaySleeper replaySleeper) {
        this.replaySleeper = replaySleeper != null ? replaySleeper : Thread::sleep;
    }

    public void setStringRedisTemplate(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    // =========================================================================
    // 1. CDC 流式复制管道
    // =========================================================================

    public List<Map<String, Object>> listCdcPipelines(SysUser user, Long sourceInstanceId, String status) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<CdcReplicationPipeline> qw = new QueryWrapper<CdcReplicationPipeline>()
                .eq("tenant_id", tenantId)
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (sourceInstanceId != null) {
            qw.eq("source_instance_id", sourceInstanceId);
        }
        if (status != null && !status.isBlank()) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        List<CdcReplicationPipeline> rows = cdcMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (CdcReplicationPipeline p : rows) {
                out.add(toCdcPipelineView(p));
            }
        }
        return out;
    }

    public Map<String, Object> saveCdcPipeline(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String pipelineName = str(req.get("pipelineName"));
        Long sourceInstanceId = parseLong(req.get("sourceInstanceId"));
        String sourceDbName = requireSafeDbName(str(req.get("sourceDbName")), "源数据库");
        Long targetInstanceId = parseLong(req.get("targetInstanceId"));
        String targetDbName = requireSafeDbName(str(req.get("targetDbName")), "目标数据库");

        if (pipelineName.isEmpty()) {
            throw new BusinessException("A0400", "复制管道名称不能为空");
        }
        if (pipelineName.length() > 160) {
            pipelineName = pipelineName.substring(0, 160);
        }
        if (sourceInstanceId == null || targetInstanceId == null) {
            throw new BusinessException("A0400", "必须同时指定源数据库实例与目标数据库实例");
        }
        if (sourceInstanceId.equals(targetInstanceId) && sourceDbName.equalsIgnoreCase(targetDbName)) {
            throw new BusinessException("A0400", "源库与目标库不能为同一实例的同名数据库，防止产生复制死循环");
        }

        dbInstanceService.requireInstanceAccess(sourceInstanceId, user);
        dbInstanceService.requireInstanceAccess(targetInstanceId, user);

        String tableFilter = normalizeTableFilter(req.get("tableFilter"));
        String syncMode = normalizeCdcSyncMode(str(req.get("syncMode")));
        String antiLoopTag = str(req.get("antiLoopTag"));
        if (antiLoopTag.isEmpty()) {
            antiLoopTag = "pacer_cdc_v1";
        }
        if (!SAFE_ANTI_LOOP_TAG.matcher(antiLoopTag).matches()) {
            throw new BusinessException("A0400", "防环标记 antiLoopTag 仅允许字母、数字、下划线、点或连字符（1~64位）");
        }

        String tenantId = currentTenant(user);
        Date now = nowDate();
        Long id = parseLong(req.get("id"));
        CdcReplicationPipeline entity;
        boolean isNew;
        if (id != null) {
            entity = requireCdcPipeline(user, id);
            isNew = false;
        } else {
            entity = new CdcReplicationPipeline();
            entity.setTenantId(tenantId);
            entity.setLagMs(0L);
            entity.setRowsSynced(0L);
            entity.setChecksumStatus("PENDING");
            entity.setStatus("IDLE");
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(now);
            isNew = true;
        }

        entity.setPipelineName(pipelineName);
        entity.setSourceInstanceId(sourceInstanceId);
        entity.setSourceDbName(sourceDbName);
        entity.setTargetInstanceId(targetInstanceId);
        entity.setTargetDbName(targetDbName);
        entity.setTableFilter(tableFilter);
        entity.setSyncMode(syncMode);
        entity.setAntiLoopTag(antiLoopTag);
        if (req.get("checkpointPos") != null && !str(req.get("checkpointPos")).isEmpty()) {
            entity.setCheckpointPos(truncate(str(req.get("checkpointPos")), 255));
        }
        entity.setUpdatedAt(now);

        if (isNew) {
            cdcMapper.insert(entity);
        } else {
            cdcMapper.updateById(entity);
        }
        return toCdcPipelineView(entity);
    }

    public Map<String, Object> runCdcSync(SysUser user, Long id, Map<String, Object> opts) {
        requireUser(user);
        CdcReplicationPipeline pipeline = requireCdcPipeline(user, id);
        DbInstance sourceInst = dbInstanceService.requireInstanceAccess(pipeline.getSourceInstanceId(), user);
        DbInstance targetInst = dbInstanceService.requireInstanceAccess(pipeline.getTargetInstanceId(), user);

        String srcType = JdbcUrlSecurityValidator.validateDbType(sourceInst.getDbType());
        String tgtType = JdbcUrlSecurityValidator.validateDbType(targetInst.getDbType());
        SqlDialect srcDialect = SqlDialect.of(srcType);
        SqlDialect tgtDialect = SqlDialect.of(tgtType);

        String srcDb = requireSafeDbName(pipeline.getSourceDbName(), "源数据库");
        String tgtDb = requireSafeDbName(pipeline.getTargetDbName(), "目标数据库");
        String antiLoopTag = SAFE_ANTI_LOOP_TAG.matcher(nz(pipeline.getAntiLoopTag())).matches()
                ? pipeline.getAntiLoopTag() : "pacer_cdc_v1";

        int batchSize = CDC_CURSOR_BATCH_SIZE;
        int maxRowsPerTable = MAX_CDC_SNAPSHOT_ROWS_SAFETY_CAP;
        boolean forceFull = false;
        boolean propagateDeletes = true;
        List<String> suppliedLogicalDeletes = Collections.emptyList();
        if (opts != null) {
            Integer reqBatch = parseInt(opts.get("batchSize"));
            if (reqBatch != null && reqBatch > 0) {
                batchSize = Math.min(reqBatch, 10_000);
            }
            Integer reqLimit = parseInt(opts.get("maxRowsPerTable"));
            if (reqLimit != null && reqLimit > 0) {
                maxRowsPerTable = Math.min(reqLimit, MAX_CDC_SNAPSHOT_ROWS_SAFETY_CAP);
                batchSize = Math.min(batchSize, maxRowsPerTable);
            }
            forceFull = Boolean.TRUE.equals(parseBool(opts.get("forceFullSnapshot")));
            if (opts.containsKey("propagateDeletes") && Boolean.FALSE.equals(parseBool(opts.get("propagateDeletes")))) {
                propagateDeletes = false;
            }
            if (opts.get("logicalDeleteEvents") instanceof List<?> rawEvs) {
                List<String> evList = new ArrayList<>();
                for (Object o : rawEvs) {
                    if (o != null && !String.valueOf(o).isBlank()) evList.add(String.valueOf(o));
                }
                suppliedLogicalDeletes = evList;
            }
        }

        long syncStartMs = clock.millis();
        String previousCheckpoint = pipeline.getCheckpointPos();
        boolean runSnapshot = forceFull
                || "FULL_ONLY".equalsIgnoreCase(pipeline.getSyncMode())
                || ("FULL_AND_INCREMENTAL".equalsIgnoreCase(pipeline.getSyncMode())
                && (previousCheckpoint == null || previousCheckpoint.isBlank()));

        long batchSyncedRows = 0L;
        long batchDeletedRows = 0L;
        List<Map<String, Object>> tableDetails = new ArrayList<>();
        String newCheckpoint = previousCheckpoint;

        Map<String, List<LogicalDeleteEvent>> parsedLogicalDeletesByTable = new HashMap<>();
        if (!suppliedLogicalDeletes.isEmpty()) {
            for (LogicalDeleteEvent ev : parseLogicalSlotDeletes(suppliedLogicalDeletes)) {
                parsedLogicalDeletesByTable
                        .computeIfAbsent(ev.tableName().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(ev);
            }
        }

        try (Connection srcConn = openInstanceConnection(sourceInst, srcType, srcDb, DEFAULT_TIMEOUT_SEC);
             Connection tgtConn = openInstanceConnection(targetInst, tgtType, tgtDb, DEFAULT_TIMEOUT_SEC)) {

            newCheckpoint = captureSourceCheckpoint(srcConn, srcType, syncStartMs);
            List<String> tables = resolvePipelineTables(srcConn, srcDb, pipeline.getTableFilter());
            String antiLoopMarker = "/* pacer_cdc_tag=" + antiLoopTag + " */ ";

            for (String table : tables) {
                validateSafeIdentifier(table, "同步表名");
                List<String> columns = fetchTableColumns(srcConn, srcDb, table);
                if (columns.isEmpty()) {
                    continue;
                }
                List<String> pkCols = fetchPrimaryKeyColumns(srcConn, srcDb, table);
                String watermarkCol = resolveWatermarkColumn(columns);
                String pkCol = !pkCols.isEmpty() ? pkCols.get(0) : null;
                String orderCol = pkCol != null ? pkCol : columns.get(0);
                int pkColIdx = pkCol != null ? findColumnIndexIgnoreCase(columns, pkCol) : -1;

                long tableRowsCopied = 0L;
                long tableRowsDeleted = 0L;
                int cursorBatches = 0;
                String modeUsed;
                Set<String> sourcePkSeen = new HashSet<>();
                boolean fullPkScanCompleted = false;

                if (runSnapshot && pkCol != null && pkColIdx >= 0) {
                    modeUsed = "FULL_PK_CURSOR_SNAPSHOT";
                    Object lastPk = null;
                    String upsertSql = antiLoopMarker + buildUpsertSql(tgtDialect, table, columns, pkCols);

                    while (tableRowsCopied < maxRowsPerTable) {
                        int remaining = (int) Math.min(batchSize, maxRowsPerTable - tableRowsCopied);
                        String selectSql = lastPk == null
                                ? buildSelectWithLimit(srcDialect, table, columns, null, pkCol, remaining)
                                : buildSelectWithLimit(srcDialect, table, columns, pkCol, pkCol, remaining);

                        List<List<Object>> chunkRows = new ArrayList<>();
                        try (PreparedStatement ps = srcConn.prepareStatement(selectSql)) {
                            ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                            ps.setMaxRows(remaining);
                            if (lastPk != null) {
                                ps.setObject(1, lastPk);
                            }
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    List<Object> vals = new ArrayList<>(columns.size());
                                    for (int i = 1; i <= columns.size(); i++) {
                                        vals.add(rs.getObject(i));
                                    }
                                    chunkRows.add(vals);
                                }
                            }
                        }

                        cursorBatches++;
                        if (chunkRows.isEmpty()) {
                            fullPkScanCompleted = true;
                            break;
                        }

                        // 记录本批次主键用于物理 DELETE 对账
                        for (List<Object> rowVals : chunkRows) {
                            Object pkVal = rowVals.get(pkColIdx);
                            if (pkVal != null && sourcePkSeen.size() < 500_000) {
                                sourcePkSeen.add(String.valueOf(pkVal));
                            }
                        }

                        try (PreparedStatement ups = tgtConn.prepareStatement(upsertSql)) {
                            ups.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                            for (List<Object> rowVals : chunkRows) {
                                for (int i = 0; i < rowVals.size(); i++) {
                                    ups.setObject(i + 1, rowVals.get(i));
                                }
                                ups.addBatch();
                                tableRowsCopied++;
                            }
                            ups.executeBatch();
                        }

                        Object nextLastPk = chunkRows.get(chunkRows.size() - 1).get(pkColIdx);
                        if (chunkRows.size() < remaining || nextLastPk == null || Objects.equals(nextLastPk, lastPk)) {
                            fullPkScanCompleted = (chunkRows.size() < remaining);
                            break;
                        }
                        lastPk = nextLastPk;
                    }
                } else {
                    String selectSql;
                    Object watermarkBind = null;
                    int fetchCap = Math.min(batchSize, maxRowsPerTable);
                    if (runSnapshot || watermarkCol == null || previousCheckpoint == null || !previousCheckpoint.startsWith("ts:")) {
                        modeUsed = runSnapshot ? "FULL_SNAPSHOT" : "INCREMENTAL_CHECKPOINT";
                        selectSql = buildSelectWithLimit(srcDialect, table, columns, null, orderCol, fetchCap);
                    } else {
                        modeUsed = "INCREMENTAL_WATERMARK";
                        long prevTs = parseTimestampWatermark(previousCheckpoint);
                        watermarkBind = new Timestamp(prevTs);
                        selectSql = buildSelectWithLimit(srcDialect, table, columns, watermarkCol, watermarkCol, fetchCap);
                    }

                    List<List<Object>> fetchedRows = new ArrayList<>();
                    try (PreparedStatement ps = srcConn.prepareStatement(selectSql)) {
                        ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                        ps.setMaxRows(fetchCap);
                        if (watermarkBind != null) {
                            ps.setObject(1, watermarkBind);
                        }
                        try (ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                List<Object> vals = new ArrayList<>(columns.size());
                                for (int i = 1; i <= columns.size(); i++) {
                                    vals.add(rs.getObject(i));
                                }
                                fetchedRows.add(vals);
                            }
                        }
                    }
                    cursorBatches = 1;
                    if (!fetchedRows.isEmpty()) {
                        String upsertSql = antiLoopMarker + buildUpsertSql(tgtDialect, table, columns, pkCols);
                        try (PreparedStatement ups = tgtConn.prepareStatement(upsertSql)) {
                            ups.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                            for (List<Object> rowVals : fetchedRows) {
                                for (int i = 0; i < rowVals.size(); i++) {
                                    ups.setObject(i + 1, rowVals.get(i));
                                }
                                ups.addBatch();
                                tableRowsCopied++;
                            }
                            ups.executeBatch();
                        }
                    }
                }

                // 物理 DELETE 传播：1) 逻辑复制槽 DELETE 事件直推；2) 全量快照完成后基于 PK 集合差集清理孤儿行
                if (propagateDeletes && pkCol != null) {
                    List<Object> deleteKeys = new ArrayList<>();
                    List<LogicalDeleteEvent> slotDeletes = parsedLogicalDeletesByTable.get(table.toLowerCase(Locale.ROOT));
                    if (slotDeletes != null && !slotDeletes.isEmpty()) {
                        for (LogicalDeleteEvent ev : slotDeletes) {
                            if (ev.pkValue() != null) deleteKeys.add(ev.pkValue());
                        }
                    } else if (fullPkScanCompleted) {
                        List<Object> targetPks = fetchTargetPkValuesSafe(tgtConn, tgtDialect, table, pkCol, 500_000);
                        for (Object tpk : targetPks) {
                            if (tpk != null && !sourcePkSeen.contains(String.valueOf(tpk))) {
                                deleteKeys.add(tpk);
                            }
                        }
                    }
                    if (!deleteKeys.isEmpty()) {
                        tableRowsDeleted = executeTargetPhysicalDeletes(tgtConn, tgtDialect, antiLoopMarker, table, pkCol, deleteKeys);
                    }
                }

                batchSyncedRows += tableRowsCopied;
                batchDeletedRows += tableRowsDeleted;
                Map<String, Object> td = new LinkedHashMap<>();
                td.put("tableName", table);
                td.put("mode", modeUsed);
                td.put("cursorBatches", cursorBatches);
                td.put("rowsCopied", tableRowsCopied);
                td.put("deletedRowsSynced", tableRowsDeleted);
                td.put("antiLoopTag", antiLoopTag);
                tableDetails.add(td);
            }

            long elapsedMs = Math.max(0L, clock.millis() - syncStartMs);
            pipeline.setCheckpointPos(truncate(newCheckpoint, 255));
            pipeline.setLagMs(elapsedMs);
            pipeline.setRowsSynced((pipeline.getRowsSynced() != null ? pipeline.getRowsSynced() : 0L) + batchSyncedRows);
            pipeline.setStatus("RUNNING");
            pipeline.setLastError(null);
            pipeline.setUpdatedAt(nowDate());
            cdcMapper.updateById(pipeline);

            recordAuditSafe(user, "CDC_SYNC",
                    "CDC pipeline #" + pipeline.getId() + " (" + pipeline.getPipelineName() + ") synced "
                            + batchSyncedRows + " rows, deleted " + batchDeletedRows + " rows, checkpoint=" + newCheckpoint);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("pipeline", toCdcPipelineView(pipeline));
            out.put("previousCheckpoint", previousCheckpoint);
            out.put("checkpointPos", newCheckpoint);
            out.put("antiLoopTag", antiLoopTag);
            out.put("rowsSynced", batchSyncedRows);
            out.put("batchRowsSynced", batchSyncedRows);
            out.put("deletedRowsSynced", batchDeletedRows);
            out.put("batchDeletedRowsSynced", batchDeletedRows);
            out.put("totalRowsSynced", pipeline.getRowsSynced());
            out.put("lagMs", elapsedMs);
            out.put("summary", "同步完成：位点 " + newCheckpoint + "，本次同步 " + batchSyncedRows
                    + " 行，物理删除同步 " + batchDeletedRows + " 行，延迟 " + elapsedMs + "ms");
            out.put("tables", tableDetails);
            return out;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            String safeErr = SqlQueryService.sanitizeDbError(ex);
            pipeline.setStatus("ERROR");
            pipeline.setLastError(truncate(safeErr, 1000));
            pipeline.setUpdatedAt(nowDate());
            cdcMapper.updateById(pipeline);
            throw new BusinessException("B0500", "CDC 复制管道执行失败：" + safeErr);
        }
    }

    public record LogicalDeleteEvent(String tableName, String pkColumn, Object pkValue, String format) {
    }

    /**
     * 解析 PostgreSQL wal2json / test_decoding 及 MySQL ROW Binlog 中的物理 DELETE 事件
     */
    public static List<LogicalDeleteEvent> parseLogicalSlotDeletes(List<String> rawEvents) {
        if (rawEvents == null || rawEvents.isEmpty()) {
            return Collections.emptyList();
        }
        List<LogicalDeleteEvent> out = new ArrayList<>();
        ObjectMapper om = new ObjectMapper();
        String pendingMysqlTable = null;
        boolean inWhere = false;

        for (String raw : rawEvents) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();

            // 1. wal2json v1/v2 JSON 格式
            if (trimmed.startsWith("{")) {
                try {
                    Map<String, Object> obj = om.readValue(trimmed, new TypeReference<>() {});
                    String action = str(obj.get("action"));
                    if ("D".equalsIgnoreCase(action) || "delete".equalsIgnoreCase(str(obj.get("kind")))) {
                        String tbl = str(obj.get("table"));
                        if (!tbl.isEmpty() && obj.get("identity") instanceof List<?> idList && !idList.isEmpty()) {
                            Object first = idList.get(0);
                            if (first instanceof Map<?, ?> m) {
                                out.add(new LogicalDeleteEvent(tbl, str(m.get("name")), m.get("value"), "WAL2JSON"));
                            }
                        } else if (!tbl.isEmpty() && obj.get("oldkeys") instanceof Map<?, ?> oldKeys) {
                            Object keyNames = oldKeys.get("keynames");
                            Object keyVals = oldKeys.get("keyvalues");
                            if (keyNames instanceof List<?> kn && keyVals instanceof List<?> kv && !kn.isEmpty() && !kv.isEmpty()) {
                                out.add(new LogicalDeleteEvent(tbl, str(kn.get(0)), kv.get(0), "WAL2JSON"));
                            }
                        }
                    }
                    continue;
                } catch (Exception ignored) {
                }
            }

            // 2. PostgreSQL test_decoding 格式: table public.orders: DELETE: id[bigint]:101
            Matcher tdMatcher = TEST_DECODING_DELETE_PATTERN.matcher(trimmed);
            if (tdMatcher.find()) {
                String tbl = tdMatcher.group(1);
                String pkCol = tdMatcher.group(2);
                String rawVal = tdMatcher.group(3).trim().split("\\s+")[0];
                if (rawVal.startsWith("'") && rawVal.endsWith("'") && rawVal.length() >= 2) {
                    rawVal = rawVal.substring(1, rawVal.length() - 1);
                }
                Object typed = NUMBER_LITERAL_PATTERN.matcher(rawVal).matches() && !rawVal.contains(".")
                        ? Long.parseLong(rawVal) : rawVal;
                out.add(new LogicalDeleteEvent(tbl, pkCol, typed, "TEST_DECODING"));
                continue;
            }

            // 3. MySQL ROW Binlog DELETE 片段（支持单字符串多行或逐行传入）
            for (String line : trimmed.split("\\r?\\n")) {
                String l = line.trim();
                Matcher hm = MYSQL_BINLOG_DELETE_HDR.matcher(l);
                if (hm.find()) {
                    pendingMysqlTable = hm.group(1);
                    inWhere = false;
                } else if ("### WHERE".equalsIgnoreCase(l)) {
                    inWhere = true;
                } else if (pendingMysqlTable != null && inWhere && l.matches("^###\\s+@1=.*")) {
                    String valStr = l.replaceFirst("^###\\s+@1=", "").trim();
                    int commentIdx = valStr.indexOf(" /*");
                    if (commentIdx >= 0) valStr = valStr.substring(0, commentIdx).trim();
                    if (valStr.startsWith("'") && valStr.endsWith("'") && valStr.length() >= 2) {
                        valStr = valStr.substring(1, valStr.length() - 1);
                    }
                    Object typed = NUMBER_LITERAL_PATTERN.matcher(valStr).matches() && !valStr.contains(".")
                            ? Long.parseLong(valStr) : valStr;
                    out.add(new LogicalDeleteEvent(pendingMysqlTable, "id", typed, "MYSQL_ROW_BINLOG"));
                    pendingMysqlTable = null;
                    inWhere = false;
                }
            }
        }
        return out;
    }

    /**
     * 独立触发指定 CDC 管道的物理 DELETE 差集对账与清理
     */
    public Map<String, Object> reconcileCdcDeletes(SysUser user, Long id, Map<String, Object> opts) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (opts != null) merged.putAll(opts);
        merged.put("forceFullSnapshot", true);
        merged.put("propagateDeletes", true);
        return runCdcSync(user, id, merged);
    }

    /**
     * V16 后台持续运行 CDC 守护调度器（支持多副本 Redis 分布式锁 + 单机并发锁兜底，防多节点重复拉取）
     */
    @Scheduled(fixedDelayString = "${wmdb.cdc.continuous-interval-ms:30000}")
    public Map<String, Object> runContinuousCdcWorkerTick() {
        String lockToken = workerNodeId + ":" + clock.millis() + ":" + UUID.randomUUID();
        String lockMode = acquireCdcDistributedLock(CDC_DISTRIBUTED_LOCK_KEY, lockToken, 55_000L);
        if (lockMode == null) {
            return Map.of(
                    "acquiredLock", false,
                    "nodeId", workerNodeId,
                    "pipelinesProcessed", 0,
                    "rowsSynced", 0L,
                    "deletedRowsSynced", 0L,
                    "message", "其他集群节点持有 CDC 持续同步租约，本节点本轮跳过"
            );
        }

        int processed = 0;
        long totalRows = 0L;
        long totalDeleted = 0L;
        try {
            List<CdcReplicationPipeline> running = cdcMapper.selectList(
                    new QueryWrapper<CdcReplicationPipeline>()
                            .eq("status", "RUNNING")
                            .orderByAsc("updated_at")
                            .last("LIMIT 50"));
            if (running != null) {
                for (CdcReplicationPipeline p : running) {
                    try {
                        TenantContextHolder.setTenantId(normTenant(p.getTenantId()));
                        SysUser daemonUser = SysUser.builder()
                                .id(p.getCreatedBy() != null ? p.getCreatedBy() : 0L)
                                .tenantId(normTenant(p.getTenantId()))
                                .username("cdc_continuous_worker")
                                .role("DBA")
                                .status(1)
                                .build();
                        Map<String, Object> res = runCdcSync(daemonUser, p.getId(), Map.of("propagateDeletes", true));
                        processed++;
                        totalRows += parseLong(res.get("batchRowsSynced")) != null ? parseLong(res.get("batchRowsSynced")) : 0L;
                        totalDeleted += parseLong(res.get("deletedRowsSynced")) != null ? parseLong(res.get("deletedRowsSynced")) : 0L;
                    } catch (Exception ex) {
                        log.warn("[CDC-Worker] 持续同步管道 #{} 异常: {}", p.getId(), ex.getMessage());
                    } finally {
                        TenantContextHolder.clear();
                    }
                }
            }
            cdcDaemonRunCount.incrementAndGet();
            cdcDaemonTotalRowsSynced.addAndGet(totalRows);
            cdcDaemonTotalDeletedRows.addAndGet(totalDeleted);
            cdcDaemonLastRunAt.set(nowDate());

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("acquiredLock", true);
            summary.put("lockMode", lockMode);
            summary.put("nodeId", workerNodeId);
            summary.put("pipelinesProcessed", processed);
            summary.put("rowsSynced", totalRows);
            summary.put("deletedRowsSynced", totalDeleted);
            summary.put("runCount", cdcDaemonRunCount.get());
            summary.put("lastRunAt", cdcDaemonLastRunAt.get());
            return summary;
        } finally {
            releaseCdcDistributedLock(CDC_DISTRIBUTED_LOCK_KEY, lockToken, lockMode);
        }
    }

    public Map<String, Object> getCdcWorkerStatus(SysUser user) {
        requireUser(user);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodeId", workerNodeId);
        out.put("distributedLockMode", stringRedisTemplate != null ? "REDIS_CLUSTER_LOCK" : "LOCAL_JVM_FALLBACK");
        out.put("cursorBatchSize", CDC_CURSOR_BATCH_SIZE);
        out.put("daemonRunCount", cdcDaemonRunCount.get());
        out.put("totalRowsSyncedByWorker", cdcDaemonTotalRowsSynced.get());
        out.put("totalDeletedRowsSyncedByWorker", cdcDaemonTotalDeletedRows.get());
        out.put("lastRunAt", cdcDaemonLastRunAt.get());
        return out;
    }

    private String acquireCdcDistributedLock(String key, String token, long ttlMs) {
        if (stringRedisTemplate != null) {
            try {
                Boolean ok = stringRedisTemplate.opsForValue().setIfAbsent(key, token, Duration.ofMillis(ttlMs));
                return Boolean.TRUE.equals(ok) ? "REDIS" : null;
            } catch (Exception ex) {
                log.debug("[CDC-Worker] Redis 分布式锁暂不可用，自动降级为本机互斥锁: {}", ex.getMessage());
            }
        }
        return localCdcLocks.putIfAbsent(key, token) == null ? "LOCAL" : null;
    }

    private void releaseCdcDistributedLock(String key, String token, String lockMode) {
        if ("REDIS".equals(lockMode) && stringRedisTemplate != null) {
            try {
                stringRedisTemplate.execute(UNLOCK_REDIS_SCRIPT, List.of(key), token);
            } catch (Exception ignored) {
            }
        } else {
            localCdcLocks.remove(key, token);
        }
    }

    private List<Object> fetchTargetPkValuesSafe(Connection tgtConn, SqlDialect dialect, String table, String pkCol, int maxKeys) {
        List<Object> pks = new ArrayList<>();
        try (Statement st = tgtConn.createStatement()) {
            if (st == null) return pks;
            st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            st.setMaxRows(maxKeys);
            String sql = "SELECT " + dialect.quoteIdentifier(pkCol) + " FROM " + dialect.quoteIdentifier(table);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs != null && rs.next() && pks.size() < maxKeys) {
                    pks.add(rs.getObject(1));
                }
            }
        } catch (Exception ignored) {
        }
        return pks;
    }

    private long executeTargetPhysicalDeletes(Connection tgtConn, SqlDialect dialect, String antiLoopMarker,
                                              String table, String pkCol, List<Object> pkValues) throws SQLException {
        if (pkValues.isEmpty()) return 0L;
        String delSql = antiLoopMarker + "DELETE FROM " + dialect.quoteIdentifier(table)
                + " WHERE " + dialect.quoteIdentifier(pkCol) + " = ?";
        long deleted = 0L;
        try (PreparedStatement ps = tgtConn.prepareStatement(delSql)) {
            ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            int batchPending = 0;
            for (Object pk : pkValues) {
                ps.setObject(1, pk);
                ps.addBatch();
                batchPending++;
                deleted++;
                if (batchPending >= 500) {
                    ps.executeBatch();
                    batchPending = 0;
                }
            }
            if (batchPending > 0) {
                ps.executeBatch();
            }
        }
        return deleted;
    }

    private static int findColumnIndexIgnoreCase(List<String> cols, String target) {
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i) != null && cols.get(i).equalsIgnoreCase(target)) return i;
        }
        return -1;
    }

    public Map<String, Object> pauseCdcPipeline(SysUser user, Long id) {
        requireUser(user);
        CdcReplicationPipeline pipeline = requireCdcPipeline(user, id);
        pipeline.setStatus("PAUSED");
        pipeline.setUpdatedAt(nowDate());
        cdcMapper.updateById(pipeline);
        return toCdcPipelineView(pipeline);
    }

    public Map<String, Object> verifyCdcChecksum(SysUser user, Long id, Map<String, Object> opts) {
        requireUser(user);
        CdcReplicationPipeline pipeline = requireCdcPipeline(user, id);
        DbInstance sourceInst = dbInstanceService.requireInstanceAccess(pipeline.getSourceInstanceId(), user);
        DbInstance targetInst = dbInstanceService.requireInstanceAccess(pipeline.getTargetInstanceId(), user);

        String srcType = JdbcUrlSecurityValidator.validateDbType(sourceInst.getDbType());
        String tgtType = JdbcUrlSecurityValidator.validateDbType(targetInst.getDbType());
        SqlDialect srcDialect = SqlDialect.of(srcType);
        SqlDialect tgtDialect = SqlDialect.of(tgtType);
        String srcDb = requireSafeDbName(pipeline.getSourceDbName(), "源数据库");
        String tgtDb = requireSafeDbName(pipeline.getTargetDbName(), "目标数据库");

        int sampleLimit = MAX_CHECKSUM_SAMPLE_ROWS;
        if (opts != null) {
            Integer reqLimit = parseInt(opts.get("sampleLimit"));
            if (reqLimit != null && reqLimit > 0) {
                sampleLimit = Math.min(reqLimit, MAX_CHECKSUM_SAMPLE_ROWS);
            }
        }

        List<Map<String, Object>> tableChecks = new ArrayList<>();
        boolean allMatched = true;
        int matchedTables = 0;
        int mismatchedTables = 0;

        try (Connection srcConn = openInstanceConnection(sourceInst, srcType, srcDb, DEFAULT_TIMEOUT_SEC);
             Connection tgtConn = openInstanceConnection(targetInst, tgtType, tgtDb, DEFAULT_TIMEOUT_SEC)) {

            List<String> tables = resolvePipelineTables(srcConn, srcDb, pipeline.getTableFilter());
            for (String table : tables) {
                validateSafeIdentifier(table, "对账表名");
                List<String> columns = fetchTableColumns(srcConn, srcDb, table);
                if (columns.isEmpty()) {
                    continue;
                }
                List<String> sortedCols = new ArrayList<>(columns);
                sortedCols.sort(String.CASE_INSENSITIVE_ORDER);
                List<String> pkCols = fetchPrimaryKeyColumns(srcConn, srcDb, table);
                String orderCol = !pkCols.isEmpty() ? pkCols.get(0) : sortedCols.get(0);

                TableChecksumResult srcSum = computeTableChecksum(srcConn, srcDialect, table, sortedCols, orderCol, sampleLimit);
                TableChecksumResult tgtSum = computeTableChecksum(tgtConn, tgtDialect, table, sortedCols, orderCol, sampleLimit);

                boolean matched = srcSum.rowCount() == tgtSum.rowCount()
                        && srcSum.crc32Hex().equals(tgtSum.crc32Hex())
                        && srcSum.sha256Hex().equals(tgtSum.sha256Hex());
                if (matched) {
                    matchedTables++;
                } else {
                    mismatchedTables++;
                    allMatched = false;
                }

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tableName", table);
                item.put("sourceRows", srcSum.rowCount());
                item.put("targetRows", tgtSum.rowCount());
                item.put("rowDelta", tgtSum.rowCount() - srcSum.rowCount());
                item.put("sourceCrc32", srcSum.crc32Hex());
                item.put("targetCrc32", tgtSum.crc32Hex());
                item.put("sourceSha256", srcSum.sha256Hex());
                item.put("targetSha256", tgtSum.sha256Hex());
                item.put("matched", matched);
                tableChecks.add(item);
            }

            String checksumStatus = tableChecks.isEmpty() ? "EMPTY" : (allMatched ? "MATCHED" : "MISMATCHED");
            pipeline.setChecksumStatus(checksumStatus);
            pipeline.setUpdatedAt(nowDate());
            cdcMapper.updateById(pipeline);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("pipelineId", pipeline.getId());
            out.put("pipelineName", pipeline.getPipelineName());
            out.put("checksumStatus", checksumStatus);
            out.put("matched", allMatched);
            out.put("allMatched", allMatched);
            out.put("totalTables", tableChecks.size());
            out.put("matchedTables", matchedTables);
            out.put("mismatchedTables", mismatchedTables);
            out.put("summary", allMatched
                    ? "源库与目标库全部 " + tableChecks.size() + " 张校验表行数及内容摘要完全一致"
                    : "对账发现 " + mismatchedTables + " 张表存在行数或内容摘要差异，请核查明细");
            out.put("tables", tableChecks);
            return out;
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            String safeErr = SqlQueryService.sanitizeDbError(ex);
            pipeline.setChecksumStatus("ERROR");
            pipeline.setLastError(truncate(safeErr, 1000));
            pipeline.setUpdatedAt(nowDate());
            cdcMapper.updateById(pipeline);
            throw new BusinessException("B0500", "CDC 一致性对账失败：" + safeErr);
        }
    }

    public static String captureSourceCheckpoint(Connection conn, String dbType, long fallbackEpochMs) {
        String type = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(5);
            if ("mysql".equals(type) || "mariadb".equals(type) || "tidb".equals(type) || "oceanbase".equals(type)) {
                for (String probe : List.of("SHOW MASTER STATUS", "SHOW BINARY LOG STATUS")) {
                    try (ResultSet rs = stmt.executeQuery(probe)) {
                        if (rs.next()) {
                            String file = rs.getString(1);
                            String pos = rs.getString(2);
                            if (file != null && !file.isBlank() && pos != null && !pos.isBlank()) {
                                return "mysql-binlog:" + file.trim() + ":" + pos.trim();
                            }
                        }
                    } catch (SQLException ignored) {
                    }
                }
            } else if ("postgresql".equals(type) || "postgres".equals(type) || "opengauss".equals(type) || "kingbase".equals(type)) {
                try (ResultSet rs = stmt.executeQuery("SELECT pg_current_wal_lsn()::text")) {
                    if (rs.next()) {
                        String lsn = rs.getString(1);
                        if (lsn != null && !lsn.isBlank()) {
                            return "pg-wal:" + lsn.trim();
                        }
                    }
                } catch (SQLException ignored) {
                }
            } else if ("oracle".equals(type) || "dameng".equals(type)) {
                try (ResultSet rs = stmt.executeQuery("SELECT CURRENT_SCN FROM V$DATABASE")) {
                    if (rs.next()) {
                        String scn = rs.getString(1);
                        if (scn != null && !scn.isBlank()) {
                            return "scn:" + scn.trim();
                        }
                    }
                } catch (SQLException ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return "ts:" + fallbackEpochMs;
    }

    private TableChecksumResult computeTableChecksum(Connection conn, SqlDialect dialect, String table,
                                                     List<String> sortedCols, String orderCol, int sampleLimit) throws Exception {
        long count = 0L;
        String countSql = "SELECT COUNT(*) FROM " + dialect.quoteIdentifier(table);
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(countSql)) {
                if (rs.next()) {
                    count = rs.getLong(1);
                }
            }
        }

        CRC32 crc32 = new CRC32();
        MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
        String selectSql = buildSelectWithLimit(dialect, table, sortedCols, null, orderCol, sampleLimit);
        try (PreparedStatement ps = conn.prepareStatement(selectSql)) {
            ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            ps.setMaxRows(sampleLimit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    StringBuilder rowBuf = new StringBuilder(128);
                    for (int i = 1; i <= sortedCols.size(); i++) {
                        if (i > 1) rowBuf.append('|');
                        Object v = rs.getObject(i);
                        rowBuf.append(v == null ? "<NULL>" : String.valueOf(v));
                    }
                    rowBuf.append('\n');
                    byte[] bytes = rowBuf.toString().getBytes(StandardCharsets.UTF_8);
                    crc32.update(bytes);
                    sha256.update(bytes);
                }
            }
        }
        return new TableChecksumResult(count, String.format(Locale.ROOT, "%08X", crc32.getValue()), toHex(sha256.digest()));
    }

    public record TableChecksumResult(long rowCount, String crc32Hex, String sha256Hex) {
    }

    // =========================================================================
    // 2. 版本化 Schema 迁移台账
    // =========================================================================

    public record ParsedMigrationFile(
            String versionTag, int major, int minor, int patch, String description, String migrationType) {
        public ParsedMigrationFile(String versionTag, int major, int minor, int patch, String description) {
            this(versionTag, major, minor, patch, description, "VERSIONED");
        }

        public boolean isRepeatable() {
            return "REPEATABLE".equals(migrationType);
        }

        public boolean isUndo() {
            return "UNDO".equals(migrationType);
        }
    }

    public static ParsedMigrationFile parseMigrationFilename(String scriptName) {
        if (scriptName == null || scriptName.isBlank()) {
            throw new BusinessException("A0400", "迁移脚本文件名不能为空");
        }
        String trimmed = scriptName.trim();
        // 剥离可能的目录路径前缀（兼容 Git 仓库相对路径如 db/migration/V1.2__init.sql）
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        String baseName = slash >= 0 ? trimmed.substring(slash + 1) : trimmed;

        // 1. 版本化前向迁移脚本 V<ver>__<desc>.sql
        Matcher m = MIGRATION_FILE_PATTERN.matcher(baseName);
        if (m.matches()) {
            int major = Integer.parseInt(m.group(1));
            int minor = m.group(2) != null ? Integer.parseInt(m.group(2)) : 0;
            int patch = m.group(3) != null ? Integer.parseInt(m.group(3)) : 0;
            String versionTag = formatVersionTag(major, m.group(2), m.group(3));
            String description = m.group(4).trim().replace('_', ' ');
            return new ParsedMigrationFile(versionTag, major, minor, patch, description, "VERSIONED");
        }

        // 2. 可重复应用迁移脚本 R__<desc>.sql（每次 CRC32 变更自动重新排队应用）
        Matcher rm = REPEATABLE_MIGRATION_PATTERN.matcher(baseName);
        if (rm.matches()) {
            String rawDesc = rm.group(1).trim();
            String slug = rawDesc.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9\\u4e00-\\u9fa5]+", "_")
                    .replaceAll("^_+|_+$", "");
            if (slug.isEmpty()) slug = "repeatable";
            String versionTag = "R__" + (slug.length() > 56 ? slug.substring(0, 56) : slug);
            return new ParsedMigrationFile(versionTag, 0, 0, 0, rawDesc.replace('_', ' '), "REPEATABLE");
        }

        // 3. 成对降级回滚迁移脚本 U<ver>__<desc>.sql
        Matcher um = UNDO_MIGRATION_PATTERN.matcher(baseName);
        if (um.matches()) {
            int major = Integer.parseInt(um.group(1));
            int minor = um.group(2) != null ? Integer.parseInt(um.group(2)) : 0;
            int patch = um.group(3) != null ? Integer.parseInt(um.group(3)) : 0;
            String versionTag = "U" + formatVersionTag(major, um.group(2), um.group(3));
            String description = um.group(4).trim().replace('_', ' ');
            return new ParsedMigrationFile(versionTag, major, minor, patch, description, "UNDO");
        }

        throw new BusinessException("A0400",
                "迁移脚本文件名 [" + baseName + "] 不符合版本规范 V<ver>__<desc>.sql、R__<desc>.sql 或 U<ver>__<desc>.sql");
    }

    private static String formatVersionTag(int major, String minorGrp, String patchGrp) {
        if (patchGrp != null) {
            return major + "." + Integer.parseInt(minorGrp) + "." + Integer.parseInt(patchGrp);
        }
        if (minorGrp != null) {
            return major + "." + Integer.parseInt(minorGrp);
        }
        return String.valueOf(major);
    }

    public static String inferMigrationType(String versionTag, String scriptName) {
        if (versionTag != null) {
            if (versionTag.startsWith("R__") || versionTag.startsWith("r__")) return "REPEATABLE";
            if (versionTag.startsWith("U") || versionTag.startsWith("u")) return "UNDO";
        }
        if (scriptName != null) {
            String base = scriptName.contains("/") ? scriptName.substring(scriptName.lastIndexOf('/') + 1) : scriptName;
            if (REPEATABLE_MIGRATION_PATTERN.matcher(base).matches()) return "REPEATABLE";
            if (UNDO_MIGRATION_PATTERN.matcher(base).matches()) return "UNDO";
        }
        return "VERSIONED";
    }

    public static String computeCrc32Hex(String sql) {
        String normalized = (sql == null ? "" : sql).replace("\r\n", "\n").replace("\r", "\n");
        CRC32 crc32 = new CRC32();
        crc32.update(normalized.getBytes(StandardCharsets.UTF_8));
        return String.format(Locale.ROOT, "%08X", crc32.getValue());
    }

    public static int compareSemanticVersion(String v1, String v2) {
        boolean r1 = v1 != null && (v1.startsWith("R__") || v1.startsWith("r__"));
        boolean r2 = v2 != null && (v2.startsWith("R__") || v2.startsWith("r__"));
        if (r1 && r2) return v1.compareToIgnoreCase(v2);
        if (r1) return 1;
        if (r2) return -1;

        int[] a = parseVersionParts(v1);
        int[] b = parseVersionParts(v2);
        int len = Math.max(a.length, b.length);
        for (int i = 0; i < len; i++) {
            int av = i < a.length ? a[i] : 0;
            int bv = i < b.length ? b[i] : 0;
            if (av != bv) {
                return Integer.compare(av, bv);
            }
        }
        boolean u1 = v1 != null && (v1.startsWith("U") || v1.startsWith("u"));
        boolean u2 = v2 != null && (v2.startsWith("U") || v2.startsWith("u"));
        return Boolean.compare(u1, u2);
    }

    private static int[] parseVersionParts(String versionTag) {
        if (versionTag == null || versionTag.isBlank()) {
            return new int[]{0, 0, 0};
        }
        String clean = versionTag.trim();
        if (clean.startsWith("V") || clean.startsWith("v") || clean.startsWith("U") || clean.startsWith("u")) {
            clean = clean.substring(1);
        }
        String[] parts = clean.split("[._]");
        int[] nums = new int[Math.max(3, parts.length)];
        for (int i = 0; i < parts.length; i++) {
            try {
                nums[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignored) {
                nums[i] = 0;
            }
        }
        return nums;
    }

    public List<Map<String, Object>> listMigrations(SysUser user, Long instanceId, String dbName, String state) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<SchemaMigrationLedger> qw = new QueryWrapper<SchemaMigrationLedger>()
                .eq("tenant_id", tenantId)
                .orderByAsc("version_rank")
                .orderByAsc("id")
                .last("LIMIT 500");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        if (dbName != null && !dbName.isBlank()) {
            qw.eq("db_name", JdbcUrlSecurityValidator.validateDbName(dbName));
        }
        if (state != null && !state.isBlank()) {
            qw.eq("state", state.trim().toUpperCase(Locale.ROOT));
        }
        List<SchemaMigrationLedger> rows = migrationMapper.selectList(qw);
        if (rows == null) {
            return Collections.emptyList();
        }
        rows.sort((a, b) -> compareSemanticVersion(a.getVersionTag(), b.getVersionTag()));
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (SchemaMigrationLedger r : rows) {
            out.add(toMigrationView(r));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importMigrations(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        dbInstanceService.requireInstanceAccess(instanceId, user);

        List<Map<String, Object>> incomingScripts = new ArrayList<>();
        if (req.get("scripts") instanceof List<?> rawList) {
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    incomingScripts.add(copy);
                }
            }
        } else if (req.get("scriptName") != null || req.get("scriptSql") != null) {
            Map<String, Object> single = new LinkedHashMap<>();
            single.put("scriptName", req.get("scriptName"));
            single.put("scriptSql", req.get("scriptSql"));
            incomingScripts.add(single);
        }
        if (incomingScripts.isEmpty()) {
            throw new BusinessException("A0400", "请提供至少一个待导入的版本化迁移脚本");
        }

        String tenantId = currentTenant(user);
        List<SchemaMigrationLedger> existing = migrationMapper.selectList(
                new QueryWrapper<SchemaMigrationLedger>()
                        .eq("tenant_id", tenantId)
                        .eq("instance_id", instanceId)
                        .eq("db_name", dbName));
        if (existing == null) existing = new ArrayList<>();

        Map<String, SchemaMigrationLedger> byVersion = new LinkedHashMap<>();
        int maxRank = 0;
        String highestAppliedVersion = null;
        for (SchemaMigrationLedger e : existing) {
            byVersion.put(e.getVersionTag(), e);
            if (e.getVersionRank() != null && e.getVersionRank() > maxRank) {
                maxRank = e.getVersionRank();
            }
            if (isExecutedMigrationState(e.getState()) && "VERSIONED".equals(inferMigrationType(e.getVersionTag(), e.getScriptName()))) {
                if (highestAppliedVersion == null || compareSemanticVersion(e.getVersionTag(), highestAppliedVersion) > 0) {
                    highestAppliedVersion = e.getVersionTag();
                }
            }
        }

        // 先解析全部输入脚本并按语义版本升序排列
        record Candidate(String scriptName, String scriptSql, ParsedMigrationFile parsed, String crc32) {
        }
        List<Candidate> candidates = new ArrayList<>();
        for (Map<String, Object> sc : incomingScripts) {
            String scriptName = str(sc.get("scriptName"));
            String scriptSql = sc.get("scriptSql") != null ? String.valueOf(sc.get("scriptSql")) : "";
            if (scriptSql.isBlank()) {
                throw new BusinessException("A0400", "迁移脚本 [" + scriptName + "] 的 SQL 内容不能为空");
            }
            ParsedMigrationFile parsed = parseMigrationFilename(scriptName);
            candidates.add(new Candidate(scriptName.trim(), scriptSql, parsed, computeCrc32Hex(scriptSql)));
        }
        candidates.sort((a, b) -> compareSemanticVersion(a.parsed().versionTag(), b.parsed().versionTag()));

        List<Map<String, Object>> imported = new ArrayList<>();
        List<Map<String, Object>> driftWarnings = new ArrayList<>();
        List<Map<String, Object>> outOfOrderWarnings = new ArrayList<>();
        List<Map<String, Object>> repeatableUpdated = new ArrayList<>();
        int skipped = 0;
        Date now = nowDate();

        for (Candidate c : candidates) {
            String ver = c.parsed().versionTag();
            SchemaMigrationLedger dup = byVersion.get(ver);
            if (dup != null) {
                if (c.parsed().isRepeatable()) {
                    if (!c.crc32().equalsIgnoreCase(nz(dup.getChecksumCrc32()))) {
                        dup.setScriptName(truncate(c.scriptName(), 255));
                        dup.setScriptSql(c.scriptSql());
                        dup.setChecksumCrc32(c.crc32());
                        dup.setState("PENDING_REAPPLY");
                        dup.setInstalledBy(user.getUsername());
                        dup.setInstalledAt(now);
                        migrationMapper.updateById(dup);
                        Map<String, Object> view = toMigrationView(dup);
                        repeatableUpdated.add(view);
                        imported.add(view);
                    } else {
                        skipped++;
                    }
                    continue;
                }
                if (!c.crc32().equalsIgnoreCase(nz(dup.getChecksumCrc32()))) {
                    Map<String, Object> warn = new LinkedHashMap<>();
                    warn.put("versionTag", ver);
                    warn.put("scriptName", c.scriptName());
                    warn.put("expectedChecksum", dup.getChecksumCrc32());
                    warn.put("actualChecksum", c.crc32());
                    warn.put("message", "版本 V" + ver + " 校验和发生漂移（台账: " + dup.getChecksumCrc32() + "，导入: " + c.crc32() + "）");
                    driftWarnings.add(warn);
                } else {
                    skipped++;
                }
                continue;
            }

            boolean outOfOrder = !c.parsed().isRepeatable() && !c.parsed().isUndo()
                    && highestAppliedVersion != null
                    && compareSemanticVersion(ver, highestAppliedVersion) < 0;
            String state;
            if (c.parsed().isUndo()) {
                state = "UNDO_READY";
            } else if (outOfOrder) {
                state = "OUT_OF_ORDER";
                Map<String, Object> oo = new LinkedHashMap<>();
                oo.put("versionTag", ver);
                oo.put("scriptName", c.scriptName());
                oo.put("highestAppliedVersion", highestAppliedVersion);
                oo.put("message", "检测到乱序版本：V" + ver + " 低于已应用最高版本 V" + highestAppliedVersion);
                outOfOrderWarnings.add(oo);
            } else {
                state = "PENDING";
            }

            maxRank++;
            SchemaMigrationLedger entity = SchemaMigrationLedger.builder()
                    .tenantId(tenantId)
                    .instanceId(instanceId)
                    .dbName(dbName)
                    .versionRank(maxRank)
                    .versionTag(ver)
                    .description(truncate(c.parsed().description(), 255))
                    .scriptName(truncate(c.scriptName(), 255))
                    .scriptSql(c.scriptSql())
                    .checksumCrc32(c.crc32())
                    .baselineFlag(0)
                    .executionMs(0L)
                    .installedBy(user.getUsername())
                    .state(state)
                    .installedAt(now)
                    .build();
            migrationMapper.insert(entity);
            byVersion.put(ver, entity);
            imported.add(toMigrationView(entity));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("importedCount", imported.size());
        out.put("skippedCount", skipped);
        out.put("repeatableUpdatedCount", repeatableUpdated.size());
        out.put("repeatableUpdated", repeatableUpdated);
        out.put("driftWarnings", driftWarnings);
        out.put("outOfOrderWarnings", outOfOrderWarnings);
        out.put("records", imported);
        return out;
    }

    public Map<String, Object> baselineMigrations(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String versionTag = str(req.get("versionTag"));
        if (versionTag.isEmpty()) {
            throw new BusinessException("A0400", "基线版本号 versionTag 不能为空（例如 1.0 或 2.0.0）");
        }
        if (versionTag.startsWith("V") || versionTag.startsWith("v")) {
            versionTag = versionTag.substring(1);
        }
        if (!versionTag.matches("^\\d+(?:\\.\\d+){0,2}$")) {
            throw new BusinessException("A0400", "基线版本号格式非法，应为数字分段格式（如 1.0 或 1.2.3）");
        }
        String desc = str(req.get("description"));
        if (desc.isEmpty()) {
            desc = "Schema Baseline V" + versionTag;
        }
        dbInstanceService.requireInstanceAccess(instanceId, user);

        String tenantId = currentTenant(user);
        List<SchemaMigrationLedger> existing = migrationMapper.selectList(
                new QueryWrapper<SchemaMigrationLedger>()
                        .eq("tenant_id", tenantId)
                        .eq("instance_id", instanceId)
                        .eq("db_name", dbName));
        if (existing == null) existing = new ArrayList<>();

        Date now = nowDate();
        int baselinedCount = 0;
        SchemaMigrationLedger exactEntry = null;
        int maxRank = 0;
        for (SchemaMigrationLedger entry : existing) {
            if (entry.getVersionRank() != null && entry.getVersionRank() > maxRank) {
                maxRank = entry.getVersionRank();
            }
            if (compareSemanticVersion(entry.getVersionTag(), versionTag) <= 0) {
                if (!isExecutedMigrationState(entry.getState())) {
                    entry.setState("BASELINE");
                    entry.setBaselineFlag(1);
                    entry.setInstalledBy(user.getUsername());
                    entry.setInstalledAt(now);
                    migrationMapper.updateById(entry);
                    baselinedCount++;
                }
                if (compareSemanticVersion(entry.getVersionTag(), versionTag) == 0) {
                    exactEntry = entry;
                }
            }
        }

        if (exactEntry == null) {
            String baselineSql = "-- Pacer Schema Migration Baseline V" + versionTag + ": " + desc;
            exactEntry = SchemaMigrationLedger.builder()
                    .tenantId(tenantId)
                    .instanceId(instanceId)
                    .dbName(dbName)
                    .versionRank(maxRank + 1)
                    .versionTag(versionTag)
                    .description(truncate(desc, 255))
                    .scriptName("V" + versionTag + "__baseline.sql")
                    .scriptSql(baselineSql)
                    .checksumCrc32(computeCrc32Hex(baselineSql))
                    .baselineFlag(1)
                    .executionMs(0L)
                    .installedBy(user.getUsername())
                    .state("BASELINE")
                    .installedAt(now)
                    .build();
            migrationMapper.insert(exactEntry);
            baselinedCount++;
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("baselineVersion", versionTag);
        out.put("baselinedCount", baselinedCount);
        out.put("baselineEntry", toMigrationView(exactEntry));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> verifyMigrations(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        dbInstanceService.requireInstanceAccess(instanceId, user);

        String tenantId = currentTenant(user);
        List<SchemaMigrationLedger> entries = migrationMapper.selectList(
                new QueryWrapper<SchemaMigrationLedger>()
                        .eq("tenant_id", tenantId)
                        .eq("instance_id", instanceId)
                        .eq("db_name", dbName));
        if (entries == null) entries = new ArrayList<>();
        entries.sort((a, b) -> compareSemanticVersion(a.getVersionTag(), b.getVersionTag()));

        List<Map<String, Object>> drifts = new ArrayList<>();
        List<Map<String, Object>> outOfOrder = new ArrayList<>();
        List<Map<String, Object>> repeatableChanges = new ArrayList<>();
        String highestApplied = null;
        Map<String, SchemaMigrationLedger> byVersion = new LinkedHashMap<>();

        for (SchemaMigrationLedger e : entries) {
            byVersion.put(e.getVersionTag(), e);
            String mType = inferMigrationType(e.getVersionTag(), e.getScriptName());
            if (isExecutedMigrationState(e.getState()) && "VERSIONED".equals(mType)) {
                if (highestApplied == null || compareSemanticVersion(e.getVersionTag(), highestApplied) > 0) {
                    highestApplied = e.getVersionTag();
                }
            }
            // 1. 台账内部 SQL 与 CRC32 自洽核验
            String recomputed = computeCrc32Hex(e.getScriptSql());
            if (!recomputed.equalsIgnoreCase(nz(e.getChecksumCrc32()))) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("id", e.getId());
                d.put("versionTag", e.getVersionTag());
                d.put("scriptName", e.getScriptName());
                d.put("expectedChecksum", e.getChecksumCrc32());
                d.put("actualChecksum", recomputed);
                d.put("reason", "台账脚本正文与已登记 CRC32 校验和不一致，疑似被篡改");
                drifts.add(d);
            }
        }

        // 2. 乱序检查：仅对版本化 V__ 脚本检查是否低于已应用最高版本（R__ 与 U__ 不受乱序约束）
        if (highestApplied != null) {
            for (SchemaMigrationLedger e : entries) {
                if (!"VERSIONED".equals(inferMigrationType(e.getVersionTag(), e.getScriptName()))) {
                    continue;
                }
                if (!isExecutedMigrationState(e.getState())
                        && compareSemanticVersion(e.getVersionTag(), highestApplied) < 0) {
                    Map<String, Object> oo = new LinkedHashMap<>();
                    oo.put("id", e.getId());
                    oo.put("versionTag", e.getVersionTag());
                    oo.put("scriptName", e.getScriptName());
                    oo.put("state", e.getState());
                    oo.put("highestAppliedVersion", highestApplied);
                    oo.put("reason", "未应用版本 V" + e.getVersionTag() + " 低于已应用最高版本 V" + highestApplied);
                    outOfOrder.add(oo);
                }
            }
        }

        // 3. 对比外部传入的最新脚本清单（例如代码仓库当前脚本）
        if (req.get("scripts") instanceof List<?> rawList) {
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> m) {
                    String sName = str(m.get("scriptName"));
                    String sSql = m.get("scriptSql") != null ? String.valueOf(m.get("scriptSql")) : "";
                    if (sName.isEmpty()) continue;
                    ParsedMigrationFile parsed = parseMigrationFilename(sName);
                    SchemaMigrationLedger stored = byVersion.get(parsed.versionTag());
                    if (stored != null) {
                        String liveCrc = computeCrc32Hex(sSql);
                        if (!liveCrc.equalsIgnoreCase(nz(stored.getChecksumCrc32()))) {
                            if (parsed.isRepeatable()) {
                                Map<String, Object> rc = new LinkedHashMap<>();
                                rc.put("id", stored.getId());
                                rc.put("versionTag", stored.getVersionTag());
                                rc.put("scriptName", sName);
                                rc.put("previousChecksum", stored.getChecksumCrc32());
                                rc.put("newChecksum", liveCrc);
                                rc.put("reason", "可重复迁移脚本 R__ 内容已更新，需重新排队应用");
                                repeatableChanges.add(rc);
                            } else {
                                Map<String, Object> d = new LinkedHashMap<>();
                                d.put("id", stored.getId());
                                d.put("versionTag", stored.getVersionTag());
                                d.put("scriptName", sName);
                                d.put("expectedChecksum", stored.getChecksumCrc32());
                                d.put("actualChecksum", liveCrc);
                                d.put("reason", "外部仓库脚本内容相对历史登记版本已发生变化（CRC32 漂移）");
                                drifts.add(d);
                            }
                        }
                    }
                }
            }
        }

        boolean passed = drifts.isEmpty() && outOfOrder.isEmpty();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("passed", passed);
        out.put("totalChecked", entries.size());
        out.put("driftCount", drifts.size());
        out.put("outOfOrderCount", outOfOrder.size());
        out.put("repeatableChangeCount", repeatableChanges.size());
        out.put("drifts", drifts);
        out.put("outOfOrder", outOfOrder);
        out.put("repeatableChanges", repeatableChanges);
        out.put("highestAppliedVersion", highestApplied);
        out.put("summary", passed
                ? "版本迁移台账一致性校验通过（共核验 " + entries.size() + " 个版本，零漂移、零乱序"
                + (!repeatableChanges.isEmpty() ? ("，检测到 " + repeatableChanges.size() + " 项 R__ 脚本待重放") : "") + "）"
                : "校验发现异常：" + drifts.size() + " 项校验和漂移、" + outOfOrder.size() + " 项乱序版本");
        return out;
    }

    public Map<String, Object> applyMigrationTicket(SysUser user, Long id, Map<String, Object> req) {
        requireUser(user);
        SchemaMigrationLedger entry = requireMigrationEntry(user, id);
        dbInstanceService.requireInstanceAccess(entry.getInstanceId(), user);

        if (isExecutedMigrationState(entry.getState())) {
            throw new BusinessException("A0400", "迁移版本 V" + entry.getVersionTag() + " 已应用或已基线化，禁止重复提单");
        }
        String liveCrc = computeCrc32Hex(entry.getScriptSql());
        if (!liveCrc.equalsIgnoreCase(nz(entry.getChecksumCrc32()))) {
            throw new BusinessException("A0403", "安全拦截：版本 V" + entry.getVersionTag() + " 校验和漂移，拒绝下发变更工单");
        }

        boolean allowOutOfOrder = req != null && Boolean.TRUE.equals(parseBool(req.get("allowOutOfOrder")));
        if ("OUT_OF_ORDER".equalsIgnoreCase(entry.getState()) && !allowOutOfOrder) {
            throw new BusinessException("A0400", "版本 V" + entry.getVersionTag() + " 属于乱序迁移脚本，请显式确认 allowOutOfOrder=true 后再提交工单");
        }
        if (ticketService == null) {
            throw new BusinessException("B0500", "工单审批服务暂不可用");
        }

        String rollbackSql = req != null && req.get("rollbackSql") != null ? String.valueOf(req.get("rollbackSql")) : null;
        String reason = "[Schema 迁移 V" + entry.getVersionTag() + "] " + entry.getDescription()
                + " (" + entry.getScriptName() + ", CRC32=" + entry.getChecksumCrc32() + ")";

        long startMs = clock.millis();
        SqlTicket ticket;
        try {
            ticket = ticketService.submitTicket(
                    user.getUsername(),
                    entry.getInstanceId(),
                    entry.getDbName(),
                    "DDL_CHANGE",
                    reason,
                    entry.getScriptSql(),
                    null,
                    null,
                    rollbackSql,
                    null);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "提交迁移工单失败：" + ex.getMessage());
        }

        entry.setTicketId(ticket.getId());
        entry.setState("EXECUTED".equalsIgnoreCase(ticket.getStatus()) ? "APPLIED" : "TICKET_SUBMITTED");
        entry.setInstalledBy(user.getUsername());
        entry.setExecutionMs(Math.max(1L, clock.millis() - startMs));
        entry.setInstalledAt(nowDate());
        migrationMapper.updateById(entry);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ledger", toMigrationView(entry));
        out.put("ticketId", ticket.getId());
        out.put("ticketStatus", ticket.getStatus());
        out.put("message", "已为迁移版本 V" + entry.getVersionTag() + " 创建受控审批工单 #" + ticket.getId());
        return out;
    }

    /**
     * 为已登记的 U__ 降级脚本（或 V__ 对应的成对 U__ 脚本）生成受控降级审批工单
     */
    public Map<String, Object> createUndoMigrationTicket(SysUser user, Long id, Map<String, Object> req) {
        requireUser(user);
        SchemaMigrationLedger entry = requireMigrationEntry(user, id);
        dbInstanceService.requireInstanceAccess(entry.getInstanceId(), user);

        String mType = inferMigrationType(entry.getVersionTag(), entry.getScriptName());
        SchemaMigrationLedger undoEntry;
        SchemaMigrationLedger versionedEntry = null;
        if ("UNDO".equals(mType)) {
            undoEntry = entry;
        } else if ("VERSIONED".equals(mType)) {
            versionedEntry = entry;
            String expectedUndoTag = "U" + entry.getVersionTag();
            undoEntry = migrationMapper.selectOne(new QueryWrapper<SchemaMigrationLedger>()
                    .eq("tenant_id", currentTenant(user))
                    .eq("instance_id", entry.getInstanceId())
                    .eq("db_name", entry.getDbName())
                    .eq("version_tag", expectedUndoTag)
                    .last("LIMIT 1"));
            if (undoEntry == null) {
                throw new BusinessException("A0404", "未找到与 V" + entry.getVersionTag()
                        + " 成对登记的降级脚本 [" + expectedUndoTag + "__*.sql]，请先导入对应的 U__ 脚本");
            }
        } else {
            throw new BusinessException("A0400", "可重复迁移脚本 R__ 不支持成对 U__ 降级，请通过修改 R__ 脚本正文重新应用");
        }

        String liveCrc = computeCrc32Hex(undoEntry.getScriptSql());
        if (!liveCrc.equalsIgnoreCase(nz(undoEntry.getChecksumCrc32()))) {
            throw new BusinessException("A0403", "安全拦截：降级脚本 " + undoEntry.getVersionTag() + " 校验和漂移，拒绝下发降级工单");
        }
        if (ticketService == null) {
            throw new BusinessException("B0500", "工单审批服务暂不可用");
        }

        String reason = "[Schema 降级回滚 " + undoEntry.getVersionTag() + "] " + undoEntry.getDescription()
                + " (" + undoEntry.getScriptName() + ", CRC32=" + undoEntry.getChecksumCrc32() + ")";
        long startMs = clock.millis();
        SqlTicket ticket;
        try {
            ticket = ticketService.submitTicket(
                    user.getUsername(),
                    undoEntry.getInstanceId(),
                    undoEntry.getDbName(),
                    "DDL_CHANGE",
                    reason,
                    undoEntry.getScriptSql(),
                    null,
                    null,
                    versionedEntry != null ? versionedEntry.getScriptSql() : null,
                    null);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "提交降级回滚工单失败：" + ex.getMessage());
        }

        undoEntry.setTicketId(ticket.getId());
        undoEntry.setState("EXECUTED".equalsIgnoreCase(ticket.getStatus()) ? "UNDONE" : "UNDO_TICKET_SUBMITTED");
        undoEntry.setInstalledBy(user.getUsername());
        undoEntry.setExecutionMs(Math.max(1L, clock.millis() - startMs));
        undoEntry.setInstalledAt(nowDate());
        migrationMapper.updateById(undoEntry);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("undoLedger", toMigrationView(undoEntry));
        out.put("versionedLedger", versionedEntry != null ? toMigrationView(versionedEntry) : null);
        out.put("ticketId", ticket.getId());
        out.put("ticketStatus", ticket.getStatus());
        out.put("message", "已为降级脚本 " + undoEntry.getVersionTag() + " 创建受控回滚审批工单 #" + ticket.getId());
        return out;
    }

    /**
     * Git Push Webhook 自动同步 migrations/*.sql 脚本至迁移台账（支持 V__ / R__ / U__）
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> ingestGitPushMigrationsWebhook(SysUser user, Map<String, Object> payload) {
        requireUser(user);
        Long instanceId = parseLong(payload.get("instanceId"));
        String dbName = requireSafeDbName(str(payload.get("dbName")), "目标数据库");
        if (instanceId == null) {
            throw new BusinessException("A0400", "Git Push Webhook 同步必须指定目标数据库实例 ID");
        }
        dbInstanceService.requireInstanceAccess(instanceId, user);

        String branch = str(payload.get("ref")).isEmpty() ? str(payload.get("branch")) : str(payload.get("ref"));
        String commitSha = str(payload.get("after")).isEmpty() ? str(payload.get("commitSha")) : str(payload.get("after"));
        boolean autoCreateTickets = Boolean.TRUE.equals(parseBool(payload.get("autoCreateTickets")));

        List<Map<String, Object>> candidateFiles = new ArrayList<>();
        if (payload.get("files") instanceof List<?> rawFiles) {
            for (Object f : rawFiles) {
                if (f instanceof Map<?, ?> fm) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    fm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    candidateFiles.add(copy);
                }
            }
        }
        if (payload.get("commits") instanceof List<?> commits) {
            for (Object c : commits) {
                if (c instanceof Map<?, ?> cm && cm.get("files") instanceof List<?> cFiles) {
                    for (Object f : cFiles) {
                        if (f instanceof Map<?, ?> fm) {
                            Map<String, Object> copy = new LinkedHashMap<>();
                            fm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                            candidateFiles.add(copy);
                        }
                    }
                }
            }
        }
        if (candidateFiles.isEmpty()) {
            throw new BusinessException("A0400", "Webhook 载荷未包含任何迁移文件变更记录（files）");
        }

        List<Map<String, Object>> matchedScripts = new ArrayList<>();
        int ignoredCount = 0;
        for (Map<String, Object> f : candidateFiles) {
            String path = str(f.get("path")).isEmpty() ? str(f.get("scriptName")) : str(f.get("path"));
            String content = f.get("content") != null ? String.valueOf(f.get("content"))
                    : (f.get("scriptSql") != null ? String.valueOf(f.get("scriptSql")) : "");
            if (path.isEmpty() || content.isBlank()) {
                ignoredCount++;
                continue;
            }
            String normPath = path.replace('\\', '/');
            if (normPath.contains("..") || normPath.startsWith("/")) {
                throw new BusinessException("A0403", "安全拦截：Git Webhook 文件路径包含非法路径穿越片段：" + path);
            }
            boolean inMigrationsDir = normPath.toLowerCase(Locale.ROOT).contains("migrations/")
                    || normPath.toLowerCase(Locale.ROOT).contains("db/migration/");
            if (!inMigrationsDir || !normPath.toLowerCase(Locale.ROOT).endsWith(".sql")) {
                ignoredCount++;
                continue;
            }
            // 仅接纳符合 V__ / R__ / U__ 命名的合法脚本
            try {
                parseMigrationFilename(normPath);
                matchedScripts.add(Map.of("scriptName", normPath, "scriptSql", content));
            } catch (BusinessException ignored) {
                ignoredCount++;
            }
        }

        if (matchedScripts.isEmpty()) {
            return Map.of(
                    "commitSha", commitSha,
                    "branch", branch,
                    "matchedFilesCount", 0,
                    "ignoredFilesCount", ignoredCount,
                    "message", "本次 Git Push 变更中无符合 migrations/*.sql 命名规范的迁移脚本"
            );
        }

        Map<String, Object> importResult = importMigrations(user, Map.of(
                "instanceId", instanceId,
                "dbName", dbName,
                "scripts", matchedScripts
        ));

        List<Map<String, Object>> autoTickets = new ArrayList<>();
        if (autoCreateTickets && ticketService != null && importResult.get("records") instanceof List<?> records) {
            for (Object recObj : records) {
                if (recObj instanceof Map<?, ?> rec) {
                    Long recId = parseLong(rec.get("id"));
                    String st = str(rec.get("state"));
                    if (recId != null && ("PENDING".equals(st) || "PENDING_REAPPLY".equals(st))) {
                        autoTickets.add(applyMigrationTicket(user, recId, Collections.emptyMap()));
                    }
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commitSha", commitSha);
        out.put("branch", branch);
        out.put("matchedFilesCount", matchedScripts.size());
        out.put("ignoredFilesCount", ignoredCount);
        out.put("importResult", importResult);
        out.put("autoTickets", autoTickets);
        out.put("summary", "Git Push 自动同步完成：纳管 " + matchedScripts.size() + " 个迁移脚本，忽略 " + ignoredCount + " 个非迁移文件");
        return out;
    }

    private static boolean isExecutedMigrationState(String state) {
        if (state == null) return false;
        String s = state.trim().toUpperCase(Locale.ROOT);
        return "APPLIED".equals(s) || "BASELINE".equals(s) || "BASELINED".equals(s) || "EXECUTED".equals(s);
    }

    // =========================================================================
    // 3. 生产 SQL 流量回放与影子压测
    // =========================================================================

    public List<Map<String, Object>> listReplayJobs(SysUser user, Long sourceInstanceId, String status) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<WorkloadReplayJob> qw = new QueryWrapper<WorkloadReplayJob>()
                .eq("tenant_id", tenantId)
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (sourceInstanceId != null) {
            qw.eq("source_instance_id", sourceInstanceId);
        }
        if (status != null && !status.isBlank()) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        List<WorkloadReplayJob> rows = replayJobMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (WorkloadReplayJob j : rows) {
                out.add(toReplayJobView(j));
            }
        }
        return out;
    }

    public Map<String, Object> captureWorkload(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long sourceInstanceId = parseLong(req.get("sourceInstanceId"));
        Long targetInstanceId = parseLong(req.get("targetInstanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        if (sourceInstanceId == null || targetInstanceId == null) {
            throw new BusinessException("A0400", "必须指定流量采集源实例与影子回放目标实例");
        }
        DbInstance srcInst = dbInstanceService.requireInstanceAccess(sourceInstanceId, user);
        dbInstanceService.requireInstanceAccess(targetInstanceId, user);

        int speedMultiplier = normalizeSpeedMultiplier(parseInt(req.get("speedMultiplier")));
        String jobName = str(req.get("jobName"));
        if (jobName.isEmpty()) {
            jobName = "影子流量回放-" + dbName + "-" + speedMultiplier + "x";
        }
        if (jobName.length() > 160) {
            jobName = jobName.substring(0, 160);
        }

        int limit = parseInt(req.get("limit")) != null ? Math.min(Math.max(1, parseInt(req.get("limit"))), MAX_REPLAY_QUERIES) : 50;
        String srcDbType = JdbcUrlSecurityValidator.validateDbType(srcInst.getDbType());

        List<Map<String, Object>> captured = new ArrayList<>();
        int skippedNonReadOnly = 0;

        if (req.get("queries") instanceof List<?> supplied && !supplied.isEmpty()) {
            long prevTs = -1L;
            for (Object item : supplied) {
                String sql = item instanceof Map<?, ?> m ? str(m.get("sql")) : str(item);
                if (sql.isEmpty()) continue;
                // 用户显式传入的语句严格按只读校验，发现写/DDL 立即阻断
                SqlQueryService.validateReadOnlySql(sql, false, srcDbType);
                Map<String, Object> q = new LinkedHashMap<>();
                q.put("sql", sql);
                if (item instanceof Map<?, ?> m) {
                    if (parseLong(m.get("sourceCostMs")) != null) {
                        q.put("sourceCostMs", parseLong(m.get("sourceCostMs")));
                    }
                    Long ts = parseLong(m.get("timestampMs"));
                    if (ts == null) ts = parseLong(m.get("capturedAtMs"));
                    Long explicitGap = parseLong(m.get("interArrivalMs"));
                    if (ts != null) {
                        q.put("timestampMs", ts);
                        long gap = prevTs >= 0 ? Math.max(0L, ts - prevTs) : 0L;
                        q.put("interArrivalMs", explicitGap != null ? Math.max(0L, explicitGap) : gap);
                        prevTs = ts;
                    } else if (explicitGap != null) {
                        q.put("interArrivalMs", Math.max(0L, explicitGap));
                    }
                }
                captured.add(q);
                if (captured.size() >= MAX_REPLAY_QUERIES) break;
            }
        } else {
            if (queryAuditLogMapper == null) {
                throw new BusinessException("A0400", "请提供待回放的只读 SQL 列表或确保查询审计日志可用");
            }
            QueryWrapper<QueryAuditLog> qw = new QueryWrapper<QueryAuditLog>()
                    .eq("tenant_id", currentTenant(user))
                    .eq("instance_id", sourceInstanceId)
                    .eq("db_name", dbName)
                    .eq("status", "SUCCESS")
                    .orderByDesc("id")
                    .last("LIMIT " + limit);
            Integer sinceMinutes = parseInt(req.get("sinceMinutes"));
            if (sinceMinutes != null && sinceMinutes > 0) {
                qw.ge("create_time", new Date(clock.millis() - sinceMinutes * 60_000L));
            }
            List<QueryAuditLog> logs = queryAuditLogMapper.selectList(qw);
            if (logs != null) {
                // 按真实采集时间升序排列以便按真实请求到达间隔做时间戳配速回放
                List<QueryAuditLog> ordered = new ArrayList<>(logs);
                ordered.sort(Comparator.comparingLong(l -> l != null && l.getCreateTime() != null ? l.getCreateTime().getTime() : 0L));
                long prevTs = -1L;
                for (QueryAuditLog logRow : ordered) {
                    if (logRow == null || logRow.getSqlText() == null || logRow.getSqlText().isBlank()) continue;
                    try {
                        SqlQueryService.validateReadOnlySql(logRow.getSqlText(), false, srcDbType);
                        Map<String, Object> q = new LinkedHashMap<>();
                        q.put("sql", logRow.getSqlText().trim());
                        q.put("sourceCostMs", logRow.getCostMs() != null ? logRow.getCostMs() : 0L);
                        q.put("auditLogId", logRow.getId());
                        if (logRow.getCreateTime() != null) {
                            long ts = logRow.getCreateTime().getTime();
                            q.put("timestampMs", ts);
                            q.put("interArrivalMs", prevTs >= 0 ? Math.max(0L, ts - prevTs) : 0L);
                            prevTs = ts;
                        }
                        captured.add(q);
                    } catch (BusinessException ignored) {
                        skippedNonReadOnly++;
                    }
                }
            }
        }

        if (captured.isEmpty()) {
            throw new BusinessException("A0400", "未采集到合法的只读 SQL 流量，请调整时间范围或手动提供只读查询语句");
        }

        WorkloadReplayJob job = WorkloadReplayJob.builder()
                .tenantId(currentTenant(user))
                .jobName(jobName)
                .sourceInstanceId(sourceInstanceId)
                .targetInstanceId(targetInstanceId)
                .dbName(dbName)
                .speedMultiplier(speedMultiplier)
                .capturedQueriesJson(toJson(captured))
                .totalQueries(captured.size())
                .errorCount(0)
                .resultDiffCount(0)
                .p95SourceMs(0L)
                .p95TargetMs(0L)
                .status("CAPTURED")
                .createdBy(user.getId())
                .createdAt(nowDate())
                .build();
        replayJobMapper.insert(job);

        Map<String, Object> out = toReplayJobView(job);
        out.put("skippedNonReadOnly", skippedNonReadOnly);
        return out;
    }

    public Map<String, Object> executeReplayJob(SysUser user, Long id, Map<String, Object> opts) {
        requireUser(user);
        WorkloadReplayJob job = requireReplayJob(user, id);
        DbInstance srcInst = dbInstanceService.requireInstanceAccess(job.getSourceInstanceId(), user);
        DbInstance tgtInst = dbInstanceService.requireInstanceAccess(job.getTargetInstanceId(), user);

        String srcType = JdbcUrlSecurityValidator.validateDbType(srcInst.getDbType());
        String tgtType = JdbcUrlSecurityValidator.validateDbType(tgtInst.getDbType());
        String dbName = requireSafeDbName(job.getDbName(), "目标数据库");

        List<Map<String, Object>> capturedQueries = parseListOfMaps(job.getCapturedQueriesJson());
        if (capturedQueries.isEmpty()) {
            throw new BusinessException("A0400", "该回放任务不包含任何待执行的只读 SQL 语句");
        }

        // 执行前再次全量只读校验（纵深防御）
        for (Map<String, Object> q : capturedQueries) {
            String sql = str(q.get("sql"));
            SqlQueryService.validateReadOnlySql(sql, false, tgtType);
        }

        int speed = normalizeSpeedMultiplier(opts != null && parseInt(opts.get("speedMultiplier")) != null
                ? parseInt(opts.get("speedMultiplier")) : job.getSpeedMultiplier());
        int timeoutSec = opts != null && parseInt(opts.get("timeoutSec")) != null
                ? Math.min(Math.max(2, parseInt(opts.get("timeoutSec"))), 30) : 10;
        boolean compareLiveSource = opts == null || !Boolean.FALSE.equals(parseBool(opts.get("compareLiveSource")));
        boolean asyncMode = opts != null && Boolean.TRUE.equals(parseBool(opts.get("async")));
        boolean paceByTimestamp = opts != null && Boolean.TRUE.equals(parseBool(opts.get("paceByTimestamp")));
        long maxSingleGapMs = (opts != null && parseLong(opts.get("maxSingleGapMs")) != null)
                ? Math.max(0L, Math.min(parseLong(opts.get("maxSingleGapMs")), 10_000L)) : 2_000L;
        boolean compareExplain = opts != null && Boolean.TRUE.equals(parseBool(opts.get("compareExplain")));
        int explainSampleLimit = (opts != null && parseInt(opts.get("explainSampleLimit")) != null)
                ? Math.max(1, Math.min(parseInt(opts.get("explainSampleLimit")), 200)) : 50;

        job.setSpeedMultiplier(speed);
        job.setStatus("RUNNING");
        replayJobMapper.updateById(job);

        if (asyncMode) {
            String tenantSnap = currentTenant(user);
            Map<String, Object> initialProgress = new LinkedHashMap<>();
            initialProgress.put("jobId", job.getId());
            initialProgress.put("status", "RUNNING");
            initialProgress.put("totalQueries", capturedQueries.size());
            initialProgress.put("completedQueries", 0);
            initialProgress.put("percent", 0);
            initialProgress.put("startedAt", clock.millis());
            asyncReplayProgress.put(job.getId(), initialProgress);

            asyncReplayExecutor.submit(() -> {
                TenantContextHolder.setTenantId(tenantSnap);
                try {
                    runReplayJobInternal(user, job, srcInst, tgtInst, srcType, tgtType, dbName,
                            capturedQueries, speed, timeoutSec, compareLiveSource,
                            paceByTimestamp, maxSingleGapMs, compareExplain, explainSampleLimit);
                } catch (Exception ex) {
                    log.warn("[AsyncReplay] 后台回放任务 #{} 失败: {}", job.getId(), ex.getMessage());
                } finally {
                    TenantContextHolder.clear();
                }
            });

            Map<String, Object> asyncOut = toReplayJobView(job);
            asyncOut.put("async", true);
            asyncOut.put("progress", initialProgress);
            asyncOut.put("message", "已提交异步影子回放任务（共 " + capturedQueries.size() + " 条 SQL），可通过状态接口轮询进度");
            return asyncOut;
        }

        return runReplayJobInternal(user, job, srcInst, tgtInst, srcType, tgtType, dbName,
                capturedQueries, speed, timeoutSec, compareLiveSource,
                paceByTimestamp, maxSingleGapMs, compareExplain, explainSampleLimit);
    }

    public Map<String, Object> getReplayJobStatus(SysUser user, Long id) {
        requireUser(user);
        WorkloadReplayJob job = requireReplayJob(user, id);
        Map<String, Object> view = toReplayJobView(job);
        Map<String, Object> progress = asyncReplayProgress.get(job.getId());
        if (progress != null) {
            view.put("progress", progress);
        }
        return view;
    }

    private Map<String, Object> runReplayJobInternal(
            SysUser user,
            WorkloadReplayJob job,
            DbInstance srcInst,
            DbInstance tgtInst,
            String srcType,
            String tgtType,
            String dbName,
            List<Map<String, Object>> capturedQueries,
            int speed,
            int timeoutSec,
            boolean compareLiveSource,
            boolean paceByTimestamp,
            long maxSingleGapMs,
            boolean compareExplain,
            int explainSampleLimit) {
        int concurrency = switch (speed) {
            case 5 -> Math.min(16, capturedQueries.size());
            case 2 -> Math.min(8, capturedQueries.size());
            default -> Math.min(4, capturedQueries.size());
        };
        concurrency = Math.max(1, concurrency);

        String tenantSnapshot = currentTenant(user);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        List<Future<ReplayItemOutcome>> futures = new ArrayList<>(capturedQueries.size());
        AtomicInteger completedCounter = new AtomicInteger(0);
        AtomicLong totalPacedWaitMs = new AtomicLong(0L);
        Set<String> explainedTemplates = ConcurrentHashMap.newKeySet();

        try {
            for (int i = 0; i < capturedQueries.size(); i++) {
                final int idx = i;
                final Map<String, Object> qMap = capturedQueries.get(i);
                final String sql = str(qMap.get("sql"));
                final Long recordedSourceMs = parseLong(qMap.get("sourceCostMs"));
                final long interArrivalMs = parseLong(qMap.get("interArrivalMs")) != null
                        ? Math.max(0L, parseLong(qMap.get("interArrivalMs"))) : 0L;

                if (paceByTimestamp && i > 0 && interArrivalMs > 0L) {
                    long pacedDelay = computePacedDelayMs(interArrivalMs, speed, maxSingleGapMs);
                    if (pacedDelay > 0L) {
                        replaySleeper.sleep(pacedDelay);
                        totalPacedWaitMs.addAndGet(pacedDelay);
                    }
                }

                final boolean runExplainForItem = compareExplain && compareLiveSource
                        && explainedTemplates.size() < explainSampleLimit
                        && explainedTemplates.add(sql.replaceAll("\\s+", " ").trim());

                futures.add(pool.submit(() -> {
                    TenantContextHolder.setTenantId(tenantSnapshot);
                    try {
                        MaskedQueryExecution srcExec = null;
                        long srcMs;
                        if (compareLiveSource) {
                            srcExec = executeMaskedReadOnlySafe(srcInst, srcType, dbName, sql, timeoutSec, 500, user, false);
                            srcMs = srcExec.durationMs();
                        } else {
                            srcMs = recordedSourceMs != null ? recordedSourceMs : 0L;
                        }
                        MaskedQueryExecution tgtExec = executeMaskedReadOnlySafe(tgtInst, tgtType, dbName, sql, timeoutSec, 500, user, false);
                        long tgtMs = tgtExec.durationMs();

                        boolean hasError = !tgtExec.success();
                        boolean hasDiff = false;
                        String srcHash = srcExec != null && srcExec.success() ? computeMaskedRowsDigest(srcExec.columns(), srcExec.rows()) : null;
                        String tgtHash = tgtExec.success() ? computeMaskedRowsDigest(tgtExec.columns(), tgtExec.rows()) : null;
                        int srcRows = srcExec != null ? srcExec.rows().size() : -1;
                        int tgtRows = tgtExec.rows().size();

                        if (srcExec != null && srcExec.success() && tgtExec.success()) {
                            hasDiff = (srcRows != tgtRows) || !Objects.equals(srcHash, tgtHash);
                        }

                        String srcExplainType = null;
                        String tgtExplainType = null;
                        boolean fullScanRegression = false;
                        if (runExplainForItem && tgtExec.success()) {
                            srcExplainType = probeExplainAccessTypeSafe(srcInst, srcType, dbName, sql, timeoutSec);
                            tgtExplainType = probeExplainAccessTypeSafe(tgtInst, tgtType, dbName, sql, timeoutSec);
                            fullScanRegression = isFullScanRegression(srcExplainType, tgtExplainType);
                        }

                        int done = completedCounter.incrementAndGet();
                        Map<String, Object> prog = asyncReplayProgress.get(job.getId());
                        if (prog != null) {
                            prog.put("completedQueries", done);
                            prog.put("percent", Math.min(100, (int) ((done * 100L) / Math.max(1, capturedQueries.size()))));
                        }

                        return new ReplayItemOutcome(idx, sql, srcMs, tgtMs, srcRows, tgtRows,
                                srcHash, tgtHash, hasDiff, hasError, tgtExec.errorMessage(),
                                srcExplainType, tgtExplainType, fullScanRegression);
                    } finally {
                        TenantContextHolder.clear();
                    }
                }));
            }

            List<Long> sourceLatencies = new ArrayList<>();
            List<Long> targetLatencies = new ArrayList<>();
            List<Map<String, Object>> items = new ArrayList<>();
            List<Map<String, Object>> errors = new ArrayList<>();
            List<Map<String, Object>> diffs = new ArrayList<>();
            List<Map<String, Object>> regressions = new ArrayList<>();
            List<Map<String, Object>> explainRegressions = new ArrayList<>();
            int errorCount = 0;
            int diffCount = 0;

            for (Future<ReplayItemOutcome> f : futures) {
                ReplayItemOutcome item = f.get(timeoutSec + 10L, TimeUnit.SECONDS);
                sourceLatencies.add(item.sourceMs());
                targetLatencies.add(item.targetMs());
                double ratio = item.sourceMs() > 0 ? round2((double) item.targetMs() / (double) item.sourceMs())
                        : (item.targetMs() > 0 ? round2((double) item.targetMs()) : 1.0d);
                if (items.size() < 500) {
                    Map<String, Object> rowItem = new LinkedHashMap<>();
                    rowItem.put("index", item.index());
                    rowItem.put("sql", truncate(item.sql(), 300));
                    rowItem.put("sourceMs", item.sourceMs());
                    rowItem.put("targetMs", item.targetMs());
                    rowItem.put("regressionRatio", ratio);
                    rowItem.put("sourceRows", item.sourceRows());
                    rowItem.put("targetRows", item.targetRows());
                    rowItem.put("resultMatched", !item.error() && !item.diff());
                    rowItem.put("error", item.errorMessage());
                    if (item.sourceExplainType() != null || item.targetExplainType() != null) {
                        rowItem.put("sourceExplainType", item.sourceExplainType());
                        rowItem.put("targetExplainType", item.targetExplainType());
                        rowItem.put("fullScanRegression", item.fullScanRegression());
                    }
                    items.add(rowItem);
                }
                if (item.error()) {
                    errorCount++;
                    if (errors.size() < 200) {
                        Map<String, Object> err = new LinkedHashMap<>();
                        err.put("index", item.index());
                        err.put("sql", truncate(item.sql(), 300));
                        err.put("error", item.errorMessage());
                        errors.add(err);
                    }
                }
                if (item.diff()) {
                    diffCount++;
                    if (diffs.size() < 200) {
                        Map<String, Object> df = new LinkedHashMap<>();
                        df.put("index", item.index());
                        df.put("sql", truncate(item.sql(), 300));
                        df.put("sourceRows", item.sourceRows());
                        df.put("targetRows", item.targetRows());
                        df.put("sourceChecksum", item.sourceHash());
                        df.put("targetChecksum", item.targetHash());
                        diffs.add(df);
                    }
                }
                if (!item.error() && item.targetMs() > Math.max(5L, (long) (item.sourceMs() * 1.5d))) {
                    if (regressions.size() < 200) {
                        Map<String, Object> reg = new LinkedHashMap<>();
                        reg.put("index", item.index());
                        reg.put("sql", truncate(item.sql(), 300));
                        reg.put("sourceMs", item.sourceMs());
                        reg.put("targetMs", item.targetMs());
                        reg.put("deltaMs", item.targetMs() - item.sourceMs());
                        regressions.add(reg);
                    }
                }
                if (item.fullScanRegression()) {
                    Map<String, Object> exReg = new LinkedHashMap<>();
                    exReg.put("index", item.index());
                    exReg.put("sql", truncate(item.sql(), 300));
                    exReg.put("sourceAccessType", item.sourceExplainType());
                    exReg.put("targetAccessType", item.targetExplainType());
                    exReg.put("warning", "执行计划发生全表扫描退化：" + item.sourceExplainType() + " -> " + item.targetExplainType());
                    explainRegressions.add(exReg);
                }
            }

            Collections.sort(sourceLatencies);
            Collections.sort(targetLatencies);

            long p50Src = computePercentile(sourceLatencies, 50);
            long p95Src = computePercentile(sourceLatencies, 95);
            long p99Src = computePercentile(sourceLatencies, 99);
            long p50Tgt = computePercentile(targetLatencies, 50);
            long p95Tgt = computePercentile(targetLatencies, 95);
            long p99Tgt = computePercentile(targetLatencies, 99);
            double avgSrc = averageMs(sourceLatencies);
            double avgTgt = averageMs(targetLatencies);
            double p95Ratio = p95Src > 0 ? round2((double) p95Tgt / (double) p95Src) : (p95Tgt > 0 ? round2((double) p95Tgt) : 1.0d);

            Map<String, Object> latencyMatrix = new LinkedHashMap<>();
            latencyMatrix.put("p50SourceMs", p50Src);
            latencyMatrix.put("p50TargetMs", p50Tgt);
            latencyMatrix.put("p95SourceMs", p95Src);
            latencyMatrix.put("p95TargetMs", p95Tgt);
            latencyMatrix.put("p99SourceMs", p99Src);
            latencyMatrix.put("p99TargetMs", p99Tgt);
            latencyMatrix.put("avgSourceMs", avgSrc);
            latencyMatrix.put("avgTargetMs", avgTgt);
            latencyMatrix.put("p95RegressionRatio", p95Ratio);

            Map<String, Object> report = new LinkedHashMap<>();
            report.put("speedMultiplier", speed);
            report.put("concurrency", concurrency);
            report.put("pacedByTimestamp", paceByTimestamp);
            report.put("totalPacedWaitMs", totalPacedWaitMs.get());
            report.put("totalQueries", capturedQueries.size());
            report.put("errorCount", errorCount);
            report.put("resultDiffCount", diffCount);
            report.put("regressionCount", regressions.size());
            report.put("explainRegressionCount", explainRegressions.size());
            report.put("p50SourceMs", p50Src);
            report.put("p50TargetMs", p50Tgt);
            report.put("p95SourceMs", p95Src);
            report.put("p95TargetMs", p95Tgt);
            report.put("p99SourceMs", p99Src);
            report.put("p99TargetMs", p99Tgt);
            report.put("latencyMatrix", latencyMatrix);
            report.put("items", items);
            report.put("errors", errors);
            report.put("diffs", diffs);
            report.put("regressions", regressions);
            report.put("explainRegressions", explainRegressions);

            job.setErrorCount(errorCount);
            job.setResultDiffCount(diffCount);
            job.setP95SourceMs(p95Src);
            job.setP95TargetMs(p95Tgt);
            job.setReportJson(toJson(report));
            job.setStatus("COMPLETED");
            job.setFinishedAt(nowDate());
            replayJobMapper.updateById(job);

            Map<String, Object> prog = asyncReplayProgress.get(job.getId());
            if (prog != null) {
                prog.put("status", "COMPLETED");
                prog.put("completedQueries", capturedQueries.size());
                prog.put("percent", 100);
                prog.put("finishedAt", clock.millis());
            }

            Map<String, Object> out = toReplayJobView(job);
            out.put("report", report);
            out.put("explainRegressionCount", explainRegressions.size());
            out.put("totalPacedWaitMs", totalPacedWaitMs.get());
            return out;
        } catch (BusinessException be) {
            job.setStatus("FAILED");
            job.setFinishedAt(nowDate());
            replayJobMapper.updateById(job);
            Map<String, Object> prog = asyncReplayProgress.get(job.getId());
            if (prog != null) prog.put("status", "FAILED");
            throw be;
        } catch (Exception ex) {
            job.setStatus("FAILED");
            job.setFinishedAt(nowDate());
            replayJobMapper.updateById(job);
            Map<String, Object> prog = asyncReplayProgress.get(job.getId());
            if (prog != null) prog.put("status", "FAILED");
            throw new BusinessException("B0500", "影子流量回放执行失败：" + SqlQueryService.sanitizeDbError(ex));
        } finally {
            pool.shutdownNow();
        }
    }

    public static long computePacedDelayMs(long interArrivalMs, int speedMultiplier, long maxSingleGapMs) {
        if (interArrivalMs <= 0L) return 0L;
        int mult = Math.max(1, speedMultiplier);
        long scaled = interArrivalMs / mult;
        return maxSingleGapMs > 0L ? Math.min(scaled, maxSingleGapMs) : scaled;
    }

    public static String extractExplainAccessType(String dbType, List<Map<String, Object>> explainRows) {
        if (explainRows == null || explainRows.isEmpty()) return "UNKNOWN";
        String type = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        boolean sawFullScan = false;
        String bestObserved = "UNKNOWN";

        for (Map<String, Object> row : explainRows) {
            if (row == null) continue;
            if ("postgresql".equals(type) || "postgres".equals(type) || "opengauss".equals(type) || "kingbase".equals(type)) {
                for (Object val : row.values()) {
                    if (val == null) continue;
                    String line = String.valueOf(val);
                    if (line.contains("Seq Scan")) {
                        sawFullScan = true;
                        bestObserved = "Seq Scan";
                    } else if (!sawFullScan && (line.contains("Index Only Scan") || line.contains("Index Scan") || line.contains("Bitmap Index Scan"))) {
                        bestObserved = line.contains("Index Only Scan") ? "Index Only Scan"
                                : (line.contains("Bitmap Index Scan") ? "Bitmap Index Scan" : "Index Scan");
                    }
                }
            } else {
                Object accessObj = getRowValueIgnoreCase(row, "type");
                if (accessObj != null) {
                    String acc = String.valueOf(accessObj).trim();
                    if ("ALL".equalsIgnoreCase(acc)) {
                        sawFullScan = true;
                        bestObserved = "ALL";
                    } else if (!sawFullScan && !acc.isEmpty()) {
                        bestObserved = acc;
                    }
                }
                for (Object val : row.values()) {
                    if (val != null && String.valueOf(val).toUpperCase(Locale.ROOT).contains("TABLE ACCESS FULL")) {
                        sawFullScan = true;
                        bestObserved = "TABLE ACCESS FULL";
                    }
                }
            }
        }
        return bestObserved;
    }

    public static boolean isFullScanRegression(String sourceAccessType, String targetAccessType) {
        if (sourceAccessType == null || targetAccessType == null) return false;
        if ("UNKNOWN".equalsIgnoreCase(sourceAccessType) || "UNKNOWN".equalsIgnoreCase(targetAccessType)) return false;
        boolean srcFull = isFullTableScanAccess(sourceAccessType);
        boolean tgtFull = isFullTableScanAccess(targetAccessType);
        return !srcFull && tgtFull;
    }

    private static boolean isFullTableScanAccess(String accessType) {
        String up = accessType.trim().toUpperCase(Locale.ROOT);
        return "ALL".equals(up) || up.contains("SEQ SCAN") || up.contains("TABLE ACCESS FULL") || up.contains("FULL_SCAN");
    }

    private String probeExplainAccessTypeSafe(DbInstance inst, String dbType, String dbName, String sql, int timeoutSec) {
        String clean = SqlQueryService.stripLeadingComments(sql.trim());
        if (clean.toUpperCase(Locale.ROOT).startsWith("EXPLAIN")) return "UNKNOWN";
        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, Math.min(timeoutSec, 5));
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(Math.min(timeoutSec, 5));
            st.setMaxRows(50);
            try (ResultSet rs = st.executeQuery("EXPLAIN " + clean)) {
                ResultSetMetaData md = rs.getMetaData();
                int cc = md.getColumnCount();
                List<Map<String, Object>> rows = new ArrayList<>();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cc; i++) {
                        String lbl = md.getColumnLabel(i);
                        if (lbl == null || lbl.isBlank()) lbl = md.getColumnName(i);
                        row.put(lbl != null ? lbl : ("c" + i), rs.getObject(i));
                    }
                    rows.add(row);
                }
                return extractExplainAccessType(dbType, rows);
            }
        } catch (Exception ignored) {
            return "UNKNOWN";
        }
    }

    public static long computePercentile(List<Long> sortedValues, int percentile) {
        if (sortedValues == null || sortedValues.isEmpty()) {
            return 0L;
        }
        int clamped = Math.min(100, Math.max(1, percentile));
        int idx = (int) Math.ceil((clamped / 100.0d) * sortedValues.size()) - 1;
        idx = Math.min(sortedValues.size() - 1, Math.max(0, idx));
        return sortedValues.get(idx);
    }

    private record ReplayItemOutcome(
            int index, String sql, long sourceMs, long targetMs,
            int sourceRows, int targetRows, String sourceHash, String targetHash,
            boolean diff, boolean error, String errorMessage,
            String sourceExplainType, String targetExplainType, boolean fullScanRegression) {
    }

    // =========================================================================
    // 4. 数据库分支沙箱（隔离克隆、脱敏采样、Diff 合并提单与 TTL 自动回收）
    // =========================================================================

    public static String buildBranchSchemaName(String branchName) {
        if (branchName == null || branchName.isBlank()) {
            throw new BusinessException("A0400", "分支名称不能为空");
        }
        String slug = branchName.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (slug.isEmpty()) {
            slug = "dev_" + Long.toHexString(Math.abs(branchName.hashCode()));
        }
        if (slug.length() > 40) {
            slug = slug.substring(0, 40).replaceAll("_+$", "");
        }
        String schema = BRANCH_SCHEMA_PREFIX + slug;
        if (!SAFE_BRANCH_SCHEMA.matcher(schema).matches()) {
            throw new BusinessException("A0400", "生成的分支库名不合法，请使用字母、数字或连字符命名分支");
        }
        return schema;
    }

    public List<Map<String, Object>> listSandboxBranches(SysUser user, Long parentInstanceId, String status) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<DbSandboxBranch> qw = new QueryWrapper<DbSandboxBranch>()
                .eq("tenant_id", tenantId)
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (parentInstanceId != null) {
            qw.eq("parent_instance_id", parentInstanceId);
        }
        if (status != null && !status.isBlank()) {
            qw.eq("status", status.trim().toUpperCase(Locale.ROOT));
        }
        List<DbSandboxBranch> rows = branchMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (DbSandboxBranch b : rows) {
                out.add(toBranchView(b));
            }
        }
        return out;
    }

    public Map<String, Object> createSandboxBranch(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long parentInstanceId = parseLong(req.get("parentInstanceId"));
        String parentDbName = requireSafeDbName(str(req.get("parentDbName")), "主干数据库");
        String branchName = str(req.get("branchName"));
        if (parentInstanceId == null) {
            throw new BusinessException("A0400", "必须指定父数据库实例");
        }
        DbInstance parentInst = dbInstanceService.requireInstanceAccess(parentInstanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(parentInst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);

        String branchSchemaName = buildBranchSchemaName(branchName);
        String seedMode = "MASKED_SAMPLE".equalsIgnoreCase(str(req.get("seedMode"))) ? "MASKED_SAMPLE" : "SCHEMA_ONLY";
        int sampleRowsLimit = parseInt(req.get("sampleRowsLimit")) != null
                ? Math.min(Math.max(1, parseInt(req.get("sampleRowsLimit"))), 2000) : 100;
        int ttlHours = parseInt(req.get("ttlHours")) != null
                ? Math.min(Math.max(1, parseInt(req.get("ttlHours"))), 720) : 24;

        int tablesCloned = 0;
        int seedRowsInserted = 0;
        int maskedColumnsCount = 0;
        int maxTables = parseInt(req.get("maxTables")) != null
                ? Math.max(1, Math.min(parseInt(req.get("maxTables")), MAX_BRANCH_TABLES))
                : MAX_BRANCH_TABLES;
        List<String> topologicalOrder = new ArrayList<>();
        List<Map<String, Object>> deferredCyclicFkViews = new ArrayList<>();
        int fkEdgeCount = 0;

        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(parentInstanceId)
                : Collections.emptyList();

        try (Connection parentConn = openInstanceConnection(parentInst, dbType, parentDbName, 30)) {
            List<SchemaModel.Table> parentTables = SchemaLoader.load(parentConn, dbType, parentDbName, maxTables);

            // 发现物理外键并执行 Kahn 拓扑排序（父表优先于子表，循环外键延迟至建表后 ALTER TABLE 添加）
            List<NextGenGovernanceService.FkEdge> fkEdges = discoverBranchForeignKeys(parentConn, dialect, parentDbName, parentTables);
            fkEdgeCount = fkEdges.size();
            List<String> tableNames = parentTables.stream().map(SchemaModel.Table::name).toList();
            NextGenGovernanceService.TopologicalSortResult topo =
                    NextGenGovernanceService.kahnTopologicalSortTables(tableNames, fkEdges);
            topologicalOrder.addAll(topo.order());

            Map<String, SchemaModel.Table> tableByLower = new LinkedHashMap<>();
            for (SchemaModel.Table t : parentTables) {
                tableByLower.put(t.name().toLowerCase(Locale.ROOT), t);
            }
            List<SchemaModel.Table> orderedTables = new ArrayList<>(parentTables.size());
            for (String tName : topo.order()) {
                SchemaModel.Table found = tableByLower.get(tName.toLowerCase(Locale.ROOT));
                if (found != null) orderedTables.add(found);
            }

            Set<String> cyclicChildTables = new HashSet<>();
            for (NextGenGovernanceService.FkEdge cyc : topo.deferredCyclicFks()) {
                cyclicChildTables.add(cyc.childTable().toLowerCase(Locale.ROOT));
                deferredCyclicFkViews.add(Map.of(
                        "childTable", cyc.childTable(),
                        "childColumn", cyc.childColumn(),
                        "parentTable", cyc.parentTable(),
                        "parentColumn", cyc.parentColumn(),
                        "fkName", cyc.fkName()
                ));
            }

            SchemaDiff allTablesAsNew = SchemaDiffer.compare(orderedTables, Collections.emptyList());
            List<SyncDdlGenerator.TableDdl> createDdls = SyncDdlGenerator.generate(allTablesAsNew, dialect, false);
            Map<String, SyncDdlGenerator.TableDdl> ddlByLower = new LinkedHashMap<>();
            for (SyncDdlGenerator.TableDdl td : createDdls) {
                ddlByLower.put(td.table().toLowerCase(Locale.ROOT), td);
            }

            // 1. 创建隔离分支 Schema / Database
            try (Statement st = parentConn.createStatement()) {
                st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                if (dialect == SqlDialect.MYSQL) {
                    st.execute("CREATE DATABASE IF NOT EXISTS " + dialect.quoteIdentifier(branchSchemaName));
                } else {
                    st.execute("CREATE SCHEMA IF NOT EXISTS " + dialect.quoteIdentifier(branchSchemaName));
                }
            }

            // 2. 按外键拓扑序在分支 Schema 内重建主干表结构（循环 FK 延迟至全表创建后通过 ALTER TABLE 追加）
            try (Connection branchConn = openInstanceConnection(parentInst, dbType, branchSchemaName, 30)) {
                try (Statement st = branchConn.createStatement()) {
                    st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                    if (dialect == SqlDialect.POSTGRES) {
                        try {
                            st.execute("SET search_path TO " + dialect.quoteIdentifier(branchSchemaName));
                        } catch (Exception ignored) {
                        }
                    }
                    for (SchemaModel.Table tbl : orderedTables) {
                        SyncDdlGenerator.TableDdl tddl = ddlByLower.get(tbl.name().toLowerCase(Locale.ROOT));
                        if (tddl == null) continue;
                        boolean stripCyclicFk = cyclicChildTables.contains(tbl.name().toLowerCase(Locale.ROOT));
                        for (String ddlStmt : tddl.statements()) {
                            String trimmedDdl = ddlStmt.trim();
                            if (!trimmedDdl.isEmpty() && !trimmedDdl.startsWith("--")) {
                                if (stripCyclicFk) {
                                    trimmedDdl = stripInlineForeignKeysFromCreateDdl(trimmedDdl);
                                }
                                st.execute(trimmedDdl);
                            }
                        }
                        tablesCloned++;
                    }
                    // 对循环外键在全部表创建完成后通过 ALTER TABLE 补建约束
                    for (NextGenGovernanceService.FkEdge cyc : topo.deferredCyclicFks()) {
                        String alterFk = "ALTER TABLE " + dialect.quoteIdentifier(cyc.childTable())
                                + " ADD CONSTRAINT " + dialect.quoteIdentifier(cyc.fkName())
                                + " FOREIGN KEY (" + dialect.quoteIdentifier(cyc.childColumn()) + ")"
                                + " REFERENCES " + dialect.quoteIdentifier(cyc.parentTable())
                                + " (" + dialect.quoteIdentifier(cyc.parentColumn()) + ")";
                        try {
                            st.execute(alterFk);
                        } catch (Exception ex) {
                            log.debug("[SandboxBranch] 延迟添加循环外键 {} 跳过: {}", cyc.fkName(), ex.getMessage());
                        }
                    }
                }

                // 3. 拓扑序脱敏样本种子数据拷贝（保持父子表参照完整性，FK 敏感列使用确定性 HMAC 一致脱敏）
                if ("MASKED_SAMPLE".equals(seedMode)) {
                    Map<String, List<NextGenGovernanceService.FkEdge>> incomingFksByChild = new HashMap<>();
                    Set<String> fkParticipatingTableCols = new HashSet<>();
                    for (NextGenGovernanceService.FkEdge fk : fkEdges) {
                        incomingFksByChild.computeIfAbsent(fk.childTable().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(fk);
                        fkParticipatingTableCols.add((fk.parentTable() + "." + fk.parentColumn()).toLowerCase(Locale.ROOT));
                        fkParticipatingTableCols.add((fk.childTable() + "." + fk.childColumn()).toLowerCase(Locale.ROOT));
                    }
                    Map<String, Map<String, Set<Object>>> copiedKeysByTableCol = new HashMap<>();
                    String branchHmacSecret = "pacer_branch:" + currentTenant(user) + ":" + parentInstanceId + ":" + branchSchemaName;

                    for (SchemaModel.Table tbl : orderedTables) {
                        if (tbl.columns().isEmpty()) continue;
                        List<String> colNames = tbl.columns().stream().map(SchemaModel.Column::name).toList();
                        Map<String, DataMaskingRule> ruleByCol = indexMaskRulesForTable(activeRules, parentDbName, tbl.name());

                        // 若为子表且父表已有采样主键，按父表已采样键集合过滤拉取以保证外键参照完整
                        List<NextGenGovernanceService.FkEdge> childFks = incomingFksByChild.getOrDefault(
                                tbl.name().toLowerCase(Locale.ROOT), Collections.emptyList());
                        List<Object> filterBindValues = null;
                        String filterCol = null;
                        for (NextGenGovernanceService.FkEdge fk : childFks) {
                            Set<Object> parentVals = copiedKeysByTableCol
                                    .getOrDefault(fk.parentTable().toLowerCase(Locale.ROOT), Collections.emptyMap())
                                    .get(fk.parentColumn().toLowerCase(Locale.ROOT));
                            if (parentVals != null && !parentVals.isEmpty()) {
                                filterCol = fk.childColumn();
                                filterBindValues = new ArrayList<>(parentVals);
                                if (filterBindValues.size() > 200) {
                                    filterBindValues = filterBindValues.subList(0, 200);
                                }
                                break;
                            }
                        }

                        String selectSeed;
                        if (filterCol != null && filterBindValues != null && !filterBindValues.isEmpty()) {
                            String placeholders = String.join(", ", Collections.nCopies(filterBindValues.size(), "?"));
                            StringBuilder sb = new StringBuilder("SELECT ");
                            for (int i = 0; i < colNames.size(); i++) {
                                if (i > 0) sb.append(", ");
                                sb.append(dialect.quoteIdentifier(colNames.get(i)));
                            }
                            sb.append(" FROM ").append(dialect.quoteIdentifier(tbl.name()))
                                    .append(" WHERE ").append(dialect.quoteIdentifier(filterCol))
                                    .append(" IN (").append(placeholders).append(")");
                            if (dialect == SqlDialect.ORACLE) {
                                sb.append(" FETCH FIRST ").append(sampleRowsLimit).append(" ROWS ONLY");
                            } else {
                                sb.append(" LIMIT ").append(sampleRowsLimit);
                            }
                            selectSeed = sb.toString();
                        } else {
                            selectSeed = buildSelectWithLimit(dialect, tbl.name(), colNames, null, colNames.get(0), sampleRowsLimit);
                        }

                        List<List<Object>> maskedRows = new ArrayList<>();
                        Set<String> tableMaskedCols = new HashSet<>();
                        Map<String, Set<Object>> currentTableKeyTracker = copiedKeysByTableCol
                                .computeIfAbsent(tbl.name().toLowerCase(Locale.ROOT), k -> new HashMap<>());

                        try (PreparedStatement ps = parentConn.prepareStatement(selectSeed)) {
                            ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                            ps.setMaxRows(sampleRowsLimit);
                            if (filterBindValues != null) {
                                for (int i = 0; i < filterBindValues.size(); i++) {
                                    ps.setObject(i + 1, filterBindValues.get(i));
                                }
                            }
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    List<Object> rowVals = new ArrayList<>(colNames.size());
                                    for (int i = 0; i < colNames.size(); i++) {
                                        String col = colNames.get(i);
                                        Object val = rs.getObject(i + 1);
                                        String tcLower = (tbl.name() + "." + col).toLowerCase(Locale.ROOT);
                                        if (val != null && fkParticipatingTableCols.contains(tcLower)) {
                                            currentTableKeyTracker.computeIfAbsent(col.toLowerCase(Locale.ROOT), k -> new LinkedHashSet<>()).add(val);
                                        }
                                        if (val != null) {
                                            DataMaskingRule rule = ruleByCol.get(col.toLowerCase(Locale.ROOT));
                                            boolean isFkCol = fkParticipatingTableCols.contains(tcLower);
                                            if (rule != null) {
                                                val = isFkCol
                                                        ? NextGenGovernanceService.deterministicHmacMask(val, rule.getRuleType(), branchHmacSecret, "branch_fk")
                                                        : maskingEngine.mask(String.valueOf(val), rule.getRuleType(),
                                                        rule.getCustomRegex(), rule.getCustomReplacement());
                                                tableMaskedCols.add(col);
                                            } else {
                                                String heuristic = inferHeuristicMaskRule(col);
                                                if (heuristic != null) {
                                                    val = isFkCol
                                                            ? NextGenGovernanceService.deterministicHmacMask(val, heuristic, branchHmacSecret, "branch_fk")
                                                            : maskingEngine.mask(String.valueOf(val), heuristic, null, null);
                                                    tableMaskedCols.add(col);
                                                }
                                            }
                                        }
                                        rowVals.add(val);
                                    }
                                    maskedRows.add(rowVals);
                                }
                            }
                        }

                        maskedColumnsCount += tableMaskedCols.size();
                        if (!maskedRows.isEmpty()) {
                            String insertSql = buildInsertSql(dialect, tbl.name(), colNames);
                            try (PreparedStatement ins = branchConn.prepareStatement(insertSql)) {
                                ins.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                                for (List<Object> rowVals : maskedRows) {
                                    for (int i = 0; i < rowVals.size(); i++) {
                                        ins.setObject(i + 1, rowVals.get(i));
                                    }
                                    ins.addBatch();
                                    seedRowsInserted++;
                                }
                                ins.executeBatch();
                            }
                        }
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "创建数据库分支沙箱失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        Date now = nowDate();
        Date expiresAt = new Date(now.getTime() + ttlHours * 3600_000L);
        DbSandboxBranch entity = DbSandboxBranch.builder()
                .tenantId(currentTenant(user))
                .branchName(truncate(branchName.trim(), 128))
                .parentInstanceId(parentInstanceId)
                .parentDbName(parentDbName)
                .branchSchemaName(branchSchemaName)
                .seedMode(seedMode)
                .sampleRowsLimit(sampleRowsLimit)
                .ttlHours(ttlHours)
                .expiresAt(expiresAt)
                .status("ACTIVE")
                .createdBy(user.getId())
                .createdAt(now)
                .build();
        branchMapper.insert(entity);

        Map<String, Object> out = toBranchView(entity);
        out.put("tablesCloned", tablesCloned);
        out.put("seedRowsInserted", seedRowsInserted);
        out.put("maskedColumnsCount", maskedColumnsCount);
        out.put("topologicalOrder", topologicalOrder);
        out.put("fkEdgeCount", fkEdgeCount);
        out.put("deferredCyclicFks", deferredCyclicFkViews);
        return out;
    }

    private List<NextGenGovernanceService.FkEdge> discoverBranchForeignKeys(
            Connection parentConn, SqlDialect dialect, String parentDbName, List<SchemaModel.Table> tables) {
        List<NextGenGovernanceService.FkEdge> edges = new ArrayList<>();
        try {
            DatabaseMetaData md = parentConn.getMetaData();
            if (md == null) return edges;
            String catalog = (dialect == SqlDialect.MYSQL) ? parentDbName : parentConn.getCatalog();
            String schema = (dialect == SqlDialect.MYSQL) ? null : parentDbName;
            Set<String> seen = new HashSet<>();
            for (SchemaModel.Table tbl : tables) {
                try (ResultSet rs = md.getImportedKeys(catalog, schema, tbl.name())) {
                    while (rs != null && rs.next()) {
                        String pkTbl = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String fkName = nz(rs.getString("FK_NAME"));
                        if (isValidIdentifier(pkTbl) && isValidIdentifier(pkCol) && isValidIdentifier(fkCol)) {
                            String key = (pkTbl + "." + pkCol + "->" + tbl.name() + "." + fkCol).toLowerCase(Locale.ROOT);
                            if (seen.add(key)) {
                                edges.add(new NextGenGovernanceService.FkEdge(
                                        pkTbl, pkCol, tbl.name(), fkCol,
                                        fkName.isEmpty() ? ("fk_" + tbl.name() + "_" + fkCol) : fkName));
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return edges;
    }

    public static String stripInlineForeignKeysFromCreateDdl(String createDdl) {
        if (createDdl == null || createDdl.isBlank()) return "";
        String cleaned = INLINE_FK_CLAUSE_PATTERN.matcher(createDdl).replaceAll("");
        cleaned = cleaned.replaceAll(",\\s*\\)", "\n)");
        return cleaned;
    }

    public Map<String, Object> diffAndCreateMergeTicket(SysUser user, Long id, Map<String, Object> opts) {
        requireUser(user);
        DbSandboxBranch branch = requireBranch(user, id);
        if ("DROPPED".equalsIgnoreCase(branch.getStatus()) || "EXPIRED_DROPPED".equalsIgnoreCase(branch.getStatus())) {
            throw new BusinessException("A0400", "该开发分支沙箱已被销毁，无法计算结构差异");
        }
        DbInstance parentInst = dbInstanceService.requireInstanceAccess(branch.getParentInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(parentInst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);
        boolean includeDrops = opts != null && Boolean.TRUE.equals(parseBool(opts.get("includeDrops")));
        boolean previewOnly = opts != null && Boolean.TRUE.equals(parseBool(opts.get("previewOnly")));

        List<SchemaModel.Table> branchTables;
        List<SchemaModel.Table> parentTables;
        try (Connection branchConn = openInstanceConnection(parentInst, dbType, branch.getBranchSchemaName(), 30);
             Connection parentConn = openInstanceConnection(parentInst, dbType, branch.getParentDbName(), 30)) {
            branchTables = SchemaLoader.load(branchConn, dbType, branch.getBranchSchemaName(), 200);
            parentTables = SchemaLoader.load(parentConn, dbType, branch.getParentDbName(), 200);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "读取分支与主干表结构失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        // Branch 作为 source，Parent Trunk 作为 target：生成将主干升级至分支形态的合并 DDL
        SchemaDiff diff = SchemaDiffer.compare(branchTables, parentTables);
        List<SyncDdlGenerator.TableDdl> tableDdls = SyncDdlGenerator.generate(diff, dialect, includeDrops);
        String header = "-- 数据库分支合并脚本\n-- 源分支: " + branch.getBranchName()
                + " (" + branch.getBranchSchemaName() + ")\n-- 目标主干: " + branch.getParentDbName();
        String mergeSql = tableDdls.isEmpty() ? "" : SyncDdlGenerator.toScript(tableDdls, header);

        List<Map<String, Object>> tableDiffList = new ArrayList<>();
        Map<String, List<String>> ddlByTable = new LinkedHashMap<>();
        for (SyncDdlGenerator.TableDdl td : tableDdls) {
            ddlByTable.put(td.table().toLowerCase(Locale.ROOT), td.statements());
        }
        for (SchemaDiff.TableDiff td : diff.tables()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("table", td.table());
            item.put("type", td.type().name());
            item.put("ddl", ddlByTable.getOrDefault(td.table().toLowerCase(Locale.ROOT), List.of()));
            tableDiffList.add(item);
        }

        Long ticketId = null;
        String ticketStatus = null;
        if (!previewOnly && !mergeSql.isBlank()) {
            if (ticketService == null) {
                throw new BusinessException("B0500", "工单审批服务暂不可用");
            }
            String reason = "[分支合并] " + branch.getBranchName() + " (" + branch.getBranchSchemaName()
                    + ") -> " + branch.getParentDbName();
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        user.getUsername(),
                        branch.getParentInstanceId(),
                        branch.getParentDbName(),
                        "DDL_CHANGE",
                        reason,
                        mergeSql,
                        null,
                        null,
                        null,
                        null);
                ticketId = ticket.getId();
                ticketStatus = ticket.getStatus();
                branch.setMergedTicketId(ticketId);
                branch.setStatus("MERGE_SUBMITTED");
                branchMapper.updateById(branch);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ex) {
                throw new BusinessException("B0500", "创建分支合并审批工单失败：" + ex.getMessage());
            }
        }

        SchemaDiff.Summary sum = diff.summary();
        String summaryText = tableDiffList.isEmpty()
                ? "当前分支与主干结构完全一致，无需生成合并变更"
                : "分支相对主干差异：新增 " + sum.addedTables() + " 张表、修改 " + sum.modifiedTables()
                + " 张表、删除 " + sum.removedTables() + " 张表"
                + (ticketId != null ? ("，已生成合并审批工单 #" + ticketId) : "");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("branch", toBranchView(branch));
        out.put("summary", summaryText);
        out.put("diffSummary", sum);
        out.put("tables", tableDiffList);
        out.put("hasChanges", !tableDiffList.isEmpty());
        out.put("diffSql", mergeSql);
        out.put("mergeSql", mergeSql);
        out.put("ticketId", ticketId);
        out.put("mergedTicketId", ticketId);
        out.put("ticketStatus", ticketStatus);
        return out;
    }

    public Map<String, Object> dropSandboxBranch(SysUser user, Long id) {
        requireUser(user);
        DbSandboxBranch branch = requireBranch(user, id);
        DbInstance parentInst = dbInstanceService.requireInstanceAccess(branch.getParentInstanceId(), user);
        dropBranchSchemaSafely(parentInst, branch.getBranchSchemaName());
        branch.setStatus("DROPPED");
        branchMapper.updateById(branch);
        return toBranchView(branch);
    }

    /**
     * 定时自动回收已过期的开发分支沙箱（严格校验 pacer_branch_ 前缀防误删业务库）
     */
    @Scheduled(fixedDelayString = "${wmdb.sandbox-branch.reclaim-interval-ms:300000}")
    public int reclaimExpiredBranches() {
        Date now = nowDate();
        List<DbSandboxBranch> expired = branchMapper.selectList(
                new QueryWrapper<DbSandboxBranch>()
                        .in("status", List.of("ACTIVE", "MERGE_SUBMITTED"))
                        .le("expires_at", now)
                        .last("LIMIT 100"));
        if (expired == null || expired.isEmpty()) {
            return 0;
        }
        int reclaimed = 0;
        for (DbSandboxBranch b : expired) {
            try {
                DbInstance inst = dbInstanceMapper.selectById(b.getParentInstanceId());
                if (inst != null && isSafeBranchSchemaName(b.getBranchSchemaName())) {
                    dropBranchSchemaSafely(inst, b.getBranchSchemaName());
                }
                b.setStatus("EXPIRED_DROPPED");
                branchMapper.updateById(b);
                reclaimed++;
            } catch (Exception ex) {
                log.warn("[SandboxBranch] 自动回收过期分支 #{} ({}) 异常: {}",
                        b.getId(), b.getBranchSchemaName(), ex.getMessage());
                b.setStatus("EXPIRED_DROP_FAILED");
                branchMapper.updateById(b);
            }
        }
        return reclaimed;
    }

    private void dropBranchSchemaSafely(DbInstance parentInst, String branchSchemaName) {
        if (!isSafeBranchSchemaName(branchSchemaName)) {
            throw new BusinessException("A0403", "安全拦截：禁止删除非沙箱分支前缀（pacer_branch_）的数据库或模式");
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(parentInst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);
        try (Connection conn = openInstanceConnection(parentInst, dbType, parentInst.getDatabaseName(), DEFAULT_TIMEOUT_SEC);
             Statement st = conn.createStatement()) {
            st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
            if (dialect == SqlDialect.MYSQL) {
                st.execute("DROP DATABASE IF EXISTS " + dialect.quoteIdentifier(branchSchemaName));
            } else {
                st.execute("DROP SCHEMA IF EXISTS " + dialect.quoteIdentifier(branchSchemaName) + " CASCADE");
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "销毁沙箱分支模式失败：" + SqlQueryService.sanitizeDbError(ex));
        }
    }

    public static boolean isSafeBranchSchemaName(String schemaName) {
        return schemaName != null && SAFE_BRANCH_SCHEMA.matcher(schemaName).matches();
    }

    // =========================================================================
    // 5. 零 SQL 参数化运营操作卡片（纯 JDBC PreparedStatement 绑定防注入）
    // =========================================================================

    public record CompiledPreparedSql(String jdbcSql, List<String> paramNames) {
    }

    /**
     * 单遍词法扫描将 :param_name 占位符严格编译为 JDBC PreparedStatement ? 占位符与有序参数表。
     * 自动跳过字符串字面量、SQL 注释及 :: 类型转换，杜绝字符串拼接导致的 SQL 注入。
     */
    public static CompiledPreparedSql compileNamedSqlToPrepared(String namedSql) {
        if (namedSql == null || namedSql.isBlank()) {
            throw new BusinessException("A0400", "参数化 SQL 模板不能为空");
        }
        StringBuilder out = new StringBuilder(namedSql.length());
        List<String> params = new ArrayList<>();
        int len = namedSql.length();
        int i = 0;
        while (i < len) {
            char c = namedSql.charAt(i);
            if (c == '-' && i + 1 < len && namedSql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '#') {
                int start = i;
                i++;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '/' && i + 1 < len && namedSql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(namedSql.charAt(i) == '*' && namedSql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char quote = c;
                int start = i;
                i++;
                while (i < len) {
                    char ch = namedSql.charAt(i);
                    if (ch == '\\' && quote != '`' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == quote) {
                        if (i + 1 < len && namedSql.charAt(i + 1) == quote) {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(namedSql, start, i);
                continue;
            }
            // 跳过 :: 类型转换
            if (c == ':' && i + 1 < len && namedSql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
                continue;
            }
            if (c == ':' && i + 1 < len && isParamStartChar(namedSql.charAt(i + 1))) {
                int start = i + 1;
                int end = start + 1;
                while (end < len && isParamPartChar(namedSql.charAt(end))) {
                    end++;
                }
                String paramName = namedSql.substring(start, end);
                params.add(paramName);
                out.append('?');
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return new CompiledPreparedSql(out.toString(), params);
    }

    public List<Map<String, Object>> listActionCards(SysUser user, String category, Long instanceId, Boolean includeDisabled) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<OpsActionCard> qw = new QueryWrapper<OpsActionCard>()
                .eq("tenant_id", tenantId)
                .orderByDesc("run_count")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (!Boolean.TRUE.equals(includeDisabled)) {
            qw.eq("enabled", 1);
        }
        if (category != null && !category.isBlank()) {
            qw.eq("category", category.trim());
        }
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        List<OpsActionCard> rows = actionCardMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (OpsActionCard c : rows) {
                if (isUserAllowedForCard(user, c)) {
                    out.add(toActionCardView(c));
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> saveActionCard(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String parameterizedSql = req.get("parameterizedSql") != null ? String.valueOf(req.get("parameterizedSql")).trim() : "";
        String actionKind = "APPROVED_PATCH".equalsIgnoreCase(str(req.get("actionKind"))) ? "APPROVED_PATCH" : "READ_LOOKUP";
        String category = str(req.get("category")).isEmpty() ? "GENERAL" : truncate(str(req.get("category")), 64);
        String description = str(req.get("description"));
        String allowedRoles = str(req.get("allowedRoles")).isEmpty() ? "ALL" : truncate(str(req.get("allowedRoles")), 255);
        int requireApproval = "APPROVED_PATCH".equals(actionKind) ? 1
                : (Boolean.TRUE.equals(parseBool(req.get("requireApproval"))) ? 1 : 0);
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        if (title.isEmpty()) {
            throw new BusinessException("A0400", "操作卡片标题不能为空");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定卡片绑定的数据库实例");
        }
        if (parameterizedSql.isEmpty()) {
            throw new BusinessException("A0400", "参数化 SQL 模板不能为空");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        CompiledPreparedSql compiled = compileNamedSqlToPrepared(parameterizedSql);

        Object rawFormFields = req.get("formFields");
        if (rawFormFields == null && req.get("formFieldsJson") != null) {
            rawFormFields = parseListOfMaps(String.valueOf(req.get("formFieldsJson")));
        }
        List<Map<String, Object>> normalizedFields = normalizeCardFormFields(rawFormFields, compiled.paramNames());
        // 用合规样例值验证 SQL 形态安全
        String sampleSql = renderSampleSqlForValidation(parameterizedSql, normalizedFields, SqlDialect.of(dbType));
        if ("READ_LOOKUP".equals(actionKind)) {
            SqlQueryService.validateReadOnlySql(sampleSql, false, dbType);
        } else {
            validateGovernedPatchTemplate(sampleSql, dbType);
        }

        String cardCode = str(req.get("cardCode"));
        if (cardCode.isEmpty()) {
            cardCode = "card_" + Long.toHexString(clock.millis());
        }
        if (!cardCode.matches("^[A-Za-z0-9_-]{2,64}$")) {
            throw new BusinessException("A0400", "卡片编码 cardCode 仅允许字母、数字、下划线或连字符（2~64位）");
        }

        Date now = nowDate();
        Long id = parseLong(req.get("id"));
        OpsActionCard entity;
        boolean isNew;
        if (id != null) {
            entity = requireActionCard(user, id);
            isNew = false;
        } else {
            entity = new OpsActionCard();
            entity.setTenantId(currentTenant(user));
            entity.setRunCount(0);
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(now);
            isNew = true;
        }

        entity.setCardCode(cardCode);
        entity.setTitle(truncate(title, 160));
        entity.setCategory(category);
        entity.setDescription(description);
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setActionKind(actionKind);
        entity.setParameterizedSql(parameterizedSql);
        entity.setFormFieldsJson(toJson(normalizedFields));
        entity.setAllowedRoles(allowedRoles);
        entity.setRequireApproval(requireApproval);
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (isNew) {
            actionCardMapper.insert(entity);
        } else {
            actionCardMapper.updateById(entity);
        }
        return toActionCardView(entity);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> executeActionCard(SysUser user, Long id, Map<String, Object> req) {
        requireUser(user);
        OpsActionCard card = requireActionCard(user, id);
        if (!Integer.valueOf(1).equals(card.getEnabled())) {
            throw new BusinessException("A0403", "该运营操作卡片已停用");
        }
        if (!isUserAllowedForCard(user, card)) {
            throw new BusinessException("A0301", "权限不足：当前角色无权执行该运营操作卡片");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(card.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);
        String dbName = requireSafeDbName(card.getDbName(), "目标数据库");

        List<Map<String, Object>> fieldDefs = parseListOfMaps(card.getFormFieldsJson());
        Map<String, Map<String, Object>> defByName = new LinkedHashMap<>();
        for (Map<String, Object> fd : fieldDefs) {
            String n = str(fd.get("name"));
            if (!n.isEmpty()) defByName.put(n, fd);
        }

        Map<String, Object> rawParams = new LinkedHashMap<>();
        if (req != null && req.get("params") instanceof Map<?, ?> pm) {
            pm.forEach((k, v) -> rawParams.put(String.valueOf(k), v));
        }

        CompiledPreparedSql compiled = compileNamedSqlToPrepared(card.getParameterizedSql());
        List<Object> orderedBoundValues = new ArrayList<>(compiled.paramNames().size());
        Map<String, Object> validatedMap = new LinkedHashMap<>();
        for (String pName : compiled.paramNames()) {
            Map<String, Object> fd = defByName.getOrDefault(pName, Map.of("name", pName, "type", "string", "required", true));
            Object rawVal = rawParams.containsKey(pName) ? rawParams.get(pName) : fd.get("defaultValue");
            Object typedVal = validateAndConvertCardParam(fd, rawVal);
            orderedBoundValues.add(typedVal);
            validatedMap.put(pName, typedVal);
        }

        long startMs = clock.millis();
        if ("APPROVED_PATCH".equalsIgnoreCase(card.getActionKind())) {
            String governedSql = renderGovernedPatchSql(card.getParameterizedSql(), validatedMap, dialect);
            validateGovernedPatchTemplate(governedSql, dbType);
            if (ticketService == null) {
                throw new BusinessException("B0500", "工单审批服务暂不可用");
            }
            String reason = "[零SQL运营卡片订正] " + card.getTitle() + " (" + card.getCardCode() + ")";
            String userReason = req != null ? str(req.get("reason")) : "";
            if (!userReason.isEmpty()) {
                reason = reason + " - " + truncate(userReason, 200);
            }
            SqlTicket ticket;
            try {
                ticket = ticketService.submitTicket(
                        user.getUsername(),
                        card.getInstanceId(),
                        dbName,
                        "DML_CHANGE",
                        reason,
                        governedSql,
                        null,
                        1,
                        null,
                        null);
            } catch (BusinessException be) {
                throw be;
            } catch (Exception ex) {
                throw new BusinessException("B0500", "提交受控单行订正工单失败：" + ex.getMessage());
            }

            incrementCardRunCount(card);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("cardId", card.getId());
            out.put("cardCode", card.getCardCode());
            out.put("actionKind", "APPROVED_PATCH");
            out.put("ticketId", ticket.getId());
            out.put("ticketStatus", ticket.getStatus());
            out.put("governedSql", governedSql);
            out.put("durationMs", Math.max(1L, clock.millis() - startMs));
            out.put("message", "已提交受控单行订正审批工单 #" + ticket.getId() + "，审批通过后将自动执行");
            return out;
        }

        // READ_LOOKUP：使用严格 JDBC PreparedStatement ? 绑定 + 动态脱敏 + 敏感行配额熔断
        String sampleForAst = renderSampleSqlForValidation(card.getParameterizedSql(), fieldDefs, dialect);
        SqlQueryService.validateReadOnlySql(sampleForAst, false, dbType);

        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId())
                : Collections.emptyList();
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sampleForAst, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：卡片查询涉及敏感列 [" + first.column() + "] 侧信道风险（" + first.reason() + "）");
            }
        }

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumns = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, DEFAULT_TIMEOUT_SEC)) {
            boolean readOnlySet = false;
            try {
                conn.setReadOnly(true);
                readOnlySet = true;
            } catch (Exception ignored) {
            }
            try (PreparedStatement ps = conn.prepareStatement(compiled.jdbcSql())) {
                ps.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                ps.setMaxRows(MAX_ACTION_CARD_ROWS);
                for (int i = 0; i < orderedBoundValues.size(); i++) {
                    bindPreparedParam(ps, i + 1, orderedBoundValues.get(i));
                }
                try (ResultSet rs = ps.executeQuery()) {
                    extractAndMaskResultSet(rs, sampleForAst, dbType, dbName, activeRules,
                            columns, rows, maskedColumns, appliedMasks);
                }
            } finally {
                if (readOnlySet) {
                    try { conn.setReadOnly(false); } catch (Exception ignored) {}
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "执行运营查询卡片失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        if (sensitiveRowBudgetService != null && !rows.isEmpty()) {
            String level = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
            sensitiveRowBudgetService.checkAndConsume(user, level, rows.size(), inst.getId(), dbName);
        }

        incrementCardRunCount(card);
        long durationMs = Math.max(1L, clock.millis() - startMs);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("cardId", card.getId());
        out.put("cardCode", card.getCardCode());
        out.put("title", card.getTitle());
        out.put("actionKind", "READ_LOOKUP");
        out.put("preparedSql", compiled.jdbcSql());
        out.put("columns", columns);
        out.put("rows", rows);
        out.put("maskedColumns", maskedColumns);
        out.put("totalRows", rows.size());
        out.put("durationMs", durationMs);
        out.put("message", "查询完成，共返回 " + rows.size() + " 条脱敏记录");
        return out;
    }

    public static Object validateAndConvertCardParam(Map<String, Object> fieldDef, Object rawVal) {
        String name = str(fieldDef.get("name"));
        String type = str(fieldDef.get("type")).isEmpty() ? "string" : str(fieldDef.get("type")).toLowerCase(Locale.ROOT);
        boolean required = fieldDef.get("required") == null || Boolean.parseBoolean(String.valueOf(fieldDef.get("required")));

        if (rawVal == null || String.valueOf(rawVal).trim().isEmpty()) {
            if (required) {
                throw new BusinessException("A0400", "缺少必填表单参数 [" + name + "]");
            }
            return null;
        }
        String s = String.valueOf(rawVal);
        if (s.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "参数 [" + name + "] 包含非法空字节");
        }
        if (s.length() > 512) {
            throw new BusinessException("A0400", "参数 [" + name + "] 长度超出上限 512");
        }

        String regex = str(fieldDef.get("regex"));
        if (!regex.isEmpty()) {
            if (!Pattern.compile(regex).matcher(s).matches()) {
                throw new BusinessException("A0400", "参数 [" + name + "] 未通过格式校验规则");
            }
        }

        return switch (type) {
            case "number", "integer", "decimal" -> {
                String trimmed = s.trim();
                if (!NUMBER_LITERAL_PATTERN.matcher(trimmed).matches()) {
                    throw new BusinessException("A0400", "数值参数 [" + name + "] 仅允许合法数字");
                }
                yield trimmed.contains(".") ? new BigDecimal(trimmed) : Long.parseLong(trimmed);
            }
            case "enum" -> {
                List<String> allowed = extractStringList(fieldDef.get("options"));
                if (!allowed.isEmpty() && !allowed.contains(s.trim())) {
                    throw new BusinessException("A0400", "枚举参数 [" + name + "] 取值不在允许列表范围内");
                }
                yield s.trim();
            }
            case "date", "datetime" -> {
                String trimmed = s.trim();
                if (!ISO_DATE_PATTERN.matcher(trimmed).matches()) {
                    throw new BusinessException("A0400", "日期参数 [" + name + "] 必须为 YYYY-MM-DD 或 YYYY-MM-DD HH:mm:ss 格式");
                }
                yield trimmed;
            }
            default -> s;
        };
    }

    private static void validateGovernedPatchTemplate(String sampleSql, String dbType) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(sampleSql, druidType);
        } catch (Exception ex) {
            throw new BusinessException("A0400", "单行订正 SQL 模板语法不合法，请检查后重试");
        }
        if (stmts == null || stmts.size() != 1) {
            throw new BusinessException("A0403", "安全拦截：运营订正卡片仅允许单条受控语句");
        }
        SQLStatement stmt = stmts.get(0);
        if (stmt instanceof SQLUpdateStatement upd) {
            if (upd.getWhere() == null) {
                throw new BusinessException("A0403", "安全拦截：运营订正 UPDATE 语句必须包含明确的 WHERE 定位条件");
            }
        } else if (stmt instanceof SQLDeleteStatement del) {
            if (del.getWhere() == null) {
                throw new BusinessException("A0403", "安全拦截：运营订正 DELETE 语句必须包含明确的 WHERE 定位条件");
            }
        } else {
            throw new BusinessException("A0403", "安全拦截：APPROVED_PATCH 操作卡片仅允许单条带 WHERE 条件的 UPDATE 或 DELETE 语句");
        }
    }

    // =========================================================================
    // 6. 企业级定时脱敏报表订阅
    // =========================================================================

    public List<Map<String, Object>> listReportSubscriptions(SysUser user, Long instanceId) {
        requireUser(user);
        QueryWrapper<ScheduledReportSubscription> qw = new QueryWrapper<ScheduledReportSubscription>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (instanceId != null) {
            qw.eq("instance_id", instanceId);
        }
        List<ScheduledReportSubscription> rows = reportSubMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (ScheduledReportSubscription sub : rows) {
                out.add(toReportSubView(sub));
            }
        }
        return out;
    }

    public Map<String, Object> saveReportSubscription(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String sqlQuery = req.get("sqlQuery") != null ? String.valueOf(req.get("sqlQuery")).trim() : "";
        String cronExpr = str(req.get("cronExpr")).isEmpty() ? "0 0 9 * * ?" : str(req.get("cronExpr"));
        String chartType = normalizeChartType(str(req.get("chartType")));
        String channel = normalizeDeliveryChannel(str(req.get("deliveryChannel")));
        String recipientsConfig = stringifyRecipientsConfig(req.get("recipientsConfig"));
        int encryptAttachment = req.get("encryptAttachment") == null || Boolean.TRUE.equals(parseBool(req.get("encryptAttachment"))) ? 1 : 0;
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        if (title.isEmpty()) {
            throw new BusinessException("A0400", "报表订阅标题不能为空");
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "必须指定目标数据库实例");
        }
        if (sqlQuery.isEmpty()) {
            throw new BusinessException("A0400", "报表只读 SQL 不能为空");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlQueryService.validateReadOnlySql(sqlQuery, false, dbType);
        parseCronOrThrow(cronExpr);
        validateRecipientsOutboundUrls(recipientsConfig);

        Date now = nowDate();
        Long id = parseLong(req.get("id"));
        ScheduledReportSubscription entity;
        boolean isNew;
        if (id != null) {
            entity = requireReportSub(user, id);
            isNew = false;
        } else {
            entity = new ScheduledReportSubscription();
            entity.setTenantId(currentTenant(user));
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(now);
            isNew = true;
        }

        entity.setTitle(truncate(title, 160));
        entity.setInstanceId(instanceId);
        entity.setDbName(dbName);
        entity.setSqlQuery(sqlQuery);
        entity.setCronExpr(truncate(cronExpr, 64));
        entity.setChartType(chartType);
        entity.setDeliveryChannel(channel);
        entity.setRecipientsConfig(recipientsConfig);
        entity.setEncryptAttachment(encryptAttachment);
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (isNew) {
            reportSubMapper.insert(entity);
        } else {
            reportSubMapper.updateById(entity);
        }
        return toReportSubView(entity);
    }

    public Map<String, Object> runReportSubscriptionNow(SysUser user, Long id) {
        requireUser(user);
        ScheduledReportSubscription sub = requireReportSub(user, id);
        return executeReportSubscription(sub, user);
    }

    @Scheduled(fixedDelayString = "${wmdb.scheduled-reports.poll-interval-ms:60000}")
    public int runDueScheduledReports() {
        List<ScheduledReportSubscription> enabledSubs = reportSubMapper.selectList(
                new QueryWrapper<ScheduledReportSubscription>()
                        .eq("enabled", 1)
                        .last("LIMIT 100"));
        if (enabledSubs == null || enabledSubs.isEmpty()) {
            return 0;
        }
        LocalDateTime nowLdt = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault());
        int executed = 0;
        for (ScheduledReportSubscription sub : enabledSubs) {
            try {
                if (!isCronDue(sub.getCronExpr(), sub.getLastRunAt(), nowLdt)) {
                    continue;
                }
                TenantContextHolder.setTenantId(normTenant(sub.getTenantId()));
                SysUser systemUser = SysUser.builder()
                        .id(sub.getCreatedBy())
                        .tenantId(normTenant(sub.getTenantId()))
                        .username("scheduled_report_runner")
                        .role("ADMIN")
                        .status(1)
                        .build();
                executeReportSubscription(sub, systemUser);
                executed++;
            } catch (Exception ex) {
                log.warn("[ScheduledReport] 定时报表 #{} ({}) 执行失败: {}", sub.getId(), sub.getTitle(), ex.getMessage());
            } finally {
                TenantContextHolder.clear();
            }
        }
        return executed;
    }

    private Map<String, Object> executeReportSubscription(ScheduledReportSubscription sub, SysUser user) {
        DbInstance inst = dbInstanceService.requireInstanceAccess(sub.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        String dbName = requireSafeDbName(sub.getDbName(), "目标数据库");

        SqlQueryService.validateReadOnlySql(sub.getSqlQuery(), false, dbType);
        validateRecipientsOutboundUrls(sub.getRecipientsConfig());

        MaskedQueryExecution exec = executeMaskedReadOnlySafe(inst, dbType, dbName, sub.getSqlQuery(),
                DEFAULT_TIMEOUT_SEC, MAX_REPORT_ROWS, user, true);
        if (!exec.success()) {
            sub.setLastRunAt(nowDate());
            sub.setLastRunStatus("FAILED");
            sub.setLastRunSummary(truncate("查询失败: " + exec.errorMessage(), 500));
            sub.setUpdatedAt(nowDate());
            reportSubMapper.updateById(sub);
            throw new BusinessException("B0500", "定时报表查询执行失败：" + exec.errorMessage());
        }

        Map<String, Object> chartSeries = buildChartSeries(exec.columns(), exec.rows(), sub.getChartType());
        String summaryMarkdown = buildReportMarkdownSummary(sub, exec);

        // 可选加密压缩归档（严禁暴露明文解压口令）
        boolean archiveEncrypted = false;
        String archiveFileName = null;
        String archivePasswordSha256 = null;
        long archiveBytes = 0L;
        if (Integer.valueOf(1).equals(sub.getEncryptAttachment()) && exportArchiveCryptoService != null) {
            Path tempCsv = null;
            Path tempZip = null;
            try {
                tempCsv = Files.createTempFile("pacer_report_" + sub.getId() + "_", ".csv");
                Files.writeString(tempCsv, renderCsv(exec.columns(), exec.rows()), StandardCharsets.UTF_8);
                String strongPwd = ExportArchiveCryptoService.generateStrongPassword();
                archivePasswordSha256 = ExportArchiveCryptoService.sha256Hex(strongPwd);
                archiveFileName = "pacer_report_" + sub.getId() + "_" + clock.millis() + ".zip";
                tempZip = tempCsv.getParent().resolve(archiveFileName);
                exportArchiveCryptoService.createEncryptedZip(tempCsv, tempZip, "report_" + sub.getId() + ".csv", strongPwd);
                archiveBytes = Files.size(tempZip);
                archiveEncrypted = true;
            } catch (Exception ex) {
                log.warn("[ScheduledReport] 报表 #{} 加密压缩失败: {}", sub.getId(), ex.getMessage());
            } finally {
                if (tempCsv != null) {
                    try { Files.deleteIfExists(tempCsv); } catch (Exception ignored) {}
                }
                if (tempZip != null) {
                    try { Files.deleteIfExists(tempZip); } catch (Exception ignored) {}
                }
            }
        }

        String deliveryStatus = deliverReportNotification(sub, summaryMarkdown, archiveEncrypted, archiveFileName);

        sub.setLastRunAt(nowDate());
        sub.setLastRunStatus("DELIVERED".equals(deliveryStatus) || "SKIPPED_NO_TARGET".equals(deliveryStatus) ? "SUCCESS" : "PARTIAL");
        sub.setLastRunSummary(truncate("共返回 " + exec.rows().size() + " 行（脱敏列 " + exec.maskedColumns().size()
                + " 个），推送状态: " + deliveryStatus, 500));
        sub.setUpdatedAt(nowDate());
        reportSubMapper.updateById(sub);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("subscriptionId", sub.getId());
        out.put("title", sub.getTitle());
        out.put("status", sub.getLastRunStatus());
        out.put("totalRows", exec.rows().size());
        out.put("columns", exec.columns());
        out.put("rows", exec.rows().size() > 50 ? exec.rows().subList(0, 50) : exec.rows());
        out.put("maskedColumns", exec.maskedColumns());
        out.put("chartType", sub.getChartType());
        out.put("chartSeries", chartSeries);
        out.put("archiveEncrypted", archiveEncrypted);
        out.put("archiveFileName", archiveFileName);
        out.put("archiveBytes", archiveBytes);
        out.put("passwordSha256", archivePasswordSha256);
        out.put("deliveryChannel", sub.getDeliveryChannel());
        out.put("deliveryStatus", deliveryStatus);
        out.put("summary", sub.getLastRunSummary());
        out.put("summaryMarkdown", summaryMarkdown);
        out.put("durationMs", exec.durationMs());
        return out;
    }

    private String deliverReportNotification(ScheduledReportSubscription sub, String summaryMarkdown,
                                             boolean archiveEncrypted, String archiveFileName) {
        String channel = normalizeDeliveryChannel(sub.getDeliveryChannel());
        String cfg = nz(sub.getRecipientsConfig()).trim();
        String title = "【稳骥 Pacer 定时脱敏报表】" + sub.getTitle();
        String fullMarkdown = summaryMarkdown
                + (archiveEncrypted ? "\n> **加密附件**：`" + archiveFileName + "`（AES-256 加密压缩，解压口令已独立托管）" : "");

        try {
            if ("EMAIL".equals(channel)) {
                List<String> emails = extractEmails(cfg);
                if (emails.isEmpty()) {
                    return "SKIPPED_NO_TARGET";
                }
                if (emailService == null || !emailService.isEmailConfigured()) {
                    return "SMTP_NOT_CONFIGURED";
                }
                String html = "<h3>" + escapeHtml(title) + "</h3><pre style='font-family:monospace;white-space:pre-wrap;'>"
                        + escapeHtml(fullMarkdown) + "</pre>";
                boolean anyOk = false;
                for (String mail : emails) {
                    if (emailService.sendHtmlEmail(mail, title, html)) {
                        anyOk = true;
                    }
                }
                return anyOk ? "DELIVERED" : "DELIVERY_FAILED";
            }

            List<String> urls = extractUrls(cfg);
            if (!urls.isEmpty()) {
                boolean anyOk = false;
                for (String url : urls) {
                    outboundUrlValidator.validateOrThrow(url);
                    String payload = buildChannelWebhookPayload(channel, title, fullMarkdown);
                    int httpCode = webhookPoster.postJson(url, payload);
                    if (httpCode >= 200 && httpCode < 300) {
                        anyOk = true;
                    }
                }
                return anyOk ? "DELIVERED" : "DELIVERY_FAILED";
            }

            // 未配置专属 Webhook 时回退全局通知配置服务
            if (notificationConfigService != null) {
                switch (channel) {
                    case "FEISHU" -> {
                        notificationConfigService.sendFeishuMessage(title, fullMarkdown, "EXECUTED", sub.getId());
                        return "DELIVERED";
                    }
                    case "DINGTALK" -> {
                        notificationConfigService.sendDingtalkMessage(title, fullMarkdown);
                        return "DELIVERED";
                    }
                    case "WECOM" -> {
                        notificationConfigService.sendWecomWebhookMessage(fullMarkdown);
                        return "DELIVERED";
                    }
                    default -> {
                        boolean ok = notificationConfigService.sendGenericWebhook("SCHEDULED_REPORT", title, fullMarkdown, sub.getId());
                        return ok ? "DELIVERED" : "SKIPPED_NO_TARGET";
                    }
                }
            }
            return "SKIPPED_NO_TARGET";
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            log.warn("[ScheduledReport] 推送报表 #{} 失败 (channel={}): {}", sub.getId(), channel, ex.getMessage());
            return "DELIVERY_FAILED";
        }
    }

    private void validateRecipientsOutboundUrls(String recipientsConfig) {
        for (String url : extractUrls(recipientsConfig)) {
            outboundUrlValidator.validateOrThrow(url);
        }
    }

    public static boolean isCronDue(String cronExpr, Date lastRunAt, LocalDateTime nowLdt) {
        CronExpression cron = parseCronOrThrow(cronExpr);
        LocalDateTime reference = lastRunAt != null
                ? LocalDateTime.ofInstant(lastRunAt.toInstant(), ZoneId.systemDefault())
                : nowLdt.minusMinutes(2);
        LocalDateTime next = cron.next(reference);
        return next != null && !next.isAfter(nowLdt);
    }

    public static CronExpression parseCronOrThrow(String rawCron) {
        String expr = rawCron != null ? rawCron.trim() : "";
        if (expr.isEmpty()) {
            throw new BusinessException("A0400", "定时调度表达式 cronExpr 不能为空");
        }
        String[] parts = expr.split("\\s+");
        if (parts.length == 5) {
            expr = "0 " + expr;
        }
        try {
            return CronExpression.parse(expr);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException("A0400", "定时表达式 cronExpr 格式不合法：" + expr);
        }
    }

    // =========================================================================
    // 7. 协作式交互 SQL 笔记本（$cell_N 上游 CTE 联动 + 脱敏 + 离线 HTML 导出）
    // =========================================================================

    public record ResolvedNotebookSql(String rewrittenSql, List<String> referencedCells) {
    }

    /**
     * 将笔记本 SQL 中的 $cell_N 上游结果引用安全展开为内联 CTE（WITH _pacer_cell_N AS (...)），
     * 所有值均通过 SqlLiteral 严格转义，杜绝拼接注入。
     */
    @SuppressWarnings("unchecked")
    public static ResolvedNotebookSql resolveNotebookUpstreamRefs(
            String sql,
            Map<String, Map<String, Object>> upstreamResults,
            SqlDialect dialect) {
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("A0400", "SQL 单元格内容不能为空");
        }
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        Matcher matcher = CELL_REF_PATTERN.matcher(sql);
        while (matcher.find()) {
            refs.add("cell_" + matcher.group(1));
        }
        if (refs.isEmpty()) {
            return new ResolvedNotebookSql(sql.trim(), Collections.emptyList());
        }

        List<String> cteClauses = new ArrayList<>();
        String rewritten = sql.trim();

        for (String cellKey : refs) {
            Map<String, Object> upstream = upstreamResults != null ? upstreamResults.get(cellKey) : null;
            if (upstream == null) {
                throw new BusinessException("A0400", "上游单元格 $" + cellKey + " 尚未运行，请先执行上游单元格后再运行当前块");
            }
            List<String> cols = extractStringList(upstream.get("columns"));
            List<Map<String, Object>> rows = new ArrayList<>();
            if (upstream.get("rows") instanceof List<?> rawRows) {
                for (Object item : rawRows) {
                    if (item instanceof Map<?, ?> m) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        rows.add(copy);
                        if (rows.size() >= MAX_UPSTREAM_CTE_ROWS) break;
                    }
                }
            }
            if (cols.isEmpty() && !rows.isEmpty()) {
                cols = new ArrayList<>(rows.get(0).keySet());
            }
            if (cols.isEmpty()) {
                throw new BusinessException("A0400", "上游单元格 $" + cellKey + " 缺少可用列结构");
            }
            for (String col : cols) {
                validateSafeIdentifier(col, "上游结果列名");
            }

            String cteName = "_pacer_" + cellKey;
            StringBuilder cteBody = new StringBuilder();
            if (rows.isEmpty()) {
                cteBody.append("SELECT ");
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) cteBody.append(", ");
                    cteBody.append("NULL AS ").append(dialect.quoteIdentifier(cols.get(i)));
                }
                cteBody.append(" WHERE 1 = 0");
            } else {
                for (int r = 0; r < rows.size(); r++) {
                    if (r > 0) cteBody.append(" UNION ALL ");
                    cteBody.append("SELECT ");
                    Map<String, Object> row = rows.get(r);
                    for (int c = 0; c < cols.size(); c++) {
                        if (c > 0) cteBody.append(", ");
                        String colName = cols.get(c);
                        Object val = row.get(colName);
                        String lit = (val == null || "NULL".equals(val)) ? "NULL" : SqlLiteral.of(val, dialect);
                        cteBody.append(lit).append(" AS ").append(dialect.quoteIdentifier(colName));
                    }
                }
            }
            cteClauses.add(cteName + " AS (" + cteBody + ")");
            rewritten = rewritten.replaceAll("\\$" + Pattern.quote(cellKey) + "\\b", cteName);
        }

        String prefix = String.join(", ", cteClauses);
        String finalSql;
        String stripped = SqlQueryService.stripLeadingComments(rewritten);
        if (stripped.toUpperCase(Locale.ROOT).startsWith("WITH ")) {
            finalSql = "WITH " + prefix + ", " + stripped.substring(5).trim();
        } else {
            finalSql = "WITH " + prefix + " " + stripped;
        }
        return new ResolvedNotebookSql(finalSql, new ArrayList<>(refs));
    }

    public List<Map<String, Object>> listNotebooks(SysUser user, String keyword, String tag, Boolean sharedOnly) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<SqlNotebookDoc> qw = new QueryWrapper<SqlNotebookDoc>()
                .eq("tenant_id", tenantId)
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (Boolean.TRUE.equals(sharedOnly)) {
            qw.eq("shared_flag", 1);
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            qw.and(w -> w.like("title", kw).or().like("description", kw).or().like("tags", kw));
        }
        if (tag != null && !tag.isBlank()) {
            qw.like("tags", tag.trim());
        }
        List<SqlNotebookDoc> rows = notebookMapper.selectList(qw);
        List<Map<String, Object>> out = new ArrayList<>();
        if (rows != null) {
            for (SqlNotebookDoc doc : rows) {
                if (canAccessNotebook(user, doc)) {
                    out.add(toNotebookView(doc));
                }
            }
        }
        return out;
    }

    public Map<String, Object> saveNotebook(SysUser user, Map<String, Object> req) {
        requireUser(user);
        String title = str(req.get("title"));
        if (title.isEmpty()) {
            throw new BusinessException("A0400", "SQL 笔记本标题不能为空");
        }
        String description = str(req.get("description"));
        String tags = truncate(str(req.get("tags")), 255);
        int sharedFlag = Boolean.TRUE.equals(parseBool(req.get("sharedFlag")))
                || Integer.valueOf(1).equals(parseInt(req.get("sharedFlag"))) ? 1 : 0;

        String cellsJson;
        if (req.get("cells") instanceof List<?> rawCells) {
            cellsJson = toJson(rawCells);
        } else if (req.get("cellsJson") != null) {
            cellsJson = String.valueOf(req.get("cellsJson"));
        } else {
            cellsJson = "[]";
        }

        Date now = nowDate();
        Long id = parseLong(req.get("id"));
        SqlNotebookDoc doc;
        boolean isNew;
        if (id != null) {
            doc = requireNotebook(user, id);
            isNew = false;
        } else {
            doc = new SqlNotebookDoc();
            doc.setTenantId(currentTenant(user));
            doc.setCreatedBy(user.getId());
            doc.setCreatedByName(user.getRealName() != null && !user.getRealName().isBlank()
                    ? user.getRealName().trim() : user.getUsername());
            doc.setCreatedAt(now);
            isNew = true;
        }

        doc.setTitle(truncate(title, 160));
        doc.setDescription(description);
        doc.setCellsJson(cellsJson);
        doc.setSharedFlag(sharedFlag);
        doc.setTags(tags);
        doc.setUpdatedAt(now);

        if (isNew) {
            notebookMapper.insert(doc);
        } else {
            notebookMapper.updateById(doc);
        }
        return toNotebookView(doc);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> executeNotebookCell(SysUser user, Long id, Map<String, Object> req) {
        requireUser(user);
        SqlNotebookDoc doc = requireNotebook(user, id);
        List<Map<String, Object>> cells = parseListOfMaps(doc.getCellsJson());

        String cellId = str(req.get("cellId"));
        Integer cellIndex = parseInt(req.get("cellIndex"));
        Map<String, Object> targetCell = findNotebookCell(cells, cellId, cellIndex);

        String rawSql = req.get("sql") != null ? String.valueOf(req.get("sql")).trim()
                : (targetCell != null ? str(targetCell.get("content")) : "");
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null && targetCell != null) {
            instanceId = parseLong(targetCell.get("instanceId"));
        }
        String dbName = str(req.get("dbName"));
        if (dbName.isEmpty() && targetCell != null) {
            dbName = str(targetCell.get("dbName"));
        }

        // 收集上游单元格快照与来源实例元数据（兼容 snapshot 与 result 字段，以及显式 alias 与 cell_N 序号）
        Map<String, Map<String, Object>> upstreamMap = new LinkedHashMap<>();
        Map<String, Long> upstreamInstanceMap = new LinkedHashMap<>();
        for (int i = 0; i < cells.size(); i++) {
            Map<String, Object> c = cells.get(i);
            Object snap = c.get("snapshot") != null ? c.get("snapshot") : c.get("result");
            Long cellInstId = parseLong(c.get("instanceId"));
            if (snap instanceof Map<?, ?> sm) {
                Map<String, Object> copy = new LinkedHashMap<>();
                sm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                if (cellInstId == null) cellInstId = parseLong(copy.get("instanceId"));
                String key = "cell_" + (i + 1);
                upstreamMap.put(key, copy);
                if (cellInstId != null) upstreamInstanceMap.put(key, cellInstId);
                String alias = str(c.get("alias"));
                if (!alias.isEmpty()) {
                    upstreamMap.put(alias, copy);
                    if (cellInstId != null) upstreamInstanceMap.put(alias, cellInstId);
                }
            }
        }
        if (req.get("upstreamResults") instanceof Map<?, ?> suppliedUp) {
            suppliedUp.forEach((k, v) -> {
                if (v instanceof Map<?, ?> vm) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    vm.forEach((mk, mv) -> copy.put(String.valueOf(mk), mv));
                    String key = String.valueOf(k);
                    upstreamMap.put(key, copy);
                    Long uInst = parseLong(copy.get("instanceId"));
                    if (uInst != null) upstreamInstanceMap.put(key, uInst);
                }
            });
        }

        // 探测 SQL 引用的上游 $cell_N，判断是否需要触发跨实例 / 大数据集（最高 50,000 行）内存联邦执行引擎
        LinkedHashSet<String> referencedCells = new LinkedHashSet<>();
        Matcher cellMatcher = CELL_REF_PATTERN.matcher(rawSql);
        while (cellMatcher.find()) {
            referencedCells.add("cell_" + cellMatcher.group(1));
        }

        boolean crossInstance = false;
        boolean exceedsInlineCteCap = false;
        int totalUpstreamRows = 0;
        for (String refKey : referencedCells) {
            Map<String, Object> up = upstreamMap.get(refKey);
            if (up != null) {
                Long upInst = upstreamInstanceMap.get(refKey);
                if (upInst != null && instanceId != null && !upInst.equals(instanceId)) {
                    crossInstance = true;
                }
                if (up.get("rows") instanceof List<?> rList) {
                    totalUpstreamRows += Math.min(rList.size(), MAX_NOTEBOOK_FEDERATED_ROWS);
                    if (rList.size() > MAX_UPSTREAM_CTE_ROWS) {
                        exceedsInlineCteCap = true;
                    }
                }
            }
        }
        boolean forceFederated = "FEDERATED".equalsIgnoreCase(str(req.get("executionMode")))
                || Boolean.TRUE.equals(parseBool(req.get("useFederatedEngine")))
                || (instanceId == null && !referencedCells.isEmpty());

        if (!referencedCells.isEmpty() && (crossInstance || exceedsInlineCteCap || forceFederated)) {
            long fedStartMs = clock.millis();
            DbInstance targetInst = null;
            String targetDbType = "mysql";
            if (instanceId != null) {
                targetInst = dbInstanceService.requireInstanceAccess(instanceId, user);
                targetDbType = JdbcUrlSecurityValidator.validateDbType(targetInst.getDbType());
                if (!dbName.isEmpty()) dbName = requireSafeDbName(dbName, "目标数据库");
            }

            Map<String, EnterprisePowerOpsService.InMemoryTable> memTables = new LinkedHashMap<>();
            Map<String, String> mergedMaskedCols = new LinkedHashMap<>();
            String rewrittenFedSql = rawSql.trim();
            int materializedRows = 0;

            for (String refKey : referencedCells) {
                Map<String, Object> up = upstreamMap.get(refKey);
                if (up == null) {
                    throw new BusinessException("A0400", "上游单元格 $" + refKey + " 尚未运行，请先执行上游单元格后再运行当前块");
                }
                List<String> cols = extractStringList(up.get("columns"));
                List<Map<String, Object>> matRows = new ArrayList<>();
                if (up.get("rows") instanceof List<?> rawRows) {
                    int cap = Math.min(rawRows.size(), MAX_NOTEBOOK_FEDERATED_ROWS);
                    for (int i = 0; i < cap; i++) {
                        Object item = rawRows.get(i);
                        if (item instanceof Map<?, ?> m) {
                            Map<String, Object> copy = new LinkedHashMap<>();
                            m.forEach((k, v) -> copy.put(String.valueOf(k), coerceNotebookCellValue(v)));
                            matRows.add(copy);
                        }
                    }
                }
                if (cols.isEmpty() && !matRows.isEmpty()) {
                    cols = new ArrayList<>(matRows.get(0).keySet());
                }
                if (cols.isEmpty()) {
                    throw new BusinessException("A0400", "上游单元格 $" + refKey + " 缺少可用列结构");
                }
                if (up.get("maskedColumns") instanceof Map<?, ?> mc) {
                    mc.forEach((mk, mv) -> mergedMaskedCols.put(refKey + "." + mk, String.valueOf(mv)));
                }
                String tableAlias = "_pacer_" + refKey;
                memTables.put(tableAlias, new EnterprisePowerOpsService.InMemoryTable(tableAlias, cols, matRows));
                materializedRows += matRows.size();
                rewrittenFedSql = rewrittenFedSql.replaceAll("\\$" + Pattern.quote(refKey) + "\\b", tableAlias);
            }

            // 若当前 SQL 同时 JOIN 了目标实例的真实物理表，自动安全拉取脱敏后的物理表至内存参与联邦计算
            if (targetInst != null && !dbName.isEmpty()) {
                Set<String> refTables = DataAssetService.extractReferencedTablesFromSql(rewrittenFedSql, targetDbType);
                SqlDialect targetDialect = SqlDialect.of(targetDbType);
                for (String physTable : refTables) {
                    String lower = physTable.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("_pacer_cell_") || memTables.containsKey(lower)) continue;
                    validateSafeIdentifier(physTable, "联邦关联物理表");
                    String pullSql = "SELECT * FROM " + targetDialect.quoteIdentifier(physTable);
                    MaskedQueryExecution pulled = executeMaskedReadOnlySafe(
                            targetInst, targetDbType, dbName, pullSql, DEFAULT_TIMEOUT_SEC,
                            MAX_NOTEBOOK_FEDERATED_ROWS, user, true);
                    if (pulled.success()) {
                        List<Map<String, Object>> coerced = new ArrayList<>(pulled.rows().size());
                        for (Map<String, Object> r : pulled.rows()) {
                            Map<String, Object> nr = new LinkedHashMap<>(r.size() * 2);
                            r.forEach((k, v) -> nr.put(k, coerceNotebookCellValue(v)));
                            coerced.add(nr);
                        }
                        memTables.put(lower, new EnterprisePowerOpsService.InMemoryTable(lower, pulled.columns(), coerced));
                        materializedRows += coerced.size();
                        pulled.maskedColumns().forEach((mk, mv) -> mergedMaskedCols.put(physTable + "." + mk, mv));
                    }
                }
            }

            int resultLimit = parseInt(req.get("limit")) != null
                    ? Math.min(Math.max(1, parseInt(req.get("limit"))), EnterprisePowerOpsService.MAX_FEDERATED_SOURCE_ROWS)
                    : 500;
            Map<String, Object> fedRes = EnterprisePowerOpsService.executeInMemoryFederatedSql(memTables, rewrittenFedSql, resultLimit);
            List<String> outCols = extractStringList(fedRes.get("columns"));
            List<Map<String, Object>> outRows = new ArrayList<>();
            if (fedRes.get("rows") instanceof List<?> rr) {
                for (Object o : rr) {
                    if (o instanceof Map<?, ?> rm) {
                        Map<String, Object> copy = new LinkedHashMap<>();
                        rm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                        outRows.add(copy);
                    }
                }
            }

            long durationMs = Math.max(1L, clock.millis() - fedStartMs);
            String chartType = targetCell != null && !str(targetCell.get("chartType")).isEmpty()
                    ? normalizeChartType(str(targetCell.get("chartType")))
                    : normalizeChartType(str(req.get("chartType")));
            Map<String, Object> chartSeries = buildChartSeries(outCols, outRows, chartType);

            boolean saveSnapshot = !Boolean.FALSE.equals(parseBool(req.get("saveSnapshot")));
            if (saveSnapshot && targetCell != null) {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("instanceId", instanceId);
                snapshot.put("executionMode", "FEDERATED_IN_MEMORY");
                snapshot.put("columns", outCols);
                snapshot.put("rows", outRows.size() > 100 ? outRows.subList(0, 100) : outRows);
                snapshot.put("maskedColumns", mergedMaskedCols);
                snapshot.put("totalRows", outRows.size());
                snapshot.put("federatedInputRows", materializedRows);
                snapshot.put("durationMs", durationMs);
                snapshot.put("executedAt", nowDate().getTime());
                targetCell.put("snapshot", snapshot);
                targetCell.put("result", snapshot);
                doc.setCellsJson(toJson(cells));
                doc.setUpdatedAt(nowDate());
                notebookMapper.updateById(doc);
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("notebookId", doc.getId());
            out.put("cellId", cellId);
            out.put("executionMode", "FEDERATED_IN_MEMORY");
            out.put("crossInstance", crossInstance);
            out.put("federatedInputRows", materializedRows);
            out.put("maxFederatedRowsCap", MAX_NOTEBOOK_FEDERATED_ROWS);
            out.put("resolvedSql", rewrittenFedSql);
            out.put("referencedCells", new ArrayList<>(referencedCells));
            out.put("columns", outCols);
            out.put("rows", outRows);
            out.put("maskedColumns", mergedMaskedCols);
            out.put("totalRows", outRows.size());
            out.put("durationMs", durationMs);
            out.put("chartSeries", chartSeries);
            return out;
        }

        if (instanceId == null) {
            throw new BusinessException("A0400", "请为该 SQL 单元格指定目标数据库实例");
        }
        dbName = requireSafeDbName(dbName, "目标数据库");

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);

        ResolvedNotebookSql resolved = resolveNotebookUpstreamRefs(rawSql, upstreamMap, dialect);
        SqlQueryService.validateReadOnlySql(resolved.rewrittenSql(), false, dbType);

        int limit = parseInt(req.get("limit")) != null
                ? Math.min(Math.max(1, parseInt(req.get("limit"))), MAX_NOTEBOOK_CELL_ROWS) : 200;

        MaskedQueryExecution exec = executeMaskedReadOnlySafe(inst, dbType, dbName, resolved.rewrittenSql(),
                DEFAULT_TIMEOUT_SEC, limit, user, true);
        if (!exec.success()) {
            throw new BusinessException("B0500", "单元格执行失败：" + exec.errorMessage());
        }

        String chartType = targetCell != null && !str(targetCell.get("chartType")).isEmpty()
                ? normalizeChartType(str(targetCell.get("chartType")))
                : normalizeChartType(str(req.get("chartType")));
        Map<String, Object> chartSeries = buildChartSeries(exec.columns(), exec.rows(), chartType);

        // 回写脱敏后的单元格快照至笔记本持久化 JSON
        boolean saveSnapshot = !Boolean.FALSE.equals(parseBool(req.get("saveSnapshot")));
        if (saveSnapshot && targetCell != null) {
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("instanceId", instanceId);
            snapshot.put("executionMode", "INLINE_CTE");
            snapshot.put("columns", exec.columns());
            snapshot.put("rows", exec.rows().size() > 100 ? exec.rows().subList(0, 100) : exec.rows());
            snapshot.put("maskedColumns", exec.maskedColumns());
            snapshot.put("totalRows", exec.rows().size());
            snapshot.put("durationMs", exec.durationMs());
            snapshot.put("executedAt", nowDate().getTime());
            targetCell.put("snapshot", snapshot);
            targetCell.put("result", snapshot);
            doc.setCellsJson(toJson(cells));
            doc.setUpdatedAt(nowDate());
            notebookMapper.updateById(doc);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notebookId", doc.getId());
        out.put("cellId", cellId);
        out.put("executionMode", "INLINE_CTE");
        out.put("crossInstance", false);
        out.put("resolvedSql", resolved.rewrittenSql());
        out.put("referencedCells", resolved.referencedCells());
        out.put("columns", exec.columns());
        out.put("rows", exec.rows());
        out.put("maskedColumns", exec.maskedColumns());
        out.put("totalRows", exec.rows().size());
        out.put("durationMs", exec.durationMs());
        out.put("chartSeries", chartSeries);
        return out;
    }

    private static Object coerceNotebookCellValue(Object v) {
        if (v == null || "NULL".equals(v)) return null;
        if (v instanceof Number || v instanceof Boolean) return v;
        String s = String.valueOf(v).trim();
        if (NUMBER_LITERAL_PATTERN.matcher(s).matches() && s.length() <= 18) {
            try {
                if (s.contains(".")) return new BigDecimal(s);
                return Long.parseLong(s);
            } catch (Exception ignored) {
            }
        }
        return v;
    }

    public String exportNotebookHtml(SysUser user, Long id) {
        requireUser(user);
        SqlNotebookDoc doc = requireNotebook(user, id);
        List<Map<String, Object>> cells = parseListOfMaps(doc.getCellsJson());
        return renderNotebookStandaloneHtml(doc, cells);
    }

    /**
     * 渲染独立离线 SQL 笔记本 HTML 报告（全量 HTML 实体转义，防 XSS，无任何外部依赖脚本）。
     */
    @SuppressWarnings("unchecked")
    public static String renderNotebookStandaloneHtml(SqlNotebookDoc doc, List<Map<String, Object>> cells) {
        String title = escapeHtml(nz(doc.getTitle()));
        String desc = escapeHtml(nz(doc.getDescription()));
        String author = escapeHtml(nz(doc.getCreatedByName()));
        String tags = escapeHtml(nz(doc.getTags()));
        String exportedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date());

        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">")
                .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
                .append("<title>").append(title).append(" - 数据分析报告</title>")
                .append("<style>")
                .append("body{margin:0;padding:32px;background:#f8fafc;color:#0f172a;font-family:-apple-system,BlinkMacSystemFont,'PingFang SC','Microsoft YaHei',sans-serif;line-height:1.6;}")
                .append(".container{max-width:1040px;margin:0 auto;background:#ffffff;border:1px solid #e2e8f0;border-radius:14px;overflow:hidden;box-shadow:0 8px 24px rgba(15,23,42,.05);}")
                .append(".hero{background:#0f172a;color:#f8fafc;padding:28px 32px;}")
                .append(".hero h1{margin:0 0 8px;font-size:24px;font-weight:700;}")
                .append(".meta{font-size:12px;color:#cbd5e1;display:flex;gap:16px;flex-wrap:wrap;}")
                .append(".body{padding:24px 32px;display:flex;flex-direction:column;gap:20px;}")
                .append(".cell{border:1px solid #e2e8f0;border-radius:10px;padding:18px 20px;background:#ffffff;}")
                .append(".cell-head{font-size:12px;font-weight:700;color:#475569;text-transform:uppercase;letter-spacing:.5px;margin-bottom:10px;display:flex;justify-content:space-between;}")
                .append("pre{margin:0;padding:14px;background:#0f172a;color:#e2e8f0;border-radius:8px;overflow-x:auto;font-size:13px;font-family:ui-monospace,SFMono-Regular,Consolas,monospace;}")
                .append("table{width:100%;border-collapse:collapse;margin-top:12px;font-size:13px;}")
                .append("th,td{border:1px solid #e2e8f0;padding:8px 10px;text-align:left;vertical-align:top;}")
                .append("th{background:#f1f5f9;font-weight:600;color:#334155;}")
                .append(".md-block{font-size:14px;color:#1e293b;white-space:pre-wrap;}")
                .append(".badge{display:inline-block;padding:2px 8px;border-radius:999px;background:#e0f2fe;color:#0369a1;font-size:11px;}")
                .append(".footer{padding:16px 32px;background:#f1f5f9;border-top:1px solid #e2e8f0;font-size:12px;color:#64748b;text-align:center;}")
                .append("</style></head><body><div class=\"container\">")
                .append("<div class=\"hero\"><h1>").append(title).append("</h1>");
        if (!desc.isEmpty()) {
            sb.append("<p style=\"margin:0 0 10px;color:#e2e8f0;font-size:14px;\">").append(desc).append("</p>");
        }
        sb.append("<div class=\"meta\"><span>作者：").append(author.isEmpty() ? "团队成员" : author)
                .append("</span><span>导出时间：").append(exportedAt).append("</span>");
        if (!tags.isEmpty()) {
            sb.append("<span>标签：").append(tags).append("</span>");
        }
        sb.append("</div></div><div class=\"body\">");

        int idx = 0;
        for (Map<String, Object> cell : cells) {
            idx++;
            String type = str(cell.get("type")).isEmpty() ? "SQL" : str(cell.get("type")).toUpperCase(Locale.ROOT);
            String cellTitle = escapeHtml(str(cell.get("title")).isEmpty() ? ("Cell #" + idx) : str(cell.get("title")));
            String content = escapeHtml(cell.get("content") != null ? String.valueOf(cell.get("content")) : "");

            sb.append("<section class=\"cell\"><div class=\"cell-head\"><span>")
                    .append(cellTitle).append("</span><span class=\"badge\">").append(escapeHtml(type)).append("</span></div>");

            if ("MARKDOWN".equals(type)) {
                sb.append("<div class=\"md-block\">").append(content).append("</div>");
            } else {
                if (!content.isEmpty()) {
                    sb.append("<pre>").append(content).append("</pre>");
                }
                Object snapObj = cell.get("snapshot") != null ? cell.get("snapshot") : cell.get("result");
                if (snapObj instanceof Map<?, ?> snap) {
                    List<String> cols = extractStringList(snap.get("columns"));
                    Object rawRowsObj = snap.get("rows");
                    if (!cols.isEmpty() && rawRowsObj instanceof List<?> rowList) {
                        sb.append("<table><thead><tr>");
                        for (String col : cols) {
                            sb.append("<th>").append(escapeHtml(col)).append("</th>");
                        }
                        sb.append("</tr></thead><tbody>");
                        int shown = 0;
                        for (Object rObj : rowList) {
                            if (shown++ >= 200) break;
                            if (rObj instanceof Map<?, ?> rm) {
                                sb.append("<tr>");
                                for (String col : cols) {
                                    Object val = rm.get(col);
                                    sb.append("<td>").append(escapeHtml(val == null ? "NULL" : String.valueOf(val))).append("</td>");
                                }
                                sb.append("</tr>");
                            }
                        }
                        sb.append("</tbody></table>");
                    }
                }
            }
            sb.append("</section>");
        }

        sb.append("</div><div class=\"footer\">稳骥 Pacer 企业级数据库协同分析离线报告（已执行动态数据脱敏）</div></div></body></html>");
        return sb.toString();
    }

    // =========================================================================
    // 8. 外键关联行钻取（物理外键 + 命名约定虚拟外键 + 脱敏受限查询）
    // =========================================================================

    public record ForeignKeyRelation(
            String direction,       // PARENT or CHILD
            String relationType,    // PHYSICAL_FK or VIRTUAL_FK
            String constraintName,
            String sourceColumn,
            String targetTable,
            String targetColumn) {
    }

    /**
     * 基于命名约定发现虚拟外键（补齐禁用物理外键约束的微服务业务库）：
     * - 上游父表：当前表存在 `<entity>_id` 列且同库存在匹配表（`<entity>` / `<entity>s` / `t_<entity>` / `sys_<entity>`）并含 `id` 列；
     * - 下游子表：其他表存在 `<currentSingular>_id` 或 `<currentTable>_id` 列且当前表含 `id` 列。
     */
    public static List<ForeignKeyRelation> discoverVirtualForeignKeys(
            String currentTable,
            List<String> currentColumns,
            Map<String, List<String>> schemaTables,
            Set<String> existingPhysicalKeys) {
        if (currentTable == null || currentColumns == null || schemaTables == null) {
            return Collections.emptyList();
        }
        String currLower = currentTable.toLowerCase(Locale.ROOT);
        Set<String> existing = existingPhysicalKeys != null ? existingPhysicalKeys : Collections.emptySet();
        Map<String, String> tableNameByLower = new LinkedHashMap<>();
        for (String t : schemaTables.keySet()) {
            tableNameByLower.put(t.toLowerCase(Locale.ROOT), t);
        }

        List<ForeignKeyRelation> virtuals = new ArrayList<>();

        // 1. 上游父表推断 (*_id -> parent.id)
        for (String col : currentColumns) {
            String cl = col.toLowerCase(Locale.ROOT);
            if (!cl.endsWith("_id") || cl.length() <= 3) continue;
            String stem = cl.substring(0, cl.length() - 3);
            List<String> candidates = List.of(
                    stem,
                    stem + "s",
                    stem + "es",
                    "t_" + stem,
                    "t_" + stem + "s",
                    "sys_" + stem,
                    "tb_" + stem);
            for (String cand : candidates) {
                String matchedTable = tableNameByLower.get(cand);
                if (matchedTable == null || matchedTable.equalsIgnoreCase(currentTable)) continue;
                List<String> targetCols = schemaTables.getOrDefault(matchedTable, Collections.emptyList());
                String pkCol = findColumnIgnoreCase(targetCols, "id");
                if (pkCol == null) continue;
                String dedupKey = "PARENT:" + cl + "->" + matchedTable.toLowerCase(Locale.ROOT) + "." + pkCol.toLowerCase(Locale.ROOT);
                if (!existing.contains(dedupKey)) {
                    virtuals.add(new ForeignKeyRelation(
                            "PARENT", "VIRTUAL_FK", "vfk_" + currLower + "_" + cl,
                            col, matchedTable, pkCol));
                }
                break;
            }
        }

        // 2. 下游子表推断 (child.<currentSingular>_id -> current.id)
        String currPk = findColumnIgnoreCase(currentColumns, "id");
        if (currPk != null) {
            Set<String> expectedChildCols = new LinkedHashSet<>();
            String stripped = stripTablePrefix(currLower);
            expectedChildCols.add(stripped + "_id");
            if (stripped.endsWith("ies") && stripped.length() > 3) {
                expectedChildCols.add(stripped.substring(0, stripped.length() - 3) + "y_id");
            } else if (stripped.endsWith("s") && stripped.length() > 2) {
                expectedChildCols.add(stripped.substring(0, stripped.length() - 1) + "_id");
            }
            expectedChildCols.add(currLower + "_id");

            for (Map.Entry<String, List<String>> entry : schemaTables.entrySet()) {
                String otherTable = entry.getKey();
                if (otherTable.equalsIgnoreCase(currentTable)) continue;
                for (String childCol : entry.getValue()) {
                    if (expectedChildCols.contains(childCol.toLowerCase(Locale.ROOT))) {
                        String dedupKey = "CHILD:" + currPk.toLowerCase(Locale.ROOT) + "->"
                                + otherTable.toLowerCase(Locale.ROOT) + "." + childCol.toLowerCase(Locale.ROOT);
                        if (!existing.contains(dedupKey)) {
                            virtuals.add(new ForeignKeyRelation(
                                    "CHILD", "VIRTUAL_FK", "vfk_" + otherTable.toLowerCase(Locale.ROOT) + "_" + childCol.toLowerCase(Locale.ROOT),
                                    currPk, otherTable, childCol));
                        }
                        break;
                    }
                }
            }
        }
        return virtuals;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> drillDownRelatedRows(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = requireSafeDbName(str(req.get("dbName")), "目标数据库");
        String tableName = str(req.get("tableName"));
        validateSafeIdentifier(tableName, "源表名");
        if (instanceId == null) {
            throw new BusinessException("A0400", "数据库实例 ID 不能为空");
        }

        int limit = parseInt(req.get("limit")) != null
                ? Math.min(Math.max(1, parseInt(req.get("limit"))), MAX_RELATED_ROWS_LIMIT)
                : DEFAULT_RELATED_ROWS_LIMIT;
        boolean includeVirtualFks = !Boolean.FALSE.equals(parseBool(req.get("includeVirtualFks")));

        Map<String, Object> rowMap = new LinkedHashMap<>();
        Object rawRowObj = req.get("row") != null ? req.get("row") : req.get("rowData");
        if (rawRowObj instanceof Map<?, ?> rm) {
            rm.forEach((k, v) -> rowMap.put(String.valueOf(k), v));
        }
        Object singleVal = req.get("columnValue") != null ? req.get("columnValue") : req.get("cellValue");
        if (req.get("columnName") != null && singleVal != null && !str(req.get("columnName")).isEmpty()) {
            rowMap.putIfAbsent(str(req.get("columnName")), singleVal);
        }
        if (rowMap.isEmpty()) {
            throw new BusinessException("A0400", "请提供当前选中行数据（row / rowData）或列名/列值以执行关联钻取");
        }

        DbInstance inst = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);
        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId())
                : Collections.emptyList();

        List<Map<String, Object>> parentPanels = new ArrayList<>();
        List<Map<String, Object>> childPanels = new ArrayList<>();
        long totalRowsBudgeted = 0L;
        List<SqlMaskingResolver.ResolvedMask> allMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, DEFAULT_TIMEOUT_SEC)) {
            boolean readOnlySet = false;
            try {
                conn.setReadOnly(true);
                readOnlySet = true;
            } catch (Exception ignored) {
            }
            try {
                DatabaseMetaData md = conn.getMetaData();
                String catalog = (dialect == SqlDialect.MYSQL) ? dbName : conn.getCatalog();
                String schema = (dialect == SqlDialect.MYSQL) ? null : dbName;

                List<ForeignKeyRelation> relations = new ArrayList<>();
                Set<String> physicalKeys = new HashSet<>();

                // 1. 物理上游父表外键 (getImportedKeys)
                try (ResultSet rs = md.getImportedKeys(catalog, schema, tableName)) {
                    while (rs != null && rs.next()) {
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String pkTbl = rs.getString("PKTABLE_NAME");
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        String fkName = nz(rs.getString("FK_NAME"));
                        if (isValidIdentifier(fkCol) && isValidIdentifier(pkTbl) && isValidIdentifier(pkCol)) {
                            String key = "PARENT:" + fkCol.toLowerCase(Locale.ROOT) + "->"
                                    + pkTbl.toLowerCase(Locale.ROOT) + "." + pkCol.toLowerCase(Locale.ROOT);
                            if (physicalKeys.add(key)) {
                                relations.add(new ForeignKeyRelation("PARENT", "PHYSICAL_FK",
                                        fkName.isEmpty() ? "fk_" + fkCol : fkName, fkCol, pkTbl, pkCol));
                            }
                        }
                    }
                }

                // 2. 物理下游子表外键 (getExportedKeys)
                try (ResultSet rs = md.getExportedKeys(catalog, schema, tableName)) {
                    while (rs != null && rs.next()) {
                        String pkCol = rs.getString("PKCOLUMN_NAME");
                        String fkTbl = rs.getString("FKTABLE_NAME");
                        String fkCol = rs.getString("FKCOLUMN_NAME");
                        String fkName = nz(rs.getString("FK_NAME"));
                        if (isValidIdentifier(pkCol) && isValidIdentifier(fkTbl) && isValidIdentifier(fkCol)) {
                            String key = "CHILD:" + pkCol.toLowerCase(Locale.ROOT) + "->"
                                    + fkTbl.toLowerCase(Locale.ROOT) + "." + fkCol.toLowerCase(Locale.ROOT);
                            if (physicalKeys.add(key)) {
                                relations.add(new ForeignKeyRelation("CHILD", "PHYSICAL_FK",
                                        fkName.isEmpty() ? "fk_" + fkTbl : fkName, pkCol, fkTbl, fkCol));
                            }
                        }
                    }
                }

                // 3. 命名约定虚拟外键发现
                if (includeVirtualFks) {
                    Map<String, List<String>> schemaTables = loadSchemaTableColumnsMap(md, catalog, schema, 200);
                    List<String> currCols = schemaTables.getOrDefault(tableName, new ArrayList<>(rowMap.keySet()));
                    if (currCols.isEmpty()) {
                        currCols = new ArrayList<>(rowMap.keySet());
                    }
                    relations.addAll(discoverVirtualForeignKeys(tableName, currCols, schemaTables, physicalKeys));
                }

                // 4. 逐关系执行参数化 LIMIT <= 50 脱敏钻取查询
                int parentCount = 0;
                int childCount = 0;
                for (ForeignKeyRelation rel : relations) {
                    if ("PARENT".equals(rel.direction()) && parentCount >= 12) continue;
                    if ("CHILD".equals(rel.direction()) && childCount >= 12) continue;

                    Object lookupVal = getRowValueIgnoreCase(rowMap, rel.sourceColumn());
                    if (lookupVal == null || String.valueOf(lookupVal).trim().isEmpty() || "NULL".equalsIgnoreCase(String.valueOf(lookupVal))) {
                        continue;
                    }

                    String querySql = buildRelatedLookupSql(dialect, rel.targetTable(), rel.targetColumn(), limit);
                    String astSql = "SELECT * FROM " + dialect.quoteIdentifier(rel.targetTable())
                            + " WHERE " + dialect.quoteIdentifier(rel.targetColumn()) + " = 'x'";

                    List<String> cols = new ArrayList<>();
                    List<Map<String, Object>> rows = new ArrayList<>();
                    Map<String, String> maskedCols = new LinkedHashMap<>();
                    List<SqlMaskingResolver.ResolvedMask> relMasks = new ArrayList<>();

                    try (PreparedStatement ps = conn.prepareStatement(querySql)) {
                        ps.setQueryTimeout(10);
                        ps.setMaxRows(limit);
                        bindPreparedParam(ps, 1, lookupVal);
                        try (ResultSet rs = ps.executeQuery()) {
                            extractAndMaskResultSet(rs, astSql, dbType, dbName, rel.targetTable(), activeRules,
                                    cols, rows, maskedCols, relMasks);
                        }
                    } catch (Exception queryEx) {
                        log.debug("[RelatedRows] 关联表 {} 钻取跳过: {}", rel.targetTable(), queryEx.getMessage());
                        continue;
                    }

                    totalRowsBudgeted += rows.size();
                    allMasks.addAll(relMasks);

                    Map<String, Object> panel = new LinkedHashMap<>();
                    panel.put("direction", rel.direction());
                    panel.put("relationType", rel.relationType());
                    panel.put("constraintName", rel.constraintName());
                    panel.put("sourceColumn", rel.sourceColumn());
                    panel.put("tableName", rel.targetTable());
                    panel.put("targetTable", rel.targetTable());
                    panel.put("targetColumn", rel.targetColumn());
                    panel.put("matchValue", String.valueOf(lookupVal));
                    panel.put("lookupValue", String.valueOf(lookupVal));
                    panel.put("columns", cols);
                    panel.put("rows", rows);
                    panel.put("maskedColumns", maskedCols);
                    panel.put("totalRows", rows.size());

                    if ("PARENT".equals(rel.direction())) {
                        parentPanels.add(panel);
                        parentCount++;
                    } else {
                        childPanels.add(panel);
                        childCount++;
                    }
                }
            } finally {
                if (readOnlySet) {
                    try { conn.setReadOnly(false); } catch (Exception ignored) {}
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            throw new BusinessException("B0500", "外键关联行钻取失败：" + SqlQueryService.sanitizeDbError(ex));
        }

        if (sensitiveRowBudgetService != null && totalRowsBudgeted > 0) {
            String level = SensitiveRowBudgetService.classifyFromResolvedMasks(allMasks);
            sensitiveRowBudgetService.checkAndConsume(user, level, totalRowsBudgeted, inst.getId(), dbName);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", inst.getId());
        out.put("dbName", dbName);
        out.put("tableName", tableName);
        out.put("limit", limit);
        out.put("parents", parentPanels);
        out.put("children", childPanels);
        out.put("totalParentRelations", parentPanels.size());
        out.put("totalChildRelations", childPanels.size());
        return out;
    }

    // =========================================================================
    // 共享底层查询、脱敏、图表、校验与实体视图辅助方法
    // =========================================================================

    private record MaskedQueryExecution(
            boolean success,
            List<String> columns,
            List<Map<String, Object>> rows,
            Map<String, String> maskedColumns,
            long durationMs,
            String errorMessage) {
    }

    private MaskedQueryExecution executeMaskedReadOnlySafe(DbInstance inst, String dbType, String dbName,
                                                           String sql, int timeoutSec, int maxRows,
                                                           SysUser user, boolean consumeBudget) {
        long startMs = clock.millis();
        List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId())
                : Collections.emptyList();
        if (!activeRules.isEmpty()) {
            List<SqlMaskingResolver.SideChannelViolation> violations =
                    SqlMaskingResolver.detectSensitiveSideChannelViolations(sql, dbType, dbName, activeRules);
            if (!violations.isEmpty()) {
                SqlMaskingResolver.SideChannelViolation first = violations.get(0);
                throw new BusinessException("A0403",
                        "安全拦截：检测到针对敏感列 [" + first.column() + "] 的侧信道猜解风险（" + first.reason() + "）");
            }
        }

        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedColumns = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(inst, dbType, dbName, timeoutSec)) {
            boolean readOnlySet = false;
            try {
                conn.setReadOnly(true);
                readOnlySet = true;
            } catch (Exception ignored) {
            }
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(timeoutSec);
                st.setMaxRows(maxRows);
                try (ResultSet rs = st.executeQuery(sql)) {
                    extractAndMaskResultSet(rs, sql, dbType, dbName, activeRules, columns, rows, maskedColumns, appliedMasks);
                }
            } finally {
                if (readOnlySet) {
                    try { conn.setReadOnly(false); } catch (Exception ignored) {}
                }
            }
            if (consumeBudget && sensitiveRowBudgetService != null && !rows.isEmpty()) {
                String level = SensitiveRowBudgetService.classifyFromResolvedMasks(appliedMasks);
                sensitiveRowBudgetService.checkAndConsume(user, level, rows.size(), inst.getId(), dbName);
            }
            return new MaskedQueryExecution(true, columns, rows, maskedColumns,
                    Math.max(1L, clock.millis() - startMs), null);
        } catch (BusinessException be) {
            throw be;
        } catch (Exception ex) {
            return new MaskedQueryExecution(false, columns, rows, maskedColumns,
                    Math.max(1L, clock.millis() - startMs), SqlQueryService.sanitizeDbError(ex));
        }
    }

    private void extractAndMaskResultSet(ResultSet rs, String sqlForAst, String dbType, String dbName,
                                         List<DataMaskingRule> activeRules,
                                         List<String> columns,
                                         List<Map<String, Object>> rows,
                                         Map<String, String> maskedColumns,
                                         List<SqlMaskingResolver.ResolvedMask> appliedMasks) throws SQLException {
        extractAndMaskResultSet(rs, sqlForAst, dbType, dbName, null, activeRules, columns, rows, maskedColumns, appliedMasks);
    }

    private void extractAndMaskResultSet(ResultSet rs, String sqlForAst, String dbType, String dbName,
                                         String fallbackTableName,
                                         List<DataMaskingRule> activeRules,
                                         List<String> columns,
                                         List<Map<String, Object>> rows,
                                         Map<String, String> maskedColumns,
                                         List<SqlMaskingResolver.ResolvedMask> appliedMasks) throws SQLException {
        ResultSetMetaData metaData = rs.getMetaData();
        int colCount = metaData.getColumnCount();
        List<SqlMaskingResolver.ResultColumnMeta> colMetas = new ArrayList<>(colCount);

        for (int i = 1; i <= colCount; i++) {
            final int idx = i;
            String label = safeMeta(() -> metaData.getColumnLabel(idx));
            String origCol = safeMeta(() -> metaData.getColumnName(idx));
            String origTable = safeMeta(() -> metaData.getTableName(idx));
            if (origTable.isEmpty() && fallbackTableName != null && !fallbackTableName.isBlank()) {
                origTable = fallbackTableName;
            }
            String origSchema = safeMeta(() -> {
                String s = metaData.getSchemaName(idx);
                return (s != null && !s.isEmpty()) ? s : metaData.getCatalogName(idx);
            });
            String display = !label.isEmpty() ? label : (!origCol.isEmpty() ? origCol : ("col_" + i));
            columns.add(display);
            colMetas.add(new SqlMaskingResolver.ResultColumnMeta(display, origCol, origTable, origSchema));
        }

        Map<Integer, SqlMaskingResolver.ResolvedMask> resolvedMasks = activeRules.isEmpty()
                ? Collections.emptyMap()
                : SqlMaskingResolver.resolveColumnMasks(sqlForAst, dbType, dbName, activeRules, colMetas);
        if (!resolvedMasks.isEmpty()) {
            appliedMasks.addAll(resolvedMasks.values());
        }

        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= colCount; i++) {
                String colName = columns.get(i - 1);
                Object val = rs.getObject(i);
                SqlQueryService.FormattedCell cell = SqlQueryService.formatCellValue(val, 4096);
                String rawStr = cell.text();
                SqlMaskingResolver.ResolvedMask mask = resolvedMasks.get(i - 1);
                if (mask != null && !"NULL".equals(rawStr)) {
                    String masked = mask.forceFullMask()
                            ? maskingEngine.mask(rawStr, "FULL", null, null)
                            : maskingEngine.mask(rawStr, mask.rule().getRuleType(),
                            mask.rule().getCustomRegex(), mask.rule().getCustomReplacement());
                    row.put(colName, masked);
                    maskedColumns.put(colName, mask.displayRuleName());
                } else {
                    row.put(colName, rawStr);
                }
            }
            rows.add(row);
        }
    }

    private Connection openInstanceConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String url = (dbName != null && !dbName.isBlank())
                ? JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName)
                : JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl());
        String pwd = dbInstanceService.resolvePassword(inst);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private Connection openReadPreferredConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String pwd = dbInstanceService.resolvePassword(inst);
        boolean hasReadOnly = inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().isBlank();
        if (hasReadOnly) {
            try {
                String roUrl = JdbcUrlSecurityValidator.withDatabase(dbType, inst.getReadOnlyJdbcUrl().trim(), dbName);
                return targetDataSourceManager.getConnection(inst, roUrl, inst.getUsername(), pwd, timeoutSec);
            } catch (Exception ex) {
                log.debug("只读从库不可用，自动回退至主库连接: {}", ex.getMessage());
            }
        }
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private List<String> resolvePipelineTables(Connection srcConn, String srcDb, String tableFilter) throws SQLException {
        List<String> specified = parseTableFilterList(tableFilter);
        if (!specified.isEmpty()) {
            return specified;
        }
        List<String> discovered = new ArrayList<>();
        DatabaseMetaData md = srcConn.getMetaData();
        try (ResultSet rs = md.getTables(srcDb, null, "%", new String[]{"TABLE"})) {
            while (rs != null && rs.next() && discovered.size() < MAX_CDC_TABLES_PER_RUN) {
                String tbl = rs.getString("TABLE_NAME");
                if (isValidIdentifier(tbl)) {
                    discovered.add(tbl);
                }
            }
        }
        if (discovered.isEmpty()) {
            try (ResultSet rs = md.getTables(null, srcDb, "%", new String[]{"TABLE"})) {
                while (rs != null && rs.next() && discovered.size() < MAX_CDC_TABLES_PER_RUN) {
                    String tbl = rs.getString("TABLE_NAME");
                    if (isValidIdentifier(tbl)) {
                        discovered.add(tbl);
                    }
                }
            }
        }
        return discovered;
    }

    private List<String> fetchTableColumns(Connection conn, String dbName, String table) throws SQLException {
        List<String> cols = new ArrayList<>();
        DatabaseMetaData md = conn.getMetaData();
        try (ResultSet rs = md.getColumns(dbName, null, table, "%")) {
            while (rs != null && rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (isValidIdentifier(col)) cols.add(col);
            }
        }
        if (cols.isEmpty()) {
            try (ResultSet rs = md.getColumns(null, dbName, table, "%")) {
                while (rs != null && rs.next()) {
                    String col = rs.getString("COLUMN_NAME");
                    if (isValidIdentifier(col)) cols.add(col);
                }
            }
        }
        return cols;
    }

    private List<String> fetchPrimaryKeyColumns(Connection conn, String dbName, String table) throws SQLException {
        List<String> pks = new ArrayList<>();
        DatabaseMetaData md = conn.getMetaData();
        try (ResultSet rs = md.getPrimaryKeys(dbName, null, table)) {
            while (rs != null && rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (isValidIdentifier(col)) pks.add(col);
            }
        } catch (Exception ignored) {
        }
        return pks;
    }

    private Map<String, List<String>> loadSchemaTableColumnsMap(DatabaseMetaData md, String catalog, String schema, int maxTables) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        try (ResultSet rs = md.getTables(catalog, schema, "%", new String[]{"TABLE"})) {
            while (rs != null && rs.next() && map.size() < maxTables) {
                String tbl = rs.getString("TABLE_NAME");
                if (!isValidIdentifier(tbl)) continue;
                List<String> cols = new ArrayList<>();
                try (ResultSet crs = md.getColumns(catalog, schema, tbl, "%")) {
                    while (crs != null && crs.next()) {
                        String col = crs.getString("COLUMN_NAME");
                        if (isValidIdentifier(col)) cols.add(col);
                    }
                }
                map.put(tbl, cols);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private static String buildSelectWithLimit(SqlDialect dialect, String table, List<String> cols,
                                               String watermarkCol, String orderCol, int limit) {
        StringBuilder sb = new StringBuilder("SELECT ");
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i)));
        }
        sb.append(" FROM ").append(dialect.quoteIdentifier(table));
        if (watermarkCol != null && !watermarkCol.isBlank()) {
            sb.append(" WHERE ").append(dialect.quoteIdentifier(watermarkCol)).append(" > ?");
        }
        if (orderCol != null && !orderCol.isBlank()) {
            sb.append(" ORDER BY ").append(dialect.quoteIdentifier(orderCol)).append(" ASC");
        }
        if (dialect == SqlDialect.ORACLE) {
            sb.append(" FETCH FIRST ").append(limit).append(" ROWS ONLY");
        } else {
            sb.append(" LIMIT ").append(limit);
        }
        return sb.toString();
    }

    private static String buildRelatedLookupSql(SqlDialect dialect, String table, String col, int limit) {
        String base = "SELECT * FROM " + dialect.quoteIdentifier(table)
                + " WHERE " + dialect.quoteIdentifier(col) + " = ?";
        if (dialect == SqlDialect.ORACLE) {
            return base + " FETCH FIRST " + limit + " ROWS ONLY";
        }
        return base + " LIMIT " + limit;
    }

    private static String buildInsertSql(SqlDialect dialect, String table, List<String> cols) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(dialect.quoteIdentifier(table)).append(" (");
        StringBuilder qs = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) {
                sb.append(", ");
                qs.append(", ");
            }
            sb.append(dialect.quoteIdentifier(cols.get(i)));
            qs.append('?');
        }
        return sb.append(") VALUES (").append(qs).append(')').toString();
    }

    private static String buildUpsertSql(SqlDialect dialect, String table, List<String> cols, List<String> pkCols) {
        String insert = buildInsertSql(dialect, table, cols);
        if (pkCols == null || pkCols.isEmpty()) {
            return insert;
        }
        Set<String> pkSet = new HashSet<>();
        for (String pk : pkCols) pkSet.add(pk.toLowerCase(Locale.ROOT));
        List<String> updateCols = new ArrayList<>();
        for (String c : cols) {
            if (!pkSet.contains(c.toLowerCase(Locale.ROOT))) {
                updateCols.add(c);
            }
        }
        if (updateCols.isEmpty()) {
            return insert;
        }
        if (dialect == SqlDialect.MYSQL) {
            StringBuilder sb = new StringBuilder(insert).append(" ON DUPLICATE KEY UPDATE ");
            for (int i = 0; i < updateCols.size(); i++) {
                if (i > 0) sb.append(", ");
                String qc = dialect.quoteIdentifier(updateCols.get(i));
                sb.append(qc).append(" = VALUES(").append(qc).append(')');
            }
            return sb.toString();
        }
        if (dialect == SqlDialect.POSTGRES) {
            StringBuilder sb = new StringBuilder(insert).append(" ON CONFLICT (");
            for (int i = 0; i < pkCols.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(dialect.quoteIdentifier(pkCols.get(i)));
            }
            sb.append(") DO UPDATE SET ");
            for (int i = 0; i < updateCols.size(); i++) {
                if (i > 0) sb.append(", ");
                String qc = dialect.quoteIdentifier(updateCols.get(i));
                sb.append(qc).append(" = EXCLUDED.").append(qc);
            }
            return sb.toString();
        }
        return insert;
    }

    private static void bindPreparedParam(PreparedStatement ps, int index, Object value) throws SQLException {
        if (value == null) {
            ps.setObject(index, null);
        } else if (value instanceof BigDecimal bd) {
            ps.setBigDecimal(index, bd);
        } else if (value instanceof Long l) {
            ps.setLong(index, l);
        } else if (value instanceof Integer i) {
            ps.setInt(index, i);
        } else {
            ps.setString(index, String.valueOf(value));
        }
    }

    private static String renderSampleSqlForValidation(String namedSql, List<Map<String, Object>> fieldDefs, SqlDialect dialect) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();
        if (fieldDefs != null) {
            for (Map<String, Object> f : fieldDefs) {
                String n = str(f.get("name"));
                if (!n.isEmpty()) byName.put(n, f);
            }
        }
        Map<String, Object> dummyVals = new LinkedHashMap<>();
        CompiledPreparedSql compiled = compileNamedSqlToPrepared(namedSql);
        for (String p : compiled.paramNames()) {
            Map<String, Object> f = byName.get(p);
            String type = f != null ? str(f.get("type")).toLowerCase(Locale.ROOT) : "string";
            if ("number".equals(type) || "integer".equals(type) || "decimal".equals(type)) {
                dummyVals.put(p, 1L);
            } else if ("date".equals(type)) {
                dummyVals.put(p, "2026-01-01");
            } else {
                dummyVals.put(p, "sample");
            }
        }
        return renderGovernedPatchSql(namedSql, dummyVals, dialect);
    }

    private static String renderGovernedPatchSql(String namedSql, Map<String, Object> typedValues, SqlDialect dialect) {
        StringBuilder out = new StringBuilder(namedSql.length() + 32);
        int len = namedSql.length();
        int i = 0;
        while (i < len) {
            char c = namedSql.charAt(i);
            if (c == '-' && i + 1 < len && namedSql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '#') {
                int start = i;
                i++;
                while (i < len && namedSql.charAt(i) != '\n') i++;
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '/' && i + 1 < len && namedSql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(namedSql.charAt(i) == '*' && namedSql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                out.append(namedSql, start, i);
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                char q = c;
                int start = i++;
                while (i < len) {
                    char ch = namedSql.charAt(i);
                    if (ch == '\\' && q != '`' && i + 1 < len) { i += 2; continue; }
                    if (ch == q) {
                        if (i + 1 < len && namedSql.charAt(i + 1) == q) { i += 2; continue; }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(namedSql, start, i);
                continue;
            }
            if (c == ':' && i + 1 < len && namedSql.charAt(i + 1) == ':') {
                out.append("::");
                i += 2;
                continue;
            }
            if (c == ':' && i + 1 < len && isParamStartChar(namedSql.charAt(i + 1))) {
                int start = i + 1;
                int end = start + 1;
                while (end < len && isParamPartChar(namedSql.charAt(end))) end++;
                String pName = namedSql.substring(start, end);
                Object v = typedValues.get(pName);
                out.append(SqlLiteral.of(v, dialect));
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private List<Map<String, Object>> normalizeCardFormFields(Object rawFields, List<String> paramNames) {
        Map<String, Map<String, Object>> suppliedByName = new LinkedHashMap<>();
        if (rawFields instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m) {
                    String name = str(m.get("name"));
                    if (name.isEmpty()) continue;
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    String t = str(copy.get("type")).toLowerCase(Locale.ROOT);
                    if (!Set.of("string", "number", "enum", "date").contains(t)) {
                        t = "string";
                    }
                    copy.put("type", t);
                    if (copy.get("label") == null || str(copy.get("label")).isEmpty()) {
                        copy.put("label", name);
                    }
                    if (copy.get("required") == null) {
                        copy.put("required", true);
                    }
                    String regex = str(copy.get("regex"));
                    if (!regex.isEmpty()) {
                        try {
                            Pattern.compile(regex);
                        } catch (Exception ex) {
                            throw new BusinessException("A0400", "表单字段 [" + name + "] 的正则校验式不合法");
                        }
                    }
                    suppliedByName.put(name, copy);
                }
            }
        }
        LinkedHashSet<String> orderedNames = new LinkedHashSet<>(paramNames);
        orderedNames.addAll(suppliedByName.keySet());
        List<Map<String, Object>> result = new ArrayList<>();
        for (String name : orderedNames) {
            Map<String, Object> def = suppliedByName.get(name);
            if (def == null) {
                def = new LinkedHashMap<>();
                def.put("name", name);
                def.put("label", name);
                def.put("type", name.toLowerCase(Locale.ROOT).endsWith("_id") ? "number" : "string");
                def.put("required", true);
            }
            result.add(def);
        }
        return result;
    }

    private static Map<String, Object> buildChartSeries(List<String> columns, List<Map<String, Object>> rows, String chartType) {
        Map<String, Object> chart = new LinkedHashMap<>();
        chart.put("chartType", normalizeChartType(chartType));
        if (columns == null || columns.isEmpty() || rows == null || rows.isEmpty()) {
            chart.put("categories", Collections.emptyList());
            chart.put("series", Collections.emptyList());
            return chart;
        }
        String labelCol = columns.get(0);
        List<String> numericCols = new ArrayList<>();
        for (int c = 0; c < columns.size(); c++) {
            String col = columns.get(c);
            if (c == 0 && columns.size() > 1) continue;
            boolean looksNumeric = false;
            for (int r = 0; r < Math.min(10, rows.size()); r++) {
                Object v = rows.get(r).get(col);
                if (v != null && NUMBER_LITERAL_PATTERN.matcher(String.valueOf(v).trim()).matches()) {
                    looksNumeric = true;
                    break;
                }
            }
            if (looksNumeric) {
                numericCols.add(col);
            }
        }

        List<String> categories = new ArrayList<>();
        int cap = Math.min(50, rows.size());
        for (int r = 0; r < cap; r++) {
            Object lv = rows.get(r).get(labelCol);
            categories.add(lv == null ? "" : String.valueOf(lv));
        }

        List<Map<String, Object>> series = new ArrayList<>();
        for (String numCol : numericCols) {
            List<Double> values = new ArrayList<>(cap);
            for (int r = 0; r < cap; r++) {
                Object v = rows.get(r).get(numCol);
                double d = 0.0d;
                if (v != null) {
                    try { d = Double.parseDouble(String.valueOf(v).trim()); } catch (Exception ignored) {}
                }
                values.add(d);
            }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("name", numCol);
            s.put("data", values);
            series.add(s);
        }

        chart.put("labelColumn", labelCol);
        chart.put("categories", categories);
        chart.put("series", series);
        return chart;
    }

    private static String buildReportMarkdownSummary(ScheduledReportSubscription sub, MaskedQueryExecution exec) {
        StringBuilder md = new StringBuilder();
        md.append("### ").append(sub.getTitle()).append("\n")
                .append("> **目标库**：`").append(sub.getDbName()).append("`\n")
                .append("> **统计行数**：").append(exec.rows().size()).append(" 行")
                .append("（脱敏字段 ").append(exec.maskedColumns().size()).append(" 个，耗时 ")
                .append(exec.durationMs()).append(" ms）\n\n");
        if (!exec.columns().isEmpty() && !exec.rows().isEmpty()) {
            md.append("| ").append(String.join(" | ", exec.columns())).append(" |\n");
            md.append("| ").append(String.join(" | ", Collections.nCopies(exec.columns().size(), "---"))).append(" |\n");
            int previewCount = Math.min(10, exec.rows().size());
            for (int r = 0; r < previewCount; r++) {
                Map<String, Object> row = exec.rows().get(r);
                List<String> vals = new ArrayList<>(exec.columns().size());
                for (String col : exec.columns()) {
                    Object v = row.get(col);
                    vals.add(v == null ? "NULL" : String.valueOf(v).replace("|", "\\|").replace("\n", " "));
                }
                md.append("| ").append(String.join(" | ", vals)).append(" |\n");
            }
        }
        return md.toString();
    }

    private static String renderCsv(List<String> columns, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(csvEscape(columns.get(i)));
        }
        sb.append('\n');
        for (Map<String, Object> row : rows) {
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) sb.append(',');
                Object v = row.get(columns.get(i));
                sb.append(csvEscape(v == null ? "" : String.valueOf(v)));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String csvEscape(String val) {
        if (val == null) return "";
        String safe = val;
        if (safe.startsWith("=") || safe.startsWith("+") || safe.startsWith("-") || safe.startsWith("@")) {
            safe = "'" + safe;
        }
        if (safe.contains(",") || safe.contains("\"") || safe.contains("\n") || safe.contains("\r")) {
            return "\"" + safe.replace("\"", "\"\"") + "\"";
        }
        return safe;
    }

    private String buildChannelWebhookPayload(String channel, String title, String markdown) throws Exception {
        return switch (channel) {
            case "FEISHU" -> objectMapper.writeValueAsString(Map.of(
                    "msg_type", "interactive",
                    "card", Map.of(
                            "header", Map.of("title", Map.of("tag", "plain_text", "content", title), "template", "blue"),
                            "elements", List.of(Map.of("tag", "markdown", "content", markdown))
                    )
            ));
            case "DINGTALK" -> objectMapper.writeValueAsString(Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("title", title, "text", markdown)
            ));
            case "WECOM" -> objectMapper.writeValueAsString(Map.of(
                    "msgtype", "markdown",
                    "markdown", Map.of("content", markdown)
            ));
            default -> objectMapper.writeValueAsString(Map.of(
                    "event", "SCHEDULED_REPORT",
                    "title", title,
                    "content", markdown,
                    "timestamp", clock.millis()
            ));
        };
    }

    private static int defaultPostJson(String targetUrl, String jsonPayload) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(5000);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonPayload.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        try (InputStream is = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream()) {
            if (is != null) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[512];
                int n = is.read(buf);
                if (n > 0) bos.write(buf, 0, n);
            }
        } catch (Exception ignored) {
        } finally {
            conn.disconnect();
        }
        return code;
    }

    private static String computeMaskedRowsDigest(List<String> cols, List<Map<String, Object>> rows) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(String.join("|", cols).getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            for (Map<String, Object> row : rows) {
                for (int i = 0; i < cols.size(); i++) {
                    if (i > 0) md.update((byte) '|');
                    Object v = row.get(cols.get(i));
                    md.update((v == null ? "<NULL>" : String.valueOf(v)).getBytes(StandardCharsets.UTF_8));
                }
                md.update((byte) '\n');
            }
            return toHex(md.digest());
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, DataMaskingRule> indexMaskRulesForTable(List<DataMaskingRule> rules, String dbName, String table) {
        Map<String, DataMaskingRule> map = new HashMap<>();
        if (rules == null) return map;
        for (DataMaskingRule r : rules) {
            if (r == null || r.getColumnName() == null) continue;
            boolean dbMatch = r.getDbName() == null || r.getDbName().isBlank() || r.getDbName().equalsIgnoreCase(dbName);
            boolean tblMatch = r.getTableName() == null || r.getTableName().isBlank() || r.getTableName().equalsIgnoreCase(table);
            if (dbMatch && tblMatch) {
                map.put(r.getColumnName().toLowerCase(Locale.ROOT), r);
            }
        }
        return map;
    }

    private static String inferHeuristicMaskRule(String colName) {
        String c = colName.toLowerCase(Locale.ROOT);
        if (c.contains("password") || c.contains("passwd") || c.contains("secret") || c.contains("token")) return "FULL";
        if (c.contains("id_card") || c.contains("idcard") || c.contains("identity")) return "ID_CARD";
        if (c.contains("bank_card") || c.contains("card_no")) return "BANK_CARD";
        if (c.contains("phone") || c.contains("mobile") || c.contains("tel")) return "PHONE";
        if (c.contains("email") || c.contains("mail")) return "EMAIL";
        if (c.contains("address") || c.contains("addr")) return "ADDRESS";
        return null;
    }

    private void incrementCardRunCount(OpsActionCard card) {
        card.setRunCount((card.getRunCount() != null ? card.getRunCount() : 0) + 1);
        card.setUpdatedAt(nowDate());
        actionCardMapper.updateById(card);
    }

    private boolean isUserAllowedForCard(SysUser user, OpsActionCard card) {
        String allowed = nz(card.getAllowedRoles()).trim();
        if (allowed.isEmpty() || "ALL".equalsIgnoreCase(allowed) || "*".equals(allowed)) {
            return true;
        }
        Set<String> userRoles = parseRoles(user.getRole());
        if (userRoles.contains("ADMIN") || userRoles.contains("SUPER_ADMIN") || userRoles.contains("DBA")) {
            return true;
        }
        for (String tok : allowed.split("[,\\s\\[\\]\"']+")) {
            if (!tok.isBlank() && userRoles.contains(tok.trim().toUpperCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean canAccessNotebook(SysUser user, SqlNotebookDoc doc) {
        if (doc == null) return false;
        if (!currentTenant(user).equals(normTenant(doc.getTenantId()))) return false;
        if (Integer.valueOf(1).equals(doc.getSharedFlag())) return true;
        if (user.getId() != null && user.getId().equals(doc.getCreatedBy())) return true;
        Set<String> roles = parseRoles(user.getRole());
        return roles.contains("ADMIN") || roles.contains("SUPER_ADMIN") || roles.contains("DBA");
    }

    private Map<String, Object> findNotebookCell(List<Map<String, Object>> cells, String cellId, Integer cellIndex) {
        if (cellId != null && !cellId.isEmpty()) {
            for (Map<String, Object> c : cells) {
                if (cellId.equals(str(c.get("id")))) {
                    return c;
                }
            }
        }
        if (cellIndex != null && cellIndex >= 0 && cellIndex < cells.size()) {
            return cells.get(cellIndex);
        }
        return null;
    }

    // =========================================================================
    // 租户校验查询器与实体视图序列化
    // =========================================================================

    private CdcReplicationPipeline requireCdcPipeline(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "复制管道 ID 不能为空");
        CdcReplicationPipeline p = cdcMapper.selectById(id);
        if (p == null || !currentTenant(user).equals(normTenant(p.getTenantId()))) {
            throw new BusinessException("A0404", "CDC 复制管道不存在或无权访问");
        }
        return p;
    }

    private SchemaMigrationLedger requireMigrationEntry(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "迁移台账 ID 不能为空");
        SchemaMigrationLedger m = migrationMapper.selectById(id);
        if (m == null || !currentTenant(user).equals(normTenant(m.getTenantId()))) {
            throw new BusinessException("A0404", "Schema 迁移记录不存在或无权访问");
        }
        return m;
    }

    private WorkloadReplayJob requireReplayJob(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "回放任务 ID 不能为空");
        WorkloadReplayJob j = replayJobMapper.selectById(id);
        if (j == null || !currentTenant(user).equals(normTenant(j.getTenantId()))) {
            throw new BusinessException("A0404", "流量回放任务不存在或无权访问");
        }
        return j;
    }

    private DbSandboxBranch requireBranch(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "沙箱分支 ID 不能为空");
        DbSandboxBranch b = branchMapper.selectById(id);
        if (b == null || !currentTenant(user).equals(normTenant(b.getTenantId()))) {
            throw new BusinessException("A0404", "开发分支沙箱不存在或无权访问");
        }
        return b;
    }

    private OpsActionCard requireActionCard(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "操作卡片 ID 不能为空");
        OpsActionCard c = actionCardMapper.selectById(id);
        if (c == null || !currentTenant(user).equals(normTenant(c.getTenantId()))) {
            throw new BusinessException("A0404", "运营操作卡片不存在或无权访问");
        }
        return c;
    }

    private ScheduledReportSubscription requireReportSub(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "报表订阅 ID 不能为空");
        ScheduledReportSubscription s = reportSubMapper.selectById(id);
        if (s == null || !currentTenant(user).equals(normTenant(s.getTenantId()))) {
            throw new BusinessException("A0404", "定时报表订阅不存在或无权访问");
        }
        return s;
    }

    private SqlNotebookDoc requireNotebook(SysUser user, Long id) {
        if (id == null) throw new BusinessException("A0400", "SQL 笔记本 ID 不能为空");
        SqlNotebookDoc d = notebookMapper.selectById(id);
        if (d == null || !canAccessNotebook(user, d)) {
            throw new BusinessException("A0404", "SQL 笔记本不存在或无权访问");
        }
        return d;
    }

    private Map<String, Object> toCdcPipelineView(CdcReplicationPipeline p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("tenantId", p.getTenantId());
        m.put("pipelineName", p.getPipelineName());
        m.put("sourceInstanceId", p.getSourceInstanceId());
        m.put("sourceInstanceName", resolveInstanceNameSafe(p.getSourceInstanceId()));
        m.put("sourceDbName", p.getSourceDbName());
        m.put("targetInstanceId", p.getTargetInstanceId());
        m.put("targetInstanceName", resolveInstanceNameSafe(p.getTargetInstanceId()));
        m.put("targetDbName", p.getTargetDbName());
        m.put("tableFilter", p.getTableFilter());
        m.put("syncMode", p.getSyncMode());
        m.put("checkpointPos", p.getCheckpointPos());
        m.put("antiLoopTag", p.getAntiLoopTag());
        m.put("lagMs", p.getLagMs());
        m.put("rowsSynced", p.getRowsSynced());
        m.put("checksumStatus", p.getChecksumStatus());
        m.put("status", p.getStatus());
        m.put("lastError", p.getLastError());
        m.put("createdBy", p.getCreatedBy());
        m.put("createdAt", p.getCreatedAt());
        m.put("updatedAt", p.getUpdatedAt());
        return m;
    }

    private String resolveInstanceNameSafe(Long instanceId) {
        if (instanceId == null || dbInstanceMapper == null) return "";
        try {
            DbInstance inst = dbInstanceMapper.selectById(instanceId);
            return inst != null && inst.getName() != null ? inst.getName() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private Map<String, Object> toMigrationView(SchemaMigrationLedger e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("tenantId", e.getTenantId());
        m.put("instanceId", e.getInstanceId());
        m.put("dbName", e.getDbName());
        m.put("versionRank", e.getVersionRank());
        m.put("versionTag", e.getVersionTag());
        m.put("migrationType", inferMigrationType(e.getVersionTag(), e.getScriptName()));
        m.put("description", e.getDescription());
        m.put("scriptName", e.getScriptName());
        m.put("scriptSql", e.getScriptSql());
        m.put("checksumCrc32", e.getChecksumCrc32());
        m.put("baselineFlag", e.getBaselineFlag());
        m.put("executionMs", e.getExecutionMs());
        m.put("ticketId", e.getTicketId());
        m.put("installedBy", e.getInstalledBy());
        m.put("state", e.getState());
        m.put("installedAt", e.getInstalledAt());
        return m;
    }

    private Map<String, Object> toReplayJobView(WorkloadReplayJob j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.getId());
        m.put("tenantId", j.getTenantId());
        m.put("jobName", j.getJobName());
        m.put("sourceInstanceId", j.getSourceInstanceId());
        m.put("targetInstanceId", j.getTargetInstanceId());
        m.put("dbName", j.getDbName());
        m.put("speedMultiplier", j.getSpeedMultiplier());
        m.put("totalQueries", j.getTotalQueries());
        m.put("errorCount", j.getErrorCount());
        m.put("resultDiffCount", j.getResultDiffCount());
        m.put("p95SourceMs", j.getP95SourceMs());
        m.put("p95TargetMs", j.getP95TargetMs());
        m.put("reportJson", j.getReportJson());
        m.put("report", parseMap(j.getReportJson()));
        m.put("status", j.getStatus());
        m.put("createdBy", j.getCreatedBy());
        m.put("createdAt", j.getCreatedAt());
        m.put("finishedAt", j.getFinishedAt());
        return m;
    }

    private Map<String, Object> toBranchView(DbSandboxBranch b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", b.getId());
        m.put("tenantId", b.getTenantId());
        m.put("branchName", b.getBranchName());
        m.put("parentInstanceId", b.getParentInstanceId());
        m.put("parentDbName", b.getParentDbName());
        m.put("branchSchemaName", b.getBranchSchemaName());
        m.put("seedMode", b.getSeedMode());
        m.put("sampleRowsLimit", b.getSampleRowsLimit());
        m.put("ttlHours", b.getTtlHours());
        m.put("expiresAt", b.getExpiresAt());
        m.put("mergedTicketId", b.getMergedTicketId());
        m.put("status", b.getStatus());
        m.put("createdBy", b.getCreatedBy());
        m.put("createdAt", b.getCreatedAt());
        return m;
    }

    private Map<String, Object> toActionCardView(OpsActionCard c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", c.getId());
        m.put("tenantId", c.getTenantId());
        m.put("cardCode", c.getCardCode());
        m.put("title", c.getTitle());
        m.put("category", c.getCategory());
        m.put("description", c.getDescription());
        m.put("instanceId", c.getInstanceId());
        m.put("dbName", c.getDbName());
        m.put("actionKind", c.getActionKind());
        m.put("parameterizedSql", c.getParameterizedSql());
        m.put("formFieldsJson", c.getFormFieldsJson());
        m.put("formFields", parseListOfMaps(c.getFormFieldsJson()));
        m.put("allowedRoles", c.getAllowedRoles());
        m.put("requireApproval", c.getRequireApproval());
        m.put("runCount", c.getRunCount());
        m.put("enabled", c.getEnabled());
        m.put("createdBy", c.getCreatedBy());
        m.put("createdAt", c.getCreatedAt());
        m.put("updatedAt", c.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toReportSubView(ScheduledReportSubscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("tenantId", s.getTenantId());
        m.put("title", s.getTitle());
        m.put("instanceId", s.getInstanceId());
        m.put("dbName", s.getDbName());
        m.put("sqlQuery", s.getSqlQuery());
        m.put("cronExpr", s.getCronExpr());
        m.put("chartType", s.getChartType());
        m.put("deliveryChannel", s.getDeliveryChannel());
        m.put("recipientsConfig", s.getRecipientsConfig());
        m.put("encryptAttachment", s.getEncryptAttachment());
        m.put("enabled", s.getEnabled());
        m.put("lastRunAt", s.getLastRunAt());
        m.put("lastRunStatus", s.getLastRunStatus());
        m.put("lastRunSummary", s.getLastRunSummary());
        m.put("createdBy", s.getCreatedBy());
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toNotebookView(SqlNotebookDoc d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.getId());
        m.put("tenantId", d.getTenantId());
        m.put("title", d.getTitle());
        m.put("description", d.getDescription());
        m.put("cellsJson", d.getCellsJson());
        m.put("cells", parseListOfMaps(d.getCellsJson()));
        m.put("sharedFlag", d.getSharedFlag());
        m.put("tags", d.getTags());
        m.put("createdBy", d.getCreatedBy());
        m.put("createdByName", d.getCreatedByName());
        m.put("createdAt", d.getCreatedAt());
        m.put("updatedAt", d.getUpdatedAt());
        return m;
    }

    private void recordAuditSafe(SysUser user, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, user != null ? user.getUsername() : "system", detail, 0L, status, null);
        } catch (Exception ignored) {
        }
    }

    private Date nowDate() {
        return Date.from(clock.instant());
    }

    private static void requireUser(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String currentTenant(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return normTenant(TenantContextHolder.getTenantId());
    }

    private static String normTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank() || "public".equalsIgnoreCase(tenantId)) ? "1" : tenantId.trim();
    }

    private static String requireSafeDbName(String rawDb, String label) {
        String safe = JdbcUrlSecurityValidator.validateDbName(rawDb);
        if (safe.isEmpty()) {
            throw new BusinessException("A0400", label + "名称不能为空");
        }
        return safe;
    }

    public static void validateSafeIdentifier(String ident, String label) {
        if (!isValidIdentifier(ident)) {
            throw new BusinessException("A0400", label + " [" + ident + "] 不合法：仅允许字母、数字、下划线与 $，长度 1~64");
        }
    }

    private static boolean isValidIdentifier(String ident) {
        return ident != null && SAFE_IDENTIFIER.matcher(ident.trim()).matches();
    }

    private static String normalizeTableFilter(Object raw) {
        if (raw == null) return "*";
        if (raw instanceof List<?> list) {
            List<String> items = new ArrayList<>();
            for (Object o : list) {
                String t = str(o);
                if (t.isEmpty() || "*".equals(t)) continue;
                validateSafeIdentifier(t, "过滤表名");
                items.add(t);
            }
            return items.isEmpty() ? "*" : String.join(",", items);
        }
        String s = str(raw);
        if (s.isEmpty() || "*".equals(s)) return "*";
        if (s.indexOf(';') >= 0) {
            throw new BusinessException("A0400", "过滤表名禁止包含分号等非法字符");
        }
        List<String> validated = new ArrayList<>();
        for (String tok : s.split(",")) {
            String t = tok.trim();
            if (t.isEmpty() || "*".equals(t)) continue;
            validateSafeIdentifier(t, "过滤表名");
            validated.add(t);
        }
        return validated.isEmpty() ? "*" : String.join(",", validated);
    }

    private static List<String> parseTableFilterList(String tableFilter) {
        if (tableFilter == null || tableFilter.isBlank() || "*".equals(tableFilter.trim())) {
            return Collections.emptyList();
        }
        if (tableFilter.indexOf(';') >= 0) {
            throw new BusinessException("A0400", "同步表名禁止包含分号等非法字符");
        }
        List<String> out = new ArrayList<>();
        for (String tok : tableFilter.split(",")) {
            String t = tok.trim();
            if (!t.isEmpty() && !"*".equals(t)) {
                validateSafeIdentifier(t, "同步表名");
                out.add(t);
                if (out.size() >= MAX_CDC_TABLES_PER_RUN) break;
            }
        }
        return out;
    }

    private static String normalizeCdcSyncMode(String mode) {
        String up = mode == null ? "" : mode.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "FULL", "FULL_ONLY" -> "FULL_ONLY";
            case "INCREMENTAL", "INCREMENTAL_ONLY" -> "INCREMENTAL_ONLY";
            case "FULL_AND_INCREMENTAL" -> "FULL_AND_INCREMENTAL";
            default -> "FULL_AND_INCREMENTAL";
        };
    }

    private static int normalizeSpeedMultiplier(Integer raw) {
        if (raw == null || raw <= 1) return 1;
        if (raw >= 5) return 5;
        return 2;
    }

    private static String normalizeChartType(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "BAR", "LINE", "PIE", "TABLE" -> up;
            default -> "TABLE";
        };
    }

    private static String normalizeDeliveryChannel(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "FEISHU", "DINGTALK", "WECOM", "WEBHOOK", "EMAIL" -> up;
            default -> "FEISHU";
        };
    }

    private String stringifyRecipientsConfig(Object raw) {
        if (raw == null) return "";
        if (raw instanceof String s) return s.trim();
        return toJson(raw);
    }

    private static List<String> extractUrls(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        List<String> urls = new ArrayList<>();
        Matcher m = URL_EXTRACT_PATTERN.matcher(raw);
        while (m.find()) {
            String u = m.group().trim();
            while (u.endsWith("\"") || u.endsWith("'") || u.endsWith(",") || u.endsWith("}")) {
                u = u.substring(0, u.length() - 1);
            }
            if (!u.isEmpty()) urls.add(u);
        }
        return urls;
    }

    private static List<String> extractEmails(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,12}").matcher(raw);
        while (m.find()) {
            out.add(m.group().trim());
        }
        return out;
    }

    private static String resolveWatermarkColumn(List<String> columns) {
        for (String cand : List.of("updated_at", "update_time", "gmt_modified", "modified_at")) {
            String found = findColumnIgnoreCase(columns, cand);
            if (found != null) return found;
        }
        return null;
    }

    private static long parseTimestampWatermark(String checkpoint) {
        try {
            return Long.parseLong(checkpoint.substring(3).trim());
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private static String findColumnIgnoreCase(List<String> cols, String target) {
        if (cols == null || target == null) return null;
        for (String c : cols) {
            if (c != null && c.equalsIgnoreCase(target)) return c;
        }
        return null;
    }

    private static Object getRowValueIgnoreCase(Map<String, Object> row, String col) {
        if (row.containsKey(col)) return row.get(col);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(col)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String stripTablePrefix(String lowerTable) {
        for (String p : List.of("t_", "tb_", "sys_", "biz_")) {
            if (lowerTable.startsWith(p) && lowerTable.length() > p.length() + 1) {
                return lowerTable.substring(p.length());
            }
        }
        return lowerTable;
    }

    private static Set<String> parseRoles(String rawRole) {
        Set<String> set = new HashSet<>();
        if (rawRole == null) return set;
        for (String tok : rawRole.split("[,\\[\\]\\s\"']+")) {
            if (!tok.isBlank()) set.add(tok.trim().toUpperCase(Locale.ROOT));
        }
        return set;
    }

    private static boolean isParamStartChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
    }

    private static boolean isParamPartChar(char c) {
        return isParamStartChar(c) || (c >= '0' && c <= '9');
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private List<Map<String, Object>> parseListOfMaps(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<Map<String, Object>> list = objectMapper.readValue(json, new TypeReference<>() {});
            return list != null ? list : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<>() {});
            return map != null ? map : Collections.emptyMap();
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private static List<String> extractStringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String s = str(item);
                if (!s.isEmpty()) out.add(s);
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String tok : s.split("[,;]+")) {
                if (!tok.isBlank()) out.add(tok.trim());
            }
        }
        return out;
    }

    @FunctionalInterface
    private interface MetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(MetaSupplier s) {
        try {
            String v = s.get();
            return v != null ? v : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static double averageMs(List<Long> values) {
        if (values == null || values.isEmpty()) return 0.0d;
        long sum = 0L;
        for (Long v : values) sum += v;
        return round2((double) sum / values.size());
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static Long parseLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ex) {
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
        } catch (NumberFormatException ex) {
            throw new BusinessException("A0400", "参数整数格式非法：" + s);
        }
    }

    private static Boolean parseBool(Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        if ("1".equals(s)) return Boolean.TRUE;
        if ("0".equals(s)) return Boolean.FALSE;
        return Boolean.parseBoolean(s);
    }
}
