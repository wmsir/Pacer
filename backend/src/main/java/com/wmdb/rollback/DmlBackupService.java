package com.wmdb.rollback;

import com.wmdb.license.LicenseFeature;
import com.wmdb.license.LicenseService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * DML 执行前自动备份：在执行 UPDATE / DELETE 的同一个事务里先锁定并读出受影响的行，
 * 执行成功后生成可直接执行的回滚脚本（专业版及以上）。
 * <p>
 * 支持两种保护策略：
 * 1. 默认尽最大努力备份模式：备份失败不阻断原语句执行，并在回滚脚本中注明原因；
 * 2. Fail-Closed 强保护模式（{@code failClosedOnProd} / {@code executeWithBackupPolicy(..., true)}）：
 *    在受保护的生产表上若前镜像快照规划失败、读取失败、超出备份上限或无法生成可逆回滚 SQL，
 *    将直接抛出 {@link FailClosedBackupException} 中止变更执行，绝不执行无回滚兜底的破坏性 DML。
 * </p>
 */
@Slf4j
@Service
public class DmlBackupService {

    /**
     * Fail-Closed 模式下前镜像备份失败时抛出的显式阻断异常。
     */
    public static class FailClosedBackupException extends SQLException {
        public FailClosedBackupException(String reason) {
            super(reason, "45000");
        }

        public FailClosedBackupException(String reason, Throwable cause) {
            super(reason, "45000", cause);
        }
    }

    private final LicenseService licenseService;
    private final int maxRowsPerStatement;
    private final int maxRowsPerTicket;
    private final boolean failClosedOnProd;

    public DmlBackupService(LicenseService licenseService,
                            int maxRowsPerStatement,
                            int maxRowsPerTicket) {
        this(licenseService, maxRowsPerStatement, maxRowsPerTicket, false);
    }

    @Autowired
    public DmlBackupService(LicenseService licenseService,
                            @Value("${wmdb.rollback.max-rows-per-statement:10000}") int maxRowsPerStatement,
                            @Value("${wmdb.rollback.max-rows-per-ticket:50000}") int maxRowsPerTicket,
                            @Value("${wmdb.rollback.fail-closed-on-prod:false}") boolean failClosedOnProd) {
        this.licenseService = licenseService;
        this.maxRowsPerStatement = Math.max(1, maxRowsPerStatement);
        this.maxRowsPerTicket = Math.max(1, maxRowsPerTicket);
        this.failClosedOnProd = failClosedOnProd;
    }

    public boolean isFailClosedOnProd() {
        return failClosedOnProd;
    }

    public boolean isEnabled() {
        try {
            return licenseService.isFeatureEnabled(LicenseFeature.AUTO_ROLLBACK);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 当前版本支持自动备份时返回一个会话，否则返回 null。
     */
    public Session openSession(String dbType) {
        return openSession(dbType, false);
    }

    /**
     * 返回显式指定 Fail-Closed 策略的自动备份会话；当前授权不支持自动备份时返回 null。
     */
    public Session openSession(String dbType, boolean failClosed) {
        if (!isEnabled()) {
            return null;
        }
        return new Session(dbType, maxRowsPerStatement, maxRowsPerTicket, failClosed);
    }

    /**
     * 按目标实例环境打开备份会话：当全局启用 {@code failClosedOnProd} 且环境为 {@code PROD} 时强制开启 Fail-Closed 阻断。
     */
    public Session openSessionForEnv(String dbType, String env) {
        boolean enforceFailClosed = failClosedOnProd && env != null && "PROD".equalsIgnoreCase(env.trim());
        return openSession(dbType, enforceFailClosed);
    }

    /**
     * 一张工单的一次执行。按语句顺序收集回滚块，最后倒序拼成脚本。
     */
    public static class Session {
        private final String dbType;
        private final SqlDialect dialect;
        private final int maxRowsPerStatement;
        private final int maxRowsPerTicket;
        private final boolean defaultFailClosed;
        private final List<String> blocks = new ArrayList<>();
        private int totalRows;
        private int statementNo;
        private int backedUpStatements;
        private int skippedStatements;
        private boolean failClosedTriggered;
        private String failClosedAbortReason;

        Session(String dbType, int maxRowsPerStatement, int maxRowsPerTicket) {
            this(dbType, maxRowsPerStatement, maxRowsPerTicket, false);
        }

        public Session(String dbType, int maxRowsPerStatement, int maxRowsPerTicket, boolean defaultFailClosed) {
            this.dbType = dbType;
            this.dialect = SqlDialect.of(dbType);
            this.maxRowsPerStatement = Math.max(1, maxRowsPerStatement);
            this.maxRowsPerTicket = Math.max(1, maxRowsPerTicket);
            this.defaultFailClosed = defaultFailClosed;
        }

        public boolean isFailClosedEnabled() {
            return defaultFailClosed;
        }

        public boolean isFailClosedTriggered() {
            return failClosedTriggered;
        }

        public String getFailClosedAbortReason() {
            return failClosedAbortReason;
        }

        public int getStatementCount() {
            return statementNo;
        }

        /**
         * 执行一条语句。若它是可备份的 UPDATE / DELETE，在同一事务里先快照再执行并提交；
         * 否则照常执行。返回值与 {@link Statement#getUpdateCount()} 一致（结果集语句返回 -1）。
         */
        public int execute(Connection conn, String sql, int queryTimeoutSec) throws SQLException {
            return executeWithBackupPolicy(conn, sql, queryTimeoutSec, defaultFailClosed);
        }

        /**
         * 按显式指定的 Fail-Closed 策略执行单条语句。
         * <p>
         * 当 {@code failClosed == true} 且目标语句为 UPDATE / DELETE 时，若前镜像规划失败、超出备份行数上限、
         * 镜像查询异常或表缺少主键/唯一键导致无法生成确定性逆向回滚 SQL，将在变更语句执行前立即回滚事务并抛出
         * {@link FailClosedBackupException}，保障受保护生产表绝不发生无回滚兜底的变更。
         * </p>
         */
        public int executeWithBackupPolicy(Connection conn, String sql, int queryTimeoutSec, boolean failClosed) throws SQLException {
            statementNo++;
            DmlBackupPlanner.Result planned = DmlBackupPlanner.plan(sql, dbType);
            if (planned.plan() == null) {
                if (planned.skipReason() != null) {
                    if (failClosed) {
                        throw failClosedAbort("受保护生产表前镜像快照规划失败，已中止执行：" + planned.skipReason(), null);
                    }
                    skip(sql, planned.skipReason());
                }
                return plainExecute(conn, sql, queryTimeoutSec);
            }
            DmlBackupPlan plan = planned.plan();
            if (totalRows >= maxRowsPerTicket) {
                if (failClosed) {
                    throw failClosedAbort("本工单前镜像备份行数已达上限 " + maxRowsPerTicket + " 行，已中止执行", null);
                }
                skip(sql, "本工单备份行数已达上限 " + maxRowsPerTicket + " 行");
                return plainExecute(conn, sql, queryTimeoutSec);
            }

            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(false);
                Snapshot snap;
                try {
                    snap = snapshot(conn, plan, queryTimeoutSec);
                } catch (SQLException e) {
                    safeRollback(conn);
                    if (failClosed) {
                        throw failClosedAbort("受保护生产表读取改动前镜像数据失败，已中止执行：" + shorten(e.getMessage(), 120), e);
                    }
                    log.warn("Backup snapshot failed, executing without backup: {}", e.getMessage());
                    snap = null;
                    skip(sql, "读取改动前数据失败：" + shorten(e.getMessage(), 120));
                }

                RollbackSqlGenerator.Output preparedOutput = null;
                if (failClosed && snap != null) {
                    if (snap.tooMany()) {
                        safeRollback(conn);
                        throw failClosedAbort("受影响行数超过前镜像备份上限 "
                                + Math.min(maxRowsPerStatement, maxRowsPerTicket) + " 行，已中止执行", null);
                    }
                    preparedOutput = prepareRollbackOutput(plan, snap, conn);
                    if (preparedOutput.skipReason() != null) {
                        safeRollback(conn);
                        throw failClosedAbort("无法为受保护生产表生成可逆回滚脚本（"
                                + preparedOutput.skipReason() + "），已中止执行", null);
                    }
                }

                int count;
                try (Statement stmt = conn.createStatement()) {
                    stmt.setQueryTimeout(queryTimeoutSec);
                    count = stmt.executeUpdate(sql);
                }
                conn.commit();
                if (snap != null) {
                    if (preparedOutput != null) {
                        recordPrepared(sql, snap, preparedOutput);
                    } else {
                        record(sql, plan, snap, conn);
                    }
                }
                return count;
            } catch (SQLException e) {
                safeRollback(conn);
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // 连接归还连接池前会被重置
                }
            }
        }

        /**
         * 只读采集变更前镜像并生成回滚块（不执行写操作），用于变更前持久化回滚快照预生成。
         */
        public int capturePreImageOnly(Connection conn, String sql, int queryTimeoutSec, boolean failClosed) throws SQLException {
            statementNo++;
            DmlBackupPlanner.Result planned = DmlBackupPlanner.plan(sql, dbType);
            if (planned.plan() == null) {
                if (planned.skipReason() != null) {
                    if (failClosed) {
                        throw failClosedAbort("受保护生产表前镜像快照规划失败：" + planned.skipReason(), null);
                    }
                    skip(sql, planned.skipReason());
                }
                return 0;
            }
            DmlBackupPlan plan = planned.plan();
            if (totalRows >= maxRowsPerTicket) {
                if (failClosed) {
                    throw failClosedAbort("前镜像备份行数已达上限 " + maxRowsPerTicket + " 行", null);
                }
                skip(sql, "本工单备份行数已达上限 " + maxRowsPerTicket + " 行");
                return 0;
            }
            Snapshot snap;
            try {
                int limit = Math.min(maxRowsPerStatement, maxRowsPerTicket - totalRows);
                snap = readRows(conn, plan.selectSql(), limit, queryTimeoutSec);
            } catch (SQLException e) {
                if (failClosed) {
                    throw failClosedAbort("读取改动前镜像数据失败：" + shorten(e.getMessage(), 120), e);
                }
                skip(sql, "读取改动前数据失败：" + shorten(e.getMessage(), 120));
                return 0;
            }
            if (snap.tooMany()) {
                if (failClosed) {
                    throw failClosedAbort("受影响行数超过前镜像备份上限 "
                            + Math.min(maxRowsPerStatement, maxRowsPerTicket) + " 行", null);
                }
                skip(sql, "受影响行数超过备份上限 " + Math.min(maxRowsPerStatement, maxRowsPerTicket) + " 行");
                return 0;
            }
            RollbackSqlGenerator.Output out = prepareRollbackOutput(plan, snap, conn);
            if (out.skipReason() != null) {
                if (failClosed) {
                    throw failClosedAbort("无法生成可逆回滚脚本（" + out.skipReason() + "）", null);
                }
                skip(sql, out.skipReason());
                return 0;
            }
            recordPrepared(sql, snap, out);
            return snap.rows().size();
        }

        private FailClosedBackupException failClosedAbort(String detailReason, Throwable cause) {
            String fullMsg = "【Fail-Closed 阻断】" + detailReason;
            this.failClosedTriggered = true;
            this.failClosedAbortReason = fullMsg;
            log.warn("Fail-closed DML backup aborted statement #{}: {}", statementNo, fullMsg);
            return cause != null ? new FailClosedBackupException(fullMsg, cause) : new FailClosedBackupException(fullMsg);
        }

        private RollbackSqlGenerator.Output prepareRollbackOutput(DmlBackupPlan plan, Snapshot snap, Connection conn) {
            List<String> keys = List.of();
            if (plan.kind() == DmlBackupPlan.Kind.UPDATE) {
                try {
                    keys = findKeyColumns(conn, plan, dialect);
                } catch (Exception e) {
                    log.debug("Lookup key columns failed: {}", e.getMessage());
                }
            }
            return RollbackSqlGenerator.generate(plan, dialect, snap.columns(), keys, snap.rows());
        }

        private void recordPrepared(String sql, Snapshot snap, RollbackSqlGenerator.Output out) {
            totalRows += snap.rows().size();
            backedUpStatements++;
            StringBuilder sb = new StringBuilder();
            sb.append("-- [第 ").append(statementNo).append(" 条] ").append(oneLine(sql)).append('\n');
            sb.append("-- 改动前共 ").append(snap.rows().size()).append(" 行");
            if (snap.rows().isEmpty()) {
                sb.append("，无需回滚");
            }
            sb.append('\n');
            for (String s : out.statements()) {
                sb.append(s).append('\n');
            }
            blocks.add(sb.toString());
        }

        private int plainExecute(Connection conn, String sql, int queryTimeoutSec) throws SQLException {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(queryTimeoutSec);
                stmt.execute(sql);
                return stmt.getUpdateCount();
            }
        }

        private record Snapshot(List<String> columns, List<List<Object>> rows, boolean tooMany) {
        }

        private Snapshot snapshot(Connection conn, DmlBackupPlan plan, int queryTimeoutSec) throws SQLException {
            int limit = Math.min(maxRowsPerStatement, maxRowsPerTicket - totalRows);
            String selectSql = plan.selectSql();
            // PostgreSQL 与 Oracle 不支持将 DISTINCT 与 FOR UPDATE 联用，直接回退一致快照读避免中止当前事务
            boolean skipForUpdate = (dialect == SqlDialect.POSTGRES || dialect == SqlDialect.ORACLE)
                    && selectSql != null
                    && selectSql.trim().toUpperCase(Locale.ROOT).startsWith("SELECT DISTINCT ");
            if (skipForUpdate) {
                return readRows(conn, selectSql, limit, queryTimeoutSec);
            }
            try {
                return readRows(conn, selectSql + " FOR UPDATE", limit, queryTimeoutSec);
            } catch (SQLException lockFailed) {
                // 部分库、JOIN/DISTINCT 或视图不支持 FOR UPDATE，回退到普通读取
                safeRollback(conn);
                return readRows(conn, selectSql, limit, queryTimeoutSec);
            }
        }

        private Snapshot readRows(Connection conn, String select, int limit, int queryTimeoutSec) throws SQLException {
            try (Statement stmt = conn.createStatement()) {
                stmt.setQueryTimeout(queryTimeoutSec);
                stmt.setMaxRows(limit + 1);
                try (ResultSet rs = stmt.executeQuery(select)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    List<String> columns = new ArrayList<>(n);
                    for (int i = 1; i <= n; i++) {
                        String name = md.getColumnName(i);
                        columns.add(name == null || name.isEmpty() ? md.getColumnLabel(i) : name);
                    }
                    List<List<Object>> rows = new ArrayList<>();
                    while (rs.next()) {
                        if (rows.size() >= limit) {
                            return new Snapshot(columns, List.of(), true);
                        }
                        List<Object> row = new ArrayList<>(n);
                        for (int i = 1; i <= n; i++) {
                            row.add(readValue(rs, i));
                        }
                        rows.add(row);
                    }
                    return new Snapshot(columns, rows, false);
                }
            }
        }

        private static Object readValue(ResultSet rs, int i) throws SQLException {
            Object v = rs.getObject(i);
            if (v instanceof Clob clob) {
                return clob.getSubString(1, (int) Math.min(Integer.MAX_VALUE, clob.length()));
            }
            if (v instanceof Blob blob) {
                return blob.getBytes(1, (int) Math.min(Integer.MAX_VALUE, blob.length()));
            }
            return v;
        }

        private void record(String sql, DmlBackupPlan plan, Snapshot snap, Connection conn) {
            if (snap.tooMany()) {
                skip(sql, "受影响行数超过备份上限 " + Math.min(maxRowsPerStatement, maxRowsPerTicket) + " 行");
                return;
            }
            List<String> keys = List.of();
            if (plan.kind() == DmlBackupPlan.Kind.UPDATE) {
                try {
                    keys = findKeyColumns(conn, plan, dialect);
                } catch (Exception e) {
                    log.debug("Lookup key columns failed: {}", e.getMessage());
                }
            }
            RollbackSqlGenerator.Output out = RollbackSqlGenerator.generate(plan, dialect, snap.columns(), keys, snap.rows());
            if (out.skipReason() != null) {
                skip(sql, out.skipReason());
                return;
            }
            totalRows += snap.rows().size();
            backedUpStatements++;
            StringBuilder sb = new StringBuilder();
            sb.append("-- [第 ").append(statementNo).append(" 条] ").append(oneLine(sql)).append('\n');
            sb.append("-- 改动前共 ").append(snap.rows().size()).append(" 行");
            if (snap.rows().isEmpty()) {
                sb.append("，无需回滚");
            }
            sb.append('\n');
            for (String s : out.statements()) {
                sb.append(s).append('\n');
            }
            blocks.add(sb.toString());
        }

        private void skip(String sql, String reason) {
            skippedStatements++;
            blocks.add("-- [第 " + statementNo + " 条] " + oneLine(sql) + "\n-- 未自动备份：" + reason + "\n");
        }

        public boolean hasContent() {
            return !blocks.isEmpty();
        }

        public int getBackedUpStatements() {
            return backedUpStatements;
        }

        public int getSkippedStatements() {
            return skippedStatements;
        }

        public int getTotalRows() {
            return totalRows;
        }

        /**
         * 回滚脚本：按执行顺序倒序排列，先撤销最后执行的语句。
         */
        public String buildScript(Long ticketId) {
            StringBuilder sb = new StringBuilder();
            sb.append("-- Pacer 自动生成的回滚脚本（工单 #").append(ticketId).append("）\n");
            sb.append("-- 生成时间：").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date())).append('\n');
            sb.append("-- 已备份 ").append(backedUpStatements).append(" 条语句，共 ").append(totalRows).append(" 行");
            if (skippedStatements > 0) {
                sb.append("；").append(skippedStatements).append(" 条语句未备份，见下方说明");
            }
            sb.append('\n');
            sb.append("-- 按执行顺序倒序排列。执行前请确认数据在变更后没有被其他业务再次修改。\n\n");
            for (int i = blocks.size() - 1; i >= 0; i--) {
                sb.append(blocks.get(i)).append('\n');
            }
            return sb.toString();
        }

        private static void safeRollback(Connection conn) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
                // 忽略
            }
        }
    }

    /**
     * 查主键，没有主键时用第一个唯一索引。
     */
    static List<String> findKeyColumns(Connection conn, DmlBackupPlan plan, SqlDialect dialect) throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        String catalog;
        String schema;
        if (dialect == SqlDialect.MYSQL) {
            catalog = plan.schema() != null ? plan.schema() : conn.getCatalog();
            schema = null;
        } else {
            catalog = null;
            String current = null;
            try {
                current = conn.getSchema();
            } catch (Throwable ignored) {
                // 老驱动不支持 getSchema
            }
            schema = plan.schema() != null ? plan.schema() : current;
        }
        for (String name : nameVariants(plan.tableName())) {
            for (String sch : schema == null ? new String[]{null} : nameVariants(schema).toArray(new String[0])) {
                List<String> pk = primaryKey(md, catalog, sch, name);
                if (!pk.isEmpty()) {
                    return pk;
                }
                List<String> uk = firstUniqueIndex(md, catalog, sch, name);
                if (!uk.isEmpty()) {
                    return uk;
                }
            }
        }
        return List.of();
    }

    private static List<String> nameVariants(String name) {
        List<String> v = new ArrayList<>();
        v.add(name);
        String upper = name.toUpperCase(Locale.ROOT);
        String lower = name.toLowerCase(Locale.ROOT);
        if (!v.contains(upper)) {
            v.add(upper);
        }
        if (!v.contains(lower)) {
            v.add(lower);
        }
        return v;
    }

    private static List<String> primaryKey(DatabaseMetaData md, String catalog, String schema, String table) throws SQLException {
        TreeMap<Integer, String> cols = new TreeMap<>();
        try (ResultSet rs = md.getPrimaryKeys(catalog, schema, table)) {
            while (rs.next()) {
                cols.put(rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME"));
            }
        }
        return new ArrayList<>(cols.values());
    }

    private static List<String> firstUniqueIndex(DatabaseMetaData md, String catalog, String schema, String table) throws SQLException {
        Map<String, TreeMap<Integer, String>> indexes = new LinkedHashMap<>();
        try (ResultSet rs = md.getIndexInfo(catalog, schema, table, true, true)) {
            while (rs.next()) {
                String idx = rs.getString("INDEX_NAME");
                String col = rs.getString("COLUMN_NAME");
                if (idx == null || col == null) {
                    continue;
                }
                indexes.computeIfAbsent(idx, k -> new TreeMap<>()).put((int) rs.getShort("ORDINAL_POSITION"), col);
            }
        }
        for (TreeMap<Integer, String> cols : indexes.values()) {
            if (!cols.isEmpty()) {
                return new ArrayList<>(cols.values());
            }
        }
        return List.of();
    }

    static String oneLine(String sql) {
        return shorten(sql.replaceAll("\\s+", " ").trim(), 160);
    }

    static String shorten(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }
}
