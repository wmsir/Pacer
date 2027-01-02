package com.wmdb.service;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLExpr;
import com.alibaba.druid.sql.ast.SQLOrderBy;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOpExpr;
import com.alibaba.druid.sql.ast.expr.SQLBinaryOperator;
import com.alibaba.druid.sql.ast.expr.SQLIdentifierExpr;
import com.alibaba.druid.sql.ast.expr.SQLInListExpr;
import com.alibaba.druid.sql.ast.expr.SQLPropertyExpr;
import com.alibaba.druid.sql.ast.statement.SQLSelectGroupByClause;
import com.alibaba.druid.sql.ast.statement.SQLSelectOrderByItem;
import com.alibaba.druid.sql.ast.statement.SQLSelectQueryBlock;
import com.alibaba.druid.sql.ast.statement.SQLSelectStatement;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.AshWaitSampleMapper;
import com.wmdb.mapper.IndexWhatifExperimentMapper;
import com.wmdb.model.AshWaitSample;
import com.wmdb.model.DbInstance;
import com.wmdb.model.IndexWhatifExperiment;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ASH 活跃会话历史等待采样诊断与假想/不可见索引金丝雀压测模拟服务（V17）
 * <ol>
 *   <li>多引擎实时活跃会话采样（MySQL {@code performance_schema / PROCESSLIST}、PostgreSQL {@code pg_stat_activity}、
 *       Oracle/达梦 {@code V$SESSION}、SQL Server {@code sys.dm_exec_requests}、H2 安全降级），自动归一化至
 *       {@code CPU / IO / LOCK / NETWORK / COMMIT / OTHER} 六大等待分类，聚合堆叠时间桶、Top SQL 指纹与根阻塞链；</li>
 *   <li>零物理副作用假想索引模拟（PostgreSQL {@code hypopg} 虚拟索引优先，无扩展或异构引擎自动启用回滚沙箱下的
 *       {@code EXPLAIN} + 最左前缀选择率代价模型）与 MySQL 8 {@code ALTER INDEX ... INVISIBLE/VISIBLE} 金丝雀灰度验证。</li>
 * </ol>
 */
@Slf4j
@Service
public class AshAndIndexSimulatorService {

    public static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[A-Za-z0-9_$]{1,64}$");
    public static final List<String> WAIT_CATEGORIES = List.of("CPU", "IO", "LOCK", "NETWORK", "COMMIT", "OTHER");

    private static final int PROBE_TIMEOUT_SEC = 10;
    private static final Pattern PG_COST_PATTERN = Pattern.compile("cost=[0-9.]+\\.\\.([0-9.]+)");
    private static final Pattern STRING_LITERAL_RE = Pattern.compile("'(?:''|\\\\.|[^'])*'");
    private static final Pattern NUMERIC_LITERAL_RE = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");
    private static final DateTimeFormatter BUCKET_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);

    private final AshWaitSampleMapper ashSampleMapper;
    private final IndexWhatifExperimentMapper indexExperimentMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ObjectMapper objectMapper;

    private Clock clock = Clock.systemDefaultZone();

    public record ObservedActiveSession(
            String sessionId,
            String dbName,
            String rawWaitClass,
            String rawWaitEvent,
            String stateOrCommand,
            String blockingSessionId,
            String rawSql) {
    }

    @Autowired
    public AshAndIndexSimulatorService(
            AshWaitSampleMapper ashSampleMapper,
            IndexWhatifExperimentMapper indexExperimentMapper,
            DbInstanceService dbInstanceService,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) ObjectMapper objectMapper) {
        this.ashSampleMapper = ashSampleMapper;
        this.indexExperimentMapper = indexExperimentMapper;
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public void setClock(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemDefaultZone();
    }

    // =========================================================================
    // 1. ASH 活跃会话历史实时采样与时间轴阻塞分析
    // =========================================================================

    public Map<String, Object> captureAshSample(SysUser user, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "ASH 采样请求参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = str(req.get("dbName"));
        return captureAshSample(user, instanceId, dbName);
    }

    public Map<String, Object> captureAshSample(SysUser user, Long instanceId, String dbName) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String filterDb = (dbName == null || dbName.isBlank()) ? "" : JdbcUrlSecurityValidator.validateDbName(dbName);
        String connectDb = !filterDb.isEmpty() ? filterDb
                : (instance.getDatabaseName() != null ? JdbcUrlSecurityValidator.validateDbName(instance.getDatabaseName()) : "");

        Date sampledAt = Date.from(clock.instant());
        String tenantId = currentTenant(user);
        List<ObservedActiveSession> rawSessions = new ArrayList<>();
        String probeStatus = "LIVE_SAMPLED";
        String probeMessage = "已完成活跃会话等待事件实时采样";

        try (Connection conn = openConnection(instance, dbType, connectDb, PROBE_TIMEOUT_SEC)) {
            try {
                conn.setReadOnly(true);
            } catch (Exception ignored) {
            }
            rawSessions = queryActiveSessionsByEngine(conn, dbType, filterDb);
        } catch (Exception ex) {
            log.warn("实例 {} ASH 实时会话采样降级: {}", instance.getName(), ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "目标实例暂时不可达或缺少系统会话视图权限：" + SqlQueryService.sanitizeDbError(ex);
        }

        // 按 (waitCategory, waitEvent, dbName, blockingSessionId, sqlFingerprint) 聚合当前采样帧
        Map<String, AshWaitSample> aggregated = new LinkedHashMap<>();
        Map<String, Integer> categoryCounts = new LinkedHashMap<>();
        for (String cat : WAIT_CATEGORIES) {
            categoryCounts.put(cat, 0);
        }

        for (ObservedActiveSession s : rawSessions) {
            if (!filterDb.isEmpty() && s.dbName() != null && !s.dbName().isBlank()
                    && !filterDb.equalsIgnoreCase(s.dbName())) {
                continue;
            }
            String category = classifyWaitCategory(dbType, s.rawWaitClass(), s.rawWaitEvent(), s.stateOrCommand());
            String eventName = (s.rawWaitEvent() != null && !s.rawWaitEvent().isBlank())
                    ? truncate(s.rawWaitEvent().trim(), 128)
                    : ("CPU".equals(category) ? "ON_CPU" : category + "_WAIT");
            String sanitizedSql = sanitizeSampleSql(s.rawSql());
            String fingerprint = sanitizedSql.isEmpty() ? null : computeSqlFingerprint(sanitizedSql);
            String blocker = (s.blockingSessionId() != null && !s.blockingSessionId().isBlank()
                    && !"0".equals(s.blockingSessionId().trim()))
                    ? truncate(s.blockingSessionId().trim(), 64)
                    : null;
            String effectiveDb = (s.dbName() != null && !s.dbName().isBlank())
                    ? truncate(s.dbName().trim(), 128)
                    : (filterDb.isEmpty() ? connectDb : filterDb);

            String aggKey = category + "|" + eventName + "|" + nz(effectiveDb) + "|" + nz(blocker) + "|" + nz(fingerprint);
            AshWaitSample sample = aggregated.get(aggKey);
            if (sample == null) {
                sample = AshWaitSample.builder()
                        .tenantId(tenantId)
                        .instanceId(instance.getId())
                        .dbName(effectiveDb.isEmpty() ? null : effectiveDb)
                        .sampledAt(sampledAt)
                        .waitCategory(category)
                        .waitEvent(eventName)
                        .activeSessions(1)
                        .blockingSessionId(blocker)
                        .sqlFingerprint(fingerprint)
                        .sampleSql(sanitizedSql.isEmpty() ? null : truncate(sanitizedSql, 2000))
                        .build();
                aggregated.put(aggKey, sample);
            } else {
                sample.setActiveSessions(sample.getActiveSessions() + 1);
            }
            categoryCounts.merge(category, 1, Integer::sum);
        }

        List<Map<String, Object>> persistedViews = new ArrayList<>(aggregated.size());
        for (AshWaitSample row : aggregated.values()) {
            ashSampleMapper.insert(row);
            persistedViews.add(toAshSampleView(row));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instance.getId());
        out.put("instanceName", instance.getName());
        out.put("dbType", dbType);
        out.put("dbName", filterDb);
        out.put("sampledAt", sampledAt.toInstant().toString());
        out.put("probeStatus", probeStatus);
        out.put("probeMessage", probeMessage);
        out.put("totalActiveSessions", rawSessions.size());
        out.put("persistedGroups", persistedViews.size());
        out.put("categoryBreakdown", categoryCounts);
        out.put("samples", persistedViews);
        return out;
    }

    public Map<String, Object> getAshTimeline(SysUser user, Long instanceId, Integer minutes) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        int windowMinutes = clamp(minutes != null ? minutes : 60, 1, 1440);
        Instant now = clock.instant();
        Date cutoff = Date.from(now.minus(windowMinutes, ChronoUnit.MINUTES));

        List<AshWaitSample> rows = ashSampleMapper.selectList(
                new QueryWrapper<AshWaitSample>()
                        .eq("tenant_id", currentTenant(user))
                        .eq("instance_id", instance.getId())
                        .ge("sampled_at", cutoff)
                        .orderByAsc("sampled_at")
                        .orderByAsc("id")
                        .last("LIMIT 5000"));
        if (rows == null) {
            rows = Collections.emptyList();
        }

        // 1. 堆叠时间桶聚合（按分钟对齐）
        Map<String, Map<String, Object>> bucketMap = new LinkedHashMap<>();
        Map<String, Long> categoryTotals = new LinkedHashMap<>();
        for (String cat : WAIT_CATEGORIES) {
            categoryTotals.put(cat, 0L);
        }
        long grandTotalSessions = 0L;

        // 2. Top SQL 指纹与阻塞链统计
        Map<String, SqlFingerprintAcc> sqlAccMap = new LinkedHashMap<>();
        Map<String, BlockerAcc> blockerAccMap = new LinkedHashMap<>();
        Set<String> sessionsKnownToBeBlocked = new HashSet<>();

        for (AshWaitSample sample : rows) {
            Date ts = sample.getSampledAt() != null ? sample.getSampledAt() : Date.from(now);
            String bucketKey = BUCKET_FMT.format(ts.toInstant());
            String cat = normalizeCategory(sample.getWaitCategory());
            int count = sample.getActiveSessions() != null && sample.getActiveSessions() > 0
                    ? sample.getActiveSessions() : 1;

            Map<String, Object> bucket = bucketMap.computeIfAbsent(bucketKey, k -> {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("bucketTime", k);
                for (String c : WAIT_CATEGORIES) {
                    b.put(c, 0);
                }
                b.put("totalActiveSessions", 0);
                return b;
            });
            bucket.put(cat, ((Number) bucket.get(cat)).intValue() + count);
            bucket.put("totalActiveSessions", ((Number) bucket.get("totalActiveSessions")).intValue() + count);

            categoryTotals.merge(cat, (long) count, Long::sum);
            grandTotalSessions += count;

            if (sample.getSqlFingerprint() != null && !sample.getSqlFingerprint().isBlank()) {
                SqlFingerprintAcc acc = sqlAccMap.computeIfAbsent(
                        sample.getSqlFingerprint(), k -> new SqlFingerprintAcc(k, sample.getSampleSql()));
                acc.totalWaitWeight += count;
                acc.sampleCount++;
                acc.byCategory.merge(cat, count, Integer::sum);
                if (acc.sampleSql == null && sample.getSampleSql() != null) {
                    acc.sampleSql = sample.getSampleSql();
                }
            }

            if (sample.getBlockingSessionId() != null && !sample.getBlockingSessionId().isBlank()) {
                String blockerId = sample.getBlockingSessionId().trim();
                BlockerAcc bAcc = blockerAccMap.computeIfAbsent(blockerId, BlockerAcc::new);
                bAcc.blockedSessionWeight += count;
                bAcc.sampleHits++;
                if (sample.getWaitEvent() != null) {
                    bAcc.waitEvents.add(sample.getWaitEvent());
                }
                if (bAcc.victimSampleSql == null && sample.getSampleSql() != null) {
                    bAcc.victimSampleSql = sample.getSampleSql();
                }
                // 支持格式 "102->101"（102 被 101 阻塞）或单阻塞源 ID "101"
                if (blockerId.contains("->")) {
                    String[] parts = blockerId.split("->");
                    if (parts.length == 2) {
                        sessionsKnownToBeBlocked.add(parts[0].trim());
                    }
                }
            }
        }

        Map<String, Double> categoryPercentages = new LinkedHashMap<>();
        for (String cat : WAIT_CATEGORIES) {
            long tot = categoryTotals.getOrDefault(cat, 0L);
            categoryPercentages.put(cat, grandTotalSessions > 0
                    ? round2((tot * 100.0d) / grandTotalSessions) : 0.0d);
        }

        final long totalSessionsFinal = grandTotalSessions;
        List<Map<String, Object>> topSqlList = sqlAccMap.values().stream()
                .sorted((a, b) -> Long.compare(b.totalWaitWeight, a.totalWaitWeight))
                .limit(15)
                .map(acc -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("sqlFingerprint", acc.fingerprint);
                    m.put("sampleSql", acc.sampleSql);
                    m.put("totalActiveSessions", acc.totalWaitWeight);
                    m.put("sampleCount", acc.sampleCount);
                    m.put("dominantCategory", acc.dominantCategory());
                    m.put("categoryBreakdown", acc.byCategory);
                    m.put("sharePct", totalSessionsFinal > 0
                            ? round2((acc.totalWaitWeight * 100.0d) / totalSessionsFinal) : 0.0d);
                    return m;
                })
                .toList();

        List<Map<String, Object>> rootBlockers = blockerAccMap.values().stream()
                .sorted((a, b) -> Long.compare(b.blockedSessionWeight, a.blockedSessionWeight))
                .limit(15)
                .map(b -> {
                    String rootId = b.blockerId.contains("->")
                            ? b.blockerId.substring(b.blockerId.lastIndexOf("->") + 2).trim()
                            : b.blockerId;
                    boolean isRoot = !sessionsKnownToBeBlocked.contains(rootId);
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("blockingSessionId", rootId);
                    m.put("rawBlockingChain", b.blockerId);
                    m.put("isRootBlocker", isRoot);
                    m.put("blockedSessionsTotal", b.blockedSessionWeight);
                    m.put("sampleHits", b.sampleHits);
                    m.put("waitEvents", new ArrayList<>(b.waitEvents));
                    m.put("victimSampleSql", b.victimSampleSql);
                    return m;
                })
                .toList();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instance.getId());
        out.put("instanceName", instance.getName());
        out.put("windowMinutes", windowMinutes);
        out.put("totalSampleRows", rows.size());
        out.put("totalActiveSessionSamples", grandTotalSessions);
        out.put("buckets", new ArrayList<>(bucketMap.values()));
        out.put("categoryTotals", categoryTotals);
        out.put("categoryPercentages", categoryPercentages);
        out.put("topSql", topSqlList);
        out.put("rootBlockers", rootBlockers);
        return out;
    }

    /**
     * 跨数据库引擎活跃会话等待分类归一化纯函数：
     * 统一映射为 {@code CPU / IO / LOCK / NETWORK / COMMIT / OTHER}。
     */
    public static String classifyWaitCategory(
            String dbType,
            String rawWaitClass,
            String rawWaitEvent,
            String stateOrCommand) {
        String wc = rawWaitClass == null ? "" : rawWaitClass.trim().toLowerCase(Locale.ROOT);
        String ev = rawWaitEvent == null ? "" : rawWaitEvent.trim().toLowerCase(Locale.ROOT);
        String st = stateOrCommand == null ? "" : stateOrCommand.trim().toLowerCase(Locale.ROOT);
        String combined = wc + " " + ev + " " + st;

        // 1. COMMIT（事务日志落盘同步）优先于通用 IO 判断（如 PG IO/WALWrite、Oracle Commit/log file sync、SQL Server WRITELOG）
        if ("commit".equals(wc)
                || ev.contains("log file sync")
                || ev.contains("walwrite")
                || ev.contains("walsync")
                || ev.contains("wal_init")
                || ev.contains("writelog")
                || ev.contains("log_sys")
                || ev.contains("binlog_lock")
                || st.contains("waiting for commit")) {
            return "COMMIT";
        }

        // 2. LOCK（行锁、表锁、元数据锁、事务锁、Latch 阻塞）
        if ("lock".equals(wc)
                || "concurrency".equals(wc) && ev.contains("lock")
                || ev.startsWith("enq:")
                || ev.startsWith("lck_m_")
                || ev.contains("row lock")
                || ev.contains("innodb_row_lock")
                || ev.contains("metadata lock")
                || ev.contains("table lock")
                || ev.contains("lock/table")
                || ev.contains("lock/metadata")
                || ev.equals("transactionid")
                || ev.equals("tuple")
                || ev.equals("relation")
                || ev.equals("advisory")
                || ev.equals("object")
                || st.contains("waiting for table metadata lock")
                || st.contains("waiting_for_lock")
                || st.contains("system lock")) {
            return "LOCK";
        }

        // 3. IO（数据页读写、临时文件读写、磁盘排序）
        if ("io".equals(wc)
                || wc.contains("user i/o")
                || wc.contains("system i/o")
                || ev.startsWith("io/file/")
                || ev.startsWith("io/table/")
                || ev.startsWith("datafile")
                || ev.startsWith("buffile")
                || ev.contains("db file sequential read")
                || ev.contains("db file scattered read")
                || ev.contains("direct path read")
                || ev.contains("direct path write")
                || ev.startsWith("pageiolatch_")
                || ev.contains("io_completion")
                || ev.contains("async_io_completion")) {
            return "IO";
        }

        // 4. NETWORK（客户端读写网络阻塞、跨节点联邦网络通信）
        if ("network".equals(wc)
                || ("client".equals(wc) && (ev.contains("clientread") || ev.contains("clientwrite")))
                || ev.contains("sql*net")
                || ev.contains("async_network_io")
                || ev.contains("clientwrite")
                || st.contains("sending to client")
                || st.contains("writing to net")
                || st.contains("reading from net")) {
            return "NETWORK";
        }

        // 5. CPU（无外部等待事件且会话处于活跃计算中，或显式 ON CPU）
        if ("cpu".equals(wc)
                || "on cpu".equals(ev)
                || "on_cpu".equals(ev)
                || "sos_scheduler_yield".equals(ev)
                || (ev.isEmpty() && wc.isEmpty()
                && (st.isEmpty() || st.contains("active") || st.contains("running")
                || st.contains("query") || st.contains("executing") || st.contains("sending data")
                || st.contains("statistics") || st.contains("sorting result")))) {
            return "CPU";
        }

        return "OTHER";
    }

    /**
     * 剥离 SQL 字面量生成无敏感明文的样本 SQL，防止手机号/身份证等查询条件进入 ASH 历史表。
     */
    public static String sanitizeSampleSql(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) {
            return "";
        }
        String s = rawSql.trim().replaceAll("\\s+", " ");
        s = STRING_LITERAL_RE.matcher(s).replaceAll("?");
        s = NUMERIC_LITERAL_RE.matcher(s).replaceAll("?");
        return s;
    }

    /**
     * 计算归一化 SQL 指纹（16 位十六进制 SHA-256 摘要）。
     */
    public static String computeSqlFingerprint(String rawSql) {
        String normalized = sanitizeSampleSql(rawSql).toLowerCase(Locale.ROOT)
                .replaceAll("\\(\\s*\\?(?:\\s*,\\s*\\?)+\\s*\\)", "(?)");
        if (normalized.isEmpty()) {
            return "";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (Exception ex) {
            return Integer.toHexString(normalized.hashCode());
        }
    }

    private List<ObservedActiveSession> queryActiveSessionsByEngine(
            Connection conn, String dbType, String filterDb) throws SQLException {
        return switch (dbType.toLowerCase(Locale.ROOT)) {
            case "mysql", "mariadb", "tidb", "oceanbase" -> sampleMysqlSessions(conn, filterDb);
            case "postgresql", "postgres", "opengauss", "kingbase" -> samplePostgresSessions(conn, filterDb);
            case "oracle", "dm", "dameng" -> sampleOracleSessions(conn, filterDb);
            case "sqlserver", "mssql" -> sampleSqlServerSessions(conn, filterDb);
            default -> sampleH2FallbackSessions(conn);
        };
    }

    private List<ObservedActiveSession> sampleMysqlSessions(Connection conn, String filterDb) throws SQLException {
        List<ObservedActiveSession> out = new ArrayList<>();
        // 优先尝试 performance_schema 获取细粒度 wait event
        String psSql = "SELECT t.PROCESSLIST_ID, t.PROCESSLIST_DB, w.EVENT_NAME, t.PROCESSLIST_STATE, t.PROCESSLIST_INFO "
                + "FROM performance_schema.threads t "
                + "LEFT JOIN performance_schema.events_waits_current w ON w.THREAD_ID = t.THREAD_ID "
                + "WHERE t.TYPE = 'FOREGROUND' AND t.PROCESSLIST_ID IS NOT NULL "
                + "AND t.PROCESSLIST_ID <> CONNECTION_ID() "
                + "AND COALESCE(t.PROCESSLIST_COMMAND, '') NOT IN ('Sleep', 'Daemon', 'Binlog Dump', 'Binlog Dump GTID') "
                + (filterDb.isEmpty() ? "" : "AND t.PROCESSLIST_DB = ? ")
                + "LIMIT 200";
        try (PreparedStatement ps = conn.prepareStatement(psSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            try (ResultSet rs = ps.executeQuery()) {
                Map<String, String> lockBlockers = tryLoadMysqlBlockers(conn);
                while (rs.next()) {
                    String pid = safeStr(rs.getString(1));
                    String ev = safeStr(rs.getString(3));
                    String waitClass = ev.contains("/") ? ev.substring(0, ev.indexOf('/', ev.indexOf('/') + 1 > 0 ? ev.indexOf('/') : 0)) : "";
                    out.add(new ObservedActiveSession(
                            pid,
                            safeStr(rs.getString(2)),
                            waitClass,
                            ev,
                            safeStr(rs.getString(4)),
                            lockBlockers.get(pid),
                            safeStr(rs.getString(5))));
                }
                return out;
            }
        } catch (Exception ignored) {
            // 回退 INFORMATION_SCHEMA.PROCESSLIST
        }

        String plSql = "SELECT ID, DB, COMMAND, STATE, INFO FROM INFORMATION_SCHEMA.PROCESSLIST "
                + "WHERE ID <> CONNECTION_ID() AND COMMAND NOT IN ('Sleep', 'Daemon', 'Binlog Dump', 'Binlog Dump GTID') "
                + (filterDb.isEmpty() ? "" : "AND DB = ? ")
                + "LIMIT 200";
        try (PreparedStatement ps = conn.prepareStatement(plSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            Map<String, String> lockBlockers = tryLoadMysqlBlockers(conn);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String pid = safeStr(rs.getString(1));
                    String state = safeStr(rs.getString(4));
                    out.add(new ObservedActiveSession(
                            pid,
                            safeStr(rs.getString(2)),
                            "",
                            state,
                            safeStr(rs.getString(3)) + " " + state,
                            lockBlockers.get(pid),
                            safeStr(rs.getString(5))));
                }
            }
        }
        return out;
    }

    private Map<String, String> tryLoadMysqlBlockers(Connection conn) {
        Map<String, String> map = new HashMap<>();
        String sql = "SELECT r.trx_mysql_thread_id, b.trx_mysql_thread_id "
                + "FROM performance_schema.data_lock_waits w "
                + "JOIN information_schema.innodb_trx r ON r.trx_id = w.REQUESTING_ENGINE_TRANSACTION_ID "
                + "JOIN information_schema.innodb_trx b ON b.trx_id = w.BLOCKING_ENGINE_TRANSACTION_ID LIMIT 100";
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(3);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    map.put(safeStr(rs.getString(1)), safeStr(rs.getString(2)));
                }
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private List<ObservedActiveSession> samplePostgresSessions(Connection conn, String filterDb) throws SQLException {
        List<ObservedActiveSession> out = new ArrayList<>();
        String pgSql = "SELECT pid::text, datname, COALESCE(wait_event_type, ''), COALESCE(wait_event, ''), "
                + "COALESCE(state, ''), COALESCE((pg_blocking_pids(pid))[1]::text, ''), COALESCE(query, '') "
                + "FROM pg_stat_activity "
                + "WHERE pid <> pg_backend_pid() AND (state = 'active' OR wait_event IS NOT NULL) "
                + "AND COALESCE(wait_event_type, '') <> 'Client' "
                + (filterDb.isEmpty() ? "" : "AND datname = ? ")
                + "LIMIT 200";
        try (PreparedStatement ps = conn.prepareStatement(pgSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new ObservedActiveSession(
                            safeStr(rs.getString(1)),
                            safeStr(rs.getString(2)),
                            safeStr(rs.getString(3)),
                            safeStr(rs.getString(4)),
                            safeStr(rs.getString(5)),
                            safeStr(rs.getString(6)),
                            safeStr(rs.getString(7))));
                }
            }
            return out;
        } catch (Exception fallbackEx) {
            // 兼容不支持 pg_blocking_pids 的 openGauss / 旧版兼容实例
            String compatSql = "SELECT pid, datname, state, query FROM pg_stat_activity "
                    + "WHERE pid <> pg_backend_pid() AND state = 'active' LIMIT 200";
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = st.executeQuery(compatSql)) {
                    while (rs.next()) {
                        out.add(new ObservedActiveSession(
                                safeStr(rs.getString(1)), safeStr(rs.getString(2)),
                                "", "", safeStr(rs.getString(3)), null, safeStr(rs.getString(4))));
                    }
                }
            }
            return out;
        }
    }

    private List<ObservedActiveSession> sampleOracleSessions(Connection conn, String filterDb) throws SQLException {
        List<ObservedActiveSession> out = new ArrayList<>();
        String sql = "SELECT s.SID, s.SCHEMANAME, s.WAIT_CLASS, s.EVENT, s.STATUS, s.BLOCKING_SESSION, "
                + "COALESCE(q.SQL_TEXT, s.SQL_ID) "
                + "FROM V$SESSION s LEFT JOIN V$SQLAREA q ON s.SQL_ID = q.SQL_ID "
                + "WHERE s.TYPE = 'USER' AND s.STATUS = 'ACTIVE' AND COALESCE(s.WAIT_CLASS, '') <> 'Idle'";
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            st.setMaxRows(200);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String schema = safeStr(rs.getString(2));
                    if (!filterDb.isEmpty() && !filterDb.equalsIgnoreCase(schema)) continue;
                    out.add(new ObservedActiveSession(
                            safeStr(rs.getString(1)), schema,
                            safeStr(rs.getString(3)), safeStr(rs.getString(4)),
                            safeStr(rs.getString(5)), safeStr(rs.getString(6)),
                            safeStr(rs.getString(7))));
                }
            }
        }
        return out;
    }

    private List<ObservedActiveSession> sampleSqlServerSessions(Connection conn, String filterDb) throws SQLException {
        List<ObservedActiveSession> out = new ArrayList<>();
        String sql = "SELECT TOP 200 r.session_id, DB_NAME(r.database_id), r.wait_type, r.status, "
                + "r.blocking_session_id, t.text "
                + "FROM sys.dm_exec_requests r OUTER APPLY sys.dm_exec_sql_text(r.sql_handle) t "
                + "WHERE r.session_id <> @@SPID AND r.session_id > 50";
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String db = safeStr(rs.getString(2));
                    if (!filterDb.isEmpty() && !filterDb.equalsIgnoreCase(db)) continue;
                    out.add(new ObservedActiveSession(
                            safeStr(rs.getString(1)), db, "",
                            safeStr(rs.getString(3)), safeStr(rs.getString(4)),
                            safeStr(rs.getString(5)), safeStr(rs.getString(6))));
                }
            }
        }
        return out;
    }

    private List<ObservedActiveSession> sampleH2FallbackSessions(Connection conn) {
        List<ObservedActiveSession> out = new ArrayList<>();
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery(
                    "SELECT SESSION_ID, SESSION_STATUS, BLOCKER_ID, EXECUTING_STATEMENT "
                            + "FROM INFORMATION_SCHEMA.SESSIONS WHERE EXECUTING_STATEMENT IS NOT NULL")) {
                while (rs.next()) {
                    String stmtText = safeStr(rs.getString(4));
                    if (stmtText.contains("INFORMATION_SCHEMA.SESSIONS")) continue;
                    String status = safeStr(rs.getString(2));
                    String blocker = safeStr(rs.getString(3));
                    out.add(new ObservedActiveSession(
                            safeStr(rs.getString(1)), "PUBLIC",
                            status.contains("LOCK") ? "Lock" : "CPU",
                            status, status, blocker, stmtText));
                }
            }
        } catch (Exception ignored) {
            // H2 1.x 或其他内嵌引擎无该列时安全返回空活跃列表
        }
        return out;
    }

    // =========================================================================
    // 2. 假想索引（Hypothetical Index）What-If 压测模拟 & 不可见索引金丝雀切换
    // =========================================================================

    public List<Map<String, Object>> listIndexExperiments(SysUser user, Long instanceId) {
        requireUser(user);
        QueryWrapper<IndexWhatifExperiment> qw = new QueryWrapper<IndexWhatifExperiment>()
                .eq("tenant_id", currentTenant(user))
                .orderByDesc("created_at")
                .orderByDesc("id")
                .last("LIMIT 100");
        if (instanceId != null) {
            dbInstanceService.requireInstanceAccess(instanceId, user);
            qw.eq("instance_id", instanceId);
        }
        List<IndexWhatifExperiment> rows = indexExperimentMapper.selectList(qw);
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (IndexWhatifExperiment exp : rows) {
            out.add(toExperimentView(exp));
        }
        return out;
    }

    public Map<String, Object> simulateHypotheticalIndex(SysUser user, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "假想索引压测参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = str(req.get("dbName"));
        String tableName = str(req.get("tableName"));
        String indexName = str(req.get("indexName"));
        List<String> columns = parseStringList(req.get("columns"));
        String targetSql = str(req.get("targetSql"));
        Boolean unique = parseBool(req.get("unique"));
        return simulateHypotheticalIndex(user, instanceId, dbName, tableName, indexName, columns, targetSql, unique);
    }

    public Map<String, Object> simulateHypotheticalIndex(
            SysUser user,
            Long instanceId,
            String dbName,
            String tableName,
            String indexName,
            List<String> columns,
            String targetSql,
            Boolean unique) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);

        String safeDb = validateIdentifier(!str(dbName).isEmpty() ? dbName : str(instance.getDatabaseName()), "数据库名");
        String safeTable = validateIdentifier(tableName, "目标表名");
        List<String> safeCols = new ArrayList<>();
        if (columns != null) {
            for (String c : columns) {
                if (c != null && !c.isBlank()) {
                    safeCols.add(validateIdentifier(c, "索引列名"));
                }
            }
        }
        if (safeCols.isEmpty()) {
            throw new BusinessException("A0400", "假想索引至少需要指定 1 个索引列");
        }
        String effectiveIndexName = (indexName == null || indexName.isBlank())
                ? ("idx_whatif_" + safeTable + "_" + safeCols.get(0))
                : validateIdentifier(indexName, "假想索引名");
        if ("PRIMARY".equalsIgnoreCase(effectiveIndexName)) {
            throw new BusinessException("A0400", "假想索引名禁止使用 PRIMARY");
        }
        if (targetSql == null || targetSql.isBlank()) {
            throw new BusinessException("A0400", "必须提供待评估收益的目标只读 SELECT 语句 targetSql");
        }
        String cleanTargetSql = SqlQueryService.stripLeadingComments(targetSql.trim());
        SqlQueryService.validateReadOnlySql(cleanTargetSql, false, dbType);

        boolean isUnique = Boolean.TRUE.equals(unique);
        String indexDdl = buildCreateIndexDdl(dialect, safeDb, safeTable, effectiveIndexName, safeCols, isUnique);

        double costBefore = 1000.0d;
        double costAfter = 1000.0d;
        String simulatorEngine = "ANALYTICAL_SELECTIVITY_MODEL";
        boolean rollbackVerified = false;
        boolean usedHypoPg = false;
        Map<String, Object> detail = new LinkedHashMap<>();

        try (Connection conn = openConnection(instance, dbType, safeDb, PROBE_TIMEOUT_SEC)) {
            boolean origAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            Long hypoOid = null;
            try {
                if (dialect == SqlDialect.POSTGRES && isHypoPgInstalled(conn)) {
                    usedHypoPg = true;
                    simulatorEngine = "PG_HYPOPG_VIRTUAL_INDEX";
                    costBefore = runPostgresExplainTotalCost(conn, cleanTargetSql, detail, "planBefore");
                    hypoOid = createHypoPgVirtualIndex(conn, indexDdl);
                    costAfter = runPostgresExplainTotalCost(conn, cleanTargetSql, detail, "planAfter");
                    detail.put("hypoPgIndexOid", hypoOid);
                } else {
                    BaselineStats stats = probeBaselineExplainAndTableCardinality(
                            conn, dbType, dialect, safeDb, safeTable, safeCols, cleanTargetSql, detail);
                    costBefore = stats.baselineCost();
                    AnalyticalCostOutcome model = computeAnalyticalIndexCost(
                            cleanTargetSql, dbType, safeTable, safeCols, isUnique,
                            stats.tableRows(), stats.columnDistinctCounts(), costBefore);
                    costAfter = model.costAfter();
                    detail.put("matchedPrefixColumns", model.matchedPrefixColumns());
                    detail.put("coveringSortOrGroup", model.coversOrderOrGroup());
                    detail.put("estimatedSelectivity", model.selectivity());
                    detail.put("tableRowsSampled", stats.tableRows());
                    detail.put("recommendationNote", model.note());
                }
            } finally {
                if (hypoOid != null) {
                    try (PreparedStatement dropPs = conn.prepareStatement("SELECT hypopg_drop_index(?)")) {
                        dropPs.setLong(1, hypoOid);
                        dropPs.execute();
                    } catch (Exception ignored) {
                    }
                }
                try {
                    conn.rollback();
                    rollbackVerified = true;
                } catch (Exception ignored) {
                }
                try {
                    conn.setAutoCommit(origAutoCommit);
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ex) {
            log.info("实例 {} 在线探测降级为纯 AST 选择率静态代价估算: {}", instance.getName(), ex.getMessage());
            AnalyticalCostOutcome offline = computeAnalyticalIndexCost(
                    cleanTargetSql, dbType, safeTable, safeCols, isUnique,
                    100_000L, Collections.emptyMap(), 100_000.0d);
            costBefore = 100_000.0d;
            costAfter = offline.costAfter();
            simulatorEngine = "OFFLINE_AST_COST_MODEL";
            detail.put("matchedPrefixColumns", offline.matchedPrefixColumns());
            detail.put("estimatedSelectivity", offline.selectivity());
            detail.put("recommendationNote", offline.note());
            detail.put("degradedReason", SqlQueryService.sanitizeDbError(ex));
        }

        costBefore = round2(Math.max(1.0d, costBefore));
        costAfter = round2(Math.max(1.0d, Math.min(costBefore, costAfter)));
        double improvementPct = costBefore > 0
                ? round2(Math.max(0.0d, ((costBefore - costAfter) / costBefore) * 100.0d))
                : 0.0d;

        detail.put("simulatorEngine", simulatorEngine);
        detail.put("usedHypoPg", usedHypoPg);
        detail.put("rollbackVerified", rollbackVerified);
        detail.put("columns", safeCols);
        detail.put("unique", isUnique);

        IndexWhatifExperiment entity = IndexWhatifExperiment.builder()
                .tenantId(currentTenant(user))
                .instanceId(instance.getId())
                .dbName(safeDb)
                .tableName(safeTable)
                .experimentMode("HYPOTHETICAL_CREATE")
                .indexName(effectiveIndexName)
                .indexDdl(indexDdl)
                .targetSql(cleanTargetSql)
                .costBefore(costBefore)
                .costAfter(costAfter)
                .improvementPct(improvementPct)
                .status("SIMULATED")
                .detailJson(toJson(detail))
                .createdBy(user.getUsername())
                .createdAt(Date.from(clock.instant()))
                .build();
        indexExperimentMapper.insert(entity);
        return toExperimentView(entity);
    }

    public Map<String, Object> toggleInvisibleIndexCanary(SysUser user, Map<String, Object> req) {
        if (req == null) {
            throw new BusinessException("A0400", "不可见索引金丝雀切换参数不能为空");
        }
        Long instanceId = parseLong(req.get("instanceId"));
        String dbName = str(req.get("dbName"));
        String tableName = str(req.get("tableName"));
        String indexName = str(req.get("indexName"));
        boolean invisible = req.get("invisible") == null || Boolean.TRUE.equals(parseBool(req.get("invisible")));
        boolean apply = Boolean.TRUE.equals(parseBool(req.get("apply")));
        return toggleInvisibleIndexCanary(user, instanceId, dbName, tableName, indexName, invisible, apply);
    }

    public Map<String, Object> toggleInvisibleIndexCanary(
            SysUser user,
            Long instanceId,
            String dbName,
            String tableName,
            String indexName,
            boolean invisible,
            boolean apply) {
        requireUser(user);
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标数据库实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        if (apply && !dbInstanceService.isAdminOrDba(user)) {
            throw new BusinessException("A0403", "权限不足：在线应用不可见索引金丝雀变更仅允许 DBA 或管理员执行");
        }

        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        SqlDialect dialect = SqlDialect.of(dbType);
        String safeDb = validateIdentifier(!str(dbName).isEmpty() ? dbName : str(instance.getDatabaseName()), "数据库名");
        String safeTable = validateIdentifier(tableName, "目标表名");
        String safeIndex = validateIdentifier(indexName, "目标索引名");
        if ("PRIMARY".equalsIgnoreCase(safeIndex)) {
            throw new BusinessException("A0403", "安全拦截：严禁将 PRIMARY 主键索引设为 INVISIBLE");
        }

        String visibilityKeyword = invisible ? "INVISIBLE" : "VISIBLE";
        boolean engineSupportsNativeInvisible = Set.of("mysql", "tidb", "oceanbase", "oracle", "dm", "dameng")
                .contains(dbType.toLowerCase(Locale.ROOT));

        String canaryDdl;
        String rollbackDdl;
        if (dialect == SqlDialect.ORACLE) {
            String qualIdx = dialect.quoteIdentifier(safeDb) + "." + dialect.quoteIdentifier(safeIndex);
            canaryDdl = "ALTER INDEX " + qualIdx + " " + visibilityKeyword + ";";
            rollbackDdl = "ALTER INDEX " + qualIdx + " " + (invisible ? "VISIBLE" : "INVISIBLE") + ";";
        } else {
            String qualTbl = dialect.quoteIdentifier(safeDb) + "." + dialect.quoteIdentifier(safeTable);
            String qIdx = dialect.quoteIdentifier(safeIndex);
            canaryDdl = "ALTER TABLE " + qualTbl + " ALTER INDEX " + qIdx + " " + visibilityKeyword + ";";
            rollbackDdl = "ALTER TABLE " + qualTbl + " ALTER INDEX " + qIdx + " " + (invisible ? "VISIBLE" : "INVISIBLE") + ";";
        }

        String status = "DRY_RUN";
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("targetVisibility", visibilityKeyword);
        detail.put("rollbackDdl", rollbackDdl);
        detail.put("nativeInvisibleSupported", engineSupportsNativeInvisible);

        if (apply) {
            if (!engineSupportsNativeInvisible) {
                throw new BusinessException("A0400", "数据库引擎 [" + dbType + "] 不支持物理 ALTER INDEX INVISIBLE 语法，请使用假想索引或低峰期 CONCURRENTLY 下线");
            }
            String execSql = canaryDdl.endsWith(";") ? canaryDdl.substring(0, canaryDdl.length() - 1) : canaryDdl;
            try (Connection conn = openConnection(instance, dbType, safeDb, PROBE_TIMEOUT_SEC);
                 Statement st = conn.createStatement()) {
                st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                st.execute(execSql);
                status = "APPLIED";
                detail.put("appliedAt", Date.from(clock.instant()).toInstant().toString());
            } catch (Exception ex) {
                throw new BusinessException("B0500", "执行不可见索引金丝雀变更失败：" + SqlQueryService.sanitizeDbError(ex));
            }
        }

        IndexWhatifExperiment entity = IndexWhatifExperiment.builder()
                .tenantId(currentTenant(user))
                .instanceId(instance.getId())
                .dbName(safeDb)
                .tableName(safeTable)
                .experimentMode(invisible ? "INVISIBLE_CANARY_HIDE" : "INVISIBLE_CANARY_RESTORE")
                .indexName(safeIndex)
                .indexDdl(canaryDdl)
                .targetSql(rollbackDdl)
                .costBefore(null)
                .costAfter(null)
                .improvementPct(null)
                .status(status)
                .detailJson(toJson(detail))
                .createdBy(user.getUsername())
                .createdAt(Date.from(clock.instant()))
                .build();
        indexExperimentMapper.insert(entity);
        return toExperimentView(entity);
    }

    // =========================================================================
    // 3. 索引最左前缀选择率分析代价模型（纯函数 + 在线统计量增强）
    // =========================================================================

    public record AnalyticalCostOutcome(
            double costAfter,
            List<String> matchedPrefixColumns,
            boolean coversOrderOrGroup,
            double selectivity,
            String note) {
    }

    /**
     * 基于 AST 谓词提取与 B-Tree 最左前缀规则估算索引加速后的查询代价。
     */
    public static AnalyticalCostOutcome computeAnalyticalIndexCost(
            String sql,
            String dbType,
            String tableName,
            List<String> indexColumns,
            boolean unique,
            long tableRows,
            Map<String, Long> columnDistinctCounts,
            double costBefore) {
        long effectiveRows = Math.max(100L, tableRows);
        double baseCost = Math.max(10.0d, costBefore);

        Set<String> eqCols = new LinkedHashSet<>();
        Set<String> rangeCols = new LinkedHashSet<>();
        List<String> orderOrGroupCols = new ArrayList<>();
        extractPredicateAndSortColumns(sql, dbType, eqCols, rangeCols, orderOrGroupCols);

        List<String> matchedPrefix = new ArrayList<>();
        double combinedSelectivity = 1.0d;
        boolean stoppedAtRange = false;

        for (String idxCol : indexColumns) {
            String lower = idxCol.toLowerCase(Locale.ROOT);
            long distinct = resolveDistinct(columnDistinctCounts, lower, effectiveRows);
            double colEqSel = Math.max(1.0d / effectiveRows, Math.min(0.5d, 1.0d / Math.max(2.0d, distinct)));

            if (!stoppedAtRange && eqCols.contains(lower)) {
                matchedPrefix.add(idxCol);
                combinedSelectivity *= colEqSel;
            } else if (!stoppedAtRange && rangeCols.contains(lower)) {
                matchedPrefix.add(idxCol);
                combinedSelectivity *= Math.min(0.35d, Math.max(colEqSel * 5.0d, 0.08d));
                stoppedAtRange = true; // B-Tree 遇到范围条件后后续列无法继续做索引区间收敛
            } else {
                break;
            }
        }

        boolean coversSort = false;
        if (!orderOrGroupCols.isEmpty() && matchedPrefix.size() <= indexColumns.size()) {
            // 若前导等值列之后紧跟 ORDER BY / GROUP BY 列，可消除 filesort / 临时表聚合
            int nextPos = stoppedAtRange ? -1 : matchedPrefix.size();
            if (nextPos >= 0 && nextPos < indexColumns.size()
                    && indexColumns.get(nextPos).equalsIgnoreCase(orderOrGroupCols.get(0))) {
                coversSort = true;
                if (!matchedPrefix.contains(indexColumns.get(nextPos))) {
                    matchedPrefix.add(indexColumns.get(nextPos));
                }
            } else if (!matchedPrefix.isEmpty() && matchedPrefix.get(0).equalsIgnoreCase(orderOrGroupCols.get(0))) {
                coversSort = true;
            }
        }

        if (matchedPrefix.isEmpty()) {
            return new AnalyticalCostOutcome(
                    baseCost,
                    Collections.emptyList(),
                    false,
                    1.0d,
                    "目标 SQL 的 WHERE/JOIN/ORDER BY 未命中拟建索引的最左前导列 [" + indexColumns.get(0) + "]，优化器无法利用该 B-Tree 索引收敛扫描行数");
        }

        if (unique && eqCols.size() >= indexColumns.size() && matchedPrefix.size() == indexColumns.size() && !stoppedAtRange) {
            combinedSelectivity = 1.0d / effectiveRows;
        }
        combinedSelectivity = Math.max(1.0d / effectiveRows, Math.min(0.95d, combinedSelectivity));

        double btreeHeightCost = Math.max(2.0d, Math.ceil(Math.log(effectiveRows + 1.0d) / Math.log(200.0d)));
        double indexScanCost = btreeHeightCost + (baseCost * combinedSelectivity * (coversSort ? 0.75d : 1.05d));
        double costAfter = round2(Math.max(1.5d, Math.min(baseCost, indexScanCost)));
        String note = "命中联合索引最左前缀 " + matchedPrefix
                + (coversSort ? "（同时消除额外排序/临时表开销）" : "")
                + String.format(Locale.ROOT, "，预计扫描选择率 %.4f", combinedSelectivity);
        return new AnalyticalCostOutcome(costAfter, matchedPrefix, coversSort, round4(combinedSelectivity), note);
    }

    private static long resolveDistinct(Map<String, Long> distinctMap, String lowerCol, long tableRows) {
        if (distinctMap != null && distinctMap.containsKey(lowerCol)) {
            long d = distinctMap.get(lowerCol);
            if (d > 0) return d;
        }
        if (lowerCol.equals("id") || lowerCol.endsWith("_id") || lowerCol.endsWith("_no") || lowerCol.endsWith("_code")) {
            return Math.max(20L, tableRows / 2L);
        }
        if (lowerCol.contains("status") || lowerCol.contains("type") || lowerCol.contains("state")) {
            return Math.min(12L, Math.max(2L, tableRows / 10L));
        }
        return Math.max(10L, (long) Math.sqrt(tableRows));
    }

    private static void extractPredicateAndSortColumns(
            String sql,
            String dbType,
            Set<String> eqCols,
            Set<String> rangeCols,
            List<String> orderOrGroupCols) {
        DbType druidType = SqlQueryService.resolveDruidDbType(dbType);
        try {
            List<SQLStatement> stmts = SQLUtils.parseStatements(sql, druidType);
            if (stmts == null || stmts.isEmpty() || !(stmts.get(0) instanceof SQLSelectStatement selStmt)) {
                return;
            }
            selStmt.accept(new SQLASTVisitorAdapter() {
                @Override
                public boolean visit(SQLBinaryOpExpr x) {
                    SQLBinaryOperator op = x.getOperator();
                    if (op == null) return true;
                    String leftCol = extractColName(x.getLeft());
                    String rightCol = extractColName(x.getRight());
                    if (op == SQLBinaryOperator.Equality || op == SQLBinaryOperator.Is) {
                        if (leftCol != null) eqCols.add(leftCol);
                        if (rightCol != null) eqCols.add(rightCol);
                    } else if (op == SQLBinaryOperator.GreaterThan
                            || op == SQLBinaryOperator.GreaterThanOrEqual
                            || op == SQLBinaryOperator.LessThan
                            || op == SQLBinaryOperator.LessThanOrEqual) {
                        if (leftCol != null) rangeCols.add(leftCol);
                        if (rightCol != null) rangeCols.add(rightCol);
                    }
                    return true;
                }

                @Override
                public boolean visit(SQLInListExpr x) {
                    String col = extractColName(x.getExpr());
                    if (col != null) {
                        if (x.getTargetList() != null && x.getTargetList().size() == 1) {
                            eqCols.add(col);
                        } else {
                            rangeCols.add(col);
                        }
                    }
                    return true;
                }

                @Override
                public boolean visit(SQLSelectQueryBlock qb) {
                    SQLSelectGroupByClause gb = qb.getGroupBy();
                    if (gb != null && gb.getItems() != null) {
                        for (SQLExpr item : gb.getItems()) {
                            String col = extractColName(item);
                            if (col != null) orderOrGroupCols.add(col);
                        }
                    }
                    SQLOrderBy ob = qb.getOrderBy();
                    if (ob != null && ob.getItems() != null) {
                        for (SQLSelectOrderByItem item : ob.getItems()) {
                            String col = extractColName(item.getExpr());
                            if (col != null) orderOrGroupCols.add(col);
                        }
                    }
                    return true;
                }
            });
        } catch (Exception ignored) {
        }
    }

    private static String extractColName(SQLExpr expr) {
        if (expr instanceof SQLIdentifierExpr id) {
            return unquote(id.getName()).toLowerCase(Locale.ROOT);
        }
        if (expr instanceof SQLPropertyExpr prop) {
            return unquote(prop.getName()).toLowerCase(Locale.ROOT);
        }
        return null;
    }

    private record BaselineStats(double baselineCost, long tableRows, Map<String, Long> columnDistinctCounts) {
    }

    private BaselineStats probeBaselineExplainAndTableCardinality(
            Connection conn,
            String dbType,
            SqlDialect dialect,
            String dbName,
            String tableName,
            List<String> indexCols,
            String targetSql,
            Map<String, Object> detail) {
        long tableRows = 1000L;
        String qTbl = dialect.quoteIdentifier(tableName);
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qTbl)) {
                if (rs.next()) {
                    tableRows = Math.max(1L, rs.getLong(1));
                }
            }
        } catch (Exception ignored) {
        }

        double baselineCost = Math.max(10.0d, (double) tableRows);
        if ("mysql".equalsIgnoreCase(dbType) || "tidb".equalsIgnoreCase(dbType) || "oceanbase".equalsIgnoreCase(dbType)) {
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(5);
                try (ResultSet rs = st.executeQuery("EXPLAIN FORMAT=JSON " + targetSql)) {
                    if (rs.next()) {
                        String json = rs.getString(1);
                        detail.put("explainBeforeRaw", truncate(json, 1500));
                        JsonNode root = objectMapper.readTree(json);
                        JsonNode costNode = root.path("query_block").path("cost_info").path("query_cost");
                        if (!costNode.isMissingNode()) {
                            baselineCost = Math.max(1.0d, costNode.asDouble(baselineCost));
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        } else if (dialect == SqlDialect.POSTGRES) {
            try {
                baselineCost = runPostgresExplainTotalCost(conn, targetSql, detail, "planBefore");
            } catch (Exception ignored) {
            }
        } else {
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(5);
                try (ResultSet rs = st.executeQuery("EXPLAIN " + targetSql)) {
                    if (rs.next()) {
                        String planText = safeStr(rs.getString(1));
                        detail.put("explainBeforeRaw", truncate(planText, 1000));
                        if (planText.toLowerCase(Locale.ROOT).contains("tableScan".toLowerCase(Locale.ROOT))) {
                            baselineCost = Math.max(20.0d, tableRows * 1.2d);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        Map<String, Long> distincts = new LinkedHashMap<>();
        if (tableRows <= 200_000L) {
            for (String col : indexCols) {
                String qCol = dialect.quoteIdentifier(col);
                try (Statement st = conn.createStatement()) {
                    st.setQueryTimeout(4);
                    try (ResultSet rs = st.executeQuery("SELECT COUNT(DISTINCT " + qCol + ") FROM " + qTbl)) {
                        if (rs.next()) {
                            distincts.put(col.toLowerCase(Locale.ROOT), Math.max(1L, rs.getLong(1)));
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        return new BaselineStats(baselineCost, tableRows, distincts);
    }

    private boolean isHypoPgInstalled(Connection conn) {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(3);
            try (ResultSet rs = st.executeQuery("SELECT 1 FROM pg_extension WHERE extname = 'hypopg'")) {
                return rs.next();
            }
        } catch (Exception ex) {
            return false;
        }
    }

    private Long createHypoPgVirtualIndex(Connection conn, String indexDdl) throws SQLException {
        String clean = indexDdl.endsWith(";") ? indexDdl.substring(0, indexDdl.length() - 1) : indexDdl;
        try (PreparedStatement ps = conn.prepareStatement("SELECT indexrelid FROM hypopg_create_index(?)")) {
            ps.setQueryTimeout(5);
            ps.setString(1, clean);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        }
        return null;
    }

    private double runPostgresExplainTotalCost(
            Connection conn, String sql, Map<String, Object> detail, String detailKey) throws Exception {
        try (Statement st = conn.createStatement()) {
            st.setQueryTimeout(PROBE_TIMEOUT_SEC);
            try (ResultSet rs = st.executeQuery("EXPLAIN (FORMAT JSON) " + sql)) {
                StringBuilder sb = new StringBuilder();
                while (rs.next()) {
                    sb.append(rs.getString(1));
                }
                String json = sb.toString();
                detail.put(detailKey, truncate(json, 1500));
                JsonNode arr = objectMapper.readTree(json);
                if (arr.isArray() && !arr.isEmpty()) {
                    double cost = arr.get(0).path("Plan").path("Total Cost").asDouble(-1.0d);
                    if (cost >= 0.0d) return Math.max(0.1d, cost);
                }
            }
        } catch (Exception jsonExplainEx) {
            try (Statement st = conn.createStatement()) {
                st.setQueryTimeout(PROBE_TIMEOUT_SEC);
                try (ResultSet rs = st.executeQuery("EXPLAIN " + sql)) {
                    if (rs.next()) {
                        String line = safeStr(rs.getString(1));
                        detail.put(detailKey, line);
                        Matcher m = PG_COST_PATTERN.matcher(line);
                        if (m.find()) {
                            return Math.max(0.1d, Double.parseDouble(m.group(1)));
                        }
                    }
                }
            }
        }
        return 100.0d;
    }

    private static String buildCreateIndexDdl(
            SqlDialect dialect, String dbName, String tableName,
            String indexName, List<String> columns, boolean unique) {
        String prefix = unique ? "CREATE UNIQUE INDEX " : "CREATE INDEX ";
        String qIdx = dialect.quoteIdentifier(indexName);
        String qTbl = (dbName != null && !dbName.isBlank() && dialect != SqlDialect.POSTGRES)
                ? (dialect.quoteIdentifier(dbName) + "." + dialect.quoteIdentifier(tableName))
                : dialect.quoteIdentifier(tableName);
        List<String> qCols = columns.stream().map(dialect::quoteIdentifier).toList();
        return prefix + qIdx + " ON " + qTbl + " (" + String.join(", ", qCols) + ");";
    }

    // =========================================================================
    // 4. 内部累加器与通用工具
    // =========================================================================

    private static final class SqlFingerprintAcc {
        final String fingerprint;
        String sampleSql;
        long totalWaitWeight = 0L;
        int sampleCount = 0;
        final Map<String, Integer> byCategory = new LinkedHashMap<>();

        SqlFingerprintAcc(String fingerprint, String sampleSql) {
            this.fingerprint = fingerprint;
            this.sampleSql = sampleSql;
        }

        String dominantCategory() {
            String best = "CPU";
            int max = -1;
            for (Map.Entry<String, Integer> e : byCategory.entrySet()) {
                if (e.getValue() > max) {
                    max = e.getValue();
                    best = e.getKey();
                }
            }
            return best;
        }
    }

    private static final class BlockerAcc {
        final String blockerId;
        long blockedSessionWeight = 0L;
        int sampleHits = 0;
        final Set<String> waitEvents = new LinkedHashSet<>();
        String victimSampleSql;

        BlockerAcc(String blockerId) {
            this.blockerId = blockerId;
        }
    }

    private Connection openConnection(DbInstance inst, String dbType, String dbName, int timeoutSec) throws SQLException {
        String url = (dbName != null && !dbName.isBlank())
                ? JdbcUrlSecurityValidator.withDatabase(dbType, inst.getJdbcUrl(), dbName)
                : JdbcUrlSecurityValidator.sanitizeJdbcUrl(dbType, inst.getJdbcUrl());
        String pwd = dbInstanceService.resolvePassword(inst);
        return targetDataSourceManager.getConnection(inst, url, inst.getUsername(), pwd, timeoutSec);
    }

    private Map<String, Object> toAshSampleView(AshWaitSample s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("instanceId", s.getInstanceId());
        m.put("dbName", s.getDbName());
        m.put("sampledAt", s.getSampledAt() != null ? s.getSampledAt().toInstant().toString() : null);
        m.put("waitCategory", s.getWaitCategory());
        m.put("waitEvent", s.getWaitEvent());
        m.put("activeSessions", s.getActiveSessions());
        m.put("blockingSessionId", s.getBlockingSessionId());
        m.put("sqlFingerprint", s.getSqlFingerprint());
        m.put("sampleSql", s.getSampleSql());
        return m;
    }

    private Map<String, Object> toExperimentView(IndexWhatifExperiment e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("tenantId", e.getTenantId());
        m.put("instanceId", e.getInstanceId());
        m.put("dbName", e.getDbName());
        m.put("tableName", e.getTableName());
        m.put("experimentMode", e.getExperimentMode());
        m.put("indexName", e.getIndexName());
        m.put("indexDdl", e.getIndexDdl());
        m.put("targetSql", e.getTargetSql());
        m.put("costBefore", e.getCostBefore());
        m.put("costAfter", e.getCostAfter());
        m.put("improvementPct", e.getImprovementPct());
        m.put("status", e.getStatus());
        m.put("detailJson", e.getDetailJson());
        m.put("detail", parseMap(e.getDetailJson()));
        m.put("createdBy", e.getCreatedBy());
        m.put("createdAt", e.getCreatedAt());
        return m;
    }

    private static String normalizeCategory(String cat) {
        if (cat == null) return "OTHER";
        String up = cat.trim().toUpperCase(Locale.ROOT);
        return WAIT_CATEGORIES.contains(up) ? up : "OTHER";
    }

    public static String validateIdentifier(String ident, String label) {
        String s = ident == null ? "" : ident.trim();
        if (!SAFE_IDENTIFIER.matcher(s).matches()) {
            throw new BusinessException("A0400", "非法" + label + "标识符 [" + ident + "]");
        }
        return s;
    }

    private static String unquote(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("`") && t.endsWith("`")) || (t.startsWith("\"") && t.endsWith("\"")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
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

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            Map<String, Object> map = objectMapper.readValue(json, new TypeReference<>() {});
            return map != null ? map : Collections.emptyMap();
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private static List<String> parseStringList(Object raw) {
        if (raw instanceof List<?> list) {
            List<String> out = new ArrayList<>();
            for (Object o : list) {
                String s = str(o);
                if (!s.isEmpty()) out.add(s);
            }
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            List<String> out = new ArrayList<>();
            for (String tok : s.split(",")) {
                if (!tok.isBlank()) out.add(tok.trim());
            }
            return out;
        }
        return Collections.emptyList();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0d) / 100.0d;
    }

    private static double round4(double v) {
        return Math.round(v * 10_000.0d) / 10_000.0d;
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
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
