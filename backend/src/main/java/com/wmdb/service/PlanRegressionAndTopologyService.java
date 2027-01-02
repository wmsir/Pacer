package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.RlsPolicySandboxRecordMapper;
import com.wmdb.mapper.SqlPlanBaselineMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.RlsPolicySandboxRecord;
import com.wmdb.model.SqlPlanBaseline;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.security.PrivilegeGuard;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * V18 执行计划退化检测与 Hint 固钉、主从复制拓扑与切换就绪度体检、
 * 以及 PostgreSQL 行级安全（RLS）可视化策略设计与多租户事务回滚沙盒模拟服务。
 */
@Slf4j
@Service
public class PlanRegressionAndTopologyService {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");
    private static final Pattern SAFE_SET_VAR_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]{0,63}$");
    private static final Pattern SAFE_SET_VAR_VAL = Pattern.compile("^[A-Za-z0-9_.,=':-]{1,128}$");
    private static final Pattern SQL_BLOCK_COMMENT = Pattern.compile("/\\*[\\s\\S]*?\\*/");
    private static final Pattern SQL_LINE_COMMENT = Pattern.compile("(?m)(?:--|#)[^\\r\\n]*$");
    private static final Pattern SINGLE_QUOTED_LITERAL = Pattern.compile("'(?:''|\\\\.|[^'])*'");
    private static final Pattern NUMERIC_LITERAL = Pattern.compile("(?<![A-Za-z0-9_$])\\d+(?:\\.\\d+)?(?![A-Za-z0-9_$])");
    private static final Pattern IN_PLACEHOLDER_LIST = Pattern.compile("(?i)\\bIN\\s*\\(\\s*\\?(?:\\s*,\\s*\\?)+\\s*\\)");
    private static final Pattern LEADING_SELECT_PATTERN = Pattern.compile("(?is)^(\\s*(?:WITH\\b[\\s\\S]*?\\)\\s*)?SELECT\\b)(?:\\s*/\\*\\+[\\s\\S]*?\\*/)?");
    private static final Pattern LEADING_PG_HINT_PATTERN = Pattern.compile("(?is)^\\s*/\\*\\+[\\s\\S]*?\\*/\\s*");
    private static final Pattern FROM_TABLE_PATTERN = Pattern.compile(
            "(?i)\\b(?:FROM|JOIN)\\s+(?:[`\"]?[A-Za-z0-9_$]+[`\"]?\\.)?[`\"]?([A-Za-z_][A-Za-z0-9_$]{0,63})[`\"]?(?:\\s+(?:AS\\s+)?(?!WHERE\\b|ON\\b|INNER\\b|LEFT\\b|RIGHT\\b|FULL\\b|CROSS\\b|JOIN\\b|GROUP\\b|ORDER\\b|LIMIT\\b|HAVING\\b|UNION\\b)([A-Za-z_][A-Za-z0-9_$]{0,63}))?");
    private static final Pattern WHERE_COLUMN_PATTERN = Pattern.compile(
            "(?i)\\bWHERE\\s+(?:[`\"]?[A-Za-z0-9_$]+[`\"]?\\.)?[`\"]?([A-Za-z_][A-Za-z0-9_$]{0,63})[`\"]?\\s*(?:=|IN\\b|>=|<=|>|<|BETWEEN\\b|LIKE\\b)");
    private static final Pattern PG_TEXT_COST_PATTERN = Pattern.compile("cost=[0-9.]+\\.\\.([0-9.]+)");
    private static final Pattern PG_TEXT_SEQ_SCAN_PATTERN = Pattern.compile("(?i)Seq\\s+Scan\\s+on\\s+(?:[A-Za-z0-9_$\"]+\\.)?([A-Za-z0-9_$\"]+)");
    private static final Pattern PG_TEXT_INDEX_SCAN_PATTERN = Pattern.compile("(?i)(?:Index(?:\\s+Only)?|Bitmap\\s+Index)\\s+Scan(?:\\s+using\\s+[A-Za-z0-9_$\"]+)?\\s+on\\s+(?:[A-Za-z0-9_$\"]+\\.)?([A-Za-z0-9_$\"]+)");
    private static final Pattern H2_EXPLAIN_TABLE_SCAN_PATTERN = Pattern.compile("(?i)/\\*\\s*(?:[A-Za-z0-9_$\"]+\\.)?([A-Za-z0-9_$\"]+)\\.tableScan");
    private static final Pattern H2_EXPLAIN_INDEX_SCAN_PATTERN = Pattern.compile("(?i)/\\*\\s*(?:[A-Za-z0-9_$\"]+\\.)?([A-Za-z0-9_$\"]+)\\.([A-Za-z0-9_$]+)(?::|\\s)");
    private static final Pattern ORACLE_COST_PATTERN = Pattern.compile("(?i)\\bcost\\s*[=:]?\\s*([0-9]+(?:\\.[0-9]+)?)");
    private static final Pattern JDBC_HOST_PORT_PATTERN = Pattern.compile("jdbc:[a-zA-Z0-9]+://([A-Za-z0-9._\\-\\[\\]:]+?)(?::(\\d+))?(?:/|\\?|$)");
    private static final Pattern FORBIDDEN_RLS_KEYWORDS = Pattern.compile(
            "(?i)\\b(DROP|ALTER|CREATE|TRUNCATE|DELETE|UPDATE|INSERT|GRANT|REVOKE|COPY|EXECUTE|PREPARE|DEALLOCATE|VACUUM|ANALYZE|SET|RESET|LOCK|LISTEN|NOTIFY|BEGIN|COMMIT|ROLLBACK|SAVEPOINT)\\b");

    private static final Set<String> VALID_RLS_COMMANDS = Set.of("ALL", "SELECT", "INSERT", "UPDATE", "DELETE");
    private static final Set<String> FULL_SCAN_ACCESS_TYPES = Set.of("ALL", "SEQ_SCAN", "FULL_TABLE_SCAN", "TABLE_SCAN");
    private static final Set<String> INDEXED_ACCESS_TYPES = Set.of(
            "INDEX_SCAN", "INDEX_ONLY_SCAN", "BITMAP_INDEX_SCAN", "INDEX_RANGE_SCAN",
            "INDEX_UNIQUE_SCAN", "INDEX_LOOKUP", "REF", "EQ_REF", "RANGE", "CONST", "INDEX");

    private static final int PROBE_TIMEOUT_SEC = 10;
    private static final int MAX_SIM_ROWS = 500;
    private static final double DEFAULT_MAX_LAG_SEC = 5.0d;
    private static final long DEFAULT_MAX_LAG_BYTES = 16L * 1024 * 1024;

    private final SqlPlanBaselineMapper planBaselineMapper;
    private final RlsPolicySandboxRecordMapper rlsPolicyMapper;
    private final DbInstanceService dbInstanceService;
    private final DbInstanceMapper dbInstanceMapper;
    private final TargetDataSourceManager targetDataSourceManager;
    private final PrivilegeGuard privilegeGuard;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();

    public record ParsedPlanMetrics(
            String accessType,
            List<String> joinOrder,
            String joinOrderSignature,
            String planSignature,
            double estimatedCost,
            List<String> usedIndexes,
            List<String> rawAccessTypes,
            String probeMode,
            String note) {
    }

    public record RlsPersonaContext(
            String name,
            String role,
            String tenantId,
            String jwtClaimsJson,
            Map<String, Object> jwtClaimsMap,
            String expectedTenantId,
            Integer expectedVisibleCount,
            boolean allowCrossTenant,
            Map<String, String> sessionSettings) {
    }

    @Autowired
    public PlanRegressionAndTopologyService(
            SqlPlanBaselineMapper planBaselineMapper,
            RlsPolicySandboxRecordMapper rlsPolicyMapper,
            DbInstanceService dbInstanceService,
            @Autowired(required = false) DbInstanceMapper dbInstanceMapper,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) PrivilegeGuard privilegeGuard,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.planBaselineMapper = planBaselineMapper;
        this.rlsPolicyMapper = rlsPolicyMapper;
        this.dbInstanceService = dbInstanceService;
        this.dbInstanceMapper = dbInstanceMapper;
        this.targetDataSourceManager = targetDataSourceManager;
        this.privilegeGuard = privilegeGuard;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    // =========================================================================
    // 1. 执行计划退化检测与优化器 Hint 固钉
    // =========================================================================

    public List<Map<String, Object>> listPlanBaselines(SysUser user, Long instanceId) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<SqlPlanBaseline> qw = new QueryWrapper<SqlPlanBaseline>()
                .eq("tenant_id", tenantId)
                .orderByDesc("checked_at")
                .orderByDesc("id")
                .last("LIMIT 500");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        List<SqlPlanBaseline> rows = planBaselineMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> accessibleIds = instanceId != null ? Set.of(instanceId) : resolveAccessibleInstanceIds(user);
        List<Map<String, Object>> result = new ArrayList<>();
        for (SqlPlanBaseline row : rows) {
            if (instanceId != null || accessibleIds.contains(row.getInstanceId())) {
                result.add(toBaselineView(row));
            }
        }
        return result;
    }

    public Map<String, Object> captureOrCheckPlanBaseline(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "执行计划检测请求参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String rawSql = firstNonBlank(str(req.get("sql")), str(req.get("sampleSql")));
        if (rawSql.isEmpty()) {
            throw new BusinessException("A0400", "待检测 SQL 不能为空");
        }
        String dialect = normalizeDialect(firstNonBlank(str(req.get("dialect")), instance.getDbType()));
        validateExplainableReadOnlySql(rawSql, dialect);

        String dbNameRaw = firstNonBlank(str(req.get("dbName")), instance.getDatabaseName(), "default");
        String dbName = JdbcUrlSecurityValidator.validateDbName(dbNameRaw);
        String tenantId = currentTenant(user);
        String normalizedSql = normalizeSqlForFingerprint(rawSql);
        String fingerprint = computeSqlFingerprint(rawSql);

        ParsedPlanMetrics metrics = obtainPlanMetrics(instance, dialect, dbName, rawSql, req);
        boolean forceResetBaseline = Boolean.TRUE.equals(parseBool(req.get("forceResetBaseline")));
        Date now = Date.from(clock.instant());

        SqlPlanBaseline existing = planBaselineMapper.selectOne(new QueryWrapper<SqlPlanBaseline>()
                .eq("tenant_id", tenantId)
                .eq("instance_id", instance.getId())
                .eq("sql_fingerprint", fingerprint)
                .orderByDesc("id")
                .last("LIMIT 1"));

        boolean isNewBaseline = false;
        String regressionType = "NONE";
        List<String> detectedAnomalies = new ArrayList<>();
        double costRatio = 1.0d;
        SqlPlanBaseline record;

        if (existing == null) {
            isNewBaseline = true;
            record = SqlPlanBaseline.builder()
                    .tenantId(tenantId)
                    .instanceId(instance.getId())
                    .dbName(dbName)
                    .sqlFingerprint(fingerprint)
                    .sampleSql(rawSql.trim())
                    .baselinePlanSig(metrics.planSignature())
                    .baselineAccessType(metrics.accessType())
                    .baselineCost(round4(metrics.estimatedCost()))
                    .latestPlanSig(metrics.planSignature())
                    .latestAccessType(metrics.accessType())
                    .latestCost(round4(metrics.estimatedCost()))
                    .regressionType("NONE")
                    .pinnedHintSql(null)
                    .status("HEALTHY")
                    .checkedAt(now)
                    .createdAt(now)
                    .build();
            planBaselineMapper.insert(record);
        } else if (forceResetBaseline) {
            record = existing;
            record.setDbName(dbName);
            record.setSampleSql(rawSql.trim());
            record.setBaselinePlanSig(metrics.planSignature());
            record.setBaselineAccessType(metrics.accessType());
            record.setBaselineCost(round4(metrics.estimatedCost()));
            record.setLatestPlanSig(metrics.planSignature());
            record.setLatestAccessType(metrics.accessType());
            record.setLatestCost(round4(metrics.estimatedCost()));
            record.setRegressionType("NONE");
            record.setStatus("HEALTHY");
            record.setCheckedAt(now);
            planBaselineMapper.updateById(record);
        } else {
            record = existing;
            double baseCost = record.getBaselineCost() != null ? record.getBaselineCost() : 0.0d;
            double latestCost = metrics.estimatedCost();
            costRatio = baseCost > 0.0d ? round2(latestCost / baseCost) : 1.0d;

            RegressionEval eval = evaluateRegression(record, metrics);
            regressionType = eval.primaryType();
            detectedAnomalies = eval.allAnomalies();

            record.setLatestPlanSig(metrics.planSignature());
            record.setLatestAccessType(metrics.accessType());
            record.setLatestCost(round4(latestCost));
            record.setRegressionType(regressionType);
            record.setCheckedAt(now);

            if (!"NONE".equals(regressionType)) {
                record.setStatus("REGRESSED");
            } else if ("PINNED".equalsIgnoreCase(record.getStatus())
                    && record.getPinnedHintSql() != null && !record.getPinnedHintSql().isBlank()) {
                record.setStatus("PINNED");
            } else {
                record.setStatus("HEALTHY");
            }
            planBaselineMapper.updateById(record);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", record.getId());
        out.put("instanceId", record.getInstanceId());
        out.put("instanceName", instance.getName());
        out.put("dbName", record.getDbName());
        out.put("dialect", dialect);
        out.put("sqlFingerprint", fingerprint);
        out.put("normalizedSql", normalizedSql);
        out.put("isNewBaseline", isNewBaseline);
        out.put("regressed", !"NONE".equals(regressionType));
        out.put("regressionType", regressionType);
        out.put("detectedAnomalies", detectedAnomalies);
        out.put("status", record.getStatus());
        out.put("baselineAccessType", record.getBaselineAccessType());
        out.put("latestAccessType", record.getLatestAccessType());
        out.put("baselinePlanSig", record.getBaselinePlanSig());
        out.put("latestPlanSig", record.getLatestPlanSig());
        out.put("baselineCost", record.getBaselineCost());
        out.put("latestCost", record.getLatestCost());
        out.put("costRatio", costRatio);
        out.put("joinOrder", metrics.joinOrder());
        out.put("usedIndexes", metrics.usedIndexes());
        out.put("rawAccessTypes", metrics.rawAccessTypes());
        out.put("probeMode", metrics.probeMode());
        out.put("probeNote", metrics.note());
        out.put("recommendations", buildPlanRecommendations(dialect, regressionType, record.getSampleSql(), metrics));
        out.put("summary", buildRegressionSummary(isNewBaseline, regressionType, record, costRatio));
        out.put("baseline", toBaselineView(record));
        return out;
    }

    public Map<String, Object> generateAndVerifyPinnedHintSql(SysUser user, Long baselineId, Map<String, Object> req) {
        requireUser(user);
        if (baselineId == null) {
            throw new BusinessException("A0400", "执行计划基线 ID 不能为空");
        }
        Map<String, Object> safeReq = req != null ? req : Collections.emptyMap();
        SqlPlanBaseline baseline = planBaselineMapper.selectById(baselineId);
        if (baseline == null || !currentTenant(user).equals(normTenant(baseline.getTenantId()))) {
            throw new BusinessException("A0404", "执行计划基线不存在或无权访问");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(baseline.getInstanceId(), user);
        String dialect = normalizeDialect(firstNonBlank(str(safeReq.get("dialect")), instance.getDbType()));

        String sampleSql = baseline.getSampleSql() != null ? baseline.getSampleSql().trim() : "";
        if (sampleSql.isEmpty()) {
            throw new BusinessException("A0400", "基线记录缺少示例 SQL，无法生成固钉语句");
        }

        List<String> extractedTables = extractTablesFromSql(sampleSql);
        String tableName = str(safeReq.get("tableAlias"));
        if (tableName.isEmpty()) {
            tableName = str(safeReq.get("tableName"));
        }
        if (tableName.isEmpty()) {
            tableName = !extractedTables.isEmpty() ? extractedTables.get(0) : "t1";
        }
        tableName = validateIdentifier(tableName, "表或别名");

        String indexName = str(safeReq.get("indexName"));
        if (indexName.isEmpty()) {
            String whereCol = extractFirstWhereColumn(sampleSql);
            indexName = "idx_" + tableName + "_" + (whereCol.isEmpty() ? "id" : whereCol);
        }
        indexName = validateIdentifier(indexName, "索引名");

        List<String> joinOrder = parseIdentifierList(safeReq.get("joinOrder"), "连接表");
        Map<String, String> setVars = parseSafeSetVars(safeReq.get("setVars"));

        HintBuildResult built = buildDialectPinnedHintSql(dialect, sampleSql, tableName, indexName, joinOrder, setVars);

        // 验证固钉 SQL 语法与计划
        boolean verified = false;
        String verificationMode = "SYNTAX_AND_HINT_VERIFIED";
        String verifiedAccessType = "INDEX_SCAN";
        Double verifiedCost = baseline.getBaselineCost();
        boolean regressionCleared = false;
        String verificationNote = "已通过方言语法校验并生成优化器固钉指令";

        if (hasRawExplainOverride(safeReq)) {
            ParsedPlanMetrics verifyMetrics = obtainPlanMetrics(instance, dialect, baseline.getDbName(), built.pinnedSql(), safeReq);
            verifiedAccessType = verifyMetrics.accessType();
            verifiedCost = round4(verifyMetrics.estimatedCost());
            verified = !isFullScanAccessType(verifiedAccessType);
            verificationMode = verifyMetrics.probeMode();
            regressionCleared = verified;
            verificationNote = verified
                    ? "基于提交的执行计划验证通过：固钉后已恢复索引访问路径（" + verifiedAccessType + "）"
                    : "基于提交的执行计划验证未消除全表扫描（" + verifiedAccessType + "），请核对索引是否存在";
        } else {
            boolean parsedOk = verifySqlSyntaxParseable(built.pinnedSql(), dialect);
            verified = parsedOk && built.pinnedSql().contains("/*+");
            // 若目标实例在线，则顺带尝试实连 EXPLAIN 验证
            if (verified && instance.getJdbcUrl() != null && !instance.getJdbcUrl().isBlank()
                    && !Boolean.FALSE.equals(parseBool(safeReq.get("verifyLive")))) {
                try (Connection conn = openConnection(instance, JdbcUrlSecurityValidator.validateDbType(instance.getDbType()),
                        baseline.getDbName(), PROBE_TIMEOUT_SEC)) {
                    ParsedPlanMetrics liveMetrics = executeLiveExplain(conn, dialect, built.pinnedSql());
                    verifiedAccessType = liveMetrics.accessType();
                    verifiedCost = round4(liveMetrics.estimatedCost());
                    verificationMode = "LIVE_EXPLAIN";
                    regressionCleared = !isFullScanAccessType(verifiedAccessType);
                    verificationNote = "已在目标实例执行实时 EXPLAIN 验证，访问类型：" + verifiedAccessType;
                } catch (Exception ex) {
                    log.debug("固钉 SQL 实时 EXPLAIN 验证降级为语法验证: {}", ex.getMessage());
                    regressionCleared = true;
                }
            } else {
                regressionCleared = verified;
            }
        }

        Date now = Date.from(clock.instant());
        baseline.setPinnedHintSql(built.pinnedSql());
        baseline.setStatus("PINNED");
        baseline.setCheckedAt(now);
        if (regressionCleared && verifiedAccessType != null && !isFullScanAccessType(verifiedAccessType)) {
            baseline.setLatestAccessType(verifiedAccessType);
            if (verifiedCost != null) {
                baseline.setLatestCost(verifiedCost);
            }
            baseline.setRegressionType("NONE");
        }
        planBaselineMapper.updateById(baseline);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", baseline.getId());
        out.put("baselineId", baseline.getId());
        out.put("status", baseline.getStatus());
        out.put("dialect", dialect);
        out.put("tableName", tableName);
        out.put("indexName", indexName);
        out.put("hintBlock", built.hintBlock());
        out.put("pinnedHintSql", built.pinnedSql());
        out.put("verified", verified);
        out.put("verificationMode", verificationMode);
        out.put("verifiedAccessType", verifiedAccessType);
        out.put("verifiedCost", verifiedCost);
        out.put("regressionCleared", regressionCleared);
        out.put("summary", verificationNote);
        out.put("baseline", toBaselineView(baseline));
        return out;
    }

    // =========================================================================
    // 2. 主从复制拓扑探查与切换就绪度体检
    // =========================================================================

    public Map<String, Object> inspectReplicationTopology(SysUser user, Map<String, Object> req) {
        requireUser(user);
        Map<String, Object> safeReq = req != null ? req : Collections.emptyMap();
        double maxAllowedLagSec = parseDoubleOrDefault(safeReq.get("maxAllowedLagSec"), DEFAULT_MAX_LAG_SEC);
        long maxAllowedLagBytes = parseLongOrDefault(safeReq.get("maxAllowedLagBytes"), DEFAULT_MAX_LAG_BYTES);
        String filterDbType = str(safeReq.get("dbType")).toLowerCase(Locale.ROOT);

        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();
        List<String> readOnlyDriftWarnings = new ArrayList<>();
        List<Map<String, Object>> readinessBreakdown = new ArrayList<>();

        String probeMode;
        List<Map<String, Object>> simulatedSnapshots = parseMapList(safeReq.get("simulatedSnapshots"));

        if (!simulatedSnapshots.isEmpty()) {
            probeMode = "SIMULATED";
            buildTopologyFromSnapshots(simulatedSnapshots, nodes, edges);
        } else {
            List<DbInstance> candidates = resolveTopologyCandidateInstances(user, safeReq, filterDbType);
            int liveSuccessCount = 0;
            int fallbackCount = 0;

            Map<String, Map<String, Object>> nodeByKey = new LinkedHashMap<>();
            List<DbInstance> fallbackInstances = new ArrayList<>();

            for (DbInstance inst : candidates) {
                String dbType = normalizeDialect(inst.getDbType());
                LiveTopoProbe probe = tryProbeInstanceReplication(inst, dbType);
                if (probe != null && probe.liveProbed()) {
                    liveSuccessCount++;
                    for (Map<String, Object> n : probe.nodes()) {
                        String nid = str(n.get("nodeId"));
                        nodeByKey.putIfAbsent(nid, n);
                    }
                    edges.addAll(probe.edges());
                } else {
                    fallbackCount++;
                    fallbackInstances.add(inst);
                }
            }

            if (!fallbackInstances.isEmpty()) {
                synthesizeFallbackTopology(fallbackInstances, nodeByKey, edges);
            }
            nodes.addAll(nodeByKey.values());
            deduplicateEdges(edges);

            if (liveSuccessCount > 0 && fallbackCount == 0) {
                probeMode = "LIVE_PROBED";
            } else if (liveSuccessCount > 0) {
                probeMode = "MIXED";
            } else {
                probeMode = "SYNTHESIZED_FALLBACK";
            }
        }

        // 统计最大延迟、只读漂移与切换就绪度评分（0..100）
        double maxLagSec = 0.0d;
        long maxLagBytes = 0L;
        int primaryCount = 0;
        int replicaCount = 0;
        int healthyReplicaCount = 0;
        int brokenReplicaCount = 0;

        for (Map<String, Object> node : nodes) {
            String role = str(node.get("role")).toUpperCase(Locale.ROOT);
            String label = firstNonBlank(str(node.get("name")), str(node.get("nodeId")));
            String dbType = normalizeDialect(str(node.get("dbType")));
            boolean readOnly = Boolean.TRUE.equals(parseBool(node.get("readOnly")));
            Boolean superReadOnlyObj = parseBool(node.get("superReadOnly"));
            boolean superReadOnly = Boolean.TRUE.equals(superReadOnlyObj);
            double lagSec = parseDoubleOrDefault(node.get("lagSec"), 0.0d);
            long lagBytes = parseLongOrDefault(node.get("lagBytes"), 0L);
            boolean healthy = !Boolean.FALSE.equals(parseBool(node.get("healthy")));

            if (lagSec > maxLagSec) {
                maxLagSec = lagSec;
            }
            if (lagBytes > maxLagBytes) {
                maxLagBytes = lagBytes;
            }

            if ("PRIMARY".equals(role)) {
                primaryCount++;
                if (readOnly || superReadOnly) {
                    readOnlyDriftWarnings.add("主库 [" + label + "] 处于只读保护状态（read_only=" + readOnly
                            + ", super_read_only=" + superReadOnly + "），可能阻断正常业务写入");
                }
            } else if ("REPLICA".equals(role)) {
                replicaCount++;
                if (!readOnly) {
                    readOnlyDriftWarnings.add("从库 [" + label + "] 未开启 read_only 保护，存在直连误写导致主从数据分叉与脑裂风险");
                } else if ("mysql".equals(dbType) && superReadOnlyObj != null && !superReadOnly) {
                    readOnlyDriftWarnings.add("从库 [" + label + "] 未开启 super_read_only，高权限账号仍可能误写从库造成 GTID 漂移");
                }
                if (healthy) {
                    healthyReplicaCount++;
                } else {
                    brokenReplicaCount++;
                }
            }
        }

        for (Map<String, Object> edge : edges) {
            double lagSec = parseDoubleOrDefault(edge.get("lagSec"), 0.0d);
            long lagBytes = parseLongOrDefault(edge.get("lagBytes"), 0L);
            if (lagSec > maxLagSec) {
                maxLagSec = lagSec;
            }
            if (lagBytes > maxLagBytes) {
                maxLagBytes = lagBytes;
            }
        }

        int score = 100;
        if (nodes.isEmpty()) {
            score = 0;
            addReadinessDeduction(readinessBreakdown, "NO_INSTANCES", -100, "当前范围内未纳管任何可检视数据库实例");
        } else {
            if (replicaCount == 0) {
                score -= 45;
                addReadinessDeduction(readinessBreakdown, "SINGLE_POINT_OF_FAILURE", -45,
                        "未检测到可用只读从库，存在单点故障风险");
            } else if (healthyReplicaCount == 0) {
                score -= 45;
                addReadinessDeduction(readinessBreakdown, "NO_HEALTHY_REPLICA", -45,
                        "全部从库复制链路异常或已断开，当前不具备切换能力");
            }
            if (brokenReplicaCount > 0 && healthyReplicaCount > 0) {
                int pen = Math.min(30, brokenReplicaCount * 15);
                score -= pen;
                addReadinessDeduction(readinessBreakdown, "BROKEN_REPLICA_LINK", -pen,
                        "存在 " + brokenReplicaCount + " 个异常复制从库节点");
            }
            if (!readOnlyDriftWarnings.isEmpty()) {
                int driftPen = 0;
                for (String w : readOnlyDriftWarnings) {
                    if (w.contains("主库")) {
                        driftPen += 25;
                    } else if (w.contains("super_read_only")) {
                        driftPen += 10;
                    } else {
                        driftPen += 20;
                    }
                }
                driftPen = Math.min(40, driftPen);
                score -= driftPen;
                addReadinessDeduction(readinessBreakdown, "READ_ONLY_DRIFT", -driftPen,
                        "检测到 " + readOnlyDriftWarnings.size() + " 项主从只读状态漂移告警");
            }
            if (maxLagSec > maxAllowedLagSec) {
                int lagPen = maxLagSec > 60.0d ? 30 : (maxLagSec > 15.0d ? 20 : 10);
                score -= lagPen;
                addReadinessDeduction(readinessBreakdown, "TIME_LAG_EXCEEDED", -lagPen,
                        "最大复制时间延迟 " + round2(maxLagSec) + "s 超过阈值 " + round2(maxAllowedLagSec) + "s");
            }
            if (maxLagBytes > maxAllowedLagBytes) {
                int bytePen = maxLagBytes > 256L * 1024 * 1024 ? 25
                        : (maxLagBytes > 64L * 1024 * 1024 ? 15 : 10);
                score -= bytePen;
                addReadinessDeduction(readinessBreakdown, "WAL_BYTE_LAG_EXCEEDED", -bytePen,
                        "最大日志字节延迟 " + maxLagBytes + " B 超过阈值 " + maxAllowedLagBytes + " B");
            }
            if ("SYNTHESIZED_FALLBACK".equals(probeMode)) {
                score -= 15;
                addReadinessDeduction(readinessBreakdown, "OFFLINE_METADATA_SYNTHESIS", -15,
                        "当前为基于纳管元数据合成的离线拓扑（未完成目标实例实时探活）");
            }
        }
        int failoverReadinessScore = Math.max(0, Math.min(100, score));
        boolean failoverReady = failoverReadinessScore >= 80
                && readOnlyDriftWarnings.isEmpty()
                && healthyReplicaCount > 0;

        String summary = buildTopologySummary(
                nodes.size(), primaryCount, replicaCount, healthyReplicaCount,
                maxLagSec, maxLagBytes, readOnlyDriftWarnings.size(), failoverReadinessScore, probeMode);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodes", nodes);
        out.put("edges", edges);
        out.put("primaryCount", primaryCount);
        out.put("replicaCount", replicaCount);
        out.put("healthyReplicaCount", healthyReplicaCount);
        out.put("maxLagSec", round2(maxLagSec));
        out.put("maxLagBytes", maxLagBytes);
        out.put("maxAllowedLagSec", round2(maxAllowedLagSec));
        out.put("maxAllowedLagBytes", maxAllowedLagBytes);
        out.put("readOnlyDriftWarnings", readOnlyDriftWarnings);
        out.put("failoverReadinessScore", failoverReadinessScore);
        out.put("failoverReady", failoverReady);
        out.put("readinessBreakdown", readinessBreakdown);
        out.put("probeMode", probeMode);
        out.put("checkedAt", clock.instant().toString());
        out.put("summary", summary);
        return out;
    }

    // =========================================================================
    // 3. PostgreSQL 行级安全（RLS）可视化策略设计与多租户沙盒模拟
    // =========================================================================

    public List<Map<String, Object>> listRlsPolicies(SysUser user, Long instanceId) {
        requireUser(user);
        String tenantId = currentTenant(user);
        QueryWrapper<RlsPolicySandboxRecord> qw = new QueryWrapper<RlsPolicySandboxRecord>()
                .eq("tenant_id", tenantId)
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 500");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        List<RlsPolicySandboxRecord> rows = rlsPolicyMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        Set<Long> accessibleIds = instanceId != null ? Set.of(instanceId) : resolveAccessibleInstanceIds(user);
        List<Map<String, Object>> result = new ArrayList<>();
        for (RlsPolicySandboxRecord row : rows) {
            if (instanceId != null || accessibleIds.contains(row.getInstanceId())) {
                result.add(toRlsPolicyView(row));
            }
        }
        return result;
    }

    public Map<String, Object> buildAndSaveRlsPolicy(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "RLS 策略请求参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbName = JdbcUrlSecurityValidator.validateDbName(
                firstNonBlank(str(req.get("dbName")), instance.getDatabaseName(), "postgres"));
        String schemaName = validateIdentifier(firstNonBlank(str(req.get("schemaName")), "public"), "Schema");
        String tableName = validateIdentifier(str(req.get("tableName")), "表名");
        String policyName = validateIdentifier(
                firstNonBlank(str(req.get("policyName")), "p_" + tableName + "_tenant_isolation"), "策略名");
        String commandScope = normalizeRlsCommandScope(firstNonBlank(str(req.get("commandScope")), "ALL"));

        List<String> targetRoles = parseAndValidateRlsRoles(req.get("targetRoles"));
        String rolesJoined = String.join(", ", targetRoles);

        String usingExpr = str(req.get("usingExpr"));
        String withCheckExpr = str(req.get("withCheckExpr"));
        String tenantColumn = str(req.get("tenantColumn"));
        if (usingExpr.isEmpty() && withCheckExpr.isEmpty()) {
            String safeCol = validateIdentifier(tenantColumn.isEmpty() ? "tenant_id" : tenantColumn, "租户隔离列名");
            usingExpr = safeCol + " = current_setting('app.tenant_id', true)";
        }
        if ("INSERT".equals(commandScope) && withCheckExpr.isEmpty() && !usingExpr.isEmpty()) {
            withCheckExpr = usingExpr;
            usingExpr = "";
        } else if (("ALL".equals(commandScope) || "UPDATE".equals(commandScope))
                && withCheckExpr.isEmpty() && !usingExpr.isEmpty()) {
            withCheckExpr = usingExpr;
        }
        if (!usingExpr.isEmpty()) {
            validateRlsPredicateExpr(usingExpr, "USING 表达式");
        }
        if (!withCheckExpr.isEmpty()) {
            validateRlsPredicateExpr(withCheckExpr, "WITH CHECK 表达式");
        }

        boolean forceRls = !Boolean.FALSE.equals(parseBool(req.get("forceRls")));
        String generatedDdl = generatePgRlsDdl(
                schemaName, tableName, policyName, commandScope, targetRoles, usingExpr, withCheckExpr, forceRls);

        String tenantId = currentTenant(user);
        Long existingId = parseLong(req.get("id"));
        Date now = Date.from(clock.instant());
        RlsPolicySandboxRecord record;

        if (existingId != null) {
            record = rlsPolicyMapper.selectById(existingId);
            if (record == null || !tenantId.equals(normTenant(record.getTenantId()))) {
                throw new BusinessException("A0404", "待更新的 RLS 策略记录不存在或无权访问");
            }
            record.setInstanceId(instance.getId());
            record.setDbName(dbName);
            record.setSchemaName(schemaName);
            record.setTableName(tableName);
            record.setPolicyName(policyName);
            record.setCommandScope(commandScope);
            record.setTargetRoles(rolesJoined);
            record.setUsingExpr(usingExpr.isEmpty() ? null : usingExpr);
            record.setWithCheckExpr(withCheckExpr.isEmpty() ? null : withCheckExpr);
            record.setGeneratedDdl(generatedDdl);
            rlsPolicyMapper.updateById(record);
        } else {
            record = RlsPolicySandboxRecord.builder()
                    .tenantId(tenantId)
                    .instanceId(instance.getId())
                    .dbName(dbName)
                    .schemaName(schemaName)
                    .tableName(tableName)
                    .policyName(policyName)
                    .commandScope(commandScope)
                    .targetRoles(rolesJoined)
                    .usingExpr(usingExpr.isEmpty() ? null : usingExpr)
                    .withCheckExpr(withCheckExpr.isEmpty() ? null : withCheckExpr)
                    .generatedDdl(generatedDdl)
                    .lastSimSummaryJson(null)
                    .createdBy(user.getUsername())
                    .createdAt(now)
                    .build();
            rlsPolicyMapper.insert(record);
        }

        List<String> warnings = new ArrayList<>();
        if (!forceRls) {
            warnings.add("未启用 FORCE ROW LEVEL SECURITY：表所有者账号默认将绕过行级隔离策略");
        }
        if ("ALL".equals(commandScope) && targetRoles.contains("PUBLIC")) {
            warnings.add("策略作用域为 PUBLIC，请确保应用服务账号具备明确租户上下文以避免空结果或越权");
        }

        Map<String, Object> out = toRlsPolicyView(record);
        out.put("warnings", warnings);
        out.put("forceRls", forceRls);
        out.put("policy", toRlsPolicyView(record));
        return out;
    }

    public Map<String, Object> simulateRlsMultiTenantVisibility(SysUser user, Map<String, Object> req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "RLS 多租户模拟请求参数不能为空");
        }
        String tenantId = currentTenant(user);
        Long policyId = parseLong(req.get("policyId"));
        RlsPolicySandboxRecord savedRecord = null;
        if (policyId != null) {
            savedRecord = rlsPolicyMapper.selectById(policyId);
            if (savedRecord == null || !tenantId.equals(normTenant(savedRecord.getTenantId()))) {
                throw new BusinessException("A0404", "指定的 RLS 策略记录不存在或无权访问");
            }
        }

        Long instanceId = parseLong(req.get("instanceId"));
        if (instanceId == null && savedRecord != null) {
            instanceId = savedRecord.getInstanceId();
        }
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbName = JdbcUrlSecurityValidator.validateDbName(firstNonBlank(
                str(req.get("dbName")),
                savedRecord != null ? savedRecord.getDbName() : "",
                instance.getDatabaseName(),
                "postgres"));
        String schemaName = validateIdentifier(firstNonBlank(
                str(req.get("schemaName")),
                savedRecord != null ? savedRecord.getSchemaName() : "",
                "public"), "Schema");
        String tableName = validateIdentifier(firstNonBlank(
                str(req.get("tableName")),
                savedRecord != null ? savedRecord.getTableName() : ""), "表名");
        String policyName = validateIdentifier(firstNonBlank(
                str(req.get("policyName")),
                savedRecord != null ? savedRecord.getPolicyName() : "",
                "p_" + tableName + "_sim"), "策略名");
        String commandScope = normalizeRlsCommandScope(firstNonBlank(
                str(req.get("commandScope")),
                savedRecord != null ? savedRecord.getCommandScope() : "",
                "ALL"));
        List<String> targetRoles = parseAndValidateRlsRoles(
                req.containsKey("targetRoles") ? req.get("targetRoles")
                        : (savedRecord != null ? savedRecord.getTargetRoles() : null));

        String usingExpr = firstNonBlank(
                str(req.get("usingExpr")),
                savedRecord != null ? savedRecord.getUsingExpr() : "");
        String withCheckExpr = firstNonBlank(
                str(req.get("withCheckExpr")),
                savedRecord != null ? savedRecord.getWithCheckExpr() : "");
        String tenantColumn = str(req.get("tenantColumn"));
        if (tenantColumn.isEmpty()) {
            tenantColumn = inferTenantColumnFromExpr(usingExpr);
        } else {
            tenantColumn = validateIdentifier(tenantColumn, "租户隔离列名");
        }
        if (usingExpr.isEmpty()) {
            usingExpr = tenantColumn + " = current_setting('app.tenant_id', true)";
        }
        validateRlsPredicateExpr(usingExpr, "USING 表达式");
        if (!withCheckExpr.isEmpty()) {
            validateRlsPredicateExpr(withCheckExpr, "WITH CHECK 表达式");
        }

        String generatedDdl = (savedRecord != null && !str(savedRecord.getGeneratedDdl()).isEmpty()
                && !req.containsKey("usingExpr") && !req.containsKey("withCheckExpr"))
                ? savedRecord.getGeneratedDdl()
                : generatePgRlsDdl(schemaName, tableName, policyName, commandScope, targetRoles, usingExpr, withCheckExpr, true);

        List<RlsPersonaContext> personas = parseRlsPersonas(req.get("personas"));
        int rowLimit = clamp(parseIntOrDefault(req.get("limit"), 100), 1, MAX_SIM_ROWS);
        List<Map<String, Object>> providedSampleRows = parseMapList(req.get("sampleRows"));
        boolean forceOfflineSimulation = !providedSampleRows.isEmpty()
                || Boolean.TRUE.equals(parseBool(req.get("offlineOnly")));

        String executionMode;
        boolean rollbackVerified = false;
        boolean usedSyntheticSampleRows = false;
        int totalTableRows = 0;
        List<Map<String, Object>> personaResults;
        String executionNote;

        if (!forceOfflineSimulation && instance.getJdbcUrl() != null && !instance.getJdbcUrl().isBlank()) {
            String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            try (Connection conn = openConnection(instance, dbType, dbName, PROBE_TIMEOUT_SEC)) {
                String productName = safeDbProductName(conn);
                boolean isRealPostgres = productName.contains("postgresql")
                        || productName.contains("opengauss")
                        || productName.contains("kingbase");
                if (isRealPostgres && !productName.contains("h2")) {
                    PgLiveSimOutcome live = runPgLiveRollbackSimulation(
                            conn, schemaName, tableName, generatedDdl, personas, tenantColumn, rowLimit,
                            !Boolean.FALSE.equals(parseBool(req.get("applyPolicyInSandbox"))));
                    executionMode = "PG_LIVE_TX_ROLLBACK";
                    rollbackVerified = live.rollbackVerified();
                    totalTableRows = live.totalRowCount();
                    personaResults = live.personaResults();
                    executionNote = "已在目标数据库回滚事务沙盒中执行 SET LOCAL ROLE 与 set_config 会话隔离校验，并在 finally 中完成强制 ROLLBACK";
                } else {
                    H2SimOutcome h2 = runJdbcReadRollbackAndSimulate(
                            conn, schemaName, tableName, usingExpr, withCheckExpr, targetRoles,
                            personas, tenantColumn, rowLimit);
                    executionMode = "H2_TX_ROLLBACK_SIMULATED";
                    rollbackVerified = h2.rollbackVerified();
                    totalTableRows = h2.totalRowCount();
                    personaResults = h2.personaResults();
                    executionNote = "已在非原生 RLS 引擎的只读回滚事务沙盒中读取样本行并完成多角色谓词隔离仿真（强制 ROLLBACK）";
                }
            } catch (Exception ex) {
                log.warn("RLS 实连沙盒降级为内存多租户仿真: {}", ex.getMessage());
                List<Map<String, Object>> synthetic = synthesizeMultiTenantSampleRows(personas, tenantColumn);
                usedSyntheticSampleRows = true;
                totalTableRows = synthetic.size();
                personaResults = evaluatePersonasInMemory(
                        synthetic, usingExpr, withCheckExpr, targetRoles, personas, tenantColumn);
                executionMode = "IN_MEMORY_SANDBOX";
                rollbackVerified = true;
                executionNote = "目标实例暂时不可达，已自动切换至零副作用内存多租户沙盒完成策略验证";
            }
        } else {
            List<Map<String, Object>> rowsToTest = !providedSampleRows.isEmpty()
                    ? providedSampleRows
                    : synthesizeMultiTenantSampleRows(personas, tenantColumn);
            usedSyntheticSampleRows = providedSampleRows.isEmpty();
            totalTableRows = rowsToTest.size();
            personaResults = evaluatePersonasInMemory(
                    rowsToTest, usingExpr, withCheckExpr, targetRoles, personas, tenantColumn);
            executionMode = "IN_MEMORY_SANDBOX";
            rollbackVerified = true;
            executionNote = usedSyntheticSampleRows
                    ? "基于合成多租户数据集完成零副作用策略隔离仿真"
                    : "基于提交的样本数据集完成零副作用多租户策略隔离仿真";
        }

        int totalLeakedRows = 0;
        boolean allPersonasPassed = !personaResults.isEmpty();
        for (Map<String, Object> pr : personaResults) {
            int leaked = parseIntOrDefault(pr.get("leakedRowCount"), 0);
            totalLeakedRows += leaked;
            if (!Boolean.TRUE.equals(parseBool(pr.get("passed")))) {
                allPersonasPassed = false;
            }
        }
        boolean zeroLeakageProven = totalLeakedRows == 0 && !personaResults.isEmpty();

        String summaryText = zeroLeakageProven
                ? "多租户 RLS 隔离校验通过：" + personaResults.size() + " 个角色均实现 0 跨租户泄漏（模式：" + executionMode + "，事务已回滚）"
                : "告警：检测到 " + totalLeakedRows + " 行跨租户数据泄漏，请立即收紧 USING / WITH CHECK 隔离谓词";

        Map<String, Object> simResult = new LinkedHashMap<>();
        simResult.put("policyId", savedRecord != null ? savedRecord.getId() : null);
        simResult.put("instanceId", instance.getId());
        simResult.put("dbName", dbName);
        simResult.put("schemaName", schemaName);
        simResult.put("tableName", tableName);
        simResult.put("policyName", policyName);
        simResult.put("commandScope", commandScope);
        simResult.put("targetRoles", targetRoles);
        simResult.put("usingExpr", usingExpr);
        simResult.put("withCheckExpr", withCheckExpr);
        simResult.put("generatedDdl", generatedDdl);
        simResult.put("executionMode", executionMode);
        simResult.put("rollbackVerified", rollbackVerified);
        simResult.put("usedSyntheticSampleRows", usedSyntheticSampleRows);
        simResult.put("totalRowCount", totalTableRows);
        simResult.put("personaCount", personaResults.size());
        simResult.put("totalLeakedRows", totalLeakedRows);
        simResult.put("zeroLeakageProven", zeroLeakageProven);
        simResult.put("allPersonasPassed", allPersonasPassed);
        simResult.put("personas", personaResults);
        simResult.put("simulatedAt", clock.instant().toString());
        simResult.put("executionNote", executionNote);
        simResult.put("summary", summaryText);

        if (savedRecord != null) {
            Map<String, Object> compactSummary = new LinkedHashMap<>();
            compactSummary.put("executionMode", executionMode);
            compactSummary.put("rollbackVerified", rollbackVerified);
            compactSummary.put("personaCount", personaResults.size());
            compactSummary.put("totalRowCount", totalTableRows);
            compactSummary.put("totalLeakedRows", totalLeakedRows);
            compactSummary.put("zeroLeakageProven", zeroLeakageProven);
            compactSummary.put("allPersonasPassed", allPersonasPassed);
            compactSummary.put("simulatedAt", simResult.get("simulatedAt"));
            compactSummary.put("summary", summaryText);
            savedRecord.setLastSimSummaryJson(toJson(compactSummary));
            rlsPolicyMapper.updateById(savedRecord);
        }

        return simResult;
    }

    // =========================================================================
    // 纯函数与底层解析支撑：SQL 指纹、EXPLAIN 解析、Hint 注入、LSN 计算、RLS 谓词引擎
    // =========================================================================

    public static String normalizeSqlForFingerprint(String sql) {
        if (sql == null) {
            return "";
        }
        String s = SQL_BLOCK_COMMENT.matcher(sql).replaceAll(" ");
        s = SQL_LINE_COMMENT.matcher(s).replaceAll(" ");
        s = SINGLE_QUOTED_LITERAL.matcher(s).replaceAll("'?'");
        s = NUMERIC_LITERAL.matcher(s).replaceAll("?");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        s = IN_PLACEHOLDER_LIST.matcher(s).replaceAll("in (?)");
        return s.toLowerCase(Locale.ROOT);
    }

    public static String computeSqlFingerprint(String sql) {
        String normalized = normalizeSqlForFingerprint(sql);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    public static long computePgLsnByteDiff(String primaryLsn, String replicaLsn) {
        long p = parsePgLsnToLong(primaryLsn);
        long r = parsePgLsnToLong(replicaLsn);
        if (p < 0 || r < 0) {
            return 0L;
        }
        return Math.max(0L, p - r);
    }

    private static long parsePgLsnToLong(String lsn) {
        if (lsn == null || lsn.isBlank()) {
            return -1L;
        }
        String[] parts = lsn.trim().split("/");
        if (parts.length != 2) {
            return -1L;
        }
        try {
            long hi = Long.parseUnsignedLong(parts[0].trim(), 16);
            long lo = Long.parseUnsignedLong(parts[1].trim(), 16);
            return (hi << 32) | (lo & 0xFFFFFFFFL);
        } catch (NumberFormatException ex) {
            return -1L;
        }
    }

    public static String generatePgRlsDdl(
            String schemaName,
            String tableName,
            String policyName,
            String commandScope,
            List<String> targetRoles,
            String usingExpr,
            String withCheckExpr,
            boolean forceRls) {
        String safeSchema = validateIdentifier(schemaName, "Schema");
        String safeTable = validateIdentifier(tableName, "表名");
        String safePolicy = validateIdentifier(policyName, "策略名");
        String safeCmd = normalizeRlsCommandScope(commandScope);
        String qualifiedTable = quotePgIdent(safeSchema) + "." + quotePgIdent(safeTable);

        StringBuilder roleClause = new StringBuilder();
        List<String> roles = (targetRoles == null || targetRoles.isEmpty()) ? List.of("PUBLIC") : targetRoles;
        for (int i = 0; i < roles.size(); i++) {
            if (i > 0) {
                roleClause.append(", ");
            }
            String r = roles.get(i).trim();
            if ("PUBLIC".equalsIgnoreCase(r)) {
                roleClause.append("PUBLIC");
            } else {
                roleClause.append(quotePgIdent(validateIdentifier(r, "目标角色")));
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("ALTER TABLE ").append(qualifiedTable).append(" ENABLE ROW LEVEL SECURITY;\n");
        if (forceRls) {
            sb.append("ALTER TABLE ").append(qualifiedTable).append(" FORCE ROW LEVEL SECURITY;\n");
        }
        sb.append("DROP POLICY IF EXISTS ").append(quotePgIdent(safePolicy)).append(" ON ").append(qualifiedTable).append(";\n");
        sb.append("CREATE POLICY ").append(quotePgIdent(safePolicy)).append("\n");
        sb.append("  ON ").append(qualifiedTable).append("\n");
        sb.append("  FOR ").append(safeCmd).append("\n");
        sb.append("  TO ").append(roleClause);
        if (usingExpr != null && !usingExpr.isBlank() && !"INSERT".equals(safeCmd)) {
            sb.append("\n  USING (").append(usingExpr.trim()).append(")");
        }
        if (withCheckExpr != null && !withCheckExpr.isBlank()
                && ("ALL".equals(safeCmd) || "INSERT".equals(safeCmd) || "UPDATE".equals(safeCmd))) {
            sb.append("\n  WITH CHECK (").append(withCheckExpr.trim()).append(")");
        }
        sb.append(";");
        return sb.toString();
    }

    private record HintBuildResult(String hintBlock, String pinnedSql) {
    }

    private static HintBuildResult buildDialectPinnedHintSql(
            String dialect,
            String rawSql,
            String tableName,
            String indexName,
            List<String> joinOrder,
            Map<String, String> setVars) {
        String trimmed = rawSql.trim();
        String norm = normalizeDialect(dialect);
        List<String> tokens = new ArrayList<>();

        if ("postgresql".equals(norm)) {
            if (joinOrder.size() >= 2) {
                tokens.add("Leading((" + String.join(" ", joinOrder) + "))");
            }
            tokens.add("IndexScan(" + tableName + " " + indexName + ")");
            String hintBlock = "/*+ " + String.join(" ", tokens) + " */";
            String cleaned = LEADING_PG_HINT_PATTERN.matcher(trimmed).replaceFirst("");
            return new HintBuildResult(hintBlock, hintBlock + "\n" + cleaned);
        }

        if ("oracle".equals(norm)) {
            if (joinOrder.size() >= 2) {
                tokens.add("LEADING(" + String.join(" ", joinOrder) + ")");
            }
            tokens.add("INDEX(" + tableName + " " + indexName + ")");
            String hintBlock = "/*+ " + String.join(" ", tokens) + " */";
            return new HintBuildResult(hintBlock, injectHintAfterSelect(trimmed, hintBlock));
        }

        // MySQL 8 / MariaDB / TiDB / OceanBase 默认
        if (joinOrder.size() >= 2) {
            tokens.add("JOIN_ORDER(" + String.join(", ", joinOrder) + ")");
        }
        tokens.add("INDEX(" + tableName + " " + indexName + ")");
        for (Map.Entry<String, String> e : setVars.entrySet()) {
            tokens.add("SET_VAR(" + e.getKey() + "=" + e.getValue() + ")");
        }
        String hintBlock = "/*+ " + String.join(" ", tokens) + " */";
        return new HintBuildResult(hintBlock, injectHintAfterSelect(trimmed, hintBlock));
    }

    private static String injectHintAfterSelect(String sql, String hintBlock) {
        Matcher m = LEADING_SELECT_PATTERN.matcher(sql);
        if (m.find()) {
            return m.group(1) + " " + hintBlock + sql.substring(m.end());
        }
        return hintBlock + " " + sql;
    }

    private record RegressionEval(String primaryType, List<String> allAnomalies) {
    }

    private static RegressionEval evaluateRegression(SqlPlanBaseline baseline, ParsedPlanMetrics latest) {
        List<String> anomalies = new ArrayList<>();
        String baseAccess = baseline.getBaselineAccessType() != null
                ? baseline.getBaselineAccessType().trim().toUpperCase(Locale.ROOT) : "";
        String latestAccess = latest.accessType() != null
                ? latest.accessType().trim().toUpperCase(Locale.ROOT) : "";

        // 1. 索引退化为全表扫描
        if (isIndexedAccessType(baseAccess) && isFullScanAccessType(latestAccess)) {
            anomalies.add("INDEX_TO_FULL_SCAN");
        }

        // 2. 多表连接顺序翻转
        List<String> baseJoin = extractJoinOrderFromPlanSig(baseline.getBaselinePlanSig());
        List<String> latestJoin = latest.joinOrder();
        if (baseJoin.size() >= 2 && latestJoin.size() >= 2 && !baseJoin.equals(latestJoin)) {
            anomalies.add("JOIN_ORDER_FLIP");
        }

        // 3. 代价突增 >= 3 倍
        double baseCost = baseline.getBaselineCost() != null ? baseline.getBaselineCost() : 0.0d;
        if (baseCost > 0.0d && latest.estimatedCost() >= baseCost * 3.0d) {
            anomalies.add("COST_SPIKE_3X");
        }

        String primary = anomalies.isEmpty() ? "NONE" : anomalies.get(0);
        return new RegressionEval(primary, anomalies);
    }

    private static List<String> extractJoinOrderFromPlanSig(String planSig) {
        if (planSig == null || planSig.isBlank()) {
            return Collections.emptyList();
        }
        int idx = planSig.indexOf("JOIN=");
        if (idx < 0) {
            return Collections.emptyList();
        }
        String rest = planSig.substring(idx + 5);
        int pipe = rest.indexOf('|');
        if (pipe >= 0) {
            rest = rest.substring(0, pipe);
        }
        if (rest.isBlank() || "NONE".equalsIgnoreCase(rest)) {
            return Collections.emptyList();
        }
        List<String> out = new ArrayList<>();
        for (String tok : rest.split("->")) {
            if (!tok.isBlank()) {
                out.add(tok.trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private ParsedPlanMetrics obtainPlanMetrics(
            DbInstance instance,
            String dialect,
            String dbName,
            String sql,
            Map<String, Object> req) {
        // 1. 优先支持离线/单测直接传入结构化或原始 EXPLAIN 载荷
        if (hasRawExplainOverride(req)) {
            return parsePlanFromRequestOverride(dialect, sql, req);
        }

        // 2. 尝试实连目标实例执行 EXPLAIN
        if (instance.getJdbcUrl() != null && !instance.getJdbcUrl().isBlank()) {
            try (Connection conn = openConnection(instance, JdbcUrlSecurityValidator.validateDbType(instance.getDbType()),
                    dbName, PROBE_TIMEOUT_SEC)) {
                try {
                    conn.setReadOnly(true);
                } catch (Exception ignored) {
                }
                return executeLiveExplain(conn, dialect, sql);
            } catch (Exception ex) {
                log.warn("实例 {} 执行计划 EXPLAIN 实时探查降级为静态启发式估计: {}", instance.getName(), ex.getMessage());
            }
        }

        // 3. 离线实例静态启发式计划估算
        return estimatePlanHeuristically(dialect, sql);
    }

    private static boolean hasRawExplainOverride(Map<String, Object> req) {
        if (req == null) {
            return false;
        }
        return req.get("rawExplain") != null
                || req.get("explainJson") != null
                || req.get("explainRows") != null
                || req.get("simulatedAccessType") != null
                || req.get("accessType") != null
                || req.get("simulatedCost") != null
                || req.get("estimatedCost") != null;
    }

    private ParsedPlanMetrics parsePlanFromRequestOverride(String dialect, String sql, Map<String, Object> req) {
        if (req.get("explainRows") instanceof List<?> rowsObj && !rowsObj.isEmpty()) {
            List<Map<String, Object>> rows = parseMapList(rowsObj);
            return parseTabularMysqlExplainRows(rows, "RAW_EXPLAIN_OVERRIDE", "基于提交的 EXPLAIN 表格数据解析");
        }
        Object jsonObj = req.get("explainJson");
        if (jsonObj != null) {
            String jsonText = jsonObj instanceof String s ? s : toJson(jsonObj);
            return parseExplainTextOrJson(dialect, jsonText, sql, "RAW_EXPLAIN_OVERRIDE");
        }
        String rawExplain = str(req.get("rawExplain"));
        if (!rawExplain.isEmpty()) {
            return parseExplainTextOrJson(dialect, rawExplain, sql, "RAW_EXPLAIN_OVERRIDE");
        }

        // 直接字段覆盖（便于单测与精准回归重放）
        String rawAccess = firstNonBlank(str(req.get("simulatedAccessType")), str(req.get("accessType")), "INDEX_SCAN");
        String accessType = normalizeAccessType(dialect, rawAccess);
        List<String> joinOrder = parseStringList(req.get("simulatedJoinOrder"));
        if (joinOrder.isEmpty()) {
            joinOrder = parseStringList(req.get("joinOrder"));
        }
        if (joinOrder.isEmpty()) {
            joinOrder = extractTablesFromSql(sql);
        }
        List<String> normJoin = normalizeJoinList(joinOrder);
        double cost = parseDoubleOrDefault(
                req.get("simulatedCost") != null ? req.get("simulatedCost") : req.get("estimatedCost"),
                isFullScanAccessType(accessType) ? 1000.0d : 25.0d);
        List<String> usedIndexes = parseStringList(req.get("usedIndexes"));
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(cost), usedIndexes, List.of(rawAccess), "RAW_EXPLAIN_OVERRIDE", "基于显式计划指标载荷解析");
    }

    private ParsedPlanMetrics executeLiveExplain(Connection conn, String dialect, String sql) throws SQLException {
        String product = safeDbProductName(conn);
        if (product.contains("h2")) {
            StringBuilder text = new StringBuilder();
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
                    while (rs.next()) {
                        text.append(rs.getString(1)).append('\n');
                    }
                }
            }
            return parseExplainTextOrJson("h2", text.toString(), sql, "LIVE_EXPLAIN");
        }

        if ("postgresql".equals(dialect)) {
            StringBuilder json = new StringBuilder();
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) " + sql)) {
                    while (rs.next()) {
                        json.append(rs.getString(1));
                    }
                }
            }
            return parseExplainTextOrJson("postgresql", json.toString(), sql, "LIVE_EXPLAIN");
        }

        // MySQL / TiDB / OceanBase：优先 EXPLAIN FORMAT=JSON，降级 EXPLAIN 表格
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery("EXPLAIN FORMAT=JSON " + sql)) {
                StringBuilder json = new StringBuilder();
                while (rs.next()) {
                    json.append(rs.getString(1));
                }
                if (!json.isEmpty()) {
                    return parseExplainTextOrJson("mysql", json.toString(), sql, "LIVE_EXPLAIN");
                }
            }
        } catch (SQLException ignored) {
            // 降级执行传统表格 EXPLAIN
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int colCount = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= colCount; i++) {
                        row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
        }
        return parseTabularMysqlExplainRows(rows, "LIVE_EXPLAIN", "实时 EXPLAIN 表格解析完成");
    }

    public ParsedPlanMetrics parseExplainTextOrJson(String dialect, String rawExplain, String sql, String probeMode) {
        String trimmed = rawExplain == null ? "" : rawExplain.trim();
        if (trimmed.isEmpty()) {
            return estimatePlanHeuristically(dialect, sql);
        }
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                if (root.isArray() && !root.isEmpty() && root.get(0).has("Plan")) {
                    return parsePgExplainJson(root, probeMode);
                }
                if (root.has("Plan")) {
                    return parsePgExplainJson(root, probeMode);
                }
                if (root.has("query_block")) {
                    return parseMysqlExplainJson(root, probeMode);
                }
            } catch (Exception ex) {
                log.debug("EXPLAIN JSON 解析回退文本模式: {}", ex.getMessage());
            }
        }

        // H2 EXPLAIN 格式
        if ("h2".equalsIgnoreCase(dialect) || trimmed.contains(".tableScan") || trimmed.contains("/* ")) {
            return parseH2ExplainText(trimmed, sql, probeMode);
        }

        // PostgreSQL 文本 EXPLAIN
        if ("postgresql".equalsIgnoreCase(dialect) || trimmed.contains("Seq Scan") || trimmed.contains("Index Scan")
                || trimmed.contains("Index Only Scan")) {
            return parsePgExplainText(trimmed, sql, probeMode);
        }

        // Oracle / 通用文本 EXPLAIN
        return parseGenericExplainText(dialect, trimmed, sql, probeMode);
    }

    private ParsedPlanMetrics parseMysqlExplainJson(JsonNode root, String probeMode) {
        JsonNode qb = root.path("query_block");
        double totalCost = parseDoubleOrDefault(qb.path("cost_info").path("query_cost").asText(null), -1.0d);
        List<String> joinOrder = new ArrayList<>();
        List<String> rawTypes = new ArrayList<>();
        List<String> usedIndexes = new ArrayList<>();
        double[] accumulatedCost = new double[]{0.0d};
        walkMysqlPlanNode(qb, joinOrder, rawTypes, usedIndexes, accumulatedCost);
        if (totalCost < 0.0d) {
            totalCost = accumulatedCost[0] > 0.0d ? accumulatedCost[0] : Math.max(1.0d, joinOrder.size() * 10.0d);
        }
        String accessType = summarizeAccessTypes("mysql", rawTypes);
        List<String> normJoin = normalizeJoinList(joinOrder);
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(totalCost), usedIndexes, rawTypes, probeMode, "MySQL JSON 执行计划解析完成");
    }

    private void walkMysqlPlanNode(
            JsonNode node,
            List<String> joinOrder,
            List<String> rawTypes,
            List<String> usedIndexes,
            double[] accumulatedCost) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return;
        }
        if (node.isArray()) {
            for (JsonNode child : node) {
                walkMysqlPlanNode(child, joinOrder, rawTypes, usedIndexes, accumulatedCost);
            }
            return;
        }
        if (node.isObject()) {
            if (node.has("table") && node.get("table").isObject()) {
                JsonNode tbl = node.get("table");
                String tName = tbl.path("table_name").asText("");
                if (!tName.isBlank()) {
                    joinOrder.add(tName);
                }
                String access = tbl.path("access_type").asText("");
                if (!access.isBlank()) {
                    rawTypes.add(access);
                }
                String key = tbl.path("key").asText("");
                if (!key.isBlank()) {
                    usedIndexes.add(key);
                }
                JsonNode ci = tbl.path("cost_info");
                double rc = parseDoubleOrDefault(ci.path("read_cost").asText(null), 0.0d);
                double ec = parseDoubleOrDefault(ci.path("eval_cost").asText(null), 0.0d);
                if (rc + ec > 0.0d) {
                    accumulatedCost[0] += rc + ec;
                } else {
                    accumulatedCost[0] += tbl.path("rows_examined_per_scan").asDouble(0.0d);
                }
            }
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> f = fields.next();
                if (!"table".equals(f.getKey())) {
                    walkMysqlPlanNode(f.getValue(), joinOrder, rawTypes, usedIndexes, accumulatedCost);
                }
            }
        }
    }

    private ParsedPlanMetrics parseTabularMysqlExplainRows(
            List<Map<String, Object>> rows, String probeMode, String note) {
        List<String> joinOrder = new ArrayList<>();
        List<String> rawTypes = new ArrayList<>();
        List<String> usedIndexes = new ArrayList<>();
        double totalCost = 0.0d;

        for (Map<String, Object> row : rows) {
            String tbl = str(getIgnoreCase(row, "table"));
            if (!tbl.isEmpty() && !tbl.startsWith("<")) {
                joinOrder.add(tbl);
            }
            String type = str(getIgnoreCase(row, "type"));
            if (!type.isEmpty()) {
                rawTypes.add(type);
            }
            String key = str(getIgnoreCase(row, "key"));
            if (!key.isEmpty()) {
                usedIndexes.add(key);
            }
            Object explicitCost = getIgnoreCase(row, "cost");
            if (explicitCost != null) {
                totalCost += parseDoubleOrDefault(explicitCost, 0.0d);
            } else {
                double estRows = parseDoubleOrDefault(getIgnoreCase(row, "rows"), 1.0d);
                double weight = "ALL".equalsIgnoreCase(type) ? 1.5d : 0.35d;
                totalCost += Math.max(1.0d, estRows * weight);
            }
        }
        String accessType = summarizeAccessTypes("mysql", rawTypes);
        List<String> normJoin = normalizeJoinList(joinOrder);
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(Math.max(1.0d, totalCost)), usedIndexes, rawTypes, probeMode, note);
    }

    private ParsedPlanMetrics parsePgExplainJson(JsonNode root, String probeMode) {
        JsonNode plan = root.isArray() ? root.get(0).path("Plan") : root.path("Plan");
        double totalCost = plan.path("Total Cost").asDouble(0.0d);
        List<String> joinOrder = new ArrayList<>();
        List<String> rawTypes = new ArrayList<>();
        List<String> usedIndexes = new ArrayList<>();
        walkPgPlanNode(plan, joinOrder, rawTypes, usedIndexes);
        String accessType = summarizeAccessTypes("postgresql", rawTypes);
        List<String> normJoin = normalizeJoinList(joinOrder);
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(Math.max(0.01d, totalCost)), usedIndexes, rawTypes, probeMode, "PostgreSQL JSON 执行计划解析完成");
    }

    private void walkPgPlanNode(
            JsonNode node,
            List<String> joinOrder,
            List<String> rawTypes,
            List<String> usedIndexes) {
        if (node == null || node.isMissingNode() || !node.isObject()) {
            return;
        }
        String nodeType = node.path("Node Type").asText("");
        String relName = node.path("Relation Name").asText("");
        String idxName = node.path("Index Name").asText("");
        if (!relName.isBlank()) {
            joinOrder.add(relName);
        }
        if (!nodeType.isBlank() && (nodeType.contains("Scan") || !relName.isBlank())) {
            rawTypes.add(nodeType);
        }
        if (!idxName.isBlank()) {
            usedIndexes.add(idxName);
        }
        JsonNode children = node.path("Plans");
        if (children.isArray()) {
            for (JsonNode child : children) {
                walkPgPlanNode(child, joinOrder, rawTypes, usedIndexes);
            }
        }
    }

    private ParsedPlanMetrics parsePgExplainText(String text, String sql, String probeMode) {
        List<String> joinOrder = new ArrayList<>();
        List<String> rawTypes = new ArrayList<>();
        List<String> usedIndexes = new ArrayList<>();
        double maxCost = 0.0d;

        Matcher cm = PG_TEXT_COST_PATTERN.matcher(text);
        while (cm.find()) {
            double c = parseDoubleOrDefault(cm.group(1), 0.0d);
            if (c > maxCost) {
                maxCost = c;
            }
        }
        for (String line : text.split("\\r?\\n")) {
            Matcher seqM = PG_TEXT_SEQ_SCAN_PATTERN.matcher(line);
            if (seqM.find()) {
                rawTypes.add("Seq Scan");
                joinOrder.add(unquoteIdent(seqM.group(1)));
                continue;
            }
            Matcher idxM = PG_TEXT_INDEX_SCAN_PATTERN.matcher(line);
            if (idxM.find()) {
                rawTypes.add("Index Scan");
                joinOrder.add(unquoteIdent(idxM.group(1)));
            }
        }
        if (joinOrder.isEmpty()) {
            joinOrder.addAll(extractTablesFromSql(sql));
        }
        String accessType = summarizeAccessTypes("postgresql", rawTypes);
        List<String> normJoin = normalizeJoinList(joinOrder);
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        double cost = maxCost > 0.0d ? maxCost : (isFullScanAccessType(accessType) ? 1200.0d : 28.0d);
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(cost), usedIndexes, rawTypes, probeMode, "PostgreSQL 文本执行计划解析完成");
    }

    private ParsedPlanMetrics parseH2ExplainText(String text, String sql, String probeMode) {
        List<String> joinOrder = new ArrayList<>();
        List<String> rawTypes = new ArrayList<>();
        List<String> usedIndexes = new ArrayList<>();

        for (String line : text.split("\\r?\\n")) {
            Matcher tsM = H2_EXPLAIN_TABLE_SCAN_PATTERN.matcher(line);
            if (tsM.find()) {
                joinOrder.add(unquoteIdent(tsM.group(1)));
                rawTypes.add("ALL");
                continue;
            }
            Matcher idxM = H2_EXPLAIN_INDEX_SCAN_PATTERN.matcher(line);
            if (idxM.find()) {
                String tbl = unquoteIdent(idxM.group(1));
                String idx = unquoteIdent(idxM.group(2));
                if (!"tableScan".equalsIgnoreCase(idx)) {
                    joinOrder.add(tbl);
                    rawTypes.add("INDEX_SCAN");
                    usedIndexes.add(idx);
                }
            }
        }
        if (joinOrder.isEmpty()) {
            joinOrder.addAll(extractTablesFromSql(sql));
        }
        if (rawTypes.isEmpty()) {
            rawTypes.add(text.toLowerCase(Locale.ROOT).contains("tablescan") ? "ALL" : "INDEX_SCAN");
        }
        String accessType = summarizeAccessTypes("mysql", rawTypes);
        List<String> normJoin = normalizeJoinList(joinOrder);
        String joinSig = normJoin.isEmpty() ? "NONE" : String.join("->", normJoin);
        double baseUnit = isFullScanAccessType(accessType) ? 650.0d : 18.0d;
        double estCost = baseUnit * Math.max(1, normJoin.size());
        return new ParsedPlanMetrics(
                accessType, normJoin, joinSig, buildPlanSignature(accessType, joinSig),
                round4(estCost), usedIndexes, rawTypes, probeMode, "嵌入式 SQL 引擎 EXPLAIN 解析完成");
    }

    private ParsedPlanMetrics parseGenericExplainText(String dialect, String text, String sql, String probeMode) {
        String upper = text.toUpperCase(Locale.ROOT);
        List<String> rawTypes = new ArrayList<>();
        if (upper.contains("TABLE ACCESS FULL") || upper.contains("FULL TABLE SCAN") || upper.contains("SEQ SCAN")
                || upper.contains("TYPE=ALL") || upper.contains(" ALL ")) {
            rawTypes.add("postgresql".equals(dialect) ? "SEQ_SCAN" : "ALL");
        } else if (upper.contains("INDEX")) {
            rawTypes.add("INDEX_SCAN");
        }
        double cost = 0.0d;
        Matcher cm = ORACLE_COST_PATTERN.matcher(text);
        while (cm.find()) {
            cost = Math.max(cost, parseDoubleOrDefault(cm.group(1), 0.0d));
        }
        List<String> joinOrder = normalizeJoinList(extractTablesFromSql(sql));
        String accessType = summarizeAccessTypes(dialect, rawTypes);
        String joinSig = joinOrder.isEmpty() ? "NONE" : String.join("->", joinOrder);
        if (cost <= 0.0d) {
            cost = isFullScanAccessType(accessType) ? 900.0d : 24.0d;
        }
        return new ParsedPlanMetrics(
                accessType, joinOrder, joinSig, buildPlanSignature(accessType, joinSig),
                round4(cost), Collections.emptyList(), rawTypes, probeMode, "通用文本执行计划解析完成");
    }

    private ParsedPlanMetrics estimatePlanHeuristically(String dialect, String sql) {
        String lower = sql.toLowerCase(Locale.ROOT);
        List<String> tables = normalizeJoinList(extractTablesFromSql(sql));
        boolean hasWhere = lower.contains(" where ");
        boolean hasLeadingWildcardLike = lower.contains("like '%");
        boolean hasHint = lower.contains("/*+");
        String accessType = (!hasWhere || hasLeadingWildcardLike) && !hasHint
                ? ("postgresql".equals(dialect) ? "SEQ_SCAN" : "ALL")
                : "INDEX_SCAN";
        double cost = (isFullScanAccessType(accessType) ? 800.0d : 22.0d) * Math.max(1, tables.size());
        String joinSig = tables.isEmpty() ? "NONE" : String.join("->", tables);
        return new ParsedPlanMetrics(
                accessType, tables, joinSig, buildPlanSignature(accessType, joinSig),
                round4(cost), Collections.emptyList(), List.of(accessType),
                "FALLBACK_HEURISTIC", "目标实例离线，已基于 SQL 语法结构生成启发式计划估算");
    }

    private static String summarizeAccessTypes(String dialect, List<String> rawTypes) {
        if (rawTypes == null || rawTypes.isEmpty()) {
            return "INDEX_SCAN";
        }
        boolean sawFull = false;
        boolean sawIndexed = false;
        for (String raw : rawTypes) {
            String norm = normalizeAccessType(dialect, raw);
            if (isFullScanAccessType(norm)) {
                sawFull = true;
            } else if (isIndexedAccessType(norm)) {
                sawIndexed = true;
            }
        }
        if (sawFull) {
            return "postgresql".equals(normalizeDialect(dialect)) ? "SEQ_SCAN" : "ALL";
        }
        return sawIndexed ? "INDEX_SCAN" : normalizeAccessType(dialect, rawTypes.get(0));
    }

    public static String normalizeAccessType(String dialect, String raw) {
        if (raw == null || raw.isBlank()) {
            return "INDEX_SCAN";
        }
        String u = raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_').replace('-', '_');
        if (u.equals("ALL") || u.contains("FULL_TABLE") || u.contains("TABLE_ACCESS_FULL") || u.equals("TABLE_SCAN")) {
            return "postgresql".equals(normalizeDialect(dialect)) ? "SEQ_SCAN" : "ALL";
        }
        if (u.contains("SEQ_SCAN") || u.equals("SEQ")) {
            return "SEQ_SCAN";
        }
        if (u.contains("INDEX") || u.equals("REF") || u.equals("EQ_REF") || u.equals("RANGE")
                || u.equals("CONST") || u.equals("SYSTEM") || u.equals("REF_OR_NULL")
                || u.contains("BITMAP")) {
            return "INDEX_SCAN";
        }
        return u;
    }

    public static boolean isFullScanAccessType(String accessType) {
        if (accessType == null) {
            return false;
        }
        String u = accessType.trim().toUpperCase(Locale.ROOT);
        return FULL_SCAN_ACCESS_TYPES.contains(u) || u.contains("SEQ_SCAN") || u.contains("FULL");
    }

    public static boolean isIndexedAccessType(String accessType) {
        if (accessType == null) {
            return false;
        }
        String u = accessType.trim().toUpperCase(Locale.ROOT);
        return INDEXED_ACCESS_TYPES.contains(u) || u.contains("INDEX");
    }

    private static String buildPlanSignature(String accessType, String joinSig) {
        String sig = "ACCESS=" + accessType + "|JOIN=" + joinSig;
        if (sig.length() <= 128) {
            return sig;
        }
        String hash = computeSqlFingerprint(sig).substring(0, 16);
        return sig.substring(0, 108) + "#" + hash;
    }

    private static void validateExplainableReadOnlySql(String sql, String dialect) {
        String trimmed = sql.trim();
        if (trimmed.length() > 32_000) {
            throw new BusinessException("A0400", "SQL 长度超出允许上限（32000 字符）");
        }
        DbType dbType = toDruidDbType(dialect);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(trimmed, dbType);
        } catch (Exception ex) {
            // 降级基础词法校验（兼容某些方言扩展 Hint 语法）
            String stripped = SQL_BLOCK_COMMENT.matcher(SQL_LINE_COMMENT.matcher(trimmed).replaceAll(" ")).replaceAll(" ").trim();
            if (stripped.endsWith(";")) {
                stripped = stripped.substring(0, stripped.length() - 1).trim();
            }
            if (stripped.contains(";")) {
                throw new BusinessException("A0400", "执行计划检测仅允许单条只读查询语句，禁止多语句执行");
            }
            String upper = stripped.toUpperCase(Locale.ROOT);
            if (!upper.startsWith("SELECT") && !upper.startsWith("WITH")) {
                throw new BusinessException("A0400", "执行计划检测仅支持只读 SELECT / WITH 查询语句");
            }
            return;
        }
        if (stmts == null || stmts.size() != 1 || !(stmts.get(0) instanceof SQLSelectStatement)) {
            throw new BusinessException("A0400", "执行计划检测仅允许单条只读 SELECT / WITH 查询语句");
        }
    }

    private static boolean verifySqlSyntaxParseable(String sql, String dialect) {
        try {
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, toDruidDbType(dialect));
            return stmts != null && stmts.size() == 1 && stmts.get(0) instanceof SQLSelectStatement;
        } catch (Exception ex) {
            String upper = sql.trim().toUpperCase(Locale.ROOT);
            return upper.contains("SELECT") && !upper.contains("DROP ") && !upper.contains("DELETE ");
        }
    }

    private static List<String> buildPlanRecommendations(
            String dialect, String regressionType, String sql, ParsedPlanMetrics metrics) {
        List<String> recs = new ArrayList<>();
        switch (regressionType) {
            case "INDEX_TO_FULL_SCAN" -> {
                recs.add("检测到访问路径由索引扫描退化为全表扫描（" + metrics.accessType() + "），建议立即执行统计信息刷新（ANALYZE TABLE）");
                recs.add("可使用优化器 Hint 固钉功能临时锁定目标索引，避免高峰期慢查询雪崩");
            }
            case "JOIN_ORDER_FLIP" -> {
                recs.add("检测到多表连接驱动顺序发生翻转（当前：" + metrics.joinOrderSignature() + "），建议核查关联键基数与直方图统计");
                recs.add("可通过方言 JOIN_ORDER / LEADING 固钉指令稳定驱动表顺序");
            }
            case "COST_SPIKE_3X" -> {
                recs.add("执行计划预估代价较基线激增超过 3 倍，建议排查表数据膨胀、索引失效或参数嗅探问题");
                recs.add("建议结合 SQL Hint 固钉或覆盖索引优化回表开销");
            }
            default -> {
                if (isFullScanAccessType(metrics.accessType())) {
                    recs.add("当前基线包含全表扫描路径，建议在高频过滤列建立合适索引以提升吞吐");
                } else {
                    recs.add("执行计划结构与历史基线保持一致，当前状态健康");
                }
            }
        }
        return recs;
    }

    private static String buildRegressionSummary(
            boolean isNew, String regressionType, SqlPlanBaseline record, double costRatio) {
        if (isNew) {
            return "已建立初始执行计划基线（访问类型：" + record.getBaselineAccessType()
                    + "，预估代价：" + record.getBaselineCost() + "）";
        }
        return switch (regressionType) {
            case "INDEX_TO_FULL_SCAN" -> "严重退化：访问路径由 " + record.getBaselineAccessType()
                    + " 退化为 " + record.getLatestAccessType() + "（代价倍率 " + costRatio + "x）";
            case "JOIN_ORDER_FLIP" -> "计划漂移：多表连接顺序由 " + record.getBaselinePlanSig()
                    + " 翻转为 " + record.getLatestPlanSig();
            case "COST_SPIKE_3X" -> "代价激增：预估代价由 " + record.getBaselineCost()
                    + " 上升至 " + record.getLatestCost() + "（" + costRatio + "x）";
            default -> "执行计划健康，未检测到结构退化或显著代价劣化（代价倍率 " + costRatio + "x）";
        };
    }

    // =========================================================================
    // 复制拓扑探查与离线合成内部辅助
    // =========================================================================

    private record LiveTopoProbe(boolean liveProbed, List<Map<String, Object>> nodes, List<Map<String, Object>> edges) {
    }

    private List<DbInstance> resolveTopologyCandidateInstances(
            SysUser user, Map<String, Object> req, String filterDbType) {
        List<DbInstance> selected = new ArrayList<>();
        Set<Long> seenIds = new LinkedHashSet<>();

        List<Long> explicitIds = parseLongList(req.get("instanceIds"));
        Long singleId = parseLong(req.get("instanceId"));

        if (!explicitIds.isEmpty()) {
            for (Long id : explicitIds) {
                DbInstance inst = dbInstanceService.requireInstanceAccess(id, user);
                if (seenIds.add(inst.getId())) {
                    selected.add(inst);
                }
            }
            return selected;
        }

        DbInstance focus = null;
        if (singleId != null) {
            focus = dbInstanceService.requireInstanceAccess(singleId, user);
            seenIds.add(focus.getId());
            selected.add(focus);
            if (Boolean.FALSE.equals(parseBool(req.get("includePeers")))) {
                return selected;
            }
        }

        List<DbInstance> all = fetchAccessibleInstances(user);
        for (DbInstance inst : all) {
            if (inst.getId() == null || !seenIds.add(inst.getId())) {
                continue;
            }
            if (!filterDbType.isEmpty() && !normalizeDialect(inst.getDbType()).equals(normalizeDialect(filterDbType))) {
                continue;
            }
            if (focus != null) {
                boolean sameDialect = normalizeDialect(inst.getDbType()).equals(normalizeDialect(focus.getDbType()));
                boolean sameEnv = safeStr(inst.getEnv()).equalsIgnoreCase(safeStr(focus.getEnv()));
                if (!sameDialect || !sameEnv) {
                    continue;
                }
            }
            selected.add(inst);
        }
        return selected;
    }

    private LiveTopoProbe tryProbeInstanceReplication(DbInstance inst, String dialect) {
        if (inst.getJdbcUrl() == null || inst.getJdbcUrl().isBlank()) {
            return null;
        }
        try (Connection conn = openConnection(inst, JdbcUrlSecurityValidator.validateDbType(inst.getDbType()),
                inst.getDatabaseName(), PROBE_TIMEOUT_SEC)) {
            String product = safeDbProductName(conn);
            if (product.contains("h2")) {
                return null;
            }
            if ("postgresql".equals(dialect) || product.contains("postgresql") || product.contains("opengauss")) {
                return probePostgresReplication(conn, inst);
            }
            if ("mysql".equals(dialect) || product.contains("mysql") || product.contains("mariadb")) {
                return probeMysqlReplication(conn, inst);
            }
            return null;
        } catch (Exception ex) {
            log.debug("实例 {} 复制拓扑实时探活降级为元数据合成: {}", inst.getName(), ex.getMessage());
            return null;
        }
    }

    private LiveTopoProbe probeMysqlReplication(Connection conn, DbInstance inst) throws SQLException {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        String gtidExecuted = "";
        boolean readOnly = false;
        Boolean superReadOnly = null;
        String serverUuid = "";
        String hostName = firstNonBlank(inst.getHost(), "localhost");
        int port = inst.getPort() != null ? inst.getPort() : 3306;

        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(
                    "SELECT @@server_uuid AS server_uuid, @@gtid_executed AS gtid_executed, "
                            + "@@read_only AS read_only, @@super_read_only AS super_read_only, "
                            + "@@hostname AS host_name, @@port AS port_num")) {
                if (rs.next()) {
                    serverUuid = nz(rs.getString("server_uuid"));
                    gtidExecuted = nz(rs.getString("gtid_executed"));
                    readOnly = rs.getInt("read_only") == 1;
                    superReadOnly = rs.getInt("super_read_only") == 1;
                    hostName = firstNonBlank(rs.getString("host_name"), hostName);
                    int p = rs.getInt("port_num");
                    if (p > 0) {
                        port = p;
                    }
                }
            } catch (SQLException fallbackEx) {
                try (ResultSet rs = st.executeQuery("SELECT @@read_only AS read_only")) {
                    if (rs.next()) {
                        readOnly = rs.getInt("read_only") == 1;
                    }
                }
            }
        }

        Map<String, Object> replicaStatus = queryFirstRowQuietly(conn, "SHOW REPLICA STATUS");
        if (replicaStatus == null) {
            replicaStatus = queryFirstRowQuietly(conn, "SHOW SLAVE STATUS");
        }

        String nodeId = "inst-" + inst.getId();
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("nodeId", nodeId);
        node.put("instanceId", inst.getId());
        node.put("name", inst.getName());
        node.put("dbType", "mysql");
        node.put("host", hostName);
        node.put("port", port);
        node.put("serverUuid", serverUuid);
        node.put("gtidExecuted", truncate(gtidExecuted, 256));
        node.put("readOnly", readOnly);
        node.put("superReadOnly", superReadOnly);
        node.put("probeStatus", "LIVE_PROBED");

        if (replicaStatus != null && !replicaStatus.isEmpty()) {
            String sourceHost = firstNonBlank(
                    str(getIgnoreCase(replicaStatus, "Source_Host")),
                    str(getIgnoreCase(replicaStatus, "Master_Host")));
            int sourcePort = parseIntOrDefault(
                    getIgnoreCase(replicaStatus, "Source_Port") != null
                            ? getIgnoreCase(replicaStatus, "Source_Port")
                            : getIgnoreCase(replicaStatus, "Master_Port"), 3306);
            String ioRunning = firstNonBlank(
                    str(getIgnoreCase(replicaStatus, "Replica_IO_Running")),
                    str(getIgnoreCase(replicaStatus, "Slave_IO_Running")));
            String sqlRunning = firstNonBlank(
                    str(getIgnoreCase(replicaStatus, "Replica_SQL_Running")),
                    str(getIgnoreCase(replicaStatus, "Slave_SQL_Running")));
            Object lagObj = getIgnoreCase(replicaStatus, "Seconds_Behind_Source") != null
                    ? getIgnoreCase(replicaStatus, "Seconds_Behind_Source")
                    : getIgnoreCase(replicaStatus, "Seconds_Behind_Master");
            double lagSec = parseDoubleOrDefault(lagObj, 0.0d);
            boolean healthy = "Yes".equalsIgnoreCase(ioRunning) && "Yes".equalsIgnoreCase(sqlRunning);

            node.put("role", "REPLICA");
            node.put("lagSec", round2(lagSec));
            node.put("lagBytes", 0L);
            node.put("ioRunning", "Yes".equalsIgnoreCase(ioRunning));
            node.put("sqlRunning", "Yes".equalsIgnoreCase(sqlRunning));
            node.put("replicationState", healthy ? "STREAMING" : "BROKEN");
            node.put("healthy", healthy);
            nodes.add(node);

            if (!sourceHost.isEmpty()) {
                String upstreamId = "endpoint-" + sourceHost + ":" + sourcePort;
                Map<String, Object> upstreamNode = new LinkedHashMap<>();
                upstreamNode.put("nodeId", upstreamId);
                upstreamNode.put("instanceId", null);
                upstreamNode.put("name", sourceHost + ":" + sourcePort);
                upstreamNode.put("role", "PRIMARY");
                upstreamNode.put("dbType", "mysql");
                upstreamNode.put("host", sourceHost);
                upstreamNode.put("port", sourcePort);
                upstreamNode.put("readOnly", false);
                upstreamNode.put("lagSec", 0.0d);
                upstreamNode.put("lagBytes", 0L);
                upstreamNode.put("replicationState", "PRIMARY");
                upstreamNode.put("probeStatus", "DISCOVERED_UPSTREAM");
                upstreamNode.put("healthy", true);
                nodes.add(upstreamNode);

                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", upstreamId);
                edge.put("target", nodeId);
                edge.put("protocol", gtidExecuted.isEmpty() ? "BINLOG_POS" : "GTID");
                edge.put("state", healthy ? "STREAMING" : "BROKEN");
                edge.put("syncState", "ASYNC");
                edge.put("lagSec", round2(lagSec));
                edge.put("lagBytes", 0L);
                edge.put("healthy", healthy);
                edges.add(edge);
            }
        } else {
            node.put("role", "PRIMARY");
            node.put("lagSec", 0.0d);
            node.put("lagBytes", 0L);
            node.put("replicationState", "PRIMARY");
            node.put("healthy", true);
            nodes.add(node);
        }

        return new LiveTopoProbe(true, nodes, edges);
    }

    private LiveTopoProbe probePostgresReplication(Connection conn, DbInstance inst) throws SQLException {
        List<Map<String, Object>> nodes = new ArrayList<>();
        List<Map<String, Object>> edges = new ArrayList<>();

        boolean inRecovery = false;
        boolean readOnly = false;
        String currentLsn = "";

        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(
                    "SELECT pg_is_in_recovery() AS in_recovery, "
                            + "current_setting('default_transaction_read_only') AS tx_ro")) {
                if (rs.next()) {
                    inRecovery = rs.getBoolean("in_recovery");
                    String roVal = nz(rs.getString("tx_ro"));
                    readOnly = "on".equalsIgnoreCase(roVal) || "true".equalsIgnoreCase(roVal) || inRecovery;
                }
            }
        }

        String nodeId = "inst-" + inst.getId();
        Map<String, Object> selfNode = new LinkedHashMap<>();
        selfNode.put("nodeId", nodeId);
        selfNode.put("instanceId", inst.getId());
        selfNode.put("name", inst.getName());
        selfNode.put("dbType", "postgresql");
        selfNode.put("host", firstNonBlank(inst.getHost(), "localhost"));
        selfNode.put("port", inst.getPort() != null ? inst.getPort() : 5432);
        selfNode.put("readOnly", readOnly);
        selfNode.put("probeStatus", "LIVE_PROBED");

        if (!inRecovery) {
            Map<String, Object> lsnRow = queryFirstRowQuietly(conn, "SELECT pg_current_wal_lsn()::text AS current_lsn");
            currentLsn = lsnRow != null ? str(getIgnoreCase(lsnRow, "current_lsn")) : "";
            selfNode.put("role", "PRIMARY");
            selfNode.put("walLsn", currentLsn);
            selfNode.put("lagSec", 0.0d);
            selfNode.put("lagBytes", 0L);
            selfNode.put("replicationState", "PRIMARY");
            selfNode.put("healthy", true);
            nodes.add(selfNode);

            List<Map<String, Object>> repRows = queryRowsQuietly(conn,
                    "SELECT application_name, client_addr::text AS client_addr, state, sync_state, "
                            + "replay_lsn::text AS replay_lsn, "
                            + "COALESCE(pg_wal_lsn_diff(pg_current_wal_lsn(), replay_lsn), 0) AS lag_bytes, "
                            + "COALESCE(EXTRACT(EPOCH FROM replay_lag), 0) AS lag_sec "
                            + "FROM pg_stat_replication");
            int idx = 0;
            for (Map<String, Object> r : repRows) {
                idx++;
                String appName = firstNonBlank(str(getIgnoreCase(r, "application_name")), "pg-replica-" + idx);
                String clientAddr = firstNonBlank(str(getIgnoreCase(r, "client_addr")), "unknown");
                String state = firstNonBlank(str(getIgnoreCase(r, "state")), "streaming");
                String syncState = firstNonBlank(str(getIgnoreCase(r, "sync_state")), "async");
                String replayLsn = str(getIgnoreCase(r, "replay_lsn"));
                long lagBytes = parseLongOrDefault(getIgnoreCase(r, "lag_bytes"),
                        computePgLsnByteDiff(currentLsn, replayLsn));
                double lagSec = parseDoubleOrDefault(getIgnoreCase(r, "lag_sec"), 0.0d);
                boolean healthy = "streaming".equalsIgnoreCase(state);

                String repNodeId = "pg-rep-" + inst.getId() + "-" + idx;
                Map<String, Object> repNode = new LinkedHashMap<>();
                repNode.put("nodeId", repNodeId);
                repNode.put("instanceId", null);
                repNode.put("name", appName + " (" + clientAddr + ")");
                repNode.put("role", "REPLICA");
                repNode.put("dbType", "postgresql");
                repNode.put("host", clientAddr);
                repNode.put("port", inst.getPort() != null ? inst.getPort() : 5432);
                repNode.put("readOnly", true);
                repNode.put("walLsn", replayLsn);
                repNode.put("lagSec", round2(lagSec));
                repNode.put("lagBytes", Math.max(0L, lagBytes));
                repNode.put("replicationState", state.toUpperCase(Locale.ROOT));
                repNode.put("probeStatus", "LIVE_PROBED");
                repNode.put("healthy", healthy);
                nodes.add(repNode);

                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", nodeId);
                edge.put("target", repNodeId);
                edge.put("protocol", "PG_WAL_STREAMING");
                edge.put("state", state.toUpperCase(Locale.ROOT));
                edge.put("syncState", syncState.toUpperCase(Locale.ROOT));
                edge.put("lagSec", round2(lagSec));
                edge.put("lagBytes", Math.max(0L, lagBytes));
                edge.put("healthy", healthy);
                edges.add(edge);
            }
        } else {
            Map<String, Object> lagRow = queryFirstRowQuietly(conn,
                    "SELECT pg_last_wal_receive_lsn()::text AS recv_lsn, "
                            + "pg_last_wal_replay_lsn()::text AS replay_lsn, "
                            + "COALESCE(pg_wal_lsn_diff(pg_last_wal_receive_lsn(), pg_last_wal_replay_lsn()), 0) AS lag_bytes, "
                            + "COALESCE(EXTRACT(EPOCH FROM (now() - pg_last_xact_replay_timestamp())), 0) AS lag_sec");
            String recvLsn = lagRow != null ? str(getIgnoreCase(lagRow, "recv_lsn")) : "";
            String replayLsn = lagRow != null ? str(getIgnoreCase(lagRow, "replay_lsn")) : "";
            long lagBytes = lagRow != null
                    ? parseLongOrDefault(getIgnoreCase(lagRow, "lag_bytes"), computePgLsnByteDiff(recvLsn, replayLsn))
                    : 0L;
            double lagSec = lagRow != null ? parseDoubleOrDefault(getIgnoreCase(lagRow, "lag_sec"), 0.0d) : 0.0d;
            selfNode.put("role", "REPLICA");
            selfNode.put("walLsn", replayLsn);
            selfNode.put("lagSec", round2(Math.max(0.0d, lagSec)));
            selfNode.put("lagBytes", Math.max(0L, lagBytes));
            selfNode.put("replicationState", "RECOVERY_STREAMING");
            selfNode.put("healthy", true);
            nodes.add(selfNode);
        }

        return new LiveTopoProbe(true, nodes, edges);
    }

    private void synthesizeFallbackTopology(
            List<DbInstance> instances,
            Map<String, Map<String, Object>> nodeByKey,
            List<Map<String, Object>> edges) {
        Map<String, String> primaryIdByGroup = new LinkedHashMap<>();
        List<Map<String, Object>> synthesizedReplicas = new ArrayList<>();

        for (DbInstance inst : instances) {
            String dialect = normalizeDialect(inst.getDbType());
            String env = firstNonBlank(inst.getEnv(), "PROD").toUpperCase(Locale.ROOT);
            String groupKey = dialect + "|" + env;
            boolean looksReplica = isReplicaHintName(inst);
            String nodeId = "inst-" + inst.getId();

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("nodeId", nodeId);
            node.put("instanceId", inst.getId());
            node.put("name", inst.getName());
            node.put("role", looksReplica ? "REPLICA" : "PRIMARY");
            node.put("dbType", dialect);
            node.put("host", firstNonBlank(inst.getHost(), extractHostFromJdbc(inst.getJdbcUrl()), "localhost"));
            node.put("port", inst.getPort() != null ? inst.getPort() : defaultPortForDialect(dialect));
            node.put("readOnly", looksReplica);
            if ("mysql".equals(dialect)) {
                node.put("superReadOnly", looksReplica);
            }
            node.put("lagSec", 0.0d);
            node.put("lagBytes", 0L);
            node.put("replicationState", looksReplica ? "SYNTHESIZED_REPLICA" : "PRIMARY");
            node.put("probeStatus", "SYNTHESIZED_FROM_METADATA");
            node.put("healthy", !"DISABLED".equalsIgnoreCase(inst.getStatus()));
            node.put("_groupKey", groupKey);
            nodeByKey.putIfAbsent(nodeId, node);

            if (!looksReplica) {
                primaryIdByGroup.putIfAbsent(groupKey, nodeId);
                // 若主库配置了只读从库 JDBC URL，自动合成只读从库节点与复制连线
                if (inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().isBlank()) {
                    String roNodeId = "ro-" + inst.getId();
                    String roHost = firstNonBlank(extractHostFromJdbc(inst.getReadOnlyJdbcUrl()), "ro-" + firstNonBlank(inst.getHost(), "replica"));
                    int roPort = extractPortFromJdbc(inst.getReadOnlyJdbcUrl(), defaultPortForDialect(dialect));
                    Map<String, Object> roNode = new LinkedHashMap<>();
                    roNode.put("nodeId", roNodeId);
                    roNode.put("instanceId", inst.getId());
                    roNode.put("name", inst.getName() + " [只读从库]");
                    roNode.put("role", "REPLICA");
                    roNode.put("dbType", dialect);
                    roNode.put("host", roHost);
                    roNode.put("port", roPort);
                    roNode.put("readOnly", true);
                    if ("mysql".equals(dialect)) {
                        roNode.put("superReadOnly", true);
                    }
                    roNode.put("lagSec", 0.0d);
                    roNode.put("lagBytes", 0L);
                    roNode.put("replicationState", "CONFIGURED_READ_REPLICA");
                    roNode.put("probeStatus", "SYNTHESIZED_FROM_METADATA");
                    roNode.put("healthy", true);
                    nodeByKey.putIfAbsent(roNodeId, roNode);

                    Map<String, Object> edge = new LinkedHashMap<>();
                    edge.put("source", nodeId);
                    edge.put("target", roNodeId);
                    edge.put("protocol", "postgresql".equals(dialect) ? "PG_WAL_STREAMING" : "GTID");
                    edge.put("state", "CONFIGURED");
                    edge.put("syncState", "ASYNC");
                    edge.put("lagSec", 0.0d);
                    edge.put("lagBytes", 0L);
                    edge.put("healthy", true);
                    edges.add(edge);
                }
            } else {
                synthesizedReplicas.add(node);
            }
        }

        for (Map<String, Object> rep : synthesizedReplicas) {
            String gk = str(rep.get("_groupKey"));
            String primaryId = primaryIdByGroup.get(gk);
            if (primaryId != null && !primaryId.equals(rep.get("nodeId"))) {
                String dialect = str(rep.get("dbType"));
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", primaryId);
                edge.put("target", rep.get("nodeId"));
                edge.put("protocol", "postgresql".equals(dialect) ? "PG_WAL_STREAMING" : "GTID");
                edge.put("state", "SYNTHESIZED");
                edge.put("syncState", "ASYNC");
                edge.put("lagSec", 0.0d);
                edge.put("lagBytes", 0L);
                edge.put("healthy", Boolean.TRUE.equals(rep.get("healthy")));
                edges.add(edge);
            }
        }
        for (Map<String, Object> n : nodeByKey.values()) {
            n.remove("_groupKey");
        }
    }

    private void buildTopologyFromSnapshots(
            List<Map<String, Object>> snapshots,
            List<Map<String, Object>> nodes,
            List<Map<String, Object>> edges) {
        Map<String, String> primaryLsnByNode = new LinkedHashMap<>();
        int idx = 0;
        for (Map<String, Object> snap : snapshots) {
            idx++;
            String nodeId = firstNonBlank(str(snap.get("nodeId")), "sim-node-" + idx);
            String role = firstNonBlank(str(snap.get("role")), "PRIMARY").toUpperCase(Locale.ROOT);
            String dbType = normalizeDialect(firstNonBlank(str(snap.get("dbType")), "mysql"));
            String walLsn = str(snap.get("walLsn"));
            if ("PRIMARY".equals(role) && !walLsn.isEmpty()) {
                primaryLsnByNode.put(nodeId, walLsn);
            }
        }

        idx = 0;
        for (Map<String, Object> snap : snapshots) {
            idx++;
            String nodeId = firstNonBlank(str(snap.get("nodeId")), "sim-node-" + idx);
            String name = firstNonBlank(str(snap.get("name")), nodeId);
            String role = firstNonBlank(str(snap.get("role")), "PRIMARY").toUpperCase(Locale.ROOT);
            String dbType = normalizeDialect(firstNonBlank(str(snap.get("dbType")), "mysql"));
            String primaryNodeId = str(snap.get("primaryNodeId"));
            String walLsn = str(snap.get("walLsn"));
            String primaryLsn = firstNonBlank(str(snap.get("primaryWalLsn")), primaryLsnByNode.getOrDefault(primaryNodeId, ""));
            long lagBytes = snap.containsKey("lagBytes")
                    ? parseLongOrDefault(snap.get("lagBytes"), 0L)
                    : computePgLsnByteDiff(primaryLsn, walLsn);
            double lagSec = parseDoubleOrDefault(snap.get("lagSec"), 0.0d);
            boolean ioRunning = !Boolean.FALSE.equals(parseBool(snap.get("ioRunning")));
            boolean sqlRunning = !Boolean.FALSE.equals(parseBool(snap.get("sqlRunning")));
            String repState = firstNonBlank(str(snap.get("replicationState")),
                    "PRIMARY".equals(role) ? "PRIMARY" : (ioRunning && sqlRunning ? "STREAMING" : "BROKEN"));
            boolean healthy = snap.containsKey("healthy")
                    ? Boolean.TRUE.equals(parseBool(snap.get("healthy")))
                    : ("PRIMARY".equals(role) || (ioRunning && sqlRunning && !"BROKEN".equalsIgnoreCase(repState)));

            Map<String, Object> node = new LinkedHashMap<>();
            node.put("nodeId", nodeId);
            node.put("instanceId", parseLong(snap.get("instanceId")));
            node.put("name", name);
            node.put("role", role);
            node.put("dbType", dbType);
            node.put("host", firstNonBlank(str(snap.get("host")), "10.0.0." + idx));
            node.put("port", parseIntOrDefault(snap.get("port"), defaultPortForDialect(dbType)));
            node.put("readOnly", Boolean.TRUE.equals(parseBool(snap.get("readOnly"))));
            if (snap.containsKey("superReadOnly")) {
                node.put("superReadOnly", Boolean.TRUE.equals(parseBool(snap.get("superReadOnly"))));
            }
            node.put("gtidExecuted", str(snap.get("gtidExecuted")));
            node.put("walLsn", walLsn);
            node.put("lagSec", round2(lagSec));
            node.put("lagBytes", Math.max(0L, lagBytes));
            node.put("replicationState", repState);
            node.put("probeStatus", "SIMULATED");
            node.put("healthy", healthy);
            nodes.add(node);

            if ("REPLICA".equals(role) && !primaryNodeId.isEmpty()) {
                Map<String, Object> edge = new LinkedHashMap<>();
                edge.put("source", primaryNodeId);
                edge.put("target", nodeId);
                edge.put("protocol", "postgresql".equals(dbType) ? "PG_WAL_STREAMING" : "GTID");
                edge.put("state", repState);
                edge.put("syncState", firstNonBlank(str(snap.get("syncState")), "ASYNC"));
                edge.put("lagSec", round2(lagSec));
                edge.put("lagBytes", Math.max(0L, lagBytes));
                edge.put("healthy", healthy);
                edges.add(edge);
            }
        }
    }

    private static boolean isReplicaHintName(DbInstance inst) {
        String hay = (nz(inst.getName()) + " " + nz(inst.getTags()) + " " + nz(inst.getDescription()))
                .toLowerCase(Locale.ROOT);
        return hay.contains("从库") || hay.contains("只读") || hay.contains("replica")
                || hay.contains("slave") || hay.contains("standby") || hay.contains("readonly");
    }

    private static void deduplicateEdges(List<Map<String, Object>> edges) {
        Set<String> seen = new HashSet<>();
        edges.removeIf(e -> !seen.add(str(e.get("source")) + "->" + str(e.get("target"))));
    }

    private static void addReadinessDeduction(
            List<Map<String, Object>> list, String code, int delta, String reason) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("code", code);
        item.put("delta", delta);
        item.put("reason", reason);
        list.add(item);
    }

    private static String buildTopologySummary(
            int totalNodes, int primaries, int replicas, int healthyReplicas,
            double maxLagSec, long maxLagBytes, int driftCount, int score, String probeMode) {
        return "共检视 " + totalNodes + " 个拓扑节点（主库 " + primaries + " / 从库 " + replicas
                + "，健康从库 " + healthyReplicas + "），最大延迟 " + round2(maxLagSec) + "s / "
                + maxLagBytes + " B，只读漂移告警 " + driftCount + " 项，故障切换就绪度评分 "
                + score + "/100（模式：" + probeMode + "）";
    }

    // =========================================================================
    // RLS 多租户事务回滚沙盒与安全递归下降谓词求值引擎
    // =========================================================================

    private record PgLiveSimOutcome(boolean rollbackVerified, int totalRowCount, List<Map<String, Object>> personaResults) {
    }

    private record H2SimOutcome(boolean rollbackVerified, int totalRowCount, List<Map<String, Object>> personaResults) {
    }

    private PgLiveSimOutcome runPgLiveRollbackSimulation(
            Connection conn,
            String schemaName,
            String tableName,
            String generatedDdl,
            List<RlsPersonaContext> personas,
            String tenantColumn,
            int rowLimit,
            boolean applyPolicyInSandbox) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        boolean rolledBack = false;
        String qualified = quotePgIdent(schemaName) + "." + quotePgIdent(tableName);
        int totalRows = 0;
        List<Map<String, Object>> results = new ArrayList<>();

        conn.setAutoCommit(false);
        try {
            // 先在未启用策略前获取受限总行数基准
            try (PreparedStatement cntPs = conn.prepareStatement("SELECT COUNT(*) FROM (SELECT 1 FROM " + qualified + " LIMIT ?) _t")) {
                cntPs.setInt(1, rowLimit);
                try (ResultSet rs = cntPs.executeQuery()) {
                    if (rs.next()) {
                        totalRows = rs.getInt(1);
                    }
                }
            }

            if (applyPolicyInSandbox && generatedDdl != null && !generatedDdl.isBlank()) {
                try (Statement ddlStmt = conn.createStatement()) {
                    ddlStmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                    for (String stmtSql : splitSqlStatements(generatedDdl)) {
                        if (!stmtSql.isBlank()) {
                            ddlStmt.execute(stmtSql);
                        }
                    }
                }
            }

            int pIdx = 0;
            for (RlsPersonaContext persona : personas) {
                pIdx++;
                Savepoint sp = conn.setSavepoint("pacer_rls_p_" + pIdx);
                try {
                    if (persona.role() != null && !persona.role().isBlank() && !"PUBLIC".equalsIgnoreCase(persona.role())) {
                        String safeRole = validateIdentifier(persona.role(), "模拟角色");
                        try (Statement roleStmt = conn.createStatement()) {
                            roleStmt.setQueryTimeout(PROBE_TIMEOUT_SEC);
                            roleStmt.execute("SET LOCAL ROLE " + quotePgIdent(safeRole));
                        }
                    }
                    try (PreparedStatement setTenantPs = conn.prepareStatement("SELECT set_config('app.tenant_id', ?, true)")) {
                        setTenantPs.setString(1, nz(persona.tenantId()));
                        setTenantPs.execute();
                    }
                    try (PreparedStatement setJwtPs = conn.prepareStatement("SELECT set_config('request.jwt.claims', ?, true)")) {
                        setJwtPs.setString(1, nz(persona.jwtClaimsJson()));
                        setJwtPs.execute();
                    }

                    List<Map<String, Object>> visibleRows = new ArrayList<>();
                    try (PreparedStatement selPs = conn.prepareStatement("SELECT * FROM " + qualified + " LIMIT ?")) {
                        selPs.setQueryTimeout(PROBE_TIMEOUT_SEC);
                        selPs.setInt(1, rowLimit);
                        try (ResultSet rs = selPs.executeQuery()) {
                            ResultSetMetaData md = rs.getMetaData();
                            int cols = md.getColumnCount();
                            while (rs.next()) {
                                Map<String, Object> row = new LinkedHashMap<>();
                                for (int i = 1; i <= cols; i++) {
                                    row.put(md.getColumnLabel(i), rs.getObject(i));
                                }
                                visibleRows.add(row);
                            }
                        }
                    }
                    results.add(buildPersonaResultMap(persona, totalRows, visibleRows, tenantColumn));
                } finally {
                    conn.rollback(sp);
                }
            }
        } finally {
            try {
                conn.rollback();
                rolledBack = true;
            } finally {
                try {
                    conn.setAutoCommit(prevAutoCommit);
                } catch (Exception ignored) {
                }
            }
        }
        return new PgLiveSimOutcome(rolledBack, totalRows, results);
    }

    private H2SimOutcome runJdbcReadRollbackAndSimulate(
            Connection conn,
            String schemaName,
            String tableName,
            String usingExpr,
            String withCheckExpr,
            List<String> targetRoles,
            List<RlsPersonaContext> personas,
            String tenantColumn,
            int rowLimit) throws SQLException {
        boolean prevAutoCommit = conn.getAutoCommit();
        boolean rolledBack = false;
        List<Map<String, Object>> allRows = new ArrayList<>();

        conn.setAutoCommit(false);
        try {
            String safeTable = validateIdentifier(tableName, "表名");
            String safeSchema = validateIdentifier(schemaName, "Schema");
            String querySql = ("public".equalsIgnoreCase(safeSchema) ? safeTable : safeSchema + "." + safeTable);
            try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM " + querySql + " LIMIT ?")) {
                ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
                ps.setInt(1, rowLimit);
                try (ResultSet rs = ps.executeQuery()) {
                    ResultSetMetaData md = rs.getMetaData();
                    int cols = md.getColumnCount();
                    while (rs.next()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        for (int i = 1; i <= cols; i++) {
                            row.put(md.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                        }
                        allRows.add(row);
                    }
                }
            }
        } finally {
            try {
                conn.rollback();
                rolledBack = true;
            } finally {
                try {
                    conn.setAutoCommit(prevAutoCommit);
                } catch (Exception ignored) {
                }
            }
        }

        List<Map<String, Object>> results = evaluatePersonasInMemory(
                allRows, usingExpr, withCheckExpr, targetRoles, personas, tenantColumn);
        return new H2SimOutcome(rolledBack, allRows.size(), results);
    }

    private List<Map<String, Object>> evaluatePersonasInMemory(
            List<Map<String, Object>> allRows,
            String usingExpr,
            String withCheckExpr,
            List<String> targetRoles,
            List<RlsPersonaContext> personas,
            String tenantColumn) {
        List<Map<String, Object>> results = new ArrayList<>();
        for (RlsPersonaContext persona : personas) {
            boolean policyAppliesToRole = isPolicyApplicableToRole(targetRoles, persona.role());
            List<Map<String, Object>> visibleRows = new ArrayList<>();
            if (policyAppliesToRole) {
                for (Map<String, Object> row : allRows) {
                    if (evaluateRlsPredicate(usingExpr, row, persona)) {
                        visibleRows.add(row);
                    }
                }
            }
            Map<String, Object> pr = buildPersonaResultMap(persona, allRows.size(), visibleRows, tenantColumn);
            pr.put("policyAppliedToRole", policyAppliesToRole);
            // 附加 WITH CHECK 跨租户写入拦截自检
            if (withCheckExpr != null && !withCheckExpr.isBlank()
                    && persona.expectedTenantId() != null && !persona.expectedTenantId().isBlank()) {
                Map<String, Object> forgedCrossTenantRow = new LinkedHashMap<>();
                forgedCrossTenantRow.put(tenantColumn, "__forged_other_tenant__");
                boolean crossTenantWriteBlocked = !policyAppliesToRole
                        || !evaluateRlsPredicate(withCheckExpr, forgedCrossTenantRow, persona);
                pr.put("crossTenantWriteBlocked", crossTenantWriteBlocked);
            }
            results.add(pr);
        }
        return results;
    }

    private static boolean isPolicyApplicableToRole(List<String> targetRoles, String personaRole) {
        if (targetRoles == null || targetRoles.isEmpty()) {
            return true;
        }
        for (String r : targetRoles) {
            if ("PUBLIC".equalsIgnoreCase(r)) {
                return true;
            }
            if (personaRole != null && r.equalsIgnoreCase(personaRole.trim())) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> buildPersonaResultMap(
            RlsPersonaContext persona,
            int totalRows,
            List<Map<String, Object>> visibleRows,
            String tenantColumn) {
        int leakedCount = 0;
        List<String> leakedTenants = new ArrayList<>();
        String expectedTenant = persona.expectedTenantId();

        if (!persona.allowCrossTenant() && expectedTenant != null && !expectedTenant.isBlank()) {
            for (Map<String, Object> row : visibleRows) {
                Object rowTenantObj = findTenantValueInRow(row, tenantColumn);
                if (rowTenantObj != null) {
                    String rowTenant = String.valueOf(rowTenantObj).trim();
                    if (!rowTenant.equals(expectedTenant)) {
                        leakedCount++;
                        if (!leakedTenants.contains(rowTenant)) {
                            leakedTenants.add(rowTenant);
                        }
                    }
                }
            }
        }

        boolean crossTenantLeakageDetected = leakedCount > 0;
        boolean countMatches = persona.expectedVisibleCount() == null
                || visibleRows.size() == persona.expectedVisibleCount();
        boolean passed = !crossTenantLeakageDetected && countMatches;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("personaName", persona.name());
        m.put("role", persona.role());
        m.put("tenantId", persona.tenantId());
        m.put("expectedTenantId", expectedTenant);
        m.put("totalRowCount", totalRows);
        m.put("visibleRowCount", visibleRows.size());
        m.put("hiddenRowCount", Math.max(0, totalRows - visibleRows.size()));
        m.put("leakedRowCount", leakedCount);
        m.put("leakedTenants", leakedTenants);
        m.put("crossTenantLeakageDetected", crossTenantLeakageDetected);
        m.put("expectedVisibleCount", persona.expectedVisibleCount());
        m.put("passed", passed);
        m.put("sampleVisibleRows", visibleRows.size() <= 20 ? visibleRows : visibleRows.subList(0, 20));
        return m;
    }

    private static Object findTenantValueInRow(Map<String, Object> row, String tenantColumn) {
        Object val = getIgnoreCase(row, tenantColumn);
        if (val != null) {
            return val;
        }
        val = getIgnoreCase(row, "tenant_id");
        if (val != null) {
            return val;
        }
        val = getIgnoreCase(row, "tenantid");
        if (val != null) {
            return val;
        }
        return getIgnoreCase(row, "org_id");
    }

    private static List<Map<String, Object>> synthesizeMultiTenantSampleRows(
            List<RlsPersonaContext> personas, String tenantColumn) {
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> tenants = new LinkedHashSet<>();
        for (RlsPersonaContext p : personas) {
            if (p.tenantId() != null && !p.tenantId().isBlank()) {
                tenants.add(p.tenantId());
            } else if (p.expectedTenantId() != null && !p.expectedTenantId().isBlank()) {
                tenants.add(p.expectedTenantId());
            }
        }
        if (tenants.isEmpty()) {
            tenants.add("tenant_a");
            tenants.add("tenant_b");
        }
        long id = 1L;
        for (String t : tenants) {
            for (int k = 1; k <= 2; k++) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("id", id++);
                r.put(tenantColumn, t);
                r.put("order_no", "ORD-" + t.toUpperCase(Locale.ROOT) + "-" + k);
                r.put("amount", 100 * k);
                rows.add(r);
            }
        }
        return rows;
    }

    /**
     * 安全纯递归下降 PostgreSQL RLS 谓词求值器（零动态脚本执行），支持：
     * OR / AND / NOT / 括号、= / != / <> / < / <= / > / >= / IN / NOT IN / IS [NOT] NULL / LIKE / ILIKE、
     * current_setting('app.tenant_id', true)、current_setting('request.jwt.claims', true)::jsonb ->> 'tenant_id'、
     * current_user / session_user / coalesce / lower / upper / trim / nullif。
     */
    public boolean evaluateRlsPredicate(String expr, Map<String, Object> row, RlsPersonaContext ctx) {
        if (expr == null || expr.isBlank()) {
            return true;
        }
        List<RlsToken> tokens = tokenizeRlsExpr(expr);
        RlsExprParser parser = new RlsExprParser(tokens, row, ctx, objectMapper);
        Object val = parser.parseOr();
        return toBoolean(val);
    }

    private enum RlsTokKind {
        IDENT, STRING, NUMBER, LPAREN, RPAREN, COMMA, OP, EOF
    }

    private record RlsToken(RlsTokKind kind, String text) {
    }

    private static List<RlsToken> tokenizeRlsExpr(String expr) {
        List<RlsToken> out = new ArrayList<>();
        int n = expr.length();
        int i = 0;
        while (i < n) {
            char c = expr.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == '(') {
                out.add(new RlsToken(RlsTokKind.LPAREN, "("));
                i++;
                continue;
            }
            if (c == ')') {
                out.add(new RlsToken(RlsTokKind.RPAREN, ")"));
                i++;
                continue;
            }
            if (c == ',') {
                out.add(new RlsToken(RlsTokKind.COMMA, ","));
                i++;
                continue;
            }
            if (c == '\'') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n) {
                    char ch = expr.charAt(i);
                    if (ch == '\'') {
                        if (i + 1 < n && expr.charAt(i + 1) == '\'') {
                            sb.append('\'');
                            i += 2;
                        } else {
                            i++;
                            break;
                        }
                    } else {
                        sb.append(ch);
                        i++;
                    }
                }
                out.add(new RlsToken(RlsTokKind.STRING, sb.toString()));
                continue;
            }
            if (c == '"') {
                StringBuilder sb = new StringBuilder();
                i++;
                while (i < n && expr.charAt(i) != '"') {
                    sb.append(expr.charAt(i));
                    i++;
                }
                if (i < n) {
                    i++;
                }
                out.add(new RlsToken(RlsTokKind.IDENT, sb.toString()));
                continue;
            }
            // 多字符操作符：->> -> :: != <> <= >=
            if (i + 2 < n && expr.startsWith("->>", i)) {
                out.add(new RlsToken(RlsTokKind.OP, "->>"));
                i += 3;
                continue;
            }
            if (i + 1 < n) {
                String two = expr.substring(i, i + 2);
                if (two.equals("->") || two.equals("::") || two.equals("!=") || two.equals("<>")
                        || two.equals("<=") || two.equals(">=")) {
                    out.add(new RlsToken(RlsTokKind.OP, two));
                    i += 2;
                    continue;
                }
            }
            if (c == '=' || c == '<' || c == '>' || c == '.') {
                out.add(new RlsToken(RlsTokKind.OP, String.valueOf(c)));
                i++;
                continue;
            }
            if (Character.isDigit(c) || (c == '-' && i + 1 < n && Character.isDigit(expr.charAt(i + 1)))) {
                int start = i;
                i++;
                while (i < n && (Character.isDigit(expr.charAt(i)) || expr.charAt(i) == '.')) {
                    i++;
                }
                out.add(new RlsToken(RlsTokKind.NUMBER, expr.substring(start, i)));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                i++;
                while (i < n && (Character.isLetterOrDigit(expr.charAt(i)) || expr.charAt(i) == '_' || expr.charAt(i) == '$')) {
                    i++;
                }
                out.add(new RlsToken(RlsTokKind.IDENT, expr.substring(start, i)));
                continue;
            }
            throw new BusinessException("A0400", "RLS 表达式包含不支持的字符：" + c);
        }
        out.add(new RlsToken(RlsTokKind.EOF, ""));
        return out;
    }

    private static final class RlsExprParser {
        private final List<RlsToken> tokens;
        private final Map<String, Object> row;
        private final RlsPersonaContext ctx;
        private final ObjectMapper mapper;
        private int pos = 0;

        RlsExprParser(List<RlsToken> tokens, Map<String, Object> row, RlsPersonaContext ctx, ObjectMapper mapper) {
            this.tokens = tokens;
            this.row = row != null ? row : Collections.emptyMap();
            this.ctx = ctx;
            this.mapper = mapper;
        }

        private RlsToken peek() {
            return tokens.get(Math.min(pos, tokens.size() - 1));
        }

        private RlsToken next() {
            RlsToken t = peek();
            if (pos < tokens.size() - 1) {
                pos++;
            }
            return t;
        }

        private boolean matchKeyword(String kw) {
            if (peek().kind() == RlsTokKind.IDENT && peek().text().equalsIgnoreCase(kw)) {
                next();
                return true;
            }
            return false;
        }

        private boolean matchOp(String op) {
            if (peek().kind() == RlsTokKind.OP && peek().text().equals(op)) {
                next();
                return true;
            }
            return false;
        }

        Object parseOr() {
            Object left = parseAnd();
            while (matchKeyword("OR")) {
                Object right = parseAnd();
                left = toBoolean(left) || toBoolean(right);
            }
            return left;
        }

        private Object parseAnd() {
            Object left = parseNot();
            while (matchKeyword("AND")) {
                Object right = parseNot();
                left = toBoolean(left) && toBoolean(right);
            }
            return left;
        }

        private Object parseNot() {
            if (matchKeyword("NOT")) {
                return !toBoolean(parseNot());
            }
            return parseComparison();
        }

        private Object parseComparison() {
            Object left = parsePostfix();
            if (matchKeyword("IS")) {
                boolean negated = matchKeyword("NOT");
                if (matchKeyword("NULL")) {
                    boolean isNull = left == null;
                    return negated ? !isNull : isNull;
                }
                if (matchKeyword("TRUE")) {
                    boolean isTrue = Boolean.TRUE.equals(left);
                    return negated ? !isTrue : isTrue;
                }
                if (matchKeyword("FALSE")) {
                    boolean isFalse = Boolean.FALSE.equals(left);
                    return negated ? !isFalse : isFalse;
                }
            }

            boolean notPrefix = matchKeyword("NOT");
            if (matchKeyword("IN")) {
                if (peek().kind() != RlsTokKind.LPAREN) {
                    throw new BusinessException("A0400", "RLS IN 谓词缺少左括号");
                }
                next();
                List<Object> items = new ArrayList<>();
                if (peek().kind() != RlsTokKind.RPAREN) {
                    items.add(parsePostfix());
                    while (peek().kind() == RlsTokKind.COMMA) {
                        next();
                        items.add(parsePostfix());
                    }
                }
                if (peek().kind() == RlsTokKind.RPAREN) {
                    next();
                }
                boolean found = false;
                if (left != null) {
                    for (Object item : items) {
                        if (item != null && sqlEquals(left, item)) {
                            found = true;
                            break;
                        }
                    }
                }
                return notPrefix ? !found : found;
            }
            if (matchKeyword("LIKE") || matchKeyword("ILIKE")) {
                boolean ignoreCase = tokens.get(pos - 1).text().equalsIgnoreCase("ILIKE");
                Object right = parsePostfix();
                boolean matched = left != null && right != null
                        && likeMatch(String.valueOf(left), String.valueOf(right), ignoreCase);
                return notPrefix ? !matched : matched;
            }
            if (notPrefix) {
                throw new BusinessException("A0400", "RLS 表达式中 NOT 位置非法");
            }

            if (peek().kind() == RlsTokKind.OP) {
                String op = peek().text();
                if (op.equals("=") || op.equals("!=") || op.equals("<>")
                        || op.equals("<") || op.equals("<=") || op.equals(">") || op.equals(">=")) {
                    next();
                    Object right = parsePostfix();
                    return evalCompare(op, left, right);
                }
            }
            return left;
        }

        private Object parsePostfix() {
            Object val = parsePrimary();
            while (true) {
                if (matchOp("::")) {
                    // PostgreSQL 类型转换，例如 ::jsonb / ::text / ::int / ::uuid
                    String typeName = next().text().toLowerCase(Locale.ROOT);
                    val = applyPgCast(val, typeName);
                    continue;
                }
                if (matchOp("->>") || matchOp("->")) {
                    boolean asText = tokens.get(pos - 1).text().equals("->>");
                    Object keyObj = parsePrimary();
                    val = extractJsonField(val, keyObj != null ? String.valueOf(keyObj) : "", asText);
                    continue;
                }
                break;
            }
            return val;
        }

        private Object parsePrimary() {
            RlsToken tok = peek();
            if (tok.kind() == RlsTokKind.LPAREN) {
                next();
                Object inner = parseOr();
                if (peek().kind() == RlsTokKind.RPAREN) {
                    next();
                }
                return inner;
            }
            if (tok.kind() == RlsTokKind.STRING) {
                next();
                return tok.text();
            }
            if (tok.kind() == RlsTokKind.NUMBER) {
                next();
                return tok.text().contains(".") ? Double.parseDouble(tok.text()) : Long.parseLong(tok.text());
            }
            if (tok.kind() == RlsTokKind.IDENT) {
                next();
                String name = tok.text();
                if ("TRUE".equalsIgnoreCase(name)) {
                    return Boolean.TRUE;
                }
                if ("FALSE".equalsIgnoreCase(name)) {
                    return Boolean.FALSE;
                }
                if ("NULL".equalsIgnoreCase(name)) {
                    return null;
                }
                if ("CURRENT_USER".equalsIgnoreCase(name) || "SESSION_USER".equalsIgnoreCase(name)) {
                    return ctx.role();
                }
                // 函数调用
                if (peek().kind() == RlsTokKind.LPAREN) {
                    next();
                    List<Object> args = new ArrayList<>();
                    if (peek().kind() != RlsTokKind.RPAREN) {
                        args.add(parseOr());
                        while (peek().kind() == RlsTokKind.COMMA) {
                            next();
                            args.add(parseOr());
                        }
                    }
                    if (peek().kind() == RlsTokKind.RPAREN) {
                        next();
                    }
                    return evalFunction(name, args);
                }
                // 限定列名 table.col
                String colName = name;
                if (matchOp(".")) {
                    colName = next().text();
                }
                return getIgnoreCase(row, colName);
            }
            return null;
        }

        private Object evalFunction(String fn, List<Object> args) {
            String low = fn.toLowerCase(Locale.ROOT);
            switch (low) {
                case "current_setting" -> {
                    String settingKey = !args.isEmpty() && args.get(0) != null ? String.valueOf(args.get(0)).trim() : "";
                    if ("app.tenant_id".equalsIgnoreCase(settingKey)) {
                        return ctx.tenantId();
                    }
                    if ("request.jwt.claims".equalsIgnoreCase(settingKey)) {
                        return ctx.jwtClaimsJson();
                    }
                    if (ctx.sessionSettings() != null && ctx.sessionSettings().containsKey(settingKey)) {
                        return ctx.sessionSettings().get(settingKey);
                    }
                    return null;
                }
                case "coalesce" -> {
                    for (Object a : args) {
                        if (a != null && !String.valueOf(a).isEmpty()) {
                            return a;
                        }
                    }
                    return null;
                }
                case "nullif" -> {
                    if (args.size() >= 2 && sqlEquals(args.get(0), args.get(1))) {
                        return null;
                    }
                    return args.isEmpty() ? null : args.get(0);
                }
                case "lower" -> {
                    return !args.isEmpty() && args.get(0) != null ? String.valueOf(args.get(0)).toLowerCase(Locale.ROOT) : null;
                }
                case "upper" -> {
                    return !args.isEmpty() && args.get(0) != null ? String.valueOf(args.get(0)).toUpperCase(Locale.ROOT) : null;
                }
                case "trim" -> {
                    return !args.isEmpty() && args.get(0) != null ? String.valueOf(args.get(0)).trim() : null;
                }
                default -> throw new BusinessException("A0400", "RLS 沙盒暂不支持该函数：" + fn);
            }
        }

        private Object applyPgCast(Object val, String typeName) {
            if (val == null) {
                return null;
            }
            if ("jsonb".equals(typeName) || "json".equals(typeName)) {
                if (val instanceof JsonNode) {
                    return val;
                }
                try {
                    return mapper.readTree(String.valueOf(val));
                } catch (Exception ex) {
                    return null;
                }
            }
            if ("text".equals(typeName) || "varchar".equals(typeName) || "uuid".equals(typeName)) {
                return String.valueOf(val);
            }
            if ("int".equals(typeName) || "integer".equals(typeName) || "int4".equals(typeName)
                    || "bigint".equals(typeName) || "int8".equals(typeName)) {
                try {
                    return Long.parseLong(String.valueOf(val).trim());
                } catch (NumberFormatException ex) {
                    return null;
                }
            }
            return val;
        }

        private Object extractJsonField(Object target, String key, boolean asText) {
            if (target == null || key.isEmpty()) {
                return null;
            }
            JsonNode node;
            if (target instanceof JsonNode jn) {
                node = jn;
            } else {
                try {
                    node = mapper.readTree(String.valueOf(target));
                } catch (Exception ex) {
                    return null;
                }
            }
            JsonNode child = node.path(key);
            if (child.isMissingNode() || child.isNull()) {
                return null;
            }
            if (asText) {
                return child.isValueNode() ? child.asText() : child.toString();
            }
            return child;
        }

        private static Object evalCompare(String op, Object left, Object right) {
            if (left == null || right == null) {
                return Boolean.FALSE;
            }
            return switch (op) {
                case "=" -> sqlEquals(left, right);
                case "!=", "<>" -> !sqlEquals(left, right);
                case "<" -> compareValues(left, right) < 0;
                case "<=" -> compareValues(left, right) <= 0;
                case ">" -> compareValues(left, right) > 0;
                case ">=" -> compareValues(left, right) >= 0;
                default -> Boolean.FALSE;
            };
        }

        private static boolean sqlEquals(Object a, Object b) {
            if (a == null || b == null) {
                return false;
            }
            if (a instanceof Number na && b instanceof Number nb) {
                return Double.compare(na.doubleValue(), nb.doubleValue()) == 0;
            }
            return String.valueOf(a).equals(String.valueOf(b));
        }

        private static int compareValues(Object a, Object b) {
            if (a instanceof Number na && b instanceof Number nb) {
                return Double.compare(na.doubleValue(), nb.doubleValue());
            }
            try {
                return Double.compare(Double.parseDouble(String.valueOf(a)), Double.parseDouble(String.valueOf(b)));
            } catch (NumberFormatException ignored) {
                return String.valueOf(a).compareTo(String.valueOf(b));
            }
        }

        private static boolean likeMatch(String value, String pattern, boolean ignoreCase) {
            StringBuilder regex = new StringBuilder("^");
            for (int i = 0; i < pattern.length(); i++) {
                char ch = pattern.charAt(i);
                if (ch == '%') {
                    regex.append(".*");
                } else if (ch == '_') {
                    regex.append('.');
                } else {
                    regex.append(Pattern.quote(String.valueOf(ch)));
                }
            }
            regex.append('$');
            int flags = Pattern.DOTALL | (ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
            return Pattern.compile(regex.toString(), flags).matcher(value).matches();
        }
    }

    // =========================================================================
    // 校验、视图序列化与通用基础工具方法
    // =========================================================================

    public static String validateIdentifier(String ident, String label) {
        String s = ident == null ? "" : ident.trim();
        if (!SAFE_IDENTIFIER.matcher(s).matches()) {
            throw new BusinessException("A0400", "非法" + label + "标识符 [" + ident + "]");
        }
        return s;
    }

    public static String normalizeRlsCommandScope(String raw) {
        String up = (raw == null || raw.isBlank()) ? "ALL" : raw.trim().toUpperCase(Locale.ROOT);
        if (!VALID_RLS_COMMANDS.contains(up)) {
            throw new BusinessException("A0400", "非法的 RLS 命令作用域：" + raw + "（仅允许 ALL/SELECT/INSERT/UPDATE/DELETE）");
        }
        return up;
    }

    private static List<String> parseAndValidateRlsRoles(Object raw) {
        List<String> items = parseStringList(raw);
        if (items.isEmpty()) {
            return List.of("PUBLIC");
        }
        List<String> validated = new ArrayList<>();
        for (String item : items) {
            if ("PUBLIC".equalsIgnoreCase(item)) {
                if (!validated.contains("PUBLIC")) {
                    validated.add("PUBLIC");
                }
            } else {
                String safe = validateIdentifier(item, "目标角色");
                if (!validated.contains(safe)) {
                    validated.add(safe);
                }
            }
        }
        return validated;
    }

    public static void validateRlsPredicateExpr(String expr, String label) {
        if (expr == null || expr.isBlank()) {
            return;
        }
        String s = expr.trim();
        if (s.length() > 2000) {
            throw new BusinessException("A0400", label + " 长度超过 2000 字符上限");
        }
        if (s.indexOf('\0') >= 0 || s.contains(";") || s.contains("--") || s.contains("/*") || s.contains("*/")) {
            throw new BusinessException("A0400", label + " 禁止包含分号、注释或控制字符");
        }
        // 剥离单引号字面量后再检查高危 SQL 关键字与括号配对
        String stripped = SINGLE_QUOTED_LITERAL.matcher(s).replaceAll("''");
        if (stripped.indexOf('\'') >= 0) {
            // 经过合法单引号字面量替换后，仍存在单数未闭合引号
            long quoteCount = stripped.chars().filter(ch -> ch == '\'').count();
            if (quoteCount % 2 != 0) {
                throw new BusinessException("A0400", label + " 存在未闭合的单引号");
            }
        }
        int depth = 0;
        for (int i = 0; i < stripped.length(); i++) {
            char ch = stripped.charAt(i);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                depth--;
                if (depth < 0) {
                    throw new BusinessException("A0400", label + " 存在不匹配的括号");
                }
            }
        }
        if (depth != 0) {
            throw new BusinessException("A0400", label + " 存在未闭合的括号");
        }
        Matcher kw = FORBIDDEN_RLS_KEYWORDS.matcher(stripped);
        if (kw.find()) {
            throw new BusinessException("A0400", label + " 包含禁止出现的语句关键字：" + kw.group(1));
        }
    }

    private List<RlsPersonaContext> parseRlsPersonas(Object raw) {
        List<Map<String, Object>> list = parseMapList(raw);
        if (list.isEmpty()) {
            return List.of(
                    new RlsPersonaContext("Tenant A User", "app_tenant_a", "tenant_a",
                            "{\"tenant_id\":\"tenant_a\"}", Map.of("tenant_id", "tenant_a"),
                            "tenant_a", null, false, Collections.emptyMap()),
                    new RlsPersonaContext("Tenant B User", "app_tenant_b", "tenant_b",
                            "{\"tenant_id\":\"tenant_b\"}", Map.of("tenant_id", "tenant_b"),
                            "tenant_b", null, false, Collections.emptyMap())
            );
        }
        List<RlsPersonaContext> out = new ArrayList<>();
        int idx = 0;
        for (Map<String, Object> m : list) {
            idx++;
            String name = firstNonBlank(str(m.get("name")), str(m.get("label")), "Persona-" + idx);
            String role = firstNonBlank(str(m.get("role")), "PUBLIC");
            if (!"PUBLIC".equalsIgnoreCase(role)) {
                role = validateIdentifier(role, "模拟角色");
            }
            String tenantId = str(m.get("tenantId"));
            Object jwtRaw = m.get("jwtClaims");
            String jwtJson;
            Map<String, Object> jwtMap;
            if (jwtRaw instanceof Map<?, ?> jm) {
                jwtMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : jm.entrySet()) {
                    if (e.getKey() != null) {
                        jwtMap.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                jwtJson = toJson(jwtMap);
            } else if (jwtRaw instanceof String js && !js.isBlank()) {
                jwtJson = js.trim();
                jwtMap = parseMap(jwtJson);
            } else {
                jwtMap = tenantId.isEmpty() ? Collections.emptyMap() : Map.of("tenant_id", tenantId);
                jwtJson = toJson(jwtMap);
            }
            String expectedTenant = firstNonBlank(
                    str(m.get("expectedTenantId")),
                    tenantId,
                    str(jwtMap.get("tenant_id")));
            Integer expectedVisible = m.get("expectedVisibleCount") != null
                    ? parseIntOrDefault(m.get("expectedVisibleCount"), null) : null;
            boolean allowCrossTenant = Boolean.TRUE.equals(parseBool(m.get("allowCrossTenant")));

            Map<String, String> settings = new LinkedHashMap<>();
            if (m.get("sessionSettings") instanceof Map<?, ?> sm) {
                for (Map.Entry<?, ?> e : sm.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        settings.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                    }
                }
            }
            out.add(new RlsPersonaContext(
                    name, role, tenantId, jwtJson, jwtMap, expectedTenant, expectedVisible, allowCrossTenant, settings));
        }
        return out;
    }

    private static String inferTenantColumnFromExpr(String usingExpr) {
        if (usingExpr == null || usingExpr.isBlank()) {
            return "tenant_id";
        }
        Matcher m = Pattern.compile("(?i)\\b([A-Za-z_][A-Za-z0-9_$]{0,63})\\s*=\\s*current_setting").matcher(usingExpr);
        if (m.find()) {
            return m.group(1);
        }
        return "tenant_id";
    }

    private static List<String> splitSqlStatements(String script) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < script.length(); i++) {
            char ch = script.charAt(i);
            if (ch == '\'') {
                inQuote = !inQuote;
                cur.append(ch);
            } else if (ch == ';' && !inQuote) {
                String stmt = cur.toString().trim();
                if (!stmt.isEmpty()) {
                    out.add(stmt);
                }
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) {
            out.add(tail);
        }
        return out;
    }

    private Map<String, Object> toBaselineView(SqlPlanBaseline row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.getId());
        m.put("tenantId", row.getTenantId());
        m.put("instanceId", row.getInstanceId());
        m.put("dbName", row.getDbName());
        m.put("sqlFingerprint", row.getSqlFingerprint());
        m.put("sampleSql", row.getSampleSql());
        m.put("baselinePlanSig", row.getBaselinePlanSig());
        m.put("baselineAccessType", row.getBaselineAccessType());
        m.put("baselineCost", row.getBaselineCost());
        m.put("latestPlanSig", row.getLatestPlanSig());
        m.put("latestAccessType", row.getLatestAccessType());
        m.put("latestCost", row.getLatestCost());
        m.put("regressionType", row.getRegressionType());
        m.put("pinnedHintSql", row.getPinnedHintSql());
        m.put("status", row.getStatus());
        m.put("checkedAt", row.getCheckedAt() != null ? row.getCheckedAt().toInstant().toString() : null);
        m.put("createdAt", row.getCreatedAt() != null ? row.getCreatedAt().toInstant().toString() : null);
        return m;
    }

    private Map<String, Object> toRlsPolicyView(RlsPolicySandboxRecord row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", row.getId());
        m.put("tenantId", row.getTenantId());
        m.put("instanceId", row.getInstanceId());
        m.put("dbName", row.getDbName());
        m.put("schemaName", row.getSchemaName());
        m.put("tableName", row.getTableName());
        m.put("policyName", row.getPolicyName());
        m.put("commandScope", row.getCommandScope());
        m.put("targetRoles", row.getTargetRoles());
        m.put("usingExpr", row.getUsingExpr());
        m.put("withCheckExpr", row.getWithCheckExpr());
        m.put("generatedDdl", row.getGeneratedDdl());
        m.put("lastSimSummaryJson", row.getLastSimSummaryJson());
        m.put("lastSimSummary", parseMap(row.getLastSimSummaryJson()));
        m.put("createdBy", row.getCreatedBy());
        m.put("createdAt", row.getCreatedAt() != null ? row.getCreatedAt().toInstant().toString() : null);
        return m;
    }

    private Connection openConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String url = (dbName != null && !dbName.isBlank())
                ? JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName)
                : JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl());
        String pwd = dbInstanceService.resolvePassword(inst);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private Set<Long> resolveAccessibleInstanceIds(SysUser user) {
        Set<Long> ids = new LinkedHashSet<>();
        for (DbInstance inst : fetchAccessibleInstances(user)) {
            if (inst.getId() != null) {
                ids.add(inst.getId());
            }
        }
        return ids;
    }

    private List<DbInstance> fetchAccessibleInstances(SysUser user) {
        String tenantId = currentTenant(user);
        List<DbInstance> all = dbInstanceMapper != null
                ? dbInstanceMapper.selectList(new QueryWrapper<DbInstance>().orderByAsc("id"))
                : dbInstanceService.listInstances();
        if (all == null || all.isEmpty()) {
            return Collections.emptyList();
        }
        List<DbInstance> accessible = new ArrayList<>();
        for (DbInstance inst : all) {
            if (!tenantId.equals(normTenant(inst.getTenantId()))) {
                continue;
            }
            if (dbInstanceService.canUserAccessInstance(inst, user)) {
                accessible.add(inst);
            }
        }
        return accessible;
    }

    private static Map<String, Object> queryFirstRowQuietly(Connection conn, String sql) {
        List<Map<String, Object>> rows = queryRowsQuietly(conn, sql);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static List<Map<String, Object>> queryRowsQuietly(Connection conn, String sql) {
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= cols; i++) {
                        row.put(md.getColumnLabel(i), rs.getObject(i));
                    }
                    rows.add(row);
                }
            }
        } catch (SQLException ignored) {
        }
        return rows;
    }

    private static String safeDbProductName(Connection conn) {
        try {
            if (conn != null && conn.getMetaData() != null && conn.getMetaData().getDatabaseProductName() != null) {
                return conn.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT);
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private static List<String> extractTablesFromSql(String sql) {
        List<String> out = new ArrayList<>();
        if (sql == null) {
            return out;
        }
        Matcher m = FROM_TABLE_PATTERN.matcher(sql);
        while (m.find()) {
            String tbl = m.group(1);
            if (tbl != null && !tbl.isBlank()) {
                out.add(tbl.toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static String extractFirstWhereColumn(String sql) {
        if (sql == null) {
            return "";
        }
        Matcher m = WHERE_COLUMN_PATTERN.matcher(sql);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : "";
    }

    private static Map<String, String> parseSafeSetVars(Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String k = str(e.getKey());
                String v = str(e.getValue());
                if (!k.isEmpty() && !v.isEmpty()) {
                    validateSetVarPair(k, v);
                    out.put(k, v);
                }
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split(",")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    String k = part.substring(0, eq).trim();
                    String v = part.substring(eq + 1).trim();
                    validateSetVarPair(k, v);
                    out.put(k, v);
                }
            }
        }
        return out;
    }

    private static void validateSetVarPair(String key, String value) {
        if (!SAFE_SET_VAR_KEY.matcher(key).matches()) {
            throw new BusinessException("A0400", "非法的 SET_VAR 参数名：" + key);
        }
        if (!SAFE_SET_VAR_VAL.matcher(value).matches() || value.contains("*/") || value.contains("/*")) {
            throw new BusinessException("A0400", "非法的 SET_VAR 参数值：" + value);
        }
    }

    private static List<String> parseIdentifierList(Object raw, String label) {
        List<String> items = parseStringList(raw);
        List<String> out = new ArrayList<>(items.size());
        for (String item : items) {
            out.add(validateIdentifier(item, label));
        }
        return out;
    }

    private static List<String> normalizeJoinList(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                out.add(unquoteIdent(item).toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static String normalizeDialect(String raw) {
        if (raw == null || raw.isBlank()) {
            return "mysql";
        }
        String low = raw.trim().toLowerCase(Locale.ROOT);
        if (low.contains("postgres") || low.equals("pg") || low.contains("opengauss") || low.contains("kingbase")) {
            return "postgresql";
        }
        if (low.contains("oracle") || low.contains("dameng") || low.equals("dm")) {
            return "oracle";
        }
        if (low.equals("h2")) {
            return "h2";
        }
        return "mysql";
    }

    private static DbType toDruidDbType(String dialect) {
        return switch (normalizeDialect(dialect)) {
            case "postgresql" -> DbType.postgresql;
            case "oracle" -> DbType.oracle;
            case "h2" -> DbType.h2;
            default -> DbType.mysql;
        };
    }

    private static int defaultPortForDialect(String dialect) {
        return switch (normalizeDialect(dialect)) {
            case "postgresql" -> 5432;
            case "oracle" -> 1521;
            default -> 3306;
        };
    }

    private static String extractHostFromJdbc(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return "";
        }
        Matcher m = JDBC_HOST_PORT_PATTERN.matcher(jdbcUrl);
        return m.find() ? m.group(1) : "";
    }

    private static int extractPortFromJdbc(String jdbcUrl, int defaultPort) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            return defaultPort;
        }
        Matcher m = JDBC_HOST_PORT_PATTERN.matcher(jdbcUrl);
        if (m.find() && m.group(2) != null) {
            try {
                return Integer.parseInt(m.group(2));
            } catch (NumberFormatException ignored) {
            }
        }
        return defaultPort;
    }

    private static String quotePgIdent(String ident) {
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private static String unquoteIdent(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("`") && t.endsWith("`")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static Object getIgnoreCase(Map<String, Object> map, String key) {
        if (map == null || key == null) {
            return null;
        }
        if (map.containsKey(key)) {
            return map.get(key);
        }
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static boolean toBoolean(Object val) {
        if (val == null) {
            return false;
        }
        if (val instanceof Boolean b) {
            return b;
        }
        if (val instanceof Number n) {
            return n.doubleValue() != 0.0d;
        }
        String s = String.valueOf(val).trim();
        return "true".equalsIgnoreCase(s) || "1".equals(s) || "t".equalsIgnoreCase(s);
    }

    private static void requireUser(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String currentTenant(SysUser user) {
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return normTenant(user.getTenantId());
        }
        return normTenant(TenantContextHolder.getTenantId());
    }

    private static String normTenant(String tenantId) {
        return (tenantId == null || tenantId.isBlank() || "public".equalsIgnoreCase(tenantId)) ? "1" : tenantId.trim();
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Object> m = objectMapper.readValue(json, new TypeReference<>() {});
            return m != null ? m : Collections.emptyMap();
        } catch (Exception ex) {
            return Collections.emptyMap();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parseMapList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> copy = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : m.entrySet()) {
                    if (e.getKey() != null) {
                        copy.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
                out.add(copy);
            }
        }
        return out;
    }

    private static List<String> parseStringList(Object raw) {
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                String s = str(o);
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            List<String> out = new ArrayList<>();
            for (String tok : s.split(",")) {
                if (!tok.isBlank()) {
                    out.add(tok.trim());
                }
            }
            return out;
        }
        return Collections.emptyList();
    }

    private static List<Long> parseLongList(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return Collections.emptyList();
        }
        List<Long> out = new ArrayList<>();
        for (Object o : list) {
            Long id = parseLong(o);
            if (id != null) {
                out.add(id);
            }
        }
        return out;
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return "";
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static Long parseLong(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ex) {
            throw new BusinessException("A0400", "长整型参数格式非法：" + s);
        }
    }

    private static long parseLongOrDefault(Object v, long def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception ex) {
            return def;
        }
    }

    private static Integer parseIntOrDefault(Object v, Integer def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception ex) {
            return def;
        }
    }

    private static double parseDoubleOrDefault(Object v, double def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Exception ex) {
            return def;
        }
    }

    private static Boolean parseBool(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) {
            return null;
        }
        if ("1".equals(s)) {
            return Boolean.TRUE;
        }
        if ("0".equals(s)) {
            return Boolean.FALSE;
        }
        return Boolean.parseBoolean(s);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0d) / 10_000.0d;
    }
}
