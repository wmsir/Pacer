package com.wmdb.schemacompare;

import com.wmdb.exception.BusinessException;
import com.wmdb.model.DbInstance;
import com.wmdb.model.SysUser;
import com.wmdb.rollback.SqlDialect;
import com.wmdb.security.JdbcUrlSecurityValidator;
import com.wmdb.service.DbInstanceService;
import com.wmdb.service.TargetDataSourceManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 表结构对比：读取两个库的结构，给出差异和让目标库与源库一致的 DDL。
 * 只读操作，不会在任何库上执行生成的 DDL；执行需走变更工单审批。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaCompareService {

    private final DbInstanceService dbInstanceService;
    private final TargetDataSourceManager targetDataSourceManager;

    @Value("${wmdb.schema-compare.max-tables:2000}")
    private int maxTables = 2000;

    public Map<String, Object> compare(SysUser user, Long sourceInstanceId, String sourceDb,
                                       Long targetInstanceId, String targetDb, boolean includeDrops) {
        DbInstance source = dbInstanceService.requireInstanceAccess(sourceInstanceId, user);
        DbInstance target = dbInstanceService.requireInstanceAccess(targetInstanceId, user);
        String srcType = JdbcUrlSecurityValidator.validateDbType(source.getDbType());
        String tgtType = JdbcUrlSecurityValidator.validateDbType(target.getDbType());
        if (SqlDialect.of(srcType) != SqlDialect.of(tgtType)) {
            throw new BusinessException("A0400", "暂只支持同类数据库之间对比（源库为 " + srcType + "，目标库为 " + tgtType + "）");
        }
        String srcDb = requireDb(sourceDb, "源");
        String tgtDb = requireDb(targetDb, "目标");
        if (sourceInstanceId.equals(targetInstanceId) && srcDb.equalsIgnoreCase(tgtDb)) {
            throw new BusinessException("A0400", "源库和目标库相同，请选择不同的库");
        }

        List<SchemaModel.Table> srcTables = loadTables(source, srcType, srcDb);
        List<SchemaModel.Table> tgtTables = loadTables(target, tgtType, tgtDb);
        SchemaDiff diff = SchemaDiffer.compare(srcTables, tgtTables);
        SqlDialect dialect = SqlDialect.of(tgtType);
        List<SyncDdlGenerator.TableDdl> ddl = SyncDdlGenerator.generate(diff, dialect, includeDrops);

        String header = "-- Pacer 表结构同步脚本\n"
                + "-- 源：" + source.getName() + " / " + srcDb + "\n"
                + "-- 目标：" + target.getName() + " / " + tgtDb + "\n"
                + "-- 生成时间：" + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()) + "\n"
                + (includeDrops ? "-- 已包含删除语句，执行前请再次确认\n" : "-- 删除表 / 字段 / 索引的语句已注释，确认后再去掉注释\n")
                + (dialect == SqlDialect.MYSQL ? "" : "-- 非 MySQL 库根据 JDBC 元数据生成，执行前请核对类型与约束\n");

        Map<String, List<String>> ddlByTable = new LinkedHashMap<>();
        for (SyncDdlGenerator.TableDdl t : ddl) {
            ddlByTable.put(t.table().toLowerCase(), t.statements());
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        for (SchemaDiff.TableDiff t : diff.tables()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("table", t.table());
            m.put("type", t.type().name());
            m.put("changes", describe(t));
            m.put("ddl", ddlByTable.getOrDefault(t.table().toLowerCase(), List.of()));
            tables.add(m);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", diff.summary());
        result.put("sourceTableCount", srcTables.size());
        result.put("targetTableCount", tgtTables.size());
        result.put("tables", tables);
        result.put("script", ddl.isEmpty() ? "" : SyncDdlGenerator.toScript(ddl, header));
        result.put("targetInstanceId", target.getId());
        result.put("targetDb", tgtDb);
        result.put("dialect", dialect.name());
        return result;
    }

    static String describeAll(SchemaDiff diff) {
        StringBuilder sb = new StringBuilder();
        for (SchemaDiff.TableDiff t : diff.tables()) {
            sb.append(t.table()).append(": ").append(describe(t)).append('\n');
        }
        return sb.toString();
    }

    static List<String> describe(SchemaDiff.TableDiff t) {
        List<String> out = new ArrayList<>();
        switch (t.type()) {
            case ADDED -> out.add("目标库缺少此表");
            case REMOVED -> out.add("只有目标库有此表");
            case MODIFIED -> {
                for (SchemaDiff.ColumnChange c : t.columns()) {
                    switch (c.type()) {
                        case ADDED -> out.add("新增字段 " + c.column());
                        case REMOVED -> out.add("删除字段 " + c.column());
                        case MODIFIED -> out.add("修改字段 " + c.column() + "：" + String.join("，", c.details()));
                    }
                }
                for (SchemaDiff.IndexChange i : t.indexes()) {
                    switch (i.type()) {
                        case ADDED -> out.add("新增索引 " + i.index() + " (" + String.join(", ", i.source().columns()) + ")");
                        case REMOVED -> out.add("删除索引 " + i.index());
                        case MODIFIED -> out.add("修改索引 " + i.index() + " (" + String.join(", ", i.source().columns()) + ")");
                    }
                }
                if (t.pkChanged()) {
                    out.add("主键 (" + String.join(", ", t.target().primaryKey()) + ") → (" + String.join(", ", t.source().primaryKey()) + ")");
                }
                if (t.commentChanged()) {
                    out.add("表注释变更");
                }
            }
        }
        return out;
    }

    private List<SchemaModel.Table> loadTables(DbInstance instance, String dbType, String db) {
        String url = JdbcUrlSecurityValidator.withDatabase(dbType, instance.getJdbcUrl(), db);
        try (Connection conn = targetDataSourceManager.getConnection(instance, url, instance.getUsername(),
                dbInstanceService.resolvePassword(instance))) {
            return SchemaLoader.load(conn, dbType, db, maxTables);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Load schema of {}/{} failed: {}", instance.getName(), db, e.getMessage());
            throw new BusinessException("A0500", "读取【" + instance.getName() + " / " + db + "】表结构失败：" + e.getMessage());
        }
    }

    private static String requireDb(String db, String which) {
        String safe = JdbcUrlSecurityValidator.validateDbName(db);
        if (safe.isEmpty()) {
            throw new BusinessException("A0400", "请选择" + which + "库");
        }
        return safe;
    }
}
