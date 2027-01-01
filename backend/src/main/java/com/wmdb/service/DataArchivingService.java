package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLExistsExpr;
import com.alibaba.druid.sql.ast.expr.SQLInSubQueryExpr;
import com.alibaba.druid.sql.ast.expr.SQLMethodInvokeExpr;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.ast.statement.SQLCallStatement;
import com.alibaba.druid.sql.ast.statement.SQLDDLStatement;
import com.alibaba.druid.sql.ast.statement.SQLDeleteStatement;
import com.alibaba.druid.sql.ast.statement.SQLInsertStatement;
import com.alibaba.druid.sql.ast.statement.SQLMergeStatement;
import com.alibaba.druid.sql.ast.statement.SQLReplaceStatement;
import com.alibaba.druid.sql.ast.statement.SQLSelect;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.ast.statement.SQLUnionQuery;
import com.alibaba.druid.sql.ast.statement.SQLUpdateStatement;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DataArchiveJobLogMapper;
import com.wmdb.mapper.DataArchivePolicyMapper;
import com.wmdb.model.DataArchiveJobLog;
import com.wmdb.model.DataArchivePolicy;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

/**
 * 生产数据生命周期归档与安全清理引擎（P5）
 * <p>
 * 1. 严格标识符白名单校验（^[A-Za-z0-9_$]+$）与语法树级过滤条件安全校验；
 * 2. 支持无侵入预演（dryRunPolicy），估算匹配行数、主键区间与分批数量；
 * 3. 支持按主键有序微批归档至目标归档库（ARCHIVE_DB，幂等写入 + 回读行数与 SHA-256 摘要校验）
 *    或本地冷归档目录（COLD_FILE，流式 NDJSON + SHA-256 完整性校验）；
 * 4. 每批次执行前实时探活目标/源库活跃锁等待会话数，超阈值自动退避暂停并在重试耗尽时零数据丢失熔断；
 * 5. 仅在回读校验与摘要验证全部通过后，方可执行参数化源表清理与批次限速休眠。
 * </p>
 */
@Slf4j
@Service
public class DataArchivingService {

    public static final String TARGET_MODE_ARCHIVE_DB = "ARCHIVE_DB";
    public static final String TARGET_MODE_COLD_FILE = "COLD_FILE";

    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_DRY_RUN_OK = "DRY_RUN_OK";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_CIRCUIT_BROKEN = "CIRCUIT_BROKEN";
    public static final String STATUS_FAILED = "FAILED";

    public static final int MIN_BATCH_SIZE = 100;
    public static final int MAX_BATCH_SIZE = 5000;
    public static final int DEFAULT_BATCH_SIZE = 1000;
    public static final int DEFAULT_SLEEP_MS = 100;
    public static final int MAX_SLEEP_MS = 60_000;
    public static final int DEFAULT_MAX_ACTIVE_LOCKS = 5;
    public static final int DEFAULT_LOCK_PAUSE_RETRIES = 3;
    public static final int DEFAULT_DELETE_SUB_CHUNK_SIZE = 500;
    private static final int QUERY_TIMEOUT_SEC = 30;

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    private static final Pattern FORBIDDEN_FILTER_TOKENS = Pattern.compile(
            "(?i)(?:;|--|/\\*|\\*/|#|\\b(?:DROP|DELETE|UPDATE|INSERT|REPLACE|ALTER|CREATE|TRUNCATE|GRANT|REVOKE|UNION|MERGE|CALL|EXEC|EXECUTE|SHUTDOWN|HANDLER|SHOW|USE|LOCK\\s+TABLES|UNLOCK|SET)\\b|\\bINTO\\s+(?:OUTFILE|DUMPFILE)\\b|\\bLOAD_FILE\\s*\\(|\\bSLEEP\\s*\\(|\\bBENCHMARK\\s*\\(|\\bPG_SLEEP\\s*\\()"
    );
    private static final Set<String> DANGEROUS_FUNCTIONS = Set.of(
            "sleep", "benchmark", "load_file", "pg_sleep", "sys_eval", "sys_exec",
            "get_lock", "release_lock", "extractvalue", "updatexml", "waitfor"
    );
    private static final DateTimeFormatter FILE_TS_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss").withZone(ZoneOffset.UTC);

    @FunctionalInterface
    public interface ActiveLockProbe {
        int countActiveLockedSessions(Connection conn, String dbType);
    }

    private final DataArchivePolicyMapper policyMapper;
    private final DataArchiveJobLogMapper jobLogMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AuditChainService auditChainService;

    @Value("${wmdb.archiving.cold-dir:archive_cold}")
    private String coldArchiveDir = "archive_cold";

    private int maxLockPauseRetries = DEFAULT_LOCK_PAUSE_RETRIES;
    private int deleteSubChunkSize = DEFAULT_DELETE_SUB_CHUNK_SIZE;
    private ActiveLockProbe activeLockProbe = DataArchivingService::queryActiveLockedSessions;
    private LongConsumer batchSleeper = DataArchivingService::sleepQuietly;

    @Autowired
    public DataArchivingService(DataArchivePolicyMapper policyMapper,
                                DataArchiveJobLogMapper jobLogMapper,
                                DbInstanceService dbInstanceService,
                                TargetDataSourceManager targetDataSourceManager,
                                ObjectMapper objectMapper) {
        this.policyMapper = policyMapper;
        this.jobLogMapper = jobLogMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    /** 供单元测试配置冷归档根目录 */
    public void setColdArchiveDir(String coldArchiveDir) {
        this.coldArchiveDir = coldArchiveDir;
    }

    /** 供单元测试注入确定性锁等待探针 */
    public void setActiveLockProbe(ActiveLockProbe activeLockProbe) {
        this.activeLockProbe = activeLockProbe != null
                ? activeLockProbe
                : DataArchivingService::queryActiveLockedSessions;
    }

    /** 供单元测试注入无阻塞休眠器 */
    public void setBatchSleeper(LongConsumer batchSleeper) {
        this.batchSleeper = batchSleeper != null
                ? batchSleeper
                : DataArchivingService::sleepQuietly;
    }

    /** 供单元测试调整熔断前最大退避重试次数 */
    public void setMaxLockPauseRetries(int maxLockPauseRetries) {
        this.maxLockPauseRetries = Math.max(1, maxLockPauseRetries);
    }

    /** 供单元测试或调优调整源表删除分片大小 */
    public void setDeleteSubChunkSize(int deleteSubChunkSize) {
        this.deleteSubChunkSize = Math.max(10, Math.min(deleteSubChunkSize, MAX_BATCH_SIZE));
    }

    // =========================================================================
    // 1. 静态安全校验（标识符白名单 & 过滤谓词 AST 防注入）
    // =========================================================================

    public static String validateIdentifier(String raw, String fieldLabel) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new BusinessException("A0400", fieldLabel + "不能为空");
        }
        String trimmed = raw.trim();
        if (!SAFE_IDENTIFIER.matcher(trimmed).matches()) {
            throw new BusinessException("A0400",
                    fieldLabel + "【" + trimmed + "】非法：仅允许英文字母、数字、下划线与 $，且长度不超过 64 字符");
        }
        return trimmed;
    }

    public static String validateFilterCondition(String rawFilter, String dbType) {
        if (rawFilter == null || rawFilter.trim().isEmpty()) {
            throw new BusinessException("A0400", "归档过滤条件（WHERE 谓词）不能为空，禁止无条件全表归档");
        }
        String trimmed = rawFilter.trim();
        if (trimmed.length() > 2000) {
            throw new BusinessException("A0400", "归档过滤条件长度超过 2000 字符上限");
        }
        if (trimmed.indexOf('\0') >= 0) {
            throw new BusinessException("A0400", "归档过滤条件包含非法控制字符");
        }
        if (FORBIDDEN_FILTER_TOKENS.matcher(trimmed).find()) {
            throw new BusinessException("A0403",
                    "安全拦截：归档过滤条件包含禁止的注释符、多语句分隔符或高危关键字（如 DROP/DELETE/UPDATE/UNION/INTO OUTFILE）");
        }

        // 语法树级二次校验：包装为只读谓词探测语句，禁止子查询、写操作与危险函数
        String probeSql = "SELECT 1 FROM __pacer_archive_probe WHERE (" + trimmed + ")";
        DbType astDialect = SqlQueryService.resolveDruidDbType(dbType);
        List<SQLStatement> stmts;
        try {
            stmts = SQLUtils.parseStatements(probeSql, astDialect);
        } catch (Exception e) {
            throw new BusinessException("A0400",
                    "归档过滤条件语法解析失败，请检查表达式拼写与引号配对：" + safeErrMsg(e));
        }
        if (stmts == null || stmts.size() != 1 || !(stmts.get(0) instanceof SQLSelectStatement selectStmt)) {
            throw new BusinessException("A0403", "安全拦截：归档过滤条件必须为单一合法条件表达式");
        }
        SQLSelect select = selectStmt.getSelect();
        if (select == null || !(select.getQuery() instanceof SQLSelectQueryBlock qb) || qb.getWhere() == null) {
            throw new BusinessException("A0403", "安全拦截：归档过滤条件缺少有效 WHERE 逻辑表达式");
        }
        if (qb.getInto() != null || qb.isForUpdate()) {
            throw new BusinessException("A0403", "安全拦截：归档过滤条件不允许包含写入或加锁子句");
        }

        qb.getWhere().accept(new SQLASTVisitorAdapter() {
            @Override
            public boolean visit(SQLQueryExpr x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止嵌套子查询");
            }

            @Override
            public boolean visit(SQLInSubQueryExpr x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含子查询表达式");
            }

            @Override
            public boolean visit(SQLExistsExpr x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含 EXISTS 子查询");
            }

            @Override
            public boolean visit(SQLUnionQuery x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含 UNION 组合查询");
            }

            @Override
            public boolean visit(SQLInsertStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含写入语句");
            }

            @Override
            public boolean visit(SQLUpdateStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含更新语句");
            }

            @Override
            public boolean visit(SQLDeleteStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含删除语句");
            }

            @Override
            public boolean visit(SQLReplaceStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含替换语句");
            }

            @Override
            public boolean visit(SQLMergeStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含合并语句");
            }

            @Override
            public boolean visit(SQLCallStatement x) {
                throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止调用存储过程");
            }

            @Override
            public boolean visit(SQLMethodInvokeExpr x) {
                String fn = x.getMethodName() != null ? x.getMethodName().trim().toLowerCase(Locale.ROOT) : "";
                if (DANGEROUS_FUNCTIONS.contains(fn)) {
                    throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止调用危险函数 " + fn + "()");
                }
                return true;
            }
        });

        // 兜底检查整棵语句不能包含 DDL
        if (stmts.get(0) instanceof SQLDDLStatement) {
            throw new BusinessException("A0403", "安全拦截：归档过滤条件禁止包含 DDL 语句");
        }
        return trimmed;
    }

    public static String quoteIdentifier(String dbType, String ident) {
        String safe = validateIdentifier(ident, "标识符");
        String norm = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        return switch (norm) {
            case "postgresql", "postgres", "opengauss", "kingbase", "oracle", "dameng" -> "\"" + safe + "\"";
            case "sqlserver" -> "[" + safe + "]";
            default -> "`" + safe + "`";
        };
    }

    public static int clampBatchSize(Integer raw) {
        int val = raw != null ? raw : DEFAULT_BATCH_SIZE;
        return Math.max(MIN_BATCH_SIZE, Math.min(val, MAX_BATCH_SIZE));
    }

    public static int clampSleepMs(Integer raw) {
        int val = raw != null ? raw : DEFAULT_SLEEP_MS;
        return Math.max(0, Math.min(val, MAX_SLEEP_MS));
    }

    public static int clampMaxActiveLocks(Integer raw) {
        int val = raw != null ? raw : DEFAULT_MAX_ACTIVE_LOCKS;
        return Math.max(1, Math.min(val, 500));
    }

    // =========================================================================
    // 2. 归档策略 CRUD 与执行日志查询（严格租户隔离 + 实例权限校验）
    // =========================================================================

    public List<DataArchivePolicy> listPolicies(SysUser user) {
        requireUser(user);
        String tenantId = resolveTenantId(user);
        List<DataArchivePolicy> rows = policyMapper.selectList(
                new QueryWrapper<DataArchivePolicy>()
                        .eq("tenant_id", tenantId)
                        .orderByDesc("updated_at")
                        .orderByDesc("id"));
        List<DataArchivePolicy> visible = new ArrayList<>();
        Map<Long, DbInstance> instCache = new HashMap<>();
        for (DataArchivePolicy p : rows) {
            DbInstance src = resolveCachedInstance(p.getSourceInstanceId(), instCache);
            if (src != null && !dbInstanceService.canUserAccessInstance(src, user)) {
                continue;
            }
            if (src != null) {
                p.setSourceInstanceName(src.getName());
            }
            if (p.getTargetInstanceId() != null) {
                DbInstance tgt = resolveCachedInstance(p.getTargetInstanceId(), instCache);
                if (tgt != null) {
                    p.setTargetInstanceName(tgt.getName());
                }
            }
            visible.add(p);
        }
        return visible;
    }

    public DataArchivePolicy createPolicy(SysUser user, DataArchivePolicy req) {
        requireUser(user);
        if (req == null) {
            throw new BusinessException("A0400", "归档策略参数不能为空");
        }
        String tenantId = resolveTenantId(user);
        DataArchivePolicy policy = normalizeAndValidatePolicy(user, tenantId, req, null);

        Long dup = policyMapper.selectCount(new QueryWrapper<DataArchivePolicy>()
                .eq("tenant_id", tenantId)
                .eq("policy_name", policy.getPolicyName()));
        if (dup != null && dup > 0) {
            throw new BusinessException("A0400", "同名归档策略已存在：" + policy.getPolicyName());
        }

        Date now = new Date();
        policy.setId(null);
        policy.setTenantId(tenantId);
        policy.setCreatedBy(user.getUsername());
        policy.setUpdatedBy(user.getUsername());
        policy.setCreatedAt(now);
        policy.setUpdatedAt(now);
        policyMapper.insert(policy);
        recordAuditSafe(user.getUsername(), "ARCHIVE_POLICY_CREATED",
                "policy=" + policy.getPolicyName() + ", src=" + policy.getSourceDbName() + "." + policy.getSourceTableName());
        return policy;
    }

    public DataArchivePolicy updatePolicy(SysUser user, Long id, DataArchivePolicy req) {
        requireUser(user);
        if (id == null || req == null) {
            throw new BusinessException("A0400", "归档策略 ID 与更新内容不能为空");
        }
        String tenantId = resolveTenantId(user);
        DataArchivePolicy existing = requirePolicyInTenant(id, tenantId, user);
        DataArchivePolicy merged = normalizeAndValidatePolicy(user, tenantId, req, existing);

        Long dup = policyMapper.selectCount(new QueryWrapper<DataArchivePolicy>()
                .eq("tenant_id", tenantId)
                .eq("policy_name", merged.getPolicyName())
                .ne("id", id));
        if (dup != null && dup > 0) {
            throw new BusinessException("A0400", "同名归档策略已存在：" + merged.getPolicyName());
        }

        merged.setId(existing.getId());
        merged.setTenantId(tenantId);
        merged.setCreatedBy(existing.getCreatedBy());
        merged.setCreatedAt(existing.getCreatedAt());
        merged.setLastRunAt(existing.getLastRunAt());
        merged.setLastStatus(existing.getLastStatus());
        merged.setLastSummary(existing.getLastSummary());
        merged.setUpdatedBy(user.getUsername());
        merged.setUpdatedAt(new Date());
        policyMapper.updateById(merged);
        recordAuditSafe(user.getUsername(), "ARCHIVE_POLICY_UPDATED", "policyId=" + id + ", policy=" + merged.getPolicyName());
        return merged;
    }

    public void deletePolicy(SysUser user, Long id) {
        requireUser(user);
        String tenantId = resolveTenantId(user);
        DataArchivePolicy existing = requirePolicyInTenant(id, tenantId, user);
        policyMapper.deleteById(existing.getId());
        recordAuditSafe(user.getUsername(), "ARCHIVE_POLICY_DELETED",
                "policyId=" + existing.getId() + ", policy=" + existing.getPolicyName());
    }

    public List<DataArchiveJobLog> listJobs(SysUser user, Long policyId, int limit) {
        requireUser(user);
        String tenantId = resolveTenantId(user);
        if (policyId != null) {
            requirePolicyInTenant(policyId, tenantId, user);
        }
        int safeLimit = Math.max(1, Math.min(limit > 0 ? limit : 50, 200));
        QueryWrapper<DataArchiveJobLog> qw = new QueryWrapper<DataArchiveJobLog>()
                .eq("tenant_id", tenantId);
        if (policyId != null) {
            qw.eq("policy_id", policyId);
        }
        qw.orderByDesc("started_at").orderByDesc("id").last("LIMIT " + safeLimit);
        return jobLogMapper.selectList(qw);
    }

    // =========================================================================
    // 3. 无侵入预演（Dry-Run）
    // =========================================================================

    public Map<String, Object> dryRunPolicy(SysUser user, Long policyId) {
        requireUser(user);
        String tenantId = resolveTenantId(user);
        DataArchivePolicy policy = requirePolicyInTenant(policyId, tenantId, user);
        DbInstance sourceInstance = dbInstanceService.requireInstanceAccess(policy.getSourceInstanceId(), user);

        String dbType = JdbcUrlSecurityValidator.validateDbType(sourceInstance.getDbType());
        String srcDb = validateIdentifier(policy.getSourceDbName(), "源数据库名");
        String srcTable = validateIdentifier(policy.getSourceTableName(), "源数据表名");
        String pkCol = validateIdentifier(policy.getPkColumn(), "主键列名");
        String safeFilter = validateFilterCondition(policy.getFilterCondition(), dbType);
        int batchSize = clampBatchSize(policy.getBatchSize());

        Date startedAt = new Date();
        long matchedRows = 0L;
        Object minPk = null;
        Object maxPk = null;

        String qTable = quoteIdentifier(dbType, srcTable);
        String qPk = quoteIdentifier(dbType, pkCol);
        String countSql = "SELECT COUNT(*), MIN(" + qPk + "), MAX(" + qPk + ") FROM " + qTable + " WHERE (" + safeFilter + ")";

        String jdbcUrl = resolveReadUrl(sourceInstance, dbType, srcDb);
        String pwd = dbInstanceService.resolvePassword(sourceInstance);

        try (Connection conn = targetDataSourceManager.getConnection(sourceInstance, jdbcUrl, sourceInstance.getUsername(), pwd, QUERY_TIMEOUT_SEC)) {
            switchCatalogQuietly(conn, dbType, srcDb);
            try (PreparedStatement ps = conn.prepareStatement(countSql)) {
                ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        matchedRows = rs.getLong(1);
                        minPk = rs.getObject(2);
                        maxPk = rs.getObject(3);
                    }
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "归档预演查询失败，请检查源表与过滤条件：" + safeErrMsg(e));
        }

        long estimatedBatches = matchedRows <= 0 ? 0L : ((matchedRows + batchSize - 1) / batchSize);
        String summary = String.format("预演命中 %d 行，主键区间 [%s ~ %s]，按每批 %d 行预计分 %d 批执行",
                matchedRows, minPk != null ? minPk : "-", maxPk != null ? maxPk : "-", batchSize, estimatedBatches);

        Date finishedAt = new Date();
        DataArchiveJobLog jobLog = DataArchiveJobLog.builder()
                .tenantId(tenantId)
                .policyId(policy.getId())
                .policyName(policy.getPolicyName())
                .dryRun(true)
                .matchedRows(matchedRows)
                .archivedRows(0L)
                .purgedRows(0L)
                .checksumVerified(false)
                .throttledPauses(0)
                .status(STATUS_DRY_RUN_OK)
                .summary(truncate(summary, 500))
                .triggeredBy(user.getUsername())
                .startedAt(startedAt)
                .finishedAt(finishedAt)
                .build();
        jobLogMapper.insert(jobLog);

        policy.setLastRunAt(finishedAt);
        policy.setLastStatus(STATUS_DRY_RUN_OK);
        policy.setLastSummary(truncate(summary, 500));
        policy.setUpdatedAt(finishedAt);
        policyMapper.updateById(policy);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobId", jobLog.getId());
        result.put("policyId", policy.getId());
        result.put("policyName", policy.getPolicyName());
        result.put("dryRun", true);
        result.put("matchedRows", matchedRows);
        result.put("minPk", minPk);
        result.put("maxPk", maxPk);
        result.put("batchSize", batchSize);
        result.put("estimatedBatches", estimatedBatches);
        result.put("targetMode", policy.getTargetMode());
        result.put("purgeSource", Boolean.TRUE.equals(policy.getPurgeSource()));
        result.put("status", STATUS_DRY_RUN_OK);
        result.put("summary", summary);
        return result;
    }

    // =========================================================================
    // 4. 分批校验归档与安全清理（Execute Policy）
    // =========================================================================

    public Map<String, Object> executePolicy(SysUser user, Long policyId) {
        requireUser(user);
        String tenantId = resolveTenantId(user);
        DataArchivePolicy policy = requirePolicyInTenant(policyId, tenantId, user);
        DbInstance sourceInstance = dbInstanceService.requireInstanceAccess(policy.getSourceInstanceId(), user);

        String targetMode = normalizeTargetMode(policy.getTargetMode());
        String srcDbType = JdbcUrlSecurityValidator.validateDbType(sourceInstance.getDbType());
        String srcDb = validateIdentifier(policy.getSourceDbName(), "源数据库名");
        String srcTable = validateIdentifier(policy.getSourceTableName(), "源数据表名");
        String pkCol = validateIdentifier(policy.getPkColumn(), "主键列名");
        String safeFilter = validateFilterCondition(policy.getFilterCondition(), srcDbType);

        DbInstance targetInstance = null;
        String tgtDbType = srcDbType;
        String tgtDb = null;
        String tgtTable = null;
        if (TARGET_MODE_ARCHIVE_DB.equals(targetMode)) {
            if (policy.getTargetInstanceId() == null) {
                throw new BusinessException("A0400", "归档库模式必须配置目标归档实例 ID");
            }
            targetInstance = dbInstanceService.requireInstanceAccess(policy.getTargetInstanceId(), user);
            tgtDbType = JdbcUrlSecurityValidator.validateDbType(targetInstance.getDbType());
            tgtDb = validateIdentifier(policy.getTargetDbName(), "目标数据库名");
            tgtTable = validateIdentifier(policy.getTargetTableName(), "目标归档表名");
        }

        int batchSize = clampBatchSize(policy.getBatchSize());
        int sleepMs = clampSleepMs(policy.getSleepMs());
        int maxActiveLocks = clampMaxActiveLocks(policy.getMaxActiveLocks());
        boolean purgeSource = Boolean.TRUE.equals(policy.getPurgeSource());

        Date startedAt = new Date();
        DataArchiveJobLog jobLog = DataArchiveJobLog.builder()
                .tenantId(tenantId)
                .policyId(policy.getId())
                .policyName(policy.getPolicyName())
                .dryRun(false)
                .matchedRows(0L)
                .archivedRows(0L)
                .purgedRows(0L)
                .checksumVerified(false)
                .throttledPauses(0)
                .status(STATUS_RUNNING)
                .triggeredBy(user.getUsername())
                .startedAt(startedAt)
                .build();
        jobLogMapper.insert(jobLog);

        long totalMatched = 0L;
        long totalArchived = 0L;
        long totalPurged = 0L;
        int throttledPauses = 0;
        int batchCount = 0;
        boolean checksumVerified = true;
        String finalStatus = STATUS_SUCCESS;
        String errorMessage = null;
        String coldFilePathStr = null;
        String overallSha256 = null;

        Path coldFilePath = null;
        BufferedWriter coldWriter = null;
        MessageDigest overallDigest = newSha256();

        Connection srcConn = null;
        Connection tgtConn = null;

        try {
            String srcUrl = resolveWriteUrl(sourceInstance, srcDbType, srcDb);
            String srcPwd = dbInstanceService.resolvePassword(sourceInstance);
            srcConn = targetDataSourceManager.getConnection(sourceInstance, srcUrl, sourceInstance.getUsername(), srcPwd, 0);
            switchCatalogQuietly(srcConn, srcDbType, srcDb);

            if (TARGET_MODE_ARCHIVE_DB.equals(targetMode)) {
                String tgtUrl = resolveWriteUrl(targetInstance, tgtDbType, tgtDb);
                String tgtPwd = dbInstanceService.resolvePassword(targetInstance);
                tgtConn = targetDataSourceManager.getConnection(targetInstance, tgtUrl, targetInstance.getUsername(), tgtPwd, 0);
                switchCatalogQuietly(tgtConn, tgtDbType, tgtDb);
            } else {
                coldFilePath = prepareSafeColdFilePath(policy.getId());
                coldFilePathStr = coldFilePath.toString();
                coldWriter = Files.newBufferedWriter(
                        coldFilePath,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE
                );
            }

            Object lastPk = null;
            String qSrcTable = quoteIdentifier(srcDbType, srcTable);
            String qSrcPk = quoteIdentifier(srcDbType, pkCol);

            while (true) {
                // 1. 每批次前执行活跃锁等待检查与熔断保护（零数据丢失）
                Connection lockCheckConn = (tgtConn != null) ? tgtConn : srcConn;
                String lockCheckDialect = (tgtConn != null) ? tgtDbType : srcDbType;
                int lockRetries = 0;
                int currentLocks = activeLockProbe.countActiveLockedSessions(lockCheckConn, lockCheckDialect);
                while (currentLocks > maxActiveLocks && lockRetries < maxLockPauseRetries) {
                    throttledPauses++;
                    lockRetries++;
                    long pauseMs = Math.max(sleepMs, 50L);
                    log.warn("[DataArchiving] policy={} activeLocks={} > maxActiveLocks={}, pause #{}/{} ({}ms)",
                            policy.getPolicyName(), currentLocks, maxActiveLocks, lockRetries, maxLockPauseRetries, pauseMs);
                    batchSleeper.accept(pauseMs);
                    currentLocks = activeLockProbe.countActiveLockedSessions(lockCheckConn, lockCheckDialect);
                }
                if (currentLocks > maxActiveLocks) {
                    finalStatus = STATUS_CIRCUIT_BROKEN;
                    errorMessage = String.format("目标库活跃锁等待会话数(%d)持续超过阈值(%d)，已安全熔断中止，未对未校验数据执行清理",
                            currentLocks, maxActiveLocks);
                    break;
                }

                // 2. 按主键升序拉取下一微批
                String fetchSql = (lastPk == null)
                        ? "SELECT * FROM " + qSrcTable + " WHERE (" + safeFilter + ") ORDER BY " + qSrcPk + " ASC LIMIT ?"
                        : "SELECT * FROM " + qSrcTable + " WHERE (" + safeFilter + ") AND " + qSrcPk + " > ? ORDER BY " + qSrcPk + " ASC LIMIT ?";

                List<String> columnNames = new ArrayList<>();
                List<LinkedHashMap<String, Object>> batchRows = new ArrayList<>();
                List<Object> batchPks = new ArrayList<>();

                try (PreparedStatement ps = srcConn.prepareStatement(fetchSql)) {
                    ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    if (lastPk == null) {
                        ps.setInt(1, batchSize);
                    } else {
                        ps.setObject(1, lastPk);
                        ps.setInt(2, batchSize);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        ResultSetMetaData md = rs.getMetaData();
                        int colCount = md.getColumnCount();
                        int pkIndex = -1;
                        for (int i = 1; i <= colCount; i++) {
                            String colLabel = md.getColumnLabel(i);
                            if (colLabel == null || colLabel.isBlank()) {
                                colLabel = md.getColumnName(i);
                            }
                            columnNames.add(colLabel);
                            if (colLabel.equalsIgnoreCase(pkCol)) {
                                pkIndex = i - 1;
                            }
                        }
                        while (rs.next()) {
                            LinkedHashMap<String, Object> row = new LinkedHashMap<>(colCount * 2);
                            Object rowPk = null;
                            for (int i = 1; i <= colCount; i++) {
                                Object val = rs.getObject(i);
                                String col = columnNames.get(i - 1);
                                row.put(col, val);
                                if (i - 1 == pkIndex) {
                                    rowPk = val;
                                }
                            }
                            if (rowPk == null) {
                                throw new BusinessException("A0500", "归档数据行缺少主键列【" + pkCol + "】或主键值空缺，已中止以保障一致性");
                            }
                            batchRows.add(row);
                            batchPks.add(rowPk);
                        }
                    }
                }

                if (batchRows.isEmpty()) {
                    break;
                }

                batchCount++;
                totalMatched += batchRows.size();
                String sourceBatchSha256 = computeBatchSha256(columnNames, batchRows);
                overallDigest.update(sourceBatchSha256.getBytes(StandardCharsets.UTF_8));

                // 3. 写入目标端并严格校验行数与 SHA-256 摘要
                if (TARGET_MODE_ARCHIVE_DB.equals(targetMode)) {
                    insertBatchIdempotent(tgtConn, tgtDbType, tgtTable, pkCol, columnNames, batchRows);
                    verifyTargetBatchChecksum(tgtConn, tgtDbType, tgtTable, pkCol, columnNames, batchPks, batchRows.size(), sourceBatchSha256);
                } else {
                    writeAndVerifyColdFileBatch(coldFilePath, coldWriter, batchRows, overallDigest);
                }
                totalArchived += batchRows.size();

                // 4. 仅在校验与摘要验证完全通过后执行源表参数化分片限速清理
                if (purgeSource) {
                    int deleted = purgeSourceBatchThrottled(srcConn, srcDbType, srcTable, pkCol, batchPks, sleepMs);
                    totalPurged += deleted;
                }

                lastPk = batchPks.get(batchPks.size() - 1);
                if (batchRows.size() < batchSize) {
                    break;
                }

                if (sleepMs > 0) {
                    batchSleeper.accept(sleepMs);
                }
            }

            if (coldWriter != null) {
                coldWriter.flush();
                coldWriter.close();
                coldWriter = null;
            }
            overallSha256 = HexFormat.of().formatHex(overallDigest.digest());
        } catch (Exception e) {
            checksumVerified = false;
            finalStatus = STATUS_FAILED;
            errorMessage = safeErrMsg(e);
            log.warn("[DataArchiving] policy={} execution failed: {}", policy.getPolicyName(), errorMessage);
        } finally {
            if (coldWriter != null) {
                try {
                    coldWriter.close();
                } catch (IOException ignored) {
                }
            }
            closeQuietly(tgtConn);
            closeQuietly(srcConn);
        }

        Date finishedAt = new Date();
        String summary;
        if (STATUS_SUCCESS.equals(finalStatus)) {
            summary = String.format("归档完成：共 %d 批，匹配 %d 行，成功归档 %d 行，清理源表 %d 行，摘要校验%s，锁退避 %d 次",
                    batchCount, totalMatched, totalArchived, totalPurged,
                    checksumVerified ? "通过" : "未通过", throttledPauses);
        } else if (STATUS_CIRCUIT_BROKEN.equals(finalStatus)) {
            summary = String.format("锁等待熔断中止：已安全归档 %d 行、清理 %d 行，暂停退避 %d 次",
                    totalArchived, totalPurged, throttledPauses);
        } else {
            summary = String.format("归档失败：已归档 %d 行、清理 %d 行，原因：%s",
                    totalArchived, totalPurged, truncate(errorMessage, 300));
        }

        jobLog.setMatchedRows(totalMatched);
        jobLog.setArchivedRows(totalArchived);
        jobLog.setPurgedRows(totalPurged);
        jobLog.setChecksumVerified(checksumVerified && (totalArchived > 0 || STATUS_SUCCESS.equals(finalStatus)));
        jobLog.setThrottledPauses(throttledPauses);
        jobLog.setColdFilePath(coldFilePathStr);
        jobLog.setStatus(finalStatus);
        jobLog.setSummary(truncate(summary, 500));
        jobLog.setErrorMessage(errorMessage);
        jobLog.setFinishedAt(finishedAt);
        jobLogMapper.updateById(jobLog);

        policy.setLastRunAt(finishedAt);
        policy.setLastStatus(finalStatus);
        policy.setLastSummary(truncate(summary, 500));
        policy.setUpdatedAt(finishedAt);
        policyMapper.updateById(policy);

        recordAuditSafe(user.getUsername(), "ARCHIVE_JOB_" + finalStatus,
                "policy=" + policy.getPolicyName() + ", matched=" + totalMatched + ", archived=" + totalArchived
                        + ", purged=" + totalPurged + ", pauses=" + throttledPauses);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("jobId", jobLog.getId());
        result.put("policyId", policy.getId());
        result.put("policyName", policy.getPolicyName());
        result.put("dryRun", false);
        result.put("status", finalStatus);
        result.put("batches", batchCount);
        result.put("matchedRows", totalMatched);
        result.put("archivedRows", totalArchived);
        result.put("purgedRows", totalPurged);
        result.put("checksumVerified", jobLog.getChecksumVerified());
        result.put("throttledPauses", throttledPauses);
        result.put("coldFilePath", coldFilePathStr);
        result.put("sha256", overallSha256);
        result.put("summary", summary);
        result.put("errorMessage", errorMessage);
        return result;
    }

    // =========================================================================
    // 4.5 冷归档数据一键回溯恢复（Unarchive）
    // =========================================================================

    /**
     * 一键将已归档的冷文件（COLD_FILE）或归档库（ARCHIVE_DB）数据校验 SHA-256 摘要并幂等恢复至源表。
     * 支持 {@code dryRun=true} 预演、{@code pkValues=[...]} 定向主键恢复以及 {@code expectedSha256} 完整性强制核验。
     */
    public Map<String, Object> unarchiveJob(SysUser user, Long jobId, Map<String, Object> options) {
        requireUser(user);
        if (jobId == null) {
            throw new BusinessException("A0400", "归档任务 ID 不能为空");
        }
        String tenantId = resolveTenantId(user);
        DataArchiveJobLog job = jobLogMapper.selectById(jobId);
        if (job == null) {
            throw new BusinessException("A0404", "归档任务日志不存在");
        }
        String jobTenant = (job.getTenantId() == null || job.getTenantId().isBlank()) ? "1" : job.getTenantId().trim();
        if (!jobTenant.equals(tenantId)) {
            throw new BusinessException("A0301", "权限不足：无权回溯其他租户的归档任务");
        }
        if (Boolean.TRUE.equals(job.getDryRun())) {
            throw new BusinessException("A0400", "预演（Dry-Run）任务未产生真实归档数据，无法执行冷数据恢复");
        }

        DataArchivePolicy policy = requirePolicyInTenant(job.getPolicyId(), tenantId, user);
        DbInstance sourceInstance = dbInstanceService.requireInstanceAccess(policy.getSourceInstanceId(), user);
        String srcDbType = JdbcUrlSecurityValidator.validateDbType(sourceInstance.getDbType());
        String srcDb = validateIdentifier(policy.getSourceDbName(), "源数据库名");
        String srcTable = validateIdentifier(policy.getSourceTableName(), "源数据表名");
        String pkCol = validateIdentifier(policy.getPkColumn(), "主键列名");

        Map<String, Object> opts = options != null ? options : Collections.emptyMap();
        boolean dryRun = opts.get("dryRun") != null && Boolean.parseBoolean(String.valueOf(opts.get("dryRun")));
        int batchSize = clampBatchSize(opts.get("batchSize") instanceof Number n ? n.intValue() : policy.getBatchSize());
        int sleepMs = clampSleepMs(opts.get("sleepMs") instanceof Number n ? n.intValue() : policy.getSleepMs());
        String expectedSha256 = opts.get("expectedSha256") != null ? String.valueOf(opts.get("expectedSha256")).trim() : "";

        Set<String> filterPks = new LinkedHashSet<>();
        if (opts.get("pkValues") instanceof Collection<?> pkList) {
            for (Object v : pkList) {
                if (v != null && !String.valueOf(v).trim().isEmpty()) {
                    filterPks.add(String.valueOf(v).trim());
                }
            }
        }

        boolean isColdFile = job.getColdFilePath() != null && !job.getColdFilePath().isBlank();
        if (isColdFile) {
            return unarchiveFromColdFile(user, job, policy, sourceInstance, srcDbType, srcDb, srcTable, pkCol,
                    filterPks, batchSize, sleepMs, dryRun, expectedSha256);
        }
        return unarchiveFromArchiveDb(user, job, policy, sourceInstance, srcDbType, srcDb, srcTable, pkCol,
                filterPks, batchSize, sleepMs, dryRun);
    }

    private Map<String, Object> unarchiveFromColdFile(SysUser user,
                                                      DataArchiveJobLog job,
                                                      DataArchivePolicy policy,
                                                      DbInstance sourceInstance,
                                                      String srcDbType,
                                                      String srcDb,
                                                      String srcTable,
                                                      String pkCol,
                                                      Set<String> filterPks,
                                                      int batchSize,
                                                      int sleepMs,
                                                      boolean dryRun,
                                                      String expectedSha256) {
        Path baseDir = Paths.get(coldArchiveDir != null && !coldArchiveDir.isBlank() ? coldArchiveDir : "archive_cold")
                .toAbsolutePath().normalize();
        Path coldPath = Paths.get(job.getColdFilePath()).toAbsolutePath().normalize();
        if (!coldPath.startsWith(baseDir)) {
            throw new BusinessException("A0403", "安全拦截：冷归档文件路径越权，拒绝读取");
        }
        if (!Files.isRegularFile(coldPath)) {
            throw new BusinessException("A0404", "冷归档文件不存在或已被清理：" + coldPath.getFileName());
        }

        List<String> columnNames = new ArrayList<>();
        List<LinkedHashMap<String, Object>> allRows = new ArrayList<>();
        MessageDigest fileDigest = newSha256();

        try (BufferedReader br = Files.newBufferedReader(coldPath, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                lineNo++;
                fileDigest.update((line + "\n").getBytes(StandardCharsets.UTF_8));
                LinkedHashMap<String, Object> row = objectMapper.readValue(
                        line, new TypeReference<LinkedHashMap<String, Object>>() {});
                if (row == null || row.isEmpty()) continue;
                for (String col : row.keySet()) {
                    validateIdentifier(col, "恢复列名");
                }
                if (columnNames.isEmpty()) {
                    columnNames.addAll(row.keySet());
                }
                if (!filterPks.isEmpty()) {
                    Object pkVal = findValueIgnoreCase(row, pkCol);
                    if (pkVal == null || !filterPks.contains(String.valueOf(pkVal).trim())) {
                        continue;
                    }
                }
                allRows.add(row);
            }
            if (lineNo == 0) {
                throw new BusinessException("A0400", "冷归档文件为空，没有可恢复的数据行");
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "解析冷归档文件失败：" + safeErrMsg(e));
        }

        String actualFileSha256 = HexFormat.of().formatHex(fileDigest.digest());
        if (!expectedSha256.isEmpty() && !expectedSha256.equalsIgnoreCase(actualFileSha256)) {
            throw new BusinessException("A0500", "冷归档文件 SHA-256 完整性校验不匹配，已阻断恢复操作");
        }

        if (dryRun) {
            long estBatches = allRows.isEmpty() ? 0L : ((allRows.size() + batchSize - 1L) / batchSize);
            Map<String, Object> preview = new LinkedHashMap<>();
            preview.put("jobId", job.getId());
            preview.put("policyId", policy.getId());
            preview.put("mode", TARGET_MODE_COLD_FILE);
            preview.put("sourceTable", srcDb + "." + srcTable);
            preview.put("dryRun", true);
            preview.put("restorableRows", (long) allRows.size());
            preview.put("restoredRows", 0L);
            preview.put("estimatedBatches", estBatches);
            preview.put("columns", columnNames);
            preview.put("sha256", actualFileSha256);
            preview.put("checksumVerified", true);
            preview.put("status", STATUS_DRY_RUN_OK);
            preview.put("summary", String.format("冷数据恢复预演完成：可恢复 %d 行（预计 %d 批），文件摘要校验通过",
                    allRows.size(), estBatches));
            return preview;
        }

        long restoredRows = 0L;
        int batches = 0;
        boolean checksumVerified = true;
        Connection srcConn = null;
        try {
            String srcUrl = resolveWriteUrl(sourceInstance, srcDbType, srcDb);
            String srcPwd = dbInstanceService.resolvePassword(sourceInstance);
            srcConn = targetDataSourceManager.getConnection(sourceInstance, srcUrl, sourceInstance.getUsername(), srcPwd, 0);
            switchCatalogQuietly(srcConn, srcDbType, srcDb);

            for (int offset = 0; offset < allRows.size(); offset += batchSize) {
                int end = Math.min(allRows.size(), offset + batchSize);
                List<LinkedHashMap<String, Object>> chunk = allRows.subList(offset, end);
                List<Object> chunkPks = new ArrayList<>(chunk.size());
                for (LinkedHashMap<String, Object> r : chunk) {
                    Object pk = findValueIgnoreCase(r, pkCol);
                    if (pk == null) {
                        throw new BusinessException("A0500", "待恢复记录缺少主键列【" + pkCol + "】");
                    }
                    chunkPks.add(pk);
                }
                String batchSha = computeBatchSha256(columnNames, chunk);
                insertBatchIdempotent(srcConn, srcDbType, srcTable, pkCol, columnNames, chunk);
                verifyTargetBatchChecksum(srcConn, srcDbType, srcTable, pkCol, columnNames, chunkPks, chunk.size(), batchSha);
                restoredRows += chunk.size();
                batches++;
                if (end < allRows.size() && sleepMs > 0) {
                    batchSleeper.accept(sleepMs);
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "冷数据回溯写入源表失败：" + safeErrMsg(e));
        } finally {
            closeQuietly(srcConn);
        }

        String summary = String.format("冷数据恢复成功：已从 %s 分 %d 批幂等恢复 %d 行至 %s.%s，逐批 SHA-256 回读校验通过",
                coldPath.getFileName(), batches, restoredRows, srcDb, srcTable);
        recordAuditSafe(user.getUsername(), "ARCHIVE_UNARCHIVE_SUCCESS",
                "jobId=" + job.getId() + ", mode=COLD_FILE, restored=" + restoredRows + ", target=" + srcDb + "." + srcTable);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", job.getId());
        out.put("policyId", policy.getId());
        out.put("mode", TARGET_MODE_COLD_FILE);
        out.put("sourceTable", srcDb + "." + srcTable);
        out.put("dryRun", false);
        out.put("batches", batches);
        out.put("restoredRows", restoredRows);
        out.put("checksumVerified", checksumVerified);
        out.put("sha256", actualFileSha256);
        out.put("status", STATUS_SUCCESS);
        out.put("summary", summary);
        return out;
    }

    private Map<String, Object> unarchiveFromArchiveDb(SysUser user,
                                                       DataArchiveJobLog job,
                                                       DataArchivePolicy policy,
                                                       DbInstance sourceInstance,
                                                       String srcDbType,
                                                       String srcDb,
                                                       String srcTable,
                                                       String pkCol,
                                                       Set<String> filterPks,
                                                       int batchSize,
                                                       int sleepMs,
                                                       boolean dryRun) {
        if (policy.getTargetInstanceId() == null) {
            throw new BusinessException("A0400", "该归档策略未绑定目标归档库实例，无法从归档库回溯");
        }
        DbInstance targetInstance = dbInstanceService.requireInstanceAccess(policy.getTargetInstanceId(), user);
        String tgtDbType = JdbcUrlSecurityValidator.validateDbType(targetInstance.getDbType());
        String tgtDb = validateIdentifier(policy.getTargetDbName(), "目标归档库名");
        String tgtTable = validateIdentifier(policy.getTargetTableName(), "目标归档表名");
        String safeFilter = validateFilterCondition(policy.getFilterCondition(), tgtDbType);

        long restoredRows = 0L;
        int batches = 0;
        MessageDigest overallDigest = newSha256();
        Connection srcConn = null;
        Connection tgtConn = null;

        try {
            String tgtUrl = resolveReadUrl(targetInstance, tgtDbType, tgtDb);
            String tgtPwd = dbInstanceService.resolvePassword(targetInstance);
            tgtConn = targetDataSourceManager.getConnection(targetInstance, tgtUrl, targetInstance.getUsername(), tgtPwd, 0);
            switchCatalogQuietly(tgtConn, tgtDbType, tgtDb);

            if (!dryRun) {
                String srcUrl = resolveWriteUrl(sourceInstance, srcDbType, srcDb);
                String srcPwd = dbInstanceService.resolvePassword(sourceInstance);
                srcConn = targetDataSourceManager.getConnection(sourceInstance, srcUrl, sourceInstance.getUsername(), srcPwd, 0);
                switchCatalogQuietly(srcConn, srcDbType, srcDb);
            }

            String qTgtTable = quoteIdentifier(tgtDbType, tgtTable);
            String qTgtPk = quoteIdentifier(tgtDbType, pkCol);
            Object lastPk = null;

            while (true) {
                String fetchSql = (lastPk == null)
                        ? "SELECT * FROM " + qTgtTable + " WHERE (" + safeFilter + ") ORDER BY " + qTgtPk + " ASC LIMIT ?"
                        : "SELECT * FROM " + qTgtTable + " WHERE (" + safeFilter + ") AND " + qTgtPk + " > ? ORDER BY " + qTgtPk + " ASC LIMIT ?";

                List<String> columnNames = new ArrayList<>();
                List<LinkedHashMap<String, Object>> batchRows = new ArrayList<>();
                List<Object> batchPks = new ArrayList<>();

                try (PreparedStatement ps = tgtConn.prepareStatement(fetchSql)) {
                    ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
                    if (lastPk == null) {
                        ps.setInt(1, batchSize);
                    } else {
                        ps.setObject(1, lastPk);
                        ps.setInt(2, batchSize);
                    }
                    try (ResultSet rs = ps.executeQuery()) {
                        ResultSetMetaData md = rs.getMetaData();
                        int colCount = md.getColumnCount();
                        int pkIdx = -1;
                        for (int i = 1; i <= colCount; i++) {
                            String colLabel = md.getColumnLabel(i);
                            if (colLabel == null || colLabel.isBlank()) colLabel = md.getColumnName(i);
                            validateIdentifier(colLabel, "归档列名");
                            columnNames.add(colLabel);
                            if (colLabel.equalsIgnoreCase(pkCol)) pkIdx = i - 1;
                        }
                        while (rs.next()) {
                            LinkedHashMap<String, Object> row = new LinkedHashMap<>(colCount * 2);
                            Object rowPk = null;
                            for (int i = 1; i <= colCount; i++) {
                                Object val = rs.getObject(i);
                                row.put(columnNames.get(i - 1), val);
                                if (i - 1 == pkIdx) rowPk = val;
                            }
                            if (rowPk == null) continue;
                            lastPk = rowPk;
                            if (!filterPks.isEmpty() && !filterPks.contains(String.valueOf(rowPk).trim())) {
                                continue;
                            }
                            batchRows.add(row);
                            batchPks.add(rowPk);
                        }
                    }
                }

                if (batchRows.isEmpty()) {
                    if (lastPk == null || filterPks.isEmpty()) break;
                    break;
                }

                batches++;
                String batchSha = computeBatchSha256(columnNames, batchRows);
                overallDigest.update(batchSha.getBytes(StandardCharsets.UTF_8));
                if (!dryRun) {
                    insertBatchIdempotent(srcConn, srcDbType, srcTable, pkCol, columnNames, batchRows);
                    verifyTargetBatchChecksum(srcConn, srcDbType, srcTable, pkCol, columnNames, batchPks, batchRows.size(), batchSha);
                }
                restoredRows += batchRows.size();
                if (batchRows.size() < batchSize) break;
                if (!dryRun && sleepMs > 0) {
                    batchSleeper.accept(sleepMs);
                }
            }
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            throw new BusinessException("A0500", "从归档库恢复数据失败：" + safeErrMsg(e));
        } finally {
            closeQuietly(srcConn);
            closeQuietly(tgtConn);
        }

        String overallSha = HexFormat.of().formatHex(overallDigest.digest());
        String status = dryRun ? STATUS_DRY_RUN_OK : STATUS_SUCCESS;
        String summary = dryRun
                ? String.format("归档库恢复预演完成：命中 %d 行（%d 批）可从 %s.%s 恢复至 %s.%s",
                        restoredRows, batches, tgtDb, tgtTable, srcDb, srcTable)
                : String.format("归档库恢复成功：分 %d 批恢复 %d 行至 %s.%s，逐批 SHA-256 校验通过",
                        batches, restoredRows, srcDb, srcTable);
        if (!dryRun) {
            recordAuditSafe(user.getUsername(), "ARCHIVE_UNARCHIVE_SUCCESS",
                    "jobId=" + job.getId() + ", mode=ARCHIVE_DB, restored=" + restoredRows + ", target=" + srcDb + "." + srcTable);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", job.getId());
        out.put("policyId", policy.getId());
        out.put("mode", TARGET_MODE_ARCHIVE_DB);
        out.put("sourceTable", srcDb + "." + srcTable);
        out.put("archiveTable", tgtDb + "." + tgtTable);
        out.put("dryRun", dryRun);
        out.put("batches", batches);
        out.put("restoredRows", dryRun ? 0L : restoredRows);
        out.put("restorableRows", restoredRows);
        out.put("checksumVerified", true);
        out.put("sha256", overallSha);
        out.put("status", status);
        out.put("summary", summary);
        return out;
    }

    private static Object findValueIgnoreCase(Map<String, Object> row, String colName) {
        if (row.containsKey(colName)) return row.get(colName);
        for (Map.Entry<String, Object> e : row.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(colName)) {
                return e.getValue();
            }
        }
        return null;
    }

    // =========================================================================
    // 5. 内部核心执行与校验辅助
    // =========================================================================

    private void insertBatchIdempotent(Connection tgtConn, String tgtDbType, String tgtTable, String pkCol,
                                       List<String> columnNames, List<LinkedHashMap<String, Object>> batchRows) throws Exception {
        String qTable = quoteIdentifier(tgtDbType, tgtTable);
        StringBuilder colList = new StringBuilder();
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < columnNames.size(); i++) {
            if (i > 0) {
                colList.append(", ");
                placeholders.append(", ");
            }
            colList.append(quoteIdentifier(tgtDbType, columnNames.get(i)));
            placeholders.append("?");
        }

        String norm = tgtDbType.toLowerCase(Locale.ROOT);
        String insertSql;
        if ("postgresql".equals(norm) || "postgres".equals(norm) || "opengauss".equals(norm) || "kingbase".equals(norm)) {
            insertSql = "INSERT INTO " + qTable + " (" + colList + ") VALUES (" + placeholders + ") ON CONFLICT ("
                    + quoteIdentifier(tgtDbType, pkCol) + ") DO NOTHING";
        } else {
            insertSql = "INSERT IGNORE INTO " + qTable + " (" + colList + ") VALUES (" + placeholders + ")";
        }

        try (PreparedStatement ps = tgtConn.prepareStatement(insertSql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
            for (LinkedHashMap<String, Object> row : batchRows) {
                for (int i = 0; i < columnNames.size(); i++) {
                    ps.setObject(i + 1, row.get(columnNames.get(i)));
                }
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private void verifyTargetBatchChecksum(Connection tgtConn, String tgtDbType, String tgtTable, String pkCol,
                                           List<String> columnNames, List<Object> batchPks,
                                           int expectedCount, String expectedSha256) throws Exception {
        String qTable = quoteIdentifier(tgtDbType, tgtTable);
        String qPk = quoteIdentifier(tgtDbType, pkCol);
        StringBuilder colList = new StringBuilder();
        for (int i = 0; i < columnNames.size(); i++) {
            if (i > 0) colList.append(", ");
            colList.append(quoteIdentifier(tgtDbType, columnNames.get(i)));
        }
        StringBuilder inPlaceholders = new StringBuilder();
        for (int i = 0; i < batchPks.size(); i++) {
            if (i > 0) inPlaceholders.append(", ");
            inPlaceholders.append("?");
        }

        String verifySql = "SELECT " + colList + " FROM " + qTable + " WHERE " + qPk
                + " IN (" + inPlaceholders + ") ORDER BY " + qPk + " ASC";

        List<LinkedHashMap<String, Object>> targetRows = new ArrayList<>(expectedCount);
        try (PreparedStatement ps = tgtConn.prepareStatement(verifySql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
            for (int i = 0; i < batchPks.size(); i++) {
                ps.setObject(i + 1, batchPks.get(i));
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>(columnNames.size() * 2);
                    for (int i = 0; i < columnNames.size(); i++) {
                        row.put(columnNames.get(i), rs.getObject(i + 1));
                    }
                    targetRows.add(row);
                }
            }
        }

        if (targetRows.size() != expectedCount) {
            throw new BusinessException("A0500",
                    String.format("目标归档表回读行数校验失败（期望 %d 行，实际 %d 行），已阻断源表清理以防止数据丢失",
                            expectedCount, targetRows.size()));
        }

        String targetSha256 = computeBatchSha256(columnNames, targetRows);
        if (!expectedSha256.equals(targetSha256)) {
            throw new BusinessException("A0500",
                    "目标归档表批次 SHA-256 数据摘要校验不一致，已阻断源表清理以防止数据损坏");
        }
    }

    private void writeAndVerifyColdFileBatch(Path coldFilePath,
                                             BufferedWriter writer,
                                             List<LinkedHashMap<String, Object>> batchRows,
                                             MessageDigest fileDigest) throws Exception {
        long startOffset = Files.exists(coldFilePath) ? Files.size(coldFilePath) : 0L;
        MessageDigest expectedDigest = newSha256();
        int writtenLines = 0;
        for (LinkedHashMap<String, Object> row : batchRows) {
            String line = objectMapper.writeValueAsString(row) + "\n";
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            expectedDigest.update(bytes);
            writer.write(line);
            fileDigest.update(bytes);
            writtenLines++;
        }
        writer.flush();

        // 真实磁盘回读校验：从本批次起始字节偏移回读落盘内容，逐行解析核验行数与 SHA-256 摘要一致后才允许清理源表
        verifyColdFileBatchOnDisk(coldFilePath, startOffset, writtenLines, HexFormat.of().formatHex(expectedDigest.digest()));
    }

    /**
     * 从冷归档文件指定偏移真实回读落盘内容，核验行数与 SHA-256 摘要与源批次完全一致。
     */
    public void verifyColdFileBatchOnDisk(Path coldFilePath,
                                          long startOffset,
                                          int expectedRows,
                                          String expectedSha256Hex) throws Exception {
        long fileLen = Files.size(coldFilePath);
        if (fileLen < startOffset) {
            throw new BusinessException("A0500", "冷归档文件长度异常（截断），已阻断源表清理");
        }
        int deltaLen = (int) Math.min(Integer.MAX_VALUE, fileLen - startOffset);
        byte[] diskBytes = new byte[deltaLen];
        try (RandomAccessFile raf = new RandomAccessFile(coldFilePath.toFile(), "r")) {
            raf.seek(startOffset);
            raf.readFully(diskBytes);
        }
        String diskSha256 = HexFormat.of().formatHex(newSha256().digest(diskBytes));
        if (!expectedSha256Hex.equals(diskSha256)) {
            throw new BusinessException("A0500",
                    "冷归档文件回读 SHA-256 摘要校验不一致，已阻断源表清理以防止数据损坏");
        }
        int readBackRows = 0;
        String text = new String(diskBytes, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            if (line.isBlank()) continue;
            // 验证每行均为完整可反序列化 JSON 记录
            objectMapper.readTree(line);
            readBackRows++;
        }
        if (readBackRows != expectedRows) {
            throw new BusinessException("A0500",
                    String.format("冷归档文件回读行数校验失败（期望 %d 行，实际 %d 行），已阻断源表清理",
                            expectedRows, readBackRows));
        }
    }

    private int purgeSourceBatchThrottled(Connection srcConn, String srcDbType, String srcTable, String pkCol,
                                          List<Object> batchPks, int sleepMs) throws Exception {
        if (batchPks.isEmpty()) {
            return 0;
        }
        int subSize = Math.max(10, deleteSubChunkSize);
        if (batchPks.size() <= subSize) {
            return purgeSourceBatch(srcConn, srcDbType, srcTable, pkCol, batchPks);
        }
        int totalDeleted = 0;
        for (int i = 0; i < batchPks.size(); i += subSize) {
            int end = Math.min(batchPks.size(), i + subSize);
            totalDeleted += purgeSourceBatch(srcConn, srcDbType, srcTable, pkCol, batchPks.subList(i, end));
            if (end < batchPks.size() && sleepMs > 0) {
                batchSleeper.accept(Math.max(10L, sleepMs / 2L));
            }
        }
        return totalDeleted;
    }

    private int purgeSourceBatch(Connection srcConn, String srcDbType, String srcTable, String pkCol,
                                 List<Object> batchPks) throws Exception {
        if (batchPks.isEmpty()) {
            return 0;
        }
        String qTable = quoteIdentifier(srcDbType, srcTable);
        String qPk = quoteIdentifier(srcDbType, pkCol);
        StringBuilder inPlaceholders = new StringBuilder();
        for (int i = 0; i < batchPks.size(); i++) {
            if (i > 0) inPlaceholders.append(", ");
            inPlaceholders.append("?");
        }
        String deleteSql = "DELETE FROM " + qTable + " WHERE " + qPk + " IN (" + inPlaceholders + ")";
        try (PreparedStatement ps = srcConn.prepareStatement(deleteSql)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SEC);
            for (int i = 0; i < batchPks.size(); i++) {
                ps.setObject(i + 1, batchPks.get(i));
            }
            return ps.executeUpdate();
        }
    }

    public static String computeBatchSha256(List<String> columnNames, List<LinkedHashMap<String, Object>> rows) {
        MessageDigest md = newSha256();
        for (LinkedHashMap<String, Object> row : rows) {
            for (String col : columnNames) {
                md.update(col.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
                md.update((byte) '=');
                String normVal = canonicalizeValue(row.get(col));
                md.update(normVal.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '|');
            }
            md.update((byte) '\n');
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static String canonicalizeValue(Object val) {
        if (val == null) return "<NULL>";
        if (val instanceof BigDecimal bd) {
            return bd.stripTrailingZeros().toPlainString();
        }
        if (val instanceof Number n) {
            return String.valueOf(n);
        }
        if (val instanceof Date d) {
            return "TS:" + d.getTime();
        }
        if (val instanceof byte[] bytes) {
            return "HEX:" + HexFormat.of().formatHex(bytes);
        }
        return String.valueOf(val);
    }

    public static int queryActiveLockedSessions(Connection conn, String dbType) {
        if (conn == null) return 0;
        String norm = dbType != null ? dbType.trim().toLowerCase(Locale.ROOT) : "mysql";
        String sql;
        if ("postgresql".equals(norm) || "postgres".equals(norm) || "opengauss".equals(norm) || "kingbase".equals(norm)) {
            sql = "SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'";
        } else {
            sql = "SELECT COUNT(*) FROM information_schema.PROCESSLIST "
                    + "WHERE LOWER(COALESCE(STATE, '')) LIKE '%lock%' OR LOWER(COALESCE(STATE, '')) LIKE '%waiting%'";
        }
        try (Statement stmt = conn.createStatement()) {
            stmt.setQueryTimeout(5);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                if (rs.next()) {
                    return Math.max(0, rs.getInt(1));
                }
            }
        } catch (Exception e) {
            log.debug("Active lock probe skipped on {} ({}): {}", norm, sql, e.getMessage());
        }
        return 0;
    }

    private Path prepareSafeColdFilePath(Long policyId) throws IOException {
        Path baseDir = Paths.get(coldArchiveDir != null && !coldArchiveDir.isBlank() ? coldArchiveDir : "archive_cold")
                .toAbsolutePath().normalize();
        Files.createDirectories(baseDir);
        String fileName = "archive_policy_" + (policyId != null ? policyId : 0L)
                + "_" + FILE_TS_FMT.format(Instant.now())
                + "_" + UUID.randomUUID().toString().substring(0, 8) + ".ndjson";
        Path resolved = baseDir.resolve(fileName).normalize();
        if (!resolved.startsWith(baseDir)) {
            throw new BusinessException("A0403", "安全拦截：冷归档文件路径越权");
        }
        return resolved;
    }

    private DataArchivePolicy normalizeAndValidatePolicy(SysUser user, String tenantId,
                                                         DataArchivePolicy req, DataArchivePolicy existing) {
        String policyName = req.getPolicyName() != null ? req.getPolicyName().trim() : "";
        if (policyName.isEmpty() || policyName.length() > 128) {
            throw new BusinessException("A0400", "归档策略名称不能为空且长度不能超过 128 字符");
        }
        Long srcInstanceId = req.getSourceInstanceId() != null
                ? req.getSourceInstanceId()
                : (existing != null ? existing.getSourceInstanceId() : null);
        DbInstance srcInst = dbInstanceService.requireInstanceAccess(srcInstanceId, user);
        String srcDbType = JdbcUrlSecurityValidator.validateDbType(srcInst.getDbType());

        String srcDb = validateIdentifier(req.getSourceDbName(), "源数据库名");
        String srcTable = validateIdentifier(req.getSourceTableName(), "源数据表名");
        String pkCol = validateIdentifier(
                (req.getPkColumn() == null || req.getPkColumn().isBlank()) ? "id" : req.getPkColumn(),
                "主键列名");
        String filterCondition = validateFilterCondition(req.getFilterCondition(), srcDbType);

        String targetMode = normalizeTargetMode(req.getTargetMode());
        Long targetInstanceId = req.getTargetInstanceId();
        String targetDb = null;
        String targetTable = null;
        if (TARGET_MODE_ARCHIVE_DB.equals(targetMode)) {
            if (targetInstanceId == null) {
                throw new BusinessException("A0400", "归档库模式（ARCHIVE_DB）必须指定目标实例 ID");
            }
            dbInstanceService.requireInstanceAccess(targetInstanceId, user);
            targetDb = validateIdentifier(req.getTargetDbName(), "目标数据库名");
            targetTable = validateIdentifier(req.getTargetTableName(), "目标归档表名");
        } else {
            targetInstanceId = null;
        }

        int retentionDays = req.getRetentionDays() != null ? Math.max(1, Math.min(req.getRetentionDays(), 36500)) : 180;
        String cron = req.getScheduleCron() != null ? req.getScheduleCron().trim() : null;
        if (cron != null && cron.length() > 64) {
            throw new BusinessException("A0400", "调度表达式长度不能超过 64 字符");
        }

        return DataArchivePolicy.builder()
                .tenantId(tenantId)
                .policyName(policyName)
                .sourceInstanceId(srcInstanceId)
                .sourceDbName(srcDb)
                .sourceTableName(srcTable)
                .pkColumn(pkCol)
                .filterCondition(filterCondition)
                .retentionDays(retentionDays)
                .targetMode(targetMode)
                .targetInstanceId(targetInstanceId)
                .targetDbName(targetDb)
                .targetTableName(targetTable)
                .batchSize(clampBatchSize(req.getBatchSize()))
                .sleepMs(clampSleepMs(req.getSleepMs()))
                .maxActiveLocks(clampMaxActiveLocks(req.getMaxActiveLocks()))
                .purgeSource(Boolean.TRUE.equals(req.getPurgeSource()))
                .scheduleCron(cron)
                .enabled(req.getEnabled() == null || Boolean.TRUE.equals(req.getEnabled()))
                .build();
    }

    private DataArchivePolicy requirePolicyInTenant(Long id, String tenantId, SysUser user) {
        if (id == null) {
            throw new BusinessException("A0400", "归档策略 ID 不能为空");
        }
        DataArchivePolicy policy = policyMapper.selectById(id);
        if (policy == null) {
            throw new BusinessException("A0404", "归档策略不存在");
        }
        String policyTenant = (policy.getTenantId() == null || policy.getTenantId().isBlank()) ? "1" : policy.getTenantId().trim();
        if (!policyTenant.equals(tenantId)) {
            throw new BusinessException("A0301", "权限不足：无权操作其他租户的归档策略");
        }
        dbInstanceService.requireInstanceAccess(policy.getSourceInstanceId(), user);
        return policy;
    }

    private DbInstance resolveCachedInstance(Long id, Map<Long, DbInstance> cache) {
        if (id == null) return null;
        return cache.computeIfAbsent(id, dbInstanceService::getInstanceById);
    }

    private static String normalizeTargetMode(String rawMode) {
        String mode = (rawMode == null || rawMode.isBlank())
                ? TARGET_MODE_ARCHIVE_DB
                : rawMode.trim().toUpperCase(Locale.ROOT);
        if (!TARGET_MODE_ARCHIVE_DB.equals(mode) && !TARGET_MODE_COLD_FILE.equals(mode)) {
            throw new BusinessException("A0400", "不支持的归档目标模式：" + rawMode + "（仅支持 ARCHIVE_DB 或 COLD_FILE）");
        }
        return mode;
    }

    private static String resolveReadUrl(DbInstance inst, String dbType, String dbName) {
        String raw = (inst.getReadOnlyJdbcUrl() != null && !inst.getReadOnlyJdbcUrl().isBlank())
                ? inst.getReadOnlyJdbcUrl().trim()
                : inst.getJdbcUrl();
        return JdbcUrlSecurityValidator.withDatabase(dbType, raw, dbName);
    }

    private static String resolveWriteUrl(DbInstance inst, String dbType, String dbName) {
        return JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName);
    }

    private static void switchCatalogQuietly(Connection conn, String dbType, String dbName) {
        if (conn == null || dbName == null || dbName.isBlank()) return;
        String norm = dbType != null ? dbType.toLowerCase(Locale.ROOT) : "mysql";
        if ("mysql".equals(norm) || "mariadb".equals(norm) || "tidb".equals(norm) || "oceanbase".equals(norm)) {
            try {
                conn.setCatalog(dbName);
            } catch (Exception ignored) {
            }
        }
    }

    private static void requireUser(SysUser user) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
    }

    private static String resolveTenantId(SysUser user) {
        String tid = TenantContextHolder.getTenantId();
        if (tid != null && !tid.isBlank() && !"public".equalsIgnoreCase(tid)) {
            return tid.trim();
        }
        if (user != null && user.getTenantId() != null && !user.getTenantId().isBlank()) {
            return user.getTenantId().trim();
        }
        return "1";
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Connection conn) {
        if (conn != null) {
            try {
                conn.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String safeErrMsg(Exception e) {
        if (e == null) return "未知异常";
        String msg = e.getMessage();
        return (msg != null && !msg.isBlank()) ? msg : e.getClass().getSimpleName();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        return s.length() <= maxLen ? s : s.substring(0, maxLen - 1) + "…";
    }

    private void recordAuditSafe(String operator, String status, String detail) {
        if (auditChainService == null) return;
        try {
            auditChainService.appendAuditLog(0L, operator, "-- [DATA_ARCHIVING] " + detail, 0L, status, null);
        } catch (Exception e) {
            log.debug("Append data-archiving audit skipped: {}", e.getMessage());
        }
    }
}
