package com.wmdb.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.wmdb.config.TenantContextHolder;
import com.wmdb.exception.BusinessException;
import com.wmdb.mapper.DbInstanceMapper;
import com.wmdb.mapper.SchemaBaselineMapper;
import com.wmdb.mapper.SchemaDriftRecordMapper;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SchemaBaseline;
import com.wmdb.model.SchemaDriftRecord;
import com.wmdb.model.SysUser;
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
import java.util.*;

/**
 * 表结构漂移检测服务（F13）
 * <p>
 * 采集目标实例/数据库的表结构基线快照并持久化，支持手动立即巡检与后台定时巡检，
 * 自动比对线上实时结构与基线差异，发现绕过平台手工改库（新增/删除/修改表与字段/索引）并生成基线修复 DDL。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaDriftService {

    private final SchemaBaselineMapper baselineMapper;
    private final SchemaDriftRecordMapper driftRecordMapper;
    private final DbInstanceMapper dbInstanceMapper;
    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private NotificationService notificationService;

    @Value("${wmdb.schema-compare.max-tables:2000}")
    private int maxTables = 2000;

    @Value("${wmdb.schema-drift.enabled:true}")
    private boolean scheduledScanEnabled = true;

    public SchemaBaseline captureBaseline(SysUser user, Long instanceId, String dbName) {
        DbInstance instance = dbInstanceService.requireInstanceAccess(instanceId, user);
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        if (NoSqlReadOnlyQueryService.isCustomQueryEngine(dbType)) {
            throw new BusinessException("A0400", "暂不支持对 NoSQL/HTTP 引擎（" + dbType + "）采集关系型表结构基线");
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
                    .last("LIMIT 1"));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", b.getId());
            item.put("instanceId", b.getInstanceId());
            item.put("instanceName", b.getInstanceName());
            item.put("dbName", b.getDbName());
            item.put("tableCount", b.getTableCount());
            item.put("capturedBy", b.getCapturedBy());
            item.put("capturedAt", b.getCapturedAt());
            item.put("latestDrift", latest);
            out.add(item);
        }
        return out;
    }

    public void deleteBaseline(SysUser user, Long baselineId) {
        SchemaBaseline b = baselineMapper.selectById(baselineId);
        if (b == null) return;
        dbInstanceService.requireInstanceAccess(b.getInstanceId(), user);
        driftRecordMapper.delete(new QueryWrapper<SchemaDriftRecord>().eq("baseline_id", baselineId));
        baselineMapper.deleteById(baselineId);
    }

    public SchemaDriftRecord checkBaselineNow(SysUser user, Long baselineId) {
        SchemaBaseline baseline = baselineMapper.selectById(baselineId);
        if (baseline == null) {
            throw new BusinessException("A0404", "结构基线不存在: #" + baselineId);
        }
        DbInstance instance = dbInstanceService.requireInstanceAccess(baseline.getInstanceId(), user);
        return runDriftComparison(baseline, instance, user != null ? user.getUsername() : "manual");
    }

    public List<SchemaDriftRecord> listDriftRecords(SysUser user, Long baselineId, int limit) {
        QueryWrapper<SchemaDriftRecord> qw = new QueryWrapper<SchemaDriftRecord>()
                .eq("tenant_id", currentTenant())
                .orderByDesc("checked_at")
                .last("LIMIT " + Math.max(1, Math.min(limit, 100)));
        if (baselineId != null) {
            qw.eq("baseline_id", baselineId);
        }
        List<SchemaDriftRecord> list = driftRecordMapper.selectList(qw);
        List<SchemaDriftRecord> filtered = new ArrayList<>();
        for (SchemaDriftRecord r : list) {
            DbInstance inst = dbInstanceMapper.selectById(r.getInstanceId());
            if (inst == null || user == null || dbInstanceService.canUserAccessInstance(inst, user)) {
                filtered.add(r);
            }
        }
        return filtered;
    }

    /**
     * 后台定时漂移巡检（默认每小时执行一次）
     */
    @Scheduled(fixedDelayString = "${wmdb.schema-drift.scan-interval-ms:3600000}", initialDelay = 180000)
    public void scheduledDriftScan() {
        if (!scheduledScanEnabled) return;
        try {
            List<SchemaBaseline> baselines = baselineMapper.selectList(new QueryWrapper<SchemaBaseline>());
            for (SchemaBaseline b : baselines) {
                try {
                    DbInstance inst = dbInstanceMapper.selectById(b.getInstanceId());
                    if (inst == null) continue;
                    SchemaDriftRecord rec = runDriftComparison(b, inst, "scheduled-scanner");
                    if (Boolean.TRUE.equals(rec.getHasDrift())) {
                        log.warn("[SchemaDrift] 检测到结构漂移：实例={} 库={} 差异={}",
                                inst.getName(), b.getDbName(), rec.getDiffSummary());
                    }
                } catch (Exception ex) {
                    log.debug("[SchemaDrift] 定时巡检基线 #{} 跳过: {}", b.getId(), ex.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("[SchemaDrift] 定时任务异常: {}", e.getMessage());
        }
    }

    /**
     * 核心漂移计算（可被单测直接调用）
     */
    public static SchemaDriftRecord evaluateDriftSnapshot(SchemaBaseline baseline,
                                                          List<SchemaModel.Table> baselineTables,
                                                          List<SchemaModel.Table> liveTables,
                                                          String dbType,
                                                          String checkedBy) {
        // source = baseline（期望状态）, target = live（当前线上状态）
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

    private SchemaDriftRecord runDriftComparison(SchemaBaseline baseline, DbInstance instance, String checkedBy) {
        List<SchemaModel.Table> baselineTables;
        try {
            baselineTables = objectMapper.readValue(baseline.getSnapshotJson(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new BusinessException("A0500", "解析历史表结构基线快照失败：" + e.getMessage());
        }
        String dbType = JdbcUrlSecurityValidator.validateDbType(instance.getDbType());
        List<SchemaModel.Table> liveTables = loadLiveTables(instance, dbType, baseline.getDbName());

        SchemaDriftRecord record = evaluateDriftSnapshot(baseline, baselineTables, liveTables, dbType, checkedBy);
        driftRecordMapper.insert(record);
        return record;
    }

    private List<SchemaModel.Table> loadLiveTables(DbInstance instance, String dbType, String db) {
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

    private static String currentTenant() {
        String tid = TenantContextHolder.getTenantId();
        return (tid != null && !tid.isBlank()) ? tid.trim() : "1";
    }
}
