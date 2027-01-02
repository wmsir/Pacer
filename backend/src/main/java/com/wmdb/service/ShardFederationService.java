package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLLimit;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLOrderingSpecification;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLAggregateExpr;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLIntegerExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.LogicalShardGroupMapper;
import com.wmdb.model.DataMaskingRule;
import com.wmdb.model.DbInstance;
import com.wmdb.model.LogicalShardGroup;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/**
 * 逻辑分库分表联邦广播查询与多阶段金丝雀波次变更发布服务（V17）
 * <ol>
 *   <li>逻辑分片组 CRUD（严格租户隔离 + {@link DbInstanceService} 实例 RBAC 校验）；</li>
 *   <li>并行分片广播只读查询：Druid AST 单条只读 SELECT 校验、安全词法重写逻辑表名、有界并行线程池拉取、
 *       {@code _shard_id} 来源打标、跨分片二次聚合（COUNT/SUM/MIN/MAX/加权 AVG/GROUP BY/ORDER BY/LIMIT）
 *       以及 {@link SqlMaskingResolver} 动态数据脱敏；</li>
 *   <li>分片金丝雀三波次 DDL/DML 灰度发布（Stage 1 金丝雀 1 分片 -> Stage 2 灰度比例分片 -> Stage 3 全量分片），
 *       支持前置/后置 {@code SqlQualityAssertion} 质量断言门禁自动熔断，以及 {@code PAUSE / RESUME / ABORT} 波次控制。</li>
 * </ol>
 */
@Slf4j
@Service
public class ShardFederationService {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    public static final Pattern SAFE_GROUP_CODE = Pattern.compile("^[A-Za-z0-9_.-]{1,64}$");
    public static final String SHARD_ID_COL = "_shard_id";
    private static final String AVG_SUM_PREFIX = "__pacer_avg_sum_";
    private static final String AVG_CNT_PREFIX = "__pacer_avg_cnt_";

    private static final int DEFAULT_TIMEOUT_SEC = 15;
    private static final int DEFAULT_MAX_ROWS_PER_SHARD = 500;
    private static final int HARD_MAX_ROWS_PER_SHARD = 5000;
    private static final int DEFAULT_MAX_TOTAL_ROWS = 1000;
    private static final int HARD_MAX_TOTAL_ROWS = 10000;
    private static final int MAX_SHARDS_PER_GROUP = 128;

    private final LogicalShardGroupMapper shardGroupMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final DataMaskingRuleService dataMaskingRuleService;
    private final MaskingEngine maskingEngine;
    private final SensitiveRowBudgetService sensitiveRowBudgetService;
    private final NextGenGovernanceService nextGenGovernanceService;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();

    /** 有界并行分片查询执行池 */
    private final ExecutorService shardQueryExecutor = new ThreadPoolExecutor(
            4, 8, 60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(256),
            r -> {
                Thread t = new Thread(r, "pacer-shard-federation");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    /** 活跃波次控制信号：groupId -> PAUSE / ABORT */
    private final ConcurrentHashMap<Long, String> rolloutControlSignals = new ConcurrentHashMap<>();

    public record ShardNodeSpec(
            String shardId,
            Long instanceId,
            String dbName,
            String physicalTablePattern,
            int weight) {
    }

    public record CanaryPolicySpec(
            int canaryShards,
            int grayPct,
            boolean pauseAfterCanary,
            boolean autoHaltOnError) {
    }

    @Autowired
    public ShardFederationService(
            LogicalShardGroupMapper shardGroupMapper,
            DbInstanceService dbInstanceService,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) DataMaskingRuleService dataMaskingRuleService,
            @Autowired(required = false) MaskingEngine maskingEngine,
            @Autowired(required = false) SensitiveRowBudgetService sensitiveRowBudgetService,
            @Autowired(required = false) NextGenGovernanceService nextGenGovernanceService,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.shardGroupMapper = shardGroupMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.dataMaskingRuleService = dataMaskingRuleService;
        this.maskingEngine = maskingEngine != null ? maskingEngine : new MaskingEngine();
        this.sensitiveRowBudgetService = sensitiveRowBudgetService;
        this.nextGenGovernanceService = nextGenGovernanceService;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    // =========================================================================
    // 1. 逻辑分片组 CRUD（租户隔离 + DbInstanceService RBAC 校验）
    // =========================================================================

    public List<Map<String, Object>> listShardGroups(SysUser user) {
        return listShardGroups(user, Boolean.TRUE);
    }

    public List<Map<String, Object>> listShardGroups(SysUser user, Boolean includeDisabled) {
        requireUser(user);
        QueryWrapper<LogicalShardGroup> qw = new QueryWrapper<LogicalShardGroup>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("updated_at")
                .orderByDesc("id")
                .last("LIMIT 200");
        if (Boolean.FALSE.equals(includeDisabled)) {
            qw.eq("enabled", 1);
        }
        List<LogicalShardGroup> list = shardGroupMapper.selectList(qw);
        if (list == null || list.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> out = new ArrayList<>(list.size());
        for (LogicalShardGroup group : list) {
            if (canUserAccessAllShards(user, group)) {
                out.add(toShardGroupView(group));
            }
        }
        return out;
    }

    public Map<String, Object> saveShardGroup(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "逻辑分片组配置参数不能为空");
        }
        String groupCode = str(req.get("groupCode"));
        String title = str(req.get("title"));
        String logicalTable = str(req.get("logicalTablePattern"));
        if (logicalTable.isEmpty()) {
            logicalTable = str(req.get("logicalTable"));
        }
        String shardKeyCol = str(req.get("shardKeyColumn"));
        String routingStrategy = normalizeRoutingStrategy(str(req.get("routingStrategy")));
        int enabled = req.get("enabled") == null || Boolean.TRUE.equals(parseBool(req.get("enabled"))) ? 1 : 0;

        if (groupCode.isEmpty() || !SAFE_GROUP_CODE.matcher(groupCode).matches()) {
            throw new BusinessException("A0400", "分片组编码 groupCode 仅允许字母、数字、下划线、点或连字符（1~64位）");
        }
        if (title.isEmpty()) {
            throw new BusinessException("A0400", "分片组名称 title 不能为空");
        }
        validateIdentifier(logicalTable, "逻辑表名 logicalTablePattern");
        if (!shardKeyCol.isEmpty()) {
            validateIdentifier(shardKeyCol, "分片键列名 shardKeyColumn");
        }

        List<ShardNodeSpec> shards = parseAndValidateTopology(user, req.get("shards") != null
                ? req.get("shards") : req.get("shardTopologyJson"));
        CanaryPolicySpec policy = parseCanaryPolicy(req.get("canaryPolicy") != null
                ? req.get("canaryPolicy") : req.get("canaryPolicyJson"));

        String tenantId = currentTenant(user);
        Long id = parseLong(req.get("id"));
        Date now = Date.from(clock.instant());

        QueryWrapper<LogicalShardGroup> dupCheck = new QueryWrapper<LogicalShardGroup>()
                .eq("tenant_id", tenantId)
                .eq("group_code", groupCode);
        if (id != null) {
            dupCheck.ne("id", id);
        }
        if (shardGroupMapper.selectCount(dupCheck) > 0) {
            throw new BusinessException("A0400", "当前租户下已存在相同编码的逻辑分片组：" + groupCode);
        }

        LogicalShardGroup entity;
        boolean isNew;
        if (id != null) {
            entity = requireShardGroup(user, id);
            isNew = false;
        } else {
            entity = new LogicalShardGroup();
            entity.setTenantId(tenantId);
            entity.setCreatedBy(user.getId());
            entity.setCreatedAt(now);
            entity.setLastRolloutStatus("IDLE");
            isNew = true;
        }

        entity.setGroupCode(groupCode);
        entity.setTitle(truncate(title, 160));
        entity.setLogicalTablePattern(logicalTable);
        entity.setShardKeyColumn(shardKeyCol.isEmpty() ? null : shardKeyCol);
        entity.setRoutingStrategy(routingStrategy);
        entity.setShardTopologyJson(toJson(shards));
        entity.setCanaryPolicyJson(toJson(policy));
        entity.setEnabled(enabled);
        entity.setUpdatedAt(now);

        if (isNew) {
            shardGroupMapper.insert(entity);
        } else {
            shardGroupMapper.updateById(entity);
        }
        return toShardGroupView(entity);
    }

    public Map<String, Object> deleteShardGroup(SysUser user, Long groupId) {
        requireUser(user);
        LogicalShardGroup entity = requireShardGroup(user, groupId);
        for (ShardNodeSpec shard : parseStoredShards(entity.getShardTopologyJson())) {
            dbInstanceService.requireInstanceAccess(shard.instanceId(), user);
        }
        shardGroupMapper.deleteById(entity.getId());
        rolloutControlSignals.remove(entity.getId());
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("deleted", true);
        res.put("id", entity.getId());
        res.put("groupCode", entity.getGroupCode());
        return res;
    }

    // =========================================================================
    // 2. 并行分片广播查询与跨分片二次聚合 + 动态脱敏
    // =========================================================================

    public Map<String, Object> executeBroadcastQuery(SysUser user, Long groupId, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "广播查询参数不能为空");
        }
        String sql = str(req.get("sql"));
        Integer maxPerShard = parseInt(req.get("maxRowsPerShard"));
        Integer maxTotal = parseInt(req.get("maxTotalRows"));
        return executeBroadcastQuery(user, groupId, sql, maxPerShard, maxTotal);
    }

    public Map<String, Object> executeBroadcastQuery(
            SysUser user,
            Long groupId,
            String sql,
            Integer maxRowsPerShard,
            Integer maxTotalRows) {
        requireUser(user);
        if (sql == null || sql.isBlank()) {
            throw new BusinessException("A0400", "请输入待执行的分片广播 SQL 语句");
        }
        LogicalShardGroup group = requireShardGroup(user, groupId);
        if (group.getEnabled() != null && group.getEnabled() == 0) {
            throw new BusinessException("A0403", "逻辑分片组 [" + group.getGroupCode() + "] 已停用，禁止执行广播查询");
        }
        List<ShardNodeSpec> shards = parseAndValidateTopology(user, group.getShardTopologyJson());
        int perShardCap = clamp(maxRowsPerShard != null ? maxRowsPerShard : DEFAULT_MAX_ROWS_PER_SHARD, 1, HARD_MAX_ROWS_PER_SHARD);
        int totalCap = clamp(maxTotalRows != null ? maxTotalRows : DEFAULT_MAX_TOTAL_ROWS, 1, HARD_MAX_TOTAL_ROWS);

        long startMs = clock.millis();
        String strippedSql = SqlQueryService.stripLeadingComments(sql.trim());

        // 取首个分片的目标引擎方言做 AST 严格校验，同时每个分片执行前按自身方言复验
        DbInstance primaryInst = dbInstanceService.requireInstanceAccess(shards.get(0).instanceId(), user);
        String primaryDbType = JdbcUrlSecurityValidator.validateDbType(primaryInst.getDbType());
        SqlQueryService.validateReadOnlySql(strippedSql, false, primaryDbType);

        BroadcastQueryPlan plan = analyzeBroadcastSelectAst(strippedSql, primaryDbType, perShardCap, totalCap);
        String logicalTable = validateIdentifier(group.getLogicalTablePattern(), "逻辑表名");

        // 预先在主线程完成全部实例 RBAC 校验与脱敏侧信道检查
        List<PreparedShardTask> tasks = new ArrayList<>(shards.size());
        for (ShardNodeSpec shard : shards) {
            DbInstance inst = dbInstanceService.requireInstanceAccess(shard.instanceId(), user);
            String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
            String shardDb = JdbcUrlSecurityValidator.validateDbName(shard.dbName());
            String physicalTable = validateIdentifier(shard.physicalTablePattern(), "物理分片表名");
            String shardSql = rewriteLogicalTableInSql(plan.pushdownSqlTemplate(), logicalTable, physicalTable);
            SqlQueryService.validateReadOnlySql(shardSql, false, dbType);

            List<DataMaskingRule> activeRules = dataMaskingRuleService != null
                    ? dataMaskingRuleService.listActiveRulesForInstance(inst.getId())
                    : Collections.emptyList();
            if (!activeRules.isEmpty()) {
                List<SqlMaskingResolver.SideChannelViolation> violations =
                        SqlMaskingResolver.detectSensitiveSideChannelViolations(shardSql, dbType, shardDb, activeRules);
                if (!violations.isEmpty()) {
                    SqlMaskingResolver.SideChannelViolation v = violations.get(0);
                    throw new BusinessException("A0403", "安全拦截：分片 [" + shard.shardId()
                            + "] 检测到敏感列 [" + v.column() + "] 侧信道猜解风险（" + v.reason() + "）");
                }
            }
            tasks.add(new PreparedShardTask(shard, inst, dbType, shardDb, physicalTable, shardSql, activeRules));
        }

        // 有界并行执行各分片查询
        List<CompletableFuture<ShardExecOutcome>> futures = new ArrayList<>(tasks.size());
        for (PreparedShardTask task : tasks) {
            futures.add(CompletableFuture.supplyAsync(
                    () -> runSingleShardQuery(task, plan.hasAggregation() ? HARD_MAX_ROWS_PER_SHARD : perShardCap),
                    shardQueryExecutor));
        }

        List<ShardExecOutcome> outcomes = new ArrayList<>(tasks.size());
        for (int i = 0; i < futures.size(); i++) {
            PreparedShardTask t = tasks.get(i);
            try {
                outcomes.add(futures.get(i).get(DEFAULT_TIMEOUT_SEC + 5L, TimeUnit.SECONDS));
            } catch (TimeoutException te) {
                futures.get(i).cancel(true);
                outcomes.add(ShardExecOutcome.failure(t.shard().shardId(), t.shardDb(), t.physicalTable(),
                        t.shardSql(), DEFAULT_TIMEOUT_SEC * 1000L, "分片查询超时"));
            } catch (Exception ex) {
                Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
                if (cause instanceof BusinessException be) {
                    throw be;
                }
                outcomes.add(ShardExecOutcome.failure(t.shard().shardId(), t.shardDb(), t.physicalTable(),
                        t.shardSql(), Math.max(1L, clock.millis() - startMs), SqlQueryService.sanitizeDbError(cause)));
            }
        }

        // 汇总分片状态、脱敏元数据与行预算
        List<Map<String, Object>> shardReports = new ArrayList<>(outcomes.size());
        Map<String, String> mergedMaskedCols = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> allAppliedMasks = new ArrayList<>();
        List<String> rawResultCols = new ArrayList<>();
        int succeededShards = 0;
        int failedShards = 0;
        long totalRawRowsFetched = 0L;

        for (ShardExecOutcome oc : outcomes) {
            Map<String, Object> sr = new LinkedHashMap<>();
            sr.put("shardId", oc.shardId());
            sr.put("dbName", oc.dbName());
            sr.put("physicalTable", oc.physicalTable());
            sr.put("rewrittenSql", oc.executedSql());
            sr.put("status", oc.success() ? "SUCCESS" : "ERROR");
            sr.put("rowCount", oc.rows().size());
            sr.put("durationMs", oc.durationMs());
            if (!oc.success()) {
                sr.put("error", oc.errorMessage());
                failedShards++;
            } else {
                succeededShards++;
                totalRawRowsFetched += oc.rows().size();
                if (rawResultCols.isEmpty() && !oc.columns().isEmpty()) {
                    rawResultCols.addAll(oc.columns());
                }
                mergedMaskedCols.putAll(oc.maskedColumns());
                allAppliedMasks.addAll(oc.appliedMasks());
            }
            shardReports.add(sr);
        }

        if (succeededShards == 0 && !outcomes.isEmpty()) {
            throw new BusinessException("B0500", "全部分片广播查询均执行失败：" + outcomes.get(0).errorMessage());
        }

        if (sensitiveRowBudgetService != null && totalRawRowsFetched > 0) {
            String level = SensitiveRowBudgetService.classifyFromResolvedMasks(allAppliedMasks);
            sensitiveRowBudgetService.checkAndConsume(user, level, totalRawRowsFetched,
                    primaryInst.getId(), shards.get(0).dbName());
        }

        List<String> finalColumns;
        List<Map<String, Object>> finalRows;
        if (plan.hasAggregation()) {
            AggregatedResult agg = mergeCrossShardAggregates(outcomes, rawResultCols, plan, totalCap);
            finalColumns = agg.columns();
            finalRows = agg.rows();
        } else {
            finalColumns = new ArrayList<>();
            finalColumns.add(SHARD_ID_COL);
            for (String col : rawResultCols) {
                if (!SHARD_ID_COL.equalsIgnoreCase(col)) {
                    finalColumns.add(col);
                }
            }
            List<Map<String, Object>> taggedRows = new ArrayList<>();
            for (ShardExecOutcome oc : outcomes) {
                if (!oc.success()) continue;
                for (Map<String, Object> r : oc.rows()) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    copy.put(SHARD_ID_COL, oc.shardId());
                    copy.putAll(r);
                    taggedRows.add(copy);
                }
            }
            if (!plan.orderBySpecs().isEmpty()) {
                sortRows(taggedRows, plan.orderBySpecs());
            }
            finalRows = sliceRows(taggedRows, plan.offset(), resolveEffectiveLimit(plan.limit(), totalCap));
        }

        Map<String, Map<String, Object>> numericSummary = computeCrossShardColumnStats(finalColumns, finalRows);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("groupId", group.getId());
        out.put("groupCode", group.getGroupCode());
        out.put("logicalTable", logicalTable);
        out.put("ShardCount", shards.size());
        out.put("shardCount", shards.size());
        out.put("succeededShards", succeededShards);
        out.put("failedShards", failedShards);
        out.put("postAggregated", plan.hasAggregation());
        out.put("columns", finalColumns);
        out.put("rows", finalRows);
        out.put("totalRows", finalRows.size());
        out.put("rawRowsFetched", totalRawRowsFetched);
        out.put("maskedColumns", mergedMaskedCols);
        out.put("crossShardSummary", numericSummary);
        out.put("shardResults", shardReports);
        out.put("durationMs", Math.max(1L, clock.millis() - startMs));
        return out;
    }

    // =========================================================================
    // 3. 分片金丝雀三波次灰度发布（Canary -> Gray -> Full）与断言熔断/控制
    // =========================================================================

    public Map<String, Object> executeShardWaveRollout(SysUser user, Long groupId, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "分片波次发布参数不能为空");
        }
        String ddlSql = str(req.get("ddlSql"));
        if (ddlSql.isEmpty()) {
            ddlSql = str(req.get("sql"));
        }
        Boolean dryRun = parseBool(req.get("dryRun"));
        List<Long> assertionIds = parseLongList(req.get("assertionIds"));
        return executeShardWaveRollout(user, groupId, ddlSql, dryRun, assertionIds);
    }

    public Map<String, Object> executeShardWaveRollout(
            SysUser user,
            Long groupId,
            String ddlSql,
            Boolean dryRun,
            List<Long> assertionIds) {
        requireUser(user);
        if (ddlSql == null || ddlSql.isBlank()) {
            throw new BusinessException("A0400", "分片波次变更 SQL 不能为空");
        }
        LogicalShardGroup group = requireShardGroup(user, groupId);
        List<ShardNodeSpec> shards = parseAndValidateTopology(user, group.getShardTopologyJson());
        CanaryPolicySpec policy = parseCanaryPolicy(group.getCanaryPolicyJson());
        String logicalTable = validateIdentifier(group.getLogicalTablePattern(), "逻辑表名");
        String cleanDdl = validateSingleChangeSql(ddlSql);
        boolean isDryRun = Boolean.TRUE.equals(dryRun);
        List<Long> safeAssertions = assertionIds != null ? assertionIds : Collections.emptyList();

        rolloutControlSignals.remove(group.getId());

        List<List<ShardNodeSpec>> waves = partitionShardsIntoThreeWaves(shards, policy);
        String[] stageCodes = {"STAGE_1_CANARY", "STAGE_2_GRAY", "STAGE_3_FULL"};
        String[] stageLabels = {"第一波：单分片金丝雀验证", "第二波：按比例灰度发布", "第三波：剩余全量分片铺开"};

        List<Map<String, Object>> waveRecords = new ArrayList<>(3);
        for (int w = 0; w < 3; w++) {
            Map<String, Object> wr = new LinkedHashMap<>();
            wr.put("waveIndex", w + 1);
            wr.put("stageCode", stageCodes[w]);
            wr.put("stageLabel", stageLabels[w]);
            wr.put("status", waves.get(w).isEmpty() ? "SKIPPED_EMPTY" : "PENDING");
            List<Map<String, Object>> shardItems = new ArrayList<>();
            for (ShardNodeSpec s : waves.get(w)) {
                Map<String, Object> si = new LinkedHashMap<>();
                si.put("shardId", s.shardId());
                si.put("instanceId", s.instanceId());
                si.put("dbName", s.dbName());
                si.put("physicalTablePattern", s.physicalTablePattern());
                si.put("rewrittenSql", rewriteLogicalTableInSql(cleanDdl, logicalTable, s.physicalTablePattern()));
                si.put("status", "PENDING");
                shardItems.add(si);
            }
            wr.put("shards", shardItems);
            waveRecords.add(wr);
        }

        Map<String, Object> rolloutState = new LinkedHashMap<>();
        rolloutState.put("rolloutId", "wave_" + group.getId() + "_" + clock.millis());
        rolloutState.put("groupId", group.getId());
        rolloutState.put("groupCode", group.getGroupCode());
        rolloutState.put("ddlSql", cleanDdl);
        rolloutState.put("dryRun", isDryRun);
        rolloutState.put("assertionIds", safeAssertions);
        rolloutState.put("policy", Map.of(
                "canaryShards", policy.canaryShards(),
                "grayPct", policy.grayPct(),
                "pauseAfterCanary", policy.pauseAfterCanary(),
                "autoHaltOnError", policy.autoHaltOnError()));
        rolloutState.put("startedAt", Date.from(clock.instant()).toInstant().toString());
        rolloutState.put("waves", waveRecords);

        // 前置质量断言门禁校验
        if (!safeAssertions.isEmpty() && nextGenGovernanceService != null) {
            Map<String, Object> preGate = evaluateAssertionGate(user, safeAssertions, "PRE_ROLLOUT");
            rolloutState.put("preAssertionGate", preGate);
            if (!Boolean.TRUE.equals(preGate.get("passed"))) {
                String finalStatus = "HALTED_PRECHECK_BLOCKER";
                rolloutState.put("status", finalStatus);
                rolloutState.put("haltReason", String.valueOf(preGate.get("summary")));
                persistRolloutState(group, finalStatus, rolloutState);
                return rolloutState;
            }
        }

        return runWavesFromIndex(user, group, rolloutState, 0, policy.pauseAfterCanary());
    }

    public Map<String, Object> controlShardRolloutWave(SysUser user, Long groupId, Map<String, Object> req) {
        String action = req != null ? str(req.get("action")) : "";
        return controlShardRolloutWave(user, groupId, action);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> controlShardRolloutWave(SysUser user, Long groupId, String action) {
        requireUser(user);
        LogicalShardGroup group = requireShardGroup(user, groupId);
        // 校验全部目标实例访问权限
        parseAndValidateTopology(user, group.getShardTopologyJson());

        String normAction = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("PAUSE", "RESUME", "ABORT").contains(normAction)) {
            throw new BusinessException("A0400", "不支持的波次控制指令 [" + action + "]，仅支持 PAUSE / RESUME / ABORT");
        }

        Map<String, Object> state = parseMap(group.getLastRolloutJson());
        if (state.isEmpty()) {
            throw new BusinessException("A0400", "当前逻辑分片组尚无正在执行或已暂停的波次发布记录");
        }
        String currentStatus = str(group.getLastRolloutStatus()).toUpperCase(Locale.ROOT);

        if ("PAUSE".equals(normAction)) {
            if ("COMPLETED".equals(currentStatus) || "ABORTED".equals(currentStatus) || currentStatus.startsWith("HALTED")) {
                throw new BusinessException("A0400", "当前波次处于终态 [" + currentStatus + "]，无法暂停");
            }
            rolloutControlSignals.put(group.getId(), "PAUSE");
            state.put("status", "PAUSED");
            state.put("lastControlAction", "PAUSE");
            state.put("controlledBy", user.getUsername());
            state.put("updatedAt", Date.from(clock.instant()).toInstant().toString());
            persistRolloutState(group, "PAUSED", state);
            return state;
        }

        if ("ABORT".equals(normAction)) {
            if ("COMPLETED".equals(currentStatus)) {
                throw new BusinessException("A0400", "分片波次发布已全部完成，无法中止");
            }
            rolloutControlSignals.put(group.getId(), "ABORT");
            if (state.get("waves") instanceof List<?> rawWaves) {
                for (Object wObj : rawWaves) {
                    if (wObj instanceof Map<?, ?> wm) {
                        Map<String, Object> wMap = (Map<String, Object>) wm;
                        if ("PENDING".equals(str(wMap.get("status")))) {
                            wMap.put("status", "ABORTED_BY_OPERATOR");
                        }
                    }
                }
            }
            state.put("status", "ABORTED");
            state.put("lastControlAction", "ABORT");
            state.put("controlledBy", user.getUsername());
            state.put("updatedAt", Date.from(clock.instant()).toInstant().toString());
            persistRolloutState(group, "ABORTED", state);
            return state;
        }

        // RESUME
        if (!"PAUSED".equals(currentStatus)) {
            throw new BusinessException("A0400", "仅处于 PAUSED 状态的分片波次支持 RESUME 恢复推进（当前状态：" + currentStatus + "）");
        }
        rolloutControlSignals.remove(group.getId());
        state.put("lastControlAction", "RESUME");
        state.put("resumedBy", user.getUsername());
        int nextWaveIdx = 0;
        if (state.get("nextWaveIndex") instanceof Number n) {
            nextWaveIdx = n.intValue();
        }
        return runWavesFromIndex(user, group, state, nextWaveIdx, false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> runWavesFromIndex(
            SysUser user,
            LogicalShardGroup group,
            Map<String, Object> rolloutState,
            int startWaveIdx,
            boolean pauseAfterStage1) {
        boolean isDryRun = Boolean.TRUE.equals(parseBool(rolloutState.get("dryRun")));
        List<Long> assertionIds = parseLongList(rolloutState.get("assertionIds"));
        List<Map<String, Object>> waves = (List<Map<String, Object>>) rolloutState.get("waves");

        for (int w = startWaveIdx; w < waves.size(); w++) {
            String signal = rolloutControlSignals.get(group.getId());
            if ("ABORT".equals(signal)) {
                for (int rem = w; rem < waves.size(); rem++) {
                    if ("PENDING".equals(str(waves.get(rem).get("status")))) {
                        waves.get(rem).put("status", "ABORTED_BY_OPERATOR");
                    }
                }
                rolloutState.put("status", "ABORTED");
                persistRolloutState(group, "ABORTED", rolloutState);
                return rolloutState;
            }
            if ("PAUSE".equals(signal)) {
                rolloutState.put("status", "PAUSED");
                rolloutState.put("nextWaveIndex", w);
                persistRolloutState(group, "PAUSED", rolloutState);
                return rolloutState;
            }

            Map<String, Object> wave = waves.get(w);
            if ("SKIPPED_EMPTY".equals(str(wave.get("status"))) || "SUCCEEDED".equals(str(wave.get("status")))) {
                continue;
            }

            List<Map<String, Object>> shardItems = (List<Map<String, Object>>) wave.get("shards");
            long waveStart = clock.millis();
            boolean waveFailed = false;
            String failReason = null;

            for (Map<String, Object> si : shardItems) {
                Long instId = parseLong(si.get("instanceId"));
                String dbName = str(si.get("dbName"));
                String rewrittenSql = str(si.get("rewrittenSql"));
                String shardId = str(si.get("shardId"));
                long sStart = clock.millis();

                try {
                    DbInstance inst = dbInstanceService.requireInstanceAccess(instId, user);
                    String dbType = JdbcUrlSecurityValidator.validateDbType(inst.getDbType());
                    if (isDryRun) {
                        si.put("status", "DRY_RUN_VALIDATED");
                        si.put("affectedRows", 0);
                    } else {
                        String jdbcUrl = dbName.isEmpty()
                                ? JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl())
                                : JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName);
                        String pwd = dbInstanceService.resolvePassword(inst);
                        try (Connection conn = targetDataSourceManager.getConnection(
                                inst, jdbcUrl, inst.getUsername(), pwd, DEFAULT_TIMEOUT_SEC);
                             Statement st = conn.createStatement()) {
                            st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                            int updated = st.executeUpdate(rewrittenSql);
                            si.put("status", "EXECUTED");
                            si.put("affectedRows", Math.max(0, updated));
                        }
                    }
                    si.put("durationMs", Math.max(1L, clock.millis() - sStart));
                } catch (Exception ex) {
                    waveFailed = true;
                    failReason = "分片 [" + shardId + "] 执行异常：" + SqlQueryService.sanitizeDbError(ex);
                    si.put("status", "FAILED");
                    si.put("error", failReason);
                    si.put("durationMs", Math.max(1L, clock.millis() - sStart));
                    break;
                }
            }

            wave.put("durationMs", Math.max(1L, clock.millis() - waveStart));

            if (waveFailed) {
                wave.put("status", "HALTED_ON_ERROR");
                for (int rem = w + 1; rem < waves.size(); rem++) {
                    if ("PENDING".equals(str(waves.get(rem).get("status")))) {
                        waves.get(rem).put("status", "SKIPPED_AFTER_HALT");
                    }
                }
                String haltStatus = "HALTED_STAGE_" + (w + 1);
                rolloutState.put("status", haltStatus);
                rolloutState.put("haltReason", failReason);
                rolloutState.put("finishedAt", Date.from(clock.instant()).toInstant().toString());
                persistRolloutState(group, haltStatus, rolloutState);
                return rolloutState;
            }

            // 后置 SQL 质量断言门禁（每个波次完成后立即核验业务不变量，触发 BLOCKER 即自动熔断后续波次）
            if (!isDryRun && !assertionIds.isEmpty() && nextGenGovernanceService != null) {
                Map<String, Object> postGate = evaluateAssertionGate(user, assertionIds, "POST_STAGE_" + (w + 1));
                wave.put("postAssertionGate", postGate);
                if (!Boolean.TRUE.equals(postGate.get("passed"))) {
                    wave.put("status", "HALTED_ON_ASSERTION");
                    for (int rem = w + 1; rem < waves.size(); rem++) {
                        if ("PENDING".equals(str(waves.get(rem).get("status")))) {
                            waves.get(rem).put("status", "SKIPPED_AFTER_HALT");
                        }
                    }
                    String haltStatus = "HALTED_ASSERTION_STAGE_" + (w + 1);
                    rolloutState.put("status", haltStatus);
                    rolloutState.put("haltReason", String.valueOf(postGate.get("summary")));
                    rolloutState.put("finishedAt", Date.from(clock.instant()).toInstant().toString());
                    persistRolloutState(group, haltStatus, rolloutState);
                    return rolloutState;
                }
            }

            wave.put("status", isDryRun ? "DRY_RUN_PASSED" : "SUCCEEDED");

            // 金丝雀首波完成后若策略要求人工确认，则自动置为 PAUSED 等待 RESUME
            if (w == 0 && pauseAfterStage1 && hasRemainingPendingWaves(waves, 1)) {
                rolloutState.put("status", "PAUSED");
                rolloutState.put("nextWaveIndex", 1);
                rolloutState.put("pauseReason", "金丝雀首波验证通过，等待人工确认推进灰度波次");
                persistRolloutState(group, "PAUSED", rolloutState);
                return rolloutState;
            }
        }

        String doneStatus = isDryRun ? "DRY_RUN_COMPLETED" : "COMPLETED";
        rolloutState.put("status", doneStatus);
        rolloutState.remove("nextWaveIndex");
        rolloutState.put("finishedAt", Date.from(clock.instant()).toInstant().toString());
        persistRolloutState(group, doneStatus, rolloutState);
        return rolloutState;
    }

    private Map<String, Object> evaluateAssertionGate(SysUser user, List<Long> assertionIds, String phase) {
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put("phase", phase);
        try {
            Map<String, Object> suiteRes = nextGenGovernanceService.runQualityAssertionSuite(
                    user, Map.of("assertionIds", assertionIds));
            boolean passed = Boolean.TRUE.equals(suiteRes.get("blockerPassed"))
                    && ((Number) suiteRes.getOrDefault("errorCount", 0)).intValue() == 0;
            gate.put("passed", passed);
            gate.put("blockerFailedCount", suiteRes.getOrDefault("blockerFailedCount", 0));
            gate.put("passedCount", suiteRes.getOrDefault("passedCount", 0));
            gate.put("totalAssertions", suiteRes.getOrDefault("totalAssertions", 0));
            gate.put("summary", suiteRes.getOrDefault("summary", ""));
            return gate;
        } catch (Exception ex) {
            gate.put("passed", false);
            gate.put("summary", phase + " 质量断言校验异常阻断：" + SqlQueryService.sanitizeDbError(ex));
            return gate;
        }
    }

    private static List<List<ShardNodeSpec>> partitionShardsIntoThreeWaves(
            List<ShardNodeSpec> shards, CanaryPolicySpec policy) {
        int total = shards.size();
        int s1End = Math.min(total, Math.max(1, policy.canaryShards()));
        int grayCumulative = Math.min(total, Math.max(s1End,
                (int) Math.ceil(total * (policy.grayPct() / 100.0d))));
        if (total >= 3 && grayCumulative <= s1End) {
            grayCumulative = s1End + 1;
        }
        if (total >= 3 && grayCumulative >= total) {
            grayCumulative = total - 1;
        } else if (total == 2 && grayCumulative <= s1End) {
            grayCumulative = 2;
        }
        List<ShardNodeSpec> stage1 = new ArrayList<>(shards.subList(0, s1End));
        List<ShardNodeSpec> stage2 = new ArrayList<>(shards.subList(s1End, grayCumulative));
        List<ShardNodeSpec> stage3 = new ArrayList<>(shards.subList(grayCumulative, total));
        return List.of(stage1, stage2, stage3);
    }

    private static boolean hasRemainingPendingWaves(List<Map<String, Object>> waves, int fromIdx) {
        for (int i = fromIdx; i < waves.size(); i++) {
            if ("PENDING".equals(str(waves.get(i).get("status")))) {
                return true;
            }
        }
        return false;
    }

    private void persistRolloutState(LogicalShardGroup group, String status, Map<String, Object> state) {
        group.setLastRolloutStatus(status);
        group.setLastRolloutJson(toJson(state));
        group.setUpdatedAt(Date.from(clock.instant()));
        shardGroupMapper.updateById(group);
    }

    // =========================================================================
    // 4. 词法级安全逻辑表名重写器 & 跨分片 AST 聚合计算内核
    // =========================================================================

    /**
     * 安全将 SQL 语句中的逻辑表标识符重写为物理分片表标识符：
     * 严格跳过单引号字符串字面量、行注释（{@code --} / {@code #}）与块注释（{@code /* ... * /}），
     * 支持无引号、反引号 {@code `tbl`} 及双引号 {@code "tbl"} 形式。
     */
    public static String rewriteLogicalTableInSql(String sql, String logicalTable, String physicalTable) {
        validateIdentifier(logicalTable, "逻辑表名");
        validateIdentifier(physicalTable, "物理分片表名");
        if (sql == null || sql.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(sql.length() + 32);
        int len = sql.length();
        int i = 0;
        while (i < len) {
            char c = sql.charAt(i);
            // 行注释 --
            if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                int start = i;
                i += 2;
                while (i < len && sql.charAt(i) != '\n') i++;
                out.append(sql, start, i);
                continue;
            }
            // 行注释 #
            if (c == '#') {
                int start = i;
                i++;
                while (i < len && sql.charAt(i) != '\n') i++;
                out.append(sql, start, i);
                continue;
            }
            // 块注释 /* ... */
            if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int start = i;
                i += 2;
                while (i + 1 < len && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) i++;
                i = Math.min(len, i + 2);
                out.append(sql, start, i);
                continue;
            }
            // 单引号字符串字面量（严禁替换字面量内部的同名文本！）
            if (c == '\'') {
                int start = i++;
                while (i < len) {
                    char ch = sql.charAt(i);
                    if (ch == '\\' && i + 1 < len) {
                        i += 2;
                        continue;
                    }
                    if (ch == '\'') {
                        if (i + 1 < len && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(sql, start, i);
                continue;
            }
            // 反引号或双引号包裹的标识符
            if (c == '`' || c == '"') {
                char q = c;
                int start = i + 1;
                int end = start;
                while (end < len && sql.charAt(end) != q) {
                    end++;
                }
                if (end < len) {
                    String ident = sql.substring(start, end);
                    if (ident.equalsIgnoreCase(logicalTable)) {
                        out.append(q).append(physicalTable).append(q);
                    } else {
                        out.append(sql, i, end + 1);
                    }
                    i = end + 1;
                    continue;
                }
            }
            // 普通无引号标识符词元
            if (isIdentStart(c)) {
                int start = i;
                int end = i + 1;
                while (end < len && isIdentPart(sql.charAt(end))) {
                    end++;
                }
                String token = sql.substring(start, end);
                if (token.equalsIgnoreCase(logicalTable)) {
                    out.append(physicalTable);
                } else {
                    out.append(token);
                }
                i = end;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static boolean isIdentStart(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_' || c == '$';
    }

    private static boolean isIdentPart(char c) {
        return isIdentStart(c) || (c >= '0' && c <= '9');
    }

    private enum AggKind {
        NONE, COUNT, SUM, MIN, MAX, AVG
    }

    private record ProjectedColPlan(
            int outputIndex,
            String aliasOrLabel,
            AggKind aggKind,
            int avgHelperId) {
    }

    private record OrderBySpec(String columnOrExpr, boolean desc, Integer oneBasedOrdinal) {
    }

    private record BroadcastQueryPlan(
            String pushdownSqlTemplate,
            boolean hasAggregation,
            List<ProjectedColPlan> projectedCols,
            List<String> groupByExprs,
            List<OrderBySpec> orderBySpecs,
            int offset,
            Integer limit) {
    }

    private record PreparedShardTask(
            ShardNodeSpec shard,
            DbInstance instance,
            String dbType,
            String shardDb,
            String physicalTable,
            String shardSql,
            List<DataMaskingRule> activeRules) {
    }

    private record ShardExecOutcome(
            String shardId,
            String dbName,
            String physicalTable,
            String executedSql,
            boolean success,
            List<String> columns,
            List<Map<String, Object>> rows,
            Map<String, String> maskedColumns,
            List<SqlMaskingResolver.ResolvedMask> appliedMasks,
            long durationMs,
            String errorMessage) {

        static ShardExecOutcome failure(String shardId, String db, String tbl, String sql, long ms, String err) {
            return new ShardExecOutcome(shardId, db, tbl, sql, false,
                    Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyMap(), Collections.emptyList(), ms, err);
        }
    }

    private record AggregatedResult(List<String> columns, List<Map<String, Object>> rows) {
    }

    private static BroadcastQueryPlan analyzeBroadcastSelectAst(
            String sql, String dbType, int perShardCap, int totalCap) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(sql, druidType);
        } catch (Exception ex) {
            throw new BusinessException("A0400", "分片广播 SQL 语法解析失败：" + ex.getMessage());
        }
        if (stmts == null || stmts.size() != 1 || !(stmts.get(0) instanceof SQLSelectStatement selectStmt)) {
            throw new BusinessException("A0403", "分片广播查询仅允许执行单条只读 SELECT 语句");
        }
        SQLSelect select = selectStmt.getSelect();
        if (select == null || !(select.getQuery() instanceof SQLSelectQueryBlock qb)) {
            // UNION 等复杂结构原样下推并按普通合并处理
            return new BroadcastQueryPlan(sql, false, Collections.emptyList(),
                    Collections.emptyList(), Collections.emptyList(), 0, null);
        }

        int offset = 0;
        Integer limit = null;
        SQLLimit sqlLimit = qb.getLimit();
        if (sqlLimit != null) {
            if (sqlLimit.getOffset() instanceof SQLIntegerExpr offInt) {
                offset = Math.max(0, offInt.getNumber().intValue());
            }
            if (sqlLimit.getRowCount() instanceof SQLIntegerExpr rowInt) {
                limit = Math.max(0, rowInt.getNumber().intValue());
            }
        }

        List<OrderBySpec> orderSpecs = new ArrayList<>();
        SQLOrderBy orderBy = qb.getOrderBy() != null ? qb.getOrderBy() : select.getOrderBy();
        if (orderBy != null && orderBy.getItems() != null) {
            for (SQLSelectOrderByItem item : orderBy.getItems()) {
                SQLExpr expr = item.getExpr();
                boolean desc = item.getType() == SQLOrderingSpecification.DESC;
                if (expr instanceof SQLIntegerExpr ordInt) {
                    orderSpecs.add(new OrderBySpec("", desc, ordInt.getNumber().intValue()));
                } else if (expr != null) {
                    orderSpecs.add(new OrderBySpec(unquoteSimpleExpr(expr), desc, null));
                }
            }
        }

        List<String> groupExprs = new ArrayList<>();
        SQLSelectGroupByClause groupBy = qb.getGroupBy();
        if (groupBy != null && groupBy.getItems() != null) {
            for (SQLExpr gExpr : groupBy.getItems()) {
                groupExprs.add(unquoteSimpleExpr(gExpr));
            }
        }

        boolean hasAggFunc = false;
        List<ProjectedColPlan> projPlans = new ArrayList<>();
        List<SQLSelectItem> extraAvgItems = new ArrayList<>();
        int avgSeq = 0;
        List<SQLSelectItem> selectList = qb.getSelectList();

        for (int idx = 0; idx < selectList.size(); idx++) {
            SQLSelectItem item = selectList.get(idx);
            SQLExpr expr = item.getExpr();
            String label = (item.getAlias() != null && !item.getAlias().isBlank())
                    ? unquoteIdent(item.getAlias())
                    : unquoteSimpleExpr(expr);

            AggKind kind = AggKind.NONE;
            int helperId = -1;
            if (expr instanceof SQLAggregateExpr aggExpr && aggExpr.getOver() == null) {
                String fn = aggExpr.getMethodName() != null
                        ? aggExpr.getMethodName().trim().toUpperCase(Locale.ROOT) : "";
                switch (fn) {
                    case "COUNT" -> { kind = AggKind.COUNT; hasAggFunc = true; }
                    case "SUM" -> { kind = AggKind.SUM; hasAggFunc = true; }
                    case "MIN" -> { kind = AggKind.MIN; hasAggFunc = true; }
                    case "MAX" -> { kind = AggKind.MAX; hasAggFunc = true; }
                    case "AVG" -> {
                        kind = AggKind.AVG;
                        hasAggFunc = true;
                        helperId = ++avgSeq;
                        SQLExpr arg = aggExpr.getArguments().isEmpty()
                                ? new SQLIntegerExpr(1) : aggExpr.getArguments().get(0).clone();
                        SQLAggregateExpr sumHelper = new SQLAggregateExpr("SUM");
                        if (aggExpr.getOption() != null) sumHelper.setOption(aggExpr.getOption());
                        sumHelper.addArgument(arg.clone());
                        extraAvgItems.add(new SQLSelectItem(sumHelper, AVG_SUM_PREFIX + helperId));

                        SQLAggregateExpr cntHelper = new SQLAggregateExpr("COUNT");
                        if (aggExpr.getOption() != null) cntHelper.setOption(aggExpr.getOption());
                        cntHelper.addArgument(arg.clone());
                        extraAvgItems.add(new SQLSelectItem(cntHelper, AVG_CNT_PREFIX + helperId));
                    }
                    default -> {
                    }
                }
            }
            projPlans.add(new ProjectedColPlan(idx, label, kind, helperId));
        }

        boolean needsPostAgg = hasAggFunc || !groupExprs.isEmpty();
        SQLSelectQueryBlock rewrittenQb = qb.clone();
        if (needsPostAgg) {
            for (SQLSelectItem helper : extraAvgItems) {
                rewrittenQb.getSelectList().add(helper);
            }
            // 二次聚合必须拉取分片全部分组桶后再全局排序裁剪，移除下推层的 OFFSET/早截断 LIMIT
            rewrittenQb.setLimit(null);
        } else if (rewrittenQb.getLimit() != null && offset > 0 && limit != null) {
            // 非聚合带 OFFSET 的全局分页：各分片需拉取前 (offset + limit) 行再全局归并切片
            SQLLimit pushedLimit = new SQLLimit();
            pushedLimit.setRowCount(new SQLIntegerExpr(Math.min(HARD_MAX_ROWS_PER_SHARD,
                    Math.min(perShardCap, Math.max(totalCap, offset + limit)))));
            rewrittenQb.setLimit(pushedLimit);
        }

        SQLSelect rewrittenSelect = select.clone();
        rewrittenSelect.setQuery(rewrittenQb);
        if (needsPostAgg) {
            rewrittenSelect.setOrderBy(null);
        }
        String pushdownSql = SQLUtils.toSQLString(rewrittenSelect, druidType).replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return new BroadcastQueryPlan(pushdownSql, needsPostAgg, projPlans, groupExprs, orderSpecs, offset, limit);
    }

    private ShardExecOutcome runSingleShardQuery(PreparedShardTask task, int maxRows) {
        long start = clock.millis();
        List<String> columns = new ArrayList<>();
        List<Map<String, Object>> rows = new ArrayList<>();
        Map<String, String> maskedCols = new LinkedHashMap<>();
        List<SqlMaskingResolver.ResolvedMask> appliedMasks = new ArrayList<>();

        try (Connection conn = openReadPreferredConnection(task.instance(), task.dbType(), task.shardDb(), DEFAULT_TIMEOUT_SEC)) {
            boolean roSet = false;
            try {
                conn.setReadOnly(true);
                roSet = true;
            } catch (Exception ignored) {
            }
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(DEFAULT_TIMEOUT_SEC);
                st.setMaxRows(maxRows);
                try (ResultSet rs = st.executeQuery(task.shardSql())) {
                    ResultSetMetaData md = rs.getMetaData();
                    int colCount = md.getColumnCount();
                    List<SqlMaskingResolver.ResultColumnMeta> metas = new ArrayList<>(colCount);
                    for (int i = 1; i <= colCount; i++) {
                        final int idx = i;
                        String label = safeMeta(() -> md.getColumnLabel(idx));
                        String colName = safeMeta(() -> md.getColumnName(idx));
                        String tblName = safeMeta(() -> md.getTableName(idx));
                        if (tblName.isEmpty()) tblName = task.physicalTable();
                        String schName = safeMeta(() -> {
                            String s = md.getSchemaName(idx);
                            return (s != null && !s.isEmpty()) ? s : md.getCatalogName(idx);
                        });
                        String disp = !label.isEmpty() ? label : (!colName.isEmpty() ? colName : ("col_" + i));
                        columns.add(disp);
                        metas.add(new SqlMaskingResolver.ResultColumnMeta(disp, colName, tblName, schName));
                    }

                    // 脱敏解析基于用户可见列投影（排除内部 __pacer_avg_* 辅助列干扰）
                    Map<Integer, SqlMaskingResolver.ResolvedMask> resolved = task.activeRules().isEmpty()
                            ? Collections.emptyMap()
                            : SqlMaskingResolver.resolveColumnMasks(
                            task.shardSql(), task.dbType(), task.shardDb(), task.activeRules(), metas);
                    if (!resolved.isEmpty()) {
                        appliedMasks.addAll(resolved.values());
                    }

                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= colCount; i++) {
                            String col = columns.get(i - 1);
                            Object rawVal = rs.getObject(i);
                            if (col.toLowerCase(Locale.ROOT).startsWith("__pacer_avg_")) {
                                row.put(col, rawVal);
                                continue;
                            }
                            SqlMaskingResolver.ResolvedMask mask = resolved.get(i - 1);
                            if (mask != null && rawVal != null) {
                                String rawStr = SqlQueryService.formatCellValue(rawVal, 4096).text();
                                String masked = mask.forceFullMask()
                                        ? maskingEngine.mask(rawStr, "FULL", null, null)
                                        : maskingEngine.mask(rawStr, mask.rule().getRuleType(),
                                        mask.rule().getCustomRegex(), mask.rule().getCustomReplacement());
                                row.put(col, masked);
                                maskedCols.put(col, mask.displayRuleName());
                            } else if (rawVal instanceof Number || rawVal instanceof Boolean || rawVal == null) {
                                row.put(col, rawVal);
                            } else {
                                row.put(col, SqlQueryService.formatCellValue(rawVal, 4096).text());
                            }
                        }
                        rows.add(row);
                    }
                }
            } finally {
                if (roSet) {
                    try { conn.setReadOnly(false); } catch (Exception ignored) {}
                }
            }
            return new ShardExecOutcome(task.shard().shardId(), task.shardDb(), task.physicalTable(),
                    task.shardSql(), true, columns, rows, maskedCols, appliedMasks,
                    Math.max(1L, clock.millis() - start), null);
        } catch (Exception ex) {
            return ShardExecOutcome.failure(task.shard().shardId(), task.shardDb(), task.physicalTable(),
                    task.shardSql(), Math.max(1L, clock.millis() - start), SqlQueryService.sanitizeDbError(ex));
        }
    }

    private static AggregatedResult mergeCrossShardAggregates(
            List<ShardExecOutcome> outcomes,
            List<String> rawCols,
            BroadcastQueryPlan plan,
            int totalCap) {
        List<ProjectedColPlan> proj = plan.projectedCols();
        List<String> visibleRawCols = new ArrayList<>();
        for (String c : rawCols) {
            if (!c.toLowerCase(Locale.ROOT).startsWith("__pacer_avg_")) {
                visibleRawCols.add(c);
            }
        }
        List<String> outCols = new ArrayList<>();
        outCols.add(SHARD_ID_COL);
        outCols.addAll(visibleRawCols);

        // 定位分组键列下标（非聚合投影列或匹配 GROUP BY 表达式的列）
        List<Integer> groupColIndices = new ArrayList<>();
        if (!plan.groupByExprs().isEmpty()) {
            for (int i = 0; i < proj.size() && i < visibleRawCols.size(); i++) {
                if (proj.get(i).aggKind() == AggKind.NONE) {
                    groupColIndices.add(i);
                }
            }
            if (groupColIndices.isEmpty()) {
                for (String gExpr : plan.groupByExprs()) {
                    for (int i = 0; i < visibleRawCols.size(); i++) {
                        if (visibleRawCols.get(i).equalsIgnoreCase(gExpr)
                                || (i < proj.size() && proj.get(i).aliasOrLabel().equalsIgnoreCase(gExpr))) {
                            groupColIndices.add(i);
                        }
                    }
                }
            }
        }

        Map<String, BucketAccumulator> buckets = new LinkedHashMap<>();
        for (ShardExecOutcome oc : outcomes) {
            if (!oc.success()) continue;
            for (Map<String, Object> row : oc.rows()) {
                List<Object> rowPositional = new ArrayList<>(visibleRawCols.size());
                for (String vc : visibleRawCols) {
                    rowPositional.add(getIgnoreCase(row, vc));
                }
                String bucketKey;
                if (plan.groupByExprs().isEmpty()) {
                    bucketKey = "__GLOBAL_AGG__";
                } else {
                    StringBuilder kb = new StringBuilder();
                    for (int gIdx : groupColIndices) {
                        Object gv = gIdx < rowPositional.size() ? rowPositional.get(gIdx) : null;
                        kb.append(gv == null ? "<NULL>" : String.valueOf(gv)).append('\u0001');
                    }
                    bucketKey = kb.toString();
                }
                BucketAccumulator acc = buckets.computeIfAbsent(bucketKey,
                        k -> new BucketAccumulator(visibleRawCols.size()));
                acc.shardIds.add(oc.shardId());
                acc.accumulate(proj, rowPositional, row);
            }
        }

        // 若无任何分片返回行且是无 GROUP BY 的全局 COUNT/SUM 查询（例如空表 SELECT COUNT(*)），兜底输出 1 行聚合结果
        if (buckets.isEmpty() && plan.groupByExprs().isEmpty() && !visibleRawCols.isEmpty()) {
            BucketAccumulator emptyAcc = new BucketAccumulator(visibleRawCols.size());
            buckets.put("__GLOBAL_AGG__", emptyAcc);
        }

        List<Map<String, Object>> mergedRows = new ArrayList<>(buckets.size());
        for (BucketAccumulator acc : buckets.values()) {
            Map<String, Object> outRow = new LinkedHashMap<>();
            outRow.put(SHARD_ID_COL, acc.shardIds.size() == 1
                    ? acc.shardIds.iterator().next()
                    : "MERGED(" + acc.shardIds.size() + ")");
            for (int i = 0; i < visibleRawCols.size(); i++) {
                String colName = visibleRawCols.get(i);
                AggKind kind = i < proj.size() ? proj.get(i).aggKind() : AggKind.NONE;
                outRow.put(colName, acc.finalizeValue(i, kind));
            }
            mergedRows.add(outRow);
        }

        if (!plan.orderBySpecs().isEmpty()) {
            // 注意：ORDER BY 序号（如 ORDER BY 2 DESC）基于原 SQL 投影列（不含前置 _shard_id 列）
            List<OrderBySpec> adjustedSpecs = new ArrayList<>(plan.orderBySpecs().size());
            for (OrderBySpec spec : plan.orderBySpecs()) {
                if (spec.oneBasedOrdinal() != null) {
                    int idx = spec.oneBasedOrdinal() - 1;
                    String col = (idx >= 0 && idx < visibleRawCols.size()) ? visibleRawCols.get(idx) : "";
                    adjustedSpecs.add(new OrderBySpec(col, spec.desc(), null));
                } else {
                    adjustedSpecs.add(spec);
                }
            }
            sortRows(mergedRows, adjustedSpecs);
        }

        List<Map<String, Object>> sliced = sliceRows(
                mergedRows, plan.offset(), resolveEffectiveLimit(plan.limit(), totalCap));
        return new AggregatedResult(outCols, sliced);
    }

    private static final class BucketAccumulator {
        final Set<String> shardIds = new LinkedHashSet<>();
        final Object[] firstSeen;
        final BigDecimal[] sums;
        final long[] counts;
        final boolean[] hasNumeric;
        final Object[] minVals;
        final Object[] maxVals;

        BucketAccumulator(int colCount) {
            this.firstSeen = new Object[colCount];
            this.sums = new BigDecimal[colCount];
            this.counts = new long[colCount];
            this.hasNumeric = new boolean[colCount];
            this.minVals = new Object[colCount];
            this.maxVals = new Object[colCount];
            Arrays.fill(this.sums, BigDecimal.ZERO);
        }

        void accumulate(List<ProjectedColPlan> proj, List<Object> posVals, Map<String, Object> fullRow) {
            for (int i = 0; i < posVals.size(); i++) {
                Object val = posVals.get(i);
                if (firstSeen[i] == null && val != null) {
                    firstSeen[i] = val;
                }
                AggKind kind = i < proj.size() ? proj.get(i).aggKind() : AggKind.NONE;
                switch (kind) {
                    case COUNT -> {
                        BigDecimal bd = toBigDecimalOrNull(val);
                        if (bd != null) {
                            sums[i] = sums[i].add(bd);
                            hasNumeric[i] = true;
                        }
                    }
                    case SUM -> {
                        BigDecimal bd = toBigDecimalOrNull(val);
                        if (bd != null) {
                            sums[i] = sums[i].add(bd);
                            hasNumeric[i] = true;
                        }
                    }
                    case AVG -> {
                        int helperId = proj.get(i).avgHelperId();
                        BigDecimal hSum = helperId > 0 ? toBigDecimalOrNull(getIgnoreCase(fullRow, AVG_SUM_PREFIX + helperId)) : null;
                        BigDecimal hCnt = helperId > 0 ? toBigDecimalOrNull(getIgnoreCase(fullRow, AVG_CNT_PREFIX + helperId)) : null;
                        if (hCnt != null && hCnt.longValue() > 0 && hSum != null) {
                            sums[i] = sums[i].add(hSum);
                            counts[i] += hCnt.longValue();
                            hasNumeric[i] = true;
                        } else {
                            BigDecimal bd = toBigDecimalOrNull(val);
                            if (bd != null) {
                                sums[i] = sums[i].add(bd);
                                counts[i] += 1L;
                                hasNumeric[i] = true;
                            }
                        }
                    }
                    case MIN -> {
                        if (val != null && (minVals[i] == null || compareValues(val, minVals[i]) < 0)) {
                            minVals[i] = val;
                        }
                    }
                    case MAX -> {
                        if (val != null && (maxVals[i] == null || compareValues(val, maxVals[i]) > 0)) {
                            maxVals[i] = val;
                        }
                    }
                    default -> {
                    }
                }
            }
        }

        Object finalizeValue(int idx, AggKind kind) {
            return switch (kind) {
                case COUNT -> sums[idx].longValue();
                case SUM -> hasNumeric[idx] ? stripTrailingDecimalZeros(sums[idx]) : null;
                case AVG -> (hasNumeric[idx] && counts[idx] > 0)
                        ? stripTrailingDecimalZeros(sums[idx].divide(BigDecimal.valueOf(counts[idx]), 4, RoundingMode.HALF_UP))
                        : null;
                case MIN -> minVals[idx];
                case MAX -> maxVals[idx];
                default -> firstSeen[idx];
            };
        }
    }

    private static Number stripTrailingDecimalZeros(BigDecimal bd) {
        BigDecimal stripped = bd.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException ex) {
                return stripped;
            }
        }
        return stripped.doubleValue();
    }

    private static void sortRows(List<Map<String, Object>> rows, List<OrderBySpec> specs) {
        if (rows.size() <= 1 || specs.isEmpty()) return;
        List<String> keys = new ArrayList<>(rows.get(0).keySet());
        rows.sort((a, b) -> {
            for (OrderBySpec s : specs) {
                String col = s.columnOrExpr();
                if (col.isEmpty() && s.oneBasedOrdinal() != null) {
                    // +1 偏移：首列为 _shard_id
                    int idx = s.oneBasedOrdinal();
                    if (idx >= 0 && idx < keys.size()) {
                        col = keys.get(idx);
                    }
                }
                Object va = resolveOrderValue(a, col);
                Object vb = resolveOrderValue(b, col);
                int cmp = compareNullableValues(va, vb);
                if (cmp != 0) {
                    return s.desc() ? -cmp : cmp;
                }
            }
            return 0;
        });
    }

    private static Object resolveOrderValue(Map<String, Object> row, String colExpr) {
        if (colExpr == null || colExpr.isEmpty()) return null;
        Object direct = getIgnoreCase(row, colExpr);
        if (direct != null || containsKeyIgnoreCase(row, colExpr)) return direct;
        int dot = colExpr.lastIndexOf('.');
        if (dot >= 0 && dot + 1 < colExpr.length()) {
            return getIgnoreCase(row, colExpr.substring(dot + 1));
        }
        return null;
    }

    private static int compareNullableValues(Object a, Object b) {
        if (a == b) return 0;
        if (a == null) return 1; // NULLS LAST
        if (b == null) return -1;
        return compareValues(a, b);
    }

    private static int compareValues(Object a, Object b) {
        BigDecimal na = toBigDecimalOrNull(a);
        BigDecimal nb = toBigDecimalOrNull(b);
        if (na != null && nb != null) {
            return na.compareTo(nb);
        }
        return String.valueOf(a).compareTo(String.valueOf(b));
    }

    private static BigDecimal toBigDecimalOrNull(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return BigDecimal.valueOf(((Number) v).longValue());
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            return (Double.isNaN(d) || Double.isInfinite(d)) ? null : BigDecimal.valueOf(d);
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty() || "NULL".equalsIgnoreCase(s)) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static List<Map<String, Object>> sliceRows(List<Map<String, Object>> rows, int offset, int limit) {
        if (rows.isEmpty() || offset >= rows.size() || limit <= 0) {
            return Collections.emptyList();
        }
        int from = Math.max(0, offset);
        int to = Math.min(rows.size(), from + limit);
        return new ArrayList<>(rows.subList(from, to));
    }

    private static int resolveEffectiveLimit(Integer sqlLimit, int maxTotalRows) {
        if (sqlLimit == null) return maxTotalRows;
        return Math.min(sqlLimit, maxTotalRows);
    }

    private static Map<String, Map<String, Object>> computeCrossShardColumnStats(
            List<String> columns, List<Map<String, Object>> rows) {
        Map<String, Map<String, Object>> stats = new LinkedHashMap<>();
        if (columns == null || rows == null || rows.isEmpty()) return stats;
        for (String col : columns) {
            if (SHARD_ID_COL.equalsIgnoreCase(col)) continue;
            long nonNull = 0L;
            long numCount = 0L;
            BigDecimal sum = BigDecimal.ZERO;
            BigDecimal min = null;
            BigDecimal max = null;
            for (Map<String, Object> r : rows) {
                Object v = r.get(col);
                if (v != null && !"NULL".equals(v)) {
                    nonNull++;
                    BigDecimal bd = toBigDecimalOrNull(v);
                    if (bd != null) {
                        numCount++;
                        sum = sum.add(bd);
                        if (min == null || bd.compareTo(min) < 0) min = bd;
                        if (max == null || bd.compareTo(max) > 0) max = bd;
                    }
                }
            }
            if (numCount > 0) {
                Map<String, Object> cs = new LinkedHashMap<>();
                cs.put("count", rows.size());
                cs.put("nonNull", nonNull);
                cs.put("sum", stripTrailingDecimalZeros(sum));
                cs.put("min", stripTrailingDecimalZeros(min));
                cs.put("max", stripTrailingDecimalZeros(max));
                cs.put("avg", stripTrailingDecimalZeros(sum.divide(BigDecimal.valueOf(numCount), 4, RoundingMode.HALF_UP)));
                stats.put(col, cs);
            }
        }
        return stats;
    }

    // =========================================================================
    // 5. 拓扑与灰度策略解析、权限与数据库辅助工具
    // =========================================================================

    private List<ShardNodeSpec> parseAndValidateTopology(SysUser user, Object rawTopology) {
        List<Map<String, Object>> list;
        if (rawTopology instanceof String jsonStr) {
            list = parseListOfMaps(jsonStr);
        } else if (rawTopology instanceof List<?> rawList) {
            list = new ArrayList<>();
            for (Object item : rawList) {
                if (item instanceof Map<?, ?> m) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                    list.add(copy);
                }
            }
        } else {
            list = Collections.emptyList();
        }

        if (list.isEmpty()) {
            throw new BusinessException("A0400", "分片拓扑至少需要配置 1 个物理分片节点");
        }
        if (list.size() > MAX_SHARDS_PER_GROUP) {
            throw new BusinessException("A0400", "单个逻辑分片组最多支持 " + MAX_SHARDS_PER_GROUP + " 个分片节点");
        }

        Set<String> seenIds = new HashSet<>();
        List<ShardNodeSpec> specs = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> m = list.get(i);
            String shardId = str(m.get("shardId"));
            if (shardId.isEmpty()) shardId = "shard_" + i;
            if (!SAFE_GROUP_CODE.matcher(shardId).matches()) {
                throw new BusinessException("A0400", "分片节点标识 shardId [" + shardId + "] 格式不合法");
            }
            if (!seenIds.add(shardId.toLowerCase(Locale.ROOT))) {
                throw new BusinessException("A0400", "分片节点标识 shardId 重复：" + shardId);
            }
            Long instId = parseLong(m.get("instanceId"));
            if (instId == null) {
                throw new BusinessException("A0400", "分片 [" + shardId + "] 必须指定目标数据库实例 instanceId");
            }
            DbInstance inst = dbInstanceService.requireInstanceAccess(instId, user);
            String dbName = str(m.get("dbName"));
            if (dbName.isEmpty() && inst.getDatabaseName() != null) {
                dbName = inst.getDatabaseName().trim();
            }
            String safeDb = JdbcUrlSecurityValidator.validateDbName(dbName);

            String physTbl = str(m.get("physicalTablePattern"));
            if (physTbl.isEmpty()) physTbl = str(m.get("physicalTable"));
            if (physTbl.isEmpty()) physTbl = str(m.get("tableName"));
            validateIdentifier(physTbl, "分片 [" + shardId + "] 的物理表名 physicalTablePattern");

            Integer weight = parseInt(m.get("weight"));
            specs.add(new ShardNodeSpec(shardId, instId, safeDb, physTbl, weight != null && weight > 0 ? weight : 1));
        }
        return specs;
    }

    private List<ShardNodeSpec> parseStoredShards(String json) {
        List<Map<String, Object>> maps = parseListOfMaps(json);
        List<ShardNodeSpec> out = new ArrayList<>(maps.size());
        for (int i = 0; i < maps.size(); i++) {
            Map<String, Object> m = maps.get(i);
            String sid = str(m.get("shardId")).isEmpty() ? ("shard_" + i) : str(m.get("shardId"));
            Long instId = parseLong(m.get("instanceId"));
            String db = str(m.get("dbName"));
            String tbl = str(m.get("physicalTablePattern"));
            if (tbl.isEmpty()) tbl = str(m.get("physicalTable"));
            Integer w = parseInt(m.get("weight"));
            if (instId != null && !tbl.isEmpty()) {
                out.add(new ShardNodeSpec(sid, instId, db, tbl, w != null ? w : 1));
            }
        }
        return out;
    }

    private CanaryPolicySpec parseCanaryPolicy(Object raw) {
        Map<String, Object> map;
        if (raw instanceof String jsonStr) {
            map = parseMap(jsonStr);
        } else if (raw instanceof Map<?, ?> m) {
            map = new LinkedHashMap<>();
            m.forEach((k, v) -> map.put(String.valueOf(k), v));
        } else {
            map = Collections.emptyMap();
        }
        Integer canary = parseInt(map.get("canaryShards"));
        Integer grayPct = parseInt(map.get("grayPct"));
        boolean pauseAfterCanary = Boolean.TRUE.equals(parseBool(map.get("pauseAfterCanary")));
        boolean autoHalt = map.get("autoHaltOnError") == null || Boolean.TRUE.equals(parseBool(map.get("autoHaltOnError")));
        return new CanaryPolicySpec(
                clamp(canary != null ? canary : 1, 1, 16),
                clamp(grayPct != null ? grayPct : 50, 10, 90),
                pauseAfterCanary,
                autoHalt);
    }

    private boolean canUserAccessAllShards(SysUser user, LogicalShardGroup group) {
        try {
            List<ShardNodeSpec> shards = parseStoredShards(group.getShardTopologyJson());
            for (ShardNodeSpec s : shards) {
                dbInstanceService.requireInstanceAccess(s.instanceId(), user);
            }
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    private LogicalShardGroup requireShardGroup(SysUser user, Long groupId) {
        if (groupId == null) {
            throw new BusinessException("A0400", "逻辑分片组 ID 不能为空");
        }
        LogicalShardGroup group = shardGroupMapper.selectById(groupId);
        if (group == null || !currentTenant(user).equals(normTenant(group.getTenantId()))) {
            throw new BusinessException("A0404", "目标逻辑分片组不存在或无权访问");
        }
        return group;
    }

    private static String validateSingleChangeSql(String rawSql) {
        String clean = SqlQueryService.stripLeadingComments(rawSql.trim());
        while (clean.endsWith(";")) {
            clean = clean.substring(0, clean.length() - 1).trim();
        }
        if (clean.isEmpty()) {
            throw new BusinessException("A0400", "变更 SQL 语句不能为空");
        }
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(clean, DbType.mysql);
        } catch (Exception ex) {
            try {
                stmts = SQLUtils.parseStatements(clean, DbType.postgresql);
            } catch (Exception ex2) {
                throw new BusinessException("A0400", "分片波次变更 SQL 语法解析失败：" + ex.getMessage());
            }
        }
        if (stmts == null || stmts.size() != 1) {
            throw new BusinessException("A0400", "分片波次发布每次仅允许下发单条原子 DDL 或 DML 语句");
        }
        if (stmts.get(0) instanceof SQLSelectStatement) {
            throw new BusinessException("A0400", "分片波次发布接口用于执行结构或数据变更，只读查询请使用分片广播查询接口");
        }
        String upper = clean.toUpperCase(Locale.ROOT);
        if (upper.startsWith("DROP DATABASE") || upper.startsWith("DROP SCHEMA")) {
            throw new BusinessException("A0403", "安全拦截：禁止通过分片波次发布执行删库语句");
        }
        return clean;
    }

    private Connection openReadPreferredConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String pwd = dbInstanceService.resolvePassword(inst);
        if (inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().isBlank()) {
            try {
                String roUrl = dbName.isEmpty()
                        ? JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getReadOnlyJdbcUrl().trim())
                        : JdbcUrlSecurityValidator.withDatabase(dbType, inst.getReadOnlyJdbcUrl().trim(), dbName);
                return targetDataSourceManager.getConnection(inst, roUrl, inst.getUsername(), pwd, timeoutSec);
            } catch (Exception ex) {
                log.debug("分片只读副本连接降级回退主库: {}", ex.getMessage());
            }
        }
        String url = dbName.isEmpty()
                ? JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl())
                : JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private Map<String, Object> toShardGroupView(LogicalShardGroup g) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", g.getId());
        m.put("tenantId", g.getTenantId());
        m.put("groupCode", g.getGroupCode());
        m.put("title", g.getTitle());
        m.put("logicalTablePattern", g.getLogicalTablePattern());
        m.put("shardKeyColumn", g.getShardKeyColumn());
        m.put("routingStrategy", g.getRoutingStrategy());
        m.put("shardTopologyJson", g.getShardTopologyJson());
        m.put("shards", parseListOfMaps(g.getShardTopologyJson()));
        m.put("canaryPolicyJson", g.getCanaryPolicyJson());
        m.put("canaryPolicy", parseMap(g.getCanaryPolicyJson()));
        m.put("enabled", g.getEnabled());
        m.put("lastRolloutStatus", g.getLastRolloutStatus());
        m.put("lastRolloutJson", g.getLastRolloutJson());
        m.put("lastRollout", parseMap(g.getLastRolloutJson()));
        m.put("createdBy", g.getCreatedBy());
        m.put("createdAt", g.getCreatedAt());
        m.put("updatedAt", g.getUpdatedAt());
        return m;
    }

    private static String normalizeRoutingStrategy(String raw) {
        String up = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "HASH_MOD", "RANGE", "TENANT_LIST", "BROADCAST" -> up;
            default -> "HASH_MOD";
        };
    }

    public static String validateIdentifier(String ident, String label) {
        String s = ident == null ? "" : ident.trim();
        if (!SAFE_IDENTIFIER.matcher(s).matches()) {
            throw new BusinessException("A0400", "非法" + label + "标识符 [" + ident + "]：仅允许字母、数字、下划线与 $，长度 1~64");
        }
        return s;
    }

    private static String unquoteSimpleExpr(SQLExpr expr) {
        if (expr == null) return "";
        if (expr instanceof SQLIdentifierExpr id) return unquoteIdent(id.getName());
        if (expr instanceof SQLPropertyExpr prop) return unquoteIdent(prop.getName());
        return unquoteIdent(expr.toString());
    }

    private static String unquoteIdent(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("`") && t.endsWith("`")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static Object getIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static boolean containsKeyIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) return false;
        if (map.containsKey(key)) return true;
        for (String k : map.keySet()) {
            if (k != null && k.equalsIgnoreCase(key)) return true;
        }
        return false;
    }

    @FunctionalInterface
    private interface SqlMetaSupplier {
        String get() throws Exception;
    }

    private static String safeMeta(SqlMetaSupplier s) {
        try {
            String v = s.get();
            return v != null ? v.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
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

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private List<Map<String, Object>> parseListOfMaps(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            List<Map<String, Object>> list = objectMapper.readValue(json, new TypeReference<>() {});
            return list != null ? list : Collections.emptyList();
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<>() {});
            return map != null ? new LinkedHashMap<>(map) : new LinkedHashMap<>();
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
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
            throw new BusinessException("A0400", "数值参数格式非法：" + s);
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
            throw new BusinessException("A0400", "整数参数格式非法：" + s);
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

    private static List<Long> parseLongList(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return Collections.emptyList();
        List<Long> out = new ArrayList<>();
        for (Object item : list) {
            Long v = parseLong(item);
            if (v != null) out.add(v);
        }
        return out;
    }
}
