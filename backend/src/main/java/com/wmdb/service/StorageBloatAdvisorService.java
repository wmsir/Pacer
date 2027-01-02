package com.wmdb.service;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SqlTicket;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.JdbcUrlSecurityValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * 存储空间树图（Treemap）、碎片膨胀分析与零命中/冗余索引治理顾问服务
 * <p>
 * 从原巨型 {@link EnterprisePowerOpsService} 拆分独立，专注负责：
 * <ol>
 *   <li>MySQL（InnoDB {@code DATA_FREE}）与 PostgreSQL（{@code n_dead_tup}）库表空间实时采样与 Treemap 分层聚合；</li>
 *   <li>表空间碎片膨胀率、可回收空间测算与 90 天容量线性增长预测；</li>
 *   <li>零命中索引（0-Hit Unused Indexes）与最左前缀冗余索引安全识别（严格保护主键与唯一约束语义）；</li>
 *   <li>一键生成标准瘦身治理审批工单及 {@code pg_repack} 在线重整命令。</li>
 * </ol>
 * </p>
 */
@Slf4j
@Service
public class StorageBloatAdvisorService {

    private static final int PROBE_TIMEOUT_SEC = 15;
    private static final DateTimeFormatter FMT_ISO_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final TicketService ticketService;

    @Autowired
    public StorageBloatAdvisorService(
            DbInstanceService dbInstanceService,
            TargetDataSourceManager targetDataSourceManager,
            @Autowired(required = false) TicketService ticketService) {
        this.dbInstanceService = dbInstanceService;
        this.targetDataSourceManager = targetDataSourceManager;
        this.ticketService = ticketService;
    }

    /**
     * 实时探测目标实例库表存储空间 Treemap、碎片膨胀率、90 天容量增长预测、零命中索引与左前缀冗余索引清单。
     */
    public Map<String, Object> analyzeStorageBloat(SysUser user, Long instanceId, String dbName) {
        if (instanceId == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        String filterDb = EnterprisePowerOpsService.validateOptionalIdentifier(dbName, "数据库名");
        String password = dbInstanceService.resolvePassword(instance);
        String jdbcUrl = filterDb.isEmpty()
                ? instance.getJdbcUrl()
                : JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), filterDb);

        List<EnterprisePowerOpsService.TableStorageMetric> tableMetrics = new ArrayList<>();
        List<EnterprisePowerOpsService.IndexUsageMetric> indexUsages = new ArrayList<>();
        List<EnterprisePowerOpsService.IndexDefinitionMeta> indexDefs = new ArrayList<>();
        String probeStatus = "LIVE_PROBED";
        String probeMessage = "已实时采集目标实例表空间、膨胀碎片率及索引使用统计";

        try (Connection conn = targetDataSourceManager.getConnection(instance, jdbcUrl, instance.getUsername(), password, PROBE_TIMEOUT_SEC)) {
            try {
                conn.setReadOnly(true);
            } catch (Exception ignored) {
            }
            if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                collectMysqlStorageAndIndexMetrics(conn, filterDb, tableMetrics, indexUsages, indexDefs);
            } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                collectPostgresStorageAndIndexMetrics(conn, filterDb, tableMetrics, indexUsages, indexDefs);
            } else {
                probeStatus = "UNSUPPORTED_ENGINE";
                probeMessage = "当前数据库引擎暂不支持自动存储膨胀与零命中索引采集";
            }
        } catch (Exception ex) {
            log.warn("实时采集实例 {} 存储空间与索引统计降级: {}", instance.getName(), ex.getMessage());
            probeStatus = "DEGRADED";
            probeMessage = "目标实例不可达或缺少元数据统计视图权限，已优雅返回空分析报告";
        }

        Map<String, Object> report = analyzeStorageBloatAndIndexes(dbType, tableMetrics, indexUsages, indexDefs);
        report.put("instanceId", instance.getId());
        report.put("instanceName", instance.getName());
        report.put("dbName", filterDb);
        report.put("probeStatus", probeStatus);
        report.put("probeMessage", probeMessage);
        report.put("probedAt", Instant.now().toString());
        return report;
    }

    /**
     * 纯函数计算存储空间 Treemap 层级、碎片/死元组膨胀排行、90 天增长预测、零命中索引与左前缀冗余索引清单。
     */
    public static Map<String, Object> analyzeStorageBloatAndIndexes(
            String dbType,
            List<EnterprisePowerOpsService.TableStorageMetric> tables,
            List<EnterprisePowerOpsService.IndexUsageMetric> indexUsages,
            List<EnterprisePowerOpsService.IndexDefinitionMeta> indexDefs) {
        SqlDialect dialect = toSqlDialect(dbType);
        boolean isPg = dialect == SqlDialect.POSTGRES;
        List<EnterprisePowerOpsService.TableStorageMetric> safeTables = tables != null ? tables : Collections.emptyList();
        List<EnterprisePowerOpsService.IndexUsageMetric> safeUsages = indexUsages != null ? indexUsages : Collections.emptyList();
        List<EnterprisePowerOpsService.IndexDefinitionMeta> safeDefs = indexDefs != null ? indexDefs : Collections.emptyList();

        long totalDataBytes = 0L;
        long totalIndexBytes = 0L;
        long totalReclaimableBytes = 0L;
        long oldestCreateMs = Long.MAX_VALUE;

        Map<String, List<Map<String, Object>>> dbTableNodes = new LinkedHashMap<>();
        Map<String, double[]> dbTotals = new LinkedHashMap<>(); // [dataMb, indexMb, reclaimableMb, totalMb]
        List<Map<String, Object>> bloatedTables = new ArrayList<>();

        for (EnterprisePowerOpsService.TableStorageMetric tm : safeTables) {
            if (tm == null || tm.tableName() == null || tm.tableName().isBlank()) continue;
            String db = tm.dbName() != null && !tm.dbName().isBlank() ? tm.dbName().trim() : (isPg ? "public" : "default");
            String tbl = tm.tableName().trim();
            long dataB = Math.max(0L, tm.dataBytes());
            long idxB = Math.max(0L, tm.indexBytes());
            long totalB = dataB + idxB + (isPg ? 0L : Math.max(0L, tm.freeBytes()));

            double bloatPct;
            long reclaimB;
            if (isPg) {
                long totalTup = Math.max(0L, tm.liveTuples()) + Math.max(0L, tm.deadTuples());
                bloatPct = totalTup > 0 ? round2((tm.deadTuples() * 100.0d) / totalTup) : 0.0d;
                reclaimB = Math.round(totalB * (bloatPct / 100.0d));
            } else {
                long freeB = Math.max(0L, tm.freeBytes());
                bloatPct = totalB > 0 ? round2((freeB * 100.0d) / totalB) : 0.0d;
                reclaimB = freeB;
            }

            totalDataBytes += dataB;
            totalIndexBytes += idxB;
            totalReclaimableBytes += reclaimB;
            if (tm.createTime() != null && tm.createTime().getTime() > 0) {
                oldestCreateMs = Math.min(oldestCreateMs, tm.createTime().getTime());
            }

            double dataMb = bytesToMb(dataB);
            double indexMb = bytesToMb(idxB);
            double reclaimMb = bytesToMb(reclaimB);
            double totalMb = bytesToMb(totalB);
            String healthStatus = bloatPct >= 30.0d ? "CRITICAL" : (bloatPct >= 15.0d ? "WARNING" : "HEALTHY");

            Map<String, Object> leaf = new LinkedHashMap<>();
            leaf.put("name", tbl);
            leaf.put("dbName", db);
            leaf.put("engine", safeString(tm.engine()));
            leaf.put("tableRows", tm.tableRows());
            leaf.put("dataMb", dataMb);
            leaf.put("indexMb", indexMb);
            leaf.put("reclaimableMb", reclaimMb);
            leaf.put("totalMb", totalMb);
            leaf.put("bloatPct", bloatPct);
            leaf.put("liveTuples", tm.liveTuples());
            leaf.put("deadTuples", tm.deadTuples());
            leaf.put("status", healthStatus);

            dbTableNodes.computeIfAbsent(db, k -> new ArrayList<>()).add(leaf);
            double[] acc = dbTotals.computeIfAbsent(db, k -> new double[4]);
            acc[0] += dataMb;
            acc[1] += indexMb;
            acc[2] += reclaimMb;
            acc[3] += totalMb;

            if (bloatPct >= 15.0d || reclaimMb >= 16.0d) {
                String recommendedAction = isPg ? "PG_REPACK" : "OPTIMIZE_TABLE";
                String ddl = EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(tbl).matches()
                        && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(db).matches()
                        ? (isPg
                        ? "VACUUM (ANALYZE) " + qualifyTable(db, tbl, dialect) + "; -- 推荐生产大表使用 pg_repack 在线重整"
                        : "OPTIMIZE TABLE " + qualifyTable(db, tbl, dialect) + ";")
                        : "";
                Map<String, Object> bt = new LinkedHashMap<>(leaf);
                bt.put("recommendedAction", recommendedAction);
                bt.put("recommendedDdl", ddl);
                bt.put("reason", isPg
                        ? String.format(Locale.ROOT, "死元组占比 %.2f%%（%d 死元组），预计可回收 %.2f MB", bloatPct, tm.deadTuples(), reclaimMb)
                        : String.format(Locale.ROOT, "表空间碎片率 %.2f%%（DATA_FREE=%.2f MB），建议低峰期重整回收空间", bloatPct, reclaimMb));
                bloatedTables.add(bt);
            }
        }

        bloatedTables.sort((a, b) -> Double.compare(
                ((Number) b.getOrDefault("reclaimableMb", 0.0d)).doubleValue(),
                ((Number) a.getOrDefault("reclaimableMb", 0.0d)).doubleValue()));

        // 构建 Treemap 层级（按库聚合 -> 按表降序）
        List<Map<String, Object>> dbChildren = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : dbTableNodes.entrySet()) {
            List<Map<String, Object>> leaves = e.getValue();
            leaves.sort((a, b) -> Double.compare(
                    ((Number) b.getOrDefault("totalMb", 0.0d)).doubleValue(),
                    ((Number) a.getOrDefault("totalMb", 0.0d)).doubleValue()));
            double[] acc = dbTotals.get(e.getKey());
            double dbTotalMb = round2(acc[3]);
            double dbReclaimMb = round2(acc[2]);
            Map<String, Object> dbNode = new LinkedHashMap<>();
            dbNode.put("name", e.getKey());
            dbNode.put("tableCount", leaves.size());
            dbNode.put("dataMb", round2(acc[0]));
            dbNode.put("indexMb", round2(acc[1]));
            dbNode.put("reclaimableMb", dbReclaimMb);
            dbNode.put("totalMb", dbTotalMb);
            dbNode.put("bloatPct", dbTotalMb > 0 ? round2((dbReclaimMb * 100.0d) / dbTotalMb) : 0.0d);
            dbNode.put("children", leaves);
            dbChildren.add(dbNode);
        }
        dbChildren.sort((a, b) -> Double.compare(
                ((Number) b.getOrDefault("totalMb", 0.0d)).doubleValue(),
                ((Number) a.getOrDefault("totalMb", 0.0d)).doubleValue()));

        double totalDataMb = bytesToMb(totalDataBytes);
        double totalIndexMb = bytesToMb(totalIndexBytes);
        double totalReclaimMb = bytesToMb(totalReclaimableBytes);
        double totalSizeMb = round2(totalDataMb + totalIndexMb + (isPg ? 0.0d : totalReclaimMb));

        Map<String, Object> treemap = new LinkedHashMap<>();
        treemap.put("name", "instance");
        treemap.put("totalMb", totalSizeMb);
        treemap.put("dataMb", totalDataMb);
        treemap.put("indexMb", totalIndexMb);
        treemap.put("reclaimableMb", totalReclaimMb);
        treemap.put("children", dbChildren);

        // 零命中索引（0-Hit Unused Indexes）
        List<Map<String, Object>> unusedIndexes = new ArrayList<>();
        for (EnterprisePowerOpsService.IndexUsageMetric um : safeUsages) {
            if (um == null || um.primaryOrUnique() || um.indexName() == null) continue;
            if ("PRIMARY".equalsIgnoreCase(um.indexName().trim())) continue;
            if (um.scanCount() == 0L && um.readCount() == 0L) {
                String db = um.dbName() != null ? um.dbName().trim() : (isPg ? "public" : "default");
                String tbl = um.tableName() != null ? um.tableName().trim() : "";
                String idx = um.indexName().trim();
                String dropDdl = buildDropIndexDdlSafe(db, tbl, idx, dialect);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("dbName", db);
                item.put("tableName", tbl);
                item.put("indexName", idx);
                item.put("scanCount", um.scanCount());
                item.put("writeCount", um.writeCount());
                item.put("indexSizeMb", bytesToMb(um.indexSizeBytes()));
                item.put("dropDdl", dropDdl);
                item.put("reason", "统计窗口内读取/扫描命中次数为 0，持续消耗写入维护开销与磁盘空间");
                unusedIndexes.add(item);
            }
        }
        unusedIndexes.sort((a, b) -> Double.compare(
                ((Number) b.getOrDefault("indexSizeMb", 0.0d)).doubleValue(),
                ((Number) a.getOrDefault("indexSizeMb", 0.0d)).doubleValue()));

        // 左前缀冗余与完全重复索引检测
        List<Map<String, Object>> redundantIndexes = detectRedundantLeftPrefixIndexes(safeDefs, dialect);

        // 90 天容量增长预测模型
        double dailyGrowthMb;
        String modelNote;
        if (totalSizeMb <= 0.0d) {
            dailyGrowthMb = 0.0d;
            modelNote = "当前无有效表空间采样数据";
        } else if (oldestCreateMs != Long.MAX_VALUE) {
            long ageDays = Math.max(7L, ChronoUnit.DAYS.between(
                    Instant.ofEpochMilli(oldestCreateMs).atZone(ZoneOffset.UTC).toLocalDate(),
                    LocalDate.now()));
            dailyGrowthMb = round2(Math.max(0.05d, totalSizeMb / (double) ageDays));
            modelNote = String.format(Locale.ROOT, "基于现存库表 %d 天平均历史增速线性外推（约 %.2f MB/天）", ageDays, dailyGrowthMb);
        } else {
            dailyGrowthMb = round2(Math.max(0.10d, totalSizeMb * 0.005d));
            modelNote = String.format(Locale.ROOT, "未采集到建表时间，按日均 0.5%% 基线增速测算（约 %.2f MB/天）", dailyGrowthMb);
        }

        double projected30d = round2(totalSizeMb + dailyGrowthMb * 30.0d);
        double projected60d = round2(totalSizeMb + dailyGrowthMb * 60.0d);
        double projected90d = round2(totalSizeMb + dailyGrowthMb * 90.0d);

        List<Map<String, Object>> milestones = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (int day : new int[]{0, 15, 30, 45, 60, 75, 90}) {
            Map<String, Object> pt = new LinkedHashMap<>();
            pt.put("day", day);
            pt.put("date", today.plusDays(day).format(FMT_ISO_DATE));
            pt.put("projectedMb", round2(totalSizeMb + dailyGrowthMb * day));
            milestones.add(pt);
        }

        Map<String, Object> growth90d = new LinkedHashMap<>();
        growth90d.put("currentSizeMb", totalSizeMb);
        growth90d.put("estimatedDailyGrowthMb", dailyGrowthMb);
        growth90d.put("projected30dMb", projected30d);
        growth90d.put("projected60dMb", projected60d);
        growth90d.put("projected90dMb", projected90d);
        growth90d.put("milestones", milestones);
        growth90d.put("modelNote", modelNote);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalSizeMb", totalSizeMb);
        summary.put("totalDataMb", totalDataMb);
        summary.put("totalIndexMb", totalIndexMb);
        summary.put("reclaimableMb", totalReclaimMb);
        summary.put("tableCount", safeTables.size());
        summary.put("bloatedTableCount", bloatedTables.size());
        summary.put("unusedIndexCount", unusedIndexes.size());
        summary.put("redundantIndexCount", redundantIndexes.size());
        summary.put("estimatedDailyGrowthMb", dailyGrowthMb);
        summary.put("projected90DaySizeMb", projected90d);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("dbType", dbType);
        report.put("summary", summary);
        report.put("treemap", treemap);
        report.put("bloatedTables", bloatedTables);
        report.put("unusedIndexes", unusedIndexes);
        report.put("redundantIndexes", redundantIndexes);
        report.put("growthProjection90d", growth90d);
        return report;
    }

    /**
     * 一键将零命中/冗余索引清理、OPTIMIZE TABLE 或 pg_repack 瘦身方案生成标准审批工单（或预填载荷）。
     */
    public Map<String, Object> createStorageSlimTicket(SysUser user, EnterprisePowerOpsService.StorageSlimTicketRequest req) {
        if (req == null || req.getInstanceId() == null) {
            throw new BusinessException("A0400", "目标实例 ID 不能为空");
        }
        if (req.getTargets() == null || req.getTargets().isEmpty()) {
            throw new BusinessException("A0400", "请至少选择 1 项待清理的索引或待收缩的表对象");
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(req.getInstanceId(), user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        SqlDialect dialect = toSqlDialect(dbType);
        boolean isPg = dialect == SqlDialect.POSTGRES;
        String defaultDb = EnterprisePowerOpsService.validateOptionalIdentifier(req.getDbName(), "数据库名");
        if (defaultDb.isEmpty() && instance.getDatabaseName() != null) {
            defaultDb = EnterprisePowerOpsService.validateOptionalIdentifier(instance.getDatabaseName(), "数据库名");
        }

        String defaultAction = (req.getActionType() != null && !req.getActionType().isBlank())
                ? req.getActionType().trim().toUpperCase(Locale.ROOT)
                : "DROP_INDEX";

        List<String> ddlLines = new ArrayList<>();
        List<List<String>> pgRepackCommands = new ArrayList<>();
        OnlineDdlExecutorService repackHelper = new OnlineDdlExecutorService();

        for (EnterprisePowerOpsService.StorageSlimTarget target : req.getTargets()) {
            if (target == null) continue;
            String tDb = (target.getDbName() != null && !target.getDbName().isBlank())
                    ? EnterprisePowerOpsService.validateIdentifier(target.getDbName(), "数据库名")
                    : defaultDb;
            String tTable = EnterprisePowerOpsService.validateIdentifier(target.getTableName(), "表名");
            String action = (target.getAction() != null && !target.getAction().isBlank())
                    ? target.getAction().trim().toUpperCase(Locale.ROOT)
                    : defaultAction;

            if ("DROP_INDEX".equals(action)) {
                String idx = EnterprisePowerOpsService.validateIdentifier(target.getIndexName(), "索引名");
                if ("PRIMARY".equalsIgnoreCase(idx)) {
                    throw new BusinessException("A0403", "安全拦截：严禁通过瘦身顾问删除 PRIMARY 主键索引");
                }
                ddlLines.add(buildDropIndexDdlSafe(tDb, tTable, idx, dialect));
            } else if ("OPTIMIZE_TABLE".equals(action)) {
                if (isPg) {
                    ddlLines.add("VACUUM (ANALYZE) " + qualifyTable(tDb, tTable, dialect) + ";");
                } else {
                    ddlLines.add("OPTIMIZE TABLE " + qualifyTable(tDb, tTable, dialect) + ";");
                }
            } else if ("PG_REPACK".equals(action)) {
                ddlLines.add("VACUUM (ANALYZE) " + qualifyTable(tDb, tTable, dialect) + ";");
                String schema = tDb.isEmpty() ? "public" : tDb;
                String pgDb = instance.getDatabaseName() != null && !instance.getDatabaseName().isBlank()
                        ? instance.getDatabaseName().trim() : "postgres";
                pgRepackCommands.add(repackHelper.buildPgRepackCommand(instance, pgDb, schema, tTable, false, false, 60));
            } else {
                throw new BusinessException("A0400", "不支持的存储瘦身动作类型：" + action);
            }
        }

        if (ddlLines.isEmpty()) {
            throw new BusinessException("A0400", "未能生成有效的存储瘦身 DDL 语句");
        }

        String combinedSql = String.join("\n", ddlLines);
        String reason = (req.getReason() != null && !req.getReason().isBlank())
                ? req.getReason().trim()
                : "存储膨胀与冗余/零命中索引一键瘦身治理（共 " + ddlLines.size() + " 项）";

        Map<String, Object> prefill = new LinkedHashMap<>();
        prefill.put("instanceId", instance.getId());
        prefill.put("instanceName", instance.getName());
        prefill.put("dbName", defaultDb);
        prefill.put("type", "DDL_CHANGE");
        prefill.put("reason", reason);
        prefill.put("sqlText", combinedSql);
        prefill.put("statementCount", ddlLines.size());
        if (!pgRepackCommands.isEmpty()) {
            prefill.put("pgRepackCommands", pgRepackCommands);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sqlScript", combinedSql);
        out.put("statementCount", ddlLines.size());
        out.put("pgRepackCommands", pgRepackCommands);
        out.put("prefillPayload", prefill);

        boolean autoSubmit = !Boolean.FALSE.equals(req.getAutoSubmit());
        if (autoSubmit && ticketService != null && user != null && user.getUsername() != null) {
            try {
                SqlTicket ticket = ticketService.submitTicket(
                        user.getUsername(), instance.getId(), defaultDb,
                        "DDL_CHANGE", reason, combinedSql, null, ddlLines.size(), null, null);
                out.put("created", true);
                out.put("ticketId", ticket != null && ticket.getId() != null ? String.valueOf(ticket.getId()) : null);
                out.put("businessKey", ticket != null ? ticket.getBusinessKey() : null);
                out.put("status", ticket != null ? ticket.getStatus() : "AUDITING");
                out.put("message", "已成功创建存储瘦身变更审批工单，请等待 DBA 审批后低峰期执行");
                return out;
            } catch (Exception ex) {
                log.warn("存储瘦身自动建单降级返回预填载荷: {}", ex.getMessage());
                out.put("created", false);
                out.put("fallbackReason", ex.getMessage());
                out.put("message", "已生成存储瘦身标准工单预填数据，请在工单页核对后提交");
                return out;
            }
        }
        out.put("created", false);
        out.put("message", "已生成存储瘦身标准工单预填载荷与执行命令");
        return out;
    }

    private static List<Map<String, Object>> detectRedundantLeftPrefixIndexes(
            List<EnterprisePowerOpsService.IndexDefinitionMeta> defs, SqlDialect dialect) {
        Map<String, List<EnterprisePowerOpsService.IndexDefinitionMeta>> byTable = new LinkedHashMap<>();
        for (EnterprisePowerOpsService.IndexDefinitionMeta d : defs) {
            if (d == null || d.columns() == null || d.columns().isEmpty()) continue;
            String key = (safeString(d.dbName()) + "." + safeString(d.tableName())).toLowerCase(Locale.ROOT);
            byTable.computeIfAbsent(key, k -> new ArrayList<>()).add(d);
        }

        List<Map<String, Object>> redundant = new ArrayList<>();
        for (List<EnterprisePowerOpsService.IndexDefinitionMeta> tableIndexes : byTable.values()) {
            Set<String> alreadyFlagged = new HashSet<>();
            for (int i = 0; i < tableIndexes.size(); i++) {
                EnterprisePowerOpsService.IndexDefinitionMeta a = tableIndexes.get(i);
                if (a.primary() || "PRIMARY".equalsIgnoreCase(a.indexName())) continue;
                String aKey = a.indexName().toLowerCase(Locale.ROOT);
                if (alreadyFlagged.contains(aKey)) continue;

                for (int j = 0; j < tableIndexes.size(); j++) {
                    if (i == j) continue;
                    EnterprisePowerOpsService.IndexDefinitionMeta b = tableIndexes.get(j);
                    if (b.columns().size() < a.columns().size()) continue;
                    if (a.unique() && (!b.unique() || b.columns().size() > a.columns().size())) {
                        continue;
                    }
                    if (a.columns().size() == b.columns().size()) {
                        if (b.primary() || (b.unique() && !a.unique())) {
                            // B 更强，A 冗余
                        } else if (a.indexName().compareToIgnoreCase(b.indexName()) <= 0) {
                            continue;
                        }
                    }
                    if (isLeftPrefixOf(a.columns(), b.columns())) {
                        alreadyFlagged.add(aKey);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("dbName", a.dbName());
                        item.put("tableName", a.tableName());
                        item.put("indexName", a.indexName());
                        item.put("columns", a.columns());
                        item.put("coveredByIndex", b.indexName());
                        item.put("coveredByColumns", b.columns());
                        item.put("dropDdl", buildDropIndexDdlSafe(a.dbName(), a.tableName(), a.indexName(), dialect));
                        item.put("reason", "索引 (" + String.join(", ", a.columns()) + ") 已被联合索引 "
                                + b.indexName() + " (" + String.join(", ", b.columns()) + ") 的最左前缀完全覆盖");
                        redundant.add(item);
                        break;
                    }
                }
            }
        }
        return redundant;
    }

    private static boolean isLeftPrefixOf(List<String> prefix, List<String> wider) {
        if (prefix.isEmpty() || wider.size() < prefix.size()) return false;
        for (int i = 0; i < prefix.size(); i++) {
            if (!prefix.get(i).equalsIgnoreCase(wider.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static String buildDropIndexDdlSafe(String dbName, String tableName, String indexName, SqlDialect dialect) {
        if (tableName == null || indexName == null
                || !EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(tableName).matches()
                || !EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(indexName).matches()) {
            return "";
        }
        String safeDb = (dbName != null && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(dbName).matches()) ? dbName : "";
        if (dialect == SqlDialect.POSTGRES) {
            String qualifiedIdx = safeDb.isEmpty()
                    ? quoteIdent(indexName, dialect)
                    : (quoteIdent(safeDb, dialect) + "." + quoteIdent(indexName, dialect));
            return "DROP INDEX CONCURRENTLY IF EXISTS " + qualifiedIdx + ";";
        }
        return "ALTER TABLE " + qualifyTable(safeDb, tableName, dialect) + " DROP INDEX "
                + quoteIdent(indexName, dialect) + ", ALGORITHM=INPLACE, LOCK=NONE;";
    }

    private void collectMysqlStorageAndIndexMetrics(
            Connection conn,
            String filterDb,
            List<EnterprisePowerOpsService.TableStorageMetric> tableMetrics,
            List<EnterprisePowerOpsService.IndexUsageMetric> indexUsages,
            List<EnterprisePowerOpsService.IndexDefinitionMeta> indexDefs) throws Exception {
        String tblSql = "SELECT TABLE_SCHEMA, TABLE_NAME, ENGINE, COALESCE(TABLE_ROWS, 0), "
                + "COALESCE(DATA_LENGTH, 0), COALESCE(INDEX_LENGTH, 0), COALESCE(DATA_FREE, 0), CREATE_TIME "
                + "FROM information_schema.TABLES WHERE TABLE_TYPE = 'BASE TABLE' "
                + (filterDb.isEmpty()
                ? "AND TABLE_SCHEMA NOT IN ('mysql','information_schema','performance_schema','sys') "
                : "AND TABLE_SCHEMA = ? ")
                + "ORDER BY (COALESCE(DATA_LENGTH,0) + COALESCE(INDEX_LENGTH,0) + COALESCE(DATA_FREE,0)) DESC LIMIT 300";
        try (PreparedStatement ps = conn.prepareStatement(tblSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tableMetrics.add(new EnterprisePowerOpsService.TableStorageMetric(
                            safeString(rs.getString(1)),
                            safeString(rs.getString(2)),
                            safeString(rs.getString(3)),
                            rs.getLong(4),
                            rs.getLong(5),
                            rs.getLong(6),
                            rs.getLong(7),
                            rs.getLong(4),
                            0L,
                            rs.getTimestamp(8)));
                }
            }
        }

        String statSql = "SELECT TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, NON_UNIQUE, COLUMN_NAME "
                + "FROM information_schema.STATISTICS WHERE "
                + (filterDb.isEmpty()
                ? "TABLE_SCHEMA NOT IN ('mysql','information_schema','performance_schema','sys') "
                : "TABLE_SCHEMA = ? ")
                + "ORDER BY TABLE_SCHEMA, TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX";
        Map<String, List<String>> idxColsMap = new LinkedHashMap<>();
        Map<String, boolean[]> idxFlagsMap = new LinkedHashMap<>();
        Map<String, String[]> idxHeaderMap = new LinkedHashMap<>();
        Set<String> uniqueOrPrimaryKeys = new HashSet<>();

        try (PreparedStatement ps = conn.prepareStatement(statSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String db = safeString(rs.getString(1));
                    String tbl = safeString(rs.getString(2));
                    String idx = safeString(rs.getString(3));
                    boolean unique = rs.getInt(4) == 0;
                    boolean primary = "PRIMARY".equalsIgnoreCase(idx);
                    String col = safeString(rs.getString(5));
                    String key = (db + "." + tbl + "." + idx).toLowerCase(Locale.ROOT);
                    idxColsMap.computeIfAbsent(key, k -> new ArrayList<>()).add(col);
                    idxFlagsMap.putIfAbsent(key, new boolean[]{unique, primary});
                    idxHeaderMap.putIfAbsent(key, new String[]{db, tbl, idx});
                    if (unique || primary) {
                        uniqueOrPrimaryKeys.add(key);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("采集 MySQL STATISTICS 跳过: {}", e.getMessage());
        }
        for (Map.Entry<String, List<String>> e : idxColsMap.entrySet()) {
            String[] hdr = idxHeaderMap.get(e.getKey());
            boolean[] flags = idxFlagsMap.get(e.getKey());
            indexDefs.add(new EnterprisePowerOpsService.IndexDefinitionMeta(hdr[0], hdr[1], hdr[2], flags[0], flags[1], e.getValue()));
        }

        String usageSql = "SELECT OBJECT_SCHEMA, OBJECT_NAME, INDEX_NAME, COUNT_STAR, COUNT_READ, COUNT_WRITE "
                + "FROM performance_schema.table_io_waits_summary_by_index_usage "
                + "WHERE INDEX_NAME IS NOT NULL AND INDEX_NAME <> 'PRIMARY' "
                + (filterDb.isEmpty()
                ? "AND OBJECT_SCHEMA NOT IN ('mysql','information_schema','performance_schema','sys') "
                : "AND OBJECT_SCHEMA = ? ")
                + "LIMIT 500";
        try (PreparedStatement ps = conn.prepareStatement(usageSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterDb.isEmpty()) ps.setString(1, filterDb);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String db = safeString(rs.getString(1));
                    String tbl = safeString(rs.getString(2));
                    String idx = safeString(rs.getString(3));
                    String key = (db + "." + tbl + "." + idx).toLowerCase(Locale.ROOT);
                    indexUsages.add(new EnterprisePowerOpsService.IndexUsageMetric(
                            db, tbl, idx,
                            rs.getLong(4),
                            rs.getLong(5),
                            rs.getLong(6),
                            0L,
                            uniqueOrPrimaryKeys.contains(key)));
                }
            }
        } catch (Exception e) {
            log.debug("采集 MySQL performance_schema 索引命中统计跳过: {}", e.getMessage());
        }
    }

    private void collectPostgresStorageAndIndexMetrics(
            Connection conn,
            String filterSchema,
            List<EnterprisePowerOpsService.TableStorageMetric> tableMetrics,
            List<EnterprisePowerOpsService.IndexUsageMetric> indexUsages,
            List<EnterprisePowerOpsService.IndexDefinitionMeta> indexDefs) throws Exception {
        String tblSql = "SELECT s.schemaname, s.relname, COALESCE(s.n_live_tup, 0), COALESCE(s.n_dead_tup, 0), "
                + "COALESCE(pg_relation_size(s.relid), 0), COALESCE(pg_indexes_size(s.relid), 0) "
                + "FROM pg_stat_user_tables s "
                + (filterSchema.isEmpty() ? "" : "WHERE s.schemaname = ? ")
                + "ORDER BY pg_total_relation_size(s.relid) DESC LIMIT 300";
        try (PreparedStatement ps = conn.prepareStatement(tblSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterSchema.isEmpty()) ps.setString(1, filterSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long live = rs.getLong(3);
                    long dead = rs.getLong(4);
                    tableMetrics.add(new EnterprisePowerOpsService.TableStorageMetric(
                            safeString(rs.getString(1)),
                            safeString(rs.getString(2)),
                            "heap",
                            live,
                            rs.getLong(5),
                            rs.getLong(6),
                            0L,
                            live,
                            dead,
                            null));
                }
            }
        }

        String idxUsageSql = "SELECT s.schemaname, s.relname, s.indexrelname, COALESCE(s.idx_scan, 0), "
                + "COALESCE(s.idx_tup_read, 0), COALESCE(pg_relation_size(s.indexrelid), 0), "
                + "COALESCE(i.indisprimary, false), COALESCE(i.indisunique, false) "
                + "FROM pg_stat_user_indexes s JOIN pg_index i ON s.indexrelid = i.indexrelid "
                + (filterSchema.isEmpty() ? "" : "WHERE s.schemaname = ? ")
                + "ORDER BY pg_relation_size(s.indexrelid) DESC LIMIT 500";
        try (PreparedStatement ps = conn.prepareStatement(idxUsageSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterSchema.isEmpty()) ps.setString(1, filterSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    boolean isPriOrUniq = rs.getBoolean(7) || rs.getBoolean(8);
                    indexUsages.add(new EnterprisePowerOpsService.IndexUsageMetric(
                            safeString(rs.getString(1)),
                            safeString(rs.getString(2)),
                            safeString(rs.getString(3)),
                            rs.getLong(4),
                            rs.getLong(5),
                            0L,
                            rs.getLong(6),
                            isPriOrUniq));
                }
            }
        } catch (Exception e) {
            log.debug("采集 PostgreSQL pg_stat_user_indexes 跳过: {}", e.getMessage());
        }

        String defSql = "SELECT ns.nspname, t.relname, idx.relname, i.indisunique, i.indisprimary, "
                + "array_to_string(array_agg(a.attname ORDER BY ord.n), ',') AS cols "
                + "FROM pg_index i "
                + "JOIN pg_class t ON t.oid = i.indrelid "
                + "JOIN pg_class idx ON idx.oid = i.indexrelid "
                + "JOIN pg_namespace ns ON ns.oid = t.relnamespace "
                + "JOIN LATERAL unnest(i.indkey) WITH ORDINALITY AS ord(attnum, n) ON TRUE "
                + "JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = ord.attnum "
                + "WHERE ns.nspname NOT IN ('pg_catalog', 'information_schema') "
                + (filterSchema.isEmpty() ? "" : "AND ns.nspname = ? ")
                + "GROUP BY ns.nspname, t.relname, idx.relname, i.indisunique, i.indisprimary LIMIT 500";
        try (PreparedStatement ps = conn.prepareStatement(defSql)) {
            ps.setQueryTimeout(PROBE_TIMEOUT_SEC);
            if (!filterSchema.isEmpty()) ps.setString(1, filterSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String colsCsv = safeString(rs.getString(6));
                    List<String> cols = colsCsv.isEmpty() ? Collections.emptyList()
                            : Arrays.stream(colsCsv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
                    indexDefs.add(new EnterprisePowerOpsService.IndexDefinitionMeta(
                            safeString(rs.getString(1)),
                            safeString(rs.getString(2)),
                            safeString(rs.getString(3)),
                            rs.getBoolean(4),
                            rs.getBoolean(5),
                            cols));
                }
            }
        } catch (Exception e) {
            log.debug("采集 PostgreSQL 索引列清单跳过: {}", e.getMessage());
        }
    }

    private static SqlDialect toSqlDialect(String dbType) {
        if (dbType == null) return SqlDialect.MYSQL;
        return switch (dbType.trim().toLowerCase(Locale.ROOT)) {
            case "postgresql", "postgres", "opengauss", "kingbase" -> SqlDialect.POSTGRES;
            case "oracle", "dameng", "dm" -> SqlDialect.ORACLE;
            default -> SqlDialect.MYSQL;
        };
    }

    private static String quoteIdent(String ident, SqlDialect dialect) {
        EnterprisePowerOpsService.validateIdentifier(ident, "对象标识符");
        return dialect == SqlDialect.MYSQL ? ("`" + ident + "`") : ("\"" + ident + "\"");
    }

    private static String qualifyTable(String dbName, String tableName, SqlDialect dialect) {
        String safeTable = EnterprisePowerOpsService.validateIdentifier(tableName, "表名");
        if (dbName != null && !dbName.trim().isEmpty()) {
            String safeDb = EnterprisePowerOpsService.validateIdentifier(dbName, "库名");
            return quoteIdent(safeDb, dialect) + "." + quoteIdent(safeTable, dialect);
        }
        return quoteIdent(safeTable, dialect);
    }

    private static double bytesToMb(long bytes) {
        return round2(Math.max(0L, bytes) / (1024.0d * 1024.0d));
    }

    private static String safeString(String s) {
        return s == null ? "" : s.trim();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    // =========================================================================
    // V17: 最小二乘线性回归磁盘耗尽天数预测（Days-to-Full）与 B-Tree 最左前缀冗余金丝雀回收
    // =========================================================================

    /**
     * 用于 B-Tree 最左前缀冗余索引检测的标准索引规格描述。
     */
    public record IndexSpec(
            String dbName,
            String tableName,
            String indexName,
            List<String> columns,
            boolean unique,
            boolean primary,
            String indexType,
            long sizeBytes) {

        public IndexSpec(String tableName, String indexName, List<String> columns, boolean unique, boolean primary) {
            this("", tableName, indexName, columns, unique, primary, "BTREE", 0L);
        }

        public IndexSpec(String dbName, String tableName, String indexName, List<String> columns, boolean unique, boolean primary) {
            this(dbName, tableName, indexName, columns, unique, primary, "BTREE", 0L);
        }
    }

    /**
     * 基于普通最小二乘线性回归（OLS: {@code sizeGb = intercept + slope * day}）预测磁盘空间耗尽剩余天数（Days-to-Full）。
     *
     * @param daySizePoints  历史采样点序列，每项为 {@code [dayOffset, usedSizeGb]}
     * @param diskCapacityGb 目标存储卷总容量（GB，必须 &gt; 0）
     * @return 包含斜率（GB/天）、截距、决定系数 R²、当前用量、预计耗尽剩余天数及告警等级的预测报告
     */
    public static Map<String, Object> forecastDaysToDiskFull(List<double[]> daySizePoints, double diskCapacityGb) {
        if (!Double.isFinite(diskCapacityGb) || diskCapacityGb <= 0.0d) {
            throw new BusinessException("A0400", "磁盘总容量 diskCapacityGb 必须大于 0");
        }
        List<double[]> valid = new ArrayList<>();
        if (daySizePoints != null) {
            for (double[] pt : daySizePoints) {
                if (pt != null && pt.length >= 2
                        && Double.isFinite(pt[0]) && Double.isFinite(pt[1]) && pt[1] >= 0.0d) {
                    valid.add(new double[]{pt[0], pt[1]});
                }
            }
        }
        valid.sort(Comparator.comparingDouble(a -> a[0]));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("diskCapacityGb", round2(diskCapacityGb));
        out.put("sampleCount", valid.size());

        if (valid.size() < 2) {
            double latestGb = valid.isEmpty() ? 0.0d : round2(valid.get(0)[1]);
            out.put("currentSizeGb", latestGb);
            out.put("usagePct", round2((latestGb / diskCapacityGb) * 100.0d));
            out.put("slopeGbPerDay", 0.0d);
            out.put("interceptGb", latestGb);
            out.put("rSquared", 0.0d);
            out.put("daysToFull", null);
            out.put("estimatedFullDate", null);
            out.put("status", "INSUFFICIENT_DATA");
            out.put("alertLevel", latestGb >= diskCapacityGb ? "CRITICAL" : "HEALTHY");
            return out;
        }

        int n = valid.size();
        double sumX = 0.0d;
        double sumY = 0.0d;
        for (double[] p : valid) {
            sumX += p[0];
            sumY += p[1];
        }
        double meanX = sumX / n;
        double meanY = sumY / n;

        double sxx = 0.0d;
        double sxy = 0.0d;
        double syy = 0.0d;
        for (double[] p : valid) {
            double dx = p[0] - meanX;
            double dy = p[1] - meanY;
            sxx += dx * dx;
            sxy += dx * dy;
            syy += dy * dy;
        }

        double maxDay = valid.get(n - 1)[0];
        double latestObservedGb = valid.get(n - 1)[1];
        double slope = sxx > 1e-12d ? (sxy / sxx) : 0.0d;
        double intercept = meanY - slope * meanX;
        double rSquared = (sxx > 1e-12d && syy > 1e-12d)
                ? Math.max(0.0d, Math.min(1.0d, (sxy * sxy) / (sxx * syy)))
                : (syy <= 1e-12d ? 1.0d : 0.0d);

        double fittedLatestGb = Math.max(0.0d, intercept + slope * maxDay);
        double effectiveCurrentGb = Math.max(latestObservedGb, fittedLatestGb);
        double usagePct = round2((latestObservedGb / diskCapacityGb) * 100.0d);

        out.put("currentDay", round2(maxDay));
        out.put("currentSizeGb", round2(latestObservedGb));
        out.put("fittedCurrentSizeGb", round2(fittedLatestGb));
        out.put("remainingCapacityGb", round2(Math.max(0.0d, diskCapacityGb - latestObservedGb)));
        out.put("usagePct", usagePct);
        out.put("slopeGbPerDay", Math.round(slope * 10_000.0d) / 10_000.0d);
        out.put("interceptGb", round2(intercept));
        out.put("rSquared", Math.round(rSquared * 10_000.0d) / 10_000.0d);
        out.put("projected30dGb", round2(Math.max(0.0d, intercept + slope * (maxDay + 30.0d))));
        out.put("projected90dGb", round2(Math.max(0.0d, intercept + slope * (maxDay + 90.0d))));

        if (latestObservedGb >= diskCapacityGb || effectiveCurrentGb >= diskCapacityGb) {
            out.put("daysToFull", 0.0d);
            out.put("estimatedFullDate", LocalDate.now().format(FMT_ISO_DATE));
            out.put("status", "DISK_FULL");
            out.put("alertLevel", "CRITICAL");
            return out;
        }

        if (slope <= 1e-9d) {
            out.put("daysToFull", null);
            out.put("estimatedFullDate", null);
            out.put("status", "STABLE_OR_SHRINKING");
            out.put("alertLevel", usagePct >= 90.0d ? "WARNING" : "HEALTHY");
            return out;
        }

        double targetDay = (diskCapacityGb - intercept) / slope;
        double daysRemaining = Math.max(0.0d, targetDay - maxDay);
        double roundedDays = round2(daysRemaining);
        String alertLevel = roundedDays <= 14.0d ? "CRITICAL"
                : (roundedDays <= 30.0d ? "WARNING" : (roundedDays <= 90.0d ? "NOTICE" : "HEALTHY"));

        out.put("daysToFull", roundedDays);
        out.put("estimatedFullDate", LocalDate.now().plusDays(Math.round(daysRemaining)).format(FMT_ISO_DATE));
        out.put("status", "GROWING");
        out.put("alertLevel", alertLevel);
        return out;
    }

    /**
     * 检测 B-Tree 最左前缀重叠冗余索引（如 {@code (a)} 被 {@code (a, b)} 完全覆盖），
     * 严格保护主键与唯一约束语义，并生成零风险的 {@code ALTER TABLE ... ALTER INDEX ... INVISIBLE} 金丝雀灰度回收 SQL。
     */
    public static List<Map<String, Object>> detectRedundantPrefixIndexes(List<IndexSpec> indexes) {
        if (indexes == null || indexes.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, List<IndexSpec>> byTable = new LinkedHashMap<>();
        for (IndexSpec spec : indexes) {
            if (spec == null || spec.tableName() == null || spec.tableName().isBlank()
                    || spec.indexName() == null || spec.indexName().isBlank()
                    || spec.columns() == null || spec.columns().isEmpty()) {
                continue;
            }
            if (!isBtreeCompatibleType(spec.indexType())) {
                continue;
            }
            String key = (safeString(spec.dbName()) + "." + safeString(spec.tableName())).toLowerCase(Locale.ROOT);
            byTable.computeIfAbsent(key, k -> new ArrayList<>()).add(spec);
        }

        List<Map<String, Object>> findings = new ArrayList<>();
        for (List<IndexSpec> tableSpecs : byTable.values()) {
            Set<String> flagged = new HashSet<>();
            for (int i = 0; i < tableSpecs.size(); i++) {
                IndexSpec narrow = tableSpecs.get(i);
                if (narrow.primary() || "PRIMARY".equalsIgnoreCase(narrow.indexName().trim())) {
                    continue;
                }
                String narrowKey = narrow.indexName().trim().toLowerCase(Locale.ROOT);
                if (flagged.contains(narrowKey)) {
                    continue;
                }

                for (int j = 0; j < tableSpecs.size(); j++) {
                    if (i == j) continue;
                    IndexSpec wider = tableSpecs.get(j);
                    if (wider.columns().size() < narrow.columns().size()) {
                        continue;
                    }
                    // 保护唯一性约束：单列/窄列 UNIQUE 索引不可被更宽的联合索引替代（联合唯一允许前缀列重复）
                    if (narrow.unique() && (!wider.unique() || wider.columns().size() > narrow.columns().size())) {
                        continue;
                    }
                    // 完全同列重复索引消重判定：优先保留 PRIMARY / UNIQUE / 字典序较小者
                    if (narrow.columns().size() == wider.columns().size()) {
                        if (wider.primary() || (wider.unique() && !narrow.unique())) {
                            // wider 约束更强，标记 narrow 冗余
                        } else if (narrow.indexName().compareToIgnoreCase(wider.indexName()) <= 0) {
                            continue;
                        }
                    }

                    if (isLeftPrefixOf(narrow.columns(), wider.columns())) {
                        flagged.add(narrowKey);
                        String safeDb = safeString(narrow.dbName());
                        String safeTbl = narrow.tableName().trim();
                        String safeIdx = narrow.indexName().trim();
                        String invisibleDdl = buildInvisibleCanaryDdlSafe(safeDb, safeTbl, safeIdx, true);
                        String visibleRestoreDdl = buildInvisibleCanaryDdlSafe(safeDb, safeTbl, safeIdx, false);
                        String dropDdl = buildDropIndexDdlSafe(safeDb, safeTbl, safeIdx, SqlDialect.MYSQL);

                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("dbName", safeDb);
                        item.put("tableName", safeTbl);
                        item.put("indexName", safeIdx);
                        item.put("columns", narrow.columns());
                        item.put("coveredByIndex", wider.indexName().trim());
                        item.put("coveredByColumns", wider.columns());
                        item.put("reclaimableBytes", Math.max(0L, narrow.sizeBytes()));
                        item.put("reclaimableMb", bytesToMb(narrow.sizeBytes()));
                        item.put("invisibleCanaryDdl", invisibleDdl);
                        item.put("restoreVisibleDdl", visibleRestoreDdl);
                        item.put("dropDdl", dropDdl);
                        item.put("reason", "B-Tree 索引 (" + String.join(", ", narrow.columns())
                                + ") 已被联合索引 " + wider.indexName().trim()
                                + " (" + String.join(", ", wider.columns())
                                + ") 的最左前缀完全覆盖，建议先置为 INVISIBLE 金丝雀观察无慢查询退化后再在线回收");
                        findings.add(item);
                        break;
                    }
                }
            }
        }
        return findings;
    }

    /**
     * 综合服务接口（供 {@code POST /api/v1/omni-gov/storage/forecast-and-redundant} 调用）：
     * 支持实时连接目标实例采集表容量与索引定义，和/或对传入的时间序列容量点与索引规格执行回归预测及冗余检测。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> analyzeForecastAndRedundantIndexes(SysUser user, Map<String, Object> req) {
        if (user == null || user.getUsername() == null || user.getUsername().isBlank()) {
            throw new BusinessException("A0220", "未登录或登录凭据已过期");
        }
        Map<String, Object> safeReq = req != null ? req : Collections.emptyMap();
        Long instanceId = parseOptLong(safeReq.get("instanceId"));
        String dbName = safeReq.get("dbName") != null ? String.valueOf(safeReq.get("dbName")).trim() : "";
        double diskCapacityGb = parseOptDouble(safeReq.get("diskCapacityGb"), 500.0d);

        List<double[]> points = parseDaySizePoints(safeReq.get("daySizePoints"));
        List<IndexSpec> specs = parseIndexSpecs(safeReq.get("indexes"), dbName);
        Map<String, Object> liveBloatReport = null;

        if (instanceId != null) {
            DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
            String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
            String filterDb = EnterprisePowerOpsService.validateOptionalIdentifier(dbName, "数据库名");
            String pwd = dbInstanceService.resolvePassword(instance);
            String jdbcUrl = filterDb.isEmpty()
                    ? instance.getJdbcUrl()
                    : JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), filterDb);

            List<EnterprisePowerOpsService.TableStorageMetric> tableMetrics = new ArrayList<>();
            List<EnterprisePowerOpsService.IndexUsageMetric> indexUsages = new ArrayList<>();
            List<EnterprisePowerOpsService.IndexDefinitionMeta> indexDefs = new ArrayList<>();

            try (Connection conn = targetDataSourceManager.getConnection(
                    instance, jdbcUrl, instance.getUsername(), pwd, PROBE_TIMEOUT_SEC)) {
                try { conn.setReadOnly(true); } catch (Exception ignored) {}
                if ("mysql".equals(dbType) || "mariadb".equals(dbType) || "tidb".equals(dbType) || "oceanbase".equals(dbType)) {
                    collectMysqlStorageAndIndexMetrics(conn, filterDb, tableMetrics, indexUsages, indexDefs);
                } else if ("postgresql".equals(dbType) || "postgres".equals(dbType) || "opengauss".equals(dbType) || "kingbase".equals(dbType)) {
                    collectPostgresStorageAndIndexMetrics(conn, filterDb, tableMetrics, indexUsages, indexDefs);
                }
            } catch (Exception ex) {
                log.warn("实时采集实例 {} 容量预测与冗余索引元数据降级: {}", instance.getName(), ex.getMessage());
            }

            liveBloatReport = analyzeStorageBloatAndIndexes(dbType, tableMetrics, indexUsages, indexDefs);
            if (specs.isEmpty() && !indexDefs.isEmpty()) {
                Map<String, Long> sizeByIdx = new HashMap<>();
                for (EnterprisePowerOpsService.IndexUsageMetric um : indexUsages) {
                    String k = (safeString(um.dbName()) + "." + safeString(um.tableName()) + "." + safeString(um.indexName()))
                            .toLowerCase(Locale.ROOT);
                    sizeByIdx.put(k, um.indexSizeBytes());
                }
                for (EnterprisePowerOpsService.IndexDefinitionMeta def : indexDefs) {
                    String k = (safeString(def.dbName()) + "." + safeString(def.tableName()) + "." + safeString(def.indexName()))
                            .toLowerCase(Locale.ROOT);
                    specs.add(new IndexSpec(def.dbName(), def.tableName(), def.indexName(),
                            def.columns(), def.unique(), def.primary(), "BTREE", sizeByIdx.getOrDefault(k, 0L)));
                }
            }
            if (points.isEmpty() && liveBloatReport.get("growthProjection90d") instanceof Map<?, ?> gp) {
                double currMb = parseOptDouble(gp.get("currentSizeMb"), 0.0d);
                double dailyMb = parseOptDouble(gp.get("estimatedDailyGrowthMb"), 0.0d);
                if (currMb > 0.0d) {
                    double currGb = currMb / 1024.0d;
                    double dailyGb = dailyMb / 1024.0d;
                    points.add(new double[]{-30.0d, Math.max(0.01d, currGb - dailyGb * 30.0d)});
                    points.add(new double[]{-15.0d, Math.max(0.01d, currGb - dailyGb * 15.0d)});
                    points.add(new double[]{0.0d, currGb});
                }
            }
        }

        Map<String, Object> forecast = forecastDaysToDiskFull(points, diskCapacityGb);
        List<Map<String, Object>> redundant = detectRedundantPrefixIndexes(specs);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("instanceId", instanceId);
        out.put("dbName", dbName);
        out.put("diskCapacityGb", diskCapacityGb);
        out.put("forecast", forecast);
        out.put("redundantPrefixIndexes", redundant);
        out.put("redundantCount", redundant.size());
        if (liveBloatReport != null) {
            out.put("liveStorageSummary", liveBloatReport.get("summary"));
        }
        return out;
    }

    private static boolean isBtreeCompatibleType(String indexType) {
        if (indexType == null || indexType.isBlank()) return true;
        String up = indexType.trim().toUpperCase(Locale.ROOT);
        return "BTREE".equals(up) || "B-TREE".equals(up) || "NORMAL".equals(up) || "CLUSTERED".equals(up) || "NONCLUSTERED".equals(up);
    }

    private static String buildInvisibleCanaryDdlSafe(String dbName, String tableName, String indexName, boolean invisible) {
        if (tableName == null || indexName == null
                || !EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(tableName).matches()
                || !EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(indexName).matches()) {
            return "";
        }
        String safeDb = (dbName != null && EnterprisePowerOpsService.SAFE_IDENTIFIER.matcher(dbName).matches()) ? dbName : "";
        return "ALTER TABLE " + qualifyTable(safeDb, tableName, SqlDialect.MYSQL)
                + " ALTER INDEX " + quoteIdent(indexName, SqlDialect.MYSQL)
                + (invisible ? " INVISIBLE;" : " VISIBLE;");
    }

    private static List<double[]> parseDaySizePoints(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return new ArrayList<>();
        }
        List<double[]> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof double[] arr && arr.length >= 2) {
                out.add(new double[]{arr[0], arr[1]});
            } else if (item instanceof List<?> pair && pair.size() >= 2) {
                Double d = parseOptDoubleObj(pair.get(0));
                Double s = parseOptDoubleObj(pair.get(1));
                if (d != null && s != null) out.add(new double[]{d, s});
            } else if (item instanceof Map<?, ?> m) {
                Double d = parseOptDoubleObj(m.get("day") != null ? m.get("day") : m.get("x"));
                Double s = parseOptDoubleObj(m.get("sizeGb") != null ? m.get("sizeGb") : m.get("y"));
                if (d != null && s != null) out.add(new double[]{d, s});
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<IndexSpec> parseIndexSpecs(Object raw, String defaultDb) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return new ArrayList<>();
        }
        List<IndexSpec> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof IndexSpec spec) {
                out.add(spec);
            } else if (item instanceof Map<?, ?> m) {
                String db = m.get("dbName") != null ? String.valueOf(m.get("dbName")).trim() : defaultDb;
                String tbl = m.get("tableName") != null ? String.valueOf(m.get("tableName")).trim() : "";
                String idx = m.get("indexName") != null ? String.valueOf(m.get("indexName")).trim() : "";
                List<String> cols = new ArrayList<>();
                if (m.get("columns") instanceof List<?> cl) {
                    for (Object c : cl) {
                        if (c != null && !String.valueOf(c).isBlank()) cols.add(String.valueOf(c).trim());
                    }
                }
                boolean uniq = Boolean.TRUE.equals(m.get("unique")) || "true".equalsIgnoreCase(String.valueOf(m.get("unique")));
                boolean pri = Boolean.TRUE.equals(m.get("primary")) || "true".equalsIgnoreCase(String.valueOf(m.get("primary")));
                String type = m.get("indexType") != null ? String.valueOf(m.get("indexType")).trim() : "BTREE";
                Long bytes = parseOptLong(m.get("sizeBytes"));
                if (!tbl.isEmpty() && !idx.isEmpty() && !cols.isEmpty()) {
                    out.add(new IndexSpec(db, tbl, idx, cols, uniq, pri, type, bytes != null ? bytes : 0L));
                }
            }
        }
        return out;
    }

    private static Long parseOptLong(Object v) {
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

    private static Double parseOptDoubleObj(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.doubleValue();
        String s = String.valueOf(v).trim();
        if (s.isEmpty()) return null;
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static double parseOptDouble(Object v, double fallback) {
        Double d = parseOptDoubleObj(v);
        return d != null ? d : fallback;
    }
}
